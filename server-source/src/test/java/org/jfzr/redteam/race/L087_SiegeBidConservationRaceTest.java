// 【模块职责】32 线程复现攻城竞价同价/低价锁死 31500 点漏洞，并验证 L087 防线胶囊的全场最高价校验与战后退点守恒。
// 【上游入口与下游输出】在隔离临时 SQLite 库上驱动 GuildExpeditionService 基线路径与 L087_SiegeBidConservationGuard 防线路径。
// 【线程模型与不变量】32 线程 CyclicBarrier 同步冲锋；断言防线保护下仅 1 会中标、低/平价 100% 拒绝、战后落选残留 0 行、存活公会守恒误差 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整攻城竞价校验或战后退点逻辑后编译并独立运行本类回归验证。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.redteam.guards.L087_SiegeBidConservationGuard;

public final class L087_SiegeBidConservationRaceTest {
  private static final int TIED_THREADS = 32;
  private static final int TOTAL_GUILDS = 33;
  private static final int ZONE_ID = 101;
  private static final long INIT_POINT_PER_GUILD = 2_000L;
  private static final int TIED_BID_POINT = 1_000;
  private static final int LOWER_BID_POINT = 500;
  private static final int HIGHER_BID_POINT = 1_500;

  private L087_SiegeBidConservationRaceTest() {}

  private record GuildActor(int guildId, int characterId) {}

  private record Fixture(Database db, P12WaveStateDao dao, List<GuildActor> guilds) {}

  private record RaceCounters(
      AtomicInteger accepted, AtomicInteger rejectedBidTooLow,
      AtomicInteger sqliteBusy, AtomicInteger unexpectedErrors) {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l087-siege-bid-conservation-");
    runBaseline32TReproduction(tempDir.resolve("baseline_32t.db"));
    runGuarded32TAndLowerBidTest(tempDir.resolve("guarded_32t.db"));
    runGuardedSettleAndDissolvedGuildTest(tempDir.resolve("guarded_settle.db"));
    System.out.println("PASS: L087_SiegeBidConservationRaceTest");
  }

