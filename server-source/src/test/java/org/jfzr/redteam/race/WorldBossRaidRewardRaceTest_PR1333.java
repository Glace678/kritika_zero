// 【模块职责】以 32 线程 CyclicBarrier 实弹验证 L085 团本阶段 CAS、终态不可逆锁与断线 180s 宽限防御胶囊。
// 【上游入口与下游输出】独立命令行测试入口，在临时 SQLite 库中校验 DEFECT-6、DEFECT-7 Sub-A/Sub-B 修复断言。
// 【线程模型与不变量】32 线程并发压测下阶段推进与终局结算均严格仅 1 次成功，终态不可改写且宽限主力不丢奖。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿篡改断言掩盖并发退化；编译运行命令见 docs/redteam_audit/L085_exploit_dossier.md。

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
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.redteam.guards.L085_RaidPhaseAndLifecycleGuard;
import org.jfzr.redteam.guards.L085_RaidPhaseAndLifecycleGuard.DisconnectGuardResult;
import org.jfzr.redteam.guards.L085_RaidPhaseAndLifecycleGuard.LeaveGuardResult;
import org.jfzr.redteam.guards.L085_RaidPhaseAndLifecycleGuard.StageCompletionResult;

public final class WorldBossRaidRewardRaceTest_PR1333 {
  private static final int THREADS = 32;
  private static final String WEEK_KEY = "2026-W53";
  private static final String REGION_ID = "RAID_EP1_WORLD";

