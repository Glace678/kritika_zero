// 【模块职责】维护家园种植与钓鱼奖励在 character_inventory 中的列映射、容量保护与原子消耗。
// 【上游入口与下游输出】Phase9HomesteadActivities 在写事务内调用；直接读写 character_inventory。
// 【线程模型与不变量】不自行提交事务；满包或消耗不足抛出 IllegalArgumentException 触发外层回滚。
// 【修改后的验证入口】运行 Phase9EndgameAndWaterRegression、PhaseFLifeGmRegression 与 LoopG06HomesteadLifecycleRegression。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.util.InventoryTabIndex;
import org.jfzr.util.SlotKey;

final class HomesteadInventoryBridge {
  private static final int DEFAULT_MAX_STACK = 9999;
  private static final String DEFAULT_MAIL_TITLE = "系统奖励发放";
  private static final String DEFAULT_MAIL_CONTENT = "背包空间不足，奖励已通过系统邮件发送，请及时查收。";
  private static final String SINGLE_SOURCE_SAVEPOINT = "p9_single_source_give";

  private record ItemMeta(
      long rowId, int maxStack, double durability, String inventoryTab, String grade) {}

  private record RewardMailMeta(
      long rowId, int tab, String scope, int maxStack, String grade, double durability) {}

  private record StackRow(long rowId, int stackCount) {}

  private HomesteadInventoryBridge() {}

  static void grantSingleSourceItem(
      Connection connection,
      Phase9Endgame game,
      long owner,
      String itemId,
      int count,
      String fallbackTabCode,
      String fallbackGrade,
      String mailSourceKey,
      String mailTitle,
      String mailContent)
      throws Exception {
    Phase9Endgame.require(owner > 0 && itemId != null && !itemId.isBlank() && count > 0);
    if (itemId.startsWith("P9_")) {
      game.credit(connection, itemId, count);
      return;
    }
    RewardMailMeta rewardMeta = resolveAuthoritativeRewardMeta(connection, itemId);
    if (rewardMeta != null) {
      grantViaRewardInventoryOrMail(
          connection, owner, itemId, count, rewardMeta, mailSourceKey, mailTitle, mailContent);
      return;
    }
    if (hasTable(connection, "character_inventory")) {
      grantItem(connection, owner, itemId, fallbackTabCode, fallbackGrade, count);
      return;
    }
    game.credit(connection, itemId, count);
  }

  private static void grantViaRewardInventoryOrMail(
      Connection connection,
      long owner,
      String itemId,
      int count,
      RewardMailMeta meta,
      String mailSourceKey,
      String mailTitle,
      String mailContent)
      throws Exception {
    execSavepoint(connection, "SAVEPOINT " + SINGLE_SOURCE_SAVEPOINT);
    try {
      RewardInventory.give(connection, owner, itemId, count);
      execSavepoint(connection, "RELEASE SAVEPOINT " + SINGLE_SOURCE_SAVEPOINT);
    } catch (RewardInventory.Full full) {
      rollbackSavepoint(connection, SINGLE_SOURCE_SAVEPOINT);
      deliverFallbackMail(
          connection, owner, itemId, count, meta, mailSourceKey, mailTitle, mailContent, full);
    } catch (Exception ex) {
      rollbackSavepoint(connection, SINGLE_SOURCE_SAVEPOINT);
      throw ex;
    }
  }

  private static void deliverFallbackMail(
      Connection connection,
      long owner,
      String itemId,
      int count,
      RewardMailMeta meta,
      String mailSourceKey,
      String mailTitle,
      String mailContent,
      RewardInventory.Full full)
      throws Exception {
    if (!hasTable(connection, "track2_mail")) {
      throw full;
    }
    Phase9Endgame.require(mailSourceKey != null && !mailSourceKey.isBlank());
    ensureMailDeliveryTable(connection);
    String title = mailTitle == null || mailTitle.isBlank() ? DEFAULT_MAIL_TITLE : mailTitle;
    String content =
        mailContent == null || mailContent.isBlank() ? DEFAULT_MAIL_CONTENT : mailContent;
    int maxStack = Math.max(1, meta.maxStack());
    String grade = meta.grade() == null || meta.grade().isBlank() ? "LOW" : meta.grade().trim();
    int remaining = count;
    int part = 0;
    while (remaining > 0) {
      int chunk = Math.min(remaining, maxStack);
      long uid = TradeModels.allocateSplitUid(connection);
      EscrowedItemSpec spec =
          new EscrowedItemSpec(
              uid, uid, itemId, meta.rowId(), grade, meta.durability(), chunk, 0, null, meta.tab(), 0);
      String key = part == 0 ? mailSourceKey : mailSourceKey + ":" + part;
      MailService.deliverEscrowedItem(
          connection, owner, key, title, content, 0, 0L, 0L, null, "SYSTEM", spec);
      remaining -= chunk;
      part++;
    }
  }

