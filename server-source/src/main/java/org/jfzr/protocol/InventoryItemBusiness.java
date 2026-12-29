/* 【模块职责】将数据库库存行与穿戴快照转换为原生物品字段。
 * 【上游入口与下游输出】BackpackSender、BankSync、RebuyWire、EconomyPacketRouter 复用；启动时绑定 EquipmentDao。
 * 【线程模型与不变量】保持物品 UID 与定义行标识，不从展示推导归属或增加物品。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改属性投影后跑 RecoveryRegression 与 p4_feature_completion_e2e.py。
 */

package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.economy.EnchantService;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeaturePackets;

public final class InventoryItemBusiness {
  private static final LocalDateTime EPOCH = LocalDateTime.of(1400, 1, 1, 0, 0);
  private static final long NO_LOCK = micros(LocalDateTime.of(1900, 1, 1, 0, 0));
  private static final long NO_EXPIRATION = micros(LocalDateTime.of(9999, 12, 31, 0, 0));
  private static volatile InventoryItemBusiness bound;
  private final Database database;
  private final EquipmentDao equipment;

  private InventoryItemBusiness(Database inputDatabase, EquipmentDao equipmentDao) {
    this.database = Objects.requireNonNull(inputDatabase);
    this.equipment = Objects.requireNonNull(equipmentDao);
  }

  public static void bind(Database inputDatabase, EquipmentDao equipmentDao) {
    bound = new InventoryItemBusiness(inputDatabase, equipmentDao);
  }

  public static Map<String, Object> inventory(FeatureDb.InvRow invRow, int inventoryIndex) {
    InventoryItemBusiness inventoryItemBusiness = bound;
    if (inventoryItemBusiness == null) {
      throw new IllegalStateException("InventoryItemBusiness database provider is not bound");
    } else if (invRow != null
        && invRow.id() > 0L
        && invRow.itemId() != null
        && !invRow.itemId().isBlank()
        && inventoryIndex >= 0) {
      return inventoryItemBusiness.read(invRow, inventoryIndex);
    } else {
      throw new IllegalArgumentException("Invalid inventory instance");
    }
  }

  public static Map<String, Object> inventory(
      Connection connection, FeatureDb.InvRow invRow, int inventoryIndex) {
    InventoryItemBusiness inventoryItemBusiness = bound;
    if (inventoryItemBusiness != null
        && invRow != null
        && invRow.id() > 0L
        && inventoryIndex >= 0) {
      return inventoryItemBusiness.read(connection, invRow, inventoryIndex);
    } else {
      throw new IllegalArgumentException("Invalid inventory snapshot input");
    }
  }

  public static Map<String, Object> empty() {
    return Map.of("OptionalFlags", 0L, "ItemHash", 0L);
  }

  public static Map<String, Object> equipped(EquipmentSnapshot.Item inputItem) {
    if (inputItem == null) {
      return empty();
    } else {
      List<Map<String, Object>> liveEnchants =
          EnchantService.loadWireEnchantsByInventoryId(inputItem.inventoryId());
      Map lookup =
          NativeItemCodec.basic(
              inputItem.itemHash(),
              inputItem.serial(),
              inputItem.stackCount(),
              inputItem.grade(),
              inputItem.durability(),
              inputItem.maxDurability(),
              inputItem.status(),
              NO_LOCK,
              NO_EXPIRATION,
              liveEnchants);
      lookup.put("EnhanceLevel", (long) inputItem.enhanceLevel());
      lookup.put("EnhanceFactors", floatEntries(inputItem.enhanceFactors()));
      return lookup;
    }
  }

  private Map<String, Object> read(FeatureDb.InvRow invRow, int offset) {
    try {
      Map lookup;
      try (Connection connection = this.database.open()) {
        lookup = this.read(connection, invRow, offset);
      }

      return lookup;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException(
          "Read authoritative inventory item failed: " + invRow.id(), sqlFailure);
    }
  }

