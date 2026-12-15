/*
 * 【模块职责】读取武器的组件 UID 和静态属性。
 * 【上游入口与下游输出】GameContext 的武器数据入口查询 weapon_uid_map 与 weapon_attr_map。
 * 【线程模型与不变量】每次取独立连接，找不到映射返回 null，属性按键排序。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测未知物品与多个候选时的选取顺序，不生成未经配置的 UID。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;

public final class WeaponUidDao {
  private final Database db;

  public WeaponUidDao(Database inputDb) {
    this.db = inputDb;
  }

  public WeaponUidDao.Entry findByItemId(long inputItemId) {
    try {
      WeaponUidDao.Entry entry;
      try (Connection connection = this.db.open();
          PreparedStatement findWeaponUidMap =
              connection.prepareStatement(
                  "SELECT item_id, uid_lo, uid_mid, uid_hi, class_code, attack_power FROM weapon_uid_map WHERE item_id = ?"); ) {
        findWeaponUidMap.setLong(1, inputItemId);

        try (ResultSet rows = findWeaponUidMap.executeQuery()) {
          if (!rows.next()) {
            return null;
          }

          entry =
              new WeaponUidDao.Entry(
                  rows.getLong(1),
                  rows.getInt(2),
                  rows.getInt(3),
                  rows.getInt(4),
                  rows.getString(5),
                  rows.getObject(6) == null ? null : rows.getDouble(6));
        }
      }

      return entry;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u6b66\u5668 uid \u6620\u5c04\u5931\u8d25: " + inputItemId, failure);
    }
  }

  public WeaponUidDao.Entry findWeaponFromEquipIds(String findWeaponFromEquipIdsKey) {
    if (!(findWeaponFromEquipIdsKey != null && !findWeaponFromEquipIdsKey.isBlank())) {
      return null;
    }

    for (String text : findWeaponFromEquipIdsKey.split(",")) {
      String currentText = text.trim();
      if (!currentText.isEmpty()) {
        long identifier;
        try {
          identifier = Long.parseLong(currentText);
        } catch (NumberFormatException numberFormatException) {
          continue;
        }

        WeaponUidDao.Entry entry = this.findByItemId(identifier);
        if (entry != null) {
          return entry;
        }
      }
    }

    return null;
  }

  public Map<Long, WeaponUidDao.Entry> all() {
    LinkedHashMap orderedLookup = new LinkedHashMap();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findWeaponUidMap =
              connection.prepareStatement(
                  "SELECT item_id, uid_lo, uid_mid, uid_hi, class_code, attack_power FROM weapon_uid_map ORDER BY item_id");
          ResultSet rows = findWeaponUidMap.executeQuery(); ) {
        while (rows.next()) {
          orderedLookup.put(
              rows.getLong(1),
              new WeaponUidDao.Entry(
                  rows.getLong(1),
                  rows.getInt(2),
                  rows.getInt(3),
                  rows.getInt(4),
                  rows.getString(5),
                  rows.getObject(6) == null ? null : rows.getDouble(6)));
        }
      }

      return orderedLookup;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u6b66\u5668 uid \u6620\u5c04\u8868\u5931\u8d25", failure);
    }
  }

  public List<WeaponUidDao.Attr> attrsOf(long attrsOfId) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findWeaponAttrMap =
              connection.prepareStatement(
                  "SELECT attr_key, attr_value FROM weapon_attr_map WHERE item_id = ? ORDER BY attr_key"); ) {
        findWeaponAttrMap.setLong(1, attrsOfId);

        try (ResultSet rows = findWeaponAttrMap.executeQuery()) {
          while (rows.next()) {
            Object currentValue = rows.getObject(2);
            entries.add(
                new WeaponUidDao.Attr(
                    rows.getString(1),
                    currentValue == null ? 0.0 : ((Number) currentValue).doubleValue()));
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u6b66\u5668\u5c5e\u6027\u5931\u8d25: " + attrsOfId, failure);
    }
  }

  public static record Attr(String key, double value) {}

  public static record Entry(
      long itemId, int uidLo, int uidMid, int uidHi, String classCode, Double attackPower) {
    public int[] uid() {
      return new int[] {this.uidLo, this.uidMid, this.uidHi};
    }

    public boolean hasAttackPower() {
      return this.attackPower != null;
    }
  }
}
