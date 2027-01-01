/* 【模块职责】复现日常钱包 32 位上限阻塞（N4）并实弹验证 64 位安全加账、边界溢出保护、跨 06:00 CST 单调防回拨与 32 线程 1/32 并发守恒。
 * 【上游入口与下游输出】独立运行 main，在 /tmp 临时 SQLite WAL 库与真实 Phase4FeatureSchema 上测试 DailyMissionService 基线与 L086_DailyWalletAndClockGuard。
 * 【线程模型与不变量】并发测试通过 CountDownLatch 同步起跑并在 WriteTxn.withFiveSecondWait 内原子落库，结束时清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L086_DailyWalletAndClockGuard、DailyGrants 或 DailyMissionService 后编译并运行本类 main。
 */

package org.jfzr.redteam.race;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.DailyMissionRules;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L086_DailyWalletAndClockGuard;
import org.jfzr.redteam.guards.L086_DailyWalletAndClockGuard.MonotonicTracker;
import org.jfzr.redteam.guards.L086_DailyWalletAndClockGuard.PeriodSnapshot;

/**
 * Live SQLite reproduction and guard verification suite for {@link L086_DailyWalletAndClockGuard}.
 */
public final class L086_DailyWalletClockRaceTest {
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static final long HIGH_GOLD = 2_200_000_000L;
  private static final long GAIN_ZERO = 0L;
  private static final long GAIN_500 = 500L;
  private static final int CONCURRENCY_THREADS = 32;
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L086_DailyWalletClockRaceTest() {}

  private static final class MutableClock extends Clock {
    private final AtomicReference<Instant> current;

    MutableClock(Instant initial) {
      this.current = new AtomicReference<>(initial);
    }

    void set(Instant next) {
      this.current.set(next);
    }

    @Override
    public ZoneId getZone() {
      return CST;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return current.get();
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("kz-l086-daily-wallet-clock-");
    SoloBalance soloEnabled = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    try (Database db = new Database(tempDir.resolve("l086_daily_wallet.db").toString(), soloEnabled)) {
      installSchemaAndFixtures(db);
      DailyMissionRules rules = createAuthoredRules(tempDir);

      testBaselineN4BlockedAtInt32Cap(db, rules);
      testGuardedHighGoldZeroAndPositiveGain(db);
      testEdgeCasesNegativeGainNegativeGoldSoftDeleteAndOverflow(db);
      testMonotonicClockAcrossSixAmAndWeeklyRollback();
      testConcurrent32ThreadsSingleGrantConservation(db);

      System.out.println(
          "PASS: L086_DailyWalletClockRaceTest (" + CHECKS.get() + " assertions passed)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void installSchemaAndFixtures(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, "
              + "level INTEGER NOT NULL, "
              + "gold INTEGER NOT NULL, "
              + "delete_at TEXT)");
      st.execute("INSERT INTO game_character VALUES(101, 90, " + HIGH_GOLD + ", NULL)");
      st.execute("INSERT INTO game_character VALUES(102, 90, " + HIGH_GOLD + ", NULL)");
      st.execute("INSERT INTO game_character VALUES(103, 90, -50, NULL)");
      st.execute("INSERT INTO game_character VALUES(104, 90, 1000, '2026-06-01 00:00:00')");
      st.execute(
          "INSERT INTO game_character VALUES(105, 90, " + (Long.MAX_VALUE - 10L) + ", NULL)");
      st.execute("INSERT INTO game_character VALUES(106, 90, " + HIGH_GOLD + ", NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_daily_mission("
              + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, "
              + "mission TEXT NOT NULL, period TEXT NOT NULL, accepted_at INTEGER NOT NULL, "
              + "claimed_at INTEGER, points INTEGER NOT NULL DEFAULT 0 CHECK(points>=0), "
              + "PRIMARY KEY(owner,mission,period))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_daily_counter("
              + "owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL, "
              + "target TEXT NOT NULL, count INTEGER NOT NULL CHECK(count>=1), "
              + "PRIMARY KEY(owner,mission,period,target), "
              + "FOREIGN KEY(owner,mission,period) REFERENCES p4_daily_mission(owner,mission,period)"
              + " ON DELETE CASCADE)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_daily_evidence("
              + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, "
              + "event_id TEXT NOT NULL, PRIMARY KEY(owner,event_id))");
    }
  }

