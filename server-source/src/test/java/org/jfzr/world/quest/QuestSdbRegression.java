/*
 * 【模块职责】验证三份原始静态库的实际结构与差异，确保不可把缺失或冲突演出当作可播放。
 * 【上游入口与下游输出】命令行读取 Resource 与 Sdb 目录；输出核验计数、缺失引用和分歧，不写原始资源。
 * 【线程模型与不变量】单 JVM 离线；结构回编码不证明业务语义，支线和对白只作数据核验。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 python tools/zenith_quest_verify.py --help，检查原始数据摘要。
 */
package org.jfzr.world.quest;

import static org.jfzr.world.quest.QuestCorpusRegression.require;

import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jfzr.world.quest.QuestSceneIndex.Event;
import org.jfzr.world.quest.QuestSceneIndex.Status;
import org.jfzr.world.quest.QuestSceneIndex.When;

public final class QuestSdbRegression {
  private QuestSdbRegression() {}

  public static void main(String[] arguments) throws Exception {
    if (arguments.length != 2) {
      throw new IllegalArgumentException("Expected Resource and Sdb directories");
    }
    Path database = Path.of(arguments[0]).toRealPath().resolve("Common/Database");
    Path sdb = Path.of(arguments[1]).toRealPath();
    var before = hashes(database, sdb);
    var universe = UniversalQuestUniverse.from(QuestXmlCorpus.read(database));
    verifyReaders();
    verifyQuest(sdb, universe);
    verifyDialog(database, sdb, universe);
    verifyMissions(database, sdb);
    require(before.equals(hashes(database, sdb)), "resource modification");
    before.forEach((file, digest) -> System.out.printf("static=%s sha256=%s%n", file, digest));
    System.out.println("questSdbRegression=passed readOnly=true emittedPackets=0 issuedRewards=0");
  }

  private static Map<String, String> hashes(Path root, Path directory) throws Exception {
    var hashes = new TreeMap<String, String>();
    for (var table : QuestSdbReader.Table.values()) {
      String file = table.name() + ".db";
      hashes.put(file, QuestXmlCorpus.digest(directory.resolve(file)));
    }
    for (String source : List.of("QuestList", "CinematicDialogInfo", "SubMissionInfo", "SubMissionStageInfo")) {
      String file = source + ".xml";
      hashes.put(file, QuestXmlCorpus.digest(root.resolve(file)));
    }
    return hashes;
  }

  private static void verifyQuest(Path directory, UniversalQuestUniverse universe) throws Exception {
    var rules = QuestSdbRules.read(directory);
    var counts = QuestSdbRules.differences(rules, universe);
    int fields = rules.values().stream().mapToInt(QuestSdbRules.Entry::fields).sum();
    int padding = rules.values().stream().mapToInt(QuestSdbRules.Entry::padding).sum();
    var found = new TreeSet<>(universe.analysis().missing());
    found.retainAll(rules.keySet());
    System.out.printf("questStructureAndHash=%d fields=%d zeroPadding=%d differences=%s binaryOnlyParents=%s%n",
        rules.size(), fields, padding, new TreeMap<>(counts), found);
    require(rules.size() == 401 && counts.get("binaryOnly") == 79 && counts.get("shared") == 322,
        "QuestList identity coverage");
    require(counts.get("level") == 187 && counts.get("acceptanceLevel") == 200, "level policy mismatch");
    require(counts.get("preceding") == 38 && counts.get("alternatives") == 10, "prerequisite mismatch");
    require(found.equals(java.util.Set.of("RgEx_St03_001")), "missing reference classification");
    require(fields == 1173575 && padding == 444345, "body coverage");
    QuestSdbRoundTrip.compare(directory, rules);
    var fallback = rules.get("RgEx_St03_001").acceptance();
    require(fallback.preceding().equals(List.of("Information_031")), "unverified secondary chain");
    require(!universe.nodes().containsKey("Information_031"), "secondary chain is not XML enabled");
  }

  private static void verifyDialog(Path root, Path directory, UniversalQuestUniverse universe) throws Exception {
    var binary = QuestCinematics.binary(directory);
    var xml = QuestCinematics.xml(root);
    QuestSdbRoundTrip.compareScripts(directory, binary);
    var delta = QuestCinematics.compare(xml, binary);
    int lines = binary.values().stream().mapToInt(List::size).sum();
    int variants = binary.values().stream().flatMap(List::stream).mapToInt(row -> row.variants().size()).sum();
    System.out.printf("dialogXml=%d dialogSdb=%d lines=%d variants=%d onlySdb=%s divergent=%s",
        xml.size(), binary.size(), lines, variants, new TreeSet<>(delta.onlySdb()),
        new TreeSet<>(delta.divergent()));
    System.out.printf(" changedLines=%d changedVariants=%d%n", delta.changedLines(), delta.changedVariants());
    require(binary.size() == 537 && xml.size() == 536 && lines == 1481 && variants == 9744, "scripts");
    require(delta.onlyXml().isEmpty() && delta.onlySdb().size() == 1, "missing script table");
    require(delta.divergent().size() == 6 && delta.changedLines() == 9 && delta.changedVariants() == 10,
        "dialog variant mismatch inventory");
    var index = QuestSceneIndex.build(universe, xml, binary);
    verifyBindings(index);
  }

