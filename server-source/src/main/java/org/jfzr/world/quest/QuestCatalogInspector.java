/*
 * 【模块职责】按任务或关卡查询静态目录；区分启用来源、前置断点、可核对白及支线候选。
 * 【上游入口与下游输出】CLI 接收 Resource、显式 Sdb 及三份可信摘要，输出计数和诊断；不读玩家库。
 * 【线程模型与不变量】只读离线运行；不调用登录、奖励或剧情发包服务，不输出资源正文。
 * 【安全修改指南（供人类与轻量 AI 阅读）】增加过滤条件后跑 QuestSdbRegression，确保缺失脚本仍然标红。
 */
package org.jfzr.world.quest;

import java.nio.file.Path;
import java.util.EnumMap;
import java.util.TreeMap;
import java.util.TreeSet;

public final class QuestCatalogInspector {
  private QuestCatalogInspector() {}

  public static void main(String[] arguments) throws Exception {
    if (QuestXmlGraphExport.handle(arguments)) {
      return;
    }
    if (QuestTimelineConsole.handle(arguments, System.console(), System.out) || topology(arguments)) {
      return;
    }
    boolean localized = arguments.length == 9 && arguments[5].equals("quest");
    if (arguments.length != 5 && arguments.length != 7 && !localized) {
      throw new IllegalArgumentException("QuestCatalogInspector <Resource> <Sdb> <QuestList SHA256> "
          + "<CinematicDialogInfo SHA256> <SubMissionInfo SHA256> "
          + "[stage <id> | quest <id> [<script ClassId> <FontConfig_zh-Hans SHA256>]]\n"
          + "or export-topology <Resource> <Sdb> <three digests above> <new.sqlite>\n"
          + "or query-topology <snapshot.sqlite> <quest-id>\n"
          + "or <check-cinematic|view-cinematic> <Resource> <Sdb> <three Sdb digests> <font SHA256>\n"
          + "  <quest-id> <When> <stage|-> <sector|-> <difficulty|-> <npc|-> <ClassId> <zh-Hans>");
    }
    var trust = new QuestReferenceIndex.Trust(arguments[2], arguments[3], arguments[4]);
    var root = Path.of(arguments[0]).resolve("Common/Database");
    var index = new QuestReferenceIndex().load(root, Path.of(arguments[1]), trust);
    summarize(index);
    if (arguments.length >= 7) {
      detail(index, arguments[5], arguments[6]);
    }
    if (localized) {
      var preview = QuestLocalePreview.open(index.scenes(), Path.of(arguments[0]), arguments[8]);
      localized(index, preview, arguments[6], arguments[7]);
    }
  }

  private static boolean topology(String[] args) throws Exception {
    if (args.length == 3 && args[0].equals("query-topology")) {
      QuestTopologyStore.query(Path.of(args[1]), args[2]);
      return true;
    }
    if (args.length == 7 && args[0].equals("export-topology")) {
      var trust = new QuestReferenceIndex.Trust(args[3], args[4], args[5]);
      QuestTopologyStore.export(Path.of(args[1]), Path.of(args[2]), trust, Path.of(args[6]));
      return true;
    }
    return false;
  }

  static void localized(QuestReferenceIndex.Snapshot snapshot, QuestLocalePreview preview,
      String quest, String profession) {
    var index = snapshot.scenes();
    var origins = QuestTriggerEvidence.from(snapshot);
    if (!index.scriptClasses().contains(profession)) {
      throw new IllegalArgumentException("Expected one of the exact script ClassIds: "
          + new TreeSet<>(index.scriptClasses()));
    }
    var links = index.links().stream().filter(link -> link.event().quest().equals(quest)).toList();
    var unique = links.stream().distinct().toList();
    for (var link : unique) {
      var cues = preview.preview(link.event(), link.scriptId(), profession);
      var statuses = new EnumMap<QuestLocalePreview.Status, Integer>(QuestLocalePreview.Status.class);
      cues.forEach(cue -> statuses.merge(cue.text(), 1, Integer::sum));
      long variants = cues.stream().filter(cue -> cue.classSlot() >= 0).count();
      var event = link.event();
      var origin = origins.source(link);
      System.out.printf("script=%s scriptSource=%s class=%s exactClassSlots=%d text=%s",
          link.scriptId(), link.status(), profession, variants, statuses);
      System.out.printf(" triggerSource=%s xmlOccurrences=%d sdbOccurrences=%d",
          origin.origin(), origin.xml(), origin.binary());
      System.out.printf(" when=%s stage=%s sector=%s difficulty=%s npc=%s%n",
          event.when(), event.stage(), event.sector(), event.difficulty(), event.npc());
    }
    System.out.printf("localeLinks=%d distinct=%d diagnosticOnly=true playback=false payouts=false%n",
        links.size(), unique.size());
  }

  static void summarize(QuestReferenceIndex.Snapshot index) {
    System.out.printf("referenceOnly=true verifiedFiles=%d enabled=%d sdbRows=%d topology=%d missing=%s%n",
        index.verifiedFiles(), index.enabled().size(), index.binaryQuests().size(),
        index.reachability().reached().size(), new TreeSet<>(index.reachability().missing()));
    System.out.printf("staticDifferences=%s divergentScripts=%d missions=%d stages=%d%n",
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
    var evidence = QuestTriggerEvidence.from(index);
    for (var link : index.scenes().links().stream().distinct().toList()) {
      if (id.equals(link.event().quest())) {
        int lines = index.scenes().preview(link.event(), link.scriptId()).size();
        var origin = evidence.source(link);
        System.out.printf("trigger=%s script=%s scriptSource=%s previewLines=%d",
            link.event().when(), link.scriptId(), link.status(), lines);
        System.out.printf(" triggerSource=%s xmlOccurrences=%d sdbOccurrences=%d%n",
            origin.origin(), origin.xml(), origin.binary());
      }
    }
    for (var entry : evidence.entries().entrySet()) {
      if (entry.getValue().xml() == 0 && id.equals(entry.getKey().event().quest())) {
        System.out.printf("binaryTrigger=%s script=%s triggerSource=%s sdbOccurrences=%d%n",
            entry.getKey().event().when(), entry.getKey().script(),
            entry.getValue().origin(), entry.getValue().binary());
      }
    }
  }
}
