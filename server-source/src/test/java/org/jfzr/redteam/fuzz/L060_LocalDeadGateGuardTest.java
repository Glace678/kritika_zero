// 【模块职责】验证 L060_LocalDeadGateGuard 对 OP_LOCAL_DEAD 六类边界判定，并复现接线前基线 [B1] 绕过对照。
// 【上游入口与下游输出】独立 Java 21 main 测试入口，覆盖 L060_LocalDeadGateGuard 与隔离 P12CombatReports/BuffTickScheduler。
// 【线程模型与不变量】单线程隔离会话与调度器，不触碰数据库或全局端口，执行后显式清理 P12CombatReports 状态表。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 python3 server-source/build.py，用 javac --release 21 编译后运行 main。
package org.jfzr.redteam.fuzz;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.BuffTickScheduler.BuffSpec;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.P12CombatReports.ActorReportState;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L060_LocalDeadGateGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * L060_LocalDeadGateGuard 独立实弹单测与基线对照套件（无 JUnit 依赖）。
 */
public final class L060_LocalDeadGateGuardTest {
  private static final int PLAYER_SERIAL = 10_001;
  private static final int BOSS_SERIAL = 90_001;
  private static final long TEST_NOW_MS = 1_700_000_000_000L;

  private L060_LocalDeadGateGuardTest() {}

  public static void main(String[] args) {
    runCase1_AliveSentinelMinusOneRejected();
    runCase2_NanAndNonZeroNegativeRejected();
    runCase3_AlivePositiveHpRejected();
    runCase4_VillageEntryRejected();
    runCase5_AuthoritativeZeroFirstDeathAllowed();
    runCase6_DuplicateDeadReplayAndNullsRejected();
    runCase7_BaselineControlBypassAndSimulatedWiredFlow();
    System.out.println("ALL L060_LocalDeadGateGuardTest CASES PASS");
  }

  /** 用例 1：入本存活哨兵 -1.0 必须拒绝。 */
  private static void runCase1_AliveSentinelMinusOneRejected() {
    Session session = newDungeonSession("l060-sentinel", -1.0);
    ActorReportState state = new ActorReportState();
    require(
        !L060_LocalDeadGateGuard.allowLocalDead(session, state),
        "combatPlayerHp=-1.0 alive sentinel must be rejected");
    System.out.println("Case 1 (-1.0 alive sentinel rejected) PASS");
  }

  /** 用例 2：NaN、无穷大及非零负数必须 fail-closed 拒绝。 */
  private static void runCase2_NanAndNonZeroNegativeRejected() {
    ActorReportState state = new ActorReportState();
    double[] invalidHps = {
        Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.5
    };
    for (double hp : invalidHps) {
      Session session = newDungeonSession("l060-invalid-" + hp, hp);
      require(
          !L060_LocalDeadGateGuard.allowLocalDead(session, state),
          "non-zero/non-finite combatPlayerHp=" + hp + " must be rejected");
    }
    System.out.println("Case 2 (NaN / Inf / negative rejected) PASS");
  }

  /** 用例 3：正血量存活态（+100.0）必须拒绝。 */
  private static void runCase3_AlivePositiveHpRejected() {
    Session session = newDungeonSession("l060-alive-pos", 100.0);
    ActorReportState state = new ActorReportState();
    require(
        !L060_LocalDeadGateGuard.allowLocalDead(session, state),
        "combatPlayerHp=+100.0 alive player must be rejected");
    System.out.println("Case 3 (+100.0 alive hp rejected) PASS");
  }

  /** 用例 4：城镇态（villageEntry=true）即使 hp=0.0 也必须拒绝。 */
  private static void runCase4_VillageEntryRejected() {
    Session session = newDungeonSession("l060-village", 0.0);
    session.villageEntry(true);
    ActorReportState state = new ActorReportState();
    require(
        !L060_LocalDeadGateGuard.allowLocalDead(session, state),
        "villageEntry=true must be rejected even when combatPlayerHp=0.0");
    System.out.println("Case 4 (villageEntry=true rejected) PASS");
  }

  /** 用例 5：副本中血量权威归零（0.0）且未死亡，首次 OP_LOCAL_DEAD 放行。 */
  private static void runCase5_AuthoritativeZeroFirstDeathAllowed() {
    Session session = newDungeonSession("l060-true-dead", 0.0);
    ActorReportState state = new ActorReportState();
    require(
        L060_LocalDeadGateGuard.allowLocalDead(session, state),
        "combatPlayerHp=0.0 with !villageEntry && !state.dead must be allowed");
    System.out.println("Case 5 (0.0 first authoritative death allowed) PASS");
  }

