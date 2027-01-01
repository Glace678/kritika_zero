// 【模块职责】验证官方周期礼包（0x0040）sale_period_micros 售卖截止窗守卫与端到端直购拦截逻辑。
// 【上游入口与下游输出】在隔离临时 SQLite 库上调用 L069_DirectPurchaseCatalogGuard 与 P12WaveRouter(0x0040)，核对余额、库存与领奖排期。
// 【线程模型与不变量】每个场景独占临时库并在 finally 释放连接与批处理引擎；过期/负微秒窗必须 100% 拒绝且 0 漂移，缺列旧库安全回退 0L。
// 【安全修改指南】构建后以 java -ea org.jfzr.redteam.fuzz.L069_PeriodPackageSaleWindowTest 运行。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.redteam.guards.L069_DirectPurchaseCatalogGuard;
import org.jfzr.redteam.guards.L069_DirectPurchaseCatalogGuard.VerifiedDirectOffer;
import org.jfzr.session.Session;

public final class L069_PeriodPackageSaleWindowTest {
  private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Shanghai");
  private static final long CAPSULE_PERIOD_OID = 106100101L;
  private static final long OFFICIAL_PERIOD_OID = 121008446L;
  private static final long INITIAL_CASH = 50_000L;
  private static int assertions;

  private L069_PeriodPackageSaleWindowTest() {}

  public static void main(String[] args) throws Exception {
    testGuardCapsuleMicrosWindow();
    testGuardCapsuleLegacyMissingColumn();
    testEndToEndPeriodPackageMicrosWindow();
    testEndToEndLegacyMissingColumnFallback();
    System.out.println(
        "L069_PeriodPackageSaleWindowTest PASSED (" + assertions + " assertions)");
  }

  private static void testGuardCapsuleMicrosWindow() throws Exception {
    Path dbPath = Files.createTempFile("l069-period-guard-", ".db");
    LocalDateTime fixedNow = LocalDateTime.of(2026, 6, 15, 12, 0, 0);
    long nowMicros = RoleProtocolDefaults.micros(fixedNow);
    try (Database db = new Database(dbPath.toString())) {
      seedDirectTable(db, true);
      insertDirectRow(db, CAPSULE_PERIOD_OID, "period_pkg_106100101", 5800L, nowMicros - 1_000_000L);
      insertDirectRow(db, OFFICIAL_PERIOD_OID, "#direct#", 5800L, nowMicros - 1_000_000L);

      try (Connection conn = db.open()) {
        expectReject(
            () -> L069_DirectPurchaseCatalogGuard.verifyDirectOfferWindowAndStockInTx(
                conn, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, CAPSULE_PERIOD_OID, fixedNow),
            "guard rejects expired sale_period_micros for OID 106100101");
        expectReject(
            () -> L069_DirectPurchaseCatalogGuard.verifyDirectOfferWindowAndStockInTx(
                conn, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, OFFICIAL_PERIOD_OID, fixedNow),
            "guard rejects expired sale_period_micros for official OID 121008446");

        exec(db, "UPDATE direct_purchase_product SET sale_period_micros = " + nowMicros
            + " WHERE oid_product = " + CAPSULE_PERIOD_OID);
        expectReject(
            () -> L069_DirectPurchaseCatalogGuard.verifyDirectOfferWindowAndStockInTx(
                conn, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, CAPSULE_PERIOD_OID, fixedNow),
            "guard rejects boundary sale_period_micros == now");

        exec(db, "UPDATE direct_purchase_product SET sale_period_micros = -1"
            + " WHERE oid_product = " + CAPSULE_PERIOD_OID);
        expectReject(
            () -> L069_DirectPurchaseCatalogGuard.verifyDirectOfferWindowAndStockInTx(
                conn, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, CAPSULE_PERIOD_OID, fixedNow),
            "guard rejects negative sale_period_micros");

        exec(db, "UPDATE direct_purchase_product SET sale_period_micros = " + (nowMicros + 3_600_000_000L)
            + " WHERE oid_product IN (" + CAPSULE_PERIOD_OID + "," + OFFICIAL_PERIOD_OID + ")");
        VerifiedDirectOffer capsuleOk =
            L069_DirectPurchaseCatalogGuard.verifyDirectOfferWindowAndStockInTx(
                conn, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, CAPSULE_PERIOD_OID, fixedNow);
        VerifiedDirectOffer officialOk =
            L069_DirectPurchaseCatalogGuard.verifyDirectOfferWindowAndStockInTx(
                conn, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, OFFICIAL_PERIOD_OID, fixedNow);
        check(capsuleOk.effectivePrice() == 5800L && capsuleOk.salePeriodMicros() > nowMicros,
            "guard accepts unexpired sale_period_micros for OID 106100101");
        check("period_package:121008446".equals(officialOk.productId())
            && officialOk.effectivePrice() == 5800L,
            "guard accepts unexpired sale_period_micros for official OID 121008446");
      }
    } finally {
      deleteTempDb(dbPath);
    }
  }

