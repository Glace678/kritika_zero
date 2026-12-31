// 【模块职责】提供银行事务的一次性建表守卫、WAL 只读快照通道与 SQLITE_BUSY 有界抖动退避重试器。
// 【上游入口与下游输出】供 BankService、EconomyTransaction 及红队压测套件调用；直接驱动 Database SQLite 连接。
// 【线程模型与不变量】无跨 I/O 的 Java 锁；只读通道固定 BEGIN DEFERRED 不升级写锁；非 BUSY 异常立即抛出不吞错。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动退避参数、DDL 或只读查询后，运行 L079_BankTxnReadWriteGuardTest 与 InventoryBankTransferRaceTest。

package org.jfzr.redteam.guards;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.Database;
import org.jfzr.economy.BankService;
import org.jfzr.economy.BankService.BankItem;
import org.jfzr.economy.BankService.BankState;

/**
 * 零冲突 WAL 只读与 SQLITE_BUSY 退避防线胶囊（L079）。
 *
 * <p>1) 一次性 Schema 守卫消除热路径重复 4 条 CREATE TABLE IF NOT EXISTS DDL；
 * 2) WAL 只读快照通道使用 BEGIN DEFERRED 避免只读翻页/初始化阻塞在写锁上；
 * 3) 统一 SQLITE_BUSY 退避重试器对错误码 5/6 与锁冲突文案执行有界抖动退避。
 */
public final class L079_BankTxnReadWriteGuard {
  public static final int DEFAULT_MAX_ATTEMPTS = 25;
  private static final long BASE_BACKOFF_MS = 20L;
  private static final long MAX_BACKOFF_MS = 200L;

  private static final ConcurrentHashMap<String, Boolean> INITIALIZED_SCHEMAS =
      new ConcurrentHashMap<>();

  @FunctionalInterface
  public interface SqlRead<T> {
    T run(Connection connection) throws Exception;
  }

  @FunctionalInterface
  public interface SqlWork<T> {
    T run(Connection connection) throws Exception;
  }

  @FunctionalInterface
  public interface BusyCallable<T> {
    T call() throws Exception;
  }

  private L079_BankTxnReadWriteGuard() {}

  public static String schemaCacheKey(Database db) {
    Objects.requireNonNull(db, "Database must not be null");
    Path file = db.file();
    if (file != null) {
      return file.toAbsolutePath().normalize().toString();
    }
    return "db@" + System.identityHashCode(db);
  }

  public static boolean isSchemaInitialized(Database db) {
    return Boolean.TRUE.equals(INITIALIZED_SCHEMAS.get(schemaCacheKey(db)));
  }

  public static void resetSchemaCache(Database db) {
    INITIALIZED_SCHEMAS.remove(schemaCacheKey(db));
  }

  /**
   * 一次性 Schema 守卫：以 Database 规范路径为键缓存建表状态，仅首次初始化进入写事务执行 4 条 DDL。
   *
   * @return 若本次实际执行了建表 DDL 返回 true，命中缓存返回 false
   */
  public static boolean ensureBankSchemaOnce(Database db) throws Exception {
    String key = schemaCacheKey(db);
    if (Boolean.TRUE.equals(INITIALIZED_SCHEMAS.get(key))) {
      return false;
    }
    runImmediateWithRetry(
        db,
        connection -> {
          executeBankSchemaDdl(connection);
          return null;
        });
    return INITIALIZED_SCHEMAS.putIfAbsent(key, Boolean.TRUE) == null;
  }

  /** WAL 只读快照通道：使用 BEGIN DEFERRED，不升级写锁，不触发 BEGIN IMMEDIATE。 */
  public static <T> T readSnapshot(Database db, SqlRead<T> reader) throws Exception {
    Objects.requireNonNull(db, "Database must not be null");
    Objects.requireNonNull(reader, "SqlRead must not be null");
    try (Connection connection = db.open();
        Statement tx = connection.createStatement()) {
      tx.execute("BEGIN DEFERRED");
      return commitOrRollbackRead(connection, tx, reader);
    }
  }

  /** 通过 WAL 只读快照读取银行账户状态；表或行不存在时返回默认空态（capacity=48, gold=0）。 */
  public static BankState readBankStateSnapshot(Database db, long characterId, int category)
      throws Exception {
    return readSnapshot(db, connection -> queryBankStateOrDefault(connection, characterId, category));
  }

  /** 通过 WAL 只读快照读取银行分页物品；无记录或未建表时返回空列表，不获取写锁。 */
  public static List<BankItem> readPageSnapshot(
      Database db, long characterId, int category, int page) throws Exception {
    validatePage(page);
    return readSnapshot(
        db,
        connection -> {
          long owner = resolveOwnerKey(connection, characterId, category);
          if (!tableExists(connection, "p8_bank_item")) {
            return List.of();
          }
          return queryPageItems(connection, owner, category, page);
        });
  }

