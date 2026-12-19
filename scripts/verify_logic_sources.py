"""Match each business patch to the pinned Java methods in two local upstream clones."""
import argparse
import json
from pathlib import Path
import re
import subprocess

from review_business import ROOT


def git(repo, *args):
    return subprocess.check_output(["git", "-C", str(repo), *args]).decode().replace("\r\n", "\n")


def verify(case, repo):
    fixed, buggy = case["fixed"], case["buggy"]
    if git(repo, "rev-parse", fixed + "^").strip() != buggy:
        raise ValueError("wrong parent " + fixed)
    for side in ("regression", "control"):
        lines = case[side].splitlines()
        path = lines[1].removeprefix("--- a/")
        if not path.startswith("src/main/java/") or lines[2] != "+++ b/" + path:
            raise ValueError(path)
        hunk = re.fullmatch(r"@@ -(\d+),(\d+) \+(\d+),(\d+) @@", lines[3])
        start, length, end, size = map(int, hunk.groups())
        base, head = (fixed, buggy) if side == "regression" else (buggy, fixed)
        for rev, prefix, offset, count in ((base, "-", start, length), (head, "+", end, size)):
            source = git(repo, "show", f"{rev}:{path}").splitlines()
            expected = source[offset-1:offset-1+count]
            if [line[1:] for line in lines[4:] if line.startswith((prefix, " "))] != expected:
                raise ValueError((path, rev, side))
    tests = git(repo, "grep", "-F", "-e", "test_", "-e", "provider_", fixed, "--", "src/test/java")
    if not all(test in tests for test in case["oracle"].split(":")[0].split(" / ")):
        raise ValueError("missing test evidence " + fixed)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("money", type=Path)
    parser.add_argument("extra", type=Path)
    args = parser.parse_args()
    for case in json.loads((ROOT / "cases.json").read_bytes()):
        if case["group"] != "legacy":
            verify(case, args.money if case["group"] == "dev" else args.extra)
            print("verified", case["id"])
