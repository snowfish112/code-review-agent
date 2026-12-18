"""Export blinded evaluation packets and aggregate independent judgments."""
import argparse
import hashlib
import json
from pathlib import Path

OUTCOMES = {"correct", "incorrect", "insufficient_context"}


def digest(value):
    encoded = json.dumps(value, sort_keys=True, ensure_ascii=False).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


def read(path):
    return json.loads(Path(path).read_text(encoding="utf-8-sig"))


def write_new(path, value):
    with Path(path).open("x", encoding="utf-8") as stream:
        json.dump(value, stream, ensure_ascii=False, indent=2)
        stream.write("\n")


def make_packet(report):
    cases = {}
    items = []
    for case in report["cases"]:
        name = case["case"]
        if name in cases or not case.get("diff") or not case.get("source"):
            raise ValueError("Use a new external evaluation report with diff and provenance for every case.")
        cases[name] = {"diff": case["diff"], "source": case["source"]}
        for index, score in enumerate(case["itemScores"]):
            item = score["item"]
            if item["section"] == chr(0x00d7):
                continue
            # Hide the automated verification section, score, and source of the opinion.
            text = item["text"].removesuffix(" | 来源:确定性直报")
            if item["section"] == chr(0x25b3):
                text = text.rsplit("   -- ", 1)[0]
            items.append({"id": digest([name, index, text]), "case": name, "opinion": text})
    body = {"cases": cases, "items": sorted(items, key=lambda item: item["id"])}
    return {"packetId": digest(body), **body}


def score_packet(packet, labels):
    body = {"cases": packet["cases"], "items": packet["items"]}
    if packet["packetId"] != digest(body) or labels["packetId"] != packet["packetId"]:
        raise ValueError("Packet or judgment file does not match the original export.")
    if not isinstance(labels.get("reviewer"), str) or not labels["reviewer"].strip():
        raise ValueError("A reviewer identifier is required.")
    expected = {item["id"] for item in packet["items"]}
    judgments = {}
    for label in labels["judgments"]:
        item_id = label["id"]
        if item_id not in expected or item_id in judgments or label["outcome"] not in OUTCOMES:
            raise ValueError(f"Unexpected ID, duplicate judgment, or invalid outcome: {item_id}")
        if not isinstance(label.get("reason"), str) or not label["reason"].strip():
            raise ValueError(f"Judgment requires a reason: {item_id}")
        judgments[item_id] = label["outcome"]

    def tally(items):
        counts = {outcome: 0 for outcome in sorted(OUTCOMES)}
        for item in items:
            if item["id"] in judgments:
                counts[judgments[item["id"]]] += 1
        labeled = sum(counts.values())
        decidable = counts["correct"] + counts["incorrect"]
        return {
            **counts,
            "unlabeled": len(items) - labeled,
            "coverage": labeled / len(items) if items else None,
            "contentAccuracy": counts["correct"] / decidable if decidable else None,
        }

    by_repository = {}
    for case in packet["cases"].values():
        by_repository.setdefault(case["source"]["repository"], [])
    for item in packet["items"]:
        repository = packet["cases"][item["case"]]["source"]["repository"]
        by_repository[repository].append(item)
    return {"packetId": packet["packetId"], "reviewer": labels["reviewer"],
            "overall": tally(packet["items"]),
            "repositories": {repo: tally(items) for repo, items in by_repository.items()}}


def inventory_cases(manifest):
    cases = {}
    for case in manifest:
        name = case["name"]
        if name in cases:
            raise ValueError(f"Duplicate case: {name}")
        cases[name] = {"diff": case["diff"], "source": {
            key: case[key] for key in ("repository", "baseCommit", "headCommit")
        }}
    return cases


def freeze_inventory(cases, inspection):
    if inspection["caseSetId"] != digest(cases) or not inspection["reviewer"].strip():
        raise ValueError("An inspection must identify its reviewer and original case set.")
    seen = set()
    defect_ids = set()
    for case in inspection["inspections"]:
        name = case["case"]
        if name not in cases or name in seen:
            raise ValueError(f"Unknown or duplicate inspected case: {name}")
        seen.add(name)
        for defect in case["defects"]:
            if (not defect["id"].strip() or defect["id"] in defect_ids
                    or any(not defect[key].strip() for key in ("location", "finding", "evidence"))):
                raise ValueError(f"Defect IDs must be unique and each defect needs location, finding and evidence: {name}")
            defect_ids.add(defect["id"])
    if not seen:
        raise ValueError("At least one case must be independently inspected.")
    return {"inventoryId": digest(inspection), "inspection": inspection}


