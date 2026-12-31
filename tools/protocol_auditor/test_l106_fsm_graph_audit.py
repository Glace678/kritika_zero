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


_SYNTH_OPCODE_CATALOG = """
package org.jfzr.handler;
final class OpcodeCatalog {
  enum ScenePolicy { ANY, TOWN_ONLY, DUNGEON_ONLY }
  static final int OP_FEATURE_REQUEST_6309 = 0x6309;
  static final int OP_FEATURE_REQUEST_C30D = 0xC30D;
  static final int OP_STAGE_CLEAR = 0x3BBF;
  static final int F_STAGE_CLEAR = 0x2245;

  private static ScenePolicy scenePolicyByOpcode(int opcode) {
    return switch (opcode) {
      case 0x4DF6 -> ScenePolicy.DUNGEON_ONLY;
      case 0x1089, 0x2D1E -> ScenePolicy.TOWN_ONLY;
      default -> null;
    };
  }

  private static ScenePolicy scenePolicyByRoute(String routeName) {
    return switch (routeName) {
      case "stage.clear" -> ScenePolicy.DUNGEON_ONLY;
      case "endgame.Market", "endgame.Fishing", "endgame.Plant",
           "endgame.Collection", "endgame.Force", "character.bank",
           "economy.order" -> ScenePolicy.TOWN_ONLY;
      default -> ScenePolicy.ANY;
    };
  }
}
"""

_SYNTH_ECONOMY = """
package org.jfzr.economy;
public final class EconomyPacketRouter {
  private static final int CRAFT = 0xE4E4, CLAIM = 0x3096, DELETE = 0x28F6;
  public static void register(RequestGroup.Registrar target) {
    target.bind("character.mail", Scope.ALL, MailSync::handle, 0xf150, 0x9ccc, 0x59d4);
    target.bind("character.mail", Scope.ALL, EconomyPacketRouter::transaction, CLAIM, DELETE);
    target.bind("character.bank", Scope.SOLO, BankSync::handle, 0xe8df);
    target.bind("economy.order", Scope.SOLO, EconomyPacketRouter::transaction, CRAFT);
  }
  private static boolean transaction(GameContext ctx, Session clientSession, Packet packet) {
    int op = packet.opcode();
    boolean mailOp = op == CLAIM || op == DELETE;
    boolean requireSolo = !mailOp;
    int owner = EconomySession.owner(ctx, clientSession, !mailOp, requireSolo);
    return owner > 0;
  }
}
"""

_SYNTH_MAIL_SYNC = """
package org.jfzr.economy;
public final class MailSync {
  private static void handleSend(GameContext ctx, Session clientSession, Packet packet) {
    int senderId = resolveOwner(ctx, clientSession, true);
  }
  public static void claimOwned(GameContext ctx, Session clientSession, long id) {
    int owner = resolveOwner(ctx, clientSession, false);
  }
}
"""

_SYNTH_BANK_SYNC = """
package org.jfzr.economy;
public final class BankSync {
  public static boolean handle(GameContext ctx, Session clientSession, Packet packet) {
    int owner = EconomySession.owner(ctx, clientSession, true);
    return owner > 0;
  }
}
"""

_SYNTH_FEATURE_SHOP = """
package org.jfzr.feature;
final class FeatureShopPurchases {
  void onPurchase(Session clientSession, Packet packet) {
    service.purchase(clientSession.characterId());
  }
  void onExpandInventory(Session clientSession, Packet packet) {
    dao.purchase(clientSession.characterId());
  }
}
"""

_SYNTH_FEATURE_HANDLER = """
package org.jfzr.feature;
public final class FeatureHandler {
  public boolean onUplink(Session clientSession, Packet packet) {
    switch (packet.opcode()) {
      case 25353: purchases.onExpandInventory(clientSession, packet); return true;
      case 49933: purchases.onPurchase(clientSession, packet); return true;
      default: return false;
    }
  }
}
"""

