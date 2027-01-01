# 【模块职责】编排 PR #1503 11 源提取/SPFA+LP、PR #1508 7 通道模型与 PR #1491 有理数舍入审计的统一门面与 CLI。
# 【上游入口与下游输出】供 l113_arbitrage_cycle_finder 主入口与 CLI 调用，输出去重汇总的统一 JSON 审计报告。
# 【线程模型与不变量】纯离线无状态编排，零第三方依赖；严格保留原版公式与 7 类完整通道（含 enchant_reforge）。
# 【安全修改指南】变更编排或报告字段后须运行 python3 -m unittest discover -s tools/balance_simulator -p "test_l113_*.py" -v。
"""Unified facade orchestrating PR #1503, PR #1508, and PR #1491 L113 arbitrage engines."""

from __future__ import annotations

import argparse
from dataclasses import asdict
from fractions import Fraction
import json
from pathlib import Path
import sys
import time
from typing import Any, Sequence

_THIS_DIR = str(Path(__file__).resolve().parent)
if _THIS_DIR not in sys.path:
    sys.path.insert(0, _THIS_DIR)

from l113_arbitrage_cycle_finder import (
    ArbitrageCycle,
    DiscreteTradeSpec,
    ExchangeEdge,
    ShopOffer,
    build_shop_edges,
    expand_discrete_fee_edges,
    find_arbitrage_cycles,
)
from l113_arbitrage_cycle_finder_pr1503 import (
    EconomySpec,
    build_repo_economy_spec,
    scan_economy,
)
from l113_arbitrage_cycle_finder_pr1508 import audit_economy
from l113_channel_models import (
    ALL_CHANNELS as UNIFIED_CHANNELS,
    NODE_DIA,
    NODE_GOLD,
    SOLO_DISASSEMBLE_BONUS_ITEM,
    ArbitrageCycleReport,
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
from l113_formula_extractor import (
    DualTrackFormulaEvaluator,
    PricingMode,
    default_formula_dir,
)
from l113_formula_extractor_pr1503 import (
    ExtractedEconomyRules,
    extract_economy_rules,
    load_optional_sqlite,
    load_optional_xml_dir,
)

_PR1503_CHANNEL_MAP = {
    "npc_shop_buy_sell": "npc_trade",
    "buyback": "buyback",
    "crafting": "crafting",
    "disassembly": "disassemble",
    "enhancement": "enhance",
    "enchant_reforge": "enchant_reforge",
    "direct_purchase": "direct_exchange",
    "cash_exchange": "direct_exchange",
}


def _load_evaluator(repo_root: Path) -> DualTrackFormulaEvaluator:
    candidate = repo_root / "resource-minimal" / "Common" / "Script" / "Formula"
    if (candidate / "PriceTable.lua").is_file():
        return DualTrackFormulaEvaluator.from_formula_dir(candidate)
    return DualTrackFormulaEvaluator.from_formula_dir(default_formula_dir())


def _canonical_channel(channel: str) -> str:
    return _PR1503_CHANNEL_MAP.get(channel, channel)


def build_repo_channel_snapshot(
    rules: ExtractedEconomyRules,
    sqlite_data: dict[str, list[dict[str, object]]] | None = None,
    xml_recipes: list[dict[str, object]] | None = None,
) -> EconomySnapshot:
    """Build a faithful 7-channel EconomySnapshot (incl. enchant_reforge) from repo rules."""
    sell_70_leg = float(max(1, rules.get_sell_price(70, "LEGENDARY", "EQUIPMENT")))
    buy_70_leg = float(max(int(sell_70_leg) * 4, rules.solo_sell_price(70, "LEGENDARY", "EQUIPMENT") * 5))
    sell_65_high = float(max(1, rules.get_sell_price(65, "HIGH", "EQUIPMENT")))
    buy_65_high = float(max(int(sell_65_high) * 4, rules.solo_sell_price(65, "HIGH", "EQUIPMENT") * 5))

    npc_offers = [
        NpcShopOffer("BASE_LV70_LEG", "Equip_Lv70_LEGENDARY", buy_70_leg, 1, sell_70_leg),
        NpcShopOffer("BASE_LV65_HIGH", "Equip_Lv65_HIGH", buy_65_high, 1, sell_65_high),
        NpcShopOffer("BASE_STONE", SOLO_DISASSEMBLE_BONUS_ITEM, 500.0, 1, 50.0),
        NpcShopOffer("BASE_CORE", "Mat_Craft_Core", 400.0, 1, 80.0),
        NpcShopOffer("BASE_ESSENCE", "Mat_Reforge_Essence", 300.0, 1, 50.0),
        NpcShopOffer("BASE_CRAFTED", "Equip_Crafted_Lv70", 0.0, 1, 500.0),
    ]
    _append_sqlite_offers(npc_offers, sqlite_data)

    craft_recipes = [
        CraftRecipe("NPC_BLACKSMITH", 1, "Equip_Crafted_Lv70", 1, {"Mat_Craft_Core": 2}, required_gold=200.0)
    ]
    _append_xml_craft_recipes(craft_recipes, xml_recipes)

    dis_fee = float(max(1, rules.get_disassemble_fee("Equip_Lv70_LEGENDARY", 70, "LEGENDARY")))
    return EconomySnapshot(
        solo_mode=True,
        npc_offers=tuple(npc_offers),
        buyback_rules=(BuyBackRule("BB_BASE_70", "Equip_Lv70_LEGENDARY", 1, sell_70_leg, sell_70_leg * rules.buyback_price_ratio),),
        craft_recipes=tuple(craft_recipes),
        disassemble_rules=(
            DisassembleRule("Dis_Lv70_LEGENDARY", "Equip_Lv70_LEGENDARY", fee_gold=dis_fee, outputs=(DisassembleOutputEntry("Mat_Craft_Core", 1, 1, 1.0),)),
        ),
        enhance_plans=(
            EnhancePlan("Equip_Lv70_LEGENDARY", item_level=70, max_level=3, grade="LEGENDARY", pity=11, solo_mode=True, enhanced_sell_prices={3: sell_70_leg}),
        ),
        enchant_reforge_rules=(
            EnchantReforgeRule("ENC_BASE_70", "Equip_Lv70_LEGENDARY", "reforged", gold_fee=250.0, consumed_items={"Mat_Reforge_Essence": 1.0}, success_probability=0.5, result_sell_price=sell_70_leg),
        ),
        direct_purchases=(DirectPurchaseOffer(oid_product=1, product_id="Equip_Lv65_HIGH", currency_node=NODE_DIA, price=100.0),),
        cash_exchange_tiers=(
            CashExchangeTier("EX_GOLD_TO_DIA", NODE_GOLD, NODE_DIA, rate=0.01, fee_rate=0.05),
            CashExchangeTier("EX_DIA_TO_GOLD", NODE_DIA, NODE_GOLD, rate=100.0, fee_rate=0.05),
        ),
    )


def _append_sqlite_offers(
    offers: list[NpcShopOffer],
    sqlite_data: dict[str, list[dict[str, object]]] | None,
) -> None:
    if not sqlite_data:
        return
    for idx, row in enumerate(sqlite_data.get("items", []), start=1):
        item_id = str(row.get("Id", ""))
        buy = float(row.get("BuyPrice") or 0.0)
        sell = float(row.get("SellPrice") or 0.0)
        if item_id and (buy > 0.0 or sell > 0.0):
            offers.append(NpcShopOffer(f"SQLITE_{idx}", item_id, buy, 1, sell, source_file="SQLite:ItemInfo"))


def _append_xml_craft_recipes(
    recipes: list[CraftRecipe],
    xml_recipes: list[dict[str, object]] | None,
) -> None:
    if not xml_recipes:
        return
    for idx, rec in enumerate(xml_recipes, start=100):
        mats = {str(k): int(v) for k, v in rec.get("materials", {}).items() if int(v) > 0}
        out_item = str(rec.get("output_item", ""))
        if not mats or not out_item:
            continue
        raw_id = str(rec.get("recipe_id", idx))
        recipe_num = int(raw_id) if raw_id.isdigit() else idx
        recipes.append(
            CraftRecipe(
                shop_id=str(rec.get("shop", "XML_SHOP")),
                recipe_id=recipe_num,
                output_item_id=out_item,
                output_count=max(1, int(rec.get("output_count", 1))),
                required_items=mats,
                required_gold=float(rec.get("required_gold", 0.0)),
            )
        )


def _default_cash_discrete_specs() -> tuple[DiscreteTradeSpec, DiscreteTradeSpec]:
    return (
        DiscreteTradeSpec("GOLD", "DIA", Fraction(1, 100), Fraction(5, 100), "P12CashExchange:GoldToDia", 100, 110, "floor_min_1", "input"),
        DiscreteTradeSpec("DIA", "GOLD", Fraction(100, 1), Fraction(5, 100), "P12CashExchange:DiaToGold", 1, 10, "floor_min_1", "output"),
    )


def build_repo_rational_edges(
    rules: ExtractedEconomyRules,
    evaluator: DualTrackFormulaEvaluator,
    sqlite_data: dict[str, list[dict[str, object]]] | None = None,
    pricing_mode: PricingMode = "vanilla",
) -> list[ExchangeEdge]:
    """Build PR #1491 exact rational stack unit-price and discrete fee rounding edges."""
    offers: list[ShopOffer] = []
    for lv in (60, 65, 70):
        for grade in ("RARE", "LEGENDARY"):
            sell = max(1, rules.get_sell_price(lv, grade, "EQUIPMENT"))
            buy = max(sell * 4, rules.solo_sell_price(lv, grade, "EQUIPMENT") * 5)
            offers.append(
                ShopOffer(f"SellItem:BASE_Lv{lv}_{grade}", f"Equip_Lv{lv}_{grade}", int(buy), 2, int(sell), True, lv, grade, "EQUIPMENT")
            )
    if sqlite_data:
        for row in sqlite_data.get("items", []):
            item_id = str(row.get("Id", ""))
            buy = int(float(row.get("BuyPrice") or 0))
            sell = int(float(row.get("SellPrice") or 0))
            if item_id and buy > 0:
                offers.append(ShopOffer(f"ItemInfo:{item_id}", item_id, buy, 1, sell if sell > 0 else None, sell > 0))
    edges = build_shop_edges(offers, evaluator, mode=pricing_mode)
    for spec in _default_cash_discrete_specs():
        edges.extend(expand_discrete_fee_edges(spec))
    return edges


def _normalize_pr1503_finding(item: dict[str, Any]) -> dict[str, Any]:
    step_channels = {_canonical_channel(str(s.get("channel", ""))) for s in item.get("steps", []) if s.get("channel")}
    channels = sorted(step_channels or {_canonical_channel(str(item.get("channel", "unknown")))})
    return {
        "id": str(item.get("id", "pr1503_finding")),
        "engine": "pr1503_spfa_lp",
        "detector": str(item.get("detector", "spfa_cycle")),
        "channels": channels,
        "steps": list(item.get("steps", [])),
        "net_roi": float(item.get("net_roi", 0.0)),
        "unit_cycle_net_gold": float(item.get("unit_cycle_net_gold", 0.0)),
        "affected_table_keys": list(item.get("affected_table_keys", [])),
        "repair_suggestions": list(item.get("repair_suggestions", [])),
        "uses_zero_fee_rounding": False,
    }


def _normalize_pr1508_cycle(cycle: ArbitrageCycleReport) -> dict[str, Any]:
    keys = [f"{k.table}:{k.primary_key}" for k in cycle.affected_table_keys]
    return {
        "id": cycle.cycle_id,
        "engine": "pr1508_7channel",
        "detector": cycle.detector,
        "channels": list(cycle.channels),
        "steps": [step.to_dict() for step in cycle.steps],
        "net_roi": float(cycle.net_roi),
        "unit_cycle_net_gold": float(cycle.unit_net_profit),
        "affected_table_keys": keys,
        "repair_suggestions": [r.to_dict() for r in cycle.repair_suggestions],
        "uses_zero_fee_rounding": False,
    }


def _normalize_pr1491_cycle(idx: int, cycle: ArbitrageCycle) -> dict[str, Any]:
    steps = [
        {
            "step": step_i,
            "from": edge.from_asset,
            "to": edge.to_asset,
            "rate": float(edge.rate),
            "exact_rate": f"{edge.rate.numerator}/{edge.rate.denominator}",
            "edge_kind": edge.edge_kind,
            "batch_size": edge.batch_size,
            "zero_fee_triggered": edge.zero_fee_triggered,
            "table_key": edge.config_key,
        }
        for step_i, edge in enumerate(cycle.edges, start=1)
    ]
    channel = "direct_exchange" if cycle.uses_zero_fee_rounding else "npc_trade"
    action = "enforce_min_fee_floor" if cycle.uses_zero_fee_rounding else "adjust_stack_unit_price"
    reason = (
        "Enforce max(1, floor(fee)) to eliminate zero-fee small-lot rounding arbitrage."
        if cycle.uses_zero_fee_rounding
        else f"Rational cycle multiplier {cycle.gross_multiplier} > 1; raise buy price or lower sell price."
    )
    target_key = cycle.affected_config_keys[0] if cycle.affected_config_keys else "RationalAudit:Unknown"
    return {
        "id": f"rational_{cycle.audit_category}_{idx}",
        "engine": "pr1491_rational_discrete",
        "detector": "rational_bellman_ford",
        "channels": [channel],
        "steps": steps,
        "net_roi": float(cycle.net_return_float),
        "net_return_exact": f"{cycle.net_return.numerator}/{cycle.net_return.denominator}",
        "unit_cycle_net_gold": float(cycle.net_return_float),
        "affected_table_keys": list(cycle.affected_config_keys),
        "repair_suggestions": [
            {
                "action": action,
                "target_key": target_key,
                "max_rate_multiplier": round(float(Fraction(1, 1) / cycle.gross_multiplier), 8),
                "reason": reason,
            }
        ],
        "uses_zero_fee_rounding": cycle.uses_zero_fee_rounding,
        "audit_category": cycle.audit_category,
    }


def _dedupe_findings(findings: list[dict[str, Any]]) -> list[dict[str, Any]]:
    seen: set[tuple[tuple[str, ...], tuple[str, ...], float, bool]] = set()
    unique: list[dict[str, Any]] = []
    for item in findings:
        sig = (
            tuple(sorted(str(c) for c in item.get("channels", []))),
            tuple(sorted(str(k) for k in item.get("affected_table_keys", []))),
            round(float(item.get("net_roi", 0.0)), 6),
            bool(item.get("uses_zero_fee_rounding", False)),
        )
        if sig not in seen:
            seen.add(sig)
            unique.append(item)
    return unique


def _resolve_rational_edges(
    rules: ExtractedEconomyRules,
    evaluator: DualTrackFormulaEvaluator,
    sqlite_data: dict[str, list[dict[str, object]]] | None,
    pricing_mode: PricingMode,
    shop_offers: Sequence[ShopOffer] | None,
    discrete_specs: Sequence[DiscreteTradeSpec] | None,
    rational_edges: Sequence[ExchangeEdge] | None,
) -> list[ExchangeEdge]:
    if shop_offers is None and discrete_specs is None and rational_edges is None:
        return build_repo_rational_edges(rules, evaluator, sqlite_data, pricing_mode)
    combined: list[ExchangeEdge] = []
    if shop_offers:
        combined.extend(build_shop_edges(shop_offers, evaluator, mode=pricing_mode))
    if discrete_specs:
        for spec in discrete_specs:
            combined.extend(expand_discrete_fee_edges(spec))
    if rational_edges:
        combined.extend(rational_edges)
    return combined


def _assemble_unified_report(
    rules: ExtractedEconomyRules,
    pr1503_report: dict[str, Any],
    pr1508_report: Any,
    resolved_rational_edges: list[ExchangeEdge],
    rational_cycles: list[ArbitrageCycle],
    pricing_mode: PricingMode,
    started: float,
) -> dict[str, Any]:
    raw_findings: list[dict[str, Any]] = [
        _normalize_pr1503_finding(item) for item in pr1503_report.get("arbitrages", [])
    ]
    raw_findings.extend(_normalize_pr1508_cycle(cycle) for cycle in pr1508_report.cycles)
    raw_findings.extend(
        _normalize_pr1491_cycle(idx, r_cycle) for idx, r_cycle in enumerate(rational_cycles, start=1)
    )
    deduped = _dedupe_findings(raw_findings)
    extracted_count = sum(1 for s in rules.sources if s.extracted)
    covered_set = set(pr1508_report.covered_channels) | {
        _canonical_channel(str(ch)) for ch in pr1503_report.get("channels_covered", [])
    }
    channels_covered = [ch for ch in UNIFIED_CHANNELS if ch in covered_set]
    channel_status = {
        ch: {"covered": ch in covered_set, "arbitrage_count": sum(1 for f in deduped if ch in f["channels"])}
        for ch in UNIFIED_CHANNELS
    }
    elapsed = round(time.perf_counter() - started, 6)
    node_count = max(int(pr1503_report["node_count"]), int(pr1508_report.node_count))
    edge_count = int(pr1503_report["edge_count"]) + int(pr1508_report.rate_edge_count) + len(resolved_rational_edges)
    hyperedge_count = int(pr1503_report["hyperedge_count"]) + int(pr1508_report.hyper_edge_count)
    return {
        "sources_extracted": extracted_count,
        "total_required_sources": len(rules.sources),
        "channels_covered": channels_covered,
        "channel_status": channel_status,
        "summary": {
            "status": "ARBITRAGE_DETECTED" if deduped else "CLEAN",
            "elapsed_seconds": elapsed,
            "node_count": node_count,
            "edge_count": edge_count,
            "hyperedge_count": hyperedge_count,
            "arbitrage_count": len(deduped),
            "channels_covered": channels_covered,
            "sources_extracted": extracted_count,
            "extracted_sources_count": extracted_count,
            "total_required_sources": len(rules.sources),
            "engines_run": ["pr1503_spfa_lp", "pr1508_7channel", "pr1491_rational_discrete"],
        },
        "extracted_sources": [asdict(s) for s in rules.sources],
        "auxiliary_sources": [asdict(s) for s in rules.auxiliary_sources],
        "rational_discrete_audit": {
            "pricing_mode": pricing_mode,
            "edge_count": len(resolved_rational_edges),
            "zero_fee_edge_count": sum(1 for e in resolved_rational_edges if e.zero_fee_triggered),
            "cycle_count": len(rational_cycles),
        },
        "arbitrages": deduped,
    }


def run_unified_audit(
    repo_root: str | Path = ".",
    sqlite_db: str | Path | None = None,
    xml_dir: str | Path | None = None,
    *,
    economy_spec: EconomySpec | None = None,
    economy_snapshot: EconomySnapshot | None = None,
    shop_offers: Sequence[ShopOffer] | None = None,
    discrete_specs: Sequence[DiscreteTradeSpec] | None = None,
    rational_edges: Sequence[ExchangeEdge] | None = None,
    pricing_mode: PricingMode = "vanilla",
) -> dict[str, Any]:
    """Run all three L113 engines behind one unified facade and return deduplicated report."""
    started = time.perf_counter()
    root = Path(repo_root)
    rules = extract_economy_rules(root)
    sqlite_data = load_optional_sqlite(sqlite_db) if sqlite_db else None
    xml_recipes = load_optional_xml_dir(xml_dir) if xml_dir else None
    evaluator = _load_evaluator(root)

    spec = economy_spec if economy_spec is not None else build_repo_economy_spec(rules, sqlite_data, xml_recipes)
    pr1503_report = scan_economy(spec)
    snapshot = (
        economy_snapshot
        if economy_snapshot is not None
        else build_repo_channel_snapshot(rules, sqlite_data, xml_recipes)
    )
    pr1508_report = audit_economy(snapshot)
    resolved_rational_edges = _resolve_rational_edges(
        rules, evaluator, sqlite_data, pricing_mode, shop_offers, discrete_specs, rational_edges
    )
    rational_cycles = find_arbitrage_cycles(resolved_rational_edges)
    return _assemble_unified_report(
        rules, pr1503_report, pr1508_report, resolved_rational_edges, rational_cycles, pricing_mode, started
    )


def run_cli(argv: list[str] | None = None) -> int:
    """Unified L113 CLI entry point supporting both script execution and python3 -m."""
    parser = argparse.ArgumentParser(
        prog="l113_arbitrage_cycle_finder",
        description="L113 Unified Offline Economy Arbitrage Auditor (11 Sources + 7 Channels + Rational Fee Audit)",
    )
    parser.add_argument("--repo-root", default=".", help="Path to kritika_zero repository root")
    parser.add_argument("--sqlite-db", default=None, help="Optional path to external SDB SQLite database")
    parser.add_argument("--xml-dir", default=None, help="Optional path to Common/Database XML directory")
    parser.add_argument("--json-out", default="/tmp/l113_report.json", help="Output JSON report path")
    parser.add_argument("--quiet", action="store_true", help="Suppress stdout summary")
    args = parser.parse_args(argv)

    report = run_unified_audit(
        repo_root=args.repo_root,
        sqlite_db=args.sqlite_db,
        xml_dir=args.xml_dir,
    )
    out_path = Path(args.json_out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    if not args.quiet:
        summary = report["summary"]
        print(
            f"[l113] status={summary['status']} "
            f"sources={summary['sources_extracted']}/{summary['total_required_sources']} "
            f"channels={len(summary['channels_covered'])}/{len(UNIFIED_CHANNELS)} "
            f"arbitrages={summary['arbitrage_count']} "
            f"elapsed={summary['elapsed_seconds']:.4f}s out={out_path}"
        )
    return 0
