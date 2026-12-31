// 【模块职责】验证 L071 队伍入本两阶段快照预检防线胶囊的频控、版本 CAS 原子性与慢 DB 并发锁竞争隔离。
// 【上游入口与下游输出】独立 main 入口驱动 L071_PartyEntrySnapshotGuard，断言多队并发邀请与查询不随慢 DB 线性阻塞。
// 【线程模型与不变量】多线程固定并发拓扑压测；阶段二预检必在全局锁外执行，其余队伍短锁延迟须远低于单次慢 DB 耗时。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后运行 java org.jfzr.redteam.fuzz.L071_PartyLockContentionTest 验证全部断言。

package org.jfzr.redteam.fuzz;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.redteam.guards.L071_PartyEntrySnapshotGuard;
import org.jfzr.redteam.guards.L071_PartyEntrySnapshotGuard.EntrySnapshot;
import org.jfzr.redteam.guards.L071_PartyEntrySnapshotGuard.PartyEntryState;
import org.jfzr.redteam.guards.L071_PartyEntrySnapshotGuard.Phase;
import org.jfzr.redteam.guards.L071_PartyEntrySnapshotGuard.PrereqOutcome;
import org.jfzr.redteam.guards.L071_PartyEntrySnapshotGuard.StartDecision;

public final class L071_PartyLockContentionTest {
  private static final long ONE_SEC_NS = TimeUnit.SECONDS.toNanos(1L);
  private static final long SLOW_DB_SLEEP_MS = 120L;
  private static final long MAX_ALLOWED_OTHER_PARTY_OP_MS = 60L;

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void testPhase1LeaderAuthAndRateLimit() {
    Object stateLock = new Object();
    AtomicLong clockNs = new AtomicLong(10L * ONE_SEC_NS);
    L071_PartyEntrySnapshotGuard guard =
        new L071_PartyEntrySnapshotGuard(ONE_SEC_NS, clockNs::get);

    Map<Integer, PartyEntryState> parties = new HashMap<>();
    PartyEntryState partyA =
        new PartyEntryState(1, 101, "Stage_A", 1001, 2, List.of(101, 102, 103));
    PartyEntryState partyB = new PartyEntryState(2, 201, "Stage_B", 1002, 1, List.of(201, 202));
    parties.put(1, partyA);
    parties.put(2, partyB);

    // Non-leader is rejected and must not consume the party's 1-second throttle window.
    StartDecision nonLeader =
        guard.startEnterWaiting(stateLock, parties::get, 1, 102, 0, (m, s) -> PrereqOutcome.allow());
    check(!nonLeader.allowed() && nonLeader.phase() == Phase.SNAPSHOT, "非队长必须在阶段一被拒绝");
    check(L071_PartyEntrySnapshotGuard.REASON_NOT_LEADER.equals(nonLeader.reason()),
        "非队长拒绝原因应为 LEADER_ONLY，实际=" + nonLeader.reason());

    // First leader call succeeds immediately.
    StartDecision firstOk =
        guard.startEnterWaiting(stateLock, parties::get, 1, 101, 1, (m, s) -> PrereqOutcome.allow());
    check(firstOk.allowed() && firstOk.phase() == Phase.COMMIT, "队长首次开启入本必须成功");
    synchronized (stateLock) {
      check(partyA.enterWaiting(), "提交后 enterWaiting 必须为 true");
      partyA.clearEnterWaiting();
    }

    // Retry at +500ms (< 1s) must be rate-limited.
    clockNs.addAndGet(TimeUnit.MILLISECONDS.toNanos(500L));
    StartDecision throttled =
        guard.startEnterWaiting(stateLock, parties::get, 1, 101, 1, (m, s) -> PrereqOutcome.allow());
    check(!throttled.allowed() && throttled.phase() == Phase.SNAPSHOT, "1 秒内重复开启必须被频控拦截");
    check(L071_PartyEntrySnapshotGuard.REASON_RATE_LIMITED.equals(throttled.reason()),
        "频控拒绝原因应为 START_ENTER_RATE_LIMITED，实际=" + throttled.reason());
    check(throttled.retryAfterMs() >= 400L && throttled.retryAfterMs() <= 501L,
        "retryAfterMs 应反映剩余冷却窗口，实际=" + throttled.retryAfterMs());

    // Another party (partyB) is unaffected by partyA's throttle.
    StartDecision partyBOk =
        guard.startEnterWaiting(stateLock, parties::get, 2, 201, 0, (m, s) -> PrereqOutcome.allow());
    check(partyBOk.allowed(), "其余队伍不得受队伍 A 频控影响");

    // Advance to +1000ms from first attempt -> partyA succeeds again.
    clockNs.addAndGet(TimeUnit.MILLISECONDS.toNanos(500L));
    StartDecision retryOk =
        guard.startEnterWaiting(stateLock, parties::get, 1, 101, 2, (m, s) -> PrereqOutcome.allow());
    check(retryOk.allowed(), "满 1 秒间隔后队长再次开启必须成功");
  }

