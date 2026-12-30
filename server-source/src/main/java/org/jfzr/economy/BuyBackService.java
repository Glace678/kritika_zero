// 【模块职责】保存商人出售快照并按出售票据恢复物品。
// 【上游入口与下游输出】TownShopSync 出售时调用 remember；列表与恢复读取 track2_merchant_sale 和装备属性快照。
// 【线程模型与不变量】按角色、商人和原物品约束恢复；保存与出售同事务，避免重复生成。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对整堆、部分出售、非本人票据及过期记录。

package org.jfzr.economy;

import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.TownStackSaleJournal;
import org.jfzr.util.SlotKey;

/**
 * Server-owned sale history. Never accepts a price, item definition, or enhancement data from a
 * client.
 */
public final class BuyBackService {
  public static final int LIMIT = 16;
  private static final String UNEXPIRED_INVENTORY =
      " AND (COALESCE(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))";
  private static final String UNEXPIRED_SALE =
      " AND (COALESCE(expire_time,'')='' OR julianday(expire_time)>julianday('now'))";

  public record Offer(long ticket, String item, int count, int plus, long total) {}

  public record Restored(long instance, int tab, int slot, long wallet) {}

  private final Database db;

  public BuyBackService(Database db) {
    this.db = db;
  }

  /**
   * Called inside the same reserved transaction, BEFORE the original bag sale consumes its source.
   */
  public static long remember(
      Connection connection, long owner, String vendor, long instance, int n, long unit)
      throws SQLException {
    if (owner <= 0 || vendor == null || vendor.isBlank() || n < 1 || unit <= 0) {
      throw new IllegalArgumentException("Ineligible sale");
    }

    long total = Math.multiplyExact(n, unit);
    boolean hasExpire = hasExpireColumn(connection);
    int changed =
        EconomyTransaction.change(
            connection,
            rememberSql(hasExpire),
            vendor,
            total,
            n,
            n,
            owner,
            instance,
            n);
    if (changed != 1) {
      throw new IllegalArgumentException(
          hasExpire ? "Cannot sell or record expired item" : "Sale item disappeared");
    }

    long ticket = EconomyTransaction.lastId(connection);
    EconomyTransaction.change(
        connection,
        """
            INSERT INTO track2_merchant_status(sale,kind,status_key,value,source)
            SELECT ?,kind,status_key,value,source FROM equipment_instance_status WHERE instance_id=?""",
        ticket,
        instance);
    snapshotCompanions(connection, ticket, instance);
    EconomyTransaction.change(
        connection,
        """
            DELETE FROM track2_merchant_sale WHERE owner=? AND id NOT IN
            (SELECT id FROM track2_merchant_sale WHERE owner=? ORDER BY id DESC LIMIT 16)""",
        owner,
        owner);
    return ticket;
  }

  public List<Offer> list(long owner, String vendor) throws SQLException {
    try (var connection = db.open();
        var findTrack =
            connection.prepareStatement(
                "SELECT id,item_id,amount,enhance_level,sold_for FROM track2_merchant_sale "
                    + "WHERE owner=? AND vendor=?"
                    + UNEXPIRED_SALE
                    + " ORDER BY id DESC LIMIT 16")) {
      findTrack.setLong(1, owner);
      findTrack.setString(2, vendor);
      try (var rows = findTrack.executeQuery()) {
        List<Offer> out = new ArrayList<>();
        while (rows.next()) {
          out.add(
              new Offer(
                  rows.getLong(1),
                  rows.getString(2),
                  rows.getInt(3),
                  rows.getInt(4),
                  rows.getLong(5)));
        }
        return List.copyOf(out);
      }
    }
  }

  @FunctionalInterface
  interface Snapshot<T> {
    T capture(Connection connection, Restored item) throws Exception;
  }

  public Restored restore(long owner, String vendor, long ticket) throws Exception {
    return restore(owner, vendor, ticket, (connection, item) -> item);
  }

