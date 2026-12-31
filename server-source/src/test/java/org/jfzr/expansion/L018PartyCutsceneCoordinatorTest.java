// 【模块职责】验证 L018 组队过场协调器的全员跳过释放、恶意拒跳硬超时回收无敌、断线自动释放及边界防御。
// 【上游入口与下游输出】直接驱动 L018PartyCutsceneCoordinator 与 L018CutsceneLockManager，校验状态决策与锁/无敌状态。
// 【线程模型与不变量】单线程确定性回归测试，不依赖外部数据库或网络端口。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后通过 javac 编译并以 java org.jfzr.expansion.L018PartyCutsceneCoordinatorTest 运行。

package org.jfzr.expansion;

import java.util.List;
import java.util.Set;
import org.jfzr.expansion.l018.L018CutsceneLockManager;
import org.jfzr.expansion.l018.L018PartyCutsceneCoordinator;
import org.jfzr.expansion.l018.L018PartyCutsceneCoordinator.CoordinatorResult;
import org.jfzr.expansion.l018.L018PartyCutsceneCoordinator.CutsceneDecision;
import org.jfzr.expansion.l018.L018PartyCutsceneCoordinator.CutsceneSnapshot;

public final class L018PartyCutsceneCoordinatorTest {
  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void testFourPlayerAllVoteSkipReleasesImmediately() {
    L018CutsceneLockManager lockManager = new L018CutsceneLockManager();
    L018PartyCutsceneCoordinator coordinator = new L018PartyCutsceneCoordinator(lockManager);

    List<Integer> party = List.of(101, 102, 103, 104);
    CutsceneSnapshot started =
        coordinator.beginPartyCutscene("run-all-ready", 10, party, "boss_intro_01", 1_000L, 30_000L);
    check(started.hardDeadlineMs() == 31_000L, "hardDeadlineMs should equal startedAt + 30_000");
    for (int id : party) {
      check(lockManager.isLocked(id), "member " + id + " must be locked at start");
      check(lockManager.isInvulnerable(id), "member " + id + " must be invulnerable at start");
    }

    check(
        coordinator.recordMemberReady("run-all-ready", 101, 2_000L).decision()
            == CutsceneDecision.WAITING,
        "1/4 ready must stay WAITING");
    check(
        coordinator.recordMemberReady("run-all-ready", 102, 2_500L).decision()
            == CutsceneDecision.WAITING,
        "2/4 ready must stay WAITING");
    check(
        coordinator.recordMemberReady("run-all-ready", 103, 3_000L).decision()
            == CutsceneDecision.WAITING,
        "3/4 ready must stay WAITING");
    check(lockManager.activeLockCount() == 4, "all 4 locks must remain held before final vote");

    CoordinatorResult done = coordinator.recordMemberReady("run-all-ready", 104, 3_500L);
    check(
        done.decision() == CutsceneDecision.RELEASED_ALL_READY && done.isReleased(),
        "4/4 ready must immediately release with RELEASED_ALL_READY");
    check(
        done.releasedCharacterIds().equals(Set.of(101, 102, 103, 104)),
        "all 4 members must appear in releasedCharacterIds");
    check(done.snapshot().released(), "snapshot must be marked released");
    check(coordinator.activeSessionCount() == 0, "active session must be removed after release");
    check(lockManager.activeLockCount() == 0, "all cutscene locks must be cleared");
    for (int id : party) {
      check(!lockManager.isLocked(id), "member " + id + " must be unlocked");
      check(!lockManager.isInvulnerable(id), "member " + id + " invulnerability must be revoked");
    }
  }

