// 【模块职责】把一次房间死亡队列对全部已选普通任务的目标推进作为一个SQLite事务。
// 【上游入口与下游输出】QuestStageProgress 提供已选适用任务和已观察死亡；返回提交后变更的任务ID。
// 【线程模型与不变量】同一角色同一房间所有目标事务原子提交，只有提交后调用方才清空原队列。
// 【安全修改指南】不改变原任务资格、NPC匹配或奖励；失败全回滚，重试只计一次原死亡。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.feature.WriteTxn;
import org.jfzr.world.quest.QuestNpcScope;
import org.jfzr.world.quest.QuestSummonRequirement;

final class QuestDeathBatch {
  private QuestDeathBatch() {}

  static Set<String> record(QuestDao owner, long character, List<String> quests,
      String stage, List<String> deaths, List<String> summons, int difficulty) {
    if ((quests.isEmpty() || deaths.isEmpty()) && summons.isEmpty()) {
      return Set.of();
    }
    try (var connection = owner.db.open(); var tx = new WriteTxn(connection)) {
      var changed = new LinkedHashSet<String>();
      for (String quest : quests) {
        QuestObjectiveStore.initializeLocked(connection, character, quest);
        if (recordQuest(connection, character, quest, stage, deaths)) {
          changed.add(quest);
        }
      }
      for (String summonStage : summons) {
        changed.addAll(QuestSummonProgress.record(connection, character, summonStage, difficulty));
      }
      tx.commit();
      return java.util.Collections.unmodifiableSet(changed);
    } catch (Exception failure) {
      throw new IllegalStateException("Record quest death batch failed", failure);
    }
  }

  private static boolean recordQuest(Connection connection, long character, String quest,
      String stage, List<String> deaths) throws Exception {
    var rule = QuestRulesDao.find(connection, quest);
    // The former single-kill operation rolls back an unresolved rule. The batch
    // rejects that rule before writing, so other independently valid quests can commit.
    if (rule != null && QuestSummonRequirement.unresolved(rule)) {
      return false;
    }
    boolean changed = false;
    for (String target : deaths) {
      if (stage == null || stage.isBlank() || stage.indexOf('|') >= 0 || target == null || target.isBlank()) {
        continue;
      }
      if (rule != null && !QuestNpcScope.permits(connection, character, rule, stage, target)) {
        continue;
      }
      if (QuestObjectiveStore.decrementForRule(connection, character, quest, stage, target, rule) > 0) {
        changed = true;
        if (rule != null) {
          QuestRuntimeDao.refresh(connection, character, rule);
        }
      }
    }
    return changed;
  }
}
