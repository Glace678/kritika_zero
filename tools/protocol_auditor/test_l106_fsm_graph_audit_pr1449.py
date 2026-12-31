# 【模块职责】以实库索引与合成 V5/V6/V7 越权跳态用例验证 L106 FSM 审计器。
# 【上游入口与下游输出】调用 l106_fsm_graph_audit_pr1449 解析真实与临时 Java 源码，断言无漏报无误报。
# 【线程模型与不变量】所有合成用例运行在独立临时目录，零写入仓内任何 Java 或数据文件。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增规则须同时覆盖正例检出与安全路由不误报。
"""Unit tests for L106 FSM Graph Auditor (real repo + synthetic V5/V6/V7 cases)."""

from __future__ import annotations

from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import l106_fsm_graph_audit_pr1449 as audit

REPO_ROOT = Path(__file__).resolve().parents[2]

SYNTH_ECONOMY = """
public final class EconomyPacketRouter {
  private static final int CRAFT = 0xE4E4, CLAIM = 0x3096, DELETE = 0x28F6;
  public static void register(RequestGroup.Registrar target) {
    target.bind("character.mail", Scope.ALL, MailSync::handle, 0xf150, 0x9ccc, 0x59d4);
    target.bind("character.mail", Scope.ALL, EconomyPacketRouter::transaction, CLAIM, DELETE);
    target.bind("economy.order", Scope.SOLO, EconomyPacketRouter::transaction, CRAFT);
  }
  private static boolean transaction(GameContext ctx, Session s, Packet p) {
    int op = p.opcode();
    boolean mailOp = op == CLAIM || op == DELETE;
    int owner = EconomySession.owner(ctx, s, !mailOp, !mailOp);
    return owner > 0;
  }
}
"""

SYNTH_MAIL = """
public final class MailSync {
  private static void handleSend(GameContext ctx, Session s, Packet p) {
    int sender = resolveOwner(ctx, s, true);
  }
  public static void claimOwned(GameContext ctx, Session s, long id) {
    int owner = resolveOwner(ctx, s, false);
  }
}
"""

SYNTH_PHASE8_V6 = """
public final class Phase8GameplayRouter {
  private static final int OP_RIDE_VEHICLE = 0x1089;
  private static final int OP_IMP_EQUIP_C2S = 0x2D1E, OP_IMP_EQUIP_S2C = 0xEAF6;
  static boolean handle(GameContext ctx, Session s, Packet p) {
    int op = p.opcode();
    if (!WearSync.selected(ctx, s)) return true;
    switch (op) {
      case OP_RIDE_VEHICLE -> handleRideVehicle(ctx, s, p);
      case OP_IMP_EQUIP_C2S -> handleImprintingEquip(ctx, s, p);
    }
    return true;
  }
  private static void handleRideVehicle(GameContext ctx, Session s, Packet p) {
    VehicleValidationService.handleRideVehicle(ctx, s, p, s.villageEntry(), VehicleValidationService.isSessionAlive(s));
  }
  private static void handleImprintingEquip(GameContext ctx, Session s, Packet p) {
    ImprintingStore.equipImprinting(ctx.database(), s.characterId());
  }
}
"""

SYNTH_PHASE9_V6 = """
public final class Phase9GameplayRouter {
  static boolean handle(GameContext ctx, Session s, Packet p) {
    if (!WearSync.selected(ctx, s)) return true;
    return true;
  }
  private static Packet original(Phase9Endgame g, Packet p) {
    switch (p.opcode()) {
      case 0x12A6: return null;
      case 0xE990: return null;
    }
    return null;
  }
}
"""

SYNTH_SHOP_V6 = """
final class FeatureShopPurchases {
  void onPurchase(Session s, Packet p) { service.purchase(s.characterId()); }
  void onExpandInventory(Session s, Packet p) { dao.purchase(s.characterId()); }
}
"""

SYNTH_HANDLER_V6 = """
public final class FeatureHandler {
  public boolean onUplink(Session s, Packet p) {
    switch (p.opcode()) {
      case 49933: purchases.onPurchase(s, p); return true;
      case 25353: purchases.onExpandInventory(s, p); return true;
      default: return false;
    }
  }
}
"""

