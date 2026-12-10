package org.jfzr.feature.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.jfzr.balance.SoloQuality;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.WriteTxn;
import org.jfzr.util.SlotKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 礼包现金保存箱（入箱/提取）与 VIP 会员段位领域存储（Store）。
 */
public final class PackageVipStorageStore {
  private static final Logger log = LoggerFactory.getLogger(PackageVipStorageStore.class);
  private final Database database;
  private final ConsumableInventoryStore inventoryStore;

  /** 构造礼包保存箱与 VIP 领域 Store。 */
  public PackageVipStorageStore(Database database, ConsumableInventoryStore inventoryStore) {
    this.database = Objects.requireNonNull(database, "database");
    this.inventoryStore = Objects.requireNonNull(inventoryStore, "inventoryStore");
  }

  /** 计算指定 VIP 记录在当前单机/标准策略下的展示会员到期时间。 */
  public String displayMembership(FeatureDb.Vip rawVip) {
    return SoloQuality.effectiveMembership(this.database, rawVip.accountId(), rawVip.membershipExpire());
  }

  /** 统计角色现金保存箱中处于 {@code STORED} 待领取状态的条目数量。 */
  public int storageStoredCount(long characterId) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "SELECT count(*) FROM character_cash_storage WHERE character_id=? AND status='STORED'")) {
      statement.setLong(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("统计保存箱失败", failure);
    }
  }

  /** 查询角色现金保存箱条目列表。 */
  public List<FeatureDb.StorageRow> storage(long characterId, boolean storedOnly) {
    String sql = "SELECT id, item_row_id, item_id, status, purchased_at, tab, slot_index, stack_count "
        + "FROM character_cash_storage WHERE character_id=?"
        + (storedOnly ? " AND status='STORED'" : "")
        + " ORDER BY tab, slot_index, id";
    List<FeatureDb.StorageRow> result = new ArrayList<>();
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          result.add(new FeatureDb.StorageRow(
              rows.getLong("id"), rows.getLong("item_row_id"), rows.getString("item_id"),
              rows.getString("status"), rows.getString("purchased_at"), rows.getString("tab"),
              rows.getInt("slot_index"), rows.getInt("stack_count")));
        }
      }
      return result;
    } catch (Exception failure) {
      throw new IllegalStateException("读取保存箱失败", failure);
    }
  }

  /** 向角色现金保存箱指定分页写入待领取物品并返回生成的主键。 */
  public long addStorage(
      long characterId, long itemRowId, String itemId, String productId, String storageTab, int stackCount) {
    try (Connection connection = this.database.open(); WriteTxn txn = new WriteTxn(connection)) {
      int slotIndex = nextStorageSlotIndex(connection, characterId, storageTab);
      String normalizedTab = storageTab != null && !storageTab.isBlank() ? storageTab : "PURCHASE";
      int normalizedCount = Math.max(1, stackCount);
      long generatedId;
      try (PreparedStatement statement = connection.prepareStatement(
          "INSERT INTO character_cash_storage(character_id, item_row_id, item_id, product_id, status, tab, slot_index, stack_count) "
          + "VALUES(?,?,?,?, 'STORED', ?, ?, ?)",
          Statement.RETURN_GENERATED_KEYS)) {
        statement.setLong(1, characterId);
        statement.setLong(2, itemRowId);
        statement.setString(3, itemId);
        statement.setString(4, productId);
        statement.setString(5, normalizedTab);
        statement.setInt(6, slotIndex);
        statement.setInt(7, normalizedCount);
        statement.executeUpdate();
        try (ResultSet keys = statement.getGeneratedKeys()) {
          generatedId = keys.next() ? keys.getLong(1) : -1L;
          log.info("[storage] ★入箱 char={} tab={} slot={} item={} ×{} id={}",
              characterId, storageTab, slotIndex, itemId, normalizedCount, generatedId);
          if (generatedId < 0L) {
            throw new IllegalStateException("Missing storage id");
          }
        }
      }
      txn.commit();
      return generatedId;
    } catch (Exception failure) {
      throw new IllegalStateException("写入保存箱失败", failure);
    }
  }

  /** 在既有事务连接上计算角色指定保存箱分页的最小空闲槽位下标。 */
  public static int nextStorageSlotIndex(Connection connection, long characterId, String storageTab) throws SQLException {
    Set<Integer> occupiedSlots = new HashSet<>();
    String normalizedTab = storageTab != null && !storageTab.isBlank() ? storageTab : "PURCHASE";
    try (PreparedStatement statement = connection.prepareStatement(
        "SELECT slot_index FROM character_cash_storage WHERE character_id=? AND tab=? AND status='STORED'")) {
      statement.setLong(1, characterId);
      statement.setString(2, normalizedTab);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          occupiedSlots.add(rows.getInt(1));
        }
      }
    }
    int candidateSlot = 0;
    while (occupiedSlots.contains(candidateSlot)) {
      candidateSlot++;
    }
    return candidateSlot;
  }

  /** 将指定保存箱记录直接标记为已领取（{@code CLAIMED}）。 */
  public boolean markClaimed(long storageId, long characterId) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "UPDATE character_cash_storage SET status='CLAIMED', claimed_at=CURRENT_TIMESTAMP "
            + "WHERE id=? AND character_id=? AND status='STORED'")) {
      statement.setLong(1, storageId);
      statement.setLong(2, characterId);
      return statement.executeUpdate() == 1;
    } catch (Exception failure) {
      throw new IllegalStateException("标记领取失败", failure);
    }
  }

  /** 在原子事务中将保存箱物品提取转入角色对应背包分页（支持自动堆叠与满包回滚）。 */
  public FeatureDb.ClaimTransfer claimToInventory(long characterId, long storageId, int claimScope) {
    try (Connection connection = this.database.open(); WriteTxn txn = new WriteTxn(connection)) {
      try {
        long itemRowId;
        String itemId;
        String status;
        String storageTab;
        int quantity;
        try (PreparedStatement query = connection.prepareStatement(
            "SELECT item_row_id,item_id,stack_count,status,tab FROM character_cash_storage WHERE id=? AND character_id=?")) {
          query.setLong(1, storageId);
          query.setLong(2, characterId);
          try (ResultSet rows = query.executeQuery()) {
            if (!rows.next()) {
              txn.rollback();
              return new FeatureDb.ClaimTransfer("NO_ITEM", List.of());
            }
            itemRowId = rows.getLong(1);
            itemId = rows.getString(2);
            quantity = rows.getInt(3);
            status = rows.getString(4);
            storageTab = rows.getString(5);
          }
        }
        if (!"STORED".equals(status)) {
          txn.rollback();
          return new FeatureDb.ClaimTransfer("ALREADY_RECEIVE", List.of());
        }
        String requestedTab = claimScope == 1 ? "ACCOUNT" : (claimScope == 2 ? "PLAYER" : (claimScope == 3 ? "EVENT" : ""));
        String effectiveStorageTab = storageTab != null && !storageTab.isBlank() && !"PURCHASE".equals(storageTab)
            ? storageTab : "ACCOUNT";
        if (!requestedTab.equals(effectiveStorageTab)) {
          txn.rollback();
          return new FeatureDb.ClaimTransfer("NO_ITEM", List.of());
        }
        if (quantity <= 0) {
          throw new IllegalStateException("Invalid storage quantity");
        }

        int inventoryTab = ConsumableInventoryStore.itemInventoryTab(connection, itemRowId);
        int tabCapacity = InventoryCapacityDao.capacity(connection, characterId, inventoryTab);
        int stackLimit = this.inventoryStore.maxStack(itemRowId);
        int remaining = quantity;
        List<FeatureDb.InventoryChange> changes = new ArrayList<>();

        try (PreparedStatement stackQuery = connection.prepareStatement(
            "SELECT slot_index,stack_count FROM character_inventory "
            + "WHERE character_id=? AND tab=? AND equipped=0 AND item_row_id=? AND item_id=? "
            + "AND slot_index>=0 AND slot_index<? AND stack_count<? ORDER BY slot_index")) {
          stackQuery.setLong(1, characterId);
          stackQuery.setInt(2, inventoryTab);
          stackQuery.setLong(3, itemRowId);
          stackQuery.setString(4, itemId);
          stackQuery.setInt(5, tabCapacity);
          stackQuery.setInt(6, stackLimit);
          List<int[]> partialStacks = new ArrayList<>();
          try (ResultSet rows = stackQuery.executeQuery()) {
            while (rows.next()) {
              partialStacks.add(new int[]{rows.getInt(1), rows.getInt(2)});
            }
          }
          for (int[] partialStack : partialStacks) {
            if (remaining == 0) {
              break;
            }
            int added = Math.min(remaining, stackLimit - partialStack[1]);
            FeatureDb.InvRow existingRow = ConsumableInventoryStore.inventoryAt(connection, characterId, inventoryTab, partialStack[0]);
            try (PreparedStatement updateStack = connection.prepareStatement(
                "UPDATE character_inventory SET stack_count=? WHERE id=?")) {
              updateStack.setInt(1, partialStack[1] + added);
              updateStack.setLong(2, existingRow.id());
              updateStack.executeUpdate();
            }
            changes.add(new FeatureDb.InventoryChange(
                ConsumableInventoryStore.inventoryAt(connection, characterId, inventoryTab, partialStack[0]), added));
            remaining -= added;
          }
        }

        while (remaining > 0) {
          int freeSlotIndex = -1;
          for (int candidate = 0; candidate < tabCapacity; candidate++) {
            if (ConsumableInventoryStore.inventoryAt(connection, characterId, inventoryTab, candidate) == null) {
              freeSlotIndex = candidate;
              break;
            }
          }
          if (freeSlotIndex < 0) {
            txn.rollback();
            return new FeatureDb.ClaimTransfer("INVENTORY_FULL", List.of());
          }
          int insertCount = Math.min(remaining, stackLimit);
          try (PreparedStatement insertItem = connection.prepareStatement(
              "INSERT INTO character_inventory("
              + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
              + "grade,durability,stack_count,equipped,tab) "
              + "SELECT ?,?,?,?,0,i.Id,i.row_id,coalesce(nullif(i.Grade,''),'LOW'),"
              + "coalesce(CAST(i.EquipInfo_MaxDurability AS REAL),100),?,0,? "
              + "FROM ItemInfo i WHERE i.row_id=? AND i.Id=?")) {
            insertItem.setLong(1, characterId);
            insertItem.setInt(2, SlotKey.of(freeSlotIndex));
            insertItem.setInt(3, freeSlotIndex);
            insertItem.setLong(4, ConsumableInventoryStore.nextSerial(connection));
            insertItem.setInt(5, insertCount);
            insertItem.setInt(6, inventoryTab);
            insertItem.setLong(7, itemRowId);
            insertItem.setString(8, itemId);
            if (insertItem.executeUpdate() != 1) {
              throw new IllegalStateException("Unresolved cash item definition");
            }
          }
          changes.add(new FeatureDb.InventoryChange(
              ConsumableInventoryStore.inventoryAt(connection, characterId, inventoryTab, freeSlotIndex), insertCount));
          remaining -= insertCount;
        }

        try (PreparedStatement markClaim = connection.prepareStatement(
            "UPDATE character_cash_storage SET status='CLAIMED',claimed_at=CURRENT_TIMESTAMP "
            + "WHERE id=? AND character_id=? AND status='STORED'")) {
          markClaim.setLong(1, storageId);
          markClaim.setLong(2, characterId);
          if (markClaim.executeUpdate() != 1) {
            throw new IllegalStateException("Storage claim changed during transfer");
          }
        }
        txn.commit();
        return new FeatureDb.ClaimTransfer("OK", List.copyOf(changes));
      } catch (Exception innerFailure) {
        txn.rollback();
        throw innerFailure;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Storage inventory transfer failed", failure);
    }
  }

  /** 查询账号贵族加速券到期时间。 */
  public String nobleTicket(long accountId) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "SELECT noble_ticket_expire FROM account_vip WHERE account_id=?")) {
      statement.setLong(1, accountId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    } catch (Exception failure) {
      log.warn("[vip] 读取加速券失败: {}", failure.getMessage());
      return null;
    }
  }

  /** 查询账号 VIP 积分、段位与会员到期状态（不存在时返回初始 1 段默认快照）。 */
  public FeatureDb.Vip vip(long accountId) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "SELECT account_id, vip_point, vip_step, last_daily_grant, membership_expire FROM account_vip WHERE account_id=?")) {
      statement.setLong(1, accountId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next()
            ? new FeatureDb.Vip(rows.getLong(1), rows.getLong(2), rows.getInt(3), rows.getString(4), rows.getString(5))
            : new FeatureDb.Vip(accountId, 0L, 1, null, null);
      }
    } catch (Exception failure) {
      throw new IllegalStateException("读取 VIP 失败", failure);
    }
  }

  /** 新增或更新账号 VIP 状态快照。 */
  public void saveVip(FeatureDb.Vip vipState) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "INSERT INTO account_vip(account_id, vip_point, vip_step, last_daily_grant, membership_expire, updated_at) "
            + "VALUES(?,?,?,?,?, CURRENT_TIMESTAMP) "
            + "ON CONFLICT(account_id) DO UPDATE SET "
            + "vip_point=excluded.vip_point, vip_step=excluded.vip_step, "
            + "last_daily_grant=excluded.last_daily_grant, membership_expire=excluded.membership_expire, "
            + "updated_at=CURRENT_TIMESTAMP")) {
      statement.setLong(1, vipState.accountId());
      statement.setLong(2, vipState.point());
      statement.setInt(3, vipState.step());
      statement.setString(4, vipState.lastDaily());
      statement.setString(5, vipState.membershipExpire());
      statement.executeUpdate();
    } catch (Exception failure) {
      throw new IllegalStateException("保存 VIP 失败", failure);
    }
  }

  /** 根据 VIP 积分查询对应的等级规则三元组 {@code [level, tier, sub]}。 */
  public String[] vipRuleFor(long vipPoints) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "SELECT level, tier, sub FROM vip_level_rule WHERE min_point <= ? ORDER BY min_point DESC LIMIT 1")) {
      statement.setLong(1, vipPoints);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next()
            ? new String[]{rows.getString(1), rows.getString(2), rows.getString(3)}
            : new String[]{"1", "BRONZE", "1"};
      }
    } catch (Exception failure) {
      log.warn("[feature] 读取 VIP 规则失败: {}", failure.getMessage());
      return new String[]{"1", "BRONZE", "1"};
    }
  }

  /** 判断角色是否已领取指定 VIP 段位奖励。 */
  public boolean rewardGranted(long characterId, int vipStep) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "SELECT 1 FROM character_vip_reward WHERE character_id=? AND step=?")) {
      statement.setLong(1, characterId);
      statement.setInt(2, vipStep);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    } catch (Exception ignored) {
      return false;
    }
  }

  /** 幂等登记角色已获得指定 VIP 段位奖励。 */
  public void markReward(long characterId, int vipStep) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "INSERT OR IGNORE INTO character_vip_reward(character_id, step) VALUES(?,?)")) {
      statement.setLong(1, characterId);
      statement.setInt(2, vipStep);
      statement.executeUpdate();
    } catch (Exception failure) {
      throw new IllegalStateException("登记 VIP 奖励失败", failure);
    }
  }
}
