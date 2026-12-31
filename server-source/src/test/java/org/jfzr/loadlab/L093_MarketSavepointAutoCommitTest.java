/* 【模块职责】复现 ReproB 保存点污染 autoCommit 基线，并回归验证 L093_SavepointAutoCommitGuard 在正常入包、满包转邮件、SQLITE_IOERR 回滚及异常边界下的不变量。
 * 【上游入口与下游输出】独立 main 回归入口；使用隔离临时 SQLite 库与动态代理连接校验 autoCommit 守恒、金币与库存守恒及 suppressed 异常链。
 * 【线程模型与不变量】不触碰真实存档；退出前清理临时目录；复用同一 Connection 连续跑完三条发货路径后 autoCommit 始终保持 true。
 * 【修改后的验证入口】执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 后编译并运行 org.jfzr.loadlab.L093_MarketSavepointAutoCommitTest。
 */

package org.jfzr.loadlab;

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
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L093_SavepointAutoCommitGuard;

public final class L093_MarketSavepointAutoCommitTest {
  private static final long CHAR_ID = 1L;
  private static final long MARKET_OID = 10001L;
  private static final long UNIT_PRICE = 100L;
  private static final String ITEM_ORE = "Material_Test_Ore";
  private static final String ITEM_FILLER = "Material_Filler";
  private static int assertions;

  private L093_MarketSavepointAutoCommitTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l093-savepoint-ac-");
    try {
      verifyReproBBaseline(root.resolve("repro-b-baseline.db"));
      verifyGuardedMarketDeliveryPaths(root.resolve("guarded-market.db"));
      verifySavepointNameValidation();
      verifyRollbackCleanupFailurePreservesPrimary();
      verifyRestoreAutoCommitEdgeCases(root.resolve("restore-edge.db"));
      System.out.println(
          "L093_MarketSavepointAutoCommitTest passed (" + assertions + " assertions)");
    } finally {
      deleteTree(root);
    }
  }

  /** Reproduces ReproB: JDBC setSavepoint inside WriteTxn flips autoCommit to false and leaks. */
  private static void verifyReproBBaseline(Path dbPath) throws Exception {
    String url = "jdbc:sqlite:" + dbPath.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE probe(id INTEGER PRIMARY KEY, val INTEGER)");
      }
      boolean acBefore = conn.getAutoCommit();
      check(acBefore, "ReproB baseline: acBefore must be true");

      boolean acAfterSp;
      try (WriteTxn tx = new WriteTxn(conn)) {
        Savepoint sp = conn.setSavepoint("p9_mkt_inv");
        acAfterSp = conn.getAutoCommit();
        try (Statement st = conn.createStatement()) {
          st.execute("INSERT INTO probe VALUES(1, 42)");
        }
        conn.releaseSavepoint(sp);
        tx.commit();
      }
      boolean acAfterCommit = conn.getAutoCommit();
      check(!acAfterSp, "ReproB baseline: sqlite-jdbc setSavepoint must flip acAfterSp=false");
      check(
          !acAfterCommit,
          "ReproB baseline: unpatched WriteTxn leaves acAfterCommit=false after commit");

      L093_SavepointAutoCommitGuard.restoreAutoCommitIfDrifted(conn, acBefore);
      check(
          conn.getAutoCommit(),
          "restoreAutoCommitIfDrifted must restore drifted connection back to true");
      try (WriteTxn nextTx = new WriteTxn(conn);
          Statement st = conn.createStatement()) {
        st.execute("INSERT INTO probe VALUES(2, 99)");
        nextTx.commit();
      }
      check(
          conn.getAutoCommit(),
          "reused connection after restoreAutoCommitIfDrifted must stay autoCommit=true");
      check(
          queryLong(conn, "SELECT count(*) FROM probe") == 2L,
          "subsequent WriteTxn on restored connection must commit cleanly");
    }
  }

  /** Verifies B2 (normal), B3 (full-bag mail), and B4 (SQLITE_IOERR rollback) on a reused conn. */
  private static void verifyGuardedMarketDeliveryPaths(Path dbPath) throws Exception {
    seedMarketDatabase(dbPath);
    String url = "jdbc:sqlite:" + dbPath.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      try (Statement st = conn.createStatement()) {
        st.execute("PRAGMA foreign_keys=ON");
      }
      check(conn.getAutoCommit(), "initial reused connection autoCommit must be true");

      // B2: normal inventory delivery (gold 1_000_000 -> 999_900, stock 10 -> 9)
      boolean b2InBag = executeGuardedBuy(conn, 1, "market:buy:b2", false);
      check(b2InBag, "B2 must deliver directly into character_inventory");
      check(conn.getAutoCommit(), "B2: autoCommit must remain true after commit");
      check(queryLong(conn, "SELECT gold FROM game_character WHERE id=1") == 999_900L, "B2 gold");
      check(queryLong(conn, "SELECT stock FROM p9_market WHERE oid=?", MARKET_OID) == 9L, "B2 stock");
      check(
          queryLong(
                  conn,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=1 AND item_id=?",
                  ITEM_ORE)
              == 1L,
          "B2 inventory count == 1");

      // Fill MATERIAL_TAB completely so next buy triggers RewardInventory.Full -> mail fallback
      fillMaterialTabToCapacity(conn);

      // B3: full bag savepoint rollback + mail fallback (gold 999_900 -> 999_700, stock 9 -> 7)
      boolean b3InBag = executeGuardedBuy(conn, 2, "market:buy:b3", false);
      check(!b3InBag, "B3 must fall back to mail delivery when bag is full");
      check(conn.getAutoCommit(), "B3: autoCommit must remain true after savepoint rollback+mail");
      check(queryLong(conn, "SELECT gold FROM game_character WHERE id=1") == 999_700L, "B3 gold");
      check(queryLong(conn, "SELECT stock FROM p9_market WHERE oid=?", MARKET_OID) == 7L, "B3 stock");
      check(
          queryLong(
                  conn,
                  "SELECT count(*) FROM track2_mail WHERE owner=1 AND item=? AND quantity=2",
                  ITEM_ORE)
              == 1L,
          "B3 mail count == 1");

      // B4: inject SQLITE_IOERR mid-delivery -> outer WriteTxn rolls back (999700->999700, 7->7)
      SQLException ioErrCaught = null;
      try {
        executeGuardedBuy(conn, 1, "market:buy:b4", true);
        fail("B4 must throw injected SQLITE_IOERR");
      } catch (SQLException ex) {
        ioErrCaught = ex;
      }
      check(
          ioErrCaught != null && ioErrCaught.getMessage().contains("SQLITE_IOERR"),
          "B4 must propagate SQLITE_IOERR primary exception");
      check(conn.getAutoCommit(), "B4: autoCommit must remain true after outer WriteTxn rollback");
      check(
          queryLong(conn, "SELECT gold FROM game_character WHERE id=1") == 999_700L,
          "B4 gold conserved 999700->999700");
      check(
          queryLong(conn, "SELECT stock FROM p9_market WHERE oid=?", MARKET_OID) == 7L,
          "B4 stock conserved 7->7");
      check(
          queryLong(conn, "SELECT count(*) FROM track2_mail WHERE owner=1") == 1L,
          "B4 must not create partial mail");
    }
  }

  private static boolean executeGuardedBuy(
      Connection conn, int qty, String sourceKey, boolean injectIoErr) throws Exception {
    boolean initialAc = conn.getAutoCommit();
    try (WriteTxn tx = new WriteTxn(conn)) {
      long cost = UNIT_PRICE * qty;
      execUpdate(conn, "UPDATE p9_market SET stock=stock-? WHERE oid=? AND stock>=?", qty, MARKET_OID, qty);
      execUpdate(conn, "UPDATE game_character SET gold=gold-? WHERE id=?", cost, CHAR_ID);
      boolean inBag =
          L093_SavepointAutoCommitGuard.runInRawSavepoint(
              conn,
              "p9_mkt_inv",
              () -> {
                if (injectIoErr) {
                  throw new SQLException("[SQLITE_IOERR] simulated disk I/O error mid-delivery");
                }
                RewardInventory.give(conn, CHAR_ID, ITEM_ORE, qty);
              },
              RewardInventory.Full.class);
      check(conn.getAutoCommit() == initialAc, "autoCommit must not drift inside WriteTxn");
      if (!inBag) {
        deliverMailFallback(conn, sourceKey, qty);
      }
      tx.commit();
      L093_SavepointAutoCommitGuard.restoreAutoCommitIfDrifted(conn, initialAc);
      return inBag;
    } catch (Exception ex) {
      L093_SavepointAutoCommitGuard.restoreAutoCommitIfDrifted(conn, initialAc, ex);
      throw ex;
    }
  }

  private static void deliverMailFallback(Connection conn, String sourceKey, int qty)
      throws SQLException {
    long uid = TradeModels.allocateSplitUid(conn);
    EscrowedItemSpec spec =
        new EscrowedItemSpec(uid, uid, ITEM_ORE, 1001L, "MIDDLE", 0.0, qty, 0, null, 3, 0);
    MailService.deliverEscrowedItem(
        conn, CHAR_ID, sourceKey, "市场购买到货", "背包已满，已转邮件发货。", 0, 0L, 0L, "拍卖行", "AUCTION", spec);
  }

  private static void fillMaterialTabToCapacity(Connection conn) throws Exception {
    int capacity = InventoryCapacityDao.capacity(conn, CHAR_ID, 3);
    int used = (int) queryLong(conn, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=3");
    int toFill = capacity - used;
    try (WriteTxn tx = new WriteTxn(conn)) {
      for (int i = 0; i < toFill; i++) {
        RewardInventory.give(conn, CHAR_ID, ITEM_FILLER, 1);
      }
      tx.commit();
    }
    int occupied =
        (int) queryLong(conn, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=3");
    check(occupied == capacity, "MATERIAL_TAB must be filled to capacity (" + capacity + ")");
    // Ensure existing Material_Test_Ore stack is also at max stack so it cannot absorb new items
    execUpdate(
        conn,
        "UPDATE character_inventory SET stack_count=999 WHERE character_id=1 AND item_id=?",
        ITEM_ORE);
  }

  private static void verifySavepointNameValidation() {
    Connection dummy = (Connection) Proxy.newProxyInstance(
        Connection.class.getClassLoader(),
        new Class<?>[] {Connection.class},
        (p, m, a) -> {
          throw new UnsupportedOperationException(m.getName());
        });
    String[] badNames = {null, "", "p9; DROP TABLE x", "p9-bad", "p9 bad", "p9.bad"};
    for (String bad : badNames) {
      boolean threw = false;
      try {
        L093_SavepointAutoCommitGuard.runInRawSavepoint(
            dummy, bad, () -> {}, RewardInventory.Full.class);
      } catch (IllegalArgumentException expected) {
        threw = true;
      } catch (Exception other) {
        fail("expected IllegalArgumentException for " + bad + ", got " + other);
      }
      check(threw, "unsafe savepoint name must be rejected: " + bad);
    }
    check(
        L093_SavepointAutoCommitGuard.isInventoryFullBridgeException(
            new IllegalArgumentException("INVENTORY_FULL: tab=3")),
        "bridge full-bag predicate must match INVENTORY_FULL prefix");
    check(
        !L093_SavepointAutoCommitGuard.isInventoryFullBridgeException(
            new IllegalArgumentException("OTHER_ERROR")),
        "bridge full-bag predicate must reject non-full IllegalArgumentException");
  }

  private static void verifyRollbackCleanupFailurePreservesPrimary() {
    SQLException rollbackIoErr = new SQLException("[SQLITE_IOERR] rollback savepoint failed");
    Connection failingRollbackConn = proxyFailingSavepointRollback(rollbackIoErr);
    RewardInventory.Full primaryFull = new RewardInventory.Full();

    Exception caught = null;
    try {
      L093_SavepointAutoCommitGuard.runInRawSavepoint(
          failingRollbackConn,
          "p9_mkt_inv",
          () -> {
            throw primaryFull;
          },
          RewardInventory.Full.class);
      fail("must rethrow primary exception when ROLLBACK TO SAVEPOINT fails");
    } catch (Exception ex) {
      caught = ex;
    }
    check(caught == primaryFull, "primary exception must not be swallowed on cleanup failure");
    check(
        Arrays.asList(caught.getSuppressed()).contains(rollbackIoErr),
        "ROLLBACK TO SAVEPOINT failure must be attached via addSuppressed");
  }

  private static void verifyRestoreAutoCommitEdgeCases(Path dbPath) throws Exception {
    String url = "jdbc:sqlite:" + dbPath.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      conn.setAutoCommit(false);
      L093_SavepointAutoCommitGuard.restoreAutoCommitIfDrifted(conn, false);
      check(!conn.getAutoCommit(), "expectedAutoCommit=false must not be forced to true");

      conn.setAutoCommit(true);
      L093_SavepointAutoCommitGuard.restoreAutoCommitIfDrifted(conn, false);
      check(!conn.getAutoCommit(), "drifted true must restore back to expectedAutoCommit=false");
    }

    SQLException primary = new SQLException("outer commit failed");
    SQLException restoreErr = new SQLException("setAutoCommit failed on closed socket");
    Connection failingSetAc = proxyFailingSetAutoCommit(restoreErr);
    L093_SavepointAutoCommitGuard.restoreAutoCommitIfDrifted(failingSetAc, true, primary);
    check(
        Arrays.asList(primary.getSuppressed()).contains(restoreErr),
        "restoreAutoCommitIfDrifted must attach restore failure to primary via addSuppressed");
  }

  private static Connection proxyFailingSavepointRollback(SQLException rollbackError) {
    Statement stmt =
        (Statement)
            Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[] {Statement.class},
                (proxy, method, args) -> {
                  String name = method.getName();
                  if ("execute".equals(name) && args != null && args.length == 1) {
                    String sql = String.valueOf(args[0]);
                    if (sql.startsWith("ROLLBACK TO SAVEPOINT ")) {
                      throw rollbackError;
                    }
                    return false;
                  }
                  if ("close".equals(name)) {
                    return null;
                  }
                  throw new UnsupportedOperationException(name);
                });
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              if ("createStatement".equals(method.getName())) {
                return stmt;
              }
              throw new UnsupportedOperationException(method.getName());
            });
  }

  private static Connection proxyFailingSetAutoCommit(SQLException setAcError) {
    AtomicBoolean currentAc = new AtomicBoolean(false);
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              String name = method.getName();
              if ("isClosed".equals(name)) {
                return false;
              }
              if ("getAutoCommit".equals(name)) {
                return currentAc.get();
              }
              if ("setAutoCommit".equals(name)) {
                throw setAcError;
              }
              throw new UnsupportedOperationException(name);
            });
  }

  private static void seedMarketDatabase(Path dbPath) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
      db.applySchema();
      EquipmentMigration.apply(db);
      try (Connection conn = db.open()) {
        MailService.ensureSchema(conn);
      }
      Phase9Endgame.install(db);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("INSERT INTO account(id,login,password_hash) VALUES (1,'l093_buyer','')");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
                + "VALUES (1,1,0,'L093Buyer',1,70,1000000)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS inventory_tab_map("
                + "tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT)");
        st.execute(
            "INSERT OR IGNORE INTO inventory_tab_map VALUES "
                + "(0,'EQUIPMENT_TAB','ROLE'),(1,'CONSUME_TAB','ROLE'),(2,'QUEST_TAB','ROLE'),"
                + "(3,'MATERIAL_TAB','ROLE'),(4,'AVATAR_TAB','ROLE')");
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
                + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
                + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
        st.execute("INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 8, 0)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS ItemInfo("
                + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER,"
                + " MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
        st.execute(
            "INSERT INTO ItemInfo VALUES "
                + "(1001,'Material_Test_Ore','MATERIAL_TAB',999,0,'MIDDLE',0.0),"
                + "(1002,'Material_Filler','MATERIAL_TAB',1,0,'LOW',0.0)");
        st.execute(
            "INSERT INTO p9_market(oid,epoch,item,price,stock) VALUES ("
                + MARKET_OID
                + ",100,'Material_Test_Ore',"
                + UNIT_PRICE
                + ",10)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
                + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
                + "source_key TEXT NOT NULL,"
                + "mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
                + "PRIMARY KEY(owner,source_key))");
      }
    }
  }

  private static void execUpdate(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      int rows = ps.executeUpdate();
      check(rows == 1, "expected 1 updated row for: " + sql + ", got " + rows);
    }
  }

  private static long queryLong(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      fail(message);
    }
    assertions++;
  }

  private static void fail(String message) {
    throw new AssertionError("FAIL: " + message);
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