_SYNTH_FEATURE_COMMAND_ROUTER = """
package org.jfzr.handler;
final class FeatureCommandRouter {
  static void bindFeatures(Builder index) {
    index.game("feature.request", (h, s, p) -> h.features.onUplink(s, p),
        OP_FEATURE_REQUEST_6309, OP_FEATURE_REQUEST_C30D);
  }
}
"""

_SYNTH_PHASE8 = """
package org.jfzr.feature;
public final class Phase8GameplayRouter {
  private static final int OP_RIDE_VEHICLE = 0x1089;
  private static final int OP_DEADLY_SKILL_MODE = 0x4DF6;
  private static final int OP_LV_DAILY_C2S = 0x1F72;
  private static final int OP_LV_POINT_C2S = 0x60ED;
  private static final int OP_LV_REWARD_C2S = 0x31BA;
  private static final int OP_IMP_EQUIP_C2S = 0x2D1E;

  static boolean handle(GameContext ctx, Session clientSession, Packet packet) {
    int op = packet.opcode();
    if (!isSceneAllowed(op, clientSession)) {
      return true;
    }
    switch (op) {
      case OP_RIDE_VEHICLE -> handleRideVehicle(ctx, clientSession, packet);
      case OP_DEADLY_SKILL_MODE -> handleDeadlySkillMode(ctx, clientSession, packet);
      case OP_LV_DAILY_C2S -> LevelRewardActions.handleLevelUpDaily(ctx, clientSession, packet);
      case OP_LV_POINT_C2S -> LevelRewardActions.handleLevelUpPoint(ctx, clientSession, packet);
      case OP_LV_REWARD_C2S -> LevelRewardActions.handleLevelUpReward(ctx, clientSession, packet);
      case OP_IMP_EQUIP_C2S -> handleImprintingEquip(ctx, clientSession, packet);
    }
    return true;
  }

  private static boolean isSceneAllowed(int op, Session clientSession) {
    if (op == OP_DEADLY_SKILL_MODE) {
      return !clientSession.villageEntry();
    }
    if (op == OP_RIDE_VEHICLE || op == OP_IMP_EQUIP_C2S) {
      return clientSession.villageEntry();
    }
    return true;
  }

  private static void handleRideVehicle(GameContext ctx, Session clientSession, Packet packet) {
    VehicleValidationService.handleRideVehicle(
        ctx, clientSession, packet, clientSession.villageEntry(),
        VehicleValidationService.isSessionAlive(clientSession));
  }

  public static void handleDeadlySkillMode(GameContext ctx, Session clientSession, Packet packet) {
    if (!clientSession.villageEntry() && clientSession.stageRoom().combat() != null) {
      broadcast(ctx, clientSession);
    }
  }

  private static void handleImprintingEquip(GameContext ctx, Session clientSession, Packet packet) {
    ImprintingStore.equipImprinting(ctx.database(), clientSession.characterId());
  }
}
"""

_SYNTH_LEVEL_REWARDS = """
package org.jfzr.feature;
public final class LevelRewardActions {
  static void handleLevelUpDaily(GameContext ctx, Session clientSession, Packet packet) {}
  static void handleLevelUpPoint(GameContext ctx, Session clientSession, Packet packet) {}
  static void handleLevelUpReward(GameContext ctx, Session clientSession, Packet packet) {}
}
"""

_SYNTH_PHASE9 = """
package org.jfzr.feature;
public final class Phase9GameplayRouter {
  static boolean handle(GameContext ctx, Session clientSession, Packet inputPacket) {
    if (isTownOnlyOpcode(inputPacket.opcode()) && !clientSession.villageEntry()) {
      return true;
    }
    return true;
  }

  private static boolean isTownOnlySystem(String system) {
    return switch (system) {
      case "Market", "Fishing", "Plant", "Collection", "Force" -> true;
      default -> false;
    };
  }
}
"""