  private static void verifyBindings(QuestSceneIndex index) {
    var missing = new TreeSet<String>();
    var scripts = new TreeSet<String>();
    var kinds = new EnumMap<When, Integer>(When.class);
    var status = new EnumMap<Status, Integer>(Status.class);
    for (var link : index.links()) {
      scripts.add(link.scriptId());
      kinds.merge(link.event().when(), 1, Integer::sum);
      status.merge(link.status(), 1, Integer::sum);
      if (link.status() == Status.MISSING) {
        missing.add(link.scriptId());
      }
      boolean matched = link.status() == Status.MATCHED;
      require(!index.preview(link.event(), link.scriptId()).isEmpty() == matched, "unresolved script");
    }
    System.out.printf("links=%d uniqueScripts=%d kinds=%s status=%s missing=%s%n",
        index.links().size(), scripts.size(), kinds, status, missing);
    require(index.links().size() == 444 && scripts.size() == 322 && missing.size() == 15, "event links");
    require(status.get(Status.MISSING) == 23 && kinds.size() == 5, "unbound event count");
    var exact = new Event("Ep01Stage01_001", When.ENTER_SECTOR, "Ep01Stage02", "Sector03", "NORMAL", "");
    var wrong = new Event("Ep01Stage01_001", When.ENTER_SECTOR, "Ep01Stage02", "Sector03", "HELL", "");
    String id = "CD_Ep01Stage02_002";
    require(!index.preview(exact, id).isEmpty() && index.preview(wrong, id).isEmpty(), "difficulty");
    require(index.preview(exact, "CD_Ep01Stage02_003").isEmpty(), "wrong script matched");
    var npc = index.links().stream().map(QuestSceneIndex.Link::event)
        .filter(event -> event.when() == When.KILL_NPC).findFirst().orElseThrow();
    require(index.matches(new Event(npc.quest(), npc.when(), "", "", "", "unbound")).isEmpty(), "NPC");
  }

  private static void verifyMissions(Path database, Path directory) throws Exception {
    var xml = QuestSubMissions.xml(database);
    var binary = QuestSubMissions.binary(directory);
    QuestSdbRoundTrip.compareMissions(directory, binary);
    require(xml.size() == 301 && xml.equals(binary), "sub-mission data mismatch");
    var stages = QuestSubMissions.stages(database, binary);
    int fixed = 0;
    int random = 0;
    var ids = new TreeSet<String>();
    for (var stage : stages.values()) {
      for (var slot : stage.fixed()) {
        ids.addAll(slot.choices());
        fixed += slot.choices().size();
      }
      for (var slot : stage.random()) {
        ids.addAll(slot.choices());
        random += slot.choices().size();
      }
    }
    System.out.printf("subMissions=%d allFieldsEqual=true stages=%d fixed=%d random=%d uniqueBound=%d%n",
        xml.size(), stages.size(), fixed, random, ids.size());
    require(stages.size() == 19 && fixed + random == 970 && ids.size() == 198, "stage mission bindings");
  }

  private static void verifyReaders() {
    reject(() -> new QuestSdbReader(new byte[3]).integer());
    reject(() -> new QuestSdbReader(new byte[] {0, 0, 0, 0}).text());
    reject(() -> new QuestSdbReader(new byte[] {1, 0, 0, 0, 1, 0}).text());
    reject(() -> new QuestSdbReader(new byte[] {2, 0, 0, 0, 1, -40, 0, 0}).text());
    reject(() -> new QuestSdbReader(new byte[] {2, 0, 0, 0, 0, 0, 0, 0}).text());
    reject(() -> new QuestSdbReader(new byte[] {2, 0, 0, 0, 65, 0, 0, 0}).identity(66));
    reject(() -> new QuestSdbReader(new byte[] {-1, -1, -1, 127}).text());
    reject(() -> new QuestSdbReader(new byte[] {0, 0, -128, 127}).decimal());
    reject(() -> new QuestSdbReader(new byte[] {0, 0, 1}).endWithPadding());
    reject(() -> QuestCinematics.script(new QuestSdbReader(new byte[] {-1, -1, -1, 127})));
    reject(() -> QuestSubMissions.mission(new QuestSdbReader(new byte[5])));
    reject(() -> QuestSdbRules.entry(new QuestSdbReader(new byte[5])));
    System.out.println("readerRejections=12");
  }

  private static void reject(Runnable test) {
    try {
      test.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Invalid SDB row accepted");
  }
}
