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
      boolean expired,
      String tabScope,
      String tabCode) {}

  private record VoucherRule(
      RuleSource source,
      L003VanillaLineageCatalog.VoucherKind kind,
      Set<String> allowedBaseBranches,
      int minLevel,
      int maxLevel) {}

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
    verifyRequiredTabMapSchema(conn);
    InventoryVoucherRow row = loadInventoryRow(conn, characterId, tab, slotIndex, expectedInventoryRowId);
    verifyInventoryState(row, characterId, tab, slotIndex);
    verifyItemInfoIntegrity(conn, row);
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

  private static void verifyRequiredTabMapSchema(Connection conn) throws SQLException {
    if (!TradeModels.tableExists(conn, "inventory_tab_map")
        || !TradeModels.columnExists(conn, "inventory_tab_map", "tab_value")
        || !TradeModels.columnExists(conn, "inventory_tab_map", "code")
        || !TradeModels.columnExists(conn, "inventory_tab_map", "scope")
        || !TradeModels.columnExists(conn, "ItemInfo", "InventoryTab")) {
      throw new L003RejectionException(
          L003ErrorCode.ITEM_METADATA_MISMATCH,
          "inventory_tab_map or ItemInfo.InventoryTab schema missing");
    }
  }

  private static InventoryVoucherRow loadInventoryRow(
      Connection conn, long characterId, int tab, int slotIndex, long expectedRowId)
      throws SQLException {
    boolean hasExpire = TradeModels.columnExists(conn, "character_inventory", "expire_time");
    String expireExpr =
        hasExpire
            ? "CASE WHEN COALESCE(trim(v.expire_time), '') = '' THEN 0 "
                + "WHEN julianday(v.expire_time) > julianday('now') THEN 0 ELSE 1 END"
            : "0";
    if (expectedRowId > 0L) {
      return loadByRowId(conn, expectedRowId, expireExpr);
    }
    return loadBySlot(conn, characterId, tab, slotIndex, expireExpr);
  }

  private static final String INV_SELECT_PREFIX =
      "SELECT v.id, v.character_id, v.tab, v.slot_index, v.item_id, v.item_row_id, "
          + "v.stack_count, v.equipped, ";
  private static final String INV_FROM_JOIN =
      ", m.scope, m.code FROM character_inventory v "
          + "LEFT JOIN inventory_tab_map m ON m.tab_value = v.tab ";

  private static InventoryVoucherRow loadByRowId(
      Connection conn, long expectedRowId, String expireExpr) throws SQLException {
    String sql = INV_SELECT_PREFIX + expireExpr + INV_FROM_JOIN + "WHERE v.id = ? LIMIT 2";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, expectedRowId);
      return readSingleRow(ps, L003ErrorCode.INVENTORY_SLOT_NOT_FOUND);
    }
  }

  private static InventoryVoucherRow loadBySlot(
      Connection conn, long characterId, int tab, int slotIndex, String expireExpr)
      throws SQLException {
    String sql =
        INV_SELECT_PREFIX
            + expireExpr
            + INV_FROM_JOIN
            + "WHERE v.character_id = ? AND v.tab = ? AND v.slot_index = ? LIMIT 2";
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
              rows.getLong(1), rows.getLong(2), rows.getInt(3), rows.getInt(4),
              rows.getString(5), rows.getLong(6), rows.getInt(7), rows.getInt(8),
              rows.getInt(9) != 0, rows.getString(10), rows.getString(11));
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
    if (row.tabScope() == null || row.tabCode() == null) {
      throw new L003RejectionException(
          L003ErrorCode.ITEM_METADATA_MISMATCH, "Unmapped inventory tab: " + row.tab());
    }
    if (!"ROLE".equals(row.tabScope())) {
      throw new L003RejectionException(
          L003ErrorCode.INVENTORY_OWNERSHIP_MISMATCH,
          "Voucher must reside in ROLE inventory scope, got " + row.tabScope());
    }
    if ("PENDING".equals(row.tabCode())) {
      throw new L003RejectionException(
          L003ErrorCode.ITEM_METADATA_MISMATCH, "PENDING inventory tab is forbidden for vouchers");
    }
  }

  private static void verifyItemInfoIntegrity(Connection conn, InventoryVoucherRow row)
      throws SQLException {
    boolean hasRowId = TradeModels.columnExists(conn, "ItemInfo", "row_id");
    if (hasRowId && row.itemRowId() <= 0L) {
      throw new L003RejectionException(
          L003ErrorCode.ITEM_METADATA_MISMATCH,
          "Non-positive item_row_id for " + row.itemId() + ": " + row.itemRowId());
    }
    String sql =
        hasRowId
            ? "SELECT 1 FROM character_inventory v "
                + "JOIN ItemInfo i ON i.row_id = v.item_row_id AND i.Id = v.item_id "
                + "JOIN inventory_tab_map m ON m.tab_value = v.tab AND m.code = i.InventoryTab "
                + "WHERE v.id = ? AND i.row_id = ? AND i.Id = ? "
                + "AND m.scope = 'ROLE' AND m.code <> 'PENDING' LIMIT 2"
            : "SELECT 1 FROM character_inventory v "
                + "JOIN ItemInfo i ON i.Id = v.item_id "
                + "JOIN inventory_tab_map m ON m.tab_value = v.tab AND m.code = i.InventoryTab "
                + "WHERE v.id = ? AND i.Id = ? "
                + "AND m.scope = 'ROLE' AND m.code <> 'PENDING' LIMIT 2";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, row.rowId());
      if (hasRowId) {
        ps.setLong(2, row.itemRowId());
        ps.setString(3, row.itemId());
      } else {
        ps.setString(2, row.itemId());
      }
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next() || rows.next()) {
          throw new L003RejectionException(
              L003ErrorCode.ITEM_METADATA_MISMATCH,
              "ItemInfo or inventory_tab_map metadata mismatch for " + row.itemId());
        }
      }
    }
  }

  private static VoucherRule resolveVoucherRule(Connection conn, String itemId)
      throws SQLException {
    if (TradeModels.tableExists(conn, "ClassChangeItemInfo")) {
      return resolveFromSdbTable(conn, itemId);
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
          throw new L003RejectionException(
              L003ErrorCode.NOT_A_CLASS_CHANGE_VOUCHER,
              "Item not found in ClassChangeItemInfo: " + itemId);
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
    L003VanillaLineageCatalog.VoucherKind kind = parseVoucherKind(rawKind, rawTargets, rawGroup);
    Set<String> allowed = parseAllowedBranches(kind, rawTargets, rawGroup);
    if (allowed.isEmpty()) {
      throw new L003RejectionException(
          L003ErrorCode.NOT_A_CLASS_CHANGE_VOUCHER, "SDB voucher defines no valid target class");
    }
    int minLevel = parseBound(rawMin, L003VanillaLineageCatalog.DEFAULT_MIN_LEVEL);
    int maxLevel = parseBound(rawMax, L003VanillaLineageCatalog.UNBOUNDED_MAX_LEVEL);
    if (minLevel < L003VanillaLineageCatalog.DEFAULT_MIN_LEVEL || maxLevel < minLevel) {
      throw new L003RejectionException(
          L003ErrorCode.VOUCHER_LEVEL_OUT_OF_RANGE, "Invalid SDB voucher level range");
    }
    return new VoucherRule(RuleSource.SDB_CLASS_CHANGE_ITEM_INFO, kind, allowed, minLevel, maxLevel);
  }

  private static L003VanillaLineageCatalog.VoucherKind parseVoucherKind(
      String rawKind, String rawTargets, String rawGroup) {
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
    if (rawGroup != null && !rawGroup.isBlank() && (rawTargets == null || rawTargets.isBlank())) {
      return L003VanillaLineageCatalog.VoucherKind.GROUP;
    }
    return L003VanillaLineageCatalog.VoucherKind.TARGET;
  }

  private static Set<String> parseAllowedBranches(
      L003VanillaLineageCatalog.VoucherKind kind, String rawTargets, String rawGroup) {
    var result = new HashSet<String>();
    if (rawTargets != null && !rawTargets.isBlank()) {
      for (String token : rawTargets.split("[,|;\\s]+")) {
        String branch = L003VanillaLineageCatalog.stripExSuffix(token);
        if (!branch.isBlank()) {
          result.add(branch);
        }
      }
    }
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
    if (rawValue instanceof Number num) {
      return num.intValue();
    }
    String text = rawValue.toString().trim();
    if (text.isEmpty()) {
      return defaultValue;
    }
    try {
      return Integer.parseInt(text);
    } catch (NumberFormatException invalid) {
      throw new L003RejectionException(
          L003ErrorCode.VOUCHER_LEVEL_OUT_OF_RANGE, "Non-numeric voucher level bound: " + text);
    }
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
