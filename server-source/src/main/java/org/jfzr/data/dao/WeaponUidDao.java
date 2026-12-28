/* 【模块职责】读取武器的组件 UID 和静态属性。
 * 【上游入口与下游输出】GameContext 的武器数据入口查询 weapon_uid_map 与 weapon_attr_map。
 * 【线程模型与不变量】每次取独立连接，找不到映射返回 null，属性按键排序。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测未知物品与多个候选时的选取顺序，不生成未经配置的 UID。
 */

package org.jfzr.data.dao;

import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;

public final class WeaponUidDao {
  private final Database db;

  private static final String COLUMNS = "item_id, uid_lo, uid_mid, uid_hi, class_code, attack_power";

  public WeaponUidDao(Database db) {
    this.db = db;
  }

  public Entry findByItemId(long itemId) {
    String sql = "SELECT " + COLUMNS + " FROM weapon_uid_map WHERE item_id = ?";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setLong(1, itemId);
      try (var rows = query.executeQuery()) {
        return rows.next() ? readEntry(rows) : null;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("读武器 uid 映射失败: " + itemId, failure);
    }
  }

  public Entry findWeaponFromEquipIds(String equipIds) {
    if (equipIds == null || equipIds.isBlank()) {
      return null;
    }
    for (String raw : equipIds.split(",")) {
      String text = raw.trim();
      if (text.isEmpty()) {
        continue;
      }
      long itemId;
      try {
        itemId = Long.parseLong(text);
      } catch (NumberFormatException notAnId) {
        continue;
      }
      Entry entry = findByItemId(itemId);
      if (entry != null) {
        return entry;
      }
    }
    return null;
  }

  public Map<Long, Entry> all() {
    var entries = new LinkedHashMap<Long, Entry>();
    String sql = "SELECT " + COLUMNS + " FROM weapon_uid_map ORDER BY item_id";
    try (var connection = db.open();
        var query = connection.prepareStatement(sql);
        var rows = query.executeQuery()) {
      while (rows.next()) {
        Entry entry = readEntry(rows);
        entries.put(entry.itemId(), entry);
      }
      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException("读武器 uid 映射表失败", failure);
    }
  }

  private static Entry readEntry(ResultSet rows) throws java.sql.SQLException {
    Double attackPower = rows.getObject(6) == null ? null : rows.getDouble(6);
    return new Entry(rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getInt(4),
        rows.getString(5), attackPower);
  }

  public List<Attr> attrsOf(long itemId) {
    var entries = new ArrayList<Attr>();
    String sql = "SELECT attr_key, attr_value FROM weapon_attr_map WHERE item_id = ? ORDER BY attr_key";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setLong(1, itemId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          Number value = (Number) rows.getObject(2);
          entries.add(new Attr(rows.getString(1), value == null ? 0.0 : value.doubleValue()));
        }
      }
      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException("读武器属性失败: " + itemId, failure);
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