_SYNTH_PHASE9_WIRE = """
package org.jfzr.protocol;
public final class Phase9Wire {
  static {
    add(0x3356, "Market", "BuyProduct", "LH", 0x5380);
    add(0x54C1, "Petition", "CompletePetExplore", "IP", 0x9FD5);
    add(0xDF8A, "Petition", "DeletePetStorage", "LB", 0x911E);
    add(0xCCEF, "Petition", "ExplorePet", "IIB", 0x9FD5);
    add(0xC50F, "Petition", "RequestSendPetition", "WWI", 0x48CE);
  }
}
"""

_SYNTH_STAGE_CLEAR = """
package org.jfzr.handler;
final class StageClearRewards {
  static void handle(GameHandler game, Session clientSession, Packet packet) {
    String stageId = clientSession.currentStage();
    byte[] ackBody = packet.body();
    if (!clientSession.villageEntry() && stageId != null && !stageId.isBlank()) {
      ackBody = settleDungeonClear(game, clientSession, stageId, ackBody);
      if (ackBody == null) {
        return;
      }
    }
    game.ctx.sendPacket(clientSession, new Packet(F_STAGE_CLEAR, ackBody));
  }
}
"""


def _write_non_p12_fixture(root: Path, overrides: dict[str, str] | None = None) -> None:
    files = {
        "handler/OpcodeCatalog.java": _SYNTH_OPCODE_CATALOG,
        "handler/FeatureCommandRouter.java": _SYNTH_FEATURE_COMMAND_ROUTER,
        "handler/StageClearRewards.java": _SYNTH_STAGE_CLEAR,
        "economy/EconomyPacketRouter.java": _SYNTH_ECONOMY,
        "economy/MailSync.java": _SYNTH_MAIL_SYNC,
        "economy/BankSync.java": _SYNTH_BANK_SYNC,
        "feature/FeatureShopPurchases.java": _SYNTH_FEATURE_SHOP,
        "feature/FeatureHandler.java": _SYNTH_FEATURE_HANDLER,
        "feature/Phase8GameplayRouter.java": _SYNTH_PHASE8,
        "feature/LevelRewardActions.java": _SYNTH_LEVEL_REWARDS,
        "feature/Phase9GameplayRouter.java": _SYNTH_PHASE9,
        "protocol/Phase9Wire.java": _SYNTH_PHASE9_WIRE,
    }
    if overrides:
        files.update(overrides)
    base = root / "server-source/src/main/java/org/jfzr"
    for rel, content in files.items():
        path = base / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding="utf-8")


