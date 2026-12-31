#!/usr/bin/env python3
"""【模块职责】L124 历史存档兼容矩阵一键编译与回归执行器，串联全部 4 套测试并输出 JSON 报告。
【上游入口与下游输出】命令行或 CI 传入构建/资源/报告参数；复用 build.py 工具链，输出终端明细与结构化 JSON。
【线程模型与不变量】单进程编译至隔离目录并在单 JVM 内顺序执行；任一子套件失败或超时立即返回非零退出码。
【安全修改指南（供人类与轻量 AI 阅读）】仅做只读回归编排，不改 src/main 或存量测试；用 --report-json 与 --budget-ms 验证。
"""

import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time

TOOLS_DIR = Path(__file__).resolve().parent
SERVER_ROOT = TOOLS_DIR.parent
REPO_ROOT = SERVER_ROOT.parent
sys.path.insert(0, str(SERVER_ROOT))
import build as build_mod

DEFAULT_BUDGET_MS = 20_000
EXPECTED_SUITES = 4
L124_TEST_SOURCES = (
    "src/test/java/L124LegacySchemaCompatMatrixTest.java",
    "src/test/java/org/jfzr/contract/L124LegacySchemaCompatMatrixTest.java",
    "src/test/java/org/jfzr/contract/L124LegacySchemaCompatMatrixTest_PR1528.java",
    "src/test/java/org/jfzr/contract/L124LegacySchemaCompatMatrixTest_PR1533.java",
    "src/test/java/org/jfzr/contract/L124UnifiedCompatSuiteTest.java",
)

SUITE_RESULT_RE = re.compile(
    r"^\[L124-SUITE\] RESULT id=(\S+) class=(\S+) status=(\S+) fixtures=(\d+) elapsed_ms=(\d+)(?: error=(.*))?$"
)
PR1533_FIXTURE_RE = re.compile(
    r"^\[(PASS|DIAG-KNOWN)\] (v\d+) \(([^)]+)\) time_ms=(\d+)\s*(.*)$"
)
PR1533_SUMMARY_RE = re.compile(
    r"^L124_COMPAT_MATRIX_OK: total=(\d+) lossless_pass=(\d+) diag_known=(\d+) elapsed_ms=(\d+)$"
)
PR1528_FIXTURE_RE = re.compile(r"^\[(l124_v\d+)\] status=(\S+)\s*\|\s*(.*)$")
CONTRACT_V02_RE = re.compile(r"^L124_LEGACY_SCHEMA_COMPAT_MATRIX_OK: (l124_v02)\s+(.*)$")
DEFAULT_DIAG_RE = re.compile(
    r"^\[L124\] DIAG case=(\S+) category=(\S+) missing_table=(\S+) detail=(.*)$"
)
DEFAULT_CONTROL_RE = re.compile(r"^\[L124\] CONTROL (\S+) status=(\S+)$")
UNIFIED_OK_RE = re.compile(
    r"^L124_UNIFIED_SUITE_OK: suites=(\d+)(?: fixtures=(\d+))? total_elapsed_ms=(\d+)(?: budget_ms=(\d+))?$"
)


def resolve_resource_root(cli_root):
    if cli_root:
        explicit = Path(cli_root)
        if not (explicit / "Common/Script/Formula").is_dir():
            raise SystemExit(
                f"Invalid --resource-root (missing Common/Script/Formula): {explicit}"
            )
        return explicit.resolve()
    candidates = []
    env_root = os.environ.get("JFZR_RESOURCE_ROOT")
    if env_root:
        candidates.append(Path(env_root))
    if len(SERVER_ROOT.parents) >= 3:
        candidates.append(SERVER_ROOT.parents[2] / "Resource")
    candidates.append(REPO_ROOT / "resource-minimal")
    for candidate in candidates:
        if (candidate / "Common/Script/Formula").is_dir():
            return candidate.resolve()
    raise SystemExit(
        "Cannot find Common/Script/Formula; set JFZR_RESOURCE_ROOT or pass --resource-root"
    )


def ensure_server_jar(build_dir, skip_build):
    server_jar = build_dir / "server.jar"
    if skip_build:
        if not server_jar.is_file():
            raise SystemExit(f"--skip-build specified but server.jar not found: {server_jar}")
        return server_jar
    env = os.environ.copy()
    env.setdefault("JAVA_TOOL_OPTIONS", "-Xmx2g")
    subprocess.run(
        [sys.executable, str(SERVER_ROOT / "build.py"), "--build-dir", str(build_dir)],
        cwd=str(SERVER_ROOT),
        env=env,
        check=True,
    )
    if not server_jar.is_file():
        raise SystemExit(f"build.py succeeded but server.jar is missing: {server_jar}")
    return server_jar