  private static RewardMailMeta resolveAuthoritativeRewardMeta(Connection connection, String itemId)
      throws SQLException {
    if (!hasRewardInventorySchema(connection)) {
      return null;
    }
    String sql =
        "SELECT i.row_id,m.tab_value,m.scope,i.MaxStackCount,i.Grade,i.EquipInfo_MaxDurability"
            + " FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab"
            + " AND m.code<>'PENDING' WHERE i.Id=? ORDER BY i.row_id LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String scope = rs.getString(3);
        if ("ROLE".equals(scope)
            && (!hasTable(connection, "InventoryExtendLevelInfo")
                || !hasGeneralCapacityConfig(connection))) {
          return null;
        }
        return new RewardMailMeta(
            rs.getLong(1),
            rs.getInt(2),
            scope,
            Math.max(1, rs.getInt(4)),
            rs.getString(5),
            rs.getDouble(6));
      }
    }
  }

  private static boolean hasRewardInventorySchema(Connection connection) throws SQLException {
    if (!hasTable(connection, "ItemInfo")
        || !hasTable(connection, "inventory_tab_map")
        || !hasTable(connection, "character_inventory")
        || !hasTable(connection, "character_inventory_expansion")) {
      return false;
    }
    Set<String> invCols = tableColumns(connection, "character_inventory");
    Set<String> itemCols = tableColumns(connection, "ItemInfo");
    Set<String> tabCols = tableColumns(connection, "inventory_tab_map");
    return invCols.containsAll(
            Set.of(
                "id",
                "character_id",
                "slot_key",
                "slot_index",
                "item_serial",
                "item_serial_hi",
                "item_id",
                "item_row_id",
                "grade",
                "durability",
                "stack_count",
                "equipped",
                "tab",
                "option_choice"))
        && itemCols.containsAll(
            Set.of(
                "row_id",
                "id",
                "inventorytab",
                "maxstackcount",
                "maxpossessionlimit",
                "grade",
                "equipinfo_maxdurability"))
        && tabCols.containsAll(Set.of("code", "tab_value", "scope"));
  }

  private static void ensureMailDeliveryTable(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
              + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + "source_key TEXT NOT NULL,"
              + "mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
              + "PRIMARY KEY(owner,source_key))");
    }
  }

  private static void execSavepoint(Connection connection, String sql) throws SQLException {
    try (Statement st = connection.createStatement()) {
      st.execute(sql);
    }
  }

  private static void rollbackSavepoint(Connection connection, String name) throws SQLException {
    execSavepoint(connection, "ROLLBACK TO SAVEPOINT " + name);
    execSavepoint(connection, "RELEASE SAVEPOINT " + name);
  }

  static void grantItem(
      Connection connection, long owner, String itemId, String tabCode, String grade, int count)
      throws Exception {
    Phase9Endgame.require(owner > 0 && itemId != null && !itemId.isBlank() && count > 0);
    if (!hasTable(connection, "character_inventory")) {
      // Minimal test schemas (e.g. Phase18PlantDisplayProof) omit character_inventory;
      // p9_goods remains the authoritative ledger in those environments.
      return;
    }
    Set<String> cols = inventoryColumns(connection);
    if (!cols.contains("character_id") || !cols.contains("item_id")) {
      throw new IllegalStateException(
          "character_inventory missing required columns: character_id, item_id");
    }
    ItemMeta meta = resolveItemMeta(connection, itemId);
    String effectiveGrade = resolveGrantGrade(meta.grade(), grade);
    int tab = resolveTabForCode(connection, meta.inventoryTab(), tabCode);
    int capacity = resolveCapacity(connection, owner, tab);
    if (!cols.contains("slot_index") || !cols.contains("tab")) {
      grantMinimal(
          connection, cols, owner, itemId, tabCode, effectiveGrade, count, capacity, meta.maxStack());
      return;
    }
    grantSlotted(
        connection, cols, owner, itemId, tab, tabCode, effectiveGrade, count, capacity, meta);
  }

  static boolean consumeItemById(Connection connection, long owner, String itemId, int count)
      throws SQLException {
    return consumeItemById(connection, owner, itemId, count, -1L);
  }

  static boolean consumeItemById(
      Connection connection, long owner, String itemId, int count, long nowEpochSeconds)
      throws SQLException {
    Phase9Endgame.require(owner > 0 && itemId != null && !itemId.isBlank() && count > 0);
    Set<String> cols = inventoryColumns(connection);
    if (cols.isEmpty() || !cols.contains("character_id") || !cols.contains("item_id")) {
      return false;
    }
    StackRow target = findConsumableRow(connection, cols, owner, itemId, count, -1, nowEpochSeconds);
    if (target == null) {
      return false;
    }
    deductRow(connection, target, count);
    return true;
  }

  static boolean consumeBaitById(
      Connection connection, long owner, String itemId, int count, long nowEpochSeconds)
      throws SQLException {
    Phase9Endgame.require(owner > 0 && itemId != null && !itemId.isBlank() && count > 0);
    Set<String> cols = inventoryColumns(connection);
    if (cols.isEmpty() || !cols.contains("character_id") || !cols.contains("item_id")) {
      return false;
    }
    int tabFilter = cols.contains("tab") ? resolveTabValue(connection, "CONSUME_TAB") : -1;
    StackRow target =
        findConsumableRow(connection, cols, owner, itemId, count, tabFilter, nowEpochSeconds);
    if (target == null) {
      return false;
    }
    deductRow(connection, target, count);
    return true;
  }

  static String consumeDefaultBait(
      Connection connection, long owner, String root, long nowEpochSeconds) throws SQLException {
    Phase9Endgame.require(owner > 0);
    Set<String> cols = inventoryColumns(connection);
    Phase9Endgame.require(cols.contains("character_id") && cols.contains("item_id"));
    int tabFilter = cols.contains("tab") ? resolveTabValue(connection, "CONSUME_TAB") : -1;
    for (String baitId : HomesteadFishingCatalog.defaultBaitOrder(root)) {
      StackRow row = findConsumableRow(connection, cols, owner, baitId, 1, tabFilter, nowEpochSeconds);
      if (row != null) {
        deductRow(connection, row, 1);
        return baitId;
      }
    }
    return consumeFirstValidCatalogBait(connection, cols, owner, tabFilter, root, nowEpochSeconds);
  }

  private static String consumeFirstValidCatalogBait(
      Connection connection,
      Set<String> cols,
      long owner,
      int tabFilter,
      String root,
      long nowEpochSeconds)
      throws SQLException {
    boolean useTab = tabFilter >= 0 && cols.contains("tab");
    boolean useNow = cols.contains("expire_time") && nowEpochSeconds > 0L;
    String sql =
        "SELECT rowid,item_id,stack_count FROM character_inventory "
            + "WHERE character_id=? AND item_id LIKE '%Bait%' AND stack_count>=1"
            + (useTab ? " AND tab=?" : "")
            + (cols.contains("equipped") ? " AND equipped=0" : "")
            + expireClause(cols, useNow)
            + (cols.contains("slot_index") ? " ORDER BY slot_index,rowid" : " ORDER BY rowid");
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      int idx = 1;
      ps.setLong(idx++, owner);
      if (useTab) {
        ps.setInt(idx++, tabFilter);
      }
      if (useNow) {
        ps.setLong(idx, nowEpochSeconds);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String baitId = rs.getString(2);
          if (HomesteadFishingCatalog.isValidBaitItem(root, baitId)) {
            deductRow(connection, new StackRow(rs.getLong(1), rs.getInt(3)), 1);
            return baitId;
          }
        }
      }
    }
    throw new IllegalArgumentException("No valid fishing bait available");
  }

  static boolean consumeAnySeed(
      Connection connection, long owner, String plantId, String seedItemId) throws SQLException {
    if (consumeItemById(connection, owner, seedItemId, 1)) {
      return true;
    }
    return consumeItemById(connection, owner, plantId, 1);
  }

  static String consumeBaitAtSlot(Connection connection, long owner, int slotIndex)
      throws SQLException {
    return consumeBaitAtSlot(connection, owner, slotIndex, resolveTabValue(connection, "CONSUME_TAB"), -1L);
  }

  static String consumeBaitAtSlot(Connection connection, long owner, int slotIndex, int tab)
      throws SQLException {
    return consumeBaitAtSlot(connection, owner, slotIndex, tab, -1L);
  }

  static String consumeBaitAtSlot(
      Connection connection, long owner, int slotIndex, int tab, long nowEpochSeconds)
      throws SQLException {
    Phase9Endgame.require(owner > 0 && slotIndex >= 0 && tab >= 0);
    Set<String> cols = inventoryColumns(connection);
    Phase9Endgame.require(cols.contains("character_id") && cols.contains("item_id"));
    Phase9Endgame.require(cols.contains("slot_index"));
    boolean hasTab = cols.contains("tab");
    boolean useNow = cols.contains("expire_time") && nowEpochSeconds > 0L;
    String sql =
        "SELECT rowid,item_id,stack_count FROM character_inventory "
            + "WHERE character_id=? AND slot_index=?"
            + (hasTab ? " AND tab=?" : "")
            + " AND item_id LIKE '%Bait%' AND stack_count>=1"
            + (cols.contains("equipped") ? " AND equipped=0" : "")
            + expireClause(cols, useNow)
            + " ORDER BY rowid LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      int idx = 1;
      ps.setLong(idx++, owner);
      ps.setInt(idx++, slotIndex);
      if (hasTab) {
        ps.setInt(idx++, tab);
      }
      if (useNow) {
        ps.setLong(idx, nowEpochSeconds);
      }
      try (ResultSet rs = ps.executeQuery()) {
        Phase9Endgame.require(rs.next());
        StackRow row = new StackRow(rs.getLong(1), rs.getInt(3));
        String baitId = rs.getString(2);
        deductRow(connection, row, 1);
        return baitId;
      }
    }
  }

  static boolean isSlotOccupiedByInvalidBait(
      Connection connection, long owner, int slotIndex, String root, long nowEpochSeconds)
      throws SQLException {
    Set<String> cols = inventoryColumns(connection);
    if (!cols.contains("character_id") || !cols.contains("item_id") || !cols.contains("slot_index")) {
      return false;
    }
    boolean hasTab = cols.contains("tab");
    int consumeTab = hasTab ? resolveTabValue(connection, "CONSUME_TAB") : -1;
    boolean hasExpire = cols.contains("expire_time");
    boolean useNow = hasExpire && nowEpochSeconds > 0L;
    String expiredExpr = buildExpiredExpr(hasExpire, useNow);
    String sql =
        "SELECT item_id,stack_count,"
            + expiredExpr
            + " FROM character_inventory WHERE character_id=? AND slot_index=?"
            + (hasTab ? " AND tab=?" : "")
            + (cols.contains("equipped") ? " AND equipped=0" : "")
            + " ORDER BY rowid LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      int idx = 1;
      if (useNow) {
        ps.setLong(idx++, nowEpochSeconds);
      }
      ps.setLong(idx++, owner);
      ps.setInt(idx++, slotIndex);
      if (hasTab) {
        ps.setInt(idx, consumeTab);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        String itemId = rs.getString(1);
        int stack = rs.getInt(2);
        boolean expired = rs.getInt(3) != 0;
        return stack < 1 || expired || !HomesteadFishingCatalog.isValidBaitItem(root, itemId);
      }
    }
  }

  static int resolveTabValue(Connection connection, String tabCode) throws SQLException {
    int fallback = InventoryTabIndex.of(tabCode);
    if (!hasTable(connection, "inventory_tab_map")) {
      return fallback;
    }
    Set<String> mapCols = tableColumns(connection, "inventory_tab_map");
    if (!mapCols.contains("code") || !mapCols.contains("tab_value")) {
      return fallback;
    }
    String sql =
        "SELECT tab_value FROM inventory_tab_map WHERE code=? AND code<>'PENDING' LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, tabCode);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : fallback;
      }
    }
  }

  private static void grantMinimal(
      Connection connection,
      Set<String> cols,
      long owner,
      String itemId,
      String tabCode,
      String grade,
      int count,
      int capacity,
      int maxStack)
      throws SQLException {
    int limit = Math.max(1, maxStack);
    String normalizedGrade = normalizeGrantGrade(grade);
    String equipClause = cols.contains("equipped") ? " AND equipped=0" : "";
    StringBuilder findSql =
        new StringBuilder(
            "SELECT rowid,stack_count FROM character_inventory WHERE character_id=? AND item_id=?"
                + equipClause);
    List<Object> params = new ArrayList<>(4);
    params.add(owner);
    params.add(itemId);
    appendMergeFilter(cols, normalizedGrade, findSql, params);
    findSql.append(" AND stack_count<? ORDER BY rowid");
    params.add(limit);
    List<StackRow> stackable = queryStackRows(connection, findSql.toString(), params.toArray());
    int neededRows = requiredNewSlots(stackable, count, limit);
    if (neededRows > 0) {
      long used =
          Phase9Endgame.one(
              connection,
              "SELECT count(*) FROM character_inventory WHERE character_id=?" + equipClause,
              owner);
      if (used + neededRows > capacity) {
        throw new IllegalArgumentException("INVENTORY_FULL: tab=" + tabCode);
      }
    }
    int remaining = topUpRows(connection, stackable, count, limit);
    while (remaining > 0) {
      int put = Math.min(remaining, limit);
      insertMinimalRow(connection, cols, owner, itemId, normalizedGrade, put);
      remaining -= put;
    }
  }

  private static void grantSlotted(
      Connection connection,
      Set<String> cols,
      long owner,
      String itemId,
      int tab,
      String tabCode,
      String grade,
      int count,
      int capacity,
      ItemMeta meta)
      throws SQLException {
    int limit = Math.max(1, meta.maxStack());
    String normalizedGrade = normalizeGrantGrade(grade);
    StringBuilder findSql =
        new StringBuilder(
            "SELECT rowid,stack_count FROM character_inventory "
                + "WHERE character_id=? AND item_id=? AND tab=?");
    List<Object> params = new ArrayList<>(6);
    params.add(owner);
    params.add(itemId);
    params.add(tab);
    if (cols.contains("equipped")) {
      findSql.append(" AND equipped=0");
    }
    appendMergeFilter(cols, normalizedGrade, findSql, params);
    findSql.append(" AND slot_index>=0 AND slot_index<? AND stack_count<? ORDER BY slot_index,rowid");
    params.add(capacity);
    params.add(limit);
    List<StackRow> stackable = queryStackRows(connection, findSql.toString(), params.toArray());
    int neededSlots = requiredNewSlots(stackable, count, limit);
    List<Integer> freeSlots =
        neededSlots == 0
            ? List.of()
            : findFreeSlots(connection, cols, owner, tab, capacity, neededSlots);
    if (freeSlots.size() < neededSlots) {
      throw new IllegalArgumentException("INVENTORY_FULL: tab=" + tabCode);
    }
    int remaining = topUpRows(connection, stackable, count, limit);
    for (int slot : freeSlots) {
      if (remaining <= 0) {
        break;
      }
      int put = Math.min(remaining, limit);
      insertSlottedRow(connection, cols, owner, itemId, tab, slot, normalizedGrade, put, meta);
      remaining -= put;
    }
    Phase9Endgame.require(remaining == 0);
  }

  private static String resolveGrantGrade(String itemGrade, String fallbackGrade) {
    if (itemGrade != null && !itemGrade.isBlank()) {
      return itemGrade.trim();
    }
    return normalizeGrantGrade(fallbackGrade);
  }

  private static String normalizeGrantGrade(String grade) {
    return grade == null || grade.isBlank() ? "HIGH" : grade.trim();
  }

  private static void appendMergeFilter(
      Set<String> cols, String normalizedGrade, StringBuilder sql, List<Object> params) {
    if (cols.contains("expire_time")) {
      sql.append(" AND trim(coalesce(expire_time,''))=''");
    }
    if (cols.contains("grade")) {
      sql.append(" AND upper(trim(coalesce(grade,'')))=upper(?)");
      params.add(normalizedGrade);
    }
    if (cols.contains("enhance_level")) {
      sql.append(" AND coalesce(enhance_level,0)=0");
    }
    if (cols.contains("option_choice")) {
      sql.append(" AND trim(coalesce(option_choice,''))=''");
    }
  }

  private static void insertMinimalRow(
      Connection connection,
      Set<String> cols,
      long owner,
      String itemId,
      String normalizedGrade,
      int count)
      throws SQLException {
    List<String> names = new ArrayList<>();
    List<Object> values = new ArrayList<>();
    addColumn(names, values, "character_id", owner);
    addColumn(names, values, "item_id", itemId);
    addColumn(names, values, "stack_count", count);
    addOptional(cols, names, values, "equipped", 0);
    addOptional(cols, names, values, "grade", normalizedGrade);
    addOptional(cols, names, values, "enhance_level", 0);
    String placeholders = String.join(",", java.util.Collections.nCopies(names.size(), "?"));
    String sql =
        "INSERT INTO character_inventory("
            + String.join(",", names)
            + ") VALUES("
            + placeholders
            + ")";
    Phase9Endgame.require(Phase9Endgame.exec(connection, sql, values.toArray()) == 1);
  }

  private static int requiredNewSlots(List<StackRow> rows, int count, int maxStack) {
    long space = 0L;
    for (StackRow row : rows) {
      space += Math.max(0, maxStack - Math.max(0, row.stackCount()));
    }
    long overflow = Math.max(0L, (long) count - space);
    return overflow == 0L ? 0 : (int) ((overflow + maxStack - 1L) / maxStack);
  }

  private static int topUpRows(
      Connection connection, List<StackRow> rows, int count, int maxStack) throws SQLException {
    int remaining = count;
    for (StackRow row : rows) {
      if (remaining <= 0) {
        break;
      }
      int add = Math.min(remaining, Math.max(0, maxStack - Math.max(0, row.stackCount())));
      if (add <= 0) {
        continue;
      }
      Phase9Endgame.require(
          Phase9Endgame.exec(
                  connection,
                  "UPDATE character_inventory SET stack_count=stack_count+? WHERE rowid=?",
                  add,
                  row.rowId())
              == 1);
      remaining -= add;
    }
    return remaining;
  }

  private static List<StackRow> queryStackRows(
      Connection connection, String sql, Object... args) throws SQLException {
    List<StackRow> rows = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new StackRow(rs.getLong(1), rs.getInt(2)));
        }
      }
    }
    return rows;
  }

  private static List<Integer> findFreeSlots(
      Connection connection, Set<String> cols, long owner, int tab, int capacity, int needed)
      throws SQLException {
    Set<Integer> occupied = new HashSet<>();
    String equipClause = cols.contains("equipped") ? " AND equipped=0" : "";
    String sql =
        "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=?" + equipClause;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, tab);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int slot = rs.getInt(1);
          if (!rs.wasNull() && slot >= 0) {
            occupied.add(slot);
          }
        }
      }
    }
    List<Integer> free = new ArrayList<>(needed);
    for (int slot = 0; slot < capacity && free.size() < needed; slot++) {
      if (!occupied.contains(slot)) {
        free.add(slot);
      }
    }
    return free;
  }

  private static void insertSlottedRow(
      Connection connection,
      Set<String> cols,
      long owner,
      String itemId,
      int tab,
      int slot,
      String grade,
      int count,
      ItemMeta meta)
      throws SQLException {
    List<String> names = new ArrayList<>();
    List<Object> values = new ArrayList<>();
    addColumn(names, values, "character_id", owner);
    addOptional(cols, names, values, "slot_key", SlotKey.of(slot));
    addColumn(names, values, "slot_index", slot);
    if (cols.contains("item_serial")) {
      long serial = allocateSerial(connection, cols);
      addColumn(names, values, "item_serial", serial);
    }
    addOptional(cols, names, values, "item_serial_hi", 0);
    addColumn(names, values, "item_id", itemId);
    addOptional(cols, names, values, "item_row_id", meta.rowId());
    addOptional(cols, names, values, "grade", normalizeGrantGrade(grade));
    addOptional(cols, names, values, "enhance_level", 0);
    addOptional(cols, names, values, "durability", meta.durability());
    addColumn(names, values, "stack_count", count);
    addOptional(cols, names, values, "equipped", 0);
    addColumn(names, values, "tab", tab);
    String placeholders = String.join(",", java.util.Collections.nCopies(names.size(), "?"));
    String sql =
        "INSERT INTO character_inventory("
            + String.join(",", names)
            + ") VALUES("
            + placeholders
            + ")";
    Phase9Endgame.require(Phase9Endgame.exec(connection, sql, values.toArray()) == 1);
  }

  private static long allocateSerial(Connection connection, Set<String> cols) throws SQLException {
    if (cols.contains("item_serial_hi")) {
      return InventorySerialAllocator.nextLowSerial(connection);
    }
    return Phase9Endgame.one(
        connection, "SELECT coalesce(max(item_serial),0)+1 FROM character_inventory");
  }

  private static void addColumn(List<String> names, List<Object> values, String col, Object val) {
    names.add(col);
    values.add(val);
  }

  private static void addOptional(
      Set<String> cols, List<String> names, List<Object> values, String col, Object val) {
    if (cols.contains(col)) {
      names.add(col);
      values.add(val);
    }
  }

  private static String buildExpiredExpr(boolean hasExpire, boolean useNow) {
    if (!hasExpire) {
      return "0";
    }
    String nowExpr = useNow ? "julianday(?,'unixepoch')" : "julianday('now')";
    return "CASE WHEN trim(coalesce(expire_time,''))<>'' AND "
        + "(julianday(expire_time) IS NULL OR julianday(expire_time)<="
        + nowExpr
        + ") THEN 1 ELSE 0 END";
  }

  private static String expireClause(Set<String> cols, boolean useNow) {
    if (!cols.contains("expire_time")) {
      return "";
    }
    String nowExpr = useNow ? "julianday(?,'unixepoch')" : "julianday('now')";
    return " AND (trim(coalesce(expire_time,''))='' OR julianday(expire_time)>" + nowExpr + ")";
  }

  private static StackRow findConsumableRow(
      Connection connection,
      Set<String> cols,
      long owner,
      String itemId,
      int count,
      int tabFilter,
      long nowEpochSeconds)
      throws SQLException {
    boolean useTab = tabFilter >= 0 && cols.contains("tab");
    boolean useNow = cols.contains("expire_time") && nowEpochSeconds > 0L;
    String equipClause = cols.contains("equipped") ? " AND equipped=0" : "";
    String orderClause = cols.contains("slot_index") ? " ORDER BY slot_index,rowid" : " ORDER BY rowid";
    String sql =
        "SELECT rowid,stack_count FROM character_inventory "
            + "WHERE character_id=? AND item_id=? AND stack_count>=?"
            + (useTab ? " AND tab=?" : "")
            + equipClause
            + expireClause(cols, useNow)
            + orderClause
            + " LIMIT 1";
    List<Object> params = new ArrayList<>(5);
    params.add(owner);
    params.add(itemId);
    params.add(count);
    if (useTab) {
      params.add(tabFilter);
    }
    if (useNow) {
      params.add(nowEpochSeconds);
    }
    List<StackRow> rows = queryStackRows(connection, sql, params.toArray());
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private static void deductRow(Connection connection, StackRow row, int count)
      throws SQLException {
    if (row.stackCount() == count) {
      Phase9Endgame.require(
          Phase9Endgame.exec(
                  connection,
                  "DELETE FROM character_inventory WHERE rowid=? AND stack_count=?",
                  row.rowId(),
                  count)
              == 1);
      return;
    }
    Phase9Endgame.require(
        Phase9Endgame.exec(
                connection,
                "UPDATE character_inventory SET stack_count=stack_count-? "
                    + "WHERE rowid=? AND stack_count>=?",
                count,
                row.rowId(),
                count)
            == 1);
  }

  static int resolveTab(Connection connection, String itemId, String fallbackTabCode)
      throws SQLException {
    String itemTabCode =
        itemId == null || itemId.isBlank() ? null : resolveItemMeta(connection, itemId).inventoryTab();
    return resolveTabForCode(connection, itemTabCode, fallbackTabCode);
  }

  private static int resolveTabForCode(
      Connection connection, String itemTabCode, String fallbackTabCode) throws SQLException {
    if (hasTable(connection, "inventory_tab_map")) {
      Integer mapped = lookupTabValue(connection, itemTabCode);
      if (mapped != null) {
        return mapped;
      }
      Integer fallbackMapped = lookupTabValue(connection, fallbackTabCode);
      if (fallbackMapped != null) {
        return fallbackMapped;
      }
    }
    return InventoryTabIndex.of(fallbackTabCode);
  }

  private static Integer lookupTabValue(Connection connection, String code) throws SQLException {
    if (code == null || code.isBlank()) {
      return null;
    }
    String sql = "SELECT tab_value FROM inventory_tab_map WHERE code=? AND code<>'PENDING' LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, code.trim());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : null;
      }
    }
  }

  static int resolveCapacity(Connection connection, long owner, int tab) throws Exception {
    if (hasTable(connection, "inventory_tab_map")
        && hasTable(connection, "InventoryExtendLevelInfo")
        && hasTable(connection, "character_inventory_expansion")
        && hasGeneralCapacityConfig(connection)) {
      int cap = InventoryCapacityDao.capacity(connection, owner, tab);
      if (cap > 0) {
        return cap;
      }
    }
    return Math.max(1, FeatureConfig.INVENTORY_CAP);
  }

  private static boolean hasGeneralCapacityConfig(Connection connection) throws SQLException {
    if (!tableColumns(connection, "InventoryExtendLevelInfo").contains("src_file")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM InventoryExtendLevelInfo WHERE src_file='GeneralInfo_CN.xml' LIMIT 1";
    try (Statement st = connection.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next();
    }
  }

  private static ItemMeta resolveItemMeta(Connection connection, String itemId)
      throws SQLException {
    if (!hasTable(connection, "ItemInfo")) {
      return new ItemMeta(0L, DEFAULT_MAX_STACK, 100.0, null, null);
    }
    Set<String> cols = tableColumns(connection, "ItemInfo");
    if (!cols.contains("id")) {
      return new ItemMeta(0L, DEFAULT_MAX_STACK, 100.0, null, null);
    }
    String rowIdExpr = cols.contains("row_id") ? "coalesce(row_id,0)" : "0";
    String stackExpr = cols.contains("maxstackcount") ? "coalesce(MaxStackCount,9999)" : "9999";
    String durExpr =
        cols.contains("equipinfo_maxdurability") ? "coalesce(EquipInfo_MaxDurability,100)" : "100";
    String tabExpr = cols.contains("inventorytab") ? "InventoryTab" : "NULL";
    String gradeExpr = cols.contains("grade") ? "Grade" : "NULL";
    String orderClause = cols.contains("row_id") ? " ORDER BY row_id" : "";
    String sql =
        "SELECT "
            + rowIdExpr
            + ","
            + stackExpr
            + ","
            + durExpr
            + ","
            + tabExpr
            + ","
            + gradeExpr
            + " FROM ItemInfo WHERE Id=?"
            + orderClause
            + " LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new ItemMeta(0L, DEFAULT_MAX_STACK, 100.0, null, null);
        }
        int stack = rs.getInt(2);
        String invTab = rs.getString(4);
        String cleanTab = invTab == null || invTab.isBlank() ? null : invTab.trim();
        String itemGrade = rs.getString(5);
        String cleanGrade = itemGrade == null || itemGrade.isBlank() ? null : itemGrade.trim();
        return new ItemMeta(
            rs.getLong(1),
            stack > 0 ? stack : DEFAULT_MAX_STACK,
            rs.getDouble(3),
            cleanTab,
            cleanGrade);
      }
    }
  }

  private static boolean hasTable(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Set<String> inventoryColumns(Connection connection) throws SQLException {
    return tableColumns(connection, "character_inventory");
  }

  private static Set<String> tableColumns(Connection connection, String tableName)
      throws SQLException {
    Set<String> cols = new HashSet<>();
    try (Statement st = connection.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info('" + tableName + "')")) {
      while (rs.next()) {
        cols.add(rs.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }
}
