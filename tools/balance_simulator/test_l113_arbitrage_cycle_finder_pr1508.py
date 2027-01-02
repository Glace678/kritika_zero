# 【模块职责】验证 l113 全通道图与超图套利审计器的 7 大通道检出率、公平零误报、精度与性能门禁。
# 【上游入口与下游输出】直接调用 l113_arbitrage_cycle_finder_pr1508、l113_enhance_markov 与数据模型执行单元测试。
# 【线程模型与不变量】所有测试用例均使用内存隔离快照，不读写数据库或修改任何存量服务端文件。
# 【安全修改指南】新增通道或修复策略时，必须成对补充注入套利与公平对照用例并验证净收益率误差 < 1e-6。
"""Unit tests for the l113 offline full-channel graph and hypergraph arbitrage auditor."""

from __future__ import annotations

import json
from pathlib import Path
import sys
import unittest

_HERE = str(Path(__file__).resolve().parent)
if _HERE not in sys.path:
    sys.path.insert(0, _HERE)

from l113_arbitrage_cycle_finder_pr1508 import audit_economy, format_report_json
from l113_channel_models import (
    ALL_CHANNELS,
    CHANNEL_BUYBACK,
    CHANNEL_CRAFTING,
    CHANNEL_DIRECT_EXCHANGE,
    CHANNEL_DISASSEMBLE,
    CHANNEL_ENCHANT_REFORGE,
    CHANNEL_ENHANCE,
    CHANNEL_NPC_TRADE,
    NODE_DIA,
    NODE_GOLD,
    SOLO_DISASSEMBLE_BONUS_ITEM,
    BuyBackRule,
    CashExchangeTier,
    CraftRecipe,
    DirectPurchaseOffer,
    DisassembleOutputEntry,
    DisassembleRule,
    EconomySnapshot,
    EnchantReforgeRule,
    EnhancePlan,
    NpcShopOffer,
)
from l113_enhance_markov import (
    HIGH_TIER_LIMITS,
    cumulative_chain_expectation,
    high_tier_prd_profile,
    solo_enhance_chance_bps,
    solo_enhance_fee,
    solo_level_expected_attempts,
    step_expectation,
    vanilla_enhance_chance_bps,
    vanilla_enhance_fee,
)


