/* 【模块职责】统一管理独占表 l024_special_time_attack_state 的建表、事务 CAS 读写与角色状态快照缓存。
 * 【上游入口与下游输出】供 L024SpecialTimeAttackService、L024TimeAttackExpiryScheduler 与 L024RoleMissionSnapshotBuilder 共用。
 * 【线程模型与不变量】单一复合主键 (character_id, time_attack_id)；SQLite 模式以数据库为唯一事实源，领奖严格 CAS 防双领。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更列定义或查询排序后运行 L024SpecialTimeAttackTest 与 L024TimeAttackLifecycleTest。
 */

package org.jfzr.expansion.l024;

import static org.jfzr.expansion.l024.L024SpecialTimeAttackSql.CLAIM_REWARD_CAS_SQL;
import static org.jfzr.expansion.l024.L024SpecialTimeAttackSql.DELETE_BY_CHAR_SQL;
import static org.jfzr.expansion.l024.L024SpecialTimeAttackSql.INSERT_ROW_SQL;
import static org.jfzr.expansion.l024.L024SpecialTimeAttackSql.MARK_EXPIRED_SQL;
import static org.jfzr.expansion.l024.L024SpecialTimeAttackSql.SCHEMA_DDL;
import static org.jfzr.expansion.l024.L024SpecialTimeAttackSql.SELECT_LATEST_SQL;
import static org.jfzr.expansion.l024.L024SpecialTimeAttackSql.SELECT_ROW_SQL;
import static org.jfzr.expansion.l024.L024SpecialTimeAttackSql.UPDATE_PROGRESS_SQL;
import static org.jfzr.expansion.l024.L024SpecialTimeAttackSql.UPSERT_RECORD_SQL;
import static org.jfzr.expansion.l024.L024SpecialTimeAttackSql.mapRow;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.social.community.SocialBody;

/** Unified single-table SQLite & in-memory store for {@code l024_special_time_attack_state}. */
public final class L024SpecialTimeAttackStore {

  /** Lifecycle status for a character's special time attack slot. */
  public enum Status {
    IDLE,
    ACTIVE,
    COMPLETED,
    REWARDED,
    EXPIRED
  }

  /** Immutable lifecycle snapshot consumed by expiry scheduler and login snapshot builder. */
  public record MissionRecord(
      int characterId,
      String businessDayCst,
      String timeAttackId,
      int spentFatigue,
      boolean complete,
      boolean rewarded,
      Status status,
      long startedAtMs,
      long endTimeMs,
      long completedTimeMs,
      int tierDepth,
      List<String> visitedRuleIds) {
    public MissionRecord {
      if (characterId <= 0) {
        throw new IllegalArgumentException("characterId must be positive: " + characterId);
      }
      Objects.requireNonNull(businessDayCst, "businessDayCst must not be null");
      Objects.requireNonNull(timeAttackId, "timeAttackId must not be null");
      Objects.requireNonNull(status, "status must not be null");
      if (spentFatigue < 0) {
        throw new IllegalArgumentException("spentFatigue must be non-negative: " + spentFatigue);
      }
      if (tierDepth < 0) {
        throw new IllegalArgumentException("tierDepth must be non-negative: " + tierDepth);
      }
      visitedRuleIds = visitedRuleIds == null ? List.of() : List.copyOf(visitedRuleIds);
    }
  }

  /** Persisted row snapshot from {@code l024_special_time_attack_state} including CAS version. */
  public record TimeAttackRow(
      int characterId,
      String businessDayCst,
      String timeAttackId,
      int spentFatigue,
      boolean isComplete,
      boolean isReward,
      Status status,
      long startedTimeMs,
      long endTimeMs,
      long completedTimeMs,
      int tierDepth,
      List<String> visitedRuleIds,
      long version,
      boolean isExpired) {
    public TimeAttackRow {
      businessDayCst = businessDayCst == null ? "" : businessDayCst;
      timeAttackId = timeAttackId == null ? "" : timeAttackId;
      status = status == null ? Status.ACTIVE : status;
      visitedRuleIds = visitedRuleIds == null ? List.of() : List.copyOf(visitedRuleIds);
    }

    public MissionRecord toMissionRecord() {
      return new MissionRecord(
          characterId,
          businessDayCst,
          timeAttackId,
          spentFatigue,
          isComplete,
          isReward,
          status,
          startedTimeMs,
          endTimeMs,
          completedTimeMs,
          tierDepth,
          visitedRuleIds);
    }
  }

  private static final WeakHashMap<Database, SchemaGate> SCHEMA_GATES = new WeakHashMap<>();

