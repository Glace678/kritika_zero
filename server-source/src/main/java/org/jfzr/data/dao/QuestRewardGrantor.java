// 【模块职责】处理交付、物品和金币；拒绝或异常时不提前结算。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

final class QuestRewardGrantor {
  private static final String COMPLETE_HISTORY = """
      INSERT OR IGNORE INTO character_quest_history(
          character_id, quest_id, state, accepted_at, completed_at, submitted_at, source, quest_type)
      SELECT character_id, quest_id, 'COMPLETED', accepted_at, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP,
             'quest-submit-0x0138', (
                 SELECT z.zh FROM Quest d LEFT JOIN quest_category_zh z ON z.category=d.Category
                 WHERE d.Id=quest_id ORDER BY CASE WHEN d.src_file='Quest/Quest_CN.xml' THEN 0
                   WHEN d.src_file='Quest/Quest.xml' THEN 1 ELSE 2 END, d.row_id LIMIT 1)
      FROM character_quest WHERE character_id=?1 AND quest_id=?2 AND state='COMPLETABLE'
        AND EXISTS(SELECT 1 FROM character_quest_objective o WHERE o.character_id=?1 AND o.quest_id=?2)
        AND NOT EXISTS(SELECT 1 FROM character_quest_objective o
                       WHERE o.character_id=?1 AND o.quest_id=?2 AND o.remaining_count<>0)
      """;

  private static final List<String> COMPLETED_ROWS = List.of(
      "DELETE FROM character_quest_objective WHERE character_id=? AND quest_id=?",
      "DELETE FROM character_quest WHERE character_id=? AND quest_id=? AND state='COMPLETABLE'");

  static boolean submit(QuestDao owner, long characterId, String questId) {
    var definition = QuestDefinitionStore.definition(owner, questId);
    var objectives = definition == null ? List.<QuestDao.Objective>of()
        : QuestObjectiveStore.killConditions(owner, definition);
    if (QuestObjectiveStore.unresolved(objectives)) {
      return false;
    }
    try (var connection = owner.db.open(); var transaction = new org.jfzr.feature.WriteTxn(connection)) {
      if (QuestObjectiveStore.unsafeAlias(connection, characterId, questId, objectives)) {
        return false;
      }
      boolean recorded = recordCompletion(connection, characterId, questId);
      if (recorded) {
        removeCompletedRecord(connection, characterId, questId);
      }
      transaction.commit();
      return recorded;
    } catch (Exception failure) {
      throw new IllegalStateException("Submit quest failed", failure);
    }
  }

  private static boolean recordCompletion(Connection connection, long characterId, String questId)
      throws Exception {
    try (var insert = connection.prepareStatement(COMPLETE_HISTORY)) {
      insert.setLong(1, characterId);
      insert.setString(2, questId);
      return insert.executeUpdate() > 0;
    }
  }

  private static void removeCompletedRecord(Connection connection, long characterId, String questId)
      throws Exception {
    for (String sql : COMPLETED_ROWS) {
      try (var remove = connection.prepareStatement(sql)) {
        remove.setLong(1, characterId);
        remove.setString(2, questId);
        remove.executeUpdate();
      }
    }
  }

  private static final String ITEM_EQUIP_CATEGORY_SQL =
      "SELECT EquipInfo_EquipCategory FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1";

  static String selectReward(Connection connection, QuestRulesDao.Value definition,
      QuestRuntimeDao.Role role) throws Exception {
    var items = definition.child("SelectableItems").pairs().keySet();
    if (items.isEmpty()) {
      return "";
    }
    try (var lookup = connection.prepareStatement(ITEM_EQUIP_CATEGORY_SQL)) {
      return firstAllowedReward(lookup, items, role);
    }
  }

  static boolean isSelectableForRole(Connection connection, QuestRuntimeDao.Role role,
      String itemId) throws Exception {
    if (itemId == null || itemId.isBlank()) {
      return false;
    }
    try (var lookup = connection.prepareStatement(ITEM_EQUIP_CATEGORY_SQL)) {
      return isSelectableForRole(lookup, allowedCategories(role), itemId);
    }
  }

  private static String firstAllowedReward(PreparedStatement lookup, Iterable<String> items,
      QuestRuntimeDao.Role role) throws Exception {
    List<String> allowed = allowedCategories(role);
    for (String item : items) {
      if (isSelectableForRole(lookup, allowed, item)) {
        return item;
      }
    }
    return "";
  }

  private static boolean isSelectableForRole(PreparedStatement lookup, List<String> allowed,
      String itemId) throws Exception {
    lookup.setString(1, itemId);
    try (var rows = lookup.executeQuery()) {
      if (!rows.next()) {
        return false;
      }
      String category = rows.getString(1);
      if (category == null || category.isBlank()) {
        return true;
      }
      return allowed.contains(category);
    }
  }

  private static List<String> allowedCategories(QuestRuntimeDao.Role role) {
    String categories = role == null ? null : role.categories();
    if (categories == null || categories.isBlank()) {
      return List.of();
    }
    return Arrays.asList(categories.split("\\|"));
  }

