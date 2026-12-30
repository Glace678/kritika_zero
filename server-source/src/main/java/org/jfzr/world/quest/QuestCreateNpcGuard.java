/* 【模块职责】识别仅依赖未接入刷怪器 CreateNpcInfos 的孤立击杀任务，提供接取拦截与只读诊断。
 * 【上游入口与下游输出】QuestActionCoordinator 接取校验与 QuestDeadlockDoctor 只读诊断复用 QuestSceneDao.regularSpawnNpcs。
 * 【线程模型与不变量】纯只读使用调用方连接，不修改任务或刷怪表；默认拦截，可用开关在刷怪器接入后解除。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变动校验规则后跑 QuestCreateNpcPlanRegression 与 QuestSummonRegression。
 */

package org.jfzr.world.quest;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.QuestRulesDao.Rule;
import org.jfzr.data.dao.QuestRulesDao.Value;
import org.jfzr.data.dao.QuestSceneDao;

public final class QuestCreateNpcGuard {
  public static final String FIELD = "CreateNpcInfos";
  public static final String ENABLED_PROPERTY = "jfzr.quest.createNpcSpawnerEnabled";
  private static final int PLACEMENT_TABLE_COUNT = 8;
  private static final String PLACEMENT_TABLES_SQL = """
      SELECT COUNT(*) FROM sqlite_master WHERE type IN ('table','view') AND name IN (
        'StageInfo','Sector','PopInfo','AdditionalNpcPopInfosType',
        'AdditionalNpcPopInfo','PopGroupInfo','FixedNpc','FixedNpcByQuest')
      """;

  public record UnspawnedObjective(String npcId, List<String> approvedStages) {
    public UnspawnedObjective {
      approvedStages = List.copyOf(approvedStages);
    }

    public String detail() {
      return FIELD + "=" + npcId + ";ApprovedStages=" + String.join("|", approvedStages);
    }
  }

  private QuestCreateNpcGuard() {}

  public static boolean spawnerEnabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "false"));
  }

  public static boolean blocksAcceptance(Connection db, Rule rule) throws Exception {
    return !spawnerEnabled() && !findUnspawned(db, rule).isEmpty();
  }

  public static List<UnspawnedObjective> findUnspawned(Connection db, Rule rule) throws Exception {
    if (rule == null) {
      return List.of();
    }
    Set<String> createNpcIds = collectCreateNpcIds(rule);
    if (createNpcIds.isEmpty() || !hasPlacementTables(db)) {
      return List.of();
    }
    Map<String, Set<String>> stageRegularNpcs = new HashMap<>();
    List<UnspawnedObjective> unspawned = new ArrayList<>();
    for (Value goal : rule.complete().child("NpcConditions").children()) {
      UnspawnedObjective missing = checkGoal(db, rule, goal, createNpcIds, stageRegularNpcs);
      if (missing != null) {
        unspawned.add(missing);
      }
    }
    return List.copyOf(unspawned);
  }

  private static UnspawnedObjective checkGoal(
      Connection db, Rule rule, Value goal, Set<String> createNpcIds,
      Map<String, Set<String>> stageRegularNpcs) throws Exception {
    if (!"ID".equals(goal.value("Type"))) {
      return null;
    }
    String key = goal.value("Key");
    if (key.isBlank()) {
      return null;
    }
    String[] candidates = key.split("\\|", -1);
    if (!anyInSet(candidates, createNpcIds)) {
      return null;
    }
    List<String> stages = allowedStages(rule, goal);
    if (stages.isEmpty()) {
      return null;
    }
    for (String stage : stages) {
      if (anyInSet(candidates, regularNpcsForStage(db, stage, stageRegularNpcs))) {
        return null;
      }
    }
    return new UnspawnedObjective(key, stages);
  }

  private static List<String> allowedStages(Rule rule, Value goal) {
    List<String> stages = goal.child("ApprovedStages").strings();
    if (!stages.isEmpty()) {
      return stages;
    }
    String inherited = QuestNpcScope.stages(rule, goal, "");
    return inherited.isEmpty() ? List.of() : List.of(inherited);
  }

  private static Set<String> regularNpcsForStage(
      Connection db, String stage, Map<String, Set<String>> cache) throws Exception {
    Set<String> cached = cache.get(stage);
    if (cached != null) {
      return cached;
    }
    Set<String> loaded = QuestSceneDao.regularSpawnNpcs(db, stage);
    cache.put(stage, loaded);
    return loaded;
  }

  private static Set<String> collectCreateNpcIds(Rule rule) {
    Set<String> ids = new HashSet<>();
    for (Value info : rule.root().child(FIELD).children()) {
      addGroupNpcIds(ids, info.child("CreateNpcs"));
      addGroupNpcIds(ids, info.child("CreateMiscs"));
    }
    return ids;
  }

  private static void addGroupNpcIds(Set<String> target, Value group) {
    for (Value row : group.children()) {
      String npcId = row.value("NpcId");
      if (!npcId.isBlank()) {
        target.add(npcId);
      }
    }
  }

  private static boolean anyInSet(String[] candidates, Set<String> members) {
    for (String candidate : candidates) {
      if (!candidate.isBlank() && members.contains(candidate)) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasPlacementTables(Connection db) throws SQLException {
    try (var statement = db.createStatement();
        var rows = statement.executeQuery(PLACEMENT_TABLES_SQL)) {
      return rows.next() && rows.getInt(1) == PLACEMENT_TABLE_COUNT;
    }
  }
}
