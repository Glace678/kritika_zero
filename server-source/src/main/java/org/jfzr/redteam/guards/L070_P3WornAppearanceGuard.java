// 【模块职责】只读过滤 p3_worn 中已过期或失效的限时时装与宠物记录，阻断过期外观残留。
// 【上游入口与下游输出】Phase3Gear、CharacterAppearanceService 与 DyePointService 调用，输出不可变有效穿戴列表。
// 【线程模型与不变量】无状态纯只读查询，绝不写入 p3_worn 或 character_inventory；过期及非法时间戳严格 fail-closed。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 L070_P3WornAppearanceFuzzTest 核对 V-A3 复现、时钟快进与缺列兼容。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase3Gear;

/** Stateless read-only guard that strips expired timed items from p3_worn query results. */
public final class L070_P3WornAppearanceGuard {
  private static final int QUERY_BATCH_SIZE = 400;
  private static final String BLANK_EXPIRE_EXPR =
      "trim(coalesce(expire_time,''), ' ' || char(9) || char(10) || char(13))";
  private static final String ALIASED_BLANK_EXPIRE_EXPR =
      "trim(coalesce(v.expire_time,''), ' ' || char(9) || char(10) || char(13))";

  private record InventorySchema(boolean exists, boolean hasExpireTime) {}

  private L070_P3WornAppearanceGuard() {}

  public static List<Phase3Gear.Worn> filterActiveWorn(
      Database db, long characterId, List<Phase3Gear.Worn> rawWorn) {
    return filterActiveWorn(db, characterId, rawWorn, Clock.systemUTC());
  }

  public static List<Phase3Gear.Worn> filterActiveWorn(
      Database db, long characterId, List<Phase3Gear.Worn> rawWorn, Clock clock) {
    if (rawWorn == null || rawWorn.isEmpty()) {
      return List.of();
    }
    requireDatabaseAndInputs(db, characterId, clock);
    try (Connection connection = db.open()) {
      return filterActiveWorn(connection, characterId, rawWorn, clock);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Filter active worn appearance state", sqlFailure);
    }
  }

  public static List<Phase3Gear.Worn> filterActiveWorn(
      Connection connection, long characterId, List<Phase3Gear.Worn> rawWorn, Clock clock)
      throws SQLException {
    if (rawWorn == null || rawWorn.isEmpty()) {
      return List.of();
    }
    requireConnectionAndInputs(connection, characterId, clock);
    List<Long> instanceIds = collectValidInstanceIds(rawWorn);
    if (instanceIds.isEmpty()) {
      return List.of();
    }
    InventorySchema schema = inspectInventorySchema(connection);
    if (!schema.exists()) {
      return copyNonNull(rawWorn);
    }
    Set<Long> activeIds =
        queryActiveInstances(
            connection, characterId, instanceIds, schema.hasExpireTime(), clock.millis());
    return retainActiveInOrder(rawWorn, activeIds);
  }

  public static List<Phase3Gear.Worn> activeWorn(Database db, long characterId) {
    return activeWorn(db, characterId, Clock.systemUTC());
  }

  public static List<Phase3Gear.Worn> activeWorn(Database db, long characterId, Clock clock) {
    requireDatabaseAndInputs(db, characterId, clock);
    List<Phase3Gear.Worn> rawWorn = Phase3Gear.worn(db, characterId);
    return filterActiveWorn(db, characterId, rawWorn, clock);
  }

  public static int countExpiredWorn(Database db, long characterId) {
    return countExpiredWorn(db, characterId, Clock.systemUTC());
  }

  public static int countExpiredWorn(Database db, long characterId, Clock clock) {
    requireDatabaseAndInputs(db, characterId, clock);
    try (Connection connection = db.open()) {
      return countExpiredWorn(connection, characterId, clock);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Count expired worn appearance rows", sqlFailure);
    }
  }