def compile_l124_tests(build_dir, server_jar):
    java = build_mod.find_java()
    if not java:
        raise SystemExit("Java 21+ runtime is required")
    javac = build_mod.find_javac()
    ecj = None if javac else build_mod.find_ecj()
    if not javac and not ecj:
        raise SystemExit("JDK 21+ javac or ECJ jar is required")

    out_dir = build_dir / "l124-test-classes"
    out_dir.mkdir(parents=True, exist_ok=True)
    for stale in out_dir.rglob("*.class"):
        stale.unlink()

    sources = [str(SERVER_ROOT / rel) for rel in L124_TEST_SOURCES]
    compile_cp = os.pathsep.join([str(server_jar), build_mod.lib_classpath()])
    cmd = build_compile_cmd(java, javac, ecj, compile_cp, out_dir, sources)
    subprocess.run(cmd, cwd=str(SERVER_ROOT), check=True)
    return java, out_dir


def build_compile_cmd(java, javac, ecj, compile_cp, out_dir, sources):
    if javac:
        return [
            javac,
            "--release",
            "21",
            "-encoding",
            "UTF-8",
            "-cp",
            compile_cp,
            "-d",
            str(out_dir),
            *sources,
        ]
    return [
        java,
        "-Xmx512m",
        "-Dfile.encoding=UTF-8",
        "-jar",
        ecj,
        "--release",
        "21",
        "-encoding",
        "UTF-8",
        "-nowarn",
        "-cp",
        compile_cp,
        "-d",
        str(out_dir),
        *sources,
    ]


def check_readonly_main():
    result = subprocess.run(
        ["git", "status", "--porcelain", "--", "server-source/src/main"],
        cwd=str(REPO_ROOT),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        check=True,
    )
    touched = [line[3:] for line in result.stdout.splitlines() if line.strip()]
    return len(touched) == 0, touched


def run_unified_jvm(java, out_dir, server_jar, resource_root, budget_ms):
    test_resources = SERVER_ROOT / "src/test/resources"
    runtime_cp = os.pathsep.join(
        [str(out_dir), str(test_resources), str(server_jar), build_mod.lib_classpath()]
    )
    cmd = [
        java,
        "-Xmx512m",
        "-Dfile.encoding=UTF-8",
        f"-Dl124.budgetMs={budget_ms}",
        "-cp",
        runtime_cp,
        "org.jfzr.contract.L124UnifiedCompatSuiteTest",
        "--resource-root",
        str(resource_root),
        "--budget-ms",
        str(budget_ms),
    ]
    timeout_sec = max((budget_ms / 1000.0) + 10.0, 5.0)
    t0 = time.monotonic()
    try:
        proc = subprocess.run(
            cmd,
            cwd=str(SERVER_ROOT),
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout_sec,
        )
        wall_ms = int((time.monotonic() - t0) * 1000)
        return proc.returncode, proc.stdout, wall_ms, False
    except subprocess.TimeoutExpired as exc:
        wall_ms = int((time.monotonic() - t0) * 1000)
        partial = exc.stdout if isinstance(exc.stdout, str) else ""
        return 124, partial, wall_ms, True


def parse_suite_output(output):
    suites = []
    fixtures = []
    matrix_summary = None
    unified = None
    for raw_line in output.splitlines():
        line = raw_line.strip()
        if parse_suite_line(line, suites):
            continue
        if parse_fixture_line(line, fixtures):
            continue
        summary_match = PR1533_SUMMARY_RE.match(line)
        if summary_match:
            matrix_summary = {
                "total": int(summary_match.group(1)),
                "lossless_pass": int(summary_match.group(2)),
                "diag_known": int(summary_match.group(3)),
                "elapsed_ms": int(summary_match.group(4)),
            }
            continue
        unified_match = UNIFIED_OK_RE.match(line)
        if unified_match:
            unified = {
                "suites": int(unified_match.group(1)),
                "total_elapsed_ms": int(unified_match.group(3)),
            }
    return suites, fixtures, matrix_summary, unified


def parse_suite_line(line, suites):
    match = SUITE_RESULT_RE.match(line)
    if not match:
        return False
    entry = {
        "id": match.group(1),
        "class_name": match.group(2),
        "status": match.group(3),
        "fixtures": int(match.group(4)),
        "elapsed_ms": int(match.group(5)),
    }
    if match.group(6):
        entry["error"] = match.group(6)
    suites.append(entry)
    return True


