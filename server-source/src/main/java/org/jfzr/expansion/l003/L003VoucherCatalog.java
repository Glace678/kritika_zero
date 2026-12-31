/* 【模块职责】事务内联表核验背包转职券归属、有效期与 SDB 优先/原版兜底的券种及等级规则。
 * 【上游入口与下游输出】由 L003ClassChangeAuthenticator 在写事务内调用，输出已核验的 VerifiedVoucher。
 * 【线程模型与不变量】只读复用调用方事务连接，绝不信任客户端 itemId，以数据库持久化记录为唯一真相。
 * 【安全修改指南（供人类与轻量 AI 阅读）】优先解析 ClassChangeItemInfo 表，缺表才回退原版白名单；变更后运行 L003VoucherAndLineageTest。
 */

package org.jfzr.expansion.l003;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.economy.TradeModels;

public final class L003VoucherCatalog {
  public enum RuleSource {
    SDB_CLASS_CHANGE_ITEM_INFO,
    VANILLA_WHITELIST
  }

  public record VerifiedVoucher(
      long inventoryRowId,
      int tab,
      int slotIndex,
      String itemId,
      long itemRowId,
      int stackCount,
      RuleSource ruleSource,
      L003VanillaLineageCatalog.VoucherKind voucherKind,
      int minLevel,
      int maxLevel) {}

  private record InventoryVoucherRow(
      long rowId,
      long ownerId,
      int tab,
      int slotIndex,
      String itemId,
      long itemRowId,
      int stackCount,
      int equipped,
      boolean expired) {}

  private record VoucherRule(
      RuleSource source,
      L003VanillaLineageCatalog.VoucherKind kind,
      Set<String> allowedBaseBranches,
      int minLevel,
      int maxLevel) {}

  private static final int UNBOUNDED_MIN_LEVEL = 1;

  private L003VoucherCatalog() {}

  public static VerifiedVoucher verifyInTx(
      Connection conn,
      long characterId,
      int tab,
      int slotIndex,
      long expectedInventoryRowId,
      L003ClassLineagePolicy.LineageDecision lineage)
      throws SQLException {
    if (conn == null || characterId <= 0L || tab < 0 || slotIndex < 0 || lineage == null) {
      throw new L003RejectionException(
          L003ErrorCode.INVALID_REQUEST, "Invalid voucher verification parameters");
    }
    if (!TradeModels.tableExists(conn, "character_inventory")
        || !TradeModels.tableExists(conn, "ItemInfo")) {
      throw new L003RejectionException(
          L003ErrorCode.INVENTORY_SLOT_NOT_FOUND, "Inventory or ItemInfo table missing");
    }
    InventoryVoucherRow row = loadInventoryRow(conn, characterId, tab, slotIndex, expectedInventoryRowId);
    verifyInventoryState(row, characterId, tab, slotIndex);
    verifyItemInfoIntegrity(conn, row.itemId(), row.itemRowId());
    VoucherRule rule = resolveVoucherRule(conn, row.itemId());
    verifyLevelAndTarget(rule, lineage, row.itemId());
    return new VerifiedVoucher(
        row.rowId(),
        row.tab(),
        row.slotIndex(),
        row.itemId(),
        row.itemRowId(),
        row.stackCount(),
        rule.source(),
        rule.kind(),
        rule.minLevel(),
        rule.maxLevel());
  }

  private static InventoryVoucherRow loadInventoryRow(
      Connection conn, long characterId, int tab, int slotIndex, long expectedRowId)
      throws SQLException {
    boolean hasExpire = TradeModels.columnExists(conn, "character_inventory", "expire_time");
    String expireExpr =
        hasExpire
            ? "CASE WHEN COALESCE(trim(expire_time), '') = '' THEN 0 "
                + "WHEN julianday(expire_time) > julianday('now') THEN 0 ELSE 1 END"
            : "0";
    if (expectedRowId > 0L) {
      return loadByRowId(conn, expectedRowId, expireExpr);
    }
    return loadBySlot(conn, characterId, tab, slotIndex, expireExpr);
  }

