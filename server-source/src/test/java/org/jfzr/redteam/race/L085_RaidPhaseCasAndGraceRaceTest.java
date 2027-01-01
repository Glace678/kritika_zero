// 【模块职责】以 32 线程 CyclicBarrier 实弹对照并验证 L085_RaidPhaseCasAndGraceGuard 全部 5 组并发与边界用例。
// 【上游入口与下游输出】零 JUnit 依赖独立 main 入口，在临时 SQLite 库上对比基线漏洞与新防御胶囊并输出各 Case 摘要。
// 【线程模型与不变量】32 线程栅栏齐射确保阶段严格单步 1/32、宽限主力不丢奖、旧代际不误踢、延迟计时不可刷新且终态不可覆写。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿削弱断言掩盖并发退化；编译与运行命令见 docs/redteam_audit/L085_exploit_dossier.md。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.redteam.guards.L085_RaidPhaseCasAndGraceGuard;
import org.jfzr.redteam.guards.L085_RaidPhaseCasAndGraceGuard.DelayedLeaveResult;
import org.jfzr.redteam.guards.L085_RaidPhaseCasAndGraceGuard.DisconnectGuardResult;
import org.jfzr.redteam.guards.L085_RaidPhaseCasAndGraceGuard.LeaveGuardResult;
import org.jfzr.redteam.guards.L085_RaidPhaseCasAndGraceGuard.PhaseAdvanceResult;
import org.jfzr.redteam.guards.L085_RaidPhaseCasAndGraceGuard.StageCompletionResult;

public final class L085_RaidPhaseCasAndGraceRaceTest {
  private static final int THREADS = 32;
  private static final String WEEK_KEY = "2026-W53";
  private static final String REGION_ID = "RAID_EP1_WORLD";

