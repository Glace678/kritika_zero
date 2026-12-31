#!/usr/bin/env python3
"""Unit tests for L106 Static Session FSM Graph Auditor.

Covers:
  - 8 synthetic illegal state-jump & blackhole fixtures (100% red-flag detection + shortest_attack_path)
  - 1 zero-false-positive clean control fixture
  - Real repository read-only smoke test (coverage >= 98%, >= 630 routes, required routers/opcodes,
    DOT/Mermaid syntax validation, CLI exit code 0)
"""

from __future__ import annotations

import json
import pathlib
import subprocess
import sys
import tempfile
import unittest

THIS_DIR = pathlib.Path(__file__).resolve().parent
REPO_ROOT = THIS_DIR.parent.parent
if str(THIS_DIR) not in sys.path:
    sys.path.insert(0, str(THIS_DIR))

import l106_fsm_graph_audit_pr1454 as l106  # noqa: E402


def _write_file(root: pathlib.Path, rel: str, content: str) -> None:
    target = root / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(content, encoding="utf-8")


def _build_clean_synthetic_repo(root: pathlib.Path) -> None:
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
  void dispatchTarget(Session s, Packet p, Target t, boolean solo) {
    if (!isActiveAccountOwner(s)) { return; }
    if (t.requiresCharacter() && s.characterId() <= 0) { return; }
    if (s.gate() != null && s.gate().isOpen() && !t.allowDuringLoading()) { return; }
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
  static void detachCharacterRuntime(GameHandler g, Session s) {
    StageLifecycleRouter.clearEntryInProgress(s);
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
  static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.game("stage.enter", StageLifecycleRouter::onStageEnter, OP_STAGE_ENTER);
    index.game("stage.restart", StageLifecycleRouter::onStageEnterMid, OP_STAGE_ENTER_MID);
    index.game("stage.clear", StageClearRewards::handle, OP_STAGE_CLEAR);
    index.game("stage.reward", CombatActionRouter::onStageReward, OP_STAGE_REWARD);
  }
  static void onStageEnterMid(GameHandler g, Session s, Packet p) {
    if (!ENTRY_IN_PROGRESS.add(s)) { return; }
    try { } finally { ENTRY_IN_PROGRESS.remove(s); }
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
    if (s.combatPlayerHp() <= 0) { return; }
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
    if (s.combatPlayerHp() <= 0) { return; }
  }
}
""",
    )
    _write_file(
        root,
        "src/main/java/org/jfzr/protocol/Phase9Wire.java",
        """package org.jfzr.protocol;
public final class Phase9Wire {
  static {
    add(0x3356, "Market", "BuyProduct", "LH", 0x5380);
  }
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


def _assert_dot_and_mmd_valid(
    tc: unittest.TestCase, dot_text: str, mmd_text: str, expect_alerts: bool
) -> None:
    tc.assertTrue(dot_text.lstrip().startswith("digraph "), "DOT must start with digraph")
    tc.assertEqual(dot_text.count("{"), dot_text.count("}"), "DOT braces must be balanced")
    tc.assertIn('color="forestgreen"', dot_text)
    tc.assertIn('style="solid"', dot_text)

    tc.assertTrue(mmd_text.lstrip().startswith("stateDiagram-v2"), "Mermaid must start with stateDiagram-v2")
    for st in l106.STATES:
        tc.assertIn(st, dot_text, f"DOT missing state {st}")
        tc.assertIn(st, mmd_text, f"Mermaid missing state {st}")

    if expect_alerts:
        tc.assertIn('color="crimson"', dot_text)
        tc.assertIn('style="dashed"', dot_text)
        tc.assertIn("[ALERT/", mmd_text)
    else:
        tc.assertNotIn('color="crimson"', dot_text)
        tc.assertNotIn("[ALERT/", mmd_text)


class TestL106SyntheticJumpClasses(unittest.TestCase):
    """Verify 100% detection across all 8 synthetic privilege-escalation & blackhole classes."""

