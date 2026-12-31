/* 【模块职责】维护 L024 特殊竞速角色状态的原子读写，支持内存缓存与独立 SQLite 持久化。
 * 【上游入口与下游输出】供 L024RoleMissionSnapshotBuilder 读取快照，供 L024TimeAttackExpiryScheduler 原子推进状态。
 * 【线程模型与不变量】按 characterId 在 ConcurrentHashMap.compute 内串行更新，SQLite 仅建独立 l024 表不改存量表。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更记录字段或建表语句后运行 L024TimeAttackLifecycleTest 验证持久化往返。
 */

package org.jfzr.expansion.l024;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import org.jfzr.data.Database;

/** Thread-safe per-character store for L024 special time attack mission lifecycle state. */
public final class L024SpecialTimeAttackStore_PR1065 {
  /** Lifecycle status for one character's current special time attack slot. */
  public enum Status {
    IDLE,
    ACTIVE,
    COMPLETED,
    REWARDED,
    EXPIRED
  }

  /** Immutable snapshot of a character's special time attack mission state. */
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

  private static final String CREATE_TABLE_SQL = """
      CREATE TABLE IF NOT EXISTS l024_special_time_attack_state (
        character_id INTEGER PRIMARY KEY,
        business_day_cst TEXT NOT NULL,
        time_attack_id TEXT NOT NULL,
        spent_fatigue INTEGER NOT NULL DEFAULT 0,
        is_complete INTEGER NOT NULL DEFAULT 0,
        is_reward INTEGER NOT NULL DEFAULT 0,
        status TEXT NOT NULL,
        started_at_ms INTEGER NOT NULL DEFAULT 0,
        end_time_ms INTEGER NOT NULL DEFAULT 0,
        completed_time_ms INTEGER NOT NULL DEFAULT 0,
        tier_depth INTEGER NOT NULL DEFAULT 0,
        visited_rule_ids TEXT NOT NULL DEFAULT ''
      )
      """;

  private static final String SELECT_ONE_SQL = """
      SELECT business_day_cst, time_attack_id, spent_fatigue, is_complete, is_reward,
             status, started_at_ms, end_time_ms, completed_time_ms, tier_depth, visited_rule_ids
      FROM l024_special_time_attack_state
      WHERE character_id = ?
      """;

  private static final String UPSERT_SQL = """
      INSERT INTO l024_special_time_attack_state (
        character_id, business_day_cst, time_attack_id, spent_fatigue, is_complete, is_reward,
        status, started_at_ms, end_time_ms, completed_time_ms, tier_depth, visited_rule_ids
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(character_id) DO UPDATE SET
        business_day_cst = excluded.business_day_cst,
        time_attack_id = excluded.time_attack_id,
        spent_fatigue = excluded.spent_fatigue,
        is_complete = excluded.is_complete,
        is_reward = excluded.is_reward,
        status = excluded.status,
        started_at_ms = excluded.started_at_ms,
        end_time_ms = excluded.end_time_ms,
        completed_time_ms = excluded.completed_time_ms,
        tier_depth = excluded.tier_depth,
        visited_rule_ids = excluded.visited_rule_ids
      """;

  private static final String DELETE_SQL =
      "DELETE FROM l024_special_time_attack_state WHERE character_id = ?";

  private final ConcurrentHashMap<Integer, MissionRecord> cache = new ConcurrentHashMap<>();
  private final Database database;

  private L024SpecialTimeAttackStore_PR1065(Database database) {
    this.database = database;
    if (database != null) {
      ensureSchema(database);
    }
  }

  /** Creates a pure in-memory store suitable for unit tests or online state caching. */
  public static L024SpecialTimeAttackStore_PR1065 inMemory() {
    return new L024SpecialTimeAttackStore_PR1065(null);
  }

  /** Creates a store backed by an isolated SQLite table in the given Database. */
  public static L024SpecialTimeAttackStore_PR1065 sqlite(Database database) {
    Objects.requireNonNull(database, "database must not be null");
    return new L024SpecialTimeAttackStore_PR1065(database);
  }

  /** Finds a character's current mission record, loading from SQLite on cache miss. */
  public Optional<MissionRecord> find(int characterId) {
    requireCharacterId(characterId);
    MissionRecord cached = cache.get(characterId);
    if (cached != null) {
      return Optional.of(cached);
    }
    if (database == null) {
      return Optional.empty();
    }
    MissionRecord loaded = loadFromDb(characterId);
    if (loaded != null) {
      cache.putIfAbsent(characterId, loaded);
    }
    return Optional.ofNullable(cache.get(characterId));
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
          MissionRecord current = existing != null ? existing : loadFromDb(key);
          MissionRecord updated = updater.apply(current);
          if (updated != null && !updated.equals(current)) {
            persistIfBacked(updated);
          }
          return updated;
        });
  }

  /** Removes a character's record from cache and SQLite backing store. */
  public void remove(int characterId) {
    requireCharacterId(characterId);
    cache.compute(
        characterId,
        (key, existing) -> {
          deleteFromDbIfBacked(key);
          return null;
        });
  }

  private void ensureSchema(Database db) {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(CREATE_TABLE_SQL);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to initialize l024_special_time_attack_state", failure);
    }
  }

  private MissionRecord loadFromDb(int characterId) {
    if (database == null) {
      return null;
    }
    try (Connection conn = database.open();
        PreparedStatement ps = conn.prepareStatement(SELECT_ONE_SQL)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? mapRow(characterId, rs) : null;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException(
          "Failed to load l024 mission record for character " + characterId, failure);
    }
  }

  private void persistIfBacked(MissionRecord record) {
    if (database == null) {
      return;
    }
    try (Connection conn = database.open();
        PreparedStatement ps = conn.prepareStatement(UPSERT_SQL)) {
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
      ps.executeUpdate();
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
        PreparedStatement ps = conn.prepareStatement(DELETE_SQL)) {
      ps.setInt(1, characterId);
      ps.executeUpdate();
    } catch (SQLException failure) {
      throw new IllegalStateException(
          "Failed to delete l024 mission record for character " + characterId, failure);
    }
  }

  private static MissionRecord mapRow(int characterId, ResultSet rs) throws SQLException {
    String rawVisited = rs.getString(11);
    List<String> visited =
        rawVisited == null || rawVisited.isBlank()
            ? List.of()
            : Arrays.asList(rawVisited.split(","));
    return new MissionRecord(
        characterId,
        rs.getString(1),
        rs.getString(2),
        rs.getInt(3),
        rs.getInt(4) != 0,
        rs.getInt(5) != 0,
        Status.valueOf(rs.getString(6)),
        rs.getLong(7),
        rs.getLong(8),
        rs.getLong(9),
        rs.getInt(10),
        visited);
  }

  private static void requireCharacterId(int characterId) {
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
  }
}
