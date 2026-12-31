#!/usr/bin/env python3
# 【模块职责】验证 L106 P12 守卫矩阵、合成 V4 跨态越权夹具与真实仓 482 条路由只读回归。
# 【上游入口与下游输出】调用 l106_fsm_graph_audit 执行临时夹具和真实仓静态审计，输出断言结果。
# 【线程模型与不变量】仅在临时目录构造合成夹具，对真实仓库严格只读，零修改任何 Java 源码。
# 【安全修改指南】新增守卫或跨态规则时同步补充正反例，使用 pytest 或 unittest 全量运行。

from __future__ import annotations

from pathlib import Path
import json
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

        self.assertEqual(summary["p12_route_count"], 489)
        self.assertEqual(summary["p12_service_file_count"], 49)
        self.assertEqual(summary["high_risk_shortcut_count"], 258)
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
        self.assertEqual(event_entry["second_password_setter_calls"], 6)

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
        self.assertIn('"IN_TOWN" -> "IN_STAGE"', dot_text)

        mermaid_text = audit.render_mermaid(dot_edges)
        self.assertTrue(mermaid_text.startswith("flowchart LR\n"))
        for route_name in (
            "character.mail",
            "endgame.Petition",
            "inventory.pickup",
            "quest.place",
            "stage.warp",
        ):
            self.assertIn(f"POLICY_DRIFT {route_name}", dot_text)
            self.assertIn(f"POLICY_DRIFT {route_name}", mermaid_text)

    def test_real_repo_scene_policy_drift_and_dispatcher_gates(self) -> None:
        report = audit.run_audit(REPO_ROOT)
        policy_drift = report["policy_drift"]

        self.assertFalse(report["scene_ownership_firewall_wired"])
        self.assertFalse(report["dispatcher_alive_hp_guard_present"])
        self.assertFalse(policy_drift["scene_ownership_firewall_wired"])
        self.assertFalse(policy_drift["dispatcher_alive_hp_guard_present"])

        self.assertEqual(policy_drift["drift_route_count"], 5)
        self.assertEqual(policy_drift["drift_opcode_count"], 12)
        self.assertEqual(
            policy_drift["drifts_by_route"],
            {
                "character.mail": 5,
                "endgame.Petition": 4,
                "inventory.pickup": 1,
                "quest.place": 1,
                "stage.warp": 1,
            },
        )

        drifted_hex = {item["opcode_hex"] for item in report["scene_policy_drifts"]}
        self.assertEqual(
            drifted_hex,
            {
                "0x28F6",
                "0x3096",
                "0x59D4",
                "0x9CCC",
                "0xF150",
                "0x54C1",
                "0xC50F",
                "0xCCEF",
                "0xDF8A",
                "0x825B",
                "0xD67A",
                "0x65D5",
            },
        )

        manifest_path = AUDITOR_DIR / "l106_scene_policy_drift_manifest.json"
        self.assertTrue(manifest_path.is_file())
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        self.assertEqual(manifest["drift_route_count"], 5)
        self.assertEqual(manifest["drift_opcode_count"], 12)
        self.assertEqual(manifest["drifts_by_route"], policy_drift["drifts_by_route"])
        self.assertFalse(manifest["scene_ownership_firewall_wired"])
        self.assertFalse(manifest["dispatcher_alive_hp_guard_present"])

    def test_synthetic_policy_drift_positive_aligned_and_wired_gates(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_synthetic_policy_drift_repo(
                root,
                aligned=False,
                wire_firewall=None,
                add_alive_guard=False,
            )
            drifted = audit.run_audit(root)
            self.assertEqual(drifted["policy_drift"]["drift_route_count"], 2)
            self.assertEqual(drifted["policy_drift"]["drift_opcode_count"], 3)
            self.assertEqual(
                drifted["policy_drift"]["drifts_by_route"],
                {"character.mail": 2, "stage.warp": 1},
            )
            self.assertFalse(drifted["scene_ownership_firewall_wired"])
            self.assertFalse(drifted["dispatcher_alive_hp_guard_present"])

            # Align OpcodeCatalog with SceneOwnership -> drift count must drop to zero
            _write_synthetic_policy_drift_repo(
                root,
                aligned=True,
                wire_firewall="evaluate",
                add_alive_guard=True,
            )
            aligned = audit.run_audit(root)
            self.assertEqual(aligned["policy_drift"]["drift_route_count"], 0)
            self.assertEqual(aligned["policy_drift"]["drift_opcode_count"], 0)
            self.assertEqual(aligned["scene_policy_drifts"], [])
            self.assertTrue(aligned["scene_ownership_firewall_wired"])
            self.assertTrue(aligned["dispatcher_alive_hp_guard_present"])

            # SceneOwnership.allows should also mark firewall wired
            _write_synthetic_policy_drift_repo(
                root,
                aligned=True,
                wire_firewall="allows",
                add_alive_guard=False,
            )
            allows_report = audit.run_audit(root)
            self.assertTrue(allows_report["scene_ownership_firewall_wired"])
            self.assertFalse(allows_report["dispatcher_alive_hp_guard_present"])

            # Commented-out firewall & HP checks must NOT trigger false positives
            _write_synthetic_policy_drift_repo(
                root,
                aligned=True,
                wire_firewall="commented",
                add_alive_guard="commented",
            )
            commented_report = audit.run_audit(root)
            self.assertFalse(commented_report["scene_ownership_firewall_wired"])
            self.assertFalse(commented_report["dispatcher_alive_hp_guard_present"])

    def test_cli_outputs_dot_mermaid_and_manifest(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "repo"
            out_dir = Path(tmp) / "out"
            _write_synthetic_policy_drift_repo(
                root,
                aligned=False,
                wire_firewall=None,
                add_alive_guard=False,
            )
            rc = audit.main(
                [
                    "--repo-root",
                    str(root),
                    "--output",
                    str(out_dir / "report.json"),
                    "--dot-output",
                    str(out_dir / "graph.dot"),
                    "--mermaid-output",
                    str(out_dir / "graph.mmd"),
                    "--manifest-output",
                    str(out_dir / "l106_scene_policy_drift_manifest.json"),
                ]
            )
            self.assertEqual(rc, 0)
            manifest = json.loads(
                (out_dir / "l106_scene_policy_drift_manifest.json").read_text(encoding="utf-8")
            )
            self.assertEqual(manifest["drift_route_count"], 2)
            self.assertEqual(manifest["drift_opcode_count"], 3)
            self.assertIn("POLICY_DRIFT character.mail", (out_dir / "graph.dot").read_text(encoding="utf-8"))
            self.assertIn("POLICY_DRIFT stage.warp", (out_dir / "graph.mmd").read_text(encoding="utf-8"))


def _write_synthetic_policy_drift_repo(
    root: Path,
    *,
    aligned: bool,
    wire_firewall: object,
    add_alive_guard: object,
) -> None:
    _write_synthetic_repo(root)
    gateway_dir = root / "server-source/src/main/java/org/jfzr/gateway"
    handler_dir = root / "server-source/src/main/java/org/jfzr/handler"
    economy_dir = root / "server-source/src/main/java/org/jfzr/economy"
    gateway_dir.mkdir(parents=True, exist_ok=True)
    economy_dir.mkdir(parents=True, exist_ok=True)

    (gateway_dir / "SceneOwnership.java").write_text(
        "package org.jfzr.gateway;\n"
        "public final class SceneOwnership {\n"
        "  public static ScenePolicy defaultPolicyForDomain(String routeName, boolean r, boolean l) {\n"
        '    if (routeName.startsWith("town.")) { return ScenePolicy.TOWN_ONLY; }\n'
        '    if (routeName.startsWith("combat.")) { return ScenePolicy.DUNGEON_ONLY; }\n'
        "    return domainPolicy(routeName, r, l);\n"
        "  }\n"
        "  private static ScenePolicy stagePolicy(String routeName, boolean l) {\n"
        "    return switch (routeName) {\n"
        '      case "stage.warp" -> ScenePolicy.DUNGEON_ONLY;\n'
        "      default -> ScenePolicy.DENY_ALL;\n"
        "    };\n"
        "  }\n"
        "  private static ScenePolicy domainPolicy(String routeName, boolean r, boolean l) {\n"
        "    return switch (routeName) {\n"
        '      case "character.mail" -> ScenePolicy.TOWN_ONLY;\n'
        "      default -> ScenePolicy.DENY_ALL;\n"
        "    };\n"
        "  }\n"
        "}\n",
        encoding="utf-8",
    )

    extra_dungeon = ', "stage.warp"' if aligned else ""
    extra_town = ', "character.mail"' if aligned else ""
    (handler_dir / "OpcodeCatalog.java").write_text(
        "package org.jfzr.handler;\n"
        "final class OpcodeCatalog {\n"
        "  static final int OP_AUTH_SECOND_PWD = 0x9E2C;\n"
        "  static final int OP_SWITCH_CHANNEL = 0x0019;\n"
        "  static final int OP_STAGE_WARP = 0x65D5;\n"
        "  static ScenePolicy scenePolicyFor(int opcode, String routeName) {\n"
        "    return scenePolicyByRoute(routeName);\n"
        "  }\n"
        "  private static ScenePolicy scenePolicyByRoute(String routeName) {\n"
        "    return switch (routeName) {\n"
        f'      case "stage.clear"{extra_dungeon} -> ScenePolicy.DUNGEON_ONLY;\n'
        f'      case "character.bank"{extra_town} -> ScenePolicy.TOWN_ONLY;\n'
        "      default -> ScenePolicy.ANY;\n"
        "    };\n"
        "  }\n"
        "}\n",
        encoding="utf-8",
    )

    (economy_dir / "EconomyPacketRouter.java").write_text(
        "package org.jfzr.economy;\n"
        "public final class EconomyPacketRouter {\n"
        "  private static final int CLAIM = 0x3096, DELETE = 0x28F6;\n"
        "  public static void register(RequestGroup.Registrar target) {\n"
        '    target.bind("character.mail", Scope.ALL, EconomyPacketRouter::tx, CLAIM, DELETE);\n'
        "  }\n"
        "}\n",
        encoding="utf-8",
    )

    (handler_dir / "StageLifecycleRouter.java").write_text(
        "package org.jfzr.handler;\n"
        "final class StageLifecycleRouter {\n"
        "  static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {\n"
        '    index.game("stage.warp", StageSectorRouter::onWarp, OP_STAGE_WARP);\n'
        "  }\n"
        "}\n",
        encoding="utf-8",
    )

    if wire_firewall == "evaluate":
        fw_line = "    if (!SceneOwnership.evaluate(session, target).allowed()) { return true; }\n"
    elif wire_firewall == "allows":
        fw_line = "    if (!SceneOwnership.allows(session, target)) { return true; }\n"
    elif wire_firewall == "commented":
        fw_line = "    // SceneOwnership.evaluate(session, target);\n"
    else:
        fw_line = "    ScenePolicy scenePolicy = OpcodeCatalog.scenePolicyFor(op, target.name());\n"

    if add_alive_guard is True:
        hp_line = "    if (session.combatPlayerHp() <= 0) { return true; }\n"
    elif add_alive_guard == "commented":
        hp_line = "    /* if (session.combatPlayerHp() > 0) {} */\n"
    else:
        hp_line = ""

    (handler_dir / "GameHandler.java").write_text(
        "package org.jfzr.handler;\n"
        "public final class GameHandler {\n"
        "  boolean dispatchTarget(Session session, Packet packet, Target<GameHandler> target, boolean solo) {\n"
        "    int op = packet.opcode();\n"
        f"{fw_line}"
        f"{hp_line}"
        "    return true;\n"
        "  }\n"
        "}\n",
        encoding="utf-8",
    )


if __name__ == "__main__":
    unittest.main()
