// 【模块职责】红队压测 L059_FairPlayCastSyncGuard 的失败施法重试、练习房清 CD 与真实冷却期连发检出率。
// 【上游入口与下游输出】独立 main 入口运行；实例化 L059_FairPlayCastSyncGuard 与 CombatConsistencyValidator 对比验证 0% 误报与 100% 检出。
// 【线程模型与不变量】无外部数据库依赖，使用确定性随机种子与多线程压测验证并发安全与隔离性。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改胶囊契约后必须复跑本测试，确保三项核心指标均达标。

package org.jfzr.redteam.fuzz;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.fairplay.CombatConsistencyValidator;
import org.jfzr.fairplay.Signal;
import org.jfzr.redteam.guards.L059_FairPlayCastSyncGuard;

public final class L059_SkillCooldownCancelFuzzTest_PR1200 {
  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError(detail);
    }
  }

  private static void verifyRejectedCastsAndLegitimateRetryZeroFalsePositives() {
    L059_FairPlayCastSyncGuard guard = new L059_FairPlayCastSyncGuard();
    Random rng = new Random(0x59C00L);
    int iterations = 1_000;
    int falsePositives = 0;

    for (int i = 0; i < iterations; i++) {
      long ownerId = 10_000L + (i % 17);
      int skillHash = 0x1000 + i;
      long nowMs = 50_000L + i * 20_000L;
      long cooldownMs = 2_000L + rng.nextInt(15_000);
      long mpCost = L059_FairPlayCastSyncGuard.resolveAuthoritativeMpCost(0.12, 1500.0);

      // 模拟 SkillCast.start 因缺蓝 / 未学习 / GCD 连续拒绝 3 次
      for (int rejectReason = 0; rejectReason < 3; rejectReason++) {
        Signal precheck = guard.precheckCooldown(ownerId, skillHash, nowMs + rejectReason);
        if (!precheck.allowedEvent()) {
          falsePositives++;
        }
        // SkillCast.start 返回 false，因此绝不调用 commitAcceptedCast
      }

      // 紧随其后的合法重试（+3ms），SkillCast.start 返回 true
      Signal retryPrecheck = guard.precheckCooldown(ownerId, skillHash, nowMs + 3L);
      if (!retryPrecheck.allowedEvent()) {
        falsePositives++;
      }
      Signal commitSignal =
          guard.commitAcceptedCast(ownerId, skillHash, nowMs + 3L, cooldownMs, mpCost);
      if (!commitSignal.allowedEvent()) {
        falsePositives++;
      }
      check(
          guard.lastCommittedMpCost(ownerId) == 180L,
          "authoritative percentage MP cost should be 180");
    }

    check(
        falsePositives == 0,
        "Rejected cast retries must have 0% false positives, got " + falsePositives);

    // 对照基线：验证旧 CombatConsistencyValidator 在失败施法后立刻重试会产生 COOLDOWN 误报
    CombatConsistencyValidator legacy = new CombatConsistencyValidator(100_000L);
    Signal firstLegacy = legacy.cast(0xABCD, 1_000L, 5_000L, 100L);
    Signal retryLegacy = legacy.cast(0xABCD, 1_001L, 5_000L, 100L);
    check(firstLegacy.allowedEvent(), "legacy baseline first cast expected OK");
    check(
        retryLegacy.kind() == Signal.Kind.COOLDOWN,
        "legacy baseline expected false-positive COOLDOWN on unrolled failed cast retry");
  }

  private static void verifyPracticeCooldownClearAndReduceZeroFalsePositives() {
    L059_FairPlayCastSyncGuard guard = new L059_FairPlayCastSyncGuard();
    Random rng = new Random(0x59AA1L);
    int iterations = 1_000;
    int falsePositives = 0;

    for (int i = 0; i < iterations; i++) {
      long ownerId = 20_000L + (i % 13);
      int skillHash = 0x2000 + (i % 50);
      long nowMs = 100_000L + i * 30_000L;
      long cooldownMs = 5_000L + rng.nextInt(25_000);

      check(
          guard.commitAcceptedCast(ownerId, skillHash, nowMs, cooldownMs, 240L).allowedEvent(),
          "initial practice cast should commit");
      check(
          guard.precheckCooldown(ownerId, skillHash, nowMs + 10L).kind() == Signal.Kind.COOLDOWN,
          "cast inside cooldown before practice clear must be flagged");

      // 练习房全清 CD（reduceMs <= 0）后 0ms 立即重放技能
      guard.syncPracticeCooldownReduction(ownerId, 0L, nowMs + 10L);
      Signal replayPrecheck = guard.precheckCooldown(ownerId, skillHash, nowMs + 10L);
      Signal replayCommit =
          guard.commitAcceptedCast(ownerId, skillHash, nowMs + 10L, cooldownMs, 240L);
      if (!replayPrecheck.allowedEvent() || !replayCommit.allowedEvent()) {
        falsePositives++;
      }
      // 清理本轮状态，避免同技能号下轮干扰
      guard.syncPracticeCooldownReduction(ownerId, 0L, nowMs + 10L);
    }

    check(
        falsePositives == 0,
        "Practice cooldown clear must have 0% false positives, got " + falsePositives);

    // 验证部分减 CD（reduceMs > 0）精确边界
    long owner = 29_999L;
    int skill = 0x7777;
    check(guard.commitAcceptedCast(owner, skill, 10_000L, 10_000L, 100L).allowedEvent(), "commit");
    guard.syncPracticeCooldownReduction(owner, 6_000L, 10_000L);
    check(
        guard.remainingCooldownMs(owner, skill, 10_000L) == 4_000L,
        "remaining cooldown after 6000ms reduction should be 4000ms");
    check(
        guard.precheckCooldown(owner, skill, 13_999L).kind() == Signal.Kind.COOLDOWN,
        "1ms before reduced deadline must still flag COOLDOWN");
    check(
        guard.precheckCooldown(owner, skill, 14_000L).allowedEvent(),
        "at reduced deadline must be allowed");
  }

  private static void verifyTrueCooldownSpamFullDetectionRate() {
    L059_FairPlayCastSyncGuard guard = new L059_FairPlayCastSyncGuard();
    Random rng = new Random(0x59FF0L);
    int iterations = 1_000;
    int detected = 0;

    for (int i = 0; i < iterations; i++) {
      long ownerId = 30_000L + (i % 19);
      int skillHash = 0x3000 + i;
      long nowMs = 500_000L + i * 20_000L;
      long cooldownMs = 1_000L + rng.nextInt(15_000);

      check(
          guard.commitAcceptedCast(ownerId, skillHash, nowMs, cooldownMs, 150L).allowedEvent(),
          "legitimate first cast must commit");

      // 0ms 强发
      Signal zeroMsSpam = guard.precheckCooldown(ownerId, skillHash, nowMs);
      // 冷却期内随机偏移强发
      long delta = rng.nextInt((int) cooldownMs);
      Signal windowSpam = guard.precheckCooldown(ownerId, skillHash, nowMs + delta);
      // 绕过 precheck 直接强发 commitAcceptedCast 也必须检出 COOLDOWN
      Signal directSpam = guard.commitAcceptedCast(ownerId, skillHash, nowMs, cooldownMs, 150L);

      if (zeroMsSpam.kind() == Signal.Kind.COOLDOWN
          && windowSpam.kind() == Signal.Kind.COOLDOWN
          && directSpam.kind() == Signal.Kind.COOLDOWN) {
        detected++;
      }
    }

    check(
        detected == iterations,
        "Cooldown spam detection must be 100%, got " + detected + "/" + iterations);
  }

  private static void verifyMpCostAndBoundaryGuards() {
    check(L059_FairPlayCastSyncGuard.resolveAuthoritativeMpCost(0.15, 2000.0) == 300L, "15% of 2000");
    check(L059_FairPlayCastSyncGuard.resolveAuthoritativeMpCost(0.075, 1001.0) == 76L, "ceil(75.075)");
    check(L059_FairPlayCastSyncGuard.resolveAuthoritativeMpCost(1.0, 500.0) == 500L, "100% of 500");
    check(L059_FairPlayCastSyncGuard.resolveAuthoritativeMpCost(125.2, 2000.0) == 126L, "flat mp ceil");
    check(L059_FairPlayCastSyncGuard.resolveAuthoritativeMpCost(0.0, 2000.0) == 0L, "zero mp");
    check(L059_FairPlayCastSyncGuard.resolveAuthoritativeMpCost(Double.NaN, 2000.0) == 0L, "NaN mp");
    check(L059_FairPlayCastSyncGuard.resolveAuthoritativeMpCost(0.2, 0.0) == 0L, "zero maxMp");

    L059_FairPlayCastSyncGuard guard = new L059_FairPlayCastSyncGuard();
    check(
        guard.precheckCooldown(1L, 100, -1L).kind() == Signal.Kind.RESOURCE,
        "negative timestamp must fail with RESOURCE");
    check(
        guard.commitAcceptedCast(1L, 100, Long.MAX_VALUE - 5L, 10L, 10L).kind()
            == Signal.Kind.RESOURCE,
        "timestamp + cooldown overflow must fail with RESOURCE");

    // 多角色隔离：清空角色 A 不影响角色 B
    check(guard.commitAcceptedCast(101L, 500, 1_000L, 8_000L, 50L).allowedEvent(), "owner A commit");
    check(guard.commitAcceptedCast(102L, 500, 1_000L, 8_000L, 60L).allowedEvent(), "owner B commit");
    guard.syncPracticeCooldownReduction(101L, 0L, 1_000L);
    check(guard.precheckCooldown(101L, 500, 1_000L).allowedEvent(), "owner A cleared");
    check(
        guard.precheckCooldown(102L, 500, 1_000L).kind() == Signal.Kind.COOLDOWN,
        "owner B must remain isolated");
    check(guard.totalCommittedMpCost(102L) == 60L, "owner B total MP tracked");
    guard.clearOwner(102L);
    check(guard.trackedSkillCount(102L) == 0, "clearOwner removes state");
  }

  private static void verifyConcurrentStressSafety() throws Exception {
    L059_FairPlayCastSyncGuard guard = new L059_FairPlayCastSyncGuard();
    int threads = 8;
    int opsPerThread = 500;
    try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
      List<Callable<Boolean>> tasks = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        final long ownerId = 50_000L + t;
        tasks.add(
            () -> {
              for (int i = 0; i < opsPerThread; i++) {
                int skill = 0x9000 + (i % 16);
                long now = 1_000L + i * 10L;
                guard.precheckCooldown(ownerId, skill, now);
                guard.commitAcceptedCast(ownerId, skill, now, 5L, 25L);
                if (i % 10 == 0) {
                  guard.syncPracticeCooldownReduction(ownerId, 0L, now);
                }
              }
              return guard.committedCastCount(ownerId) > 0L;
            });
      }
      for (Future<Boolean> future : pool.invokeAll(tasks)) {
        check(future.get(), "concurrent stress task failed");
      }
    }
  }

  public static void main(String[] args) throws Exception {
    verifyRejectedCastsAndLegitimateRetryZeroFalsePositives();
    verifyPracticeCooldownClearAndReduceZeroFalsePositives();
    verifyTrueCooldownSpamFullDetectionRate();
    verifyMpCostAndBoundaryGuards();
    verifyConcurrentStressSafety();
    System.out.println(
        "L059_SkillCooldownCancelFuzzTest OK: rejectedRetryFP=0%, practiceClearFP=0%, cooldownSpamDetect=100%");
  }
}
