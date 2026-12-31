// 【模块职责】提供随从乘骑背包有效期校验与宠物变身/进化外观白名单防线胶囊（L070 零冲突独立模块）。
// 【上游入口与下游输出】供 PetAndServantLifecycleService 乘骑授权与变身/进化入口单行委托调用，只读查询 character_inventory、game_character 与 p4_account_collection。
// 【线程模型与不变量】无状态纯静态方法，复用调用方事务 Connection 且零写入；未命中白名单或背包实例已过期/负槽位/零堆叠时默认 fail-closed 拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持单行挂载兼容与 0xF6D6 空外观沿用原形语义，改动后编译 server-source 并运行 L070_ServantMountAndShapeFuzzTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Set;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.PetAndServantLifecycleService;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;
import org.jfzr.feature.PetAndServantLifecycleService.TransformRules;

/**
 * L070 独立安全防线胶囊：
 * 1. 补齐随从乘骑背包授权的 64 位序列号（item_serial_hi/item_serial）、stack_count > 0、slot_index >= 0 与 expire_time 未过期过滤。
 * 2. 补齐宠物变身（0x27CF）与进化（0xF6D6）目标外观的目录驱动 fail-closed 白名单与角色解锁归属校验。
 */
public final class L070_ServantMountAndShapeGuard {
  public static final int MAX_SHAPE_ID_CHARS = 128;

  private static final String TABLE_INVENTORY = "character_inventory";
  private static final String TABLE_GAME_CHARACTER = "game_character";
  private static final String TABLE_ACCOUNT_COLLECTION = "p4_account_collection";
  private static final String TABLE_ITEM_INFO = "ItemInfo";
  private static final String TABLE_CONTENT_SHOP_ITEM = "p12_content_shop_item";
  private static final String EXPIRE_CLAUSE =
      " AND (COALESCE(expire_time, '') = '' OR julianday(expire_time) > julianday('now'))";
  private static final String SERIAL_HI_EXISTS_PREDICATE =
      "(item_serial > 0 OR COALESCE(item_serial_hi, 0) > 0)";
  private static final String SERIAL_HI_MATCH_PREDICATE =
      "((COALESCE(item_serial_hi, 0) = 0 AND item_serial = ?)"
          + " OR ((COALESCE(item_serial_hi, 0) << 32) | (item_serial & 4294967295)) = ?)";

  private L070_ServantMountAndShapeGuard() {}

  /**
   * 校验随从乘骑背包序列号有效性，或纯图鉴无背包实例时退回图鉴授权。
   * 支持 64 位高低位拆分列 item_serial_hi；若背包存在具体实例但全部已过期、负槽位或零堆叠，则 fail-closed 返回 false。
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
    boolean hasSerialHi = TradeModels.columnExists(conn, TABLE_INVENTORY, "item_serial_hi");
    if (!hasAnyConcreteSerial(conn, characterId, normalizedServantId, hasSerialHi)) {
      return true;
    }
    if (servantSerial <= 0L) {
      return false;
    }
    String validityClause = buildInventoryValidityClause(conn);
    if (!hasValidConcreteSerial(
        conn, characterId, normalizedServantId, validityClause, hasSerialHi)) {
      return false;
    }
    return matchesValidConcreteSerial(
        conn, characterId, normalizedServantId, servantSerial, validityClause, hasSerialHi);
  }

  /**
   * 面向 TransformRules.isShapeAllowed 的无状态 fail-closed 白名单判定入口：
   * 格式合法且显式白名单非空并命中时才放行，彻底消除空集默认放行。
   */
  public static boolean isShapeAllowedFailClosed(String shapeId, Set<String> allowedShapeIds) {
    if (!PetAndServantLifecycleService.isValidShapeId(shapeId)) {
      return false;
    }
    if (allowedShapeIds == null || allowedShapeIds.isEmpty()) {
      return false;
    }
    return allowedShapeIds.contains(shapeId);
  }

  /**
   * 从调用方传入的显式目录集合及服务端只读宠物目录表（ItemInfo / p12_content_shop_item）解析允许的宠物外观集合。
   * 目录缺失或为空时返回空集，由上层 fail-closed 拦截。
   */
  public static Set<String> resolveCatalogAllowedShapes(
      Connection conn, Set<String> explicitCatalogShapes) throws SQLException {
    Set<String> resolved = new LinkedHashSet<>();
    collectValidShapes(explicitCatalogShapes, resolved);
    if (conn != null) {
      collectItemInfoPetShapes(conn, resolved);
      collectContentShopPetShapes(conn, resolved);
    }
    return Set.copyOf(resolved);
  }

  /**
   * 面向 0x27CF（changePetShapeInTx）的单行校验入口：从 TransformRules 提取显式目录白名单并执行 fail-closed 校验。
   */
  public static String validateAllowedPetShape(
      Connection conn,
      long characterId,
      long petSerial,
      String currentBaseShapeId,
      String requestedShapeId,
      TransformRules transformRules)
      throws SQLException {
    Set<String> ruleShapes = transformRules == null ? Set.of() : transformRules.allowedShapeIds();
    return validateAllowedPetShape(
        conn, characterId, petSerial, currentBaseShapeId, requestedShapeId, ruleShapes);
  }

