"""Compare repeat runs only when inputs, controls, model settings and scoring agree."""
from collections import Counter
import json

from summarize import HERE, cohort_summary, make_packet, read, score_recall


def load_run(name):
    report = read(HERE / f"{name}-report.json")
    evidence = read(HERE / f"{name}-judgments.json")
    inventory = read(HERE / "inventory.json")
    oracle = read(HERE / "oracle.json")
    packet = make_packet(report)
    score_recall(packet, evidence["labels"], inventory, evidence["links"])
    settings = {key: report[key] for key in (
        "caseSetVersion", "scoringVersion", "model", "temperature", "requestOptions")}
    if any(not case["tokenUsage"]["calls"] for case in report["cases"]):
        raise ValueError("Every case requires a live model call")
    rows = {}
    for split in ("holdout", "diagnostic", "all"):
        summary = cohort_summary(report, evidence, inventory, oracle, split)
        sections = Counter()
        sources = Counter()
        for case in report["cases"]:
            if split != "all" and oracle[case["case"]]["split"] != split:
                continue
            for score in case["itemScores"]:
                item = score["item"]
                if item["section"] != "×":
                    sections[item["section"]] += 1
                    sources[item["source"]] += 1
        rows[split] = {
            **summary,
            "visibleBySection": dict(sections),
            "visibleBySource": dict(sources),
        }
    return settings, rows


def main():
    previous, before = load_run("retest")
    current, after = load_run("final")
    if previous != current:
        raise ValueError("Input set, model options or scoring differ")
    print(json.dumps({"settings": current, "retest": before, "final": after},
                     indent=2, ensure_ascii=False))


if __name__ == "__main__":
    main()