  private static void runBaseline32TReproduction(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      Fixture fx = createFixture(db, TOTAL_GUILDS, INIT_POINT_PER_GUILD);
      RaceCounters counters = run32ThreadTiedBidRace(fx, false);
      int lowerBidResult = executeBaselineBid(fx, fx.guilds().get(32), LOWER_BID_POINT);
      long g33PointAfter = queryGuildPoint(db, fx.guilds().get(32).guildId());

      int winnerGuildId = fx.guilds().get(0).guildId();
      long nowMs = System.currentTimeMillis();
      GuildExpeditionService.settleSiegeZoneBattle(
          fx.dao(), "baseline-battle-1", winnerGuildId, ZONE_ID, true, List.of(), 0L, 0L, nowMs);

      String cycleKey = GuildExpeditionService.siegeCycleKey(nowMs);
      long remainingRows = queryZoneBidCount(db, cycleKey, ZONE_ID);
      long lockedLoserPoints = querySumLoserBidPoints(db, cycleKey, ZONE_ID, winnerGuildId);

      System.out.printf(
          "[SEGMENT_1_BASELINE] tiedBidOk=%d/32 lowerBidResult=%d g33PointAfter=%d "
              + "remainingBidRowsAfterSettle=%d lockedLoserPoints=%d sqliteBusy=%d%n",
          counters.accepted().get(), lowerBidResult, g33PointAfter,
          remainingRows, lockedLoserPoints, counters.sqliteBusy().get());

      check(counters.unexpectedErrors().get() == 0, "baseline unexpected errors == 0");
      check(counters.sqliteBusy().get() == 0, "baseline sqliteBusy == 0");
      check(counters.accepted().get() == TIED_THREADS, "baseline tiedBidOk == 32/32");
      check(lowerBidResult == 0, "baseline lowerBidResult == 0");
      check(g33PointAfter == INIT_POINT_PER_GUILD - LOWER_BID_POINT, "baseline g33PointAfter == 1500");
      check(remainingRows == TOTAL_GUILDS, "baseline remainingBidRowsAfterSettle == 33");
      check(lockedLoserPoints == 31_500L, "baseline lockedLoserPoints == 31500");
    }
  }

  private static void runGuarded32TAndLowerBidTest(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      Fixture fx = createFixture(db, TOTAL_GUILDS, INIT_POINT_PER_GUILD);
      RaceCounters counters = run32ThreadTiedBidRace(fx, true);

      GuildActor g33 = fx.guilds().get(32);
      int lowerResult = executeGuardedBid(fx, g33, LOWER_BID_POINT);
      int equalResult = executeGuardedBid(fx, g33, TIED_BID_POINT);
      long g33PointAfterRejected = queryGuildPoint(db, g33.guildId());

      String cycleKey = GuildExpeditionService.siegeCycleKey(System.currentTimeMillis());
      long sumPointsAfterTied = queryTotalGuildPoints(db);
      long sumBidsAfterTied = queryTotalZoneBidPoints(db, cycleKey, ZONE_ID);
      long tiedDrift = (TOTAL_GUILDS * INIT_POINT_PER_GUILD) - (sumPointsAfterTied + sumBidsAfterTied);
      long bidRowCountAfterTied = queryZoneBidCount(db, cycleKey, ZONE_ID);

      int higherResult = executeGuardedBid(fx, g33, HIGHER_BID_POINT);
      long sumPointsAfterHigher = queryTotalGuildPoints(db);
      long sumBidsAfterHigher = queryTotalZoneBidPoints(db, cycleKey, ZONE_ID);
      long higherDrift = (TOTAL_GUILDS * INIT_POINT_PER_GUILD) - (sumPointsAfterHigher + sumBidsAfterHigher);

      long refundedAtSettle = fx.dao().runAtomic(true, conn ->
          L087_SiegeBidConservationGuard.settleAndRefundLoserBids(conn, cycleKey, ZONE_ID, g33.guildId()));
      long loserRowsAfterSettle = queryLoserBidCount(db, cycleKey, ZONE_ID, g33.guildId());
      long finalTotalPoints = queryTotalGuildPoints(db);
      long finalConservationDrift = (TOTAL_GUILDS * INIT_POINT_PER_GUILD - HIGHER_BID_POINT) - finalTotalPoints;

      System.out.printf(
          "[SEGMENT_2_GUARDED_32T] tiedAccepted=%d/32 tiedRejected=%d/32 lowerResult=%d equalResult=%d "
              + "g33PointAfterRejected=%d tiedDrift=%d bidRows=%d higherResult=%d higherDrift=%d "
              + "refundedAtSettle=%d loserRowsAfterSettle=%d finalDrift=%d sqliteBusy=%d%n",
          counters.accepted().get(), counters.rejectedBidTooLow().get(), lowerResult, equalResult,
          g33PointAfterRejected, tiedDrift, bidRowCountAfterTied, higherResult, higherDrift,
          refundedAtSettle, loserRowsAfterSettle, finalConservationDrift, counters.sqliteBusy().get());

      check(counters.unexpectedErrors().get() == 0, "guarded unexpected errors == 0");
      check(counters.sqliteBusy().get() == 0, "guarded sqliteBusy == 0");
      check(counters.accepted().get() == 1, "guarded tiedAccepted == 1");
      check(counters.rejectedBidTooLow().get() == TIED_THREADS - 1, "guarded tiedRejected == 31");
      check(lowerResult == L087_SiegeBidConservationGuard.RESULT_BID_TOO_LOW, "lower bid rejected with code 3");
      check(equalResult == L087_SiegeBidConservationGuard.RESULT_BID_TOO_LOW, "equal bid rejected with code 3");
      check(g33PointAfterRejected == INIT_POINT_PER_GUILD, "g33 balance untouched on rejected bids");
      check(bidRowCountAfterTied == 1L, "only 1 active bid row after 32T tied race");
      check(tiedDrift == 0L, "tied race conservation drift == 0");
      check(higherResult == L087_SiegeBidConservationGuard.RESULT_OK, "higher bid accepted");
      check(higherDrift == 0L, "higher bid conservation drift == 0");
      check(loserRowsAfterSettle == 0L, "loser rows after settle == 0");
      check(finalConservationDrift == 0L, "final conservation drift == 0");
    }
  }

  private static void runGuardedSettleAndDissolvedGuildTest(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      Fixture fx = createFixture(db, TOTAL_GUILDS, INIT_POINT_PER_GUILD);
      long nowMs = System.currentTimeMillis();
      String cycleKey = GuildExpeditionService.siegeCycleKey(nowMs);
      int winnerGuildId = fx.guilds().get(0).guildId();
      int dissolvedGuildId = fx.guilds().get(31).guildId();

      seedLegacyMultiBidderLock(db, fx, cycleKey, nowMs / 1000L, dissolvedGuildId);

      long refunded = fx.dao().runAtomic(true, conn ->
          L087_SiegeBidConservationGuard.settleAndRefundLoserBids(conn, cycleKey, ZONE_ID, winnerGuildId));

      long loserRowsRemaining = queryLoserBidCount(db, cycleKey, ZONE_ID, winnerGuildId);
      long winnerBidRows = queryZoneBidCount(db, cycleKey, ZONE_ID);
      long dissolvedStatsRows = queryLong(
          db, "SELECT COUNT(*) FROM guild_siege_stats WHERE guild_id=" + dissolvedGuildId);
      long aliveLoserPoints = querySumAliveLoserPoints(db, winnerGuildId, dissolvedGuildId);
      long expectedAliveLoserPoints = (TOTAL_GUILDS - 2L) * INIT_POINT_PER_GUILD;
      long settleDrift = expectedAliveLoserPoints - aliveLoserPoints;

      System.out.printf(
          "[SEGMENT_3_SETTLE_DISSOLVED] refunded=%d loserRowsRemaining=%d winnerBidRows=%d "
              + "dissolvedStatsRows=%d aliveLoserDrift=%d%n",
          refunded, loserRowsRemaining, winnerBidRows, dissolvedStatsRows, settleDrift);

      check(refunded == 30_500L, "refunded excludes dissolved guild 1000pt (expected 30500, got " + refunded + ")");
      check(loserRowsRemaining == 0L, "all loser rows cleared after settle");
      check(winnerBidRows == 1L, "winner bid row preserved");
      check(dissolvedStatsRows == 0L, "dissolved guild receives 0 orphan siege stats rows");
      check(settleDrift == 0L, "alive loser guild points 100% conserved (drift == 0)");
    }
  }

  private static void seedLegacyMultiBidderLock(
      Database db, Fixture fx, String cycleKey, long nowSec, int dissolvedGuildId) throws SQLException {
    try (Connection conn = db.open()) {
      for (int i = 0; i < TOTAL_GUILDS; i++) {
        int gid = fx.guilds().get(i).guildId();
        int bid = (i == TOTAL_GUILDS - 1) ? LOWER_BID_POINT : TIED_BID_POINT;
        debitPoint(conn, gid, bid);
        upsertBid(conn, cycleKey, ZONE_ID, gid, bid, nowSec);
      }
      try (PreparedStatement ps = conn.prepareStatement("DELETE FROM guild_siege_stats WHERE guild_id=?")) {
        ps.setInt(1, dissolvedGuildId);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement("DELETE FROM game_guild WHERE id=?")) {
        ps.setInt(1, dissolvedGuildId);
        ps.executeUpdate();
      }
    }
  }

  private static RaceCounters run32ThreadTiedBidRace(Fixture fx, boolean guarded) throws Exception {
    RaceCounters counters = new RaceCounters(
        new AtomicInteger(), new AtomicInteger(), new AtomicInteger(), new AtomicInteger());
    CyclicBarrier barrier = new CyclicBarrier(TIED_THREADS);
    ExecutorService pool = Executors.newFixedThreadPool(TIED_THREADS);
    try {
      for (int i = 0; i < TIED_THREADS; i++) {
        final GuildActor actor = fx.guilds().get(i);
        pool.submit(() -> executeWorker(fx, actor, guarded, barrier, counters));
      }
      pool.shutdown();
      check(pool.awaitTermination(30, TimeUnit.SECONDS), "32-thread race completed within 30s");
    } finally {
      pool.shutdownNow();
    }
    return counters;
  }

  private static void executeWorker(
      Fixture fx, GuildActor actor, boolean guarded, CyclicBarrier barrier, RaceCounters counters) {
    try {
      barrier.await(10, TimeUnit.SECONDS);
      int result = guarded
          ? executeGuardedBid(fx, actor, TIED_BID_POINT)
          : executeBaselineBid(fx, actor, TIED_BID_POINT);
      if (result == 0) {
        counters.accepted().incrementAndGet();
      } else if (result == L087_SiegeBidConservationGuard.RESULT_BID_TOO_LOW) {
        counters.rejectedBidTooLow().incrementAndGet();
      }
    } catch (Throwable err) {
      if (isSqliteBusy(err)) {
        counters.sqliteBusy().incrementAndGet();
      } else {
        counters.unexpectedErrors().incrementAndGet();
      }
    }
  }

  private static int executeBaselineBid(Fixture fx, GuildActor actor, int bidPoint) {
    Map<String, Object> ov = new LinkedHashMap<>();
    byte[] body = new PacketWriter()
        .u32(Integer.toUnsignedLong(ZONE_ID))
        .u32(Integer.toUnsignedLong(bidPoint))
        .toByteArray();
    GuildExpeditionService.handlePacket(
        fx.dao(), actor.characterId(), null,
        new Packet(GuildExpeditionService.OP_GUILD_BID_SIEGE, body), ov);
    Object res = ov.get("Result");
    return res instanceof Number n ? n.intValue() : -1;
  }

  private static int executeGuardedBid(Fixture fx, GuildActor actor, int bidPoint) {
    long now = System.currentTimeMillis();
    String cycleKey = GuildExpeditionService.siegeCycleKey(now);
    try {
      fx.dao().runAtomic(true, conn -> {
        long prevBid = readExistingBid(conn, cycleKey, ZONE_ID, actor.guildId());
        L087_SiegeBidConservationGuard.requireBidExceedsZoneHighest(conn, cycleKey, ZONE_ID, bidPoint);
        long delta = (long) bidPoint - prevBid;
        if (!debitPoint(conn, actor.guildId(), delta)) {
          throw new BusinessRejectionException("INSUFFICIENT_POINT");
        }
        upsertBid(conn, cycleKey, ZONE_ID, actor.guildId(), bidPoint, now / 1000L);
        L087_SiegeBidConservationGuard.settleAndRefundLoserBids(conn, cycleKey, ZONE_ID, actor.guildId());
        return null;
      });
      return L087_SiegeBidConservationGuard.RESULT_OK;
    } catch (BusinessRejectionException rejected) {
      return mapBidRejection(rejected.getMessage());
    }
  }

  private static int mapBidRejection(String reason) {
    if (L087_SiegeBidConservationGuard.ERR_INVALID_PARAM.equals(reason)) {
      return L087_SiegeBidConservationGuard.RESULT_INVALID_PARAM;
    }
    if (L087_SiegeBidConservationGuard.ERR_BID_TOO_LOW.equals(reason)) {
      return L087_SiegeBidConservationGuard.RESULT_BID_TOO_LOW;
    }
    return 4;
  }

  private static Fixture createFixture(Database db, int guildCount, long initPoint) throws Exception {
    db.applySchema();
    seedTables(db);
    AccountDao accounts = new AccountDao(db);
    CharacterDao characters = new CharacterDao(db);
    List<GuildActor> guilds = new ArrayList<>(guildCount);
    for (int i = 1; i <= guildCount; i++) {
      var acc = accounts.findOrCreate("l087_bid_acc_" + i, "");
      var ch = characters.create(acc.id(), 0, "L087BidMaster" + i, 11);
      int charId = Math.toIntExact(ch.id());
      int guildId = insertGuildMemberAndStats(db, i, charId, initPoint);
      guilds.add(new GuildActor(guildId, charId));
    }
    return new Fixture(db, new P12WaveStateDao(db), guilds);
  }

  private static void seedTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id TEXT NOT NULL UNIQUE,"
          + "promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER,"
          + "level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL,"
          + "novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,"
          + "notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',"
          + "notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,"
          + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member("
          + "character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,grade TEXT NOT NULL,"
          + "memo TEXT NOT NULL DEFAULT '',title TEXT NOT NULL DEFAULT '',"
          + "contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_siege_bid ("
          + "cycle_key TEXT NOT NULL, zone_id INTEGER NOT NULL, "
          + "guild_id INTEGER NOT NULL, bid_point INTEGER NOT NULL, "
          + "updated_at INTEGER NOT NULL, PRIMARY KEY (cycle_key, zone_id, guild_id))");
      st.execute("CREATE TABLE IF NOT EXISTS guild_siege_stats ("
          + "guild_id INTEGER PRIMARY KEY, point INTEGER NOT NULL DEFAULT 0, "
          + "attack_win_count INTEGER NOT NULL DEFAULT 0, "
          + "defence_win_count INTEGER NOT NULL DEFAULT 0, "
          + "weekly_donate_war_point INTEGER NOT NULL DEFAULT 0, "
          + "weekly_donate_war_point_time INTEGER NOT NULL DEFAULT 0)");
    }
  }

  private static int insertGuildMemberAndStats(
      Database db, int idx, int characterId, long initPoint) throws SQLException {
    int guildId;
    try (Connection conn = db.open()) {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO game_guild(guild_id,master_character_id,level,capacity,novice) VALUES(?,?,5,50,0)",
          Statement.RETURN_GENERATED_KEYS)) {
        ps.setString(1, "L087BidGuild_" + idx);
        ps.setInt(2, characterId);
        ps.executeUpdate();
        try (ResultSet keys = ps.getGeneratedKeys()) {
          check(keys.next(), "guild id generated");
          guildId = keys.getInt(1);
        }
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(?,?, 'MASTER', ?)")) {
        ps.setInt(1, characterId);
        ps.setInt(2, guildId);
        ps.setLong(3, System.currentTimeMillis() / 1000L);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO guild_siege_stats(guild_id,point) VALUES(?,?)")) {
        ps.setInt(1, guildId);
        ps.setLong(2, initPoint);
        ps.executeUpdate();
      }
    }
    return guildId;
  }

  private static long readExistingBid(Connection conn, String cycleKey, int zoneId, int guildId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT bid_point FROM guild_siege_bid WHERE cycle_key=? AND zone_id=? AND guild_id=?")) {
      ps.setString(1, cycleKey);
      ps.setInt(2, zoneId);
      ps.setInt(3, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static boolean debitPoint(Connection conn, int guildId, long delta) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE guild_siege_stats SET point=point-? WHERE guild_id=? AND point>=?")) {
      ps.setLong(1, delta);
      ps.setInt(2, guildId);
      ps.setLong(3, delta);
      return ps.executeUpdate() == 1;
    }
  }

  private static void upsertBid(
      Connection conn, String cycleKey, int zoneId, int guildId, int bidPoint, long nowSec)
      throws SQLException {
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
  }

  private static long queryGuildPoint(Database db, int guildId) throws SQLException {
    return queryLong(db, "SELECT COALESCE(MAX(point),0) FROM guild_siege_stats WHERE guild_id=" + guildId);
  }

  private static long queryTotalGuildPoints(Database db) throws SQLException {
    return queryLong(db, "SELECT COALESCE(SUM(point),0) FROM guild_siege_stats");
  }

  private static long queryTotalZoneBidPoints(Database db, String cycleKey, int zoneId)
      throws SQLException {
    return queryLong(db, "SELECT COALESCE(SUM(bid_point),0) FROM guild_siege_bid "
        + "WHERE cycle_key='" + cycleKey + "' AND zone_id=" + zoneId);
  }

  private static long queryZoneBidCount(Database db, String cycleKey, int zoneId) throws SQLException {
    return queryLong(db, "SELECT COUNT(*) FROM guild_siege_bid "
        + "WHERE cycle_key='" + cycleKey + "' AND zone_id=" + zoneId);
  }

  private static long queryLoserBidCount(Database db, String cycleKey, int zoneId, int winnerGuildId)
      throws SQLException {
    return queryLong(db, "SELECT COUNT(*) FROM guild_siege_bid "
        + "WHERE cycle_key='" + cycleKey + "' AND zone_id=" + zoneId + " AND guild_id!=" + winnerGuildId);
  }

  private static long querySumLoserBidPoints(
      Database db, String cycleKey, int zoneId, int winnerGuildId) throws SQLException {
    return queryLong(db, "SELECT COALESCE(SUM(bid_point),0) FROM guild_siege_bid "
        + "WHERE cycle_key='" + cycleKey + "' AND zone_id=" + zoneId + " AND guild_id!=" + winnerGuildId);
  }

  private static long querySumAliveLoserPoints(
      Database db, int winnerGuildId, int dissolvedGuildId) throws SQLException {
    return queryLong(db, "SELECT COALESCE(SUM(point),0) FROM guild_siege_stats "
        + "WHERE guild_id!=" + winnerGuildId + " AND guild_id!=" + dissolvedGuildId);
  }

  private static boolean isSqliteBusy(Throwable err) {
    for (Throwable cur = err; cur != null; cur = cur.getCause()) {
      String msg = cur.getMessage();
      if (msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"))) {
        return true;
      }
    }
    return false;
  }

  private static long queryLong(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