  private L085_RaidPhaseCasAndGraceRaceTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l085-phase-cas-grace-");
    try (Database db = new Database(
        tmpDir.resolve("l085_cas_grace.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      seedCharacters(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      runCase1PhaseSkipControlVsStrictCas(dao);
      runCase2GraceLootLossControlVsCompat(dao);
      runCase3SessionGenerationGuard(dao);
      runCase4AntiInfiniteGraceRefresh(dao);
      runCase5AdjacentTerminalAndDualLockout(dao);
      System.out.println("PASS L085_RaidPhaseCasAndGraceRaceTest: all 5 cases passed");
    } finally {
      L085_RaidPhaseCasAndGraceGuard.clearSessions();
      deleteTree(tmpDir);
    }
  }

  private static void runCase1PhaseSkipControlVsStrictCas(P12WaveStateDao dao) throws Exception {
    // Baseline control A: 3-arg advancePhase bypasses CAS (expectedPhase=0) -> jumps to phase 4
    int baseAdvRaid = setupInProgressRaid(dao, 501, 502, "Base-Adv3", 4, "2026-W50");
    AtomicInteger baseAdvOk = new AtomicInteger();
    runConcurrent(THREADS, i -> {
      if (RaidInstanceService.advancePhase(dao, baseAdvRaid, 10) > 0) {
        baseAdvOk.incrementAndGet();
      }
    });
    int baseAdvFinal = readPhase(dao, baseAdvRaid);
    check(baseAdvOk.get() == 3 && baseAdvFinal == 4,
        "Case1 baseline 3-arg advancePhase expected ok=3 finalPhase=4, got ok="
            + baseAdvOk.get() + " finalPhase=" + baseAdvFinal);

    // Baseline control B: completeCurrentStage bypasses CAS (expectedPhase=0) -> jumps to phase 4
    int baseStageRaid = setupInProgressRaid(dao, 503, 504, "Base-Stage", 4, "2026-W50");
    AtomicInteger baseStageOk = new AtomicInteger();
    runConcurrent(THREADS, i -> {
      if (RaidInstanceService.completeCurrentStage(dao, baseStageRaid, "stage-1", 10) != null) {
        baseStageOk.incrementAndGet();
      }
    });
    int baseStageFinal = readPhase(dao, baseStageRaid);
    check(baseStageOk.get() == 3 && baseStageFinal == 4,
        "Case1 baseline completeCurrentStage expected ok=3 finalPhase=4, got ok="
            + baseStageOk.get() + " finalPhase=" + baseStageFinal);

    // Guarded strict advancePhaseStrict: rejects expectedPhase=0 and strictly allows 1/32 -> phase 2
    int strictAdvRaid = setupInProgressRaid(dao, 505, 506, "Strict-Adv", 4, "2026-W50");
    PhaseAdvanceResult zeroReject = L085_RaidPhaseCasAndGraceGuard.advancePhaseStrict(
        dao, strictAdvRaid, 0, "stage-0", 10);
    check(!zeroReject.accepted() && "invalid_expected_phase".equals(zeroReject.reason()),
        "Case1 expectedPhase=0 must be rejected");
    AtomicInteger strictAdvOk = new AtomicInteger();
    AtomicInteger strictAdvRej = new AtomicInteger();
    runConcurrent(THREADS, i -> {
      PhaseAdvanceResult res = L085_RaidPhaseCasAndGraceGuard.advancePhaseStrict(
          dao, strictAdvRaid, 1, "stage-a1", 10);
      if (res.accepted()) {
        strictAdvOk.incrementAndGet();
      } else {
        strictAdvRej.incrementAndGet();
      }
    });
    int strictAdvFinal = readPhase(dao, strictAdvRaid);
    check(strictAdvOk.get() == 1 && strictAdvRej.get() == 31 && strictAdvFinal == 2,
        "Case1 advancePhaseStrict expected 1/32 finalPhase=2, got ok="
            + strictAdvOk.get() + " finalPhase=" + strictAdvFinal);

    // Guarded completeCurrentStageStrict: strictly 1/32 -> phase 2, duplicate stageId 100% rejected
    int strictStageRaid = setupInProgressRaid(dao, 507, 508, "Strict-Stage", 4, "2026-W50");
    AtomicInteger strictStageOk = new AtomicInteger();
    AtomicInteger strictStageRej = new AtomicInteger();
    runConcurrent(THREADS, i -> {
      StageCompletionResult res = L085_RaidPhaseCasAndGraceGuard.completeCurrentStageStrict(
          dao, strictStageRaid, 1, "stage-s1", 10);
      if (res.accepted()) {
        strictStageOk.incrementAndGet();
      } else {
        strictStageRej.incrementAndGet();
      }
    });
    int strictStageFinal = readPhase(dao, strictStageRaid);
    check(strictStageOk.get() == 1 && strictStageRej.get() == 31 && strictStageFinal == 2,
        "Case1 completeCurrentStageStrict expected 1/32 finalPhase=2, got ok="
            + strictStageOk.get() + " finalPhase=" + strictStageFinal);
    StageCompletionResult dupStage = L085_RaidPhaseCasAndGraceGuard.completeCurrentStageStrict(
        dao, strictStageRaid, 2, "stage-s1", 10);
    check(!dupStage.accepted() && "stage_already_completed".equals(dupStage.reason()),
        "Case1 duplicate stageId must be rejected 100%, got " + dupStage.reason());

    System.out.println("Case 1 (32-thread phase skip control vs strict CAS): PASS"
        + " [baselineFinalPhase=" + baseAdvFinal + ", accepted=" + strictStageOk.get() + "/32"
        + ", finalPhase=" + strictStageFinal + ", dupStageRejected=true]");
  }

  private static void runCase2GraceLootLossControlVsCompat(P12WaveStateDao dao) throws Exception {
    // Baseline control: 95% carry disconnects -> production markMemberDelayed sets member_state=0 -> 0 loot
    int baseRaid = setupReadyToClearRaid(dao, 511, 512, "Base-Grace", 50_000L, 950_000L, WEEK_KEY);
    RaidInstanceService.onDisconnect(dao, 512);
    check(readMemberState(dao, baseRaid, 512) == 0, "Case2 baseline onDisconnect sets member_state=0");
    RaidInstanceService.completeRaidClear(dao, baseRaid, WEEK_KEY, 2_000L, 200L, "");
    long[] leader511 = readWallet(dao, 511);
    long[] carry512 = readWallet(dao, 512);
    boolean lock512 = hasWeeklyLock(dao, 512, REGION_ID, WEEK_KEY);
    check(leader511[0] == 2_000L && leader511[1] == 200L && carry512[0] == 0L && carry512[1] == 0L && !lock512,
        "Case2 baseline must reproduce carry loot loss (leader=2000/200, carry=0/0, lock=false)");

    // Compat fix on production member_state=0 grace row
    int compat0Raid = setupReadyToClearRaid(dao, 513, 514, "Compat-State0", 50_000L, 950_000L, WEEK_KEY);
    RaidInstanceService.onDisconnect(dao, 514);
    long tCompat0 = System.currentTimeMillis() + 30_000L;
    L085_RaidPhaseCasAndGraceGuard.completeRaidClearCompat(
        dao, compat0Raid, WEEK_KEY, 2_000L, 200L, "", tCompat0);
    long[] carry514 = readWallet(dao, 514);
    boolean lock514 = hasWeeklyLock(dao, 514, REGION_ID, WEEK_KEY);
    check(carry514[0] == 1_000L && carry514[1] == 100L && lock514,
        "Case2 compat must grant carry514(state=0) 1000G/100Dia and weekly lock");

    // Compat fix on capsule member_state=2 grace row
    L085_RaidPhaseCasAndGraceGuard.clearSessions();
    int compat2Raid = setupReadyToClearRaid(dao, 515, 516, "Compat-State2", 50_000L, 950_000L, WEEK_KEY);
    Object sess516 = new Object();
    long t0 = System.currentTimeMillis();
    L085_RaidPhaseCasAndGraceGuard.registerSession(516, sess516, 1L);
    DisconnectGuardResult dc516 = L085_RaidPhaseCasAndGraceGuard.onDisconnectWithSessionGuard(
        dao, 516, sess516, 1L, t0);
    check(dc516.sessionMatched() && dc516.delayedRaids() == 1 && readMemberState(dao, compat2Raid, 516) == 2,
        "Case2 capsule disconnect must set member_state=2");
    L085_RaidPhaseCasAndGraceGuard.completeRaidClearCompat(
        dao, compat2Raid, WEEK_KEY, 2_000L, 200L, "", t0 + 60_000L);
    long[] carry516 = readWallet(dao, 516);
    boolean lock516 = hasWeeklyLock(dao, 516, REGION_ID, WEEK_KEY);
    check(carry516[0] == 1_000L && carry516[1] == 100L && lock516,
        "Case2 compat must grant carry516(state=2) 1000G/100Dia and weekly lock");

    // Grace expiry (> 180s): excluded from eligible list and evicted
    int expRaid = setupReadyToClearRaid(dao, 517, 518, "Grace-Expired", 50_000L, 950_000L, WEEK_KEY);
    Object sess518 = new Object();
    L085_RaidPhaseCasAndGraceGuard.registerSession(518, sess518, 1L);
    L085_RaidPhaseCasAndGraceGuard.onDisconnectWithSessionGuard(dao, 518, sess518, 1L, t0);
    long afterGrace = t0 + L085_RaidPhaseCasAndGraceGuard.DEFAULT_DISCONNECT_GRACE_MS + 1L;
    List<Integer> eligibleAfter = loadEligibleCompat(dao, expRaid, afterGrace);
    check(!eligibleAfter.contains(518) && eligibleAfter.contains(517),
        "Case2 carry518 must be ineligible after 180s grace, got " + eligibleAfter);
    int evicted = L085_RaidPhaseCasAndGraceGuard.evictExpiredDelayedMembersCompat(dao, expRaid, afterGrace);
    check(evicted == 1 && !isMemberPresent(dao, expRaid, 518),
        "Case2 expired carry518 must be evicted after 180s");

    System.out.println("Case 2 (180s grace loot loss control vs compat): PASS"
        + " [baselineCarryGold=0, gold=" + carry516[0] + ", dia=" + carry516[1]
        + ", locked=" + lock516 + ", eligible=false, evicted=" + evicted + "]");
  }

  private static void runCase3SessionGenerationGuard(P12WaveStateDao dao) throws Exception {
    L085_RaidPhaseCasAndGraceGuard.clearSessions();
    int raidSerial = RaidInstanceService.createRaid(
        dao, 521, 5210L, "Leader521", "Case3-Recruit", REGION_ID, 2);
    check(raidSerial > 0 && RaidInstanceService.joinRaid(
        dao, raidSerial, 522, 5220L, "Member522", 2, WEEK_KEY), "Case3 setup failed");

    Object oldSess = new Object();
    Object newSess = new Object();
    L085_RaidPhaseCasAndGraceGuard.registerSession(522, oldSess, 1L);
    L085_RaidPhaseCasAndGraceGuard.registerSession(522, newSess, 2L);

    long now = System.currentTimeMillis();
    AtomicInteger staleIgnored = new AtomicInteger();
    runConcurrent(THREADS, i -> {
      DisconnectGuardResult res = L085_RaidPhaseCasAndGraceGuard.onDisconnectWithSessionGuard(
          dao, 522, oldSess, 1L, now);
      if (!res.sessionMatched()
          && L085_RaidPhaseCasAndGraceGuard.REASON_STALE_SESSION_IGNORED.equals(res.reason())) {
        staleIgnored.incrementAndGet();
      }
    });
    int present = isMemberPresent(dao, raidSerial, 522) ? 1 : 0;
    check(staleIgnored.get() == THREADS && present == 1,
        "Case3 stale gen=1 disconnect must be ignored 32/32 and keep member present=1");
    check(L085_RaidPhaseCasAndGraceGuard.activeSession(522) != null
        && L085_RaidPhaseCasAndGraceGuard.activeSession(522).generation() == 2L,
        "Case3 active session must remain gen=2");

    // Matched gen=2 disconnect removes recruiting member cleanly
    DisconnectGuardResult matchedDc = L085_RaidPhaseCasAndGraceGuard.onDisconnectWithSessionGuard(
        dao, 522, newSess, 2L, now + 1_000L);
    check(matchedDc.sessionMatched() && matchedDc.removedRaids() == 1 && !isMemberPresent(dao, raidSerial, 522),
        "Case3 matched gen=2 disconnect must remove recruiting member");

    System.out.println("Case 3 (session generation guard on RECRUITING disconnect): PASS"
        + " [staleIgnored=" + staleIgnored.get() + "/32, reason=STALE_SESSION_IGNORED, present=" + present + "]");
  }

  private static void runCase4AntiInfiniteGraceRefresh(P12WaveStateDao dao) throws Exception {
    int raidSerial = setupInProgressRaid(dao, 531, 532, "Case4-NoRefresh", 2, WEEK_KEY);
    long baseNow = System.currentTimeMillis();
    AtomicInteger accepted = new AtomicInteger();
    AtomicInteger alreadyDelayed = new AtomicInteger();
    runConcurrent(THREADS, idx -> {
      DelayedLeaveResult res = L085_RaidPhaseCasAndGraceGuard.leaveRaidDelayedGuarded(
          dao, raidSerial, 532, baseNow + (idx * 1_000L));
      if (res.accepted()) {
        accepted.incrementAndGet();
      } else if (L085_RaidPhaseCasAndGraceGuard.REASON_ALREADY_DELAYED.equals(res.reason())) {
        alreadyDelayed.incrementAndGet();
      }
    });
    check(accepted.get() == 1 && alreadyDelayed.get() == THREADS - 1,
        "Case4 expected accepted=1 alreadyDelayed=31, got accepted="
            + accepted.get() + " alreadyDelayed=" + alreadyDelayed.get());
    long firstLogoutMs = readLogoutTimeMs(dao, raidSerial, 532);
    check(firstLogoutMs >= baseNow, "Case4 first logout_time_ms must be recorded");

    // Repeated sequential OP_LEAVE_RAID(isDelay=true) at +60s, +120s, +175s must not shift logout_time_ms
    long[] probeOffsets = {60_000L, 120_000L, 175_000L};
    for (long offset : probeOffsets) {
      DelayedLeaveResult repeat = L085_RaidPhaseCasAndGraceGuard.leaveRaidDelayedGuarded(
          dao, raidSerial, 532, firstLogoutMs + offset);
      check(!repeat.accepted()
          && L085_RaidPhaseCasAndGraceGuard.REASON_ALREADY_DELAYED.equals(repeat.reason())
          && repeat.logoutTimeMs() == firstLogoutMs,
          "Case4 repeated delayed leave must not refresh logout_time_ms");
    }
    long finalLogoutMs = readLogoutTimeMs(dao, raidSerial, 532);
    long deltaMs = finalLogoutMs - firstLogoutMs;
    check(deltaMs == 0L, "Case4 logout_time_ms deltaMs must be 0, got " + deltaMs);

    long expireAt = firstLogoutMs + L085_RaidPhaseCasAndGraceGuard.DEFAULT_DISCONNECT_GRACE_MS + 1L;
    int evicted = L085_RaidPhaseCasAndGraceGuard.evictExpiredDelayedMembersCompat(dao, raidSerial, expireAt);
    check(evicted == 1 && !isMemberPresent(dao, raidSerial, 532),
        "Case4 delayed member must be evicted once original 180s window expires");

    System.out.println("Case 4 (anti-infinite delayed-leave grace refresh): PASS"
        + " [accepted=1/32, deltaMs=" + deltaMs + ", evictedAfter180s=" + evicted + "]");
  }

  private static void runCase5AdjacentTerminalAndDualLockout(P12WaveStateDao dao) throws Exception {
    int raidSerial = setupReadyToClearRaid(dao, 541, 542, "Case5-Terminal", 100_000L, 100_000L, WEEK_KEY);
    long now = System.currentTimeMillis();
    RaidInstanceService.RaidClearOutcome cleared = L085_RaidPhaseCasAndGraceGuard.completeRaidClearCompat(
        dao, raidSerial, WEEK_KEY, 4_000L, 400L, "", now);
    check(cleared.grants().size() == 2 && "CLEARED".equals(readState(dao, raidSerial)),
        "Case5 raid must settle to CLEARED");

    // 32-thread concurrent leave & delayed-leave on CLEARED must preserve CLEARED state
    AtomicInteger lockedOut = new AtomicInteger();
    runConcurrent(THREADS, idx -> {
      int actor = (idx % 2 == 0) ? 541 : 542;
      if (idx < 16) {
        LeaveGuardResult res = L085_RaidPhaseCasAndGraceGuard.leaveRaidGuarded(dao, raidSerial, actor, now + 10L);
        if (!res.allowed()
            && L085_RaidPhaseCasAndGraceGuard.REASON_TERMINAL_STATE_LOCKED.equals(res.reason())) {
          lockedOut.incrementAndGet();
        }
      } else {
        DelayedLeaveResult res = L085_RaidPhaseCasAndGraceGuard.leaveRaidDelayedGuarded(dao, raidSerial, actor, now + 10L);
        if (!res.accepted()
            && L085_RaidPhaseCasAndGraceGuard.REASON_TERMINAL_STATE_LOCKED.equals(res.reason())) {
          lockedOut.incrementAndGet();
        }
      }
    });
    check(lockedOut.get() == THREADS && "CLEARED".equals(readState(dao, raidSerial))
        && countMembers(dao, raidSerial) == 2,
        "Case5 CLEARED terminal state and archived members must remain untouched");

    // Dual-write weekly CD mutual exclusion: both multiplayer and solo lock tables populated
    check(hasWeeklyLock(dao, 541, REGION_ID, WEEK_KEY) && hasSoloWeeklyLock(dao, 541, REGION_ID, WEEK_KEY),
        "Case5 dual-write must populate both raid_weekly_lockout and p9_solo_raid_weekly_lock for 541");
    check(hasWeeklyLock(dao, 542, REGION_ID, WEEK_KEY) && hasSoloWeeklyLock(dao, 542, REGION_ID, WEEK_KEY),
        "Case5 dual-write must populate both raid_weekly_lockout and p9_solo_raid_weekly_lock for 542");

    // Pre-existing solo weekly lock on 544 must block multiplayer reward eligibility
    int soloCheckRaid = setupReadyToClearRaid(dao, 543, 544, "Case5-SoloMutex", 100_000L, 100_000L, "2026-W52");
    insertSoloWeeklyLock(dao, 544, REGION_ID, "2026-W52", now / 1000L);
    RaidInstanceService.RaidClearOutcome mutexOut = L085_RaidPhaseCasAndGraceGuard.completeRaidClearCompat(
        dao, soloCheckRaid, "2026-W52", 2_000L, 200L, "", now + 50L);
    check(mutexOut.lockedOutMembers().contains(544) && mutexOut.grants().size() == 1
        && mutexOut.grants().get(0).characterId() == 543,
        "Case5 solo weekly lock must exclude 544 from multiplayer raid loot");

    System.out.println("Case 5 (CLEARED terminal lock & solo/multi dual-write CD mutex): PASS"
        + " [terminalLocked=" + lockedOut.get() + "/32, state=CLEARED, dualWriteMutex=OK]");
  }

  private static int setupInProgressRaid(
      P12WaveStateDao dao, int leaderId, int memberId, String title, int maxPhases, String weekKey) {
    int raidSerial = RaidInstanceService.createRaid(
        dao, leaderId, leaderId * 10L, "P" + leaderId, title, REGION_ID, maxPhases);
    check(raidSerial > 0, "createRaid failed for " + title);
    check(RaidInstanceService.joinRaid(dao, raidSerial, memberId, memberId * 10L, "P" + memberId, 2, weekKey),
        "joinRaid failed for " + title);
    check(RaidInstanceService.startRaid(dao, raidSerial, leaderId, weekKey),
        "startRaid failed for " + title);
    return raidSerial;
  }

  private static int setupReadyToClearRaid(
      P12WaveStateDao dao, int leaderId, int carryId, String title,
      long leaderDmg, long carryDmg, String weekKey) {
    int raidSerial = setupInProgressRaid(dao, leaderId, carryId, title, 2, weekKey);
    check(RaidInstanceService.recordMemberDamage(dao, raidSerial, leaderId, leaderDmg), "leader dmg failed");
    check(RaidInstanceService.recordMemberDamage(dao, raidSerial, carryId, carryDmg), "carry dmg failed");
    PhaseAdvanceResult adv = L085_RaidPhaseCasAndGraceGuard.advancePhaseStrict(dao, raidSerial, 1, "st-1", 10);
    check(adv.accepted() && adv.nextPhase() == 2, "advance to phase 2 failed for " + title);
    return raidSerial;
  }

  private static void seedCharacters(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT UNIQUE NOT NULL, "
          + "level INTEGER NOT NULL DEFAULT 70, gold INTEGER NOT NULL DEFAULT 0, "
          + "dia INTEGER NOT NULL DEFAULT 0)");
      int[] ids = {501, 502, 503, 504, 505, 506, 507, 508,
          511, 512, 513, 514, 515, 516, 517, 518,
          521, 522, 531, 532, 541, 542, 543, 544};
      for (int id : ids) {
        st.execute("INSERT INTO game_character(id,account_id,name,level,gold,dia) VALUES("
            + id + "," + (id * 10L) + ",'P" + id + "',70,0,0)");
      }
    }
  }

  private static void runConcurrent(int threads, IntTask task) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      CyclicBarrier barrier = new CyclicBarrier(threads);
      List<Future<?>> futures = new ArrayList<>(threads);
      for (int i = 0; i < threads; i++) {
        final int idx = i;
        futures.add(pool.submit(() -> {
          barrier.await();
          task.run(idx);
          return null;
        }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @FunctionalInterface
  private interface IntTask {
    void run(int idx) throws Exception;
  }

  private static int readPhase(P12WaveStateDao dao, int raidSerial) throws Exception {
    return queryInt(dao, "SELECT current_phase FROM raid_instance WHERE raid_serial=?", raidSerial);
  }

  private static String readState(P12WaveStateDao dao, int raidSerial) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement("SELECT state FROM raid_instance WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static int readMemberState(P12WaveStateDao dao, int raidSerial, int charId) throws Exception {
    return queryInt(dao, "SELECT member_state FROM raid_member WHERE raid_serial=? AND character_id=?",
        raidSerial, charId);
  }

  private static long readLogoutTimeMs(P12WaveStateDao dao, int raidSerial, int charId) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT logout_time_ms FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static boolean isMemberPresent(P12WaveStateDao dao, int raidSerial, int charId) throws Exception {
    return queryInt(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=? AND character_id=?",
        raidSerial, charId) > 0;
  }

  private static int countMembers(P12WaveStateDao dao, int raidSerial) throws Exception {
    return queryInt(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=?", raidSerial);
  }

  private static long[] readWallet(P12WaveStateDao dao, int charId) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold, dia FROM game_character WHERE id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new long[] {rs.getLong(1), rs.getLong(2)} : new long[] {-1L, -1L};
      }
    }
  }

  private static List<Integer> loadEligibleCompat(P12WaveStateDao dao, int raidSerial, long nowMs)
      throws Exception {
    try (Connection conn = dao.database().open()) {
      return L085_RaidPhaseCasAndGraceGuard.loadEligibleContributingMemberIdsCompat(conn, raidSerial, nowMs);
    }
  }

  private static boolean hasWeeklyLock(P12WaveStateDao dao, int charId, String region, String weekKey)
      throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT 1 FROM raid_weekly_lockout WHERE character_id=? AND region_id=? "
                + "AND week_key=? AND clear_count > 0")) {
      ps.setInt(1, charId);
      ps.setString(2, region);
      ps.setString(3, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasSoloWeeklyLock(P12WaveStateDao dao, int charId, String region, String weekKey)
      throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT 1 FROM p9_solo_raid_weekly_lock WHERE character_id=? AND region_id=? AND week_key=?")) {
      ps.setInt(1, charId);
      ps.setString(2, region);
      ps.setString(3, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void insertSoloWeeklyLock(
      P12WaveStateDao dao, int charId, String region, String weekKey, long nowSec) throws Exception {
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR IGNORE INTO p9_solo_raid_weekly_lock(character_id,region_id,week_key,cleared_at) "
              + "VALUES(?,?,?,?)")) {
        ps.setInt(1, charId);
        ps.setString(2, region);
        ps.setString(3, weekKey);
        ps.setLong(4, nowSec);
        ps.executeUpdate();
      }
      return null;
    });
  }

  private static int queryInt(P12WaveStateDao dao, String sql, int... params) throws Exception {
    try (Connection conn = dao.database().open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setInt(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
