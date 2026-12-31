// 【模块职责】验证折扣券购买事务的账号归属校验、目录限购/VIP/职业/等级/售卖窗/冷却守卫、全服库存扣减与钱包同步标记。
// 【上游入口与下游输出】在隔离临时 SQLite 库上通过 P12EconomyService.handleWave2 分派 OP_CASHSHOP_USE_COUPON 并核对回包、库表与回滚状态。
// 【线程模型与不变量】单测独占临时库并在 finally 清理，验证拒绝路径不扣券、不扣点、不增销量、不置钱包同步标记。
// 【安全修改指南】先执行 python3 server-source/build.py，再用 javac --release 21 编译并以 java -ea CouponLimitStockOwnershipRegression 运行。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class CouponLimitStockOwnershipRegression {
  private static int assertions;

  private CouponLimitStockOwnershipRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("CouponLimitStockOwnershipRegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String accountLogin) {
    Session session = new Session("coupon-reg-" + charId + "-" + accountLogin, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account(accountLogin);
    return session;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static String queryString(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static Map<String, Object> useCoupon(
      P12WaveStateDao dao, Session session, int charId, long couponId, long targetOid) {
    byte[] body = new PacketWriter().u32((int) couponId).u32((int) targetOid).toByteArray();
    Packet packet = new Packet(P12EconomyService.OP_CASHSHOP_USE_COUPON, body);
    Map<String, Object> overrides = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, charId, session, "CashShopSystem", packet, overrides);
    return overrides;
  }

  private static int resultCode(Map<String, Object> overrides) {
    Object value = overrides.get("Result");
    return value instanceof Number n ? n.intValue() : -1;
  }

  private static void seedFullSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
        + " vip_step INTEGER NOT NULL DEFAULT 0, membership_expire TEXT DEFAULT '')");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 45,"
        + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE cash_product(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " product_id TEXT NOT NULL UNIQUE, oid_product INTEGER NOT NULL,"
        + " item_row_id INTEGER NOT NULL DEFAULT 1, item_id TEXT NOT NULL DEFAULT 'ITEM_TEST',"
        + " product_name TEXT NOT NULL DEFAULT 'TestItem', category TEXT NOT NULL DEFAULT 'AVATAR',"
        + " sub_category TEXT NOT NULL DEFAULT '', item_count INTEGER NOT NULL DEFAULT 1,"
        + " price_point INTEGER NOT NULL, discount_price INTEGER NOT NULL DEFAULT 0,"
        + " on_shelf INTEGER NOT NULL DEFAULT 1, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
        + " is_gold_usable INTEGER NOT NULL DEFAULT 0, usable_class INTEGER NOT NULL DEFAULT 0,"
        + " min_level INTEGER NOT NULL DEFAULT 0, max_level INTEGER NOT NULL DEFAULT 0,"
        + " is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
        + " sale_period_start TEXT NOT NULL DEFAULT '', sale_period_end TEXT NOT NULL DEFAULT '',"
        + " limit_week TEXT NOT NULL DEFAULT '', limit_time TEXT NOT NULL DEFAULT '',"
        + " purchase_limit INTEGER NOT NULL DEFAULT 0,"
        + " account_max_quantity INTEGER NOT NULL DEFAULT 0,"
        + " purchase_interval INTEGER NOT NULL DEFAULT 0,"
        + " limit_product_count INTEGER NOT NULL DEFAULT 0,"
        + " sold_count INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
        + " price_point INTEGER, cash_point_after INTEGER, result TEXT, at TEXT)");
    exec(db, "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT,"
        + " product_id TEXT, status TEXT NOT NULL DEFAULT 'STORED',"
        + " purchased_at TEXT DEFAULT CURRENT_TIMESTAMP, claimed_at TEXT,"
        + " tab TEXT NOT NULL DEFAULT 'PURCHASE', slot_index INTEGER NOT NULL DEFAULT -1,"
        + " stack_count INTEGER NOT NULL DEFAULT 1)");
    exec(db, "CREATE TABLE p12_cashshop_coupon(coupon_id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, target_oid_product INTEGER NOT NULL DEFAULT 0,"
        + " discount_rate INTEGER NOT NULL DEFAULT 0, expires_at INTEGER NOT NULL DEFAULT 0,"
        + " status TEXT NOT NULL DEFAULT 'AVAILABLE', used_at INTEGER NOT NULL DEFAULT 0,"
        + " used_oid_product INTEGER NOT NULL DEFAULT 0)");
  }

  private static void seedBaseActors(Database db) throws Exception {
    exec(db, "INSERT INTO account(id, login, cash_point, banned) VALUES"
        + "(1, 'Alice', 5000, 0),"
        + "(2, 'Bob', 5000, 0),"
        + "(3, 'Poor', 100, 0)");
    exec(db, "INSERT INTO game_character(id, account_id, name, class_id, level) VALUES"
        + "(101, 1, 'AliceMain', 1, 45),"
        + "(103, 1, 'AliceAlt', 1, 45),"
        + "(102, 2, 'BobClass2', 2, 45),"
        + "(104, 2, 'BobLowLv', 1, 20),"
        + "(105, 2, 'BobHighLv', 1, 70),"
        + "(106, 3, 'PoorChar', 1, 45)");
  }

  private static void verifyNormalPurchaseAndLimitsAndStock(Database db, P12WaveStateDao dao)
      throws Exception {
    long futureMs = System.currentTimeMillis() + 86_400_000L;
    Session alice = makeSession(101, 1L, "Alice");
    Session aliceAlt = makeSession(103, 1L, "Alice");
    Session bob = makeSession(102, 2L, "Bob");
    Session poor = makeSession(106, 3L, "Poor");

    // 1. 正常成交 + 角色限购 (purchase_limit=1) + 返点 + 钱包同步标记
    exec(db, "INSERT INTO cash_product(product_id, oid_product, price_point, purchase_limit) VALUES"
        + "('P_CHAR_LIM', 30001, 1000, 1)");
    exec(db, "INSERT INTO p12_cashshop_coupon(coupon_id, character_id, target_oid_product,"
        + " discount_rate, expires_at, status) VALUES"
        + "(1001, 101, 30001, 20, " + futureMs + ", 'AVAILABLE'),"
        + "(1002, 101, 30001, 20, " + futureMs + ", 'AVAILABLE')");

    Map<String, Object> ok = useCoupon(dao, alice, 101, 1001, 30001);
    check(resultCode(ok) == 0, "valid coupon returns Result=0");
    check(Boolean.TRUE.equals(ok.get(P12StockSaveBridge.STOCK_CASH_SYNC_KEY)),
        "valid coupon sets STOCK_CASH_SYNC_KEY=true");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 4200L,
        "discounted price 800 deducted accurately (1000 * 80%)");
    check(queryLong(db, "SELECT sold_count FROM cash_product WHERE oid_product=30001") == 1L,
        "sold_count incremented on coupon purchase");
    check("USED".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=1001")),
        "coupon marked USED");
    check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=101"
            + " AND product_id='P_CHAR_LIM'") == 1L,
        "item delivered to storage");
    check(queryLong(db, "SELECT rebate_points FROM p12_cashshop_point_ledger WHERE character_id=101"
            + " AND oid_product=30001") == 40L,
        "point rebate (500 bps of 800 = 40) preserved");

    // 达角色限购后第 2 次拒买
    Map<String, Object> charBlocked = useCoupon(dao, alice, 101, 1002, 30001);
    check(resultCode(charBlocked) == 1, "character purchase_limit=1 blocks 2nd coupon purchase");
    check(charBlocked.get(P12StockSaveBridge.STOCK_CASH_SYNC_KEY) == null,
        "rejected purchase does not set STOCK_CASH_SYNC_KEY");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 4200L,
        "rejected char limit leaves cash_point unchanged");
    check("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=1002")),
        "rejected char limit preserves coupon AVAILABLE");
    check(queryLong(db, "SELECT sold_count FROM cash_product WHERE oid_product=30001") == 1L,
        "rejected char limit does not increment sold_count");

    // 2. 账号限购 (account_max_quantity=1): 角色 101 买完后同账号角色 103 被拒
    exec(db, "INSERT INTO cash_product(product_id, oid_product, price_point, account_max_quantity)"
        + " VALUES('P_ACCT_LIM', 30002, 1000, 1)");
    exec(db, "INSERT INTO p12_cashshop_coupon(coupon_id, character_id, target_oid_product,"
        + " discount_rate, expires_at, status) VALUES"
        + "(1003, 101, 30002, 20, " + futureMs + ", 'AVAILABLE'),"
        + "(1004, 103, 30002, 20, " + futureMs + ", 'AVAILABLE')");
    check(resultCode(useCoupon(dao, alice, 101, 1003, 30002)) == 0,
        "first purchase within account_max_quantity=1 succeeds");
    Map<String, Object> acctBlocked = useCoupon(dao, aliceAlt, 103, 1004, 30002);
    check(resultCode(acctBlocked) == 1, "second character on same account blocked by account_max_quantity=1");
    check(acctBlocked.get(P12StockSaveBridge.STOCK_CASH_SYNC_KEY) == null,
        "account limit rejection does not set STOCK_CASH_SYNC_KEY");
    check("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=1004")),
        "account limit rejection keeps alt coupon AVAILABLE");
    check(queryLong(db, "SELECT sold_count FROM cash_product WHERE oid_product=30002") == 1L,
        "account limit rejection keeps sold_count at 1");

    // 3. 全服限量 (limit_product_count=1) + 余额不足回滚销量
    exec(db, "INSERT INTO cash_product(product_id, oid_product, price_point, limit_product_count,"
        + " sold_count) VALUES('P_STOCK_1', 30003, 1000, 1, 0)");
    exec(db, "INSERT INTO p12_cashshop_coupon(coupon_id, character_id, target_oid_product,"
        + " discount_rate, expires_at, status) VALUES"
        + "(1005, 106, 30003, 20, " + futureMs + ", 'AVAILABLE'),"
        + "(1006, 101, 30003, 20, " + futureMs + ", 'AVAILABLE'),"
        + "(1007, 102, 30003, 20, " + futureMs + ", 'AVAILABLE')");

    // 余额不足触发回滚，sold_count 必须保持 0
    Map<String, Object> poorRejected = useCoupon(dao, poor, 106, 1005, 30003);
    check(resultCode(poorRejected) == 1, "insufficient balance rejected on limited stock product");
    check(queryLong(db, "SELECT sold_count FROM cash_product WHERE oid_product=30003") == 0L,
        "insufficient balance rolls back sold_count increment");
    check("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=1005")),
        "insufficient balance rolls back coupon status");

    // 最后 1 件成交后第 2 次被拒
    Map<String, Object> lastOne = useCoupon(dao, alice, 101, 1006, 30003);
    check(resultCode(lastOne) == 0, "last global stock unit purchase succeeds");
    check(Boolean.TRUE.equals(lastOne.get(P12StockSaveBridge.STOCK_CASH_SYNC_KEY)),
        "last stock unit sets STOCK_CASH_SYNC_KEY");
    check(queryLong(db, "SELECT sold_count FROM cash_product WHERE oid_product=30003") == 1L,
        "global stock sold_count incremented to 1");

    long bobCashBefore = queryLong(db, "SELECT cash_point FROM account WHERE id=2");
    Map<String, Object> soldOut = useCoupon(dao, bob, 102, 1007, 30003);
    check(resultCode(soldOut) == 1, "sold-out global stock blocks 2nd buyer");
    check(soldOut.get(P12StockSaveBridge.STOCK_CASH_SYNC_KEY) == null,
        "sold-out rejection does not set STOCK_CASH_SYNC_KEY");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == bobCashBefore,
        "sold-out rejection leaves Bob cash_point unchanged");
    check("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=1007")),
        "sold-out rejection preserves Bob coupon AVAILABLE");
    check(queryLong(db, "SELECT sold_count FROM cash_product WHERE oid_product=30003") == 1L,
        "sold-out rejection keeps sold_count at 1");
  }

  private static void verifyConstraintsAndOwnership(Database db, P12WaveStateDao dao)
      throws Exception {
    long futureMs = System.currentTimeMillis() + 86_400_000L;
    Session alice = makeSession(101, 1L, "Alice");
    Session bobClass2 = makeSession(102, 2L, "Bob");
    Session bobLowLv = makeSession(104, 2L, "Bob");
    Session bobHighLv = makeSession(105, 2L, "Bob");

    // 4. VIP 约束
    exec(db, "INSERT INTO cash_product(product_id, oid_product, price_point, is_buyable_vip)"
        + " VALUES('P_VIP', 30004, 500, 1)");
    exec(db, "INSERT INTO p12_cashshop_coupon(coupon_id, character_id, target_oid_product,"
        + " discount_rate, expires_at, status) VALUES(1008, 101, 30004, 10, " + futureMs + ", 'AVAILABLE')");
    check(resultCode(useCoupon(dao, alice, 101, 1008, 30004)) == 1,
        "non-VIP account blocked for VIP product");
    exec(db, "INSERT INTO account_vip(account_id, vip_step, membership_expire)"
        + " VALUES(1, 3, '2099-12-31 23:59:59')");
    check(resultCode(useCoupon(dao, alice, 101, 1008, 30004)) == 0,
        "active VIP account allowed for VIP product");

    // 5. 职业约束
    exec(db, "INSERT INTO cash_product(product_id, oid_product, price_point, usable_class)"
        + " VALUES('P_CLASS2', 30005, 500, 2)");
    exec(db, "INSERT INTO p12_cashshop_coupon(coupon_id, character_id, target_oid_product,"
        + " discount_rate, expires_at, status) VALUES"
        + "(1009, 101, 30005, 10, " + futureMs + ", 'AVAILABLE'),"
        + "(1010, 102, 30005, 10, " + futureMs + ", 'AVAILABLE')");
    check(resultCode(useCoupon(dao, alice, 101, 1009, 30005)) == 1,
        "class_id=1 blocked for usable_class=2 product");
    check(resultCode(useCoupon(dao, bobClass2, 102, 1010, 30005)) == 0,
        "class_id=2 allowed for usable_class=2 product");

    // 6. 等级上下限约束 (min_level=30, max_level=60)
    exec(db, "INSERT INTO cash_product(product_id, oid_product, price_point, min_level, max_level)"
        + " VALUES('P_LEVEL', 30006, 500, 30, 60)");
    exec(db, "INSERT INTO p12_cashshop_coupon(coupon_id, character_id, target_oid_product,"
        + " discount_rate, expires_at, status) VALUES"
        + "(1011, 104, 30006, 10, " + futureMs + ", 'AVAILABLE'),"
        + "(1012, 105, 30006, 10, " + futureMs + ", 'AVAILABLE'),"
        + "(1013, 101, 30006, 10, " + futureMs + ", 'AVAILABLE')");
    check(resultCode(useCoupon(dao, bobLowLv, 104, 1011, 30006)) == 1,
        "level=20 blocked by min_level=30");
    check(resultCode(useCoupon(dao, bobHighLv, 105, 1012, 30006)) == 1,
        "level=70 blocked by max_level=60");
    check(resultCode(useCoupon(dao, alice, 101, 1013, 30006)) == 0,
        "level=45 allowed within [30, 60]");

    // 7. 售卖时间窗约束
    exec(db, "INSERT INTO cash_product(product_id, oid_product, price_point,"
        + " sale_period_start, sale_period_end) VALUES"
        + "('P_EXPIRED_WIN', 30007, 500, '2020-01-01 00:00:00', '2020-01-02 00:00:00')");
    exec(db, "INSERT INTO p12_cashshop_coupon(coupon_id, character_id, target_oid_product,"
        + " discount_rate, expires_at, status) VALUES(1014, 101, 30007, 10, " + futureMs + ", 'AVAILABLE')");
    check(resultCode(useCoupon(dao, alice, 101, 1014, 30007)) == 1,
        "expired sale window blocked");

    // 8. 购买冷却约束 (purchase_interval=7)
    exec(db, "INSERT INTO cash_product(product_id, oid_product, price_point, purchase_interval)"
        + " VALUES('P_COOLDOWN', 30008, 500, 7)");
    exec(db, "INSERT INTO p12_cashshop_coupon(coupon_id, character_id, target_oid_product,"
        + " discount_rate, expires_at, status) VALUES"
        + "(1015, 101, 30008, 10, " + futureMs + ", 'AVAILABLE'),"
        + "(1016, 101, 30008, 10, " + futureMs + ", 'AVAILABLE')");
    check(resultCode(useCoupon(dao, alice, 101, 1015, 30008)) == 0,
        "first purchase of cooldown product succeeds");
    Map<String, Object> cdBlocked = useCoupon(dao, alice, 101, 1016, 30008);
    check(resultCode(cdBlocked) == 1, "second purchase inside 7-day cooldown blocked");
    check("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=1016")),
        "cooldown rejection preserves coupon AVAILABLE");

    // 9. 跨账号 Session 归属校验
    exec(db, "INSERT INTO cash_product(product_id, oid_product, price_point)"
        + " VALUES('P_OWNERSHIP', 30009, 500)");
    exec(db, "INSERT INTO p12_cashshop_coupon(coupon_id, character_id, target_oid_product,"
        + " discount_rate, expires_at, status) VALUES(1017, 101, 30009, 10, " + futureMs + ", 'AVAILABLE')");
    long aliceCashBeforeHijack = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    Session hijackerBob = makeSession(101, 2L, "Bob");
    Map<String, Object> hijackResp = useCoupon(dao, hijackerBob, 101, 1017, 30009);
    check(resultCode(hijackResp) == 1, "cross-account Session rejected for Alice's character 101");
    check(hijackResp.get(P12StockSaveBridge.STOCK_CASH_SYNC_KEY) == null,
        "cross-account rejection does not set STOCK_CASH_SYNC_KEY");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == aliceCashBeforeHijack,
        "cross-account rejection leaves Alice cash_point untouched");
    check("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=1017")),
        "cross-account rejection preserves Alice coupon AVAILABLE");
  }

  private static void verifyTrimmedSchemaFailClosed() throws Exception {
    Path trimmedFile = Files.createTempFile("coupon-trimmed-schema-", ".db");
    Database db = new Database(trimmedFile.toAbsolutePath().toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
          + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
          + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 0,"
          + " delete_at TEXT)");
      // 裁剪表：缺少 sold_count / min_level / max_level
      exec(db, "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER,"
          + " price_point INTEGER NOT NULL, on_shelf INTEGER NOT NULL DEFAULT 1,"
          + " is_cash_usable INTEGER NOT NULL DEFAULT 1,"
          + " limit_product_count INTEGER NOT NULL DEFAULT 0)");
      exec(db, "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT,"
          + " product_id TEXT, status TEXT NOT NULL DEFAULT 'STORED',"
          + " tab TEXT NOT NULL DEFAULT 'PURCHASE', slot_index INTEGER NOT NULL DEFAULT -1,"
          + " stack_count INTEGER NOT NULL DEFAULT 1)");
      exec(db, "CREATE TABLE p12_cashshop_coupon(coupon_id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + " character_id INTEGER NOT NULL, target_oid_product INTEGER NOT NULL DEFAULT 0,"
          + " discount_rate INTEGER NOT NULL DEFAULT 0, expires_at INTEGER NOT NULL DEFAULT 0,"
          + " status TEXT NOT NULL DEFAULT 'AVAILABLE', used_at INTEGER NOT NULL DEFAULT 0,"
          + " used_oid_product INTEGER NOT NULL DEFAULT 0)");
      exec(db, "INSERT INTO account VALUES(1, 'Alice', 5000, 0)");
      exec(db, "INSERT INTO game_character VALUES(101, 1, 'Alice', 1, 0, NULL)");
      exec(db, "INSERT INTO cash_product(product_id, oid_product, price_point, limit_product_count)"
          + " VALUES('P_TRIM_LIM', 40001, 1000, 1), ('P_TRIM_UNLIM', 40002, 1000, 0)");
      long futureMs = System.currentTimeMillis() + 86_400_000L;
      exec(db, "INSERT INTO p12_cashshop_coupon(coupon_id, character_id, target_oid_product,"
          + " discount_rate, expires_at, status) VALUES"
          + "(2001, 101, 40001, 20, " + futureMs + ", 'AVAILABLE'),"
          + "(2002, 101, 40002, 20, " + futureMs + ", 'AVAILABLE')");

      Session alice = makeSession(101, 1L, "Alice");
      Map<String, Object> failClosed = useCoupon(dao, alice, 101, 2001, 40001);
      check(resultCode(failClosed) == 1,
          "trimmed schema with limit_product_count>0 and missing sold_count fails closed");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 5000L,
          "fail-closed trimmed schema does not deduct cash_point");

      Map<String, Object> unlimitedOk = useCoupon(dao, alice, 101, 2002, 40002);
      check(resultCode(unlimitedOk) == 0,
          "trimmed schema with limit_product_count=0 succeeds without sold_count/level columns");
      check(Boolean.TRUE.equals(unlimitedOk.get(P12StockSaveBridge.STOCK_CASH_SYNC_KEY)),
          "trimmed schema unlimited purchase sets STOCK_CASH_SYNC_KEY");
    } finally {
      db.close();
      Files.deleteIfExists(trimmedFile);
      Files.deleteIfExists(Path.of(trimmedFile + "-wal"));
      Files.deleteIfExists(Path.of(trimmedFile + "-shm"));
    }
  }

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("coupon-limit-stock-ownership-", ".db");
    Database db = new Database(dbFile.toAbsolutePath().toString());
    try {
      seedFullSchema(db);
      seedBaseActors(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyNormalPurchaseAndLimitsAndStock(db, dao);
      verifyConstraintsAndOwnership(db, dao);
      verifyTrimmedSchemaFailClosed();
    } finally {
      db.close();
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
    System.out.println("CouponLimitStockOwnershipRegression passed (" + assertions + " assertions)");
  }
}