  private static void testMaliciousHoldoutReleasedByHardTimeoutCap() {
    L018CutsceneLockManager lockManager = new L018CutsceneLockManager();
    L018PartyCutsceneCoordinator coordinator = new L018PartyCutsceneCoordinator(lockManager);

    List<Integer> party = List.of(201, 202, 203, 204);
    long startedAt = 10_000L;
    CutsceneSnapshot started =
        coordinator.beginPartyCutscene(
            "run-holdout", 20, party, "boss_intro_02", startedAt, 300_000L);
    long expectedDeadline = startedAt + L018PartyCutsceneCoordinator.MAX_HARD_TIMEOUT_MS;
    check(
        started.hardDeadlineMs() == expectedDeadline,
        "hardTimeoutMs above 120_000 must be capped to 120_000");

    coordinator.recordMemberReady("run-holdout", 201, startedAt + 1_000L);
    coordinator.recordMemberReady("run-holdout", 202, startedAt + 2_000L);
    coordinator.recordMemberReady("run-holdout", 203, startedAt + 3_000L);

    CoordinatorResult beforeDeadline = coordinator.pollTimeout("run-holdout", expectedDeadline - 1L);
    check(
        beforeDeadline.decision() == CutsceneDecision.WAITING,
        "poll before hardDeadlineMs must remain WAITING");
    check(lockManager.activeLockCount() == 4, "locks must still be held before hard deadline");

    CoordinatorResult timedOut = coordinator.pollTimeout("run-holdout", expectedDeadline);
    check(
        timedOut.decision() == CutsceneDecision.RELEASED_HARD_TIMEOUT && timedOut.isReleased(),
        "poll at hardDeadlineMs must force RELEASED_HARD_TIMEOUT");
    check(
        timedOut.releasedCharacterIds().equals(Set.of(201, 202, 203, 204)),
        "all 4 members including malicious holdout must be released");
    check(coordinator.activeSessionCount() == 0, "session must be cleared after hard timeout");
    check(lockManager.activeLockCount() == 0, "all locks must be cleared after hard timeout");
    for (int id : party) {
      check(!lockManager.isLocked(id), "member " + id + " lock must be released");
      check(!lockManager.isInvulnerable(id), "member " + id + " invulnerability must be revoked");
    }
  }

  private static void testUnreadyMemberDisconnectTriggersImmediateRelease() {
    L018CutsceneLockManager lockManager = new L018CutsceneLockManager();
    L018PartyCutsceneCoordinator coordinator = new L018PartyCutsceneCoordinator(lockManager);

    List<Integer> party = List.of(301, 302, 303, 304);
    coordinator.beginPartyCutscene("run-dc", 30, party, "boss_intro_03", 5_000L, 60_000L);

    coordinator.recordMemberReady("run-dc", 301, 6_000L);
    coordinator.recordMemberReady("run-dc", 302, 6_500L);
    coordinator.recordMemberReady("run-dc", 303, 7_000L);
    check(lockManager.activeLockCount() == 4, "all 4 locks active before disconnect");

    CoordinatorResult dcRelease = coordinator.onMemberDisconnected("run-dc", 304, 8_000L);
    check(
        dcRelease.decision() == CutsceneDecision.RELEASED_AFTER_DISCONNECT
            && dcRelease.isReleased(),
        "disconnect of sole unready member must trigger RELEASED_AFTER_DISCONNECT");
    check(
        dcRelease.snapshot().disconnectedMembers().equals(Set.of(304)),
        "disconnected member must be recorded");
    check(
        dcRelease.snapshot().activeOnlineMembers().equals(Set.of(301, 302, 303)),
        "disconnected member must be removed from activeOnlineMembers");
    check(
        dcRelease.releasedCharacterIds().equals(Set.of(301, 302, 303, 304)),
        "disconnected member and remaining online members must all be released");
    check(coordinator.activeSessionCount() == 0, "session must be removed after disconnect release");
    check(lockManager.activeLockCount() == 0, "no locks may remain after disconnect release");
    for (int id : party) {
      check(!lockManager.isLocked(id), "member " + id + " must be unlocked");
      check(!lockManager.isInvulnerable(id), "member " + id + " invulnerability must be revoked");
    }
  }

  private static void testDisconnectWhileOthersUnreadyAndEdgeCases() {
    L018CutsceneLockManager lockManager = new L018CutsceneLockManager();
    L018PartyCutsceneCoordinator coordinator = new L018PartyCutsceneCoordinator(lockManager);

    coordinator.beginPartyCutscene("run-partial", 40, List.of(401, 402, 403), "s04", 1_000L, 40_000L);
    coordinator.recordMemberReady("run-partial", 401, 2_000L);

    CoordinatorResult dcPartial = coordinator.onMemberDisconnected("run-partial", 403, 3_000L);
    check(
        dcPartial.decision() == CutsceneDecision.WAITING,
        "must stay WAITING while online member 402 is still unready");
    check(!lockManager.isLocked(403), "disconnected member 403 personal lock must be released");
    check(!lockManager.isInvulnerable(403), "disconnected member 403 invulnerability must be revoked");
    check(lockManager.isLocked(401) && lockManager.isLocked(402), "remaining online members stay locked");

    check(
        coordinator.recordMemberReady("run-partial", 999, 3_500L).decision()
            == CutsceneDecision.IGNORED,
        "outsider characterId must be IGNORED");
    check(
        coordinator.recordMemberReady("run-partial", 401, 3_600L).decision()
            == CutsceneDecision.WAITING,
        "duplicate ready vote must be idempotent");

    CoordinatorResult finalRelease = coordinator.recordMemberReady("run-partial", 402, 4_000L);
    check(
        finalRelease.decision() == CutsceneDecision.RELEASED_ALL_READY,
        "remaining online member ready vote must release session");
    check(lockManager.activeLockCount() == 0, "all remaining locks must be released");

    check(
        coordinator.pollTimeout("run-partial", 50_000L).decision() == CutsceneDecision.NOT_FOUND,
        "polling already-released run must return NOT_FOUND");
  }

