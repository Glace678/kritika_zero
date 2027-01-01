// 【模块职责】只读聚合角色 p3_worn（属性时装 tab=1 与宠物 tab=3）最早未过期到期时间与限时实例状态。
// 【上游入口与下游输出】供 L015StatusCacheExpiryGuard 与面板缓存失效链路调用；仅执行只读 SQLite 查询，不写库。
// 【线程模型与不变量】无状态线程安全；缺表/缺列或无未过期限时记录时回退 Long.MAX_VALUE，时间语义与 WardrobeStatusBonuses 对齐。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 SQL 时间转换或 tab 过滤后，运行 org.jfzr.expansion.L015WardrobeExpiryCacheTest 验证。

package org.jfzr.expansion.l015;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;

public final class L015WardrobeExpiryDeadlineProvider {
  private static final String EXPIRE_TIME_EPOCH_MS_EXPR =
      "CAST((julianday(v.expire_time) - 2440587.5) * 86400000.0 AS INTEGER)";

  private static final String EARLIEST_WORN_BONUS_EXPIRY_SQL =
      "SELECT MIN("
          + EXPIRE_TIME_EPOCH_MS_EXPR
          + ")"
          + " FROM p3_worn w"
          + " JOIN character_inventory v ON v.id = w.instance AND v.character_id = w.character_id"
          + " WHERE w.character_id = ?"
          + " AND w.tab IN (1, 3)"
          + " AND v.equipped = 1"
          + " AND trim(coalesce(v.expire_time, ''), ' ' || char(9) || char(10) || char(13)) <> ''"
          + " AND "
          + EXPIRE_TIME_EPOCH_MS_EXPR
          + " > ?";

  private static final String ACTIVE_TIMED_WORN_INSTANCES_SQL =
      "SELECT w.instance"
          + " FROM p3_worn w"
          + " JOIN character_inventory v ON v.id = w.instance AND v.character_id = w.character_id"
          + " WHERE w.character_id = ?"
          + " AND w.tab IN (1, 3)"
          + " AND v.equipped = 1"
          + " AND trim(coalesce(v.expire_time, ''), ' ' || char(9) || char(10) || char(13)) <> ''"
          + " AND "
          + EXPIRE_TIME_EPOCH_MS_EXPR
          + " > ?";

  private L015WardrobeExpiryDeadlineProvider() {}

  public static long earliestWornBonusExpiryMs(Database db, long characterId) throws SQLException {
    return earliestWornBonusExpiryMs(db, characterId, System.currentTimeMillis());
  }

  public static long earliestWornBonusExpiryMs(Database db, long characterId, long nowEpochMs)
      throws SQLException {
    Objects.requireNonNull(db, "Database must not be null");
    if (characterId <= 0L) {
      return Long.MAX_VALUE;
    }
    try (Connection conn = db.open()) {
      if (!hasRequiredSchema(conn)) {
        return Long.MAX_VALUE;
      }
      return queryEarliestExpiryMs(conn, characterId, nowEpochMs);
    }
  }

  public static Set<Long> activeTimedWornBonusInstances(Database db, long characterId)
      throws SQLException {
    return activeTimedWornBonusInstances(db, characterId, System.currentTimeMillis());
  }

  public static Set<Long> activeTimedWornBonusInstances(
      Database db, long characterId, long nowEpochMs) throws SQLException {
    Objects.requireNonNull(db, "Database must not be null");
    if (characterId <= 0L) {
      return Set.of();
    }
    try (Connection conn = db.open()) {
      if (!hasRequiredSchema(conn)) {
        return Set.of();
      }
      return queryActiveTimedInstances(conn, characterId, nowEpochMs);
    }
  }

  public static boolean hasExpiredWornBonusInstance(
      Database db, long characterId, Set<Long> cachedTimedInstances) throws SQLException {
    return hasExpiredWornBonusInstance(
        db, characterId, cachedTimedInstances, System.currentTimeMillis());
  }

  public static boolean hasExpiredWornBonusInstance(
      Database db, long characterId, Set<Long> cachedTimedInstances, long nowEpochMs)
      throws SQLException {
    Objects.requireNonNull(db, "Database must not be null");
    if (characterId <= 0L || cachedTimedInstances == null || cachedTimedInstances.isEmpty()) {
      return false;
    }
    try (Connection conn = db.open()) {
      if (!hasRequiredSchema(conn)) {
        return false;
      }
      int stillActive =
          countStillActiveInstances(conn, characterId, cachedTimedInstances, nowEpochMs);
      return stillActive < cachedTimedInstances.size();
    }
  }

  private static boolean hasRequiredSchema(Connection conn) throws SQLException {
    return TradeModels.tableExists(conn, "p3_worn")
        && TradeModels.tableExists(conn, "character_inventory")
        && TradeModels.columnExists(conn, "character_inventory", "expire_time");
  }

  private static long queryEarliestExpiryMs(Connection conn, long characterId, long nowEpochMs)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(EARLIEST_WORN_BONUS_EXPIRY_SQL)) {
      ps.setLong(1, characterId);
      ps.setLong(2, nowEpochMs);
      try (ResultSet rows = ps.executeQuery()) {
        if (rows.next() && rows.getObject(1) != null) {
          return rows.getLong(1);
        }
      }
    }
    return Long.MAX_VALUE;
  }

  private static Set<Long> queryActiveTimedInstances(
      Connection conn, long characterId, long nowEpochMs) throws SQLException {
    var ids = new LinkedHashSet<Long>();
    try (PreparedStatement ps = conn.prepareStatement(ACTIVE_TIMED_WORN_INSTANCES_SQL)) {
      ps.setLong(1, characterId);
      ps.setLong(2, nowEpochMs);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          ids.add(rows.getLong(1));
        }
      }
    }
    return Set.copyOf(ids);
  }

  private static int countStillActiveInstances(
      Connection conn, long characterId, Set<Long> instanceIds, long nowEpochMs)
      throws SQLException {
    String placeholders = String.join(",", Collections.nCopies(instanceIds.size(), "?"));
    String sql =
        "SELECT COUNT(DISTINCT w.instance)"
            + " FROM p3_worn w"
            + " JOIN character_inventory v ON v.id = w.instance AND v.character_id = w.character_id"
            + " WHERE w.character_id = ?"
            + " AND w.tab IN (1, 3)"
            + " AND v.equipped = 1"
            + " AND (trim(coalesce(v.expire_time, ''), ' ' || char(9) || char(10) || char(13)) = ''"
            + " OR "
            + EXPIRE_TIME_EPOCH_MS_EXPR
            + " > ?)"
            + " AND w.instance IN ("
            + placeholders
            + ")";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, nowEpochMs);
      int index = 3;
      for (long instanceId : instanceIds) {
        ps.setLong(index++, instanceId);
      }
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }
}
