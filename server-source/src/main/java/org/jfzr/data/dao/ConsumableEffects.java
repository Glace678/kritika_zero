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
import java.util.Map.Entry;
import java.util.Map;
import java.util.UUID;
import org.jfzr.data.dao.ConsumableUseDao.Outcome;
import org.jfzr.feature.FeatureDb;
import static org.jfzr.data.dao.ConsumableUseDao.reject;
import static org.jfzr.data.dao.PackageClaims.readConsumablePackage;

final class ConsumableEffects {
  private ConsumableEffects() {}

  static ConsumableUseDao.Outcome applyVerifiedConsumable(
      Connection connection,
      Statement statement,
      long useId,
      String useKey,
      int localUseIndex,
      Map<String, Integer> lookup,
      FeatureDb.InvRow invRow,
      QuestRulesDao.Value localValue,
      String value2)
      throws Exception {
    ConsumableUseDao.Outcome levelFailure =
        rejectOutsideItemLevel(connection, statement, useId, localValue);
    if (levelFailure != null) {
      return levelFailure;
    }
    Map currentLookup = localValue.child("Params").pairs();
    ArrayList entries = new ArrayList();
    String currentText = "";
    String value4 = localValue.value("CooldownCategory");
    ItemCooldown cooldown = readItemCooldown(connection, statement, useId, value4);
    if (cooldown.failure() != null) {
      return cooldown.failure();
    }
    long currentTimeMillis = cooldown.startedAt();
    long identifier = cooldown.duration();
    LinkedHashMap orderedLookup = new LinkedHashMap();
    ItemTitle effect =
        prepareConsumableEffect(
            connection,
            statement,
            useId,
            useKey,
            localUseIndex,
            lookup,
            invRow,
            value2,
            currentLookup,
            orderedLookup);
    if (effect.failure() != null) {
      return effect.failure();
    }
    String localText = effect.value();
    int number3 = invRow.count() - localUseIndex;
    currentText =
        grantConsumedItem(
            connection,
            useId,
            localUseIndex,
            invRow,
            number3,
            localText,
            orderedLookup,
            entries,
            identifier,
            value4,
            currentTimeMillis,
            value2);
    statement.execute("COMMIT");
    return new ConsumableUseDao.Outcome(
        "OK", value2, invRow, number3, List.copyOf(entries), currentText);
  }

  static ConsumableUseDao.Outcome rejectOutsideItemLevel(
      Connection connection, Statement statement, long useId, QuestRulesDao.Value localValue)
      throws Exception {
    String value3 = localValue.value("LimitLevel");
    if (!value3.isBlank()) {
      String[] parts = value3.replace("(", "").replace(")", "").split(",");
      if (parts.length != 2) {
        throw new IllegalArgumentException("Invalid item level range");
      }

      int currentNumber = Integer.parseInt(parts[0].trim());
      int localNumber = Integer.parseInt(parts[1].trim());

      int number2;
      try (PreparedStatement findGameCharacter =
          connection.prepareStatement("SELECT level FROM game_character WHERE id=?")) {
        findGameCharacter.setLong(1, useId);

        try (ResultSet localRows = findGameCharacter.executeQuery()) {
          if (!localRows.next()) {
            return reject(statement, "NO_CHARACTER");
          }

          number2 = localRows.getInt(1);
        }
      }

      if (currentNumber > 0 && number2 < currentNumber
          || localNumber > 0 && number2 > localNumber) {
        return reject(statement, "LEVEL_LIMIT");
      }
    }

    return null;
  }