SYNTH_PHASE8_V7 = """
public final class Phase8GameplayRouter {
  private static final int OP_DEADLY_SKILL_MODE = 0x4DF6;
  private static final int OP_LV_DAILY_C2S = 0x1F72, OP_LV_DAILY_S2C = 0xCEF6;
  static boolean handle(GameContext ctx, Session s, Packet p) {
    int op = p.opcode();
    switch (op) {
      case OP_DEADLY_SKILL_MODE -> handleDeadlySkillMode(ctx, s, p);
      case OP_LV_DAILY_C2S -> LevelRewardActions.handleLevelUpDaily(ctx, s, p);
    }
    return true;
  }
  public static void handleDeadlySkillMode(GameContext ctx, Session s, Packet p) {
    if (s.stageRoom() != null && s.stageRoom().combat() != null) {
      broadcast(ctx, s);
    }
  }
}
"""

SYNTH_LEVEL_V7 = """
public final class LevelRewardActions {
  static void handleLevelUpDaily(GameContext ctx, Session s, Packet p) {
    claimDailyLevelUp(ctx.database(), s.characterId());
  }
}
"""


class L106RealRepoAuditTests(unittest.TestCase):
    def test_real_repo_full_indexing_and_exact_20_bypasses(self) -> None:
        report = audit.audit_repository(REPO_ROOT)
        summary = report["summary"]
        self.assertEqual(summary["by_router"], {
            "EconomyPacketRouter": 26,
            "Phase8GameplayRouter": 9,
            "Phase9GameplayRouter": 8,
            "FeatureShopPurchases": 2,
        })
        self.assertEqual(summary["total_indexed"], 45)
        self.assertEqual(summary["vulnerable_by_router"], {
            "EconomyPacketRouter": 2,
            "Phase8GameplayRouter": 8,
            "Phase9GameplayRouter": 8,
            "FeatureShopPurchases": 2,
        })
        self.assertEqual(summary["total_vulnerable"], 20)
        self.assertEqual(summary["total_safe"], 25)

    def test_real_repo_zero_false_positives_and_exact_attack_paths(self) -> None:
        report = audit.audit_repository(REPO_ROOT)
        by_key = {(r["router"], r["opcode"]): r for r in report["routes"]}

        ride = by_key[("Phase8GameplayRouter", 0x1089)]
        self.assertFalse(ride["vulnerable"])
        self.assertTrue(ride["has_town_guard"])
        self.assertTrue(ride["has_alive_guard"])

        send_mail = by_key[("EconomyPacketRouter", 0x59D4)]
        self.assertFalse(send_mail["vulnerable"])
        self.assertEqual(send_mail["town_param"], "true")

        for op in (0x3096, 0x28F6):
            row = by_key[("EconomyPacketRouter", op)]
            self.assertTrue(row["vulnerable"])
            self.assertEqual(row["town_param"], "false")
            self.assertIn("V5", row["violation_classes"])
            self.assertIn("IN_STAGE -> MAIL", row["attack_paths"])

        deadly = by_key[("Phase8GameplayRouter", 0x4DF6)]
        self.assertTrue(deadly["vulnerable"])
        self.assertFalse(deadly["has_not_village_guard"])
        self.assertFalse(deadly["has_alive_guard"])
        self.assertIn("V7", deadly["violation_classes"])
        self.assertIn("IN_STAGE -> DEAD -> DEAD_ACTION", deadly["attack_paths"])

        for op in (0xC30D, 0x6309):
            row = by_key[("FeatureShopPurchases", op)]
            self.assertTrue(row["vulnerable"])
            self.assertIn("V6", row["violation_classes"])
            self.assertIn("IN_STAGE -> SHOP", row["attack_paths"])


