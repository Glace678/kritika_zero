/* 【模块职责】定向验证 SQLite 租约并发开关竞态、非受检异常退休及正常读缓存复用。
 * 【上游入口与下游输出】独立 main 入口；直接驱动同包 Database 与 DatabaseLease，仅读写临时库。
 * 【线程模型与不变量】使用独立 Netty DefaultEventExecutor 与同步屏障，停服或异常退休后计数必须归零。
 * 【安全修改指南】不连接真实存档；保留并发 open/close 竞态、Throwable 强制退休与正常缓存命中三组断言。
 */
package org.jfzr.data;

import io.netty.util.concurrent.DefaultEventExecutor;
import io.netty.util.concurrent.EventExecutor;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database.ReadTurn;
import org.jfzr.balance.SoloBalance;
import org.jfzr.feature.WriteTxn;

public final class DatabaseLeaseLifecycleRegression {
  private static final String SELECT_ONE = "SELECT 1";

  private DatabaseLeaseLifecycleRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("db-lease-lifecycle-");
    try {
      verifyNormalEventLoopReuse(root.resolve("reuse.db"));
      verifyConcurrentOpenCloseRace(root, true);
      verifyConcurrentOpenCloseRace(root, false);
      verifyGuardCloseRetiresOnRuntimeException(root.resolve("guard-rt.db"));
      verifyGuardCloseRetiresOnError(root.resolve("guard-err.db"));
      verifyCloseLeaseRetiresAndClosesAllChildren(root.resolve("lease-rt.db"));
      verifyReleaseClosesPhysicalAndCacheOnIsClosedFailure(root.resolve("release-isclosed.db"));
      verifyClosedDatabaseCollectibleOnLiveEventLoop(root);
      verifyReadOnlySnapshotPragmasAndWriteTxnGuard(root.resolve("readonly-snapshot.db"));
      verifyPrepareStatementNullRetiresLease(root.resolve("null-sql.db"));
      verifyApplySchemaWaitsForConcurrentWriteLock(root.resolve("apply-schema-lock.db"));
      verifyApplySchemaRollbackAndLeaseCleanupOnFailure(root.resolve("apply-schema-rollback.db"));
      verifyApplySchemaRejectedOnReadOnlySnapshot(root.resolve("apply-schema-ro.db"));
      verifyReadWriteUnwrapAndMetaDataPreserved(root.resolve("rw-unwrap-meta.db"));
      verifyCorruptConstructorDoesNotLeakTerminationListener(root.resolve("corrupt-ctor.db"));
      verifyFailedOpenDoesNotLeakTurnOrTerminationListener(root);
      System.out.println("DatabaseLeaseLifecycleRegression passed");
    } finally {
      deleteTree(root);
    }
  }

  private static void verifyNormalEventLoopReuse(Path dbFile) throws Exception {
    EventExecutor loop = new DefaultEventExecutor();
    try (Database db = new Database(dbFile.toString())) {
      runOnLoop(loop, () -> runSelectQuery(db));
      expectCounts(db, 0, 1, 1, "first read lease should return idle connection and cached statement");
      long beforeHits = db.statementCacheHits();
      runOnLoop(loop, () -> runSelectQuery(db));
      expect(db.statementCacheHits() > beforeHits, "expected statement cache hit on second event-loop read");
      expectCounts(db, 0, 1, 1, "second read lease should preserve idle connection and cached statement");
      db.close();
      expectCounts(db, 0, 0, 0, "closed database must have zero leases and zero cached statements");
    } finally {
      loop.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }
  }

  private static void verifyConcurrentOpenCloseRace(Path root, boolean warmIdle) throws Exception {
    EventExecutor loop = new DefaultEventExecutor();
    try {
      for (int round = 0; round < 60; round++) {
        Path dbFile = root.resolve((warmIdle ? "warm-" : "cold-") + round + ".db");
        runOpenCloseRaceRound(loop, dbFile, warmIdle, round);
      }
    } finally {
      loop.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }
  }

  private static void runOpenCloseRaceRound(
      EventExecutor loop, Path dbFile, boolean warmIdle, int round) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      if (warmIdle) {
        runOnLoop(loop, () -> runSelectQuery(db));
        expectCounts(db, 0, 1, 1, "warm round " + round + " should start with cached idle connection");
      }
      CyclicBarrier barrier = new CyclicBarrier(2);
      Future<Throwable> opener = loop.submit(() -> raceOpen(db, barrier));
      barrier.await(5, TimeUnit.SECONDS);
      db.close();
      Throwable openFailure = opener.get(5, TimeUnit.SECONDS);
      if (openFailure != null) {
        expect(
            openFailure instanceof SQLException,
            "unexpected failure from racing open(): " + openFailure);
      }
      expectCounts(db, 0, 0, 0, "round " + round + " leaked handle or prepared cache after close()");
    }
  }

  private static Throwable raceOpen(Database db, CyclicBarrier barrier) {
    try {
      barrier.await(5, TimeUnit.SECONDS);
      try (Connection lease = db.open()) {
        if (!lease.isClosed()) {
          try (PreparedStatement ps = lease.prepareStatement(SELECT_ONE);
              ResultSet rs = ps.executeQuery()) {
            rs.next();
          }
        }
      }
      return null;
    } catch (Throwable failure) {
      return failure;
    }
  }

  private static void verifyGuardCloseRetiresOnRuntimeException(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      ReadTurn turn = new ReadTurn();
      RuntimeException primary = new RuntimeException("clearParameters boom");
      SQLException secondary = new SQLException("statement close boom");
      AtomicBoolean closedFlag = new AtomicBoolean(false);
      AtomicBoolean physicalClosed = new AtomicBoolean(false);
      PreparedStatement failingPs =
          proxyPreparedStatement(primary, secondary, closedFlag);
      Connection physical = proxyConnection(failingPs, physicalClosed);
      DatabaseLease lease = new DatabaseLease(db, turn, physical);

      PreparedStatement guarded = lease.connection.prepareStatement(SELECT_ONE);
      RuntimeException caught = expectThrows(RuntimeException.class, guarded::close);
      expect(caught == primary, "primary RuntimeException must not be masked");
      expect(
          Arrays.asList(caught.getSuppressed()).contains(secondary),
          "secondary close failure must be attached as suppressed");
      expect(closedFlag.get(), "underlying statement must be closed on Guard.close() failure");
      expect(!lease.reusable, "Guard.close() must mark lease non-reusable on RuntimeException");

      lease.connection.close();
      expect(turn.idle == null, "dirty physical connection must not return to turn.idle");
      expect(physicalClosed.get(), "retired physical connection must be closed");
      expectCounts(db, 0, 0, 0, "database counts must be zero after Guard.close() retirement");
    }
  }

  private static void verifyGuardCloseRetiresOnError(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      ReadTurn turn = new ReadTurn();
      Error primary = new InternalError("clearParameters error");
      AtomicBoolean closedFlag = new AtomicBoolean(false);
      AtomicBoolean physicalClosed = new AtomicBoolean(false);
      PreparedStatement failingPs = proxyPreparedStatement(primary, null, closedFlag);
      Connection physical = proxyConnection(failingPs, physicalClosed);
      DatabaseLease lease = new DatabaseLease(db, turn, physical);

      PreparedStatement guarded = lease.connection.prepareStatement(SELECT_ONE);
      Error caught = expectThrows(Error.class, guarded::close);
      expect(caught == primary, "primary Error must be rethrown verbatim");
      expect(closedFlag.get(), "underlying statement must be closed on Guard.close() Error");
      expect(!lease.reusable, "Guard.close() must mark lease non-reusable on Error");

      lease.connection.close();
      expect(turn.idle == null, "connection retired on Error must not return to turn.idle");
      expect(physicalClosed.get(), "physical connection must be closed on Error retirement");
      expectCounts(db, 0, 0, 0, "database counts must be zero after Error retirement");
    }
  }

  private static void verifyCloseLeaseRetiresAndClosesAllChildren(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      ReadTurn turn = new ReadTurn();
      RuntimeException failureA = new RuntimeException("child A close boom");
      SQLException failureB = new SQLException("child B close boom");
      AtomicInteger closeCalls = new AtomicInteger(0);
      AtomicBoolean healthyClosed = new AtomicBoolean(false);
      AtomicBoolean physicalClosed = new AtomicBoolean(false);

      Statement stmtA = proxyStatement(failureA, closeCalls, null);
      Statement stmtB = proxyStatement(failureB, closeCalls, null);
      Statement stmtC = proxyStatement(null, closeCalls, healthyClosed);
      Connection physical = proxyConnection(null, physicalClosed);
      DatabaseLease lease = new DatabaseLease(db, turn, physical);
      lease.children.add(stmtA);
      lease.children.add(stmtB);
      lease.children.add(stmtC);

      Throwable caught = expectThrows(Throwable.class, lease.connection::close);
      expect(
          caught == failureA || caught == failureB,
          "primary failure from closeLease() must be preserved: " + caught);
      Throwable other = caught == failureA ? failureB : failureA;
      expect(
          Arrays.asList(caught.getSuppressed()).contains(other),
          "secondary child failure must be recorded as suppressed");
      expect(closeCalls.get() == 3, "all child statements must be attempted on closeLease()");
      expect(healthyClosed.get(), "remaining healthy statement must be closed");
      expect(!lease.reusable, "closeLease() must mark lease non-reusable on Throwable");
      expect(lease.children.isEmpty(), "children set must be cleared after closeLease()");
      expect(turn.idle == null, "dirty connection must not be returned to turn.idle");
      expect(physicalClosed.get(), "physical connection must be retired and closed");
      expectCounts(db, 0, 0, 0, "database counts must be zero after closeLease() retirement");
    }
  }

  private static void verifyReleaseClosesPhysicalAndCacheOnIsClosedFailure(Path dbFile)
      throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      ReadTurn turn = new ReadTurn();
      SQLException isClosedFailure = new SQLException("isClosed boom");
      AtomicBoolean throwOnIsClosed = new AtomicBoolean(false);
      AtomicBoolean psClosed = new AtomicBoolean(false);
      AtomicBoolean physicalClosed = new AtomicBoolean(false);
      PreparedStatement cachedPs = proxyPreparedStatement(null, null, psClosed);
      Connection physical =
          proxyConnection(cachedPs, physicalClosed, throwOnIsClosed, isClosedFailure);
      DatabaseLease lease = new DatabaseLease(db, turn, physical);

      PreparedStatement guarded = lease.connection.prepareStatement(SELECT_ONE);
      guarded.close();
      expectCounts(db, 0, 0, 1, "prepared statement must be cached before release()");
      expect(!psClosed.get(), "cached statement must stay open before release()");

      throwOnIsClosed.set(true);
      SQLException caught = expectThrows(SQLException.class, lease.connection::close);
      expect(caught == isClosedFailure, "isClosed() SQLException must propagate from release()");
      expect(turn.idle == null, "broken physical connection must not return to turn.idle");
      expect(physicalClosed.get(), "physical connection must be closed when isClosed() throws");
      expect(psClosed.get(), "cached statement must be closed when isClosed() throws");
      expectCounts(db, 0, 0, 0, "database counts must be zero after release() isClosed() failure");

      AtomicBoolean orphanPsClosed = new AtomicBoolean(false);
      AtomicBoolean orphanPhysicalClosed = new AtomicBoolean(false);
      PreparedStatement orphanPs = proxyPreparedStatement(null, null, orphanPsClosed);
      Connection orphanPhysical = proxyConnection(orphanPs, orphanPhysicalClosed);
      expect(
          db.give(turn, orphanPhysical, SELECT_ONE, orphanPs),
          "orphan prepared statement should be accepted into cache");
      expectCounts(db, 0, 0, 1, "orphan prepared statement should be visible before close()");

      db.close();
      expect(orphanPsClosed.get(), "db.close() must close orphan cached statement");
      expect(orphanPhysicalClosed.get(), "db.close() must close orphan physical connection");
      expectCounts(db, 0, 0, 0, "closed database counts must remain zero");
    }
  }

  private static void verifyClosedDatabaseCollectibleOnLiveEventLoop(Path root) throws Exception {
    EventExecutor loop = new DefaultEventExecutor();
    try {
      List<WeakReference<Database>> refs = new ArrayList<>();
      for (int i = 0; i < 10; i++) {
        refs.add(openUseAndClose(loop, root.resolve("gc-" + i + ".db")));
      }
      long remaining = refs.size();
      for (int attempt = 0; attempt < 25 && remaining > 0; attempt++) {
        System.gc();
        Thread.sleep(25);
        remaining = refs.stream().filter(ref -> ref.get() != null).count();
      }
      expect(
          remaining == 0,
          "closed Database instances retained on live EventLoop: remaining=" + remaining);
    } finally {
      loop.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }
  }

  private static WeakReference<Database> openUseAndClose(EventExecutor loop, Path dbFile)
      throws Exception {
    Database db = new Database(dbFile.toString());
    runOnLoop(loop, () -> runSelectQuery(db));
    expectCounts(db, 0, 1, 1, "event-loop read should cache idle connection before close()");
    WeakReference<Database> ref = new WeakReference<>(db);
    db.close();
    expectCounts(db, 0, 0, 0, "closed database must release all leases");
    return ref;
  }

  private static PreparedStatement proxyPreparedStatement(
      Throwable clearFailure, Throwable closeFailure, AtomicBoolean closedFlag) {
    return (PreparedStatement)
        Proxy.newProxyInstance(
            DatabaseLeaseLifecycleRegression.class.getClassLoader(),
            new Class<?>[] {PreparedStatement.class},
            (proxy, method, args) -> {
              String name = method.getName();
              if ("clearParameters".equals(name) && clearFailure != null) {
                throw clearFailure;
              }
              if ("close".equals(name)) {
                closedFlag.set(true);
                if (closeFailure != null) {
                  throw closeFailure;
                }
                return null;
              }
              if ("isClosed".equals(name)) {
                return closedFlag.get();
              }
              return defaultReturn(method.getReturnType());
            });
  }

  private static Statement proxyStatement(
      Throwable closeFailure, AtomicInteger closeCalls, AtomicBoolean closedFlag) {
    return (Statement)
        Proxy.newProxyInstance(
            DatabaseLeaseLifecycleRegression.class.getClassLoader(),
            new Class<?>[] {Statement.class},
            (proxy, method, args) -> {
              if ("close".equals(method.getName())) {
                closeCalls.incrementAndGet();
                if (closedFlag != null) {
                  closedFlag.set(true);
                }
                if (closeFailure != null) {
                  throw closeFailure;
                }
                return null;
              }
              return defaultReturn(method.getReturnType());
            });
  }

  private static Connection proxyConnection(
      PreparedStatement prepared, AtomicBoolean closedFlag) {
    return proxyConnection(prepared, closedFlag, null, null);
  }

  private static Connection proxyConnection(
      PreparedStatement prepared,
      AtomicBoolean closedFlag,
      AtomicBoolean throwOnIsClosed,
      Throwable isClosedFailure) {
    return (Connection)
        Proxy.newProxyInstance(
            DatabaseLeaseLifecycleRegression.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              String name = method.getName();
              if ("prepareStatement".equals(name)) {
                return prepared;
              }
              if ("close".equals(name)) {
                closedFlag.set(true);
                return null;
              }
              if ("isClosed".equals(name)) {
                if (throwOnIsClosed != null && throwOnIsClosed.get() && isClosedFailure != null) {
                  throw isClosedFailure;
                }
                return closedFlag.get();
              }
              return defaultReturn(method.getReturnType());
            });
  }

  private static Object defaultReturn(Class<?> type) {
    if (type == boolean.class) {
      return false;
    }
    if (type == int.class) {
      return 0;
    }
    if (type == long.class) {
      return 0L;
    }
    return null;
  }

  private static void runSelectQuery(Database db) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(SELECT_ONE);
        ResultSet rs = ps.executeQuery()) {
      expect(rs.next() && rs.getInt(1) == 1, "expected SELECT 1 to return 1");
    }
  }

  private static void runOnLoop(EventExecutor loop, ThrowingAction action) throws Exception {
    Future<Throwable> future =
        loop.submit(
            () -> {
              try {
                action.run();
                return null;
              } catch (Throwable failure) {
                return failure;
              }
            });
    Throwable failure = future.get(5, TimeUnit.SECONDS);
    if (failure instanceof Exception ex) {
      throw ex;
    }
    if (failure instanceof Error err) {
      throw err;
    }
    if (failure != null) {
      throw new AssertionError("unexpected throwable", failure);
    }
  }

  private static <T extends Throwable> T expectThrows(Class<T> type, ThrowingAction action) {
    try {
      action.run();
    } catch (Throwable failure) {
      Throwable actual =
          failure instanceof InvocationTargetException ite ? ite.getCause() : failure;
      if (type.isInstance(actual)) {
        return type.cast(actual);
      }
      throw new AssertionError("expected " + type.getName() + " but got " + actual, actual);
    }
    throw new AssertionError("expected " + type.getName() + " to be thrown");
  }

  private static void expectCounts(
      Database db, int checkedOut, int idle, int cached, String message) {
    int[] actual = db.openLeaseCounts();
    int[] expected = {checkedOut, idle, cached};
    expect(
        Arrays.equals(actual, expected),
        message + ": expected=" + Arrays.toString(expected) + " actual=" + Arrays.toString(actual));
  }

  private static void expect(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      var paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Throwable;
  }

  private static void verifyReadOnlySnapshotPragmasAndWriteTxnGuard(Path dbFile) throws Exception {
    try (Database writer = new Database(dbFile.toString());
        Connection conn = writer.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE sample_items(id INTEGER PRIMARY KEY, label TEXT)");
      stmt.execute("INSERT INTO sample_items(id, label) VALUES (1, 'ok')");
    }
    EventExecutor loop = new DefaultEventExecutor();
    try (Database snapshot = Database.readOnlySnapshot(dbFile, SoloBalance.VANILLA)) {
      runOnLoop(loop, () -> assertSnapshotPragmasAndReads(snapshot));
      expectCounts(snapshot, 0, 1, 1, "read-only SELECT should remain reusable on event loop");
      runOnLoop(loop, () -> assertSnapshotBlocksWriteTxn(snapshot));
      expectCounts(snapshot, 0, 0, 0, "blocked WriteTxn must retire lease and leave zero counts");
      runOnLoop(loop, () -> assertSnapshotBlocksSetAutoCommit(snapshot));
      expectCounts(
          snapshot, 0, 0, 0, "blocked setAutoCommit(false) must retire lease and leave zero counts");
      verifySnapshotBypassVectorsBlocked(loop, snapshot);
      runOnLoop(loop, () -> assertSnapshotPragmasAndReads(snapshot));
      expectCounts(
          snapshot, 0, 1, 1, "read-only SELECT must remain reusable after blocked attempts");
      long beforeHits = snapshot.statementCacheHits();
      runOnLoop(loop, () -> runSelectQuery(snapshot));
      expect(
          snapshot.statementCacheHits() > beforeHits,
          "expected statement cache hit on read-only snapshot after blocked attempts");
      expectCounts(snapshot, 0, 1, 1, "read-only snapshot cache should stay warm");
      runOnLoop(loop, () -> assertSnapshotEdgeReads(snapshot));
      expectCounts(snapshot, 0, 1, 1, "read-only snapshot SELECT should warm cache again");
    } finally {
      loop.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }
  }

  private static void verifySnapshotBypassVectorsBlocked(EventExecutor loop, Database snapshot)
      throws Exception {
    String[] blockedExecSql = {
      "PRAGMA query_only = OFF",
      "PRAGMA query_only(0)",
      "PRAGMA trusted_schema = ON",
      "PRAGMA main.query_only = 0",
      "PRAGMA temp.query_only(0)",
      "/* comment */ BEGIN",
      "/* a */ -- b\nBEGIN",
      "/* comment */ SAVEPOINT sp1",
      "SELECT 1; PRAGMA query_only = OFF",
      "/* unclosed comment",
      "WITH cte AS (SELECT 2, 'x') INSERT INTO sample_items(id, label) SELECT * FROM cte",
      "WITH cte AS (SELECT 1 AS id) UPDATE sample_items SET label = 'bad' WHERE id IN (SELECT id FROM cte)",
      "WITH cte AS (SELECT 1 AS id) DELETE FROM sample_items WHERE id IN (SELECT id FROM cte)",
      "WITH cte AS (SELECT 2, 'x') REPLACE INTO sample_items(id, label) SELECT * FROM cte",
      "WITH RECURSIVE c(x) AS (SELECT 2 UNION ALL SELECT x + 1 FROM c WHERE x < 3) INSERT INTO sample_items(id, label) SELECT x, 'r' FROM c",
      "WITH a(v) AS (SELECT ')'), b AS NOT MATERIALIZED (SELECT /* ) */ 2) INSERT INTO sample_items(id, label) SELECT 2, 'q'",
      "WITH a AS MATERIALIZED (SELECT 1) UPDATE sample_items SET label = 'm'",
      "WITH cte AS (SELECT 1",
      "WITH",
      "WITH cte AS (SELECT 1)"
    };
    for (String sql : blockedExecSql) {
      runOnLoop(loop, () -> assertSnapshotBlocksStatementSql(snapshot, sql));
      expectCounts(snapshot, 0, 0, 0, "blocked SQL must retire lease: " + sql);
    }
    runOnLoop(loop, () -> assertSnapshotBlocksPreparedSql(snapshot, "-- comment\nBEGIN"));
    expectCounts(snapshot, 0, 0, 0, "blocked PreparedStatement comment BEGIN must retire lease");
    runOnLoop(
        loop,
        () ->
            assertSnapshotBlocksPreparedSql(
                snapshot,
                "WITH cte AS (SELECT 2, 'x') INSERT INTO sample_items(id, label) SELECT * FROM cte"));
    expectCounts(snapshot, 0, 0, 0, "blocked PreparedStatement CTE INSERT must retire lease");
    runOnLoop(
        loop, () -> assertSnapshotBlocksConnectionCall(snapshot, conn -> conn.setSavepoint("sp")));
    expectCounts(snapshot, 0, 0, 0, "blocked setSavepoint must retire lease");
    runOnLoop(
        loop,
        () ->
            assertSnapshotBlocksConnectionCall(
                snapshot, conn -> conn.unwrap(Connection.class)));
    expectCounts(snapshot, 0, 0, 0, "blocked unwrap must retire lease");
    runOnLoop(loop, () -> assertSnapshotBlocksStatementAndResultSetUnwrap(snapshot));
    expectCounts(snapshot, 0, 0, 0, "blocked Statement/ResultSet unwrap must retire lease");
    runOnLoop(loop, () -> assertSnapshotMetaDataBoundary(snapshot));
    expectCounts(snapshot, 0, 0, 0, "DatabaseMetaData proxy checks must retire lease");
    runOnLoop(
        loop, () -> assertSnapshotBlocksConnectionCall(snapshot, conn -> conn.setReadOnly(false)));
    expectCounts(snapshot, 0, 0, 0, "blocked setReadOnly(false) must retire lease");
    runOnLoop(
        loop,
        () -> assertSnapshotBlocksConnectionCall(snapshot, conn -> conn.prepareCall("SELECT 1")));
    expectCounts(snapshot, 0, 0, 0, "blocked prepareCall must retire lease");
  }

  private static void assertSnapshotBlocksStatementAndResultSetUnwrap(Database snapshot)
      throws SQLException {
    try (Connection roConn = snapshot.open();
        Statement stmt = roConn.createStatement()) {
      SQLException stmtErr =
          expectThrows(SQLException.class, () -> stmt.unwrap(Statement.class));
      expect(
          stmtErr.getMessage() != null
              && stmtErr.getMessage().contains("Read-only snapshot does not allow Statement.unwrap"),
          "unexpected Statement.unwrap error: " + stmtErr.getMessage());
      try (ResultSet rs = stmt.executeQuery("SELECT 1")) {
        SQLException rsErr = expectThrows(SQLException.class, () -> rs.unwrap(ResultSet.class));
        expect(
            rsErr.getMessage() != null
                && rsErr.getMessage().contains("Read-only snapshot does not allow ResultSet.unwrap"),
            "unexpected ResultSet.unwrap error: " + rsErr.getMessage());
      }
    }
  }

  private static void assertSnapshotMetaDataBoundary(Database snapshot) throws SQLException {
    try (Connection roConn = snapshot.open()) {
      DatabaseMetaData meta = roConn.getMetaData();
      expect(meta.getURL() != null && !meta.getURL().isEmpty(), "metaData.getURL() must succeed");
      Connection fromMeta = meta.getConnection();
      expect(fromMeta == roConn, "metaData.getConnection() must return proxied read-only connection");
      SQLException txnErr =
          expectThrows(SQLException.class, () -> fromMeta.setAutoCommit(false));
      expect(
          txnErr.getMessage() != null
              && txnErr.getMessage().contains("Read-only snapshot does not allow write transactions"),
          "unexpected meta.getConnection().setAutoCommit error: " + txnErr.getMessage());
      try (Statement stmt = fromMeta.createStatement()) {
        SQLException pragmaErr =
            expectThrows(SQLException.class, () -> stmt.execute("PRAGMA query_only = OFF"));
        expect(
            pragmaErr.getMessage() != null
                && pragmaErr.getMessage().contains("Read-only snapshot does not allow"),
            "unexpected meta.getConnection() PRAGMA error: " + pragmaErr.getMessage());
      }
      SQLException metaUnwrapErr =
          expectThrows(SQLException.class, () -> meta.unwrap(DatabaseMetaData.class));
      expect(
          metaUnwrapErr.getMessage() != null
              && metaUnwrapErr
                  .getMessage()
                  .contains("Read-only snapshot does not allow DatabaseMetaData.unwrap"),
          "unexpected DatabaseMetaData.unwrap error: " + metaUnwrapErr.getMessage());
      try (ResultSet tables = meta.getTables(null, null, "sample_items", null)) {
        expect(tables.next(), "metaData.getTables must return sample_items");
        expect(tables.getStatement() == null, "metaData ResultSet.getStatement() must be null");
        SQLException rsUnwrapErr =
            expectThrows(SQLException.class, () -> tables.unwrap(ResultSet.class));
        expect(
            rsUnwrapErr.getMessage() != null
                && rsUnwrapErr
                    .getMessage()
                    .contains("Read-only snapshot does not allow ResultSet.unwrap"),
            "unexpected metaData ResultSet.unwrap error: " + rsUnwrapErr.getMessage());
      }
    }
  }

  private static void assertSnapshotBlocksStatementSql(Database snapshot, String sql)
      throws SQLException {
    try (Connection roConn = snapshot.open();
        Statement stmt = roConn.createStatement()) {
      SQLException failure = expectThrows(SQLException.class, () -> stmt.execute(sql));
      expect(
          failure.getMessage() != null
              && failure.getMessage().contains("Read-only snapshot does not allow"),
          "expected read-only guard rejection for SQL [" + sql + "], got: " + failure.getMessage());
    }
  }

  private static void assertSnapshotBlocksPreparedSql(Database snapshot, String sql)
      throws SQLException {
    try (Connection roConn = snapshot.open()) {
      SQLException failure = expectThrows(SQLException.class, () -> roConn.prepareStatement(sql));
      expect(
          failure.getMessage() != null
              && failure.getMessage().contains("Read-only snapshot does not allow"),
          "expected read-only guard rejection for prepared SQL ["
              + sql
              + "], got: "
              + failure.getMessage());
    }
  }

  private static void assertSnapshotBlocksConnectionCall(
      Database snapshot, ConnectionAction action) throws SQLException {
    try (Connection roConn = snapshot.open()) {
      expectThrows(SQLException.class, () -> action.run(roConn));
    }
  }

  private static void assertSnapshotEdgeReads(Database snapshot) throws SQLException {
    try (Connection roConn = snapshot.open();
        Statement stmt = roConn.createStatement()) {
      try (ResultSet rs = stmt.executeQuery("SELECT 'a;b'")) {
        expect(rs.next() && "a;b".equals(rs.getString(1)), "string literal semicolon must succeed");
      }
      try (ResultSet rs = stmt.executeQuery("SELECT 1;")) {
        expect(rs.next() && rs.getInt(1) == 1, "single trailing semicolon SELECT must succeed");
      }
      try (ResultSet rs = stmt.executeQuery("WITH cte AS (SELECT 1) SELECT * FROM cte")) {
        expect(rs.next() && rs.getInt(1) == 1, "WITH ... SELECT must succeed");
      }
      try (ResultSet rs =
          stmt.executeQuery(
              "WITH RECURSIVE cnt(x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM cnt WHERE x < 3) "
                  + "SELECT sum(x) FROM cnt")) {
        expect(rs.next() && rs.getInt(1) == 6, "WITH RECURSIVE ... SELECT must succeed");
      }
      try (ResultSet rs =
          stmt.executeQuery(
              "WITH a(v) AS (SELECT 'INSERT ) UPDATE'), /* DELETE ) */ "
                  + "b AS NOT MATERIALIZED (SELECT id FROM sample_items WHERE label = 'ok') "
                  + "SELECT a.v, b.id FROM a, b")) {
        expect(
            rs.next() && "INSERT ) UPDATE".equals(rs.getString(1)) && rs.getInt(2) == 1,
            "multi-CTE WITH ... SELECT with quotes and comments must succeed");
      }
      try (ResultSet rs = stmt.executeQuery("WITH cte AS (SELECT 1) VALUES (42)")) {
        expect(rs.next() && rs.getInt(1) == 42, "WITH ... VALUES must succeed");
      }
    }
    runSelectQuery(snapshot);
  }

  @FunctionalInterface
  private interface ConnectionAction {
    void run(Connection conn) throws Throwable;
  }

  private static void assertSnapshotPragmasAndReads(Database snapshot) throws SQLException {
    try (Connection roConn = snapshot.open()) {
      expect(roConn.isReadOnly(), "read-only snapshot connection must report isReadOnly=true");
      expect(queryPragmaInt(roConn, "query_only") == 1, "expected PRAGMA query_only = 1");
      expect(queryPragmaInt(roConn, "trusted_schema") == 0, "expected PRAGMA trusted_schema = 0");
      try (Statement stmt = roConn.createStatement();
          ResultSet rs = stmt.executeQuery("PRAGMA table_info(sample_items)")) {
        expect(rs.next(), "read-only PRAGMA table_info must succeed on snapshot");
      }
    }
    runSelectQuery(snapshot);
  }

  private static void assertSnapshotBlocksWriteTxn(Database snapshot) throws SQLException {
    try (Connection roConn = snapshot.open()) {
      SQLException failure = expectThrows(SQLException.class, () -> new WriteTxn(roConn));
      expect(
          failure.getMessage() != null
              && failure.getMessage().contains("Read-only snapshot does not allow write transactions"),
          "unexpected WriteTxn failure message: " + failure.getMessage());
      expect(roConn.getAutoCommit(), "blocked WriteTxn must not leave an open transaction");
    }
  }

  private static void assertSnapshotBlocksSetAutoCommit(Database snapshot) throws SQLException {
    try (Connection roConn = snapshot.open()) {
      SQLException failure =
          expectThrows(SQLException.class, () -> roConn.setAutoCommit(false));
      expect(
          failure.getMessage() != null
              && failure.getMessage().contains("Read-only snapshot does not allow write transactions"),
          "unexpected setAutoCommit failure message: " + failure.getMessage());
      expect(roConn.getAutoCommit(), "blocked setAutoCommit(false) must keep autoCommit=true");
    }
  }

  private static void verifyPrepareStatementNullRetiresLease(Path dbFile) throws Exception {
    EventExecutor loop = new DefaultEventExecutor();
    try (Database db = new Database(dbFile.toString())) {
      runOnLoop(loop, () -> runSelectQuery(db));
      expectCounts(db, 0, 1, 1, "warm lease should be idle before null SQL call");
      runOnLoop(
          loop,
          () -> {
            try (Connection conn = db.open()) {
              expectThrows(SQLException.class, () -> conn.prepareStatement(null));
            }
          });
      expectCounts(db, 0, 0, 0, "prepareStatement(null) must retire dirty lease without reusing it");
    } finally {
      loop.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }
  }

  private static void verifyApplySchemaWaitsForConcurrentWriteLock(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      prepareLegacyCharacterSchema(db);
      CountDownLatch lockAcquired = new CountDownLatch(1);
      ExecutorService holderPool = Executors.newSingleThreadExecutor();
      try {
        Future<Throwable> holder = holderPool.submit(() -> holdWriteLock(db, lockAcquired, 300L));
        expect(lockAcquired.await(5, TimeUnit.SECONDS), "并发写锁未按期获取");
        long startedNs = System.nanoTime();
        db.applySchema();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs);
        Throwable holderFailure = holder.get(5, TimeUnit.SECONDS);
        expect(holderFailure == null, "并发写锁持有线程异常: " + holderFailure);
        expect(elapsedMs >= 200L, "applySchema 应等待并发写锁释放而非立即返回，实际耗时(ms)=" + elapsedMs);
        expect(hasColumn(db, "game_character", "delete_at"), "applySchema 后缺少 game_character.delete_at 列");
        expect(hasIndex(db, "idx_character_active_name"), "applySchema 后缺少 idx_character_active_name 索引");
        expectCounts(db, 0, 0, 0, "applySchema 成功后租约计数必须归零");
      } finally {
        holderPool.shutdownNow();
      }
    }
  }

  private static void prepareLegacyCharacterSchema(Database db) throws SQLException {
    db.applySchema();
    try (Connection conn = db.open();
        WriteTxn txn = new WriteTxn(conn);
        Statement stmt = conn.createStatement()) {
      stmt.execute("PRAGMA foreign_keys=OFF");
      stmt.execute("DROP INDEX IF EXISTS idx_character_active_name");
      stmt.execute("DROP TABLE game_character");
      stmt.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
              + "account_id INTEGER NOT NULL, "
              + "slot_index INTEGER NOT NULL, "
              + "name TEXT NOT NULL)");
      txn.commit();
    }
    expect(!hasColumn(db, "game_character", "delete_at"), "前置旧表不应包含 delete_at 列");
    expect(!hasIndex(db, "idx_character_active_name"), "前置旧表不应包含 idx_character_active_name 索引");
  }

  private static Throwable holdWriteLock(Database db, CountDownLatch lockAcquired, long holdMs) {
    try (Connection conn = db.open();
        WriteTxn txn = new WriteTxn(conn);
        Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE IF NOT EXISTS lock_probe(id INTEGER PRIMARY KEY)");
      stmt.execute("INSERT OR REPLACE INTO lock_probe(id) VALUES (1)");
      lockAcquired.countDown();
      Thread.sleep(holdMs);
      txn.commit();
      return null;
    } catch (Throwable failure) {
      lockAcquired.countDown();
      return failure;
    }
  }

  private static void verifyApplySchemaRollbackAndLeaseCleanupOnFailure(Path dbFile)
      throws Exception {
    EventExecutor loop = new DefaultEventExecutor();
    try (Database db = new Database(dbFile.toString())) {
      runOnLoop(loop, () -> runSelectQuery(db));
      expectCounts(db, 0, 1, 1, "注入迁移异常前应存在预热空闲读租约");
      String brokenScript =
          "CREATE TABLE schema_rollback_probe(id INTEGER PRIMARY KEY);\n"
              + "THIS IS NOT VALID SQL;\n";
      runOnLoop(
          loop,
          () -> {
            IllegalStateException failure =
                expectThrows(IllegalStateException.class, () -> db.applySchemaSql(brokenScript));
            expect(
                failure.getCause() instanceof SQLException,
                "applySchemaSql 失败原因必须包装 SQLException: " + failure.getCause());
          });
      expectCounts(db, 0, 0, 0, "applySchemaSql 异常回滚后必须退役脏连接且计数归零");
      expect(!hasTable(db, "schema_rollback_probe"), "迁移异常后新建表必须完整回滚");
      try (Connection fresh = db.open()) {
        expect(fresh.getAutoCommit(), "回滚后新租约必须保持 autoCommit=true");
      }
      runOnLoop(loop, () -> runSelectQuery(db));
      expectCounts(db, 0, 1, 1, "回滚后事件循环后续读租约必须恢复正常复用");
    } finally {
      loop.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }
  }

  private static void verifyCorruptConstructorDoesNotLeakTerminationListener(Path corruptFile)
      throws Exception {
    Files.writeString(corruptFile, "not a sqlite database file", StandardCharsets.UTF_8);
    EventExecutor loop = new DefaultEventExecutor();
    try {
      int before = terminationListenerCount(loop);
      runOnLoop(
          loop,
          () ->
              expectThrows(
                  IllegalStateException.class, () -> new Database(corruptFile.toString())));
      int after = terminationListenerCount(loop);
      expect(
          after == before,
          "corrupt Database constructor leaked termination listener: before="
              + before
              + " after="
              + after);
    } finally {
      loop.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }
  }

  private static void verifyApplySchemaRejectedOnReadOnlySnapshot(Path dbFile) throws Exception {
    try (Database writer = new Database(dbFile.toString())) {
      writer.applySchema();
    }
    try (Database snapshot = Database.readOnlySnapshot(dbFile, SoloBalance.VANILLA)) {
      IllegalStateException failure = expectThrows(IllegalStateException.class, snapshot::applySchema);
      Throwable cause = failure.getCause();
      expect(
          cause instanceof SQLException
              && cause.getMessage() != null
              && cause.getMessage().contains("Read-only snapshot does not allow write transactions"),
          "只读快照调用 applySchema 应返回写事务拒绝错误: " + cause);
      expect(
          cause.getSuppressed().length == 0,
          "未开启事务即失败时不应执行额外 ROLLBACK 产生 suppressed 异常");
      expectCounts(snapshot, 0, 0, 0, "只读快照 applySchema 失败后租约计数必须归零");
    }
  }

  private static void verifyReadWriteUnwrapAndMetaDataPreserved(Path dbFile) throws Exception {
    EventExecutor loop = new DefaultEventExecutor();
    try (Database db = new Database(dbFile.toString())) {
      runOnLoop(
          loop,
          () -> {
            try (Connection conn = db.open();
                Statement stmt = conn.createStatement()) {
              expect(stmt.unwrap(Statement.class) != null, "rw Statement.unwrap must remain allowed");
              try (ResultSet rs = stmt.executeQuery("SELECT 1")) {
                expect(
                    rs.unwrap(ResultSet.class) != null, "rw ResultSet.unwrap must remain allowed");
              }
              expect(conn.getMetaData().getURL() != null, "rw getMetaData must remain allowed");
            }
          });
      expectCounts(db, 0, 0, 0, "rw unwrap/getMetaData must retire lease without reuse");
    } finally {
      loop.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }
  }

  private static boolean hasTable(Database db, String tableName) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT 1 FROM sqlite_schema WHERE type='table' AND name=?")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasIndex(Database db, String indexName) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT 1 FROM sqlite_schema WHERE type='index' AND name=?")) {
      ps.setString(1, indexName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasColumn(Database db, String tableName, String columnName)
      throws SQLException {
    String sql =
        "SELECT 1 FROM sqlite_schema s, pragma_table_info(s.name) p "
            + "WHERE s.type='table' AND s.name=? COLLATE NOCASE AND lower(p.name)=?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      ps.setString(2, columnName.toLowerCase(java.util.Locale.ROOT));
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void verifyFailedOpenDoesNotLeakTurnOrTerminationListener(Path root)
      throws Exception {
    EventExecutor loop = new DefaultEventExecutor();
    try {
      int baseline = terminationListenerCount(loop);
      Path healthyFile = root.resolve("healthy-listener-probe.db");
      try (Database healthy = new Database(healthyFile.toString())) {
        runOnLoop(loop, () -> runSelectQuery(healthy));
        expect(
            terminationListenerCount(loop) == baseline + 1,
            "expected healthy event-loop open() to register one termination listener");
        expect(turnCount(healthy) == 1, "expected healthy event-loop open() to register one turn");
      }
      expect(
          terminationListenerCount(loop) == baseline,
          "closing healthy Database must restore termination listener count");

      Path missingSnapshot = root.resolve("missing-snapshot.db");
      try (Database missingDb = Database.readOnlySnapshot(missingSnapshot, SoloBalance.VANILLA)) {
        runOnLoop(loop, () -> expectThrows(SQLException.class, missingDb::open));
        expect(
            terminationListenerCount(loop) == baseline,
            "failed open() on missing read-only snapshot leaked termination listener");
        expect(turnCount(missingDb) == 0, "failed open() on missing snapshot must leave zero turns");
        expectCounts(missingDb, 0, 0, 0, "failed open() on missing snapshot must leave zero counts");
      }

      Path dirSnapshot = Files.createDirectory(root.resolve("dir-snapshot"));
      try (Database dirDb = Database.readOnlySnapshot(dirSnapshot, SoloBalance.VANILLA)) {
        runOnLoop(loop, () -> expectThrows(SQLException.class, dirDb::open));
        expect(
            terminationListenerCount(loop) == baseline,
            "failed open() on directory read-only snapshot leaked termination listener");
        expect(turnCount(dirDb) == 0, "failed open() on directory snapshot must leave zero turns");
        expectCounts(dirDb, 0, 0, 0, "failed open() on directory snapshot must leave zero counts");
      }
    } finally {
      loop.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }
  }

  private static int terminationListenerCount(EventExecutor loop) throws Exception {
    io.netty.util.concurrent.Future<?> future = loop.terminationFuture();
    synchronized (future) {
      int count = 0;
      Field singleField = findFieldOrNull(future.getClass(), "listener");
      if (singleField != null) {
        singleField.setAccessible(true);
        if (singleField.get(future) != null) {
          count++;
        }
      }
      Field multiField = findField(future.getClass(), "listeners");
      multiField.setAccessible(true);
      Object listeners = multiField.get(future);
      if (listeners instanceof io.netty.util.concurrent.GenericFutureListener<?>) {
        count++;
      } else if (listeners != null) {
        Method sizeMethod = listeners.getClass().getDeclaredMethod("size");
        sizeMethod.setAccessible(true);
        count += (Integer) sizeMethod.invoke(listeners);
      }
      return count;
    }
  }

  private static Field findFieldOrNull(Class<?> type, String name) {
    for (Class<?> current = type; current != null; current = current.getSuperclass()) {
      try {
        return current.getDeclaredField(name);
      } catch (NoSuchFieldException ignored) {
        // Continue walking superclasses.
      }
    }
    return null;
  }

  private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
    Field found = findFieldOrNull(type, name);
    if (found == null) {
      throw new NoSuchFieldException(name + " on " + type.getName());
    }
    return found;
  }

  private static int turnCount(Database db) throws Exception {
    Field field = Database.class.getDeclaredField("turns");
    field.setAccessible(true);
    synchronized (db) {
      return ((java.util.Map<?, ?>) field.get(db)).size();
    }
  }

  private static int queryPragmaInt(Connection conn, String pragma) throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA " + pragma)) {
      expect(rs.next(), "expected result row for PRAGMA " + pragma);
      return rs.getInt(1);
    }
  }
}
