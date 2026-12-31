/* 【模块职责】管理 SQLite 的连接租约、启动 schema 和读语句缓存。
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
  private volatile boolean serverSchemaApplied;

  private final org.jfzr.balance.SoloBalance solo;

  /** True only after this handle has installed the full server schema, not for standalone projections. */
  public boolean serverSchemaApplied() {
    return serverSchemaApplied;
  }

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

      try (Connection currentConnection = open();
          Statement currentStatement = currentConnection.createStatement()) {
        currentStatement.execute("PRAGMA journal_mode=WAL");
        currentStatement.execute("PRAGMA synchronous=NORMAL");
        currentStatement.execute("PRAGMA foreign_keys=ON");
      }

      this.initialized = true;
      log.info("SQLite \u5c31\u7eea: {}", this.file);
    } catch (Exception currentFailure) {
      closeOnInitFailure(currentFailure);
      throw new IllegalStateException(
          "\u6253\u5f00\u6570\u636e\u5e93\u5931\u8d25: " + text, currentFailure);
    }
  }

  private void closeOnInitFailure(Exception primary) {
    try {
      close();
    } catch (Throwable closeFailure) {
      if (closeFailure != primary) {
        primary.addSuppressed(closeFailure);
      }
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

  synchronized java.sql.PreparedStatement take(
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

  synchronized boolean give(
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
  private boolean initialized;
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

  static final class ReadTurn {
    Connection idle;
    boolean ended;
    io.netty.util.concurrent.GenericFutureListener<io.netty.util.concurrent.Future<Object>>
        listener;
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

      turn = existingReaderTurn(executor);
      if (turn != null && turn.idle != null) {
        physical = turn.idle;
        turn.idle = null;
        checkedOut.add(physical);
      }
    }
    if (physical != null) {
      return new DatabaseLease(this, turn, physical).connection;
    }

    physical = DriverManager.getConnection(jdbcUrl, connectOptions);
    if (readOnlySnapshot) {
      verifyReadOnly(physical);
    }

    synchronized (this) {
      if (closed) {
        closePhysical(physical);
        throw new SQLException("Database is closed");
      }
      turn = readerTurn(executor);
      checkedOut.add(physical);
    }
    return new DatabaseLease(this, turn, physical).connection;
  }

  private ReadTurn existingReaderTurn(io.netty.util.concurrent.EventExecutor executor) {
    if (executor == null || !executor.inEventLoop() || executor.isShuttingDown()) {
      return null;
    }
    return turns.get(executor);
  }

  private static void verifyReadOnly(Connection physical) throws SQLException {
    try {
      if (!physical.isReadOnly()) {
        throw new SQLException("Expected SQLite read-only mode");
      }
      try (Statement statement = physical.createStatement()) {
        statement.execute("PRAGMA query_only = ON");
        statement.execute("PRAGMA trusted_schema = OFF");
        verifyReadOnlyPragma(statement, "query_only", 1);
        verifyReadOnlyPragma(statement, "trusted_schema", 0);
      }
    } catch (Throwable failure) {
      closeQuietly(physical, failure);
      throw failure;
    }
  }

  private static void verifyReadOnlyPragma(Statement statement, String pragma, int expected)
      throws SQLException {
    try (ResultSet rows = statement.executeQuery("PRAGMA " + pragma)) {
      if (!rows.next() || rows.getInt(1) != expected) {
        throw new SQLException("Expected SQLite PRAGMA " + pragma + " = " + expected);
      }
    }
  }

  private static void closeQuietly(Connection inputConnection, Throwable primary) {
    try {
      inputConnection.close();
    } catch (Throwable closeFailure) {
      if (closeFailure != primary) {
        primary.addSuppressed(closeFailure);
      }
    }
  }

  // Called under the database lock; termination removes this loop's cached connection.
  private ReadTurn readerTurn(io.netty.util.concurrent.EventExecutor executor) {
    if (executor == null || !executor.inEventLoop() || executor.isShuttingDown()) {
      return null;
    }
    var known = turns.get(executor);
    if (known != null) {
      return known;
    }
    var installed = new ReadTurn();
    installed.listener = ignored -> finishTurn(executor, installed);
    turns.put(executor, installed);
    try {
      executor.terminationFuture().addListener(installed.listener);
      return installed;
    } catch (RuntimeException stopped) {
      turns.remove(executor, installed);
      installed.listener = null;
      log.debug("Event loop closed before its SQLite reader cache was installed", stopped);
      return null;
    }
  }

  private synchronized void finishTurn(
      io.netty.util.concurrent.EventExecutor executor, ReadTurn turn) {
    turns.remove(executor, turn);
    turn.ended = true;
    turn.listener = null;
    if (turn.idle != null) {
      closePhysical(turn.idle);
      turn.idle = null;
    }
  }

  synchronized void release(ReadTurn turn, Connection inputConnection, boolean reusable)
      throws SQLException {
    checkedOut.remove(inputConnection);
    boolean parked = false;
    Throwable primary = null;
    try {
      if (turn != null
          && reusable
          && !closed
          && !turn.ended
          && turn.idle == null
          && !inputConnection.isClosed()) {
        turn.idle = inputConnection;
        parked = true;
      }
    } catch (Throwable failure) {
      primary = failure;
      throw failure;
    } finally {
      if (!parked) {
        closePhysicalAfterFailure(inputConnection, primary);
      }
    }
  }

  private void closePhysicalAfterFailure(Connection inputConnection, Throwable primary) {
    if (primary == null) {
      closePhysical(inputConnection);
      return;
    }
    try {
      closePhysical(inputConnection);
    } catch (Throwable closeFailure) {
      if (closeFailure != primary) {
        primary.addSuppressed(closeFailure);
      }
    }
  }

  private static void closeCachedStatement(java.sql.PreparedStatement statement) {
    try {
      statement.close();
    } catch (SQLException failure) {
      log.debug("Closing cached statement", failure);
    }
  }

  private void closePhysical(Connection inputConnection) {
    // SQLite also finalizes statements on connection close. Explicitly release cache references
    // even on errors.
    var map = prepared.remove(inputConnection);
    if (map != null) {
      map.values().forEach(Database::closeCachedStatement);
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
    for (var entry : turns.entrySet()) {
      ReadTurn currentTurn = entry.getValue();
      currentTurn.ended = true;
      unbindTerminationListener(entry.getKey(), currentTurn);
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
    if (!prepared.isEmpty()) {
      for (Connection orphan : List.copyOf(prepared.keySet())) {
        closePhysical(orphan);
      }
      prepared.clear();
    }
    if (!readOnlySnapshot && initialized) {
      checkpoint();
    }
  }

  private static void unbindTerminationListener(
      io.netty.util.concurrent.EventExecutor executor, ReadTurn turn) {
    var listener = turn.listener;
    if (listener == null) {
      return;
    }
    turn.listener = null;
    try {
      executor.terminationFuture().removeListener(listener);
    } catch (RuntimeException failure) {
      log.debug("Could not remove SQLite reader termination listener", failure);
    }
  }

  /** After Netty shutdown has drained our handles, request SQLite's own atomic WAL truncation. */
  private void checkpoint() {
    if (this.file == null || !Files.isRegularFile(this.file)) {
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

    applySchemaSql(text);
    serverSchemaApplied = true;
    log.info("schema \u5df2\u5e94\u7528");
  }

  void applySchemaSql(String text) {
    try (Connection connection = open();
        org.jfzr.feature.WriteTxn txn = new org.jfzr.feature.WriteTxn(connection)) {
      installSchema(connection, text);
      txn.commit();
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("\u5e94\u7528 schema \u5931\u8d25", sqlFailure);
    }
  }

  private static void installSchema(Connection connection, String text) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      for (String sql : splitStatements(text)) {
        statement.execute(sql);
      }

      // Fresh/minimal probe databases may not have imported SDB tables yet.
      var characterColumns = catalogColumns(connection, "game_character");
      if (!characterColumns.isEmpty() && !characterColumns.contains("delete_at")) {
        statement.execute("ALTER TABLE game_character ADD COLUMN delete_at TEXT");
      }
      ensureCatalogIndex(
          connection,
          "game_character",
          java.util.Set.of("name", "delete_at"),
          "CREATE UNIQUE INDEX IF NOT EXISTS idx_character_active_name"
              + " ON game_character(name) WHERE delete_at IS NULL");
      ensureCaseInsensitiveActiveCharacterNameIndex(connection);
      org.jfzr.data.sdb.SdbParentTables.repair(connection);
      installCatalogIndexes(connection, statement);
    }
  }

  private static void installCatalogIndexes(Connection connection, Statement statement)
      throws SQLException {
    // Fresh/minimal probe databases may not have imported SDB tables yet.
    ensureCatalogIndex(connection, "Npc",
        java.util.Set.of("id", "_parent_type", "row_id"),
        "CREATE INDEX IF NOT EXISTS idx_p22_npc_vital_identity ON Npc"
            + "(Id,CASE WHEN COALESCE(_parent_type,'')='' THEN 0 ELSE 1 END,row_id)");
    ensureCatalogIndex(
        connection,
        "ClassInfo",
        java.util.Set.of("classtype"),
        "CREATE INDEX IF NOT EXISTS idx_track4_class_type_numeric ON ClassInfo(CAST(ClassType AS"
            + " INTEGER))");
    ensureCatalogIndex(
        connection,
        "Sector",
        java.util.Set.of("_parent_table", "_parent_row_id", "id"),
        "CREATE INDEX IF NOT EXISTS idx_track4_sector_parent_id ON"
            + " Sector(_parent_table,_parent_row_id,Id)");
    ensureCatalogIndex(
        connection,
        "Projectile",
        java.util.Set.of("skillids", "id", "attackpowerrate"),
        "CREATE INDEX IF NOT EXISTS idx_p22_projectile_skill_rate ON"
            + " Projectile(SkillIds,Id,AttackPowerRate)"
            + " WHERE SkillIds IS NOT NULL AND AttackPowerRate IS NOT NULL");
    ensureCatalogIndex(
        connection,
        "Skill",
        java.util.Set.of("actionlistinfo_startactionid", "skilltype"),
        "CREATE INDEX IF NOT EXISTS idx_p22_skill_active_start ON"
            + " Skill(ActionListInfo_StartActionId) WHERE SkillType='ACTIVE'");
    ensureCatalogIndex(connection, "FixedNpc",
        java.util.Set.of("_parent_table", "_parent_row_id", "_ordinal", "row_id"),
        "CREATE INDEX IF NOT EXISTS idx_p22_fixednpc_numeric_parent ON FixedNpc"
            + "(_parent_table,CAST(_parent_row_id AS INTEGER),CAST(_ordinal AS INTEGER),row_id)");
    ensureCatalogIndex(connection, "FixedNpcByQuest",
        java.util.Set.of("_parent_table", "_parent_row_id", "_ordinal", "row_id"),
        "CREATE INDEX IF NOT EXISTS idx_p22_fixedquest_numeric_parent ON FixedNpcByQuest"
            + "(_parent_table,CAST(_parent_row_id AS INTEGER),CAST(_ordinal AS INTEGER),row_id)");
    // Both indexes are derived solely from immutable authored fields; no role data is read.
    var questColumns = catalogColumns(connection, "Quest");
    if (questColumns.contains("id")) {
      ensureQuestMembershipIndex(statement, questColumns, "StageIds", "idx_quest_stage_members");
      ensureQuestMembershipIndex(statement, questColumns,
          "AcceptCondition_PrecedingQuests", "idx_quest_prerequisite_members");
    }
  }

  private static void ensureCaseInsensitiveActiveCharacterNameIndex(Connection connection)
      throws SQLException {
    if (!catalogColumns(connection, "game_character").containsAll(java.util.Set.of("name", "delete_at"))) {
      return;
    }
    String conflictSql =
        "SELECT LOWER(name), COUNT(*) FROM game_character WHERE delete_at IS NULL "
            + "GROUP BY LOWER(name) HAVING COUNT(*) > 1 LIMIT 1";
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(conflictSql)) {
      if (rows.next()) {
        log.warn(
            "跳过创建 idx_character_active_name_nocase：检测到存量活跃角色大小写重名冲突"
                + " (sample='{}', count={})，增量冲突仍由应用层 LOWER(name) 查重拦截",
            rows.getString(1),
            rows.getInt(2));
        return;
      }
      statement.execute(
          "CREATE UNIQUE INDEX IF NOT EXISTS idx_character_active_name_nocase"
              + " ON game_character(LOWER(name)) WHERE delete_at IS NULL");
    }
  }

  private static void ensureCatalogIndex(
      Connection inputConnection, String fixedTable, java.util.Set<String> needed, String sql)
      throws SQLException {
    if (catalogColumns(inputConnection, fixedTable).containsAll(needed)) {
      try (Statement localStatement = inputConnection.createStatement()) {
        localStatement.execute(sql);
      }
    }
  }

  private static java.util.Set<String> catalogColumns(Connection inputConnection, String fixedTable)
      throws SQLException {
    var found = new java.util.HashSet<String>();
    // A partial test catalog may be a read-only view. Only real tables can be indexed.
    String sql = "SELECT lower(p.name) FROM sqlite_schema s, pragma_table_info(s.name) p"
        + " WHERE s.type='table' AND s.name=? COLLATE NOCASE";
    try (var query = inputConnection.prepareStatement(sql)) {
      query.setString(1, fixedTable);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          found.add(rows.getString(1));
        }
      }
    }
    return found;
  }

  private static void ensureQuestMembershipIndex(
      Statement statement, java.util.Set<String> columns, String field, String name) throws SQLException {
    if (columns.contains(field.toLowerCase(java.util.Locale.ROOT))) {
      statement.execute("CREATE INDEX IF NOT EXISTS " + name + " ON Quest(instr(" + field
          + ",'|')," + field + " COLLATE NOCASE,Id)");
    }
  }

  static List<String> splitStatements(String sql) {
    return SqlScript.statements(sql);
  }
}