def parse_fixture_line(line, fixtures):
    m1 = PR1533_FIXTURE_RE.match(line)
    if m1:
        fixtures.append(
            {
                "suite": "pr1533_10_era_matrix",
                "id": m1.group(2),
                "file": m1.group(3),
                "status": m1.group(1),
                "elapsed_ms": int(m1.group(4)),
                "detail": m1.group(5).strip(),
            }
        )
        return True
    m2 = PR1528_FIXTURE_RE.match(line)
    if m2:
        fixtures.append(
            {
                "suite": "pr1528_bag_slots_index_drift",
                "id": m2.group(1),
                "status": m2.group(2),
                "detail": m2.group(3).strip(),
            }
        )
        return True
    m_v02 = CONTRACT_V02_RE.match(line)
    if m_v02:
        fixtures.append(
            {
                "suite": "contract_v02_durability_diag",
                "id": m_v02.group(1),
                "status": "DIAG-KNOWN",
                "detail": m_v02.group(2).strip(),
            }
        )
        return True
    return parse_default_pkg_line(line, fixtures)


def parse_default_pkg_line(line, fixtures):
    m3 = DEFAULT_DIAG_RE.match(line)
    if m3:
        fixtures.append(
            {
                "suite": "default_pkg_trigger_probes",
                "id": m3.group(1),
                "status": "DIAG-KNOWN",
                "category": m3.group(2),
                "missing_table": m3.group(3),
                "detail": m3.group(4).strip(),
            }
        )
        return True
    m4 = DEFAULT_CONTROL_RE.match(line)
    if m4:
        fixtures.append(
            {
                "suite": "default_pkg_trigger_probes",
                "id": m4.group(1),
                "status": m4.group(2),
            }
        )
        return True
    return False


def build_report(args, rc, wall_ms, timed_out, parsed, readonly_ok, touched_main):
    suites, fixtures, matrix_summary, unified = parsed
    passed_suites = sum(1 for item in suites if item["status"] == "PASS")
    total_elapsed_ms = unified["total_elapsed_ms"] if unified else wall_ms
    within_budget = total_elapsed_ms <= args.budget_ms and not timed_out
    unified_ok = (
        rc == 0
        and unified is not None
        and unified["suites"] == EXPECTED_SUITES
        and passed_suites == EXPECTED_SUITES
        and within_budget
        and readonly_ok
    )
    if unified_ok:
        exit_code = 0
    elif rc != 0:
        exit_code = rc
    else:
        exit_code = 1
    return {
        "status": "PASS" if unified_ok else "FAIL",
        "exit_code": exit_code,
        "unified_ok": unified_ok,
        "timed_out": timed_out,
        "budget_ms": args.budget_ms,
        "total_elapsed_ms": total_elapsed_ms,
        "jvm_wall_elapsed_ms": wall_ms,
        "within_budget": within_budget,
        "suites_expected": EXPECTED_SUITES,
        "suites_passed": passed_suites,
        "matrix_summary": matrix_summary,
        "suites": suites,
        "fixtures": fixtures,
        "readonly_main_checked": args.check_readonly_main,
        "readonly_main_ok": readonly_ok,
        "touched_main_files": touched_main,
    }


def write_report(report_path, report):
    target = Path(report_path).resolve()
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def parse_cli():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--build-dir", default=str(SERVER_ROOT / "build"))
    ap.add_argument("--skip-build", action="store_true")
    ap.add_argument("--resource-root", default=None)
    ap.add_argument("--report-json", default=None)
    ap.add_argument("--budget-ms", type=int, default=DEFAULT_BUDGET_MS)
    ap.add_argument("--check-readonly-main", action="store_true")
    return ap.parse_args()


def main():
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    args = parse_cli()
    if args.budget_ms <= 0:
        raise SystemExit(f"--budget-ms must be positive, got: {args.budget_ms}")

    readonly_ok = True
    touched_main = []
    if args.check_readonly_main:
        readonly_ok, touched_main = check_readonly_main()
        if not readonly_ok:
            print(f"ERROR: src/main/ has modified files: {touched_main}", file=sys.stderr)
            return 2

    build_dir = Path(args.build_dir).resolve()
    resource_root = resolve_resource_root(args.resource_root)
    server_jar = ensure_server_jar(build_dir, args.skip_build)
    java, out_dir = compile_l124_tests(build_dir, server_jar)

    rc, output, wall_ms, timed_out = run_unified_jvm(
        java, out_dir, server_jar, resource_root, args.budget_ms
    )
    sys.stdout.write(output)
    if output and not output.endswith("\n"):
        sys.stdout.write("\n")

    parsed = parse_suite_output(output)
    report = build_report(args, rc, wall_ms, timed_out, parsed, readonly_ok, touched_main)
    if args.report_json:
        write_report(args.report_json, report)
        print(f"L124_REPORT_JSON: {Path(args.report_json).resolve()}")

    if not report["unified_ok"]:
        print(
            f"L124_UNIFIED_SUITE_FAILED: exit_code={report['exit_code']} "
            f"suites_passed={report['suites_passed']}/{EXPECTED_SUITES} "
            f"total_elapsed_ms={report['total_elapsed_ms']} budget_ms={args.budget_ms}",
            file=sys.stderr,
        )
        return report["exit_code"]
    return 0


if __name__ == "__main__":
    sys.exit(main())
