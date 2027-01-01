# 【模块职责】验证 L113 双轨定价、下取整钳位、有理数堆叠单价、第 6 类手续费舍入归零与统一门面 CLI 整合。
# 【上游入口与下游输出】通过标准库 unittest 执行，调用 l113_formula_extractor 与 l113_arbitrage_cycle_finder 核对真实 Lua 配方与三引擎联合审计。
# 【线程模型与不变量】纯离线只读单元测试，零第三方依赖，仅写临时目录；所有净收益率误差断言严格 < 1e-6，2000 节点耗时 <= 5s。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增靶场用例须同时保留对照组，运行 python3 -m unittest discover -s tools/balance_simulator -p "test_l113_*.py" -v 验证通过。

from __future__ import annotations

from fractions import Fraction
import json
import math
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest

_SIM_DIR = Path(__file__).resolve().parent
_REPO_ROOT = _SIM_DIR.parent.parent
if str(_SIM_DIR) not in sys.path:
    sys.path.insert(0, str(_SIM_DIR))

from l113_arbitrage_cycle_finder import (
    UNIFIED_CHANNELS,
    DiscreteTradeSpec,
    ExchangeEdge,
    ShopOffer,
    build_continuous_fee_edge,
    build_shop_edges,
    exact_unit_buy_price,
    expand_discrete_fee_edges,
    find_arbitrage_cycles,
    legacy_truncated_unit_buy_price,
    run_cli,
    run_unified_audit,
)
from l113_arbitrage_fixtures import (
    all_six_classic_fixtures,
    fixture_clean_control,
    fixture_large_scale_benchmark,
)
from l113_channel_models import (
    CHANNEL_ENCHANT_REFORGE,
    EconomySnapshot,
    EnchantReforgeRule,
    NpcShopOffer,
)
from l113_formula_extractor import (
    DualTrackFormulaEvaluator,
    default_formula_dir,
    read_lua_text,
)


def _three_hop_base_edges() -> list[ExchangeEdge]:
    return [
        ExchangeEdge(
            from_asset="GOLD",
            to_asset="TOKEN_A",
            rate=Fraction(1, 10),
            config_key="Exchange:GOLD_TO_A",
        ),
        ExchangeEdge(
            from_asset="TOKEN_A",
            to_asset="TOKEN_B",
            rate=Fraction(1, 1),
            config_key="Exchange:A_TO_B",
        ),
    ]


