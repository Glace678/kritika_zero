// 【模块职责】在单一 SQLite WAL 只读事务快照内原子加载金库状态、首页物品、属性预览与未过期物品锁。
// 【上游入口与下游输出】供 BankSync.initializeBank 接线调用；只读查询 game_character、p8_bank_account、p8_bank_item、p8_bank_item_status 与 p12_bank_item_lock。
// 【线程模型与不变量】通过 BEGIN DEFERRED 建立单事务 WAL 只读快照，绝不获取写锁；同一快照内 pageItems、statuses 与 activeLocks 严格来自同一提交版本。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L079_BankInitLockSnapshotGuardTest 验证 600 次并发采样零撕裂及缺表/冷启动兜底。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.economy.BankService;
import org.jfzr.economy.BankService.BankItem;
import org.jfzr.economy.BankService.BankState;

/**
 * Single-transaction WAL read-snapshot guard for bank initialization with active item locks.
 *
 * <p>Eliminates snapshot tearing between {@code BankService.initializeSnapshot} and {@code
 * BankService.activeLocks} by reading ownerKey, bank state, page-0 items, item status previews, and
 * active locks on one {@code Connection} inside a single {@code BEGIN DEFERRED} transaction.
 */
public final class L079_BankInitLockSnapshotGuard {
  private static final int MIN_CATEGORY = 0;
  private static final int MAX_CATEGORY = 4;
  private static final long DEFAULT_GOLD = 0L;

  public record BankItemStatusPreview(Map<String, Float> status, Map<String, Float> enhanceFactors) {
    public static final BankItemStatusPreview EMPTY = new BankItemStatusPreview(Map.of(), Map.of());

    public BankItemStatusPreview {
      status = copySortedMap(status);
      enhanceFactors = copySortedMap(enhanceFactors);
    }

    private static Map<String, Float> copySortedMap(Map<String, Float> source) {
      if (source == null || source.isEmpty()) {
        return Map.of();
      }
      return Collections.unmodifiableMap(new TreeMap<>(source));
    }
  }

  public record AtomicBankInitWithLocks(
      BankState state,
      int pageCapacity,
      List<BankItem> pageItems,
      Map<Long, BankItemStatusPreview> statuses,
      List<InventoryActionDao.BankItemLock> activeLocks) {
    public AtomicBankInitWithLocks {
      Objects.requireNonNull(state, "state");
      pageItems = pageItems == null ? List.of() : List.copyOf(pageItems);
      statuses =
          statuses == null || statuses.isEmpty()
              ? Map.of()
              : Collections.unmodifiableMap(new LinkedHashMap<>(statuses));
      activeLocks = activeLocks == null ? List.of() : List.copyOf(activeLocks);
    }
  }

  private record AccountRow(long gold, int capacity) {}

  private L079_BankInitLockSnapshotGuard() {}

  public static AtomicBankInitWithLocks readAtomicInitWithLocks(
      Database db, long characterId, int category) throws SQLException {
    return readAtomicInitWithLocks(db, characterId, category, System.currentTimeMillis());
  }

  /**
   * Loads a point-in-time consistent bank initialization snapshot including active item locks using
   * a single SQLite {@code BEGIN DEFERRED} read-only transaction.
   */
  public static AtomicBankInitWithLocks readAtomicInitWithLocks(
      Database db, long characterId, int category, long nowMillis) throws SQLException {
    Objects.requireNonNull(db, "db");
    if (category < MIN_CATEGORY || category > MAX_CATEGORY) {
      throw new IllegalArgumentException("Invalid BankCategory: " + category);
    }

    try (Connection connection = db.open();
        Statement tx = connection.createStatement()) {
      tx.execute("BEGIN DEFERRED");
      try {
        AtomicBankInitWithLocks snapshot =
            readSnapshotInTx(connection, characterId, category, nowMillis);
        tx.execute("COMMIT");
        return snapshot;
      } catch (Exception | Error original) {
        rollbackQuietly(tx, original);
        throw original;
      }
    }
  }

  private static AtomicBankInitWithLocks readSnapshotInTx(
      Connection connection, long characterId, int category, long nowMillis) throws SQLException {
    long owner = resolveOwnerKey(connection, characterId, category);
    AccountRow account = loadAccountOrDefault(connection, owner, category);
    int pageCapacity = computePageCapacity(0, account.capacity());
    if (!tableExists(connection, "p8_bank_item")) {
      BankState emptyState = new BankState(category, account.gold(), account.capacity(), 0);
      return new AtomicBankInitWithLocks(emptyState, pageCapacity, List.of(), Map.of(), List.of());
    }
    int totalItems = countTotalItems(connection, owner, category);
    BankState state = new BankState(category, account.gold(), account.capacity(), totalItems);
    List<BankItem> pageItems = readPage0Items(connection, owner, category);
    Map<Long, BankItemStatusPreview> statuses = readBankStatusMap(connection, pageItems);
    List<InventoryActionDao.BankItemLock> activeLocks =
        InventoryActionDao.loadActiveBankLocks(connection, owner, category, nowMillis);
    return new AtomicBankInitWithLocks(state, pageCapacity, pageItems, statuses, activeLocks);
  }

  private static int computePageCapacity(int page, int capacity) {
    return Math.min(BankService.SLOTS_PER_PAGE, Math.max(0, capacity - page * BankService.SLOTS_PER_PAGE));
  }

