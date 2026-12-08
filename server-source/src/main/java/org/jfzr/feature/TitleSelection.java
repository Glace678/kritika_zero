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

    public static void set(Database db, long owner, int slot, String title) {
        if (!db.solo().enabled() || owner <= 0 || slot < 0 || slot >= SLOT_COUNT || title == null) {
            throw new IllegalArgumentException("Invalid title selector");
        }
        if (!title.isEmpty()) P4Sdb.id(title);
        try (Connection c = db.open(); var txn = new WriteTxn(c)) {
            if (!DailyMissionService.exists(c, "SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL", owner)) {
                throw new IllegalArgumentException("No active owner");
            }
            if (title.isEmpty()) {
                DailyMissionService.change(c, "DELETE FROM p4_selected_title WHERE character_id=? AND slot=?", owner, slot);
            } else {
                long oid;
                try (var q = c.prepareStatement("""
                    SELECT t.oid,d.definition_xml FROM character_quest_title t JOIN quest_title_definition d
                      ON d.title_id=t.title_id WHERE t.character_id=? AND t.title_id=?
                    """)) {
                    q.setLong(1, owner);
                    q.setString(2, title);
                    try (var record = q.executeQuery()) {
                        if (!record.next()) throw new IllegalArgumentException("Unowned title");
                        oid = record.getLong(1);
                        status(record.getString(2)); // Check native definition before changing a slot.
                    }
                }
                DailyMissionService.change(c, """
                    DELETE FROM p4_selected_title WHERE character_id=? AND oid=? AND slot<>?
                    """, owner, oid, slot);
                DailyMissionService.change(c, """
                    INSERT INTO p4_selected_title(character_id,slot,oid) VALUES(?,?,?)
                    ON CONFLICT(character_id,slot) DO UPDATE SET oid=excluded.oid WHERE p4_selected_title.oid<>excluded.oid
                    """, owner, slot, oid);
            }
            txn.commit();
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot select a local title", failure);
        }
    }

    public static List<Entry> selected(Database db, long owner) {
        if (!db.solo().enabled()) return List.of();
        try (var c = db.open(); var q = c.prepareStatement("""
            SELECT s.slot,t.title_id,t.oid,d.definition_xml FROM p4_selected_title s
              JOIN character_quest_title t ON t.oid=s.oid AND t.character_id=s.character_id
              JOIN quest_title_definition d ON d.title_id=t.title_id
              WHERE s.character_id=? ORDER BY s.slot
            """)) {
            q.setLong(1, owner);
            var selected = new java.util.ArrayList<Entry>();
            try (var rows = q.executeQuery()) {
                while (rows.next()) selected.add(new Entry(rows.getInt(1), rows.getString(2), rows.getLong(3),
                    status(rows.getString(4))));
            }
            return List.copyOf(selected);
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot read selected titles", failure);
        }
    }

    public static Map<String, Double> bonuses(Database db, long owner) {
        var points = new TreeMap<String, Double>();
        for (Entry title : selected(db, owner)) {
            title.status().forEach((k, v) -> points.merge(k, v, Double::sum));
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
                if (!Double.isFinite(v)) throw new IllegalArgumentException("Invalid title status");
                result.put(pair.getKey(), v);
            }
            return Map.copyOf(result);
        } catch (Exception failure) {
            throw new IllegalArgumentException("Invalid title definition", failure);
        }
    }
}
