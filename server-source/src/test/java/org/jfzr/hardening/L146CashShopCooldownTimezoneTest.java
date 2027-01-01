// 【模块职责】回归验证商城购买/退款日志东八区时间落库与冷却时间戳时区解析。
// 【上游入口与下游输出】在隔离临时 SQLite 库中驱动 FeatureService、CashShopStore 与 CashShopCatalogPolicy。
// 【线程模型与不变量】所有测试数据均在临时目录合成，不触碰真实存档；失败即抛 AssertionError。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整时区口径或冷却解析后必须同步覆盖东八区落库、边界时刻与畸形输入。

package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;

public final class L146CashShopCooldownTimezoneTest {
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter TS_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final long MAX_CLOCK_SKEW_SECONDS = 10L;

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l146-cashshop-cooldown-tz-");
    try {
      verifySoloPurchaseLogAndCooldown(tempDir.resolve("solo.db"));
      verifyLegacyLogFallbackWithoutAtColumn(tempDir.resolve("legacy.db"));
      verifyTimestampFormatsAndFailClosed(tempDir.resolve("formats.db"));
      verifyCrossAccountIsolationAndMixedTimestampMax(tempDir.resolve("isolation_mixed.db"));
      System.out.println("L146CashShopCooldownTimezoneTest PASS");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifySoloPurchaseLogAndCooldown(Path dbPath) throws Exception {
    Properties soloProps = new Properties();
    soloProps.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(soloProps))) {
      initSchemaAndSeed(db);
      FeatureDb featureDb = new FeatureDb(db);
      FeatureService service = new FeatureService(featureDb);

      LocalDateTime beforePurchase = shanghaiNow();
      FeatureService.Result result = service.purchase(1L, 7L, "tz_item_deliver");
      LocalDateTime afterPurchase = shanghaiNow();
      require(result.ok(), "solo purchase must succeed: " + result.code() + " " + result.message());

      String deliverAt = queryLatestAt(db, "tz_item_deliver", "OK");
      assertWithinShanghaiWindow(deliverAt, beforePurchase, afterPurchase, "deliverAndDebit.at");

      LocalDateTime recordedAt = LocalDateTime.parse(deliverAt, TS_FMT);
      try (Connection conn = db.open()) {
        assertCooldown(conn, 1L, 7, "tz_item_deliver", 1, recordedAt.plusHours(16), false, 1L, "16h");
        assertCooldown(
            conn, 1L, 7, "tz_item_deliver", 1,
            recordedAt.plusHours(23).plusMinutes(59).plusSeconds(59), false, 1L, "23h59m59s");
        assertCooldown(conn, 1L, 7, "tz_item_deliver", 1, recordedAt.plusHours(24), true, 0L, "24h");
      }

      LocalDateTime beforeLog = shanghaiNow();
      invokeLogPurchase(featureDb, 1L, 7L, "tz_item_log", 120, 9880, "OK");
      LocalDateTime afterLog = shanghaiNow();
      String logAt = queryLatestAt(db, "tz_item_log", "OK");
      assertWithinShanghaiWindow(logAt, beforeLog, afterLog, "logPurchase.at");

      long storageId = queryLong(db, "SELECT id FROM character_cash_storage WHERE product_id='tz_item_deliver' LIMIT 1");
      LocalDateTime beforeRefund = shanghaiNow();
      try (Connection conn = db.open()) {
        boolean refunded = invokeCancelPurchaseInTx(conn, 1L, 7, storageId);
        require(refunded, "cancelPurchaseInTx must refund refundable item");
      }
      LocalDateTime afterRefund = shanghaiNow();
      String refundAt = queryLatestAt(db, "tz_item_deliver", "REFUND");
      assertWithinShanghaiWindow(refundAt, beforeRefund, afterRefund, "insertRefundLog.at");
    }
  }

  private static void verifyLegacyLogFallbackWithoutAtColumn(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      db.applySchema();
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
                + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
      }
      FeatureDb featureDb = new FeatureDb(db);
      invokeLogPurchase(featureDb, 1L, 7L, "legacy_item", 0, 500, "OK");
      long count = queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log WHERE product_id='legacy_item'");
      require(count == 1L, "legacy cash_purchase_log without at column should still insert");
    }
  }

  private static void verifyTimestampFormatsAndFailClosed(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      initSchemaAndSeed(db);
      LocalDateTime expectedShanghai = LocalDateTime.of(2026, 12, 31, 10, 0, 0);
      Instant expectedInstant = expectedShanghai.atZone(SHANGHAI).toInstant();
      String epochSec = Long.toString(expectedInstant.getEpochSecond());
      String epochMilli = Long.toString(expectedInstant.toEpochMilli());

      try (Connection conn = db.open()) {
        assertParsedAndCooldown(conn, "fmt_utc_z", "2026-12-31T02:00:00Z", expectedShanghai);
        assertParsedAndCooldown(conn, "fmt_plus8", "2026-12-31T10:00:00+08:00", expectedShanghai);
        assertParsedAndCooldown(conn, "fmt_minus5", "2026-12-30T21:00:00-05:00", expectedShanghai);
        assertParsedAndCooldown(conn, "fmt_naive", "2026-12-31 10:00:00", expectedShanghai);
        assertParsedAndCooldown(conn, "fmt_sec", epochSec, expectedShanghai);
        assertParsedAndCooldown(conn, "fmt_milli", epochMilli, expectedShanghai);

        assertMalformedFailClosed(conn, "fmt_bad_text", "not-a-timestamp");
        assertMalformedFailClosed(conn, "fmt_bad_iso", "2026-12-31T99:00:00Z");
        assertMalformedFailClosed(conn, "fmt_blank", "   ");
      }
    }
  }

  private static void verifyCrossAccountIsolationAndMixedTimestampMax(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      initSchemaAndSeed(db);
      LocalDateTime dec31 = LocalDateTime.of(2026, 12, 31, 10, 0, 0);
      Instant dec31Instant = dec31.atZone(SHANGHAI).toInstant();
      String epochSec = Long.toString(dec31Instant.getEpochSecond());
      String epochMilli = Long.toString(dec31Instant.toEpochMilli());

      try (Connection conn = db.open()) {
        // 1. Account B has character_id=0 purchase log; Account A querying with characterId=0 must NOT be poisoned
        insertRawLog(conn, 2L, 0, "iso_prod", "2026-12-31 10:00:00");
        assertCooldown(
            conn, 1L, 0, "iso_prod", 7, dec31.plusHours(1), true, 0L, "account A not poisoned by B");
        assertCooldown(
            conn, 2L, 0, "iso_prod", 7, dec31.plusHours(1), false, 7L, "account B itself is in cooldown");
        // Missing both accountId and characterId must fail closed
        assertCooldown(
            conn, 0L, 0, "iso_prod", 7, dec31.plusHours(1), false, 7L, "zero account & char fail-closed");

        // 2. Mixed date text (older: 2026-01-01) and epoch seconds (newer: 2026-12-31)
        // Lexicographically "2026-01-01 00:00:00" > "1798682400", so SQL ORDER BY DESC would pick the stale row
        insertRawLog(conn, 1L, 7, "mixed_sec", "2026-01-01 00:00:00");
        insertRawLog(conn, 1L, 7, "mixed_sec", epochSec);
        assertCooldown(
            conn, 1L, 7, "mixed_sec", 1, dec31.plusHours(12), false, 1L, "mixed_sec picks newer epoch sec");
        assertCooldown(
            conn, 1L, 7, "mixed_sec", 1, dec31.plusHours(24), true, 0L, "mixed_sec unlocks after 24h");

        // 3. Mixed date text (older: 2026-01-01) and epoch millis (newer: 2026-12-31)
        insertRawLog(conn, 1L, 7, "mixed_milli", "2026-01-01 00:00:00");
        insertRawLog(conn, 1L, 7, "mixed_milli", epochMilli);
        assertCooldown(
            conn, 1L, 7, "mixed_milli", 1, dec31.plusHours(12), false, 1L, "mixed_milli picks newer epoch ms");
        assertCooldown(
            conn, 1L, 7, "mixed_milli", 1, dec31.plusHours(24), true, 0L, "mixed_milli unlocks after 24h");

        // 4. Malformed record alongside valid expired record must still fail closed
        insertRawLog(conn, 1L, 7, "mixed_malformed", "2026-01-01 00:00:00");
        insertRawLog(conn, 1L, 7, "mixed_malformed", "corrupted-ts");
        assertCooldown(
            conn, 1L, 7, "mixed_malformed", 3, LocalDateTime.of(2027, 1, 10, 0, 0, 0), false, 3L,
            "malformed alongside valid fails closed");
      }
    }
  }

  private static void assertParsedAndCooldown(
      Connection conn, String productId, String rawAt, LocalDateTime expectedShanghai)
      throws Exception {
    LocalDateTime parsed = invokeParsePurchaseTimestamp(rawAt);
    require(
        expectedShanghai.equals(parsed),
        productId + " parsed expected " + expectedShanghai + ", got " + parsed);
    insertRawLog(conn, 1L, 7, productId, rawAt);
    assertCooldown(conn, 1L, 7, productId, 1, expectedShanghai.plusHours(16), false, 1L, productId + " +16h");
    assertCooldown(
        conn, 1L, 7, productId, 1,
        expectedShanghai.plusHours(23).plusMinutes(59).plusSeconds(59), false, 1L, productId + " +23h59m59s");
    assertCooldown(conn, 1L, 7, productId, 1, expectedShanghai.plusHours(24), true, 0L, productId + " +24h");
  }

  private static void assertMalformedFailClosed(
      Connection conn, String productId, String malformedAt) throws Exception {
    require(
        invokeParsePurchaseTimestamp(malformedAt) == null,
        productId + " malformed timestamp must parse to null");
    insertRawLog(conn, 1L, 7, productId, malformedAt);
    assertCooldown(
        conn, 1L, 7, productId, 3, LocalDateTime.of(2027, 1, 10, 0, 0, 0), false, 3L, productId + " fail-closed");
  }

  private static void initSchemaAndSeed(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open()) {
      try (Statement pre = conn.createStatement()) {
        pre.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
                + " item_id TEXT NOT NULL, tab INTEGER NOT NULL DEFAULT 0,"
                + " slot_index INTEGER NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
                + " equipped INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0)");
        pre.execute(
            "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
                + " InventoryTab TEXT, Name_cn TEXT, IconPath TEXT, IconPathByGrade_value TEXT,"
                + " EquipInfo_EquipPart TEXT)");
      }
      Class<?> layout = Class.forName("org.jfzr.feature.FeatureStorageLayout");
      Method createTables = layout.getDeclaredMethod("createTables", Connection.class);
      Method addColumns = layout.getDeclaredMethod("addColumns", Connection.class);
      createTables.setAccessible(true);
      addColumns.setAccessible(true);
      createTables.invoke(null, conn);
      addColumns.invoke(null, conn);

      try (Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point)"
                + " VALUES(1,'tz_tester','',10000,0)");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level)"
                + " VALUES(7,1,0,'TzTester',1,40)");
        st.execute(
            "INSERT INTO cash_product(product_id,item_row_id,item_id,category,sub_category,"
                + "price_point,discount_price,on_shelf,purchase_limit,oid_product,product_name,"
                + "item_count,usable_class,account_max_quantity,purchase_interval,"
                + "sale_period_start,sale_period_end,is_cash_usable,product_type,"
                + "limit_product_count,sold_count,limit_week,limit_time,is_buyable_vip,"
                + "is_refundable,memo,sort)"
                + " VALUES('tz_item_deliver',101,'ITEM_TZ','CONSUME','',100,0,1,0,8101,'TzItem',"
                + "1,0,0,0,'','',1,1,0,0,'','',0,1,'',0)");
      }
    }
  }

  private static void insertRawLog(
      Connection conn, long accountId, int characterId, String productId, String rawAt)
      throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point,"
                + " cash_point_after, result, at) VALUES(?, ?, ?, 100, 9900, 'OK', ?)")) {
      ps.setLong(1, accountId);
      ps.setInt(2, characterId);
      ps.setString(3, productId);
      ps.setString(4, rawAt);
      ps.executeUpdate();
    }
  }

  private static void assertCooldown(
      Connection conn,
      long accountId,
      int characterId,
      String productId,
      int intervalDays,
      LocalDateTime now,
      boolean expectedAllowed,
      long expectedRemainDays,
      String label)
      throws Exception {
    Class<?> policy = Class.forName("org.jfzr.feature.CashShopCatalogPolicy");
    Method eval =
        policy.getDeclaredMethod(
            "evaluatePurchaseCooldown",
            Connection.class,
            long.class,
            int.class,
            String.class,
            int.class,
            LocalDateTime.class);
    eval.setAccessible(true);
    Object result = eval.invoke(null, conn, accountId, characterId, productId, intervalDays, now);
    Method allowedMethod = result.getClass().getDeclaredMethod("allowed");
    Method remainDaysMethod = result.getClass().getDeclaredMethod("remainDays");
    Method logUnavailableMethod = result.getClass().getDeclaredMethod("logUnavailable");
    allowedMethod.setAccessible(true);
    remainDaysMethod.setAccessible(true);
    logUnavailableMethod.setAccessible(true);
    boolean allowed = (Boolean) allowedMethod.invoke(result);
    long remainDays = (Long) remainDaysMethod.invoke(result);
    boolean logUnavailable = (Boolean) logUnavailableMethod.invoke(result);
    require(
        allowed == expectedAllowed && remainDays == expectedRemainDays && !logUnavailable,
        label
            + " expected allowed="
            + expectedAllowed
            + " remainDays="
            + expectedRemainDays
            + ", got allowed="
            + allowed
            + " remainDays="
            + remainDays
            + " logUnavailable="
            + logUnavailable);
  }

  private static LocalDateTime invokeParsePurchaseTimestamp(String raw) throws Exception {
    Class<?> policy = Class.forName("org.jfzr.feature.CashShopCatalogPolicy");
    Method parse = policy.getDeclaredMethod("parsePurchaseTimestamp", String.class);
    parse.setAccessible(true);
    return (LocalDateTime) parse.invoke(null, raw);
  }

  private static void invokeLogPurchase(
      FeatureDb owner,
      long accountId,
      long characterId,
      String productId,
      int price,
      int cashAfter,
      String result)
      throws Exception {
    Class<?> store = Class.forName("org.jfzr.feature.CashShopStore");
    Method logPurchase =
        store.getDeclaredMethod(
            "logPurchase",
            FeatureDb.class,
            long.class,
            long.class,
            String.class,
            int.class,
            int.class,
            String.class);
    logPurchase.setAccessible(true);
    logPurchase.invoke(null, owner, accountId, characterId, productId, price, cashAfter, result);
  }

  private static boolean invokeCancelPurchaseInTx(
      Connection conn, long accountId, int characterId, long storageId) throws Exception {
    Class<?> store = Class.forName("org.jfzr.feature.CashShopStore");
    Method cancel =
        store.getDeclaredMethod(
            "cancelPurchaseInTx", Connection.class, long.class, int.class, long.class);
    cancel.setAccessible(true);
    return (Boolean) cancel.invoke(null, conn, accountId, characterId, storageId);
  }

  private static void assertWithinShanghaiWindow(
      String rawAt, LocalDateTime before, LocalDateTime after, String label) {
    require(rawAt != null && !rawAt.isBlank(), label + " must not be null/blank");
    LocalDateTime parsed = LocalDateTime.parse(rawAt, TS_FMT);
    long skewBefore = Duration.between(parsed, before).getSeconds();
    long skewAfter = Duration.between(after, parsed).getSeconds();
    require(
        skewBefore <= MAX_CLOCK_SKEW_SECONDS && skewAfter <= MAX_CLOCK_SKEW_SECONDS,
        label
            + " expected Asia/Shanghai near ["
            + before
            + ", "
            + after
            + "], got "
            + rawAt);
  }

  private static String queryLatestAt(Database db, String productId, String result)
      throws Exception {
    String sql =
        "SELECT at FROM cash_purchase_log WHERE product_id=? AND result=? ORDER BY id DESC LIMIT 1";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, productId);
      ps.setString(2, result);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      require(rs.next(), "expected scalar row: " + sql);
      return rs.getLong(1);
    }
  }

  private static LocalDateTime shanghaiNow() {
    return ZonedDateTime.now(SHANGHAI).toLocalDateTime().withNano(0);
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
