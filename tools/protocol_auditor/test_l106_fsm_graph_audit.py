#!/usr/bin/env python3
# 【模块职责】验证 L106 P12 双层守卫矩阵、合成 V4/Wave2-5 分层夹具与真实仓只读回归。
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


def _write_dual_layer_synthetic_repo(root: Path) -> None:
    _write_synthetic_repo(root)
    tsv_dir = root / "server-source/src/main/resources"
    feature_dir = root / "server-source/src/main/java/org/jfzr/feature"
    handler_dir = root / "server-source/src/main/java/org/jfzr/handler"

    tsv_lines = [
        "# c2s_op\ts2c_op\twave\tsystem\tc2s_msg\ts2c_msg\troute_mode\tserialize_va\tonpacket_va\tfield_spec",
        "25\t0\t5\tSessionSystem\tRedlineOp\tNONE\tstateful_ack\tnone\tnone\tNONE",
        "2095\t0\t2\tInventorySystem\tDirectOwnedOp\tNONE\tstateful_ack\tnone\tnone\tNONE",
        "10085\t16922\t1\tActionSystem\tRequestVerifyEventOption\tResult\treply\tnone\tnone\tNONE",
        "64968\t10001\t3\tTradeSystem\tBeginTrade\tBeginTrade\treply\tnone\tnone\tNONE",
        "47923\t31493\t2\tCashExchangeSystem\tRegisterGold\tRegisterGold\treply\tnone\tnone\tNONE",
        "64\t46582\t2\tCashShopSystem\tRequestPurchasePeriodPackage\tResult\treply\tnone\tnone\tNONE",
        "24584\t24585\t5\tEventSystem\tLuckyDraw\tLuckyDraw\treply\tnone\tnone\tNONE",
        "3846\t3847\t2\tInventorySystem\tGetAvatarQuickSlotList\tResult\treply\tnone\tnone\tNONE",
        "9347\t9348\t2\tInventorySystem\tRegistAvatarQuickSlot\tResult\treply\tnone\tnone\tNONE",
        "45030\t45031\t2\tShopSystem\tAdoptPet\tResult\treply\tnone\tnone\tNONE",
        "11539\t0\t2\tBankSystem\tUnlockBankItemExpired\tNONE\tstateful_ack\tnone\tnone\tNONE",
        "23554\t0\t2\tShopSystem\tTeleportToVillage\tNONE\tstateful_ack\tnone\tnone\tNONE",
    ]
    (tsv_dir / "p12_wire_schemas.tsv").write_text("\n".join(tsv_lines) + "\n", encoding="utf-8")

    (feature_dir / "P12WaveRouter.java").write_text(
        "package org.jfzr.feature;\n"
        "public final class P12WaveRouter {\n"
        "  private static final int[] REDLINE_LIST = { 0x0019 };\n"
        "  private static final Set<Integer> DIRECT_OWNED_OVERLAP = Set.of(0x082F);\n"
        "  private static boolean isSceneAllowed(RouteSchema schema, Session clientSession) {\n"
        "    if (schema.wave() == 1) { return !clientSession.villageEntry(); }\n"
        "    if (schema.wave() == 2 && isTownOnlyWave2System(schema.systemName())) {\n"
        "      return clientSession.villageEntry();\n"
        "    }\n"
        "    return true;\n"
        "  }\n"
        "  private static boolean isTownOnlyWave2System(String systemName) {\n"
        "    return switch (systemName) {\n"
        '      case "BankSystem", "CashExchangeSystem", "CashShopSystem", "ShopSystem" -> true;\n'
        "      default -> false;\n"
        "    };\n"
        "  }\n"
        "}\n",
        encoding="utf-8",
    )
    (handler_dir / "OpcodeCatalog.java").write_text(
        "package org.jfzr.handler;\n"
        "public final class OpcodeCatalog {\n"
        "  static final int OP_SWITCH_CHANNEL = 0x0019;\n"
        "  private static ScenePolicy scenePolicyForP12Binary(int opcode) {\n"
        "    if (schema.wave() == 1) { return ScenePolicy.DUNGEON_ONLY; }\n"
        "    if (schema.wave() == 2 && isTownOnlyP12Wave2System(schema.systemName())) {\n"
        "      return ScenePolicy.TOWN_ONLY;\n"
        "    }\n"
        "    return ScenePolicy.ANY;\n"
        "  }\n"
        "  private static boolean isTownOnlyP12Wave2System(String systemName) {\n"
        "    return switch (systemName) {\n"
        '      case "BankSystem", "CashExchangeSystem", "CashShopSystem", "ShopSystem" -> true;\n'
        "      default -> false;\n"
        "    };\n"
        "  }\n"
        "}\n",
        encoding="utf-8",
    )
    (feature_dir / "P12InventoryTransformService.java").write_text(
        "package org.jfzr.feature;\n"
        "public final class P12InventoryTransformService {\n"
        "  public static final int OP_SHOP_ADOPT_PET = 0xAFE6;\n"
        "  public static final int OP_REGIST_AVATAR_QUICKSLOT = 0x2483;\n"
        "  private static boolean isOnlineTownAlive(Session s) {\n"
        "    return s.villageEntry() && s.combatPlayerHp() > 0.0;\n"
        "  }\n"
        "  private static void handleShop(int opcode, Session clientSession) {\n"
        "    if (opcode == OP_SHOP_ADOPT_PET) { handleShopAdoptPet(clientSession); return; }\n"
        "  }\n"
        "  private static void handleShopAdoptPet(Session clientSession) {\n"
        "    if (!isOnlineTownAlive(clientSession)) { return; }\n"
        "  }\n"
        "  private static void handleInventory(int opcode, Session clientSession) {\n"
        "    if (opcode == OP_REGIST_AVATAR_QUICKSLOT) {\n"
        "      if (!isOnlineTownAlive(clientSession)) { return; }\n"
        "    }\n"
        "  }\n"
        "}\n",
        encoding="utf-8",
    )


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

    def test_synthetic_dual_layer_wave2_whitelist_and_unwhitelisted_double_gaps(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_dual_layer_synthetic_repo(root)
            report = audit.run_audit(root)

        summary = report["summary"]
        self.assertEqual(summary["p12_route_count"], 12)
        self.assertEqual(summary["excluded_p12_route_count"], 2)
        self.assertEqual(summary["active_p12_route_count"], 10)
        self.assertEqual(summary["dispatcher_dungeon_only_count"], 1)
        self.assertEqual(summary["dispatcher_town_only_count"], 5)
        self.assertEqual(summary["dispatcher_scene_any_count"], 4)
        self.assertEqual(summary["guarded_town_route_count"], 4)
        self.assertEqual(summary["scene_only_missing_alive_count"], 2)
        self.assertEqual(summary["missing_both_high_risk_count"], 3)

        findings_by_sys = {item["system"]: item for item in report["findings"]}
        for whitelisted in ("CashShopSystem", "CashExchangeSystem"):
            finding = findings_by_sys[whitelisted]
            self.assertEqual(finding["dispatcher_scene_policy"], "TOWN_ONLY")
            self.assertEqual(finding["guard_tier"], audit.TIER_SCENE_ONLY_MISSING_ALIVE)
            self.assertEqual(finding["missing_guards"], ("combatPlayerHp()",))
            self.assertEqual(finding["shortcut_edges"], ("DEAD -> TOWN_ASSET_MUTATION",))
            sys_paths = report["system_attack_paths"][whitelisted]
            self.assertIsNone(sys_paths["in_stage_shortcut"])
            self.assertIsNotNone(sys_paths["dead_shortcut"])

        for exposed in ("TradeSystem", "EventSystem", "InventorySystem"):
            finding = findings_by_sys[exposed]
            self.assertEqual(finding["dispatcher_scene_policy"], "ANY")
            self.assertEqual(finding["guard_tier"], audit.TIER_MISSING_BOTH)
            self.assertEqual(finding["missing_guards"], ("villageEntry()", "combatPlayerHp()"))
            sys_paths = report["system_attack_paths"][exposed]
            self.assertIsNotNone(sys_paths["in_stage_shortcut"])
            self.assertIsNotNone(sys_paths["dead_shortcut"])

        guarded_ops = {item["c2s_op"] for item in report["guarded_routes"]}
        self.assertEqual(guarded_ops, {0x2D13, 0x5C02, 0xAFE6, 0x2483})
        finding_ops = {item["c2s_op"] for item in report["findings"]}
        self.assertTrue(guarded_ops.isdisjoint(finding_ops))

        mermaid_text = str(report["mermaid_graph"])
        self.assertIn("flowchart LR", mermaid_text)
        self.assertIn("IN_STAGE -.->", mermaid_text)
        self.assertIn("DEAD -.->", mermaid_text)

    def test_real_repo_readonly_p12_index_and_guard_matrix(self) -> None:
        report = audit.run_audit(REPO_ROOT)
        summary = report["summary"]

        self.assertGreaterEqual(summary["p12_route_count"], 489)
        self.assertEqual(
            summary["active_p12_route_count"],
            summary["p12_route_count"] - summary["excluded_p12_route_count"],
        )
        self.assertEqual(summary["active_p12_route_count"], 469)
        self.assertEqual(summary["redline_opcode_count"], 8)
        self.assertEqual(summary["direct_owned_overlap_count"], 20)
        self.assertEqual(summary["dispatcher_dungeon_only_count"], 39)
        self.assertEqual(summary["dispatcher_town_only_count"], 84)
        self.assertEqual(summary["dispatcher_scene_any_count"], 346)
        self.assertEqual(
            summary["dispatcher_dungeon_only_count"]
            + summary["dispatcher_town_only_count"]
            + summary["dispatcher_scene_any_count"],
            summary["active_p12_route_count"],
        )
        self.assertGreaterEqual(summary["p12_service_file_count"], 47)
        self.assertGreater(summary["core_overlap_count"], 0)
        self.assertEqual(
            summary["unified_route_count"],
            summary["p12_route_count"] + summary["core_catalog_count"] - summary["core_overlap_count"],
        )

        policy = report["dispatcher_policy"]
        expected_w2 = (
            "BankSystem",
            "BettingSystem",
            "CashExchangeSystem",
            "CashShopSystem",
            "ItemTransformSystem",
            "LuckyNumbersSystem",
            "ShopSystem",
        )
        self.assertEqual(policy["router_town_only_wave2_systems"], expected_w2)
        self.assertEqual(policy["catalog_town_only_wave2_systems"], expected_w2)
        self.assertTrue(policy["wave1_dungeon_only_guarded"])
        self.assertFalse(policy["router_has_alive_hp_guard"])

        scene_only = summary["scene_only_by_system"]
        missing_both = summary["missing_both_by_system"]
        for sys_name in ("BettingSystem", "CashExchangeSystem", "CashShopSystem", "ItemTransformSystem", "LuckyNumbersSystem"):
            self.assertGreater(scene_only.get(sys_name, 0), 0)
            self.assertEqual(missing_both.get(sys_name, 0), 0)
            self.assertIsNone(report["system_attack_paths"][sys_name]["in_stage_shortcut"])
            self.assertIsNotNone(report["system_attack_paths"][sys_name]["dead_shortcut"])

        for sys_name in ("TradeSystem", "EventSystem", "InventorySystem", "GuildSystem", "ContractSystem", "DailyTodoSystem"):
            self.assertGreater(missing_both.get(sys_name, 0), 0)
            self.assertEqual(scene_only.get(sys_name, 0), 0)
            self.assertIsNotNone(report["system_attack_paths"][sys_name]["in_stage_shortcut"])
            self.assertIsNotNone(report["system_attack_paths"][sys_name]["dead_shortcut"])

        self.assertEqual(missing_both["EventSystem"], 41)
        self.assertEqual(missing_both["GuildSystem"], 28)
        self.assertEqual(missing_both["TradeSystem"], 7)
        self.assertEqual(missing_both["ContractSystem"], 4)
        self.assertEqual(missing_both["DailyTodoSystem"], 2)

        finding_services = {item["owner_service"] for item in report["findings"]}
        self.assertNotIn("P12TownBankTeleportService.java", finding_services)
        finding_ops = {item["c2s_op"] for item in report["findings"]}
        for dual_guarded_op in (0x2D13, 0x5C02, 0xD388, 0xAFE6, 0xFA1F, 0x2483):
            self.assertNotIn(dual_guarded_op, finding_ops)

        ref_entry = report["guard_matrix"]["P12TownBankTeleportService.java"]
        self.assertTrue(ref_entry["has_village_guard"])
        self.assertTrue(ref_entry["has_alive_hp_guard"])
        self.assertTrue(ref_entry["is_positive_reference"])

        event_entry = report["guard_matrix"]["P12EventSessionService.java"]
        self.assertFalse(event_entry["has_village_guard"])
        self.assertFalse(event_entry["has_alive_hp_guard"])
        self.assertFalse(event_entry["has_second_password_guard"])
        self.assertTrue(event_entry["second_password_setter_only"])
        self.assertGreaterEqual(event_entry["second_password_setter_calls"], 4)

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

        mermaid_text = str(report["mermaid_graph"])
        self.assertIn("flowchart LR", mermaid_text)
        self.assertIn("IN_STAGE -.->", mermaid_text)
        self.assertIn("DEAD -.->", mermaid_text)


if __name__ == "__main__":
    unittest.main()
