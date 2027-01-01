#!/usr/bin/env python3
"""Repeat the Phase 10 Linux acceptance run against a fresh checkout and a NEW work directory.

Times are elapsed seconds; SHA-256 values cover exact input/output bytes. Runs the original eleven
Java gates in separate processes, then room integration, frame inventory and lint. SQLite mutation is
restricted to disposable synthetic databases. The real catalog is read by StagePreloadRegression
with mode=ro&immutable=1. The coverage report is not a Windows, proprietary client or CI claim.
"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
TESTS = ROOT / "server-source" / "src" / "test" / "java"
LEGACY_NAV = "605ba091c6b6e81751f8567df968850cf683dc4b686a783b21eb4856883fd079"
FULL_NAV = "638b1c3904d872bcf20914b2cfbfed10e78da201521a1118fd6947f83913d702"


def digest(file):
    with file.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def arguments():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--resource", required=True, type=Path, help="Installed static Resource directory"
    )
    parser.add_argument(
        "--catalog", required=True, type=Path, help="Offline static catalog (SQLite)"
    )
    parser.add_argument(
        "--legacy-nav", required=True, type=Path, help="Unmodified 3-map P9 fixture"
    )
    parser.add_argument(
        "--nav", required=True, type=Path, help="Owner's full 23-map navigation export"
    )
    parser.add_argument(
        "--output", required=True, type=Path, help="Must not exist, outside both trees"
    )
    args = parser.parse_args()
    for key in ("resource", "catalog", "legacy_nav", "nav"):
        setattr(args, key, getattr(args, key).resolve(strict=True))
    if not (args.resource / "Common/Script/Formula").is_dir() or not args.catalog.is_file():
        parser.error("Expected a Resource directory and an existing static SQLite catalog")
    if digest(args.legacy_nav) != LEGACY_NAV or digest(args.nav) != FULL_NAV:
        parser.error(
            "Navigation fixture mismatch; do not substitute the full export for the P9 fixture"
        )
    args.output = args.output.resolve()
    protected = (
        ROOT,
        args.catalog.parent,
        args.resource.parent,
        args.nav.parent,
        args.legacy_nav.parent,
    )
    if any(args.output.is_relative_to(parent) for parent in protected):
        parser.error("Choose a separate scratch directory")
    args.output.mkdir(parents=True)
    return args


def environment(output):
    private = output / "temporary"
    private.mkdir()
    result = os.environ.copy()
    result["TMPDIR"] = str(private)
    result["PYTHONDONTWRITEBYTECODE"] = "1"
    result["JAVA_TOOL_OPTIONS"] = (
        f'-Xmx512m -XX:ActiveProcessorCount=3 "-Djava.io.tmpdir={private}"'
    )
    return result


def record_output(text):
    # Whitelist summaries only: console paths, system properties and local events stay in scratch.
    allowed = (
        "clients",
        "layoutCases",
        "offlineOnlyAssertions",
        "httpReadOnlyAssertions",
        "assertions",
        "sectors",
        "maps",
    )
    selected = []
    for line in text.splitlines():
        if not line.startswith("{"):
            continue
        try:
            row = json.loads(line)
        except json.JSONDecodeError:
            continue
        if isinstance(row, dict) and any(key in row for key in allowed):
            selected.append(row)
    return selected


class Gate:
    def __init__(self, options):
        self.options = options
        self.output = options.output
        self.env = environment(self.output)
        self.classes = self.output / "tests"
        self.classes.mkdir()
        self.build = self.output / "build"
        self.cp = os.pathsep.join(
            map(str, [self.classes, self.build / "server.jar", ROOT / "app/lib/*"])
        )
        self.report = {"navigation": {"P9": LEGACY_NAV, "P10": FULL_NAV}, "steps": []}

    def execute(self, name, command, group="build"):
        print("Running", name, flush=True)
        log = self.output / (name + ".log")
        started = time.monotonic()
        with log.open("xb") as stream:
            status = subprocess.run(
                list(map(str, command)),
                cwd=ROOT,
                env=self.env,
                stdout=stream,
                stderr=subprocess.STDOUT,
                timeout=300,
                check=False,
            )
        step = {
            "name": name,
            "group": group,
            "exit": status.returncode,
            "elapsed_s": round(time.monotonic() - started, 6),
            "log_sha256": digest(log),
            "observed": record_output(log.read_text(encoding="utf-8", errors="replace")),
        }
        self.report["steps"].append(step)
        self.write_report()
        if status.returncode:
            raise SystemExit(f"{name} exited {status.returncode}; inspect {log}")

    def write_report(self):
        target = self.output / "server_gate.json"
        target.write_text(
            json.dumps(self.report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
        )

    def build_all(self):
        self.execute(
            "RecoveryRegression",
            [
                sys.executable,
                "server-source/test.py",
                "--skip-probes",
                "--build-dir",
                self.build,
                "--resource-root",
                self.options.resource,
            ],
            "original",
        )
        options = [
            "javac",
            "--release",
            "21",
            "-encoding",
            "UTF-8",
            "-cp",
            self.cp,
            "-d",
            self.classes,
        ]
        sources = sorted(TESTS.rglob("*.java"))
        original = [path for path in sources if not path.name.startswith("Phase10")]
        additions = [path for path in sources if path.name.startswith("Phase10")]
        self.execute("compile-original", [*options, *original])
        self.execute("compile-phase10", [*options, "-Xlint:all", "-Werror", *additions])

    def java(self, name, *arguments, group="original", entrypoint=None):
        self.execute(
            name,
            [
                "java",
                "-ea",
                f"-Djfzr.p9.r2.nav={self.options.legacy_nav}",
                f"-Djfzr.p9.r2.sdb={self.options.resource}",
                "-cp",
                self.cp,
                entrypoint or name,
                *arguments,
            ],
            group,
        )

    def original_tests(self):
        self.java("org.jfzr.net.Phase4TransportRegression")
        self.java("org.jfzr.net.Phase4PersistenceRegression", self.env["TMPDIR"])
        self.java("Phase8PlayabilityRegression")
        self.java("PhysicsAuthorityRegressionTest")
        self.java("Phase9EndgameAndWaterRegression")
        self.java("AdminControlPlaneRegression")
        self.java("LiveGmAndBanRegression")
        self.java("FairPlayValidatorRegression", self.options.resource)
        self.java("PrivateServerLoadTest")
        self.java("StagePreloadRegression", self.options.catalog)

    def geometry(self):
        self.java("Phase10GeometryLegacyRegression", "legacy", group="room", entrypoint="Phase10GeometryContracts")
        self.java("Phase10GeometrySceneRegression", "scene", group="room", entrypoint="Phase10GeometryContracts")
        self.java("Phase10GeometryLayoutRegression", "layout", group="room", entrypoint="Phase10GeometryContracts")

    def integration(self):
        self.geometry()
        self.java("Phase10FluidLiveRegression", group="room")
        self.java("Phase10WorldEntryRegression", self.options.nav, group="room")
        self.java("Phase10RoomWaterRegression", self.options.nav, group="room")
        self.java(
            "Phase10StageWaterRegression",
            self.options.nav,
            self.options.catalog,
            self.options.resource,
            group="room",
        )
        self.execute(
            "inventory",
            [
                sys.executable,
                "server-source/tools/frame_inventory.py",
                "--output-dir",
                self.output / "frames",
            ],
            "inventory",
        )
        self.execute("lint-fixtures", [sys.executable, "tools/test_readability_lint.py"], "lint")
        self.execute(
            "lint",
            [
                sys.executable,
                "tools/readability_lint.py",
                "--output",
                self.output / "READABILITY_AUDIT.json",
            ],
            "lint",
        )

    def run(self):
        self.build_all()
        self.original_tests()
        self.integration()
        self.report["completed"] = True
        self.write_report()
        print("All eleven original suites, seven integration checks, inventory and readability passed.")


if __name__ == "__main__":
    Gate(arguments()).run()
