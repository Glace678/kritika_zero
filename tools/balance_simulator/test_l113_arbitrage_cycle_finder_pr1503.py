"""【模块职责】验证 l113_ 全服套利猎手套件的 11 源抽取、6 类靶场检出、干净对照组、单纯形与性能门槛。
【上游入口与下游输出】通过 python3 -m unittest discover -s tools/balance_simulator -p "test_l113_*.py" -v 执行。
【线程模型与不变量】纯标准库离线测试，仅写临时目录文件；不修改仓库数据或依赖外部 SDB/第三方包。
【安全修改指南】新增套利通道或公式时补充对应真值回归用例，严禁弱化精度(<1e-6)或耗时(<=5s)断言。
"""

from __future__ import annotations

from pathlib import Path
import json
import math
import sqlite3
import sys
import tempfile
import time
import unittest

_THIS_DIR = Path(__file__).resolve().parent
_REPO_ROOT = _THIS_DIR.parent.parent
if str(_THIS_DIR) not in sys.path:
    sys.path.insert(0, str(_THIS_DIR))

from l113_arbitrage_cycle_finder_pr1503 import ALL_CHANNELS, run_cli, scan_economy
from l113_arbitrage_fixtures import (
    all_six_classic_fixtures,
    fixture_clean_control,
    fixture_large_scale_benchmark,
)
from l113_formula_extractor_pr1503 import (
    extract_economy_rules,
    load_optional_sqlite,
    load_optional_xml_dir,
)
from l113_lp_simplex import ALL_ASSETS_OBJECTIVE, maximize, solve_hypergraph_arbitrage


