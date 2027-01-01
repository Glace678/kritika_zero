// 【模块职责】只读解析 SQLite 掉落关联表、ItemInfo 耐久映射与表结构元数据探测工具。
// 【上游入口与下游输出】L016EasterEggDataLoader 委托本类读取掉落表、耐久度映射与安全 SQL 标识符辅助方法。
// 【线程模型与不变量】无共享可变状态，只读访问外部传入的 Connection；不修改或创建任何数据库表。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整表列探测逻辑后运行 L016SecretRoomEngineTest 验证目录真值加载。

package org.jfzr.expansion.l016;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.LootEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Package-private SQLite metadata and drop-table helper for L016 catalog loading. */
final class L016EasterEggDropLoader {
  private static final Logger log = LoggerFactory.getLogger(L016EasterEggDropLoader.class);

  private L016EasterEggDropLoader() {}

  static Map<String, List<LootEntry>> loadExternalDropMap(
      Connection conn, Map<String, Float> durabilities) {
    Map<String, List<LootEntry>> result = new HashMap<>();
    String[] candidateTables = {"IntrusionDropInfo", "EventIntrusionDrop", "IntrusionDrops"};
    for (String table : candidateTables) {
      if (tableExistsSafe(conn, table)) {
        readDropTable(conn, table, durabilities, result);
      }
    }
    return result;
  }

  private static void readDropTable(
      Connection conn,
      String tableName,
      Map<String, Float> durabilities,
      Map<String, List<LootEntry>> out) {
    Map<String, String> cols = readTableColumns(conn, tableName);
    String ownerCol = firstColumn(cols, "intrusionid", "intrusion_id", "npcid", "npc_id", "owner_id");
    String itemCol = firstColumn(cols, "itemid", "item_id", "dropitemid", "drop_item_id");
    if (ownerCol == null || itemCol == null) {
      return;
    }
    String countCol = firstColumn(cols, "count", "quantity", "drop_count");
    String goldCol = firstColumn(cols, "gold", "drop_gold");
    String gradeCol = firstColumn(cols, "grade", "drop_grade");
    String enhCol = firstColumn(cols, "enhancelevel", "enhance_level");
    String rankCol = firstColumn(cols, "rank", "npcrank", "npc_rank");
    String sql =
        "SELECT "
            + quote(ownerCol) + ", " + quote(itemCol)
            + optionalSelect(countCol, "1")
            + optionalSelect(goldCol, "0")
            + optionalSelect(gradeCol, "'COMMON'")
            + optionalSelect(enhCol, "0")
            + optionalSelect(rankCol, "1")
            + " FROM " + quote(tableName);
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String owner = trimOrNull(rs.getString(1));
        String itemId = trimOrNull(rs.getString(2));
        if (owner == null || itemId == null) {
          continue;
        }
        int count = Math.max(1, rs.getInt(3));
        long gold = Math.max(0L, rs.getLong(4));
        String grade = safeString(rs.getString(5));
        float dur = durabilities.getOrDefault(itemId, 0.0F);
        LootEntry entry =
            new LootEntry(
                itemId, count, gold, grade.isEmpty() ? "COMMON" : grade, Math.max(0, rs.getInt(6)),
                Math.max(1, rs.getInt(7)), dur);
        out.computeIfAbsent(owner, ignored -> new ArrayList<>()).add(entry);
      }
    } catch (SQLException ex) {
      log.warn("[l016] Failed to load drop table {}: {}", tableName, ex.getMessage());
    }
  }

  static Map<String, Float> loadItemDurabilities(Connection conn) {
    if (!tableExistsSafe(conn, "ItemInfo")) {
      return Map.of();
    }
    Map<String, String> cols = readTableColumns(conn, "ItemInfo");
    String idCol = firstColumn(cols, "id", "itemid", "item_id");
    String durCol = firstColumn(cols, "equipinfo_maxdurability", "maxdurability", "max_durability");
    if (idCol == null || durCol == null) {
      return Map.of();
    }
    Map<String, Float> result = new HashMap<>();
    String sql = "SELECT " + quote(idCol) + ", " + quote(durCol) + " FROM ItemInfo";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String id = trimOrNull(rs.getString(1));
        if (id != null) {
          result.putIfAbsent(id, rs.getFloat(2));
        }
      }
    } catch (SQLException ex) {
      log.debug("[l016] Unable to load ItemInfo durabilities: {}", ex.getMessage());
    }
    return result;
  }

  static boolean tableExistsSafe(Connection conn, String tableName) {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    } catch (SQLException ex) {
      return false;
    }
  }

  static Map<String, String> readTableColumns(Connection conn, String tableName) {
    Map<String, String> cols = new LinkedHashMap<>();
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(" + quote(tableName) + ")");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String name = rs.getString("name");
        if (name != null) {
          cols.put(name.toLowerCase(Locale.ROOT), name);
        }
      }
    } catch (SQLException ex) {
      log.debug("[l016] PRAGMA table_info failed for {}: {}", tableName, ex.getMessage());
    }
    return cols;
  }

  static String firstColumn(Map<String, String> cols, String... names) {
    for (String name : names) {
      String found = cols.get(name);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  static String optionalSelect(String col, String defaultSql) {
    return col == null ? ", " + defaultSql : ", " + quote(col);
  }

  static String quote(String ident) {
    return "\"" + ident.replace("\"", "\"\"") + "\"";
  }

  static String trimOrNull(String raw) {
    if (raw == null) {
      return null;
    }
    String trimmed = raw.strip();
    return trimmed.isEmpty() ? null : trimmed;
  }

  static String safeString(String raw) {
    return raw == null ? "" : raw.strip();
  }
}