class TestL113DualTrackFormulasAndRationalAudit(unittest.TestCase):
    """原 PR #1491 双轨定价、钳位、有理数单价与第 6 类舍入归零套利回归测试（纯标准库 unittest）。"""

    evaluator: DualTrackFormulaEvaluator

    @classmethod
    def setUpClass(cls) -> None:
        cls.evaluator = DualTrackFormulaEvaluator.from_formula_dir()

    def test_cp949_lua_scripts_decode_without_error(self) -> None:
        """确认含 CP949/EUC-KR 韩文注释的真实 Lua 配方脚本可稳定跨平台解码。"""
        formula_dir = default_formula_dir()
        for name in ("PriceTable.lua", "GetPrice.lua", "GetDisassembleFee.lua", "Enhance.lua"):
            text = read_lua_text(formula_dir / name)
            self.assertGreater(len(text), 100)
        self.assertIn("GetSellPrice", read_lua_text(formula_dir / "GetPrice.lua"))
        self.assertIn("ItemPriceRateByGrade", read_lua_text(formula_dir / "PriceTable.lua"))

    def test_lv60_rare_disassemble_and_enhance_fee_floor_clamping(self) -> None:
        """核对 lv60 RARE 装备卖价强制 1 金币，分解费跌破 1 金币并经 floor/max(1, fee) 钳位。"""
        ev = self.evaluator
        self.assertEqual(ev.get_sell_price(60, "RARE", "EQUIPMENT", mode="vanilla"), 1)
        self.assertEqual(ev.get_sell_price(65, "RARE", "EQUIPMENT", mode="vanilla"), 1)
        self.assertEqual(ev.get_sell_price(65, "LEGENDARY", "EQUIPMENT", mode="vanilla"), 3705)

        rare_quote = ev.get_disassemble_fee("Weapon_Lv60_Rare", 60, "RARE")
        self.assertEqual(rare_quote.matched_branch, "equipment_default")
        self.assertLess(rare_quote.raw_fee, 1.0)
        self.assertAlmostEqual(rare_quote.raw_fee, 1.0 / 1.2 * 2.0 / 2.5 * 0.3, delta=1e-12)
        self.assertEqual(rare_quote.lua_fee, 1.0)
        self.assertEqual(rare_quote.java_fee, 1)

        low_quote = ev.get_disassemble_fee("Weapon_Lv60_Low", 60, "LOW")
        self.assertAlmostEqual(low_quote.raw_fee, 0.1, delta=1e-12)
        self.assertEqual(low_quote.java_fee, 1)

        enh_rare = ev.get_enhance_fee(60, "RARE", 0, equip_part=1)
        expected_lua_rare = 1.0 / 1.2 * 2.0 / 2.5 * 10.0 * 0.8 * 0.95 * 0.8 * 0.5
        self.assertAlmostEqual(enh_rare.raw_lua_fee, expected_lua_rare, delta=1e-12)
        self.assertEqual(enh_rare.vanilla_java_fee, max(1, int(math.floor(expected_lua_rare))))
        self.assertEqual(enh_rare.vanilla_java_fee, 2)
        self.assertEqual(enh_rare.solo_fee, 10 + 2 * 60 + 5 * 0)

        enh_low = ev.get_enhance_fee(60, "LOW", 0, equip_part=1)
        self.assertLess(enh_low.raw_lua_fee, 1.1)
        self.assertEqual(enh_low.vanilla_java_fee, 1)

    def test_disassemble_craft_gamble_short_circuit_order(self) -> None:
        """核对 GetDisassembleFee.lua L65/L77 的 CraftGamble 短路优先于 GoldGamble 等分支。"""
        ev = self.evaluator
        combo = ev.get_disassemble_fee("Box_CraftGamble_GoldGamble", 60, "RARE")
        self.assertEqual(combo.matched_branch, "craft_gamble_l65")
        self.assertEqual(combo.java_fee, 300)

        gold_gamble = ev.get_disassemble_fee("Box_GoldGamble", 60, "RARE")
        self.assertEqual(gold_gamble.matched_branch, "gold_gamble")
        self.assertEqual(gold_gamble.java_fee, 10)

        halloween = ev.get_disassemble_fee("Event_Halloween_TreasureBox_15_1", 15, "LOW")
        self.assertEqual(halloween.matched_branch, "halloween_15_1")
        self.assertEqual(halloween.java_fee, 5 * 290)

    def test_enhance_artifact_and_pet_branches(self) -> None:
        """核对 Enhance.lua 新神器与宠物专属分支以及光属性强化固定费。"""
        ev = self.evaluator
        artifact = ev.get_enhance_fee(70, "LEGENDARY", 12, equip_part=15)
        self.assertEqual(artifact.branch, "artifact_new")
        self.assertAlmostEqual(artifact.raw_lua_fee, 16000.0 * 2.5 * 3.7, delta=1e-9)

        pet = ev.get_enhance_fee(60, "RARE", 3, equip_part=27)
        self.assertEqual(pet.branch, "pet")
        self.assertAlmostEqual(pet.raw_lua_fee, (8000 + 2000 * 4) * 2, delta=1e-9)
        self.assertEqual(ev.get_light_enhance_fee(), 400)

    def test_vanilla_vs_solo_dual_track_sell_price_and_arbitrage(self) -> None:
        """核对 vanilla 与 solo 双轨卖价差异及单机缺省卖价回退触发的套利环。"""
        ev = self.evaluator
        self.assertEqual(ev.get_sell_price(60, "RARE", "EQUIPMENT", mode="vanilla"), 1)
        self.assertEqual(ev.get_sell_price(60, "RARE", "EQUIPMENT", mode="solo"), 480)

        with self.assertRaisesRegex(ValueError, "No supported canonical selling price"):
            ev.resolve_town_shop_sell_price(None, 60, "RARE", "EQUIPMENT", mode="vanilla")

        self.assertEqual(ev.resolve_town_shop_sell_price(None, 60, "RARE", "EQUIPMENT", mode="solo"), 480)
        self.assertEqual(ev.resolve_town_shop_sell_price(200, 60, "RARE", "EQUIPMENT", mode="solo"), 200)

        offers = [
            ShopOffer(
                config_key="SellItem:SOLO_FALLBACK_LV60_RARE",
                item_id="Weapon_Lv60_Rare",
                buy_gold=400,
                stack_count=1,
                explicit_sell_price=None,
                can_sell=True,
                level=60,
                grade="RARE",
                category="EQUIPMENT",
            )
        ]
        self.assertEqual(find_arbitrage_cycles(build_shop_edges(offers, ev, mode="vanilla")), [])

        solo_cycles = find_arbitrage_cycles(build_shop_edges(offers, ev, mode="solo"))
        self.assertEqual(len(solo_cycles), 1)
        cycle = solo_cycles[0]
        self.assertEqual(cycle.hop_count, 2)
        self.assertEqual(cycle.affected_config_keys, ("SellItem:SOLO_FALLBACK_LV60_RARE",))
        self.assertEqual(cycle.net_return, Fraction(80, 400))
        self.assertAlmostEqual(cycle.net_return_float, 0.2, delta=1e-6)

    def test_non_divisible_stack_exact_rational_unit_price(self) -> None:
        """核对非整除堆叠商品(buyGold=5, stackCount=2)有理数单价 5/2 与整数截断 2 的差异。"""
        ev = self.evaluator
        exact_price = exact_unit_buy_price(5, 2)
        truncated_price = legacy_truncated_unit_buy_price(5, 2)
        self.assertEqual(exact_price, Fraction(5, 2))
        self.assertEqual(truncated_price, 2)
        self.assertGreater(exact_price, truncated_price)

        safe_offer = ShopOffer("SellItem:STACK_5_FOR_2_SAFE", "Herb_Bundle", 5, 2, 2)
        self.assertEqual(find_arbitrage_cycles(build_shop_edges([safe_offer], ev, mode="vanilla")), [])

        arb_offer = ShopOffer("SellItem:STACK_5_FOR_2_ARB", "Herb_Bundle_Arb", 5, 2, 3)
        cycles = find_arbitrage_cycles(build_shop_edges([arb_offer], ev, mode="vanilla"))
        self.assertEqual(len(cycles), 1)
        self.assertEqual(cycles[0].net_return, Fraction(1, 5))
        self.assertAlmostEqual(cycles[0].net_return_float, 0.2, delta=1e-6)

    def test_class6_fee_rounding_to_zero_split_batch_arbitrage(self) -> None:
        """第 6 类靶场注入用例：大额连续费率无套利，小额 q=1 触发 floor(fee)==0 刷金必须 100% 检出。"""
        buy_offer = ShopOffer("SellItem:CLASS6_STACK_BUY_19_FOR_2", "Token_Bead", 19, 2, None, can_sell=False)
        buy_edges = build_shop_edges([buy_offer], self.evaluator, mode="vanilla")
        sell_spec = DiscreteTradeSpec(
            from_asset="ITEM:Token_Bead",
            to_asset="GOLD",
            gross_rate=Fraction(10, 1),
            fee_rate=Fraction(8, 100),
            config_key="AuctionFee:CLASS6_TOKEN_BEAD_SELL",
            min_batch=1,
            max_probe_batch=10,
            fee_rounding="floor",
            fee_basis="output",
        )
        continuous_edge = build_continuous_fee_edge(sell_spec)
        self.assertIsNotNone(continuous_edge)
        self.assertEqual(find_arbitrage_cycles(buy_edges + [continuous_edge]), [])

        discrete_edges = expand_discrete_fee_edges(sell_spec)
        self.assertTrue(any(edge.zero_fee_triggered and edge.batch_size == 1 for edge in discrete_edges))

        cycles = find_arbitrage_cycles(buy_edges + discrete_edges)
        self.assertEqual(len(cycles), 1)
        best = cycles[0]
        self.assertTrue(best.uses_zero_fee_rounding)
        self.assertEqual(best.audit_category, "fee_rounding_to_zero")
        self.assertEqual(best.hop_count, 2)
        self.assertEqual(set(best.nodes), {"GOLD", "ITEM:Token_Bead"})
        self.assertEqual(
            set(best.affected_config_keys),
            {"SellItem:CLASS6_STACK_BUY_19_FOR_2", "AuctionFee:CLASS6_TOKEN_BEAD_SELL"},
        )
        expected_return = Fraction(1, 19)
        self.assertEqual(best.net_return, expected_return)
        self.assertAlmostEqual(best.net_return_float, float(expected_return), delta=1e-6)

    def test_class6_three_hop_currency_rounding_arbitrage(self) -> None:
        """第 6 类 3 跳货币转换舍入归零环：验证最短路径与精确净收益率。"""
        base_edges = _three_hop_base_edges()
        vulnerable_spec = DiscreteTradeSpec(
            from_asset="TOKEN_B",
            to_asset="GOLD",
            gross_rate=Fraction(21, 2),
            fee_rate=Fraction(9, 100),
            config_key="ExchangeFee:B_TO_GOLD_FLOOR",
            min_batch=1,
            max_probe_batch=10,
            fee_rounding="floor",
            fee_basis="output",
        )
        continuous = build_continuous_fee_edge(vulnerable_spec)
        self.assertIsNotNone(continuous)
        self.assertEqual(find_arbitrage_cycles(base_edges + [continuous]), [])

        cycles = find_arbitrage_cycles(base_edges + expand_discrete_fee_edges(vulnerable_spec))
        self.assertEqual(len(cycles), 1)
        best = cycles[0]
        self.assertEqual(best.hop_count, 3)
        self.assertTrue(best.uses_zero_fee_rounding)
        self.assertEqual(best.net_return, Fraction(1, 20))
        self.assertAlmostEqual(best.net_return_float, 0.05, delta=1e-6)
        self.assertEqual(
            set(best.affected_config_keys),
            {"Exchange:GOLD_TO_A", "Exchange:A_TO_B", "ExchangeFee:B_TO_GOLD_FLOOR"},
        )

    def test_class6_clamped_min_1_fee_prevents_rounding_arbitrage(self) -> None:
        """第 6 类对照组：采用 floor_min_1 钳位下限时不会误报套利环。"""
        clamped_spec = DiscreteTradeSpec(
            from_asset="TOKEN_B",
            to_asset="GOLD",
            gross_rate=Fraction(21, 2),
            fee_rate=Fraction(9, 100),
            config_key="ExchangeFee:B_TO_GOLD_CLAMPED",
            min_batch=1,
            max_probe_batch=10,
            fee_rounding="floor_min_1",
            fee_basis="output",
        )
        self.assertEqual(find_arbitrage_cycles(_three_hop_base_edges() + expand_discrete_fee_edges(clamped_spec)), [])


