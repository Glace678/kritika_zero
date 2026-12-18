/*
 * 【模块职责】以可信静态源构建任务、演出、支线的只读内存对照，不用跨版本二进制覆盖启用规则。
 * 【上游入口与下游输出】QuestRulesMigration 可选预热，QuestCatalogInspector 按 ID 查询；无数据库写入。
 * 【线程模型与不变量】启动或 CLI 串行构建；只缓存最近一版，哈希与快照同时一致才可命中。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改源版本时从可信发布清单独立提供三库 SHA-256，并跑 QuestSdbRegression。
 */
package org.jfzr.world.quest;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class QuestReferenceIndex {
  public record Trust(String quests, String dialogs, String missions) {
    public Trust {
      quests = checked(quests);
      dialogs = checked(dialogs);
      missions = checked(missions);
    }

    private static String checked(String value) {
      if (value == null || !value.matches("[a-fA-F0-9]{64}")) {
        throw new IllegalArgumentException("Expected independently supplied SHA-256 for each static quest table");
      }
      return value.toLowerCase(Locale.ROOT);
    }

    String expected(QuestSdbReader.Table table) {
      return switch (table) {
        case QuestList -> quests;
        case CinematicDialogInfo -> dialogs;
        case SubMissionInfo -> missions;
      };
    }
  }

  public record Snapshot(
      int verifiedFiles, Set<String> enabled, UniversalQuestUniverse.Reachability reachability,
      Map<String, QuestSdbRules.Entry> binaryQuests, Map<String, Integer> differences,
      QuestCinematics.Difference dialogDifferences, QuestSceneIndex scenes,
      Map<String, QuestSubMissions.Mission> missions, Map<String, QuestSubMissions.Stage> stages) {
    public Snapshot {
      enabled = Set.copyOf(enabled);
      binaryQuests = Map.copyOf(binaryQuests);
      differences = Map.copyOf(differences);
      missions = Map.copyOf(missions);
      stages = Map.copyOf(stages);
    }
  }

  record Topology(
      Snapshot reference, Map<String, String> sources,
      Map<String, UniversalQuestUniverse.Prerequisites> xmlPrerequisites) {}

  static Topology topology(Path source, Path directory, Trust trust) throws Exception {
    var key = QuestSourceSnapshot.capture(source, directory, trust);
    var graph = UniversalQuestUniverse.from(QuestXmlCorpus.read(key.source()));
    var reference = build(key, graph);
    if (!key.equals(QuestSourceSnapshot.capture(source, directory, trust))) {
      throw new IllegalStateException("Quest inputs changed during topology export");
    }
    var sources = new HashMap<String, String>();
    key.files().forEach((name, value) -> sources.put(name, value.digest()));
    var prerequisites = new HashMap<String, UniversalQuestUniverse.Prerequisites>();
    graph.nodes().forEach((id, node) -> prerequisites.put(id, node.prerequisites()));
    return new Topology(reference, Map.copyOf(sources), Map.copyOf(prerequisites));
  }

  private static final QuestReferenceIndex STARTUP = new QuestReferenceIndex();
  private QuestSourceSnapshot.Key lastKey;
  private Snapshot lastSnapshot;

  public static Optional<Snapshot> configured(Path databaseRoot) throws Exception {
    String directory = System.getProperty("jfzr.quest.sdbRoot", "");
    if (directory.isBlank()) {
      return Optional.empty();
    }
    var trust = new Trust(System.getProperty("jfzr.quest.questListSha256"),
        System.getProperty("jfzr.quest.cinematicSha256"), System.getProperty("jfzr.quest.subMissionSha256"));
    return Optional.of(STARTUP.load(databaseRoot, Path.of(directory), trust));
  }

  public synchronized Snapshot load(Path root, Path directory, Trust trust) throws Exception {
    var key = QuestSourceSnapshot.capture(root, directory, trust);
    if (key.equals(lastKey)) {
      return lastSnapshot;
    }
    Snapshot candidate = build(key);
    if (!key.equals(QuestSourceSnapshot.capture(root, directory, trust))) {
      throw new IllegalStateException("Quest input changed while building reference index");
    }
    lastKey = key;
    lastSnapshot = candidate;
    return candidate;
  }

  private static Snapshot build(QuestSourceSnapshot.Key key) throws Exception {
    var graph = UniversalQuestUniverse.from(QuestXmlCorpus.read(key.source()));
    return build(key, graph);
  }

  private static Snapshot build(QuestSourceSnapshot.Key key, UniversalQuestUniverse graph)
      throws Exception {
    var binary = QuestSdbRules.read(key.directory());
    var differences = QuestSdbRules.differences(binary, graph);
    var xmlScripts = QuestCinematics.xml(key.source());
    var binaryScripts = QuestCinematics.binary(key.directory());
    var dialogDifferences = QuestCinematics.compare(xmlScripts, binaryScripts);
    var scenes = QuestSceneIndex.build(graph, xmlScripts, binaryScripts);
    var missions = QuestSubMissions.binary(key.directory());
    if (!missions.equals(QuestSubMissions.xml(key.source()))) {
      throw new IllegalArgumentException("SubMissionInfo XML/SDB mismatch; reference not activated");
    }
    var stages = QuestSubMissions.stages(key.source(), missions);
    return new Snapshot(key.files().size(), graph.nodes().keySet(), graph.analysis(), binary,
        differences, dialogDifferences, scenes, missions, stages);
  }
}
