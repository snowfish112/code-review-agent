"""Recompute the location and semantic results of the frozen Defects4J cohort."""
import argparse
import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1] / "scripts"))
from semantic_eval import digest, make_packet, read, score_packet, score_recall


def cohort_summary(report, evidence, frozen, oracle, cohort):
    selected = [case for case in report["cases"]
                if cohort == "all" or oracle[case["case"]]["split"] == cohort]
    packet = make_packet({"cases": selected})
    item_ids = {item["id"] for item in packet["items"]}
    inspected = set(packet["cases"])
    inspection = {**frozen["inspection"], "caseSetId": digest(packet["cases"]),
                  "inspections": [case for case in frozen["inspection"]["inspections"]
                                  if case["case"] in inspected]}
    cohort_frozen = {"inspection": inspection, "inventoryId": digest(inspection)}
    labels = {**evidence["labels"], "packetId": packet["packetId"],
              "judgments": [label for label in evidence["labels"]["judgments"] if label["id"] in item_ids]}
    links = {**evidence["links"], "packetId": packet["packetId"],
             "inventoryId": cohort_frozen["inventoryId"],
             "matches": [match for match in evidence["links"]["matches"] if match["opinionId"] in item_ids]}
    controls = [case for case in selected if case["expectedCount"] == 0]
    outcomes = {label["id"]: label["outcome"] for label in labels["judgments"]}
    incorrect_on_controls = {item["case"] for item in packet["items"]
                             if outcomes.get(item["id"]) == "incorrect" and not oracle[item["case"]]["finding"]}
    return {
        "cases": len(selected),
        "strictHits": sum(case["hits"] for case in selected),
        "knownDefects": sum(case["expectedCount"] for case in selected),
        "rejected": sum(case["rejectedCount"] for case in selected),
        "affectedFixedControls": len(incorrect_on_controls),
        "fixedControls": len(controls),
        "content": score_packet(packet, labels)["overall"],
        "knownDefectRecall": score_recall(packet, labels, cohort_frozen, links),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report")
    parser.add_argument("judgments")
    args = parser.parse_args()
    report = read(args.report)
    evidence = read(args.judgments)
    frozen = read(HERE / "inventory.json")
    oracle = read(HERE / "oracle.json")
    packet = make_packet(report)
    score_recall(packet, evidence["labels"], frozen, evidence["links"])
    print(json.dumps({cohort: cohort_summary(report, evidence, frozen, oracle, cohort)
                      for cohort in ("all", "diagnostic", "holdout")}, indent=2))


if __name__ == "__main__":
    main()
