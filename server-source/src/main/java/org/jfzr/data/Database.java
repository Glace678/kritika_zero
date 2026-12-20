/*
 * 【模块职责】管理 SQLite 的连接租约、启动 schema 和读语句缓存。
 * 【上游入口与下游输出】GameContext 和启动迁移打开命名库，DAO 使用逻辑连接及 SQL 批脚本。
 * 【线程模型与不变量】只复用所属 Netty 循环内干净且关闭的自动提交读租约；写、异常、过期租约不回池。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用空库测试离开循环、关闭后句柄、写后退休和语句清理，不连接实际存档。
 */
package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Database implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(Database.class);
  private final String jdbcUrl;
  private final Path file;
  private final boolean readOnlySnapshot;

  private final org.jfzr.balance.SoloBalance solo;

  public org.jfzr.balance.SoloBalance solo() {
    return solo;
  }

  public Database(String text) {
    this(text, org.jfzr.balance.SoloBalance.VANILLA);
  }

  public Database(String text, org.jfzr.balance.SoloBalance rules) {
    this.solo = java.util.Objects.requireNonNull(rules);
    this.readOnlySnapshot = false;
    this.connectOptions = options();
    try {
      this.file = Path.of(text).toAbsolutePath();
      Path path = this.file.getParent();
      if (path != null) {
        Files.createDirectories(path);
      }

      this.jdbcUrl = "jdbc:sqlite:" + this.file;
      Class.forName("org.sqlite.JDBC");

      try (Connection currentConnection = this.open();
          Statement currentStatement = currentConnection.createStatement(); ) {
        currentStatement.execute("PRAGMA journal_mode=WAL");
        currentStatement.execute("PRAGMA synchronous=NORMAL");
        currentStatement.execute("PRAGMA foreign_keys=ON");
      }

      log.info("SQLite \u5c31\u7eea: {}", this.file);
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u6253\u5f00\u6570\u636e\u5e93\u5931\u8d25: " + text, currentFailure);
    }
  }

  /** For explicitly stopped and checked snapshots; do not initialize or checkpoint the file. */
  public static Database readOnlySnapshot(Path path, org.jfzr.balance.SoloBalance rules) {
    return new Database(path, rules);
  }

  private Database(Path path, org.jfzr.balance.SoloBalance rules) {
    this.file = path.toAbsolutePath().normalize();
    this.solo = java.util.Objects.requireNonNull(rules);
    this.readOnlySnapshot = true;
    this.jdbcUrl = "jdbc:sqlite:" + file.toUri().toASCIIString() + "?mode=ro&immutable=1";
    var config = new org.sqlite.SQLiteConfig();
    config.setReadOnly(true);
    this.connectOptions = config.toProperties();
  }

  public boolean isReadOnlySnapshot() {
    return readOnlySnapshot;
  }

  // Reuse only closed, read-only, autocommit leases on their owning Netty loop. Threads outside
  // a loop (tools, migrations, golden probes) retain the original independent-handle semantics.
  // A write, unknown JDBC escape, or exception permanently retires that physical handle.
  private final java.util.Map<io.netty.util.concurrent.EventExecutor, ReadTurn> turns =
      new java.util.IdentityHashMap<>();
  private final java.util.Set<Connection> checkedOut =
      java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
  // One idle physical reader per active loop; no result set or JDBC logical handle outlives its
  // lease.
  private final java.util.IdentityHashMap<
          Connection, java.util.LinkedHashMap<String, java.sql.PreparedStatement>>
      prepared = new java.util.IdentityHashMap<>();
  private final java.util.concurrent.atomic.LongAdder statementHits =
      new java.util.concurrent.atomic.LongAdder();

  public long statementCacheHits() {
    return statementHits.sum();
  }

  private synchronized java.sql.PreparedStatement take(
      ReadTurn turn, Connection inputConnection, String sql) {
    if (turn == null || turn.ended || closed) {
      return null;
    }

    var map = prepared.get(inputConnection);
    var currentStatement = map == null ? null : map.remove(sql);
    if (currentStatement != null) {
      statementHits.increment();
    }

    return currentStatement;
  }

  private synchronized boolean give(
      ReadTurn turn,
      Connection inputConnection,
      String sql,
      java.sql.PreparedStatement inputStatement)
      throws SQLException {
    if (closed || turn == null || turn.ended || inputConnection.isClosed()) {
      return false;
    }

    var map = prepared.computeIfAbsent(inputConnection, unused -> new java.util.LinkedHashMap<>());
    if (map.containsKey(sql)) {
      return false;
    }

    if (map.size() >= 32) {
      var it = map.values().iterator();
      var drop = it.next();
      it.remove();
      drop.close();
    }
    map.put(sql, inputStatement);
    return true;
  }

  private boolean closed;
  private final java.util.Properties connectOptions;

  private static java.util.Properties options() {
    java.util.Properties properties = new java.util.Properties();
    properties.setProperty("foreign_keys", "true");
    properties.setProperty("busy_timeout", "5000");
    properties.setProperty("synchronous", "NORMAL");
    properties.setProperty("temp_store", "MEMORY");
    boolean eco = Boolean.getBoolean("jfzr.p9.eco");
    properties.setProperty("cache_size", eco ? "-2048" : "-16384");
    properties.setProperty("mmap_size", eco ? "4194304" : "67108864");
    return properties;
  }

  public synchronized int[] openLeaseCounts() {
    return new int[] {
      checkedOut.size(),
      (int) turns.values().stream().filter(inputTurn -> inputTurn.idle != null).count(),
      prepared.values().stream().mapToInt(java.util.Map::size).sum()
    };
  }

  private static final class ReadTurn {
    Connection idle;
    boolean ended;
  }

  public Connection open() throws SQLException {
    io.netty.util.concurrent.EventExecutor executor =
        io.netty.util.internal.ThreadExecutorMap.currentExecutor();
    ReadTurn turn = null;
    Connection physical = null;
    synchronized (this) {
      if (closed) {
        throw new SQLException("Database is closed");
      }

      if (executor != null && executor.inEventLoop() && !executor.isShuttingDown()) {
        turn = turns.get(executor);
        if (turn == null) {
          ReadTurn installed = new ReadTurn();
          turns.put(executor, installed);
          try {
            executor.terminationFuture().addListener(ignored -> finishTurn(executor, installed));
            turn = installed;
          } catch (RuntimeException stopped) {
            turns.remove(executor, installed);
          }
        }
        if (turn != null) {
          physical = turn.idle;
          turn.idle = null;
        }
      }
    }
    if (physical == null) {
      physical = DriverManager.getConnection(jdbcUrl, connectOptions);
      if (readOnlySnapshot && !physical.isReadOnly()) {
        physical.close();
        throw new SQLException("Expected SQLite read-only mode");
      }
    }

    synchronized (this) {
      if (closed) {
        physical.close();
        throw new SQLException("Database is closed");
      }
      checkedOut.add(physical);
    }
    return new Lease(this, turn, physical).connection;
  }

  private synchronized void finishTurn(
      io.netty.util.concurrent.EventExecutor executor, ReadTurn turn) {
    turns.remove(executor, turn);
    turn.ended = true;
    if (turn.idle != null) {
      closePhysical(turn.idle);
      turn.idle = null;
    }
  }

  private synchronized void release(ReadTurn turn, Connection inputConnection, boolean reusable)
      throws SQLException {
    checkedOut.remove(inputConnection);
    if (turn != null
        && reusable
        && !closed
        && !turn.ended
        && turn.idle == null
        && !inputConnection.isClosed()) {
      turn.idle = inputConnection;
      return;
    }
    closePhysical(inputConnection);
  }

  private void closePhysical(Connection inputConnection) {
    // SQLite also finalizes statements on connection close. Explicitly release cache references
    // even on errors.
    var map = prepared.remove(inputConnection);
    if (map != null) {
      for (var currentStatement : map.values()) {
        try {
          currentStatement.close();
        } catch (SQLException sqlFailure) {
          log.debug("Closing cached statement", sqlFailure);
        }
      }
    }

    try {
      inputConnection.close();
    } catch (SQLException currentSqlFailure) {
      log.warn("Could not close SQLite connection", currentSqlFailure);
    }
  }

  /** Close idle and outstanding connections, including off-loop owners. */
  public synchronized void close() {
    if (closed) {
      return;
    }
    closed = true;
    for (ReadTurn currentTurn : turns.values()) {
      currentTurn.ended = true;
      if (currentTurn.idle != null) {
        closePhysical(currentTurn.idle);
        currentTurn.idle = null;
      }
    }
    turns.clear();
    for (Connection currentConnection : checkedOut) {
      closePhysical(currentConnection);
    }

    checkedOut.clear();
    if (!readOnlySnapshot) {
      checkpoint();
    }
  }

  /** After Netty shutdown has drained our handles, request SQLite's own atomic WAL truncation. */
  private void checkpoint() {
    if (!Files.isRegularFile(this.file)) {
      return;
    }

    try (var currentConnection = DriverManager.getConnection(this.jdbcUrl, this.connectOptions);
        var currentStatement = currentConnection.createStatement()) {
      // An external reader can pin the WAL; do not delete WAL files or block indefinitely.
      currentStatement.execute("PRAGMA busy_timeout=250");
      try (var result = currentStatement.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
        if (result.next() && result.getInt(1) != 0) {
          log.warn("SQLite WAL checkpoint was busy; leaving it for the next safe checkpoint");
        }
      }
    } catch (SQLException failure) {
      log.warn("SQLite WAL checkpoint did not complete: {}", failure.getMessage());
    }
  }

  private static final class Lease implements java.lang.reflect.InvocationHandler {
    final Database owner;
    final ReadTurn turn;
    final Connection physical, connection;
    final java.util.Set<Statement> children =
        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    boolean done, reusable = true;

    Lease(Database owner, ReadTurn turn, Connection physical) {
      this.owner = owner;
      this.turn = turn;
      this.physical = physical;
      this.connection = proxy(Connection.class, this);
    }

    private static <T> T proxy(
        Class<T> type, java.lang.reflect.InvocationHandler invocationHandler) {
      return type.cast(
          java.lang.reflect.Proxy.newProxyInstance(
              Lease.class.getClassLoader(), new Class<?>[] {type}, invocationHandler));
    }

    private Object call(Object target, java.lang.reflect.Method method, Object[] args)
        throws Throwable {
      try {
        return method.invoke(target, args);
      } catch (java.lang.reflect.InvocationTargetException invocationTargetException) {
        reusable = false;
        throw invocationTargetException.getCause();
      }
    }

    private static boolean readOnly(String sql) {
      String stripLeading = sql.stripLeading();
      return stripLeading.length() > 6
          && stripLeading.regionMatches(true, 0, "SELECT", 0, 6)
          && Character.isWhitespace(stripLeading.charAt(6))
          && stripLeading.indexOf(';') < 0;
    }

    private void live() throws SQLException {
      if (done || physical.isClosed()) {
        throw new SQLException("SQLite lease is closed");
      }
    }

    private static Object identity(Object handle, String name, Object[] args) {
      return switch (name) {
        case "equals" -> handle == args[0];
        case "hashCode" -> System.identityHashCode(handle);
        default -> "SQLite request lease";
      };
    }

    public Object invoke(Object handle, java.lang.reflect.Method method, Object[] args)
        throws Throwable {
      String currentName = method.getName();
      if (method.getDeclaringClass() == Object.class) {
        return identity(handle, currentName, args);
      }

      if (currentName.equals("isClosed")) {
        return done || physical.isClosed();
      }

      if (currentName.equals("close")) {
        closeLease();
        return null;
      }
      live();
      if (currentName.equals("prepareStatement") || currentName.equals("createStatement")) {
        boolean prep = currentName.equals("prepareStatement");
        if (prep && !readOnly((String) args[0])) {
          reusable = false;
        }

        String key = prep && reusable && turn != null && args.length == 1 ? (String) args[0] : null;
        Statement localStatement = key == null ? null : owner.take(turn, physical, key);
        if (localStatement == null) {
          localStatement = (Statement) call(physical, method, args);
        }

        children.add(localStatement);
        return statement(localStatement, localStatement instanceof java.sql.PreparedStatement, key);
      }
      if (!currentName.equals("getAutoCommit")
          && !currentName.equals("isValid")
          && !currentName.equals("isReadOnly")) {
        reusable = false;
      }

      return call(physical, method, args);
    }

    private void closeLease() throws SQLException {
      if (done) {
        return;
      }
      done = true;
      try {
        for (Statement currentStatement : children) {
          try {
            currentStatement.close();
          } catch (SQLException sqlFailure) {
            reusable = false;
          }
        }
      } finally {
        children.clear();
        owner.release(turn, physical, reusable);
      }
    }

    private Statement statement(Statement inputStatement, boolean prepared, String key) {
      var guard = new Guard(inputStatement, key);
      return prepared
          ? proxy(java.sql.PreparedStatement.class, guard)
          : proxy(Statement.class, guard);
    }

    private final class Guard implements java.lang.reflect.InvocationHandler {
      private final Statement inputStatement;
      private final String key;
      boolean closed, clean;

      Guard(Statement inputStatement, String key) {
        this.inputStatement = inputStatement;
        this.key = key;
        this.clean = key != null;
      }

      long cursor;
      ResultSet current;

      void check() throws SQLException {
        live();
        if (closed) {
          throw new SQLException("Statement lease is closed");
        }
      }

      void close() throws SQLException {
        if (closed || done) {
          return;
        }
        closed = true;
        cursor++;
        children.remove(inputStatement);
        try {
          if (clean && reusable) {
            var ps = (java.sql.PreparedStatement) inputStatement;
            if (current != null) {
              current.close();
              current = null;
            }
            ps.clearParameters();
            ps.clearBatch();
            ps.clearWarnings();
            if (owner.give(turn, physical, key, ps)) {
              return;
            }
          }
          inputStatement.close();
        } catch (SQLException ex) {
          reusable = false;
          try {
            inputStatement.close();
          } catch (SQLException sqlFailure) {
            ex.addSuppressed(sqlFailure);
          }
          throw ex;
        }
      }

      public Object invoke(Object value, java.lang.reflect.Method inputMethod, Object[] arguments)
          throws Throwable {
        String currentName = inputMethod.getName();
        if (inputMethod.getDeclaringClass() == Object.class) {
          return identity(value, currentName, arguments);
        }

        if (currentName.equals("close")) {
          close();
          return null;
        }
        if (currentName.equals("isClosed")) {
          return closed || done || inputStatement.isClosed();
        }

        check();
        if (currentName.equals("getConnection")) {
          return connection;
        }

        trackStatementUse(currentName, arguments);
        Object result = call(inputStatement, inputMethod, arguments);
        if (result instanceof ResultSet rs) {
          return wrapResultSet(value, rs);
        }
        return result;
      }

      private void trackStatementUse(String currentName, Object[] arguments) {
        // Statements that escape, change execution modes, or issue SQL supplied at execute time
        // are never cached.
        boolean bind =
            currentName.startsWith("set")
                && arguments != null
                && arguments.length >= 2
                && arguments[0] instanceof Integer;
        if (!bind
            && !currentName.equals("clearParameters")
            && !currentName.equals("executeQuery")
            && !currentName.equals("getResultSet")) {
          clean = false;
        }

        if (currentName.equals("unwrap")
            || currentName.equals("setQueryTimeout")
            || currentName.equals("closeOnCompletion")
            || currentName.endsWith("Batch")) {
          reusable = false;
        }

        if (currentName.startsWith("execute")
            && arguments != null
            && arguments.length > 0
            && arguments[0] instanceof String sql) {
          clean = false;
          if (!readOnly(sql)) {
            reusable = false;
          }
        }
        if (currentName.startsWith("execute") || currentName.equals("getMoreResults")) {
          cursor++;
        }
      }

      private ResultSet wrapResultSet(Object value, ResultSet rs) {
        current = rs;
        long serial = cursor;
        boolean[] rsClosed = {false};
        return proxy(
            ResultSet.class,
            (rh, rm, ra) -> {
              String rn = rm.getName();
              if (rm.getDeclaringClass() == Object.class) {
                return identity(rh, rn, ra);
              }

              boolean stale = closed || done || rsClosed[0] || cursor != serial;
              if (rn.equals("isClosed")) {
                return stale || rs.isClosed();
              }

              if (rn.equals("close")) {
                if (!stale) {
                  rsClosed[0] = true;
                  current = null;
                  return call(rs, rm, ra);
                }
                return null;
              }
              check();
              if (stale) {
                throw new SQLException("Result set lease is closed");
              }

              if (rn.equals("getStatement")) {
                return value;
              }

              if (rn.equals("unwrap")) {
                clean = false;
                reusable = false;
              }
              return call(rs, rm, ra);
            });
      }
    }
  }

  public Path file() {
    return this.file;
  }

  public void applySchema() {
    String text;
    try (InputStream input = Database.class.getResourceAsStream("/schema.sql")) {
      if (input == null) {
        throw new IllegalStateException("classpath \u4e0a\u627e\u4e0d\u5230 schema.sql");
      }

      text = new String(input.readAllBytes(), StandardCharsets.UTF_8);
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u8bfb\u53d6 schema.sql \u5931\u8d25", currentFailure);
    }

    try (Connection currentConnection = this.open();
        Statement currentStatement = currentConnection.createStatement(); ) {
      for (String currentText : splitStatements(text)) {
        currentStatement.execute(currentText);
      }

      // Fresh/minimal probe databases may not have imported SDB tables yet.
      ensureCatalogIndex(
          currentConnection,
          "ClassInfo",
          java.util.Set.of("ClassType"),
          "CREATE INDEX IF NOT EXISTS idx_track4_class_type_numeric ON ClassInfo(CAST(ClassType AS"
              + " INTEGER))");
      ensureCatalogIndex(
          currentConnection,
          "Sector",
          java.util.Set.of("_parent_table", "_parent_row_id", "Id"),
          "CREATE INDEX IF NOT EXISTS idx_track4_sector_parent_id ON"
              + " Sector(_parent_table,_parent_row_id,Id)");
      log.info("schema \u5df2\u5e94\u7528");
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("\u5e94\u7528 schema \u5931\u8d25", sqlFailure);
    }
  }

  private static void ensureCatalogIndex(
      Connection inputConnection, String fixedTable, java.util.Set<String> needed, String sql)
      throws SQLException {
    var found = new java.util.HashSet<String>();
    // Only fixed, internal table/index definitions reach this method.
    try (Statement currentStatement = inputConnection.createStatement();
        ResultSet rows = currentStatement.executeQuery("PRAGMA table_info(" + fixedTable + ")")) {
      while (rows.next()) {
        found.add(rows.getString("name"));
      }
    }
    if (found.containsAll(needed)) {
      try (Statement localStatement = inputConnection.createStatement()) {
        localStatement.execute(sql);
      }
    }
  }

  static List<String> splitStatements(String sql) {
    return SqlScript.statements(sql);
  }
}
