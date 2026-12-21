// 【模块职责】处理交付、物品和金币；拒绝或异常时不提前结算。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map.Entry;
import java.util.Map;

final class QuestRewardGrantor {
  static boolean submit(QuestDao owner, long submitId, String submitKey) {
    var definition = QuestDefinitionStore.definition(owner, submitKey);
    var objectives = definition == null ? List.<QuestDao.Objective>of() : QuestObjectiveStore.killConditions(owner, definition);
    if (QuestObjectiveStore.unresolved(objectives)) {
      return false;
    }
    try (Connection connection = owner.db.open();
        Statement tx = connection.createStatement()) {
      boolean enabled;

      tx.execute("BEGIN IMMEDIATE");

      try {
        if (QuestObjectiveStore.unsafeAlias(connection, submitId, submitKey, objectives)) {
          tx.execute("ROLLBACK");
          return false;
        }
        int number;
        try (PreparedStatement insertCharacterQuestHistory =
            connection.prepareStatement(
                "INSERT OR IGNORE INTO"
                    + (" character_quest_history(character_id,quest_id,state,accepted_at,comple"
                        + "ted_at,submitted_at,source,quest_type)")
                    + " SELECT"
                    + " character_id,quest_id,'COMPLETED',accepted_at,CURRENT_TIMESTAMP,"
                    + "CURRENT_TIMESTAMP,'quest-submit-0x0138',(SELECT"
                    + " z.zh FROM Quest d LEFT JOIN quest_category_zh z ON z.category=d.Category"
                    + " WHERE d.Id=quest_id ORDER BY CASE WHEN d.src_file='Quest/Quest_CN.xml'"
                    + " THEN 0 WHEN d.src_file='Quest/Quest.xml' THEN 1 ELSE 2 END, d.row_id"
                    + " LIMIT 1) FROM character_quest WHERE character_id=? AND quest_id=? AND"
                    + " state='COMPLETABLE' AND EXISTS(SELECT 1 FROM character_quest_objective o"
                    + " WHERE o.character_id=? AND o.quest_id=?) AND NOT EXISTS(SELECT 1 FROM"
                    + " character_quest_objective o WHERE o.character_id=? AND o.quest_id=? AND"
                    + " o.remaining_count<>0)")) {
          insertCharacterQuestHistory.setLong(1, submitId);
          insertCharacterQuestHistory.setString(2, submitKey);
          insertCharacterQuestHistory.setLong(3, submitId);
          insertCharacterQuestHistory.setString(4, submitKey);
          insertCharacterQuestHistory.setLong(5, submitId);
          insertCharacterQuestHistory.setString(6, submitKey);
          number = insertCharacterQuestHistory.executeUpdate();
        }

        if (number > 0) {
          try (PreparedStatement deleteCharacterQuestObjective =
              connection.prepareStatement(
                  "DELETE FROM character_quest_objective WHERE character_id=? AND quest_id=?")) {
            deleteCharacterQuestObjective.setLong(1, submitId);
            deleteCharacterQuestObjective.setString(2, submitKey);
            deleteCharacterQuestObjective.executeUpdate();
          }

          try (PreparedStatement deleteCharacterQuest =
              connection.prepareStatement(
                  "DELETE FROM character_quest WHERE character_id=? AND quest_id=? AND"
                      + " state='COMPLETABLE'")) {
            deleteCharacterQuest.setLong(1, submitId);
            deleteCharacterQuest.setString(2, submitKey);
            deleteCharacterQuest.executeUpdate();
          }
        }

        tx.execute("COMMIT");
        enabled = number > 0;
      } catch (Exception failure) {
        TransactionRollback.statement(tx, failure);
        throw failure;
      }

      return enabled;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Submit quest failed", currentFailure);
    }
  }

