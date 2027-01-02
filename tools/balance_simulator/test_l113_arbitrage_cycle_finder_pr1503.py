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

from l113_arbitrage_cycle_finder_pr1503 import (
    ALL_CHANNELS,
    EconomyEdge,
    EconomySpec,
    HyperAction,
    _project_edges_to_hyper_actions,
    build_repo_economy_spec,
    run_cli,
    scan_economy,
)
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
from l113_lp_simplex import maximize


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

    def test_cross_channel_sqlite_xml_arbitrage_detected_exact_roi(self) -> None:
        """回归验证：SQLite 买原料 + XML R_ARB 合成 + SQLite 卖店 (+3900% ROI) 必须被检出且误差 < 1e-6。"""
        rules = extract_economy_rules(_REPO_ROOT)
        sqlite_data = {
            "items": [
                {"Id": "Mat_X", "BuyPrice": 10.0, "SellPrice": 5.0},
                {"Id": "Mat_Y", "BuyPrice": 10.0, "SellPrice": 5.0},
                {"Id": "Sword_Arb", "BuyPrice": 5000.0, "SellPrice": 1000.0},
            ]
        }
        xml_recipes = [
            {
                "shop": "ShopArb",
                "recipe_id": "R_ARB",
                "materials": {"Mat_X": 1, "Mat_Y": 1},
                "output_item": "Sword_Arb",
                "output_count": 1,
                "required_gold": 5.0,
            }
        ]
        spec = build_repo_economy_spec(rules, sqlite_data=sqlite_data, xml_recipes=xml_recipes)
        report = scan_economy(spec)
        self.assertEqual(report["status"], "ARBITRAGE_DETECTED")
        self.assertGreaterEqual(report["arbitrage_count"], 1)
        lp_findings = [f for f in report["arbitrages"] if f["detector"] == "hypergraph_lp"]
        self.assertEqual(len(lp_findings), 1)
        finding = lp_findings[0]
        self.assertLess(abs(finding["net_roi"] - 39.0), 1e-6)
        self.assertLess(abs(finding["unit_cycle_net_gold"] - 975.0), 1e-6)
        steps = finding["steps"]
        self.assertTrue(any("Mat_X" in s["outputs"] and "GOLD" in s["inputs"] for s in steps))
        self.assertTrue(any("Mat_Y" in s["outputs"] and "GOLD" in s["inputs"] for s in steps))
        self.assertTrue(any("R_ARB" in str(s["action"]) and "Sword_Arb" in s["outputs"] for s in steps))
        self.assertTrue(any("Sword_Arb" in s["inputs"] and "GOLD" in s["outputs"] for s in steps))

    def test_cross_channel_baseline_lv1_to_lv75_xml_arbitrage_detected(self) -> None:
        """回归验证：基线 Equip_Lv1_LOW 经 XML 合成 10x Equip_Lv75_LEGENDARY 跨通道套利必须检出。"""
        rules = extract_economy_rules(_REPO_ROOT)
        xml_recipes = [
            {
                "shop": "ShopArb",
                "recipe_id": "R_LV1_TO_LV75",
                "materials": {"Equip_Lv1_LOW": 1},
                "output_item": "Equip_Lv75_LEGENDARY",
                "output_count": 10,
                "required_gold": 0.0,
            }
        ]
        spec = build_repo_economy_spec(rules, sqlite_data=None, xml_recipes=xml_recipes)
        report = scan_economy(spec)
        self.assertEqual(report["status"], "ARBITRAGE_DETECTED")
        self.assertGreaterEqual(report["arbitrage_count"], 1)
        lp_findings = [f for f in report["arbitrages"] if f["detector"] == "hypergraph_lp"]
        self.assertEqual(len(lp_findings), 1)
        finding = lp_findings[0]
        self.assertGreater(finding["net_roi"], 1000.0)
        steps = finding["steps"]
        self.assertTrue(any("Equip_Lv1_LOW" in s["outputs"] and "GOLD" in s["inputs"] for s in steps))
        self.assertTrue(any("R_LV1_TO_LV75" in str(s["action"]) for s in steps))
        self.assertTrue(any("Equip_Lv75_LEGENDARY" in s["inputs"] and "GOLD" in s["outputs"] for s in steps))

    def test_default_repo_snapshot_clean_and_fast(self) -> None:
        """阴性对照：未注入异常的默认仓库快照必须返回 CLEAN 且耗时 <= 5.0s。"""
        rules = extract_economy_rules(_REPO_ROOT)
        spec = build_repo_economy_spec(rules)
        t0 = time.perf_counter()
        report = scan_economy(spec)
        elapsed = time.perf_counter() - t0
        self.assertEqual(report["status"], "CLEAN")
        self.assertEqual(report["arbitrage_count"], 0)
        self.assertLessEqual(elapsed, 5.0, f"Default repo snapshot took {elapsed:.3f}s > 5.0s limit")

    def test_projected_edges_dedup_and_no_duplicate_spfa_lp_report(self) -> None:
        """验证有向边投影去重，且纯单边套利环不会被 SPFA 与 LP 重复上报。"""
        manual_buy = HyperAction("buy_mat", {"GOLD": 10.0}, {"Mat_A": 1.0}, 0.0, "npc_shop_buy_sell", "ItemInfo:Mat_A")
        edges = [
            EconomyEdge("GOLD", "Mat_A", 0.1, 0.0, "npc_shop_buy_sell", "ItemInfo:Mat_A"),
            EconomyEdge("Mat_A", "GOLD", 20.0, 0.0, "npc_shop_buy_sell", "GetPrice.lua:Mat_A"),
            EconomyEdge("Mat_A", "GOLD", 0.0, 0.0, "npc_shop_buy_sell", "Invalid:ZeroRate"),
        ]
        projected = _project_edges_to_hyper_actions(edges, [manual_buy])
        self.assertEqual(len(projected), 1)
        self.assertEqual(projected[0].table_key, "GetPrice.lua:Mat_A")

        # 纯单边套利环 + 无套利的多输入动作：仅应由 SPFA 上报 1 次，LP 不重复上报纯单边环
        spec = EconomySpec(
            "spfa_only_no_lp_dup",
            edges=[
                EconomyEdge("GOLD", "Item_X", 0.01, 0.0, "npc_shop_buy_sell", "ItemInfo:Item_X", base_gold=100.0),
                EconomyEdge("Item_X", "GOLD", 125.0, 0.0, "npc_shop_buy_sell", "GetPrice.lua:Item_X"),
            ],
            hyper_actions=[
                HyperAction("safe_disassemble", {"Item_X": 1.0}, {"Dead_Dust": 1.0}, 50.0, "disassembly", "Dis:Item_X"),
            ],
        )
        report = scan_economy(spec)
        self.assertEqual(report["status"], "ARBITRAGE_DETECTED")
        self.assertEqual(report["arbitrage_count"], 1)
        self.assertEqual(report["arbitrages"][0]["detector"], "spfa_cycle")


if __name__ == "__main__":
    unittest.main()
