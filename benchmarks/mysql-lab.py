"""Run one isolated, disposable native MySQL experiment on Windows."""
import argparse
import json
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import tempfile
import time


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--cwd", type=Path, required=True)
    parser.add_argument("--ddl", type=Path)
    parser.add_argument("--pool-mib", type=int, default=64)
    parser.add_argument("--flush-at-commit", type=int, choices=(1, 2), default=1)
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    command = args.command
    if command and command[0] == "--":
        command = command[1:]
    if not command:
        parser.error("specify a command after --")
    args.output.mkdir(parents=True, exist_ok=True)
    if (args.output / "run.log").exists():
        raise FileExistsError("choose a new output directory")
    binary = Path(os.environ.get("PORTFOLIO_MYSQL_BIN", "C:/Program Files/MySQL/MySQL Server 8.0/bin"))
    flag = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    user, db = "portfolio_lab", "portfolio_lab"
    password, root_password = secrets.token_hex(24), secrets.token_hex(24)
    report = {"port": port, "loopback": True, "pool_mib": args.pool_mib, "command": [Path(command[0]).name, *command[1:]]}
    with tempfile.TemporaryDirectory(prefix="portfolio-mysql-followup-") as temp:
        temp = Path(temp)
        data = temp / "data"
        data.mkdir()
        seed = temp / "seed.sql"
        base = [str(binary / "mysqld.exe"), "--no-defaults", f"--basedir={binary.parent}", f"--datadir={data}"]
        env = {key: value for key, value in os.environ.items() if not key.startswith("MYSQL_")}
        env["MYSQL_TEST_LOGIN_FILE"] = str(temp / "no-profile")
        client_env = dict(env, MYSQL_PWD=password)
        client_args = [str(binary / "mysql.exe"), "--no-defaults", "--protocol=TCP", "-h127.0.0.1",
                       f"-P{port}", f"-u{user}", "--connect-timeout=2", "--batch", "--raw", "--skip-column-names"]

        def client(sql):
            return subprocess.run(client_args, input=sql, capture_output=True, env=client_env, timeout=40,
                                  creationflags=flag)

        process = None
        owned = False
        started = time.monotonic()
        try:
            init = subprocess.run([*base, "--initialize-insecure", "--console"], env=env, capture_output=True,
                                  creationflags=flag, timeout=100)
            if init.returncode:
                raise RuntimeError("mysqld initialization failed: " + init.stderr.decode(errors="replace")[-1600:])
            seed.write_text(
                f"ALTER USER 'root'@'localhost' IDENTIFIED BY '{root_password}';\n"
                f"CREATE DATABASE {db} CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;\n"
                f"CREATE USER '{user}'@'127.0.0.1' IDENTIFIED BY '{password}';\n"
                f"GRANT ALL ON {db}.* TO '{user}'@'127.0.0.1';\n"
                f"GRANT SHUTDOWN, PROCESS ON *.* TO '{user}'@'127.0.0.1';\n",
                encoding="ascii",
            )
            process = subprocess.Popen(
                [*base, "--bind-address=127.0.0.1", f"--port={port}", "--mysqlx=0", "--skip-name-resolve",
                 "--skip-log-bin", f"--innodb-buffer-pool-size={args.pool_mib}M",
                 f"--innodb-flush-log-at-trx-commit={args.flush_at_commit}", f"--log-error={temp / 'mysql.err'}",
                 f"--init-file={seed}"],
                env=env, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                creationflags=flag,
            )
            for _ in range(100):
                if process.poll() is not None:
                    raise RuntimeError(f"mysqld exited, status {process.returncode}")
                health = client(b"SELECT @@datadir,@@port,@@version,@@transaction_isolation,@@innodb_flush_log_at_trx_commit;")
                if health.returncode == 0:
                    directory, seen_port, version, isolation, flush = health.stdout.decode().strip().split("\t")
                    if Path(directory).resolve() != data.resolve() or int(seen_port) != port:
                        raise RuntimeError("unexpected MySQL endpoint")
                    owned = True
                    report.update(server=version, isolation=isolation, flush_at_commit=int(flush))
                    break
                time.sleep(0.3)
            if not owned:
                raise TimeoutError("MySQL endpoint not ready")
            seed.unlink()
            if args.ddl:
                ddl = client(f"USE {db};\n".encode() + args.ddl.read_bytes())
                if ddl.returncode:
                    raise RuntimeError(ddl.stderr.decode(errors="replace")[-2000:])
            url = (f"jdbc:mysql://127.0.0.1:{port}/{db}?sslMode=DISABLED"
                   "&allowPublicKeyRetrieval=true&connectionTimeZone=UTC")
            runtime = dict(env, SPRING_DATASOURCE_URL=url, SPRING_DATASOURCE_USERNAME=user,
                           SPRING_DATASOURCE_PASSWORD=password, SPRING_DATASOURCE_DRIVER_CLASS_NAME="com.mysql.cj.jdbc.Driver",
                           PORTFOLIO_LAB_URL=url, PORTFOLIO_LAB_DATADIR=str(data),
                           PORTFOLIO_EVIDENCE_DIR=str(args.output.resolve()))
            with (temp / "command.log").open("wb") as log:
                result = subprocess.run(command, cwd=args.cwd, env=runtime, stdout=log, stderr=subprocess.STDOUT,
                                        creationflags=flag, timeout=900)
            report["exit_code"] = result.returncode
        finally:
            if process is not None and process.poll() is None:
                if owned:
                    try:
                        client(b"SHUTDOWN;")
                    except subprocess.TimeoutExpired:
                        pass
                try:
                    process.wait(timeout=12)
                except subprocess.TimeoutExpired:
                    process.terminate()
                    process.wait(timeout=10)
            report.update(stopped=process is None or process.poll() is not None, wall_seconds=round(time.monotonic() - started, 2))
            for src, name in [(temp / "command.log", "run.log"), (temp / "mysql.err", "mysql.log")]:
                if src.exists():
                    raw = src.read_bytes().replace(password.encode(), b"[REDACTED]").replace(root_password.encode(), b"[REDACTED]")
                    raw = re.sub(rb"eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+", b"[TEST-JWT-REDACTED]", raw)
                    (args.output / name).write_bytes(raw)
            (args.output / "environment.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    return report.get("exit_code", 1)


if __name__ == "__main__":
    raise SystemExit(main())