  private static void testPollAllTimeoutsSweepsExpiredRunsOnly() {
    L018PartyCutsceneCoordinator coordinator = new L018PartyCutsceneCoordinator();
    coordinator.beginPartyCutscene("run-short", 51, List.of(501, 502), "s51", 1_000L, 10_000L);
    coordinator.beginPartyCutscene("run-long", 52, List.of(503, 504), "s52", 1_000L, 50_000L);

    List<CoordinatorResult> swept = coordinator.pollAllTimeouts(15_000L);
    check(swept.size() == 1, "only expired run should be swept");
    check(
        swept.get(0).decision() == CutsceneDecision.RELEASED_HARD_TIMEOUT
            && "run-short".equals(swept.get(0).snapshot().dungeonRunId()),
        "run-short must be force-released by pollAllTimeouts");
    check(coordinator.activeSession("run-short").isEmpty(), "run-short must be removed");
    check(coordinator.activeSession("run-long").isPresent(), "run-long must remain active");
    check(
        !coordinator.lockManager().isLocked(501) && !coordinator.lockManager().isLocked(502),
        "run-short locks must be released");
    check(
        coordinator.lockManager().isLocked(503) && coordinator.lockManager().isLocked(504),
        "run-long locks must remain held");
  }

  private static void testReconnectRestoresLockAndVoteOrReturnsReleased() {
    L018CutsceneLockManager lockManager = new L018CutsceneLockManager();
    L018PartyCutsceneCoordinator coordinator = new L018PartyCutsceneCoordinator(lockManager);

    coordinator.beginPartyCutscene("run-rejoin", 61, List.of(601, 602, 603), "boss_rejoin", 1_000L, 60_000L);
    coordinator.recordMemberReady("run-rejoin", 602, 2_000L);

    CoordinatorResult dc = coordinator.onMemberDisconnected("run-rejoin", 601, 3_000L);
    check(dc.decision() == CutsceneDecision.WAITING, "disconnect while 603 unready must stay WAITING");
    check(!coordinator.isLocked(601, 3_000L), "disconnected member 601 must be unlocked");

    CoordinatorResult rejoined = coordinator.onMemberReconnected("run-rejoin", 601, 13_000L);
    check(rejoined.decision() == CutsceneDecision.WAITING, "reconnect within window must restore WAITING");
    check(rejoined.snapshot().activeOnlineMembers().equals(Set.of(601, 602, 603)), "601 must rejoin activeOnlineMembers");
    check(rejoined.snapshot().disconnectedMembers().isEmpty(), "601 must leave disconnectedMembers");
    check(coordinator.isLocked(601, 13_000L) && coordinator.isInvincible(601, 13_000L), "601 lock & invincibility restored");
    check(lockManager.currentLock(601).orElseThrow().hardDeadlineMs() == 61_000L, "hardDeadlineMs must not be extended");

    check(coordinator.recordMemberReady("run-rejoin", 603, 14_000L).decision() == CutsceneDecision.WAITING,
        "601 must still need to vote after reconnecting");
    CoordinatorResult released = coordinator.recordMemberReady("run-rejoin", 601, 15_000L);
    check(released.decision() == CutsceneDecision.RELEASED_ALL_READY && released.isReleased(),
        "reconnected member vote must release party");
    check(lockManager.activeLockCount() == 0, "all locks cleared after reconnect vote release");

    CoordinatorResult lateRejoin = coordinator.onMemberReconnected("run-rejoin", 601, 16_000L);
    check(lateRejoin.decision() == CutsceneDecision.ALREADY_RELEASED && lateRejoin.isReleased(),
        "reconnecting after release must return ALREADY_RELEASED");
    check(!coordinator.isLocked(601, 16_000L), "late reconnect must not re-lock");

    coordinator.beginPartyCutscene("run-rejoin-exp", 61, List.of(604, 605), "boss_exp", 1_000L, 5_000L);
    coordinator.onMemberDisconnected("run-rejoin-exp", 604, 2_000L);
    CoordinatorResult expiredRejoin = coordinator.onMemberReconnected("run-rejoin-exp", 604, 6_000L);
    check(expiredRejoin.decision() == CutsceneDecision.RELEASED_HARD_TIMEOUT && expiredRejoin.isReleased(),
        "reconnecting at or after hardDeadlineMs must lazily release session");
    check(!coordinator.isLocked(604, 6_000L) && !coordinator.isLocked(605, 6_000L),
        "expired reconnect must not re-lock any member");
  }

