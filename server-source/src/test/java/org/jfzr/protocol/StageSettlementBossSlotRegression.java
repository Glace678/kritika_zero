/* 【模块职责】验证单 Boss 槽位存活保护与分波新 Boss 注册时死亡态复位。
 * 【上游入口与下游输出】直接调用 StageSettlementState 与 StageCombatState/StageSectorProgress，输出校验计数。
 * 【线程模型与不变量】离线房间或 EmbeddedChannel 单线程顺序执行；不触碰数据库或网络。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持对 0 序号、重复注册、存活防覆盖与分波接力不提前结算的断言完整。
 */

package org.jfzr.protocol;

import io.netty.channel.embedded.EmbeddedChannel;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageSettlementBossSlotRegression {
  private static int checks;

  private StageSettlementBossSlotRegression() {}

  private static void need(boolean condition, String detail) {
    checks++;
    if (!condition) {
      throw new AssertionError("FAIL: " + detail);
    }
  }

  private static void verifyStateTransitions() {
    var state = new StageSettlementState(() -> {});

    state.boss(0);
    var s0 = state.read();
    need(s0.bossSerial() == 0 && !s0.bossDead() && s0.epoch() == 0,
        "boss(0) on empty state must be a no-op");

    state.boss(1001);
    var s1 = state.read();
    need(s1.bossSerial() == 1001 && !s1.bossDead() && s1.epoch() == 0,
        "first boss registration sets bossSerial=1001, bossDead=false");

    state.boss(0);
    need(state.read().bossSerial() == 1001 && !state.read().bossDead(),
        "boss(0) must not clear active bossSerial");

    state.boss(1001);
    need(state.read().bossSerial() == 1001 && !state.read().bossDead(),
        "duplicate registration of alive boss must be a no-op");

    state.boss(1002);
    var sBlocked = state.read();
    need(sBlocked.bossSerial() == 1001 && !sBlocked.bossDead() && sBlocked.epoch() == 0,
        "must reject overwriting currently alive boss 1001 with 1002");

    need(state.markDead(1001), "markDead(1001) must succeed for active boss");
    need(state.read().bossDead(), "bossDead must be true after markDead(1001)");

    state.boss(1001);
    need(state.read().bossSerial() == 1001 && state.read().bossDead(),
        "duplicate registration of already-dead boss 1001 must keep bossDead=true");

    state.boss(1002);
    var sWave2 = state.read();
    need(sWave2.bossSerial() == 1002, "new wave boss 1002 must replace dead boss 1001");
    need(!sWave2.bossDead(), "new wave boss 1002 must reset bossDead to false");
    need(!sWave2.done() && !sWave2.pending() && sWave2.epoch() == 0,
        "new wave boss must preserve done/pending/epoch");

    need(!state.markDead(1001), "stale boss 1001 markDead must be ignored after 1002 registered");
    need(!state.read().bossDead(), "bossDead must stay false after stale boss markDead");

    need(state.markDead(1002), "markDead(1002) must succeed for wave-2 boss");
    need(state.read().bossDead(), "bossDead must be true after wave-2 boss dies");
  }

  private static void verifyWaveBossDoesNotPrematurelySettle() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      var session = new Session("wave-boss-test", channel, Stage.GAME);
      session.combatSector("Sector03");
      session.combatBossSector(true);
      var combat = session.stageRoom().combat();

      combat.setBossSerial(2001);
      need(combat.bossSerial() == 2001 && !combat.settlementDone(),
          "wave-1 boss registered without settlement");

      // Simulate wave-1 boss dying before settlement is published (e.g. wave gate still active).
      need(combat.settlement.markDead(2001), "wave-1 boss marked dead");
      need(combat.settlement.read().bossDead() && !combat.settlementDone(),
          "wave-1 bossDead=true before wave-2 spawn");

      // Wave-2 boss spawns and registers: must reset bossDead to false.
      combat.setBossSerial(2002);
      need(combat.bossSerial() == 2002, "wave-2 boss 2002 registered");
      need(!combat.settlement.read().bossDead(),
          "wave-2 boss registration must reset bossDead to false");

      // Killing an unrelated mob must NOT trigger premature settlement while wave-2 boss is alive.
      boolean premature = combat.onMonsterDeath(session, 3001);
      need(!premature && !combat.settlementDone(),
          "killing non-boss mob must not settle while wave-2 boss is alive");

      // Killing wave-2 boss publishes settlement.
      boolean settled = combat.onMonsterDeath(session, 2002);
      need(settled && combat.settlementDone(),
          "killing wave-2 boss must publish settlement");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyAliveBossOverwriteGuardInCombat() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      var session = new Session("alive-boss-guard-test", channel, Stage.GAME);
      session.combatSector("Sector03");
      session.combatBossSector(true);
      var combat = session.stageRoom().combat();

      combat.setBossSerial(4001);
      combat.setBossSerial(4002);
      need(combat.bossSerial() == 4001, "alive boss 4001 must not be overwritten by 4002");

      need(!combat.onMonsterDeath(session, 4002) && !combat.settlementDone(),
          "killing rejected boss 4002 must not settle while 4001 is alive");
      need(combat.onMonsterDeath(session, 4001) && combat.settlementDone(),
          "killing active boss 4001 must settle");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  public static void main(String[] args) {
    verifyStateTransitions();
    verifyWaveBossDoesNotPrematurelySettle();
    verifyAliveBossOverwriteGuardInCombat();
    System.out.println("PASS StageSettlementBossSlotRegression checks=" + checks);
  }
}
