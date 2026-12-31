// 【模块职责】高并发红队回归测试：验证 L084_EventLimitTxnGuard 在主城 32 线程齐射幂等复用、0 额度直连拒绝与跨日/跨周刷新不变量。
// 【上游入口与下游输出】独立 main 入口在隔离临时 SQLite 库中压测 L084_EventLimitTxnGuard 与 StageEntryResourceTxn。
// 【线程模型与不变量】32 线程通过 CountDownLatch 齐发，验证 dailyUsed==1、active==1、expired==0，且 0 额度直连进本事务必回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L084_EventLimitTxnGuard 或 StageEventLimitStore 后运行本测试，严禁触碰玩家存档。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.redteam.guards.L084_EventLimitTxnGuard;
import org.jfzr.redteam.guards.L084_EventLimitTxnGuard.EntryVerifyOutcome;
import org.jfzr.redteam.guards.L084_EventLimitTxnGuard.EntryVerifyStatus;
import org.jfzr.redteam.guards.L084_EventLimitTxnGuard.ReserveOutcome;
import org.jfzr.redteam.guards.L084_EventLimitTxnGuard.ReserveStatus;
import org.jfzr.session.Session;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageEntryResourceTxn;

public final class StageEntryClearLootRaceTest_PR1297 {
  private static final int THREADS = 32;
  private static final String TOWN_STAGE = "Village_01";
  private static final String EVENT_STAGE = "Event_L084_Vault";
  private static final String NORMAL_STAGE = "Normal_Dungeon_01";
  private static int assertions;

