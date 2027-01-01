# 【模块职责】验证 L109 双引擎反外挂扫描器的 30 样本召回/误报率、SARIF、基线豁免与性能预算。
# 【上游入口与下游输出】通过 python3 -m unittest 运行；只读扫描靶场与主源码并断言退出码与报告结构。
# 【线程模型与不变量】所有临时报告与基线写入 tempfile 临时目录，绝不污染仓库或修改存量代码。
# 【安全修改指南】扩展规则或新增样本时同步更新预期映射，保留 100% 召回与 <=5% 误报门槛。
"""Automated unittest suite for L109 dual-engine Java anti-cheat scanner."""

from __future__ import annotations

from datetime import date
import io
import json
from pathlib import Path
import re
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parent.parent
FIXTURES_DIR = AUDITOR_DIR / "l109_fixtures"
RULES_PATH = AUDITOR_DIR / "l109_rules_pr1468.json"
SERVER_JAVA_ROOT = REPO_ROOT / "server-source" / "src" / "main" / "java"

if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

from l109_java_anticheat_lint import main as cli_main, scan_directory  # noqa: E402
from l109_reporters import build_json_report, build_sarif_report, format_terminal_report  # noqa: E402
from l109_rules_engine import REQUIRED_RULE_IDS, load_rules  # noqa: E402
from l109_ts_adapter import TreeSitterUnavailableError, load_tree_sitter_java  # noqa: E402

_FIXTURE_RULE_RE = re.compile(r"^l109_(ac00[1-6])_(pos|neg)_\d+_.*\.java$")
_DOMAIN_FIXTURE_RE = re.compile(r"^L109_(ac00[1-6])_(pos|neg)_.*\.java$")


def _tree_sitter_available() -> bool:
    try:
        load_tree_sitter_java()
        return True
    except TreeSitterUnavailableError:
        return False


def _run_cli(args: list[str]) -> tuple[int, str, str]:
    out_buf = io.StringIO()
    err_buf = io.StringIO()
    with redirect_stdout(out_buf), redirect_stderr(err_buf):
        code = cli_main(args)
    return code, out_buf.getvalue(), err_buf.getvalue()


