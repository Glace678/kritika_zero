# 【模块职责】验证 L113 双轨定价、下取整钳位、有理数堆叠单价与第 6 类手续费舍入归零套利检出。
# 【上游入口与下游输出】通过 pytest 执行，调用 l113_formula_extractor 与 l113_arbitrage_cycle_finder 并核对真实 Lua 配方。
# 【线程模型与不变量】纯离线只读单元测试，零写入仓库文件或数据库；所有净收益率误差断言严格 < 1e-6。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增靶场用例须同时保留对照组，运行 pytest -v 本文件验证通过。

from __future__ import annotations

from fractions import Fraction
import math
from pathlib import Path
import sys

import pytest

_SIM_DIR = Path(__file__).resolve().parent
if str(_SIM_DIR) not in sys.path:
    sys.path.insert(0, str(_SIM_DIR))

from l113_arbitrage_cycle_finder import (
    DiscreteTradeSpec,
    ExchangeEdge,
    ShopOffer,
    build_continuous_fee_edge,
    build_shop_edges,
    exact_unit_buy_price,
    expand_discrete_fee_edges,
    find_arbitrage_cycles,
    legacy_truncated_unit_buy_price,
)
from l113_formula_extractor import (
    DualTrackFormulaEvaluator,
    default_formula_dir,
    read_lua_text,
)


@pytest.fixture(scope="module")
def evaluator() -> DualTrackFormulaEvaluator:
    return DualTrackFormulaEvaluator.from_formula_dir()


def test_cp949_lua_scripts_decode_without_error() -> None:
    """确认含 CP949/EUC-KR 韩文注释的真实 Lua 配方脚本可稳定跨平台解码。"""
    formula_dir = default_formula_dir()
    for name in ("PriceTable.lua", "GetPrice.lua", "GetDisassembleFee.lua", "Enhance.lua"):
        text = read_lua_text(formula_dir / name)
        assert len(text) > 100
    assert "GetSellPrice" in read_lua_text(formula_dir / "GetPrice.lua")
    assert "ItemPriceRateByGrade" in read_lua_text(formula_dir / "PriceTable.lua")


def test_lv60_rare_disassemble_and_enhance_fee_floor_clamping(
    evaluator: DualTrackFormulaEvaluator,
) -> None:
    """核对 lv60 RARE 装备卖价强制 1 金币，分解费跌破 1 金币并经 floor/max(1, fee) 钳位。"""
    assert evaluator.get_sell_price(60, "RARE", "EQUIPMENT", mode="vanilla") == 1
    assert evaluator.get_sell_price(65, "RARE", "EQUIPMENT", mode="vanilla") == 1
    assert evaluator.get_sell_price(65, "LEGENDARY", "EQUIPMENT", mode="vanilla") == 3705

    rare_quote = evaluator.get_disassemble_fee("Weapon_Lv60_Rare", 60, "RARE")
    assert rare_quote.matched_branch == "equipment_default"
    assert rare_quote.raw_fee < 1.0
    assert math.isclose(rare_quote.raw_fee, 1.0 / 1.2 * 2.0 / 2.5 * 0.3, rel_tol=1e-12)
    assert rare_quote.lua_fee == 1.0
    assert rare_quote.java_fee == 1

    low_quote = evaluator.get_disassemble_fee("Weapon_Lv60_Low", 60, "LOW")
    assert math.isclose(low_quote.raw_fee, 0.1, rel_tol=1e-12)
    assert low_quote.java_fee == 1

    enh_rare = evaluator.get_enhance_fee(60, "RARE", 0, equip_part=1)
    expected_lua_rare = 1.0 / 1.2 * 2.0 / 2.5 * 10.0 * 0.8 * 0.95 * 0.8 * 0.5
    assert math.isclose(enh_rare.raw_lua_fee, expected_lua_rare, rel_tol=1e-12)
    assert enh_rare.vanilla_java_fee == max(1, int(math.floor(expected_lua_rare))) == 2
    assert enh_rare.solo_fee == 10 + 2 * 60 + 5 * 0

    enh_low = evaluator.get_enhance_fee(60, "LOW", 0, equip_part=1)
    assert enh_low.raw_lua_fee < 1.1
    assert enh_low.vanilla_java_fee == 1