    def _run_synthetic(self, mutator) -> tuple[dict, str, str]:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp) / "server-source"
            out = pathlib.Path(tmp) / "out"
            _build_clean_synthetic_repo(root)
            mutator(root)
            report = l106.audit_repository(root, out)
            dot = (out / "l106_fsm_graph.dot").read_text(encoding="utf-8")
            mmd = (out / "l106_fsm_graph.mmd").read_text(encoding="utf-8")
            return report, dot, mmd

    def _assert_violation_detected(self, report: dict, dot: str, mmd: str, vtype: str) -> None:
        matched = [f for f in report["findings"] if f["violation_type"] == vtype]
        self.assertTrue(matched, f"Expected violation {vtype} to be detected")
        for f in matched:
            self.assertTrue(f["shortest_attack_path"], f"{vtype} must include non-empty shortest_attack_path")
            self.assertEqual(f["shortest_attack_path"][0], "CONNECTED")
        self.assertIn(vtype, dot)
        self.assertIn(vtype, mmd)
        _assert_dot_and_mmd_valid(self, dot, mmd, expect_alerts=True)

    def test_01_unauth_stage_enter(self) -> None:
        """Class 1: 未鉴权进图 (GameHandler drops auth gate)."""
        def mutate(root: pathlib.Path) -> None:
            _write_file(
                root,
                "src/main/java/org/jfzr/handler/GameHandler.java",
                """package org.jfzr.handler;
public final class GameHandler {
  public void onPacket(Session s, Packet p) {
    handlePacket(s, p);
  }
  void dispatchTarget(Session s, Packet p, Target t, boolean solo) {
    if (t.requiresCharacter() && s.characterId() <= 0) { return; }
    if (s.gate() != null && s.gate().isOpen() && !t.allowDuringLoading()) { return; }
  }
}
""",
            )
        report, dot, mmd = self._run_synthetic(mutate)
        self._assert_violation_detected(report, dot, mmd, l106.VIOLATION_UNAUTH_STAGE_ENTER)

    def test_02_pre_char_economy(self) -> None:
        """Class 2: 未选角拍卖/强化 (OpcodeCatalog whitelists enhance & auction pre-character)."""
        def mutate(root: pathlib.Path) -> None:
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
  static boolean isPreCharacterAllowed(int opcode) {
    return switch (opcode) {
      case OP_SWITCH_CHANNEL, OP_ECONOMY_ENHANCE, 0x3356 -> true;
      default -> false;
    };
  }
  static boolean isAllowedDuringLoading(int opcode) { return false; }
}
""",
            )
        report, dot, mmd = self._run_synthetic(mutate)
        self._assert_violation_detected(report, dot, mmd, l106.VIOLATION_PRE_CHAR_ECONOMY)

    def test_03_town_stage_clear(self) -> None:
        """Class 3: 城镇清图结算 (StageClearRewards sends F_STAGE_CLEAR ack even in villageEntry)."""
        def mutate(root: pathlib.Path) -> None:
            _write_file(
                root,
                "src/main/java/org/jfzr/handler/StageClearRewards.java",
                """package org.jfzr.handler;
final class StageClearRewards {
  static void handle(GameHandler g, Session clientSession, Packet p) {
    if (!clientSession.villageEntry()) { settleDungeonClear(); }
    g.ctx.sendPacket(clientSession, new Packet(F_STAGE_CLEAR, new byte[0]));
  }
}
""",
            )
        report, dot, mmd = self._run_synthetic(mutate)
        self._assert_violation_detected(report, dot, mmd, l106.VIOLATION_TOWN_STAGE_CLEAR)

    def test_04_in_stage_p12_economy(self) -> None:
        """Class 4: 副本态 P12 交易/商城/活动 (P12WaveRouter lacks villageEntry guard)."""
        def mutate(root: pathlib.Path) -> None:
            _write_file(
                root,
                "src/main/java/org/jfzr/feature/P12WaveRouter.java",
                """package org.jfzr.feature;