  <T> T restore(long owner, String vendor, long ticket, Snapshot<T> snapshot) throws Exception {
    if (owner <= 0 || vendor == null || vendor.isBlank() || ticket <= 0) {
      throw new IllegalArgumentException("Invalid repurchase");
    }

    return EconomyTransaction.write(
        db,
        connection -> {
          Sale sale = readSale(connection, owner, vendor, ticket);
          var linked = MerchantRecoveryVault.restoreAdvertised(connection, db, owner, vendor, ticket);
          if (linked != null) {
            return snapshot.capture(connection, linked);
          }
          var journal = trackedSale(connection, owner, vendor, ticket, sale);
          checkLimits(connection, owner, ticket, sale.count());
          int slot = selectDestinationSlot(connection, owner, sale.tab(), sale.preferred());
          long wallet = EconomyTransaction.gold(connection, owner, -sale.price());
          Serial serial = restoredSerial(connection, ticket, sale);
          restoreInventory(connection, owner, ticket, sale, slot, serial);
          long instance = finalizeSale(connection, owner, vendor, ticket, sale, serial);
          if (journal != null) {
            journal.record(connection, instance, sale.tab(), slot, wallet);
          }
          return snapshot.capture(connection, new Restored(instance, sale.tab(), slot, wallet));
        });
  }

  private TownStackSaleJournal.Repurchase trackedSale(
      Connection connection, long owner, String vendor, long ticket, Sale sale) throws SQLException {
    long parent = (sale.serialHi() << 32) | (sale.serialLo() & 0xffffffffL);
    var lot =
        new TownStackSaleJournal.Lot(
            owner, vendor, ticket, parent, sale.item(), sale.count(), sale.price(), sale.full());
    return TownStackSaleJournal.tracked(connection, db, lot);
  }

  private record Sale(
      long original,
      int tab,
      int preferred,
      long serialHi,
      long serialLo,
      int count,
      long price,
      boolean full,
      String item,
      int misses) {}

  private record Serial(long high, long low) {}