class L106ParserAndSyntheticBypassTests(unittest.TestCase):
    def test_comma_separated_constants_and_target_bind_parser(self) -> None:
        snippet = """
        public final class SampleRouter {
          private static final int OP_A = 0x1F72, OP_B = 0xCEF6;
          private static final int CLAIM = 0x3096, DELETE = 0x28F6;
          public static void register(RequestGroup.Registrar target) {
            target.bind("character.mail", Scope.ALL, SampleRouter::transaction, CLAIM, DELETE, 0x59d4);
          }
        }
        """
        consts = audit.parse_java_constants(snippet)
        self.assertEqual(consts, {"OP_A": 0x1F72, "OP_B": 0xCEF6, "CLAIM": 0x3096, "DELETE": 0x28F6})
        binds = audit.parse_target_bindings(snippet, consts)
        self.assertEqual([b["opcode"] for b in binds], [0x3096, 0x28F6, 0x59D4])

    def test_v5_in_stage_mail_claim_delete_bypass_and_safe_send(self) -> None:
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            eco_path = root / "EconomyPacketRouter.java"
            mail_path = root / "MailSync.java"
            eco_path.write_text(SYNTH_ECONOMY, encoding="utf-8")
            mail_path.write_text(SYNTH_MAIL, encoding="utf-8")

            rows = {r.opcode: r for r in audit.audit_economy_router(eco_path, mail_path, None)}
            self.assertEqual(len(rows), 6)
            self.assertTrue(rows[0x3096].vulnerable)
            self.assertTrue(rows[0x28F6].vulnerable)
            self.assertIn("V5", rows[0x3096].violation_classes)
            self.assertIn("IN_STAGE -> MAIL", rows[0x3096].attack_paths)
            self.assertFalse(rows[0x59D4].vulnerable)
            self.assertFalse(rows[0xE4E4].vulnerable)
            self.assertFalse(rows[0xF150].vulnerable)
            self.assertFalse(rows[0x9CCC].vulnerable)

            eco_path.write_text(SYNTH_ECONOMY.replace("!mailOp, !mailOp", "true, !mailOp"), encoding="utf-8")
            patched = {r.opcode: r for r in audit.audit_economy_router(eco_path, mail_path, None)}
            self.assertFalse(patched[0x3096].vulnerable)
            self.assertFalse(patched[0x28F6].vulnerable)

    def test_v6_in_stage_phase8_phase9_and_shop_bypass_with_method_isolation(self) -> None:
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            p8, p9 = root / "Phase8GameplayRouter.java", root / "Phase9GameplayRouter.java"
            shop, fh = root / "FeatureShopPurchases.java", root / "FeatureHandler.java"
            p8.write_text(SYNTH_PHASE8_V6, encoding="utf-8")
            p9.write_text(SYNTH_PHASE9_V6, encoding="utf-8")
            shop.write_text(SYNTH_SHOP_V6, encoding="utf-8")
            fh.write_text(SYNTH_HANDLER_V6, encoding="utf-8")

            r8 = {r.opcode: r for r in audit.audit_phase8_router(p8, None)}
            self.assertFalse(r8[0x1089].vulnerable)
            self.assertTrue(r8[0x2D1E].vulnerable)
            self.assertIn("V6", r8[0x2D1E].violation_classes)
            self.assertIn("IN_STAGE -> SHOP", r8[0x2D1E].attack_paths)

            r9 = {r.opcode: r for r in audit.audit_phase9_router(p9)}
            self.assertEqual(set(r9.keys()), {0x12A6, 0xE990})
            self.assertTrue(all("V6" in r.violation_classes for r in r9.values()))

            rs = {r.opcode: r for r in audit.audit_feature_shop(shop, fh)}
            self.assertEqual(set(rs.keys()), {0xC30D, 0x6309})
            self.assertTrue(all("IN_STAGE -> SHOP" in r.attack_paths for r in rs.values()))

    def test_v7_dead_state_deadly_skill_mode_and_level_reward_bypass(self) -> None:
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            p8, lv = root / "Phase8GameplayRouter.java", root / "LevelRewardActions.java"
            p8.write_text(SYNTH_PHASE8_V7, encoding="utf-8")
            lv.write_text(SYNTH_LEVEL_V7, encoding="utf-8")

            rows = {r.opcode: r for r in audit.audit_phase8_router(p8, lv)}
            self.assertTrue(rows[0x4DF6].vulnerable)
            self.assertIn("V7", rows[0x4DF6].violation_classes)
            self.assertIn("IN_STAGE -> DEAD -> DEAD_ACTION", rows[0x4DF6].attack_paths)
            self.assertTrue(rows[0x1F72].vulnerable)
            self.assertIn("V7", rows[0x1F72].violation_classes)

            patched_java = SYNTH_PHASE8_V7.replace(
                "s.stageRoom().combat() != null",
                "s.stageRoom().combat() != null && !s.villageEntry() && s.combatPlayerHp() > 0",
            )
            p8.write_text(patched_java, encoding="utf-8")
            patched = {r.opcode: r for r in audit.audit_phase8_router(p8, lv)}
            self.assertFalse(patched[0x4DF6].vulnerable)


if __name__ == "__main__":
    unittest.main()
