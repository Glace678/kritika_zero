// 【模块职责】32 线程复现公会攻城零扣款刷分漏洞（SCENARIO_6）并验证 L087 原子扣款防线胶囊的经济守恒与零 SQLITE_BUSY。
// 【上游入口与下游输出】在隔离临时 SQLite 库上驱动 GuildExpeditionService 基线路径与 L087_GuildSiegeDebitGuard 防线路径。
// 【线程模型与不变量】32 线程 CyclicBarrier 同步冲锋；断言零资产 0 成功、有资产 (初始-剩余)==(攻城点+最高出价) 误差为 0 且无负余额。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整攻城捐献/竞价扣款逻辑后编译并独立运行本类回归验证。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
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
import org.jfzr.redteam.guards.L087_GuildSiegeDebitGuard;
import org.jfzr.redteam.guards.L087_GuildSiegeDebitGuard.DonateCurrency;

public final class L087_GuildSiegeDebitRaceTest {
  private static final int TOTAL_THREADS = 32;
  private static final int DONATE_THREADS = 16;
  private static final int BID_THREADS = 16;
  private static final int ZONE_ID = 101;
  private static final int BASELINE_STEP = 10_000;
  private static final long FUNDED_INIT_GOLD = 50_000L;

  private L087_GuildSiegeDebitRaceTest() {}

  private record Fixture(Database db, P12WaveStateDao dao, int accountId, int characterId, int guildId) {}

  private record RaceCounters(AtomicInteger donateOk, AtomicInteger bidOk, AtomicInteger sqliteBusy,
      AtomicInteger unexpectedErrors) {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l087-siege-debit-race-");
    runBaselineScenario6Reproduction(tempDir.resolve("baseline_scenario6.db"));
    runGuardZeroAssetInterception(tempDir.resolve("guard_zero_asset.db"));
    runGuardFundedConservation32T(tempDir.resolve("guard_funded_32t.db"));
    runGuardMultiCurrencyAndBoundaryChecks(tempDir.resolve("guard_currencies.db"));
    System.out.println("PASS: L087_GuildSiegeDebitRaceTest");
  }

  private static void runBaselineScenario6Reproduction(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      Fixture fx = createFixture(db, 0L, 0L, 0L, 0L);
      RaceCounters counters = run32ThreadRace(fx, false, DonateCurrency.GOLD, BASELINE_STEP, BASELINE_STEP);
      long gold = queryLong(db, "SELECT gold FROM game_character WHERE id=" + fx.characterId());
      long dia = queryLong(db, "SELECT dia FROM game_character WHERE id=" + fx.characterId());
      long cashPoint = queryLong(db, "SELECT cash_point FROM account WHERE id=" + fx.accountId());
      long guildPoint = queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + fx.guildId());
      long weeklyDonate = queryLong(db,
          "SELECT weekly_donate_war_point FROM guild_siege_stats WHERE guild_id=" + fx.guildId());
      long memberTotal = queryLong(db,
          "SELECT total_siege_point FROM guild_siege_member_progress WHERE character_id=" + fx.characterId());
      long highestBid = queryLong(db,
          "SELECT COALESCE(MAX(bid_point),0) FROM guild_siege_bid WHERE guild_id=" + fx.guildId());

      System.out.printf(
          "[SEGMENT_1_BASELINE] donateOk=%d/16 bidOk=%d/16 guildPoint=%d weeklyDonate=%d "
              + "memberTotal=%d highestBid=%d gold=%d dia=%d cashPoint=%d sqliteBusy=%d%n",
          counters.donateOk().get(), counters.bidOk().get(), guildPoint, weeklyDonate,
          memberTotal, highestBid, gold, dia, cashPoint, counters.sqliteBusy().get());