  /** 用例 6：已死亡重复重放（state.dead=true）及 null 入参必须幂等拒绝。 */
  private static void runCase6_DuplicateDeadReplayAndNullsRejected() {
    Session session = newDungeonSession("l060-replay", 0.0);
    ActorReportState state = new ActorReportState();
    state.dead = true;
    require(
        !L060_LocalDeadGateGuard.allowLocalDead(session, state),
        "replay with state.dead=true must be idempotently rejected");
    require(
        !L060_LocalDeadGateGuard.allowLocalDead(null, new ActorReportState()),
        "null session must be rejected");
    require(
        !L060_LocalDeadGateGuard.allowLocalDead(session, null),
        "null state must be rejected");
    System.out.println("Case 6 (state.dead=true replay & nulls rejected) PASS");
  }

  /** 用例 7：基线对照复现接入前 [B1] 绕过，并验证接入胶囊后的预期阻断与单次结算语义。 */
  private static void runCase7_BaselineControlBypassAndSimulatedWiredFlow() {
    Session baselineSession = newDungeonSession("l060-baseline-b1", -1.0);
    AtomicInteger baselineBroadcasts = new AtomicInteger();
    BuffTickScheduler baselineBuffs =
        new BuffTickScheduler(pkt -> baselineBroadcasts.incrementAndGet(), null);
    try {
      applyPoisonDebuff(baselineBuffs);
      baselineBroadcasts.set(0);
      Packet zeroByteDead = new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]);
      boolean handled = P12CombatReports.handle(null, baselineSession, zeroByteDead, baselineBuffs, null);
      ActorReportState baselineState = P12CombatReports.stateOf(baselineSession);
      int remaining = baselineBuffs.activeBuffs(PLAYER_SERIAL, TEST_NOW_MS).size();
      require(handled, "baseline handle must accept OP_LOCAL_DEAD");
      require(
          remaining == 0 && baselineBroadcasts.get() == 1 && baselineState.dead,
          "unpatched baseline must reproduce [B1] bypass: remaining_debuffs=0 broadcasts=1 state_dead=true");
      System.out.println(
          "Case 7a [baseline B1] OP_LOCAL_DEAD(hp=-1.0 alive) remaining_debuffs="
              + remaining + " broadcasts=" + baselineBroadcasts.get()
              + " state_dead=" + baselineState.dead + " PASS");
    } finally {
      P12CombatReports.clearState(baselineSession);
    }

    verifySimulatedWiredBehavior();
  }

  private static void verifySimulatedWiredBehavior() {
    Session session = newDungeonSession("l060-wired-sim", -1.0);
    AtomicInteger broadcasts = new AtomicInteger();
    BuffTickScheduler buffs = new BuffTickScheduler(pkt -> broadcasts.incrementAndGet(), null);
    try {
      applyPoisonDebuff(buffs);
      broadcasts.set(0);
      ActorReportState state = P12CombatReports.stateOf(session);
      Packet zeroByteDead = new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]);

      if (L060_LocalDeadGateGuard.allowLocalDead(session, state)) {
        P12CombatReports.handle(null, session, zeroByteDead, buffs, null);
      }
      require(
          buffs.activeBuffs(PLAYER_SERIAL, TEST_NOW_MS).size() == 1
              && broadcasts.get() == 0
              && !state.dead,
          "wired guard must block hp=-1.0: remaining_debuffs=1 broadcasts=0 state_dead=false");

      session.combatPlayerHp(0.0);
      int executedCount = 0;
      for (int i = 0; i < 2; i++) {
        if (L060_LocalDeadGateGuard.allowLocalDead(session, state)) {
          executedCount++;
          P12CombatReports.handle(null, session, zeroByteDead, buffs, null);
        }
      }
      require(
          executedCount == 1
              && buffs.activeBuffs(PLAYER_SERIAL, TEST_NOW_MS).isEmpty()
              && broadcasts.get() == 1
              && state.dead,
          "two consecutive hp=0.0 packets must trigger cleanup and broadcast exactly once");
      System.out.println("Case 7b [wired simulation] hp=-1.0 blocked & hp=0.0 idempotent PASS");
    } finally {
      P12CombatReports.clearState(session);
    }
  }

  private static Session newDungeonSession(String id, double combatHp) {
    Session session = new Session(id, null, Stage.GAME);
    session.villageEntry(false);
    session.playerSerial(PLAYER_SERIAL);
    session.combatPlayerHp(combatHp);
    return session;
  }

  private static void applyPoisonDebuff(BuffTickScheduler buffs) {
    BuffSpec poison =
        new BuffSpec(
            "DEBUFF_BOSS_POISON",
            "DEBUFF",
            1,
            3,
            30_000L,
            1_000L,
            50.0,
            0.0,
            Map.of(),
            true,
            false);
    buffs.applyBuff(PLAYER_SERIAL, BOSS_SERIAL, poison, TEST_NOW_MS);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("ASSERTION FAILED: " + message);
    }
  }
}
