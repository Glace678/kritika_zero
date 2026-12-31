// 【模块职责】提供随从乘骑背包有效期校验与宠物变身/进化外观白名单防线胶囊（L070 零冲突独立模块）。
// 【上游入口与下游输出】供 PetAndServantLifecycleService 乘骑授权与变身/进化入口单行委托调用，只读查询 character_inventory、game_character 与 p4_account_collection。
// 【线程模型与不变量】无状态纯静态方法，复用调用方事务 Connection 且零写入；未命中白名单或背包实例已过期/负槽位/零堆叠时默认 fail-closed 拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持单行挂载兼容与 0xF6D6 空外观沿用原形语义，改动后编译 server-source 并运行 L070_ServantMountAndShapeFuzzTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Set;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;

/**
 * L070 独立安全防线胶囊：
 * 1. 补齐随从乘骑背包授权的 stack_count > 0、slot_index >= 0 与 expire_time 未过期过滤。
 * 2. 补齐宠物变身（0x27CF）与进化（0xF6D6）目标外观的白名单与角色解锁归属校验。
 */
public final class L070_ServantMountAndShapeGuard {
  public static final int MAX_SHAPE_ID_CHARS = 128;

  private static final String TABLE_INVENTORY = "character_inventory";
  private static final String TABLE_GAME_CHARACTER = "game_character";
  private static final String TABLE_ACCOUNT_COLLECTION = "p4_account_collection";
  private static final String EXPIRE_CLAUSE =
      " AND (COALESCE(expire_time, '') = '' OR julianday(expire_time) > julianday('now'))";

  private L070_ServantMountAndShapeGuard() {}

  /**
   * 校验随从乘骑背包序列号有效性，或纯图鉴无背包实例时退回图鉴授权。
   * 若背包存在该随从的具体实例记录但全部已过期、负槽位或零堆叠，则 fail-closed 返回 false。
   */
  public static boolean matchesValidInventorySerialOrCollectionOnly(
      Connection conn, long characterId, String servantId, long servantSerial) throws SQLException {
    if (conn == null || characterId <= 0L || servantId == null || servantId.isBlank()) {
      return false;
    }
    if (!TradeModels.tableExists(conn, TABLE_INVENTORY)) {
      return true;
    }
    String normalizedServantId = servantId.trim();
    if (!hasAnyConcreteSerial(conn, characterId, normalizedServantId)) {
      return true;
    }
    if (servantSerial <= 0L) {
      return false;
    }
    String validityClause = buildInventoryValidityClause(conn);
    if (!hasValidConcreteSerial(conn, characterId, normalizedServantId, validityClause)) {
      return false;
    }
    return matchesValidConcreteSerial(
        conn, characterId, normalizedServantId, servantSerial, validityClause);
  }

  /**
   * 校验宠物变身/进化请求的外观 ID 是否非空、无控制字符、未超长，
   * 且属于基础外观、服务端白名单目录或账号已解锁图鉴（fail-closed）。
   */
  public static String validateAllowedPetShape(
      Connection conn,
      long characterId,
      long petSerial,
      String currentBaseShapeId,
      String requestedShapeId,
      Set<String> catalogAllowedShapes)
      throws SQLException {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    String normalized = validateShapeFormat(requestedShapeId);
    if (matchesBaseShape(currentBaseShapeId, normalized)) {
      return normalized;
    }
    if (catalogAllowedShapes != null && catalogAllowedShapes.contains(normalized)) {
      return normalized;
    }
    if (conn != null && hasUnlockedShapeInCollection(conn, characterId, normalized)) {
      return normalized;
    }
    throw new LifecycleException(
        Reason.TRANSFORM_REQUIREMENT_NOT_MET,
        "Pet shapeId is not in allowed catalog or unlocked collection: " + normalized);
  }

