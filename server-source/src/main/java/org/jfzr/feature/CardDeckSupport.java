// 【模块职责】管理卡片收藏卡组槽位装配、战绩累计与卡组属性汇总持久化。
// 【上下游】由 Phase9WireCardCollection 调用；读写 account_login_card 与 p9_card_deck_* 表并触发被动缓存失效。
// 【线程模型与不变量】所有写操作在单一 SQLite WriteTxn 内原子提交或回滚；同卡不可重复占槽，静态属性严格来源于原版 XML。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更槽位上限先核 AutoBattleInfo.xml；改写后运行 LoopG07CollectionSoulRegression。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.exec;
import static org.jfzr.feature.Phase9Endgame.one;
import static org.jfzr.feature.Phase9Endgame.require;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;

public final class CardDeckSupport {
  public static final int MAX_DECK_SLOTS = 5;
  public static final int MAX_CARD_LEVEL = 15;
  private static final String SUMMARY_REV_TRIGGER_PREFIX = "p9_rev_card_deck_summary_";
  private static final String PHASE9_SUMMARY_REV_TRIGGER_PREFIX = "p9_rev_p9_card_deck_summary_";
  private static final List<String> REVISION_TRIGGER_OPS = List.of("INSERT", "UPDATE", "DELETE");

  public enum BattleOutcome {
    WIN,
    DRAW,
    LOSS
  }

  public record DeckSlot(
      int slotIndex, String cardId, int count, int level, int wins, int draws, int losses) {}

  public record DeckSummary(
      int equippedCount,
      int totalStarLevel,
      int totalWins,
      int totalDraws,
      int totalLosses,
      Map<String, Double> staticPassiveStats) {}

  private CardDeckSupport() {}

