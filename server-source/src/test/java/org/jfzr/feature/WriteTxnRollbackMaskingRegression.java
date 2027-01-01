/* 【模块职责】定向回归验证 WriteTxn 单次回滚、TransactionRollback 异常保护与 EnhanceService 回滚不覆盖主异常。
 * 【上游入口与下游输出】独立 main 入口；使用临时 SQLite 库与动态代理校验异常链路及零部分写入不变量。
 * 【线程模型与不变量】不触碰真实存档；临时目录与测试 EventExecutor 退出前全部释放，回滚异常绝不覆盖主因。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改回滚工具或强化事务后执行隔离编译并运行本回归套件。
 */

package org.jfzr.feature;

import io.netty.util.concurrent.DefaultEventExecutor;
import io.netty.util.concurrent.EventExecutor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.TransactionRollback;

public final class WriteTxnRollbackMaskingRegression {
  private WriteTxnRollbackMaskingRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("writetxn-rollback-masking-");
    try {
      verifyWriteTxnSingleRollbackAfterTrigger(root.resolve("writetxn-trigger.db"));
      verifyWriteTxnAutoRollbackRunsCallbacksViaClose(root.resolve("writetxn-auto-rb-close.db"));
      verifyWriteTxnOrdinaryExceptionRunsRollbackCallback(root.resolve("writetxn-ordinary-rb.db"));
      verifyWriteTxnClosedConnectionSkipsCallbackAndPropagates(
          root.resolve("writetxn-closed-conn.db"));
      verifyWriteTxnAutoRollbackEdgeCases(root.resolve("writetxn-auto-rb-edge.db"));
      verifyWriteTxnCommitFailureRollsBackOnce();
      verifyTransactionRollbackConnection();
      verifyTransactionRollbackStatement();
      verifyEnhanceServiceRaiseRollback(root.resolve("enhance-raise-rollback.db"));
      verifyEnhanceServiceBusinessRejectionWithRollbackFailure(root.resolve("enhance-biz-reject.db"));
      System.out.println("WriteTxnRollbackMaskingRegression passed");
    } finally {
      deleteTree(root);
    }
  }

  private static void verifyWriteTxnSingleRollbackAfterTrigger(Path dbFile) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url);
        Statement setup = conn.createStatement()) {
      setup.execute("CREATE TABLE t(v INTEGER)");
      setup.execute(
          "CREATE TRIGGER tr_auto_rb BEFORE INSERT ON t "
              + "BEGIN SELECT RAISE(ROLLBACK, 'trigger auto rollback'); END");
    }

    SQLException primaryCaught = null;
    List<String> callbackOrder = new ArrayList<>();
    try (Connection conn = DriverManager.getConnection(url);
        WriteTxn tx = new WriteTxn(conn)) {
      check(WriteTxn.onRollback(c -> callbackOrder.add("first")), "first callback must register");
      check(WriteTxn.onRollback(c -> callbackOrder.add("second")), "second callback must register");
      try (Statement st = conn.createStatement()) {
        st.execute("INSERT INTO t VALUES (1)");
        fail("expected trigger RAISE(ROLLBACK) to throw SQLException");
      } catch (SQLException ex) {
        primaryCaught = ex;
        tx.rollback();
      }
    }

    check(
        primaryCaught != null && primaryCaught.getMessage().contains("trigger auto rollback"),
        "primary trigger SQLException must be captured");
    check(
        primaryCaught.getSuppressed().length == 0,
        "auto-rollback must not attach redundant suppressed SQLException");
    check(
        List.of("first", "second").equals(callbackOrder),
        "explicit rollback() after RAISE(ROLLBACK) must run callbacks once in order: "
            + callbackOrder);
    check(!WriteTxn.onRollback(c -> {}), "ThreadLocal WriteTxn must be cleared after rollback");
  }

  private static void verifyWriteTxnAutoRollbackRunsCallbacksViaClose(Path dbFile)
      throws Exception {
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      exec(db, "CREATE TABLE t(v INTEGER)");
      exec(db, "CREATE TABLE audit_log(note TEXT)");
      exec(
          db,
          "CREATE TRIGGER tr_auto_rb BEFORE INSERT ON t "
              + "WHEN NEW.v < 0 BEGIN SELECT RAISE(ROLLBACK, 'negative value rollback'); END");

      AtomicInteger callbackRuns = new AtomicInteger(0);
      SQLException primaryCaught = null;
      try (Connection conn = db.open();
          WriteTxn tx = new WriteTxn(conn)) {
        check(
            WriteTxn.onRollback(
                c -> {
                  callbackRuns.incrementAndGet();
                  try (Statement st = c.createStatement()) {
                    st.execute("INSERT INTO audit_log VALUES('auto_rolled_back')");
                  }
                }),
            "onRollback callback must register inside active WriteTxn");
        try (Statement st = conn.createStatement()) {
          st.execute("INSERT INTO t VALUES (10)");
          st.execute("INSERT INTO t VALUES (-1)");
        }
        tx.commit();
        fail("expected trigger RAISE(ROLLBACK) to throw SQLException");
      } catch (SQLException ex) {
        primaryCaught = ex;
      }

      check(
          primaryCaught != null && primaryCaught.getMessage().contains("negative value rollback"),
          "primary trigger SQLException must propagate: " + primaryCaught);
      check(
          primaryCaught.getSuppressed().length == 0,
          "try-with-resources close() after RAISE(ROLLBACK) must not add suppressed exception");
      check(callbackRuns.get() == 1, "onRollback callback must run exactly once after auto-rollback");
      check(queryLong(db, "SELECT COUNT(*) FROM t") == 0L, "transactional writes must be rolled back");
      check(
          queryLong(db, "SELECT COUNT(*) FROM audit_log WHERE note='auto_rolled_back'") == 1L,
          "onRollback callback must persist post-rollback audit on open auto-commit connection");
      check(!WriteTxn.onRollback(c -> {}), "ThreadLocal WriteTxn must be cleared after close()");
    }
  }

  private static void verifyWriteTxnOrdinaryExceptionRunsRollbackCallback(Path dbFile)
      throws Exception {
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      exec(db, "CREATE TABLE t(v INTEGER)");
      exec(db, "CREATE TABLE audit_log(note TEXT)");

      AtomicInteger callbackRuns = new AtomicInteger(0);
      IllegalStateException expected = new IllegalStateException("ordinary failure");
      IllegalStateException caught = null;
      try (Connection conn = db.open();
          WriteTxn tx = new WriteTxn(conn)) {
        WriteTxn.onRollback(
            c -> {
              callbackRuns.incrementAndGet();
              try (Statement st = c.createStatement()) {
                st.execute("INSERT INTO audit_log VALUES('explicit_rollback')");
              }
            });
        try (Statement st = conn.createStatement()) {
          st.execute("INSERT INTO t VALUES (42)");
        }
        throw expected;
      } catch (IllegalStateException ex) {
        caught = ex;
      }

      check(caught == expected, "ordinary exception must propagate unchanged");
      check(caught.getSuppressed().length == 0, "explicit rollback must not attach suppressed error");
      check(callbackRuns.get() == 1, "onRollback callback must run once on ordinary rollback");
      check(queryLong(db, "SELECT COUNT(*) FROM t") == 0L, "ordinary rollback must revert writes");
      check(
          queryLong(db, "SELECT COUNT(*) FROM audit_log WHERE note='explicit_rollback'") == 1L,
          "onRollback callback must run on open connection after explicit rollback");
    }
  }

  private static void verifyWriteTxnClosedConnectionSkipsCallbackAndPropagates(Path dbFile)
      throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    AtomicInteger callbackRuns = new AtomicInteger(0);
    SQLException rollbackFailure = null;
    try (Connection conn = DriverManager.getConnection(url);
        WriteTxn tx = new WriteTxn(conn)) {
      check(
          WriteTxn.onRollback(c -> callbackRuns.incrementAndGet()),
          "callback must register before connection closes");
      conn.close();
      try {
        tx.rollback();
        fail("expected rollback() on closed connection to throw SQLException");
      } catch (SQLException ex) {
        rollbackFailure = ex;
      }
    }

    check(rollbackFailure != null, "rollback() on closed connection must propagate SQLException");
    check(callbackRuns.get() == 0, "onRollback callback must not run when rollback genuinely fails");
    check(!WriteTxn.onRollback(c -> {}), "ThreadLocal WriteTxn must still clear after failed rollback");
  }

  private static void verifyWriteTxnAutoRollbackEdgeCases(Path dbFile) throws Exception {
    // 1) ON CONFLICT ROLLBACK + failing first callback must still run second callback without
    //    masking primary SQLException.
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      exec(db, "CREATE TABLE uniq(k INTEGER PRIMARY KEY ON CONFLICT ROLLBACK)");
      exec(db, "INSERT INTO uniq VALUES (1)");

      AtomicInteger secondCallbackRuns = new AtomicInteger(0);
      SQLException primaryCaught = null;
      try (Connection conn = db.open();
          WriteTxn tx = new WriteTxn(conn)) {
        WriteTxn.onRollback(
            c -> {
              throw new SQLException("first callback boom");
            });
        WriteTxn.onRollback(c -> secondCallbackRuns.incrementAndGet());
        try (Statement st = conn.createStatement()) {
          st.execute("INSERT INTO uniq VALUES (2)");
          st.execute("INSERT INTO uniq VALUES (1)");
        }
        tx.commit();
        fail("expected ON CONFLICT ROLLBACK to throw SQLException");
      } catch (SQLException ex) {
        primaryCaught = ex;
      }

      check(primaryCaught != null, "ON CONFLICT ROLLBACK primary SQLException must propagate");
      check(
          primaryCaught.getSuppressed().length == 0,
          "ON CONFLICT ROLLBACK must not attach redundant suppressed exception");
      check(
          secondCallbackRuns.get() == 1,
          "second onRollback callback must still run when first callback throws");
      check(
          queryLong(db, "SELECT COUNT(*) FROM uniq") == 1L,
          "ON CONFLICT ROLLBACK must revert earlier insert in same transaction");
    }

    // 2) If getAutoCommit() throws SQLException during check, treat as real rollback failure.
    SQLException originalRollbackError = new SQLException("cannot rollback - no transaction is active");
    SQLException autoCommitCheckError = new SQLException("connection closed during getAutoCommit");
    Statement stmt =
        (Statement)
            Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[] {Statement.class},
                (proxy, method, args) -> {
                  String name = method.getName();
                  if ("execute".equals(name) && args != null && args.length == 1) {
                    if ("ROLLBACK".equals(args[0])) {
                      throw originalRollbackError;
                    }
                    return false;
                  }
                  if ("close".equals(name)) {
                    return null;
                  }
                  throw new UnsupportedOperationException(name);
                });
    Connection proxyConn =
        (Connection)
            Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                  return switch (method.getName()) {
                    case "createStatement" -> stmt;
                    case "isClosed" -> false;
                    case "getAutoCommit" -> throw autoCommitCheckError;
                    default -> throw new UnsupportedOperationException(method.getName());
                  };
                });

    AtomicInteger proxyCallbackRuns = new AtomicInteger(0);
    SQLException caught = null;
    try (WriteTxn tx = new WriteTxn(proxyConn)) {
      WriteTxn.onRollback(c -> proxyCallbackRuns.incrementAndGet());
      try {
        tx.rollback();
        fail("expected rollback() to rethrow original SQLException when getAutoCommit() fails");
      } catch (SQLException ex) {
        caught = ex;
      }
    }
    check(caught == originalRollbackError, "original rollback SQLException must be rethrown");
    check(
        proxyCallbackRuns.get() == 0,
        "onRollback callback must not run when getAutoCommit() check throws SQLException");
  }

  private static void verifyWriteTxnCommitFailureRollsBackOnce() throws Exception {
    AtomicInteger rollbackCount = new AtomicInteger(0);
    SQLException commitFailure = new SQLException("simulated commit failure");
    Connection proxyConn = recordingWriteTxnConnection(commitFailure, rollbackCount);

    SQLException caught = null;
    try (WriteTxn tx = new WriteTxn(proxyConn)) {
      try {
        tx.commit();
        fail("expected commit() to throw SQLException");
      } catch (SQLException ex) {
        caught = ex;
      }
    }

    check(caught == commitFailure, "commit() failure must propagate unchanged");
    check(rollbackCount.get() == 1, "close() must execute ROLLBACK exactly once after commit failure");
  }

  private static void verifyTransactionRollbackConnection() {
    SQLException sqlPrimary = new SQLException("primary sql");
    SQLException sqlRollback = new SQLException("connection sql rollback failure");
    TransactionRollback.connection(failingRollbackConnection(sqlRollback), sqlPrimary);
    check(
        Arrays.asList(sqlPrimary.getSuppressed()).contains(sqlRollback),
        "connection() must attach SQLException to suppressed");

    SQLException rtPrimary = new SQLException("primary runtime");
    IllegalStateException rtRollback = new IllegalStateException("connection runtime rollback failure");
    TransactionRollback.connection(failingRollbackConnection(rtRollback), rtPrimary);
    check(
        Arrays.asList(rtPrimary.getSuppressed()).contains(rtRollback),
        "connection() must attach RuntimeException to suppressed");

    IllegalStateException same = new IllegalStateException("same connection failure");
    TransactionRollback.connection(failingRollbackConnection(same), same);
    check(same.getSuppressed().length == 0, "connection() must not self-suppress");
  }

  private static void verifyTransactionRollbackStatement() {
    SQLException sqlPrimary = new SQLException("primary stmt sql");
    SQLException sqlRollback = new SQLException("statement sql rollback failure");
    TransactionRollback.statement(failingRollbackStatement(sqlRollback), sqlPrimary);
    check(
        Arrays.asList(sqlPrimary.getSuppressed()).contains(sqlRollback),
        "statement() must attach SQLException to suppressed");

    SQLException rtPrimary = new SQLException("primary stmt runtime");
    IllegalStateException rtRollback = new IllegalStateException("statement runtime rollback failure");
    TransactionRollback.statement(failingRollbackStatement(rtRollback), rtPrimary);
    check(
        Arrays.asList(rtPrimary.getSuppressed()).contains(rtRollback),
        "statement() must attach RuntimeException to suppressed");

    IllegalStateException same = new IllegalStateException("same statement failure");
    TransactionRollback.statement(failingRollbackStatement(same), same);
    check(same.getSuppressed().length == 0, "statement() must not self-suppress");
  }

  private static void verifyEnhanceServiceRaiseRollback(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      seedEnhanceSchema(db);
      EnhanceSnapshot before = snapshotEnhance(db);
      exec(
          db,
          "CREATE TRIGGER tr_enhance_auto_rb BEFORE UPDATE OF enhance_level ON character_inventory "
              + "BEGIN SELECT RAISE(ROLLBACK, 'enhance trigger auto rollback'); END");
      EnhanceService service = new EnhanceService(db, new Random(7));
      SQLException caught = null;
      try {
        service.apply(1, 0, 0, 4, EnhanceService.MATERIAL);
        fail("expected EnhanceService.apply() to throw trigger SQLException");
      } catch (SQLException ex) {
        caught = ex;
      } finally {
        exec(db, "DROP TRIGGER tr_enhance_auto_rb");
      }
      check(
          caught != null && caught.getMessage().contains("enhance trigger auto rollback"),
          "EnhanceService.apply() must preserve trigger SQLException: " + caught);
      check(
          caught.getSuppressed().length >= 1 && caught.getSuppressed()[0] instanceof SQLException,
          "failed ROLLBACK after RAISE(ROLLBACK) must be recorded in suppressed");
      check(
          snapshotEnhance(db).equals(before),
          "EnhanceService.apply() must leave zero partial writes on RAISE(ROLLBACK)");
    }
  }

  private static void verifyEnhanceServiceBusinessRejectionWithRollbackFailure(Path dbFile)
      throws Exception {
    EventExecutor loop = new DefaultEventExecutor();
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      seedEnhanceSchema(db);
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level) VALUES(20,1,2,2,5001,0,'Sword_Test',1,'RARE',100.0,1,0,0,0)");
      EnhanceSnapshot before = snapshotEnhance(db);
      SQLException rollbackBoom = new SQLException("simulated statement rollback boom");
      installRollbackFailingIdleConnection(db, loop, dbFile, rollbackBoom);

      EnhanceService service = new EnhanceService(db, new Random(7));
      IllegalArgumentException caught =
          loop.submit(
                  () -> {
                    try {
                      service.apply(1, 0, 0, 4, EnhanceService.MATERIAL);
                      throw new AssertionError("expected IllegalArgumentException");
                    } catch (IllegalArgumentException ex) {
                      return ex;
                    }
                  })
              .get(10, TimeUnit.SECONDS);

      check(
          "Stock identity rejected".equals(caught.getMessage()),
          "expected Stock identity rejected, got: " + caught.getMessage());
      check(
          caught.getCause() instanceof BusinessRejectionException,
          "cause must remain BusinessRejectionException: " + caught.getCause());
      check(
          Arrays.asList(caught.getCause().getSuppressed()).contains(rollbackBoom),
          "rollback failure must be suppressed on BusinessRejectionException");
      check(
          snapshotEnhance(db).equals(before),
          "EnhanceService.apply() must leave zero partial writes on BusinessRejectionException");
    } finally {
      loop.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }
  }

  private static void installRollbackFailingIdleConnection(
      Database db, EventExecutor loop, Path dbFile, SQLException rollbackBoom) throws Exception {
    loop.submit(
            () -> {
              try (Connection warm = db.open();
                  Statement st = warm.createStatement()) {
                st.executeQuery("SELECT 1").close();
              }
              Properties opts = new Properties();
              opts.setProperty("foreign_keys", "true");
              opts.setProperty("busy_timeout", "5000");
              Connection real =
                  DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath(), opts);
              Connection wrapped = wrapConnectionWithRollbackFailure(real, rollbackBoom);
              replaceIdleConnection(db, loop, wrapped);
              return null;
            })
        .get(10, TimeUnit.SECONDS);
  }

  private static void replaceIdleConnection(
      Database db, EventExecutor loop, Connection replacement) throws Exception {
    Field turnsField = Database.class.getDeclaredField("turns");
    turnsField.setAccessible(true);
    Map<?, ?> turns = (Map<?, ?>) turnsField.get(db);
    Object turn = turns.get(loop);
    Field idleField = turn.getClass().getDeclaredField("idle");
    idleField.setAccessible(true);
    Connection previous = (Connection) idleField.get(turn);
    if (previous != null) {
      previous.close();
    }
    idleField.set(turn, replacement);
  }

  private static Connection wrapConnectionWithRollbackFailure(
      Connection delegate, SQLException rollbackBoom) {
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              if ("createStatement".equals(method.getName()) && (args == null || args.length == 0)) {
                Statement realStmt = delegate.createStatement();
                return wrapStatementWithRollbackFailure(realStmt, rollbackBoom);
              }
              return invokeUnwrapped(method, delegate, args);
            });
  }

  private static Statement wrapStatementWithRollbackFailure(
      Statement delegate, SQLException rollbackBoom) {
    return (Statement)
        Proxy.newProxyInstance(
            Statement.class.getClassLoader(),
            new Class<?>[] {Statement.class},
            (proxy, method, args) -> {
              if ("execute".equals(method.getName())
                  && args != null
                  && args.length == 1
                  && "ROLLBACK".equals(args[0])) {
                delegate.execute("ROLLBACK");
                throw rollbackBoom;
              }
              return invokeUnwrapped(method, delegate, args);
            });
  }

  private static Object invokeUnwrapped(
      java.lang.reflect.Method method, Object target, Object[] args) throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException ex) {
      throw ex.getTargetException();
    }
  }

  private static Connection recordingWriteTxnConnection(
      SQLException commitFailure, AtomicInteger rollbackCount) {
    Statement stmt =
        (Statement)
            Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[] {Statement.class},
                (proxy, method, args) -> {
                  String name = method.getName();
                  if ("execute".equals(name) && args != null && args.length == 1) {
                    String sql = String.valueOf(args[0]);
                    if ("COMMIT".equals(sql)) {
                      throw commitFailure;
                    }
                    if ("ROLLBACK".equals(sql)) {
                      rollbackCount.incrementAndGet();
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

  private static Connection failingRollbackConnection(Exception failure) {
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              if ("rollback".equals(method.getName())) {
                throw failure;
              }
              throw new UnsupportedOperationException(method.getName());
            });
  }

  private static Statement failingRollbackStatement(Exception failure) {
    return (Statement)
        Proxy.newProxyInstance(
            Statement.class.getClassLoader(),
            new Class<?>[] {Statement.class},
            (proxy, method, args) -> {
              if ("execute".equals(method.getName())) {
                throw failure;
              }
              throw new UnsupportedOperationException(method.getName());
            });
  }

  private static void seedEnhanceSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, class_id INT, level INT, gold INT)");
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
            + " MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL,"
            + " EquipInfo_EquipPart TEXT, ItemLevel TEXT, UsableInfo_UseEffect TEXT,"
            + " EquipInfo_InitialEnhanceLevel TEXT, EnhanceInfo_InitialEnhanceLevel TEXT,"
            + " EnhanceInfo_Enable TEXT)");
    exec(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT,"
            + " slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT,"
            + " item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT,"
            + " tab INT, enhance_level INT DEFAULT 0, option_choice TEXT,"
            + " UNIQUE(character_id, tab, slot_index))");
    exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
    exec(db, "INSERT INTO game_character VALUES(1,1,40,50000)");
    exec(
        db,
        "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE')");
    exec(
        db,
        "INSERT INTO ItemInfo VALUES"
            + "(1,'Sword_Test','EQUIPMENT_TAB',1,0,'RARE',100.0,'MAIN_WEAPON','40','','0','0','true'),"
            + "(5,'Event_Bind_EnhanceStone','CONSUME_TAB',99,0,'MIDDLE',0.0,'','18','','0','0','')");
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
            + "enhance_level) VALUES"
            + "(10,1,0,0,5001,0,'Sword_Test',1,'RARE',100.0,1,0,0,5),"
            + "(14,1,4,4,5005,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,20,0,1,0)");
  }

  private record EnhanceSnapshot(long gold, long enhanceLevel, long stones, long blessings) {}

  private static EnhanceSnapshot snapshotEnhance(Database db) throws Exception {
    return new EnhanceSnapshot(
        queryLong(db, "SELECT gold FROM game_character WHERE id=1"),
        queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=10"),
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14"),
        queryLong(db, "SELECT COUNT(*) FROM solo_enhance_blessing WHERE instance_id=10"));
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

  private static void check(boolean ok, String message) {
    if (!ok) {
      fail(message);
    }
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
