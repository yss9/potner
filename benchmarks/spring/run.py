"""Compile pinned Java sources; --run launches a disposable MySQL and three fresh JVMs."""
import argparse
import hashlib
import json
import os
import subprocess
import sys
import tempfile
from datetime import datetime, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
REPO = ROOT
SRC = REPO / "server/backend/src/main"
LIB = Path(os.environ.get("POTNER_LIB", HERE / "lib")).resolve()
LAUNCHER = HERE.parent / "mysql-lab.py"
REVISION = "1667e94cc8641fc69da3d1e0b28f034ed7fa2ae9"


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def now():
    return datetime.now(timezone.utc).isoformat()


def run_phases(classpath):
    # The outer launcher verifies port and datadir, cleans up, and retains stdout.
    if not os.environ.get("PORTFOLIO_LAB_DATADIR"):
        raise RuntimeError("owned lab is required")
    for phase in ("issue", "recover", "reconcile"):
        cmd = ["java", "-Duser.timezone=UTC", "-Dfile.encoding=UTF-8", "-cp", classpath,
               "qa.LocalFlow", phase]
        print("QA_RUN", phase, now(), flush=True)
        subprocess.run(cmd, check=True, timeout=150)
    print("QA_SUITE_PASS 3 JVM phases", flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--phases")
    parser.add_argument("--run", action="store_true")
    parser.add_argument("--output")
    args = parser.parse_args()
    if args.phases:
        run_phases(args.phases)
        return
    if not args.output or not args.output.replace("-", "").isalnum():
        parser.error("choose a new output name under raw/")
    output = HERE / "raw" / args.output
    output.mkdir(parents=True, exist_ok=False)
    command = ["git", "-c", "safe.directory=" + REPO.as_posix(), "-C", str(REPO)]
    revision = subprocess.check_output([*command, "rev-parse", "HEAD"], text=True).strip()
    dirty = subprocess.check_output([*command, "status", "--porcelain", "--", "server/backend/src/main"], text=True)
    if dirty.strip() or subprocess.call([*command, "diff", "--quiet", REVISION, "HEAD", "--", "server/backend/src/main"]):
        raise SystemExit("archived sources do not match pinned revision")
    migrations = sorted((SRC / "resources/db/migration").glob("V*.sql"),
                        key=lambda f: tuple(map(int, f.name[1:].split("__")[0].split("_"))))
    qa_java = sorted(HERE.glob("*.java"))
    archived = sorted((SRC / "java").rglob("*.java"))
    manifest = {"started_utc": now(), "git_sha": revision, "git_main_tree_clean": True,
                "original_java_files": len(archived), "migrations": [p.name for p in migrations],
                "sha256": {str(p.relative_to(ROOT).as_posix()): digest(p)
                           for p in [*qa_java, HERE / "fixture.sql", Path(__file__), LAUNCHER]},
                "javac_version": subprocess.check_output(["javac", "-version"], text=True).strip()}
    with tempfile.TemporaryDirectory(prefix="potner-qa-") as tmp:
        classes = Path(tmp)
        jars = sorted(LIB.glob("*.jar"))
        manifest["dependency_set_sha256"] = hashlib.sha256(
            "\n".join(f"{p.name} {digest(p)}" for p in jars).encode()
        ).hexdigest()
        manifest["dependency_jar_count"] = len(jars)
        argsfile = classes / "sources.args"
        argsfile.write_text("\n".join('"' + p.as_posix() + '"' for p in [*archived, *qa_java]), encoding="utf-8")
        build = ["javac", "-J-Dfile.encoding=UTF-8", "-encoding", "UTF-8", "--release", "21",
                 "-proc:none", "-cp", str(LIB / "*"), "-d", str(classes), "@" + str(argsfile)]
        manifest["compile_command"] = build
        manifest["source_files"] = [str(p.relative_to(REPO).as_posix()) for p in archived]
        def save():
            (output / "build.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
        with (output / "build.log").open("wb") as log:
            status = subprocess.run(build, stdout=log, stderr=subprocess.STDOUT, timeout=180).returncode
        manifest.update(compile_exit_code=status, compile_finished_utc=now())
        save()
        if status or b"An exception has occurred in the compiler" in (output / "build.log").read_bytes():
            raise SystemExit(status or 1)
        if args.run:
            ddl = classes / "schema.sql"
            ddl.write_bytes(b"SET NAMES utf8mb4;\n" + b"\n".join(
                p.read_bytes() for p in [*migrations, HERE / "fixture.sql"]))
            cp = os.pathsep.join([str(classes), str(LIB / "*")])
            launch = [sys.executable, str(LAUNCHER), "--cwd", str(ROOT), "--output", str(output),
                      "--ddl", str(ddl), "--", sys.executable, str(Path(__file__)), "--phases", cp]
            manifest.update(assembled_sql_sha256=digest(ddl), lab_command=launch)
            save()
            result = subprocess.run(launch, timeout=650)
            manifest.update(run_exit_code=result.returncode, finished_utc=now())
            save()
            if result.returncode:
                raise SystemExit(result.returncode)
            log = (output / "run.log").read_text(encoding="utf-8", errors="replace")
            if "QA_SUITE_PASS 3 JVM phases" not in log:
                raise SystemExit("missing suite result")


if __name__ == "__main__":
    main()
