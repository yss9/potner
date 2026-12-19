"""Compile and run against the November disposable MySQL launcher (Windows)."""
import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
SQL = HERE
LAB = HERE.parent / "mysql-lab.py"
SINGLE = ROOT / "server/backend/src/main/java/com/potner/sensor/domain/SensorReadingRepository.java"
REPEATS = 5
# label, count, sensor count, workers, duplicates per hundred, initial messages, open-loop interval ms, candidates
CASES = [
    ("scale100",100,4,1,0,0,0,"B0 B1"),
    ("scale1000",1000,4,1,0,0,0,"B0 B1 B2x5 B2x20"),
    ("scale10000",10000,4,1,0,0,0,"B0 B1"),
    ("conn4",1000,4,4,0,0,0,"B0 B1"),
    ("conn16",1000,4,16,0,0,0,"B0 B1"),
    ("dup5",1000,4,1,5,0,0,"B0 B1"),
    ("dup30",1000,4,1,30,0,0,"B0 B1"),
    ("single",1000,1,1,0,0,0,"B0 B1 B2x20"),
    ("mixed",1000,1,4,5,0,0,"B1 B2x20"),
    ("history",1000,4,1,0,10000,0,"B1 B3"),
    ("light10s",3,1,1,0,0,10000,"B1"),
]

def matrix(shard):
    cols = "case n sensors workers dup initial interval variant repeat warmup".split()
    rows = []
    cases = CASES
    if shard == "pilot":
        cases = [("pilot",37,4,4,5,0,0,"B0 B1 B2x5 B2x20 B3"),
                 ("pilot-single",37,1,4,5,0,0,"B0 B1 B2x20")]
    elif shard == "confirm":
        cases = [(*row[:-1],"B0 B1") for row in CASES if row[0] in ("scale1000","scale10000")]
    else:
        cases = [row for row in CASES if (row[0] == "light10s") == (shard == "paced")]
    for case,n,shape,workers,dup,initial,interval,variants in cases:
        opts = variants.split()
        for r in range((1 if shard == "pilot" else REPEATS) + 1):
            order = opts if r % 2 else opts[::-1]
            offset = (max(0,r-1)//2) % len(opts) if len(opts)>2 else 0
            for v in order[offset:]+order[:offset]:
                rows.append(dict(zip(cols,(case,n if r else min(35,n),shape,workers,dup,initial if r else min(initial,10),
                                           interval if r else 0,v,r,int(r==0)))))
    return rows

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("shard",choices=["pilot","main","paced","confirm"])
    ap.add_argument("output",help="fresh folder name below this workstream/raw")
    ap.add_argument("--cases",nargs="+",help="bounded recovery or confirmation cases")
    ap.add_argument("--rounds",nargs="+",type=int,choices=range(1,6),help="specified main repeats plus fresh warm-up")
    ap.add_argument("--resume-from",nargs="+",help="previous shard names below raw; preserve all completed primary samples")
    args = ap.parse_args()
    if Path(args.output).name != args.output or "." in args.output or not args.output.isascii():
        ap.error("simple new run folder name required")
    path = HERE / "raw" / args.output
    path.mkdir(parents=True,exist_ok=False)
    rows = matrix(args.shard)
    if args.cases:rows=[r for r in rows if r["case"] in args.cases]
    if args.rounds:rows=[r for r in rows if not r["repeat"] or r["repeat"] in args.rounds]
    if args.resume_from:
        if any(Path(n).name!=n or "." in n for n in args.resume_from):ap.error("invalid previous shard name")
        old=[HERE/"raw"/n for n in args.resume_from]
        rows=[r for r in rows if not r["repeat"] or not any((d/f"{r['case']}-{r['variant']}-r{r['repeat']}"/"pass").exists() for d in old)]
        active={(r["case"],r["variant"]) for r in rows if r["repeat"]}
        rows=[r for r in rows if (r["case"],r["variant"]) in active]
    if not rows:ap.error("no unmeasured samples in requested subset")
    with (path/"matrix.csv").open("w",newline="") as f:
        w=csv.DictWriter(f,fieldnames=list(rows[0])); w.writeheader(); w.writerows(rows)
    jar=Path.home()/".m2/repository/com/mysql/mysql-connector-j/9.7.0/mysql-connector-j-9.7.0.jar"
    inputs=[HERE/"DbBench.java",HERE/"run.py",HERE/"process_stats.py",SQL/"SensorWrites.java",SQL/"before.sql",SQL/"after.sql",SINGLE,LAB,jar]
    versions={str(x.relative_to(ROOT)) if x.is_relative_to(ROOT) else x.name:hashlib.sha256(x.read_bytes()).hexdigest() for x in inputs}
    with tempfile.TemporaryDirectory(prefix="potner-db-code-") as tmp:
        classes=Path(tmp)
        code=SINGLE.read_text(encoding="utf-8")
        marker="INSERT IGNORE INTO sensor_reading"
        (classes/"single.sql").write_text(marker+code.split(marker,1)[1].split('"""',1)[0],encoding="utf-8")
        compile_args=["javac","-encoding","UTF-8","-d",tmp,str(SQL/"SensorWrites.java"),str(HERE/"DbBench.java")]
        run_args=[sys.executable,str(LAB),"--output",str(path),"--cwd",str(HERE),"--","java","-Xmx512m","-cp",tmp+os.pathsep+str(jar),"DbBench",str(SQL),str(classes/"single.sql"),sys.executable]
        meta={"shard":args.shard,"cli":sys.argv[1:],"sha256":versions,"system":platform.platform(),"processor":platform.processor(),
              "logical_processors":os.cpu_count(),"python_version":platform.python_version(),"java":subprocess.run(["java","-version"],capture_output=True,text=True).stderr,
              "free_bytes_start":shutil.disk_usage(path).free,"compile":compile_args,"launch":run_args}
        (path/"execution.json").write_text(json.dumps(meta,ensure_ascii=False,indent=2),encoding="utf-8")
        subprocess.run(compile_args,check=True,timeout=75)
        subprocess.run(run_args,check=True,timeout=1100)

if __name__=="__main__":
    main()