def test_disassemble_craft_gamble_short_circuit_order(
    evaluator: DualTrackFormulaEvaluator,
) -> None:
    """核对 GetDisassembleFee.lua L65/L77 的 CraftGamble 短路优先于 GoldGamble 等分支。"""
    combo = evaluator.get_disassemble_fee("Box_CraftGamble_GoldGamble", 60, "RARE")
    assert combo.matched_branch == "craft_gamble_l65"
    assert combo.java_fee == 300

    gold_gamble = evaluator.get_disassemble_fee("Box_GoldGamble", 60, "RARE")
    assert gold_gamble.matched_branch == "gold_gamble"
    assert gold_gamble.java_fee == 10

    halloween = evaluator.get_disassemble_fee("Event_Halloween_TreasureBox_15_1", 15, "LOW")
    assert halloween.matched_branch == "halloween_15_1"
    assert halloween.java_fee == 5 * 290


def test_enhance_artifact_and_pet_branches(evaluator: DualTrackFormulaEvaluator) -> None:
    """核对 Enhance.lua 新神器与宠物专属分支以及光属性强化固定费。"""
    artifact = evaluator.get_enhance_fee(70, "LEGENDARY", 12, equip_part=15)
    assert artifact.branch == "artifact_new"
    assert math.isclose(artifact.raw_lua_fee, 16000.0 * 2.5 * 3.7, rel_tol=1e-12)

    pet = evaluator.get_enhance_fee(60, "RARE", 3, equip_part=27)
    assert pet.branch == "pet"
    assert math.isclose(pet.raw_lua_fee, (8000 + 2000 * 4) * 2, rel_tol=1e-12)
    assert evaluator.get_light_enhance_fee() == 400


def test_vanilla_vs_solo_dual_track_sell_price_and_arbitrage(
    evaluator: DualTrackFormulaEvaluator,
) -> None:
    """核对 vanilla 与 solo 双轨卖价差异及单机缺省卖价回退触发的套利环。"""
    vanilla_lv60 = evaluator.get_sell_price(60, "RARE", "EQUIPMENT", mode="vanilla")
    solo_lv60 = evaluator.get_sell_price(60, "RARE", "EQUIPMENT", mode="solo")
    assert vanilla_lv60 == 1
    assert solo_lv60 == 2 * 60 * 4 == 480

    with pytest.raises(ValueError, match="No supported canonical selling price"):
        evaluator.resolve_town_shop_sell_price(None, 60, "RARE", "EQUIPMENT", mode="vanilla")

    assert evaluator.resolve_town_shop_sell_price(None, 60, "RARE", "EQUIPMENT", mode="solo") == 480
    assert evaluator.resolve_town_shop_sell_price(200, 60, "RARE", "EQUIPMENT", mode="solo") == 200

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
    assert find_arbitrage_cycles(build_shop_edges(offers, evaluator, mode="vanilla")) == []

    solo_cycles = find_arbitrage_cycles(build_shop_edges(offers, evaluator, mode="solo"))
    assert len(solo_cycles) == 1
    cycle = solo_cycles[0]
    assert cycle.hop_count == 2
    assert cycle.affected_config_keys == ("SellItem:SOLO_FALLBACK_LV60_RARE",)
    assert cycle.net_return == Fraction(80, 400)
    assert abs(cycle.net_return_float - 0.2) < 1e-6