  private static long resolveOwnerKey(Connection connection, long characterId, int category)
      throws SQLException {
    String sql = "SELECT account_id FROM game_character WHERE id=? AND delete_at IS NULL";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown character");
        }
        return category == 0 ? characterId : rows.getLong(1);
      }
    }
  }

  private static AccountRow loadAccountOrDefault(
      Connection connection, long ownerId, int category) throws SQLException {
    if (!tableExists(connection, "p8_bank_account")) {
      return new AccountRow(DEFAULT_GOLD, BankService.DEFAULT_CAPACITY);
    }
    String sql = "SELECT gold, capacity FROM p8_bank_account WHERE owner_id=? AND category=?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, ownerId);
      query.setInt(2, category);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return new AccountRow(DEFAULT_GOLD, BankService.DEFAULT_CAPACITY);
        }
        return new AccountRow(rows.getLong(1), rows.getInt(2));
      }
    }
  }

  private static int countTotalItems(Connection connection, long ownerId, int category)
      throws SQLException {
    String sql = "SELECT COUNT(*) FROM p8_bank_item WHERE owner_id=? AND category=?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, ownerId);
      query.setInt(2, category);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static List<BankItem> readPage0Items(Connection connection, long ownerId, int category)
      throws SQLException {
    boolean hasBoundCol = hasColumn(connection, "p8_bank_item", "is_bound");
    String boundExpr = hasBoundCol ? "COALESCE(is_bound,0)" : "0";
    String sql =
        "SELECT id,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,"
            + "durability,option_choice,"
            + boundExpr
            + " FROM p8_bank_item WHERE owner_id=? AND category=? AND page=0 ORDER BY slot";
    var items = new ArrayList<BankItem>();
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, ownerId);
      query.setInt(2, category);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          items.add(mapBankItem(rows));
        }
      }
    }
    return List.copyOf(items);
  }

  private static BankItem mapBankItem(ResultSet rows) throws SQLException {
    return new BankItem(
        rows.getLong(1),
        rows.getInt(2),
        rows.getInt(3),
        rows.getLong(4),
        rows.getString(5),
        rows.getInt(6),
        rows.getInt(7),
        rows.getString(8),
        rows.getDouble(9),
        rows.getString(10),
        rows.getInt(11));
  }

  private static Map<Long, BankItemStatusPreview> readBankStatusMap(
      Connection connection, List<BankItem> pageItems) throws SQLException {
    if (pageItems.isEmpty() || !tableExists(connection, "p8_bank_item_status")) {
      return Map.of();
    }
    List<Long> uniqueIds = collectPositiveIds(pageItems);
    if (uniqueIds.isEmpty()) {
      return Map.of();
    }
    String placeholders = String.join(",", Collections.nCopies(uniqueIds.size(), "?"));
    String sql =
        "SELECT bank_item_id,kind,status_key,value FROM p8_bank_item_status "
            + "WHERE bank_item_id IN ("
            + placeholders
            + ") AND kind IN ('STATUS','ENHANCE') ORDER BY bank_item_id,status_key";
    var statusByItem = new LinkedHashMap<Long, TreeMap<String, Float>>();
    var enhanceByItem = new LinkedHashMap<Long, TreeMap<String, Float>>();
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      for (int i = 0; i < uniqueIds.size(); i++) {
        query.setLong(i + 1, uniqueIds.get(i));
      }
      try (ResultSet rows = query.executeQuery()) {
        collectStatusRows(rows, statusByItem, enhanceByItem);
      }
    }
    return buildStatusPreviews(uniqueIds, statusByItem, enhanceByItem);
  }

  private static List<Long> collectPositiveIds(List<BankItem> items) {
    var uniqueIds = new ArrayList<Long>();
    var seen = new HashSet<Long>();
    for (BankItem item : items) {
      long id = item.id();
      if (id > 0L && seen.add(id)) {
        uniqueIds.add(id);
      }
    }
    return uniqueIds;
  }

  private static void collectStatusRows(
      ResultSet rows,
      Map<Long, TreeMap<String, Float>> statusByItem,
      Map<Long, TreeMap<String, Float>> enhanceByItem)
      throws SQLException {
    while (rows.next()) {
      long id = rows.getLong(1);
      String kind = rows.getString(2);
      String key = rows.getString(3);
      float value = (float) rows.getDouble(4);
      if ("STATUS".equals(kind)) {
        statusByItem.computeIfAbsent(id, k -> new TreeMap<>()).put(key, value);
      } else if ("ENHANCE".equals(kind)) {
        enhanceByItem.computeIfAbsent(id, k -> new TreeMap<>()).put(key, value);
      }
    }
  }

  private static Map<Long, BankItemStatusPreview> buildStatusPreviews(
      List<Long> uniqueIds,
      Map<Long, TreeMap<String, Float>> statusByItem,
      Map<Long, TreeMap<String, Float>> enhanceByItem) {
    var previews = new LinkedHashMap<Long, BankItemStatusPreview>();
    for (Long id : uniqueIds) {
      TreeMap<String, Float> status = statusByItem.get(id);
      TreeMap<String, Float> enhance = enhanceByItem.get(id);
      if (status != null || enhance != null) {
        previews.put(id, new BankItemStatusPreview(status, enhance));
      }
    }
    return Collections.unmodifiableMap(previews);
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean hasColumn(Connection connection, String tableName, String columnName)
      throws SQLException {
    try (Statement st = connection.createStatement();
        ResultSet rows = st.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString(2))) {
          return true;
        }
      }
      return false;
    }
  }

  private static void rollbackQuietly(Statement tx, Throwable original) {
    try {
      tx.execute("ROLLBACK");
    } catch (SQLException rollbackFailure) {
      original.addSuppressed(rollbackFailure);
    }
  }
}
