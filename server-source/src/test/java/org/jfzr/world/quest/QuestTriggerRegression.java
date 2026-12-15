/*
 * 【模块职责】区分正文相符、触发相符和二者交集，验证扇区重复与单侧条件不会被静默配平。
 * 【上游入口与下游输出】QuestLocaleRegression 传入只读快照和选定字典；输出双源事件、去重槽位与覆盖计数。
 * 【线程模型与不变量】单线程；只读诊断不发事件。重复次数不同不判严格匹配，单侧定义也不补造。
 * 【安全修改指南（供人类与轻量 AI 阅读）】核验 1:2 重复数反例和初始任务 2:2 对照，不能拿调用次数算任务数。
 */
package org.jfzr.world.quest;

import static org.jfzr.world.quest.QuestCorpusRegression.require;

import java.util.EnumMap;
import java.util.HashSet;
import org.jfzr.world.quest.QuestSceneIndex.Status;
import org.jfzr.world.quest.QuestTriggerEvidence.Origin;

final class QuestTriggerRegression {
  private QuestTriggerRegression() {}

  private record Slot(String script, int ordinal, int index) {}

  static void verify(QuestReferenceIndex.Snapshot snapshot, QuestLocalePreview preview) {
    var evidence = QuestTriggerEvidence.from(snapshot);
    verifyCounts(evidence);
    verifyDuplicates(evidence);
    var scenes = snapshot.scenes();
    var unique = new HashSet<QuestSceneIndex.Link>();
    var scripts = new HashSet<String>();
    int matched = 0;
    int missing = 0;
    int divergent = 0;
    for (var link : scenes.links()) {
      if (evidence.source(link).origin() != Origin.EXACT) {
        continue;
      }
      switch (link.status()) {
        case MISSING -> missing++;
        case DISAGREEMENT -> divergent++;
        case MATCHED -> {
          matched++;
          unique.add(link);
          scripts.add(link.scriptId());
        }
        case SINGLE_SOURCE -> throw new AssertionError("Review one-sided cinematic data");
      }
    }
    require(matched == 125 && missing == 5 && divergent == 5, "Strict event/script join");
    require(unique.size() == 124 && scripts.size() == 89, "Strict distinct intersection");
    System.out.printf("localeStrictLinks=%d distinct=%d scripts=%d missingScript=%d divergentScript=%d",
        matched, unique.size(), scripts.size(), missing, divergent);
    verifySlots(scenes, evidence, preview);
  }

  private static void verifyCounts(QuestTriggerEvidence evidence) {
    var kinds = new EnumMap<Origin, Integer>(Origin.class);
    int xml = 0;
    int sdb = 0;
    int intersection = 0;
    int exact = 0;
    for (var row : evidence.entries().values()) {
      kinds.merge(row.origin(), 1, Integer::sum);
      xml += row.xml();
      sdb += row.binary();
      intersection += Math.min(row.xml(), row.binary());
      if (row.origin() == Origin.EXACT) {
        exact += row.xml();
      }
    }
    require(xml == 444 && sdb == 187 && intersection == 136 && exact == 135, "Trigger counts");
    require(kinds.get(Origin.EXACT) == 134 && kinds.get(Origin.DIFFERENT_MULTIPLICITY) == 1,
        "Trigger multiplicity");
    require(kinds.get(Origin.XML_ONLY_TRIGGER) == 44 && kinds.get(Origin.SDB_ONLY_TRIGGER) == 40,
        "Trigger differences on shared quests");
    require(kinds.get(Origin.XML_ONLY_QUEST) == 264 && kinds.get(Origin.SDB_ONLY_QUEST) == 10,
        "One-sided quest counts");
    System.out.printf("localeTriggers=%d xml=%d sdb=%d multisetOverlap=%d exactWithOccurrences=%d",
        evidence.entries().size(), xml, sdb, intersection, exact);
    kinds.forEach((kind, count) -> System.out.printf(" %s=%d", kind, count));
    System.out.println();
  }

  private static void verifyDuplicates(QuestTriggerEvidence evidence) {
    boolean equal = false;
    boolean different = false;
    for (var entry : evidence.entries().entrySet()) {
      var counts = entry.getValue();
      var key = entry.getKey();
      if (counts.xml() == 2) {
        require(counts.origin() == Origin.EXACT && counts.binary() == 2, "Initial event was collapsed");
        require(key.event().quest().equals("Ep01Stage01_001") && key.script().equals("CD_Ep01Stage02_003"),
            "Initial event identity");
        equal = true;
      } else if (counts.binary() == 2) {
        require(counts.origin() == Origin.DIFFERENT_MULTIPLICITY && counts.xml() == 1, "Ignored duplicate");
        require(key.event().difficulty().equals("CHALLENGE") && key.script().equals("CD_Ep02Stage02_007"),
            "Different-difficulty event incorrectly merged");
        different = true;
      }
    }
    require(equal && different, "Missing duplicate controls");
  }

  private static void verifySlots(QuestSceneIndex scenes, QuestTriggerEvidence evidence,
      QuestLocalePreview preview) {
    var slots = new HashSet<Slot>();
    int lines = 0;
    int additional = 0;
    int bound = 0;
    int empty = 0;
    var visited = new HashSet<String>();
    for (var link : scenes.links()) {
      if (evidence.source(link).origin() != Origin.EXACT || link.status() != Status.MATCHED) {
        continue;
      }
      if (!visited.add(link.scriptId())) {
        continue;
      }
      lines += scenes.preview(link.event(), link.scriptId()).size();
      for (String profession : scenes.scriptClasses()) {
        for (var cue : preview.preview(link.event(), link.scriptId(), profession)) {
          if (!slots.add(new Slot(link.scriptId(), cue.ordinal(), cue.classSlot()))) {
            continue;
          }
          boolean extra = cue.classSlot() >= 2;
          additional += extra ? 1 : 0;
          bound += extra && cue.text() == QuestLocalePreview.Status.BOUND ? 1 : 0;
          empty += cue.text() == QuestLocalePreview.Status.EMPTY ? 1 : 0;
        }
      }
    }
    require(lines == 252 && slots.size() == 2177 && empty == 981, "Strict slot census");
    require(additional == 1750 && bound == 939, "Strict extra slots");
    System.out.printf(" lines=%d slots=%d empty=%d extra=%d extraBound=%d%n",
        lines, slots.size(), empty, additional, bound);
  }
}
