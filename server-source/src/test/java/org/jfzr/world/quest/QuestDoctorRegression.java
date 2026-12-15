/*
 * 【模块职责】按不同的原始前置和收集条件构造只读缺口，验证诊断不会把正常进度误判为已修复。
 * 【上游入口与下游输出】QuestCorpusRegression 传入启用图；在纯内存中比对缺口、来源、数量和负对照。
 * 【线程模型与不变量】不接触存档；测试集合不能形成任何实际角色奖励或通关。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动诊断后运行 QuestCorpusRegression，保留同样的条件和对照。
 */
package org.jfzr.world.quest;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.world.quest.QuestDeadlockDoctor.Code;
import org.jfzr.world.quest.QuestDeadlockDoctor.State;

final class QuestDoctorRegression {
  private QuestDoctorRegression() {}

  static void verify(UniversalQuestUniverse graph) {
    int prerequisites = 0;
    int collections = 0;
    for (String id : new TreeSet<>(graph.nodes().keySet())) {
      var node = graph.nodes().get(id);
      if (!node.prerequisites().all().isEmpty()) {
        String parent = new TreeSet<>(node.prerequisites().all()).first();
        verifyParent(graph, id, parent);
        prerequisites++;
      }
      if (!node.items().isEmpty()) {
        String item = new TreeSet<>(node.items().keySet()).first();
        verifyCollection(graph, id, item, node.items().get(item));
        collections++;
      }
    }
    QuestCorpusRegression.require(prerequisites >= 50 && collections >= 50, "not enough cases");
    System.out.printf("diagnosticOnly parentCases=%d collectionCases=%d pairedControls=%d repairs=0%n",
        prerequisites, collections, prerequisites + collections);
  }

  private static void verifyParent(UniversalQuestUniverse graph, String id, String parent) {
    var active = Map.of(id, "ACCEPTED");
    var missing = new State(1, "WARRIOR", active, Set.of(), Map.of());
    var recorded = new State(1, "WARRIOR", active, Set.of(parent), Map.of());
    var gap = new QuestDeadlockDoctor.Finding(Code.MISSING_ALL, id, parent, 0);
    QuestCorpusRegression.require(QuestDeadlockDoctor.diagnose(graph, missing).findings().contains(gap), id);
    QuestCorpusRegression.require(!QuestDeadlockDoctor.diagnose(graph, recorded).findings().contains(gap), id);
  }

  private static void verifyCollection(UniversalQuestUniverse graph, String id, String item, long required) {
    var active = Map.of(id, "ACCEPTED");
    var missing = new State(1, "WARRIOR", active, Set.of(), Map.of(item, required - 1));
    var full = new State(1, "WARRIOR", active, Set.of(), Map.of(item, required));
    var gap = new QuestDeadlockDoctor.Finding(Code.COLLECTION_PENDING, id, item, 1);
    QuestCorpusRegression.require(QuestDeadlockDoctor.diagnose(graph, missing).findings().contains(gap), id);
    QuestCorpusRegression.require(!QuestDeadlockDoctor.diagnose(graph, full).findings().contains(gap), id);
  }
}