  static void ensureSchema(Connection connection) throws SQLException {
    exec(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_card_deck_slot("
            + "account_id INTEGER NOT NULL,"
            + "slot_index INTEGER NOT NULL CHECK(slot_index>=0 AND slot_index<"
            + MAX_DECK_SLOTS
            + "),"
            + "card_id TEXT NOT NULL,"
            + "updated_at INTEGER NOT NULL DEFAULT 0,"
            + "PRIMARY KEY(account_id,slot_index),"
            + "UNIQUE(account_id,card_id))");
    exec(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_card_deck_summary("
            + "account_id INTEGER NOT NULL,"
            + "stat_key TEXT NOT NULL,"
            + "stat_value REAL NOT NULL,"
            + "is_static_stat INTEGER NOT NULL DEFAULT 0 CHECK(is_static_stat IN (0,1)),"
            + "PRIMARY KEY(account_id,stat_key))");
    ensureStatusRevisionTriggers(connection);
  }

  private static void ensureStatusRevisionTriggers(Connection connection) throws SQLException {
    if (!tableExists(connection, "p3_status_revision")
        || !tableExists(connection, "game_character")) {
      return;
    }
    if (hasPhase9SummaryTriggers(connection)) {
      dropLegacySummaryTriggers(connection);
      return;
    }
    for (String operation : REVISION_TRIGGER_OPS) {
      String subject = operation.equals("DELETE") ? "OLD" : "NEW";
      exec(
          connection,
          "CREATE TRIGGER IF NOT EXISTS "
              + SUMMARY_REV_TRIGGER_PREFIX
              + operation
              + " AFTER "
              + operation
              + " ON p9_card_deck_summary BEGIN "
              + "INSERT INTO p3_status_revision(character_id,revision) "
              + "SELECT ch.id,1 FROM game_character ch WHERE ch.account_id="
              + subject
              + ".account_id "
              + "ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END");
    }
  }

  private static boolean hasPhase9SummaryTriggers(Connection connection) throws SQLException {
    for (String operation : REVISION_TRIGGER_OPS) {
      if (!triggerExists(connection, PHASE9_SUMMARY_REV_TRIGGER_PREFIX + operation)) {
        return false;
      }
    }
    return true;
  }

  private static void dropLegacySummaryTriggers(Connection connection) throws SQLException {
    for (String operation : REVISION_TRIGGER_OPS) {
      String triggerName = SUMMARY_REV_TRIGGER_PREFIX + operation;
      if (triggerExists(connection, triggerName)) {
        exec(connection, "DROP TRIGGER IF EXISTS " + triggerName);
      }
    }
  }

  private static boolean triggerExists(Connection connection, String triggerName)
      throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='trigger' AND name=? LIMIT 1")) {
      ps.setString(1, triggerName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void bumpAccountStatusRevision(Connection connection, long accountId)
      throws SQLException {
    exec(
        connection,
        "INSERT INTO p3_status_revision(character_id,revision)"
            + " SELECT ch.id,1 FROM game_character ch WHERE ch.account_id=?"
            + " ON CONFLICT(character_id) DO UPDATE SET revision=revision+1",
        accountId);
  }

  static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static void upgradeStarInTxn(
      Connection connection, long accountId, String cardId, int consumeCount, String resourceRoot)
      throws SQLException {
    require(accountId > 0 && cardId != null && !cardId.isBlank());
    require(consumeCount > 0 && consumeCount <= 999);
    int updated =
        exec(
            connection,
            "UPDATE account_login_card SET count=count-?,level=level+1"
                + " WHERE account_id=? AND card_id=? AND count>? AND level<? AND level+1=?",
            consumeCount,
            accountId,
            cardId,
            consumeCount,
            MAX_CARD_LEVEL,
            consumeCount);
    require(updated == 1);
    refreshSummaryIfPresent(connection, accountId, resourceRoot);
    CollectionPassiveService.invalidateAccount(accountId);
  }

  static void equipSlot(
      Database db, long accountId, int slotIndex, String cardId, String resourceRoot, long nowSec)
      throws SQLException {
    require(accountId > 0 && slotIndex >= 0 && slotIndex < MAX_DECK_SLOTS);
    require(cardId != null && !cardId.isBlank());
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      ensureSchema(connection);
      pruneInvalidDeckSlots(connection, accountId);
      require(
          one(
                  connection,
                  "SELECT count(*) FROM account_login_card WHERE account_id=? AND card_id=?"
                      + " AND count>0",
                  accountId,
                  cardId)
              == 1);
      require(
          one(
                  connection,
                  "SELECT count(*) FROM p9_card_deck_slot WHERE account_id=? AND card_id=?"
                      + " AND slot_index<>?",
                  accountId,
                  cardId,
                  slotIndex)
              == 0);
      exec(
          connection,
          "INSERT INTO p9_card_deck_slot(account_id,slot_index,card_id,updated_at)"
              + " VALUES(?,?,?,?) ON CONFLICT(account_id,slot_index)"
              + " DO UPDATE SET card_id=excluded.card_id,updated_at=excluded.updated_at",
          accountId,
          slotIndex,
          cardId,
          nowSec);
      persistSummary(connection, accountId, resourceRoot);
      tx.commit();
    }
    CollectionPassiveService.invalidateAccount(accountId);
  }

  static void unequipSlot(Database db, long accountId, int slotIndex, String resourceRoot)
      throws SQLException {
    require(accountId > 0 && slotIndex >= 0 && slotIndex < MAX_DECK_SLOTS);
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      ensureSchema(connection);
      require(
          exec(
                  connection,
                  "DELETE FROM p9_card_deck_slot WHERE account_id=? AND slot_index=?",
                  accountId,
                  slotIndex)
              == 1);
      persistSummary(connection, accountId, resourceRoot);
      tx.commit();
    }
    CollectionPassiveService.invalidateAccount(accountId);
  }

  static void recordBattleOutcome(
      Database db, long accountId, String cardId, BattleOutcome outcome, String resourceRoot)
      throws SQLException {
    require(accountId > 0 && cardId != null && !cardId.isBlank() && outcome != null);
    String col =
        switch (outcome) {
          case WIN -> "win_count";
          case DRAW -> "draw_count";
          case LOSS -> "lose_count";
        };
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      int updated =
          exec(
              connection,
              "UPDATE account_login_card SET "
                  + col
                  + "="
                  + col
                  + "+1 WHERE account_id=? AND card_id=? AND count>0",
              accountId,
              cardId);
      require(updated == 1);
      refreshSummaryIfPresent(connection, accountId, resourceRoot);
      tx.commit();
    }
    CollectionPassiveService.invalidateAccount(accountId);
  }

  static boolean isEquipped(Connection connection, long accountId, String cardId)
      throws SQLException {
    if (!tableExists(connection, "p9_card_deck_slot")) {
      return false;
    }
    return one(
            connection,
            "SELECT count(*) FROM p9_card_deck_slot WHERE account_id=? AND card_id=?",
            accountId,
            cardId)
        > 0;
  }

  static void refreshSummaryIfPresent(Connection connection, long accountId, String resourceRoot)
      throws SQLException {
    if (tableExists(connection, "p9_card_deck_slot")
        && tableExists(connection, "p9_card_deck_summary")) {
      persistSummary(connection, accountId, resourceRoot);
    }
  }

