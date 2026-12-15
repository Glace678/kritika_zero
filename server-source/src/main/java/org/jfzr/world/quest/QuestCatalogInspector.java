/*
 * 【模块职责】按任务或关卡查询静态目录；区分启用来源、前置断点、可核对白及支线候选。
 * 【上游入口与下游输出】CLI 接收 Resource、显式 Sdb 及三份可信摘要，输出计数和诊断；不读玩家库。
 * 【线程模型与不变量】只读离线运行；不调用登录、奖励或剧情发包服务，不输出资源正文。
 * 【安全修改指南（供人类与轻量 AI 阅读）】增加过滤条件后跑 QuestSdbRegression，确保缺失脚本仍然标红。
 */
package org.jfzr.world.quest;

import java.nio.file.Path;
import java.util.TreeMap;
import java.util.TreeSet;

public final class QuestCatalogInspector {
  private QuestCatalogInspector() {}

  public static void main(String[] arguments) throws Exception {
    if (arguments.length != 5 && arguments.length != 7) {
      throw new IllegalArgumentException("QuestCatalogInspector <Resource> <Sdb> <QuestList SHA256> "
          + "<CinematicDialogInfo SHA256> <SubMissionInfo SHA256> [quest|stage <id>]");
    }
    var trust = new QuestReferenceIndex.Trust(arguments[2], arguments[3], arguments[4]);
    var root = Path.of(arguments[0]).resolve("Common/Database");
    var index = new QuestReferenceIndex().load(root, Path.of(arguments[1]), trust);
    summarize(index);
    if (arguments.length == 7) {
      detail(index, arguments[5], arguments[6]);
    }
  }

  static void summarize(QuestReferenceIndex.Snapshot index) {
    System.out.printf("referenceOnly=true verifiedFiles=%d enabled=%d sdbRows=%d topology=%d missing=%s%n",
        index.verifiedFiles(), index.enabled().size(), index.binaryQuests().size(),
        index.reachability().reached().size(), new TreeSet<>(index.reachability().missing()));
    System.out.printf("staticDifferences=%s unresolvedDialogScripts=%d missions=%d stages=%d%n",
        new TreeMap<>(index.differences()), index.dialogDifferences().divergent().size(),
        index.missions().size(), index.stages().size());
  }

  static void detail(QuestReferenceIndex.Snapshot index, String kind, String id) {
    if (kind.equals("stage")) {
      var stage = index.stages().get(id);
      if (stage == null) {
        throw new IllegalArgumentException("No static sub-mission table for requested stage");
      }
      System.out.printf("fixedPools=%d randomPools=%d randomCount=%d%n",
          stage.fixed().size(), stage.random().size(), stage.randomCount());
      return;
    }
    if (!kind.equals("quest") || (!index.enabled().contains(id) && !index.binaryQuests().containsKey(id))) {
      throw new IllegalArgumentException("Expected a known quest or sub-mission stage");
    }
    System.out.printf("enabled=%b binaryPresent=%b topologyReached=%b%n", index.enabled().contains(id),
        index.binaryQuests().containsKey(id), index.reachability().reached().contains(id));
    for (var link : index.scenes().links()) {
      if (id.equals(link.event().quest())) {
        int lines = index.scenes().preview(link.event(), link.scriptId()).size();
        System.out.printf("trigger=%s script=%s status=%s previewLines=%d%n",
            link.event().when(), link.scriptId(), link.status(), lines);
      }
    }
  }
}
