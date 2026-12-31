// 【模块职责】验证 L094 断线清理按步异常隔离、幂等防重入、并发双触发竞态与 Error 透传不变量。
// 【上游入口与下游输出】独立运行于 JDK 21 进程，调用 L094_DisconnectDetachIsolationGuard 并输出断言检查计数。
// 【线程模型与不变量】通过 CyclicBarrier 复现双线程及多线程并发断线/顶号竞态，确保同代际精确执行 1 轮。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅做纯内存隔离测试，不触碰生产库或存量源码；修改 L094 守卫后须全量复跑。
package org.jfzr.loadlab;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.redteam.guards.L094_DisconnectDetachIsolationGuard;
import org.jfzr.redteam.guards.L094_DisconnectDetachIsolationGuard.ExecutionReport;
import org.jfzr.redteam.guards.L094_DisconnectDetachIsolationGuard.NamedStep;

public final class L094_DisconnectDetachIsolationTest {
  private static int checks;

  private L094_DisconnectDetachIsolationTest() {}

  public static void main(String[] args) throws Exception {
    testFirstStepFriendIoFaultDoesNotBlockDownstreamFiveSteps();
    testMultipleStepFailuresStillCompleteRemainingSteps();
    testSequentialDoubleTriggerIsStrictlyIdempotent();
    testConcurrentDualTriggerChannelInactiveVsTakeover();
    testHighConcurrencyRaceOnlyExecutesOnce();
    testDistinctGenerationsExecuteIndependentlyAndForgetCleansRegistry();
    testFatalErrorIsNeverSwallowed();
    testInvalidInputsRejectedBeforeClaimingLatch();
    System.out.println("PASS L094_DisconnectDetachIsolationTest checks=" + checks);
  }

  private static void testFirstStepFriendIoFaultDoesNotBlockDownstreamFiveSteps() {
    var guard = new L094_DisconnectDetachIsolationGuard();
    List<String> executedOrder = new ArrayList<>();
    var tradeReleased = new AtomicInteger();
    var pvpForfeited = new AtomicInteger();
    var partyLeft = new AtomicInteger();
    var dungeonCleaned = new AtomicInteger();
    var villagePersisted = new AtomicInteger();

    List<NamedStep> steps =
        List.of(
            L094_DisconnectDetachIsolationGuard.step(
                "friend_push_disconnect",
                () -> {
                  executedOrder.add("friend_push_disconnect");
                  throw new UncheckedIOException(
                      "FriendPushBridge write channel broken", new IOException("EPIPE"));
                }),
            L094_DisconnectDetachIsolationGuard.step(
                "trade_escrow_release",
                () -> {
                  executedOrder.add("trade_escrow_release");
                  tradeReleased.incrementAndGet();
                }),
            L094_DisconnectDetachIsolationGuard.step(
                "pvp_match_forfeit",
                () -> {
                  executedOrder.add("pvp_match_forfeit");
                  pvpForfeited.incrementAndGet();
                }),
            L094_DisconnectDetachIsolationGuard.step(
                "party_leave",
                () -> {
                  executedOrder.add("party_leave");
                  partyLeft.incrementAndGet();
                }),
            L094_DisconnectDetachIsolationGuard.step(
                "dungeon_stage_cleanup",
                () -> {
                  executedOrder.add("dungeon_stage_cleanup");
                  dungeonCleaned.incrementAndGet();
                }),
            L094_DisconnectDetachIsolationGuard.step(
                "village_state_persist",
                () -> {
                  executedOrder.add("village_state_persist");
                  villagePersisted.incrementAndGet();
                }));

    ExecutionReport report = guard.executeOnceForGeneration("sess-io-1", 10001, 1L, steps);

    assertTrue(report.executed(), "首轮断线清理应当实际执行");
    assertEquals(6, report.totalSteps(), "总步骤数应为 6");
    assertEquals(5, report.succeededSteps(), "第 1 步抛异常后其余 5 步必须全部成功");
    assertEquals(1, report.failedSteps(), "失败步数应为 1");
    assertEquals(List.of("friend_push_disconnect"), report.failedStepNames(), "失败步名应精确匹配");
    assertTrue(
        report.failures().get(0).cause() instanceof UncheckedIOException,
        "失败摘要必须保留原始异常类型与堆栈");
    assertEquals(1, tradeReleased.get(), "交易托管退还必须执行");
    assertEquals(1, pvpForfeited.get(), "PVP 判负必须执行");
    assertEquals(1, partyLeft.get(), "组队退房必须执行");
    assertEquals(1, dungeonCleaned.get(), "副本/场景回收必须执行");
    assertEquals(1, villagePersisted.get(), "城镇状态落盘必须执行");
    assertEquals(
        List.of(
            "friend_push_disconnect",
            "trade_escrow_release",
            "pvp_match_forfeit",
            "party_leave",
            "dungeon_stage_cleanup",
            "village_state_persist"),
        executedOrder,
        "6 步必须严格按编排顺序全部触达");
  }

