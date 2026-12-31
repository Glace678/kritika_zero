/* 【模块职责】验证 L073 自动对战房状态机守卫胶囊的全状态枚举迁移矩阵与待领回执拦截规则。
 * 【上游入口与下游输出】独立 main 入口直接调用 L073_AutoBattleStateGuard，断言所有放行与拒绝边界。
 * 【线程模型与不变量】单 JVM 串行无状态执行，不依赖数据库或外部资源目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 L073_AutoBattleStateGuard 规则后运行本类 main 校验全矩阵。
 */

package org.jfzr.redteam.guards;

import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

public final class L073_AutoBattleStateGuardTest {
  private static final List<String> TERMINAL_PHASES = List.of(
      L073_AutoBattleStateGuard.PHASE_SETTLED,
      L073_AutoBattleStateGuard.PHASE_ROUND_ENDED,
      L073_AutoBattleStateGuard.PHASE_ROUND_FINISHED,
      "settled",
      " round_ended ",
      "Round_Finished");

  private static final List<String> NON_TERMINAL_PHASES = List.of(
      L073_AutoBattleStateGuard.PHASE_LOBBY,
      L073_AutoBattleStateGuard.PHASE_CARD_SELECT,
      L073_AutoBattleStateGuard.PHASE_POSITIONED,
      L073_AutoBattleStateGuard.PHASE_BATTLE_ACTIVE,
      "LOCKED",
      "WAITING",
      "READY",
      "SETTLED_PENDING:1",
      "SETTLED_PENDING:999",
      "ROOM_OPEN",
      "JOINED",
      "LEFT",
      "",
      "   ",
      "UNKNOWN_PHASE",
      "battle_active",
      "positioned");

  private L073_AutoBattleStateGuardTest() {}

  public static void main(String[] args) {
    int matrixChecks = verifyStartNextRoundPhaseMatrix();
    verifyNullPhaseRejected();
    verifyPendingReceiptEnterOrCreateGuard();
    verifyCombatLockHelper();
    System.out.println(
        "PASS: L073_AutoBattleStateGuardTest (matrixChecks=" + matrixChecks + ", all assertions passed)");
  }

  private static int verifyStartNextRoundPhaseMatrix() {
    int checks = 0;
    boolean[][] readyPairs = {
        {true, true},
        {true, false},
        {false, true},
        {false, false}
    };
    for (String phase : TERMINAL_PHASES) {
      check(L073_AutoBattleStateGuard.isTerminalPhase(phase),
          "terminal phase must be recognized: " + phase);
      for (boolean[] pair : readyPairs) {
        boolean expected = pair[0] && pair[1];
        assertNextRoundDecision(phase, pair[0], pair[1], expected);
        checks++;
      }
    }
    for (String phase : NON_TERMINAL_PHASES) {
      check(!L073_AutoBattleStateGuard.isTerminalPhase(phase),
          "non-terminal phase must not be terminal: " + phase);
      for (boolean[] pair : readyPairs) {
        assertNextRoundDecision(phase, pair[0], pair[1], false);
        checks++;
      }
    }
    return checks;
  }

  private static void verifyNullPhaseRejected() {
    check(!L073_AutoBattleStateGuard.isTerminalPhase(null), "null phase must not be terminal");
    assertNextRoundDecision(null, true, true, false);
    assertNextRoundDecision(null, true, false, false);
    assertNextRoundDecision(null, false, true, false);
    assertNextRoundDecision(null, false, false, false);
  }

  private static void assertNextRoundDecision(
      String phase, boolean actorReady, boolean opponentReady, boolean expected) {
    boolean actual = L073_AutoBattleStateGuard.canStartNextRound(phase, actorReady, opponentReady);
    check(actual == expected,
        "canStartNextRound mismatch for phase=" + phase
            + ", actorReady=" + actorReady + ", opponentReady=" + opponentReady
            + ", expected=" + expected + ", actual=" + actual);
    if (expected) {
      L073_AutoBattleStateGuard.requireCanStartNextRound(phase, actorReady, opponentReady);
      return;
    }
    boolean rejected = false;
    try {
      L073_AutoBattleStateGuard.requireCanStartNextRound(phase, actorReady, opponentReady);
    } catch (BusinessRejectionException ex) {
      rejected = true;
    }
    check(rejected,
        "requireCanStartNextRound must throw BusinessRejectionException for phase=" + phase
            + ", actorReady=" + actorReady + ", opponentReady=" + opponentReady);
  }

  private static void verifyPendingReceiptEnterOrCreateGuard() {
    check(!L073_AutoBattleStateGuard.canEnterOrCreateRoom(true),
        "hasPendingReceipt=true must reject create/join");
    check(L073_AutoBattleStateGuard.canEnterOrCreateRoom(false),
        "hasPendingReceipt=false must allow create/join");

    boolean rejected = false;
    try {
      L073_AutoBattleStateGuard.requireCanEnterOrCreateRoom(true);
    } catch (BusinessRejectionException ex) {
      rejected = true;
    }
    check(rejected, "requireCanEnterOrCreateRoom(true) must throw BusinessRejectionException");
    L073_AutoBattleStateGuard.requireCanEnterOrCreateRoom(false);
  }

  private static void verifyCombatLockHelper() {
    check(L073_AutoBattleStateGuard.isCombatLocked("LOCKED", "CARD_SELECT"),
        "LOCKED seat must be combat-locked");
    check(L073_AutoBattleStateGuard.isCombatLocked("POSITIONED", "CARD_SELECT"),
        "POSITIONED seat must be combat-locked");
    check(L073_AutoBattleStateGuard.isCombatLocked("READY", "BATTLE_ACTIVE"),
        "BATTLE_ACTIVE room phase must stay combat-locked even if seat is READY");
    check(L073_AutoBattleStateGuard.isCombatLocked("WAITING", "battle_active"),
        "case-insensitive battle_active room phase must stay combat-locked");
    check(!L073_AutoBattleStateGuard.isCombatLocked("READY", "LOBBY"),
        "READY seat in LOBBY must not be combat-locked");
    check(!L073_AutoBattleStateGuard.isCombatLocked("WAITING", "SETTLED"),
        "WAITING seat in SETTLED must not be combat-locked");
    check(!L073_AutoBattleStateGuard.isCombatLocked("SETTLED_PENDING:12", "LOBBY"),
        "SETTLED_PENDING seat in LOBBY must not be combat-locked");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