  private static void testMemberLeftReleasesImmediatelyAndBlocksReconnect() {
    L018CutsceneLockManager lockManager = new L018CutsceneLockManager();
    L018PartyCutsceneCoordinator coordinator = new L018PartyCutsceneCoordinator(lockManager);

    coordinator.beginPartyCutscene("run-leave", 62, List.of(611, 612, 613), "boss_leave", 1_000L, 60_000L);
    coordinator.recordMemberReady("run-leave", 611, 2_000L);
    coordinator.onMemberDisconnected("run-leave", 613, 2_500L);

    CoordinatorResult dcLeft = coordinator.onMemberLeft("run-leave", 613, 3_000L);
    check(dcLeft.decision() == CutsceneDecision.WAITING, "disconnected member leaving while 612 unready stays WAITING");
    check(coordinator.onMemberReconnected("run-leave", 613, 3_500L).decision() == CutsceneDecision.IGNORED,
        "member who left must not be able to reconnect");

    CoordinatorResult leaveRelease = coordinator.onMemberLeft("run-leave", 612, 4_000L);
    check(leaveRelease.decision() == CutsceneDecision.RELEASED_AFTER_MEMBER_LEFT && leaveRelease.isReleased(),
        "sole unready member leaving must release remaining ready members");
    check(leaveRelease.releasedCharacterIds().equals(Set.of(611, 612)), "left and remaining members must be released");
    check(coordinator.activeSessionCount() == 0 && lockManager.activeLockCount() == 0, "all state cleared");
  }

  private static void testRunAbortedClearsSessionLocksAndCompletedHistory() {
    L018CutsceneLockManager lockManager = new L018CutsceneLockManager();
    L018PartyCutsceneCoordinator coordinator = new L018PartyCutsceneCoordinator(lockManager);

    coordinator.beginPartyCutscene("run-abort", 63, List.of(621, 622), "boss_abort", 1_000L, 60_000L);
    CoordinatorResult aborted = coordinator.onRunAborted("run-abort", 5_000L);
    check(aborted.decision() == CutsceneDecision.RELEASED_RUN_ABORTED && aborted.isReleased(),
        "onRunAborted must return RELEASED_RUN_ABORTED");
    check(aborted.releasedCharacterIds().equals(Set.of(621, 622)), "all members must be released on abort");
    check(coordinator.activeSessionCount() == 0 && lockManager.activeLockCount() == 0, "abort must clear locks");
    check(coordinator.onRunAborted("run-abort", 6_000L).decision() == CutsceneDecision.NOT_FOUND,
        "second abort on cleared run must return NOT_FOUND");
  }

