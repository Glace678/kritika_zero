// 【模块职责】读取职业、等级、周期与历史，计算原条件允许或拒绝的原因。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.DayOfWeek;
import java.util.List;
import java.util.Map.Entry;
import java.util.Set;
import org.jfzr.feature.DailyGrants;

final class QuestEligibilityRules {
  static QuestRuntimeDao.Role role(Connection inputConnection, long roleId)
      throws Exception {
    QuestRuntimeDao.Role currentRole;
    try (PreparedStatement findGameCharacter =
        inputConnection.prepareStatement(
            "SELECT ch.level,ci.Id,ci.EquipCategories,ch.gold FROM game_character ch JOIN ClassInfo"
                + " ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? LIMIT 1")) {
      findGameCharacter.setLong(1, roleId);

      try (ResultSet currentRows = findGameCharacter.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalArgumentException("Unknown quest character");
        }

        currentRole =
            new QuestRuntimeDao.Role(
                currentRows.getInt(1),
                currentRows.getString(2),
                currentRows.getString(3),
                currentRows.getLong(4));
      }
    }

    return currentRole;
  }

  static boolean hasHistory(
      Connection inputConnection, long hasHistoryId, String hasHistoryKey) throws Exception {
    return number(
            inputConnection,
            "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id=?",
            hasHistoryId,
            hasHistoryKey)
        > 0L;
  }

  static String cycle(
      Connection inputConnection, long cycleId, QuestRulesDao.Rule inputRule) throws Exception {
    String currentCategory = inputRule.category();

    return switch (currentCategory) {
      case "DAILY", "LIMIT_DAILY" -> DailyGrants.businessDay().toString();
      case "WEEKLY" -> DailyGrants.businessDay().with(DayOfWeek.MONDAY).toString();
      case "REPEAT" ->
          Long.toString(
              number(
                  inputConnection,
                  "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND"
                      + " quest_id=? AND event='COMPLETE'",
                  cycleId,
                  inputRule.id()));
      default -> "once";
    };
  }

  static boolean eligible(
      Connection inputConnection, long eligibleId, QuestRulesDao.Rule inputRule, boolean enabled)
      throws Exception {
    return eligibilityFailure(inputConnection, eligibleId, inputRule, enabled).isEmpty();
  }

  static String eligibilityFailure(
      Connection inputConnection,
      long eligibilityFailureId,
      QuestRulesDao.Rule inputRule,
      boolean enabled)
      throws Exception {
    if (inputRule == null) {
      return "UNKNOWN_QUEST";
    }

    QuestRuntimeDao.Role currentRole = role(inputConnection, eligibilityFailureId);
    QuestRulesDao.Value currentValue = inputRule.accept();
    List entries = currentValue.child("Classes").strings();
    if (!entries.isEmpty() && !entries.contains(currentRole.classCode())) {
      return "CLASS_REQUIRED|" + currentRole.classCode();
    }

    double[] amounts = QuestRuntimeDao.questLevelBounds(currentValue.value("Level"));
    if (amounts != null && amounts.length == 0) {
      return "UNSUPPORTED_LEVEL_RANGE";
    }

    if (amounts == null
        || !((double) currentRole.level() < amounts[0])
            && (enabled || !((double) currentRole.level() > amounts[1]))) {
      if ("once".equals(cycle(inputConnection, eligibilityFailureId, inputRule))
          && hasHistory(inputConnection, eligibilityFailureId, inputRule.id())) {
        return "QUEST_ALREADY_COMPLETED";
      } else if (number(
              inputConnection,
              "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND"
                  + " quest_id=? AND event='COMPLETE' AND cycle=?",
              eligibilityFailureId,
              inputRule.id(),
              cycle(inputConnection, eligibilityFailureId, inputRule))
          > 0L) {
        return "QUEST_CYCLE_COMPLETED";
      } else {
        String precedingFailure =
            questHistoryFailure(inputConnection, eligibilityFailureId, currentValue);
        if (!precedingFailure.isEmpty()) {
          return precedingFailure;
        }
        return questRequirementsFailure(inputConnection, eligibilityFailureId, currentValue);
      }
    } else {
      return "ACCEPT_LEVEL_REQUIRED|" + currentRole.level() + "|" + currentValue.value("Level");
    }
  }

  static int setting(Connection inputConnection, String settingKey) throws Exception {
    int currentNumber;
    try (PreparedStatement findGameplaySetting =
        inputConnection.prepareStatement("SELECT value FROM gameplay_setting WHERE key=?")) {
      findGameplaySetting.setString(1, settingKey);

      try (ResultSet currentRows = findGameplaySetting.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalStateException("Missing " + settingKey);
        }

        currentNumber = Integer.parseInt(currentRows.getString(1));
      }
    }

    return currentNumber;
  }

  static long number(Connection inputConnection, String numberKey, Object... arguments)
      throws Exception {
    long identifier;
    try (PreparedStatement currentStatement = inputConnection.prepareStatement(numberKey)) {
      for (int currentIndex = 0; currentIndex < arguments.length; currentIndex++) {
        currentStatement.setObject(currentIndex + 1, arguments[currentIndex]);
      }

      try (ResultSet currentRows = currentStatement.executeQuery()) {
        identifier = currentRows.next() ? currentRows.getLong(1) : 0L;
      }
    }

    return identifier;
  }

  static boolean truth(String truthKey) {
    return truthKey.equalsIgnoreCase("true") || truthKey.equals("1");
  }

  static String questHistoryFailure(
      Connection inputConnection, long eligibilityFailureId, QuestRulesDao.Value currentValue)
      throws Exception {
    for (String currentText : currentValue.child("PrecedingQuests").strings()) {
      if (!hasHistory(inputConnection, eligibilityFailureId, currentText)) {
        return "PRECEDING_QUEST_REQUIRED|" + currentText;
      }
    }

    List currentEntries = currentValue.child("PrecedingQuestsTypeOr").strings();
    if (!currentEntries.isEmpty()) {
      boolean currentEnabled = false;

      for (String localText :
          (java.lang.Iterable<String>) (java.lang.Iterable<?>) (currentEntries)) {
        currentEnabled |= hasHistory(inputConnection, eligibilityFailureId, localText);
      }

      if (!currentEnabled) {
        return "PRECEDING_QUEST_OR_REQUIRED|" + String.join(",", currentEntries);
      }
    }

    for (String text2 : currentValue.child("InacceptableWhenCompleted").strings()) {
      if (hasHistory(inputConnection, eligibilityFailureId, text2)) {
        return "EXCLUSIVE_QUEST_COMPLETED|" + text2;
      }
    }

    for (String text3 : currentValue.child("InacceptableQuests").strings()) {
      if (hasHistory(inputConnection, eligibilityFailureId, text3)
          || number(
                  inputConnection,
                  "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND quest_id=?"
                      + " AND state IN ('ACCEPTED','COMPLETABLE')",
                  eligibilityFailureId,
                  text3)
              > 0L) {
        return "EXCLUSIVE_QUEST_ACTIVE|" + text3;
      }
    }

    return "";
  }

  static String questRequirementsFailure(
      Connection inputConnection, long eligibilityFailureId, QuestRulesDao.Value currentValue)
      throws Exception {
    for (Entry currentEntry : currentValue.child("Items").pairs().entrySet()) {
      if (RewardInventory.count(
              inputConnection, eligibilityFailureId, (String) currentEntry.getKey())
          < Long.parseLong((String) currentEntry.getValue())) {
        return "ACCEPT_ITEM_REQUIRED|"
            + (String) currentEntry.getKey()
            + "|"
            + (String) currentEntry.getValue();
      }
    }

    for (Entry localEntry : currentValue.child("Licenses").pairs().entrySet()) {
      if (number(
              inputConnection,
              "SELECT COUNT(*) FROM character_stage_license WHERE character_id=? AND"
                  + " stage_id=? AND difficulty=?",
              eligibilityFailureId,
              localEntry.getKey(),
              localEntry.getValue())
          == 0L) {
        return "ACCEPT_LICENSE_REQUIRED|"
            + (String) localEntry.getKey()
            + "|"
            + (String) localEntry.getValue();
      }
    }

    for (QuestRulesDao.Value localValue : currentValue.children()) {
      if (!Set.of(
                  "Classes",
                  "Level",
                  "Items",
                  "Licenses",
                  "PrecedingQuests",
                  "PrecedingQuestsTypeOr",
                  "InacceptableQuests",
                  "InacceptableWhenCompleted")
              .contains(localValue.name())
          && QuestRuntimeDao.meaningful(localValue)) {
        return "ACCEPT_CONDITION_UNSUPPORTED|" + localValue.name();
      }
    }

    return "";
  }
}