  private static final class SchemaGate {
    private volatile boolean committed;

    void ensure(P12WaveStateDao stateDao) {
      if (committed) {
        return;
      }
      synchronized (this) {
        if (committed) {
          return;
        }
        stateDao.runAtomic(
            true,
            connection -> {
              ensureSchema(connection);
              L024ExplorationBuffGate.ensureSchema(connection);
              return null;
            });
        committed = true;
      }
    }

    void ensure(Database database) {
      if (committed) {
        return;
      }
      synchronized (this) {
        if (committed) {
          return;
        }
        try (Connection connection = database.open()) {
          ensureSchema(connection);
          L024ExplorationBuffGate.ensureSchema(connection);
        } catch (SQLException failure) {
          throw new IllegalStateException(
              "Failed to initialize l024_special_time_attack_state", failure);
        }
        committed = true;
      }
    }
  }

  private final ConcurrentHashMap<Integer, MissionRecord> cache = new ConcurrentHashMap<>();
  private final Database database;

  private L024SpecialTimeAttackStore(Database database) {
    this.database = database;
    if (database != null) {
      ensureSchemaCommitted(database);
    }
  }

  /** Creates a pure in-memory store suitable for unit tests. */
  public static L024SpecialTimeAttackStore inMemory() {
    return new L024SpecialTimeAttackStore(null);
  }