  static ItemCooldown readItemCooldown(
      Connection connection, Statement statement, long useId, String value4) throws Exception {
    long identifier = 0L;
    long currentTimeMillis = System.currentTimeMillis();
    if (!value4.isBlank() && !value4.equals("NONE")) {
      try (PreparedStatement findItemCooldownInfo =
          connection.prepareStatement(
              "SELECT Cooldown FROM ItemCooldownInfo WHERE Id=? ORDER BY CASE WHEN src_file='Item/ItemCooldown_CN.xml' THEN 0 ELSE 1 END,row_id LIMIT 1")) {
        findItemCooldownInfo.setString(1, value4);

        try (ResultSet rows2 = findItemCooldownInfo.executeQuery()) {
          if (!rows2.next()) {
            return new ItemCooldown(
                currentTimeMillis, identifier, reject(statement, "UNKNOWN_COOLDOWN"));
          }

          identifier = Math.multiplyExact(rows2.getLong(1), 1000);
        }
      }

      try (PreparedStatement findCharacterItemCooldown =
          connection.prepareStatement(
              "SELECT expires_ms FROM character_item_cooldown WHERE character_id=? AND category=?")) {
        findCharacterItemCooldown.setLong(1, useId);
        findCharacterItemCooldown.setString(2, value4);

        try (ResultSet rows3 = findCharacterItemCooldown.executeQuery()) {
          if (rows3.next() && rows3.getLong(1) > currentTimeMillis) {
            return new ItemCooldown(
                currentTimeMillis, identifier, reject(statement, "COOLDOWN_NOT_FINISHED"));
          }
        }
      }
    }

    return new ItemCooldown(currentTimeMillis, identifier, null);
  }

  record ItemCooldown(long startedAt, long duration, ConsumableUseDao.Outcome failure) {}

  static ItemTitle validateConsumableTitle(
      Connection connection,
      Statement statement,
      long useId,
      String useKey,
      int localUseIndex,
      Map currentLookup)
      throws Exception {
    if (useKey != null || localUseIndex != 1) {
      return new ItemTitle(null, reject(statement, "UNVERIFIED_EFFECT"));
    }

    String localText = (String) currentLookup.get("TitleId");
    if (localText == null || currentLookup.size() != 1) {
      return new ItemTitle(null, reject(statement, "UNVERIFIED_EFFECT"));
    }

    try (PreparedStatement findQuestTitleDefinition =
        connection.prepareStatement(
            "SELECT definition_xml FROM quest_title_definition WHERE title_id=?")) {
      findQuestTitleDefinition.setString(1, localText);

      try (ResultSet rows4 = findQuestTitleDefinition.executeQuery()) {
        if (!rows4.next()) {
          return new ItemTitle(null, reject(statement, "UNKNOWN_TITLE"));
        }

        QuestRulesDao.Value value5 = QuestRulesDao.parse(rows4.getString(1));
        if (!value5.child("PeriodOption").empty() || !value5.child("EventOptionList").empty()) {
          return new ItemTitle(null, reject(statement, "UNVERIFIED_TITLE"));
        }
      }
    }

    try (PreparedStatement findCharacterQuestTitle =
        connection.prepareStatement(
            "SELECT 1 FROM character_quest_title WHERE character_id=? AND title_id=?")) {
      findCharacterQuestTitle.setLong(1, useId);
      findCharacterQuestTitle.setString(2, localText);

      try (ResultSet rows5 = findCharacterQuestTitle.executeQuery()) {
        if (rows5.next()) {
          return new ItemTitle(null, reject(statement, "TITLE_ALREADY_ACTIVE"));
        }
      }
    }

    return new ItemTitle(localText, null);
  }

  record ItemTitle(String value, ConsumableUseDao.Outcome failure) {}

  static String grantConsumedItem(
      Connection connection,
      long useId,
      int localUseIndex,
      FeatureDb.InvRow invRow,
      int number3,
      String localText,
      LinkedHashMap orderedLookup,
      ArrayList entries,
      long identifier,
      String value4,
      long currentTimeMillis,
      String value2)
      throws Exception {
    String currentText;

    debitConsumableStack(connection, useId, localUseIndex, invRow, number3);
    if (localText != null) {
      try (PreparedStatement insertCharacterQuestTitle =
          connection.prepareStatement(
              "INSERT INTO character_quest_title(character_id,title_id,source_quest) VALUES(?,?,?)")) {
        insertCharacterQuestTitle.setLong(1, useId);
        insertCharacterQuestTitle.setString(2, localText);
        insertCharacterQuestTitle.setString(3, "item:" + invRow.itemId() + ":" + invRow.id());
        insertCharacterQuestTitle.executeUpdate();
      }

      currentText = localText;
    } else {
      for (Entry entry :
          (java.lang.Iterable<Entry>) (java.lang.Iterable<?>) (orderedLookup.entrySet())) {
        entries.addAll(
            RewardInventory.give(
                connection, useId, (String) entry.getKey(), (Integer) entry.getValue()));
      }

      currentText = orderedLookup.toString();
    }

    recordConsumableUsage(
        connection, useId, invRow, identifier, value4, currentTimeMillis, value2, currentText);
    return currentText;
  }