class TestL106NonP12ResidualGaps(unittest.TestCase):
    def test_real_repo_detects_exact_12_high_risk_routes_and_stage_clear_depth_gap(self) -> None:
        report = audit.run_audit(REPO_ROOT)
        summary = report["summary"]
        non_p12 = report["non_p12_audit"]
        n_summary = non_p12["summary"]

        self.assertEqual(summary["non_p12_high_risk_gap_count"], 12)
        self.assertEqual(summary["stage_clear_depth_gap_count"], 1)
        self.assertTrue(summary["phase9_global_alive_gap"])
        self.assertEqual(
            n_summary["vulnerable_by_router"],
            {
                "EconomyPacketRouter": 2,
                "FeatureShopPurchases": 2,
                "Phase8GameplayRouter": 4,
                "Phase9GameplayRouter": 4,
            },
        )

        by_key = {(r["router"], r["opcode"]): r for r in non_p12["routes"]}

        # 1. EconomyPacketRouter: 0x3096 / 0x28F6 flagged; 0x59D4 positive reference safe
        for op in (0x3096, 0x28F6):
            row = by_key[("EconomyPacketRouter", op)]
            self.assertTrue(row["vulnerable"])
            self.assertEqual(row["town_param"], "false")
            self.assertEqual(row["dispatch_route"], "character.mail")
            self.assertEqual(row["dispatch_scene_policy"], "ANY")
            self.assertIn("V5", row["violation_classes"])
            self.assertIn("V7", row["violation_classes"])
        send_mail = by_key[("EconomyPacketRouter", 0x59D4)]
        self.assertFalse(send_mail["vulnerable"])
        self.assertEqual(send_mail["town_param"], "true")
        self.assertFalse(by_key[("EconomyPacketRouter", 0xF150)]["vulnerable"])
        self.assertFalse(by_key[("EconomyPacketRouter", 0x9CCC)]["vulnerable"])
        self.assertFalse(by_key[("EconomyPacketRouter", 0xE8DF)]["vulnerable"])

        # 2. FeatureShopPurchases: 0xC30D / 0x6309 flagged under feature.request(ANY)
        for op in (0xC30D, 0x6309):
            row = by_key[("FeatureShopPurchases", op)]
            self.assertTrue(row["vulnerable"])
            self.assertEqual(row["dispatch_route"], "feature.request")
            self.assertEqual(row["dispatch_scene_policy"], "ANY")
            self.assertFalse(row["has_town_guard"])
            self.assertFalse(row["has_alive_guard"])
            self.assertEqual(row["violation_classes"], ("V6", "V7"))

        # 3. Phase8GameplayRouter: 0x4DF6 converged to alive-only (V7); 3 level rewards flagged;
        #    0x1089 positive reference and Imprinting safe
        deadly = by_key[("Phase8GameplayRouter", 0x4DF6)]
        self.assertTrue(deadly["vulnerable"])
        self.assertTrue(deadly["has_not_village_guard"])
        self.assertFalse(deadly["has_alive_guard"])
        self.assertEqual(deadly["violation_classes"], ("V7",))

        for op in (0x1F72, 0x60ED, 0x31BA):
            row = by_key[("Phase8GameplayRouter", op)]
            self.assertTrue(row["vulnerable"])
            self.assertFalse(row["has_town_guard"])
            self.assertFalse(row["has_alive_guard"])
            self.assertEqual(row["violation_classes"], ("V6", "V7"))

        ride = by_key[("Phase8GameplayRouter", 0x1089)]
        self.assertFalse(ride["vulnerable"])
        self.assertTrue(ride["has_town_guard"])
        self.assertTrue(ride["has_alive_guard"])
        for imp_op in (0x2D1E, 0xD823, 0xDE4F, 0x1C9A):
            self.assertFalse(by_key[("Phase8GameplayRouter", imp_op)]["vulnerable"])

        # 4. Phase9GameplayRouter: endgame.Petition (4 routes) + global alive gap flagged
        p9_meta = non_p12["phase9_meta"]
        self.assertEqual(p9_meta["omitted_systems"], ["Petition"])
        self.assertEqual(
            p9_meta["town_only_systems"],
            ["Collection", "Fishing", "Force", "Market", "Plant"],
        )
        self.assertTrue(p9_meta["global_alive_gap"])
        for pet_op in (0x54C1, 0xDF8A, 0xCCEF, 0xC50F):
            row = by_key[("Phase9GameplayRouter", pet_op)]
            self.assertTrue(row["vulnerable"])
            self.assertEqual(row["dispatch_route"], "endgame.Petition")
            self.assertEqual(row["violation_classes"], ("V6", "V7"))
        self.assertFalse(by_key[("Phase9GameplayRouter", 0x3356)]["vulnerable"])

        # 5. StageClearRewards: dispatch blocked (DUNGEON_ONLY), handler L66 depth ACK gap
        sc = non_p12["stage_clear_depth_audit"]
        self.assertIsNotNone(sc)
        self.assertEqual(sc["opcode_hex"], "0x3BBF")
        self.assertEqual(sc["ack_opcode_hex"], "0x2245")
        self.assertTrue(sc["dispatch_layer_blocked"])
        self.assertTrue(sc["handler_depth_ack_gap"])
        self.assertEqual(sc["ack_line"], 66)
        self.assertEqual(sc["status"], "dispatch_blocked_handler_depth_ack_gap")
        self.assertIn("L66", sc["reason"])
        self.assertIn("0x2245", sc["reason"])

    def test_synthetic_residual_gaps_detected_and_cleared_when_patched(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_non_p12_fixture(root)
            unpatched = audit.audit_non_p12_routes(root)
            self.assertEqual(unpatched["summary"]["high_risk_gap_count"], 12)
            self.assertEqual(unpatched["summary"]["stage_clear_depth_gap_count"], 1)
            self.assertTrue(unpatched["summary"]["phase9_global_alive_gap"])

            by_key = {(r["router"], r["opcode"]): r for r in unpatched["routes"]}
            self.assertFalse(by_key[("EconomyPacketRouter", 0x59D4)]["vulnerable"])
            self.assertFalse(by_key[("Phase8GameplayRouter", 0x1089)]["vulnerable"])
            self.assertEqual(by_key[("Phase8GameplayRouter", 0x4DF6)]["violation_classes"], ("V7",))

            # Apply fixes to all 4 residual gap classes
            patched_overrides = {
                "economy/EconomyPacketRouter.java": _SYNTH_ECONOMY.replace(
                    "EconomySession.owner(ctx, clientSession, !mailOp, requireSolo)",
                    "EconomySession.owner(ctx, clientSession, true, requireSolo)",
                ),
                "feature/FeatureShopPurchases.java": _SYNTH_FEATURE_SHOP.replace(
                    "service.purchase(clientSession.characterId());",
                    "if (!clientSession.villageEntry() || clientSession.combatPlayerHp() <= 0) return;\n"
                    "    service.purchase(clientSession.characterId());",
                ).replace(
                    "dao.purchase(clientSession.characterId());",
                    "if (!clientSession.villageEntry() || clientSession.combatPlayerHp() <= 0) return;\n"
                    "    dao.purchase(clientSession.characterId());",
                ),
                "feature/Phase8GameplayRouter.java": _SYNTH_PHASE8.replace(
                    "if (op == OP_RIDE_VEHICLE || op == OP_IMP_EQUIP_C2S) {",
                    "if (op == OP_RIDE_VEHICLE || op == OP_IMP_EQUIP_C2S"
                    " || op == OP_LV_DAILY_C2S || op == OP_LV_POINT_C2S || op == OP_LV_REWARD_C2S) {",
                ).replace(
                    "if (!isSceneAllowed(op, clientSession)) {",
                    "if (!isSceneAllowed(op, clientSession) || clientSession.combatPlayerHp() <= 0) {",
                ),
                "feature/Phase9GameplayRouter.java": _SYNTH_PHASE9.replace(
                    'case "Market", "Fishing", "Plant", "Collection", "Force" -> true;',
                    'case "Market", "Fishing", "Plant", "Collection", "Force", "Petition" -> true;',
                ).replace(
                    "if (isTownOnlyOpcode(inputPacket.opcode()) && !clientSession.villageEntry()) {",
                    "if ((isTownOnlyOpcode(inputPacket.opcode()) && !clientSession.villageEntry())"
                    " || clientSession.combatPlayerHp() <= 0) {",
                ),
                "handler/StageClearRewards.java": _SYNTH_STAGE_CLEAR.replace(
                    "byte[] ackBody = packet.body();",
                    "if (clientSession.villageEntry() || stageId == null || stageId.isBlank()) { return; }\n"
                    "    byte[] ackBody = packet.body();",
                ),
            }
            _write_non_p12_fixture(root, patched_overrides)
            patched = audit.audit_non_p12_routes(root)
            self.assertEqual(patched["summary"]["high_risk_gap_count"], 0)
            self.assertEqual(patched["summary"]["stage_clear_depth_gap_count"], 0)
            self.assertFalse(patched["summary"]["phase9_global_alive_gap"])
            self.assertEqual(patched["stage_clear_depth_audit"]["status"], "safe")


if __name__ == "__main__":
    unittest.main()
