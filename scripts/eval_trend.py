#!/usr/bin/env python3
"""把多次评测报告汇总成「均值 + 波动范围」，量化 7B 的采样抖动。

只读项目根目录的 eval-report-*.json，不调模型、不改服务。
用法: python eval_trend.py [--last 3]

为什么需要：本地 7B 同一份 diff 每轮报出的意见不同，单次 recall 可以在
0.125 与 0.625 之间跳。拿一轮的数判断「这个改动有没有效」必然误判。
"""
import argparse
import glob
import json
import statistics


def load(path):
    try:
        with open(path, encoding="utf-8") as f:
            d = json.load(f)
        return d if "cases" in d else None
    except Exception:
        return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--last", type=int, default=3, help="只看最近 N 轮")
    args = ap.parse_args()

    files = sorted(glob.glob("eval-report-*.json"))[-args.last:]
    reports = [(f, load(f)) for f in files]
    reports = [(f, d) for f, d in reports if d]
    if not reports:
        print("没有可用的 eval-report-*.json")
        return

    names = []
    for _, d in reports:
        for c in d["cases"]:
            if c["case"] not in names:
                names.append(c["case"])

    print(f"=== 最近 {len(reports)} 轮，逐个用例命中数 ===")
    print(f"{'时间(UTC)':<21}" + "".join(f"{n:<22}" for n in names) + "总召回  精度   耗时")
    for _, d in reports:
        ts = d.get("timestamp", "")[:19].replace("T", " ")
        by = {c["case"]: c for c in d["cases"]}
        row = f"{ts:<21}"
        for n in names:
            c = by.get(n)
            row += f"{str(c['hits']) + '/' + str(c['expectedCount']) if c else '-':<22}"
        row += (f"{d.get('recall', 0):.3f}   {d.get('precision', 0):.3f}   "
                f"{d.get('totalElapsedSec', '?')}s")
        print(row)

    print("\n=== 每个用例的稳定性（同一份题跑多轮）===")
    for n in names:
        vals, fps = [], []
        for _, d in reports:
            c = next((x for x in d["cases"] if x["case"] == n), None)
            if c and c["expectedCount"]:
                vals.append(c["hits"] / c["expectedCount"])
                fps.append(c["falsePositives"])
        if len(vals) < 2:
            continue
        spread = max(vals) - min(vals)
        flag = "  <== 波动大，别拿一轮下结论" if spread >= 0.2 else ""
        print(f"{n:<24} 轮次={len(vals)}  均值={statistics.mean(vals):.3f}  "
              f"范围={min(vals):.3f}~{max(vals):.3f}  极差={spread:.3f}  "
              f"误报合计={sum(fps)}{flag}")

    print("\n=== 整体 ===")
    rec = [d.get("recall", 0) for _, d in reports]
    pre = [d.get("precision", 0) for _, d in reports]
    print(f"召回 均值={statistics.mean(rec):.3f}  范围={min(rec):.3f}~{max(rec):.3f}  "
          f"极差={max(rec) - min(rec):.3f}")
    print(f"精度 均值={statistics.mean(pre):.3f}  范围={min(pre):.3f}~{max(pre):.3f}  "
          f"极差={max(pre) - min(pre):.3f}")


if __name__ == "__main__":
    main()
