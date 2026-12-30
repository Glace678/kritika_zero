/* 【模块职责】定向回归验证 WriteTxn 单次回滚、TransactionRollback 异常保护与 EnhanceService 托管事务。
 * 【上游入口与下游输出】独立运行于临时 SQLite 库与动态代理连接，验证主异常保留及零部分写入残留。
 * 【线程模型与不变量】绝不触碰真实存档库；每次运行结束清理临时目录，断言主异常不被回滚异常覆盖。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 WriteTxn、TransactionRollback 或 EnhanceService 事务边界后必须复跑本用例。
 */

package org.jfzr.feature;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.TransactionRollback;
import org.jfzr.economy.zenith.StockIdentity;

public final class WriteTxnRollbackMaskingRegression {
  private record EnhanceSnapshot(
      long gold, long enhanceLevel, long stoneCount, long blessingRows, long pityRows, long journalRows) {}

  private WriteTxnRollbackMaskingRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("write-txn-rollback-reg-");
    try {
      testWriteTxnSingleRollbackAfterTriggerAutoRollback(tempDir);
      testWriteTxnCommitFailureTriggersSingleRollback();
      testTransactionRollbackConnectionPreservesPrimary();
      testEnhanceServiceRollbackAndBusinessRejection(tempDir);
      System.out.println("WriteTxnRollbackMaskingRegression passed");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void testWriteTxnSingleRollbackAfterTriggerAutoRollback(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("write-txn-trigger.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      exec(db, "CREATE TABLE t(v INTEGER PRIMARY KEY)");
      exec(db, "CREATE TRIGGER abort_second BEFORE INSERT ON t WHEN NEW.v=2 "
          + "BEGIN SELECT RAISE(ROLLBACK, 'trigger_auto_rollback'); END");
      SQLException triggerFailure = null;
      SQLException explicitRollbackFailure = null;
      try (Connection conn = db.open();
          WriteTxn tx = new WriteTxn(conn)) {
        try (Statement st = conn.createStatement()) {
          st.execute("INSERT INTO t VALUES(1)");
          st.execute("INSERT INTO t VALUES(2)");
        } catch (SQLException ex) {
          triggerFailure = ex;
          try {
            tx.rollback();
          } catch (SQLException rollbackEx) {
            explicitRollbackFailure = rollbackEx;
          }
        }
      }
      check(triggerFailure != null && triggerFailure.getMessage().contains("trigger_auto_rollback"),
          "trigger RAISE(ROLLBACK) must surface original trigger message");
      check(explicitRollbackFailure != null,
          "explicit rollback after RAISE(ROLLBACK) should report inactive transaction");
      check(queryLong(db, "SELECT COUNT(*) FROM t") == 0L,
          "first insert must be rolled back by trigger RAISE(ROLLBACK)");
    }
  }

  private static void testWriteTxnCommitFailureTriggersSingleRollback() throws Exception {
    assertCommitFailureRollback(false);
    assertCommitFailureRollback(true);
  }

  private static void assertCommitFailureRollback(boolean failRollback) throws Exception {
    AtomicInteger rollbackCount = new AtomicInteger();
    Connection proxyConn = proxyCommitFailConnection(rollbackCount, failRollback);
    WriteTxn escapedTx = null;
    SQLException commitEx = null;
    try (WriteTxn tx = new WriteTxn(proxyConn)) {
      escapedTx = tx;
      tx.commit();
    } catch (SQLException ex) {
      commitEx = ex;
    }
    check(commitEx != null && "simulated commit failure".equals(commitEx.getMessage()),
        "commit failure must remain the primary SQLException");
    check(rollbackCount.get() == 1,
        "close() must execute ROLLBACK exactly once after commit failure, got " + rollbackCount.get());
    if (failRollback) {
      check(commitEx.getSuppressed().length == 1
          && "simulated rollback failure".equals(commitEx.getSuppressed()[0].getMessage()),
          "failed rollback during close() must be attached as suppressed");
    } else {
      check(commitEx.getSuppressed().length == 0,
          "successful rollback during close() should not add suppressed exceptions");
    }
    escapedTx.rollback();
    escapedTx.close();
    check(rollbackCount.get() == 1,
        "subsequent rollback/close calls must be no-ops after active becomes false");
  }

  private static void testTransactionRollbackConnectionPreservesPrimary() {
    SQLException primaryForRuntime = new SQLException("primary schema failure");
    IllegalStateException runtimeRollback = new IllegalStateException("closed proxy connection");
    TransactionRollback.connection(proxyRollbackConnection(runtimeRollback), primaryForRuntime);
    check(primaryForRuntime.getSuppressed().length == 1
        && primaryForRuntime.getSuppressed()[0] == runtimeRollback,
        "RuntimeException from Connection.rollback() must be attached as suppressed");

    SQLException primaryForSql = new SQLException("primary sql failure");
    SQLException sqlRollback = new SQLException("cannot rollback - no transaction is active");
    TransactionRollback.connection(proxyRollbackConnection(sqlRollback), primaryForSql);
    check(primaryForSql.getSuppressed().length == 1
        && primaryForSql.getSuppressed()[0] == sqlRollback,
        "SQLException from Connection.rollback() must be attached as suppressed");

    SQLException selfPrimary = new SQLException("same instance");
    TransactionRollback.connection(proxyRollbackConnection(selfPrimary), selfPrimary);
    check(selfPrimary.getSuppressed().length == 0,
        "identical rollback exception instance must not trigger self-suppression");
  }

  private static void testEnhanceServiceRollbackAndBusinessRejection(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("enhance-rollback.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedEnhanceSchema(db);
      EnhanceService service = new EnhanceService(db, new Random(7));
      verifyEnhanceRaiseRollback(
          db,
          service,
          "INSERT ON solo_enhance_blessing",
          "trigger_blessing_rollback");
      verifyEnhanceRaiseRollback(
          db,
          service,
          "UPDATE OF enhance_level ON character_inventory",
          "trigger_inventory_rollback");
      verifyEnhanceBusinessRejectionPostWrite(db, service);
      verifyWriteTxnPreservesBusinessRejectionWhenAutoRolledBack(db);
    }
  }

  private static void verifyEnhanceRaiseRollback(
      Database db, EnhanceService service, String event, String marker) throws Exception {
    EnhanceSnapshot before = snapshot(db);
    exec(db, "CREATE TRIGGER test_raise_rollback BEFORE " + event
        + " BEGIN SELECT RAISE(ROLLBACK, '" + marker + "'); END");
    try {
      service.apply(1, 0, 0, 4, EnhanceService.MATERIAL);
      throw new AssertionError("Expected SQLException for RAISE(ROLLBACK) on " + event);
    } catch (SQLException ex) {
      check(ex.getMessage() != null && ex.getMessage().contains(marker),
          "primary SQLException must preserve trigger marker '" + marker + "', got: " + ex.getMessage());
      check(!ex.getMessage().contains("cannot rollback"),
          "primary SQLException must not be masked by rollback failure: " + ex.getMessage());
    } finally {
      exec(db, "DROP TRIGGER test_raise_rollback");
    }
    check(snapshot(db).equals(before),
        "EnhanceService.apply() must leave zero partial writes after RAISE(ROLLBACK) on " + event);
  }

  private static void verifyEnhanceBusinessRejectionPostWrite(Database db, EnhanceService service)
      throws Exception {
    EnhanceSnapshot before = snapshot(db);
    exec(db, "CREATE TRIGGER test_dup_identity AFTER INSERT ON solo_enhance_blessing "
        + "BEGIN INSERT INTO economy_auction_escrow(item_uid) VALUES(5001); END");
    try {
      service.apply(1, 0, 0, 4, EnhanceService.MATERIAL);
      throw new AssertionError("Expected IllegalArgumentException for stock identity rejection");
    } catch (IllegalArgumentException ex) {
      check("Stock identity rejected".equals(ex.getMessage()),
          "expected Stock identity rejected message, got: " + ex.getMessage());
      check(ex.getCause() instanceof BusinessRejectionException,
          "expected BusinessRejectionException cause, got: " + ex.getCause());
    } finally {
      exec(db, "DROP TRIGGER test_dup_identity");
    }
    check(snapshot(db).equals(before),
        "EnhanceService.apply() must roll back all writes on BusinessRejectionException");
  }

  private static void verifyWriteTxnPreservesBusinessRejectionWhenAutoRolledBack(Database db)
      throws Exception {
    exec(db, "CREATE TABLE br_probe(v INTEGER PRIMARY KEY)");
    exec(db, "CREATE TRIGGER br_probe_rb BEFORE INSERT ON br_probe WHEN NEW.v=2 "
        + "BEGIN SELECT RAISE(ROLLBACK, 'auto_rb_before_rejection'); END");
    IllegalArgumentException mapped = null;
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      try (Statement st = conn.createStatement()) {
        st.execute("INSERT INTO br_probe VALUES(1)");
        try {
          st.execute("INSERT INTO br_probe VALUES(2)");
        } catch (SQLException ignoredAutoRollback) {
          throw new BusinessRejectionException("Simulated rejection after auto-rollback");
        }
      }
      tx.commit();
    } catch (BusinessRejectionException ex) {
      mapped = new IllegalArgumentException("Stock identity rejected", ex);
    }
    check(mapped != null && "Stock identity rejected".equals(mapped.getMessage()),
        "BusinessRejectionException must still be caught and mapped when close() rollback fails");
    Throwable cause = mapped.getCause();
    check(cause instanceof BusinessRejectionException && cause.getSuppressed().length == 1,
        "failed close() rollback must be attached as suppressed on BusinessRejectionException");
    check(queryLong(db, "SELECT COUNT(*) FROM br_probe") == 0L,
        "br_probe must have no partial rows after auto-rollback");
  }

