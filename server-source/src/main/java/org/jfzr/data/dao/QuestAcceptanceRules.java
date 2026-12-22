// 【模块职责】在写入前判断普通/批量交付，核验可发放的原版奖励。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Map.Entry;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class QuestAcceptanceRules {
  private static final Logger log = LoggerFactory.getLogger(QuestAcceptanceRules.class);
  private static final Set<String> KNOWN_REWARD_KEYS =
      Set.of(
          "ItemsToGive",
          "ItemsToRemove",
          "SelectableItems",
          "LicensesToGive",
          "LicensesToRemove",
          "BonusExp",
          "Gold",
          "ExpRate",
          "Title",
          "TierAttackPower",
          "UnlockBasicEquipSlots",
          "ChangeClass",
          "UnlockImprintingSlots",
          "ItemsToGiveMail",
          "BuffsToGive",
          "BuffsToRemove",
          "RewarsdByCompleteCount",
          "RewardsByCompleteCount",
          "TitleOption",
          "EventOptionList",
          "PeriodOption",
          "Point",
          "Mileage",
          "KPoint");
  static void grantLicenses(
      Connection inputConnection,
      long grantLicensesId,
      QuestRulesDao.Rule inputRule,
      String grantLicensesKey)
      throws Exception {
    for (Entry currentEntry :
        inputRule.reward(grantLicensesKey).child("LicensesToGive").pairs().entrySet()) {
      try (PreparedStatement insertCharacterStageLicense =
          inputConnection.prepareStatement(
              "INSERT OR IGNORE INTO"
                  + " character_stage_license(character_id,stage_id,difficulty,oid,license_type,source)"
                  + " VALUES(?,?,?,(SELECT COALESCE(MAX(oid),0)+1 FROM"
                  + " character_stage_license),0,?)")) {
        insertCharacterStageLicense.setLong(1, grantLicensesId);
        insertCharacterStageLicense.setString(2, (String) currentEntry.getKey());
        insertCharacterStageLicense.setString(3, (String) currentEntry.getValue());
        insertCharacterStageLicense.setString(4, "quest:" + inputRule.id());
        insertCharacterStageLicense.executeUpdate();
      }
    }

    for (String currentText :
        inputRule.reward(grantLicensesKey).child("LicensesToRemove").strings()) {
      try (PreparedStatement deleteCharacterStageLicense =
          inputConnection.prepareStatement(
              "DELETE FROM character_stage_license WHERE character_id=? AND stage_id=?")) {
        deleteCharacterStageLicense.setLong(1, grantLicensesId);
        deleteCharacterStageLicense.setString(2, currentText);
        deleteCharacterStageLicense.executeUpdate();
      }
    }
  }

  static QuestRuntimeDao.Outcome prepareQuestAcceptance(
      Connection currentConnection,
      Statement currentStatement,
      long mutateId,
      QuestRulesDao.Rule currentRule,
      QuestRuntimeDao.Role currentRole,
      String currentState)
      throws Exception {
    if (Set.of("ACCEPTED", "COMPLETABLE").contains(currentState)) {
      currentStatement.execute("ROLLBACK");
      return new QuestRuntimeDao.Outcome(
          "OK", false, List.of(), List.of(), null, currentRole.gold(), currentRole.gold(), null);
    }

    String currentEligibilityFailure =
        QuestEligibilityRules.eligibilityFailure(currentConnection, mutateId, currentRule, false);
    if (!currentEligibilityFailure.isEmpty()) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail(currentEligibilityFailure);
    }

    if (!Set.of("", "AVAILABLE", "GIVEN_UP").contains(currentState)) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("QUEST_STATE_INVALID|" + currentState);
    }

    if (QuestEligibilityRules.number(
            currentConnection,
            "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND state IN"
                + " ('ACCEPTED','COMPLETABLE')",
            mutateId)
        >= (long) QuestEligibilityRules.setting(currentConnection, "quest.max_accepted")) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("QUEST_LIMIT");
    }

    QuestActionCoordinator.setAccepted(currentConnection, mutateId, currentRule);
    QuestAvailabilityRegistrar.initialize(currentConnection, mutateId, currentRule);

    return null;
  }

  static QuestRuntimeDao.Outcome prepareBatchCompletion(
      Connection currentConnection,
      Statement currentStatement,
      long mutateId,
      QuestRulesDao.Rule currentRule,
      QuestRuntimeDao.Role currentRole,
      String currentState)
      throws Exception {
    if (!currentRule.category().equals("MAIN")
        || currentRule.level()
            > currentRole.level() - QuestEligibilityRules.setting(currentConnection, "quest.batch_main_level_gap")) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("LEVEL_REQUIRED");
    }

    if (!QuestEligibilityRules.eligible(currentConnection, mutateId, currentRule, true)) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("INELIGIBLE");
    }

    if (!Set.of("ACCEPTED", "COMPLETABLE").contains(currentState)) {
      QuestActionCoordinator.setAccepted(currentConnection, mutateId, currentRule);
      QuestAvailabilityRegistrar.initialize(currentConnection, mutateId, currentRule);
    }

    return null;
  }

  static QuestRuntimeDao.Outcome prepareNormalCompletion(
      Connection currentConnection,
      Statement currentStatement,
      long mutateId,
      QuestRulesDao.Rule currentRule,
      String currentState)
      throws Exception {
    if (!Set.of("ACCEPTED", "COMPLETABLE").contains(currentState)) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("NOT_ACTIVE");
    }

    QuestAvailabilityRegistrar.initialize(currentConnection, mutateId, currentRule);
    if (!QuestCollectionProgress.ready(currentConnection, mutateId, currentRule)) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("NOT_COMPLETABLE");
    }

    return null;
  }

  static void verifyKnownQuestRewards(QuestRulesDao.Value currentValue, String mutateKey) {
    for (QuestRulesDao.Value value2 : currentValue.children()) {
      if (!KNOWN_REWARD_KEYS.contains(value2.name()) && QuestRuntimeDao.meaningful(value2)) {
        log.warn("Deferred extended quest reward key {} for quest {}", value2.name(), mutateKey);
      }
    }
  }
}
