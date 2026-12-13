#!/usr/bin/env python3
"""One-command Phase 10 economy validation: real static data, native Lua, Java and exact audit."""

from pathlib import Path
import argparse
import csv
import json
import os
import re
import shutil
import subprocess
import tempfile

from p10_economy_catalog import (
    SCRIPT_NAMES,
    check_output_path,
    export_catalog,
    file_hash,
)
from p10_economy_verify import crosscheck, read_results

REPOSITORY = Path(__file__).resolve().parents[1]
JAVA_ROOT = REPOSITORY / "server-source/src/main/java"
TEST_ROOT = REPOSITORY / "server-source/src/test/java"
PRIMARY_MAIN = "org.jfzr.balance.equilibrium.EconomyWorkbench"


def capture(command, cwd=None):
    return subprocess.run(command, cwd=cwd, text=True, capture_output=True, check=True, timeout=120)


def compile_java(javac, classes):
    balance = JAVA_ROOT / "org/jfzr/balance"
    sources = sorted((balance / "equilibrium").glob("*.java"))
    sources.extend(
        [
            balance / "SoloEconomy.java",
            JAVA_ROOT / "org/jfzr/economy/SalvageFormulas.java",
            TEST_ROOT / "Phase10EconomyRegression.java",
        ]
    )
    capture(
        [javac, "--release", "21", "-Xlint:all", "-Werror", "-d", str(classes), *map(str, sources)]
    )


def snapshot(database):
    fingerprints = {}
    for suffix in ("", "-wal", "-shm"):
        path = database.with_name(database.name + suffix)
        if path.exists():
            stat = path.stat()
            fingerprints[suffix] = (stat.st_size, stat.st_mtime_ns, stat.st_ctime_ns)
    return fingerprints


def assert_lua_matches(resource):
    package = REPOSITORY / "resource-minimal/Common/Script/Formula"
    runtime = resource / "Common/Script/Formula"
    for name in SCRIPT_NAMES:
        expected = (package / name).read_bytes().replace(b"\r\n", b"\n")
        actual = (runtime / name).read_bytes().replace(b"\r\n", b"\n")
        if actual != expected:
            raise ValueError(f"{name}: runtime and tracked Lua differ beyond line endings")


def options():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--database", type=Path, required=True)
    parser.add_argument("--resource", type=Path, required=True)
    parser.add_argument("--lua", type=Path, required=True, help="Path to Lua 5.1 executable")
    parser.add_argument("--java", default="java")
    parser.add_argument("--javac", default="javac")
    parser.add_argument("--config", type=Path, default=REPOSITORY / "config.properties")
    parser.add_argument("--work-dir", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--no-charts", action="store_true", help="Use standard-library-only Python")
    return parser.parse_args()


def manifest_report(classes, args, catalog, raw_results, immutable):
    classpath = [args.java, "-Xmx384m", "-cp", str(classes)]
    resource = str(args.resource)
    tests = capture(
        [*classpath, "Phase10EconomyRegression", resource, str(catalog / "lua_quotes.tsv")]
    )
    checked = re.fullmatch(
        r"PASS assertions=(\d+) lua_rows=(\d+) bounded_random_cases=(\d+)\n", tests.stdout
    )
    if checked is None:
        raise RuntimeError(f"Regression did not report a clear PASS: {tests.stdout}")
    capture([*classpath, PRIMARY_MAIN, str(catalog), str(args.config), str(raw_results)])
    results = read_results(raw_results / "results.tsv")
    checks = crosscheck(raw_results, results)
    report = {
        "schema": 1,
        "baselineProfileSha256": file_hash(args.config),
        "java": capture([args.java, "-version"]).stderr.splitlines()[0],
        "javac": capture([args.javac, "-version"]).stdout.strip(),
        "javaRelease": 21,
        "tests": {
            "assertions": int(checked[1]),
            "actualLuaRows": int(checked[2]),
            "boundedRandomLpCases": int(checked[3]),
            "success": True,
        },
        "catalogDatabaseWalShmMetadataUnchanged": immutable,
        "stageRouteSha256": file_hash(catalog / "route.tsv"),
        "inputs": json.loads((catalog / "catalog.json").read_text(encoding="utf-8")),
        "verification": checks,
        "results": results,
    }
    return report


def write_json(report, path):
    with path.open("x", encoding="utf-8") as target:
        json.dump(report, target, indent=2, allow_nan=False)
        target.write("\n")


def write_laws(source, destination):
    for index in range(4):
        for label in ("attempts", "gold", "states"):
            name = f"{label}_{index}"
            with (source / f"{name}.tsv").open(newline="", encoding="utf-8") as input_file:
                with (destination / f"{name}.csv").open(
                    "x", newline="", encoding="utf-8"
                ) as output:
                    writer = csv.writer(output, lineterminator="\n")
                    writer.writerows(csv.reader(input_file, delimiter="\t"))


def write_artifact(args, working):
    catalog = working / "catalog"
    data = working / "java-result"
    classes = working / "classes"
    staged = working / "staged"
    classes.mkdir()
    staged.mkdir()
    before = snapshot(args.database)
    export_args = argparse.Namespace(
        config=args.config,
        resource=args.resource,
        database=args.database,
        lua=args.lua,
        output=catalog,
    )
    assert_lua_matches(args.resource)
    export_catalog(export_args)
    compile_java(args.javac, classes)
    report = manifest_report(classes, args, catalog, data, before == snapshot(args.database))
    if before != snapshot(args.database) or not report["catalogDatabaseWalShmMetadataUnchanged"]:
        raise RuntimeError("Runtime DB/WAL/SHM metadata changed during this reproducibility run")
    write_json(report, staged / "economy_benchmark.json")
    laws = staged / "distributions"
    laws.mkdir()
    write_laws(data, laws)
    shutil.copyfile(data / "linear.tsv", staged / "economy_lp_certificate.tsv")
    shutil.copyfile(catalog / "route.tsv", staged / "economy_route.tsv")
    if not args.no_charts:
        os.environ.setdefault("MPLCONFIGDIR", str(working / "matplotlib"))
        from p10_economy_charts import build_charts

        build_charts(data, catalog, report["results"], staged)
    for output in staged.iterdir():
        target = args.output / output.name
        if target.exists() or target.is_symlink():
            raise FileExistsError(f"Refusing to replace {target}")
    args.output.mkdir(parents=True, exist_ok=True)
    for output in staged.iterdir():
        target = args.output / output.name
        if output.is_dir():
            shutil.copytree(output, target)
        else:
            with output.open("rb") as source, target.open("xb") as destination:
                shutil.copyfileobj(source, destination)
    return report


def main():
    args = options()
    check_output_path(args.work_dir, args.database, args.resource)
    check_output_path(args.output, args.database, args.resource)
    args.work_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="economy-audit-", dir=args.work_dir) as temporary:
        report = write_artifact(args, Path(temporary))
    primary = report["results"]["SUMMARY"][0]
    print(
        f"PASS: {primary['completed']:,} controlled and {primary['independentCompleted']:,} independent careers"
    )


if __name__ == "__main__":
    main()