  private static void testReplayPreventionAndZeroTimeoutBoundary() {
    L018CutsceneLockManager lockManager = new L018CutsceneLockManager();
    L018PartyCutsceneCoordinator coordinator = new L018PartyCutsceneCoordinator(lockManager);

    coordinator.beginPartyCutscene("run-replay", 64, List.of(631, 632), "boss_01", 1_000L, 30_000L);
    coordinator.recordMemberReady("run-replay", 631, 2_000L);
    coordinator.recordMemberReady("run-replay", 632, 2_500L);

    CutsceneSnapshot replayed =
        coordinator.beginPartyCutscene("run-replay", 64, List.of(631, 632), "boss_01", 3_000L, 30_000L);
    check(replayed.released() && replayed.releaseReason() == CutsceneDecision.ALREADY_RELEASED,
        "replaying completed (runId, scriptId) must return idempotent ALREADY_RELEASED");
    check(coordinator.activeSessionCount() == 0 && lockManager.activeLockCount() == 0,
        "replay must not re-lock members");
    check(coordinator.recordMemberReady("run-replay", 631, 3_500L).decision() == CutsceneDecision.NOT_FOUND,
        "post-release vote must still return NOT_FOUND");

    CutsceneSnapshot nextBoss =
        coordinator.beginPartyCutscene("run-replay", 64, List.of(631, 632), "boss_02", 4_000L, 30_000L);
    check(!nextBoss.released() && coordinator.activeSessionCount() == 1,
        "different scriptId in same runId must start normally");
    coordinator.onRunAborted("run-replay", 4_500L);

    CutsceneSnapshot zeroTimeout =
        coordinator.beginPartyCutscene("run-zero", 65, List.of(633), "boss_zero", 5_000L, 0L);
    check(zeroTimeout.released() && zeroTimeout.releaseReason() == CutsceneDecision.RELEASED_HARD_TIMEOUT,
        "hardTimeoutMs == 0 must return immediate RELEASED_HARD_TIMEOUT");
    check(coordinator.activeSessionCount() == 0 && lockManager.activeLockCount() == 0,
        "hardTimeoutMs == 0 must not acquire locks");
  }

  private static void testLazyTimeoutReclamationWithoutPollingAndCrossRunEviction() {
    L018CutsceneLockManager lockManager = new L018CutsceneLockManager();
    L018PartyCutsceneCoordinator coordinator = new L018PartyCutsceneCoordinator(lockManager);

    coordinator.beginPartyCutscene("run-lazy", 66, List.of(641, 642), "boss_lazy", 1_000L, 10_000L);
    check(coordinator.isLocked(641, 10_999L) && coordinator.isInvincible(642, 10_999L),
        "locks must remain active before hardDeadlineMs");
    check(!coordinator.isLocked(641, 11_000L),
        "isLocked at hardDeadlineMs must lazily release without pollAllTimeouts");
    check(!coordinator.isInvincible(642, 11_000L),
        "isInvincible must also reflect lazy release for party mate");
    check(coordinator.activeSessionCount() == 0 && lockManager.activeLockCount() == 0,
        "lazy expiration must clear session and underlying locks");

    coordinator.beginPartyCutscene("run-old", 67, List.of(651, 652), "boss_old", 20_000L, 30_000L);
    coordinator.recordMemberReady("run-old", 652, 21_000L);
    coordinator.beginPartyCutscene("run-new", 68, List.of(651, 653), "boss_new", 22_000L, 30_000L);
    check(coordinator.activeSession("run-old").isEmpty(),
        "moving sole unready member 651 to run-new must release ready member 652 in run-old");
    check(!coordinator.isLocked(652, 22_000L), "652 in run-old must be unlocked");
    check(coordinator.isLocked(651, 22_000L) && coordinator.isLocked(653, 22_000L),
        "run-new members must be locked");
    check("run-new".equals(lockManager.currentLock(651).orElseThrow().dungeonRunId()),
        "651 lock must now belong to run-new");

    coordinator.beginPartyCutscene("run-solo", 69, List.of(661), "boss_solo", 30_000L, 30_000L);
    CoordinatorResult soloDc = coordinator.onMemberDisconnected("run-solo", 661, 31_000L);
    check(soloDc.decision() == CutsceneDecision.RELEASED_AFTER_DISCONNECT && soloDc.isReleased(),
        "solo disconnect must auto-release");
  }

  public static void main(String[] args) {
    testFourPlayerAllVoteSkipReleasesImmediately();
    testMaliciousHoldoutReleasedByHardTimeoutCap();
    testUnreadyMemberDisconnectTriggersImmediateRelease();
    testDisconnectWhileOthersUnreadyAndEdgeCases();
    testPollAllTimeoutsSweepsExpiredRunsOnly();
    testReconnectRestoresLockAndVoteOrReturnsReleased();
    testMemberLeftReleasesImmediatelyAndBlocksReconnect();
    testRunAbortedClearsSessionLocksAndCompletedHistory();
    testReplayPreventionAndZeroTimeoutBoundary();
    testLazyTimeoutReclamationWithoutPollingAndCrossRunEviction();
    System.out.println("L018PartyCutsceneCoordinatorTest PASSED");
  }
}
