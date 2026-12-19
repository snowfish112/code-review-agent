"""Recompute pair-level recall and per-comment correctness from adjudicated reviews."""
from collections import Counter
import hashlib
import json
from pathlib import Path
from review_business import ROOT

MODES = ("RULES", "AI", "HYBRID")

SIDES = ("regression", "control")


def require(ok, message):
    if not ok:
        raise ValueError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def score(name, groups):
    raw = (ROOT / "cases.json").read_bytes()
    cases = {c["id"]: c for c in json.loads(raw) if c["group"] in groups}
    labels = json.loads((ROOT / (name + "-labels.json")).read_bytes())
    observations = (ROOT / (name + ".jsonl")).read_bytes()
    require(labels["run"] == digest(observations), "labels belong to a different run")
    probes = (ROOT / "probes.json").read_bytes()
    measured = json.loads(probes)
    rows = {}
    needed = set()
    for line in observations.splitlines():
        row = json.loads(line)
        ident, side, mode = row["id"], row["side"], row["mode"]
        key = (ident, side, mode)
        require(key not in rows and row["sha256"] == digest(raw), key)
        observed = name in ("observed", "checked", "release")
        if observed:
            require(row["probes"] == digest(probes), key)
            if row["decision"] == "REVIEW":
                record = measured[ident]
                old, new = ("fixed", "buggy") if side == "regression" else ("buggy", "fixed")
                candidate = row["candidate"]
                require(candidate["input"] == record["input"] and candidate["actual"] == record[new]
                        and candidate["expected"] == record[old], key)
                require(candidate["preferred"] == ("A" if record[old] < record[new] else "B"), key)
        calls = 0 if row["decision"] in ("COVERED", "RULES_ONLY", "UNCHANGED") else 1
        if name == "checked" and mode == "HYBRID" and (row["candidate"] or {}).get("issue"):
            calls += 1
            if row["decision"] == "REVIEW":
                require({row["candidate"]["preferred"], row["candidate"]["swappedPreferred"]} == {"A", "B"}, key)
        require(row["calls"] == calls, key)
        require((mode == "RULES") == (row["decision"] == "RULES_ONLY"), key)
        require(mode != "AI" or (not row["rules"] and row["calls"] == 1), key)
        require(row["decision"] in ("RULES_ONLY", "COVERED", "CLEAR", "REVIEW", "INVALID", "UNGROUNDED", "UNCERTAIN", "UNCHANGED"), key)
        require(row["decision"] != "COVERED" or (mode == "HYBRID" and row["rules"]), key)
        findings = ["rule" + str(i) for i in range(len(row["rules"]))]
        if row["decision"] == "REVIEW":
            require(row["candidate"]["issue"] is True, key)
            findings.append("model")
        verdicts = []
        for source in findings:
            k = "/".join((*key, source))
            needed.add(k)
            verdict, why = labels["items"][k]
            require(verdict in ("hit", "wrong", "other", "unknown") and why.strip(), k)
            require(side == "regression" or verdict != "hit", k)
            verdicts.append(verdict)
        rows[key] = (row, verdicts)
    require(needed == labels["items"].keys(), "extra labels")
    require(set(rows) == {(i, s, m) for i in cases for s in SIDES for m in MODES}, "missing or extra observations")
    for i in cases:
        for side in SIDES:
            require(rows[i, side, "RULES"][0]["rules"] == rows[i, side, "HYBRID"][0]["rules"], (i, side))

    def summary(ids):
        result = {}
        for mode in MODES:
            selected = [rows[i, side, mode] for i in ids for side in SIDES]
            counts = Counter(label for _, vs in selected for label in vs)
            correct = counts["hit"] + counts["other"]
            judged = correct + counts["wrong"]
            hits = [i for i in ids if "hit" in rows[i, "regression", mode][1]]
            controls = [i for i in ids if "wrong" in rows[i, "control", mode][1]]
            result[mode] = dict(pairs=len(ids), hits=hits, missed=[i for i in ids if i not in hits],
                recall=len(hits)/len(ids), correct=correct, judged=judged,
                accuracy=correct/judged if judged else None, wrong=counts["wrong"],
                unknown=counts["unknown"], falsePositiveControls=controls,
                calls=sum(r["calls"] for r, _ in selected), wallMs=sum(r["wallMs"] for r, _ in selected),
                tokens=sum(r["promptTokens"]+r["completionTokens"] for r, _ in selected),
                decisions=dict(Counter(r["decision"] for r, _ in selected)))
        result["additional"] = sorted(set(result["HYBRID"]["hits"]) - set(result["RULES"]["hits"]))
        result["lost"] = sorted(set(result["RULES"]["hits"]) - set(result["HYBRID"]["hits"]))
        return result

    subsets = {"all": groups, "business": ["dev", "holdout"], **{g: [g] for g in groups}}
    if "legacy" in groups:
        subsets["repeat"] = ["dev", "legacy"]
    return {k: summary([i for i, c in cases.items() if c["group"] in gs]) for k, gs in subsets.items()}


if __name__ == "__main__":
    runs = {"baseline": ["dev", "legacy"], "pilot": ["dev", "legacy"], "final": ["dev", "legacy", "holdout"],
            "observed": ["dev", "holdout"], "checked": ["dev", "holdout"], "release": ["dev", "holdout"]}
    print(json.dumps({k: score(k, gs) for k, gs in runs.items()}, indent=2))
