"""Run hand-written probes against trusted, pinned upstream source, outside the review server."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from io import BytesIO
import json
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile

from review_business import ROOT

PROBES = {
    "conversion": ("GBP 2.33 to GBP, rate 1.00000",
                   'BigMoney.parse("GBP 2.33").convertedTo(CurrencyUnit.GBP, new BigDecimal("1.00000"))'),
    "sign": ("GBP -234.56, configured negative sign '~', no grouping",
             "new MoneyFormatterBuilder().appendAmount(MoneyAmountStyle.ASCII_DECIMAL_POINT_NO_GROUPING"
             ".withNegativeSignCharacter('~')).toFormatter().print(Money.parse(\"GBP -234.56\"))"),
    "grouping": ("BHD 6345345.735, comma groups of 3, decimal point",
                 'new MoneyFormatterBuilder().appendAmount().toFormatter().print(Money.of(CurrencyUnit.getInstance("BHD"), 6345345.735d))'),
    "YearWeek": ("ISO week 2015-W53, Friday", "YearWeek.of(2015, 53).atDay(DayOfWeek.FRIDAY)"),
    "LocalDateRange": ("start 2020-01-01, period 1 year minus 1 month",
                       "LocalDateRange.of(LocalDate.of(2020,1,1), Period.of(1,-1,0))"),
    "Interval": ("start=Instant.MAX, end=Instant.MAX, contains(Instant.MAX)",
                 "Interval.of(Instant.MAX, Instant.MAX).contains(Instant.MAX)"),
}


def execute(repo, version, key):
    # Only compile the class closure of our fixed probe. Never run upstream build scripts.
    source = subprocess.check_output(["git", "-C", str(repo), "archive", "--format=zip", version, "src/main"])
    imports = ("import org.joda.money.*; import org.joda.money.format.*;" if key in ("conversion", "sign", "grouping")
               else "import org.threeten.extra.*;")
    with TemporaryDirectory() as tmp:
        with ZipFile(BytesIO(source)) as archive:
            archive.extractall(tmp)
        root = Path(tmp)
        # Compile-only annotations, irrelevant to the probed computations.
        for package, name in (("org.joda.convert", "FromString"), ("org.joda.convert", "ToString"),
                              ("org.jspecify.annotations", "Nullable"), ("org.jspecify.annotations", "NullMarked")):
            folder = root.joinpath(*package.split("."))
            folder.mkdir(parents=True, exist_ok=True)
            (folder / (name+".java")).write_text(f"package {package}; import java.lang.annotation.*;"
                "@Target({ElementType.TYPE_USE,ElementType.METHOD,ElementType.CONSTRUCTOR,ElementType.PACKAGE})"
                f"public @interface {name} {{}}", encoding="utf8")
        (root/"Probe.java").write_text(imports + """
            import java.math.*; import java.time.*;
            class Probe {
                public static void main(String[] args) {
                    try { System.out.println(""" + PROBES[key][1] + """); }
                    catch (RuntimeException e) { System.out.println(e.getClass().getSimpleName()); }
                }
            }""", encoding="utf8")
        cp = os.pathsep.join([".", "src/main/java", "src/main/resources"])
        jdk = Path(os.environ["JAVA_HOME"]) / "bin"
        subprocess.run([str(jdk/"javac"), "-proc:none", "-encoding", "UTF-8", "-cp", cp,
                        "-d", ".", "Probe.java"], cwd=root, check=True, timeout=100)
        return subprocess.check_output([str(jdk/"java"), "-cp", cp, "Probe"], cwd=root, timeout=30).decode().strip()


def pair(c):
    key = c["id"]
    repo = args.money if c["group"] == "dev" else args.extra
    result = {"input": PROBES[key][0]}
    for side in ("buggy", "fixed"):
        result[side] = execute(repo, c[side], key)
        print(key, side, result[side], flush=True)
    return key, result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("money", type=Path)
    parser.add_argument("extra", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    with ThreadPoolExecutor(2) as pool:
        results = dict(pool.map(pair, [c for c in json.loads((ROOT/"cases.json").read_bytes()) if c["id"] in PROBES]))
    with args.output.open("x", encoding="utf8", newline="\n") as out:
        print(json.dumps(results, indent=2), file=out)
