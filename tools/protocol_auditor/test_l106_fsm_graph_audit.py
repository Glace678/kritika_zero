#!/usr/bin/env python3
# 【模块职责】验证统一主入口 l106_fsm_graph_audit 对 8+ 类合成越权跳态、P12 守卫矩阵、动态路由基线与真实仓零误报的完整覆盖。
# 【上游入口与下游输出】调用 l106_fsm_graph_audit 执行合成夹具、真实仓只读审计与 CLI 导出验证。
# 【线程模型与不变量】仅在临时目录构造合成夹具，对真实仓库严格只读，零修改任何 Java 源码。
# 【安全修改指南】新增守卫或跨态规则时同步补充正反例，使用 python3 -m unittest 全量运行。

from __future__ import annotations

import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parents[1]
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l106_fsm_graph_audit as audit  # noqa: E402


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


def _write_file(root: Path, rel: str, content: str) -> None:
    target = root / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(content, encoding="utf-8")


def _write_p12_synthetic_repo(root: Path) -> None:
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


def _build_clean_full_synthetic_repo(root: Path) -> None:
    """Create a minimal, fully-guarded synthetic server-source tree (zero-false-positive baseline)."""
    _write_file(
        root,
        "src/main/resources/opcodes.csv",
        "\n".join([
            "# opcode,name,direction,status,note",
            "0x712B,Apple::Protocol::ToServer::Gateway::LogOn,C2S,confirmed,test",
            "0xB685,Apple::Protocol::ToServer::Session::SwitchChannel,C2S,confirmed,test",
            "0x67EE,Apple::Protocol::ToServer::StageSystem::StageEnter,C2S,confirmed,test",
            "0xD20F,Apple::Protocol::ToServer::StageSystem::StageEnterMid,C2S,confirmed,test",
            "0x3BBF,Apple::Protocol::ToServer::StageSystem::StageClear,C2S,confirmed,test",
            "0x1B1D,Apple::Protocol::ToServer::StageSystem::StageReward,C2S,confirmed,test",
            "0xA99E,Apple::Protocol::ToServer::CombatSystem::UseSkill,C2S,confirmed,test",
            "0xE61E,Apple::Protocol::ToServer::Economy::Enhance,C2S,confirmed,test",
            "0x3096,Apple::Protocol::ToServer::MailSystem::Claim,C2S,confirmed,test",
            "0x28F6,Apple::Protocol::ToServer::MailSystem::Delete,C2S,confirmed,test",
            "0xC30D,Apple::Protocol::ToServer::CashShop::Purchase,C2S,confirmed,test",
            "0x4DF6,Apple::Protocol::ToServer::DeadlySkillSystem::ModeChange,C2S,confirmed,test",
            "0x31BA,Apple::Protocol::ToServer::LevelUpRewardSystem::Claim,C2S,confirmed,test",
            "0x3356,Apple::Protocol::ToServer::MarketSystem::BuyProduct,C2S,confirmed,test",
            "0x0040,Apple::Protocol::ToServer::CashShopSystem::RequestPurchasePeriodPackage,C2S,confirmed,test",
        ]) + "\n",
    )
    _write_file(
        root,
        "src/main/resources/p12_wire_schemas.tsv",
        "\n".join([
            "# c2s_op\ts2c_op\twave\tsystem\tc2s_msg\ts2c_msg\troute_mode\tserialize_va\tonpacket_va\tfield_spec",
            "64\t46582\t2\tCashShopSystem\tRequestPurchasePeriodPackage\tResult\treply\t0x1\t0x2\tResult|i32|0|0",
            "47923\t31493\t2\tCashExchangeSystem\tRegisterGold\tRegisterGold\treply\t0x1\t0x2\tResult|i32|0|0",
        ]) + "\n",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/gateway/SceneOwnership.java",
        "package org.jfzr.gateway;\npublic final class SceneOwnership { public static boolean matches(int s, byte[] b) { return true; } }\n",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/handler/OpcodeCatalog.java",
        """package org.jfzr.handler;
final class OpcodeCatalog {
  static final int OP_SWITCH_CHANNEL = 46725;
  static final int OP_STAGE_ENTER = 26606;
  static final int OP_STAGE_ENTER_MID = 53775;
  static final int OP_STAGE_CLEAR = 15295;
  static final int OP_STAGE_REWARD = 0x1B1D;
  static final int OP_USE_SKILL = 43422;
  static final int OP_ECONOMY_ENHANCE = 0xE61E;
  static final int OP_FEATURE_REQUEST_C30D = 0xC30D;
  static boolean isPreCharacterSecondPassword(int opcode) { return false; }
  static boolean isAllowedBeforeSecondPassword(int opcode) { return opcode == OP_SWITCH_CHANNEL; }
  static boolean isPreCharacterAllowed(int opcode) {
    return switch (opcode) {
      case OP_SWITCH_CHANNEL -> true;
      default -> false;
    };
  }
  static boolean isAllowedDuringLoading(int opcode) { return false; }
}
""",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/handler/GatewayHandler.java",
        """package org.jfzr.handler;
public final class GatewayHandler {
  private static final int OP_LOGON = 28971;
  private void handlePacket(Session s, Packet p) {
    if (s.account().isEmpty() && p.opcode() != OP_LOGON) { return; }
    switch (p.opcode()) { case OP_LOGON: break; }
  }
}
""",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/handler/GameHandler.java",
        """package org.jfzr.handler;
public final class GameHandler {
  public void onPacket(Session s, Packet p) {
    if (s.account().isEmpty()) {
      if (p.opcode() != OP_SWITCH_CHANNEL || !claimSwitch(s, p.body())) { return; }
    }
  }
  private boolean ensureActiveOwner(Session s, String name, Packet p) {
    return this.ctx.sessions().isActiveAccountOwner(s);
  }
  private boolean blockOrDisconnectLoadingGate(Session s, Packet p, Target t) {
    return s.gate() != null && s.gate().isOpen() && !t.allowDuringLoading();
  }
  static boolean rejectIfSecondPasswordRequired(GameHandler g, Session s, int op, Packet p) {
    return !s.secondPasswordAuthenticated();
  }
  boolean dispatchTarget(Session s, Packet p, Target t, boolean solo) {
    if (!ensureActiveOwner(s, t.name(), p)) { return false; }
    if (!OpcodeCatalog.isAllowedBeforeSecondPassword(p.opcode()) && rejectIfSecondPasswordRequired(this, s, p.opcode(), p)) { return true; }
    if (t.requiresCharacter() && s.characterId() <= 0) { return true; }
    if (blockOrDisconnectLoadingGate(s, p, t)) { return true; }
    return true;
  }
}
""",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/handler/SessionGatewayRouter.java",
        """package org.jfzr.handler;
final class SessionGatewayRouter {
  static void bindSessions(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.game("gateway.enter", SessionGatewayRouter::onSwitchChannel, OP_SWITCH_CHANNEL);
  }
  static void detachCharacterRuntime(GameHandler g, Session s, boolean persist) {
    StageLifecycleRouter.clearSessionEntryState(s);
  }
  static void unbindActiveCharacter(GameHandler g, Session s) {
    detachCharacterRuntime(g, s, true);
  }
}
""",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/handler/StageLifecycleRouter.java",
        """package org.jfzr.handler;
final class StageLifecycleRouter {
  private static final java.util.Set<Session> ENTRY_IN_PROGRESS = java.util.Collections.emptySet();
  static void clearEntryInProgress(Session s) { ENTRY_IN_PROGRESS.remove(s); }
  static void clearSessionEntryState(Session s) { clearEntryInProgress(s); }
  static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.game("stage.enter", StageLifecycleRouter::onStageEnter, OP_STAGE_ENTER);
    index.game("stage.restart", StageLifecycleRouter::onStageEnterMid, OP_STAGE_ENTER_MID);
    index.game("stage.clear", StageClearRewards::handle, OP_STAGE_CLEAR);
    index.game("stage.reward", CombatActionRouter::onStageReward, OP_STAGE_REWARD);
  }
  static void onStageEnterMid(GameHandler g, Session s, Packet p) {
    if (!ENTRY_IN_PROGRESS.add(s)) { return; }
    boolean entered = false;
    try { entered = true; } finally { if (!entered) { ENTRY_IN_PROGRESS.remove(s); } }
  }
}
""",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/handler/StageClearRewards.java",
        """package org.jfzr.handler;
final class StageClearRewards {
  static void handle(GameHandler g, Session clientSession, Packet p) {
    if (clientSession.villageEntry()) { return; }
    g.ctx.sendPacket(clientSession, new Packet(F_STAGE_CLEAR, new byte[0]));
  }
}
""",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/handler/CombatActionRouter.java",
        """package org.jfzr.handler;
public final class CombatActionRouter {
  static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.game("combat.cast", CombatActionRouter::applySkillAndPublishMana, OP_USE_SKILL);
  }
  static void applySkillAndPublishMana(GameHandler g, Session s, Packet p) {
    if (s.villageEntry() || s.combatPlayerHp() <= 0) { return; }
  }
  static void onStageReward(GameHandler g, Session s, Packet p) {
    if (s.combatPlayerHp() <= 0) { return; }
  }
}
""",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/handler/TownServiceRouter.java",
        """package org.jfzr.handler;
final class TownServiceRouter {
  static void bindInventory(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.positioned("economy.enhance", EnhanceSync::handle, OP_ECONOMY_ENHANCE);
  }
}
""",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/game/EnhanceSync.java",
        "package org.jfzr.game;\npublic final class EnhanceSync { static void handle(Session s) { if (!s.villageEntry() || s.combatPlayerHp() <= 0) return; } }\n",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/handler/FeatureCommandRouter.java",
        """package org.jfzr.handler;
final class FeatureCommandRouter {
  static void bindFeatures(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.game("feature.request", FeatureHandler::onUplink, OP_FEATURE_REQUEST_C30D);
  }
}
""",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/feature/FeatureShopPurchases.java",
        """package org.jfzr.feature;
final class FeatureShopPurchases {
  void onPurchase(Session s, Packet p) {
    if (!s.villageEntry() || s.combatPlayerHp() <= 0) { return; }
  }
}
""",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/economy/EconomyPacketRouter.java",
        """package org.jfzr.economy;
public final class EconomyPacketRouter {
  private static final int CLAIM = 0x3096, DELETE = 0x28F6;
  public static void register(RequestGroup.Registrar target) {
    target.bind("character.mail", Scope.ALL, EconomyPacketRouter::transaction, CLAIM, DELETE);
  }
  private static boolean transaction(GameContext ctx, Session s, Packet p) {
    int owner = EconomySession.owner(ctx, s, true, true);
    return true;
  }
}
""",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/feature/P4FeatureRouter.java",
        """package org.jfzr.feature;
public final class P4FeatureRouter {
  public static void register(RequestGroup.Registrar target) {
    target.bind("progression.gameplay", Scope.SOLO, Phase8GameplayRouter::handle, 0x4DF6, 0x31BA);
  }
}
""",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/feature/Phase8GameplayRouter.java",
        """package org.jfzr.feature;
public final class Phase8GameplayRouter {
  private static final int OP_DEADLY_SKILL_MODE = 0x4DF6;
  private static final int OP_LV_REWARD_C2S = 0x31BA;
  static boolean handle(GameContext ctx, Session s, Packet p) {
    if (!s.villageEntry() && p.opcode() != OP_DEADLY_SKILL_MODE) { return true; }
    return true;
  }
  public static void handleDeadlySkillMode(GameContext ctx, Session s, Packet p, long nowMs) {
    if (s.villageEntry() || s.combatPlayerHp() <= 0) { return; }
  }
}
""",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/protocol/Phase9Wire.java",
        """package org.jfzr.protocol;
public final class Phase9Wire {
  static { add(0x3356, "Market", "BuyProduct", "LH", 0x5380); }
}
""",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/feature/Phase9GameplayRouter.java",
        """package org.jfzr.feature;
public final class Phase9GameplayRouter {
  static boolean handle(GameContext ctx, Session s, Packet p) {
    if (!s.villageEntry() || s.combatPlayerHp() <= 0) { return true; }
    return true;
  }
}
""",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/feature/P12WaveRouter.java",
        """package org.jfzr.feature;
public final class P12WaveRouter {
  private static final int[] REDLINE_LIST = { 0x0019 };
  public static boolean tryHandle(GameContext ctx, Session s, Packet p) {
    if (!s.villageEntry() || s.combatPlayerHp() <= 0) { return true; }
    return true;
  }
}
""",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/feature/P12WaveHandlers.java",
        "package org.jfzr.feature;\npublic final class P12WaveHandlers {}\n",
    )


