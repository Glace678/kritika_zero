// 【模块职责】按角色持有称号及槽位记录选择，并合并称号属性。
// 【上游入口与下游输出】TitleSelectionSync 和 PlayerStatusCalculator 调用；读取 quest_title_definition 与持有记录。
// 【线程模型与不变量】只能选择本角色已持有项；p4_selected_title 保存槽位，不另授予称号。
// 【安全修改指南（供人类与轻量 AI 阅读）】改槽位及属性时覆盖重复选择、移除和他角色持有。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestRulesDao;

/** The selected-title slots can reference only a title already earned by that same character. */
public final class TitleSelection {
  public static final int SLOT_COUNT = 5;

  private TitleSelection() {}

  public record Entry(int slot, String id, long oid, Map<String, Double> status) {}

  private static long checkedTitleOid(Connection connection, long owner, String title)
      throws SQLException {
    long oid;
    try (var findCharacterQuestTitle =
        connection.prepareStatement(
            """
            SELECT t.oid,d.definition_xml FROM character_quest_title t JOIN quest_title_definition d
              ON d.title_id=t.title_id WHERE t.character_id=? AND t.title_id=?
            """)) {
      findCharacterQuestTitle.setLong(1, owner);
      findCharacterQuestTitle.setString(2, title);
      try (var record = findCharacterQuestTitle.executeQuery()) {
        if (!record.next()) {
          throw new IllegalArgumentException("Unowned title");
        }

        oid = record.getLong(1);
        status(record.getString(2)); // Check native definition before changing a slot.
      }
    }
    return oid;
  }

  public static void set(Database db, long owner, int slot, String title) {
    if (!db.solo().enabled() || owner <= 0 || slot < 0 || slot >= SLOT_COUNT || title == null) {
      throw new IllegalArgumentException("Invalid title selector");
    }
    if (!title.isEmpty()) {
      P4Sdb.id(title);
    }

    try (Connection connection = db.open();
        var txn = new WriteTxn(connection)) {
      if (!DailyMissionService.exists(
          connection, "SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL", owner)) {
        throw new IllegalArgumentException("No active owner");
      }
      if (title.isEmpty()) {
        DailyMissionService.change(
            connection,
            "DELETE FROM p4_selected_title WHERE character_id=? AND slot=?",
            owner,
            slot);
      } else {
        long oid;
        oid = checkedTitleOid(connection, owner, title);
        DailyMissionService.change(
            connection,
            """
            DELETE FROM p4_selected_title WHERE character_id=? AND oid=? AND slot<>?
            """,
            owner,
            oid,
            slot);
        DailyMissionService.change(
            connection,
            """
            INSERT INTO p4_selected_title(character_id,slot,oid) VALUES(?,?,?)
            ON CONFLICT(character_id,slot) DO UPDATE SET oid=excluded.oid WHERE p4_selected_title.oid<>excluded.oid
            """,
            owner,
            slot,
            oid);
      }
      txn.commit();
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot select a local title", failure);
    }
  }

  public static List<Entry> selected(Database db, long owner) {
    if (!db.solo().enabled()) {
      return List.of();
    }

    try (var connection = db.open();
        var findP =
            connection.prepareStatement(
                """
                SELECT s.slot,t.title_id,t.oid,d.definition_xml FROM p4_selected_title s
                  JOIN character_quest_title t ON t.oid=s.oid AND t.character_id=s.character_id
                  JOIN quest_title_definition d ON d.title_id=t.title_id
                  WHERE s.character_id=? ORDER BY s.slot
                """)) {
      findP.setLong(1, owner);
      var selected = new java.util.ArrayList<Entry>();
      try (var rows = findP.executeQuery()) {
        while (rows.next()) {
          selected.add(
              new Entry(
                  rows.getInt(1), rows.getString(2), rows.getLong(3), status(rows.getString(4))));
        }
      }
      return List.copyOf(selected);
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read selected titles", failure);
    }
  }

  public static Map<String, Double> bonuses(Database db, long owner) {
    var points = new TreeMap<String, Double>();
    for (Entry title : selected(db, owner)) {
      title.status().forEach((bonusesKey, v) -> points.merge(bonusesKey, v, Double::sum));
    }
    return points;
  }

  private static Map<String, Double> status(String xml) {
    try {
      var title = QuestRulesDao.parse(xml);
      if (!title.child("EventOptionList").empty() || !title.child("PeriodOption").empty()) {
        throw new IllegalArgumentException("Unsupported time-limited title effect");
      }
      var result = new TreeMap<String, Double>();
      for (var pair : title.child("Status").pairs().entrySet()) {
        var v = Double.parseDouble(pair.getValue());
        if (!Double.isFinite(v)) {
          throw new IllegalArgumentException("Invalid title status");
        }

        result.put(pair.getKey(), v);
      }
      return Map.copyOf(result);
    } catch (Exception failure) {
      throw new IllegalArgumentException("Invalid title definition", failure);
    }
  }
}
