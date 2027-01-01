// 【模块职责】回归验证 Phase9Auction 1000+ 笔过期托管与纯 p9_trades 分批排空，以及 Phase9MarketActivities/WriteTxn 保存点与回滚的 autoCommit 零漂移。
// 【上游入口与下游输出】独立 main 入口；在隔离临时 SQLite 库与代理连接上驱动 Phase9Auction、Phase9MarketActivities 与 WriteTxn。
// 【线程模型与不变量】单线程固定时钟临时库测试；单次 settleExpiredListings 后过期孤儿严格为 0，保存点/回滚异常不漂移 autoCommit 且不掩盖主异常。
// 【修改后的验证入口】执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 后编译并运行 org.jfzr.hardening.L145AuctionExpiryDrainAndSavepointTest。
package org.jfzr.hardening;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.MailService;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.WriteTxn;

public final class L145AuctionExpiryDrainAndSavepointTest {
  private static final long BASE_SEC = 1_810_000_000L;
  private static final int ESCROW_EXPIRED_COUNT = 1000;
  private static final int LEGACY_BAG_COUNT = 25;
  private static final int LEGACY_FULL_BAG_COUNT = 15;
  private static final int LEGACY_ORPHAN_SELLER_COUNT = 5;
  private static final int ACTIVE_UNEXPIRED_COUNT = 5;
  private static final long SELLER_ESCROW = 101L;
  private static final long SELLER_LEGACY_BAG = 102L;
  private static final long SELLER_LEGACY_FULL = 103L;
  private static final long SELLER_MISSING = 999L;
  private static final String ITEM_ORE = "Material_Test_Ore";
  private static final String ITEM_FILLER = "Material_Filler";
  private static int assertions;

