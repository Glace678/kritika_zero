// 【模块职责】按角色持有称号及槽位记录选择，并合并称号属性。
// 【上游入口与下游输出】TitleSelectionSync 和 PlayerStatusCalculator 调用；读取 quest_title_definition 与持有记录。
// 【线程模型与不变量】只能选择本角色已持有项；p4_selected_title 保存槽位，不另授予称号。
// 【安全修改指南（供人类与轻量 AI 阅读）】改槽位及属性时覆盖重复选择、移除和他角色持有。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;

/** The selected-title slots can reference only an active title already earned by that character. */
public final class TitleSelection {
  public static final int SLOT_COUNT = 5;

  private TitleSelection() {}

  public record Entry(int slot, String id, long oid, Map<String, Double> status) {}

  public record SelectedDetail(
      int slot,
      String id,
      long oid,
      long expiresAt,
      boolean permanent,
      List<String> eventOptions,
      Map<String, Double> status,
      Map<String, Double> baseStatus,
      Map<String, Double> periodStatus) {
    public SelectedDetail(
        int slot,
        String id,
        long oid,
        long expiresAt,
        boolean permanent,
        List<String> eventOptions,
        Map<String, Double> status) {
      this(slot, id, oid, expiresAt, permanent, eventOptions, status, status, Map.of());
    }
  }

  public record TitleEvaluation(
      Map<String, Double> baseStatus,
      Map<String, Double> periodStatus,
      long expiresAt,
      boolean active) {}

  public record BonusSummary(
      List<SelectedDetail> equipped,
      Map<String, Double> totalBonuses,
      List<String> expiredUnequipped) {}

  private record OwnedTitle(
      long oid,
      TitleLifecycle.ParsedDefinition definition,
      TitleLifecycle.MetaRow meta,
      long expiresAt) {}

  private record ExpiredSlot(int slot, long oid) {}

  private record ScanResult(
      List<SelectedDetail> active, List<ExpiredSlot> expiredSlots, List<String> expiredIds) {}

  private static long nowEpochSec() {
    return Instant.now().getEpochSecond();
  }

