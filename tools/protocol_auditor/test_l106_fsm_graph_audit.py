#!/usr/bin/env python3
# 【模块职责】验证 L106 P12 守卫矩阵、合成 V4 跨态越权夹具与真实仓 482 条路由只读回归。
# 【上游入口与下游输出】调用 l106_fsm_graph_audit 执行临时夹具和真实仓静态审计，输出断言结果。
# 【线程模型与不变量】仅在临时目录构造合成夹具，对真实仓库严格只读，零修改任何 Java 源码。
# 【安全修改指南】新增守卫或跨态规则时同步补充正反例，使用 pytest 或 unittest 全量运行。

from __future__ import annotations

from pathlib import Path
import sys
import tempfile
import unittest

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parents[1]
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l106_fsm_graph_audit as audit


_SYNTHETIC_SERVICES = {
    "P12SocialService.java": "public final class P12SocialService { void handleTrade(Session s) {} }\n",
    "P12CashExchange.java": "public final class P12CashExchange { void handleCashExchange(Session s) {} }\n",
    "P12CashShop.java": "public final class P12CashShop { void handleCashShop(Session s) {} }\n",
    "P12EventSessionService.java": (
        "public final class P12EventSessionService {\n"
        "  void auth(Session s) { s.secondPasswordAuthenticated(true); }\n"
        "  void logoff(Session s) { s.secondPasswordAuthenticated(false); }\n"
        "}\n"
    ),
    "P12TownBankTeleportService.java": (
        "public final class P12TownBankTeleportService {\n"
        "  boolean ok(Session s) { return s.villageEntry() && s.combatPlayerHp() > 0.0; }\n"
        "}\n"
    ),
}


def _write_synthetic_repo(root: Path) -> None:
    tsv_dir = root / "server-source/src/main/resources"
    feature_dir = root / "server-source/src/main/java/org/jfzr/feature"
    handler_dir = root / "server-source/src/main/java/org/jfzr/handler"
    tsv_dir.mkdir(parents=True, exist_ok=True)
    feature_dir.mkdir(parents=True, exist_ok=True)
    handler_dir.mkdir(parents=True, exist_ok=True)

    tsv_lines = [
        "# c2s_op\ts2c_op\twave\tsystem\tc2s_msg\ts2c_msg\troute_mode\tserialize_va\tonpacket_va\tfield_spec",
        "64968\t10001\t3\tTradeSystem\tBeginTrade\tBeginTrade\treply\tnone\tnone\tNONE",
        "47923\t31493\t2\tCashExchangeSystem\tRegisterGold\tRegisterGold\treply\tnone\tnone\tNONE",
        "64\t46582\t2\tCashShopSystem\tRequestPurchasePeriodPackage\tResult\treply\tnone\tnone\tNONE",
        "24584\t24585\t5\tEventSystem\tLuckyDraw\tLuckyDraw\treply\tnone\tnone\tNONE",
        "40492\t40493\t5\tSessionSystem\tRequestAuthSecondPassword\tResult\treply\tnone\tnone\tNONE",
        "11539\t0\t2\tBankSystem\tUnlockBankItemExpired\tNONE\tstateful_ack\tnone\tnone\tNONE",
        "23554\t0\t2\tShopSystem\tTeleportToVillage\tNONE\tstateful_ack\tnone\tnone\tNONE",
    ]
    (tsv_dir / "p12_wire_schemas.tsv").write_text("\n".join(tsv_lines) + "\n", encoding="utf-8")

    (handler_dir / "OpcodeCatalog.java").write_text(
        "package org.jfzr.handler;\n"
        "public final class OpcodeCatalog {\n"
        "  static final int OP_AUTH_SECOND_PWD = 0x9E2C;\n"
        "  static final int OP_SWITCH_CHANNEL = 0x0019;\n"
        "}\n",
        encoding="utf-8",
    )
    for filename, source in _SYNTHETIC_SERVICES.items():
        (feature_dir / filename).write_text(source, encoding="utf-8")


