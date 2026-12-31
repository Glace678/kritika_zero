#!/usr/bin/env python3
# 【模块职责】回归与故障注入测试：验证 L197 经济公式门禁对套利红线、32 位溢出、1 金币偏差、非整数等级与 RARE 例外的拦截与放行。
# 【上游入口与下游输出】通过 unittest 或 pytest 运行；调用 tools/release_gates/formula_parity_gate.py 并验证真实双端与故障注入。
# 【线程模型与不变量】纯离线只读测试，仅写临时文件，不修改任何存量脚本、源码或数据库。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增门禁规则时必须补齐对应正向放行与负向阻断用例，严禁弱化 0 误差与 sellPrice < buyPrice 断言。
"""Regression and fault-injection tests for tools/release_gates/formula_parity_gate.py."""

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))

import formula_parity_gate as gate  # noqa: E402

REPO_ROOT = Path(__file__).resolve().parents[2]
MIN_FORMULA_DIR = REPO_ROOT / "resource-minimal" / "Common" / "Script" / "Formula"
CLIENT_FORMULA_DIR = REPO_ROOT.parent / "kritika123" / "Resource" / "Common" / "Script" / "Formula"


class TestL197FormulaParityGate(unittest.TestCase):
    def setUp(self) -> None:
        self.price_table = gate.load_price_table(MIN_FORMULA_DIR)

    def test_baseline_full_gate_passes_with_real_runtimes(self) -> None:
        report = gate.run_release_gate(server_repo=REPO_ROOT, use_external_runtimes=True)
        self.assertTrue(report["passed"], f"基线门禁不应失败: {report['violations']}")
        self.assertEqual(report["violation_count"], 0)
        self.assertGreaterEqual(report["metrics"]["price_samples"], 1287)
        self.assertEqual(report["metrics"]["rare_exceptions_verified"], 86)
        self.assertEqual(report["metrics"]["non_integer_fallbacks_verified"], 12)
        if gate.detect_liblua54() and CLIENT_FORMULA_DIR.is_dir():
            self.assertEqual(report["client_backend"], "liblua5.4")
        if (REPO_ROOT / "app" / "server.jar").is_file():
            self.assertEqual(report["server_backend"], "java_runtime")

    def test_price_samples_cover_required_boundaries(self) -> None:
        samples = gate.build_price_samples()
        self.assertGreaterEqual(len(samples), 1287)
        levels = {lv for lv, _, _ in samples}
        for required in (-10, 0, 1, 64, 65, 150, 151, gate.INT32_MAX):
            self.assertIn(required, levels)
        self.assertTrue(set(range(1, 151)).issubset(levels))

    def test_fault_injection_arbitrage_equal_and_exceed_buy_price(self) -> None:
        injected_shop = [
            gate.ShopItem("Shop_Normal_Lv70", 70, "LEGENDARY", "WEAPON", buy_price=2500),
            gate.ShopItem("Shop_FlatLoop_Lv70", 70, "LEGENDARY", "WEAPON", buy_price=700),
            gate.ShopItem("Shop_ProfitLoop_Lv70", 70, "LEGENDARY", "WEAPON", buy_price=500),
        ]
        report = gate.run_release_gate(
            server_repo=REPO_ROOT, shop_items=injected_shop, use_external_runtimes=False
        )
        self.assertFalse(report["passed"])
        self.assertEqual(report["violation_count"], 2)
        by_id = {v["item_id"]: v for v in report["violations"]}
        flat = by_id["Shop_FlatLoop_Lv70"]
        self.assertEqual(flat["kind"], "arbitrage_equal_price")
        self.assertEqual(flat["level"], 70)
        self.assertEqual(flat["grade"], "LEGENDARY")
        self.assertEqual(flat["values"]["sell_price"], 700)
        self.assertEqual(flat["values"]["buy_price"], 700)

        profit = by_id["Shop_ProfitLoop_Lv70"]
        self.assertEqual(profit["kind"], "arbitrage_sell_exceeds_buy")
        self.assertEqual(profit["values"]["sell_price"], 700)
        self.assertEqual(profit["values"]["buy_price"], 500)

    def test_fault_injection_one_gold_disassemble_drift(self) -> None:
        samples = gate.build_disassemble_samples(include_oob_levels=False)

        def client_fn(iid: str, lv: int | float, grade: str) -> int:
            return gate.mirror_disassemble_fee(iid, lv, grade, self.price_table)

        def drifted_server_fn(iid: str, lv: int, grade: str) -> int:
            fee = gate.mirror_disassemble_fee(iid, lv, grade, self.price_table)
            return fee + 1 if (lv == 70 and grade == "LEGENDARY") else fee

        violations, _ = gate.validate_disassemble_parity_and_monotonicity(
            samples, gate.NON_INTEGER_BOUNDARY_LEVELS, client_fn, drifted_server_fn
        )
        mismatches = [v for v in violations if v.kind == "parity_mismatch"]
        self.assertEqual(len(mismatches), 1)
        self.assertEqual(mismatches[0].level, 70)
        self.assertEqual(mismatches[0].grade, "LEGENDARY")
        self.assertEqual(mismatches[0].values["server"] - mismatches[0].values["client"], 1)

    def test_fault_injection_int32_overflow_negative_wraparound(self) -> None:
        samples = [(gate.INT32_MAX, "HEAVEN", "EQUIPMENT")]

        def overflow_lua(_lv: int, _g: str, _c: str) -> float:
            return float(gate.INT32_MAX + 1)

        def wrapped_java(_lv: int, _g: str, _c: str) -> int:
            return -2_147_483_648

        violations = gate.validate_price_parity(samples, overflow_lua, wrapped_java)
        kinds = {v.kind for v in violations}
        self.assertIn("int32_overflow", kinds)
        self.assertIn("parity_mismatch", kinds)

        shop_overflow = [
            gate.ShopItem("Shop_NegWrap", 150, "HEAVEN", "WEAPON", buy_price=1000, sell_price=-100),
            gate.ShopItem("Shop_OverMax", 150, "HEAVEN", "WEAPON", buy_price=gate.INT32_MAX + 1, sell_price=100),
        ]
        shop_viols = gate.validate_shop_arbitrage(shop_overflow)
        self.assertEqual(len(shop_viols), 2)
        self.assertTrue(all(v.kind == "int32_overflow" for v in shop_viols))

    def test_fault_injection_non_positive_enhance_fee(self) -> None:
        samples = [(1, 0), (70, 10)]
        zero_viols = gate.validate_enhance_parity(
            samples,
            lambda lv, e: 0 if (lv == 1 and e == 0) else gate.mirror_enhance_fee(lv, e),
            lambda lv, e: 0 if (lv == 1 and e == 0) else gate.mirror_enhance_fee(lv, e),
        )
        self.assertEqual(len(zero_viols), 1)
        self.assertEqual(zero_viols[0].kind, "below_minimum")

    def test_non_integer_level_65_5_allows_vanilla_and_blocks_drift(self) -> None:
        samples = [("Equip_Lv65_HIGH", 65, "HIGH"), ("Equip_Lv65_RARE", 65, "RARE")]

        def vanilla_fn(iid: str, lv: int | float, grade: str) -> int:
            return gate.mirror_disassemble_fee(iid, lv, grade, self.price_table)

        ok_viols, stats = gate.validate_disassemble_parity_and_monotonicity(
            samples, (65.5,), vanilla_fn, vanilla_fn
        )
        self.assertEqual(ok_viols, [])
        self.assertEqual(stats["non_integer_fallbacks_verified"], 3)

        def broken_float_fn(iid: str, lv: int | float, grade: str) -> int:
            if isinstance(lv, float) and lv == 65.5:
                return gate.mirror_disassemble_fee(iid, 65, grade, self.price_table)
            return gate.mirror_disassemble_fee(iid, lv, grade, self.price_table)

        bad_viols, _ = gate.validate_disassemble_parity_and_monotonicity(
            samples, (65.5,), broken_float_fn, vanilla_fn
        )
        kinds = [v.kind for v in bad_viols]
        self.assertGreaterEqual(kinds.count("non_integer_fallback_violation"), 2)

    def test_rare_exception_allowed_and_non_rare_drop_or_low_lv_negative_blocked(self) -> None:
        samples = gate.build_disassemble_samples(include_oob_levels=False)

        def drop_rare1_fn(iid: str, lv: int | float, grade: str) -> int:
            if lv == 65 and grade == "RARE1":
                return 400
            return gate.mirror_disassemble_fee(iid, lv, grade, self.price_table)

        drop_viols, stats = gate.validate_disassemble_parity_and_monotonicity(
            samples, (65.5,), drop_rare1_fn, drop_rare1_fn
        )
        self.assertEqual(stats["rare_exceptions_verified"], 86)
        self.assertTrue(any(v.kind == "grade_monotonicity_drop" and v.grade == "RARE1" for v in drop_viols))

        def negative_low_lv_fn(iid: str, lv: int | float, grade: str) -> int:
            if lv == 64 and grade == "LEGENDARY":
                return -5
            return gate.mirror_disassemble_fee(iid, lv, grade, self.price_table)

        neg_viols, _ = gate.validate_disassemble_parity_and_monotonicity(
            samples, (65.5,), negative_low_lv_fn, negative_low_lv_fn
        )
        self.assertTrue(any(v.kind == "int32_overflow" and v.level == 64 for v in neg_viols))

    def test_cli_json_output_and_exit_code(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            out = Path(tmpdir) / "l197_gate_report.json"
            rc = gate.main(["--server-repo", str(REPO_ROOT), "--mirror-only", "--output", str(out)])
            self.assertEqual(rc, 0)
            data = json.loads(out.read_text(encoding="utf-8"))
            self.assertTrue(data["passed"])
            self.assertEqual(data["metrics"]["rare_exceptions_verified"], 86)


if __name__ == "__main__":
    unittest.main()
