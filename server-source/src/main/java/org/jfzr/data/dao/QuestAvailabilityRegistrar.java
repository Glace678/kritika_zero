// 【模块职责】登记符合原定义的候选任务及初始化已有目标。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import org.jfzr.world.quest.QuestNpcScope;

final class QuestAvailabilityRegistrar {
  static int registerAvailable(QuestRuntimeDao owner, long registerAvailableId, List<String> entries) {
    try (Connection currentConnection = owner.db.open();
        Statement currentStatement = currentConnection.createStatement(); ) {
      int currentNumber =
          registerEligibleQuests(owner, currentStatement, entries, currentConnection, registerAvailableId);

      return currentNumber;
    } catch (Exception localFailure) {
      throw new IllegalStateException("Refresh quest eligibility failed", localFailure);
    }
  }

  static int registerEligibleQuests(QuestRuntimeDao owner,
      Statement currentStatement,
      List<String> entries,
      Connection currentConnection,
      long registerAvailableId)
      throws Exception {
    int currentNumber;

    currentStatement.execute("PRAGMA busy_timeout=5000");
    currentStatement.execute("BEGIN IMMEDIATE");
    int localNumber = 0;

    try {
      for (String currentText :
          (java.lang.Iterable<String>) (java.lang.Iterable<?>) (new LinkedHashSet(entries))) {
        QuestRulesDao.Rule currentRule = QuestRulesDao.find(currentConnection, currentText);
        if (QuestEligibilityRules.eligible(currentConnection, registerAvailableId, currentRule, false)) {
          try (PreparedStatement insertCharacterQuest =
              currentConnection.prepareStatement(
                  "INSERT OR IGNORE INTO"
                      + " character_quest(character_id,quest_id,state,source,on_notice,quest_type)"
                      + " VALUES(?,?,'AVAILABLE','quest-runtime',0,(SELECT zh FROM"
                      + " quest_category_zh WHERE category=?))")) {
            insertCharacterQuest.setLong(1, registerAvailableId);
            insertCharacterQuest.setString(2, currentText);
            insertCharacterQuest.setString(3, currentRule.category());
            localNumber += insertCharacterQuest.executeUpdate();
          }
        }
      }

      currentStatement.execute("COMMIT");
      currentNumber = localNumber;
    } catch (Exception currentFailure) {
      currentStatement.execute("ROLLBACK");
      throw currentFailure;
    }
    return currentNumber;
  }

  static void initialize(
      Connection inputConnection, long initializeId, QuestRulesDao.Rule inputRule)
      throws Exception {
    if (!QuestNpcScope.problem(inputConnection, initializeId, inputRule).isEmpty()) {
      return;
    }
    try (PreparedStatement insertCharacterQuestObjective =
        inputConnection.prepareStatement(
            "INSERT OR IGNORE INTO character_quest_objective VALUES(?,?,?,?,?,?,?)")) {
      for (QuestRulesDao.Value currentValue :
          inputRule.complete().child("NpcConditions").children()) {
        String localValue = currentValue.value("Type");
        if (!localValue.isBlank() && !localValue.equals("NONE")) {
          insertCharacterQuestObjective.setLong(1, initializeId);
          insertCharacterQuestObjective.setString(2, inputRule.id());
          insertCharacterQuestObjective.setString(3, localValue.toUpperCase(Locale.ROOT));
          insertCharacterQuestObjective.setString(4, currentValue.value("Key"));
          int currentNumber = (int) currentValue.number("Value", 0L);
          insertCharacterQuestObjective.setInt(5, currentNumber);
          insertCharacterQuestObjective.setInt(6, currentNumber);
          String approved = String.join("|", currentValue.child("ApprovedStages").strings());
          insertCharacterQuestObjective.setString(7, QuestNpcScope.stages(inputRule, currentValue, approved));
          insertCharacterQuestObjective.addBatch();
        }
      }

      insertCharacterQuestObjective.executeBatch();
    }

    for (QuestRulesDao.Value value2 : inputRule.complete().child("StageConditions").children()) {
      QuestRulesDao.Value value3 = value2.child("value");
      String value4 = value2.value("key");
      if (!value3.child("Multikills").children().isEmpty()
          || !value3.child("GotHitBySpecificNpcs").children().isEmpty()) {
        QuestStageObjectives.counter(inputConnection, initializeId, inputRule.id(), "PERFORMANCE", value4, 1);
      }
      if (value3.number("EnterCount", 0L) > 0L) {
        QuestStageObjectives.counter(
            inputConnection,
            initializeId,
            inputRule.id(),
            "ENTER",
            value4,
            (int) value3.number("EnterCount", 0L));
      }

      if (value3.number("ClearCount", 0L) > 0L || QuestEligibilityRules.truth(value3.value("ClearAllSector"))) {
        QuestStageObjectives.counter(
            inputConnection,
            initializeId,
            inputRule.id(),
            "CLEAR",
            value4,
            (int) value3.number("ClearCount", 1L));
      }
    }

    QuestStageObjectives.initializeChainCounters(inputConnection, initializeId, inputRule);
    if (QuestEnhancementObjective.read(inputRule) != null) {
      QuestStageObjectives.counter(inputConnection, initializeId, inputRule.id(), "ENHANCE", QuestEnhancementObjective.TARGET, 1);
    }

    if (inputRule.complete().number("StageEnterCount", 0L) > 0L) {
      QuestStageObjectives.counter(
          inputConnection,
          initializeId,
          inputRule.id(),
          "ENTER",
          "*",
          (int) inputRule.complete().number("StageEnterCount", 0L));
    }
  }
}
