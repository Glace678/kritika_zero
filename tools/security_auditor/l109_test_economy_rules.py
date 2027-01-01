# 【模块职责】验证 L109 经济安全规则集（AC-001/AC-005/AC-006）元数据、15 样本合成靶场与只读 API 契约。
# 【上游入口与下游输出】通过 python3 -m unittest 运行，加载 l109_rules_economy 与 l109_fixtures 下 15 个 Java 样本。
# 【线程模型与不变量】纯静态离线单测，不修改仓库源码、不执行被审计 Java 代码；正例 100% 召回且负例 0 误报。
# 【安全修改指南】调整规则或靶场行号时须同步更新断言，严禁放宽负例零误报或可见性严重度校验。

from __future__ import annotations

import importlib.util
import json
import sys
import unittest
from pathlib import Path
from unittest import mock

AUDITOR_DIR = Path(__file__).resolve().parent
FIXTURES_DIR = AUDITOR_DIR / "l109_fixtures"
RULES_JSON = AUDITOR_DIR / "l109_rules_pr1480.json"


def _load_engine():
    module_name = "l109_rules_economy"
    if module_name in sys.modules:
        return sys.modules[module_name]
    path = AUDITOR_DIR / f"{module_name}.py"
    spec = importlib.util.spec_from_file_location(module_name, path)
    if spec is None or spec.loader is None:
        raise ImportError(f"Cannot load {path}")
    mod = importlib.util.module_from_spec(spec)
    sys.modules[module_name] = mod
    spec.loader.exec_module(mod)
    return mod


ENGINE = _load_engine()


class L109EconomyRulesMetadataTest(unittest.TestCase):
    def test_rules_json_valid_and_sarif_ready(self) -> None:
        data = json.loads(RULES_JSON.read_text(encoding="utf-8"))
        self.assertEqual(data.get("sarif_compatible"), "2.1.0")
        rules = {r["id"]: r for r in data["rules"]}
        self.assertEqual(set(rules.keys()), {"AC-001", "AC-005", "AC-006"})
        required_fields = {
            "id",
            "name",
            "short_description",
            "full_description",
            "default_severity",
            "cwe",
            "category",
            "remediation",
        }
        for rule_id, rule in rules.items():
            self.assertTrue(required_fields.issubset(rule.keys()), f"{rule_id} missing metadata fields")
            self.assertTrue(rule["remediation"].strip())


