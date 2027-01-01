// 【模块职责】应用已验证的消耗品效果、持续时间、称号与使用记录。
// 【上游入口与下游输出】ConsumableUseDao 在锁定原物品后交入联动事务。
// 【线程模型与不变量】库存数量、冷却和业务效果同成同败。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动时同时验证无效品、冷却、称号和原库存账本。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import org.jfzr.data.dao.ConsumableUseDao.Outcome;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12ProgressionMiscService;
import static org.jfzr.data.dao.ConsumableUseDao.reject;
import static org.jfzr.data.dao.PackageClaims.readConsumablePackage;

final class ConsumableEffects {
  private ConsumableEffects() {}

  static Outcome applyVerifiedConsumable(Connection conn, Statement tx, long owner, String explicitItem,
      int opened, Map<String, Integer> picks, FeatureDb.InvRow source, QuestRulesDao.Value usable,
      String effect) throws Exception {
    Outcome invalidLevel = rejectOutsideItemLevel(conn, tx, owner, usable);
    if (invalidLevel != null) {
      return invalidLevel;
    }
    String category = usable.value("CooldownCategory");
    ItemCooldown cooldown = readItemCooldown(conn, tx, owner, category);
    if (cooldown.failure() != null) {
      return cooldown.failure();
    }
    if (cooldown.duration() > 0L && opened > 1) {
      return reject(tx, "INVALID_OPEN_COUNT");
    }
    Map<String, Integer> pending = new LinkedHashMap<>();
    Map<String, String> params = usable.child("Params").pairs();
    String title = null;
    List<RewardInventory.Removed> consumedItems = List.of();
    Long walletGoldAfter = null;
    boolean extendSkillTab = false;
    if (effect.equals("ACTIVE_TITLE")) {
      ItemTitle validated = validateConsumableTitle(conn, tx, owner, explicitItem, opened, params);
      if (validated.failure() != null) {
        return validated.failure();
      }
      title = validated.value();
    } else if (effect.equals("EXTEND_SKILL_TAB")) {
      Outcome extendFailure = validateExtendSkillTab(conn, tx, owner, explicitItem, opened);
      if (extendFailure != null) {
        return extendFailure;
      }
      extendSkillTab = true;
    } else {
      PackageClaims.DebitResult claim = readConsumablePackage(conn, tx, owner, explicitItem, opened,
          picks, source, effect, params, pending);
      if (claim.failure() != null) {
        return claim.failure();
      }
      consumedItems = claim.consumedItems();
      walletGoldAfter = claim.walletGoldAfter();
    }
    List<FeatureDb.InventoryChange> granted = new ArrayList<>();
    int remaining = source.count() - opened;
    debitConsumableStack(conn, owner, source, remaining);
    String detail =
        extendSkillTab
            ? grantExtendSkillTabEffect(conn, owner)
            : grantContents(conn, owner, source, title, pending, granted);
    recordConsumableUsage(conn, owner, source, cooldown.duration(), category,
        cooldown.startedAt(), effect, detail);
    tx.execute("COMMIT");
    return new Outcome("OK", effect, source, remaining, List.copyOf(granted), detail,
        ConsumableUseDao.SelectionIssue.NONE, consumedItems, walletGoldAfter);
  }

