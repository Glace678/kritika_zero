// 【模块职责】验证 BuyBackService 的限时道具过期拦截、畸形时间 fail-closed、并发双回购与 Legacy DB 缺列守卫。
// 【上游入口与下游输出】直接驱动 TownShopSync.sell 与 BuyBackService.remember/list/restore，校验 SQLite 金币与库存守恒。
// 【线程模型与不变量】独立临时库执行单线程与双线程并发验证；已过期或畸形票据不得登记、列出或恢复。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 BuyBackService 过期过滤或 Legacy 列守卫后重跑本回归。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.game.TownShopSync;

public final class BuyBackExpiryAndLegacyRegression {
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String GEAR_ID = "EQ_Test_Sword_01";
  private static final String PAST_EXPIRE = "2000-01-01 00:00:00";
  private static final String FUTURE_EXPIRE = "2099-12-31 23:59:59";
  private static final String MALFORMED_EXPIRE = "not-a-timestamp";

  private BuyBackExpiryAndLegacyRegression() {}

  public static void main(String[] args) throws Exception {
    runModernSchemaChecks();
    runLegacySchemaChecks();
    System.out.println("BuyBackExpiryAndLegacyRegression PASS");
  }

  private static void runModernSchemaChecks() throws Exception {
    Path dir = Files.createTempDirectory("buyback-expiry-modern-");
    try (Database db = new Database(dir.resolve("modern.db").toString(), SoloBalance.VANILLA)) {
      setupSchema(db, true);
      verifyExpiredAndMalformedRememberRejected(db);
      verifyPermanentAndFutureAllowed(db);
      verifyExpiredTicketHiddenAndRejected(db);
      verifyMalformedTicketHiddenAndRejected(db);
      verifyConcurrentDoubleRepurchase(db);
    } finally {
      deleteTree(dir);
    }
  }

