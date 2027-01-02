/* 【模块职责】提供历史角色库存行读取及按角色或槽直接写入。
 * 【上游入口与下游输出】GameContext 持有 DAO，InventoryBuilder 读角色库存，旧写入口维护 character_inventory。
 * 【线程模型与不变量】put 在单连接先删除再插入但未显式包事务，不能当作原子重排。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用合成库检查空槽或写入失败；正式搬移走 InventoryActionDao。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.StockIdentity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class InventoryDao {
  private static final Logger log = LoggerFactory.getLogger(InventoryDao.class);
  public static final int SLOT_KEY_BASE = 21346;
  public static final int SLOT_COUNT = 32;
  private final Database db;

  public InventoryDao(Database inputDb) {
    this.db = inputDb;
  }

  public List<InventoryDao.Item> listByCharacter(long listByCharacterId) {
    ArrayList entries = new ArrayList();

    try (Connection connection = this.db.open();
        PreparedStatement findCharacterInventory =
            connection.prepareStatement(
                "SELECT id, character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped FROM character_inventory WHERE character_id = ? ORDER BY slot_index"); ) {
      findCharacterInventory.setLong(1, listByCharacterId);

      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        while (rows.next()) {
          entries.add(
              new InventoryDao.Item(
                  rows.getLong("id"),
                  rows.getLong("character_id"),
                  rows.getInt("slot_key"),
                  rows.getInt("slot_index"),
                  rows.getLong("item_serial"),
                  rows.getLong("item_serial_hi"),
                  rows.getString("item_id"),
                  rows.getLong("item_row_id"),
                  rows.getString("grade"),
                  rows.getDouble("durability"),
                  rows.getInt("stack_count"),
                  rows.getInt("equipped") != 0));
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u67e5\u8be2\u80cc\u5305\u5931\u8d25: " + listByCharacterId, failure);
    }
    return entries;
  }

  public InventoryDao.Item at(long atId, int atIndex) {
    for (InventoryDao.Item item : this.listByCharacter(atId)) {
      if (item.slotIndex() == atIndex) {
        return item;
      }
    }

    return null;
  }

  public void clear(long clearId) {
    try (Connection connection = this.db.open();
        PreparedStatement deleteCharacterInventory =
            connection.prepareStatement(
                "DELETE FROM character_inventory WHERE character_id = ?"); ) {
      deleteCharacterInventory.setLong(1, clearId);
      deleteCharacterInventory.executeUpdate();
    } catch (Exception failure) {
      throw new IllegalStateException("\u6e05\u7a7a\u80cc\u5305\u5931\u8d25: " + clearId, failure);
    }
  }

  private static final List<String> CHARACTER_ID_PURGE_TABLES =
      List.of(
          "p8_imprinting_slot",
          "character_equipment",
          "character_item_enchants",
          "p12_item_jewel_sockets",
          "p12_item_star_engrave",
          "p12_item_star_engrave_pieces",
          "p12_base_status_state",
          "p12_dice_reforge_state",
          "p12_equipment_given_name",
          "pending_reidentify_options",
          "p12_avatar_quickslot",
          "p19_pet_inventory_link");

  public static int purgeCharacterAssetsInTx(Connection connection, long characterId)
      throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("\u6570\u636e\u5e93\u8fde\u63a5\u4e0d\u80fd\u4e3a\u7a7a");
    }
    if (characterId <= 0L) {
      throw new IllegalArgumentException(
          "\u89d2\u8272\u7f16\u53f7\u5fc5\u987b\u4e3a\u6b63\u6574\u6570: " + characterId);
    }
    boolean hasInventory = StockIdentity.table(connection, "character_inventory");
    int deleted = 0;
    if (hasInventory && StockIdentity.table(connection, "equipment_instance_status")) {
      deleted +=
          deleteByCharacterId(
              connection,
              "DELETE FROM equipment_instance_status WHERE instance_id IN"
                  + " (SELECT id FROM character_inventory WHERE character_id = ?)",
              characterId);
    }
    for (String table : CHARACTER_ID_PURGE_TABLES) {
      if (StockIdentity.table(connection, table)) {
        deleted +=
            deleteByCharacterId(
                connection, "DELETE FROM " + table + " WHERE character_id = ?", characterId);
      }
    }
    if (hasInventory) {
      deleted +=
          deleteByCharacterId(
              connection,
              "DELETE FROM character_inventory WHERE character_id = ?",
              characterId);
    }
    return deleted;
  }

  private static int deleteByCharacterId(Connection connection, String sql, long characterId)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, characterId);
      return statement.executeUpdate();
    }
  }

  public void put(
      long putId,
      int putIndex,
      long inputPutId,
      long localPutId,
      String putKey,
      long putId2,
      String inputPutKey,
      double amount,
      int inputPutIndex) {
    try (Connection connection = this.db.open()) {
      try (PreparedStatement deleteCharacterInventory =
          connection.prepareStatement(
              "DELETE FROM character_inventory WHERE character_id = ? AND slot_index = ?")) {
        deleteCharacterInventory.setLong(1, putId);
        deleteCharacterInventory.setInt(2, putIndex);
        deleteCharacterInventory.executeUpdate();
      }

      try (PreparedStatement insertCharacterInventory =
          connection.prepareStatement(
              "INSERT INTO character_inventory (character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped) VALUES (?,?,?,?,?,?,?,?,?,?,0)")) {
        insertCharacterInventory.setLong(1, putId);
        insertCharacterInventory.setInt(2, 21346 + putIndex);
        insertCharacterInventory.setInt(3, putIndex);
        insertCharacterInventory.setLong(4, inputPutId);
        insertCharacterInventory.setLong(5, localPutId);
        insertCharacterInventory.setString(6, putKey);
        insertCharacterInventory.setLong(7, putId2);
        insertCharacterInventory.setString(8, inputPutKey);
        insertCharacterInventory.setDouble(9, amount);
        insertCharacterInventory.setInt(10, inputPutIndex);
        insertCharacterInventory.executeUpdate();
      }
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u5199\u5165\u80cc\u5305\u5931\u8d25: " + putId + "/" + putIndex, failure);
    }
  }

  public static record Item(
      long id,
      long characterId,
      int slotKey,
      int slotIndex,
      long serial,
      long serialHi,
      String itemId,
      long rowId,
      String grade,
      double durability,
      int stackCount,
      boolean equipped) {
    public long serial64() {
      return this.serialHi << 32 | this.serial & 4294967295L;
    }
  }
}