  static void persistSummary(Connection connection, long accountId, String resourceRoot)
      throws SQLException {
    if (hasPhase9SummaryTriggers(connection)) {
      dropLegacySummaryTriggers(connection);
    }
    pruneInvalidDeckSlots(connection, accountId);
    List<DeckSlot> slots = readDeckSlots(connection, accountId);
    int totalLevel = 0;
    int totalWins = 0;
    int totalDraws = 0;
    int totalLosses = 0;
    Map<String, Map<String, Double>> staticCatalog =
        CollectionPassiveService.cardCatalog(resourceRoot);
    Map<String, Double> passiveTotals = new LinkedHashMap<>();
    for (DeckSlot slot : slots) {
      totalLevel = Math.addExact(totalLevel, slot.level());
      totalWins = Math.addExact(totalWins, slot.wins());
      totalDraws = Math.addExact(totalDraws, slot.draws());
      totalLosses = Math.addExact(totalLosses, slot.losses());
      Map<String, Double> cardStats = staticCatalog.get(slot.cardId());
      if (cardStats != null) {
        mergeFinite(passiveTotals, cardStats);
      }
    }
    exec(connection, "DELETE FROM p9_card_deck_summary WHERE account_id=?", accountId);
    writeMetric(connection, accountId, "equipped_count", slots.size(), 0);
    writeMetric(connection, accountId, "total_star_level", totalLevel, 0);
    writeMetric(connection, accountId, "total_wins", totalWins, 0);
    writeMetric(connection, accountId, "total_draws", totalDraws, 0);
    writeMetric(connection, accountId, "total_losses", totalLosses, 0);
    for (var entry : passiveTotals.entrySet()) {
      writeMetric(connection, accountId, entry.getKey(), entry.getValue(), 1);
    }
    if (tableExists(connection, "p3_status_revision")
        && tableExists(connection, "game_character")
        && !triggerExists(connection, SUMMARY_REV_TRIGGER_PREFIX + "INSERT")
        && !triggerExists(connection, PHASE9_SUMMARY_REV_TRIGGER_PREFIX + "INSERT")) {
      bumpAccountStatusRevision(connection, accountId);
    }
  }

  private static void pruneInvalidDeckSlots(Connection connection, long accountId)
      throws SQLException {
    exec(
        connection,
        "DELETE FROM p9_card_deck_slot WHERE account_id=?"
            + " AND NOT EXISTS ("
            + "SELECT 1 FROM account_login_card c"
            + " WHERE c.account_id=p9_card_deck_slot.account_id"
            + " AND c.card_id=p9_card_deck_slot.card_id"
            + " AND c.count>0)",
        accountId);
  }

  private static void mergeFinite(Map<String, Double> target, Map<String, Double> delta) {
    for (var entry : delta.entrySet()) {
      double next = target.getOrDefault(entry.getKey(), 0.0) + entry.getValue();
      require(Double.isFinite(next));
      target.put(entry.getKey(), next);
    }
  }

  private static void writeMetric(
      Connection connection, long accountId, String key, double value, int isStaticStat)
      throws SQLException {
    exec(
        connection,
        "INSERT INTO p9_card_deck_summary(account_id,stat_key,stat_value,is_static_stat)"
            + " VALUES(?,?,?,?)",
        accountId,
        key,
        value,
        isStaticStat);
  }

  static List<DeckSlot> listDeckSlots(Database db, long accountId) throws SQLException {
    if (accountId <= 0) {
      return List.of();
    }
    try (Connection connection = db.open()) {
      if (!tableExists(connection, "p9_card_deck_slot")) {
        return List.of();
      }
      return readDeckSlots(connection, accountId);
    }
  }

  private static List<DeckSlot> readDeckSlots(Connection connection, long accountId)
      throws SQLException {
    List<DeckSlot> out = new ArrayList<>();
    String sql =
        "SELECT s.slot_index, s.card_id, c.count, c.level, c.win_count, c.draw_count, c.lose_count"
            + " FROM p9_card_deck_slot s JOIN account_login_card c"
            + " ON c.account_id=s.account_id AND c.card_id=s.card_id"
            + " WHERE s.account_id=? AND c.count>0 ORDER BY s.slot_index";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(
              new DeckSlot(
                  rs.getInt(1),
                  rs.getString(2),
                  rs.getInt(3),
                  rs.getInt(4),
                  rs.getInt(5),
                  rs.getInt(6),
                  rs.getInt(7)));
        }
      }
    }
    return List.copyOf(out);
  }

  static DeckSummary readDeckSummary(Database db, long accountId) throws SQLException {
    if (accountId <= 0) {
      return new DeckSummary(0, 0, 0, 0, 0, Map.of());
    }
    try (Connection connection = db.open()) {
      if (!tableExists(connection, "p9_card_deck_summary")) {
        return new DeckSummary(0, 0, 0, 0, 0, Map.of());
      }
      return querySummaryRows(connection, accountId);
    }
  }

  private static DeckSummary querySummaryRows(Connection connection, long accountId)
      throws SQLException {
    int equipped = 0;
    int stars = 0;
    int wins = 0;
    int draws = 0;
    int losses = 0;
    Map<String, Double> stats = new LinkedHashMap<>();
    String sql =
        "SELECT stat_key, stat_value, is_static_stat FROM p9_card_deck_summary"
            + " WHERE account_id=? ORDER BY stat_key";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String key = rs.getString(1);
          double val = rs.getDouble(2);
          if (rs.getInt(3) == 1) {
            stats.put(key, val);
          } else {
            switch (key) {
              case "equipped_count" -> equipped = (int) Math.round(val);
              case "total_star_level" -> stars = (int) Math.round(val);
              case "total_wins" -> wins = (int) Math.round(val);
              case "total_draws" -> draws = (int) Math.round(val);
              case "total_losses" -> losses = (int) Math.round(val);
              default -> {}
            }
          }
        }
      }
    }
    return new DeckSummary(
        equipped, stars, wins, draws, losses, Collections.unmodifiableMap(stats));
  }
}
