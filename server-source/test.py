"""Compile, then run targeted regression checks. TCP smoke requires a private test server."""

import argparse
from pathlib import Path
import os
import subprocess
import sys

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))
import build as build_mod


def resolve_resource_root(cli_root):
    candidates = []
    if cli_root:
        candidates.append(Path(cli_root))
    env_root = os.environ.get("JFZR_RESOURCE_ROOT")
    if env_root:
        candidates.append(Path(env_root))
    if len(ROOT.parents) >= 3:
        candidates.append(ROOT.parents[2] / "Resource")
    candidates.append(ROOT.parent / "resource-minimal")
    for candidate in candidates:
        if (candidate / "Common/Script/Formula").is_dir():
            return candidate.resolve()
    raise SystemExit("Cannot find Common/Script/Formula; set JFZR_RESOURCE_ROOT or pass --resource-root")


RECOVERY = ("RecoveryRegression",)
LEGACY_SAVES = (
    "org.jfzr.contract.L124LegacySchemaCompatMatrixTest",
    "org.jfzr.contract.LegacySaveMigrationMatrixTest",
)

def compile_tests(build_dir, names):
    java = build_mod.find_java()
    if not java:
        raise SystemExit("Java 21+ runtime is required")
    javac = build_mod.find_javac()
    ecj = None if javac else build_mod.find_ecj()
    if not javac and not ecj:
        raise SystemExit("JDK 21+ javac or ECJ jar is required")

    out = build_dir / "test-classes"
    out.mkdir(parents=True, exist_ok=True)
    server_jar = build_dir / "server.jar"
    cp = os.pathsep.join([str(server_jar), build_mod.lib_classpath()])
    test_root = ROOT / "src/test/java"
    sources = [str(test_root / (name.replace(".", "/") + ".java")) for name in names]
    if javac:
        compiler = [javac]
    else:
        compiler = [java, "-Xmx512m", "-Dfile.encoding=UTF-8", "-jar", ecj, "-nowarn"]
    arguments = ["--release", "21", "-encoding", "UTF-8", "-cp", cp, "-d", str(out)]
    subprocess.run([*compiler, *arguments, *sources], check=True)

    return java, out, server_jar, cp


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--suite", choices=("recovery", "legacy-saves"), default="recovery",
                    help="Run the normal recovery smoke or isolated, two-start SQLite save migrations")
    ap.add_argument("--build-dir", default=str(ROOT / "build"))
    ap.add_argument("--resource-root", default=None)
    ap.add_argument("--skip-probes", action="store_true")
    ap.add_argument("--require-probes", action="store_true")
    args = ap.parse_args()

    os.chdir(ROOT)
    build_dir = Path(args.build_dir).resolve()
    subprocess.run([sys.executable, "build.py", "--build-dir", str(build_dir)], check=True)

    names = LEGACY_SAVES if args.suite == "legacy-saves" else RECOVERY
    java, out, server_jar, cp = compile_tests(build_dir, names)
    res_root = resolve_resource_root(args.resource_root)
    paths = [str(out), cp]
    if args.suite == "legacy-saves":
        paths.append(str(ROOT / "src/test/resources"))
    java_args = [java, "-Xmx256m", "-cp", os.pathsep.join(paths)]
    if args.suite == "legacy-saves":
        # The durability fixture accepts an optional work directory, not a resource directory.
        subprocess.run([*java_args, LEGACY_SAVES[0]], check=True, timeout=30)
        subprocess.run([*java_args, LEGACY_SAVES[1], str(res_root)], check=True, timeout=45)
        print("Legacy SQLite saves passed; expected missing-input diagnoses are listed above.")
        return
    subprocess.run([*java_args, RECOVERY[0], str(res_root)], check=True, timeout=20)

    (ROOT / "test-run").mkdir(exist_ok=True)
    has_db = (ROOT / "test-run/data/jfzr.db").is_file() or (ROOT.parent / "data/jfzr.db").is_file()
    if args.skip_probes:
        print("SKIPPED: compare_recovery.py (--skip-probes)")
    elif not has_db and not args.require_probes:
        print(
            "SKIPPED: compare_recovery.py (requires test-run/data/jfzr.db or ser/data/jfzr.db; "
            "pass --require-probes to enforce)"
        )
    else:
        subprocess.run(
            [sys.executable, "tools/compare_recovery.py", "--jar", str(server_jar)],
            check=True,
            timeout=90,
        )
    print(
        "All source recovery checks passed. "
        "See tools/protocol_smoke.py and tools/gameplay_e2e.py for live TCP checks."
    )


if __name__ == "__main__":
    main()