class TestL106FsmGraphAudit(unittest.TestCase):
    def test_v4_synthetic_cross_state_shortcuts_and_positive_reference(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_synthetic_repo(root)
            report = audit.run_audit(root)

        summary = report["summary"]
        self.assertEqual(summary["p12_route_count"], 7)
        self.assertEqual(summary["core_overlap_count"], 1)
        self.assertEqual(summary["unified_route_count"], 8)
        self.assertEqual(summary["high_risk_shortcut_count"], 4)
        self.assertEqual(summary["guarded_town_route_count"], 2)

        finding_systems = {item["system"] for item in report["findings"]}
        self.assertEqual(
            finding_systems,
            {"TradeSystem", "CashExchangeSystem", "CashShopSystem", "EventSystem"},
        )
        finding_services = {item["owner_service"] for item in report["findings"]}
        self.assertNotIn("P12TownBankTeleportService.java", finding_services)

        event_guard = report["guard_matrix"]["P12EventSessionService.java"]
        self.assertFalse(event_guard["has_second_password_guard"])
        self.assertTrue(event_guard["second_password_setter_only"])
        self.assertEqual(event_guard["second_password_setter_calls"], 2)

        ref_guard = report["guard_matrix"]["P12TownBankTeleportService.java"]
        self.assertTrue(ref_guard["has_village_guard"])
        self.assertTrue(ref_guard["has_alive_hp_guard"])
        self.assertTrue(ref_guard["is_positive_reference"])

        self.assertEqual(
            report["shortest_attack_paths"]["in_stage_shortcut"],
            ["CONNECTED", "AUTHED", "LOBBY", "STAGE_LOADING", "IN_STAGE", "TOWN_ASSET_MUTATION"],
        )
        self.assertEqual(
            report["shortest_attack_paths"]["dead_shortcut"],
            ["CONNECTED", "AUTHED", "LOBBY", "STAGE_LOADING", "IN_STAGE", "DEAD", "TOWN_ASSET_MUTATION"],
        )

    def test_synthetic_core_overlap_preserves_core_metadata(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_synthetic_repo(root)
            report = audit.run_audit(root)

        overlaps = report["core_overlaps"]
        self.assertEqual(len(overlaps), 1)
        overlap = overlaps[0]
        self.assertEqual(overlap["c2s_hex"], "0x9E2C")
        self.assertEqual(overlap["source"], "core_game_handler")
        self.assertEqual(overlap["core_symbol"], "OP_AUTH_SECOND_PWD")
        self.assertEqual(overlap["p12_system"], "SessionSystem")
        self.assertTrue(overlap["also_in_p12"])

    def test_real_repo_readonly_p12_index_and_guard_matrix(self) -> None:
        report = audit.run_audit(REPO_ROOT)
        summary = report["summary"]

        self.assertEqual(summary["p12_route_count"], 482)
        self.assertEqual(summary["p12_service_file_count"], 47)
        self.assertEqual(summary["high_risk_shortcut_count"], 255)
        self.assertGreater(summary["core_overlap_count"], 0)
        self.assertEqual(
            summary["unified_route_count"],
            summary["p12_route_count"] + summary["core_catalog_count"] - summary["core_overlap_count"],
        )

        by_system = summary["findings_by_system"]
        self.assertGreaterEqual(by_system["CashShopSystem"], 36)
        self.assertEqual(by_system["EventSystem"], 41)
        self.assertEqual(by_system["CashExchangeSystem"], 6)
        self.assertEqual(by_system["TradeSystem"], 7)
        self.assertEqual(by_system["ContractSystem"] + by_system["LuckyNumbersSystem"], 12)

        finding_services = {item["owner_service"] for item in report["findings"]}
        self.assertNotIn("P12TownBankTeleportService.java", finding_services)

        ref_entry = report["guard_matrix"]["P12TownBankTeleportService.java"]
        self.assertTrue(ref_entry["has_village_guard"])
        self.assertTrue(ref_entry["has_alive_hp_guard"])
        self.assertTrue(ref_entry["is_positive_reference"])

        event_entry = report["guard_matrix"]["P12EventSessionService.java"]
        self.assertFalse(event_entry["has_village_guard"])
        self.assertFalse(event_entry["has_alive_hp_guard"])
        self.assertFalse(event_entry["has_second_password_guard"])
        self.assertTrue(event_entry["second_password_setter_only"])
        self.assertEqual(event_entry["second_password_setter_calls"], 4)

        self.assertEqual(
            report["shortest_attack_paths"]["in_stage_shortcut"],
            ["CONNECTED", "AUTHED", "LOBBY", "STAGE_LOADING", "IN_STAGE", "TOWN_ASSET_MUTATION"],
        )
        self.assertEqual(
            report["shortest_attack_paths"]["dead_shortcut"],
            ["CONNECTED", "AUTHED", "LOBBY", "STAGE_LOADING", "IN_STAGE", "DEAD", "TOWN_ASSET_MUTATION"],
        )

        dot_edges = [audit.FsmEdge(**edge) for edge in report["fsm_edges"]]
        dot_text = audit.render_dot(dot_edges)
        self.assertIn('color="red", style="dashed"', dot_text)
        self.assertIn('"IN_STAGE" -> "TOWN_ASSET_MUTATION"', dot_text)
        self.assertIn('"DEAD" -> "TOWN_ASSET_MUTATION"', dot_text)


if __name__ == "__main__":
    unittest.main()