  private Map<String, Object> read(Connection connection, FeatureDb.InvRow invRow, int offset) {
    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT v.character_id,v.item_id,v.tab,v.grade,v.durability,v.enhance_level,v.expire_time,i.EquipInfo_MaxDurability FROM character_inventory v LEFT JOIN ItemInfo i ON i.row_id=(SELECT MIN(j.row_id) FROM ItemInfo j WHERE j.Id=v.item_id) WHERE v.id=?")) {
      findCharacterInventory.setLong(1, invRow.id());

      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        if (!rows.next()) {
          return consumedDefinition(connection, invRow, offset);
        }
        if (!invRow.itemId().equals(rows.getString("item_id"))
            || invRow.tab() != rows.getInt("tab")) {
          throw new IllegalStateException("Inventory identity changed: " + invRow.id());
        }
        String currentGrade = rows.getString("grade");
        if (currentGrade == null || currentGrade.isBlank()) {
          throw new IllegalStateException("Missing persisted inventory grade: " + invRow.id());
        }
        return populatedInventoryItem(connection, invRow, offset, rows, currentGrade);
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException(
          "Read authoritative inventory item failed: " + invRow.id(), sqlFailure);
    }
  }

  private Map<String, Object> populatedInventoryItem(
      Connection connection,
      FeatureDb.InvRow invRow,
      int offset,
      ResultSet rows,
      String currentGrade)
      throws SQLException {
    float currentDurability = rows.getFloat("durability");
    float equipInfoMaxDurability =
        maximum(rows.getString("EquipInfo_MaxDurability"), currentDurability);
    int number = ItemHash.of(invRow.itemId());
    long characterId = rows.getLong("character_id");
    EquipmentDao.InventoryMetadata inventoryMetadata =
        this.equipment.inventoryMetadata(
            connection, characterId, invRow.id(), invRow.tab(), number);
    Map lookup =
        inventoryMetadata != null && inventoryMetadata.status() != null
            ? inventoryMetadata.status()
            : Map.of();
    List<Map<String, Object>> liveEnchants =
        EnchantService.loadWireEnchants(connection, characterId, invRow.id());
    Map currentLookup =
        NativeItemCodec.basic(
            number,
            invRow.id(),
            offset,
            currentGrade,
            currentDurability,
            equipInfoMaxDurability,
            lookup,
            NO_LOCK,
            expiration(rows.getString("expire_time")),
            liveEnchants);
    currentLookup.put("EnhanceLevel", (long) rows.getInt("enhance_level"));
    Map<String, Float> sortedLookup = readEnhanceFactors(connection, invRow.id());
    currentLookup.put("EnhanceFactors", floatEntries(sortedLookup));
    return currentLookup;
  }

  private static Map<String, Float> readEnhanceFactors(Connection connection, long instance)
      throws SQLException {
    Map<String, Float> sortedLookup = new TreeMap<>();

    try (PreparedStatement findEquipmentInstanceStatus =
        connection.prepareStatement(
            "SELECT status_key,value FROM equipment_instance_status WHERE instance_id=? AND kind='ENHANCE' ORDER BY status_key")) {
      findEquipmentInstanceStatus.setLong(1, instance);

      try (ResultSet currentRows = findEquipmentInstanceStatus.executeQuery()) {
        while (currentRows.next()) {
          sortedLookup.put(currentRows.getString(1), currentRows.getFloat(2));
        }
      }
    }

    return sortedLookup;
  }

  private static Map<String, Object> consumedDefinition(
      Connection connection, FeatureDb.InvRow invRow, int consumedDefinitionIndex)
      throws SQLException {
    Map lookup;
    try (PreparedStatement findItemInfo =
        connection.prepareStatement(
            "SELECT Grade,EquipInfo_EquipPart FROM ItemInfo WHERE row_id=? AND Id=?")) {
      findItemInfo.setLong(1, invRow.itemRowId());
      findItemInfo.setString(2, invRow.itemId());

      try (ResultSet rows = findItemInfo.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing consumed source definition: " + invRow.itemId());
        }

        String equipInfoEquipPart = rows.getString("EquipInfo_EquipPart");
        if (equipInfoEquipPart != null
            && !equipInfoEquipPart.isBlank()
            && !equipInfoEquipPart.equals("NONE")) {
          throw new IllegalStateException("Missing equipment instance metadata: " + invRow.id());
        }

        lookup =
            NativeItemCodec.basic(
                ItemHash.of(invRow.itemId()),
                invRow.id(),
                consumedDefinitionIndex,
                rows.getString("Grade"),
                0.0F,
                0.0F,
                Map.of(),
                NO_LOCK,
                NO_EXPIRATION,
                List.of());
      }
    }

    return lookup;
  }

  private static List<Map<String, Object>> floatEntries(Map<String, Float> lookup) {
    return new TreeMap<String, Float>(lookup)
        .entrySet().stream()
            .map(entry -> Map.<String, Object>of("Key", entry.getKey(), "Value", entry.getValue()))
            .toList();
  }

  private static float maximum(String maximumKey, float amount) {
    float currentAmount =
        maximumKey != null && !maximumKey.isBlank() ? Float.parseFloat(maximumKey) : amount;
    if (Float.isFinite(currentAmount) && !(currentAmount < 0.0F)) {
      return currentAmount;
    } else {
      throw new IllegalArgumentException("Invalid database maximum durability");
    }
  }

  private static long expiration(String expirationKey) {
    if (expirationKey != null && !expirationKey.isBlank()) {
      LocalDateTime localDateTime = FeaturePackets.parseExpire(expirationKey);
      if (localDateTime == null) {
        throw new IllegalArgumentException("Invalid persisted item expiration");
      } else {
        return micros(localDateTime);
      }
    } else {
      return NO_EXPIRATION;
    }
  }

  private static long micros(LocalDateTime localDateTime) {
    return ChronoUnit.MICROS.between(EPOCH, localDateTime);
  }
}