  private static void testPhase2PrecheckRejectionAndLockFreeInvariant() {
    Object stateLock = new Object();
    L071_PartyEntrySnapshotGuard guard = new L071_PartyEntrySnapshotGuard();
    Map<Integer, PartyEntryState> parties = new HashMap<>();
    PartyEntryState party = new PartyEntryState(10, 301, "Stage_C", 1003, 3, List.of(301, 302, 303));
    parties.put(10, party);

    AtomicInteger checkedCount = new AtomicInteger();
    AtomicBoolean heldLockInPrecheck = new AtomicBoolean(false);
    StartDecision denied =
        guard.startEnterWaiting(
            stateLock,
            parties::get,
            10,
            301,
            0,
            (memberId, snap) -> {
              if (Thread.holdsLock(stateLock)) {
                heldLockInPrecheck.set(true);
              }
              checkedCount.incrementAndGet();
              if (memberId == 302) {
                return PrereqOutcome.deny(memberId, "INSUFFICIENT_FATIGUE");
              }
              return PrereqOutcome.allow();
            });

    check(!heldLockInPrecheck.get(), "阶段二 DB 预检期间绝不能持有全局 stateLock");
    check(!denied.allowed() && denied.phase() == Phase.PRECHECK, "成员预检失败必须在阶段二拒绝");
    check(denied.failedMemberCharId() == 302, "失败成员 ID 应为 302");
    check("INSUFFICIENT_FATIGUE".equals(denied.reason()), "应透传预检拒绝原因");
    check(checkedCount.get() == 2, "预检失败应短路停止后续成员查询，实际次数=" + checkedCount.get());
    synchronized (stateLock) {
      check(!party.enterWaiting(), "预检失败不得置 enterWaiting=true");
    }
  }