  private static void testMultipleStepFailuresStillCompleteRemainingSteps() {
    var guard = new L094_DisconnectDetachIsolationGuard();
    var completed = new ArrayList<String>();
    List<NamedStep> steps =
        List.of(
            L094_DisconnectDetachIsolationGuard.step(
                "friend_push_disconnect",
                () -> {
                  throw new IllegalStateException("friend channel closed");
                }),
            L094_DisconnectDetachIsolationGuard.step(
                "trade_escrow_release", () -> completed.add("trade")),
            L094_DisconnectDetachIsolationGuard.step(
                "sqlite_village_persist",
                () -> {
                  throw new RuntimeException("SQLITE_BUSY transient lock");
                }),
            L094_DisconnectDetachIsolationGuard.step("pvp_forfeit", () -> completed.add("pvp")),
            L094_DisconnectDetachIsolationGuard.step("party_leave", () -> completed.add("party")),
            L094_DisconnectDetachIsolationGuard.step(
                "aoi_stage_room_release", () -> completed.add("aoi")));

    ExecutionReport report = guard.executeOnceForGeneration("sess-multi-2", 10002, 2L, steps);

    assertEquals(4, report.succeededSteps(), "双故障下其余 4 步必须全部完成");
    assertEquals(2, report.failedSteps(), "失败步数应为 2");
    assertEquals(
        List.of("friend_push_disconnect", "sqlite_village_persist"),
        report.failedStepNames(),
        "双失败步名必须按发生顺序记录");
    assertEquals(List.of("trade", "pvp", "party", "aoi"), completed, "下游未故障步骤必须完整执行");
  }

  private static void testSequentialDoubleTriggerIsStrictlyIdempotent() {
    var guard = new L094_DisconnectDetachIsolationGuard();
    var tradeCount = new AtomicInteger();
    var pvpCount = new AtomicInteger();
    var partyCount = new AtomicInteger();
    List<NamedStep> steps =
        List.of(
            L094_DisconnectDetachIsolationGuard.step("trade", tradeCount::incrementAndGet),
            L094_DisconnectDetachIsolationGuard.step("pvp", pvpCount::incrementAndGet),
            L094_DisconnectDetachIsolationGuard.step("party", partyCount::incrementAndGet));

    ExecutionReport first = guard.executeOnceForGeneration("sess-dup-3", 10003, 7L, steps);
    ExecutionReport second = guard.executeOnceForGeneration("sess-dup-3", 10003, 7L, steps);

    assertTrue(first.executed() && first.allSucceeded(), "首次调用应成功执行");
    assertTrue(second.skippedAsDuplicate(), "同代际第二次调用必须被幂等跳过");
    assertEquals(0, second.succeededSteps(), "重复调用成功步数应为 0");
    assertEquals(1, tradeCount.get(), "交易清理回调仅执行 1 次");
    assertEquals(1, pvpCount.get(), "PVP 清理回调仅执行 1 次");
    assertEquals(1, partyCount.get(), "组队清理回调仅执行 1 次");
  }

  private static void testConcurrentDualTriggerChannelInactiveVsTakeover() throws Exception {
    var guard = new L094_DisconnectDetachIsolationGuard();
    var totalCallbackRuns = new AtomicInteger();
    var executedReports = new CopyOnWriteArrayList<ExecutionReport>();
    var barrier = new CyclicBarrier(2);

    List<NamedStep> steps =
        List.of(
            L094_DisconnectDetachIsolationGuard.step(
                "friend_push",
                () -> {
                  throw new RuntimeException("friend notify transient error");
                }),
            L094_DisconnectDetachIsolationGuard.step("trade_release", totalCallbackRuns::incrementAndGet),
            L094_DisconnectDetachIsolationGuard.step("pvp_forfeit", totalCallbackRuns::incrementAndGet),
            L094_DisconnectDetachIsolationGuard.step("party_leave", totalCallbackRuns::incrementAndGet));

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<?> channelInactiveTask =
          pool.submit(
              () -> {
                awaitBarrier(barrier);
                executedReports.add(
                    guard.executeOnceForGeneration("sess-race-4", 10004, 3L, steps));
              });
      Future<?> takeoverTask =
          pool.submit(
              () -> {
                awaitBarrier(barrier);
                executedReports.add(
                    guard.executeOnceForGeneration("sess-race-4", 10004, 3L, steps));
              });
      channelInactiveTask.get();
      takeoverTask.get();
    } finally {
      pool.shutdownNow();
    }