  private static void testGuardCapsuleLegacyMissingColumn() throws Exception {
    Path dbPath = Files.createTempFile("l069-period-legacy-guard-", ".db");
    LocalDateTime fixedNow = LocalDateTime.of(2026, 6, 15, 12, 0, 0);
    try (Database db = new Database(dbPath.toString())) {
      seedDirectTable(db, false);
      exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,"
          + "discount_price,is_cash_usable,sale_period_start,sale_period_end,enabled)"
          + " VALUES(" + CAPSULE_PERIOD_OID + ",'period_pkg_legacy','LegacyPkg',5800,0,1,'','',1)");
      try (Connection conn = db.open()) {
        VerifiedDirectOffer ok =
            L069_DirectPurchaseCatalogGuard.verifyDirectOfferWindowAndStockInTx(
                conn, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, CAPSULE_PERIOD_OID, fixedNow);
        check(ok.salePeriodMicros() == 0L && ok.effectivePrice() == 5800L,
            "guard safely falls back to 0L when sale_period_micros column is absent");
      }
    } finally {
      deleteTempDb(dbPath);
    }
  }

  private static void testEndToEndPeriodPackageMicrosWindow() throws Exception {
    Path dbPath = Files.createTempFile("l069-period-e2e-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        runEndToEndPeriodPackageAssertions(db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTempDb(dbPath);
    }
  }

  private static void runEndToEndPeriodPackageAssertions(Database db) throws Exception {
    seedEndToEndSchema(db, true);
    Session alice = makeSession(101, 1L, "Alice");
    byte[] oidBody = new PacketWriter().u32(OFFICIAL_PERIOD_OID).toByteArray();
    long nowMicros = RoleProtocolDefaults.micros(LocalDateTime.now(SERVER_ZONE));

    // 1. Expired sale_period_micros only -> rejected with 0 balance/stock/schedule drift
    exec(db, "UPDATE direct_purchase_product SET sale_period_start='', sale_period_end='',"
        + " sale_period_micros=" + (nowMicros - 60_000_000L)
        + " WHERE oid_product=" + OFFICIAL_PERIOD_OID);
    Map<String, Object> expiredReply =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, oidBody);
    check(((Number) expiredReply.get("Result")).intValue() != 0,
        "0x0040 rejects period package with expired sale_period_micros");
    assertZeroDrift(db, 1L, 101, OFFICIAL_PERIOD_OID, "expired sale_period_micros");

    // 2. Negative sale_period_micros -> rejected with 0 drift
    exec(db, "UPDATE direct_purchase_product SET sale_period_micros=-500"
        + " WHERE oid_product=" + OFFICIAL_PERIOD_OID);
    Map<String, Object> negReply =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, oidBody);
    check(((Number) negReply.get("Result")).intValue() != 0,
        "0x0040 rejects period package with negative sale_period_micros");
    assertZeroDrift(db, 1L, 101, OFFICIAL_PERIOD_OID, "negative sale_period_micros");

    // 3. sale_period_micros == 0 still respects text sale_period_end
    exec(db, "UPDATE direct_purchase_product SET sale_period_micros=0,"
        + " sale_period_start='2020-01-01 00:00:00', sale_period_end='2020-01-02 00:00:00'"
        + " WHERE oid_product=" + OFFICIAL_PERIOD_OID);
    Map<String, Object> textExpired =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, oidBody);
    check(((Number) textExpired.get("Result")).intValue() != 0,
        "0x0040 with sale_period_micros=0 still rejects expired sale_period_end");
    assertZeroDrift(db, 1L, 101, OFFICIAL_PERIOD_OID, "text sale_period_end expired");

    // 4. Unexpired sale_period_micros -> allowed, exact debit & 7-day schedule persisted
    long futureMicros = RoleProtocolDefaults.micros(LocalDateTime.now(SERVER_ZONE).plusDays(7));
    exec(db, "UPDATE direct_purchase_product SET sale_period_start='', sale_period_end='',"
        + " sale_period_micros=" + futureMicros
        + " WHERE oid_product=" + OFFICIAL_PERIOD_OID);
    Map<String, Object> okReply =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, oidBody);
    check(((Number) okReply.get("Result")).intValue() == 0,
        "0x0040 succeeds for official period package with future sale_period_micros");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == INITIAL_CASH - 5800L,
        "0x0040 deducted exact discount price 5800");
    check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product="
        + OFFICIAL_PERIOD_OID) == 1L, "0x0040 incremented sold_count to 1");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
        + " WHERE character_id=101 AND oid_product=" + OFFICIAL_PERIOD_OID) == 7L,
        "0x0040 created 7-day period package schedule");
    verifyPeriodPackageRewardClaim(db, alice, oidBody);
  }

  private static void verifyPeriodPackageRewardClaim(Database db, Session alice, byte[] oidBody)
      throws Exception {
    dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, oidBody);
    check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
        + " WHERE character_id=101 AND item_id='period_pkg_heaven_memory' AND status='STORED'") == 1L,
        "0x3287 period 1 granted reward into character_cash_storage");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
        + " WHERE character_id=101 AND oid_product=" + OFFICIAL_PERIOD_OID
        + " AND period_index=1 AND claimed_at IS NOT NULL") == 1L,
        "0x3287 marked period 1 claimed_at IS NOT NULL");
  }

  private static void testEndToEndLegacyMissingColumnFallback() throws Exception {
    Path dbPath = Files.createTempFile("l069-period-legacy-e2e-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedEndToEndSchema(db, false);
        Session alice = makeSession(101, 1L, "Alice");
        byte[] oidBody = new PacketWriter().u32(OFFICIAL_PERIOD_OID).toByteArray();

        Map<String, Object> okReply =
            dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, oidBody);
        check(((Number) okReply.get("Result")).intValue() == 0,
            "0x0040 succeeds on legacy DB without sale_period_micros column");
        check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == INITIAL_CASH - 5800L,
            "legacy DB 0x0040 deducted exact price 5800 without SQL error");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTempDb(dbPath);
    }
  }

  private static void assertZeroDrift(
      Database db, long accountId, int charId, long oid, String label) throws Exception {
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=" + accountId) == INITIAL_CASH,
        label + ": cash_point unchanged");
    check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=" + oid) == 0L,
        label + ": sold_count unchanged");
    check(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log WHERE character_id=" + charId) == 0L,
        label + ": no cash_purchase_log written");
    if (tableExists(db, "p12_period_package_schedule")) {
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule WHERE character_id=" + charId) == 0L,
          label + ": no schedule rows written");
    }
  }

  private static void seedEndToEndSchema(Database db, boolean includeMicrosCol) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
        + " vip_step INTEGER NOT NULL DEFAULT 0, membership_expire TEXT DEFAULT '')");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 60,"
        + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
        + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    exec(db, "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT,"
        + " product_id TEXT, status TEXT NOT NULL DEFAULT 'STORED',"
        + " purchased_at TEXT DEFAULT CURRENT_TIMESTAMP, claimed_at TEXT,"
        + " tab TEXT NOT NULL DEFAULT 'PURCHASE', slot_index INTEGER NOT NULL DEFAULT -1,"
        + " stack_count INTEGER NOT NULL DEFAULT 1)");
    seedDirectTable(db, includeMicrosCol);
    exec(db, "INSERT INTO account VALUES(1,'Alice'," + INITIAL_CASH + ",0)");
    exec(db, "INSERT INTO game_character VALUES(101,1,'Alice',1,60,10000,500,NULL,'now')");
    if (includeMicrosCol) {
      exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,"
          + "discount_price,is_cash_usable,sale_period_start,sale_period_end,sale_period_micros,"
          + "limit_product_count,sold_count,enabled)"
          + " VALUES(" + OFFICIAL_PERIOD_OID + ",'#direct#','天界の记忆理财礼包',11600,5800,1,'','',0,10,0,1)");
    } else {
      exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,"
          + "discount_price,is_cash_usable,sale_period_start,sale_period_end,"
          + "limit_product_count,sold_count,enabled)"
          + " VALUES(" + OFFICIAL_PERIOD_OID + ",'#direct#','天界の记忆理财礼包',11600,5800,1,'','',10,0,1)");
    }
  }

  private static void seedDirectTable(Database db, boolean includeMicrosCol) throws Exception {
    String microsCol = includeMicrosCol ? " sale_period_micros INTEGER NOT NULL DEFAULT 0," : "";
    exec(db, "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
        + " product_id TEXT NOT NULL, product_name TEXT NOT NULL, item_count INTEGER NOT NULL DEFAULT 1,"
        + " price INTEGER NOT NULL, discount_price INTEGER NOT NULL DEFAULT 0,"
        + " category TEXT NOT NULL DEFAULT '', expire_product INTEGER NOT NULL DEFAULT 0,"
        + " usable_class INTEGER NOT NULL DEFAULT 0, min_level INTEGER NOT NULL DEFAULT 0,"
        + " max_level INTEGER NOT NULL DEFAULT 0, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
        + " is_gold_usable INTEGER NOT NULL DEFAULT 0, is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
        + " purchase_limit INTEGER NOT NULL DEFAULT 0, account_max_quantity INTEGER NOT NULL DEFAULT 0,"
        + " purchase_interval INTEGER NOT NULL DEFAULT 0, limit_week TEXT NOT NULL DEFAULT '',"
        + " limit_time TEXT NOT NULL DEFAULT '', sale_period_start TEXT NOT NULL DEFAULT '',"
        + " sale_period_end TEXT NOT NULL DEFAULT ''," + microsCol
        + " limit_product_count INTEGER NOT NULL DEFAULT 0, sold_count INTEGER NOT NULL DEFAULT 0,"
        + " enabled INTEGER NOT NULL DEFAULT 1)");
  }

  private static void insertDirectRow(
      Database db, long oid, String productId, long price, long salePeriodMicros) throws Exception {
    exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,"
        + "discount_price,is_cash_usable,sale_period_micros,enabled)"
        + " VALUES(" + oid + ",'" + productId + "','PeriodPkg'," + price + ",0,1,"
        + salePeriodMicros + ",1)");
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("l069-period-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
  }

  private static Map<String, Object> dispatch(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    if (sink.isEmpty()) {
      return Map.of();
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L069_PeriodPackageSaleWindowTest failed: " + label);
    }
  }

  private static void expectReject(SqlAction action, String label) throws Exception {
    assertions++;
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + label);
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws Exception;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static boolean tableExists(Database db, String table) throws Exception {
    return queryLong(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='" + table + "'") > 0L;
  }

  private static void deleteTempDb(Path dbPath) {
    try {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    } catch (Exception ignored) {
      // Best-effort cleanup of temp SQLite files.
    }
  }
}
