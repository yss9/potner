"""Run the frozen schedule with the guarded candidate and retain its source identity."""
import argparse
import hashlib
import json
from pathlib import Path

import experiment
from candidate import ConditionalJobServer
from model import Server


def server_for_variant(path, variant, trace, broker, workers):
    cls = Server if variant == "after_commit" else ConditionalJobServer
    return cls(path,variant,trace,broker,workers)


def run(args):
    root = Path(__file__).resolve().parent
    dest = Path(args.output).resolve()
    identity = {f:experiment.digest(root/f) for f in
                ("model.py","experiment.py","candidate.py","final_experiment.py")}
    code_id = hashlib.sha256(json.dumps(identity,sort_keys=True).encode()).hexdigest()
    print(f"Final source bundle SHA256 {code_id}",flush=True)
    experiment.Server = server_for_variant
    experiment.run(args)
    env_path = dest/"environment.json"
    env = json.loads(env_path.read_text(encoding="utf-8"))
    env.update(code_sha256=identity,bundle_sha256=code_id,
               baseline_class="model.Server",candidate_class="candidate.ConditionalJobServer",
               schedule="experiment.py::run",stage="final-guard")
    env_path.write_text(json.dumps(env,indent=2),encoding="utf-8")
    ledger_path = dest/"ledger.json"
    rows = json.loads(ledger_path.read_text(encoding="utf-8"))
    for row in rows:
        row["experiment_id"]=row["experiment_id"].replace("POT-MQTT-","POT-MQTT-FINAL-",1)
        row.update(implementation_stage="final-guard",candidate_sha256=identity["candidate.py"],
                   entrypoint_sha256=identity["final_experiment.py"],bundle_sha256=code_id)
    experiment.csv_write(dest/"ledger.csv",rows)
    ledger_path.write_text(json.dumps(rows,separators=(",",":")),encoding="utf-8")
    print(f"Versioned {len(rows)} final ledger rows",flush=True)


if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--output",required=True)
    p.add_argument("--pilot",action="store_true")
    p.add_argument("--case",action="append",choices=[c[0] for c in experiment.CASES])
    p.add_argument("--repeats",type=int,default=5,choices=range(1,11))
    run(p.parse_args())
