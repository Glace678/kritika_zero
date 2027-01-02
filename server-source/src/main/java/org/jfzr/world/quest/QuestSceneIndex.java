/* 【模块职责】按真实接取、提交、进扇区、清扇区和击杀目标查找已核对的剧情脚本。
 * 【上游入口与下游输出】从启用任务的 CinematicDialogInfo 及双源脚本构建事件索引；只产出候选，不发 0xCC7D。
 * 【线程模型与不变量】构建后只读；缺失、冲突脚本不可播放，绝不因跳过剧情交付任务或发放奖励。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改触发条件后跑 QuestSdbRegression，保留错误难度、扇区与 NPC 的负测。
 */

package org.jfzr.world.quest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jfzr.data.dao.QuestRulesDao.Value;
import org.jfzr.world.quest.QuestCinematics.Line;

public final class QuestSceneIndex {
  public enum When {
    ACCEPTED, COMPLETED, ENTER_SECTOR, CLEAR_SECTOR, KILL_NPC
  }

  public enum Status {
    MATCHED, MISSING, SINGLE_SOURCE, DISAGREEMENT
  }

  public record Event(String quest, When when, String stage, String sector, String difficulty, String npc) {
    public Event {
      if (quest.isBlank()) {
        throw new IllegalArgumentException("Missing quest identity");
      }
      boolean location = when == When.ENTER_SECTOR || when == When.CLEAR_SECTOR;
      if (location && (stage.isBlank() || sector.isBlank() || difficulty.isBlank())) {
        throw new IllegalArgumentException("Incomplete cinematic location");
      }
      if (when == When.KILL_NPC && npc.isBlank()) {
        throw new IllegalArgumentException("Missing cinematic NPC");
      }
    }
  }

  public record Link(Event event, String scriptId, Status status) {}

  private final Map<Event, List<Link>> links;
  private final Map<String, List<Line>> scripts;
  private final Set<String> scriptClasses;

  private QuestSceneIndex(Map<Event, List<Link>> entries, Map<String, List<Line>> scripts) {
    entries.replaceAll((event, values) -> List.copyOf(values));
    this.links = Map.copyOf(entries);
    this.scripts = scripts.entrySet().stream()
        .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> List.copyOf(entry.getValue())));
    this.scriptClasses = links().stream()
        .filter(link -> link.status() == Status.MATCHED)
        .map(Link::scriptId).distinct().flatMap(id -> this.scripts.get(id).stream())
        .flatMap(line -> line.variants().stream()).map(QuestCinematics.Variant::classId)
        .filter(id -> !id.isBlank()).collect(Collectors.toUnmodifiableSet());
  }

  public Set<String> scriptClasses() {
    return scriptClasses;
  }

  public static QuestSceneIndex build(UniversalQuestUniverse universe,
      Map<String, List<Line>> xml, Map<String, List<Line>> binary) {
    var events = new LinkedHashMap<Event, List<Link>>();
    for (var node : universe.nodes().values()) {
      var dialog = node.rule().root().child("CinematicDialogInfo");
      String quest = node.rule().id();
      for (var key : dialog.children()) {
        for (var trigger : strictBindings(quest, key)) {
          String id = trigger.script();
          var link = new Link(trigger.event(), id, status(xml.get(id), binary.get(id)));
          events.computeIfAbsent(trigger.event(), ignored -> new ArrayList<>()).add(link);
        }
      }
    }
    return new QuestSceneIndex(events, xml);
  }

  public List<Link> links() {
    return links.values().stream().flatMap(List::stream).toList();
  }

  public List<Link> matches(Event event) {
    return links.getOrDefault(event, List.of());
  }

  public List<Line> preview(Event event, String id) {
    for (Link link : matches(event)) {
      if (link.scriptId().equals(id) && link.status() == Status.MATCHED) {
        return scripts.get(id);
      }
    }
    return List.of();
  }

  public static Status status(List<Line> xml, List<Line> binary) {
    if (xml == null && binary == null) {
      return Status.MISSING;
    }
    if (xml == null || binary == null) {
      return Status.SINGLE_SOURCE;
    }
    return xml.equals(binary) ? Status.MATCHED : Status.DISAGREEMENT;
  }

  public record Binding(Event event, String script) {}

  public static List<Binding> bindings(org.jfzr.data.dao.QuestRulesDao.Rule rule) {
    if (rule == null || rule.id() == null || rule.id().isBlank()) {
      return List.of();
    }
    var dialog = rule.root().child("CinematicDialogInfo");
    var result = new ArrayList<Binding>();
    for (var key : dialog.children()) {
      collectOnlineBindings(rule.id(), key, result);
    }
    return List.copyOf(result);
  }

  private static When triggerWhen(String name) {
    if (name == null) {
      return null;
    }
    return switch (name) {
      case "OnQuestAccepted" -> When.ACCEPTED;
      case "OnQuestCompleted" -> When.COMPLETED;
      case "OnEnterSector" -> When.ENTER_SECTOR;
      case "OnClearSector" -> When.CLEAR_SECTOR;
      case "OnKillNpc" -> When.KILL_NPC;
      default -> null;
    };
  }

  private static Event itemEvent(String quest, When when, Value item) {
    var sector = item.child("SectorInfo");
    return new Event(quest, when, sector.value("StageId"), sector.value("SectorId"),
        sector.value("Difficulty"), item.value("NpcId"));
  }

  private static void collectOnlineBindings(String quest, Value condition, List<Binding> out) {
    When when = triggerWhen(condition.name());
    if (when == null) {
      return;
    }
    if (when == When.ACCEPTED || when == When.COMPLETED) {
      if (!condition.text().isBlank()) {
        out.add(new Binding(new Event(quest, when, "", "", "", ""), condition.text()));
      }
      return;
    }
    for (var item : condition.children()) {
      Binding binding = onlineItemBinding(quest, when, item);
      if (binding != null) {
        out.add(binding);
      }
    }
  }

  private static Binding onlineItemBinding(String quest, When when, Value item) {
    String dialogId = item.value("DialogId");
    if (dialogId.isBlank()) {
      return null;
    }
    try {
      return new Binding(itemEvent(quest, when, item), dialogId);
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  private static List<Binding> strictBindings(String quest, Value condition) {
    When when = triggerWhen(condition.name());
    if (when == null) {
      throw new IllegalArgumentException("Unknown cinematic trigger " + condition.name());
    }
    var triggers = new ArrayList<Binding>();
    if (when == When.ACCEPTED || when == When.COMPLETED) {
      if (!condition.text().isBlank()) {
        var event = new Event(quest, when, "", "", "", "");
        triggers.add(new Binding(event, condition.text()));
      }
      return triggers;
    }
    for (var item : condition.children()) {
      var event = itemEvent(quest, when, item);
      String dialogId = item.value("DialogId");
      if (dialogId.isBlank()) {
        throw new IllegalArgumentException("Missing script reference for quest " + quest);
      }
      triggers.add(new Binding(event, dialogId));
    }
    return triggers;
  }
}