  private static InventoryVoucherRow loadByRowId(
      Connection conn, long expectedRowId, String expireExpr) throws SQLException {
    String sql =
        "SELECT id, character_id, tab, slot_index, item_id, item_row_id, stack_count, equipped, "
            + expireExpr
            + " FROM character_inventory WHERE id = ? LIMIT 2";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, expectedRowId);
      return readSingleRow(ps, L003ErrorCode.INVENTORY_SLOT_NOT_FOUND);
    }
  }

  private static InventoryVoucherRow loadBySlot(
      Connection conn, long characterId, int tab, int slotIndex, String expireExpr)
      throws SQLException {
    String sql =
        "SELECT id, character_id, tab, slot_index, item_id, item_row_id, stack_count, equipped, "
            + expireExpr
            + " FROM character_inventory WHERE character_id = ? AND tab = ? AND slot_index = ? "
            + "LIMIT 2";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, tab);
      ps.setInt(3, slotIndex);
      return readSingleRow(ps, L003ErrorCode.INVENTORY_SLOT_NOT_FOUND);
    }
  }

  private static InventoryVoucherRow readSingleRow(
      PreparedStatement ps, L003ErrorCode notFoundCode) throws SQLException {
    try (ResultSet rows = ps.executeQuery()) {
      if (!rows.next()) {
        throw new L003RejectionException(notFoundCode, "Voucher inventory slot not found");
      }
      InventoryVoucherRow found =
          new InventoryVoucherRow(
              rows.getLong(1),
              rows.getLong(2),
              rows.getInt(3),
              rows.getInt(4),
              rows.getString(5),
              rows.getLong(6),
              rows.getInt(7),
              rows.getInt(8),
              rows.getInt(9) != 0);
      if (rows.next()) {
        throw new L003RejectionException(
            L003ErrorCode.INVENTORY_SLOT_AMBIGUOUS, "Ambiguous inventory slot");
      }
      return found;
    }
  }

  private static void verifyInventoryState(
      InventoryVoucherRow row, long characterId, int tab, int slotIndex) {
    if (row.ownerId() != characterId || row.tab() != tab || row.slotIndex() != slotIndex) {
      throw new L003RejectionException(
          L003ErrorCode.INVENTORY_OWNERSHIP_MISMATCH, "Voucher ownership or slot mismatch");
    }
    if (row.equipped() != 0) {
      throw new L003RejectionException(
          L003ErrorCode.INVENTORY_ITEM_EQUIPPED, "Equipped item cannot be used as voucher");
    }
    if (row.stackCount() < 1) {
      throw new L003RejectionException(
          L003ErrorCode.INVENTORY_STACK_INSUFFICIENT, "Voucher stack_count is empty");
    }
    if (row.expired()) {
      throw new L003RejectionException(
          L003ErrorCode.VOUCHER_EXPIRED, "Class change voucher has expired");
    }
    if (row.itemId() == null || row.itemId().isBlank()) {
      throw new L003RejectionException(
          L003ErrorCode.ITEM_METADATA_MISMATCH, "Inventory row has blank item_id");
    }
  }

  private static void verifyItemInfoIntegrity(Connection conn, String itemId, long itemRowId)
      throws SQLException {
    boolean hasRowId = TradeModels.columnExists(conn, "ItemInfo", "row_id");
    String sql =
        hasRowId && itemRowId > 0L
            ? "SELECT 1 FROM ItemInfo WHERE row_id = ? AND Id = ? LIMIT 1"
            : "SELECT 1 FROM ItemInfo WHERE Id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (hasRowId && itemRowId > 0L) {
        ps.setLong(1, itemRowId);
        ps.setString(2, itemId);
      } else {
        ps.setString(1, itemId);
      }
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new L003RejectionException(
              L003ErrorCode.ITEM_METADATA_MISMATCH, "ItemInfo metadata mismatch for " + itemId);
        }
      }
    }
  }

  private static VoucherRule resolveVoucherRule(Connection conn, String itemId)
      throws SQLException {
    if (TradeModels.tableExists(conn, "ClassChangeItemInfo")) {
      VoucherRule sdbRule = resolveFromSdbTable(conn, itemId);
      if (sdbRule != null) {
        return sdbRule;
      }
    }
    L003VanillaLineageCatalog.VanillaVoucherRule fallback =
        L003VanillaLineageCatalog.parseVanillaVoucher(itemId);
    if (fallback == null) {
      throw new L003RejectionException(
          L003ErrorCode.NOT_A_CLASS_CHANGE_VOUCHER, "Item is not a class change voucher: " + itemId);
    }
    return new VoucherRule(
        RuleSource.VANILLA_WHITELIST,
        fallback.kind(),
        fallback.allowedBaseBranches(),
        fallback.minLevel(),
        fallback.maxLevel());
  }

  private static VoucherRule resolveFromSdbTable(Connection conn, String itemId)
      throws SQLException {
    Map<String, String> columns = readTableColumns(conn, "ClassChangeItemInfo");
    String idCol = pickColumn(columns, "itemid", "id", "item_id");
    if (idCol == null) {
      throw new L003RejectionException(
          L003ErrorCode.NOT_A_CLASS_CHANGE_VOUCHER, "ClassChangeItemInfo missing item id column");
    }
    String kindCol = pickColumn(columns, "vouchertype", "changetype", "tickettype", "type");
    String targetCol =
        pickColumn(columns, "allowedclasses", "targetclassid", "targetclass", "classid");
    String groupCol = pickColumn(columns, "classgroup", "actionlistid", "family", "groupclass");
    String minCol = pickColumn(columns, "minlevel", "limitminlevel", "min_level");
    String maxCol = pickColumn(columns, "maxlevel", "limitmaxlevel", "max_level");
    String sql = buildSdbQuery(idCol, kindCol, targetCol, groupCol, minCol, maxCol);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return parseSdbVoucherRow(
            rows.getString(1),
            rows.getString(2),
            rows.getString(3),
            rows.getObject(4),
            rows.getObject(5));
      }
    }
  }

  private static String buildSdbQuery(
      String idCol,
      String kindCol,
      String targetCol,
      String groupCol,
      String minCol,
      String maxCol) {
    return "SELECT "
        + colOrNull(kindCol)
        + ", "
        + colOrNull(targetCol)
        + ", "
        + colOrNull(groupCol)
        + ", "
        + colOrNull(minCol)
        + ", "
        + colOrNull(maxCol)
        + " FROM ClassChangeItemInfo WHERE "
        + idCol
        + " = ? LIMIT 1";
  }

  private static String colOrNull(String columnName) {
    return columnName == null ? "NULL" : columnName;
  }

  private static VoucherRule parseSdbVoucherRow(
      String rawKind, String rawTargets, String rawGroup, Object rawMin, Object rawMax) {
    Set<String> parsedTargets = parseTargetBranches(rawTargets);
    L003VanillaLineageCatalog.VoucherKind kind = parseVoucherKind(rawKind, parsedTargets, rawGroup);
    Set<String> allowed = resolveAllowedBranches(kind, parsedTargets, rawGroup);
    if (allowed.isEmpty()) {
      throw new L003RejectionException(
          L003ErrorCode.NOT_A_CLASS_CHANGE_VOUCHER, "SDB voucher defines no valid target class");
    }
    int minLevel = parseBound(rawMin, UNBOUNDED_MIN_LEVEL);
    int maxLevel = parseBound(rawMax, L003VanillaLineageCatalog.UNBOUNDED_MAX_LEVEL);
    if (minLevel < UNBOUNDED_MIN_LEVEL || maxLevel < minLevel) {
      throw new L003RejectionException(
          L003ErrorCode.VOUCHER_LEVEL_OUT_OF_RANGE, "Invalid SDB voucher level range");
    }
    return new VoucherRule(RuleSource.SDB_CLASS_CHANGE_ITEM_INFO, kind, allowed, minLevel, maxLevel);
  }

  private static L003VanillaLineageCatalog.VoucherKind parseVoucherKind(
      String rawKind, Set<String> parsedTargets, String rawGroup) {
    if (rawKind != null && !rawKind.isBlank()) {
      String norm = rawKind.trim().toUpperCase(Locale.ROOT);
      if ("GROUP".equals(norm)) {
        return L003VanillaLineageCatalog.VoucherKind.GROUP;
      }
      if ("TARGET".equals(norm)) {
        return L003VanillaLineageCatalog.VoucherKind.TARGET;
      }
      throw new L003RejectionException(
          L003ErrorCode.NOT_A_CLASS_CHANGE_VOUCHER, "Unsupported SDB voucher kind: " + rawKind);
    }
    if (parsedTargets.size() > 1 || (rawGroup != null && !rawGroup.isBlank())) {
      return L003VanillaLineageCatalog.VoucherKind.GROUP;
    }
    return L003VanillaLineageCatalog.VoucherKind.TARGET;
  }

  private static Set<String> parseTargetBranches(String rawTargets) {
    var result = new HashSet<String>();
    if (rawTargets == null || rawTargets.isBlank()) {
      return result;
    }
    for (String token : rawTargets.split("[,|;\\s]+")) {
      String branch = L003VanillaLineageCatalog.stripExSuffix(token);
      if (!branch.isBlank()) {
        result.add(branch);
      }
    }
    return result;
  }

  private static Set<String> resolveAllowedBranches(
      L003VanillaLineageCatalog.VoucherKind kind, Set<String> parsedTargets, String rawGroup) {
    var result = new HashSet<String>(parsedTargets);
    if (result.isEmpty() && kind == L003VanillaLineageCatalog.VoucherKind.GROUP && rawGroup != null) {
      result.addAll(L003VanillaLineageCatalog.branchesForFamily(rawGroup));
    }
    if (kind == L003VanillaLineageCatalog.VoucherKind.TARGET && result.size() > 1) {
      throw new L003RejectionException(
          L003ErrorCode.NOT_A_CLASS_CHANGE_VOUCHER, "Target voucher cannot list multiple classes");
    }
    return Set.copyOf(result);
  }

  private static int parseBound(Object rawValue, int defaultValue) {
    if (rawValue == null) {
      return defaultValue;
    }
    int parsed;
    if (rawValue instanceof Number num) {
      parsed = num.intValue();
    } else {
      String text = rawValue.toString().trim();
      if (text.isEmpty()) {
        return defaultValue;
      }
      try {
        parsed = Integer.parseInt(text);
      } catch (NumberFormatException invalid) {
        throw new L003RejectionException(
            L003ErrorCode.VOUCHER_LEVEL_OUT_OF_RANGE, "Non-numeric voucher level bound: " + text);
      }
    }
    return parsed <= 0 ? defaultValue : parsed;
  }

  private static void verifyLevelAndTarget(
      VoucherRule rule, L003ClassLineagePolicy.LineageDecision lineage, String itemId) {
    int level = lineage.characterLevel();
    if (level < rule.minLevel() || level > rule.maxLevel()) {
      throw new L003RejectionException(
          L003ErrorCode.VOUCHER_LEVEL_OUT_OF_RANGE,
          "Character level "
              + level
              + " outside voucher ["
              + rule.minLevel()
              + ","
              + rule.maxLevel()
              + "] for "
              + itemId);
    }
    String targetBaseBranch = L003VanillaLineageCatalog.stripExSuffix(lineage.nextClassId());
    if (!rule.allowedBaseBranches().contains(targetBaseBranch)) {
      throw new L003RejectionException(
          L003ErrorCode.VOUCHER_TARGET_MISMATCH,
          "Voucher " + itemId + " does not permit target class " + lineage.nextClassId());
    }
  }

  private static Map<String, String> readTableColumns(Connection conn, String tableName)
      throws SQLException {
    var columns = new HashMap<String, String>();
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(" + tableName + ")");
        ResultSet rows = ps.executeQuery()) {
      while (rows.next()) {
        String name = rows.getString("name");
        if (name != null && !name.isBlank()) {
          columns.put(name.toLowerCase(Locale.ROOT), name);
        }
      }
    }
    return columns;
  }

  private static String pickColumn(Map<String, String> columns, String... candidates) {
    for (String candidate : candidates) {
      String actual = columns.get(candidate);
      if (actual != null) {
        return actual;
      }
    }
    return null;
  }
}