class TestL106FsmGraphAudit(unittest.TestCase):
    """P12 guard matrix & dynamic schema baseline tests."""

    def test_v4_synthetic_cross_state_shortcuts_and_positive_reference(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_p12_synthetic_repo(root)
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
            _write_p12_synthetic_repo(root)
            report = audit.run_audit(root)

        overlaps = report["core_overlaps"]
        self.assertEqual(len(overlaps), 1)
        overlap = overlaps[0]
        self.assertEqual(overlap["c2s_hex"], "0x9E2C")
        self.assertEqual(overlap["source"], "core_game_handler")
        self.assertEqual(overlap["core_symbol"], "OP_AUTH_SECOND_PWD")
        self.assertEqual(overlap["p12_system"], "SessionSystem")
        self.assertTrue(overlap["also_in_p12"])

    def test_real_repo_readonly_p12_index_and_guard_matrix_dynamic(self) -> None:
        tsv_path = REPO_ROOT / "server-source/src/main/resources/p12_wire_schemas.tsv"
        expected_p12_rows = sum(
            1 for line in tsv_path.read_text(encoding="utf-8").splitlines()
            if line.strip() and not line.lstrip().startswith("#")
        )
        expected_p12_files = len(list((REPO_ROOT / "server-source/src/main/java/org/jfzr/feature").glob("P12*.java")))

        report = audit.run_audit(REPO_ROOT)
        summary = report["summary"]

        self.assertEqual(summary["p12_route_count"], expected_p12_rows)
        self.assertGreaterEqual(summary["p12_route_count"], 489)
        self.assertEqual(summary["p12_service_file_count"], expected_p12_files)
        self.assertGreater(summary["core_overlap_count"], 0)
        self.assertEqual(
            summary["unified_route_count"],
            summary["p12_route_count"] + summary["core_catalog_count"] - summary["core_overlap_count"],
        )

        ref_entry = report["guard_matrix"]["P12TownBankTeleportService.java"]
        self.assertTrue(ref_entry["has_village_guard"])
        self.assertTrue(ref_entry["has_alive_hp_guard"])
        self.assertTrue(ref_entry["is_positive_reference"])

        dot_edges = [audit.FsmEdge(**edge) for edge in report["fsm_edges"]]
        dot_text = audit.render_dot(dot_edges)
        self.assertIn('color="red", style="dashed"', dot_text)


class TestL106UnifiedSyntheticAndRealRepo(unittest.TestCase):
    """Verify 100% synthetic trap recall across all 8+ jump classes and zero false positives on c76e293b7."""

    def _run_synthetic(self, mutator) -> tuple[dict, str, str]:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "server-source"
            out = Path(tmp) / "out"
            _build_clean_full_synthetic_repo(root)
            mutator(root)
            report = audit.audit_repository(root, out)
            dot = (out / "l106_fsm_graph.dot").read_text(encoding="utf-8")
            mmd = (out / "l106_fsm_graph.mmd").read_text(encoding="utf-8")
            return report, dot, mmd

    def _assert_detected(self, report: dict, dot: str, mmd: str, vtype: str) -> None:
        matched = [f for f in report["findings"] if f["violation_type"] == vtype]
        self.assertTrue(matched, f"Expected {vtype} to be detected")
        for f in matched:
            self.assertTrue(f["shortest_attack_path"])
            self.assertEqual(f["shortest_attack_path"][0], "CONNECTED")
        self.assertIn(vtype, dot)
        self.assertIn('color="crimson"', dot)
        self.assertIn(vtype, mmd)
        self.assertIn("[ALERT/", mmd)

    def test_synthetic_clean_control_zero_false_positives(self) -> None:
        report, dot, mmd = self._run_synthetic(lambda _r: None)
        self.assertEqual(report["summary"]["findings_count"], 0, msg=str(report["findings"]))
        self.assertEqual(report["summary"]["blackholes_count"], 0)
        self.assertNotIn('color="crimson"', dot)
        self.assertNotIn("[ALERT/", mmd)

    def test_synthetic_01_unauth_stage_enter(self) -> None:
        def mutate(root: Path) -> None:
            _write_file(
                root,
                "src/main/java/org/jfzr/handler/GameHandler.java",
                "package org.jfzr.handler;\npublic final class GameHandler {\n"
                "  public void onPacket(Session s, Packet p) { handlePacket(s, p); }\n"
                "  boolean dispatchTarget(Session s, Packet p, Target t, boolean solo) {\n"
                "    if (t.requiresCharacter() && s.characterId() <= 0) { return true; }\n"
                "    if (s.gate() != null && s.gate().isOpen() && !t.allowDuringLoading()) { return true; }\n"
                "    return true;\n  }\n}\n",
            )
        report, dot, mmd = self._run_synthetic(mutate)
        self._assert_detected(report, dot, mmd, audit.VIOLATION_UNAUTH_STAGE_ENTER)

    def test_synthetic_02_pre_char_economy(self) -> None:
        def mutate(root: Path) -> None:
            path = root / "src/main/java/org/jfzr/handler/OpcodeCatalog.java"
            path.write_text(
                path.read_text(encoding="utf-8").replace(
                    "case OP_SWITCH_CHANNEL -> true;",
                    "case OP_SWITCH_CHANNEL, OP_ECONOMY_ENHANCE -> true;",
                ),
                encoding="utf-8",
            )
        report, dot, mmd = self._run_synthetic(mutate)
        self._assert_detected(report, dot, mmd, audit.VIOLATION_PRE_CHAR_ECONOMY)

    def test_synthetic_03_loading_state_bypass(self) -> None:
        def mutate(root: Path) -> None:
            path = root / "src/main/java/org/jfzr/handler/GameHandler.java"
            path.write_text(
                path.read_text(encoding="utf-8").replace(
                    "if (blockOrDisconnectLoadingGate(s, p, t)) { return true; }",
                    "// loading gate removed",
                ),
                encoding="utf-8",
            )
        report, dot, mmd = self._run_synthetic(mutate)
        self._assert_detected(report, dot, mmd, audit.VIOLATION_LOADING_STATE_BYPASS)

    def test_synthetic_04_town_stage_clear(self) -> None:
        def mutate(root: Path) -> None:
            _write_file(
                root,
                "src/main/java/org/jfzr/handler/StageClearRewards.java",
                "package org.jfzr.handler;\nfinal class StageClearRewards {\n"
                "  static void handle(GameHandler g, Session clientSession, Packet p) {\n"
                "    if (!clientSession.villageEntry()) { settleDungeonClear(); }\n"
                "    g.ctx.sendPacket(clientSession, new Packet(F_STAGE_CLEAR, new byte[0]));\n"
                "  }\n}\n",
            )
        report, dot, mmd = self._run_synthetic(mutate)
        self._assert_detected(report, dot, mmd, audit.VIOLATION_TOWN_STAGE_CLEAR)

    def test_synthetic_05_in_stage_town_economy_p12_mail_shop(self) -> None:
        def mutate(root: Path) -> None:
            _write_file(
                root,
                "src/main/java/org/jfzr/feature/P12WaveRouter.java",
                "package org.jfzr.feature;\npublic final class P12WaveRouter {\n"
                "  private static final int[] REDLINE_LIST = { 0x0019 };\n"
                "  public static boolean tryHandle(GameContext ctx, Session s, Packet p) { return true; }\n}\n",
            )
            _write_file(
                root,
                "src/main/java/org/jfzr/economy/EconomyPacketRouter.java",
                "package org.jfzr.economy;\npublic final class EconomyPacketRouter {\n"
                "  private static final int CLAIM = 0x3096, DELETE = 0x28F6;\n"
                "  public static void register(RequestGroup.Registrar target) {\n"
                "    target.bind(\"character.mail\", Scope.ALL, EconomyPacketRouter::transaction, CLAIM, DELETE);\n  }\n"
                "  private static boolean transaction(GameContext ctx, Session s, Packet p) {\n"
                "    boolean mailOp = p.opcode() == CLAIM || p.opcode() == DELETE;\n"
                "    int owner = EconomySession.owner(ctx, s, !mailOp, !mailOp);\n    return true;\n  }\n}\n",
            )
            _write_file(
                root,
                "src/main/java/org/jfzr/feature/FeatureShopPurchases.java",
                "package org.jfzr.feature;\nfinal class FeatureShopPurchases { void onPurchase(Session s, Packet p) {} }\n",
            )
        report, dot, mmd = self._run_synthetic(mutate)
        self._assert_detected(report, dot, mmd, audit.VIOLATION_IN_STAGE_P12_ECONOMY)
        self._assert_detected(report, dot, mmd, audit.VIOLATION_IN_STAGE_MAIL_CLAIM)
        self._assert_detected(report, dot, mmd, audit.VIOLATION_IN_STAGE_PHASE8_9_SHOP)

    def test_synthetic_06_town_combat_bypass(self) -> None:
        def mutate(root: Path) -> None:
            _write_file(
                root,
                "src/main/java/org/jfzr/handler/CombatActionRouter.java",
                "package org.jfzr.handler;\npublic final class CombatActionRouter {\n"
                "  static final boolean ALLOW_IN_TOWN = true;\n"
                "  static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {\n"
                "    index.game(\"combat.cast\", CombatActionRouter::applySkillAndPublishMana, OP_USE_SKILL);\n  }\n"
                "  static void applySkillAndPublishMana(GameHandler g, Session s, Packet p) {\n"
                "    if (s.combatPlayerHp() <= 0) { return; }\n  }\n"
                "  static void onStageReward(GameHandler g, Session s, Packet p) {\n"
                "    if (s.combatPlayerHp() <= 0) { return; }\n  }\n}\n",
            )
        report, dot, mmd = self._run_synthetic(mutate)
        self._assert_detected(report, dot, mmd, audit.VIOLATION_TOWN_COMBAT_BYPASS)

    def test_synthetic_07_dead_state_combat_reward(self) -> None:
        def mutate(root: Path) -> None:
            _write_file(
                root,
                "src/main/java/org/jfzr/handler/CombatActionRouter.java",
                "package org.jfzr.handler;\npublic final class CombatActionRouter {\n"
                "  static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {\n"
                "    index.game(\"combat.cast\", CombatActionRouter::applySkillAndPublishMana, OP_USE_SKILL);\n  }\n"
                "  static void applySkillAndPublishMana(GameHandler g, Session s, Packet p) { if (s.villageEntry()) return; }\n"
                "  static void onStageReward(GameHandler g, Session s, Packet p) {}\n}\n",
            )
        report, dot, mmd = self._run_synthetic(mutate)
        self._assert_detected(report, dot, mmd, audit.VIOLATION_DEAD_STATE_COMBAT_REWARD)

    def test_synthetic_08_entry_in_progress_blackhole(self) -> None:
        def mutate(root: Path) -> None:
            _write_file(
                root,
                "src/main/java/org/jfzr/handler/SessionGatewayRouter.java",
                "package org.jfzr.handler;\nfinal class SessionGatewayRouter {\n"
                "  static void bindSessions(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {\n"
                "    index.game(\"gateway.enter\", SessionGatewayRouter::onSwitchChannel, OP_SWITCH_CHANNEL);\n  }\n"
                "  static void detachCharacterRuntime(GameHandler g, Session s, boolean p) {}\n"
                "  static void unbindActiveCharacter(GameHandler g, Session s) { detachCharacterRuntime(g, s, true); }\n}\n",
            )
        report, dot, mmd = self._run_synthetic(mutate)
        self._assert_detected(report, dot, mmd, audit.VIOLATION_ENTRY_IN_PROGRESS_BLACKHOLE)
        self.assertEqual(report["summary"]["blackholes_count"], 1)

    def test_real_repo_c76e293b7_gates_coverage_and_cli(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_dir = Path(tmp) / "l106_verify"
            proc = subprocess.run(
                [
                    sys.executable,
                    str(AUDITOR_DIR / "l106_fsm_graph_audit.py"),
                    "--repo",
                    str(REPO_ROOT),
                    "--out-dir",
                    str(out_dir),
                ],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, msg=f"CLI failed: {proc.stderr}")
            json_path = out_dir / "l106_fsm_audit_report.json"
            dot_path = out_dir / "l106_fsm_graph.dot"
            mmd_path = out_dir / "l106_fsm_graph.mmd"
            md_path = out_dir / "l106_high_risk_routes.md"
            for p in (json_path, dot_path, mmd_path, md_path):
                self.assertTrue(p.is_file(), f"Missing output file {p}")

            report = json.loads(json_path.read_text(encoding="utf-8"))
            s = report["summary"]
            g = report["global_gates"]

            self.assertGreaterEqual(s["index_coverage_pct"], 98.0)
            self.assertGreaterEqual(s["total_indexed_routes"], 730)

            self.assertTrue(g["game_has_owner_gate"])
            self.assertTrue(g["game_has_char_gate"])
            self.assertTrue(g["game_has_loading_gate"])
            self.assertTrue(g["game_has_second_pwd_gate"])
            self.assertTrue(g["game_has_scene_gate"])

            # Zero false positives for UNAUTH_STAGE_ENTER, PRE_CHAR_ECONOMY, and fixed V8 blackhole
            vcounts = s["violation_counts"]
            self.assertEqual(vcounts.get(audit.VIOLATION_UNAUTH_STAGE_ENTER, 0), 0)
            self.assertEqual(vcounts.get(audit.VIOLATION_PRE_CHAR_ECONOMY, 0), 0)
            self.assertEqual(vcounts.get(audit.VIOLATION_ENTRY_IN_PROGRESS_BLACKHOLE, 0), 0)
            self.assertEqual(s["blackholes_count"], 0)

            dot = dot_path.read_text(encoding="utf-8")
            mmd = mmd_path.read_text(encoding="utf-8")
            self.assertTrue(dot.lstrip().startswith("digraph "))
            self.assertEqual(dot.count("{"), dot.count("}"))
            self.assertTrue(mmd.lstrip().startswith("stateDiagram-v2"))


if __name__ == "__main__":
    unittest.main()
