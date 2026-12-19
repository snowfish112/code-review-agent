"""Review both directions of each business patch using the standard Diff endpoint."""
import argparse
import hashlib
import json
from pathlib import Path
import random
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1] / "evidence" / "logic"


def run(out, groups, port, observed):
    observations = (ROOT / "probes.json").read_bytes() if observed else None
    data = (ROOT / "cases.json").read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    inputs = [(c, side) for c in json.loads(data) if c["group"] in groups
              for side in ("control", "regression")]
    random.Random(42).shuffle(inputs)
    with out.open("x", encoding="utf8", newline="\n") as stream:
        for case, side in inputs:
            payload = dict(diff=case[side])
            if observed:
                record = json.loads(observations)[case["id"]]
                old, new = ("fixed", "buggy") if side == "regression" else ("buggy", "fixed")
                payload.update(contract=case["contract"], input=record["input"],
                               before=record[old], after=record[new])
            req = Request(f"http://127.0.0.1:{port}/api/review/diff",
                          data=json.dumps(payload).encode(), headers={"Content-Type": "application/json"})
            with urlopen(req, timeout=1200) as response:
                result = json.load(response)
            if "reviewComments" not in result:
                raise ValueError("Missing review report")
            row = dict(id=case["id"], side=side, sha256=digest, result=result)
            if observed:
                row["probesSha256"] = hashlib.sha256(observations).hexdigest()
            print(json.dumps(row, ensure_ascii=False), file=stream, flush=True)
            print(case["id"], side, flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("out", type=Path)
    parser.add_argument("--groups", nargs="+", default=["dev", "holdout"],
                        choices=["dev", "holdout"])
    parser.add_argument("--port", type=int, default=8080)
    parser.add_argument("--observed", action="store_true", help="supply measured outputs for the business cases")
    args = parser.parse_args()
    run(args.out, args.groups, args.port, args.observed)