def test_non_divisible_stack_exact_rational_unit_price(
    evaluator: DualTrackFormulaEvaluator,
) -> None:
    """核对非整除堆叠商品(buyGold=5, stackCount=2)有理数单价 5/2 与整数截断 2 的差异。"""
    exact_price = exact_unit_buy_price(5, 2)
    truncated_price = legacy_truncated_unit_buy_price(5, 2)
    assert exact_price == Fraction(5, 2)
    assert truncated_price == 2
    assert exact_price > truncated_price

    safe_offer = ShopOffer(
        config_key="SellItem:STACK_5_FOR_2_SAFE",
        item_id="Herb_Bundle",
        buy_gold=5,
        stack_count=2,
        explicit_sell_price=2,
    )
    assert find_arbitrage_cycles(build_shop_edges([safe_offer], evaluator, mode="vanilla")) == []

    arb_offer = ShopOffer(
        config_key="SellItem:STACK_5_FOR_2_ARB",
        item_id="Herb_Bundle_Arb",
        buy_gold=5,
        stack_count=2,
        explicit_sell_price=3,
    )
    cycles = find_arbitrage_cycles(build_shop_edges([arb_offer], evaluator, mode="vanilla"))
    assert len(cycles) == 1
    assert cycles[0].net_return == Fraction(1, 5)
    assert abs(cycles[0].net_return_float - 0.2) < 1e-6


def test_class6_fee_rounding_to_zero_split_batch_arbitrage(
    evaluator: DualTrackFormulaEvaluator,
) -> None:
    """第 6 类靶场注入用例：大额连续费率无套利，小额 q=1 触发 floor(fee)==0 刷金必须 100% 检出。"""
    buy_offer = ShopOffer(
        config_key="SellItem:CLASS6_STACK_BUY_19_FOR_2",
        item_id="Token_Bead",
        buy_gold=19,
        stack_count=2,
        explicit_sell_price=None,
        can_sell=False,
    )
    buy_edges = build_shop_edges([buy_offer], evaluator, mode="vanilla")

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
    assert continuous_edge is not None
    assert find_arbitrage_cycles(buy_edges + [continuous_edge]) == []

    discrete_edges = expand_discrete_fee_edges(sell_spec)
    assert any(edge.zero_fee_triggered and edge.batch_size == 1 for edge in discrete_edges)

    cycles = find_arbitrage_cycles(buy_edges + discrete_edges)
    assert len(cycles) == 1
    best = cycles[0]
    assert best.uses_zero_fee_rounding is True
    assert best.audit_category == "fee_rounding_to_zero"
    assert best.hop_count == 2
    assert set(best.nodes) == {"GOLD", "ITEM:Token_Bead"}
    assert set(best.affected_config_keys) == {
        "SellItem:CLASS6_STACK_BUY_19_FOR_2",
        "AuctionFee:CLASS6_TOKEN_BEAD_SELL",
    }
    expected_return = Fraction(1, 19)
    assert best.net_return == expected_return
    assert abs(best.net_return_float - float(expected_return)) < 1e-6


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


def test_class6_three_hop_currency_rounding_arbitrage() -> None:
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
    assert continuous is not None
    assert find_arbitrage_cycles(base_edges + [continuous]) == []

    cycles = find_arbitrage_cycles(base_edges + expand_discrete_fee_edges(vulnerable_spec))
    assert len(cycles) == 1
    best = cycles[0]
    assert best.hop_count == 3
    assert best.uses_zero_fee_rounding is True
    assert best.net_return == Fraction(1, 20)
    assert abs(best.net_return_float - 0.05) < 1e-6
    assert set(best.affected_config_keys) == {
        "Exchange:GOLD_TO_A",
        "Exchange:A_TO_B",
        "ExchangeFee:B_TO_GOLD_FLOOR",
    }


def test_class6_clamped_min_1_fee_prevents_rounding_arbitrage() -> None:
    """第 6 类对照组：采用 floor_min_1 钳位下限时不会误报套利环。"""
    base_edges = _three_hop_base_edges()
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
    assert find_arbitrage_cycles(base_edges + expand_discrete_fee_edges(clamped_spec)) == []
