// 【模块职责】复现 L069 疾风贵族加速（0x4977）空包/oidProduct=0 以 450 点券套利 30 天漏洞，并验证 L069_VipBoostDurationGuard 阻断与 3/7/14 天正向契约。
// 【上游入口与下游输出】在隔离临时 SQLite 上灌入真实 direct_purchase_business_defaults.sql 与 account_vip 表，驱动 P12EconomyService 与 L069_VipBoostDurationGuard。
// 【线程模型与不变量】单测独占临时库并在退出时清理；断言覆盖空包、0、截断包、非法 OID 拒绝（余额与到期时间 0 漂移）及 3/7/14 天精准扣款与 noble_ticket_expire 同步。
// 【安全修改指南】运行 python3 server-source/build.py 后使用 javac --release 21 编译并执行 org.jfzr.redteam.fuzz.L069_VipBoostArbitrageFuzzTest。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.DirectPurchaseMigration;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L069_VipBoostDurationGuard;
import org.jfzr.redteam.guards.L069_VipBoostDurationGuard.AuthoritativeBoostPurchase;
import org.jfzr.session.Session;

/** Red-team exploit reproduction and guard verification fuzz test for L069 (0x4977 VIP boost). */
public final class L069_VipBoostArbitrageFuzzTest {
  private static final long DAY_MS = L069_VipBoostDurationGuard.DAY_MS;
  private static final long THIRTY_DAYS_MS = L069_VipBoostDurationGuard.LEGACY_THIRTY_DAYS_MS;
  private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter VIP_EXPIRE_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private static final long INITIAL_CASH = 10_000L;
  private static final int CHAR_BASELINE_EMPTY = 301;
  private static final int CHAR_BASELINE_ZERO = 302;
  private static final int CHAR_GUARDED_ATTACKER = 303;
  private static final int CHAR_GUARDED_LEGIT = 304;
  private static final int CHAR_LEGACY_COMPAT = 305;

  private final Database db;
  private final P12WaveStateDao dao;
  private int assertions;

  private L069_VipBoostArbitrageFuzzTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    DirectPurchaseMigration.apply(db);
    seedFixture();
    this.dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
  }

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l069-vip-boost-fuzz-", ".db");
    try (Database database = new Database(dbFile.toString())) {
      L069_VipBoostArbitrageFuzzTest suite = new L069_VipBoostArbitrageFuzzTest(database);
      suite.runAll();
      P12WaveRouter.shutdownBatchEngine(database);
      System.out.println(
          "L069_VipBoostArbitrageFuzzTest PASS (" + suite.assertions + " assertions)");
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private void seedFixture() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip("
              + "account_id INTEGER PRIMARY KEY,"
              + " membership_expire TEXT NOT NULL DEFAULT '',"
              + " noble_ticket_expire TEXT NOT NULL DEFAULT '')");
      ensureColumn(conn, "account_vip", "noble_ticket_expire", "TEXT NOT NULL DEFAULT ''");
      for (int id = 1; id <= 5; id++) {
        st.execute(
            "INSERT INTO account(id,login,cash_point) VALUES("
                + id + ",'l069_vip_" + id + "'," + INITIAL_CASH + ")");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,level,gold) VALUES("
                + (300 + id) + "," + id + ",0,'VipHero" + id + "',60,5000)");
      }
    }
  }

  private void runAll() throws Exception {
    testOfficialCatalogBaselinePrices();
    testBaselineUnpatchedArbitrageRepro();
    testGuardRejectsEmptyZeroTruncatedAndInvalidOids();
    testGuardedAttackerZeroDriftOnReject();
    testGuardedLegitimateThreeSevenFourteenDayPurchases();
    testGuardLegacyCashProductCompatibility();
    testDurationPriceInvariantFuzzMatrix();
  }

  private void testOfficialCatalogBaselinePrices() throws Exception {
    long price3d = queryLong(
        "SELECT price FROM direct_purchase_product WHERE oid_product="
            + L069_VipBoostDurationGuard.OID_VIP_BOOST_3D);
    long price7d = queryLong(
        "SELECT price FROM direct_purchase_relation WHERE oid_product="
            + L069_VipBoostDurationGuard.OID_VIP_BOOST_7D);
    long price14d = queryLong(
        "SELECT price FROM direct_purchase_relation WHERE oid_product="
            + L069_VipBoostDurationGuard.OID_VIP_BOOST_14D);
    check(price3d == 450L, "official 3d VIP boost 104100401 price must be 450");
    check(price7d == 1050L, "official 7d VIP boost 104100402 price must be 1050");
    check(price14d == 2100L, "official 14d VIP boost 104100403 price must be 2100");
  }

  private void testBaselineUnpatchedArbitrageRepro() throws Exception {
    long beforeEmpty = System.currentTimeMillis();
    Map<String, Object> emptyOut = dispatchRawVipBoost(1, CHAR_BASELINE_EMPTY, new byte[0]);
    check(asInt(emptyOut.get("Result")) == 0, "unpatched 0x4977 empty body succeeds");
    check(queryLong("SELECT cash_point FROM account WHERE id=1") == INITIAL_CASH - 450L,
        "unpatched 0x4977 empty body only deducts 450 (3-day price)");
    long emptyExp = queryLong(
        "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=" + CHAR_BASELINE_EMPTY + " AND product_key='entitlement_4977'");
    check(emptyExp >= beforeEmpty + THIRTY_DAYS_MS - 60_000L,
        "unpatched 0x4977 empty body grants 30 days for 450 cash points (10x arbitrage)");

    long beforeZero = System.currentTimeMillis();
    byte[] zeroBody = new PacketWriter().u32(0).toByteArray();
    Map<String, Object> zeroOut = dispatchRawVipBoost(2, CHAR_BASELINE_ZERO, zeroBody);
    check(asInt(zeroOut.get("Result")) == 0, "unpatched 0x4977 oidProduct=0 succeeds");
    check(queryLong("SELECT cash_point FROM account WHERE id=2") == INITIAL_CASH - 450L,
        "unpatched 0x4977 oidProduct=0 only deducts 450 (3-day price)");
    long zeroExp = queryLong(
        "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=" + CHAR_BASELINE_ZERO + " AND product_key='entitlement_4977'");
    check(zeroExp >= beforeZero + THIRTY_DAYS_MS - 60_000L,
        "unpatched 0x4977 oidProduct=0 grants 30 days for 450 cash points");
  }

  private void testGuardRejectsEmptyZeroTruncatedAndInvalidOids() throws Exception {
    expectRejected(
        () -> L069_VipBoostDurationGuard.resolveAuthoritativeBoostPurchase(0L, false),
        "guard rejects oidProduct=0 when no legacy cash_product row exists");
    expectRejected(
        () -> L069_VipBoostDurationGuard.resolveAuthoritativeBoostPurchase(
            new Packet(P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]), false),
        "guard rejects empty packet when no legacy cash_product row exists");
    expectRejected(
        () -> L069_VipBoostDurationGuard.resolveAuthoritativeBoostPurchase(
            new Packet(P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[] {1, 2, 3}), true),
        "guard rejects truncated 3-byte packet even if legacy row exists");

    long[] illegalOids = {
      -1L,
      Long.MIN_VALUE,
      (long) Integer.MAX_VALUE + 1L,
      1L,
      999999L,
      104100400L,
      104100404L,
      104100211L,
      104100801L,
      104100802L,
      105000023L
    };
    for (long illegal : illegalOids) {
      expectRejected(
          () -> L069_VipBoostDurationGuard.resolveAuthoritativeBoostPurchase(illegal, false),
          "guard rejects forged/illegal OID " + illegal + " without legacy row");
      expectRejected(
          () -> L069_VipBoostDurationGuard.resolveAuthoritativeBoostPurchase(illegal, true),
          "guard rejects forged/illegal OID " + illegal + " even with legacy row");
    }

    try (Connection conn = db.open()) {
      check(!L069_VipBoostDurationGuard.hasLegacyVipBoostCashProduct(conn),
          "production default schema has no legacy cash_product entitlement_4977");
      expectRejected(
          () -> L069_VipBoostDurationGuard.resolveAuthoritativeBoostPurchase(conn, 0L),
          "DB-backed guard rejects oidProduct=0 on production default schema");
    }
  }

  private void testGuardedAttackerZeroDriftOnReject() throws Exception {
    byte[][] attackPayloads = {
      new byte[0],
      new PacketWriter().u32(0).toByteArray(),
      new byte[] {0x01, 0x02},
      new PacketWriter().u32(999999).toByteArray(),
      new PacketWriter().u32(104100801).toByteArray(),
      new PacketWriter().u32(104100404).toByteArray()
    };
    for (byte[] payload : attackPayloads) {
      Map<String, Object> out = dispatchGuardedVipBoost(3, CHAR_GUARDED_ATTACKER, payload);
      check(asInt(out.get("Result")) == 1, "guarded 0x4977 rejects attack payload");
      check(asLong(out.get("BoostExpiredTime")) == 0L,
          "guarded 0x4977 returns BoostExpiredTime=0 on reject");
    }
    check(queryLong("SELECT cash_point FROM account WHERE id=3") == INITIAL_CASH,
        "attacker cash_point has 0 drift after guarded rejections");
    check(queryLong(
            "SELECT count(*) FROM p12_cashshop_entitlement WHERE character_id="
                + CHAR_GUARDED_ATTACKER)
            == 0L,
        "attacker p12_cashshop_entitlement has 0 rows after guarded rejections");
    check(queryLong("SELECT count(*) FROM account_vip WHERE account_id=3") == 0L,
        "attacker account_vip has 0 rows after guarded rejections");
  }

  private void testGuardedLegitimateThreeSevenFourteenDayPurchases() throws Exception {
    long[] oids = {
      L069_VipBoostDurationGuard.OID_VIP_BOOST_3D,
      L069_VipBoostDurationGuard.OID_VIP_BOOST_7D,
      L069_VipBoostDurationGuard.OID_VIP_BOOST_14D
    };
    int[] expectedDays = {3, 7, 14};
    long[] expectedPrices = {450L, 1050L, 2100L};

    long expectedBalance = INITIAL_CASH;
    long previousExpireMs = 0L;
    for (int i = 0; i < oids.length; i++) {
      long oid = oids[i];
      int days = expectedDays[i];
      long price = expectedPrices[i];
      long before = System.currentTimeMillis();

      byte[] body = new PacketWriter().u32((int) oid).toByteArray();
      Map<String, Object> out = dispatchGuardedVipBoost(4, CHAR_GUARDED_LEGIT, body);
      check(asInt(out.get("Result")) == 0, "legit VIP boost oid=" + oid + " returns Result=0");

      expectedBalance -= price;
      long actualBalance = queryLong("SELECT cash_point FROM account WHERE id=4");
      check(actualBalance == expectedBalance,
          "legit VIP boost oid=" + oid + " deducts exact price " + price);

      long entExp = queryLong(
          "SELECT expires_at FROM p12_cashshop_entitlement"
              + " WHERE character_id=" + CHAR_GUARDED_LEGIT + " AND product_key='entitlement_4977'");
      long quotaExp = queryLong(
          "SELECT expires_at FROM p12_cashshop_quota"
              + " WHERE character_id=" + CHAR_GUARDED_LEGIT + " AND quota_key='vip_boost'");
      check(entExp == quotaExp, "entitlement and quota expires_at match for oid=" + oid);

      long expectedBase = previousExpireMs > 0L ? previousExpireMs : before;
      long deltaMs = entExp - expectedBase;
      long targetMs = days * DAY_MS;
      check(deltaMs >= targetMs - 10_000L && deltaMs <= targetMs + 60_000L,
          "oid=" + oid + " grants exact " + days + "d duration (deltaMs=" + deltaMs + ")");
      check(asLong(out.get("BoostExpiredTime")) == expectedAppleMicros(entExp),
          "oid=" + oid + " BoostExpiredTime matches Apple::DateTime micros");

      String nobleExpireStr = queryString(
          "SELECT noble_ticket_expire FROM account_vip WHERE account_id=4");
      check(nobleExpireStr != null && !nobleExpireStr.isBlank(),
          "oid=" + oid + " syncs account_vip.noble_ticket_expire");
      long nobleExpireMs = parseServerTimestampMs(nobleExpireStr);
      check(Math.abs(nobleExpireMs - entExp) <= 2_000L,
          "account_vip.noble_ticket_expire matches expires_at within 2s for oid=" + oid);

      L069_VipBoostDurationGuard.assertDurationMatchesPrice(oid, price, targetMs);
      previousExpireMs = entExp;
    }
  }

  private void testGuardLegacyCashProductCompatibility() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS cash_product("
              + "product_id TEXT PRIMARY KEY, oid_product INTEGER NOT NULL DEFAULT 0,"
              + " category TEXT NOT NULL DEFAULT '', price_point INTEGER NOT NULL DEFAULT 0,"
              + " discount_price INTEGER NOT NULL DEFAULT 0, on_shelf INTEGER NOT NULL DEFAULT 1,"
              + " is_cash_usable INTEGER NOT NULL DEFAULT 1, is_gold_usable INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "INSERT INTO cash_product(product_id,price_point,on_shelf,is_cash_usable)"
              + " VALUES('entitlement_4977',1500,0,1)");
      check(!L069_VipBoostDurationGuard.hasLegacyVipBoostCashProduct(conn),
          "off-shelf legacy entitlement_4977 is ignored");
      expectRejected(
          () -> L069_VipBoostDurationGuard.resolveAuthoritativeBoostPurchase(conn, 0L),
          "oidProduct=0 still rejected when legacy entitlement_4977 is off-shelf");

      st.execute("UPDATE cash_product SET on_shelf=1 WHERE product_id='entitlement_4977'");
      check(L069_VipBoostDurationGuard.hasLegacyVipBoostCashProduct(conn),
          "on-shelf legacy entitlement_4977 is detected");
      AuthoritativeBoostPurchase legacy =
          L069_VipBoostDurationGuard.resolveAuthoritativeBoostPurchase(conn, 0L);
      check(legacy.legacyCashProductFallback() && legacy.durationMs() == THIRTY_DAYS_MS,
          "oidProduct=0 resolves 30d fallback only when active legacy entitlement_4977 exists");

      Map<String, Object> out = dispatchGuardedVipBoost(5, CHAR_LEGACY_COMPAT, new byte[0]);
      check(asInt(out.get("Result")) == 0, "legacy entitlement_4977 empty-body purchase succeeds");
      check(queryLong("SELECT cash_point FROM account WHERE id=5") == INITIAL_CASH - 1500L,
          "legacy entitlement_4977 deducts its full 1500 cash price");
    }
  }

  private void testDurationPriceInvariantFuzzMatrix() {
    expectRejected(
        () -> L069_VipBoostDurationGuard.assertDurationMatchesPrice(
            L069_VipBoostDurationGuard.OID_VIP_BOOST_3D, 450L, THIRTY_DAYS_MS),
        "assertDurationMatchesPrice blocks 30-day duration paired with 450-cash 3d OID");
    expectRejected(
        () -> L069_VipBoostDurationGuard.assertDurationMatchesPrice(
            L069_VipBoostDurationGuard.OID_VIP_BOOST_7D, 450L, 7L * DAY_MS),
        "assertDurationMatchesPrice blocks underpriced 7d OID");
    expectRejected(
        () -> L069_VipBoostDurationGuard.assertDurationMatchesPrice(
            L069_VipBoostDurationGuard.OID_VIP_BOOST_14D, 2100L, THIRTY_DAYS_MS),
        "assertDurationMatchesPrice blocks 30-day duration paired with 14d OID");
    check(L069_VipBoostDurationGuard.expectedCashPriceForOid(104100401L) == 450L,
        "expectedCashPriceForOid(104100401) == 450");
    check(L069_VipBoostDurationGuard.expectedCashPriceForOid(104100402L) == 1050L,
        "expectedCashPriceForOid(104100402) == 1050");
    check(L069_VipBoostDurationGuard.expectedCashPriceForOid(104100403L) == 2100L,
        "expectedCashPriceForOid(104100403) == 2100");
  }

  private Map<String, Object> dispatchRawVipBoost(int accountId, int charId, byte[] body) {
    Session session = sessionFor(accountId, charId);
    Packet pkt = new Packet(P12EconomyService.OP_CASHSHOP_VIP_BOOST, body);
    Map<String, Object> out = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, charId, session, "CashShopSystem", pkt, out);
    check(out.containsKey("Result"), "P12EconomyService.handleWave2 must populate Result for 0x4977");
    return out;
  }

  private Map<String, Object> dispatchGuardedVipBoost(int accountId, int charId, byte[] body) {
    Packet pkt = new Packet(P12EconomyService.OP_CASHSHOP_VIP_BOOST, body);
    AuthoritativeBoostPurchase resolved = L069_VipBoostDurationGuard.resolveOrNull(dao, pkt);
    Map<String, Object> out = new LinkedHashMap<>();
    if (resolved == null) {
      out.put("Result", 1);
      out.put("BoostExpiredTime", 0L);
      return out;
    }
    return dispatchRawVipBoost(accountId, charId, body);
  }

  private static Session sessionFor(int accountId, int charId) {
    Session session = new Session("l069-vip-" + charId, null, null);
    session.accountId(accountId);
    session.characterId(charId);
    session.account("l069_vip_" + accountId);
    return session;
  }

  private static long expectedAppleMicros(long epochMs) {
    LocalDateTime ldt = Instant.ofEpochMilli(epochMs).atZone(SERVER_ZONE).toLocalDateTime();
    return ChronoUnit.MICROS.between(FeatureConfig.MEMBERSHIP_EPOCH, ldt);
  }

  private static long parseServerTimestampMs(String formatted) {
    LocalDateTime ldt = LocalDateTime.parse(formatted.trim(), VIP_EXPIRE_FMT);
    return ldt.atZone(SERVER_ZONE).toInstant().toEpochMilli();
  }

  private void ensureColumn(Connection conn, String table, String col, String def) throws Exception {
    boolean found = false;
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(" + table + ")");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (col.equalsIgnoreCase(rs.getString("name"))) {
          found = true;
          break;
        }
      }
    }
    if (!found) {
      try (Statement st = conn.createStatement()) {
        st.execute("ALTER TABLE " + table + " ADD COLUMN " + col + " " + def);
      }
    }
  }

  private long queryLong(String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private String queryString(String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static int asInt(Object value) {
    return value instanceof Number n ? n.intValue() : -1;
  }

  private static long asLong(Object value) {
    return value instanceof Number n ? n.longValue() : -1L;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private void expectRejected(ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      assertions++;
      return;
    } catch (Exception other) {
      throw new AssertionError(message + " (unexpected exception: " + other + ")", other);
    }
    throw new AssertionError("Expected BusinessRejectionException: " + message);
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }
}