  private static void seedEnhanceSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INT)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ItemLevel TEXT, "
        + "EquipInfo_EquipPart TEXT, EnhanceInfo_Enable TEXT)");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, "
        + "character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, "
        + "item_id TEXT, item_row_id INT, stack_count INT, equipped INT, tab INT, "
        + "enhance_level INT DEFAULT 0)");
    exec(db, "CREATE TABLE solo_enhance_blessing("
        + "instance_id INT PRIMARY KEY, character_id INT, misses INT)");
    exec(db, "CREATE TABLE economy_auction_escrow(item_uid INTEGER)");
    exec(db, "INSERT INTO game_character VALUES(1, 50000)");
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(1, 'Sword_Test', '40', 'MAIN_WEAPON', 'true'),"
        + "(5, 'Event_Bind_EnhanceStone', '18', '', '')");
    exec(db, "INSERT INTO character_inventory("
        + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,stack_count,equipped,tab,enhance_level) VALUES"
        + "(10, 1, 0, 0, 5001, 0, 'Sword_Test', 1, 1, 0, 0, 5),"
        + "(14, 1, 4, 4, 5005, 0, 'Event_Bind_EnhanceStone', 5, 20, 0, 1, 0)");
  }

  private static EnhanceSnapshot snapshot(Database db) throws Exception {
    return new EnhanceSnapshot(
        queryLong(db, "SELECT gold FROM game_character WHERE id=1"),
        queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=10"),
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14"),
        queryLong(db, "SELECT COUNT(*) FROM solo_enhance_blessing WHERE instance_id=10"),
        tableCount(db, "economy_enhance_pity"),
        tableCount(db, "economy_double_entry_journal"));
  }

  private static long tableCount(Database db, String table) throws Exception {
    try (Connection conn = db.open()) {
      if (!StockIdentity.table(conn, table)) {
        return 0L;
      }
    }
    return queryLong(db, "SELECT COUNT(*) FROM " + table);
  }

  private static Connection proxyCommitFailConnection(
      AtomicInteger rollbackCount, boolean failRollback) {
    Statement stmt = (Statement) Proxy.newProxyInstance(
        Statement.class.getClassLoader(),
        new Class<?>[] {Statement.class},
        (proxy, method, args) -> {
          if ("execute".equals(method.getName()) && args != null && args.length == 1) {
            String sql = String.valueOf(args[0]);
            if ("COMMIT".equals(sql)) {
              throw new SQLException("simulated commit failure");
            }
            if ("ROLLBACK".equals(sql)) {
              rollbackCount.incrementAndGet();
              if (failRollback) {
                throw new SQLException("simulated rollback failure");
              }
            }
            return false;
          }
          if ("close".equals(method.getName())) {
            return null;
          }
          throw new UnsupportedOperationException(method.getName());
        });
    return (Connection) Proxy.newProxyInstance(
        Connection.class.getClassLoader(),
        new Class<?>[] {Connection.class},
        (proxy, method, args) -> {
          if ("createStatement".equals(method.getName())) {
            return stmt;
          }
          throw new UnsupportedOperationException(method.getName());
        });
  }

  private static Connection proxyRollbackConnection(Throwable toThrow) {
    return (Connection) Proxy.newProxyInstance(
        Connection.class.getClassLoader(),
        new Class<?>[] {Connection.class},
        (proxy, method, args) -> {
          if ("rollback".equals(method.getName())) {
            throw toThrow;
          }
          throw new UnsupportedOperationException(method.getName());
        });
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