class TestEnhanceMarkovFormulas(unittest.TestCase):
    """Verify faithful parity with SoloEconomy.java, EnhanceService.java, and EnhancementChain.java."""

    def test_solo_fee_chance_and_absorbing_attempts(self) -> None:
        self.assertEqual(solo_enhance_fee(50, 0), 110)
        self.assertEqual(solo_enhance_fee(50, 2), 130)
        self.assertEqual(solo_enhance_chance_bps(0, 0), 10000)
        self.assertEqual(solo_enhance_chance_bps(1, 0), 9580)
        self.assertAlmostEqual(solo_level_expected_attempts(0), 1.0, places=12)
        self.assertAlmostEqual(solo_level_expected_attempts(1), 1.042, places=12)
        attempts, gold, stones = cumulative_chain_expectation(
            item_level=20, target_level=2, pity=11, solo_mode=True
        )
        expected_attempts = 1.0 + 1.042
        expected_gold = 1.0 * solo_enhance_fee(20, 0) + 1.042 * solo_enhance_fee(20, 1)
        self.assertAlmostEqual(attempts, expected_attempts, places=10)
        self.assertAlmostEqual(gold, expected_gold, places=10)
        self.assertAlmostEqual(stones, expected_attempts, places=10)

    def test_vanilla_downgrade_absorbing_chain_plus10_to_plus15(self) -> None:
        # Exact rational recurrence for Lv70 RARE without protection (curEnh >= 10 downgrades to curEnh - 1)
        expected_steps = {
            10: (55.0 / 3.0, 1870.0 / 3.0),
            11: (995.0 / 9.0, 35090.0 / 9.0),
            12: (1005.0, 35810.0),
            13: (11570.0, 412952.5),
            14: (219850.0, 7848357.5),
        }
        for lvl, (exp_att, exp_gold) in expected_steps.items():
            step = step_expectation(
                item_level=70, from_level=lvl, grade="RARE", solo_mode=False, stones_per_attempt=2.0
            )
            self.assertLess(abs(step.expected_attempts - exp_att), 1e-9)
            self.assertLess(abs(step.expected_gold - exp_gold), 1e-9)
            self.assertLess(abs(step.expected_stones - 2.0 * exp_att), 1e-9)

        # Protected vanilla mode falls back to geometric 1/p_k with no downgrade coupling
        prot_step = step_expectation(
            item_level=70, from_level=10, grade="RARE", solo_mode=False, has_protection=True
        )
        p10 = vanilla_enhance_chance_bps(10) / 10000.0
        self.assertAlmostEqual(prot_step.expected_attempts, 1.0 / p10, places=12)
        self.assertAlmostEqual(
            prot_step.expected_gold, vanilla_enhance_fee(70, "RARE", 10) / p10, places=12
        )

        # Cumulative 0->15 equals sum of exact steps
        cum_att, cum_gold, cum_stones = cumulative_chain_expectation(
            item_level=70, target_level=15, grade="RARE", solo_mode=False, stones_per_attempt=1.5
        )
        sum_att = sum(
            step_expectation(70, k, grade="RARE", solo_mode=False).expected_attempts for k in range(15)
        )
        sum_gold = sum(
            step_expectation(70, k, grade="RARE", solo_mode=False).expected_gold for k in range(15)
        )
        self.assertLess(abs(cum_att - sum_att), 1e-9)
        self.assertLess(abs(cum_gold - sum_gold), 1e-9)
        self.assertLess(abs(cum_stones - 1.5 * sum_att), 1e-9)

    def test_vanilla_plus11_no_false_positive_arbitrage(self) -> None:
        # Lv70 RARE: buy 1000g, true vanilla +0->+11 gold cost ~853.19g (total ~1853.19g), sell 1647g (ROI ~ -11.13%)
        # Previously misreported as +14.35% arbitrage when +10->+11 downgrade was ignored.
        offers = (
            NpcShopOffer("G_70", "Rare_Gear_70", buy_gold=1000.0, unit_sell_price=1.0),
        )
        plan = EnhancePlan(
            "Rare_Gear_70",
            item_level=70,
            max_level=11,
            grade="RARE",
            solo_mode=False,
            stones_per_attempt=0.0,
            enhanced_sell_prices={11: 1647.0},
        )
        report = audit_economy(EconomySnapshot(solo_mode=False, npc_offers=offers, enhance_plans=(plan,)))
        self.assertFalse(report.has_arbitrage)

    def test_solo_high_tier_prd_plus15_to_plus19(self) -> None:
        self.assertEqual(solo_enhance_chance_bps(15, 0), 51)
        expected_caps = (22, 26, 32, 41, 58)
        self.assertEqual(HIGH_TIER_LIMITS, expected_caps)
        for offset, cap in enumerate(expected_caps):
            lvl = 15 + offset
            profile = high_tier_prd_profile(lvl)
            self.assertEqual(profile.cap, cap)
            self.assertLess(solo_enhance_chance_bps(lvl, cap - 2), 10000)
            self.assertEqual(solo_enhance_chance_bps(lvl, cap - 1), 10000)
            expected_att = solo_level_expected_attempts(lvl)
            self.assertAlmostEqual(expected_att, 1.0 / profile.target, delta=0.01)

        att_20, gold_20, stones_20 = cumulative_chain_expectation(
            item_level=70, target_level=20, solo_mode=True
        )
        att_15, gold_15, _ = cumulative_chain_expectation(
            item_level=70, target_level=15, solo_mode=True
        )
        self.assertGreater(att_20, att_15 + 100.0)
        self.assertGreater(gold_20, gold_15)
        self.assertAlmostEqual(stones_20, att_20, places=9)