  private static void runLegacySchemaChecks() throws Exception {
    Path dir = Files.createTempDirectory("buyback-expiry-legacy-");
    try (Database db = new Database(dir.resolve("legacy.db").toString(), SoloBalance.VANILLA)) {
      setupSchema(db, false);
      verifyLegacyDbWithoutExpireColumn(db);
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyExpiredAndMalformedRememberRejected(Database db) throws Exception {
    long goldBefore = readGold(db);
    EconomyTransaction.write(
        db,
        c -> {
          insertGear(c, 101L, 0, 1, 5001L, PAST_EXPIRE, true);
          insertGear(c, 102L, 0, 2, 5002L, MALFORMED_EXPIRE, true);
          return null;
        });

    expectIllegalArg(
        () ->
            EconomyTransaction.write(
                db, c -> BuyBackService.remember(c, OWNER, VENDOR, 101L, 1, 500L)),
        "Cannot sell or record expired item");
    expectIllegalArg(
        () ->
            EconomyTransaction.write(
                db, c -> BuyBackService.remember(c, OWNER, VENDOR, 102L, 1, 500L)),
        "Cannot sell or record expired item");
    expectIllegalArg(
        () -> TownShopSync.sell(db, OWNER, VENDOR, 0, 1, 1), "Cannot sell or record expired item");
    expectIllegalArg(
        () -> TownShopSync.sell(db, OWNER, VENDOR, 0, 2, 1), "Cannot sell or record expired item");

    need(readGold(db) == goldBefore, "gold must roll back on expired/malformed sale");
    try (Connection c = db.open()) {
      need(count(c, "SELECT count(*) FROM character_inventory WHERE id IN (101,102)") == 2, "items intact");
      need(count(c, "SELECT count(*) FROM track2_merchant_sale WHERE owner=?", OWNER) == 0, "no ticket");
    }
  }

  private static void verifyPermanentAndFutureAllowed(Database db) throws Exception {
    EconomyTransaction.write(
        db,
        c -> {
          insertGear(c, 201L, 0, 3, 6001L, null, true);
          insertGear(c, 202L, 0, 4, 6002L, "", true);
          insertGear(c, 203L, 0, 5, 6003L, FUTURE_EXPIRE, true);
          return null;
        });

    long goldStart = readGold(db);
    TownShopSync.sell(db, OWNER, VENDOR, 0, 3, 1);
    TownShopSync.sell(db, OWNER, VENDOR, 0, 4, 1);
    TownShopSync.sell(db, OWNER, VENDOR, 0, 5, 1);

    BuyBackService service = new BuyBackService(db);
    List<BuyBackService.Offer> offers = service.list(OWNER, VENDOR);
    need(offers.size() == 3, "permanent and future items must be listed");
    for (BuyBackService.Offer offer : offers) {
      service.restore(OWNER, VENDOR, offer.ticket());
    }
    need(readGold(db) == goldStart, "gold must be conserved after full roundtrip");

    try (Connection c = db.open()) {
      String restoredExpire = queryString(c, "SELECT expire_time FROM character_inventory WHERE id=203");
      need(FUTURE_EXPIRE.equals(restoredExpire), "future expire_time must be preserved");
      need(count(c, "SELECT count(*) FROM track2_merchant_sale WHERE owner=?", OWNER) == 0, "tickets consumed");
    }
  }

  private static void verifyExpiredTicketHiddenAndRejected(Database db) throws Exception {
    EconomyTransaction.write(
        db,
        c -> {
          insertGear(c, 301L, 0, 6, 7001L, FUTURE_EXPIRE, true);
          return null;
        });

    TownShopSync.sell(db, OWNER, VENDOR, 0, 6, 1);
    BuyBackService service = new BuyBackService(db);
    List<BuyBackService.Offer> before = service.list(OWNER, VENDOR);
    need(before.size() == 1, "future item must appear before expiry");
    long ticket = before.get(0).ticket();

    EconomyTransaction.write(
        db,
        c ->
            EconomyTransaction.change(
                c, "UPDATE track2_merchant_sale SET expire_time=? WHERE id=?", PAST_EXPIRE, ticket));

    need(service.list(OWNER, VENDOR).isEmpty(), "expired ticket must be omitted from list");
    long goldBefore = readGold(db);
    expectIllegalArg(() -> service.restore(OWNER, VENDOR, ticket), "No such sale");
    need(readGold(db) == goldBefore, "gold must not change on expired restore");
    try (Connection c = db.open()) {
      need(count(c, "SELECT count(*) FROM character_inventory WHERE id=301") == 0, "expired item not restored");
    }
  }

  private static void verifyMalformedTicketHiddenAndRejected(Database db) throws Exception {
    EconomyTransaction.write(
        db,
        c -> {
          insertGear(c, 302L, 0, 7, 7002L, FUTURE_EXPIRE, true);
          return null;
        });

    TownShopSync.sell(db, OWNER, VENDOR, 0, 7, 1);
    BuyBackService service = new BuyBackService(db);
    long ticket = service.list(OWNER, VENDOR).get(0).ticket();

    EconomyTransaction.write(
        db,
        c ->
            EconomyTransaction.change(
                c,
                "UPDATE track2_merchant_sale SET expire_time=? WHERE id=?",
                MALFORMED_EXPIRE,
                ticket));

    need(service.list(OWNER, VENDOR).isEmpty(), "malformed expire_time must fail closed in list");
    expectIllegalArg(() -> service.restore(OWNER, VENDOR, ticket), "No such sale");
  }

  private static void verifyConcurrentDoubleRepurchase(Database db) throws Exception {
    EconomyTransaction.write(
        db,
        c -> {
          insertGear(c, 401L, 0, 8, 8001L, FUTURE_EXPIRE, true);
          return null;
        });

    long goldBeforeSell = readGold(db);
    TownShopSync.sell(db, OWNER, VENDOR, 0, 8, 1);
    BuyBackService service = new BuyBackService(db);
    long ticket = service.list(OWNER, VENDOR).get(0).ticket();

    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger wins = new AtomicInteger();
    AtomicInteger rejects = new AtomicInteger();
    AtomicInteger unexpected = new AtomicInteger();

    Runnable worker =
        () -> {
          ready.countDown();
          try {
            start.await();
            service.restore(OWNER, VENDOR, ticket);
            wins.incrementAndGet();
          } catch (IllegalArgumentException e) {
            rejects.incrementAndGet();
          } catch (Exception e) {
            unexpected.incrementAndGet();
          }
        };

    Thread t1 = new Thread(worker);
    Thread t2 = new Thread(worker);
    t1.start();
    t2.start();
    ready.await();
    start.countDown();
    t1.join(5000);
    t2.join(5000);

    need(unexpected.get() == 0, "no unexpected errors in concurrent repurchase");
    need(wins.get() == 1 && rejects.get() == 1, "exactly one repurchase must win");
    need(readGold(db) == goldBeforeSell, "gold conserved under concurrent repurchase");
    try (Connection c = db.open()) {
      need(count(c, "SELECT count(*) FROM character_inventory WHERE id=401") == 1, "single item restored");
    }
  }

  private static void verifyLegacyDbWithoutExpireColumn(Database db) throws Exception {
    try (Connection c = db.open()) {
      need(
          count(c, "SELECT count(*) FROM pragma_table_info('character_inventory') WHERE name='expire_time'")
              == 0,
          "legacy fixture must not have expire_time column");
    }

    EconomyTransaction.write(
        db,
        c -> {
          insertGear(c, 501L, 0, 1, 9001L, null, false);
          return null;
        });

    long goldBeforeSell = readGold(db);
    TownShopSync.sell(db, OWNER, VENDOR, 0, 1, 1);
    need(readGold(db) == goldBeforeSell + 500L, "legacy sell must credit gold");

    BuyBackService service = new BuyBackService(db);
    List<BuyBackService.Offer> offers = service.list(OWNER, VENDOR);
    need(offers.size() == 1, "legacy ticket must be listed");
    long ticket = offers.get(0).ticket();

    try (Connection c = db.open()) {
      String savedExpire = queryString(c, "SELECT expire_time FROM track2_merchant_sale WHERE id=?", ticket);
      need("".equals(savedExpire), "legacy remember must write empty expire_time");
    }

    BuyBackService.Restored restored = service.restore(OWNER, VENDOR, ticket);
    need(restored.instance() == 501L && restored.slot() == 1, "legacy restore must preserve item");
    need(readGold(db) == goldBeforeSell, "legacy roundtrip must conserve gold");
  }

  private static void setupSchema(Database db, boolean withExpireColumn) throws Exception {
    db.applySchema();
    EconomyTransaction.write(
        db,
        c -> {
          try (var st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS character_inventory");
            String expireCol = withExpireColumn ? "expire_time TEXT," : "";
            st.execute(
                "CREATE TABLE character_inventory("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
                    + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
                    + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
                    + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
                    + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
                    + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
                    + "enhance_level INTEGER NOT NULL DEFAULT 0,"
                    + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,"
                    + "option_choice TEXT,"
                    + expireCol
                    + "tab INTEGER NOT NULL DEFAULT 0)");
            createSupportTables(st);
            seedFixtures(st);
          }
          return null;
        });
  }

  private static void createSupportTables(java.sql.Statement st) throws SQLException {
    st.execute(
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL,"
            + "kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),"
            + "status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,"
            + "PRIMARY KEY(instance_id,kind,status_key))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS FixedNpcInfo"
            + "(row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS ItemInfo"
            + "(row_id INTEGER PRIMARY KEY, Id TEXT, SellPrice INTEGER, PriceCategory TEXT,"
            + " Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT,"
            + " MaxPossessionLimit INTEGER, MaxStackCount INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion"
            + "(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
    st.execute("INSERT INTO inventory_tab_map(code,tab_value,scope) VALUES('EQUIPMENT_TAB',0,'ROLE')");
    st.execute(
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo"
            + "(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    st.execute(
        "INSERT INTO InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file)"
            + " VALUES(1,48,0,'GeneralInfo_CN.xml')");
  }

  private static void seedFixtures(java.sql.Statement st) throws SQLException {
    st.execute("INSERT INTO ClassInfo(row_id,Id,ClassType) VALUES(1,'WARRIOR',1)");
    st.execute("INSERT INTO ShopInfo(row_id,IsCanonical) VALUES(1,1)");
    st.execute(
        "INSERT INTO FixedNpcInfo(row_id,Id,Shop_table,Shop_row_id)"
            + " VALUES(1,'" + VENDOR + "','ShopInfo',1)");
    st.execute(
        "INSERT INTO ItemInfo(row_id,Id,SellPrice,PriceCategory,Grade,ItemLevel,CanSellTotheShop,"
            + "MaxPossessionLimit,MaxStackCount)"
            + " VALUES(1,'" + GEAR_ID + "',500,'WEAPON','RARE',75,'true',0,1)");
    st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'expiry-legacy-test','')");
    st.execute(
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
            + " VALUES(1,1,0,'Tester',1,75,100000,0)");
  }

  private static void insertGear(
      Connection c,
      long id,
      int tab,
      int slot,
      long serialLo,
      String expireTime,
      boolean withExpireColumn)
      throws SQLException {
    if (withExpireColumn) {
      EconomyTransaction.change(
          c,
          """
          INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,
            item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,
            enhance_level,expire_time,tab)
          VALUES(?,?,?,?,?,?,?,1,'RARE',100.0,1,0,0,?,?)""",
          id, OWNER, (tab << 16) | slot, slot, serialLo, 0L, GEAR_ID, expireTime, tab);
      return;
    }
    EconomyTransaction.change(
        c,
        """
        INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,
          item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,
          enhance_level,tab)
        VALUES(?,?,?,?,?,?,?,1,'RARE',100.0,1,0,0,?)""",
        id, OWNER, (tab << 16) | slot, slot, serialLo, 0L, GEAR_ID, tab);
  }

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static void expectIllegalArg(Action action, String expectedFragment) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException e) {
      need(
          e.getMessage() != null && e.getMessage().contains(expectedFragment),
          "unexpected message: " + e.getMessage());
      return;
    }
    throw new AssertionError("expected IllegalArgumentException containing: " + expectedFragment);
  }

  private static long readGold(Database db) throws SQLException {
    try (Connection c = db.open()) {
      return count(c, "SELECT gold FROM game_character WHERE id=?", OWNER);
    }
  }

  private static long count(Connection c, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        need(rs.next(), "empty scalar query: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static String queryString(Connection c, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        need(rs.next(), "empty string query: " + sql);
        return rs.getString(1);
      }
    }
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    } catch (Exception ignored) {
    }
  }

  private static void need(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