  private L145AuctionExpiryDrainAndSavepointTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("jfzr-l145-drain-sp-");
    try {
      scenarioThousandEscrowAndPureLegacyTradesDrain(root.resolve("drain.db"));
      scenarioMarketSavepointZeroAutoCommitDrift(root.resolve("savepoint-normal.db"));
      scenarioSavepointRollbackFailurePreservesPrimaryAndAutoCommit(root.resolve("savepoint-fail.db"));
      scenarioWriteTxnAutoCommitAndThreadLocalGuards(root.resolve("writetxn-guard.db"));
      System.out.println("PASS L145AuctionExpiryDrainAndSavepointTest assertions=" + assertions);
    } finally {
      deleteTree(root);
    }
  }

  private static void scenarioThousandEscrowAndPureLegacyTradesDrain(Path dbPath) throws Exception {
    try (Database db = openFixture(dbPath)) {
      seedThousandEscrowAndLegacyListings(db);
      long settleNow = BASE_SEC + 3600L;

      Phase9Auction.ExpiryReport report = Phase9Auction.settleExpiredListings(db, settleNow);
      int expectedReturned = ESCROW_EXPIRED_COUNT + LEGACY_BAG_COUNT + LEGACY_FULL_BAG_COUNT;
      check(
          report.expiredReturned() == expectedReturned && report.wonSettled() == 0,
          "expected single drain to return " + expectedReturned + ", got " + report);

      check(
          scalar(db, "SELECT count(*) FROM economy_auction_escrow WHERE expires<=?", settleNow) == 0L,
          "remaining expired economy_auction_escrow rows must be 0");
      check(
          scalar(db, "SELECT count(*) FROM p9_trades WHERE qty>0 AND expires<=?", settleNow) == 0L,
          "remaining expired p9_trades rows must be 0");
      check(
          scalar(db, "SELECT count(*) FROM economy_auction_escrow WHERE expires>?", settleNow)
              == ACTIVE_UNEXPIRED_COUNT,
          "unexpired escrow listings must remain untouched");
      check(
          scalar(db, "SELECT count(*) FROM p9_trades WHERE qty>0 AND expires>?", settleNow)
              == ACTIVE_UNEXPIRED_COUNT * 2L,
          "unexpired escrow + pure legacy p9_trades listings must remain untouched");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p4_mail_delivery WHERE owner=? AND source_key LIKE 'auction:material-expire:%'",
                  SELLER_ESCROW)
              == ESCROW_EXPIRED_COUNT,
          "all 1000 expired escrow listings must be returned via mail");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=?",
                  SELLER_LEGACY_BAG,
                  ITEM_ORE)
              == LEGACY_BAG_COUNT,
          "pure p9_trades expired rows for open-bag seller must return to inventory");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p4_mail_delivery WHERE owner=? AND source_key LIKE 'auction:legacy-expire:%'",
                  SELLER_LEGACY_FULL)
              == LEGACY_FULL_BAG_COUNT,
          "pure p9_trades expired rows for full-bag seller must fall back to mail");

      Phase9Auction.ExpiryReport replay = Phase9Auction.settleExpiredListings(db, settleNow);
      check(
          replay.equals(new Phase9Auction.ExpiryReport(0, 0, 0L)),
          "replaying settleExpiredListings must be strictly idempotent: " + replay);
    }
  }

  private static void scenarioMarketSavepointZeroAutoCommitDrift(Path dbPath) throws Exception {
    try (Database db = openFixture(dbPath)) {
      String url = "jdbc:sqlite:" + dbPath.toAbsolutePath();
      try (Connection conn = DriverManager.getConnection(url)) {
        check(conn.getAutoCommit(), "initial connection autoCommit must be true");
        try (WriteTxn tx = new WriteTxn(conn)) {
          invokeDeliverPurchasedItem(
              conn, SELLER_LEGACY_BAG, "l145:sp:bag", ITEM_ORE, 3, "t", "c");
          check(conn.getAutoCommit(), "normal savepoint delivery must not flip autoCommit");
          tx.commit();
        }
        check(conn.getAutoCommit(), "autoCommit must stay true after normal commit");

        fillMaterialTab(conn, SELLER_LEGACY_FULL);
        try (WriteTxn tx = new WriteTxn(conn)) {
          invokeDeliverPurchasedItem(
              conn, SELLER_LEGACY_FULL, "l145:sp:full", ITEM_ORE, 2, "t", "c");
          check(conn.getAutoCommit(), "full-bag savepoint rollback + mail must not flip autoCommit");
          tx.commit();
        }
        check(conn.getAutoCommit(), "autoCommit must stay true after full-bag commit");
        check(
            scalar(db, "SELECT count(*) FROM p4_mail_delivery WHERE owner=? AND source_key='l145:sp:full'",
                SELLER_LEGACY_FULL) == 1L,
            "full-bag delivery must persist mail attachment");
      }
    }
  }

  private static void scenarioSavepointRollbackFailurePreservesPrimaryAndAutoCommit(Path dbPath)
      throws Exception {
    try (Database db = openFixture(dbPath)) {
      String url = "jdbc:sqlite:" + dbPath.toAbsolutePath();
      try (Connection raw = DriverManager.getConnection(url)) {
        fillMaterialTab(raw, SELLER_LEGACY_FULL);
        SQLException rollbackBoom = new SQLException("simulated ROLLBACK TO SAVEPOINT failure");
        AtomicBoolean driftedAc = new AtomicBoolean(true);
        Connection proxy = wrapFailingSavepointRollback(raw, rollbackBoom, driftedAc);

        Throwable caught = null;
        try (WriteTxn tx = new WriteTxn(proxy)) {
          invokeDeliverPurchasedItem(
              proxy, SELLER_LEGACY_FULL, "l145:sp:boom", ITEM_ORE, 1, "t", "c");
          fail("expected RewardInventory.Full to propagate when savepoint rollback fails");
        } catch (Throwable ex) {
          caught = ex;
        }
        check(
            caught instanceof RewardInventory.Full,
            "primary RewardInventory.Full must not be masked, got: " + caught);
        check(
            Arrays.asList(caught.getSuppressed()).contains(rollbackBoom),
            "savepoint rollback failure must be attached via addSuppressed");
        check(
            driftedAc.get() && raw.getAutoCommit(),
            "connection autoCommit must be restored to true after savepoint rollback failure");
        check(
            !WriteTxn.onRollback(c -> {}),
            "WriteTxn CURRENT ThreadLocal must be cleaned after exception exit");
      }
    }
  }

  private static void scenarioWriteTxnAutoCommitAndThreadLocalGuards(Path dbPath) throws Exception {
    String url = "jdbc:sqlite:" + dbPath.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE probe(id INTEGER PRIMARY KEY)");
        st.execute(
            "CREATE TRIGGER tr_rb BEFORE INSERT ON probe "
                + "BEGIN SELECT RAISE(ROLLBACK, 'forced trigger rollback'); END");
      }

      // 1) Explicit JDBC setSavepoint inside WriteTxn drifts autoCommit=false; commit() restores true.
      try (WriteTxn tx = new WriteTxn(conn)) {
        Savepoint sp = conn.setSavepoint("l145_drift_commit");
        check(!conn.getAutoCommit(), "sqlite-jdbc setSavepoint expected to drift autoCommit=false");
        conn.releaseSavepoint(sp);
        tx.commit();
      }
      check(conn.getAutoCommit(), "WriteTxn.commit() must restore drifted autoCommit back to true");
      check(!WriteTxn.onRollback(c -> {}), "CURRENT ThreadLocal must be clear after commit");

      // 2) ROLLBACK failure after RAISE(ROLLBACK) + drift restores autoCommit=true and preserves primary.
      SQLException rollbackErr = null;
      try (WriteTxn tx = new WriteTxn(conn)) {
        Savepoint sp = conn.setSavepoint("l145_drift_rb");
        try (Statement st = conn.createStatement()) {
          st.execute("INSERT INTO probe VALUES(1)");
        } catch (SQLException triggerEx) {
          check(triggerEx.getMessage().contains("forced trigger rollback"), "trigger exception expected");
        }
        try {
          tx.rollback();
        } catch (SQLException ex) {
          rollbackErr = ex;
        }
      }
      check(rollbackErr != null, "explicit rollback after RAISE(ROLLBACK) must surface SQLException");
      check(conn.getAutoCommit(), "WriteTxn.rollback() must restore autoCommit=true even on error");
      check(!WriteTxn.onRollback(c -> {}), "CURRENT ThreadLocal must be clear after rollback failure");

      // 3) BEGIN IMMEDIATE failure restores autoCommit without masking primary exception.
      SQLException beginBoom = new SQLException("simulated BEGIN IMMEDIATE failure");
      AtomicBoolean beginAc = new AtomicBoolean(true);
      Connection beginFailConn = wrapFailingBegin(conn, beginBoom, beginAc);
      SQLException caughtBegin = null;
      try (WriteTxn ignored = new WriteTxn(beginFailConn)) {
        fail("expected BEGIN IMMEDIATE failure");
      } catch (SQLException ex) {
        caughtBegin = ex;
      }
      check(caughtBegin == beginBoom, "BEGIN IMMEDIATE primary failure must not be masked");
      check(beginAc.get(), "autoCommit must be restored after BEGIN IMMEDIATE failure");
      check(!WriteTxn.onRollback(c -> {}), "CURRENT ThreadLocal must remain clear on BEGIN failure");
    }
  }

  private static void seedThousandEscrowAndLegacyListings(Database db) throws Exception {
    try (Connection conn = db.open()) {
      fillMaterialTab(conn, SELLER_LEGACY_FULL);
      try (WriteTxn tx = new WriteTxn(conn)) {
        seedEscrowRows(conn, ESCROW_EXPIRED_COUNT, BASE_SEC - 100L, 200_000L);
        seedEscrowRows(conn, ACTIVE_UNEXPIRED_COUNT, BASE_SEC + 86_400L, 300_000L);
        seedPureLegacyRows(conn, SELLER_LEGACY_BAG, LEGACY_BAG_COUNT, BASE_SEC - 50L);
        seedPureLegacyRows(conn, SELLER_LEGACY_FULL, LEGACY_FULL_BAG_COUNT, BASE_SEC - 40L);
        seedPureLegacyRows(conn, SELLER_MISSING, LEGACY_ORPHAN_SELLER_COUNT, BASE_SEC - 30L);
        seedPureLegacyRows(conn, SELLER_LEGACY_BAG, ACTIVE_UNEXPIRED_COUNT, BASE_SEC + 86_400L);
        tx.commit();
      }
    }
  }

  private static void seedEscrowRows(Connection conn, int count, long expires, long uidBase)
      throws SQLException {
    String tradeSql =
        "INSERT INTO p9_trades(owner,item,qty,price,expires) VALUES(?,?,?,?,?) RETURNING oid";
    String escrowSql =
        "INSERT INTO economy_auction_escrow(oid,seller,item_uid,item_id,qty,price,expires,"
            + "item_row_id,grade,durability,origin_uid,tab,origin_slot) "
            + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)";
    try (PreparedStatement tradePs = conn.prepareStatement(tradeSql);
        PreparedStatement escrowPs = conn.prepareStatement(escrowSql)) {
      for (int i = 0; i < count; i++) {
        tradePs.setLong(1, SELLER_ESCROW);
        tradePs.setString(2, ITEM_ORE);
        tradePs.setInt(3, 1);
        tradePs.setLong(4, 100L);
        tradePs.setLong(5, expires);
        long oid;
        try (ResultSet rs = tradePs.executeQuery()) {
          rs.next();
          oid = rs.getLong(1);
        }
        long uid = uidBase + i;
        escrowPs.setLong(1, oid);
        escrowPs.setLong(2, SELLER_ESCROW);
        escrowPs.setLong(3, uid);
        escrowPs.setString(4, ITEM_ORE);
        escrowPs.setInt(5, 1);
        escrowPs.setLong(6, 100L);
        escrowPs.setLong(7, expires);
        escrowPs.setLong(8, 1001L);
        escrowPs.setString(9, "MIDDLE");
        escrowPs.setDouble(10, 0.0);
        escrowPs.setLong(11, uid);
        escrowPs.setInt(12, 3);
        escrowPs.setInt(13, 0);
        escrowPs.executeUpdate();
      }
    }
  }

  private static void seedPureLegacyRows(Connection conn, long owner, int count, long expires)
      throws SQLException {
    String sql = "INSERT INTO p9_trades(owner,item,qty,price,expires) VALUES(?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < count; i++) {
        ps.setLong(1, owner);
        ps.setString(2, ITEM_ORE);
        ps.setInt(3, 1);
        ps.setLong(4, 80L);
        ps.setLong(5, expires);
        ps.executeUpdate();
      }
    }
  }

  private static Database openFixture(Path dbPath) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    try (Connection conn = db.open()) {
      MailService.ensureSchema(conn);
      installLedgerSchema(conn);
      try (Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
                + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
                + "source_key TEXT NOT NULL,"
                + "mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
                + "PRIMARY KEY(owner,source_key))");
        st.execute(
            "INSERT OR IGNORE INTO account(id,login,password_hash) VALUES"
                + "(10,'escrow_s',''),(11,'legacy_bag_s',''),(12,'legacy_full_s','')");
        st.execute(
            "CREATE TABLE IF NOT EXISTS inventory_tab_map ("
                + "tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT DEFAULT 'ROLE')");
        st.execute(
            "INSERT OR IGNORE INTO inventory_tab_map(tab_value,code,scope) VALUES"
                + "(0,'EQUIPMENT_TAB','ROLE'),(1,'CONSUME_TAB','ROLE'),(3,'MATERIAL_TAB','ROLE')");
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory_expansion ("
                + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo ("
                + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
        st.execute("INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml',1,32,0)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
                + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
                + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,"
                + " item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
                + " grade TEXT DEFAULT 'MIDDLE', durability REAL DEFAULT 100.0,"
                + " stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,"
                + " tab INTEGER NOT NULL DEFAULT 3, enhance_level INTEGER DEFAULT 0,"
                + " option_choice TEXT, expire_time TEXT)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS ItemInfo ("
                + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, "
                + "MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL, "
                + "BindType TEXT, MarketCategory TEXT, ItemLevel INTEGER)");
        st.execute(
            "INSERT OR IGNORE INTO ItemInfo VALUES"
                + "(1001,'Material_Test_Ore','MATERIAL_TAB',999,0,'MIDDLE',0.0,'NONE','MATERIAL',1),"
                + "(1002,'Material_Filler','MATERIAL_TAB',1,0,'LOW',0.0,'NONE','MATERIAL',1)");
        st.execute(
            "INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
                + "(101,10,0,'EscrowSeller',1,60,10000),"
                + "(102,11,0,'LegacyBagSeller',1,60,10000),"
                + "(103,12,0,'LegacyFullSeller',1,60,10000)");
      }
    }
    return db;
  }

  private static void installLedgerSchema(Connection conn) throws Exception {
    Class<?> ledgerSchema = Class.forName("org.jfzr.economy.zenith.LedgerSchema");
    Method install = ledgerSchema.getDeclaredMethod("install", Connection.class);
    install.setAccessible(true);
    install.invoke(null, conn);
  }

  private static void fillMaterialTab(Connection conn, long characterId) throws Exception {
    int capacity = InventoryCapacityDao.capacity(conn, characterId, 3);
    try (WriteTxn tx = new WriteTxn(conn)) {
      for (int i = 0; i < capacity; i++) {
        RewardInventory.give(conn, characterId, ITEM_FILLER, 1);
      }
      tx.commit();
    }
  }

  private static void invokeDeliverPurchasedItem(
      Connection conn, long owner, String sourceKey, String item, int qty, String title, String content)
      throws Exception {
    Class<?> clazz = Class.forName("org.jfzr.feature.Phase9MarketActivities");
    Method method =
        clazz.getDeclaredMethod(
            "deliverPurchasedItem",
            Connection.class,
            long.class,
            String.class,
            String.class,
            int.class,
            String.class,
            String.class);
    method.setAccessible(true);
    try {
      method.invoke(null, conn, owner, sourceKey, item, qty, title, content);
    } catch (InvocationTargetException ex) {
      Throwable target = ex.getTargetException();
      if (target instanceof Exception e) {
        throw e;
      }
      if (target instanceof Error err) {
        throw err;
      }
      throw new RuntimeException(target);
    }
  }

  private static Connection wrapFailingSavepointRollback(
      Connection delegate, SQLException rollbackBoom, AtomicBoolean trackedAc) {
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              String name = method.getName();
              if ("getAutoCommit".equals(name)) {
                return trackedAc.get();
              }
              if ("setAutoCommit".equals(name)) {
                trackedAc.set((Boolean) args[0]);
                return null;
              }
              if ("createStatement".equals(name) && (args == null || args.length == 0)) {
                return wrapStatementForSavepointBoom(delegate.createStatement(), rollbackBoom, trackedAc);
              }
              return invokeTarget(method, delegate, args);
            });
  }

  private static Statement wrapStatementForSavepointBoom(
      Statement delegate, SQLException rollbackBoom, AtomicBoolean trackedAc) {
    return (Statement)
        Proxy.newProxyInstance(
            Statement.class.getClassLoader(),
            new Class<?>[] {Statement.class},
            (proxy, method, args) -> {
              if ("execute".equals(method.getName()) && args != null && args.length == 1) {
                String sql = String.valueOf(args[0]);
                if (sql.startsWith("ROLLBACK TO SAVEPOINT")) {
                  trackedAc.set(false);
                  throw rollbackBoom;
                }
              }
              return invokeTarget(method, delegate, args);
            });
  }

  private static Connection wrapFailingBegin(
      Connection delegate, SQLException beginBoom, AtomicBoolean trackedAc) {
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              String name = method.getName();
              if ("getAutoCommit".equals(name)) {
                return trackedAc.get();
              }
              if ("setAutoCommit".equals(name)) {
                trackedAc.set((Boolean) args[0]);
                return null;
              }
              if ("isClosed".equals(name)) {
                return false;
              }
              if ("createStatement".equals(name) && (args == null || args.length == 0)) {
                return wrapStatementForBeginBoom(delegate.createStatement(), beginBoom, trackedAc);
              }
              return invokeTarget(method, delegate, args);
            });
  }

  private static Statement wrapStatementForBeginBoom(
      Statement delegate, SQLException beginBoom, AtomicBoolean trackedAc) {
    return (Statement)
        Proxy.newProxyInstance(
            Statement.class.getClassLoader(),
            new Class<?>[] {Statement.class},
            (proxy, method, args) -> {
              if ("execute".equals(method.getName())
                  && args != null
                  && args.length == 1
                  && "BEGIN IMMEDIATE".equals(args[0])) {
                trackedAc.set(false);
                throw beginBoom;
              }
              return invokeTarget(method, delegate, args);
            });
  }

  private static Object invokeTarget(Method method, Object target, Object[] args) throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException ex) {
      throw ex.getTargetException();
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      fail(msg);
    }
    assertions++;
  }

  private static void fail(String msg) {
    throw new AssertionError("FAIL: " + msg);
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