  private static int countExpiredWorn(Connection connection, long characterId, Clock clock)
      throws SQLException {
    if (!tableExists(connection, "p3_worn")) {
      return 0;
    }
    InventorySchema schema = inspectInventorySchema(connection);
    if (!schema.exists() || !schema.hasExpireTime()) {
      return 0;
    }
    String sql =
        "SELECT COUNT(*) FROM p3_worn f JOIN character_inventory v"
            + " ON v.id=f.instance AND v.character_id=f.character_id AND v.equipped=1"
            + " WHERE f.character_id=?"
            + " AND "
            + ALIASED_BLANK_EXPIRE_EXPR
            + "<>''"
            + " AND (julianday(v.expire_time) IS NULL"
            + " OR julianday(v.expire_time) <= julianday(?, 'unixepoch'))";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, characterId);
      statement.setDouble(2, toEpochSeconds(clock.millis()));
      try (var rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void requireDatabaseAndInputs(Database db, long characterId, Clock clock) {
    if (db == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
    if (clock == null) {
      throw new IllegalArgumentException("Clock must not be null");
    }
  }

  private static void requireConnectionAndInputs(
      Connection connection, long characterId, Clock clock) {
    if (connection == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
    if (clock == null) {
      throw new IllegalArgumentException("Clock must not be null");
    }
  }

  private static List<Long> collectValidInstanceIds(List<Phase3Gear.Worn> rawWorn) {
    var ids = new LinkedHashSet<Long>(rawWorn.size());
    for (Phase3Gear.Worn worn : rawWorn) {
      if (worn != null && worn.instance() > 0) {
        ids.add(worn.instance());
      }
    }
    return List.copyOf(ids);
  }

  private static List<Phase3Gear.Worn> copyNonNull(List<Phase3Gear.Worn> rawWorn) {
    var result = new ArrayList<Phase3Gear.Worn>(rawWorn.size());
    for (Phase3Gear.Worn worn : rawWorn) {
      if (worn != null) {
        result.add(worn);
      }
    }
    return List.copyOf(result);
  }

  private static List<Phase3Gear.Worn> retainActiveInOrder(
      List<Phase3Gear.Worn> rawWorn, Set<Long> activeIds) {
    var filtered = new ArrayList<Phase3Gear.Worn>(rawWorn.size());
    for (Phase3Gear.Worn worn : rawWorn) {
      if (worn != null && activeIds.contains(worn.instance())) {
        filtered.add(worn);
      }
    }
    return List.copyOf(filtered);
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      statement.setString(1, tableName);
      try (var rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static InventorySchema inspectInventorySchema(Connection connection) throws SQLException {
    boolean exists = false;
    boolean hasExpireTime = false;
    try (PreparedStatement statement =
            connection.prepareStatement("PRAGMA table_info(character_inventory)");
        var rows = statement.executeQuery()) {
      while (rows.next()) {
        exists = true;
        if ("expire_time".equalsIgnoreCase(rows.getString("name"))) {
          hasExpireTime = true;
        }
      }
    }
    return new InventorySchema(exists, hasExpireTime);
  }

  private static Set<Long> queryActiveInstances(
      Connection connection,
      long characterId,
      List<Long> instanceIds,
      boolean hasExpireTime,
      long nowMillis)
      throws SQLException {
    var active = new HashSet<Long>(instanceIds.size());
    for (int start = 0; start < instanceIds.size(); start += QUERY_BATCH_SIZE) {
      int end = Math.min(start + QUERY_BATCH_SIZE, instanceIds.size());
      queryActiveBatch(
          connection, characterId, instanceIds.subList(start, end), hasExpireTime, nowMillis, active);
    }
    return active;
  }

  private static void queryActiveBatch(
      Connection connection,
      long characterId,
      List<Long> batch,
      boolean hasExpireTime,
      long nowMillis,
      Set<Long> active)
      throws SQLException {
    String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
    String expireClause =
        hasExpireTime
            ? " AND (" + BLANK_EXPIRE_EXPR + "='' OR julianday(expire_time) > julianday(?, 'unixepoch'))"
            : "";
    String sql =
        "SELECT id FROM character_inventory WHERE character_id=? AND equipped=1"
            + expireClause
            + " AND id IN ("
            + placeholders
            + ")";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      int paramIndex = 1;
      statement.setLong(paramIndex++, characterId);
      if (hasExpireTime) {
        statement.setDouble(paramIndex++, toEpochSeconds(nowMillis));
      }
      for (Long id : batch) {
        statement.setLong(paramIndex++, id);
      }
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          active.add(rows.getLong(1));
        }
      }
    }
  }

  private static double toEpochSeconds(long epochMillis) {
    return epochMillis / 1000.0d;
  }
}