  private static OwnedTitle checkedOwnedTitle(
      Connection connection, long owner, String title, long nowEpochSec, boolean requireActive)
      throws SQLException {
    boolean hasMeta = TitleLifecycle.hasMetaTable(connection);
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
        long oid = record.getLong(1);
        var definition = TitleLifecycle.parseDefinition(record.getString(2));
        var meta = TitleLifecycle.readMeta(connection, hasMeta, owner, title);
        long expiresAt = TitleLifecycle.resolveExpiresAt(meta, definition);
        if (requireActive && !TitleLifecycle.isActiveAt(expiresAt, nowEpochSec)) {
          throw new IllegalArgumentException("Expired title");
        }
        return new OwnedTitle(oid, definition, meta, expiresAt);
      }
    }
  }

  public static void set(Database db, long owner, int slot, String title) {
    setAt(db, owner, slot, title, nowEpochSec());
  }

  public static void setAt(Database db, long owner, int slot, String title, long nowEpochSec) {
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
      deleteSlots(connection, owner, scanSelected(connection, owner, nowEpochSec).expiredSlots());
      if (title.isEmpty()) {
        DailyMissionService.change(
            connection,
            "DELETE FROM p4_selected_title WHERE character_id=? AND slot=?",
            owner,
            slot);
      } else {
        long oid = checkedOwnedTitle(connection, owner, title, nowEpochSec, true).oid();
        DailyMissionService.change(
            connection,
            "DELETE FROM p4_selected_title WHERE character_id=? AND oid=? AND slot<>?",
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
    return selectedAt(db, owner, nowEpochSec());
  }

  public static List<Entry> selectedAt(Database db, long owner, long nowEpochSec) {
    var result = new ArrayList<Entry>();
    for (SelectedDetail detail : selectedDetailsAt(db, owner, nowEpochSec)) {
      result.add(new Entry(detail.slot(), detail.id(), detail.oid(), detail.status()));
    }
    return List.copyOf(result);
  }

  public static List<SelectedDetail> selectedDetails(Database db, long owner) {
    return selectedDetailsAt(db, owner, nowEpochSec());
  }

  public static List<SelectedDetail> selectedDetailsAt(Database db, long owner, long nowEpochSec) {
    return bonusSummary(db, owner, nowEpochSec).equipped();
  }

  public static List<String> pruneExpired(Database db, long owner) {
    return pruneExpiredAt(db, owner, nowEpochSec());
  }

  public static List<String> pruneExpiredAt(Database db, long owner, long nowEpochSec) {
    return bonusSummary(db, owner, nowEpochSec).expiredUnequipped();
  }

  public static TitleEvaluation evaluateTitle(
      String definitionXml, Long metaExpiresAt, long nowEpochSec) {
    var definition = TitleLifecycle.parseDefinition(definitionXml);
    var meta =
        metaExpiresAt == null
            ? TitleLifecycle.MetaRow.EMPTY
            : new TitleLifecycle.MetaRow(true, List.of(), metaExpiresAt);
    long expiresAt = TitleLifecycle.resolveExpiresAt(meta, definition);
    boolean active = TitleLifecycle.isActiveAt(expiresAt, nowEpochSec);
    return new TitleEvaluation(
        definition.baseStatus(), definition.periodStatus(), expiresAt, active);
  }

  public static boolean isOwnedActiveAt(Database db, long owner, String titleId, long nowEpochSec) {
    if (owner <= 0 || titleId == null || titleId.isBlank()) {
      return false;
    }
    try (Connection connection = db.open()) {
      boolean hasMeta = TitleLifecycle.hasMetaTable(connection);
      try (var find =
          connection.prepareStatement(
              """
              SELECT d.definition_xml FROM character_quest_title t
                JOIN game_character c ON c.id=t.character_id AND c.delete_at IS NULL
                JOIN quest_title_definition d ON d.title_id=t.title_id
                WHERE t.character_id=? AND t.title_id=?
              """)) {
        find.setLong(1, owner);
        find.setString(2, titleId);
        try (var rows = find.executeQuery()) {
          if (!rows.next()) {
            return false;
          }
          var definition = TitleLifecycle.parseDefinition(rows.getString(1));
          var meta = TitleLifecycle.readMeta(connection, hasMeta, owner, titleId);
          long expiresAt = TitleLifecycle.resolveExpiresAt(meta, definition);
          return TitleLifecycle.isActiveAt(expiresAt, nowEpochSec);
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot check owned title expiry", failure);
    }
  }

  public static long renew(Database db, long owner, String titleId, long durationSeconds) {
    return renewAt(db, owner, titleId, durationSeconds, nowEpochSec());
  }

  public static long renewAt(
      Database db, long owner, String titleId, long durationSeconds, long nowEpochSec) {
    if (!db.solo().enabled() || owner <= 0 || titleId == null || titleId.isBlank()) {
      throw new IllegalArgumentException("Invalid title renewal target");
    }
    if (durationSeconds < 0L) {
      throw new IllegalArgumentException("Invalid title duration");
    }
    P4Sdb.id(titleId);
    try (Connection connection = db.open();
        var txn = new WriteTxn(connection)) {
      if (!DailyMissionService.exists(
          connection, "SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL", owner)) {
        throw new IllegalArgumentException("No active owner");
      }
      OwnedTitle owned = checkedOwnedTitle(connection, owner, titleId, nowEpochSec, false);
      long nextExpiry =
          TitleLifecycle.stackedExpiry(owned.expiresAt(), durationSeconds, nowEpochSec);
      List<String> events = TitleLifecycle.resolveEventOptions(owned.meta(), owned.definition());
      TitleLifecycle.upsertMeta(connection, owner, titleId, events, nextExpiry);
      bumpStatusRevision(connection, owner);
      txn.commit();
      return nextExpiry;
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot renew local title", failure);
    }
  }

  private static void bumpStatusRevision(Connection connection, long owner) throws SQLException {
    if (!org.jfzr.economy.TradeModels.tableExists(connection, "p3_status_revision")) {
      return;
    }
    DailyMissionService.change(
        connection,
        """
        INSERT INTO p3_status_revision(character_id,revision) VALUES(?,1)
        ON CONFLICT(character_id) DO UPDATE SET revision=revision+1
        """,
        owner);
  }

  public static Map<String, Double> bonuses(Database db, long owner) {
    return bonusesAt(db, owner, nowEpochSec());
  }

  public static Map<String, Double> bonusesAt(Database db, long owner, long nowEpochSec) {
    return bonusSummary(db, owner, nowEpochSec).totalBonuses();
  }

  public static BonusSummary bonusSummary(Database db, long owner, long nowEpochSec) {
    if (!db.solo().enabled() || owner <= 0) {
      return new BonusSummary(List.of(), Map.of(), List.of());
    }
    try (Connection connection = db.open()) {
      ScanResult scan = scanSelected(connection, owner, nowEpochSec);
      if (!scan.expiredSlots().isEmpty()) {
        scan = pruneExpiredInTxn(connection, owner, nowEpochSec);
      }
      var points = new TreeMap<String, Double>();
      for (SelectedDetail detail : scan.active()) {
        detail.status().forEach((key, value) -> points.merge(key, value, Double::sum));
      }
      return new BonusSummary(scan.active(), Map.copyOf(points), scan.expiredIds());
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read selected titles", failure);
    }
  }

  private static ScanResult pruneExpiredInTxn(
      Connection connection, long owner, long nowEpochSec) throws SQLException {
    try (var txn = new WriteTxn(connection)) {
      ScanResult fresh = scanSelected(connection, owner, nowEpochSec);
      if (!fresh.expiredSlots().isEmpty()) {
        deleteSlots(connection, owner, fresh.expiredSlots());
        txn.commit();
      }
      return fresh;
    }
  }

  private static ScanResult scanSelected(Connection connection, long owner, long nowEpochSec)
      throws SQLException {
    boolean hasMeta = TitleLifecycle.hasMetaTable(connection);
    var active = new ArrayList<SelectedDetail>();
    var expiredSlots = new ArrayList<ExpiredSlot>();
    var expiredIds = new ArrayList<String>();
    try (var findP =
        connection.prepareStatement(
            """
            SELECT s.slot,t.title_id,t.oid,d.definition_xml FROM p4_selected_title s
              JOIN game_character c ON c.id=s.character_id AND c.delete_at IS NULL
              JOIN character_quest_title t ON t.oid=s.oid AND t.character_id=s.character_id
              JOIN quest_title_definition d ON d.title_id=t.title_id
              WHERE s.character_id=? ORDER BY s.slot
            """)) {
      findP.setLong(1, owner);
      try (var rows = findP.executeQuery()) {
        while (rows.next()) {
          collectRow(connection, hasMeta, owner, nowEpochSec, rows, active, expiredSlots, expiredIds);
        }
      }
    }
    return new ScanResult(List.copyOf(active), List.copyOf(expiredSlots), List.copyOf(expiredIds));
  }

  private static void collectRow(
      Connection connection,
      boolean hasMeta,
      long owner,
      long nowEpochSec,
      java.sql.ResultSet rows,
      List<SelectedDetail> active,
      List<ExpiredSlot> expiredSlots,
      List<String> expiredIds)
      throws SQLException {
    int slot = rows.getInt(1);
    String titleId = rows.getString(2);
    long oid = rows.getLong(3);
    var definition = TitleLifecycle.parseDefinition(rows.getString(4));
    var meta = TitleLifecycle.readMeta(connection, hasMeta, owner, titleId);
    long expiresAt = TitleLifecycle.resolveExpiresAt(meta, definition);
    if (!TitleLifecycle.isActiveAt(expiresAt, nowEpochSec)) {
      expiredSlots.add(new ExpiredSlot(slot, oid));
      expiredIds.add(titleId);
      return;
    }
    var effectiveStatus = TitleLifecycle.effectiveStatus(definition, expiresAt, nowEpochSec);
    var events = TitleLifecycle.resolveEventOptions(meta, definition);
    active.add(
        new SelectedDetail(
            slot,
            titleId,
            oid,
            expiresAt,
            expiresAt == 0L,
            events,
            effectiveStatus,
            definition.baseStatus(),
            definition.periodStatus()));
  }

  private static void deleteSlots(Connection connection, long owner, List<ExpiredSlot> slots)
      throws SQLException {
    for (ExpiredSlot expired : slots) {
      DailyMissionService.change(
          connection,
          "DELETE FROM p4_selected_title WHERE character_id=? AND slot=? AND oid=?",
          owner,
          expired.slot(),
          expired.oid());
    }
  }
}
