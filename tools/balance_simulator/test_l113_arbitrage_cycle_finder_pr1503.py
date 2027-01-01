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
    audit_server_economy,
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

    def test_disassemble_jackpot_rate_matches_original_lua(self) -> None:
        rules = extract_economy_rules(_REPO_ROOT)
        self.assertAlmostEqual(rules.disassemble_jackpot_rate, 0.05, places=9)
        lua_source = next(s for s in rules.sources if s.name == "GetDisassembleOutputId.lua")
        self.assertAlmostEqual(float(lua_source.highlights["jackpot_threshold"]), 0.05, places=9)
        self.assertEqual(
            rules.artifact_disassemble_jackpot_rates,
            {
                "LOW": 0.15,
                "MIDDLE": 0.18,
                "HIGH": 0.23,
                "RARE": 0.35,
                "LEGENDARY": 0.12,
                "MYTH": 0.1,
                "HEAVEN": 0.1,
            },
        )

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

    def test_sqlite_disassembly_arbitrage_detected_end_to_end(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            db_path = Path(tmp) / "disassembly_arb.db"
            conn = sqlite3.connect(db_path)
            conn.execute("CREATE TABLE ItemInfo (Id TEXT, ItemLevel INT, Grade TEXT, InventoryTab TEXT, BuyPrice REAL, SellPrice REAL)")
            conn.execute("CREATE TABLE ItemDisassemblyInfo (row_id INT, Id TEXT)")
            conn.execute("CREATE TABLE DisassemblyOutput (_parent_row_id TEXT, _parent_table TEXT, ItemId TEXT, QuantityRange TEXT)")
            conn.executemany(
                "INSERT INTO ItemInfo VALUES (?, ?, ?, ?, ?, ?)",
                [
                    ("Item_Salvage_Box", 30, "LOW", "EQUIPMENT_TAB", 100.0, 20.0),
                    ("Mat_A", 1, "LOW", "COMMON_TAB", 0.0, 40.0),
                    ("Mat_B", 1, "LOW", "COMMON_TAB", 0.0, 30.0),
                    ("Mat_C", 1, "LOW", "COMMON_TAB", 0.0, 10.0),
                ],
            )
            conn.execute("INSERT INTO ItemDisassemblyInfo VALUES (1, 'Item_Salvage_Box')")
            conn.executemany(
                "INSERT INTO DisassemblyOutput VALUES (?, ?, ?, ?)",
                [
                    ("1", "ItemDisassemblyInfo", "Mat_A", "1~3"),
                    ("1", "ItemDisassemblyInfo", "Mat_B", "1-3"),
                    ("1", "ItemDisassemblyInfo", "Mat_C", "2"),
                ],
            )
            conn.commit()
            conn.close()

            report = audit_server_economy(_REPO_ROOT, sqlite_db=db_path)
            self.assertEqual(report["status"], "ARBITRAGE_DETECTED")
            lp_findings = [f for f in report["arbitrages"] if f["detector"] == "hypergraph_lp"]
            self.assertEqual(len(lp_findings), 1)
            finding = lp_findings[0]
            self.assertIn("ItemDisassemblyInfo:Item_Salvage_Box", finding["affected_table_keys"])
            # Cost = 100 (buy) + 1 (min disassemble fee), Revenue = 2*40 + 2*30 + 2*10 = 160 -> net 59 / 101
            self.assertLess(abs(finding["net_roi"] - (59.0 / 101.0)), 1e-6)

    def test_sqlite_direct_purchase_gold_and_dia_arbitrage_detected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            gold_db = Path(tmp) / "dp_gold.db"
            conn = sqlite3.connect(gold_db)
            conn.execute("CREATE TABLE ItemInfo (Id TEXT, ItemLevel INT, Grade TEXT, InventoryTab TEXT, BuyPrice REAL, SellPrice REAL)")
            conn.execute(
                "CREATE TABLE direct_purchase_product (oid_product INT, product_id TEXT, item_count INT, "
                "price REAL, discount_price REAL, is_cash_usable INT, is_gold_usable INT, enabled INT)"
            )
            conn.execute("INSERT INTO ItemInfo VALUES ('Item_Gold_Promo', 1, 'LOW', 'COMMON_TAB', 500.0, 80.0)")
            conn.execute("INSERT INTO direct_purchase_product VALUES (7001, 'Item_Gold_Promo', 2, 300.0, 100.0, 0, 1, 1)")
            conn.commit()
            conn.close()

            gold_report = audit_server_economy(_REPO_ROOT, sqlite_db=gold_db)
            self.assertEqual(gold_report["status"], "ARBITRAGE_DETECTED")
            gold_spfa = next(f for f in gold_report["arbitrages"] if f["detector"] == "spfa_cycle")
            self.assertIn("direct_purchase_product:7001", gold_spfa["affected_table_keys"])
            # Unit price = 100 / 2 = 50g, Sell = 80g -> ROI = (80 - 50) / 50 = 0.60
            self.assertLess(abs(gold_spfa["net_roi"] - 0.60), 1e-6)

            dia_db = Path(tmp) / "dp_dia.db"
            conn = sqlite3.connect(dia_db)
            conn.execute("CREATE TABLE ItemInfo (Id TEXT, ItemLevel INT, Grade TEXT, InventoryTab TEXT, BuyPrice REAL, SellPrice REAL)")
            conn.execute(
                "CREATE TABLE direct_purchase_product (oid_product INT, product_id TEXT, item_count INT, "
                "price REAL, discount_price REAL, is_cash_usable INT, is_gold_usable INT, enabled INT)"
            )
            conn.execute("INSERT INTO ItemInfo VALUES ('Item_Dia_Promo', 1, 'LOW', 'COMMON_TAB', 5000.0, 2000.0)")
            conn.execute("INSERT INTO direct_purchase_product VALUES (7002, 'Item_Dia_Promo', 1, 10.0, 0.0, 1, 0, 1)")
            conn.commit()
            conn.close()

            dia_report = audit_server_economy(_REPO_ROOT, sqlite_db=dia_db)
            self.assertEqual(dia_report["status"], "ARBITRAGE_DETECTED")
            dia_spfa = next(f for f in dia_report["arbitrages"] if f["detector"] == "spfa_cycle")
            self.assertIn("direct_purchase_product:7002", dia_spfa["affected_table_keys"])
            # GOLD -> DIA (0.0095) -> Item_Dia_Promo (1/10) -> GOLD (2000) => 1.9 => ROI = 0.9
            self.assertLess(abs(dia_spfa["net_roi"] - 0.90), 1e-6)

    def test_sqlite_dirty_rows_skipped_safely_with_warning(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            dirty_db = Path(tmp) / "dirty.db"
            conn = sqlite3.connect(dirty_db)
            conn.execute("CREATE TABLE ItemInfo (Id TEXT, ItemLevel INT, Grade TEXT, InventoryTab TEXT, BuyPrice REAL, SellPrice REAL)")
            conn.execute("CREATE TABLE ItemDisassemblyInfo (row_id INT, Id TEXT)")
            conn.execute("CREATE TABLE DisassemblyOutput (_parent_row_id TEXT, _parent_table TEXT, ItemId TEXT, QuantityRange TEXT)")
            conn.execute(
                "CREATE TABLE direct_purchase_product (oid_product INT, product_id TEXT, item_count INT, "
                "price REAL, discount_price REAL, is_cash_usable INT, is_gold_usable INT, enabled INT)"
            )
            conn.execute("INSERT INTO ItemInfo VALUES ('Item_Safe', 1, 'LOW', 'COMMON_TAB', 200.0, 10.0)")
            conn.execute("INSERT INTO ItemDisassemblyInfo VALUES (1, 'Item_Safe')")
            conn.executemany(
                "INSERT INTO DisassemblyOutput VALUES (?, ?, ?, ?)",
                [
                    ("1", "ItemDisassemblyInfo", "Mat_Bad1", ""),
                    ("1", "ItemDisassemblyInfo", "Mat_Bad2", "not_a_number"),
                    ("1", "ItemDisassemblyInfo", "Mat_Bad3", "5~1"),
                    ("1", "ItemDisassemblyInfo", "Mat_Bad4", "0"),
                ],
            )
            conn.executemany(
                "INSERT INTO direct_purchase_product VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                [
                    (8001, "Item_Safe", 1, 0.0, 0.0, 0, 1, 1),
                    (8002, "Item_Safe", 0, 100.0, 0.0, 0, 1, 1),
                    (8003, "Item_Safe", 1, -50.0, -10.0, 1, 1, 1),
                ],
            )
            conn.commit()
            conn.close()

            with self.assertLogs("l113_arbitrage_cycle_finder_pr1503", level="WARNING") as logs:
                report = audit_server_economy(_REPO_ROOT, sqlite_db=dirty_db)
            self.assertEqual(report["status"], "CLEAN")
            self.assertGreaterEqual(len(logs.output), 7)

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