class TestSevenChannelsIndividual(unittest.TestCase):
    """Test injected arbitrage detection and fair control zero-false-positive on all 7 channels."""

    def test_channel_1_npc_trade_arbitrage_and_fair(self) -> None:
        arb_snap = EconomySnapshot(
            npc_offers=(
                NpcShopOffer("O_1", "Potion_HP", buy_gold=800.0, stack_count=10, unit_sell_price=100.0),
            )
        )
        report = audit_economy(arb_snap)
        self.assertTrue(report.has_arbitrage)
        self.assertIn(CHANNEL_NPC_TRADE, report.covered_channels)
        cycle = report.cycles[0]
        self.assertAlmostEqual(cycle.net_roi, 0.25, places=6)
        self.assertTrue(any(k.table == "SellItem" for k in cycle.affected_table_keys))
        self.assertTrue(cycle.repair_suggestions)
        buy_fix = next(s for s in cycle.repair_suggestions if s.field == "buy_gold")
        self.assertAlmostEqual(buy_fix.suggested_value, 1000.0, places=6)

        fair_snap = EconomySnapshot(
            npc_offers=(
                NpcShopOffer("O_1", "Potion_HP", buy_gold=buy_fix.suggested_value, stack_count=10, unit_sell_price=100.0),
            )
        )
        self.assertFalse(audit_economy(fair_snap).has_arbitrage)

    def test_channel_2_buyback_spread_arbitrage_and_fair(self) -> None:
        arb_snap = EconomySnapshot(
            buyback_rules=(
                BuyBackRule("T_1", "Sword_A", count=2, unit_sell_price=500.0, buyback_total_gold=750.0),
            )
        )
        report = audit_economy(arb_snap)
        self.assertTrue(report.has_arbitrage)
        self.assertIn(CHANNEL_BUYBACK, report.covered_channels)
        cycle = report.cycles[0]
        self.assertAlmostEqual(cycle.net_roi, 250.0 / 750.0, places=6)
        self.assertEqual(cycle.affected_table_keys[0].table, "track2_merchant_sale")

        fair_snap = EconomySnapshot(
            buyback_rules=(
                BuyBackRule("T_1", "Sword_A", count=2, unit_sell_price=500.0, buyback_total_gold=1000.0),
            )
        )
        self.assertFalse(audit_economy(fair_snap).has_arbitrage)

    def test_channel_3_crafting_multi_ingredient_arbitrage_and_fair(self) -> None:
        offers = (
            NpcShopOffer("M_A", "Mat_A", buy_gold=100.0, unit_sell_price=50.0),
            NpcShopOffer("M_B", "Mat_B", buy_gold=50.0, unit_sell_price=25.0),
            NpcShopOffer("SW", "Crafted_Sword", buy_gold=0.0, unit_sell_price=500.0),
        )
        recipe = CraftRecipe("BLACKSMITH", 101, "Crafted_Sword", 1, {"Mat_A": 2, "Mat_B": 3}, required_gold=50.0)
        report = audit_economy(EconomySnapshot(npc_offers=offers, craft_recipes=(recipe,)))
        self.assertTrue(report.has_arbitrage)
        self.assertIn(CHANNEL_CRAFTING, report.covered_channels)
        cycle = report.cycles[0]
        self.assertAlmostEqual(cycle.net_roi, 100.0 / 400.0, places=6)
        self.assertTrue(any(k.primary_key == "BLACKSMITH:101" for k in cycle.affected_table_keys))
        fee_fix = next(s for s in cycle.repair_suggestions if s.field == "required_gold")
        self.assertAlmostEqual(fee_fix.suggested_value, 150.0, places=6)

        fixed_recipe = CraftRecipe(
            "BLACKSMITH", 101, "Crafted_Sword", 1, {"Mat_A": 2, "Mat_B": 3}, required_gold=fee_fix.suggested_value
        )
        self.assertFalse(audit_economy(EconomySnapshot(npc_offers=offers, craft_recipes=(fixed_recipe,))).has_arbitrage)

    def test_channel_4_disassemble_solo_bonus_stone_arbitrage_and_fair(self) -> None:
        offers = (
            NpcShopOffer("W_1", "White_Blade", buy_gold=100.0, unit_sell_price=40.0),
            NpcShopOffer("S_1", "Shard_Low", buy_gold=0.0, unit_sell_price=20.0),
            NpcShopOffer("E_1", SOLO_DISASSEMBLE_BONUS_ITEM, buy_gold=0.0, unit_sell_price=80.0),
        )
        rule = DisassembleRule(
            "Dis_White_Blade",
            "White_Blade",
            fee_gold=10.0,
            outputs=(DisassembleOutputEntry("Shard_Low", 2, 4, probability=1.0),),
        )
        solo_report = audit_economy(EconomySnapshot(solo_mode=True, npc_offers=offers, disassemble_rules=(rule,)))
        self.assertTrue(solo_report.has_arbitrage)
        self.assertIn(CHANNEL_DISASSEMBLE, solo_report.covered_channels)
        self.assertAlmostEqual(solo_report.cycles[0].net_roi, 30.0 / 110.0, places=6)

        vanilla_report = audit_economy(EconomySnapshot(solo_mode=False, npc_offers=offers, disassemble_rules=(rule,)))
        self.assertFalse(vanilla_report.has_arbitrage)

    def test_channel_5_enhance_absorbing_chain_arbitrage_and_fair(self) -> None:
        _, exp_gold, exp_stones = cumulative_chain_expectation(item_level=20, target_level=3, pity=11, solo_mode=True)
        total_cost = 100.0 + exp_gold + exp_stones * 10.0
        offers = (
            NpcShopOffer("G_1", "Gear_L20", buy_gold=100.0, unit_sell_price=50.0),
            NpcShopOffer("ST", SOLO_DISASSEMBLE_BONUS_ITEM, buy_gold=10.0, unit_sell_price=5.0),
        )
        arb_plan = EnhancePlan(
            "Gear_L20", item_level=20, max_level=3, pity=11, solo_mode=True,
            enhanced_sell_prices={3: total_cost * 1.2},
        )
        report = audit_economy(EconomySnapshot(solo_mode=True, npc_offers=offers, enhance_plans=(arb_plan,)))
        self.assertTrue(report.has_arbitrage)
        self.assertIn(CHANNEL_ENHANCE, report.covered_channels)
        self.assertAlmostEqual(report.cycles[0].net_roi, 0.2, places=6)

        fair_plan = EnhancePlan(
            "Gear_L20", item_level=20, max_level=3, pity=11, solo_mode=True,
            enhanced_sell_prices={3: total_cost * 0.9},
        )
        self.assertFalse(audit_economy(EconomySnapshot(solo_mode=True, npc_offers=offers, enhance_plans=(fair_plan,))).has_arbitrage)

    def test_channel_6_enchant_reforge_arbitrage_and_fair(self) -> None:
        offers = (
            NpcShopOffer("A_1", "Armor_Base", buy_gold=200.0, unit_sell_price=100.0),
            NpcShopOffer("SC", "Enchant_Scroll", buy_gold=50.0, unit_sell_price=20.0),
        )
        arb_rule = EnchantReforgeRule(
            "ENC_01", "Armor_Base", "enc_atk", gold_fee=30.0,
            consumed_items={"Enchant_Scroll": 1.0}, success_probability=0.5, result_sell_price=450.0,
        )
        report = audit_economy(EconomySnapshot(npc_offers=offers, enchant_reforge_rules=(arb_rule,)))
        self.assertTrue(report.has_arbitrage)
        self.assertIn(CHANNEL_ENCHANT_REFORGE, report.covered_channels)
        self.assertAlmostEqual(report.cycles[0].net_roi, 90.0 / 360.0, places=6)

        fair_rule = EnchantReforgeRule(
            "ENC_01", "Armor_Base", "enc_atk", gold_fee=30.0,
            consumed_items={"Enchant_Scroll": 1.0}, success_probability=0.5, result_sell_price=350.0,
        )
        self.assertFalse(audit_economy(EconomySnapshot(npc_offers=offers, enchant_reforge_rules=(fair_rule,))).has_arbitrage)

    def test_channel_7_direct_purchase_and_cash_exchange_arbitrage_and_fair(self) -> None:
        tiers = (CashExchangeTier("EX_G2D", NODE_GOLD, NODE_DIA, rate=0.01, fee_rate=0.05),)
        dp = (DirectPurchaseOffer(oid_product=7001, product_id="Cash_Box", currency_node=NODE_DIA, price=10.0),)
        arb_offers = (NpcShopOffer("CB", "Cash_Box", buy_gold=0.0, unit_sell_price=1500.0),)
        report = audit_economy(
            EconomySnapshot(npc_offers=arb_offers, direct_purchases=dp, cash_exchange_tiers=tiers)
        )
        self.assertTrue(report.has_arbitrage)
        self.assertIn(CHANNEL_DIRECT_EXCHANGE, report.covered_channels)
        self.assertAlmostEqual(report.cycles[0].net_roi, 0.425, places=6)
        self.assertTrue(any(k.table == "direct_purchase_product" for k in report.cycles[0].affected_table_keys))

        fair_offers = (NpcShopOffer("CB", "Cash_Box", buy_gold=0.0, unit_sell_price=1000.0),)
        self.assertFalse(
            audit_economy(
                EconomySnapshot(npc_offers=fair_offers, direct_purchases=dp, cash_exchange_tiers=tiers)
            ).has_arbitrage
        )


