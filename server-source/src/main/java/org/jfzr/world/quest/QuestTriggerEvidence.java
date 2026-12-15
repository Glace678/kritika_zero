/*
 * 【模块职责】逐事件核对任务 XML 与 QuestList 的触发条件和重复数，独立于对白正文的一致性。
 * 【上游入口与下游输出】只读 QuestReferenceIndex 快照，向 QuestCatalogInspector 提供来源分类与精确计数。
 * 【线程模型与不变量】离线构建不可变索引；不降级难度、不合并不同地点或 NPC、不把词条存在当作实机触发。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改事件键后复核同扇区重复、跨难度差异、单侧任务与职业脚本。
 */
package org.jfzr.world.quest;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.jfzr.world.quest.QuestSceneIndex.Event;
import org.jfzr.world.quest.QuestSceneIndex.Link;
import org.jfzr.world.quest.QuestSceneIndex.When;
import org.jfzr.world.quest.QuestSdbBody.SectorScene;

public final class QuestTriggerEvidence {
  public enum Origin {
    EXACT, DIFFERENT_MULTIPLICITY, XML_ONLY_QUEST, SDB_ONLY_QUEST, XML_ONLY_TRIGGER, SDB_ONLY_TRIGGER
  }

  public record Key(Event event, String script) {}

  public record Counts(Origin origin, int xml, int binary) {}

  private final Map<Key, Counts> counts;

  private QuestTriggerEvidence(Map<Key, Counts> counts) {
    this.counts = Map.copyOf(counts);
  }

  public static QuestTriggerEvidence from(QuestReferenceIndex.Snapshot source) {
    var xml = new HashMap<Key, Integer>();
    var binary = new HashMap<Key, Integer>();
    for (var link : source.scenes().links()) {
      xml.merge(new Key(link.event(), link.scriptId()), 1, Integer::sum);
    }
    for (var row : source.binaryQuests().entrySet()) {
      collect(binary, row.getKey(), row.getValue().body().scenes());
    }
    Set<Key> all = new HashSet<>(xml.keySet());
    all.addAll(binary.keySet());
    var result = new HashMap<Key, Counts>();
    for (Key key : all) {
      int left = xml.getOrDefault(key, 0);
      int right = binary.getOrDefault(key, 0);
      String quest = key.event().quest();
      var origin = origin(source, quest, left, right);
      result.put(key, new Counts(origin, left, right));
    }
    return new QuestTriggerEvidence(result);
  }

  private static Origin origin(QuestReferenceIndex.Snapshot source, String quest, int left, int right) {
    if (!source.enabled().contains(quest)) {
      return Origin.SDB_ONLY_QUEST;
    }
    if (!source.binaryQuests().containsKey(quest)) {
      return Origin.XML_ONLY_QUEST;
    }
    if (left == 0) {
      return Origin.SDB_ONLY_TRIGGER;
    }
    if (right == 0) {
      return Origin.XML_ONLY_TRIGGER;
    }
    return left == right ? Origin.EXACT : Origin.DIFFERENT_MULTIPLICITY;
  }

  private static void collect(Map<Key, Integer> binary, String quest, QuestSdbBody.Scenes scenes) {
    if (!scenes.accept().isEmpty()) {
      Event event = new Event(quest, When.ACCEPTED, "", "", "", "");
      binary.merge(new Key(event, scenes.accept()), 1, Integer::sum);
    }
    if (!scenes.complete().isEmpty()) {
      Event event = new Event(quest, When.COMPLETED, "", "", "", "");
      binary.merge(new Key(event, scenes.complete()), 1, Integer::sum);
    }
    for (SectorScene scene : scenes.entered()) {
      binary.merge(sector(quest, When.ENTER_SECTOR, scene), 1, Integer::sum);
    }
    for (SectorScene scene : scenes.cleared()) {
      binary.merge(sector(quest, When.CLEAR_SECTOR, scene), 1, Integer::sum);
    }
    for (var pair : scenes.killed()) {
      var event = new Event(quest, When.KILL_NPC, "", "", "", pair.key());
      binary.merge(new Key(event, pair.value()), 1, Integer::sum);
    }
  }

  private static Key sector(String quest, When when, SectorScene scene) {
    var location = scene.location();
    var event = new Event(quest, when, location.stage(), location.sector(), location.difficulty(), "");
    return new Key(event, scene.script());
  }

  public Map<Key, Counts> entries() {
    return counts;
  }

  public Counts source(Link link) {
    var value = counts.get(new Key(link.event(), link.scriptId()));
    if (value == null || value.xml() == 0) {
      throw new IllegalArgumentException("Link is not in this XML snapshot");
    }
    return value;
  }
}
