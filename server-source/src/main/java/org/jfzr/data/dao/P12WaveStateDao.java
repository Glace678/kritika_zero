/*
 * 【模块职责】持久化 P12 功能状态、请求幂等键和命中审计。
 * 【上游入口与下游输出】EventRequests 与 P12 各服务调用 runAtomic/对应 CRUD，加工 p12 系列表。
 * 【线程模型与不变量】可委托 SQLite WAL 批引擎或使用单库 WriteTxn，批读取与 flush 维持可见性。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用合成库验证原子回滚和重放，状态更新不能代替战斗结算证明。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

/**
 * Isolated SQLite WAL persistence DAO for Phase 12 Waves 1-5 business state.
 *
 * <p>Supports optional {@link SqliteWriteBatchEngine} single-writer batching for atomic WAL commits
 * and falls back cleanly to standalone transactional {@link Database} connections. All tables are
 * created idempotently via {@code CREATE TABLE IF NOT EXISTS} without altering stock save schemas.
 */
public final class P12WaveStateDao {
  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS p12_wave_audit_log ("
        + "character_id INTEGER NOT NULL,"
        + "wave INTEGER NOT NULL,"
        + "system_name TEXT NOT NULL,"
        + "c2s_opcode INTEGER NOT NULL,"
        + "s2c_opcode INTEGER NOT NULL,"
        + "hit_count INTEGER NOT NULL DEFAULT 1,"
        + "last_body_bytes INTEGER NOT NULL DEFAULT 0,"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, c2s_opcode))",
    "CREATE TABLE IF NOT EXISTS p12_player_preferences ("
        + "character_id INTEGER NOT NULL,"
        + "pref_key TEXT NOT NULL,"
        + "pref_value TEXT NOT NULL,"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, pref_key))",
    "CREATE TABLE IF NOT EXISTS p12_friend_relation ("
        + "character_id INTEGER NOT NULL,"
        + "target_name TEXT NOT NULL,"
        + "relation_type TEXT NOT NULL,"
        + "memo TEXT NOT NULL DEFAULT '',"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, target_name))",
    "CREATE TABLE IF NOT EXISTS p12_cash_exchange_order ("
        + "order_id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "character_id INTEGER NOT NULL,"
        + "gold_amount INTEGER NOT NULL CHECK(gold_amount >= 0),"
        + "exchange_rate REAL NOT NULL DEFAULT 1.0,"
        + "status TEXT NOT NULL,"
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS p12_idempotency_ledger ("
        + "character_id INTEGER NOT NULL,"
        + "idem_key TEXT NOT NULL,"
        + "operation TEXT NOT NULL,"
        + "result_code INTEGER NOT NULL DEFAULT 0,"
        + "created_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, idem_key))",
    "CREATE TABLE IF NOT EXISTS p12_betting_ticket ("
        + "ticket_id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "character_id INTEGER NOT NULL,"
        + "round_id INTEGER NOT NULL,"
        + "option_id INTEGER NOT NULL,"
        + "stake INTEGER NOT NULL CHECK(stake > 0),"
        + "status TEXT NOT NULL,"
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS p12_lucky_numbers ("
        + "ticket_id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "character_id INTEGER NOT NULL,"
        + "round_id INTEGER NOT NULL,"
        + "numbers_csv TEXT NOT NULL,"
        + "status TEXT NOT NULL,"
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS p12_trade_escrow ("
        + "trade_id TEXT PRIMARY KEY,"
        + "initiator_id INTEGER NOT NULL,"
        + "partner_id INTEGER NOT NULL,"
        + "gold_a INTEGER NOT NULL CHECK(gold_a >= 0),"
        + "gold_b INTEGER NOT NULL CHECK(gold_b >= 0),"
        + "items_a TEXT NOT NULL DEFAULT '',"
        + "items_b TEXT NOT NULL DEFAULT '',"
        + "state TEXT NOT NULL,"
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS p12_guild_competition ("
        + "character_id INTEGER NOT NULL,"
        + "mode TEXT NOT NULL,"
        + "score INTEGER NOT NULL DEFAULT 0,"
        + "stage_cleared INTEGER NOT NULL DEFAULT 0,"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, mode))",
    "CREATE TABLE IF NOT EXISTS p12_pvp_match ("
        + "character_id INTEGER PRIMARY KEY,"
        + "mode TEXT NOT NULL,"
        + "rating INTEGER NOT NULL DEFAULT 1000,"
        + "wins INTEGER NOT NULL DEFAULT 0,"
        + "losses INTEGER NOT NULL DEFAULT 0,"
        + "room_state TEXT NOT NULL,"
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS p12_autobattle_session ("
        + "character_id INTEGER PRIMARY KEY,"
        + "stage_id TEXT NOT NULL,"
        + "status TEXT NOT NULL,"
        + "clear_count INTEGER NOT NULL DEFAULT 0,"
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS p12_event_progress ("
        + "character_id INTEGER NOT NULL,"
        + "event_key TEXT NOT NULL,"
        + "progress_value INTEGER NOT NULL DEFAULT 0,"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, event_key))",
    "CREATE TABLE IF NOT EXISTS p12_cashshop_entitlement ("
        + "character_id INTEGER NOT NULL,"
        + "product_key TEXT NOT NULL,"
        + "quantity INTEGER NOT NULL DEFAULT 1,"
        + "expires_at INTEGER NOT NULL DEFAULT 0,"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, product_key))",
    "CREATE TABLE IF NOT EXISTS p12_party_roster ("
        + "party_id TEXT PRIMARY KEY,"
        + "leader_id INTEGER NOT NULL,"
        + "members_csv TEXT NOT NULL DEFAULT '',"
        + "mode TEXT NOT NULL DEFAULT 'PARTY',"
        + "minigame_score INTEGER NOT NULL DEFAULT 0,"
        + "state TEXT NOT NULL DEFAULT 'OPEN',"
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS p12_progression_state ("
        + "character_id INTEGER NOT NULL,"
        + "state_key TEXT NOT NULL,"
        + "state_value TEXT NOT NULL DEFAULT '',"
        + "level_value INTEGER NOT NULL DEFAULT 0,"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, state_key))"
  };

  private static final Set<Database> INITIALIZED_DATABASES =
      Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
  private final Database database;
  private final SqliteWriteBatchEngine batchEngine;

  public P12WaveStateDao(Database inputDatabase) {
    this(inputDatabase, null);
  }

  public P12WaveStateDao(Database inputDatabase, SqliteWriteBatchEngine inputBatchEngine) {
    this.database = inputDatabase;
    this.batchEngine = inputBatchEngine;
  }

  public Database database() {
    return this.database;
  }

  public boolean usesBatchEngine() {
    return this.batchEngine != null;
  }

  /** Row projection for CashExchange orders matched/cancelled atomically. */
  public record CashExchangeOrderRow(
      long orderId, int sellerCharacterId, long goldAmount, float exchangeRate) {}

  /** Business rejection exception that triggers SQLite savepoint/tx rollback without WAL error. */
  public static final class BusinessRejectionException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public BusinessRejectionException(String message) {
      super(message);
    }
  }

  @FunctionalInterface
  public interface SqlWriteWork<T> {
    T execute(Connection connection) throws SQLException;
  }

  /**
   * Executes a multi-statement mutation atomically inside a single SQLite write transaction.
   * Under {@link SqliteWriteBatchEngine}, runs inside the single-writer {@code SAVEPOINT}; under
   * standalone {@link Database}, acquires an explicit {@link WriteTxn} ({@code BEGIN IMMEDIATE}).
   * Schema DDL is committed prior to entering the rollbackable transaction so a business rejection
   * can never roll back {@code CREATE TABLE} while leaving {@code INITIALIZED_DATABASES} marked.
   */
  public <T> T runAtomic(boolean immediate, SqlWriteWork<T> work) {
    ensureSchemaCommitted();
    if (this.batchEngine != null) {
      try {
        return this.batchEngine.write(immediate, work::execute);
      } catch (BusinessRejectionException rejected) {
        throw rejected;
      } catch (Exception failure) {
        if (failure.getCause() instanceof BusinessRejectionException rejected) {
          throw rejected;
        }
        throw new IllegalStateException("P12 atomic WAL write failed", failure);
      }
    }
    try (Connection connection = this.database.open();
        WriteTxn transaction = new WriteTxn(connection)) {
      T result = work.execute(connection);
      transaction.commit();
      return result;
    } catch (BusinessRejectionException rejected) {
      throw rejected;
    } catch (SQLException failure) {
      throw new IllegalStateException("P12 atomic SQLite write failed", failure);
    }
  }

  private void ensureSchemaCommitted() {
    if (INITIALIZED_DATABASES.contains(this.database)) {
      return;
    }
    runWrite(true, connection -> null);
  }

  /** Waits until all previously queued asynchronous WAL audit writes are committed. */
  public void flush() {
    if (this.batchEngine != null) {
      try {
        this.batchEngine.write(true, connection -> null);
      } catch (Exception failure) {
        throw new IllegalStateException("P12 WAL flush failed", failure);
      }
    }
  }

  private <T> T runRead(SqlWriteWork<T> work) {
    if (this.batchEngine != null) {
      if (!INITIALIZED_DATABASES.contains(this.database)) {
        runWrite(true, connection -> null);
      }
      try {
        return this.batchEngine.read(work::execute);
      } catch (Exception failure) {
        throw new IllegalStateException("P12 WAL batch read failed", failure);
      }
    }
    try (Connection connection = this.database.open()) {
      ensureSchemaOnce(connection);
      return work.execute(connection);
    } catch (SQLException failure) {
      throw new IllegalStateException("P12 SQLite read failed", failure);
    }
  }

  private <T> T runWrite(boolean immediate, SqlWriteWork<T> work) {
    if (this.batchEngine != null) {
      try {
        return this.batchEngine.write(
            immediate,
            connection -> {
              ensureSchemaOnce(connection);
              return work.execute(connection);
            });
      } catch (Exception failure) {
        throw new IllegalStateException("P12 WAL batch write failed", failure);
      }
    }
    try (Connection connection = this.database.open()) {
      ensureSchemaOnce(connection);
      return work.execute(connection);
    } catch (SQLException failure) {
      throw new IllegalStateException("P12 SQLite write failed", failure);
    }
  }

  private void runWriteAsync(SqlWriteWork<Void> work) {
    if (this.batchEngine != null) {
      CompletableFuture<Void> queued =
          this.batchEngine.submit(
              false,
              connection -> {
                ensureSchemaOnce(connection);
                return work.execute(connection);
              });
      queued.exceptionally(ignored -> null);
      return;
    }
    runWrite(false, work);
  }

  private void ensureSchemaOnce(Connection connection) throws SQLException {
    if (INITIALIZED_DATABASES.contains(this.database)) {
      return;
    }
    synchronized (this.database) {
      if (INITIALIZED_DATABASES.contains(this.database)) {
        return;
      }
      ensureSchema(connection);
      INITIALIZED_DATABASES.add(this.database);
    }
  }

  public void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        statement.execute(ddl);
      }
    }
  }

  public void recordHit(
      int characterId,
      int wave,
      String systemName,
      int c2sOpcode,
      int s2cOpcode,
      int bodyBytes) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_wave_audit_log "
            + "(character_id, wave, system_name, c2s_opcode, s2c_opcode,"
            + " hit_count, last_body_bytes, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, 1, ?, ?) "
            + "ON CONFLICT(character_id, c2s_opcode) DO UPDATE SET "
            + "hit_count = hit_count + 1, last_body_bytes = excluded.last_body_bytes, "
            + "updated_at = excluded.updated_at";
    runWriteAsync(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setInt(2, wave);
            statement.setString(3, systemName);
            statement.setInt(4, c2sOpcode);
            statement.setInt(5, s2cOpcode);
            statement.setInt(6, bodyBytes);
            statement.setLong(7, nowMillis);
            statement.executeUpdate();
          }
          return null;
        });
  }

  public void putPreference(int characterId, String prefKey, String prefValue) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_player_preferences (character_id, pref_key, pref_value, updated_at) "
            + "VALUES (?, ?, ?, ?) "
            + "ON CONFLICT(character_id, pref_key) DO UPDATE SET "
            + "pref_value = excluded.pref_value, updated_at = excluded.updated_at";
    runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, prefKey);
            statement.setString(3, prefValue);
            statement.setLong(4, nowMillis);
            statement.executeUpdate();
          }
          return null;
        });
  }

  public String getPreference(int characterId, String prefKey, String fallback) {
    String selectSql =
        "SELECT pref_value FROM p12_player_preferences WHERE character_id = ? AND pref_key = ?";
    return runRead(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, prefKey);
            try (ResultSet rows = statement.executeQuery()) {
              return rows.next() ? rows.getString(1) : fallback;
            }
          }
        });
  }

  public int grantEntitlement(
      int characterId, String productKey, int quantityDelta, long expiresAt) {
    long nowMillis = System.currentTimeMillis();
    int safeDelta = Math.max(1, quantityDelta);
    String upsertSql =
        "INSERT INTO p12_cashshop_entitlement "
            + "(character_id, product_key, quantity, expires_at, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, product_key) DO UPDATE SET "
            + "quantity = quantity + excluded.quantity, "
            + "expires_at = MAX(expires_at, excluded.expires_at), "
            + "updated_at = excluded.updated_at";
    String selectSql =
        "SELECT quantity FROM p12_cashshop_entitlement WHERE character_id = ? AND product_key = ?";
    return runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, productKey);
            statement.setInt(3, safeDelta);
            statement.setLong(4, Math.max(0L, expiresAt));
            statement.setLong(5, nowMillis);
            statement.executeUpdate();
          }
          try (PreparedStatement query = connection.prepareStatement(selectSql)) {
            query.setInt(1, characterId);
            query.setString(2, productKey);
            try (ResultSet rows = query.executeQuery()) {
              return rows.next() ? rows.getInt(1) : safeDelta;
            }
          }
        });
  }

  public void upsertPartyRoster(
      String partyId,
      int leaderId,
      String membersCsv,
      String mode,
      int minigameScore,
      String state) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_party_roster "
            + "(party_id, leader_id, members_csv, mode, minigame_score, state, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(party_id) DO UPDATE SET "
            + "leader_id = excluded.leader_id, members_csv = excluded.members_csv, "
            + "mode = excluded.mode, minigame_score = excluded.minigame_score, "
            + "state = excluded.state, updated_at = excluded.updated_at";
    runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setString(1, partyId);
            statement.setInt(2, leaderId);
            statement.setString(3, membersCsv);
            statement.setString(4, mode);
            statement.setInt(5, minigameScore);
            statement.setString(6, state);
            statement.setLong(7, nowMillis);
            statement.executeUpdate();
          }
          return null;
        });
  }

  public void upsertProgressionState(
      int characterId, String stateKey, String stateValue, int levelValue) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value = excluded.state_value, level_value = excluded.level_value, "
            + "updated_at = excluded.updated_at";
    runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, stateKey);
            statement.setString(3, stateValue == null ? "" : stateValue);
            statement.setInt(4, levelValue);
            statement.setLong(5, nowMillis);
            statement.executeUpdate();
          }
          return null;
        });
  }

  public int incrementProgressionLevel(
      int characterId, String stateKey, String stateValue, int delta) {
    long nowMillis = System.currentTimeMillis();
    String safeValue = stateValue == null ? "" : stateValue;
    String upsertSql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value = excluded.state_value, "
            + "level_value = level_value + excluded.level_value, "
            + "updated_at = excluded.updated_at";
    String selectSql =
        "SELECT level_value FROM p12_progression_state WHERE character_id = ? AND state_key = ?";
    return runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, stateKey);
            statement.setString(3, safeValue);
            statement.setInt(4, delta);
            statement.setLong(5, nowMillis);
            statement.executeUpdate();
          }
          try (PreparedStatement query = connection.prepareStatement(selectSql)) {
            query.setInt(1, characterId);
            query.setString(2, stateKey);
            try (ResultSet rows = query.executeQuery()) {
              return rows.next() ? rows.getInt(1) : delta;
            }
          }
        });
  }

  public int loadProgressionLevel(int characterId, String stateKey, int fallback) {
    String selectSql =
        "SELECT level_value FROM p12_progression_state WHERE character_id = ? AND state_key = ?";
    return runRead(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, stateKey);
            try (ResultSet rows = statement.executeQuery()) {
              return rows.next() ? rows.getInt(1) : fallback;
            }
          }
        });
  }

  public String loadProgressionValue(int characterId, String stateKey, String fallback) {
    String selectSql =
        "SELECT state_value FROM p12_progression_state WHERE character_id = ? AND state_key = ?";
    return runRead(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, stateKey);
            try (ResultSet rows = statement.executeQuery()) {
              return rows.next() ? rows.getString(1) : fallback;
            }
          }
        });
  }

  public double[] loadCashExchangeSummary(int characterId, boolean allCharacters) {
    String selectSql =
        allCharacters
            ? "SELECT COUNT(*), COALESCE(SUM(gold_amount), 0), COALESCE(MIN(exchange_rate), 1.0), "
                + "COALESCE(MAX(exchange_rate), 1.0), COALESCE(AVG(exchange_rate), 1.0) "
                + "FROM p12_cash_exchange_order WHERE status = 'LISTED'"
            : "SELECT COUNT(*), COALESCE(SUM(gold_amount), 0), COALESCE(MIN(exchange_rate), 1.0), "
                + "COALESCE(MAX(exchange_rate), 1.0), COALESCE(AVG(exchange_rate), 1.0) "
                + "FROM p12_cash_exchange_order WHERE character_id = ? AND status = 'LISTED'";
    return runRead(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            if (!allCharacters) {
              statement.setInt(1, characterId);
            }
            try (ResultSet rows = statement.executeQuery()) {
              if (rows.next()) {
                return new double[] {
                  rows.getDouble(1),
                  rows.getDouble(2),
                  rows.getDouble(3),
                  rows.getDouble(4),
                  rows.getDouble(5)
                };
              }
            }
          }
          return new double[] {0.0, 0.0, 1.0, 1.0, 1.0};
        });
  }

  public int loadEventProgress(int characterId, String eventKey) {
    String selectSql =
        "SELECT progress_value FROM p12_event_progress WHERE character_id = ? AND event_key = ?";
    return runRead(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, eventKey);
            try (ResultSet rows = statement.executeQuery()) {
              return rows.next() ? rows.getInt(1) : 0;
            }
          }
        });
  }

  public int[] loadPvpStats(int characterId) {
    String selectSql =
        "SELECT rating, wins, losses FROM p12_pvp_match WHERE character_id = ?";
    return runRead(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            statement.setInt(1, characterId);
            try (ResultSet rows = statement.executeQuery()) {
              if (rows.next()) {
                return new int[] {rows.getInt(1), rows.getInt(2), rows.getInt(3)};
              }
            }
          }
          return new int[] {1200, 0, 0};
        });
  }

  public String loadTradeEscrowState(String tradeId) {
    String selectSql = "SELECT state FROM p12_trade_escrow WHERE trade_id = ?";
    return runRead(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            statement.setString(1, tradeId);
            try (ResultSet rows = statement.executeQuery()) {
              return rows.next() ? rows.getString(1) : "";
            }
          }
        });
  }

  /** Atomically claims an idempotency key; returns true only on the first call for that key. */
  public boolean claimIdempotencyKey(int characterId, String idemKey, String operation) {
    long nowMillis = System.currentTimeMillis();
    String insertSql =
        "INSERT OR IGNORE INTO p12_idempotency_ledger "
            + "(character_id, idem_key, operation, result_code, created_at) VALUES (?, ?, ?, 0, ?)";
    return runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(insertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, idemKey);
            statement.setString(3, operation);
            statement.setLong(4, nowMillis);
            return statement.executeUpdate() == 1;
          }
        });
  }

  public long insertCashExchangeOrder(int characterId, long goldAmount, float rate, String status) {
    long safeGold = Math.max(0L, goldAmount);
    long nowMillis = System.currentTimeMillis();
    String insertSql =
        "INSERT INTO p12_cash_exchange_order "
            + "(character_id, gold_amount, exchange_rate, status, updated_at) "
            + "VALUES (?, ?, ?, ?, ?)";
    return runWrite(
        true,
        connection -> {
          try (PreparedStatement statement =
              connection.prepareStatement(insertSql, Statement.RETURN_GENERATED_KEYS)) {
            statement.setInt(1, characterId);
            statement.setLong(2, safeGold);
            statement.setFloat(3, rate);
            statement.setString(4, status);
            statement.setLong(5, nowMillis);
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
              return keys.next() ? keys.getLong(1) : 0L;
            }
          }
        });
  }

  public boolean updateCashExchangeStatus(long orderId, int characterId, String newStatus) {
    long nowMillis = System.currentTimeMillis();
    String updateSql =
        "UPDATE p12_cash_exchange_order SET status = ?, updated_at = ? "
            + "WHERE order_id = ? AND character_id = ?";
    return runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(updateSql)) {
            statement.setString(1, newStatus);
            statement.setLong(2, nowMillis);
            statement.setLong(3, orderId);
            statement.setInt(4, characterId);
            return statement.executeUpdate() > 0;
          }
        });
  }

  /**
   * Atomically transitions a LISTED exchange order to MATCHED regardless of buyer characterId.
   *
   * @return {@code 1} if matched, {@code -1} if the order exists but is no longer LISTED, or
   *     {@code 0} if no row exists with {@code orderId}.
   */
  public int tryMatchExistingCashExchangeOrder(long orderId) {
    long nowMillis = System.currentTimeMillis();
    String statusSql = "SELECT status FROM p12_cash_exchange_order WHERE order_id = ?";
    String updateSql =
        "UPDATE p12_cash_exchange_order SET status = 'MATCHED', updated_at = ? "
            + "WHERE order_id = ? AND status = 'LISTED'";
    return runAtomic(
        true,
        connection -> {
          String status = null;
          try (PreparedStatement query = connection.prepareStatement(statusSql)) {
            query.setLong(1, orderId);
            try (ResultSet rows = query.executeQuery()) {
              if (rows.next()) {
                status = rows.getString(1);
              }
            }
          }
          if (status == null) {
            return 0;
          }
          if (!"LISTED".equals(status)) {
            return -1;
          }
          try (PreparedStatement update = connection.prepareStatement(updateSql)) {
            update.setLong(1, nowMillis);
            update.setLong(2, orderId);
            return update.executeUpdate() == 1 ? 1 : -1;
          }
        });
  }

  /** Atomically transitions a LISTED exchange order to MATCHED regardless of buyer characterId. */
  public CashExchangeOrderRow matchCashExchangeOrder(long orderId) {
    long nowMillis = System.currentTimeMillis();
    String selectSql =
        "SELECT order_id, character_id, gold_amount, exchange_rate "
            + "FROM p12_cash_exchange_order WHERE order_id = ? AND status = 'LISTED'";
    String updateSql =
        "UPDATE p12_cash_exchange_order SET status = 'MATCHED', updated_at = ? "
            + "WHERE order_id = ? AND status = 'LISTED'";
    return runAtomic(
        true,
        connection -> {
          CashExchangeOrderRow orderRow = null;
          try (PreparedStatement query = connection.prepareStatement(selectSql)) {
            query.setLong(1, orderId);
            try (ResultSet rows = query.executeQuery()) {
              if (rows.next()) {
                orderRow =
                    new CashExchangeOrderRow(
                        rows.getLong(1), rows.getInt(2), rows.getLong(3), rows.getFloat(4));
              }
            }
          }
          if (orderRow == null) {
            return null;
          }
          try (PreparedStatement update = connection.prepareStatement(updateSql)) {
            update.setLong(1, nowMillis);
            update.setLong(2, orderId);
            return update.executeUpdate() == 1 ? orderRow : null;
          }
        });
  }

  public long insertBettingTicket(int characterId, int roundId, int optionId, long stake) {
    if (stake <= 0L) {
      throw new IllegalArgumentException("Betting stake must be positive");
    }
    long nowMillis = System.currentTimeMillis();
    String insertSql =
        "INSERT INTO p12_betting_ticket "
            + "(character_id, round_id, option_id, stake, status, updated_at) "
            + "VALUES (?, ?, ?, ?, 'PLACED', ?)";
    return runWrite(
        true,
        connection -> {
          try (PreparedStatement statement =
              connection.prepareStatement(insertSql, Statement.RETURN_GENERATED_KEYS)) {
            statement.setInt(1, characterId);
            statement.setInt(2, roundId);
            statement.setInt(3, optionId);
            statement.setLong(4, stake);
            statement.setLong(5, nowMillis);
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
              return keys.next() ? keys.getLong(1) : 0L;
            }
          }
        });
  }

  public long insertLuckyNumbers(int characterId, int roundId, String numbersCsv) {
    long nowMillis = System.currentTimeMillis();
    String insertSql =
        "INSERT INTO p12_lucky_numbers "
            + "(character_id, round_id, numbers_csv, status, updated_at) "
            + "VALUES (?, ?, ?, 'PICKED', ?)";
    return runWrite(
        true,
        connection -> {
          try (PreparedStatement statement =
              connection.prepareStatement(insertSql, Statement.RETURN_GENERATED_KEYS)) {
            statement.setInt(1, characterId);
            statement.setInt(2, roundId);
            statement.setString(3, numbersCsv);
            statement.setLong(4, nowMillis);
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
              return keys.next() ? keys.getLong(1) : 0L;
            }
          }
        });
  }

  public void upsertTradeEscrow(
      String tradeId,
      int initiatorId,
      int partnerId,
      long goldA,
      long goldB,
      String itemsA,
      String itemsB,
      String state) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_trade_escrow "
            + "(trade_id, initiator_id, partner_id, gold_a, gold_b, items_a, items_b, state, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(trade_id) DO UPDATE SET "
            + "partner_id = excluded.partner_id, "
            + "gold_a = excluded.gold_a, gold_b = excluded.gold_b, "
            + "items_a = excluded.items_a, items_b = excluded.items_b, "
            + "state = excluded.state, updated_at = excluded.updated_at";
    runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setString(1, tradeId);
            statement.setInt(2, initiatorId);
            statement.setInt(3, partnerId);
            statement.setLong(4, Math.max(0L, goldA));
            statement.setLong(5, Math.max(0L, goldB));
            statement.setString(6, itemsA);
            statement.setString(7, itemsB);
            statement.setString(8, state);
            statement.setLong(9, nowMillis);
            statement.executeUpdate();
          }
          return null;
        });
  }

  public void upsertGuildCompetition(int characterId, String mode, int score, int stageCleared) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_guild_competition (character_id, mode, score, stage_cleared, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, mode) DO UPDATE SET "
            + "score = excluded.score, stage_cleared = excluded.stage_cleared, "
            + "updated_at = excluded.updated_at";
    runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, mode);
            statement.setInt(3, score);
            statement.setInt(4, stageCleared);
            statement.setLong(5, nowMillis);
            statement.executeUpdate();
          }
          return null;
        });
  }

  public void upsertPvpMatch(
      int characterId, String mode, int rating, int wins, int losses, String roomState) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_pvp_match (character_id, mode, rating, wins, losses, room_state, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id) DO UPDATE SET "
            + "mode = excluded.mode, rating = excluded.rating, wins = excluded.wins, "
            + "losses = excluded.losses, room_state = excluded.room_state, "
            + "updated_at = excluded.updated_at";
    runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, mode);
            statement.setInt(3, rating);
            statement.setInt(4, wins);
            statement.setInt(5, losses);
            statement.setString(6, roomState);
            statement.setLong(7, nowMillis);
            statement.executeUpdate();
          }
          return null;
        });
  }

  public void upsertAutoBattle(int characterId, String stageId, String status, int clearCount) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_autobattle_session (character_id, stage_id, status, clear_count, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id) DO UPDATE SET "
            + "stage_id = excluded.stage_id, status = excluded.status, "
            + "clear_count = excluded.clear_count, updated_at = excluded.updated_at";
    runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, stageId);
            statement.setString(3, status);
            statement.setInt(4, clearCount);
            statement.setLong(5, nowMillis);
            statement.executeUpdate();
          }
          return null;
        });
  }

  public int incrementEventProgress(int characterId, String eventKey, int delta) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_event_progress (character_id, event_key, progress_value, updated_at) "
            + "VALUES (?, ?, ?, ?) "
            + "ON CONFLICT(character_id, event_key) DO UPDATE SET "
            + "progress_value = progress_value + excluded.progress_value, "
            + "updated_at = excluded.updated_at";
    String selectSql =
        "SELECT progress_value FROM p12_event_progress WHERE character_id = ? AND event_key = ?";
    return runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, eventKey);
            statement.setInt(3, delta);
            statement.setLong(4, nowMillis);
            statement.executeUpdate();
          }
          try (PreparedStatement query = connection.prepareStatement(selectSql)) {
            query.setInt(1, characterId);
            query.setString(2, eventKey);
            try (ResultSet rows = query.executeQuery()) {
              return rows.next() ? rows.getInt(1) : delta;
            }
          }
        });
  }

  public void upsertFriendRelation(
      int characterId, String targetName, String relationType, String memo) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_friend_relation "
            + "(character_id, target_name, relation_type, memo, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, target_name) DO UPDATE SET "
            + "relation_type = excluded.relation_type, memo = excluded.memo, "
            + "updated_at = excluded.updated_at";
    runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, targetName);
            statement.setString(3, relationType);
            statement.setString(4, memo);
            statement.setLong(5, nowMillis);
            statement.executeUpdate();
          }
          return null;
        });
  }

  public void deleteFriendRelation(int characterId, String targetName) {
    String deleteSql =
        "DELETE FROM p12_friend_relation WHERE character_id = ? AND target_name = ?";
    runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(deleteSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, targetName);
            statement.executeUpdate();
          }
          return null;
        });
  }

  public Map<String, String> loadFriendRelations(int characterId) {
    String selectSql =
        "SELECT target_name, relation_type FROM p12_friend_relation "
            + "WHERE character_id = ? ORDER BY target_name";
    return runRead(
        connection -> {
          LinkedHashMap<String, String> relations = new LinkedHashMap<>();
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            statement.setInt(1, characterId);
            try (ResultSet rows = statement.executeQuery()) {
              while (rows.next()) {
                relations.put(rows.getString(1), rows.getString(2));
              }
            }
          }
          return relations;
        });
  }

  public int countHitsForWave(int characterId, int wave) {
    String countSql =
        "SELECT COUNT(*) FROM p12_wave_audit_log WHERE character_id = ? AND wave = ?";
    return runRead(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(countSql)) {
            statement.setInt(1, characterId);
            statement.setInt(2, wave);
            try (ResultSet rows = statement.executeQuery()) {
              return rows.next() ? rows.getInt(1) : 0;
            }
          }
        });
  }

  public int countTableRows(String tableName, int characterId) {
    String selectSql =
        switch (tableName) {
          case "p12_cash_exchange_order" ->
              "SELECT COUNT(*) FROM p12_cash_exchange_order WHERE character_id = ?";
          case "p12_betting_ticket" ->
              "SELECT COUNT(*) FROM p12_betting_ticket WHERE character_id = ?";
          case "p12_lucky_numbers" ->
              "SELECT COUNT(*) FROM p12_lucky_numbers WHERE character_id = ?";
          case "p12_trade_escrow" ->
              "SELECT COUNT(*) FROM p12_trade_escrow WHERE initiator_id = ? OR partner_id = ?";
          case "p12_guild_competition" ->
              "SELECT COUNT(*) FROM p12_guild_competition WHERE character_id = ?";
          case "p12_pvp_match" ->
              "SELECT COUNT(*) FROM p12_pvp_match WHERE character_id = ?";
          case "p12_autobattle_session" ->
              "SELECT COUNT(*) FROM p12_autobattle_session WHERE character_id = ?";
          case "p12_event_progress" ->
              "SELECT COUNT(*) FROM p12_event_progress WHERE character_id = ?";
          case "p12_cashshop_entitlement" ->
              "SELECT COUNT(*) FROM p12_cashshop_entitlement WHERE character_id = ?";
          case "p12_party_roster" ->
              "SELECT COUNT(*) FROM p12_party_roster WHERE leader_id = ?";
          case "p12_progression_state" ->
              "SELECT COUNT(*) FROM p12_progression_state WHERE character_id = ?";
          case "p12_idempotency_ledger" ->
              "SELECT COUNT(*) FROM p12_idempotency_ledger WHERE character_id = ?";
          default -> throw new IllegalArgumentException("Unsupported P12 table: " + tableName);
        };
    return runRead(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            statement.setInt(1, characterId);
            if ("p12_trade_escrow".equals(tableName)) {
              statement.setInt(2, characterId);
            }
            try (ResultSet rows = statement.executeQuery()) {
              return rows.next() ? rows.getInt(1) : 0;
            }
          }
        });
  }
}