    long winners = executedReports.stream().filter(ExecutionReport::executed).count();
    long skipped = executedReports.stream().filter(ExecutionReport::skippedAsDuplicate).count();
    assertEquals(1L, winners, "并发双触发中必须恰有 1 路抢占成功");
    assertEquals(1L, skipped, "并发双触发中必须恰有 1 路幂等跳过");
    assertEquals(3, totalCallbackRuns.get(), "下游 3 个子系统回调合计必须精确执行 1 轮（3 次）");
  }

  private static void testHighConcurrencyRaceOnlyExecutesOnce() throws Exception {
    int threads = 16;
    var latch = new AtomicBoolean(false);
    var barrier = new CyclicBarrier(threads);
    var cleanupRuns = new AtomicInteger();
    var winnerCount = new AtomicInteger();
    List<NamedStep> steps =
        List.of(L094_DisconnectDetachIsolationGuard.step("detach_all", cleanupRuns::incrementAndGet));

    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>(threads);
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  awaitBarrier(barrier);
                  ExecutionReport report =
                      L094_DisconnectDetachIsolationGuard.executeOnce(
                          "sess-burst#char=20001#gen=9", latch, steps);
                  if (report.executed()) {
                    winnerCount.incrementAndGet();
                  }
                }));
      }
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }

    assertEquals(1, winnerCount.get(), "16 路并发竞态仅允许 1 路执行");
    assertEquals(1, cleanupRuns.get(), "外部 AtomicBoolean 门闩下实际清理仅执行 1 次");
  }

  private static void testDistinctGenerationsExecuteIndependentlyAndForgetCleansRegistry() {
    var guard = new L094_DisconnectDetachIsolationGuard();
    var runs = new AtomicInteger();
    List<NamedStep> steps =
        List.of(L094_DisconnectDetachIsolationGuard.step("cleanup", runs::incrementAndGet));

    ExecutionReport gen1 = guard.executeOnceForGeneration("sess-gen-5", 10005, 1L, steps);
    ExecutionReport gen2 = guard.executeOnceForGeneration("sess-gen-5", 10005, 2L, steps);

    assertTrue(gen1.executed(), "第 1 代际应执行");
    assertTrue(gen2.executed(), "重登/切角后的第 2 代际不应被旧代际门闩误拦");
    assertEquals(2, runs.get(), "两个不同代际应各执行 1 次");
    assertEquals(2, guard.trackedGenerationCount(), "注册表应跟踪 2 个代际");
    assertTrue(guard.forgetGeneration("sess-gen-5", 10005, 1L), "释放第 1 代际应返回 true");
    assertTrue(guard.forgetGeneration("sess-gen-5", 10005, 2L), "释放第 2 代际应返回 true");
    assertEquals(0, guard.trackedGenerationCount(), "全部释放后注册表计数应归零");
  }

  private static void testFatalErrorIsNeverSwallowed() {
    var guard = new L094_DisconnectDetachIsolationGuard();
    var afterFatal = new AtomicInteger();
    List<NamedStep> steps =
        List.of(
            L094_DisconnectDetachIsolationGuard.step(
                "fatal_jvm_error",
                () -> {
                  throw new AssertionError("simulated fatal Error");
                }),
            L094_DisconnectDetachIsolationGuard.step("never_reached", afterFatal::incrementAndGet));

    boolean propagated = false;
    try {
      guard.executeOnceForGeneration("sess-err-6", 10006, 1L, steps);
    } catch (AssertionError expected) {
      propagated = "simulated fatal Error".equals(expected.getMessage());
    }
    assertTrue(propagated, "Error 级致命错误必须原样透传，严禁被异常隔离吞掉");
    assertEquals(0, afterFatal.get(), "发生 Error 后不应伪装继续执行后续步骤");
  }

  private static void testInvalidInputsRejectedBeforeClaimingLatch() {
    var latch = new AtomicBoolean(false);
    boolean rejectedNullStep = false;
    List<NamedStep> invalidSteps = new ArrayList<>();
    invalidSteps.add(null);
    try {
      L094_DisconnectDetachIsolationGuard.executeOnce("sess-bad#char=1#gen=1", latch, invalidSteps);
    } catch (IllegalArgumentException expected) {
      rejectedNullStep = true;
    }
    assertTrue(rejectedNullStep, "包含 null 元素的步骤列表应抛出 IllegalArgumentException");
    assertTrue(!latch.get(), "参数校验失败不得提前消耗一次性门闩");
  }

  private static void awaitBarrier(CyclicBarrier barrier) {
    try {
      barrier.await();
    } catch (Exception ex) {
      throw new RuntimeException(ex);
    }
  }

  private static void assertTrue(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    checks++;
    if (expected == null ? actual != null : !expected.equals(actual)) {
      throw new AssertionError(
          "Assertion failed: " + message + " expected=" + expected + " actual=" + actual);
    }
  }
}