  private static void testPhase3CasRejectsStalePartyVersion() throws Exception {
    Object stateLock = new Object();
    L071_PartyEntrySnapshotGuard guard = new L071_PartyEntrySnapshotGuard();
    Map<Integer, PartyEntryState> parties = new HashMap<>();
    PartyEntryState party = new PartyEntryState(20, 401, "Stage_D", 1004, 2, List.of(401, 402));
    parties.put(20, party);

    CountDownLatch precheckEntered = new CountDownLatch(1);
    CountDownLatch mutationDone = new CountDownLatch(1);

    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<StartDecision> future =
          pool.submit(
              () ->
                  guard.startEnterWaiting(
                      stateLock,
                      parties::get,
                      20,
                      401,
                      0,
                      (memberId, snap) -> {
                        if (memberId == 401) {
                          precheckEntered.countDown();
                          awaitLatch(mutationDone, "mutationDone");
                        }
                        return PrereqOutcome.allow();
                      }));

      check(precheckEntered.await(3L, TimeUnit.SECONDS), "应进入阶段二锁外预检");
      synchronized (stateLock) {
        check(party.addMember(403), "锁外预检期间其余操作应可立即获取短锁并修改队伍成员");
      }
      mutationDone.countDown();

      StartDecision decision = future.get(3L, TimeUnit.SECONDS);
      check(!decision.allowed() && decision.phase() == Phase.COMMIT,
          "版本变化必须在阶段三 CAS 提交时拒绝");
      check(L071_PartyEntrySnapshotGuard.REASON_PARTY_VERSION_CHANGED.equals(decision.reason()),
          "版本冲突原因应为 PARTY_STATE_CHANGED，实际=" + decision.reason());
      synchronized (stateLock) {
        check(!party.enterWaiting(), "CAS 拒绝后 enterWaiting 必须保持 false");
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void testConcurrentSlowDbPrecheckDoesNotBlockOtherParties() throws Exception {
    Object stateLock = new Object();
    L071_PartyEntrySnapshotGuard guard = new L071_PartyEntrySnapshotGuard();
    int slowPartyCount = 4;
    int otherPartyCount = 8;
    Map<Integer, PartyEntryState> parties = buildContentionParties(slowPartyCount, otherPartyCount);

    CountDownLatch slowEntered = new CountDownLatch(slowPartyCount);
    AtomicBoolean heldLockDuringSlowDb = new AtomicBoolean(false);
    ExecutorService pool = Executors.newFixedThreadPool(slowPartyCount + otherPartyCount);
    try {
      List<Future<StartDecision>> slowFutures =
          submitSlowEntryTasks(
              pool, stateLock, guard, parties, slowPartyCount, slowEntered, heldLockDuringSlowDb);
      check(slowEntered.await(3L, TimeUnit.SECONDS), "4 支慢 DB 队伍应并发进入阶段二预检");

      long opsStartNs = System.nanoTime();
      long worstLatencyNs =
          awaitWorstLatencyNs(
              submitOtherPartyInviteAndQueryOps(pool, stateLock, parties, otherPartyCount));
      long allOtherOpsElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - opsStartNs);
      long worstLatencyMs = TimeUnit.NANOSECONDS.toMillis(worstLatencyNs);

      for (Future<StartDecision> slowFuture : slowFutures) {
        check(slowFuture.get(5L, TimeUnit.SECONDS).allowed(), "慢 DB 队伍预检通过后应成功提交入本等待");
      }
      check(!heldLockDuringSlowDb.get(), "慢 DB 预检全程不得持有全局 stateLock");
      check(
          worstLatencyMs < MAX_ALLOWED_OTHER_PARTY_OP_MS,
          "其余队伍邀请与查询最大延迟不得随全局锁线性阻塞: worstLatencyMs="
              + worstLatencyMs
              + ", singleSlowDbMs="
              + SLOW_DB_SLEEP_MS);
      check(
          allOtherOpsElapsedMs < SLOW_DB_SLEEP_MS * slowPartyCount,
          "其余队伍批量并发操作总耗时应远小于慢 DB 串行总和: elapsedMs=" + allOtherOpsElapsedMs);
    } finally {
      pool.shutdownNow();
    }
  }

  private static Map<Integer, PartyEntryState> buildContentionParties(
      int slowPartyCount, int otherPartyCount) {
    Map<Integer, PartyEntryState> parties = new HashMap<>();
    for (int i = 1; i <= slowPartyCount; i++) {
      int base = i * 100;
      parties.put(
          i, new PartyEntryState(i, base + 1, "RaidStage", 5000 + i, 3, List.of(base + 1, base + 2)));
    }
    for (int i = 1; i <= otherPartyCount; i++) {
      int serial = 100 + i;
      int leader = 10_000 + i * 10;
      parties.put(
          serial, new PartyEntryState(serial, leader, "TownStage", 6000 + i, 1, List.of(leader)));
    }
    return parties;
  }

  private static List<Future<StartDecision>> submitSlowEntryTasks(
      ExecutorService pool,
      Object stateLock,
      L071_PartyEntrySnapshotGuard guard,
      Map<Integer, PartyEntryState> parties,
      int slowPartyCount,
      CountDownLatch slowEntered,
      AtomicBoolean heldLockDuringSlowDb) {
    List<Future<StartDecision>> slowFutures = new ArrayList<>(slowPartyCount);
    for (int i = 1; i <= slowPartyCount; i++) {
      int serial = i;
      int leader = i * 100 + 1;
      slowFutures.add(
          pool.submit(
              () ->
                  guard.startEnterWaiting(
                      stateLock,
                      parties::get,
                      serial,
                      leader,
                      0,
                      (memberId, snap) ->
                          slowDbPrecheck(
                              stateLock, slowEntered, heldLockDuringSlowDb, memberId, snap))));
    }
    return slowFutures;
  }

  private static long awaitWorstLatencyNs(List<Future<Long>> latencyFutures) throws Exception {
    long worstLatencyNs = 0L;
    for (Future<Long> latencyFuture : latencyFutures) {
      worstLatencyNs = Math.max(worstLatencyNs, latencyFuture.get(5L, TimeUnit.SECONDS));
    }
    return worstLatencyNs;
  }

  private static PrereqOutcome slowDbPrecheck(
      Object stateLock,
      CountDownLatch slowEntered,
      AtomicBoolean heldLockFlag,
      int memberId,
      EntrySnapshot snapshot) {
    if (Thread.holdsLock(stateLock)) {
      heldLockFlag.set(true);
    }
    if (memberId == snapshot.leaderCharId()) {
      slowEntered.countDown();
      sleepUninterruptibly(SLOW_DB_SLEEP_MS);
    }
    return PrereqOutcome.allow();
  }

  private static List<Future<Long>> submitOtherPartyInviteAndQueryOps(
      ExecutorService pool,
      Object stateLock,
      Map<Integer, PartyEntryState> parties,
      int otherPartyCount) {
    List<Future<Long>> futures = new ArrayList<>(otherPartyCount);
    for (int i = 1; i <= otherPartyCount; i++) {
      int serial = 100 + i;
      int inviteeBase = 50_000 + i * 100;
      futures.add(
          pool.submit(() -> runInviteAndQueryBurst(stateLock, parties, serial, inviteeBase)));
    }
    return futures;
  }

  private static long runInviteAndQueryBurst(
      Object stateLock, Map<Integer, PartyEntryState> parties, int serial, int inviteeBase) {
    long maxOpNs = 0L;
    for (int op = 0; op < 40; op++) {
      long t0 = System.nanoTime();
      synchronized (stateLock) {
        PartyEntryState party = parties.get(serial);
        check(party != null && party.partySerial() == serial, "其他队伍查询必须命中");
        int guestId = inviteeBase + op;
        party.addMember(guestId);
        party.removeMember(guestId);
      }
      long elapsedNs = System.nanoTime() - t0;
      if (elapsedNs > maxOpNs) {
        maxOpNs = elapsedNs;
      }
    }
    return maxOpNs;
  }

  private static void testConcurrentEntryAndMutationRaceSafety() throws Exception {
    Object stateLock = new Object();
    L071_PartyEntrySnapshotGuard guard = new L071_PartyEntrySnapshotGuard(0L, System::nanoTime);
    Map<Integer, PartyEntryState> parties = new HashMap<>();
    int partyCount = 6;
    for (int i = 1; i <= partyCount; i++) {
      int leader = i * 1000 + 1;
      parties.put(i, new PartyEntryState(i, leader, "FuzzStage", 7000 + i, 1, List.of(leader)));
    }

    ExecutorService pool = Executors.newFixedThreadPool(8);
    AtomicInteger committedCount = new AtomicInteger();
    AtomicInteger versionConflictCount = new AtomicInteger();
    try {
      List<Future<?>> tasks = new ArrayList<>();
      for (int worker = 0; worker < 8; worker++) {
        int workerId = worker;
        tasks.add(
            pool.submit(
                () ->
                    runRaceWorker(
                        workerId, stateLock, guard, parties, partyCount, committedCount,
                        versionConflictCount)));
      }
      for (Future<?> task : tasks) {
        task.get(10L, TimeUnit.SECONDS);
      }
      check(committedCount.get() > 0, "并发模糊压测应产生有效入本提交");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void runRaceWorker(
      int workerId,
      Object stateLock,
      L071_PartyEntrySnapshotGuard guard,
      Map<Integer, PartyEntryState> parties,
      int partyCount,
      AtomicInteger committedCount,
      AtomicInteger versionConflictCount) {
    Random rng = new Random(0x071C0EL + workerId);
    for (int step = 0; step < 120; step++) {
      int serial = 1 + rng.nextInt(partyCount);
      int leader = serial * 1000 + 1;
      int mode = rng.nextInt(3);
      if (mode == 0) {
        executeRaceEntryStep(
            stateLock, guard, parties, serial, leader, committedCount, versionConflictCount);
      } else if (mode == 1) {
        toggleRaceMember(stateLock, parties, serial, serial * 1000 + 10 + rng.nextInt(3));
      } else {
        verifyRaceLeaderQuery(stateLock, parties, serial, leader);
      }
    }
  }

  private static void executeRaceEntryStep(
      Object stateLock,
      L071_PartyEntrySnapshotGuard guard,
      Map<Integer, PartyEntryState> parties,
      int serial,
      int leader,
      AtomicInteger committedCount,
      AtomicInteger versionConflictCount) {
    StartDecision res =
        guard.startEnterWaiting(
            stateLock,
            parties::get,
            serial,
            leader,
            0,
            (m, snap) -> {
              check(!Thread.holdsLock(stateLock), "竞态压测阶段二禁止持锁");
              return PrereqOutcome.allow();
            });
    if (res.allowed()) {
      committedCount.incrementAndGet();
      synchronized (stateLock) {
        parties.get(serial).clearEnterWaiting();
      }
    } else if (L071_PartyEntrySnapshotGuard.REASON_PARTY_VERSION_CHANGED.equals(res.reason())) {
      versionConflictCount.incrementAndGet();
    }
  }

  private static void toggleRaceMember(
      Object stateLock, Map<Integer, PartyEntryState> parties, int serial, int memberId) {
    synchronized (stateLock) {
      PartyEntryState party = parties.get(serial);
      if (!party.addMember(memberId)) {
        party.removeMember(memberId);
      }
    }
  }

  private static void verifyRaceLeaderQuery(
      Object stateLock, Map<Integer, PartyEntryState> parties, int serial, int leader) {
    synchronized (stateLock) {
      PartyEntryState party = parties.get(serial);
      check(party.leaderCharId() == leader, "查询应始终观测到一致的队长状态");
    }
  }

  private static void awaitLatch(CountDownLatch latch, String name) {
    try {
      if (!latch.await(3L, TimeUnit.SECONDS)) {
        throw new AssertionError("Timeout waiting for latch " + name);
      }
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted waiting for latch " + name, ex);
    }
  }

  private static void sleepUninterruptibly(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted during slow DB precheck simulation", ex);
    }
  }

  public static void main(String[] args) throws Exception {
    testPhase1LeaderAuthAndRateLimit();
    testPhase2PrecheckRejectionAndLockFreeInvariant();
    testPhase3CasRejectsStalePartyVersion();
    testConcurrentSlowDbPrecheckDoesNotBlockOtherParties();
    testConcurrentEntryAndMutationRaceSafety();
    System.out.println("PASS: L071_PartyLockContentionTest (two-phase snapshot guard & contention)");
  }
}
