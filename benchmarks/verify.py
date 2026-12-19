from collections import defaultdict
from pathlib import Path
from statistics import median
from math import isclose
import csv


def read(name):
    with (Path(__file__).parent / name).open(encoding="utf-8", newline="") as stream:
        yield from csv.DictReader(stream)


def verify(folder, summary):
    groups = defaultdict(list)
    for row in read(f"{folder}/measurements.csv"):
        if row["warmup"] in ("True", "1"):
            continue
        variant = row["baseline_or_variant"]
        scenario = row["run_id"].rsplit("-" + variant + "-r", 1)[0]
        if folder == "sensors":
            scenario = row["workload"]
        groups[scenario, variant, row["metric_name"]].append(row)

    checked = 0
    for row in read(f"{folder}/{summary}"):
        key = (row.get("scenario", row.get("case")), row["variant"], row["metric"])
        samples = groups[key]
        if "shards" in row:
            samples = [s for s in samples if s["run_id"].rsplit("-" + key[0] + "-", 1)[0] in row["shards"].split()]
        values = [float(s["value"]) for s in samples if s["value"]]
        n = int(row.get("observed_repeats", row.get("repetitions")))
        if len(values) != n or (n and not isclose(median(values), float(row["median"]), abs_tol=1e-8)):
            raise ValueError((key, values, row))
        checked += 1
    print(folder, checked, "summary rows checked")


if __name__ == "__main__":
    verify("dispatch", "comparison.csv")
    verify("sensors", "primary-summary.csv")

    for phase, expected in (("before", 40), ("after", 20)):
        replies = [r for r in read("november/command-results.csv")
                   if r["phase"] == phase and int(r["pair"]) >= 4]
        if len(replies) != 40 or sum(r["outcome"] == "APPLIED" for r in replies) != expected:
            raise ValueError(phase)
        times = sorted(float(r["elapsed_ms"]) for r in replies)
        print(phase, "p50 / p95 (ms)", median(times), times[37])
    for db in ("mysql", "h2"):
        rows = [r for r in read(f"november/{db}.csv") if r["messages"] == "10000"]
        if len(rows) != 6 or len({r["rows_sha256"] for r in rows}) != 1:
            raise ValueError(db)