class L109EconomyFixturesTest(unittest.TestCase):
    def _scan_fixture(self, filename: str) -> list[dict]:
        target = FIXTURES_DIR / filename
        self.assertTrue(target.is_file(), f"Missing fixture: {target}")
        return ENGINE.scan_java_file(target)

    def test_ac001_pos_int_reward_mul(self) -> None:
        hits = self._scan_fixture("L109_ac001_pos_int_reward_mul.java")
        ac001 = [h for h in hits if h["rule_id"] == "AC-001"]
        lines = {h["start_line"] for h in ac001}
        self.assertIn(7, lines)
        self.assertIn(8, lines)
        self.assertTrue(all(h["severity"] == "HIGH" for h in ac001))

    def test_ac001_pos_uncapped_sql_gold(self) -> None:
        hits = self._scan_fixture("L109_ac001_pos_uncapped_sql_gold.java")
        ac001 = [h for h in hits if h["rule_id"] == "AC-001"]
        self.assertEqual(len(ac001), 1)
        self.assertEqual(ac001[0]["start_line"], 8)
        self.assertEqual(ac001[0]["severity"], "HIGH")

    def test_ac001_pos_loop_stack_accum(self) -> None:
        hits = self._scan_fixture("L109_ac001_pos_loop_stack_accum.java")
        ac001 = [h for h in hits if h["rule_id"] == "AC-001"]
        self.assertEqual(len(ac001), 1)
        self.assertEqual(ac001[0]["start_line"], 11)
        self.assertEqual(ac001[0]["severity"], "HIGH")

    def test_ac001_neg_exact_and_headroom(self) -> None:
        hits = self._scan_fixture("L109_ac001_neg_exact_and_headroom.java")
        self.assertEqual(hits, [], f"Unexpected findings: {hits}")

    def test_ac001_neg_widened_long_and_counters(self) -> None:
        hits = self._scan_fixture("L109_ac001_neg_widened_long_and_counters.java")
        self.assertEqual(hits, [], f"Unexpected findings: {hits}")

    def test_ac005_pos_parse_double_cast(self) -> None:
        hits = self._scan_fixture("L109_ac005_pos_parse_double_cast.java")
        ac005 = [h for h in hits if h["rule_id"] == "AC-005"]
        self.assertEqual(len(ac005), 1)
        self.assertEqual(ac005[0]["start_line"], 4)

    def test_ac005_pos_vec3_pos_sync(self) -> None:
        hits = self._scan_fixture("L109_ac005_pos_vec3_pos_sync.java")
        ac005 = [h for h in hits if h["rule_id"] == "AC-005"]
        self.assertEqual(len(ac005), 1)
        self.assertEqual(ac005[0]["start_line"], 11)
        self.assertEqual(ac005[0]["severity"], "HIGH")

    def test_ac005_pos_nan_bypass_range(self) -> None:
        hits = self._scan_fixture("L109_ac005_pos_nan_bypass_range.java")
        ac005 = [h for h in hits if h["rule_id"] == "AC-005"]
        lines = {h["start_line"] for h in ac005}
        self.assertIn(4, lines)
        self.assertIn(13, lines)

    def test_ac005_neg_is_finite_and_whitelist(self) -> None:
        hits = self._scan_fixture("L109_ac005_neg_is_finite_and_whitelist.java")
        self.assertEqual(hits, [], f"Unexpected findings: {hits}")

    def test_ac005_neg_ieee754_negated_range(self) -> None:
        hits = self._scan_fixture("L109_ac005_neg_ieee754_negated_range.java")
        self.assertEqual(hits, [], f"Unexpected findings: {hits}")

    def test_ac006_pos_eq_zero_charge_sql(self) -> None:
        hits = self._scan_fixture("L109_ac006_pos_eq_zero_charge_sql.java")
        ac006 = [h for h in hits if h["rule_id"] == "AC-006"]
        self.assertEqual(len(ac006), 1)
        self.assertEqual(ac006[0]["start_line"], 8)
        self.assertEqual(ac006[0]["severity"], "MEDIUM")
        self.assertEqual(ac006[0]["visibility"], "private")

    def test_ac006_pos_deduct_stack_no_guard(self) -> None:
        hits = self._scan_fixture("L109_ac006_pos_deduct_stack_no_guard.java")
        ac006 = [h for h in hits if h["rule_id"] == "AC-006"]
        self.assertEqual(len(ac006), 1)
        self.assertEqual(ac006[0]["start_line"], 8)
        self.assertEqual(ac006[0]["severity"], "MEDIUM")
        self.assertEqual(ac006[0]["visibility"], "private")

    def test_ac006_pos_public_deduct_service(self) -> None:
        hits = self._scan_fixture("L109_ac006_pos_public_deduct_service.java")
        ac006 = [h for h in hits if h["rule_id"] == "AC-006"]
        self.assertEqual(len(ac006), 1)
        self.assertEqual(ac006[0]["start_line"], 8)
        self.assertIn(ac006[0]["severity"], {"HIGH", "CRITICAL"})
        self.assertEqual(ac006[0]["visibility"], "public")

    def test_ac006_neg_positive_guard_deduct(self) -> None:
        hits = self._scan_fixture("L109_ac006_neg_positive_guard_deduct.java")
        self.assertEqual(hits, [], f"Unexpected findings: {hits}")

    def test_ac006_neg_signed_delta_and_const_one(self) -> None:
        hits = self._scan_fixture("L109_ac006_neg_signed_delta_and_const_one.java")
        self.assertEqual(hits, [], f"Unexpected findings: {hits}")

    def test_scan_paths_all_15_fixtures_summary(self) -> None:
        fixture_files = sorted(
            p
            for p in FIXTURES_DIR.glob("L109_*.java")
            if any(tag in p.name for tag in ("_ac001_", "_ac005_", "_ac006_"))
        )
        self.assertEqual(len(fixture_files), 15)
        findings = ENGINE.scan_paths(fixture_files)
        hit_files = {Path(f["file_path"]).name for f in findings}
        pos_files = {p.name for p in fixture_files if "_pos_" in p.name}
        neg_files = {p.name for p in fixture_files if "_neg_" in p.name}
        self.assertEqual(len(pos_files), 9)
        self.assertEqual(len(neg_files), 6)
        self.assertEqual(hit_files, pos_files)

    def test_missing_tree_sitter_raises_explicit_runtime_error(self) -> None:
        utils = ENGINE._utils
        utils.load_java_parser.cache_clear()
        try:
            with mock.patch.dict(sys.modules, {"readability_ast": None}):
                with self.assertRaises(RuntimeError) as ctx:
                    utils.load_java_parser()
                self.assertIn("readability-requirements.txt", str(ctx.exception))
        finally:
            utils.load_java_parser.cache_clear()


if __name__ == "__main__":
    unittest.main()