  static Outcome rejectOutsideItemLevel(Connection conn, Statement tx, long owner,
      QuestRulesDao.Value usable) throws Exception {
    String limits = usable.value("LimitLevel");
    if (limits.isBlank()) {
      return null;
    }
    String[] bounds = limits.replace("(", "").replace(")", "").split(",");
    if (bounds.length != 2) {
      throw new IllegalArgumentException("Invalid item level range");
    }
    int min = Integer.parseInt(bounds[0].trim());
    int max = Integer.parseInt(bounds[1].trim());
    try (PreparedStatement statement = conn.prepareStatement("SELECT level FROM game_character WHERE id=?")) {
      statement.setLong(1, owner);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return reject(tx, "NO_CHARACTER");
        }
        int level = rows.getInt(1);
        return (min > 0 && level < min || max > 0 && level > max) ? reject(tx, "LEVEL_LIMIT") : null;
      }
    }
  }

  record ItemCooldown(long startedAt, long duration, Outcome failure) {}

  static ItemCooldown readItemCooldown(Connection conn, Statement tx, long owner,
      String category) throws Exception {
    long now = System.currentTimeMillis();
    if (category.isBlank() || category.equals("NONE")) {
      return new ItemCooldown(now, 0, null);
    }
    String sql = "SELECT Cooldown FROM ItemCooldownInfo WHERE Id=? "
        + "ORDER BY CASE WHEN src_file='Item/ItemCooldown_CN.xml' THEN 0 ELSE 1 END,row_id LIMIT 1";
    long duration;
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      statement.setString(1, category);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return new ItemCooldown(now, 0, reject(tx, "UNKNOWN_COOLDOWN"));
        }
        long seconds = rows.getLong(1);
        if (seconds < 0L) {
          return new ItemCooldown(now, 0, reject(tx, "UNKNOWN_COOLDOWN"));
        }
        duration = Math.multiplyExact(seconds, 1000L);
      }
    }
    String clock = "SELECT expires_ms FROM character_item_cooldown WHERE character_id=? AND category=?";
    try (PreparedStatement statement = conn.prepareStatement(clock)) {
      statement.setLong(1, owner);
      statement.setString(2, category);
      try (ResultSet rows = statement.executeQuery()) {
        boolean active = rows.next() && rows.getLong(1) > now;
        return new ItemCooldown(now, duration, active ? reject(tx, "COOLDOWN_NOT_FINISHED") : null);
      }
    }
  }

  private record ItemTitle(String value, Outcome failure) {}

  private static ItemTitle validateConsumableTitle(Connection conn, Statement tx, long owner,
      String explicitItem, int opened, Map<String, String> params) throws Exception {
    String title = params.get("TitleId");
    if (explicitItem != null || opened != 1 || title == null || params.size() != 1) {
      return new ItemTitle(null, reject(tx, "UNVERIFIED_EFFECT"));
    }
    String sql = "SELECT definition_xml FROM quest_title_definition WHERE title_id=?";
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      statement.setString(1, title);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return new ItemTitle(null, reject(tx, "UNKNOWN_TITLE"));
        }
        var rule = QuestRulesDao.parse(rows.getString(1));
        if (!rule.child("PeriodOption").empty() || !rule.child("EventOptionList").empty()) {
          return new ItemTitle(null, reject(tx, "UNVERIFIED_TITLE"));
        }
      }
    }
    sql = "SELECT 1 FROM character_quest_title WHERE character_id=? AND title_id=?";
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      statement.setLong(1, owner);
      statement.setString(2, title);
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next()) {
          return new ItemTitle(null, reject(tx, "TITLE_ALREADY_ACTIVE"));
        }
      }
    }
    return new ItemTitle(title, null);
  }

  private static Outcome validateExtendSkillTab(
      Connection conn, Statement tx, long owner, String explicitItem, int opened) throws Exception {
    if (explicitItem != null
        || opened != 1
        || !TradeModels.tableExists(conn, "p12_progression_state")) {
      return reject(tx, "UNVERIFIED_EFFECT");
    }
    if (P12ProgressionMiscService.loadSkillTabState(conn, (int) owner).extendSkillTab()) {
      return reject(tx, "SKILL_TAB_ALREADY_EXTENDED");
    }
    return null;
  }

  private static String grantExtendSkillTabEffect(Connection conn, long owner) throws SQLException {
    P12ProgressionMiscService.grantExtendSkillTab(conn, (int) owner, System.currentTimeMillis());
    return P12ProgressionMiscService.STATE_EXTEND_SKILL_TAB;
  }

  private static String grantContents(Connection conn, long owner, FeatureDb.InvRow source,
      String title, Map<String, Integer> pending, List<FeatureDb.InventoryChange> granted) throws Exception {
    if (title == null) {
      for (var reward : pending.entrySet()) {
        granted.addAll(RewardInventory.give(conn, owner, reward.getKey(), reward.getValue()));
      }
      return pending.toString();
    }
    String sql = "INSERT INTO character_quest_title(character_id,title_id,source_quest) VALUES(?,?,?)";
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      statement.setLong(1, owner);
      statement.setString(2, title);
      statement.setString(3, "item:" + source.itemId() + ":" + source.id());
      statement.executeUpdate();
    }
    return title;
  }

  private static void debitConsumableStack(Connection conn, long owner, FeatureDb.InvRow source,
      int remaining) throws SQLException {
    String where = " WHERE id=? AND character_id=? AND stack_count=?";
    String sql = (remaining == 0 ? "DELETE FROM character_inventory"
        : "UPDATE character_inventory SET stack_count=?") + where;
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      int slot = 1;
      if (remaining != 0) {
        statement.setInt(slot++, remaining);
      }
      statement.setLong(slot++, source.id());
      statement.setLong(slot++, owner);
      statement.setInt(slot, source.count());
      if (statement.executeUpdate() != 1) {
        throw new IllegalStateException("Input stack changed");
      }
    }
  }

  static void recordConsumableUsage(
      Connection connection,
      long owner,
      FeatureDb.InvRow source,
      long duration,
      String category,
      long startedAt,
      String effect,
      String detail)
      throws java.sql.SQLException {
    if (duration > 0L) {
      try (PreparedStatement insertCharacterItemCooldown =
          connection.prepareStatement(
              "INSERT INTO character_item_cooldown VALUES(?,?,?) ON CONFLICT(character_id,category) DO UPDATE SET expires_ms=excluded.expires_ms")) {
        insertCharacterItemCooldown.setLong(1, owner);
        insertCharacterItemCooldown.setString(2, category);
        insertCharacterItemCooldown.setLong(3, Math.addExact(startedAt, duration));
        insertCharacterItemCooldown.executeUpdate();
      }
    }

    try (PreparedStatement insertCharacterItemUseEvent =
        connection.prepareStatement(
            "INSERT INTO character_item_use_event(event_id,character_id,item_id,inventory_id,effect,result_detail) VALUES(?,?,?,?,?,?)")) {
      insertCharacterItemUseEvent.setString(1, UUID.randomUUID().toString());
      insertCharacterItemUseEvent.setLong(2, owner);
      insertCharacterItemUseEvent.setString(3, source.itemId());
      insertCharacterItemUseEvent.setLong(4, source.id());
      insertCharacterItemUseEvent.setString(5, effect);
      insertCharacterItemUseEvent.setString(6, detail);
      insertCharacterItemUseEvent.executeUpdate();
    }
  }
}
