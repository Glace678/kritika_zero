// 【模块职责】定义双人交易与托管共享的数据记录、可交易性判定及原子库存辅助方法。
// 【上游入口与下游输出】供 TradeTransactionService、MailService 与 Phase9Auction 复用。
// 【线程模型与不变量】所有写入在调用方 BEGIN IMMEDIATE 事务内执行；UID 序列持久化防重启碰撞。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增资产或绑定规则时同步更新全部三个调用方并复测守恒。

package org.jfzr.economy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.util.SlotKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class TradeModels {
  private static final Logger log = LoggerFactory.getLogger(TradeModels.class);
  public static final String REJECT_MODIFIED_BOE_PROP = "jfzr.trade.rejectModifiedBoe";
  private static final Set<String> TRADABLE_BINDS = Set.of("NONE", "BIND_ON_EQUIP");
  private static final long SPLIT_UID_BASE = 0x5000000000000001L;
  private static final int BUSY_RETRY_LIMIT = 25;
  private static final long BUSY_RETRY_MS = 20L;

  public record TradeSession(
      String tradeId,
      long initiatorId,
      long partnerId,
      String targetName,
      String status,
      long firstConfirmerId,
      int version,
      long createdAt,
      long updatedAt,
      long offerUpdatedMs) {
    public TradeSession(
        String tradeId,
        long initiatorId,
        long partnerId,
        String targetName,
        String status,
        long firstConfirmerId,
        int version,
        long createdAt,
        long updatedAt) {
      this(
          tradeId,
          initiatorId,
          partnerId,
          targetName,
          status,
          firstConfirmerId,
          version,
          createdAt,
          updatedAt,
          0L);
    }
  }

  public record EscrowedItem(
      long escrowId,
      String tradeId,
      long ownerId,
      long itemUid,
      long originUid,
      String itemId,
      long itemRowId,
      String grade,
      double durability,
      int stackCount,
      int enhanceLevel,
      String optionChoice,
      int tab,
      int originSlot,
      String state) {}

  public record TradeCurrency(
      String tradeId, long ownerId, String asset, long amount, String state) {}

  public record RecoveryReport(
      int sessionsRolledBack, int itemsReturned, long goldReturned, long diaReturned) {}

  public record SettlementResult(
      String tradeId,
      String status,
      long initiatorGoldAfter,
      long partnerGoldAfter,
      long initiatorDiaAfter,
      long partnerDiaAfter,
      long diaFee,
      int itemsMovedToInitiator,
      int itemsMovedToPartner) {}

  public record EscrowedItemSpec(
      long itemUid,
      long originUid,
      String itemId,
      long itemRowId,
      String grade,
      double durability,
      int stackCount,
      int enhanceLevel,
      String optionChoice,
      int tab,
      int originSlot) {}

  private TradeModels() {}

  public static boolean isTradable(String bindType, String inventoryTab) {
    return isTradable(bindType, inventoryTab, false);
  }

  public static boolean isTradable(String bindType, String inventoryTab, boolean instanceBound) {
    if (instanceBound || inventoryTab == null || inventoryTab.isBlank()) {
      return false;
    }
    String tab = inventoryTab.trim().toUpperCase(Locale.ROOT);
    if ("QUEST_TAB".equals(tab) || "PENDING".equals(tab)) {
      return false;
    }
    if (bindType == null || bindType.isBlank()) {
      return false;
    }
    return TRADABLE_BINDS.contains(bindType.trim().toUpperCase(Locale.ROOT));
  }

  public static boolean isInstanceBoundForTrade(
      String bindType, int isBoundFlag, int enhanceLevel) {
    if (isBoundFlag != 0) {
      return true;
    }
    return enhanceLevel > 0
        && bindType != null
        && "BIND_ON_EQUIP".equalsIgnoreCase(bindType.trim())
        && "true".equalsIgnoreCase(System.getProperty(REJECT_MODIFIED_BOE_PROP));
  }

  public static long canonicalUid(long rowId, long itemSerial, long itemSerialHi) {
    long serial = (itemSerialHi << 32) | (itemSerial & 0xFFFFFFFFL);
    return serial != 0L ? serial : rowId;
  }

  public static boolean tableExists(Connection connection, String table) throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      stmt.setString(1, table);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  public static boolean columnExists(Connection connection, String table, String column)
      throws SQLException {
    try (Statement stmt = connection.createStatement();
        ResultSet rows = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rows.next()) {
        if (column.equals(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  public static long allocateSplitUid(Connection connection) throws SQLException {
    try (Statement stmt = connection.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS economy_uid_seq ("
              + "id INTEGER PRIMARY KEY CHECK(id=1), next_uid INTEGER NOT NULL)");
      stmt.execute(
          "INSERT OR IGNORE INTO economy_uid_seq(id,next_uid) VALUES(1," + SPLIT_UID_BASE + ")");
    }
    long uid;
    try (PreparedStatement stmt =
            connection.prepareStatement(
                "UPDATE economy_uid_seq SET next_uid=next_uid+1 WHERE id=1 RETURNING next_uid-1");
        ResultSet rows = stmt.executeQuery()) {
      if (!rows.next()) {
        throw new SQLException("Failed to allocate split UID");
      }
      uid = rows.getLong(1);
    }
    EscrowInventoryReceipts.requireSequence(connection, Math.addExact(uid, 1L));
    return uid;
  }

  public static int allocateFreeSlot(
      Connection connection, long ownerId, int tab, int preferredSlot) throws Exception {
    int capacity = InventoryDao.SLOT_COUNT;
    if (tableExists(connection, "inventory_tab_map")
        && tableExists(connection, "InventoryExtendLevelInfo")
        && tableExists(connection, "character_inventory_expansion")) {
      capacity = InventoryCapacityDao.capacity(connection, ownerId, tab);
    }
    if (capacity <= 0 || capacity > 4096) {
      throw new IllegalStateException("Invalid inventory capacity: " + capacity);
    }
    BitSet taken = occupiedSlots(connection, ownerId, tab, capacity);
    if (preferredSlot >= 0 && preferredSlot < capacity && !taken.get(preferredSlot)) {
      return preferredSlot;
    }
    int first = taken.nextClearBit(0);
    if (first >= capacity) {
      throw new RewardInventory.Full();
    }
    return first;
  }

  private static BitSet occupiedSlots(Connection connection, long ownerId, int tab, int capacity)
      throws SQLException {
    var taken = new BitSet(capacity);
    String sql =
        "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setInt(2, tab);
      try (ResultSet rows = stmt.executeQuery()) {
        collectOccupied(rows, taken, capacity);
      }
    }
    return taken;
  }

  private static void collectOccupied(ResultSet rows, BitSet taken, int capacity) throws SQLException {
    while (rows.next()) {
      int slot = rows.getInt(1);
      if (slot >= 0 && slot < capacity) {
        taken.set(slot);
      }
    }
  }

  public static boolean inventoryHasUid(Connection connection, long uid) throws SQLException {
    String sql =
        "SELECT 1 FROM character_inventory WHERE "
            + "COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)),0),id)=?"
            + " LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, uid);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  public static boolean mailHasHeldUid(Connection connection, long uid) throws SQLException {
    return queryUidExists(
        connection,
        "mail_attachments",
        "SELECT 1 FROM mail_attachments WHERE item_uid=? AND state='HELD' LIMIT 1",
        uid);
  }

  public static EscrowedItemSpec reallocateUidIfColliding(
      Connection connection, EscrowedItemSpec spec) throws SQLException {
    if (!inventoryHasUid(connection, spec.itemUid())) {
      return spec;
    }
    return allocateAndRekeyUid(connection, spec);
  }

  public static EscrowedItemSpec resolveNonCollidingUid(
      Connection connection, long escrowId, EscrowedItemSpec spec) throws SQLException {
    EscrowedItemSpec resolved = reallocateUidIfColliding(connection, spec);
    if (resolved.itemUid() == spec.itemUid()) {
      return resolved;
    }
    return persistReallocatedEscrowUid(
        connection, escrowId, spec.itemUid(), resolved, "inventory");
  }

  public static EscrowedItemSpec resolveNonCollidingUidForMail(
      Connection connection, long escrowId, EscrowedItemSpec spec) throws SQLException {
    if (!mailHasHeldUid(connection, spec.itemUid())) {
      return spec;
    }
    EscrowedItemSpec resolved = allocateAndRekeyUid(connection, spec);
    return persistReallocatedEscrowUid(
        connection, escrowId, spec.itemUid(), resolved, "mail_attachments");
  }

  private static EscrowedItemSpec allocateAndRekeyUid(
      Connection connection, EscrowedItemSpec spec) throws SQLException {
    long nextUid;
    do {
      nextUid = allocateSplitUid(connection);
    } while (inventoryHasUid(connection, nextUid) || escrowHasHeldUid(connection, nextUid));
    EscrowMetadataSnapshot.rekey(connection, spec.itemUid(), nextUid);
    return new EscrowedItemSpec(
        nextUid, spec.originUid(), spec.itemId(), spec.itemRowId(), spec.grade(),
        spec.durability(), spec.stackCount(), spec.enhanceLevel(), spec.optionChoice(),
        spec.tab(), spec.originSlot());
  }

  private static EscrowedItemSpec persistReallocatedEscrowUid(
      Connection connection, long escrowId, long oldUid, EscrowedItemSpec resolved, String reason)
      throws SQLException {
    int updated =
        EconomyTransaction.change(
            connection,
            "UPDATE trade_escrow_items SET item_uid=? WHERE escrow_id=? AND state='HELD'",
            resolved.itemUid(), escrowId);
    if (updated != 1) {
      throw new IllegalStateException("Failed to reallocate colliding escrow UID: " + escrowId);
    }
    log.warn(
        "Reallocated colliding trade escrow UID: escrowId={} oldUid={} newUid={} conflict={}",
        escrowId, oldUid, resolved.itemUid(), reason);
    return resolved;
  }

  private static boolean escrowHasHeldUid(Connection connection, long uid) throws SQLException {
    return queryUidExists(
            connection,
            "trade_escrow_items",
            "SELECT 1 FROM trade_escrow_items WHERE item_uid=? AND state='HELD' LIMIT 1",
            uid)
        || mailHasHeldUid(connection, uid)
        || queryUidExists(
            connection,
            "auction_listings",
            "SELECT 1 FROM auction_listings WHERE item_uid=? AND status='ACTIVE' LIMIT 1",
            uid)
        || EscrowMetadataSnapshot.hasSnapshot(connection, uid);
  }

  private static boolean queryUidExists(
      Connection connection, String table, String sql, long uid) throws SQLException {
    if (!tableExists(connection, table)) {
      return false;
    }
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, uid);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }


  public static int tryMergeRestoredStack(
      Connection connection, long ownerId, EscrowedItemSpec item) throws SQLException {
    if (item.stackCount() <= 0) {
      throw new IllegalArgumentException("Invalid escrowed item payload");
    }
    if (item.enhanceLevel() != 0) {
      return item.stackCount();
    }
    int maxStack = queryMaxStackCount(connection, item.itemRowId(), item.itemId());
    if (maxStack <= 1) {
      return item.stackCount();
    }
    int remaining = item.stackCount();
    for (long[] target : findMergeTargets(connection, ownerId, item, maxStack)) {
      if (remaining <= 0) {
        break;
      }
      int add = Math.min(remaining, maxStack - (int) target[1]);
      if (add <= 0) {
        continue;
      }
      int updated =
          EconomyTransaction.change(
              connection,
              "UPDATE character_inventory SET stack_count=stack_count+? "
                  + "WHERE id=? AND character_id=? AND stack_count=? AND equipped=0",
              add, target[0], ownerId, (int) target[1]);
      if (updated != 1) {
        throw new IllegalStateException("Inventory stack changed concurrently");
      }
      remaining -= add;
    }
    return remaining;
  }

  private static int queryMaxStackCount(Connection connection, long itemRowId, String itemId)
      throws SQLException {
    if (itemId == null || itemId.isBlank() || !tableExists(connection, "ItemInfo")) {
      return 1;
    }
    String sql = "SELECT COALESCE(MaxStackCount,1) FROM ItemInfo WHERE row_id=? AND Id=? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, itemRowId);
      stmt.setString(2, itemId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 1;
      }
    }
  }

  private static List<long[]> findMergeTargets(
      Connection connection, long ownerId, EscrowedItemSpec item, int maxStack) throws SQLException {
    String sql =
        "SELECT id,stack_count FROM character_inventory "
            + "WHERE character_id=? AND tab=? AND equipped=0 AND slot_index>=0 "
            + "AND item_id=? AND item_row_id=? AND COALESCE(grade,'LOW')=? "
            + "AND COALESCE(enhance_level,0)=0 AND COALESCE(option_choice,'')=? "
            + "AND expire_time IS NULL AND stack_count<? "
            + "ORDER BY CASE "
            + "WHEN COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)),0),id)=? THEN 0 "
            + "WHEN slot_index=? THEN 1 ELSE 2 END, slot_index ASC, id ASC";
    var targets = new ArrayList<long[]>();
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setInt(2, item.tab());
      stmt.setString(3, item.itemId());
      stmt.setLong(4, item.itemRowId());
      stmt.setString(5, item.grade() == null ? "LOW" : item.grade());
      stmt.setString(6, item.optionChoice() == null ? "" : item.optionChoice());
      stmt.setInt(7, maxStack);
      stmt.setLong(8, item.originUid());
      stmt.setInt(9, item.originSlot());
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          targets.add(new long[] {rows.getLong(1), rows.getInt(2)});
        }
      }
    }
    return targets;
  }

  public static void insertRestoredItem(
      Connection connection, long ownerId, EscrowedItemSpec item) throws Exception {
    if (item.itemUid() <= 0L || item.stackCount() <= 0) {
      throw new IllegalArgumentException("Invalid escrowed item payload");
    }
    if (inventoryHasUid(connection, item.itemUid())) {
      throw new IllegalStateException("Duplicate item UID already present: " + item.itemUid());
    }
    int slot = allocateFreeSlot(connection, ownerId, item.tab(), item.originSlot());
    String sql =
        "INSERT INTO character_inventory("
            + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
            + "grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
            + "VALUES(?,?,?,?,?,?,?,?,?,?,0,?,?,?) RETURNING id";
    long newRowId;
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setInt(2, SlotKey.of(slot));
      stmt.setInt(3, slot);
      stmt.setLong(4, item.itemUid() & 0xFFFFFFFFL);
      stmt.setLong(5, item.itemUid() >>> 32);
      stmt.setString(6, item.itemId());
      stmt.setLong(7, item.itemRowId());
      stmt.setString(8, item.grade());
      stmt.setDouble(9, item.durability());
      stmt.setInt(10, item.stackCount());
      stmt.setInt(11, item.tab());
      stmt.setInt(12, item.enhanceLevel());
      stmt.setString(13, item.optionChoice());
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Failed to restore escrowed item");
        }
        newRowId = rows.getLong(1);
      }
    }
    EscrowMetadataSnapshot.restore(connection, ownerId, newRowId, item.itemUid());
    EscrowInventoryReceipts.requireRestored(connection, ownerId, slot, item);
  }

  public static void discardEscrowMetadata(Connection connection, long itemUid)
      throws SQLException {
    if (itemUid <= 0L) {
      return;
    }
    EscrowMetadataSnapshot.discard(connection, itemUid);
  }

  public static EscrowedItemSpec extractItemForEscrow(
      Connection connection, long ownerId, int tab, int slotIndex, int count, long expectedUid)
      throws SQLException {
    if (ownerId <= 0 || tab < 0 || slotIndex < 0 || count <= 0) {
      throw new IllegalArgumentException("Invalid escrow item coordinates");
    }
    boolean hasIsBound = columnExists(connection, "character_inventory", "is_bound");
    String isBoundCol = hasIsBound ? "COALESCE(v.is_bound,0)" : "0";
    String sql =
        "SELECT v.id,v.item_serial,COALESCE(v.item_serial_hi,0),v.item_id,v.item_row_id,"
            + "COALESCE(v.grade,'LOW'),COALESCE(v.durability,0),v.stack_count,"
            + "COALESCE(v.enhance_level,0),v.option_choice,v.tab,v.slot_index,"
            + "v.expire_time,i.BindType,i.InventoryTab,"
            + isBoundCol
            + " FROM character_inventory v "
            + "JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id "
            + "WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0 LIMIT 2";
    InventoryRow row = querySingleInventoryRow(connection, sql, ownerId, tab, slotIndex);
    long uid = canonicalUid(row.rowId(), row.serial(), row.serialHi());
    if (expectedUid > 0L && expectedUid != uid) {
      throw new IllegalArgumentException("Forged or mismatched item UID");
    }
    boolean instanceBound = isInstanceBoundForTrade(row.bindType(), row.isBound(), row.enhance());
    if (row.expireTime() != null || !isTradable(row.bindType(), row.inventoryTab(), instanceBound)) {
      throw new IllegalArgumentException("Bound or non-tradable item");
    }
    if (count > row.held()) {
      throw new IllegalArgumentException("Insufficient stack count");
    }
    long escrowUid = count == row.held() ? uid : allocateSplitUid(connection);
    if (count == row.held()) {
      EscrowMetadataSnapshot.capture(connection, ownerId, row.rowId(), escrowUid);
    }
    deductInventoryRow(connection, ownerId, row.rowId(), row.held(), count);
    if (count == row.held()) {
      EscrowInventoryReceipts.requireRemoved(connection, row.rowId(), uid);
    } else if (!row.remaining(count).equals(querySingleInventoryRow(connection, sql, ownerId, tab, slotIndex))) {
      throw new SQLException("Escrow deduction did not retain the exact remaining item");
    }
    return new EscrowedItemSpec(
        escrowUid, uid, row.itemId(), row.itemRowId(), row.grade(),
        row.durability(), count, row.enhance(), row.opt(), row.tab(), row.slot());
  }

  private record InventoryRow(
      long rowId, long serial, long serialHi, String itemId, long itemRowId, String grade,
      double durability, int held, int enhance, String opt, int tab, int slot,
      String expireTime, String bindType, String inventoryTab, int isBound) {
    InventoryRow remaining(int taken) {
      return new InventoryRow(rowId, serial, serialHi, itemId, itemRowId, grade, durability,
          held - taken, enhance, opt, tab, slot, expireTime, bindType, inventoryTab, isBound);
    }
  }

  private static InventoryRow querySingleInventoryRow(
      Connection connection, String sql, long ownerId, int tab, int slotIndex) throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setInt(2, tab);
      stmt.setInt(3, slotIndex);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Item not found or equipped");
        }
        InventoryRow row = new InventoryRow(
            rows.getLong(1), rows.getLong(2), rows.getLong(3), rows.getString(4),
            rows.getLong(5), rows.getString(6), rows.getDouble(7), rows.getInt(8),
            rows.getInt(9), rows.getString(10), rows.getInt(11), rows.getInt(12),
            rows.getString(13), rows.getString(14), rows.getString(15), rows.getInt(16));
        if (rows.next()) {
          throw new IllegalArgumentException("Ambiguous inventory slot");
        }
        return row;
      }
    }
  }

  private static void deductInventoryRow(
      Connection connection, long ownerId, long rowId, int held, int count) throws SQLException {
    if (count == held) {
      int deleted =
          EconomyTransaction.change(
              connection,
              "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=? AND equipped=0",
              rowId, ownerId, held);
      if (deleted != 1) {
        throw new IllegalStateException("Inventory row changed concurrently");
      }
      return;
    }
    int updated =
        EconomyTransaction.change(
            connection,
            "UPDATE character_inventory SET stack_count=stack_count-? "
                + "WHERE id=? AND character_id=? AND stack_count=? AND equipped=0",
            count, rowId, ownerId, held);
    if (updated != 1) {
      throw new IllegalStateException("Inventory stack changed concurrently");
    }
  }

  public static long adjustCharacterCurrency(
      Connection connection, long ownerId, String column, long delta) throws SQLException {
    if (!"gold".equals(column) && !"dia".equals(column)) {
      throw new IllegalArgumentException("Unsupported currency column: " + column);
    }
    long current = readCharacterCurrency(connection, ownerId, column);
    long next = Math.addExact(current, delta);
    if (next < 0L || next > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Insufficient " + column + " or wallet limit");
    }
    if (delta == 0L) {
      return current;
    }
    int updated =
        EconomyTransaction.change(
            connection,
            "UPDATE game_character SET " + column + "=? WHERE id=? AND " + column + "=?",
            next, ownerId, current);
    if (updated != 1) {
      throw new IllegalStateException("Concurrent wallet update for " + column);
    }
    if (readCharacterCurrency(connection, ownerId, column) != next) {
      throw new SQLException("Wallet update did not persist exactly for " + column);
    }
    EconomyTransaction.recordCurrencyChange(
        ownerId, org.jfzr.fairplay.EconomyAndProtocolValidator.Source.MARKET, current, delta, next);
    return next;
  }

  public static long readCharacterCurrency(
      Connection connection, long ownerId, String column) throws SQLException {
    String sql = "SELECT " + column + " FROM game_character WHERE id=?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown character: " + ownerId);
        }
        return rows.getLong(1);
      }
    }
  }

  @FunctionalInterface
  public interface SqlWork<T> {
    T run(Connection connection) throws Exception;
  }

  public static <T> T runImmediate(Database db, SqlWork<T> work)
      throws Exception {
    for (int attempt = 1; ; attempt++) {
      try {
        return EconomyTransaction.write(db, work::run);
      } catch (SQLException busy) {
        retryAfter(busy, attempt);
      }
    }
  }

  private static boolean isBusy(SQLException error) {
    int code = error.getErrorCode();
    if (code == 5 || code == 6) {
      return true;
    }
    String msg = error.getMessage();
    return msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"));
  }

  private static void retryAfter(SQLException busy, int attempt) throws SQLException {
    if (!isBusy(busy) || attempt >= BUSY_RETRY_LIMIT) {
      throw busy;
    }
    try {
      Thread.sleep(BUSY_RETRY_MS * Math.min(attempt, 5));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for SQLite write lock", interrupted);
    }
  }
}