      check(counters.unexpectedErrors().get() == 0, "baseline unexpected errors == 0");
      check(counters.sqliteBusy().get() == 0, "baseline sqliteBusy == 0");
      check(counters.donateOk().get() == DONATE_THREADS, "baseline zero-asset donateOk == 16");
      check(guildPoint == 160_000L, "baseline guildSiegePoint == 160000");
      check(weeklyDonate == 160_000L, "baseline weeklyDonateWarPoint == 160000");
      check(memberTotal == 160_000L, "baseline memberTotalSiegePoint == 160000");
      check(highestBid == 160_000L, "baseline highestBidPoint == 160000");
      check(gold == 0L && dia == 0L && cashPoint == 0L, "baseline wallets remain 0");
    }
  }

  private static void runGuardZeroAssetInterception(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      Fixture fx = createFixture(db, 0L, 0L, 0L, 0L);
      RaceCounters counters = run32ThreadRace(fx, true, DonateCurrency.GOLD, BASELINE_STEP, BASELINE_STEP);
      long guildPoint = queryLong(db,
          "SELECT COALESCE(MAX(point),0) FROM guild_siege_stats WHERE guild_id=" + fx.guildId());
      long highestBid = queryLong(db,
          "SELECT COALESCE(MAX(bid_point),0) FROM guild_siege_bid WHERE guild_id=" + fx.guildId());
      long gold = queryLong(db, "SELECT gold FROM game_character WHERE id=" + fx.characterId());

      System.out.printf(
          "[SEGMENT_2_GUARD_ZERO] donateOk=%d/16 bidOk=%d/16 guildPoint=%d highestBid=%d gold=%d sqliteBusy=%d%n",
          counters.donateOk().get(), counters.bidOk().get(), guildPoint, highestBid,
          gold, counters.sqliteBusy().get());

      check(counters.unexpectedErrors().get() == 0, "zero-asset guard unexpected errors == 0");
      check(counters.sqliteBusy().get() == 0, "zero-asset guard sqliteBusy == 0");
      check(counters.donateOk().get() == 0, "zero-asset guard donateOk == 0/16");
      check(counters.bidOk().get() == 0, "zero-asset guard bidOk == 0/16");
      check(guildPoint == 0L, "zero-asset guard guild_siege_stats.point == 0");
      check(highestBid == 0L, "zero-asset guard highestBidPoint == 0");
      check(gold == 0L, "zero-asset guard gold remains 0");
    }
  }

  private static void runGuardFundedConservation32T(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      Fixture fx = createFixture(db, FUNDED_INIT_GOLD, 0L, 0L, 0L);
      RaceCounters counters = run32ThreadRace(fx, true, DonateCurrency.GOLD, 5_000, 3_000);
      long finalGold = queryLong(db, "SELECT gold FROM game_character WHERE id=" + fx.characterId());
      long guildPoint = queryLong(db,
          "SELECT COALESCE(MAX(point),0) FROM guild_siege_stats WHERE guild_id=" + fx.guildId());
      long highestBid = queryLong(db,
          "SELECT COALESCE(MAX(bid_point),0) FROM guild_siege_bid WHERE guild_id=" + fx.guildId());
      long spent = FUNDED_INIT_GOLD - finalGold;
      long accounted = guildPoint + highestBid;
      long drift = spent - accounted;

      System.out.printf(
          "[SEGMENT_3_GUARD_FUNDED] initGold=%d finalGold=%d spent=%d guildPoint=%d "
              + "highestBid=%d drift=%d donateOk=%d/16 bidOk=%d/16 sqliteBusy=%d%n",
          FUNDED_INIT_GOLD, finalGold, spent, guildPoint, highestBid, drift,
          counters.donateOk().get(), counters.bidOk().get(), counters.sqliteBusy().get());

      check(counters.unexpectedErrors().get() == 0, "funded guard unexpected errors == 0");
      check(counters.sqliteBusy().get() == 0, "funded guard sqliteBusy == 0");
      check(finalGold >= 0L, "funded guard finalGold >= 0");
      check(guildPoint >= 0L, "funded guard guildPoint >= 0");
      check(highestBid >= 0L, "funded guard highestBid >= 0");
      check(spent > 0L, "funded guard actually debited player currency");
      check(drift == 0L, "conservation drift must be 0, got " + drift);
    }
  }

  private static void runGuardMultiCurrencyAndBoundaryChecks(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      Fixture fx = createFixture(db, 0L, 30_000L, 0L, 20_000L);
      RaceCounters diaCounters = run32ThreadRace(fx, true, DonateCurrency.DIA, 5_000, 2_000);
      long finalDia = queryLong(db, "SELECT dia FROM game_character WHERE id=" + fx.characterId());
      long pointAfterDia = queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + fx.guildId());
      long bidAfterDia = queryLong(db,
          "SELECT COALESCE(MAX(bid_point),0) FROM guild_siege_bid WHERE guild_id=" + fx.guildId());
      check(diaCounters.sqliteBusy().get() == 0 && diaCounters.unexpectedErrors().get() == 0,
          "DIA race clean");
      check((30_000L - finalDia) == (pointAfterDia + bidAfterDia), "DIA conservation drift == 0");

      long coinBefore = queryLong(db,
          "SELECT siege_coin FROM guild_siege_member_progress WHERE character_id=" + fx.characterId());
      boolean coinOk = executeGuardedDonate(fx, 7_500, DonateCurrency.SIEGE_COIN);
      boolean coinOverdraw = executeGuardedDonate(fx, 15_000, DonateCurrency.SIEGE_COIN);
      long coinAfter = queryLong(db,
          "SELECT siege_coin FROM guild_siege_member_progress WHERE character_id=" + fx.characterId());
      check(coinOk && !coinOverdraw && (coinBefore - coinAfter) == 7_500L,
          "SIEGE_COIN debit succeeds once and rejects overdraw");

      check(!executeGuardedDonate(fx, 0, DonateCurrency.GOLD), "amount=0 rejected");
      check(!executeGuardedDonate(fx, -100, DonateCurrency.DIA), "negative amount rejected");
      check(!executeGuardedBid(fx, (int) bidAfterDia), "equal bid rejected as BID_TOO_LOW");
    }
  }

  private static RaceCounters run32ThreadRace(
      Fixture fx, boolean guarded, DonateCurrency currency, int donateAmount, int bidStep)
      throws Exception {
    RaceCounters counters = new RaceCounters(
        new AtomicInteger(), new AtomicInteger(), new AtomicInteger(), new AtomicInteger());
    CyclicBarrier barrier = new CyclicBarrier(TOTAL_THREADS);
    ExecutorService pool = Executors.newFixedThreadPool(TOTAL_THREADS);
    try {
      for (int i = 0; i < TOTAL_THREADS; i++) {
        final int idx = i;
        pool.submit(() -> executeWorker(fx, guarded, currency, donateAmount, bidStep, idx, barrier, counters));
      }
      pool.shutdown();
      check(pool.awaitTermination(30, TimeUnit.SECONDS), "32-thread race finished within 30s");
    } finally {
      pool.shutdownNow();
    }
    return counters;
  }

  private static void executeWorker(
      Fixture fx, boolean guarded, DonateCurrency currency, int donateAmount, int bidStep,
      int idx, CyclicBarrier barrier, RaceCounters counters) {
    try {
      barrier.await(10, TimeUnit.SECONDS);
      if (idx < DONATE_THREADS) {
        boolean ok = guarded
            ? executeGuardedDonate(fx, donateAmount, currency)
            : executeBaselineDonate(fx, donateAmount);
        if (ok) {
          counters.donateOk().incrementAndGet();
        }
      } else {
        int bidPoint = (idx - DONATE_THREADS + 1) * bidStep;
        boolean ok = guarded
            ? executeGuardedBid(fx, bidPoint)
            : executeBaselineBid(fx, bidPoint);
        if (ok) {
          counters.bidOk().incrementAndGet();
        }
      }
    } catch (Throwable err) {
      if (isSqliteBusy(err)) {
        counters.sqliteBusy().incrementAndGet();
      } else {
        counters.unexpectedErrors().incrementAndGet();
      }
    }
  }

  private static boolean executeBaselineDonate(Fixture fx, int amount) {
    Map<String, Object> ov = new LinkedHashMap<>();
    byte[] body = new PacketWriter().u32(Integer.toUnsignedLong(amount)).toByteArray();
    GuildExpeditionService.handlePacket(
        fx.dao(), fx.characterId(), null,
        new Packet(GuildExpeditionService.OP_GUILD_DONATE_SIEGE_POINT, body), ov);
    return Integer.valueOf(0).equals(ov.get("Result"));
  }

  private static boolean executeBaselineBid(Fixture fx, int bidPoint) {
    Map<String, Object> ov = new LinkedHashMap<>();
    byte[] body = new PacketWriter()
        .u32(Integer.toUnsignedLong(ZONE_ID))
        .u32(Integer.toUnsignedLong(bidPoint))
        .toByteArray();
    GuildExpeditionService.handlePacket(
        fx.dao(), fx.characterId(), null,
        new Packet(GuildExpeditionService.OP_GUILD_BID_SIEGE, body), ov);
    return Integer.valueOf(0).equals(ov.get("Result"));
  }

  private static boolean executeGuardedDonate(Fixture fx, int amount, DonateCurrency currency) {
    long nowSec = System.currentTimeMillis() / 1000L;
    try {
      fx.dao().runAtomic(true, conn -> {
        L087_GuildSiegeDebitGuard.debitPlayerCurrencyForSiegeDonate(conn, fx.characterId(), amount, currency);
        applyDonateCredits(conn, fx.guildId(), fx.characterId(), amount, nowSec);
        return null;
      });
      return true;
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  private static boolean executeGuardedBid(Fixture fx, int bidPoint) {
    long now = System.currentTimeMillis();
    String cycleKey = siegeCycleKey(now);
    try {
      fx.dao().runAtomic(true, conn -> {
        long prevBid = readExistingBid(conn, cycleKey, ZONE_ID, fx.guildId());
        if (bidPoint <= prevBid) {
          throw new BusinessRejectionException(L087_GuildSiegeDebitGuard.ERR_BID_TOO_LOW);
        }
        L087_GuildSiegeDebitGuard.debitGuildSiegePointForBidDelta(conn, fx.guildId(), prevBid, bidPoint);
        upsertBid(conn, cycleKey, ZONE_ID, fx.guildId(), bidPoint, now / 1000L);
        return null;
      });
      return true;
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  private static void applyDonateCredits(
      Connection conn, int guildId, int characterId, int amount, long nowSec) throws SQLException {
    String statsSql = "INSERT INTO guild_siege_stats("
        + "guild_id,point,weekly_donate_war_point,weekly_donate_war_point_time) "
        + "VALUES(?,?,?,?) ON CONFLICT(guild_id) DO UPDATE SET "
        + "point=point+excluded.point, "
        + "weekly_donate_war_point=weekly_donate_war_point+excluded.weekly_donate_war_point, "
        + "weekly_donate_war_point_time=excluded.weekly_donate_war_point_time";
    try (PreparedStatement ps = conn.prepareStatement(statsSql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, amount);
      ps.setInt(3, amount);
      ps.setLong(4, nowSec);
      ps.executeUpdate();
    }
    String memberSql = "INSERT INTO guild_siege_member_progress("
        + "guild_id,character_id,total_siege_point,weekly_siege_point,weekly_donate_coin) "
        + "VALUES(?,?,?,?,?) ON CONFLICT(guild_id,character_id) DO UPDATE SET "
        + "total_siege_point=total_siege_point+excluded.total_siege_point, "
        + "weekly_siege_point=weekly_siege_point+excluded.weekly_siege_point, "
        + "weekly_donate_coin=weekly_donate_coin+excluded.weekly_donate_coin";
    try (PreparedStatement ps = conn.prepareStatement(memberSql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      ps.setInt(3, amount);
      ps.setInt(4, amount);
      ps.setInt(5, amount);
      ps.executeUpdate();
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

  private static Fixture createFixture(
      Database db, long initGold, long initDia, long initCashPoint, long initSiegeCoin)
      throws Exception {
    db.applySchema();
    seedTables(db);
    AccountDao accounts = new AccountDao(db);
    CharacterDao characters = new CharacterDao(db);
    var acc = accounts.findOrCreate("l087_siege_acc", "");
    var master = characters.create(acc.id(), 0, "L087SiegeMaster", 11);
    int accountId = Math.toIntExact(acc.id());
    int characterId = Math.toIntExact(master.id());
    int guildId = insertGuildAndMember(db, characterId);
    seedBalances(db, accountId, characterId, guildId, initGold, initDia, initCashPoint, initSiegeCoin);
    P12WaveStateDao dao = new P12WaveStateDao(db);
    return new Fixture(db, dao, accountId, characterId, guildId);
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
      st.execute("CREATE TABLE IF NOT EXISTS guild_siege_member_progress ("
          + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
          + "siege_coin INTEGER NOT NULL DEFAULT 0, "
          + "total_siege_point INTEGER NOT NULL DEFAULT 0, "
          + "weekly_siege_point INTEGER NOT NULL DEFAULT 0, "
          + "weekly_donate_coin INTEGER NOT NULL DEFAULT 0, "
          + "attended_zones TEXT NOT NULL DEFAULT '', PRIMARY KEY (guild_id, character_id))");
    }
  }

  private static int insertGuildAndMember(Database db, int characterId) throws SQLException {
    int guildId;
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_guild(guild_id,master_character_id,level,capacity,novice) VALUES('L087Guild',?,5,50,0)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, characterId);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        check(keys.next(), "guild id generated");
        guildId = keys.getInt(1);
      }
    }
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(?,?, 'MASTER', ?)")) {
      ps.setInt(1, characterId);
      ps.setInt(2, guildId);
      ps.setLong(3, System.currentTimeMillis() / 1000L);
      ps.executeUpdate();
    }
    return guildId;
  }

  private static void seedBalances(
      Database db, int accountId, int characterId, int guildId,
      long gold, long dia, long cashPoint, long siegeCoin) throws SQLException {
    try (Connection conn = db.open()) {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE game_character SET gold=?, dia=? WHERE id=?")) {
        ps.setLong(1, gold);
        ps.setLong(2, dia);
        ps.setInt(3, characterId);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE account SET cash_point=? WHERE id=?")) {
        ps.setLong(1, cashPoint);
        ps.setInt(2, accountId);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO guild_siege_member_progress(guild_id,character_id,siege_coin) VALUES(?,?,?)")) {
        ps.setInt(1, guildId);
        ps.setInt(2, characterId);
        ps.setLong(3, siegeCoin);
        ps.executeUpdate();
      }
    }
  }

  private static String siegeCycleKey(long epochMillis) {
    LocalDateTime utc = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC);
    int weekOfYear = (utc.getDayOfYear() - 1) / 7 + 1;
    return utc.getYear() + "-W" + String.format("%02d", weekOfYear);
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
