"""Prepare an external smoke benchmark from two pinned upstream fixes."""
import argparse
import difflib
import json
from pathlib import Path
from urllib.request import urlopen

FIXES = (
    ("commons-io-null-index", "apache/commons-io",
     "bcf8fbbc36eba7dabfbeb88af920f0dfcc6de355", "87ef9556055b6b4f970f89deac4e0592eb569de1",
     "src/main/java/org/apache/commons/io/IOCase.java", "checkIndexOf"),
    ("commons-lang-null-stop", "apache/commons-lang",
     "677e57f56bfae93af520637d47a615013c930266", "db1352609787ccdbb2e34be9e7d2e647eacc91cc",
     "src/main/java/org/apache/commons/lang3/time/StopWatch.java", "getStopTime"),
)


def source_at(repo, revision, file):
    with urlopen(f"https://raw.githubusercontent.com/{repo}/{revision}/{file}", timeout=20) as response:
        return response.read().decode("utf-8").splitlines(keepends=True)


def make_case(case):
    name, repo, fixed, buggy, file, method = case
    reverse = "".join(difflib.unified_diff(source_at(repo, fixed, file), source_at(repo, buggy, file),
                                          f"a/{file}", f"b/{file}", n=16))
    if not reverse:
        raise ValueError(f"No patch for {name}")
    return {"name": name, "repository": f"https://github.com/{repo}", "baseCommit": fixed,
            "headCommit": buggy, "diff": f"diff --git a/{file} b/{file}\n{reverse}",
            "expectations": [{"ruleId": "R2", "file": file, "method": method}]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    cases = [make_case(case) for case in FIXES]
    with args.output.open("x", encoding="utf-8") as output:
        json.dump(cases, output, indent=2)
        output.write("\n")


if __name__ == "__main__":
    main()
