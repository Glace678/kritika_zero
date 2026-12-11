package org.jfzr.feature.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.WriteTxn;
import org.jfzr.util.SlotKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 消耗品扣减、背包槽位移动与堆叠入包领域存储（Store）。
 */
public final class ConsumableInventoryStore {
  private static final Logger log = LoggerFactory.getLogger(ConsumableInventoryStore.class);
  private final Database database;
  private volatile Map<Long, String> itemTabCache;

  /** 构造消耗品与背包领域 Store。 */
  public ConsumableInventoryStore(Database database) {
    this.database = Objects.requireNonNull(database, "database");
  }

  /** 扣减指定背包消耗品实例的堆叠数量（耗尽时自动删除记录）。 */
  public int consumeInventory(long inventoryId, int consumeCount) {
    try (Connection connection = this.database.open(); WriteTxn txn = new WriteTxn(connection)) {
      int remainingCount;
      try (PreparedStatement query = connection.prepareStatement(
          "SELECT stack_count FROM character_inventory WHERE id=?")) {
        query.setLong(1, inventoryId);
        try (ResultSet rows = query.executeQuery()) {
          if (!rows.next()) {
            return -1;
          }
          remainingCount = rows.getInt(1) - Math.max(1, consumeCount);
        }
      }
      if (remainingCount <= 0) {
        try (PreparedStatement deleteStmt = connection.prepareStatement("DELETE FROM character_inventory WHERE id=?")) {
          deleteStmt.setLong(1, inventoryId);
          deleteStmt.executeUpdate();
        }
        txn.commit();
        return 0;
      }
      try (PreparedStatement updateStmt = connection.prepareStatement(
          "UPDATE character_inventory SET stack_count=? WHERE id=?")) {
        updateStmt.setInt(1, remainingCount);
        updateStmt.setLong(2, inventoryId);
        updateStmt.executeUpdate();
      }
      txn.commit();
      return remainingCount;
    } catch (Exception failure) {
      log.warn("[use] 扣减失败: {}", failure.getMessage());
      return -1;
    }
  }

