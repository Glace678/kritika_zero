// 【模块职责】提供仓库整理锁保护、合槽前锁校验、空槽迁移清锁与只读分页快照防线胶囊。
// 【上游入口与下游输出】供 BankService 在事务内单行接入，读写 p8_bank_account/p8_bank_item 与 p12_bank_item_lock。
// 【线程模型与不变量】事务内方法复用调用方连接不提交；只读快照使用 BEGIN DEFERRED 零写锁，仅缺账户行时回退初始化。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改锁策略或只读回退后运行 L087_BankRearrangeAndReadRaceTest 验证守恒与零忙锁。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.economy.BankService;
import org.jfzr.economy.BankService.BankItem;
import org.jfzr.economy.TradeModels;

/**
 * L087 仓库整理/合槽锁保护与只读分页快照防线胶囊。
 *
 * <p>所有业务拒绝统一抛出 {@link IllegalArgumentException}，与 {@code BankSync.handle} 失败映射保持一致。
 */
public final class L087_BankRearrangeAndReadGuard {
  private static final int MAX_PAGES = BankService.MAX_CAPACITY / BankService.SLOTS_PER_PAGE;
  private static final String TABLE_ACCOUNT = "p8_bank_account";
  private static final String TABLE_ITEM = "p8_bank_item";
  private static final String TABLE_STATUS = "p8_bank_item_status";
  private static final String TABLE_LOCK = "p12_bank_item_lock";

  /** 整理分页遇到活跃锁定物品时的处置策略。 */
  public enum LockedRearrangePolicy {
    /** 将活跃锁定道具固定在原槽位不动，仅紧凑重排未锁定道具至非锁定空闲槽位。 */
    PIN_IN_PLACE,
    /** 若重排会导致任意活跃锁定道具发生槽位变动，则直接抛出异常拒绝整理。 */
    REJECT_IF_MOVED
  }

  /** 只读分页快照中的道具属性预览，镜像 {@code BankLedgerRows.BankItemStatusPreview}。 */
  public record ItemStatusPreview(Map<String, Float> status, Map<String, Float> enhanceFactors) {
    public static final ItemStatusPreview EMPTY = new ItemStatusPreview(Map.of(), Map.of());
  }

  /** 只读分页快照结果，标注是否触发了新账户回退初始化。 */
  public record ReadOnlyPageSnapshot(
      int pageCapacity,
      List<BankItem> items,
      Map<Long, ItemStatusPreview> statuses,
      boolean initializedByFallback) {}

  private L087_BankRearrangeAndReadGuard() {}

  /** 事务内 1 行接线入口：默认使用当前时间与 {@link LockedRearrangePolicy#PIN_IN_PLACE} 策略整理分页。 */
  public static int rearrangePageGuarded(
      Connection conn, long ownerId, int category, int page, List<BankItem> existing)
      throws SQLException {
    return rearrangePageGuarded(
        conn, ownerId, category, page, existing, System.currentTimeMillis(), LockedRearrangePolicy.PIN_IN_PLACE);
  }

  /** 事务内整理仓库分页：活跃锁定道具（unlock_at_ms > nowMs）受策略保护，已过期锁正常参与重排。 */
  public static int rearrangePageGuarded(
      Connection conn, long ownerId, int category, int page,
      List<BankItem> existing, long nowMs, LockedRearrangePolicy policy)
      throws SQLException {
    Objects.requireNonNull(conn, "conn must not be null");
    Objects.requireNonNull(policy, "policy must not be null");
    validatePageAndCategory(page, category);
    if (existing == null || existing.isEmpty()) {
      return 0;
    }
    List<BankItem> sorted = new ArrayList<>(existing);
    sorted.sort(Comparator.comparingInt(BankItem::slot));
    Set<Long> lockedIds = loadActiveLockedItemIds(conn, ownerId, category, nowMs);
    if (policy == LockedRearrangePolicy.REJECT_IF_MOVED) {
      return rearrangeRejectIfLockedMoved(conn, ownerId, category, sorted, lockedIds);
    }
    return rearrangePinLockedInPlace(conn, ownerId, category, sorted, lockedIds);
  }