  private static DailyMissionRules createAuthoredRules(Path tempDir) throws IOException {
    Path folder = tempDir.resolve("Common/Database/DailyTodo");
    Files.createDirectories(folder);
    String xml =
        """
        <allm><DailyTodoInfo>
          <item>
            <Id value="N4_Zero_Gold"/>
            <MissionType value="REPEAT"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><Level value="(1,150)"/></CompleteCondition>
            <CompleteReward><Gold value="0"/><DailyTodoAchievementPoint value="1"/></CompleteReward>
          </item>
          <item>
            <Id value="N4_FiveHundred_Gold"/>
            <MissionType value="REPEAT"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><Level value="(1,150)"/></CompleteCondition>
            <CompleteReward><Gold value="500"/><DailyTodoAchievementPoint value="1"/></CompleteReward>
          </item>
        </DailyTodoInfo></allm>
        """;
    Files.writeString(folder.resolve("DailyTodoInfo.xml"), xml);
    Files.writeString(folder.resolve("DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
    return DailyMissionRules.load(tempDir);
  }

  private static void testBaselineN4BlockedAtInt32Cap(Database db, DailyMissionRules rules)
      throws Exception {
    Instant t = cstInstant(LocalDate.of(2026, 6, 15), LocalTime.of(10, 0, 0));
    DailyMissionService service = new DailyMissionService(db, rules, Clock.fixed(t, CST));
    check(service.accept(101L, "N4_Zero_Gold"), "baseline accept N4_Zero_Gold");
    check(service.accept(101L, "N4_FiveHundred_Gold"), "baseline accept N4_FiveHundred_Gold");

    boolean zeroGoldBlocked = false;
    try {
      service.claim(101L, "N4_Zero_Gold");
    } catch (IllegalArgumentException expected) {
      zeroGoldBlocked = expected.getMessage().contains("Wallet cannot accept daily reward");
    }
    check(zeroGoldBlocked, "baseline N4 must block gain=0 when gold=2,200,000,000");

    boolean positiveGoldBlocked = false;
    try {
      service.claim(101L, "N4_FiveHundred_Gold");
    } catch (IllegalArgumentException expected) {
      positiveGoldBlocked = expected.getMessage().contains("Wallet cannot accept daily reward");
    }
    check(positiveGoldBlocked, "baseline N4 must block gain=500 when gold=2,200,000,000");
    check(readGold(db, 101L) == HIGH_GOLD, "baseline N4 rollback keeps gold at 2,200,000,000");
    System.out.println(
        "[BASELINE N4] reproduced=true gold="
            + HIGH_GOLD
            + " gain0_blocked="
            + zeroGoldBlocked
            + " gain500_blocked="
            + positiveGoldBlocked);
  }

  private static void testGuardedHighGoldZeroAndPositiveGain(Database db) throws SQLException {
    try (Connection conn = db.open();
        WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
      long afterZero = L086_DailyWalletAndClockGuard.creditWallet64(conn, 102L, GAIN_ZERO);
      check(afterZero == HIGH_GOLD, "guarded gain=0 returns 2,200,000,000 without int32 block");

      long after500 = L086_DailyWalletAndClockGuard.creditWallet64(conn, 102L, GAIN_500);
      check(
          after500 == HIGH_GOLD + GAIN_500,
          "guarded gain=500 credits 2,200,000,000 -> 2,200,000,500");

      long customCap = 3_000_000_000L;
      long afterCustom =
          L086_DailyWalletAndClockGuard.creditWallet64(conn, 102L, 1_000L, customCap);
      check(
          afterCustom == HIGH_GOLD + GAIN_500 + 1_000L,
          "guarded custom 64-bit cap allows credit below cap");
      txn.commit();
    }
    check(readGold(db, 102L) == HIGH_GOLD + 1_500L, "persisted 64-bit gold matches expected total");
    System.out.println(
        "[GUARDED WALLET64] gold_after_gain0="
            + HIGH_GOLD
            + " gold_after_gain500="
            + (HIGH_GOLD + GAIN_500));
  }

  private static void testEdgeCasesNegativeGainNegativeGoldSoftDeleteAndOverflow(Database db)
      throws SQLException {
    try (Connection conn = db.open();
        WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
      expectIllegalArg(
          () -> L086_DailyWalletAndClockGuard.creditWallet64(conn, 102L, -1L),
          "gain < 0 must be rejected");
      expectIllegalArg(
          () -> L086_DailyWalletAndClockGuard.creditWallet64(conn, 0L, 10L),
          "owner <= 0 must be rejected");
      expectIllegalArg(
          () -> L086_DailyWalletAndClockGuard.creditWallet64(conn, 102L, 10L, -1L),
          "negative maxGoldCap must be rejected");
      expectIllegalArg(
          () -> L086_DailyWalletAndClockGuard.creditWallet64(conn, 103L, 0L),
          "negative existing gold must be rejected on gain=0");
      expectIllegalArg(
          () -> L086_DailyWalletAndClockGuard.creditWallet64(conn, 103L, 100L),
          "negative existing gold must be rejected on gain>0");
      expectIllegalArg(
          () -> L086_DailyWalletAndClockGuard.creditWallet64(conn, 104L, 0L),
          "soft-deleted character must be rejected on gain=0");
      expectIllegalArg(
          () -> L086_DailyWalletAndClockGuard.creditWallet64(conn, 104L, 100L),
          "soft-deleted character must be rejected on gain>0");
      expectIllegalArg(
          () -> L086_DailyWalletAndClockGuard.creditWallet64(conn, 999_999L, 0L),
          "missing character must be rejected");
      expectIllegalArg(
          () -> L086_DailyWalletAndClockGuard.creditWallet64(conn, 105L, 11L),
          "overflow above Long.MAX_VALUE must be rejected");
      expectIllegalArg(
          () -> L086_DailyWalletAndClockGuard.creditWallet64(conn, 105L, 1L, 100L),
          "existing gold above custom cap must reject positive gain");

      long atMax = L086_DailyWalletAndClockGuard.creditWallet64(conn, 105L, 10L);
      check(atMax == Long.MAX_VALUE, "exact Long.MAX_VALUE credit succeeds");
      long zeroAtMax = L086_DailyWalletAndClockGuard.creditWallet64(conn, 105L, 0L);
      check(zeroAtMax == Long.MAX_VALUE, "gain=0 fast path succeeds even at Long.MAX_VALUE");
      expectIllegalArg(
          () -> L086_DailyWalletAndClockGuard.creditWallet64(conn, 105L, 1L),
          "crediting +1 at Long.MAX_VALUE must be rejected");
      txn.commit();
    }
    check(readGold(db, 103L) == -50L, "negative existing gold remains untouched");
    check(readGold(db, 105L) == Long.MAX_VALUE, "Long.MAX_VALUE boundary persisted cleanly");
  }

  private static void testMonotonicClockAcrossSixAmAndWeeklyRollback() {
    // 2026-06-18 is Thursday (weekly reset day at 06:00 CST)
    LocalDate thursday = LocalDate.of(2026, 6, 18);
    Instant beforeCutoff = cstInstant(thursday, LocalTime.of(5, 59, 55));
    Instant afterCutoff = cstInstant(thursday, LocalTime.of(6, 0, 5));
    Instant rolledBack = cstInstant(thursday, LocalTime.of(5, 59, 50));

    MutableClock clock = new MutableClock(beforeCutoff);
    MonotonicTracker tracker = L086_DailyWalletAndClockGuard.newTracker();

    PeriodSnapshot p0 = tracker.capturePeriod(clock, 201L);
    check(p0.businessDay().equals(LocalDate.of(2026, 6, 17)), "05:59:55 CST is prior business day");
    check(p0.businessWeek().equals(LocalDate.of(2026, 6, 11)), "05:59:55 Thu CST is prior week");

    clock.set(afterCutoff);
    PeriodSnapshot p1 = tracker.capturePeriod(clock, 201L);
    check(p1.businessDay().equals(thursday), "06:00:05 CST advances to new business day");
    check(p1.businessWeek().equals(thursday), "06:00:05 Thu CST advances to new business week");

    clock.set(rolledBack);
    PeriodSnapshot p2 = tracker.capturePeriod(clock, 201L);
    check(p2.instant().equals(afterCutoff), "owner monotonic instant clamps at 06:00:05 CST");
    check(p2.businessDay().equals(thursday), "rollback to 05:59:50 CST must not revert day");
    check(p2.businessWeek().equals(thursday), "rollback to 05:59:50 Thu CST must not revert week");
    check(
        DailyGrants.businessDay(rolledBack).equals(LocalDate.of(2026, 6, 17)),
        "raw clock without guard would have reverted to prior business day");

    // Verify global monotonicInstant(Clock) also prevents rollback across 06:00 CST
    MutableClock globalClock = new MutableClock(afterCutoff);
    PeriodSnapshot g1 = tracker.capturePeriod(globalClock);
    globalClock.set(rolledBack);
    PeriodSnapshot g2 = tracker.capturePeriod(globalClock);
    check(g1.businessDay().equals(thursday) && g2.businessDay().equals(thursday),
        "global monotonic clock stays on new business day after rollback");
    check(g2.instant().equals(afterCutoff), "global monotonic instant stays at high-water mark");

    // Verify static entrypoints using isolated future owner id
    MutableClock staticClock = new MutableClock(afterCutoff);
    Instant s1 = L086_DailyWalletAndClockGuard.monotonicInstant(staticClock, 86_001L);
    staticClock.set(rolledBack);
    Instant s2 = L086_DailyWalletAndClockGuard.monotonicInstant(staticClock, 86_001L);
    check(s1.equals(afterCutoff) && s2.equals(afterCutoff), "static owner monotonicInstant clamps");
    check(
        L086_DailyWalletAndClockGuard.monotonicBusinessDay(staticClock, 86_001L).equals(thursday),
        "static owner monotonicBusinessDay stays on new day");
    System.out.println(
        "[GUARDED CLOCK] before="
            + p0.businessDay()
            + " after="
            + p1.businessDay()
            + " rollback_clamped="
            + p2.businessDay());
  }

  private static void testConcurrent32ThreadsSingleGrantConservation(Database db) throws Exception {
    long owner = 106L;
    String missionId = "L086_Race_Mission_500";
    LocalDate thursday = LocalDate.of(2026, 6, 18);
    Instant afterCutoff = cstInstant(thursday, LocalTime.of(6, 0, 5));
    Instant rolledBack = cstInstant(thursday, LocalTime.of(5, 59, 50));

    MonotonicTracker tracker = L086_DailyWalletAndClockGuard.newTracker();
    MutableClock sharedClock = new MutableClock(afterCutoff);
    // Advance high-water past 06:00 CST, then simulate rollback during the 32-thread burst.
    PeriodSnapshot prime = tracker.capturePeriod(sharedClock, owner);
    check(prime.businessDay().equals(thursday), "prime high-water at 06:00:05 CST");
    sharedClock.set(rolledBack);

    CountDownLatch ready = new CountDownLatch(CONCURRENCY_THREADS);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_THREADS);
    AtomicInteger grantedCount = new AtomicInteger();
    AtomicInteger rejectedCount = new AtomicInteger();
    List<Future<Void>> futures = new ArrayList<>(CONCURRENCY_THREADS);

    try {
      for (int i = 0; i < CONCURRENCY_THREADS; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  start.await();
                  boolean ok = tryGuardedDailyClaim(db, tracker, sharedClock, owner, missionId);
                  if (ok) {
                    grantedCount.incrementAndGet();
                  } else {
                    rejectedCount.incrementAndGet();
                  }
                  return null;
                }));
      }
      check(ready.await(10, TimeUnit.SECONDS), "all 32 worker threads ready");
      start.countDown();
      for (Future<Void> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    long finalGold = readGold(db, owner);
    int receiptRows = countMissionReceipts(db, owner, missionId);
    check(grantedCount.get() == 1, "exactly 1/32 concurrent claims succeeds");
    check(rejectedCount.get() == CONCURRENCY_THREADS - 1, "31/32 concurrent claims are rejected");
    check(
        finalGold == HIGH_GOLD + GAIN_500,
        "32-thread conservation: gold is exactly 2,200,000,500");
    check(receiptRows == 1, "exactly 1 receipt row persisted across 32 threads");
    System.out.println(
        "[CONCURRENT 32T] threads="
            + CONCURRENCY_THREADS
            + " granted="
            + grantedCount.get()
            + " rejected="
            + rejectedCount.get()
            + " final_gold="
            + finalGold
            + " receipts="
            + receiptRows);
  }