class TestCrossChannelAndScale(unittest.TestCase):
    """Test multi-channel arbitrage chains, linear combination printing, and 2000+ node performance."""

    def test_cross_channel_buy_enhance3_disassemble_craft_sell(self) -> None:
        _, exp_gold, exp_stones = cumulative_chain_expectation(item_level=10, target_level=3, pity=11, solo_mode=True)
        net_bought_stones = exp_stones - 1.0
        total_gold_cost = 50.0 + exp_gold + 20.0 + 30.0 + net_bought_stones * 10.0
        expected_roi = (600.0 - total_gold_cost) / total_gold_cost
        snapshot = EconomySnapshot(
            solo_mode=True,
            npc_offers=(
                NpcShopOffer("WG", "White_Gear", buy_gold=50.0, unit_sell_price=20.0),
                NpcShopOffer("ES", SOLO_DISASSEMBLE_BONUS_ITEM, buy_gold=10.0, unit_sell_price=5.0),
                NpcShopOffer("FG", "Forged_Relic", buy_gold=0.0, unit_sell_price=600.0),
            ),
            enhance_plans=(EnhancePlan("White_Gear", item_level=10, max_level=3, pity=11, solo_mode=True),),
            disassemble_rules=(
                DisassembleRule(
                    "Dis_White_Plus3", "White_Gear", fee_gold=20.0, enhance_level=3,
                    outputs=(DisassembleOutputEntry("Relic_Shard", 4, 4, probability=1.0),),
                ),
            ),
            craft_recipes=(
                CraftRecipe("ALCHEMY", 202, "Forged_Relic", 1, {"Relic_Shard": 4}, required_gold=30.0),
            ),
        )
        report = audit_economy(snapshot)
        self.assertTrue(report.has_arbitrage)
        cycle = report.cycles[0]
        self.assertAlmostEqual(cycle.net_roi, expected_roi, places=6)
        self.assertTrue({CHANNEL_NPC_TRADE, CHANNEL_ENHANCE, CHANNEL_DISASSEMBLE, CHANNEL_CRAFTING}.issubset(set(cycle.channels)))
        parsed = json.loads(format_report_json(report))
        self.assertEqual(len(parsed["cycles"][0]["steps"]), len(cycle.steps))

    def test_multi_material_linear_combination_money_printing(self) -> None:
        snapshot = EconomySnapshot(
            solo_mode=False,
            npc_offers=(
                NpcShopOffer("B_1", "Raw_Bundle", buy_gold=100.0, unit_sell_price=40.0),
                NpcShopOffer("Z_1", "Ingot_Z", buy_gold=0.0, unit_sell_price=160.0),
            ),
            disassemble_rules=(
                DisassembleRule(
                    "Dis_Bundle",
                    "Raw_Bundle",
                    fee_gold=10.0,
                    outputs=(
                        DisassembleOutputEntry("Ore_X", 1, 1, probability=1.0),
                        DisassembleOutputEntry("Ore_Y", 1, 1, probability=1.0),
                    ),
                ),
            ),
            craft_recipes=(
                CraftRecipe("SMELT", 303, "Ingot_Z", 1, {"Ore_X": 1, "Ore_Y": 1}, required_gold=10.0),
            ),
        )
        report = audit_economy(snapshot)
        self.assertTrue(report.has_arbitrage)
        cycle = report.cycles[0]
        self.assertEqual(cycle.detector, "hypergraph_lp")
        self.assertAlmostEqual(cycle.net_roi, 40.0 / 120.0, places=6)

    def test_all_seven_channels_coverage_and_2000_node_performance(self) -> None:
        npc_offers = [
            NpcShopOffer(f"O_{i}", f"Item_{i}", buy_gold=100.0 + (i % 50), unit_sell_price=50.0)
            for i in range(2020)
        ]
        npc_offers.append(NpcShopOffer("O_ARB", "Combo_Target", buy_gold=0.0, unit_sell_price=500.0))
        recipes = [
            CraftRecipe("SHOP_1", i, f"Item_{i + 2}", 1, {f"Item_{i}": 1, f"Item_{i + 1}": 1}, required_gold=20.0)
            for i in range(1, 60, 3)
        ]
        recipes.append(CraftRecipe("SHOP_ARB", 999, "Combo_Target", 1, {"Item_0": 1, "Item_1": 1}, required_gold=10.0))
        fair_snap = EconomySnapshot(
            solo_mode=False,
            npc_offers=tuple(npc_offers[:-1]),
            buyback_rules=(BuyBackRule("BB_1", "Item_10", 1, 50.0, 50.0),),
            craft_recipes=tuple(recipes[:-1]),
            disassemble_rules=(
                DisassembleRule("DIS_1", "Item_12", 15.0, (DisassembleOutputEntry("Item_13", 1, 1),)),
            ),
            enhance_plans=(EnhancePlan("Item_14", item_level=20, max_level=2, solo_mode=True),),
            enchant_reforge_rules=(EnchantReforgeRule("ENC_1", "Item_15", "t1", gold_fee=25.0, result_sell_price=60.0),),
            direct_purchases=(DirectPurchaseOffer(1001, "Item_16", NODE_DIA, price=10.0),),
            cash_exchange_tiers=(CashExchangeTier("EX_1", NODE_GOLD, NODE_DIA, rate=0.01, fee_rate=0.05),),
        )
        fair_report = audit_economy(fair_snap)
        self.assertGreaterEqual(fair_report.node_count, 2000)
        self.assertEqual(set(fair_report.covered_channels), set(ALL_CHANNELS))
        self.assertFalse(fair_report.has_arbitrage)
        self.assertLessEqual(fair_report.elapsed_seconds, 5.0)

        arb_snap = EconomySnapshot(
            solo_mode=False,
            npc_offers=tuple(npc_offers),
            buyback_rules=fair_snap.buyback_rules,
            craft_recipes=tuple(recipes),
            disassemble_rules=fair_snap.disassemble_rules,
            enhance_plans=fair_snap.enhance_plans,
            enchant_reforge_rules=fair_snap.enchant_reforge_rules,
            direct_purchases=fair_snap.direct_purchases,
            cash_exchange_tiers=fair_snap.cash_exchange_tiers,
        )
        arb_report = audit_economy(arb_snap)
        self.assertGreaterEqual(arb_report.node_count, 2000)
        self.assertTrue(arb_report.has_arbitrage)
        self.assertLessEqual(arb_report.elapsed_seconds, 5.0)
        expected_roi = (500.0 - (100.0 + 101.0 + 10.0)) / (100.0 + 101.0 + 10.0)
        self.assertAlmostEqual(arb_report.cycles[0].net_roi, expected_roi, places=6)


if __name__ == "__main__":
    unittest.main()