  static void archiveCompletedQuest(Connection currentConnection, long mutateId, String mutateKey,
      String inputMutateKey, boolean enabled) throws Exception {
    try (PreparedStatement insertCharacterQuestHistory =
             currentConnection.prepareStatement("INSERT INTO"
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

    for (String table : List.of("character_quest_objective", "character_quest_counter", "character_quest")) {
      removeArchivedRows(currentConnection, mutateId, mutateKey, table);
    }
  }

  private static void removeArchivedRows(Connection connection, long owner, String quest, String table)
      throws Exception {
    // The table names are the fixed internal archive steps above.
    try (var remove = connection.prepareStatement("DELETE FROM " + table + " WHERE character_id=? AND quest_id=?")) {
      remove.setLong(1, owner);
      remove.setString(2, quest);
      remove.executeUpdate();
    }
    if (QuestEligibilityRules.number(connection, "SELECT COUNT(*) FROM " + table
        + " WHERE character_id=? AND quest_id=?", owner, quest) != 0) {
      throw new java.sql.SQLException("Completed quest row was not cleared: " + table);
    }
  }

  static QuestRuntimeDao.QuestGrant applyConfiguredQuestReward(Connection currentConnection,
      long mutateId, String mutateKey, String inputMutateKey, boolean enabled, boolean inputEnabled,
      QuestRulesDao.Rule currentRule, QuestRuntimeDao.Role currentRole, String currentText,
      String currentCycle, QuestRulesDao.Value currentValue, Map<String, String> selection,
      List<org.jfzr.feature.FeatureDb.InventoryChange> additions,
      List<RewardInventory.Removed> removed) throws Exception {
    CharacterProgressionDao.Change change = null;
    CharacterPromotionDao.Change currentChange = null;
    long currentGold = currentRole.gold();
    removeQuestRewardItems(currentConnection, mutateId, enabled, inputEnabled, currentRule,
        currentValue, removed);
    for (var item : currentValue.child("ItemsToGive").pairs().entrySet()) {
      additions.addAll(RewardInventory.give(currentConnection, mutateId, item.getKey(),
          Integer.parseInt(item.getValue())));
    }

    if (!inputMutateKey.isBlank()) {
      additions.addAll(RewardInventory.give(currentConnection, mutateId, inputMutateKey,
          Integer.parseInt(selection.get(inputMutateKey))));
    }

    QuestMailGrantor.deliverQuestMail(currentConnection, mutateId, mutateKey, currentValue);

    if (!inputEnabled) {
      QuestRuntimeDao.QuestCredit credit = creditCompletionReward(currentConnection, mutateId,
          mutateKey, currentRule, currentRole, currentCycle, currentValue, currentGold);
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

  static void removeQuestRewardItems(Connection connection, long owner, boolean batch, boolean onAccept,
      QuestRulesDao.Rule rule, QuestRulesDao.Value value, List<RewardInventory.Removed> removed) throws Exception {
    // Repeated collectibles are consumed once at the greater configured count. Ordinary prerequisite gear stays.
    var amounts = new java.util.LinkedHashMap<>(value.child("ItemsToRemove").pairs());
    Map<String, String> needed = Map.of();
    if (!onAccept || (batch && !amounts.isEmpty())) {
      needed = rule.complete().child("Items").pairs();
    }
    if (!onAccept) {
      for (var drop : rule.root().child("QuestItemDropInfos").children()) {
        String item = drop.value("ItemId");
        if (needed.containsKey(item)) {
          amounts.merge(item, needed.get(item), QuestRewardGrantor::greaterCount);
        }
      }
    }
    boolean allowExpirable = onAccept || QuestCollectionProgress.allowsExpirableItems(rule);
    for (var item : amounts.entrySet()) {
      int quantity = Integer.parseInt(item.getValue());
      if (batch && needed.containsKey(item.getKey())) {
        quantity = (int) Math.min(quantity,
            RewardInventory.count(connection, owner, item.getKey(), allowExpirable));
      }
      if (quantity > 0) {
        removed.addAll(
            RewardInventory.remove(connection, owner, item.getKey(), quantity, allowExpirable));
      }
    }
  }

  private static String greaterCount(String first, String second) {
    return Integer.toString(Math.max(Integer.parseInt(first), Integer.parseInt(second)));
  }

  static QuestRuntimeDao.QuestCredit creditCompletionReward(Connection currentConnection,
      long mutateId, String mutateKey, QuestRulesDao.Rule currentRule,
      QuestRuntimeDao.Role currentRole, String currentCycle, QuestRulesDao.Value currentValue,
      long currentGold) throws Exception {
    long number2 = currentValue.number("BonusExp", 0L);
    long identifier;
    long currentIdentifier = 0L;

    try (PreparedStatement findQuestRewardByLevel = currentConnection.prepareStatement(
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
          (long) ((double) CharacterProgressionDao.required(currentConnection, currentRole.level())
              * Double.parseDouble(localValue));
    }

    CharacterProgressionDao.Change change = CharacterProgressionDao.grant(
        currentConnection, mutateId, "quest:" + mutateKey + ":" + currentCycle, identifier, "quest");
    currentGold =
        Math.addExact(currentGold, Math.addExact(currentIdentifier, currentValue.number("Gold", 0L)));
    if (currentGold > 2147483647L) {
      throw new IllegalStateException("Quest gold exceeds native range");
    }

    try (PreparedStatement updateGameCharacter =
             currentConnection.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      updateGameCharacter.setLong(1, currentGold);
      updateGameCharacter.setLong(2, mutateId);
      if (updateGameCharacter.executeUpdate() != 1) {
        throw new IllegalStateException("Quest character disappeared");
      }
    }
    return new QuestRuntimeDao.QuestCredit(change, currentGold);
  }

  static int registerRewardEvent(Connection currentConnection, long mutateId, String mutateKey,
      String currentText, String currentCycle, String inputMutateKey) throws Exception {
    int currentNumber;
    try (PreparedStatement insertCharacterQuestRewardEvent =
             currentConnection.prepareStatement("INSERT OR IGNORE INTO"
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