class L109AntiCheatScannerTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.rules = load_rules(RULES_PATH)

    def test_30_fixtures_recall_and_false_positive_rate(self) -> None:
        fixture_files = sorted(FIXTURES_DIR.glob("l109_ac00[1-6]_*.java"))
        self.assertEqual(len(fixture_files), 30, "靶场必须包含恰好 30 个合成样本")
        report = scan_directory(FIXTURES_DIR, self.rules, engine_choice="python", files=fixture_files)
        self.assertEqual(report.files_scanned, 30)
        hits_by_file: dict[str, set[str]] = {}
        for finding in report.findings:
            hits_by_file.setdefault(finding.path, set()).add(finding.rule_id)

        pos_total = 0
        pos_hit = 0
        neg_total = 0
        neg_fp = 0
        for fpath in fixture_files:
            match = _FIXTURE_RULE_RE.match(fpath.name)
            self.assertIsNotNone(match, f"样本命名不符合约定: {fpath.name}")
            expected_rule = match.group(1).upper().replace("AC", "AC-")
            kind = match.group(2)
            actual_rules = hits_by_file.get(fpath.name, set())
            if kind == "pos":
                pos_total += 1
                if expected_rule in actual_rules:
                    pos_hit += 1
                else:
                    self.fail(f"正样本漏报: {fpath.name} 期望 {expected_rule}, 实际 {actual_rules}")
            else:
                neg_total += 1
                if actual_rules:
                    neg_fp += 1

        self.assertEqual(pos_total, 18)
        self.assertEqual(neg_total, 12)
        recall = pos_hit / pos_total
        fpr = neg_fp / neg_total
        self.assertEqual(recall, 1.0, f"正样本召回率必须为 100%，实际 {recall:.2%}")
        self.assertLessEqual(fpr, 0.05, f"负样本误报率必须 <= 5%，实际 {fpr:.2%}")

    def test_sarif_210_and_json_determinism(self) -> None:
        r1 = scan_directory(FIXTURES_DIR, self.rules, engine_choice="python", as_of=date(2026, 6, 1))
        r2 = scan_directory(FIXTURES_DIR, self.rules, engine_choice="python", as_of=date(2026, 6, 1))
        j1 = build_json_report(r1)
        j2 = build_json_report(r2)
        self.assertEqual(j1["findings"], j2["findings"])
        self.assertEqual(j1["summary"], j2["summary"])

        sarif = build_sarif_report(r1, self.rules)
        self.assertEqual(sarif["version"], "2.1.0")
        self.assertIn("sarif-2.1.0", sarif["$schema"])
        run0 = sarif["runs"][0]
        driver_rules = {r["id"] for r in run0["tool"]["driver"]["rules"]}
        self.assertEqual(driver_rules, set(REQUIRED_RULE_IDS))
        self.assertGreaterEqual(len(run0["results"]), 18)
        for res in run0["results"]:
            self.assertIn(res["ruleId"], REQUIRED_RULE_IDS)
            self.assertIn(res["level"], ("error", "warning", "note"))
            self.assertTrue(res["message"]["text"])
            loc = res["locations"][0]["physicalLocation"]
            self.assertTrue(loc["artifactLocation"]["uri"])
            self.assertGreaterEqual(loc["region"]["startLine"], 1)
            self.assertGreaterEqual(loc["region"]["startColumn"], 1)
            self.assertTrue(res["partialFingerprints"]["primaryLocationLineHash"])

    def test_baseline_valid_suppressed_and_sarif_suppressions(self) -> None:
        target = FIXTURES_DIR / "l109_ac001_pos_01_gold_add.java"
        initial = scan_directory(target, self.rules, engine_choice="python")
        self.assertEqual(len(initial.findings), 1)
        finding = initial.findings[0]

        with tempfile.TemporaryDirectory() as tmp:
            baseline_file = Path(tmp) / "baseline.json"
            sarif_file = Path(tmp) / "out.sarif"
            payload = {
                "schema_version": "1.0.0",
                "entries": [
                    {
                        "rule_id": finding.rule_id,
                        "path": finding.path,
                        "fingerprint": finding.fingerprint,
                        "owner": "sec-team",
                        "reason": "已排期重构为 Math.addExact，临时豁免至月底",
                        "expires_at": "2026-12-31",
                    }
                ],
            }
            baseline_file.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
            code, stdout, _ = _run_cli([
                "--root", str(target),
                "--engine", "python",
                "--baseline", str(baseline_file),
                "--as-of", "2026-06-01",
                "--sarif", str(sarif_file),
                "--no-color",
            ])
            self.assertEqual(code, 0, stdout)
            sarif = json.loads(sarif_file.read_text(encoding="utf-8"))
            res0 = sarif["runs"][0]["results"][0]
            self.assertIn("suppressions", res0)
            self.assertEqual(res0["suppressions"][0]["justification"], payload["entries"][0]["reason"])

    def test_baseline_missing_reason_blocked(self) -> None:
        target = FIXTURES_DIR / "l109_ac001_pos_01_gold_add.java"
        initial = scan_directory(target, self.rules, engine_choice="python")
        finding = initial.findings[0]

        with tempfile.TemporaryDirectory() as tmp:
            baseline_file = Path(tmp) / "invalid_baseline.json"
            json_file = Path(tmp) / "out.json"
            payload = {
                "schema_version": "1.0.0",
                "entries": [
                    {
                        "rule_id": finding.rule_id,
                        "path": finding.path,
                        "fingerprint": finding.fingerprint,
                        "owner": "sec-team",
                        "reason": "   ",
                        "expires_at": "2026-12-31",
                    }
                ],
            }
            baseline_file.write_text(json.dumps(payload), encoding="utf-8")
            code, _, _ = _run_cli([
                "--root", str(target),
                "--engine", "python",
                "--baseline", str(baseline_file),
                "--as-of", "2026-06-01",
                "--json", str(json_file),
                "--no-color",
            ])
            self.assertEqual(code, 1)
            data = json.loads(json_file.read_text(encoding="utf-8"))
            self.assertEqual(data["summary"]["baseline_invalid_count"], 1)
            self.assertEqual(data["baseline_errors"][0]["code"], "BASELINE_INVALID")

    def test_baseline_expired_blocked(self) -> None:
        target = FIXTURES_DIR / "l109_ac001_pos_01_gold_add.java"
        initial = scan_directory(target, self.rules, engine_choice="python")
        finding = initial.findings[0]

        with tempfile.TemporaryDirectory() as tmp:
            baseline_file = Path(tmp) / "expired_baseline.json"
            json_file = Path(tmp) / "out.json"
            payload = {
                "schema_version": "1.0.0",
                "entries": [
                    {
                        "rule_id": finding.rule_id,
                        "path": finding.path,
                        "fingerprint": finding.fingerprint,
                        "owner": "sec-team",
                        "reason": "历史存量豁免",
                        "expires_at": "2026-01-15",
                    }
                ],
            }
            baseline_file.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
            code, _, _ = _run_cli([
                "--root", str(target),
                "--engine", "python",
                "--baseline", str(baseline_file),
                "--as-of", "2026-06-01",
                "--json", str(json_file),
                "--no-color",
            ])
            self.assertEqual(code, 1)
            data = json.loads(json_file.read_text(encoding="utf-8"))
            self.assertEqual(data["summary"]["baseline_expired_count"], 1)
            self.assertEqual(data["summary"]["active_findings"], 1)
            self.assertEqual(data["baseline_errors"][0]["code"], "BASELINE_EXPIRED")

    def test_terminal_ansi_color_and_no_color(self) -> None:
        target = FIXTURES_DIR / "l109_ac001_pos_01_gold_add.java"
        report = scan_directory(target, self.rules, engine_choice="python")
        colored = format_terminal_report(report, no_color=False)
        plain = format_terminal_report(report, no_color=True)
        self.assertTrue("\033[31m" in colored or "\033[1;31m" in colored)
        self.assertNotIn("\033[", plain)

    def test_dual_engine_fallback_and_explicit_tree_sitter(self) -> None:
        target = FIXTURES_DIR / "l109_ac001_neg_01_add_exact.java"
        if not _tree_sitter_available():
            report = scan_directory(target, self.rules, engine_choice="auto")
            self.assertEqual(report.engine_used, "python_fallback")
            code, _, stderr = _run_cli([
                "--root", str(target),
                "--engine", "tree_sitter",
                "--no-color",
            ])
            self.assertEqual(code, 2)
            self.assertIn("tree_sitter", stderr)
        else:
            py_report = scan_directory(FIXTURES_DIR, self.rules, engine_choice="python")
            ts_report = scan_directory(FIXTURES_DIR, self.rules, engine_choice="tree_sitter")
            self.assertEqual(ts_report.engine_used, "tree_sitter")
            py_keys = [(f.path, f.rule_id, f.line) for f in py_report.findings]
            ts_keys = [(f.path, f.rule_id, f.line) for f in ts_report.findings]
            self.assertEqual(py_keys, ts_keys)

    def test_all_61_fixtures_unified_recall_and_fpr(self) -> None:
        lower_files = sorted(FIXTURES_DIR.glob("l109_ac00[1-6]_*.java"))
        upper_files = sorted(FIXTURES_DIR.glob("L109_ac00[1-6]_*.java"))
        self.assertEqual(len(lower_files), 30)
        self.assertEqual(len(upper_files), 31)

        report = scan_directory(FIXTURES_DIR, self.rules, engine_choice="auto")
        self.assertEqual(report.files_scanned, 61)
        hits_by_file: dict[str, set[str]] = {}
        for finding in report.findings:
            hits_by_file.setdefault(finding.path, set()).add(finding.rule_id)

        def _score(paths: list[Path], pattern: re.Pattern[str]) -> tuple[int, int, int, int]:
            pos_total = pos_hit = neg_total = neg_fp = 0
            for fpath in paths:
                match = pattern.match(fpath.name)
                self.assertIsNotNone(match, f"样本命名不符合约定: {fpath.name}")
                expected_rule = match.group(1).upper().replace("AC", "AC-")
                actual = hits_by_file.get(fpath.name, set())
                if match.group(2) == "pos":
                    pos_total += 1
                    if expected_rule in actual:
                        pos_hit += 1
                    else:
                        self.fail(f"正样本漏报: {fpath.name} 期望 {expected_rule}, 实际 {actual}")
                else:
                    neg_total += 1
                    if actual:
                        neg_fp += 1
            return pos_total, pos_hit, neg_total, neg_fp

        lp, lph, ln, lfp = _score(lower_files, _FIXTURE_RULE_RE)
        up, uph, un, ufp = _score(upper_files, _DOMAIN_FIXTURE_RE)
        self.assertEqual(lph / lp, 1.0)
        self.assertLessEqual(lfp / ln, 0.05)
        self.assertEqual(uph / up, 1.0)
        self.assertLessEqual(ufp / un, 0.05)
        self.assertEqual((lph + uph) / (lp + up), 1.0)
        self.assertLessEqual((lfp + ufp) / (ln + un), 0.05)

        sarif = build_sarif_report(report, self.rules)
        driver_rules = sarif["runs"][0]["tool"]["driver"]["rules"]
        for rule_obj in driver_rules:
            self.assertIn("sub_rules", rule_obj["properties"])
            self.assertTrue(rule_obj["properties"]["sub_rules"])

        legacy_report = scan_directory(
            FIXTURES_DIR, self.rules, engine_choice="python", ruleset="legacy_ir", files=lower_files
        )
        self.assertEqual(legacy_report.files_scanned, 30)
        self.assertGreaterEqual(len(legacy_report.findings), 18)

    def test_full_repo_performance_budget(self) -> None:
        if not SERVER_JAVA_ROOT.is_dir():
            self.skipTest("server-source/src/main/java 不存在")
        report = scan_directory(SERVER_JAVA_ROOT, self.rules, engine_choice="auto")
        self.assertGreaterEqual(report.files_scanned, 1032)
        self.assertLessEqual(
            report.duration_ms,
            15000.0,
            f"全仓扫描耗时超标: {report.duration_ms:.1f}ms > 15000ms",
        )
        ac003_paths = {f.path for f in report.findings if f.rule_id == "AC-003"}
        self.assertTrue(
            any("GameHandler.java" in p for p in ac003_paths),
            f"全仓 AC-003 未命中 GameHandler: {ac003_paths}",
        )
        self.assertTrue(
            any("P12CombatReports.java" in p for p in ac003_paths),
            f"全仓 AC-003 未命中 P12CombatReports: {ac003_paths}",
        )
        if not _tree_sitter_available():
            self.assertEqual(report.engine_used, "python_fallback")


if __name__ == "__main__":
    unittest.main()