  private static Sale readSale(Connection connection, long owner, String vendor, long ticket)
      throws SQLException {
    try (var findTrack =
        connection.prepareStatement(
            "SELECT original_instance,original_tab,original_slot,serial_hi,serial_lo,amount,"
                + "sold_for,was_full,item_id,misses FROM track2_merchant_sale "
                + "WHERE owner=? AND vendor=? AND id=?"
                + UNEXPIRED_SALE)) {
      findTrack.setLong(1, owner);
      findTrack.setString(2, vendor);
      findTrack.setLong(3, ticket);
      try (var rows = findTrack.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("No such sale");
        }
        return new Sale(
            rows.getLong(1),
            rows.getInt(2),
            rows.getInt(3),
            rows.getLong(4),
            rows.getLong(5),
            rows.getInt(6),
            rows.getLong(7),
            rows.getInt(8) != 0,
            rows.getString(9),
            rows.getInt(10));
      }
    }
  }

  private static void checkLimits(Connection connection, long owner, long ticket, int count)
      throws SQLException {
    long maxPossessionLimit;
    int maxStackCount;
    long bagCount;
    String itemId;
    try (var findCharacterInventory =
        connection.prepareStatement(
            """
          SELECT CAST(i.MaxPossessionLimit AS INTEGER),CAST(i.MaxStackCount AS INTEGER),
              (SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=i.Id),
              i.Id
          FROM track2_merchant_sale s JOIN ItemInfo i ON i.row_id=s.item_row_id AND i.Id=s.item_id
          WHERE s.id=?""")) {
      findCharacterInventory.setLong(1, owner);
      findCharacterInventory.setLong(2, ticket);
      try (var currentRows = findCharacterInventory.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalArgumentException("Item definition or quantity limit changed");
        }
        maxPossessionLimit = currentRows.getLong(1);
        maxStackCount = currentRows.getInt(2);
        bagCount = currentRows.getLong(3);
        itemId = currentRows.getString(4);
      }
    }
    if (count > Math.max(1, maxStackCount)) {
      throw new IllegalArgumentException("Item definition or quantity limit changed");
    }
    if (maxPossessionLimit <= 0L) {
      return;
    }
    long bankCount =
        TradeModels.tableExists(connection, "p8_bank_item")
            ? countPersonalBank(connection, owner, itemId)
            : 0L;
    long nextOwned;
    try {
      nextOwned = Math.addExact(Math.addExact(bagCount, bankCount), count);
    } catch (ArithmeticException overflow) {
      throw new IllegalArgumentException("Item definition or quantity limit changed", overflow);
    }
    if (nextOwned > maxPossessionLimit) {
      throw new IllegalArgumentException("Item definition or quantity limit changed");
    }
  }

  private static long countPersonalBank(Connection connection, long owner, String itemId)
      throws SQLException {
    try (var findPersonalBank =
        connection.prepareStatement(
            "SELECT COALESCE(SUM(stack_count),0) FROM p8_bank_item WHERE owner_id=? AND category=0 AND item_id=?")) {
      findPersonalBank.setLong(1, owner);
      findPersonalBank.setString(2, itemId);
      try (var rows = findPersonalBank.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static int selectDestinationSlot(
      Connection connection, long owner, int tab, int preferred) throws Exception {
    int capacity = InventoryCapacityDao.capacity(connection, owner, tab);
    Set<Integer> used = new HashSet<>();
    try (var currentFindCharacterInventory =
        connection.prepareStatement(
            "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0")) {
      currentFindCharacterInventory.setLong(1, owner);
      currentFindCharacterInventory.setInt(2, tab);
      try (var localRows = currentFindCharacterInventory.executeQuery()) {
        while (localRows.next()) {
          used.add(localRows.getInt(1));
        }
      }
    }
    int slot = preferred;
    if (slot < 0 || slot >= capacity || used.contains(slot)) {
      slot = 0;
      while (slot < capacity && used.contains(slot)) {
        slot++;
      }
    }
    if (slot >= capacity) {
      throw new IllegalArgumentException("Backpack is full");
    }
    return slot;
  }

  private static Serial restoredSerial(Connection connection, long ticket, Sale sale)
      throws SQLException {
    long original = sale.original(), serialHi = sale.serialHi(), serialLo = sale.serialLo();
    boolean full = sale.full();
    // On split stacks the still-owned remainder keeps its ID/serial. For a fully sold item
    // preserve its ID.
    // Other inventory producers allocate MAX(serial)+1: if they recycled a sold serial,
    // allocate a new display serial.
    if (full && instanceExists(connection, original)) {
      throw new IllegalArgumentException("Instance identity conflict");
    }
    if (!full || InventorySerialAllocator.isUidOccupied(connection, serialHi, serialLo, ticket)) {
      return allocateSerial(connection);
    }
    return new Serial(serialHi, serialLo);
  }

  private static boolean instanceExists(Connection connection, long original) throws SQLException {
    try (var findInstance =
        connection.prepareStatement("SELECT EXISTS(SELECT 1 FROM character_inventory WHERE id=?)")) {
      findInstance.setLong(1, original);
      try (var rows = findInstance.executeQuery()) {
        return rows.next() && rows.getInt(1) != 0;
      }
    }
  }

  private static Serial allocateSerial(Connection connection) throws SQLException {
    return new Serial(0, InventorySerialAllocator.nextLowSerial(connection));
  }

  

  private static boolean hasExpireColumn(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery("PRAGMA table_info(character_inventory)")) {
      while (rows.next()) {
        if ("expire_time".equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static String rememberSql(boolean hasExpire) {
    String expireExpr = hasExpire ? "v.expire_time" : "''";
    String expireFilter = hasExpire ? UNEXPIRED_INVENTORY : "";
    return """
        INSERT INTO track2_merchant_sale(owner,vendor,sold_for,original_instance,was_full,original_tab,original_slot,item_id,item_row_id,
           serial_lo,serial_hi,grade,durability,enhance_level,amount,option_choice,expire_time,created_at,misses)
        SELECT v.character_id,?,?,v.id,v.stack_count=?,v.tab,v.slot_index,v.item_id,v.item_row_id,v.item_serial,COALESCE(v.item_serial_hi,0),
           v.grade,v.durability,v.enhance_level,?,v.option_choice,%s,v.created_at,COALESCE(b.misses,0)
        FROM character_inventory v LEFT JOIN solo_enhance_blessing b ON b.character_id=v.character_id AND b.instance_id=v.id
        WHERE v.character_id=? AND v.id=? AND v.equipped=0 AND v.stack_count>=? AND v.slot_index>=0%s"""
        .formatted(expireExpr, expireFilter);
  }

  private static void restoreInventory(
      Connection connection, long owner, long ticket, Sale sale, int slot, Serial serial)
      throws SQLException {
    String sql =
        (hasExpireColumn(connection)
            ? """
              INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,
                   stack_count,equipped,created_at,enhance_level,option_choice,expire_time,tab)
              SELECT ?,owner,?,?,?,?,item_id,item_row_id,grade,durability,amount,0,created_at,enhance_level,option_choice,expire_time,original_tab
              FROM track2_merchant_sale WHERE id=? AND owner=?"""
            : """
              INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,
                   stack_count,equipped,created_at,enhance_level,option_choice,tab)
              SELECT ?,owner,?,?,?,?,item_id,item_row_id,grade,durability,amount,0,created_at,enhance_level,option_choice,original_tab
              FROM track2_merchant_sale WHERE id=? AND owner=?""")
            + UNEXPIRED_SALE;
    int changes =
        EconomyTransaction.change(
            connection,
            sql,
            sale.full() ? sale.original() : null,
            SlotKey.of(slot),
            slot,
            serial.low(),
            serial.high(),
            ticket,
            owner);
    if (changes != 1) {
      throw new SQLException("Sale restoration incomplete");
    }
  }

  private static void ensureCompanionTables(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute(
          """
          CREATE TABLE IF NOT EXISTS track2_merchant_pity (
           sale INTEGER PRIMARY KEY REFERENCES track2_merchant_sale(id) ON DELETE CASCADE,
           level INTEGER NOT NULL CHECK(level BETWEEN 0 AND 20),
           misses INTEGER NOT NULL CHECK(misses BETWEEN 0 AND 100)
          )""");
      statement.execute(
          """
          CREATE TABLE IF NOT EXISTS track2_merchant_dye (
           sale INTEGER NOT NULL REFERENCES track2_merchant_sale(id) ON DELETE CASCADE,
           channel INTEGER NOT NULL CHECK(channel BETWEEN 0 AND 3),
           color INTEGER NOT NULL, PRIMARY KEY(sale,channel)
          )""");
    }
  }

  private static void snapshotCompanions(Connection connection, long ticket, long instance)
      throws SQLException {
    ensureCompanionTables(connection);
    if (StockIdentity.table(connection, "economy_enhance_pity")) {
      EconomyTransaction.change(
          connection,
          """
          INSERT INTO track2_merchant_pity(sale,level,misses)
          SELECT ?,level,misses FROM economy_enhance_pity WHERE instance_id=?""",
          ticket,
          instance);
    }
    if (StockIdentity.table(connection, "p3_dye")) {
      EconomyTransaction.change(
          connection,
          """
          INSERT INTO track2_merchant_dye(sale,channel,color)
          SELECT ?,channel,color FROM p3_dye WHERE instance=?""",
          ticket,
          instance);
    }
  }

  private static void restoreCompanions(
      Connection connection, long ticket, long instance, Serial serial) throws SQLException {
    if (StockIdentity.table(connection, "economy_enhance_pity")) {
      long combined = (serial.high() << 32) | (serial.low() & 0xffffffffL);
      long restoredUid = combined != 0 ? combined : instance;
      EconomyTransaction.change(
          connection,
          """
          INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses)
          SELECT ?,?,level,misses FROM track2_merchant_pity WHERE sale=?""",
          instance,
          restoredUid,
          ticket);
    }
    if (StockIdentity.table(connection, "p3_dye")) {
      EconomyTransaction.change(
          connection,
          """
          INSERT INTO p3_dye(instance,channel,color)
          SELECT ?,channel,color FROM track2_merchant_dye WHERE sale=?""",
          instance,
          ticket);
    }
  }

  private static long finalizeSale(
      Connection connection, long owner, String vendor, long ticket, Sale sale, Serial serial)
      throws SQLException {
    long instance = EconomyTransaction.lastId(connection);
    ensureCompanionTables(connection);
    EconomyTransaction.change(
        connection,
        """
           INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source)
           SELECT ?,kind,status_key,value,source FROM track2_merchant_status WHERE sale=?""",
        instance,
        ticket);
    if (sale.misses() > 0) {
      EconomyTransaction.change(
          connection,
          "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?,?,?)",
          instance,
          owner,
          sale.misses());
    }
    if (sale.full()) {
      restoreCompanions(connection, ticket, instance, serial);
    }

    if (EconomyTransaction.change(
            connection,
            "DELETE FROM track2_merchant_sale WHERE id=? AND owner=? AND vendor=?",
            ticket,
            owner,
            vendor)
        != 1) {
      throw new SQLException("Repurchase ledger changed");
    }
    return instance;
  }
}