  /** 在同一背包分页容量范围内原子交换两个槽位的未穿戴物品。 */
  public FeatureDb.SlotMove swapSlots(long characterId, int tab, int sourceSlot, int targetSlot) {
    int tabCapacity = new InventoryCapacityDao(this.database).capacity(characterId, tab);
    if (sourceSlot < 0 || targetSlot < 0 || sourceSlot >= tabCapacity || targetSlot >= tabCapacity) {
      throw new IllegalArgumentException("Inventory slot outside capacity");
    }
    try (Connection connection = this.database.open(); WriteTxn txn = new WriteTxn(connection)) {
      try {
        FeatureDb.InvRow beforeSource = inventoryAt(connection, characterId, tab, sourceSlot);
        FeatureDb.InvRow beforeTarget = inventoryAt(connection, characterId, tab, targetSlot);
        if (beforeSource != null && sourceSlot != targetSlot) {
          try (PreparedStatement updateStmt = connection.prepareStatement(
              "UPDATE character_inventory SET slot_index=?,slot_key=? WHERE id=?")) {
            updateStmt.setInt(1, targetSlot);
            updateStmt.setInt(2, SlotKey.of(targetSlot));
            updateStmt.setLong(3, beforeSource.id());
            updateStmt.executeUpdate();
            if (beforeTarget != null) {
              updateStmt.setInt(1, sourceSlot);
              updateStmt.setInt(2, SlotKey.of(sourceSlot));
              updateStmt.setLong(3, beforeTarget.id());
              updateStmt.executeUpdate();
            }
          }
        }
        FeatureDb.SlotMove moveResult = new FeatureDb.SlotMove(
            beforeSource,
            beforeTarget,
            inventoryAt(connection, characterId, tab, sourceSlot),
            inventoryAt(connection, characterId, tab, targetSlot));
        txn.commit();
        return moveResult;
      } catch (Exception innerFailure) {
        txn.rollback();
        throw innerFailure;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Inventory move failed", failure);
    }
  }

  /** 查询物品定义所属的原生背包分页代码（线程安全不可变内存缓存）。 */
  public String itemTab(long itemRowId) {
    Map<Long, String> cache = this.itemTabCache;
    if (cache == null) {
      Map<Long, String> loadedMap = new HashMap<>();
      try (Connection connection = this.database.open();
          Statement statement = connection.createStatement();
          ResultSet rows = statement.executeQuery("SELECT row_id, InventoryTab FROM ItemInfo")) {
        while (rows.next()) {
          loadedMap.put(rows.getLong(1), rows.getString(2));
        }
      } catch (Exception failure) {
        log.warn("[inventory] 装载 InventoryTab 失败: {}", failure.getMessage());
      }
      cache = Map.copyOf(loadedMap);
      this.itemTabCache = cache;
    }
    return cache.get(itemRowId);
  }

  /** 查询角色背包全部物品行列表（按 {@code slot_index} 升序）。 */
  public List<FeatureDb.InvRow> inventory(long characterId) {
    List<FeatureDb.InvRow> items = new ArrayList<>();
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "SELECT id, slot_index, tab, item_row_id, item_id, stack_count, equipped, option_choice "
            + "FROM character_inventory WHERE character_id=? ORDER BY slot_index")) {
      statement.setLong(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          items.add(new FeatureDb.InvRow(
              rows.getLong("id"),
              rows.getInt("slot_index"),
              rows.getInt("tab"),
              rows.getLong("item_row_id"),
              rows.getString("item_id"),
              rows.getInt("stack_count"),
              rows.getInt("equipped") != 0,
              rows.getString("option_choice")));
        }
      }
      return items;
    } catch (Exception failure) {
      throw new IllegalStateException("读取背包失败", failure);
    }
  }

  /** 统计角色已占用的有效背包槽位总数。 */
  public int usedSlots(long characterId) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "SELECT count(*) FROM character_inventory WHERE character_id=? AND slot_index >= 0")) {
      statement.setLong(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("统计背包失败", failure);
    }
  }

  /** 查询指定物品定义的最大堆叠上限（最小为 1）。 */
  public int maxStack(long itemRowId) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement("SELECT MaxStackCount FROM ItemInfo WHERE row_id=?")) {
      statement.setLong(1, itemRowId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return 1;
        }
        int configured = rows.getInt(1);
        return configured <= 1 ? 1 : configured;
      }
    } catch (Exception ignored) {
      return 1;
    }
  }

  /** 原子向角色背包发放指定数量物品（优先合并未满堆叠，剩余分配空闲槽位）。 */
  public int addInventory(long characterId, long itemRowId, String itemId, int count, int requestedTab) {
    if (count <= 0) {
      throw new IllegalArgumentException("Item count must be positive");
    }
    int stackCap = Math.max(1, this.maxStack(itemRowId));
    try (Connection connection = this.database.open(); WriteTxn txn = new WriteTxn(connection)) {
      int actualTab = itemInventoryTab(connection, itemRowId);
      if (requestedTab >= 0 && actualTab != requestedTab) {
        throw new IllegalArgumentException("Inventory tab mismatch");
      }
      int remaining = count;
      int firstAllocatedSlot = -1;
      List<long[]> existingStacks = new ArrayList<>();
      if (stackCap > 1) {
        try (PreparedStatement query = connection.prepareStatement(
            "SELECT id,stack_count FROM character_inventory "
            + "WHERE character_id=? AND item_row_id=? AND item_id=? AND tab=? AND equipped=0 "
            + "AND slot_index>=0 AND stack_count<? ORDER BY slot_index")) {
          query.setLong(1, characterId);
          query.setLong(2, itemRowId);
          query.setString(3, itemId);
          query.setInt(4, actualTab);
          query.setInt(5, stackCap);
          try (ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
              existingStacks.add(new long[]{rows.getLong(1), rows.getInt(2)});
            }
          }
        }
      }
      try (PreparedStatement updateStmt = connection.prepareStatement(
          "UPDATE character_inventory SET stack_count=stack_count+? WHERE id=? AND character_id=? AND equipped=0")) {
        for (long[] stack : existingStacks) {
          if (remaining == 0) {
            break;
          }
          int added = Math.min(remaining, stackCap - (int) stack[1]);
          updateStmt.setInt(1, added);
          updateStmt.setLong(2, stack[0]);
          updateStmt.setLong(3, characterId);
          if (updateStmt.executeUpdate() != 1) {
            throw new SQLException("Stack changed");
          }
          remaining -= added;
        }
      }
      try (PreparedStatement insertStmt = connection.prepareStatement(
          "INSERT INTO character_inventory("
          + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
          + "grade,durability,stack_count,equipped,tab) "
          + "SELECT ?,?,?,?,0,i.Id,i.row_id,coalesce(i.Grade,'LOW'),"
          + "coalesce(CAST(i.EquipInfo_MaxDurability AS REAL),100),?,0,? "
          + "FROM ItemInfo i WHERE i.row_id=? AND i.Id=?")) {
        while (remaining > 0) {
          int freeSlotIndex = freeSlot(connection, characterId, actualTab);
          if (freeSlotIndex < 0) {
            return -1;
          }
          int added = Math.min(remaining, stackCap);
          insertStmt.setLong(1, characterId);
          insertStmt.setInt(2, SlotKey.of(freeSlotIndex));
          insertStmt.setInt(3, freeSlotIndex);
          insertStmt.setLong(4, nextSerial(connection));
          insertStmt.setInt(5, added);
          insertStmt.setInt(6, actualTab);
          insertStmt.setLong(7, itemRowId);
          insertStmt.setString(8, itemId);
          if (insertStmt.executeUpdate() != 1) {
            throw new IllegalArgumentException("Missing item definition");
          }
          if (firstAllocatedSlot < 0) {
            firstAllocatedSlot = freeSlotIndex;
          }
          remaining -= added;
        }
      }
      txn.commit();
      return firstAllocatedSlot;
    } catch (Exception failure) {
      throw new IllegalStateException("Add inventory atomically", failure);
    }
  }

  static FeatureDb.InvRow inventoryAt(Connection connection, long characterId, int tab, int slotIndex)
      throws Exception {
    try (PreparedStatement statement = connection.prepareStatement(
        "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,option_choice "
        + "FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0")) {
      statement.setLong(1, characterId);
      statement.setInt(2, tab);
      statement.setInt(3, slotIndex);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        FeatureDb.InvRow item = new FeatureDb.InvRow(
            rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getLong(4),
            rows.getString(5), rows.getInt(6), false, rows.getString(8));
        if (rows.next()) {
          throw new IllegalStateException("Duplicate items in the same inventory tab/slot");
        }
        return item;
      }
    }
  }

  static int itemInventoryTab(Connection connection, long itemRowId) throws Exception {
    try (PreparedStatement statement = connection.prepareStatement(
        "SELECT m.tab_value FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab "
        + "WHERE i.row_id=? AND m.code<>'PENDING'")) {
      statement.setLong(1, itemRowId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("No verified inventory tab for item " + itemRowId);
        }
        return rows.getInt(1);
      }
    }
  }

  static long nextSerial(Connection connection) throws Exception {
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("SELECT COALESCE(MAX(item_serial), 100000) + 1 FROM character_inventory")) {
      return rows.next() ? rows.getLong(1) : 100001L;
    }
  }

  private static int freeSlot(Connection connection, long characterId, int tab) throws Exception {
    boolean[] occupied = new boolean[InventoryCapacityDao.capacity(connection, characterId, tab)];
    try (PreparedStatement statement = connection.prepareStatement(
        "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0 AND slot_index >= 0")) {
      statement.setLong(1, characterId);
      statement.setInt(2, tab);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          int slotIndex = rows.getInt(1);
          if (slotIndex >= 0 && slotIndex < occupied.length) {
            occupied[slotIndex] = true;
          }
        }
      }
    }
    for (int idx = 0; idx < occupied.length; idx++) {
      if (!occupied[idx]) {
        return idx;
      }
    }
    return -1;
  }
}
