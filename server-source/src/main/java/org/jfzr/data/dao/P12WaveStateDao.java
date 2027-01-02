/* 【模块职责】持久化 P12 功能状态、请求幂等键和命中审计。
 * 【上游入口与下游输出】P12 各服务与 EventRequests.tutorial 调用 runAtomic/对应 CRUD，加工 p12 系列表。
 * 【线程模型与不变量】可委托 SQLite WAL 批引擎或使用单库 WriteTxn，批读取与 flush 维持可见性。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用合成库验证原子回滚和重放，状态更新不能代替战斗结算证明。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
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
  private static final org.slf4j.Logger log =
      org.slf4j.LoggerFactory.getLogger(P12WaveStateDao.class);
  private final WaveStateSchema schema;
  private final Database database;
  private final SqliteWriteBatchEngine batchEngine;

  public P12WaveStateDao(Database inputDatabase) {
    this(inputDatabase, null);
  }

  public P12WaveStateDao(Database inputDatabase, SqliteWriteBatchEngine inputBatchEngine) {
    this.database = inputDatabase;
    this.schema = WaveStateSchema.forDatabase(inputDatabase);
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
   * can never roll back {@code CREATE TABLE} while leaving the schema marked ready.
   */
  public <T> T runAtomic(boolean immediate, SqlWriteWork<T> work) {
    ensureSchemaCommitted();
    if (this.batchEngine != null) {
      return runBatchAtomic(immediate, work);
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

  private record LayoutWrite<T>(T result, long version) {}

  @FunctionalInterface
  private interface PrepareLayout {
    long check(Connection connection, long previous) throws SQLException;
  }

  /** A failed transaction publishes neither the new tables nor their SQLite schema version. */
  private <T> T runLayoutAtomic(WaveStateSchema.CommittedVersion layout,
      PrepareLayout prepare, SqlWriteWork<T> work) {
    LayoutWrite<T> committed = runAtomic(true, connection -> {
      long latest = prepare.check(connection, layout.cookie);
      return new LayoutWrite<>(work.execute(connection), latest);
    });
    layout.cookie = committed.version();
    return committed.result();
  }

  public <T> T runRaidAtomic(SqlWriteWork<T> work) {
    return runLayoutAtomic(schema.raidLayout, RaidTables::ensureCurrent, work);
  }

  public <T> T runPvpAtomic(SqlWriteWork<T> work) {
    return runLayoutAtomic(schema.pvpLayout,
        org.jfzr.pvp.PvpSchemaStore::ensureCurrent, work);
  }

  private <T> T runBatchAtomic(boolean immediate, SqlWriteWork<T> work) {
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

  /** Prepare once, outside the first player's reversible stage-clear transaction. */
  public void prepareMentorProgress() {
    ensureSchemaCommitted();
    schema.ensureMentorProgress(database, batchEngine);
  }

  private void ensureSchemaCommitted() {
    schema.ensure(database, batchEngine);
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

  public <T> T runRead(SqlWriteWork<T> work) {
    ensureSchemaCommitted();
    return readExisting(work);
  }

  /** Read current tables without a first-use schema write. The caller handles an absent feature. */
  public <T> T readExisting(SqlWriteWork<T> work) {
    if (this.batchEngine != null) {
      try {
        return this.batchEngine.read(work::execute);
      } catch (BusinessRejectionException rejected) {
        throw rejected;
      } catch (Exception failure) {
        if (failure.getCause() instanceof BusinessRejectionException rejected) {
          throw rejected;
        }
        throw new IllegalStateException("P12 WAL batch read failed", failure);
      }
    }
    try (Connection connection = this.database.open()) {
      return work.execute(connection);
    } catch (BusinessRejectionException rejected) {
      throw rejected;
    } catch (SQLException failure) {
      throw new IllegalStateException("P12 SQLite read failed", failure);
    }
  }

  <T> T runWrite(boolean immediate, SqlWriteWork<T> work) {
    ensureSchemaCommitted();
    if (this.batchEngine != null) {
      try {
        return this.batchEngine.write(immediate, work::execute);
      } catch (Exception failure) {
        throw new IllegalStateException("P12 WAL batch write failed", failure);
      }
    }
    try (Connection connection = this.database.open()) {
      return work.execute(connection);
    } catch (SQLException failure) {
      throw new IllegalStateException("P12 SQLite write failed", failure);
    }
  }

  private void runWriteAsync(SqlWriteWork<Void> work) {
    if (batchEngine == null) {
      runWrite(false, work);
      return;
    }
    ensureSchemaCommitted();
    batchEngine.submit(false, work::execute).whenComplete((unused, failure) -> {
      if (failure != null) {
        log.error("P12 audit write failed", failure);
      }
    });
  }

  public void ensureSchema(Connection connection) throws SQLException {
    WaveStateSchema.create(connection);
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
    WaveCharacterState.putPreference(this, characterId, prefKey, prefValue);
  }

  public String getPreference(int characterId, String prefKey, String fallback) {
    return WaveCharacterState.getPreference(this, characterId, prefKey, fallback);
  }

  public String getPreferenceReadOnly(int characterId, String prefKey, String fallback) {
    return WaveCharacterState.getPreferenceReadOnly(this, characterId, prefKey, fallback);
  }

  public int grantEntitlement(
      int characterId, String productKey, int quantityDelta, long expiresAt) {
    return WaveCharacterState.grantEntitlement(
        this, characterId, productKey, quantityDelta, expiresAt);
  }

  public void upsertPartyRoster(
      String partyId,
      int leaderId,
      String membersCsv,
      String mode,
      int minigameScore,
      String state) {
    WaveSocialState.upsertPartyRoster(
        this, partyId, leaderId, membersCsv, mode, minigameScore, state);
  }

  public void upsertProgressionState(
      int characterId, String stateKey, String stateValue, int levelValue) {
    WaveCharacterState.upsertProgressionState(this, characterId, stateKey, stateValue, levelValue);
  }

  public int incrementProgressionLevel(
      int characterId, String stateKey, String stateValue, int delta) {
    return WaveCharacterState.incrementProgressionLevel(
        this, characterId, stateKey, stateValue, delta);
  }

  public int loadProgressionLevel(int characterId, String stateKey, int fallback) {
    return WaveCharacterState.loadProgressionLevel(this, characterId, stateKey, fallback);
  }

  public String loadProgressionValue(int characterId, String stateKey, String fallback) {
    return WaveCharacterState.loadProgressionValue(this, characterId, stateKey, fallback);
  }

  public double[] loadCashExchangeSummary(int characterId, boolean allCharacters) {
    return WaveMarketOrders.loadCashExchangeSummary(this, characterId, allCharacters);
  }

  public int loadEventProgress(int characterId, String eventKey) {
    return WaveCharacterState.loadEventProgress(this, characterId, eventKey);
  }

  public int[] loadPvpStats(int characterId) {
    return WaveSocialState.loadPvpStats(this, characterId);
  }

  public String loadTradeEscrowState(String tradeId) {
    return WaveMarketOrders.loadTradeEscrowState(this, tradeId);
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
    return WaveMarketOrders.insertCashExchangeOrder(this, characterId, goldAmount, rate, status);
  }

  public boolean updateCashExchangeStatus(long orderId, int characterId, String newStatus) {
    return WaveMarketOrders.updateCashExchangeStatus(this, orderId, characterId, newStatus);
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
    upsertTradeEscrow(
        tradeId, initiatorId, partnerId, goldA, goldB, 0L, 0L, itemsA, itemsB, state);
  }

  public void upsertTradeEscrow(
      String tradeId,
      int initiatorId,
      int partnerId,
      long goldA,
      long goldB,
      long diaA,
      long diaB,
      String itemsA,
      String itemsB,
      String state) {
    WaveMarketOrders.upsertTradeEscrow(
        this, tradeId, initiatorId, partnerId, goldA, goldB, diaA, diaB, itemsA, itemsB, state);
  }

  public void upsertGuildCompetition(int characterId, String mode, int score, int stageCleared) {
    WaveSocialState.upsertGuildCompetition(this, characterId, mode, score, stageCleared);
  }

  public void setPvpRoomState(int characterId, String roomState) {
    WaveSocialState.setPvpRoomState(this, characterId, roomState);
  }

  public void upsertAutoBattle(int characterId, String stageId, String status, int clearCount) {
    WaveCharacterState.upsertAutoBattle(this, characterId, stageId, status, clearCount);
  }

  public int incrementEventProgress(int characterId, String eventKey, int delta) {
    return WaveCharacterState.incrementEventProgress(this, characterId, eventKey, delta);
  }

  public void upsertFriendRelation(
      int characterId, String targetName, String relationType, String memo) {
    WaveSocialState.upsertFriendRelation(this, characterId, targetName, relationType, memo);
  }

  public void deleteFriendRelation(int characterId, String targetName) {
    WaveSocialState.deleteFriendRelation(this, characterId, targetName);
  }

  public Map<String, String> loadFriendRelations(int characterId) {
    return WaveSocialState.loadFriendRelations(this, characterId);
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