  /**
   * 供 0xF6D6 进化入口使用：未传 newShapeId（8 字节载荷解码为 null 或纯空白）时保留 currentShapeId；
   * 传入控制字符或非白名单外观时 fail-closed 拒绝。
   */
  public static String resolveAndValidateEvolveShape(
      Connection conn,
      long characterId,
      long petSerial,
      String currentShapeId,
      String currentBaseShapeId,
      String requestedShapeId,
      Set<String> catalogAllowedShapes)
      throws SQLException {
    if (requestedShapeId == null || requestedShapeId.isEmpty()) {
      return currentShapeId;
    }
    if (containsControlChar(requestedShapeId)) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT, "Pet shapeId must not contain control characters");
    }
    if (requestedShapeId.isBlank()) {
      return currentShapeId;
    }
    return validateAllowedPetShape(
        conn, characterId, petSerial, currentBaseShapeId, requestedShapeId, catalogAllowedShapes);
  }

  private static String buildInventoryValidityClause(Connection conn) throws SQLException {
    StringBuilder clause = new StringBuilder();
    if (TradeModels.columnExists(conn, TABLE_INVENTORY, "stack_count")) {
      clause.append(" AND stack_count > 0");
    }
    if (TradeModels.columnExists(conn, TABLE_INVENTORY, "slot_index")) {
      clause.append(" AND slot_index >= 0");
    }
    if (TradeModels.columnExists(conn, TABLE_INVENTORY, "expire_time")) {
      clause.append(EXPIRE_CLAUSE);
    }
    return clause.toString();
  }

  private static boolean hasAnyConcreteSerial(
      Connection conn, long characterId, String servantId) throws SQLException {
    String sql =
        "SELECT 1 FROM character_inventory"
            + " WHERE character_id = ? AND item_id = ? AND item_serial > 0 LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, servantId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasValidConcreteSerial(
      Connection conn, long characterId, String servantId, String validityClause)
      throws SQLException {
    String sql =
        "SELECT 1 FROM character_inventory"
            + " WHERE character_id = ? AND item_id = ? AND item_serial > 0"
            + validityClause
            + " LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, servantId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean matchesValidConcreteSerial(
      Connection conn,
      long characterId,
      String servantId,
      long servantSerial,
      String validityClause)
      throws SQLException {
    String sql =
        "SELECT 1 FROM character_inventory"
            + " WHERE character_id = ? AND item_id = ? AND item_serial = ?"
            + validityClause
            + " LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, servantId);
      ps.setLong(3, servantSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static String validateShapeFormat(String requestedShapeId) {
    if (requestedShapeId == null) {
      throw new LifecycleException(Reason.INVALID_ARGUMENT, "Pet shapeId must not be null");
    }
    if (containsControlChar(requestedShapeId)) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT, "Pet shapeId must not contain control characters");
    }
    String normalized = requestedShapeId.trim();
    if (normalized.isEmpty()) {
      throw new LifecycleException(Reason.INVALID_ARGUMENT, "Pet shapeId must not be blank");
    }
    if (normalized.length() > MAX_SHAPE_ID_CHARS) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT, "Pet shapeId exceeds max length: " + MAX_SHAPE_ID_CHARS);
    }
    return normalized;
  }

  private static boolean containsControlChar(String value) {
    for (int i = 0; i < value.length(); i++) {
      if (Character.isISOControl(value.charAt(i))) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesBaseShape(String currentBaseShapeId, String normalizedShapeId) {
    if (currentBaseShapeId == null || currentBaseShapeId.isBlank()) {
      return false;
    }
    return normalizedShapeId.equals(currentBaseShapeId.trim());
  }

  private static boolean hasUnlockedShapeInCollection(
      Connection conn, long characterId, String normalizedShapeId) throws SQLException {
    long accountId = lookupAccountId(conn, characterId);
    if (accountId <= 0L || !TradeModels.tableExists(conn, TABLE_ACCOUNT_COLLECTION)) {
      return false;
    }
    String sql =
        "SELECT 1 FROM p4_account_collection"
            + " WHERE account_id = ? AND collection_id = ?"
            + " AND category IN ('PET', 'PET_SHAPE', 'SERVANT') LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, normalizedShapeId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long lookupAccountId(Connection conn, long characterId) throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_GAME_CHARACTER)) {
      return -1L;
    }
    String sql = "SELECT account_id FROM game_character WHERE id = ? AND delete_at IS NULL";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void requirePositive(long value, String fieldName) {
    if (value <= 0L) {
      throw new LifecycleException(Reason.INVALID_ARGUMENT, fieldName + " must be positive");
    }
  }
}