  /**
   * 仅在账号行尚不存在时一次性降级写入；已存在账号行时走纯 WAL 只读快照，零写锁。
   */
  public static BankState initializeOnce(Database db, long characterId, int category)
      throws Exception {
    BankState existing =
        readSnapshot(db, connection -> queryExistingBankState(connection, characterId, category));
    if (existing != null) {
      return existing;
    }
    ensureBankSchemaOnce(db);
    return runImmediateWithRetry(
        db,
        connection -> {
          long owner = resolveOwnerKey(connection, characterId, category);
          insertAccountIfAbsent(connection, owner, category);
          BankState loaded = queryExistingBankState(connection, characterId, category);
          if (loaded == null) {
            throw new SQLException("Bank account initialization did not persist");
          }
          return loaded;
        });
  }

  /** 统一 SQLITE_BUSY 退避重试器（默认 25 次，20ms~200ms 有界递增抖动退避）。 */
  public static <T> T runImmediateWithRetry(Database db, SqlWork<T> work) throws Exception {
    return runImmediateWithRetry(db, work, DEFAULT_MAX_ATTEMPTS);
  }

  /** 统一 SQLITE_BUSY 退避重试器，非 BUSY 异常立即抛出不吞错。 */
  public static <T> T runImmediateWithRetry(Database db, SqlWork<T> work, int maxAttempts)
      throws Exception {
    Objects.requireNonNull(db, "Database must not be null");
    Objects.requireNonNull(work, "SqlWork must not be null");
    if (maxAttempts < 1) {
      throw new IllegalArgumentException("maxAttempts must be >= 1");
    }
    return retryOnBusy(() -> runImmediateOnce(db, work), maxAttempts);
  }

  /** 通用 SQLITE_BUSY 退避重试包装器，可用于包裹存量写入口（如 BankService/InventoryActionDao）。 */
  public static <T> T retryOnBusy(BusyCallable<T> action, int maxAttempts) throws Exception {
    Objects.requireNonNull(action, "BusyCallable must not be null");
    if (maxAttempts < 1) {
      throw new IllegalArgumentException("maxAttempts must be >= 1");
    }
    for (int attempt = 1; ; attempt++) {
      try {
        return action.call();
      } catch (Exception failure) {
        if (!isBusy(failure) || attempt >= maxAttempts) {
          throw failure;
        }
        pauseWithJitter(attempt);
      }
    }
  }

  /** 判定异常及其根因链是否属于 SQLITE_BUSY / SQLITE_LOCKED（错误码 5/6 或锁冲突文案）。 */
  public static boolean isBusy(Throwable error) {
    Throwable current = error;
    int depth = 0;
    while (current != null && depth < 16) {
      if (isBusyNode(current)) {
        return true;
      }
      current = current.getCause();
      depth++;
    }
    return false;
  }

  private static boolean isBusyNode(Throwable node) {
    if (node instanceof SQLException sqlEx) {
      int code = sqlEx.getErrorCode();
      if (code == 5 || code == 6) {
        return true;
      }
    }
    String message = node.getMessage();
    if (message == null) {
      return false;
    }
    return message.contains("SQLITE_BUSY")
        || message.contains("SQLITE_LOCKED")
        || message.contains("database is locked")
        || message.contains("database table is locked");
  }

  static long computeBackoffMillis(int attempt) {
    long linear = Math.min(MAX_BACKOFF_MS, BASE_BACKOFF_MS * Math.max(1, attempt));
    long jitterBound = Math.max(1L, linear / 4L);
    long jitter = ThreadLocalRandom.current().nextLong(0L, jitterBound + 1L);
    return Math.min(MAX_BACKOFF_MS, linear + jitter);
  }

  private static void pauseWithJitter(int attempt) {
    try {
      Thread.sleep(computeBackoffMillis(attempt));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while backing off SQLITE_BUSY", interrupted);
    }
  }

  private static <T> T runImmediateOnce(Database db, SqlWork<T> work) throws Exception {
    try (Connection connection = db.open();
        Statement tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      return commitOrRollbackWrite(connection, tx, work);
    }
  }

  private static <T> T commitOrRollbackWrite(Connection connection, Statement tx, SqlWork<T> work)
      throws Exception {
    try {
      T result = work.run(connection);
      tx.execute("COMMIT");
      return result;
    } catch (Exception | Error original) {
      rollbackQuietly(tx, original);
      throw original;
    }
  }

  private static <T> T commitOrRollbackRead(Connection connection, Statement tx, SqlRead<T> reader)
      throws Exception {
    try {
      T result = reader.run(connection);
      tx.execute("COMMIT");
      return result;
    } catch (Exception | Error original) {
      rollbackQuietly(tx, original);
      throw original;
    }
  }

  private static void rollbackQuietly(Statement tx, Throwable original) {
    try {
      tx.execute("ROLLBACK");
    } catch (SQLException rollbackError) {
      original.addSuppressed(rollbackError);
    }
  }

  private static void validatePage(int page) {
    if (page < 0 || page >= BankService.MAX_CAPACITY / BankService.SLOTS_PER_PAGE) {
      throw new IllegalArgumentException("Invalid bank page");
    }
  }

