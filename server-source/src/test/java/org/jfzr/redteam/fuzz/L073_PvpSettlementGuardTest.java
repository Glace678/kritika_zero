// 【模块职责】对 L073_PvpSettlementGuard 全部守卫接口执行边界、正反例与多线程并发幂等单测。
// 【上游入口与下游输出】直接调用 org.jfzr.redteam.guards.L073_PvpSettlementGuard，零外部依赖与零数据库副作用。
// 【线程模型与不变量】并发竞态测试使用 16 线程 CountDownLatch 齐射，确保同一 roomSerial 恰好仅 1 路成功。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L073_PvpSettlementGuard 任一判定规则后必须同步运行本单测。
package org.jfzr.redteam.fuzz;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.redteam.guards.L073_PvpSettlementGuard;
import org.jfzr.redteam.guards.L073_PvpSettlementGuard.GuardDecision;

public final class L073_PvpSettlementGuardTest {
  private L073_PvpSettlementGuardTest() {}

  public static void main(String[] args) throws Exception {
    testReturnToRoomGuards();
    testTournamentModeDetection();
    testValidateGiveUpMatrix();
    testSettlementIdempotencyAndConcurrency();
    testSqlTemplates();
    System.out.println("PASS: L073_PvpSettlementGuardTest (returnRoom, giveUp, concurrency, SQL)");
  }

  private static void testReturnToRoomGuards() {
    // 排位/锦标赛终态房间严禁复活
    check(!L073_PvpSettlementGuard.canReturnToRoom(true, false, "SETTLED"),
        "ranked SETTLED must be rejected");
    check(!L073_PvpSettlementGuard.canReturnToRoom(false, true, "SETTLED"),
        "tournament SETTLED must be rejected");
    check(!L073_PvpSettlementGuard.canReturnToRoom(true, true, "settled"),
        "ranked+tournament lowercase settled must be rejected");
    GuardDecision rankedDec = L073_PvpSettlementGuard.evaluateReturnToRoom(true, false, "SETTLED");
    check(!rankedDec.allowed()
            && rankedDec.errorCode() == L073_PvpSettlementGuard.ERR_RANKED_OR_TOURNAMENT_SETTLED,
        "ranked SETTLED returns non-zero errorCode: " + rankedDec);

    // 普通自由练习房赛后回房 100% 放行
    check(L073_PvpSettlementGuard.canReturnToRoom(false, false, "SETTLED"),
        "free room SETTLED must be allowed");
    check(L073_PvpSettlementGuard.canReturnToRoom(false, "1V1", "SETTLED"),
        "free 1V1 room SETTLED must be allowed");

    // 处于 WAITING 的房间允许幂等返回；PLAYING/DISBANDED/空态一律拒绝
    check(L073_PvpSettlementGuard.canReturnToRoom(true, false, "WAITING"),
        "WAITING state allowed");
    check(!L073_PvpSettlementGuard.canReturnToRoom(false, false, "PLAYING"),
        "PLAYING state rejected");
    check(!L073_PvpSettlementGuard.canReturnToRoom(false, false, "DISBANDED"),
        "DISBANDED state rejected");
    check(!L073_PvpSettlementGuard.canReturnToRoom(false, false, null),
        "null state rejected");
    check(!L073_PvpSettlementGuard.canReturnToRoom(false, false, "  "),
        "blank state rejected");
  }

  private static void testTournamentModeDetection() {
    check(L073_PvpSettlementGuard.isTournamentMode("TOURNAMENT_PRELIM"), "prelim detected");
    check(L073_PvpSettlementGuard.isTournamentMode("tournament_finals"), "finals detected");
    check(!L073_PvpSettlementGuard.isTournamentMode("RANKED_1V1"), "ranked is not tournament");
    check(!L073_PvpSettlementGuard.isTournamentMode(null), "null mode is not tournament");
    check(!L073_PvpSettlementGuard.canReturnToRoom(false, "TOURNAMENT_PRELIM", "SETTLED"),
        "prelim SETTLED rejected by mode overload");
    check(!L073_PvpSettlementGuard.canReturnToRoom(false, "TOURNAMENT_FINALS", "SETTLED"),
        "finals SETTLED rejected by mode overload");
  }

