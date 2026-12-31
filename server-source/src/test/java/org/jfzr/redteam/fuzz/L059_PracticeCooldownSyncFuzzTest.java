// 【模块职责】红队压测 L059_PracticeFairPlaySyncGuard 的练习房全清 CD、部分减 CD、重开练习房、非练习房越权清 CD 拒绝及实战冷却期连发检出率。
// 【上游入口与下游输出】独立 main 入口运行；通过 L059_PracticeFairPlaySyncGuard 与 CombatConsistencyValidator 对照验证练习房 0% 误报与实战 100% 检出。
// 【线程模型与不变量】无外部数据库或网络依赖，使用确定性随机种子与 8 线程并发压测验证线程安全与多角色隔离。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改练习房冷却同步胶囊后必须复跑本测试，确保 0% 误报、100% 越权拒绝与 100% 实战连发检出。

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
import org.jfzr.redteam.guards.L059_PracticeFairPlaySyncGuard;
import org.jfzr.redteam.guards.L059_PracticeFairPlaySyncGuard.RejectReason;
import org.jfzr.redteam.guards.L059_PracticeFairPlaySyncGuard.SyncResult;

public final class L059_PracticeCooldownSyncFuzzTest {
  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError(detail);
    }
  }

  private static void verifyFullClearZeroFalsePositivesAndSecondSpamBlocked() {
    L059_PracticeFairPlaySyncGuard guard = new L059_PracticeFairPlaySyncGuard();
    Random rng = new Random(0x59001L);
    long[] fullClearInputs = new long[] {0L, -1L, -500L, Long.MIN_VALUE};
    int iterations = 1_000;
    int falsePositives = 0;
    int secondSpamDetected = 0;

    for (int i = 0; i < iterations; i++) {
      long ownerId = 10_000L + (i % 19);
      int skillHash = 0x1000 + (i % 64);
      long nowMs = 100_000L + i * 30_000L;
      long cooldownMs = 3_000L + rng.nextInt(20_000);
      long reduceArg = fullClearInputs[i % fullClearInputs.length];
      guard.authorizePracticeSession(ownerId);

      check(
          guard.commitAcceptedCast(ownerId, skillHash, nowMs, cooldownMs, 120L).allowedEvent(),
          "initial practice cast must commit");
      check(
          guard.precheckCooldown(ownerId, skillHash, nowMs + 5L).kind() == Signal.Kind.COOLDOWN,
          "cooldown must be active before clear");

      SyncResult clearResult = guard.onPracticeCooldownReduce(ownerId, reduceArg, nowMs + 5L);
      check(
          clearResult.applied() && clearResult.effectiveReduceMs() == 0L,
          "authorized full clear must apply with effectiveReduceMs=0");
      check(
          guard.remainingCooldownMs(ownerId, skillHash, nowMs + 5L) == 0L,
          "remaining cooldown must be 0 after full clear");

      // 全清后 0ms 立即重放必须 0 误报，并写入新一轮冷却截止时间
      Signal replayPre = guard.precheckCooldown(ownerId, skillHash, nowMs + 5L);
      Signal replayCommit =
          guard.commitAcceptedCast(ownerId, skillHash, nowMs + 5L, cooldownMs, 120L);
      if (!replayPre.allowedEvent() || !replayCommit.allowedEvent()) {
        falsePositives++;
      }

      // 紧接着未清 CD 的二次 0ms 连发必须 100% 检出，防止二次连发绕过
      Signal secondPre = guard.precheckCooldown(ownerId, skillHash, nowMs + 5L);
      Signal secondCommit =
          guard.commitAcceptedCast(ownerId, skillHash, nowMs + 5L, cooldownMs, 120L);
      if (secondPre.kind() == Signal.Kind.COOLDOWN && secondCommit.kind() == Signal.Kind.COOLDOWN) {
        secondSpamDetected++;
      }
      guard.onPracticeCooldownReduce(ownerId, 0L, nowMs + 5L);
    }

    check(falsePositives == 0, "full clear replay false positives must be 0, got " + falsePositives);
    check(
        secondSpamDetected == iterations,
        "second 0ms spam after replay must be 100% detected, got "
            + secondSpamDetected
            + "/"
            + iterations);
  }

  private static void verifyPartialCooldownReducePrecisionAndOverflowSafety() {
    L059_PracticeFairPlaySyncGuard guard = new L059_PracticeFairPlaySyncGuard();
    long owner = 20_001L;
    int skillA = 0x2001;
    int skillB = 0x2002;
    guard.authorizePracticeSession(owner);

    // 精确边界：10s 冷却减 6s，剩余 4s；3999ms 判 COOLDOWN，4000ms 放行
    check(guard.commitAcceptedCast(owner, skillA, 50_000L, 10_000L, 100L).allowedEvent(), "commitA");
    check(guard.commitAcceptedCast(owner, skillB, 50_000L, 4_000L, 100L).allowedEvent(), "commitB");

    SyncResult partial = guard.onPracticeCooldownReduce(owner, 6_000L, 50_000L);
    check(partial.applied() && partial.effectiveReduceMs() == 6_000L, "partial reduce applied");
    check(guard.remainingCooldownMs(owner, skillA, 50_000L) == 4_000L, "skillA remaining 4000ms");
    check(guard.remainingCooldownMs(owner, skillB, 50_000L) == 0L, "skillB cleared without negative");
    check(guard.trackedSkillCount(owner) == 1, "expired skillB entry removed");
    check(
        guard.precheckCooldown(owner, skillA, 53_999L).kind() == Signal.Kind.COOLDOWN,
        "1ms before reduced deadline must still flag COOLDOWN");
    check(
        guard.precheckCooldown(owner, skillA, 54_000L).allowedEvent(),
        "at exact reduced deadline must be allowed");

    // 超过剩余时间减 CD 与 Long.MAX_VALUE 封顶 1 小时，不得出现负数或溢出
    check(guard.commitAcceptedCast(owner, skillA, 60_000L, 5_000L, 80L).allowedEvent(), "recommit");
    SyncResult capped = guard.onPracticeCooldownReduce(owner, Long.MAX_VALUE, 60_000L);
    check(
        capped.applied() && capped.effectiveReduceMs() == L059_PracticeFairPlaySyncGuard.MAX_REDUCE_MS,
        "huge reduceMs must cap at 1 hour");
    check(guard.remainingCooldownMs(owner, skillA, 60_000L) == 0L, "remaining must never be negative");
    check(guard.precheckCooldown(owner, skillA, 60_000L).allowedEvent(), "cleared after huge reduce");

    // 大时间戳上限边界：nowMs = Long.MAX_VALUE - 5000, cd = 5000, reduce = 1000 不溢出
    long nearMaxNow = Long.MAX_VALUE - 5_000L;
    check(
        guard.commitAcceptedCast(owner, skillB, nearMaxNow, 5_000L, 50L).allowedEvent(),
        "near Long.MAX_VALUE cast must commit");
    SyncResult nearMaxReduce = guard.onPracticeCooldownReduce(owner, 1_000L, nearMaxNow);
    check(nearMaxReduce.applied(), "near max timestamp reduce must succeed");
    check(
        guard.remainingCooldownMs(owner, skillB, nearMaxNow) == 4_000L,
        "near max timestamp remaining cooldown must be 4000ms");
  }

  private static void verifyPracticeRenewFullResetAndReplayReLock() {
    L059_PracticeFairPlaySyncGuard guard = new L059_PracticeFairPlaySyncGuard();
    long owner = 30_001L;
    guard.authorizePracticeSession(owner);

    long baseNow = 200_000L;
    for (int s = 0; s < 12; s++) {
      check(
          guard.commitAcceptedCast(owner, 0x3000 + s, baseNow, 15_000L + s * 1_000L, 90L)
              .allowedEvent(),
          "multi-skill practice cast should commit");
    }
    check(guard.trackedSkillCount(owner) == 12, "all 12 skills tracked before renew");

    // renewPractice 全量清空
    SyncResult renew = guard.onPracticeRenew(owner, baseNow + 20L);
    check(
        renew.applied() && renew.affectedSkills() == 12 && renew.effectiveReduceMs() == 0L,
        "practice renew must clear all 12 skills");
    check(guard.trackedSkillCount(owner) == 0, "tracked skills must be 0 after renew");

    // 重开后 0ms 立即重放所有技能均 0 误报，随后二次 0ms 连发全部检出
    for (int s = 0; s < 12; s++) {
      int skillHash = 0x3000 + s;
      check(
          guard.precheckCooldown(owner, skillHash, baseNow + 20L).allowedEvent(),
          "replay precheck after renew must be OK");
      check(
          guard.commitAcceptedCast(owner, skillHash, baseNow + 20L, 12_000L, 90L).allowedEvent(),
          "replay commit after renew must be OK");
      check(
          guard.precheckCooldown(owner, skillHash, baseNow + 20L).kind() == Signal.Kind.COOLDOWN,
          "second 0ms spam after renew replay must be flagged COOLDOWN");
    }
  }

  private static void verifyUnauthorizedNonPracticeForgedClearsRejected() {
    L059_PracticeFairPlaySyncGuard guard = new L059_PracticeFairPlaySyncGuard();
    long dungeonOwner = 40_001L;
    long practiceOwner = 40_002L;
    int skill = 0x4001;
    long nowMs = 300_000L;

    check(
        guard.commitAcceptedCast(dungeonOwner, skill, nowMs, 10_000L, 100L).allowedEvent(),
        "dungeon cast commits");
    check(
        guard.commitAcceptedCast(practiceOwner, skill, nowMs, 10_000L, 100L).allowedEvent(),
        "practice cast commits");
    guard.authorizePracticeSession(practiceOwner);

    // 非练习房角色尝试伪造清 CD / 减 CD / 重开练习房，必须 100% 拒绝且保留原冷却
    SyncResult forgedClear = guard.onPracticeCooldownReduce(dungeonOwner, 0L, nowMs + 10L);
    SyncResult forgedPartial = guard.onPracticeCooldownReduce(dungeonOwner, 5_000L, nowMs + 10L);
    SyncResult forgedRenew = guard.onPracticeRenew(dungeonOwner, nowMs + 10L);
    SyncResult forgedExplicit =
        guard.onPracticeCooldownReduce(dungeonOwner, false, false, 0L, nowMs + 10L);
    SyncResult forgedExplicitRenew = guard.onPracticeRenew(dungeonOwner, false, nowMs + 10L);

    check(
        !forgedClear.applied() && forgedClear.rejectReason() == RejectReason.UNAUTHORIZED_NON_PRACTICE,
        "forged clear must reject");
    check(
        !forgedPartial.applied()
            && forgedPartial.rejectReason() == RejectReason.UNAUTHORIZED_NON_PRACTICE,
        "forged partial reduce must reject");
    check(
        !forgedRenew.applied() && forgedRenew.rejectReason() == RejectReason.UNAUTHORIZED_NON_PRACTICE,
        "forged renew must reject");
    check(!forgedExplicit.applied(), "explicit unauthorized reduce must reject");
    check(!forgedExplicitRenew.applied(), "explicit unauthorized renew must reject");
    check(
        guard.remainingCooldownMs(dungeonOwner, skill, nowMs + 10L) == 9_990L,
        "dungeon owner cooldown must remain completely intact");
    check(
        guard.precheckCooldown(dungeonOwner, skill, nowMs + 10L).kind() == Signal.Kind.COOLDOWN,
        "dungeon owner spam must still be flagged COOLDOWN");

    // 练习房角色离场撤销授权后，再次清 CD 同样必须被拒绝
    guard.revokePracticeSession(practiceOwner);
    SyncResult afterLeave = guard.onPracticeCooldownReduce(practiceOwner, 0L, nowMs + 10L);
    check(
        !afterLeave.applied() && afterLeave.rejectReason() == RejectReason.UNAUTHORIZED_NON_PRACTICE,
        "revoked practice session must reject clear");
    check(
        guard.remainingCooldownMs(practiceOwner, skill, nowMs + 10L) == 9_990L,
        "revoked practice owner cooldown must remain intact");

    // GM 显式授权路径允许减 CD，但不影响非授权角色
    SyncResult gmClear = guard.onPracticeCooldownReduce(dungeonOwner, false, true, 0L, nowMs + 10L);
    check(gmClear.applied() && gmClear.affectedSkills() == 1, "GM authorized clear must apply");
    check(
        guard.remainingCooldownMs(dungeonOwner, skill, nowMs + 10L) == 0L,
        "GM authorized clear empties cooldown");

    // 非法参数（ownerId <= 0, nowMs < 0, null actor）均 fail-closed
    check(
        guard.onPracticeCooldownReduce(0L, true, true, 0L, nowMs).rejectReason()
            == RejectReason.INVALID_OWNER,
        "ownerId<=0 must reject");
    check(
        guard.onPracticeCooldownReduce(dungeonOwner, true, false, 0L, -1L).rejectReason()
            == RejectReason.INVALID_TIMESTAMP,
        "negative timestamp must reject");
    check(
        guard.onPracticeRenew(null, null, null, nowMs).rejectReason() == RejectReason.INVALID_OWNER,
        "null actor renew must reject");
    check(
        guard.onPracticeCooldownReduce(null, null, null, true, 0L, nowMs).rejectReason()
            == RejectReason.INVALID_OWNER,
        "null actor reduce must reject");
  }

  private static void verifyCombatCooldownSpam100PercentDetectionAndBaselineProbe4() {
    L059_PracticeFairPlaySyncGuard guard = new L059_PracticeFairPlaySyncGuard();
    Random rng = new Random(0x59FF9L);
    int iterations = 1_000;
    int detected = 0;

    for (int i = 0; i < iterations; i++) {
      long ownerId = 50_000L + (i % 23);
      int skillHash = 0x5000 + i;
      long nowMs = 400_000L + i * 25_000L;
      long cooldownMs = 1_000L + rng.nextInt(15_000);

      check(
          guard.commitAcceptedCast(ownerId, skillHash, nowMs, cooldownMs, 150L).allowedEvent(),
          "legitimate combat cast commits");

      // 非练习房伪造清 CD 必须失败，随后 0ms 与随机冷却期连发 100% 检出
      check(!guard.onPracticeCooldownReduce(ownerId, 0L, nowMs).applied(), "forged clear blocked");
      Signal zeroMsPre = guard.precheckCooldown(ownerId, skillHash, nowMs);
      Signal zeroMsCommit = guard.commitAcceptedCast(ownerId, skillHash, nowMs, cooldownMs, 150L);
      long offset = rng.nextInt((int) cooldownMs);
      Signal windowPre = guard.precheckCooldown(ownerId, skillHash, nowMs + offset);

      if (zeroMsPre.kind() == Signal.Kind.COOLDOWN
          && zeroMsCommit.kind() == Signal.Kind.COOLDOWN
          && windowPre.kind() == Signal.Kind.COOLDOWN) {
        detected++;
      }
    }
    check(
        detected == iterations,
        "combat cooldown spam detection must be 100%, got " + detected + "/" + iterations);

    // 对照基线 PROBE 4：旧 CombatConsistencyValidator 在练习房清 CD 后无法同步，导致 0ms 重放误报 COOLDOWN
    CombatConsistencyValidator legacy = new CombatConsistencyValidator(100_000L);
    check(legacy.cast(0xBEEF, 1_000L, 8_000L, 100L).allowedEvent(), "legacy initial cast OK");
    check(
        legacy.cast(0xBEEF, 1_000L, 8_000L, 100L).kind() == Signal.Kind.COOLDOWN,
        "legacy baseline reproduces PROBE 4 false positive after unsynced practice clear");
  }

  private static void verifyConcurrentIsolationAndSafety() throws Exception {
    L059_PracticeFairPlaySyncGuard guard = new L059_PracticeFairPlaySyncGuard();
    int threads = 8;
    int opsPerThread = 400;
    try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
      List<Callable<Boolean>> tasks = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        final int threadId = t;
        final long ownerId = 60_000L + t;
        final boolean isPractice = (t % 2 == 0);
        if (isPractice) {
          guard.authorizePracticeSession(ownerId);
        }
        tasks.add(
            () -> {
              for (int i = 0; i < opsPerThread; i++) {
                int skill = 0x7000 + (i % 16);
                long now = 10_000L + i * 20L;
                guard.commitAcceptedCast(ownerId, skill, now, 5_000L, 50L);
                SyncResult sync =
                    (i % 3 == 0)
                        ? guard.onPracticeRenew(ownerId, now)
                        : guard.onPracticeCooldownReduce(ownerId, 0L, now);
                if (isPractice) {
                  if (!sync.applied() || !guard.precheckCooldown(ownerId, skill, now).allowedEvent()) {
                    return false;
                  }
                } else {
                  if (sync.applied()
                      || guard.precheckCooldown(ownerId, skill, now).kind() != Signal.Kind.COOLDOWN) {
                    return false;
                  }
                }
              }
              guard.clearOwner(ownerId);
              return threadId >= 0 && guard.trackedSkillCount(ownerId) == 0;
            });
      }
      for (Future<Boolean> future : pool.invokeAll(tasks)) {
        check(future.get(), "concurrent practice sync isolation task failed");
      }
    }
  }

  public static void main(String[] args) throws Exception {
    verifyFullClearZeroFalsePositivesAndSecondSpamBlocked();
    verifyPartialCooldownReducePrecisionAndOverflowSafety();
    verifyPracticeRenewFullResetAndReplayReLock();
    verifyUnauthorizedNonPracticeForgedClearsRejected();
    verifyCombatCooldownSpam100PercentDetectionAndBaselineProbe4();
    verifyConcurrentIsolationAndSafety();
    System.out.println(
        "L059_PracticeCooldownSyncFuzzTest OK: practiceClearFP=0%, practiceRenewFP=0%, "
            + "unauthorizedClearReject=100%, combatSpamDetect=100%");
  }
}