  /** Creates a store backed by the unified SQLite table in the given Database. */
  public static L024SpecialTimeAttackStore sqlite(Database database) {
    Objects.requireNonNull(database, "database must not be null");
    return new L024SpecialTimeAttackStore(database);
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(SCHEMA_DDL);
    }
  }

  public static void ensureSchemaCommitted(P12WaveStateDao stateDao) {
    SocialBody.require(stateDao != null && stateDao.database() != null, "missing state dao");
    schemaGateFor(stateDao.database()).ensure(stateDao);
  }

  public static void ensureSchemaCommitted(Database database) {
    Objects.requireNonNull(database, "database must not be null");
    schemaGateFor(database).ensure(database);
  }

  private static SchemaGate schemaGateFor(Database database) {
    synchronized (SCHEMA_GATES) {
      return SCHEMA_GATES.computeIfAbsent(database, ignored -> new SchemaGate());
    }
  }

  public static TimeAttackRow selectRow(
      Connection connection, int characterId, String timeAttackId) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(SELECT_ROW_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, timeAttackId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? mapRow(rows) : null;
      }
    }
  }

  public static TimeAttackRow selectLatestForCharacter(Connection connection, int characterId)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(SELECT_LATEST_SQL)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? mapRow(rows) : null;
      }
    }
  }

  public static TimeAttackRow insertMission(
      Connection connection,
      int characterId,
      String businessDayCst,
      String timeAttackId,
      long startedTimeMs,
      long endTimeMs,
      int tierDepth,
      List<String> visitedRuleIds)
      throws SQLException {
    List<String> safeVisited = visitedRuleIds == null ? List.of(timeAttackId) : List.copyOf(visitedRuleIds);
    try (PreparedStatement statement = connection.prepareStatement(INSERT_ROW_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, businessDayCst);
      statement.setString(3, timeAttackId);
      statement.setLong(4, startedTimeMs);
      statement.setLong(5, endTimeMs);
      statement.setInt(6, tierDepth);
      statement.setString(7, String.join(",", safeVisited));
      if (statement.executeUpdate() != 1) {
        throw new SQLException("Failed to insert l024_special_time_attack_state row");
      }
    }
    return new TimeAttackRow(
        characterId, businessDayCst, timeAttackId, 0, false, false, Status.ACTIVE,
        startedTimeMs, endTimeMs, 0L, tierDepth, safeVisited, 0L, false);
  }

  public static void upsertMission(Connection connection, MissionRecord record) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(UPSERT_RECORD_SQL)) {
      ps.setInt(1, record.characterId());
      ps.setString(2, record.businessDayCst());
      ps.setString(3, record.timeAttackId());
      ps.setInt(4, record.spentFatigue());
      ps.setInt(5, record.complete() ? 1 : 0);
      ps.setInt(6, record.rewarded() ? 1 : 0);
      ps.setString(7, record.status().name());
      ps.setLong(8, record.startedAtMs());
      ps.setLong(9, record.endTimeMs());
      ps.setLong(10, record.completedTimeMs());
      ps.setInt(11, record.tierDepth());
      ps.setString(12, String.join(",", record.visitedRuleIds()));
      ps.setInt(13, record.status() == Status.EXPIRED ? 1 : 0);
      ps.executeUpdate();
    }
  }

  public static boolean updateProgressCas(
      Connection connection,
      int characterId,
      String timeAttackId,
      int spentFatigue,
      boolean isComplete,
      long completedTimeMs,
      long expectedVersion)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(UPDATE_PROGRESS_SQL)) {
      statement.setInt(1, spentFatigue);
      statement.setInt(2, isComplete ? 1 : 0);
      statement.setString(3, isComplete ? Status.COMPLETED.name() : Status.ACTIVE.name());
      statement.setLong(4, completedTimeMs);
      statement.setInt(5, characterId);
      statement.setString(6, timeAttackId);
      statement.setLong(7, expectedVersion);
      return statement.executeUpdate() == 1;
    }
  }

  /** Atomic CAS transition from completed+unrewarded+unexpired to rewarded. */
  public static boolean markRewardClaimedCas(
      Connection connection,
      int characterId,
      String timeAttackId,
      long nowMs,
      long expectedVersion)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(CLAIM_REWARD_CAS_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, timeAttackId);
      statement.setLong(3, nowMs);
      statement.setLong(4, expectedVersion);
      return statement.executeUpdate() == 1;
    }
  }

  /** Liquidates an unrewarded mission row into expired state. */
  public static boolean markExpiredCas(
      Connection connection, int characterId, String timeAttackId, long expectedVersion)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(MARK_EXPIRED_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, timeAttackId);
      statement.setLong(3, expectedVersion);
      return statement.executeUpdate() == 1;
    }
  }

  static boolean canGrantStockItem(Connection connection, String itemId) throws SQLException {
    return L024SpecialTimeAttackSql.canGrantStockItem(connection, itemId);
  }

  /** Finds a character's latest mission record, reading directly from SQLite when backed. */
  public Optional<MissionRecord> find(int characterId) {
    requireCharacterId(characterId);
    if (database == null) {
      return Optional.ofNullable(cache.get(characterId));
    }
    MissionRecord loaded = loadLatestFromDb(characterId);
    if (loaded == null) {
      cache.remove(characterId);
      return Optional.empty();
    }
    cache.put(characterId, loaded);
    return Optional.of(loaded);
  }

  /** Returns a point-in-time snapshot of all cached records. */
  public List<MissionRecord> listCached() {
    return new ArrayList<>(cache.values());
  }

  /** Persists and caches the given mission record. */
  public void save(MissionRecord record) {
    Objects.requireNonNull(record, "record must not be null");
    cache.compute(
        record.characterId(),
        (ignored, previous) -> {
          persistIfBacked(record);
          return record;
        });
  }

  /** Atomically computes and persists a character's next state under per-key lock. */
  public MissionRecord updateAtomically(int characterId, UnaryOperator<MissionRecord> updater) {
    requireCharacterId(characterId);
    Objects.requireNonNull(updater, "updater must not be null");
    return cache.compute(
        characterId,
        (key, existing) -> {
          MissionRecord current = database != null ? loadLatestFromDb(key) : existing;
          MissionRecord updated = updater.apply(current);
          if (updated != null && !updated.equals(current)) {
            persistIfBacked(updated);
          }
          return updated;
        });
  }

  /** Removes a character's records from cache and SQLite backing store. */
  public void remove(int characterId) {
    requireCharacterId(characterId);
    cache.compute(
        characterId,
        (key, existing) -> {
          deleteFromDbIfBacked(key);
          return null;
        });
  }

  private MissionRecord loadLatestFromDb(int characterId) {
    if (database == null) {
      return null;
    }
    try (Connection conn = database.open()) {
      TimeAttackRow row = selectLatestForCharacter(conn, characterId);
      return row == null ? null : row.toMissionRecord();
    } catch (SQLException failure) {
      throw new IllegalStateException(
          "Failed to load l024 mission record for character " + characterId, failure);
    }
  }

  private void persistIfBacked(MissionRecord record) {
    if (database == null) {
      return;
    }
    try (Connection conn = database.open()) {
      upsertMission(conn, record);
    } catch (SQLException failure) {
      throw new IllegalStateException(
          "Failed to save l024 mission record for character " + record.characterId(), failure);
    }
  }

  private void deleteFromDbIfBacked(int characterId) {
    if (database == null) {
      return;
    }
    try (Connection conn = database.open();
        PreparedStatement ps = conn.prepareStatement(DELETE_BY_CHAR_SQL)) {
      ps.setInt(1, characterId);
      ps.executeUpdate();
    } catch (SQLException failure) {
      throw new IllegalStateException(
          "Failed to delete l024 mission record for character " + characterId, failure);
    }
  }

  private static void requireCharacterId(int characterId) {
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
  }
}
