// 【模块职责】执行 100,000 轮怪物 AI 注册-击杀-收割浸泡压测，验证终态零残余条目与单次 tickOnce 延迟红线。
// 【上游入口与下游输出】直接驱动 MonsterAiScheduler 与 L100_MonsterAiPruneGuard；输出堆内存、线程数、FD 与延迟指标。
// 【线程模型与不变量】全程使用独立内存调度器并在退出前 close()，不访问数据库或常驻端口；断言无工作线程泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 AI 收割策略后重跑本类 main，确认 monster_ai_brains == 0 且 aiTick < 1.0 ms。
package org.jfzr.loadlab;

import com.sun.management.UnixOperatingSystemMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.util.List;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.redteam.guards.L100_MonsterAiPruneGuard;

/**
 * 100,000-round soak verification for {@link MonsterAiScheduler} paired with
 * {@link L100_MonsterAiPruneGuard}. Asserts terminal {@code monster_ai_brains == 0}
 * and terminal {@code aiTick < 1.0 ms}, alongside heap, thread, and FD stability telemetry.
 */
public final class LongRunHeapThreadFdLeakSoakTest_PR1375 {
  private static final int TOTAL_ROUNDS = 100_000;
  private static final int BATCH_PRUNE_INTERVAL = 250;
  private static final int TICK_SAMPLE_INTERVAL = 1_000;
  private static final long TERMINAL_AI_TICK_BUDGET_NS = 1_000_000L;

  private LongRunHeapThreadFdLeakSoakTest_PR1375() {}

  public static void main(String[] args) {
    runSoak();
  }

  public static void runSoak() {
    long startHeapMb = usedHeapMb();
    int startThreads = ManagementFactory.getThreadMXBean().getThreadCount();
    long startFds = openFileDescriptors();

    long totalPruned = 0L;
    long terminalTickNs;
    int terminalBrains;
    try (var scheduler = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(1, 50.0, 0.0, true), null, null)) {
      long nowMs = 1_000L;
      // Warm up tickOnce path before soak loop.
      scheduler.tickOnce(nowMs);
      for (int round = 1; round <= TOTAL_ROUNDS; round++) {
        nowMs += 10L;
        totalPruned += runSingleRound(scheduler, round, nowMs);
      }
      totalPruned += L100_MonsterAiPruneGuard.pruneDeadBrains(scheduler);
      terminalBrains = scheduler.allBrains().size();
      terminalTickNs = measureTerminalTickNs(scheduler, nowMs + 100L);
    }

    int leakedAiWorkers = countMonsterAiWorkerThreads();
    long endHeapMb = usedHeapMb();
    int endThreads = ManagementFactory.getThreadMXBean().getThreadCount();
    long endFds = openFileDescriptors();
    double terminalTickMs = terminalTickNs / 1_000_000.0;

    require(totalPruned == TOTAL_ROUNDS,
        "expected totalPruned=" + TOTAL_ROUNDS + ", got " + totalPruned);
    require(terminalBrains == 0,
        "terminal monster_ai_brains must be 0, got " + terminalBrains);
    require(terminalTickNs < TERMINAL_AI_TICK_BUDGET_NS,
        String.format("terminal aiTick %.4f ms exceeded 1.0 ms redline", terminalTickMs));
    require(leakedAiWorkers == 0,
        "leaked jfzr-monster-ai worker threads: " + leakedAiWorkers);

    System.out.printf(
        "PASS LongRunHeapThreadFdLeakSoakTest: rounds=%d pruned=%d monster_ai_brains=%d "
            + "aiTickMs=%.4f heapMb=%d->%d threads=%d->%d openFds=%d->%d%n",
        TOTAL_ROUNDS,
        totalPruned,
        terminalBrains,
        terminalTickMs,
        startHeapMb,
        endHeapMb,
        startThreads,
        endThreads,
        startFds,
        endFds);
  }

  private static long runSingleRound(MonsterAiScheduler scheduler, int round, long nowMs) {
    var tier = MonsterAiBrain.Tier.values()[round % 3];
    var brain = new MonsterAiBrain(round, tier, 0.0, 0.0, 100.0, nowMs);
    scheduler.register(brain);
    scheduler.applyDamage(round, 250.0, nowMs + 1L);

    long pruned = 0L;
    if (round % 2 == 0) {
      if (L100_MonsterAiPruneGuard.unregisterIfDead(scheduler, round)) {
        pruned++;
      }
    }
    if (round % BATCH_PRUNE_INTERVAL == 0) {
      pruned += L100_MonsterAiPruneGuard.pruneDeadBrains(scheduler);
    }
    if (round % TICK_SAMPLE_INTERVAL == 0) {
      scheduler.tickOnce(nowMs + 5L);
    }
    return pruned;
  }

  private static long measureTerminalTickNs(MonsterAiScheduler scheduler, long nowMs) {
    long startNs = System.nanoTime();
    List<MonsterAiBrain.AiEvent> events = scheduler.tickOnce(nowMs);
    long elapsedNs = System.nanoTime() - startNs;
    require(events.isEmpty(), "terminal tickOnce on pruned scheduler must emit no events");
    return elapsedNs;
  }

  private static int countMonsterAiWorkerThreads() {
    int count = 0;
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (thread.getName().startsWith("jfzr-monster-ai-") && thread.isAlive()) {
        count++;
      }
    }
    return count;
  }

  private static long usedHeapMb() {
    Runtime runtime = Runtime.getRuntime();
    return (runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L);
  }

  private static long openFileDescriptors() {
    OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
    if (osBean instanceof UnixOperatingSystemMXBean unixOsBean) {
      return unixOsBean.getOpenFileDescriptorCount();
    }
    return -1L;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("LongRunHeapThreadFdLeakSoakTest failed: " + message);
    }
  }
}