  /**
   * 校验宠物变身/进化请求的外观 ID 是否非空、无控制字符、未超长且格式合法，
   * 且属于基础外观、服务端宠物目录白名单或账号已解锁图鉴（fail-closed）。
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
    if (isShapeAllowedFailClosed(normalized, catalogAllowedShapes)) {
      return normalized;
    }
    if (conn != null && isShapeInServerCatalog(conn, normalized)) {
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
   * 面向 0xF6D6（evolvePetInTx）的单行校验入口：未传 newShapeId 时沿用 currentShapeId，
   * 显式传入时从 TransformRules 与服务端目录/账号图鉴联合执行 fail-closed 校验。
   */
  public static String resolveAndValidateEvolveShape(
      Connection conn,
      long characterId,
      long petSerial,
      String currentShapeId,
      String currentBaseShapeId,
      String requestedShapeId,
      TransformRules transformRules)
      throws SQLException {
    Set<String> ruleShapes = transformRules == null ? Set.of() : transformRules.allowedShapeIds();
    return resolveAndValidateEvolveShape(
        conn,
        characterId,
        petSerial,
        currentShapeId,
        currentBaseShapeId,
        requestedShapeId,
        ruleShapes);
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
      Connection conn, long characterId, String servantId, boolean hasSerialHi)
      throws SQLException {
    return hasValidConcreteSerial(conn, characterId, servantId, "", hasSerialHi);
  }

  private static boolean hasValidConcreteSerial(
      Connection conn,
      long characterId,
      String servantId,
      String validityClause,
      boolean hasSerialHi)
      throws SQLException {
    String existsPredicate = hasSerialHi ? SERIAL_HI_EXISTS_PREDICATE : "item_serial > 0";
    String sql =
        "SELECT 1 FROM character_inventory"
            + " WHERE character_id = ? AND item_id = ? AND "
            + existsPredicate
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
      String validityClause,
      boolean hasSerialHi)
      throws SQLException {
    String serialPredicate = hasSerialHi ? SERIAL_HI_MATCH_PREDICATE : "item_serial = ?";
    String sql =
        "SELECT 1 FROM character_inventory"
            + " WHERE character_id = ? AND item_id = ? AND "
            + serialPredicate
            + validityClause
            + " LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, servantId);
      ps.setLong(3, servantSerial);
      if (hasSerialHi) {
        ps.setLong(4, servantSerial);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void collectValidShapes(Set<String> source, Set<String> target) {
    if (source == null || source.isEmpty()) {
      return;
    }
    for (String candidate : source) {
      if (candidate == null || containsControlChar(candidate)) {
        continue;
      }
      String trimmed = candidate.trim();
      if (PetAndServantLifecycleService.isValidShapeId(trimmed)) {
        target.add(trimmed);
      }
    }
  }

  private static void collectItemInfoPetShapes(Connection conn, Set<String> target)
      throws SQLException {
    if (!hasItemInfoPetCatalog(conn)) {
      return;
    }
    String sql =
        "SELECT DISTINCT Id FROM ItemInfo"
            + " WHERE UPPER(COALESCE(InventoryTab, '')) = 'PET_TAB' AND COALESCE(Id, '') <> ''";
    queryCatalogColumnInto(conn, sql, target);
  }

  private static void collectContentShopPetShapes(Connection conn, Set<String> target)
      throws SQLException {
    if (!hasContentShopPetCatalog(conn)) {
      return;
    }
    String sql =
        "SELECT DISTINCT output_item_id FROM p12_content_shop_item"
            + " WHERE UPPER(COALESCE(category, '')) = 'PET' AND COALESCE(output_item_id, '') <> ''";
    queryCatalogColumnInto(conn, sql, target);
  }

  private static void queryCatalogColumnInto(Connection conn, String sql, Set<String> target)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String raw = rs.getString(1);
        if (raw == null || containsControlChar(raw)) {
          continue;
        }
        String trimmed = raw.trim();
        if (PetAndServantLifecycleService.isValidShapeId(trimmed)) {
          target.add(trimmed);
        }
      }
    }
  }

  private static boolean isShapeInServerCatalog(Connection conn, String normalizedShapeId)
      throws SQLException {
    if (hasItemInfoPetCatalog(conn)) {
      String sql =
          "SELECT 1 FROM ItemInfo"
              + " WHERE Id = ? AND UPPER(COALESCE(InventoryTab, '')) = 'PET_TAB' LIMIT 1";
      if (existsByStringParam(conn, sql, normalizedShapeId)) {
        return true;
      }
    }
    if (hasContentShopPetCatalog(conn)) {
      String sql =
          "SELECT 1 FROM p12_content_shop_item"
              + " WHERE output_item_id = ? AND UPPER(COALESCE(category, '')) = 'PET' LIMIT 1";
      return existsByStringParam(conn, sql, normalizedShapeId);
    }
    return false;
  }

  private static boolean hasItemInfoPetCatalog(Connection conn) throws SQLException {
    return TradeModels.tableExists(conn, TABLE_ITEM_INFO)
        && TradeModels.columnExists(conn, TABLE_ITEM_INFO, "Id")
        && TradeModels.columnExists(conn, TABLE_ITEM_INFO, "InventoryTab");
  }

  private static boolean hasContentShopPetCatalog(Connection conn) throws SQLException {
    return TradeModels.tableExists(conn, TABLE_CONTENT_SHOP_ITEM)
        && TradeModels.columnExists(conn, TABLE_CONTENT_SHOP_ITEM, "output_item_id")
        && TradeModels.columnExists(conn, TABLE_CONTENT_SHOP_ITEM, "category");
  }

  private static boolean existsByStringParam(Connection conn, String sql, String param)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, param);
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
    if (!PetAndServantLifecycleService.isValidShapeId(normalized)) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT, "Invalid pet shapeId format: " + normalized);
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
