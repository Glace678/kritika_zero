package org.jfzr.data;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import org.jfzr.balance.SoloBalance;
import org.jfzr.concurrency.SessionLifecycleRegistry;
import org.jfzr.concurrency.SqliteWalEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * SQLite database gateway with WAL read-write separation, single-writer serialized
 * statement reuse, Group-Commit write batching, and deterministic lifecycle attachments.
 */
public final class Database implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(Database.class);

  private final Path file;
  private final SqliteWalEngine engine;
  private final SessionLifecycleRegistry<Database> attachments = new SessionLifecycleRegistry<>();
  private final SoloBalance solo;

  public Database(String dbPath) {
    this(Path.of(Objects.requireNonNull(dbPath, "dbPath")), SoloBalance.VANILLA);
  }

  public Database(String dbPath, SoloBalance rules) {
    this(Path.of(Objects.requireNonNull(dbPath, "dbPath")), rules);
  }

  public Database(Path dbFile) {
    this(dbFile, SoloBalance.VANILLA);
  }

  public Database(Path dbFile, boolean soloEnabled) {
    this(dbFile, soloEnabled ? SoloBalance.from(new Properties()) : SoloBalance.VANILLA);
  }

  public Database(Path dbFile, SoloBalance rules) {
    Objects.requireNonNull(dbFile, "dbFile");
    this.solo = Objects.requireNonNull(rules, "rules");
    this.file = dbFile.toAbsolutePath().normalize();
    try {
      Path parent = this.file.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
    } catch (IOException ex) {
      throw new IllegalStateException("打开数据库失败: " + dbFile, ex);
    }
    this.engine = new SqliteWalEngine(this.file);
    log.info("SQLite 就绪: {}", this.file);
  }

  public SoloBalance solo() { return this.solo; }
  public Path file() { return this.file; }
  public Path path() { return this.file; }
  public String url() { return this.engine.url(); }
  public long statementCacheHits() { return this.engine.statementCacheHits(); }
  public int[] openLeaseCounts() { return this.engine.openLeaseCounts(); }

  public Connection open() throws SQLException {
    return this.engine.openRouting();
  }

  public Connection connection() throws SQLException {
    return this.open();
  }

  public Connection openReadOnly() throws SQLException {
    return this.engine.openReadOnly();
  }

  public <T> T withReadOnly(SqliteWalEngine.SqlFunction<Connection, T> task) {
    return this.engine.withReadOnly(task);
  }

  public <T> T withWriteTxn(SqliteWalEngine.SqlFunction<Connection, T> task) {
    return this.engine.withWriteTxn(task);
  }

  public CompletableFuture<Void> enqueueWrite(SqliteWalEngine.SqlWriteTask task) {
    return this.engine.enqueueWrite(task);
  }

  public void flushWrites(Duration timeout) {
    this.engine.flushWrites(timeout);
  }

  public <T> T attachment(Object key, Function<Database, T> factory) {
    return this.attachments.getOrCreate(key, this, factory);
  }

  public <T> T getAttachment(Object key) {
    return this.attachments.get(key);
  }

  public void putAttachment(Object key, Object value) {
    this.attachments.put(key, value);
  }

  public Object removeAttachment(Object key) {
    return this.attachments.remove(key);
  }

  public int attachmentCount() {
    return this.attachments.size();
  }

  public void init() {
    applySchema();
  }

  public void applySchema() {
    String schemaSql;
    try (InputStream in = Database.class.getResourceAsStream("/schema.sql")) {
      if (in == null) {
        throw new IllegalStateException("classpath 上找不到 schema.sql");
      }
      schemaSql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (Exception ex) {
      throw new IllegalStateException("读取 schema.sql 失败", ex);
    }

    this.engine.withWriteTxn(
        conn -> {
          try (Statement stmt = conn.createStatement()) {
            for (String sql : splitStatements(schemaSql)) {
              stmt.execute(sql);
            }
          }
          ensureCatalogIndex(
              conn,
              "ClassInfo",
              Set.of("ClassType"),
              "CREATE INDEX IF NOT EXISTS idx_track4_class_type_numeric ON ClassInfo(CAST(ClassType AS INTEGER))");
          ensureCatalogIndex(
              conn,
              "Sector",
              Set.of("_parent_table", "_parent_row_id", "Id"),
              "CREATE INDEX IF NOT EXISTS idx_track4_sector_parent_id ON Sector(_parent_table,_parent_row_id,Id)");
          return null;
        });
    log.info("schema 已应用");
  }

  private static void ensureCatalogIndex(
      Connection conn, String fixedTable, Set<String> needed, String sql) throws SQLException {
    Set<String> found = new HashSet<>();
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + fixedTable + ")")) {
      while (rs.next()) {
        found.add(rs.getString("name"));
      }
    }
    if (found.containsAll(needed)) {
      try (Statement stmt = conn.createStatement()) {
        stmt.execute(sql);
      }
    }
  }

  static List<String> splitStatements(String sqlText) {
    List<String> statements = new ArrayList<>();
    StringBuilder current = new StringBuilder();
    for (String rawLine : sqlText.split("\\R")) {
      String line = rawLine;
      int commentPos = rawLine.indexOf("--");
      if (commentPos >= 0) {
        line = rawLine.substring(0, commentPos);
      }
      if (!line.isBlank()) {
        current.append(line).append('\n');
        if (line.indexOf(';') >= 0) {
          statements.add(current.toString().trim());
          current.setLength(0);
        }
      }
    }
    if (!current.toString().isBlank()) {
      statements.add(current.toString().trim());
    }
    return statements;
  }

  @Override
  public void close() {
    try {
      this.attachments.close(this);
    } finally {
      this.engine.close();
    }
  }
}
