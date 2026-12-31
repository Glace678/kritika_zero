// 【模块职责】红队离线对抗压测靶场，验证 L072 攻城捐献扣金配额、竞拍白名单扣点、并发守恒与 Fail-Closed 权限。
// 【上游入口与下游输出】独立 main 入口驱动隔离临时 SQLite 与 P12WaveStateDao，校验 L072_SiegeDonateBidGuard 契约。
// 【线程模型与不变量】每次运行使用独立临时库；多线程并发加价后 guild_siege_stats.point 永不为负且扣减总额严格守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L072_SiegeDonateBidGuard 后必须运行本压测并确认全部对抗用例绿灯。
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.redteam.guards.L072_SiegeDonateBidGuard;

public final class GuildWarBankFuzzTest_PR1334 {
  private static final int GUILD_ID = 7001;
  private static final int MEMBER_ID = 9001;
  private static final long BASE_MONDAY_SEC = 1_798_502_400L; // 2026-12-28T00:00:00Z (Monday)

  private GuildWarBankFuzzTest_PR1334() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l072-siege-fuzz-");
    testDonateZeroCostAndLedger(tempDir.resolve("donate_gold.db"));
    testDonateDailyAndWeeklyQuotas(tempDir.resolve("donate_quota.db"));
    testManagerAuthorityFailClosed(tempDir.resolve("auth_fail_closed.db"));
    testBidBalanceAndZoneWhitelist(tempDir.resolve("bid_guard.db"));
    testConcurrentBidConservation(tempDir.resolve("bid_concurrent.db"));
    System.out.println("PASS: GuildWarBankFuzzTest");
  }

  private static void testDonateZeroCostAndLedger(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      initBaseTables(db, MEMBER_ID, 5_000L, GUILD_ID, 0L);

      // 1. Insufficient gold (need 100 * 100 = 10_000, only has 5_000) must reject cleanly
      expectReject("INSUFFICIENT_GOLD",
          () -> performDonateTx(dao, GUILD_ID, MEMBER_ID, 100, BASE_MONDAY_SEC));
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + MEMBER_ID) == 5_000L,
          "rejected zero-cost donate must not alter gold");
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + GUILD_ID) == 0L,
          "rejected zero-cost donate must not inflate guild_siege_stats.point");

      // 2. Out-of-range amount rejected
      expectReject("INVALID_DONATE_AMOUNT",
          () -> performDonateTx(dao, GUILD_ID, MEMBER_ID, 0, BASE_MONDAY_SEC));
      expectReject("INVALID_DONATE_AMOUNT",
          () -> performDonateTx(dao, GUILD_ID, MEMBER_ID, 1_000_001, BASE_MONDAY_SEC));

      // 3. Valid donation (50 points = 5_000 gold) succeeds and writes double-entry ledger
      performDonateTx(dao, GUILD_ID, MEMBER_ID, 50, BASE_MONDAY_SEC);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + MEMBER_ID) == 0L,
          "valid donate deducts exact gold");
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + GUILD_ID) == 50L,
          "valid donate credits guild_siege_stats.point");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal") == 2L,
          "double-entry journal has debit+credit pair");
      check(queryLong(db, "SELECT SUM(delta_amount) FROM economy_double_entry_journal") == 0L,
          "double-entry journal strictly sums to zero");
      System.out.println("[OK] Zero-cost donation blocked & valid donation ledger balanced");
    }
  }

  private static void testDonateDailyAndWeeklyQuotas(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long richGold = 100_000_000L;
      initBaseTables(db, MEMBER_ID, richGold, GUILD_ID, 0L);

      long dailyCap = L072_SiegeDonateBidGuard.dailyDonateCap();
      long weeklyCap = L072_SiegeDonateBidGuard.weeklyDonateCap();
      int chunk = Math.toIntExact(dailyCap / 2L);
      int remainder = Math.toIntExact(dailyCap - chunk);

      // Fill Day 1 daily cap across 2 packets, then 3rd packet must reject
      performDonateTx(dao, GUILD_ID, MEMBER_ID, chunk, BASE_MONDAY_SEC + 10);
      performDonateTx(dao, GUILD_ID, MEMBER_ID, remainder, BASE_MONDAY_SEC + 20);
      long goldBeforeReject = queryLong(db, "SELECT gold FROM game_character WHERE id=" + MEMBER_ID);
      expectReject("DAILY_DONATE_CAP_EXCEEDED",
          () -> performDonateTx(dao, GUILD_ID, MEMBER_ID, 1, BASE_MONDAY_SEC + 30));
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + MEMBER_ID) == goldBeforeReject,
          "daily cap rejection must not deduct gold");

      // Advance across days in the same ISO week until weekly cap is reached
      long donatedSoFar = dailyCap;
      int dayOffset = 1;
      while (donatedSoFar < weeklyCap) {
        int nextStep = (int) Math.min(dailyCap, weeklyCap - donatedSoFar);
        performDonateTx(dao, GUILD_ID, MEMBER_ID, nextStep, BASE_MONDAY_SEC + dayOffset * 86_400L);
        donatedSoFar += nextStep;
        dayOffset++;
      }
      long pointAtCap = queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + GUILD_ID);
      check(pointAtCap == weeklyCap, "guild point equals weekly cap");

      // Next day in the same week still hits weekly cap
      long nextDaySec = BASE_MONDAY_SEC + dayOffset * 86_400L;
      expectReject("WEEKLY_DONATE_CAP_EXCEEDED",
          () -> performDonateTx(dao, GUILD_ID, MEMBER_ID, 1, nextDaySec));
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + GUILD_ID) == weeklyCap,
          "weekly cap rejection must not inflate point");
      System.out.println("[OK] Daily and weekly donation quota caps enforced");
    }
  }

  private static void testManagerAuthorityFailClosed(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open()) {
        // 1. Missing guild_management_authority table -> false (Fail-Closed)
        check(!L072_SiegeDonateBidGuard.hasExplicitManagerSiegeAuthority(conn, GUILD_ID),
            "missing table must return false");

        GuildExpeditionService.ensureSchema(conn);
        // 2. Table exists, no SIEGE row -> false (Fail-Closed)
        check(!L072_SiegeDonateBidGuard.hasExplicitManagerSiegeAuthority(conn, GUILD_ID),
            "missing SIEGE row must return false");

        // 3. Row with only AUTH_MASK_MASTER -> false
        upsertAuthority(conn, GUILD_ID, GuildExpeditionService.AUTH_MASK_MASTER);
        check(!L072_SiegeDonateBidGuard.hasExplicitManagerSiegeAuthority(conn, GUILD_ID),
            "master-only mask must return false for manager");

        // 4. Row explicitly granting AUTH_MASK_MANAGER -> true
        int granted = GuildExpeditionService.AUTH_MASK_MASTER | GuildExpeditionService.AUTH_MASK_MANAGER;
        upsertAuthority(conn, GUILD_ID, granted);
        check(L072_SiegeDonateBidGuard.hasExplicitManagerSiegeAuthority(conn, GUILD_ID),
            "explicit manager SIEGE mask must return true");
      }
      System.out.println("[OK] hasExplicitManagerSiegeAuthority Fail-Closed verified");
    }
  }

  private static void testBidBalanceAndZoneWhitelist(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      initBaseTables(db, MEMBER_ID, 0L, GUILD_ID, 0L);
      String cycleKey = GuildExpeditionService.siegeCycleKey(BASE_MONDAY_SEC * 1000L);

      // 1. Zero-balance guild bidding Integer.MAX_VALUE rejected
      expectReject("INSUFFICIENT_SIEGE_POINT",
          () -> performBidTx(dao, cycleKey, 101, GUILD_ID, Integer.MAX_VALUE, BASE_MONDAY_SEC));
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + GUILD_ID) == 0L,
          "zero-balance bid keeps point at 0");
      check(queryLong(db, "SELECT COUNT(*) FROM guild_siege_bid") == 0L,
          "rejected bid writes 0 rows");

      // Seed 1_000 guild points and register zone 101
      execSql(db, "UPDATE guild_siege_stats SET point=1000 WHERE guild_id=" + GUILD_ID);
      GuildExpeditionService.occupySiegeZone(dao, GUILD_ID, 101, true);

      // 2. Illegal zoneId rejected even with sufficient points
      expectReject("INVALID_SIEGE_ZONE",
          () -> performBidTx(dao, cycleKey, 999_999, GUILD_ID, 100, BASE_MONDAY_SEC));
      expectReject("INVALID_SIEGE_ZONE",
          () -> performBidTx(dao, cycleKey, -1, GUILD_ID, 100, BASE_MONDAY_SEC));
      expectReject("INVALID_SIEGE_ZONE",
          () -> performBidTx(dao, cycleKey, 0, GUILD_ID, 100, BASE_MONDAY_SEC));
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + GUILD_ID) == 1000L,
          "illegal zoneId bid must not deduct point");

      // 3. Valid bid 400 -> point 600; re-bid 650 deducts delta 250 -> point 350
      performBidTx(dao, cycleKey, 101, GUILD_ID, 400, BASE_MONDAY_SEC);
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + GUILD_ID) == 600L,
          "first bid deducts 400");
      performBidTx(dao, cycleKey, 101, GUILD_ID, 650, BASE_MONDAY_SEC + 1);
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + GUILD_ID) == 350L,
          "re-bid deducts only incremental delta 250");

      // 4. Lower re-bid and over-budget Integer.MAX_VALUE re-bid rejected
      expectReject("BID_TOO_LOW",
          () -> performBidTx(dao, cycleKey, 101, GUILD_ID, 650, BASE_MONDAY_SEC + 2));
      expectReject("INSUFFICIENT_SIEGE_POINT",
          () -> performBidTx(dao, cycleKey, 101, GUILD_ID, Integer.MAX_VALUE, BASE_MONDAY_SEC + 3));
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + GUILD_ID) == 350L,
          "rejected re-bids preserve remaining 350 point");
      System.out.println("[OK] Zero-balance, Integer.MAX_VALUE & illegal zoneId bids blocked");
    }
  }

  private static void testConcurrentBidConservation(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long initialPoint = 10_000L;
      initBaseTables(db, MEMBER_ID, 0L, GUILD_ID, initialPoint);
      GuildExpeditionService.occupySiegeZone(dao, GUILD_ID, 101, true);
      String cycleKey = GuildExpeditionService.siegeCycleKey(BASE_MONDAY_SEC * 1000L);

      int threads = 12;
      int[] candidateBids = {
          500, 1_200, 2_500, 3_000, 4_800, 6_000,
          7_500, 8_900, 9_500, 10_000, 12_500, Integer.MAX_VALUE
      };
      CountDownLatch startGate = new CountDownLatch(1);
      AtomicInteger accepted = new AtomicInteger();
      AtomicInteger rejected = new AtomicInteger();
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      try {
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
          int bid = candidateBids[i];
          futures.add(pool.submit(() -> runConcurrentBidWorker(
              dao, cycleKey, 101, GUILD_ID, bid, startGate, accepted, rejected)));
        }
        startGate.countDown();
        for (Future<?> f : futures) {
          f.get();
        }
      } finally {
        pool.shutdownNow();
      }

      long finalPoint = queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + GUILD_ID);
      long highestBid = queryLong(db, "SELECT COALESCE(MAX(bid_point), 0) FROM guild_siege_bid "
          + "WHERE cycle_key='" + cycleKey + "' AND zone_id=101 AND guild_id=" + GUILD_ID);
      check(finalPoint >= 0L, "concurrent bidding must never drive guild point negative");
      check(initialPoint - finalPoint == highestBid,
          "total deducted (" + (initialPoint - finalPoint) + ") must equal highest bid (" + highestBid + ")");
      check(accepted.get() > 0 && rejected.get() >= 2,
          "expected both accepted bids and over-budget rejections");
      System.out.println("[OK] Concurrent bid conservation verified (accepted=" + accepted.get()
          + ", rejected=" + rejected.get() + ", highestBid=" + highestBid + ", finalPoint=" + finalPoint + ")");
    }
  }

  private static void runConcurrentBidWorker(
      P12WaveStateDao dao, String cycleKey, int zoneId, int guildId, int bidPoint,
      CountDownLatch startGate, AtomicInteger accepted, AtomicInteger rejected) {
    try {
      startGate.await();
      performBidTx(dao, cycleKey, zoneId, guildId, bidPoint, BASE_MONDAY_SEC + 100);
      accepted.incrementAndGet();
    } catch (BusinessRejectionException expected) {
      rejected.incrementAndGet();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted during concurrent bid fuzz", interrupted);
    }
  }

  private static void performDonateTx(
      P12WaveStateDao dao, int guildId, int characterId, int amount, long nowSec) {
    dao.runAtomic(true, conn -> {
      GuildExpeditionService.ensureSchema(conn);
      L072_SiegeDonateBidGuard.verifyAndConsumeDonate(conn, guildId, characterId, amount, nowSec);
      String sql = "INSERT INTO guild_siege_stats("
          + "guild_id,point,weekly_donate_war_point,weekly_donate_war_point_time) "
          + "VALUES(?,?,?,?) ON CONFLICT(guild_id) DO UPDATE SET "
          + "point=point+excluded.point, "
          + "weekly_donate_war_point=weekly_donate_war_point+excluded.weekly_donate_war_point, "
          + "weekly_donate_war_point_time=excluded.weekly_donate_war_point_time";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, guildId);
        ps.setInt(2, amount);
        ps.setInt(3, amount);
        ps.setLong(4, nowSec);
        ps.executeUpdate();
      }
      return null;
    });
  }

  private static void performBidTx(
      P12WaveStateDao dao, String cycleKey, int zoneId, int guildId, int bidPoint, long nowSec) {
    dao.runAtomic(true, conn -> {
      GuildExpeditionService.ensureSchema(conn);
      long prevBid = readExistingBid(conn, cycleKey, zoneId, guildId);
      L072_SiegeDonateBidGuard.verifyAndEscrowBid(conn, cycleKey, zoneId, guildId, prevBid, bidPoint);
      String sql = "INSERT INTO guild_siege_bid(cycle_key,zone_id,guild_id,bid_point,updated_at) "
          + "VALUES(?,?,?,?,?) ON CONFLICT(cycle_key,zone_id,guild_id) "
          + "DO UPDATE SET bid_point=excluded.bid_point, updated_at=excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, cycleKey);
        ps.setInt(2, zoneId);
        ps.setInt(3, guildId);
        ps.setInt(4, bidPoint);
        ps.setLong(5, nowSec);
        ps.executeUpdate();
      }
      return null;
    });
  }

  private static long readExistingBid(Connection conn, String cycleKey, int zoneId, int guildId)
      throws SQLException {
    String sql = "SELECT bid_point FROM guild_siege_bid "
        + "WHERE cycle_key=? AND zone_id=? AND guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, cycleKey);
      ps.setInt(2, zoneId);
      ps.setInt(3, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void initBaseTables(
      Database db, int characterId, long gold, int guildId, long initialPoint) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      GuildExpeditionService.ensureSchema(conn);
      st.execute("CREATE TABLE IF NOT EXISTS game_character ("
          + "id INTEGER PRIMARY KEY, account TEXT NOT NULL, name TEXT NOT NULL, "
          + "level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL DEFAULT 0, "
          + "dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR REPLACE INTO game_character(id,account,name,level,gold,dia) "
          + "VALUES(" + characterId + ",'redteam','FuzzMember',60," + gold + ",0)");
      st.execute("INSERT OR REPLACE INTO guild_siege_stats(guild_id,point) "
          + "VALUES(" + guildId + "," + initialPoint + ")");
    }
  }

  private static void upsertAuthority(Connection conn, int guildId, int mask) throws SQLException {
    String sql = "INSERT INTO guild_management_authority(guild_id,authority_key,granted_mask,updated_at) "
        + "VALUES(?,'SIEGE',?,1) ON CONFLICT(guild_id,authority_key) "
        + "DO UPDATE SET granted_mask=excluded.granted_mask";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, mask);
      ps.executeUpdate();
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void expectReject(String expectedReason, Runnable action) {
    try {
      action.run();
      throw new AssertionError("Expected BusinessRejectionException(" + expectedReason + ") but succeeded");
    } catch (BusinessRejectionException rejected) {
      check(expectedReason.equals(rejected.getMessage()),
          "expected rejection '" + expectedReason + "' but got '" + rejected.getMessage() + "'");
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