class TestL113FormulaExtractor(unittest.TestCase):
    def test_extracts_all_11_required_sources(self) -> None:
        rules = extract_economy_rules(_REPO_ROOT)
        self.assertEqual(len(rules.sources), 11)
        extracted = [s for s in rules.sources if s.extracted]
        self.assertEqual(len(extracted), 11, f"Missing sources: {[s.name for s in rules.sources if not s.extracted]}")
        self.assertTrue(all(s.extracted for s in rules.auxiliary_sources))

    def test_native_lua_sell_and_fee_formulas_match_original(self) -> None:
        rules = extract_economy_rules(_REPO_ROOT)
        # GetPrice.lua: itemLevel < 65 or itemGrade == "RARE" -> 1 gold
        self.assertEqual(rules.get_sell_price(64, "LEGENDARY", "EQUIPMENT"), 1)
        self.assertEqual(rules.get_sell_price(65, "RARE", "EQUIPMENT"), 1)
        expected_lv70 = math.floor(rules.equipment_prices[70] * rules.grade_rates["LEGENDARY"] * 1.2)
        self.assertEqual(rules.get_sell_price(70, "LEGENDARY", "EQUIPMENT"), expected_lv70)
        self.assertEqual(rules.get_sell_price(10, "LOW", "COMMON"), int(rules.common_prices[10]))
        # GetDisassembleFee.lua & SalvageFormulas.java floor >= 1
        self.assertGreaterEqual(rules.get_disassemble_fee("Test_Weapon_70", 70, "LEGENDARY"), 1)
        self.assertEqual(rules.get_disassemble_fee("Treasure_Rg07_Box", 70, "LEGENDARY"), 6000)
        self.assertEqual(rules.get_disassemble_fee("GoldGamble_01", 70, "LOW"), 10)
        # Enhance.lua artifact & equipment formulas
        self.assertAlmostEqual(rules.get_enhance_fee(70, 1, "RARE", equip_part=15), 16000.0 * 2.0 * 1.2, places=6)
        self.assertGreater(rules.get_enhance_fee(70, 5, "LEGENDARY", equip_part=0), 0.0)
        # SoloEconomy & EnhancementChain exact absorption moments
        attempts, gold = rules.solo_enhance_expected_cost(70, 3, pity=11)
        self.assertGreater(attempts, 3.0)
        self.assertGreater(gold, 450.0)

    def test_optional_sqlite_and_xml_loaders(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            db_path = tmp_path / "sample.db"
            conn = sqlite3.connect(db_path)
            conn.execute("CREATE TABLE ItemInfo (Id TEXT, ItemLevel INT, Grade TEXT, InventoryTab TEXT, BuyPrice REAL, SellPrice REAL)")
            conn.execute("INSERT INTO ItemInfo VALUES ('Sample_Blade', 70, 'LEGENDARY', 'EQUIPMENT_TAB', 1000, 250)")
            conn.commit()
            conn.close()
            loaded = load_optional_sqlite(db_path)
            self.assertEqual(len(loaded["items"]), 1)
            self.assertEqual(loaded["items"][0]["Id"], "Sample_Blade")

            (tmp_path / "ShopInfoList.xml").write_text("<root><item>ShopA.xml</item></root>", encoding="utf-8")
            (tmp_path / "ShopA.xml").write_text(
                "<root><item><Id>NPC_A</Id><CraftItems><item><key>1</key><value>"
                "<OutputItemId>Sample_Blade</OutputItemId><OutputItemStackCount>1</OutputItemStackCount>"
                "<RequiredGold>50</RequiredGold><RequiredItems><item><key>Mat_X</key><value>2</value></item></RequiredItems>"
                "</value></item></CraftItems></item></root>",
                encoding="utf-8",
            )
            recipes = load_optional_xml_dir(tmp_path)
            self.assertEqual(len(recipes), 1)
            self.assertEqual(recipes[0]["output_item"], "Sample_Blade")
            self.assertEqual(recipes[0]["materials"], {"Mat_X": 2})


class TestL113SimplexSolver(unittest.TestCase):
    def test_two_phase_simplex_optimal_and_kkt(self) -> None:
        # Maximize 3x + 2y s.t. x + y <= 4, -x <= -1 (x >= 1), y <= 3, x,y >= 0 -> opt at (4, 0) = 12
        sol = maximize([[1.0, 1.0], [-1.0, 0.0], [0.0, 1.0]], [4.0, -1.0, 3.0], [3.0, 2.0])
        self.assertEqual(sol.status, "OPTIMAL")
        self.assertAlmostEqual(sol.objective, 12.0, places=9)
        self.assertAlmostEqual(sol.primal[0], 4.0, places=9)
        self.assertAlmostEqual(sol.primal[1], 0.0, places=9)
        self.assertLess(sol.kkt, 1e-9)

    def test_two_phase_simplex_infeasible(self) -> None:
        # x <= 1 and -x <= -2 (x >= 2) -> INFEASIBLE
        sol = maximize([[1.0], [-1.0]], [1.0, -2.0], [1.0])
        self.assertEqual(sol.status, "INFEASIBLE")

    def test_hypergraph_pure_material_2x_duplication_and_conservation_control(self) -> None:
        """验证纯材料 2x 复制回路检出及守恒对照组零误报。"""
        dup_actions = [
            {"name": "craft_m1_to_2m2", "inputs": {"M1": 1.0}, "outputs": {"M2": 2.0}, "fee": 0.0},
            {"name": "disassemble_m2_to_m1", "inputs": {"M2": 1.0}, "outputs": {"M1": 1.0}, "fee": 0.0},
        ]
        dup_res = solve_hypergraph_arbitrage(["M1", "M2"], dup_actions)
        self.assertTrue(dup_res.arbitrage_found)
        self.assertEqual(dup_res.objective_asset, ALL_ASSETS_OBJECTIVE)
        self.assertTrue(any(v > 1e-9 for v in dup_res.surplus_assets.values()))
        self.assertGreater(dup_res.net_roi, 0.0)

        conserved_actions = [
            {"name": "craft_1to1", "inputs": {"M1": 1.0}, "outputs": {"M2": 1.0}, "fee": 0.0},
            {"name": "disassemble_1to1", "inputs": {"M2": 1.0}, "outputs": {"M1": 1.0}, "fee": 0.0},
        ]
        conserved_res = solve_hypergraph_arbitrage(["M1", "M2"], conserved_actions)
        self.assertFalse(conserved_res.arbitrage_found)

    def test_hypergraph_non_gold_dia_currency_arbitrage(self) -> None:
        """验证非金币货币 DIA 超图套利检出与精确 ROI 计算。"""
        dia_actions = [
            {"name": "buy_pkg", "inputs": {"DIA": 100.0}, "outputs": {"TokenA": 1.0, "TokenB": 1.0}, "fee": 0.0},
            {"name": "ex_a", "inputs": {"TokenA": 1.0}, "outputs": {"DIA": 60.0}, "fee": 0.0},
            {"name": "ex_b", "inputs": {"TokenB": 1.0}, "outputs": {"DIA": 60.0}, "fee": 0.0},
        ]
        dia_res = solve_hypergraph_arbitrage(["DIA", "TokenA", "TokenB"], dia_actions)
        self.assertTrue(dia_res.arbitrage_found)
        self.assertEqual(dia_res.objective_asset, "DIA")
        self.assertLess(abs(dia_res.net_roi - 0.20), 1e-6)


class TestL113ArbitrageSuite(unittest.TestCase):
    def test_all_six_classic_arbitrage_fixtures_detected_with_exact_roi(self) -> None:
        fixtures = all_six_classic_fixtures()
        self.assertEqual(len(fixtures), 6)
        required_keys = {"steps", "net_roi", "unit_cycle_net_gold", "affected_table_keys", "repair_suggestions"}
        for fx in fixtures:
            with self.subTest(fixture=fx.fixture_id):
                report = scan_economy(fx.spec)
                self.assertEqual(report["status"], "ARBITRAGE_DETECTED")
                self.assertGreaterEqual(report["arbitrage_count"], 1)
                finding = report["arbitrages"][0]
                self.assertTrue(required_keys.issubset(finding.keys()))
                self.assertEqual(finding["detector"], fx.expected_detector)
                self.assertEqual(len(finding["steps"]), fx.expected_min_steps)
                self.assertLess(abs(finding["net_roi"] - fx.expected_net_roi), 1e-6)
                self.assertLess(abs(finding["unit_cycle_net_gold"] - fx.expected_unit_net_gold), 1e-6)
                self.assertTrue(finding["affected_table_keys"])
                self.assertTrue(finding["repair_suggestions"])

    def test_clean_control_zero_false_positives(self) -> None:
        fx = fixture_clean_control()
        report = scan_economy(fx.spec)
        self.assertEqual(report["status"], "CLEAN")
        self.assertEqual(report["arbitrage_count"], 0)
        self.assertEqual(len(report["channels_covered"]), len(ALL_CHANNELS))

    def test_large_scale_2000_node_performance_and_accuracy(self) -> None:
        fx = fixture_large_scale_benchmark(num_nodes=2100, target_edges=6500)
        t0 = time.perf_counter()
        report = scan_economy(fx.spec)
        elapsed = time.perf_counter() - t0
        self.assertGreaterEqual(report["node_count"], 2000)
        self.assertGreaterEqual(report["edge_count"], 6000)
        self.assertLessEqual(elapsed, 5.0, f"Solver took {elapsed:.3f}s > 5.0s limit")
        self.assertEqual(report["status"], "ARBITRAGE_DETECTED")
        finding = report["arbitrages"][0]
        self.assertEqual(len(finding["steps"]), fx.expected_min_steps)
        self.assertLess(abs(finding["net_roi"] - fx.expected_net_roi), 1e-6)
        self.assertLess(abs(finding["unit_cycle_net_gold"] - fx.expected_unit_net_gold), 1e-6)

    def test_cli_end_to_end_report_generation(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_json = Path(tmp) / "l113_report.json"
            rc = run_cli(["--repo-root", str(_REPO_ROOT), "--json-out", str(out_json), "--quiet"])
            self.assertEqual(rc, 0)
            payload = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertEqual(payload["summary"]["extracted_sources_count"], 11)
            self.assertEqual(payload["summary"]["total_required_sources"], 11)
            self.assertEqual(len(payload["summary"]["channels_covered"]), 7)
            self.assertLessEqual(payload["summary"]["elapsed_seconds"], 5.0)


if __name__ == "__main__":
    unittest.main()
