// 【职责】联合查询普通装备与时装/宠物穿戴表的最早未来到期毫秒时间戳，守护属性面板缓存 TTL。
// 【上下游】供 StatusItemProjection.nextExpiryEpochMs 接线调用；读取 character_equipment、p3_worn 与 character_inventory。
// 【线程与不变量】无状态只读查询，单连接内完成双表检索；排除 tab=2 纯外观，缺表/缺列优雅回退 Long.MAX_VALUE。
// 【复核】编译 server.jar 后执行 org.jfzr.redteam.fuzz.L063_EquipmentSwapStatFuzzTest 验证全场景。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;

public final class L063_WardrobeExpiryCacheGuard {
  private static final String BLANK_EXPR =
      "trim(coalesce(v.expire_time,''), ' ' || char(9) || char(10) || char(13))<>''";

  private static final String EQUIPPED_EXPIRY_SQL =
      "SELECT MIN(CAST((julianday(v.expire_time) - 2440587.5) * 86400000.0 AS INTEGER))"
          + " FROM character_equipment e"
          + " JOIN character_inventory v"
          + " ON v.id=e.instance_id AND v.character_id=e.character_id"
          + " WHERE e.character_id=? AND v.equipped=1 AND "
          + BLANK_EXPR
          + " AND julianday(v.expire_time)>julianday('now')";

  private static final String WARDROBE_EXPIRY_SQL =
      "SELECT MIN(CAST((julianday(v.expire_time) - 2440587.5) * 86400000.0 AS INTEGER))"
          + " FROM p3_worn w"
          + " JOIN character_inventory v"
          + " ON v.id=w.instance AND v.character_id=w.character_id"
          + " WHERE w.character_id=? AND w.tab IN (1, 3) AND v.equipped=1 AND "
          + BLANK_EXPR
          + " AND julianday(v.expire_time)>julianday('now')";

  private L063_WardrobeExpiryCacheGuard() {}

  public static long earliestEquippedOrWardrobeExpiryMs(Database db, long characterId)
      throws SQLException {
    Objects.requireNonNull(db, "database must not be null");
    if (characterId <= 0L) {
      return Long.MAX_VALUE;
    }
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "character_inventory")
          || !TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
        return Long.MAX_VALUE;
      }
      long earliest = Long.MAX_VALUE;
      if (TradeModels.tableExists(conn, "character_equipment")) {
        earliest = Math.min(earliest, queryMinExpiryMs(conn, EQUIPPED_EXPIRY_SQL, characterId));
      }
      if (TradeModels.tableExists(conn, "p3_worn")) {
        earliest = Math.min(earliest, queryMinExpiryMs(conn, WARDROBE_EXPIRY_SQL, characterId));
      }
      return earliest;
    }
  }

  public static boolean isCacheEntryFresh(long nowMs, long expiresAtEpochMs) {
    return nowMs < expiresAtEpochMs;
  }

  private static long queryMinExpiryMs(Connection conn, String sql, long characterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        if (rows.next() && rows.getObject(1) != null) {
          return rows.getLong(1);
        }
      }
    }
    return Long.MAX_VALUE;
  }
}