  private static long resolveOwnerKey(Connection connection, long characterId, int category)
      throws SQLException {
    if (category < 0 || category > 4) {
      throw new IllegalArgumentException("Invalid BankCategory: " + category);
    }
    if (category == 0) {
      return characterId;
    }
    String sql = "SELECT account_id FROM game_character WHERE id=? AND delete_at IS NULL";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown character");
        }
        return rows.getLong(1);
      }
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static BankState queryBankStateOrDefault(
      Connection connection, long characterId, int category) throws SQLException {
    BankState existing = queryExistingBankState(connection, characterId, category);
    if (existing != null) {
      return existing;
    }
    return new BankState(category, 0L, BankService.DEFAULT_CAPACITY, 0);
  }

  private static BankState queryExistingBankState(
      Connection connection, long characterId, int category) throws SQLException {
    long owner = resolveOwnerKey(connection, characterId, category);
    if (!tableExists(connection, "p8_bank_account")) {
      return null;
    }
    boolean hasItems = tableExists(connection, "p8_bank_item");
    String sql =
        hasItems
            ? "SELECT a.gold, a.capacity, (SELECT COUNT(*) FROM p8_bank_item i "
                + "WHERE i.owner_id=a.owner_id AND i.category=a.category) "
                + "FROM p8_bank_account a WHERE a.owner_id=? AND a.category=?"
            : "SELECT a.gold, a.capacity, 0 FROM p8_bank_account a "
                + "WHERE a.owner_id=? AND a.category=?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setInt(2, category);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new BankState(category, rows.getLong(1), rows.getInt(2), rows.getInt(3));
      }
    }
  }

  private static List<BankItem> queryPageItems(
      Connection connection, long ownerId, int category, int page) throws SQLException {
    String sql =
        "SELECT id,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice "
            + "FROM p8_bank_item WHERE owner_id=? AND category=? AND page=? ORDER BY slot";
    var out = new ArrayList<BankItem>();
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, ownerId);
      query.setInt(2, category);
      query.setInt(3, page);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          out.add(readBankItemRow(rows));
        }
      }
    }
    return List.copyOf(out);
  }

  private static BankItem readBankItemRow(ResultSet rows) throws SQLException {
    return new BankItem(
        rows.getLong(1),
        rows.getInt(2),
        rows.getInt(3),
        rows.getLong(4),
        rows.getString(5),
        rows.getInt(6),
        rows.getInt(7),
        rows.getString(8),
        rows.getDouble(9),
        rows.getString(10));
  }

  private static void insertAccountIfAbsent(Connection connection, long ownerId, int category)
      throws SQLException {
    String sql =
        "INSERT INTO p8_bank_account(owner_id,category,gold,capacity) VALUES(?,?,0,?) "
            + "ON CONFLICT(owner_id,category) DO NOTHING";
    try (PreparedStatement insert = connection.prepareStatement(sql)) {
      insert.setLong(1, ownerId);
      insert.setInt(2, category);
      insert.setInt(3, BankService.DEFAULT_CAPACITY);
      insert.executeUpdate();
    }
  }

  private static void executeBankSchemaDdl(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p8_bank_account (
              owner_id INTEGER NOT NULL,
              category INTEGER NOT NULL,
              gold INTEGER NOT NULL DEFAULT 0 CHECK(gold >= 0),
              capacity INTEGER NOT NULL DEFAULT 48 CHECK(capacity BETWEEN 48 AND 288),
              PRIMARY KEY (owner_id, category)
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p8_bank_item (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              owner_id INTEGER NOT NULL,
              category INTEGER NOT NULL,
              page INTEGER NOT NULL CHECK(page >= 0 AND page < 6),
              slot INTEGER NOT NULL CHECK(slot >= 0 AND slot < 48),
              item_row_id INTEGER NOT NULL,
              item_id TEXT NOT NULL,
              stack_count INTEGER NOT NULL CHECK(stack_count > 0),
              enhance_level INTEGER NOT NULL DEFAULT 0,
              grade TEXT NOT NULL DEFAULT '',
              durability REAL NOT NULL DEFAULT 0,
              option_choice TEXT NOT NULL DEFAULT '',
              UNIQUE (owner_id, category, page, slot)
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p8_bank_item_status (
              bank_item_id INTEGER NOT NULL REFERENCES p8_bank_item(id) ON DELETE CASCADE,
              kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),
              status_key TEXT NOT NULL,
              value REAL NOT NULL,
              source TEXT NOT NULL,
              PRIMARY KEY (bank_item_id, kind, status_key)
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p8_bank_item_ext_attr (
              bank_item_id INTEGER NOT NULL REFERENCES p8_bank_item(id) ON DELETE CASCADE,
              attr_table TEXT NOT NULL,
              row_seq INTEGER NOT NULL,
              payload_json TEXT NOT NULL,
              PRIMARY KEY (bank_item_id, attr_table, row_seq)
          )
          """);
    }
  }
}