  static String selectReward(
      Connection inputConnection, QuestRulesDao.Value inputValue, QuestRuntimeDao.Role inputRole)
      throws Exception {
    for (String currentText : inputValue.child("SelectableItems").pairs().keySet()) {
      String localText;
      try (PreparedStatement findItemInfo =
          inputConnection.prepareStatement(
              "SELECT EquipInfo_EquipCategory FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
        findItemInfo.setString(1, currentText);

        try (ResultSet currentRows = findItemInfo.executeQuery()) {
          if (!currentRows.next()
              || currentRows.getString(1) != null
                  && !currentRows.getString(1).isBlank()
                  && !Arrays.asList(inputRole.categories().split("\\|"))
                      .contains(currentRows.getString(1))) {
            continue;
          }

          localText = currentText;
        }
      }

      return localText;
    }

    return "";
  }

  static void archiveCompletedQuest(
      Connection currentConnection,
      long mutateId,
      String mutateKey,
      String inputMutateKey,
      boolean enabled)
      throws Exception {
    try (PreparedStatement insertCharacterQuestHistory =
        currentConnection.prepareStatement(
            "INSERT INTO"
                + (" character_quest_history(character_id,quest_id,state,reward,accepted_at"
                    + ",completed_at,submitted_at,source,quest_type)")
                + " SELECT"
                + (" character_id,quest_id,'COMPLETED',?,accepted_at,CURRENT_TIMESTAMP,CURR"
                    + "ENT_TIMESTAMP,?,quest_type")
                + " FROM character_quest WHERE character_id=? AND quest_id=? ON"
                + " CONFLICT(character_id,quest_id) DO UPDATE SET"
                + (" reward=excluded.reward,completed_at=excluded.completed_at,submitted_at"
                    + "=excluded.submitted_at,source=excluded.source"))) {
      insertCharacterQuestHistory.setString(1, inputMutateKey);
      insertCharacterQuestHistory.setString(
          2, enabled ? "quest-batch-0xC752" : "quest-submit-0x0138");
      insertCharacterQuestHistory.setLong(3, mutateId);
      insertCharacterQuestHistory.setString(4, mutateKey);
      if (insertCharacterQuestHistory.executeUpdate() != 1) {
        throw new IllegalStateException("No active quest to archive");
      }
    }

    for (String localText :
        List.of("character_quest_objective", "character_quest_counter", "character_quest")) {
      try (PreparedStatement localStatement =
          currentConnection.prepareStatement(
              "DELETE FROM " + localText + " WHERE character_id=? AND quest_id=?")) {
        localStatement.setLong(1, mutateId);
        localStatement.setString(2, mutateKey);
        localStatement.executeUpdate();
      }
    }
  }

  static QuestRuntimeDao.QuestGrant applyConfiguredQuestReward(
      Connection currentConnection,
      long mutateId,
      String mutateKey,
      String inputMutateKey,
      boolean enabled,
      boolean inputEnabled,
      QuestRulesDao.Rule currentRule,
      QuestRuntimeDao.Role currentRole,
      String currentText,
      String currentCycle,
      QuestRulesDao.Value currentValue,
      Map lookup,
      List entries,
      List currentEntries)
      throws Exception {
    CharacterProgressionDao.Change change = null;
    CharacterPromotionDao.Change currentChange = null;
    long currentGold = currentRole.gold();
    removeQuestRewardItems(
        currentConnection,
        mutateId,
        enabled,
        inputEnabled,
        currentRule,
        currentValue,
        currentEntries);
    for (Entry localEntry : currentValue.child("ItemsToGive").pairs().entrySet()) {
      entries.addAll(
          RewardInventory.give(
              currentConnection,
              mutateId,
              (String) localEntry.getKey(),
              Integer.parseInt((String) localEntry.getValue())));
    }

    if (!inputMutateKey.isBlank()) {
      entries.addAll(
          RewardInventory.give(
              currentConnection,
              mutateId,
              inputMutateKey,
              Integer.parseInt((String) lookup.get(inputMutateKey))));
    }

    if (!inputEnabled) {
      QuestRuntimeDao.QuestCredit credit =
          creditCompletionReward(
              currentConnection,
              mutateId,
              mutateKey,
              currentRule,
              currentRole,
              currentCycle,
              currentValue,
              currentGold);
      change = credit.change();
      currentGold = credit.currentGold();
    }

    QuestAcceptanceRules.grantLicenses(currentConnection, mutateId, currentRule, currentText);
    QuestAuxiliaryDao.grant(currentConnection, mutateId, mutateKey, currentValue);
    if (!inputEnabled) {
      currentChange = CharacterPromotionDao.grant(currentConnection, mutateId, currentRule);
    }

    QuestAcceptanceRules.verifyKnownQuestRewards(currentValue, mutateKey);
    return new QuestRuntimeDao.QuestGrant(change, currentChange, currentGold);
  }

  static void removeQuestRewardItems(
      Connection currentConnection,
      long mutateId,
      boolean enabled,
      boolean inputEnabled,
      QuestRulesDao.Rule currentRule,
      QuestRulesDao.Value currentValue,
      List currentEntries)
      throws Exception {
    // Some CN definitions repeat the same collectible in both lists; consume once,
    // not twice. Ordinary equipment held as a prerequisite is not a collectible.
    var removals = new java.util.LinkedHashMap<>(currentValue.child("ItemsToRemove").pairs());
    if (!inputEnabled) {
      var needs = currentRule.complete().child("Items").pairs();
      for (var drop : currentRule.root().child("QuestItemDropInfos").children()) {
        String id = drop.value("ItemId");
        if (needs.containsKey(id)) {
          removals.merge(
              id,
              needs.get(id),
              (localMutateKey, mutateKey2) ->
                  Integer.toString(
                      Math.max(Integer.parseInt(localMutateKey), Integer.parseInt(mutateKey2))));
        }
      }
    }
    for (Entry currentEntry : removals.entrySet()) {
      int localNumber = Integer.parseInt((String) currentEntry.getValue());
      if (enabled
          && currentRule.complete().child("Items").pairs().containsKey(currentEntry.getKey())) {
        localNumber =
            (int)
                Math.min(
                    (long) localNumber,
                    RewardInventory.count(
                        currentConnection, mutateId, (String) currentEntry.getKey()));
      }

      if (localNumber > 0) {
        currentEntries.addAll(
            RewardInventory.remove(
                currentConnection, mutateId, (String) currentEntry.getKey(), localNumber));
      }
    }
  }

  static QuestRuntimeDao.QuestCredit creditCompletionReward(
      Connection currentConnection,
      long mutateId,
      String mutateKey,
      QuestRulesDao.Rule currentRule,
      QuestRuntimeDao.Role currentRole,
      String currentCycle,
      QuestRulesDao.Value currentValue,
      long currentGold)
      throws Exception {
    long number2 = currentValue.number("BonusExp", 0L);
    long identifier;
    long currentIdentifier = 0L;

    try (PreparedStatement findQuestRewardByLevel =
        currentConnection.prepareStatement(
            "SELECT exp,gold FROM quest_reward_by_level WHERE level=?")) {
      findQuestRewardByLevel.setInt(1, currentRule.level());

      try (ResultSet currentRows = findQuestRewardByLevel.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalStateException("Missing quest reward level " + currentRule.level());
        }

        identifier = Math.addExact(number2, currentRows.getLong(1));
        currentIdentifier = currentRows.getLong(2);
      }
    }

    String localValue = currentValue.value("ExpRate");
    if (!localValue.isBlank() && Double.parseDouble(localValue) > 0.0) {
      identifier =
          (long)
              ((double) CharacterProgressionDao.required(currentConnection, currentRole.level())
                  * Double.parseDouble(localValue));
    }

    CharacterProgressionDao.Change change =
        CharacterProgressionDao.grant(
            currentConnection,
            mutateId,
            "quest:" + mutateKey + ":" + currentCycle,
            identifier,
            "quest");
    currentGold =
        Math.addExact(
            currentGold, Math.addExact(currentIdentifier, currentValue.number("Gold", 0L)));
    if (currentGold > 2147483647L) {
      throw new IllegalStateException("Quest gold exceeds native range");
    }

    try (PreparedStatement updateGameCharacter =
        currentConnection.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      updateGameCharacter.setLong(1, currentGold);
      updateGameCharacter.setLong(2, mutateId);
      updateGameCharacter.executeUpdate();
    }
    return new QuestRuntimeDao.QuestCredit(change, currentGold);
  }

  static int registerRewardEvent(
      Connection currentConnection,
      long mutateId,
      String mutateKey,
      String currentText,
      String currentCycle,
      String inputMutateKey)
      throws Exception {
    int currentNumber;
    try (PreparedStatement insertCharacterQuestRewardEvent =
        currentConnection.prepareStatement(
            "INSERT OR IGNORE INTO"
                + " character_quest_reward_event(character_id,quest_id,event,cycle,selected_item)"
                + " VALUES(?,?,?,?,?)")) {
      insertCharacterQuestRewardEvent.setLong(1, mutateId);
      insertCharacterQuestRewardEvent.setString(2, mutateKey);
      insertCharacterQuestRewardEvent.setString(3, currentText);
      insertCharacterQuestRewardEvent.setString(4, currentCycle);
      insertCharacterQuestRewardEvent.setString(5, inputMutateKey);
      currentNumber = insertCharacterQuestRewardEvent.executeUpdate();
    }

    return currentNumber;
  }
}