  private static void testValidateGiveUpMatrix() {
    long minMs = L073_PvpSettlementGuard.DEFAULT_MIN_FORFEIT_MS;

    // 合法投降：PLAYING + 倒计时完成 + 达标时长 + 2 阵营
    GuardDecision okExact = L073_PvpSettlementGuard.validateGiveUp("PLAYING", minMs, minMs, 2);
    check(okExact.allowed() && okExact.errorCode() == 0, "exact minForfeitMs allowed: " + okExact);
    GuardDecision okLater = L073_PvpSettlementGuard.validateGiveUp("playing", true, 30_000L, minMs, 2);
    check(okLater.allowed() && okLater.errorCode() == 0, "30s two-team forfeit allowed: " + okLater);

    // 0 秒秒退与差 1ms 均拒绝
    GuardDecision zeroSec = L073_PvpSettlementGuard.validateGiveUp("PLAYING", 0L, minMs, 2);
    check(!zeroSec.allowed()
            && zeroSec.errorCode() == L073_PvpSettlementGuard.ERR_MIN_FORFEIT_DURATION_NOT_MET,
        "0s give-up rejected: " + zeroSec);
    GuardDecision almost = L073_PvpSettlementGuard.validateGiveUp("PLAYING", minMs - 1L, minMs, 2);
    check(!almost.allowed(), "minForfeitMs - 1ms rejected: " + almost);

    // 倒计时未完成拒绝
    GuardDecision noCountdown = L073_PvpSettlementGuard.validateGiveUp("PLAYING", false, 60_000L, minMs, 2);
    check(!noCountdown.allowed()
            && noCountdown.errorCode() == L073_PvpSettlementGuard.ERR_COUNTDOWN_INCOMPLETE,
        "incomplete countdown rejected: " + noCountdown);

    // 非 PLAYING 状态拒绝
    GuardDecision settled = L073_PvpSettlementGuard.validateGiveUp("SETTLED", 60_000L, minMs, 2);
    check(!settled.allowed()
            && settled.errorCode() == L073_PvpSettlementGuard.ERR_ROOM_NOT_PLAYING,
        "SETTLED give-up rejected: " + settled);

    // 单阵营或空房拒绝
    GuardDecision oneTeam = L073_PvpSettlementGuard.validateGiveUp("PLAYING", 60_000L, minMs, 1);
    check(!oneTeam.allowed()
            && oneTeam.errorCode() == L073_PvpSettlementGuard.ERR_INSUFFICIENT_TEAMS,
        "single-team give-up rejected: " + oneTeam);

    // 非法耗时/阈值参数拒绝
    GuardDecision negElapsed = L073_PvpSettlementGuard.validateGiveUp("PLAYING", -1L, minMs, 2);
    check(!negElapsed.allowed()
            && negElapsed.errorCode() == L073_PvpSettlementGuard.ERR_INVALID_DURATION_CONFIG,
        "negative elapsed rejected: " + negElapsed);
    GuardDecision zeroThreshold = L073_PvpSettlementGuard.validateGiveUp("PLAYING", 100L, 0L, 2);
    check(!zeroThreshold.allowed()
            && zeroThreshold.errorCode() == L073_PvpSettlementGuard.ERR_INVALID_DURATION_CONFIG,
        "zero threshold rejected: " + zeroThreshold);
  }

  private static void testSettlementIdempotencyAndConcurrency() throws Exception {
    Set<Long> settled = new HashSet<>();
    check(!L073_PvpSettlementGuard.tryAcquireSettlementOnce(0L, settled), "roomSerial=0 rejected");
    check(!L073_PvpSettlementGuard.tryAcquireSettlementOnce(-5L, settled), "negative serial rejected");
    check(!L073_PvpSettlementGuard.tryAcquireSettlementOnce(1L, null), "null set rejected");

    check(L073_PvpSettlementGuard.tryAcquireSettlementOnce(1L, settled), "first acquire succeeds");
    check(!L073_PvpSettlementGuard.tryAcquireSettlementOnce(1L, settled), "second replay blocked");
    GuardDecision dup = L073_PvpSettlementGuard.evaluateSettlementOnce(1L, settled);
    check(!dup.allowed() && dup.errorCode() == L073_PvpSettlementGuard.ERR_DUPLICATE_SETTLEMENT,
        "duplicate returns ERR_DUPLICATE_SETTLEMENT");

    int threads = 16;
    Set<Long> raceSet = new HashSet<>();
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch go = new CountDownLatch(1);
    AtomicInteger winners = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(pool.submit(() -> {
          ready.countDown();
          try {
            go.await();
          } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return;
          }
          if (L073_PvpSettlementGuard.tryAcquireSettlementOnce(999L, raceSet)) {
            winners.incrementAndGet();
          }
        }));
      }
      ready.await();
      go.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    check(winners.get() == 1, "exactly 1 winner under 16-thread race, got: " + winners.get());
  }

  private static void testSqlTemplates() {
    check(L073_PvpSettlementGuard.SQL_MARK_ROOM_SETTLED_ATOMIC.contains("AND state='PLAYING'"),
        "atomic markRoomSettled SQL must guard state='PLAYING'");
    check(L073_PvpSettlementGuard.SQL_UNIQUE_HISTORY_INDEX.contains("UNIQUE INDEX"),
        "history unique index SQL must enforce uniqueness");
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAIL: " + label);
    }
  }
}