  static ItemTitle prepareConsumableEffect(
      Connection connection,
      Statement statement,
      long useId,
      String useKey,
      int localUseIndex,
      Map<String, Integer> lookup,
      FeatureDb.InvRow invRow,
      String value2,
      Map currentLookup,
      LinkedHashMap orderedLookup)
      throws Exception {
    String localText = null;
    if (value2.equals("ACTIVE_TITLE")) {
      ItemTitle title =
          validateConsumableTitle(
              connection, statement, useId, useKey, localUseIndex, currentLookup);
      if (title.failure() != null) {
        return title;
      }
      localText = title.value();
    } else {
      ConsumableUseDao.Outcome packageFailure =
          readConsumablePackage(
              connection,
              statement,
              useId,
              useKey,
              localUseIndex,
              lookup,
              invRow,
              value2,
              currentLookup,
              orderedLookup);
      if (packageFailure != null) {
        return new ItemTitle(null, packageFailure);
      }
    }

    return new ItemTitle(localText, null);
  }

  static void debitConsumableStack(
      Connection connection, long useId, int localUseIndex, FeatureDb.InvRow invRow, int number3)
      throws java.sql.SQLException {
    try (PreparedStatement deleteCharacterInventory =
        connection.prepareStatement(
            number3 == 0
                ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?"
                : "UPDATE character_inventory SET stack_count=stack_count-"
                    + localUseIndex
                    + " WHERE id=? AND character_id=? AND stack_count=?")) {
      deleteCharacterInventory.setLong(1, invRow.id());
      deleteCharacterInventory.setLong(2, useId);
      deleteCharacterInventory.setInt(3, invRow.count());
      if (deleteCharacterInventory.executeUpdate() != 1) {
        throw new IllegalStateException("Input stack changed");
      }
    }
  }

  static void recordConsumableUsage(
      Connection connection,
      long useId,
      FeatureDb.InvRow invRow,
      long identifier,
      String value4,
      long currentTimeMillis,
      String value2,
      String currentText)
      throws java.sql.SQLException {
    if (identifier > 0L) {
      try (PreparedStatement insertCharacterItemCooldown =
          connection.prepareStatement(
              "INSERT INTO character_item_cooldown VALUES(?,?,?) ON CONFLICT(character_id,category) DO UPDATE SET expires_ms=excluded.expires_ms")) {
        insertCharacterItemCooldown.setLong(1, useId);
        insertCharacterItemCooldown.setString(2, value4);
        insertCharacterItemCooldown.setLong(3, Math.addExact(currentTimeMillis, identifier));
        insertCharacterItemCooldown.executeUpdate();
      }
    }

    try (PreparedStatement insertCharacterItemUseEvent =
        connection.prepareStatement(
            "INSERT INTO character_item_use_event(event_id,character_id,item_id,inventory_id,effect,result_detail) VALUES(?,?,?,?,?,?)")) {
      insertCharacterItemUseEvent.setString(1, UUID.randomUUID().toString());
      insertCharacterItemUseEvent.setLong(2, useId);
      insertCharacterItemUseEvent.setString(3, invRow.itemId());
      insertCharacterItemUseEvent.setLong(4, invRow.id());
      insertCharacterItemUseEvent.setString(5, value2);
      insertCharacterItemUseEvent.setString(6, currentText);
      insertCharacterItemUseEvent.executeUpdate();
    }
  }
}