class TestL113UnifiedFacadeAndCLI(unittest.TestCase):
    """验证主入口 l113_arbitrage_cycle_finder 统一门面、模块/脚本双模式 CLI 及三套件跨引擎整合。"""

    def test_cli_help_via_module_and_script(self) -> None:
        """验证 python3 -m 与脚本直跑 --help 均返回退出码 0，无裸导入崩溃。"""
        for cmd in (
            [sys.executable, "-m", "tools.balance_simulator.l113_arbitrage_cycle_finder", "--help"],
            [sys.executable, str(_SIM_DIR / "l113_arbitrage_cycle_finder.py"), "--help"],
        ):
            with self.subTest(cmd=cmd[1]):
                proc = subprocess.run(cmd, cwd=str(_REPO_ROOT), capture_output=True, text=True, check=False)
                self.assertEqual(proc.returncode, 0, proc.stderr)
                self.assertIn("--repo-root", proc.stdout)
                self.assertIn("--json-out", proc.stdout)

    def test_cli_baseline_report_covers_11_sources_and_7_channels(self) -> None:
        """验证主入口 CLI 实跑仓库基线输出 sources_extracted==11、7 类通道（含 enchant_reforge）与有理数审计。"""
        with tempfile.TemporaryDirectory() as tmp:
            out_path = Path(tmp) / "l113_report.json"
            proc = subprocess.run(
                [
                    sys.executable,
                    "-m",
                    "tools.balance_simulator.l113_arbitrage_cycle_finder",
                    "--repo-root",
                    str(_REPO_ROOT),
                    "--json-out",
                    str(out_path),
                    "--quiet",
                ],
                cwd=str(_REPO_ROOT),
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            payload = json.loads(out_path.read_text(encoding="utf-8"))
            self.assertEqual(payload["sources_extracted"], 11)
            self.assertEqual(payload["total_required_sources"], 11)
            self.assertEqual(payload["summary"]["extracted_sources_count"], 11)
            self.assertEqual(set(payload["channels_covered"]), set(UNIFIED_CHANNELS))
            self.assertIn(CHANNEL_ENCHANT_REFORGE, payload["channels_covered"])
            self.assertGreater(payload["rational_discrete_audit"]["edge_count"], 0)
            self.assertEqual(payload["summary"]["status"], "CLEAN")
            self.assertLessEqual(payload["summary"]["elapsed_seconds"], 5.0)

    def test_unified_facade_detects_all_six_classes_and_enchant_reforge(self) -> None:
        """验证统一门面可同时覆盖 6 类经典套利、PR #1491 第 6 类有理数舍入归零与 PR #1508 附魔重铸套利。"""
        for fx in all_six_classic_fixtures():
            with self.subTest(fixture=fx.fixture_id):
                report = run_unified_audit(repo_root=_REPO_ROOT, economy_spec=fx.spec)
                self.assertEqual(report["summary"]["status"], "ARBITRAGE_DETECTED")
                pr1503_hits = [a for a in report["arbitrages"] if a["engine"] == "pr1503_spfa_lp"]
                self.assertTrue(pr1503_hits)
                self.assertAlmostEqual(pr1503_hits[0]["net_roi"], fx.expected_net_roi, delta=1e-6)

        enchant_snap = EconomySnapshot(
            npc_offers=(
                NpcShopOffer("A_1", "Armor_Base", buy_gold=200.0, unit_sell_price=100.0),
                NpcShopOffer("SC", "Enchant_Scroll", buy_gold=50.0, unit_sell_price=20.0),
            ),
            enchant_reforge_rules=(
                EnchantReforgeRule(
                    "ENC_01", "Armor_Base", "enc_atk", gold_fee=30.0,
                    consumed_items={"Enchant_Scroll": 1.0}, success_probability=0.5, result_sell_price=450.0,
                ),
            ),
        )
        buy_offer = ShopOffer("SellItem:CLASS6_UNIFIED", "Token_Bead", 19, 2, None, can_sell=False)
        sell_spec = DiscreteTradeSpec(
            from_asset="ITEM:Token_Bead",
            to_asset="GOLD",
            gross_rate=Fraction(10, 1),
            fee_rate=Fraction(8, 100),
            config_key="AuctionFee:CLASS6_UNIFIED",
            min_batch=1,
            max_probe_batch=10,
            fee_rounding="floor",
            fee_basis="output",
        )
        joint = run_unified_audit(
            repo_root=_REPO_ROOT,
            economy_spec=fixture_clean_control().spec,
            economy_snapshot=enchant_snap,
            shop_offers=[buy_offer],
            discrete_specs=[sell_spec],
        )
        self.assertEqual(joint["summary"]["status"], "ARBITRAGE_DETECTED")
        enchant_hits = [a for a in joint["arbitrages"] if CHANNEL_ENCHANT_REFORGE in a["channels"]]
        zero_fee_hits = [a for a in joint["arbitrages"] if a["uses_zero_fee_rounding"]]
        self.assertEqual(len(enchant_hits), 1)
        self.assertAlmostEqual(enchant_hits[0]["net_roi"], 90.0 / 360.0, delta=1e-6)
        self.assertEqual(len(zero_fee_hits), 1)
        self.assertAlmostEqual(zero_fee_hits[0]["net_roi"], float(Fraction(1, 19)), delta=1e-6)

    def test_unified_facade_2000_node_scale_under_5_seconds(self) -> None:
        """验证统一门面在 2000+ 节点规模下总耗时 <= 5.0 秒且净收益率误差 < 1e-6。"""
        fx = fixture_large_scale_benchmark(num_nodes=2100, target_edges=6500)
        t0 = time.perf_counter()
        report = run_unified_audit(repo_root=_REPO_ROOT, economy_spec=fx.spec)
        elapsed = time.perf_counter() - t0
        self.assertGreaterEqual(report["summary"]["node_count"], 2000)
        self.assertLessEqual(elapsed, 5.0, f"Unified audit took {elapsed:.3f}s > 5.0s")
        self.assertEqual(report["summary"]["status"], "ARBITRAGE_DETECTED")
        self.assertAlmostEqual(report["arbitrages"][0]["net_roi"], fx.expected_net_roi, delta=1e-6)

    def test_run_cli_in_process_returns_zero(self) -> None:
        """验证进程内调用 run_cli 可直接产出有效 JSON 报告。"""
        with tempfile.TemporaryDirectory() as tmp:
            out_path = Path(tmp) / "inproc.json"
            self.assertEqual(run_cli(["--repo-root", str(_REPO_ROOT), "--json-out", str(out_path), "--quiet"]), 0)
            data = json.loads(out_path.read_text(encoding="utf-8"))
            self.assertEqual(data["sources_extracted"], 11)
            self.assertEqual(len(data["channels_covered"]), 7)


if __name__ == "__main__":
    unittest.main()
