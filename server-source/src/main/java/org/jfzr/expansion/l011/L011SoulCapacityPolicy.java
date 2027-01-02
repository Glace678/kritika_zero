// 【模块职责】确立灵魂仓库动态解锁容量唯一真相源（16 基础 + 每次扩容 8，上限 256）与分页/越界判定策略。
// 【上游入口与下游输出】由 L011SoulSlotStore 与后续总路由接线只读调用；读取 p12_progression_state 表。
// 【线程模型与不变量】无状态纯函数与只读查询；所有容量结果严格钳制在 [16, 256]，绝不跳过已解锁上限。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更优先级或分页口径后运行 L011SoulCapacityAndSlotTest 与 LoopG07CollectionSoulRegression。
package org.jfzr.expansion.l011;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;

public final class L011SoulCapacityPolicy {
  public static final int BASE_SOUL_CAPACITY = 16;
  public static final int EXPANSION_STEP = 8;
  public static final int MAX_SOUL_CAPACITY = 256;
  public static final int SLOTS_PER_PAGE = 16;

  public static final int STATUS_OK = 0;
  public static final int STATUS_REJECTED = 1;

  public static final String STATE_KEY_CAPACITY = "soul_capacity";
  public static final String STATE_KEY_CAPACITY_DELTA = "soul_capacity_delta";
  public static final String ENABLED_PROPERTY = "jfzr.l011.soul.enabled";
  public static final String PROGRESSION_TABLE = "p12_progression_state";

  private L011SoulCapacityPolicy() {}

  public static boolean isEnabled() {
    String raw = System.getProperty(ENABLED_PROPERTY);
    if (raw == null || raw.isBlank()) {
      return true;
    }
    return Boolean.parseBoolean(raw.trim());
  }

  public static int clampCapacity(long rawCapacity) {
    if (rawCapacity <= BASE_SOUL_CAPACITY) {
      return BASE_SOUL_CAPACITY;
    }
    if (rawCapacity >= MAX_SOUL_CAPACITY) {
      return MAX_SOUL_CAPACITY;
    }
    return (int) rawCapacity;
  }

  public static int resolveUnlockedCapacity(Database db, long characterId) throws SQLException {
    if (db == null || characterId <= 0) {
      throw new IllegalArgumentException("Invalid database or characterId");
    }
    try (Connection connection = db.open()) {
      return resolveUnlockedCapacity(connection, characterId);
    }
  }

  public static int resolveUnlockedCapacity(Connection connection, long characterId)
      throws SQLException {
    if (connection == null || characterId <= 0) {
      throw new IllegalArgumentException("Invalid connection or characterId");
    }
    if (!TradeModels.tableExists(connection, PROGRESSION_TABLE)) {
      return BASE_SOUL_CAPACITY;
    }
    Long directCapacity = readProgressionLevel(connection, characterId, STATE_KEY_CAPACITY);
    Long rawDelta = readProgressionLevel(connection, characterId, STATE_KEY_CAPACITY_DELTA);
    int explicitCandidate =
        (directCapacity != null && directCapacity > 0L)
            ? clampCapacity(directCapacity)
            : BASE_SOUL_CAPACITY;
    long effectiveDelta = (rawDelta != null && rawDelta > 0L) ? rawDelta : 0L;
    int deltaCandidate = clampCapacity(safeAddLong(BASE_SOUL_CAPACITY, effectiveDelta));
    return Math.max(explicitCandidate, deltaCandidate);
  }

  private static long safeAddLong(long left, long right) {
    if (right > 0L && left > Long.MAX_VALUE - right) {
      return Long.MAX_VALUE;
    }
    if (right < 0L && left < Long.MIN_VALUE - right) {
      return Long.MIN_VALUE;
    }
    return left + right;
  }

  public static boolean canWriteToSlot(int slotIndex, int unlockedCapacity) {
    int limit = clampCapacity(unlockedCapacity);
    return slotIndex >= 0 && slotIndex < limit;
  }

  public static boolean canAddSouls(int currentCount, int delta, int unlockedCapacity) {
    if (currentCount < 0 || delta <= 0) {
      return false;
    }
    int limit = clampCapacity(unlockedCapacity);
    return (long) currentCount + delta <= limit;
  }

  public static int pageOfSlot(int slotIndex) {
    if (slotIndex < 0) {
      return -1;
    }
    return slotIndex / SLOTS_PER_PAGE;
  }

  public static boolean isPageUnlocked(int pageIndex, int unlockedCapacity) {
    if (pageIndex < 0) {
      return false;
    }
    int limit = clampCapacity(unlockedCapacity);
    return (long) pageIndex * SLOTS_PER_PAGE < limit;
  }

  public static int unlockedPageCount(int unlockedCapacity) {
    int limit = clampCapacity(unlockedCapacity);
    return (limit + SLOTS_PER_PAGE - 1) / SLOTS_PER_PAGE;
  }

  private static Long readProgressionLevel(
      Connection connection, long characterId, String stateKey) throws SQLException {
    String sql =
        "SELECT level_value FROM p12_progression_state WHERE character_id = ? AND state_key = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setString(2, stateKey);
      try (ResultSet rs = stmt.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        long value = rs.getLong(1);
        return rs.wasNull() ? null : value;
      }
    }
  }

  static int exec(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  static long scalarLong(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static boolean isValidSoulInput(Database db, long owner, String kind, int level, int maxLevel) {
    return db != null && owner > 0 && kind != null && !kind.isBlank() && level >= 0 && level <= maxLevel;
  }

  static boolean isValidDisassembleBatch(
      Database db, long owner, java.util.List<Long> oids, int maxBatchSize) {
    if (db == null || owner <= 0 || oids == null || oids.isEmpty() || oids.size() > maxBatchSize) {
      return false;
    }
    java.util.Set<Long> seen = new java.util.HashSet<>();
    for (Long oid : oids) {
      if (oid == null || oid <= 0 || !seen.add(oid)) {
        return false;
      }
    }
    return true;
  }
}