  private static boolean tryGuardedDailyClaim(
      Database db, MonotonicTracker tracker, Clock clock, long owner, String missionId)
      throws SQLException {
    try (Connection conn = db.open();
        WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
      PeriodSnapshot snap = tracker.capturePeriod(clock, owner);
      int inserted = insertReceiptIfAbsent(conn, owner, missionId, snap.dayPeriodKey(), snap.epochSecond());
      if (inserted != 1) {
        txn.commit();
        return false;
      }
      L086_DailyWalletAndClockGuard.creditWallet64(conn, owner, GAIN_500);
      txn.commit();
      return true;
    }
  }

  private static int insertReceiptIfAbsent(
      Connection conn, long owner, String missionId, String period, long epoch)
      throws SQLException {
    String sql =
        "INSERT INTO p4_daily_mission(owner,mission,period,accepted_at,claimed_at,points)"
            + " VALUES(?,?,?,?,?,1) ON CONFLICT(owner,mission,period) DO NOTHING";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      stmt.setString(2, missionId);
      stmt.setString(3, period);
      stmt.setLong(4, epoch);
      stmt.setLong(5, epoch);
      return stmt.executeUpdate();
    }
  }

  private static long readGold(Database db, long owner) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement stmt =
            conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      stmt.setLong(1, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        check(rows.next(), "character row exists for owner=" + owner);
        return rows.getLong(1);
      }
    }
  }

  private static int countMissionReceipts(Database db, long owner, String missionId)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement stmt =
            conn.prepareStatement(
                "SELECT count(*) FROM p4_daily_mission WHERE owner = ? AND mission = ?")) {
      stmt.setLong(1, owner);
      stmt.setString(2, missionId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static Instant cstInstant(LocalDate date, LocalTime time) {
    return ZonedDateTime.of(date, time, CST).toInstant();
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws SQLException;
  }

  private static void expectIllegalArg(SqlAction action, String label) throws SQLException {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      CHECKS.incrementAndGet();
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
    CHECKS.incrementAndGet();
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