  /** 独立数据库级整理入口：在 {@code BEGIN IMMEDIATE} 事务中执行防线整理并返回整理后的分页道具列表。 */
  public static List<BankItem> rearrangePageGuarded(
      Database db, long characterId, int category, int page,
      long nowMs, LockedRearrangePolicy policy)
      throws Exception {
    Objects.requireNonNull(db, "db must not be null");
    Objects.requireNonNull(policy, "policy must not be null");
    validatePageAndCategory(page, category);
    new BankService(db).initialize(characterId, category);
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        List<BankItem> compacted = runRearrangeInTx(conn, characterId, category, page, nowMs, policy);
        tx.execute("COMMIT");
        return compacted;
      } catch (Exception | Error failure) {
        rollbackQuietly(tx, failure);
        throw failure;
      }
    }
  }

  /** 事务内 1 行接线入口：合槽写入已有银行槽位前校验目标物品未处于活跃锁定状态。 */
  public static void putItemMergeGuarded(
      Connection conn, long ownerId, int category, BankItem existing) throws SQLException {
    putItemMergeGuarded(conn, ownerId, category, existing, System.currentTimeMillis());
  }

  /** 事务内合槽锁校验：空槽直接放行；非空槽委托 {@link InventoryActionDao#requireBankItemUnlockedInTx}。 */
  public static void putItemMergeGuarded(
      Connection conn, long ownerId, int category, BankItem existing, long nowMs)
      throws SQLException {
    Objects.requireNonNull(conn, "conn must not be null");
    if (existing == null) {
      return;
    }
    InventoryActionDao.requireBankItemUnlockedInTx(conn, ownerId, category, existing.id(), nowMs);
  }

  /** 事务内 1 行接线入口：供 moveItemWithSnapshot 空槽分支清理已过期/跨类残留锁元数据。 */
  public static int cleanupMovedEmptySlotLockInTx(
      Connection conn, long fromOwner, int fromCategory, long toOwner, int toCategory,
      long bankItemId, boolean fullStackMove, long nowMs)
      throws SQLException {
    Objects.requireNonNull(conn, "conn must not be null");
    if (bankItemId <= 0L || !TradeModels.tableExists(conn, TABLE_LOCK)) {
      return 0;
    }
    InventoryActionDao.requireBankItemUnlockedInTx(conn, fromOwner, fromCategory, bankItemId, nowMs);
    if (!fullStackMove && fromOwner == toOwner && fromCategory == toCategory) {
      return 0;
    }
    String sql =
        "DELETE FROM p12_bank_item_lock WHERE bank_item_id = ? AND owner_id = ? "
            + "AND category = ? AND unlock_at_ms <= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, bankItemId);
      ps.setLong(2, fromOwner);
      ps.setInt(3, fromCategory);
      ps.setLong(4, nowMs);
      return ps.executeUpdate();
    }
  }

  /**
   * 只读分页快照（免写锁）：优先在 {@code BEGIN DEFERRED} 只读事务内读取账户容量与分页道具。
   * 仅当仓库表未建立或目标 {@code (owner_id, category)} 账户行不存在时，回退写初始化一次并重读。
   */
  public static ReadOnlyPageSnapshot pageSnapshotReadOnly(
      Database db, long characterId, int category, int page) throws Exception {
    Objects.requireNonNull(db, "db must not be null");
    validatePageAndCategory(page, category);
    ReadOnlyPageSnapshot fastPath = tryReadPageSnapshotDeferred(db, characterId, category, page, false);
    if (fastPath != null) {
      return fastPath;
    }
    new BankService(db).initialize(characterId, category);
    ReadOnlyPageSnapshot afterInit = tryReadPageSnapshotDeferred(db, characterId, category, page, true);
    if (afterInit == null) {
      throw new SQLException("Bank account initialization did not become visible");
    }
    return afterInit;
  }

  private static List<BankItem> runRearrangeInTx(
      Connection conn, long characterId, int category, int page,
      long nowMs, LockedRearrangePolicy policy)
      throws SQLException {
    long owner = resolveOwnerKey(conn, characterId, category);
    Integer capacity = queryAccountCapacity(conn, owner, category);
    if (capacity == null) {
      throw new SQLException("Bank account row missing after initialize");
    }
    requireUnlockedPage(page, capacity);
    List<BankItem> existing = readPageItems(conn, owner, category, page);
    rearrangePageGuarded(conn, owner, category, page, existing, nowMs, policy);
    return readPageItems(conn, owner, category, page);
  }

  private static int rearrangeRejectIfLockedMoved(
      Connection conn, long ownerId, int category, List<BankItem> sorted, Set<Long> lockedIds)
      throws SQLException {
    for (int nextSlot = 0; nextSlot < sorted.size(); nextSlot++) {
      BankItem item = sorted.get(nextSlot);
      if (lockedIds.contains(item.id()) && item.slot() != nextSlot) {
        throw new IllegalArgumentException(
            "Cannot rearrange locked bank item: bankItemId=" + item.id() + ", slot=" + item.slot());
      }
    }
    int moved = 0;
    for (int nextSlot = 0; nextSlot < sorted.size(); nextSlot++) {
      BankItem item = sorted.get(nextSlot);
      if (item.slot() != nextSlot) {
        compactSlotInTx(conn, ownerId, category, item, nextSlot);
        moved++;
      }
    }
    return moved;
  }

  private static int rearrangePinLockedInPlace(
      Connection conn, long ownerId, int category, List<BankItem> sorted, Set<Long> lockedIds)
      throws SQLException {
    Set<Integer> pinnedSlots = new HashSet<>();
    for (BankItem item : sorted) {
      if (lockedIds.contains(item.id())) {
        pinnedSlots.add(item.slot());
      }
    }
    int moved = 0;
    int nextSlot = 0;
    for (BankItem item : sorted) {
      if (lockedIds.contains(item.id())) {
        continue;
      }
      while (pinnedSlots.contains(nextSlot)) {
        nextSlot++;
      }
      if (item.slot() != nextSlot) {
        compactSlotInTx(conn, ownerId, category, item, nextSlot);
        moved++;
      }
      nextSlot++;
    }
    return moved;
  }

  private static void compactSlotInTx(
      Connection conn, long ownerId, int category, BankItem item, int nextSlot)
      throws SQLException {
    String sql =
        "UPDATE p8_bank_item SET slot = ? "
            + "WHERE id = ? AND owner_id = ? AND category = ? AND page = ? AND slot = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, nextSlot);
      ps.setLong(2, item.id());
      ps.setLong(3, ownerId);
      ps.setInt(4, category);
      ps.setInt(5, item.page());
      ps.setInt(6, item.slot());
      if (ps.executeUpdate() != 1) {
        throw new SQLException("Warehouse rearrangement did not move exactly one item");
      }
    }
  }

  private static Set<Long> loadActiveLockedItemIds(
      Connection conn, long ownerId, int category, long nowMs) throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_LOCK)) {
      return Set.of();
    }
    String sql =
        "SELECT bank_item_id FROM p12_bank_item_lock "
            + "WHERE owner_id = ? AND category = ? AND unlock_at_ms > ?";
    Set<Long> ids = new HashSet<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      ps.setLong(3, nowMs);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getLong(1));
        }
      }
    }
    return ids;
  }

  private static ReadOnlyPageSnapshot tryReadPageSnapshotDeferred(
      Database db, long characterId, int category, int page, boolean initializedByFallback)
      throws Exception {
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN DEFERRED");
      try {
        ReadOnlyPageSnapshot snapshot =
            readPageSnapshotInTx(conn, characterId, category, page, initializedByFallback);
        tx.execute("COMMIT");
        return snapshot;
      } catch (Exception | Error failure) {
        rollbackQuietly(tx, failure);
        throw failure;
      }
    }
  }

  private static ReadOnlyPageSnapshot readPageSnapshotInTx(
      Connection conn, long characterId, int category, int page, boolean initializedByFallback)
      throws SQLException {
    long owner = resolveOwnerKey(conn, characterId, category);
    if (!TradeModels.tableExists(conn, TABLE_ACCOUNT)
        || !TradeModels.tableExists(conn, TABLE_ITEM)) {
      return null;
    }
    Integer capacity = queryAccountCapacity(conn, owner, category);
    if (capacity == null) {
      return null;
    }
    requireUnlockedPage(page, capacity);
    List<BankItem> items = readPageItems(conn, owner, category, page);
    Map<Long, ItemStatusPreview> statuses = readStatusPreviews(conn, items);
    int remaining = Math.max(0, capacity - page * BankService.SLOTS_PER_PAGE);
    return new ReadOnlyPageSnapshot(
        Math.min(BankService.SLOTS_PER_PAGE, remaining), items, statuses, initializedByFallback);
  }

  private static long resolveOwnerKey(Connection conn, long characterId, int category)
      throws SQLException {
    String sql = "SELECT account_id FROM game_character WHERE id = ? AND delete_at IS NULL";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Unknown character");
        }
        return category == 0 ? characterId : rs.getLong(1);
      }
    }
  }

  private static Integer queryAccountCapacity(Connection conn, long ownerId, int category)
      throws SQLException {
    String sql = "SELECT capacity FROM p8_bank_account WHERE owner_id = ? AND category = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : null;
      }
    }
  }

  private static List<BankItem> readPageItems(
      Connection conn, long ownerId, int category, int page) throws SQLException {
    String boundExpr =
        TradeModels.columnExists(conn, TABLE_ITEM, "is_bound") ? "COALESCE(is_bound, 0)" : "0";
    String sql =
        "SELECT id, page, slot, item_row_id, item_id, stack_count, enhance_level, "
            + "grade, durability, option_choice, " + boundExpr
            + " FROM p8_bank_item WHERE owner_id = ? AND category = ? AND page = ? ORDER BY slot";
    List<BankItem> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      ps.setInt(3, page);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new BankItem(
              rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getLong(4), rs.getString(5),
              rs.getInt(6), rs.getInt(7), rs.getString(8), rs.getDouble(9), rs.getString(10),
              rs.getInt(11)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static Map<Long, ItemStatusPreview> readStatusPreviews(
      Connection conn, List<BankItem> items) throws SQLException {
    if (items.isEmpty() || !TradeModels.tableExists(conn, TABLE_STATUS)) {
      return Map.of();
    }
    List<Long> ids = items.stream().map(BankItem::id).filter(id -> id > 0L).distinct().toList();
    if (ids.isEmpty()) {
      return Map.of();
    }
    String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
    String sql =
        "SELECT bank_item_id, kind, status_key, value FROM p8_bank_item_status "
            + "WHERE bank_item_id IN (" + placeholders
            + ") AND kind IN ('STATUS', 'ENHANCE') ORDER BY bank_item_id, status_key";
    Map<Long, TreeMap<String, Float>> statusByItem = new LinkedHashMap<>();
    Map<Long, TreeMap<String, Float>> enhanceByItem = new LinkedHashMap<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < ids.size(); i++) {
        ps.setLong(i + 1, ids.get(i));
      }
      try (ResultSet rs = ps.executeQuery()) {
        collectStatusRows(rs, statusByItem, enhanceByItem);
      }
    }
    return buildStatusPreviews(ids, statusByItem, enhanceByItem);
  }

  private static void collectStatusRows(
      ResultSet rs,
      Map<Long, TreeMap<String, Float>> statusByItem,
      Map<Long, TreeMap<String, Float>> enhanceByItem)
      throws SQLException {
    while (rs.next()) {
      long id = rs.getLong(1);
      String kind = rs.getString(2);
      String key = rs.getString(3);
      float value = (float) rs.getDouble(4);
      if ("STATUS".equals(kind)) {
        statusByItem.computeIfAbsent(id, k -> new TreeMap<>()).put(key, value);
      } else if ("ENHANCE".equals(kind)) {
        enhanceByItem.computeIfAbsent(id, k -> new TreeMap<>()).put(key, value);
      }
    }
  }

  private static Map<Long, ItemStatusPreview> buildStatusPreviews(
      List<Long> ids,
      Map<Long, TreeMap<String, Float>> statusByItem,
      Map<Long, TreeMap<String, Float>> enhanceByItem) {
    Map<Long, ItemStatusPreview> out = new LinkedHashMap<>();
    for (Long id : ids) {
      TreeMap<String, Float> status = statusByItem.get(id);
      TreeMap<String, Float> enhance = enhanceByItem.get(id);
      if (status != null || enhance != null) {
        Map<String, Float> sMap = status == null ? Map.of() : Collections.unmodifiableMap(status);
        Map<String, Float> eMap = enhance == null ? Map.of() : Collections.unmodifiableMap(enhance);
        out.put(id, new ItemStatusPreview(sMap, eMap));
      }
    }
    return Collections.unmodifiableMap(out);
  }

  private static void validatePageAndCategory(int page, int category) {
    if (page < 0 || page >= MAX_PAGES) {
      throw new IllegalArgumentException("Invalid bank page");
    }
    if (category < 0 || category > 4) {
      throw new IllegalArgumentException("Invalid BankCategory: " + category);
    }
  }

  private static void requireUnlockedPage(int page, int capacity) {
    if ((long) page * BankService.SLOTS_PER_PAGE >= capacity) {
      throw new IllegalArgumentException("Bank page locked");
    }
  }

  private static void rollbackQuietly(Statement tx, Throwable original) {
    try {
      tx.execute("ROLLBACK");
    } catch (SQLException rollbackError) {
      original.addSuppressed(rollbackError);
    }
  }
}