public final class P12WaveRouter {
  private static final int[] REDLINE_LIST = { 0x0019 };
  public static boolean tryHandle(GameContext ctx, Session s, Packet p) {
    return true;
  }
}
""",
            )
        report, dot, mmd = self._run_synthetic(mutate)
        self._assert_violation_detected(report, dot, mmd, l106.VIOLATION_IN_STAGE_P12_ECONOMY)

    def test_05_in_stage_mail_claim(self) -> None:
        """Class 5: 副本态邮件领取 (EconomyPacketRouter passes !mailOp to EconomySession.owner)."""
        def mutate(root: pathlib.Path) -> None:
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
    boolean mailOp = p.opcode() == CLAIM || p.opcode() == DELETE;
    int owner = EconomySession.owner(ctx, s, !mailOp, !mailOp);
    return true;
  }
}
""",
            )
        report, dot, mmd = self._run_synthetic(mutate)
        self._assert_violation_detected(report, dot, mmd, l106.VIOLATION_IN_STAGE_MAIL_CLAIM)

    def test_06_in_stage_phase8_9_shop(self) -> None:
        """Class 6: 副本态 Phase8/9/商店 (missing villageEntry guard)."""
        def mutate(root: pathlib.Path) -> None:
            _write_file(
                root,
                "src/main/java/org/jfzr/feature/Phase8GameplayRouter.java",
                """package org.jfzr.feature;
public final class Phase8GameplayRouter {
  private static final int OP_DEADLY_SKILL_MODE = 0x4DF6;
  private static final int OP_LV_REWARD_C2S = 0x31BA;
  static boolean handle(GameContext ctx, Session s, Packet p) { return true; }
  public static void handleDeadlySkillMode(GameContext ctx, Session s, Packet p, long nowMs) {
    if (s.combatPlayerHp() <= 0) { return; }
  }
}
""",
            )
            _write_file(
                root,
                "src/main/java/org/jfzr/feature/Phase9GameplayRouter.java",
                "package org.jfzr.feature;\npublic final class Phase9GameplayRouter { static boolean handle(GameContext c, Session s, Packet p) { return true; } }\n",
            )
            _write_file(
                root,
                "src/main/java/org/jfzr/feature/FeatureShopPurchases.java",
                "package org.jfzr.feature;\nfinal class FeatureShopPurchases { void onPurchase(Session s, Packet p) {} }\n",
            )
        report, dot, mmd = self._run_synthetic(mutate)
        self._assert_violation_detected(report, dot, mmd, l106.VIOLATION_IN_STAGE_PHASE8_9_SHOP)
        routers = {f["router"] for f in report["findings"] if f["violation_type"] == l106.VIOLATION_IN_STAGE_PHASE8_9_SHOP}
        self.assertEqual(routers, {"Phase8GameplayRouter", "Phase9GameplayRouter", "FeatureShopPurchases"})

    def test_07_dead_state_combat_reward(self) -> None:
        """Class 7: 死亡态致命技能与领奖 (missing alive HP check)."""
        def mutate(root: pathlib.Path) -> None:
            _write_file(
                root,
                "src/main/java/org/jfzr/handler/CombatActionRouter.java",
                """package org.jfzr.handler;
public final class CombatActionRouter {
  static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.game("combat.cast", CombatActionRouter::applySkillAndPublishMana, OP_USE_SKILL);
  }
  static void applySkillAndPublishMana(GameHandler g, Session s, Packet p) { }
  static void onStageReward(GameHandler g, Session s, Packet p) { }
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
  public static void handleDeadlySkillMode(GameContext ctx, Session s, Packet p, long nowMs) { }
}
""",
            )
        report, dot, mmd = self._run_synthetic(mutate)
        self._assert_violation_detected(report, dot, mmd, l106.VIOLATION_DEAD_STATE_COMBAT_REWARD)

    def test_08_entry_in_progress_blackhole(self) -> None:
        """Class 8: 进图锁死黑洞 (ENTRY_IN_PROGRESS leaks without disconnect cleanup)."""
        def mutate(root: pathlib.Path) -> None:
            _write_file(
                root,
                "src/main/java/org/jfzr/handler/StageLifecycleRouter.java",
                """package org.jfzr.handler;
final class StageLifecycleRouter {
  private static final java.util.Set<Session> ENTRY_IN_PROGRESS = java.util.Collections.emptySet();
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
                "src/main/java/org/jfzr/handler/SessionGatewayRouter.java",
                """package org.jfzr.handler;
final class SessionGatewayRouter {
  static void bindSessions(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.game("gateway.enter", SessionGatewayRouter::onSwitchChannel, OP_SWITCH_CHANNEL);
  }
  static void detachCharacterRuntime(GameHandler g, Session s) { }
}
""",
            )
        report, dot, mmd = self._run_synthetic(mutate)
        self._assert_violation_detected(report, dot, mmd, l106.VIOLATION_ENTRY_IN_PROGRESS_BLACKHOLE)
        self.assertEqual(report["summary"]["blackholes_count"], 1)

    def test_09_zero_false_positive_clean_fixture(self) -> None:
        """Control: fully guarded synthetic fixture must produce zero findings and zero blackholes."""
        report, dot, mmd = self._run_synthetic(lambda _root: None)
        self.assertEqual(report["summary"]["findings_count"], 0, f"Unexpected findings: {report['findings']}")
        self.assertEqual(report["summary"]["blackholes_count"], 0)
        self.assertEqual(report["illegal_shortcuts"], [])
        _assert_dot_and_mmd_valid(self, dot, mmd, expect_alerts=False)


class TestL106RealRepositorySmoke(unittest.TestCase):
    """Read-only smoke test against real server-source repository."""

    def test_10_real_repo_read_only_audit_and_exports(self) -> None:
        server_source = REPO_ROOT / "server-source"
        self.assertTrue(server_source.is_dir(), f"Missing server-source at {server_source}")
        with tempfile.TemporaryDirectory() as tmp:
            out_dir = pathlib.Path(tmp) / "l106_out"
            report = l106.audit_repository(server_source, out_dir)
            s = report["summary"]

            # Route coverage >= 98% and >= 630 indexed routes
            self.assertGreaterEqual(s["index_coverage_pct"], 98.0)
            self.assertGreaterEqual(s["total_indexed_routes"], 630)

            # Required real-world detections from acceptance criteria
            routers_flagged = set(s["router_finding_counts"].keys())
            for required_router in (
                "P12WaveRouter",
                "Phase8GameplayRouter",
                "FeatureShopPurchases",
                "EconomyPacketRouter",
                "StageClearRewards",
            ):
                self.assertIn(required_router, routers_flagged, f"Missing findings for {required_router}")

            flagged_opcodes = {f["opcode_hex"] for f in report["findings"]}
            for required_op in ("0x3096", "0x28F6", "0x3BBF"):
                self.assertIn(required_op, flagged_opcodes, f"Missing finding for opcode {required_op}")

            # Verify c76e293b7 dispatcher gates & zero false positives
            g = report["global_gates"]
            self.assertTrue(g["game_has_owner_gate"])
            self.assertTrue(g["game_has_char_gate"])
            self.assertTrue(g["game_has_loading_gate"])
            self.assertTrue(g["game_has_second_pwd_gate"])
            self.assertEqual(s["violation_counts"].get(l106.VIOLATION_UNAUTH_STAGE_ENTER, 0), 0)
            self.assertEqual(s["violation_counts"].get(l106.VIOLATION_PRE_CHAR_ECONOMY, 0), 0)
            self.assertEqual(s["blackholes_count"], 0)

            for f in report["findings"]:
                self.assertTrue(f["shortest_attack_path"], f"Empty shortest_attack_path on {f['finding_id']}")

            dot = (out_dir / "l106_fsm_graph.dot").read_text(encoding="utf-8")
            mmd = (out_dir / "l106_fsm_graph.mmd").read_text(encoding="utf-8")
            md = (out_dir / "l106_high_risk_routes.md").read_text(encoding="utf-8")
            _assert_dot_and_mmd_valid(self, dot, mmd, expect_alerts=True)
            self.assertIn("IN_STAGE_P12_ECONOMY", md)

    def test_11_cli_entrypoint_exit_zero(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_dir = pathlib.Path(tmp) / "cli_out"
            proc = subprocess.run(
                [
                    sys.executable,
                    str(THIS_DIR / "l106_fsm_graph_audit_pr1454.py"),
                    "--repo",
                    str(REPO_ROOT / "server-source"),
                    "--out-dir",
                    str(out_dir),
                ],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, msg=f"CLI failed: {proc.stderr}")
            report_path = out_dir / "l106_fsm_audit_report.json"
            self.assertTrue(report_path.is_file())
            data = json.loads(report_path.read_text(encoding="utf-8"))
            self.assertGreaterEqual(data["summary"]["total_indexed_routes"], 630)
            self.assertGreaterEqual(data["summary"]["index_coverage_pct"], 98.0)


if __name__ == "__main__":
    unittest.main()
