// 【模块职责】保留装备 DAO 原有入口、角色同步锁、共享定义缓存与公共记录。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.ItemHash;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class EquipmentDao {
  static final Logger log = LoggerFactory.getLogger(EquipmentDao.class);

  final Database db;

  final Path resourceDatabase;

  final Map<String, EquipmentDao.DefinitionStatus> xmlCache = new ConcurrentHashMap<>();

  public EquipmentDao(Database inputDb) {
    this(inputDb, null);
  }

  public EquipmentDao(Database inputDb, String text) {
    this.db = inputDb;
    Path path = text != null && !text.isBlank()
        ? Path.of(text).toAbsolutePath().normalize()
        : inputDb.file().getParent().resolve("../../Resource").normalize();
    this.resourceDatabase = path.resolve("Common/Database");
  }

  public Long equipIdOf(long equipIdOfId, String equipIdOfKey) {
    return EquipmentSlots.equipIdOf(this, equipIdOfId, equipIdOfKey);
  }

  public Long mainWeaponId(long mainWeaponIdId) {
    return EquipmentSlots.equipIdOf(this, mainWeaponIdId, "MAIN_WEAPON");
  }

  public List<Integer> equipIds(long equipIdsId) {
    return EquipmentSlots.equipIds(this, equipIdsId);
  }

  public EquipmentDao.Detail detail(long detailId) {
    return EquipmentSlots.detail(this, detailId);
  }

  public EquipmentDao.Detail mainWeaponDetail(long mainWeaponDetailId) {
    Long currentMainWeaponId = mainWeaponId(mainWeaponDetailId);
    return currentMainWeaponId == null ? null : EquipmentSlots.detail(this, currentMainWeaponId);
  }

  public String defaultEquipment(int defaultEquipmentIndex, String defaultEquipmentKey) {
    return EquipmentSlots.defaultEquipment(this, defaultEquipmentIndex, defaultEquipmentKey);
  }

  public String mainWeapon(int mainWeaponIndex) {
    return EquipmentSlots.defaultEquipment(this, mainWeaponIndex, "MAIN_WEAPON");
  }

  public void ensureDefaults(long ensureDefaultsId, int ensureDefaultsIndex) {
    EquipmentSlots.ensureDefaults(this, ensureDefaultsId, ensureDefaultsIndex);
  }

  record CharacterFingerprint(Integer level, Integer classId, String unlockSignature) {
    static CharacterFingerprint read(Database db, long characterId) throws Exception {
      try (Connection connection = db.open()) {
        return read(connection, characterId);
      }
    }

    static CharacterFingerprint read(Connection connection, long characterId) throws Exception {
      Integer[] levelAndClass = readLevelAndClass(connection, characterId);
      String unlockSignature = readUnlockSignature(connection, characterId);
      return new CharacterFingerprint(levelAndClass[0], levelAndClass[1], unlockSignature);
    }

    private static Integer[] readLevelAndClass(Connection connection, long characterId)
        throws Exception {
      if (!EquipmentDefinitionStatus.hasTable(connection, "game_character")
          || !TradeModels.columnExists(connection, "game_character", "level")
          || !TradeModels.columnExists(connection, "game_character", "class_id")) {
        return new Integer[] {null, null};
      }
      try (PreparedStatement ps =
          connection.prepareStatement("SELECT level, class_id FROM game_character WHERE id=?")) {
        ps.setLong(1, characterId);
        try (ResultSet rows = ps.executeQuery()) {
          if (!rows.next()) {
            return new Integer[] {null, null};
          }
          return new Integer[] {readNullableInt(rows, 1), readNullableInt(rows, 2)};
        }
      }
    }

    private static Integer readNullableInt(ResultSet rows, int columnIndex) throws Exception {
      Object value = rows.getObject(columnIndex);
      return value instanceof Number number ? number.intValue() : null;
    }

    private static String readUnlockSignature(Connection connection, long characterId)
        throws Exception {
      if (!EquipmentDefinitionStatus.hasTable(connection, "character_quest_equip_unlock")
          || !TradeModels.columnExists(connection, "character_quest_equip_unlock", "equip_part")) {
        return "";
      }
      StringBuilder signature = new StringBuilder();
      try (PreparedStatement ps =
          connection.prepareStatement(
              "SELECT DISTINCT equip_part FROM character_quest_equip_unlock"
                  + " WHERE character_id=? AND equip_part IS NOT NULL ORDER BY equip_part")) {
        ps.setLong(1, characterId);
        try (ResultSet rows = ps.executeQuery()) {
          while (rows.next()) {
            String part = rows.getString(1);
            signature.append(part.length()).append(':').append(part).append('|');
          }
        }
      }
      return signature.toString();
    }
  }

  record CachedGear(
      long revision,
      EquipmentSnapshot snapshot,
      long nextExpireEpochMs,
      CharacterFingerprint fingerprint) {}

  final java.util.LinkedHashMap<Long, CachedGear> snapshots =
      new java.util.LinkedHashMap<>(32, .75f, true);

  public synchronized EquipmentSnapshot snapshot(long snapshotId) {
    return EquipmentLoadoutSnapshot.snapshot(this, snapshotId);
  }

  public Map<String, Float> inventoryBaseStatus(
      long inventoryBaseStatusId, long inputInventoryBaseStatusId, int inventoryBaseStatusIndex) {
    return InventoryStatusSource.inventoryBaseStatus(
        this, inventoryBaseStatusId, inputInventoryBaseStatusId, inventoryBaseStatusIndex);
  }

  public List<EquipmentDao.IncreaseStatus> inventoryBaseStatusEntries(
      long inventoryBaseStatusEntriesId, long inputInventoryBaseStatusEntriesId,
      int inventoryBaseStatusEntriesIndex) {
    return InventoryStatusSource.inventoryBaseStatusEntries(this, inventoryBaseStatusEntriesId,
        inputInventoryBaseStatusEntriesId, inventoryBaseStatusEntriesIndex);
  }

  public InventoryMetadata inventoryMetadata(long role, long instance, int tab, int itemHash) {
    return InventoryStatusSource.inventoryMetadata(this, role, instance, tab, itemHash);
  }

  public InventoryMetadata inventoryMetadata(Connection connection, long role, long instance,
      int tab, int itemHash) {
    return InventoryStatusSource.inventoryMetadata(this, connection, role, instance, tab, itemHash);
  }

  // A committed card identifies the item instance, even if the player has since moved it to another tab.
  public InventoryMetadata committedRewardMetadata(long role, long instance, int itemHash) {
    return InventoryStatusSource.inventoryMetadata(this, role, instance, null, itemHash);
  }

  static record DefinitionStatus(String stamp, Map<String, Float> values) {}

  public static record Detail(long equipId, String itemDefId, String nameKey, String nameCn,
      String iconPath, String meshPath, Integer itemLevel, String grade, String equipCategory,
      String equipPart, String dropModelCategory, Double attackPower, Integer uidLo, Integer uidMid,
      Integer uidHi) {
    public int[] uid() {
      if (this.itemDefId != null && !this.itemDefId.isBlank()) {
        int number = ItemHash.of(this.itemDefId);
        return new int[] {number & 65535, number >>> 16 & 65535, 0};
      } else {
        return null;
      }
    }
  }

  public static record IncreaseStatus(
      String id, String increaseType, float value, float relativeRate) {}

  public static record InventoryMetadata(
      String grade, Float durability, Map<String, Float> status, int enhanceLevel) {
    public InventoryMetadata(String text, Float floatValue, Map<String, Float> lookup) {
      this(text, floatValue, lookup, 0);
    }
  }
}
