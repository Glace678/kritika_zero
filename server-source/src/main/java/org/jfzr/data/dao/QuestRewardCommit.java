// 【模块职责】把选择的奖励与原交易事件写入同一个数据库事务。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.economy.zenith.QuestGoldJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;

final class QuestRewardCommit {
  static QuestRuntimeDao.Outcome commitQuestReward(QuestRuntimeDao owner,
      Connection currentConnection,
      Statement currentStatement,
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
      Map<String, String> lookup)
      throws Exception {
    var entries = new ArrayList<FeatureDb.InventoryChange>();
    var currentEntries = new ArrayList<RewardInventory.Removed>();

    int currentNumber =
        QuestRewardGrantor.registerRewardEvent(
            currentConnection, mutateId, mutateKey, currentText, currentCycle, inputMutateKey);
    if (!inputEnabled && currentNumber == 0) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("QUEST_CYCLE_COMPLETED");
    }
    boolean journaled = !inputEnabled && currentNumber > 0
        && UnifiedGameLedgerRepository.enabled();
    QuestGoldJournal.FixedItem fixed = null;
    if (journaled && inputMutateKey.isBlank()) {
      fixed = QuestGoldJournal.beforeFixed(currentConnection, mutateId, currentValue);
    }
    if (inputEnabled && currentNumber == 0) {
      QuestAcceptanceRules.grantLicensesToGive(
          currentConnection, mutateId, currentRule, currentText);
    }
    QuestRuntimeDao.QuestGrant grant =
        currentNumber == 0
            ? new QuestRuntimeDao.QuestGrant(null, null, currentRole.gold())
            : QuestRewardGrantor.applyConfiguredQuestReward(
                currentConnection, mutateId, mutateKey, inputMutateKey, enabled, inputEnabled,
                currentRule, currentRole, currentText, currentCycle, currentValue, lookup,
                entries, currentEntries);

    if (!currentEntries.isEmpty() || grant.currentGold() < currentRole.gold()) {
      // 背包可能消耗规则隐式绑定的任务掉落，不把混合变动视作纯发放。
      fixed = null;
    }
    if (!inputEnabled) {
      QuestRewardGrantor.archiveCompletedQuest(currentConnection, mutateId, mutateKey, inputMutateKey, enabled);
    } else {
      QuestActionCoordinator.refresh(currentConnection, mutateId, currentRule);
    }

    if (journaled && (grant.currentGold() > currentRole.gold() || fixed != null)) {
      var receipt = new QuestGoldJournal.Receipt(
          mutateId, mutateKey, currentCycle, currentRole.gold(), grant.currentGold());
      QuestGoldJournal.record(
          currentConnection, receipt, fixed, entries, enabled ? 0xC752 : 0x0138);
    }

    currentStatement.execute("COMMIT");
    return completedOutcome(entries, currentEntries, grant, currentRole.gold(),
        !inputEnabled && currentNumber > 0);
  }

  private static QuestRuntimeDao.Outcome completedOutcome(List<FeatureDb.InventoryChange> entries,
      List<RewardInventory.Removed> consumed, QuestRuntimeDao.QuestGrant grant,
      long previousGold, boolean newlyCompleted) {
    return new QuestRuntimeDao.Outcome(
        "OK",
        true,
        List.copyOf(entries),
        List.copyOf(consumed),
        grant.change(),
        previousGold,
        grant.currentGold(),
        grant.currentChange(),
        newlyCompleted);
  }

  static QuestRuntimeDao.Outcome commitSelectedQuestReward(QuestRuntimeDao owner,
      Connection currentConnection,
      Statement currentStatement,
      long mutateId,
      String mutateKey,
      String inputMutateKey,
      boolean enabled,
      boolean inputEnabled,
      QuestRulesDao.Rule currentRule,
      QuestRuntimeDao.Role currentRole,
      String currentText,
      String currentCycle)
      throws Exception {
    QuestRulesDao.Value currentValue = currentRule.reward(currentText);
    var lookup = currentValue.child("SelectableItems").pairs();
    inputMutateKey = inputMutateKey == null ? "" : inputMutateKey;
    QuestRuntimeDao.Role effectiveRole =
        inputEnabled
            ? currentRole
            : QuestEligibilityRules.roleForTargetClass(
                currentConnection, currentRole, currentValue.value("ChangeClass"));
    if (isInvalidSelection(currentConnection, effectiveRole, lookup, inputMutateKey)) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("INVALID_SELECTION");
    }

    return commitQuestReward(owner,
        currentConnection,
        currentStatement,
        mutateId,
        mutateKey,
        inputMutateKey,
        enabled,
        inputEnabled,
        currentRule,
        currentRole,
        currentText,
        currentCycle,
        currentValue,
        lookup);
  }

  private static boolean isInvalidSelection(Connection connection, QuestRuntimeDao.Role role,
      Map<String, String> lookup, String selectedItem) throws Exception {
    if (lookup.isEmpty()) {
      return !selectedItem.isBlank();
    }
    if (!lookup.containsKey(selectedItem)) {
      return true;
    }
    return !QuestRewardGrantor.isSelectableForRole(connection, role, selectedItem);
  }
}