  private StageEntryClearLootRaceTest_PR1297() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("StageEntryClearLootRaceTest failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l084-event-limit-race-");
    Path dbPath = tempDir.resolve("l084_race.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedFixture(db, dao);

      testTown32Thread0x81A0BurstIdempotent(db, dao);
      testDirectEntryRejectedAfterZeroQuota(db, dao);
      test32ThreadMultiAltDirectEntryRespectsLimit(db, dao);
      testActiveTicketReusedInEntryTxnNoDoubleCharge(db, dao);
      testCrossDayAndCrossWeekRefresh(db, dao);
      testNormalStageWithoutRuleFastBypass(db);

      System.out.println(
          "STAGE_ENTRY_CLEAR_LOOT_RACE_TEST OK (assertions=" + assertions + ")");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void seedFixture(Database db, P12WaveStateDao dao) throws SQLException {
    dao.runAtomic(
        true,
        conn -> {
          StageEventLimitStore.ensureSchema(conn);
          return null;
        });
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_dungeon_entry ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, "
              + "origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at TEXT)");
      st.executeUpdate("INSERT OR REPLACE INTO account(id, login) VALUES(1001, 'l084_acct_1001')");
      st.executeUpdate("INSERT OR REPLACE INTO account(id, login) VALUES(2001, 'l084_acct_2001')");
      st.executeUpdate("INSERT OR REPLACE INTO account(id, login) VALUES(3001, 'l084_acct_3001')");
      // Account 1001: primary hero 101 + alts 102..135
      for (int charId = 101; charId <= 135; charId++) {
        int slot = charId - 101;
        st.executeUpdate(
            "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, level) VALUES("
                + charId + ", 1001, " + slot + ", 'Hero" + charId + "', 70)");
      }
      // Account 2001: hero 201 for isolated tests
      st.executeUpdate(
          "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, level) "
              + "VALUES(201, 2001, 0, 'Hero201', 70)");
      // Account 3001: hero 301 for cross-day/cross-week tests
      st.executeUpdate(
          "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, level) "
              + "VALUES(301, 3001, 0, 'Hero301', 70)");
    }
    StageEventLimitStore.configureStageLimitRule(dao, EVENT_STAGE, 2, 3, true, 10);
  }

  /**
   * 32-thread town burst simulating 0x81A0 replay while session.currentStage() remains Village_01.
   * Must consume exactly 1 quota, leave active==1 and expired==0.
   */
  private static void testTown32Thread0x81A0BurstIdempotent(Database db, P12WaveStateDao dao)
      throws Exception {
    Instant now = Instant.parse("2026-04-01T04:00:00Z"); // 2026-04-01 12:00 CST (Wednesday)
    Session townSession = makeTownSession(201, 2001L);

    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CountDownLatch ready = new CountDownLatch(THREADS);
    CountDownLatch fire = new CountDownLatch(1);
    List<Future<ReserveOutcome>> futures = new ArrayList<>(THREADS);
    try {
      for (int i = 0; i < THREADS; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  check(fire.await(10, TimeUnit.SECONDS), "town burst latch timeout");
                  return L084_EventLimitTxnGuard.checkAndReserveEventQuota(
                      dao, 201, townSession, EVENT_STAGE, now);
                }));
      }
      check(ready.await(10, TimeUnit.SECONDS), "all 32 threads ready");
      fire.countDown();

      int allowedCount = 0;
      int reservedCount = 0;
      int reusedCount = 0;
      for (Future<ReserveOutcome> future : futures) {
        ReserveOutcome outcome = future.get(15, TimeUnit.SECONDS);
        if (outcome.allowed()) {
          allowedCount++;
        }
        if (outcome.status() == ReserveStatus.RESERVED) {
          reservedCount++;
        } else if (outcome.status() == ReserveStatus.REUSED_ACTIVE_TICKET) {
          reusedCount++;
        }
      }
      check(allowedCount == THREADS, "all 32 town 0x81A0 replays allowed, got=" + allowedCount);
      check(reservedCount == 1, "exactly 1 thread reserved quota, got=" + reservedCount);
      check(reusedCount == THREADS - 1, "31 threads reused ACTIVE ticket, got=" + reusedCount);
    } finally {
      pool.shutdownNow();
    }

    StageEventLimitStore.AccountStageLimitSnapshot snap =
        StageEventLimitStore.listAccountLimits(dao, 2001L, now);
    int dailyUsed = snap.dailyUsed().getOrDefault(EVENT_STAGE, 0);
    int weeklyUsed = snap.weeklyUsed().getOrDefault(EVENT_STAGE, 0);
    int activeRows = countSessionsByState(db, 201, "ACTIVE");
    int expiredRows = countSessionsByState(db, 201, "EXPIRED");

    check(dailyUsed == 1, "32-thread town burst must consume dailyUsed==1, got=" + dailyUsed);
    check(weeklyUsed == 1, "32-thread town burst must consume weeklyUsed==1, got=" + weeklyUsed);
    check(activeRows == 1, "32-thread town burst must keep active==1, got=" + activeRows);
    check(expiredRows == 0, "32-thread town burst must have expired==0, got=" + expiredRows);
  }

  /**
   * Once quota reaches 0 (dailyUsed==2/2) and no ACTIVE ticket remains, direct StageEntryResourceTxn
   * (0xD20F) must be rejected and rolled back without deducting fatigue or recording entry.
   */
  private static void testDirectEntryRejectedAfterZeroQuota(Database db, P12WaveStateDao dao)
      throws Exception {
    Instant now = Instant.parse("2026-04-01T04:05:00Z");
    LocalDate day = DailyGrants.businessDay(now);
    Session townSession = makeTownSession(201, 2001L);

    // End run #1 session, then consume run #2 and end it so dailyUsed == 2/2 and active == 0.
    markSessionEnded(db, 201, now.toEpochMilli());
    ReserveOutcome second =
        L084_EventLimitTxnGuard.checkAndReserveEventQuota(dao, 201, townSession, EVENT_STAGE, now);
    check(second.allowed() && second.status() == ReserveStatus.RESERVED, "2nd reservation allowed");
    check(second.dailyUsed() == 2, "dailyUsed==2 after 2nd reservation");
    markSessionEnded(db, 201, now.toEpochMilli() + 6_000L);

    // 3rd 0x81A0 must be rejected.
    ReserveOutcome third =
        L084_EventLimitTxnGuard.checkAndReserveEventQuota(dao, 201, townSession, EVENT_STAGE, now);
    check(!third.allowed() && third.status() == ReserveStatus.REJECTED_DAILY_LIMIT,
        "3rd 0x81A0 rejected by daily limit");

    // Direct 0xD20F StageEntryResourceTxn must be rejected and rolled back!
    int entryRowsBefore = countDungeonEntries(db, 201, EVENT_STAGE);
    StageEntryResourceTxn.Request req = buildDirectEntryRequest(201L, EVENT_STAGE, day);
    boolean rejected = false;
    try {
      StageEntryResourceTxn.execute(
          db,
          null,
          req,
          (conn, entryRecorded) -> {
            L084_EventLimitTxnGuard.verifyOrThrow(conn, 2001L, 201L, EVENT_STAGE, now);
            StageEntryResourceTxn.recordEntryInTxn(conn, req);
          });
    } catch (SQLException expected) {
      rejected = true;
    }
    check(rejected, "direct StageEntryResourceTxn must be rejected after 0 quota");
    int entryRowsAfter = countDungeonEntries(db, 201, EVENT_STAGE);
    check(entryRowsAfter == entryRowsBefore,
        "rolled back entry txn must not insert character_dungeon_entry");

    StageEventLimitStore.AccountStageLimitSnapshot snap =
        StageEventLimitStore.listAccountLimits(dao, 2001L, now);
    check(snap.dailyUsed().getOrDefault(EVENT_STAGE, 0) == 2,
        "dailyUsed must remain 2 after rejected direct entry");
  }

  /**
   * 32 distinct alts on the same account (1001) racing direct 0xD20F StageEntryResourceTxn against
   * dailyLimit=2 must allow at most 2 entries and reject 30.
   */
  private static void test32ThreadMultiAltDirectEntryRespectsLimit(
      Database db, P12WaveStateDao dao) throws Exception {
    Instant now = Instant.parse("2026-04-01T05:00:00Z");
    LocalDate day = DailyGrants.businessDay(now);

    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CountDownLatch ready = new CountDownLatch(THREADS);
    CountDownLatch fire = new CountDownLatch(1);
    AtomicInteger succeeded = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(THREADS);
    try {
      for (int i = 0; i < THREADS; i++) {
        final int charId = 101 + i;
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  try {
                    check(fire.await(10, TimeUnit.SECONDS), "multi-alt latch timeout");
                    StageEntryResourceTxn.Request req =
                        buildDirectEntryRequest(charId, EVENT_STAGE, day);
                    StageEntryResourceTxn.execute(
                        db,
                        null,
                        req,
                        (conn, entryRecorded) -> {
                          L084_EventLimitTxnGuard.verifyOrThrow(
                              conn, 1001L, charId, EVENT_STAGE, now);
                          StageEntryResourceTxn.recordEntryInTxn(conn, req);
                        });
                    succeeded.incrementAndGet();
                  } catch (SQLException expected) {
                    rejected.incrementAndGet();
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                  }
                }));
      }
      check(ready.await(10, TimeUnit.SECONDS), "all 32 alt threads ready");
      fire.countDown();
      for (Future<?> future : futures) {
        future.get(20, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    check(succeeded.get() == 2, "only 2 of 32 racing alts may enter, got=" + succeeded.get());
    check(rejected.get() == THREADS - 2, "30 racing alts must be rejected, got=" + rejected.get());
    StageEventLimitStore.AccountStageLimitSnapshot snap =
        StageEventLimitStore.listAccountLimits(dao, 1001L, now);
    check(snap.dailyUsed().getOrDefault(EVENT_STAGE, 0) == 2,
        "account 1001 dailyUsed must equal 2");
  }

  /**
   * Reserving via 0x81A0 followed by entering via StageEntryResourceTxn must authorize using the
   * ACTIVE ticket without double-charging daily/weekly quota.
   */
  private static void testActiveTicketReusedInEntryTxnNoDoubleCharge(
      Database db, P12WaveStateDao dao) throws Exception {
    Instant now = Instant.parse("2026-04-01T06:00:00Z");
    LocalDate day = DailyGrants.businessDay(now);
    Session townSession = makeTownSession(301, 3001L);

    ReserveOutcome reserved =
        L084_EventLimitTxnGuard.checkAndReserveEventQuota(dao, 301, townSession, EVENT_STAGE, now);
    check(reserved.allowed() && reserved.dailyUsed() == 1, "initial reservation dailyUsed==1");

    StageEntryResourceTxn.Request req = buildDirectEntryRequest(301L, EVENT_STAGE, day);
    EntryVerifyOutcome[] verifyHolder = new EntryVerifyOutcome[1];
    StageEntryResourceTxn.Outcome out =
        StageEntryResourceTxn.execute(
            db,
            null,
            req,
            (conn, entryRecorded) -> {
              verifyHolder[0] =
                  L084_EventLimitTxnGuard.verifyOrThrow(conn, 3001L, 301L, EVENT_STAGE, now);
              StageEntryResourceTxn.recordEntryInTxn(conn, req);
            });
    check(out != null, "entry txn with ACTIVE ticket must succeed");
    check(
        verifyHolder[0] != null
            && verifyHolder[0].status() == EntryVerifyStatus.AUTHORIZED_ACTIVE_TICKET
            && verifyHolder[0].usedActiveTicket(),
        "entry txn must authorize via AUTHORIZED_ACTIVE_TICKET");

    StageEventLimitStore.AccountStageLimitSnapshot snap =
        StageEventLimitStore.listAccountLimits(dao, 3001L, now);
    check(snap.dailyUsed().getOrDefault(EVENT_STAGE, 0) == 1,
        "entry with ACTIVE ticket must not double-charge dailyUsed");
  }

  /**
   * Verifies 06:00 Asia/Shanghai daily reset (non-Thursday keeps weekly usage) and Thursday 06:00
   * Asia/Shanghai weekly reset without modifying DailyTimer.java.
   */
  private static void testCrossDayAndCrossWeekRefresh(Database db, P12WaveStateDao dao)
      throws Exception {
    Session townSession = makeTownSession(301, 3001L);
    // 2026-03-31 21:55 UTC = 2026-04-01 05:55 CST -> businessDay=2026-03-31, week=2026-03-26
    Instant beforeDayCut = Instant.parse("2026-03-31T21:55:00Z");
    markSessionEnded(db, 301, beforeDayCut.toEpochMilli() - 10_000L);
    ReserveOutcome r1 =
        L084_EventLimitTxnGuard.checkAndReserveEventQuota(
            dao, 301, townSession, EVENT_STAGE, beforeDayCut);
    check(r1.allowed() && r1.dailyUsed() == 1, "before day cut run 1");
    markSessionEnded(db, 301, beforeDayCut.toEpochMilli() + 1_000L);
    ReserveOutcome r2 =
        L084_EventLimitTxnGuard.checkAndReserveEventQuota(
            dao, 301, townSession, EVENT_STAGE, beforeDayCut.plusSeconds(2));
    check(r2.allowed() && r2.dailyUsed() == 2, "before day cut run 2 exhausts dailyLimit=2");
    markSessionEnded(db, 301, beforeDayCut.toEpochMilli() + 3_000L);

    // 2026-03-31 22:05 UTC = 2026-04-01 06:05 CST (Wednesday) -> new businessDay=2026-04-01,
    // SAME week=2026-03-26 (already has 1 from previous test + 2 above = 3/3 weekly!).
    Instant afterWedDayCut = Instant.parse("2026-03-31T22:05:00Z");
    ReserveOutcome wedBlockedByWeekly =
        L084_EventLimitTxnGuard.checkAndReserveEventQuota(
            dao, 301, townSession, EVENT_STAGE, afterWedDayCut);
    check(
        !wedBlockedByWeekly.allowed()
            && wedBlockedByWeekly.status() == ReserveStatus.REJECTED_WEEKLY_LIMIT,
        "daily reset on Wednesday must still respect weeklyLimit=3");

    // 2026-04-01 22:05 UTC = 2026-04-02 06:05 CST (Thursday) -> new businessDay=2026-04-02,
    // NEW businessWeek=2026-04-02! Both daily and weekly quotas refresh.
    Instant afterThuWeekCut = Instant.parse("2026-04-01T22:05:00Z");
    ReserveOutcome thuRefreshed =
        L084_EventLimitTxnGuard.checkAndReserveEventQuota(
            dao, 301, townSession, EVENT_STAGE, afterThuWeekCut);
    check(
        thuRefreshed.allowed()
            && thuRefreshed.status() == ReserveStatus.RESERVED
            && thuRefreshed.dailyUsed() == 1
            && thuRefreshed.weeklyUsed() == 1,
        "Thursday 06:00 CST must refresh both daily and weekly quotas");
  }

  /**
   * Normal stages with no row in g12_account_stage_limit_rule must fast-path bypass in entry txn.
   */
  private static void testNormalStageWithoutRuleFastBypass(Database db) throws Exception {
    Instant now = Instant.parse("2026-04-01T07:00:00Z");
    LocalDate day = DailyGrants.businessDay(now);
    StageEntryResourceTxn.Request req = buildDirectEntryRequest(201L, NORMAL_STAGE, day);
    EntryVerifyOutcome[] verifyHolder = new EntryVerifyOutcome[1];
    StageEntryResourceTxn.Outcome out =
        StageEntryResourceTxn.execute(
            db,
            null,
            req,
            (conn, entryRecorded) -> {
              verifyHolder[0] =
                  L084_EventLimitTxnGuard.verifyOrThrow(conn, 2001L, 201L, NORMAL_STAGE, now);
              StageEntryResourceTxn.recordEntryInTxn(conn, req);
            });
    check(out != null, "normal stage entry must succeed");
    check(
        verifyHolder[0] != null
            && verifyHolder[0].allowed()
            && verifyHolder[0].status() == EntryVerifyStatus.BYPASS_NO_RULE,
        "normal stage without rule must return BYPASS_NO_RULE");
  }

  private static Session makeTownSession(int charId, long accountId) {
    Session session = new Session("l084-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.currentStage(TOWN_STAGE);
    return session;
  }

  private static StageEntryResourceTxn.Request buildDirectEntryRequest(
      long characterId, String stageId, LocalDate day) {
    return new StageEntryResourceTxn.Request(
        characterId,
        stageId,
        "NORMAL",
        TOWN_STAGE,
        null,
        day,
        0,
        null,
        0,
        null,
        null,
        null,
        new ParallelMazeRules.EntryCheck(true, "ok", null, 0, 0, false));
  }

  private static void markSessionEnded(Database db, int characterId, long endedAt)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "UPDATE g12_npc_hunting_session SET state = 'ENDED', ended_at = ? "
                    + "WHERE character_id = ?")) {
      ps.setLong(1, endedAt);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  private static int countSessionsByState(Database db, int characterId, String state)
      throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM g12_npc_hunting_session WHERE character_id = ? AND state = ?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, state);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countDungeonEntries(Database db, int characterId, String stageId)
      throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id = ? AND stage_id = ?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stageId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort cleanup of temp test directory
        }
      });
    }
  }
}