def score_recall(packet, labels, frozen, links):
    score_packet(packet, labels)
    inspection = frozen["inspection"]
    if (freeze_inventory(packet["cases"], inspection) != frozen
            or links["inventoryId"] != frozen["inventoryId"] or links["packetId"] != packet["packetId"]
            or not links["reviewer"].strip()):
        raise ValueError("Recall links need a reviewer and the original frozen inventory and packet.")
    items = {item["id"]: item["case"] for item in packet["items"]}
    correctness = {label["id"]: label["outcome"] for label in labels["judgments"]}
    defects = {defect["id"]: case["case"] for case in inspection["inspections"]
               for defect in case["defects"]}
    inspected = {case["case"] for case in inspection["inspections"]}
    if any(case in inspected and item_id not in correctness for item_id, case in items.items()):
        raise ValueError("Judge every opinion in inspected cases before scoring recall.")
    resolved = set()
    for match in links["matches"]:
        defect_id, item_id = match["defectId"], match["opinionId"]
        if (defect_id not in defects or defect_id in resolved or items.get(item_id) != defects[defect_id]
                or correctness.get(item_id) != "correct" or not match["reason"].strip()):
            raise ValueError(f"Invalid or unsubstantiated match: {defect_id}")
        resolved.add(defect_id)
    return {"inventoryId": frozen["inventoryId"], "inspectedCases": len(inspection["inspections"]),
            "totalCases": len(packet["cases"]), "knownDefects": len(defects), "found": len(resolved),
            "missed": sorted(defects.keys() - resolved),
            "semanticRecall": len(resolved) / len(defects) if defects else None}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    export = commands.add_parser("export")
    export.add_argument("report")
    export.add_argument("packet")
    export.add_argument("labels")
    score = commands.add_parser("score")
    score.add_argument("packet")
    score.add_argument("labels")
    inventory = commands.add_parser("inventory")
    inventory.add_argument("manifest")
    inventory.add_argument("packet")
    inventory.add_argument("inspection")
    freeze = commands.add_parser("freeze")
    freeze.add_argument("packet")
    freeze.add_argument("inspection")
    freeze.add_argument("frozen")
    recall = commands.add_parser("recall")
    for argument in ("packet", "labels", "frozen", "links"):
        recall.add_argument(argument)
    args = parser.parse_args()
    try:
        if args.command == "export":
            packet = make_packet(read(args.report))
            if Path(args.packet).resolve() == Path(args.labels).resolve():
                raise ValueError("Packet and labels need separate output paths.")
            if Path(args.packet).exists() or Path(args.labels).exists():
                raise ValueError("Packet and labels output paths must both be new.")
            write_new(args.packet, packet)
            write_new(args.labels, {"packetId": packet["packetId"], "reviewer": "", "judgments": []})
        elif args.command == "score":
            print(json.dumps(score_packet(read(args.packet), read(args.labels)), indent=2, ensure_ascii=True))
        elif args.command == "inventory":
            cases = inventory_cases(read(args.manifest))
            if (Path(args.packet).resolve() == Path(args.inspection).resolve()
                    or Path(args.packet).exists() or Path(args.inspection).exists()):
                raise ValueError("Case packet and inspection need separate new output paths.")
            write_new(args.packet, cases)
            write_new(args.inspection, {"caseSetId": digest(cases), "reviewer": "", "inspections": []})
        elif args.command == "freeze":
            write_new(args.frozen, freeze_inventory(read(args.packet), read(args.inspection)))
        else:
            result = score_recall(read(args.packet), read(args.labels), read(args.frozen), read(args.links))
            print(json.dumps(result, indent=2, ensure_ascii=True))
    except (ValueError, KeyError, OSError, TypeError) as error:
        parser.exit(2, f"{error}\n")


if __name__ == "__main__":
    main()