  private WorldBossRaidRewardRaceTest_PR1333() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l085-raid-race-");
    try {
      String dbPath = tmpDir.resolve("l085_race.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedCharacters(db);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        testDefect6PhaseReplayCas(dao);
        testDefect7SubATerminalStateLock(dao);
        testDefect7SubBDisconnectGraceAndStaleSession(dao);
      }
      System.out.println("PASS WorldBossRaidRewardRaceTest: DEFECT-6=OK DEFECT-7-SubA=OK DEFECT-7-SubB=OK");
    } finally {
      L085_RaidPhaseAndLifecycleGuard.clearSessions();
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void seedCharacters(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT UNIQUE NOT NULL, "
          + "level INTEGER NOT NULL DEFAULT 70, gold INTEGER NOT NULL DEFAULT 0, "
          + "dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_character(id,account_id,name,level,gold,dia) VALUES "
          + "(101,1001,'LeaderA',70,0,0),"
          + "(102,1002,'CarryA',70,0,0),"
          + "(201,2001,'LeaderB',70,0,0),"
          + "(202,2002,'CarryB',70,0,0),"
          + "(301,3001,'LeaderC',70,0,0),"
          + "(302,3002,'CarryC',70,0,0)");
    }
  }

  private static void testDefect6PhaseReplayCas(P12WaveStateDao dao) throws Exception {
    int raidSerial = RaidInstanceService.createRaid(
        dao, 101, 1001L, "LeaderA", "L085-Phase-CAS", REGION_ID, 4);
    check(raidSerial > 0, "DEFECT-6 createRaid failed");
    check(RaidInstanceService.joinRaid(dao, raidSerial, 102, 1002L, "CarryA", 2, WEEK_KEY),
        "DEFECT-6 joinRaid failed");
    check(RaidInstanceService.startRaid(dao, raidSerial, 101, WEEK_KEY),
        "DEFECT-6 startRaid failed");
    check(RaidInstanceService.recordMemberDamage(dao, raidSerial, 101, 50_000L),
        "DEFECT-6 record leader damage failed");
    check(RaidInstanceService.recordMemberDamage(dao, raidSerial, 102, 120_000L),
        "DEFECT-6 record carry damage failed");

    AtomicInteger ok = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    AtomicInteger err = new AtomicInteger();
    runConcurrent(THREADS, idx -> {
      try {
        StageCompletionResult res = L085_RaidPhaseAndLifecycleGuard.completeCurrentStageGuarded(
            dao, raidSerial, 1, "stage-1", 10);
        if (res.accepted()) {
          ok.incrementAndGet();
        } else {
          rejected.incrementAndGet();
        }
      } catch (Throwable t) {
        err.incrementAndGet();
      }
    });

    check(ok.get() == 1, "DEFECT-6 expected ok=1, got " + ok.get());
    check(rejected.get() == 31, "DEFECT-6 expected rejected=31, got " + rejected.get());
    check(err.get() == 0, "DEFECT-6 expected err=0, got " + err.get());

    int[] phaseAndProgress = readPhaseAndProgress(dao, raidSerial);
    check(phaseAndProgress[0] == 2, "DEFECT-6 expected current_phase=2, got " + phaseAndProgress[0]);
    check(phaseAndProgress[1] == 10, "DEFECT-6 expected progress_point=10, got " + phaseAndProgress[1]);

    boolean prematureRejected = false;
    try {
      L085_RaidPhaseAndLifecycleGuard.completeRaidClearGuarded(
          dao, raidSerial, WEEK_KEY, 10_000L, 0L, "", System.currentTimeMillis());
    } catch (BusinessRejectionException expected) {
      prematureRejected = true;
    }
    check(prematureRejected, "DEFECT-6 premature clear must be rejected at phase 2/4");

    // Verify sequential phases 2 -> 3 -> 4 and final phase-4 replay dedup.
    check(L085_RaidPhaseAndLifecycleGuard.completeCurrentStageGuarded(
        dao, raidSerial, 2, "stage-2", 10).accepted(), "phase 2 should advance");
    check(L085_RaidPhaseAndLifecycleGuard.completeCurrentStageGuarded(
        dao, raidSerial, 3, "stage-3", 10).accepted(), "phase 3 should advance");
    check(L085_RaidPhaseAndLifecycleGuard.completeCurrentStageGuarded(
        dao, raidSerial, 4, "stage-4", 10).accepted(), "phase 4 first completion should succeed");
    StageCompletionResult phase4Replay = L085_RaidPhaseAndLifecycleGuard.completeCurrentStageGuarded(
        dao, raidSerial, 4, "stage-4", 10);
    check(!phase4Replay.accepted(), "phase 4 replay must be rejected by dedup table");
    int[] finalPP = readPhaseAndProgress(dao, raidSerial);
    check(finalPP[0] == 4 && finalPP[1] == 40,
        "expected phase=4, progress=40, got " + finalPP[0] + "/" + finalPP[1]);
    System.out.println("  [DEFECT-6] PASS: ok=1 rejected=31 err=0 phase=2/4 progress=10 prematureClear=REJECTED");
  }

  private static void testDefect7SubATerminalStateLock(P12WaveStateDao dao) throws Exception {
    int raidSerial = RaidInstanceService.createRaid(
        dao, 201, 2001L, "LeaderB", "L085-Terminal-Lock", REGION_ID, 2);
    check(raidSerial > 0, "DEFECT-7 Sub-A createRaid failed");
    check(RaidInstanceService.joinRaid(dao, raidSerial, 202, 2002L, "CarryB", 2, WEEK_KEY),
        "DEFECT-7 Sub-A joinRaid failed");
    check(RaidInstanceService.startRaid(dao, raidSerial, 201, WEEK_KEY),
        "DEFECT-7 Sub-A startRaid failed");
    check(RaidInstanceService.recordMemberDamage(dao, raidSerial, 201, 30_000L),
        "DEFECT-7 Sub-A leader damage failed");
    check(RaidInstanceService.recordMemberDamage(dao, raidSerial, 202, 90_000L),
        "DEFECT-7 Sub-A carry damage failed");
    check(L085_RaidPhaseAndLifecycleGuard.completeCurrentStageGuarded(
        dao, raidSerial, 1, "stage-b1", 10).accepted(), "Sub-A phase 1 advance failed");
    check(L085_RaidPhaseAndLifecycleGuard.completeCurrentStageGuarded(
        dao, raidSerial, 2, "stage-b2", 10).accepted(), "Sub-A phase 2 advance failed");

    long now = System.currentTimeMillis();
    RaidInstanceService.RaidClearOutcome cleared =
        L085_RaidPhaseAndLifecycleGuard.completeRaidClearGuarded(
            dao, raidSerial, WEEK_KEY, 8_000L, 0L, "", now);
    check(cleared.grants().size() == 2, "DEFECT-7 Sub-A clear should grant 2 members");
    check("CLEARED".equals(readRaidState(dao, raidSerial)), "DEFECT-7 Sub-A raid must be CLEARED");

    AtomicInteger rejected = new AtomicInteger();
    AtomicInteger allowed = new AtomicInteger();
    runConcurrent(THREADS, idx -> {
      int actor = (idx % 2 == 0) ? 201 : 202;
      LeaveGuardResult res =
          L085_RaidPhaseAndLifecycleGuard.leaveRaidGuarded(dao, raidSerial, actor, now + 100L);
      if (!res.allowed()
          && L085_RaidPhaseAndLifecycleGuard.REASON_TERMINAL_STATE_LOCKED.equals(res.reason())
          && "CLEARED".equals(res.stateAfter())) {
        rejected.incrementAndGet();
      } else {
        allowed.incrementAndGet();
      }
    });

    check(rejected.get() == THREADS && allowed.get() == 0,
        "DEFECT-7 Sub-A all 32 leave attempts must be locked, got rejected=" + rejected.get());
    String stateAfter = readRaidState(dao, raidSerial);
    check("CLEARED".equals(stateAfter),
        "DEFECT-7 Sub-A stateAfter must remain CLEARED, got " + stateAfter);
    check(countMembers(dao, raidSerial) == 2,
        "DEFECT-7 Sub-A archived members must remain intact");

    // Also verify DISBANDED terminal state rejects leaveRaidGuarded.
    int disbandedRaid = RaidInstanceService.createRaid(
        dao, 201, 2001L, "LeaderB", "L085-Disband-Lock", "RAID_EP2_WORLD", 2);
    check(disbandedRaid > 0, "DEFECT-7 Sub-A disbanded raid create failed");
    LeaveGuardResult firstLeave =
        L085_RaidPhaseAndLifecycleGuard.leaveRaidGuarded(dao, disbandedRaid, 201, now + 200L);
    check(firstLeave.allowed() && "DISBANDED".equals(firstLeave.stateAfter()),
        "DEFECT-7 Sub-A recruiting sole-member leave should transition to DISBANDED");
    LeaveGuardResult afterDisband =
        L085_RaidPhaseAndLifecycleGuard.leaveRaidGuarded(dao, disbandedRaid, 201, now + 300L);
    check(!afterDisband.allowed()
            && L085_RaidPhaseAndLifecycleGuard.REASON_TERMINAL_STATE_LOCKED.equals(afterDisband.reason())
            && "DISBANDED".equals(afterDisband.stateAfter()),
        "DEFECT-7 Sub-A leave on DISBANDED raid must be rejected with TERMINAL_STATE_LOCKED");
    System.out.println("  [DEFECT-7 Sub-A] PASS: 32/32 leaveRaidGuarded rejected (TERMINAL_STATE_LOCKED), stateAfter=CLEARED, DISBANDED=LOCKED");
  }

  private static void testDefect7SubBDisconnectGraceAndStaleSession(P12WaveStateDao dao)
      throws Exception {
    L085_RaidPhaseAndLifecycleGuard.clearSessions();
    int raidSerial = RaidInstanceService.createRaid(
        dao, 301, 3001L, "LeaderC", "L085-Disconnect-Grace", REGION_ID, 2);
    check(raidSerial > 0, "DEFECT-7 Sub-B createRaid failed");
    check(RaidInstanceService.joinRaid(dao, raidSerial, 302, 3002L, "CarryC", 2, WEEK_KEY),
        "DEFECT-7 Sub-B joinRaid failed");
    check(RaidInstanceService.startRaid(dao, raidSerial, 301, WEEK_KEY),
        "DEFECT-7 Sub-B startRaid failed");
    check(RaidInstanceService.recordMemberDamage(dao, raidSerial, 301, 40_000L),
        "DEFECT-7 Sub-B leader damage failed");
    check(RaidInstanceService.recordMemberDamage(dao, raidSerial, 302, 200_000L),
        "DEFECT-7 Sub-B carry damage failed");
    check(L085_RaidPhaseAndLifecycleGuard.completeCurrentStageGuarded(
        dao, raidSerial, 1, "stage-c1", 10).accepted(), "Sub-B phase 1 advance failed");
    check(L085_RaidPhaseAndLifecycleGuard.completeCurrentStageGuarded(
        dao, raidSerial, 2, "stage-c2", 10).accepted(), "Sub-B phase 2 advance failed");

    // 1. Verify stale session generation cannot evict or mark delayed a reconnected newer session.
    Object oldSession = new Object();
    Object newSession = new Object();
    L085_RaidPhaseAndLifecycleGuard.registerSession(302, oldSession, 1L);
    L085_RaidPhaseAndLifecycleGuard.registerSession(302, newSession, 2L);
    long baseNow = System.currentTimeMillis();
    DisconnectGuardResult staleRes = L085_RaidPhaseAndLifecycleGuard.onDisconnectGuarded(
        dao, 302, oldSession, 1L, baseNow);
    check(!staleRes.sessionMatched() && "STALE_SESSION_IGNORED".equals(staleRes.reason()),
        "DEFECT-7 Sub-B stale session disconnect must be ignored");
    check(L085_RaidPhaseAndLifecycleGuard.activeSession(302) != null
        && L085_RaidPhaseAndLifecycleGuard.activeSession(302).generation() == 2L,
        "DEFECT-7 Sub-B active reconnected session must remain registered");
    check(readMemberState(dao, raidSerial, 302) == 1,
        "DEFECT-7 Sub-B stale disconnect must not mutate member_state");

    // 2. Interleave 1 active disconnect thread (carry) + 31 concurrent settlement threads.
    AtomicInteger settleOk = new AtomicInteger();
    AtomicInteger settleRejected = new AtomicInteger();
    AtomicInteger unexpectedErr = new AtomicInteger();
    DisconnectGuardResult[] disconnectOut = new DisconnectGuardResult[1];

    runConcurrent(THREADS, idx -> {
      try {
        if (idx == 0) {
          disconnectOut[0] = L085_RaidPhaseAndLifecycleGuard.onDisconnectGuarded(
              dao, 302, newSession, 2L, baseNow + 1_000L);
        } else {
          L085_RaidPhaseAndLifecycleGuard.completeRaidClearGuarded(
              dao, raidSerial, WEEK_KEY, 10_000L, 0L, "", baseNow + 5_000L);
          settleOk.incrementAndGet();
        }
      } catch (BusinessRejectionException expected) {
        settleRejected.incrementAndGet();
      } catch (Throwable t) {
        unexpectedErr.incrementAndGet();
      }
    });

    check(unexpectedErr.get() == 0, "DEFECT-7 Sub-B unexpected error count=" + unexpectedErr.get());
    check(settleOk.get() == 1, "DEFECT-7 Sub-B expected settleOk=1, got " + settleOk.get());
    check(settleRejected.get() == 30,
        "DEFECT-7 Sub-B expected settleRejected=30, got " + settleRejected.get());
    check(disconnectOut[0] != null && disconnectOut[0].sessionMatched(),
        "DEFECT-7 Sub-B active session disconnect must match");
    check(countMembers(dao, raidSerial) == 2,
        "DEFECT-7 Sub-B carry member must not be hard-deleted");

    long leaderGold = readCharacterGold(dao, 301);
    long carryGold = readCharacterGold(dao, 302);
    check(leaderGold == 5_000L, "DEFECT-7 Sub-B expected leaderGold=5000, got " + leaderGold);
    check(carryGold == 5_000L, "DEFECT-7 Sub-B expected carryGold=5000, got " + carryGold);

    // 3. Verify explicit grace-window boundary (> 180s excluded and evictable).
    int graceRaid = RaidInstanceService.createRaid(
        dao, 301, 3001L, "LeaderC", "L085-Grace-Expiry", "RAID_EP2_WORLD", 1);
    check(graceRaid > 0, "grace expiry raid create failed");
    check(RaidInstanceService.joinRaid(dao, graceRaid, 302, 3002L, "CarryC", 2, WEEK_KEY),
        "grace expiry raid join failed");
    check(RaidInstanceService.startRaid(dao, graceRaid, 301, WEEK_KEY),
        "grace expiry raid start failed");
    check(RaidInstanceService.recordMemberDamage(dao, graceRaid, 302, 50_000L),
        "grace expiry damage failed");
    Object graceSession = new Object();
    L085_RaidPhaseAndLifecycleGuard.registerSession(302, graceSession, 3L);
    DisconnectGuardResult dcGrace = L085_RaidPhaseAndLifecycleGuard.onDisconnectGuarded(
        dao, 302, graceSession, 3L, baseNow);
    check(dcGrace.sessionMatched() && dcGrace.delayedRaids() == 1 && dcGrace.removedRaids() == 0,
        "IN_PROGRESS disconnect must mark delayed instead of removing");
    check(readMemberState(dao, graceRaid, 302) == 2, "member_state must be 2 (delayed)");
    try (Connection conn = dao.database().open()) {
      List<Integer> withinGrace = L085_RaidPhaseAndLifecycleGuard.loadEligibleContributingMemberIds(
          conn, graceRaid, baseNow + L085_RaidPhaseAndLifecycleGuard.DEFAULT_DISCONNECT_GRACE_MS);
      check(withinGrace.contains(302), "member at 180s boundary must remain eligible");
      List<Integer> pastGrace = L085_RaidPhaseAndLifecycleGuard.loadEligibleContributingMemberIds(
          conn, graceRaid, baseNow + L085_RaidPhaseAndLifecycleGuard.DEFAULT_DISCONNECT_GRACE_MS + 1L);
      check(!pastGrace.contains(302), "member past 180s grace must be excluded");
    }
    int evicted = L085_RaidPhaseAndLifecycleGuard.evictExpiredDelayedMembers(
        dao, graceRaid, baseNow + L085_RaidPhaseAndLifecycleGuard.DEFAULT_DISCONNECT_GRACE_MS + 1L);
    check(evicted == 1, "expired delayed member should be evicted after 180s");
    System.out.println("  [DEFECT-7 Sub-B] PASS: settleOk=1 leaderGold=5000 carryGold=5000 staleSession=IGNORED grace180s=OK");
  }

  private interface IndexedTask {
    void run(int index) throws Exception;
  }

  private static void runConcurrent(int threads, IndexedTask task) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(threads);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    List<Future<?>> futures = new ArrayList<>(threads);
    try {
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

  private static int[] readPhaseAndProgress(P12WaveStateDao dao, int raidSerial) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT current_phase, progress_point FROM raid_instance WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "raid row missing: " + raidSerial);
        return new int[] {rs.getInt(1), rs.getInt(2)};
      }
    }
  }

  private static String readRaidState(P12WaveStateDao dao, int raidSerial) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT state FROM raid_instance WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "raid row missing: " + raidSerial);
        return rs.getString(1);
      }
    }
  }

  private static int countMembers(P12WaveStateDao dao, int raidSerial) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM raid_member WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readMemberState(P12WaveStateDao dao, int raidSerial, int characterId)
      throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT member_state FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static long readCharacterGold(P12WaveStateDao dao, int characterId) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character missing: " + characterId);
        return rs.getLong(1);
      }
    }
  }
}
