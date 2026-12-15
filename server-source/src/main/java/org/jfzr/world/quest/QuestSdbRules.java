/*
 * 【模块职责】核对 QuestList.db 的任务头、前置分支、完整结构与零填充，区分已知布局和未证语义。
 * 【上游入口与下游输出】离线目录核验器读 QuestList.Hash/SerializedBinary，与启用 XML 的同名规则交叉比对。
 * 【线程模型与不变量】只读；跨版本差异不覆盖 XML，不把仅二进制出现的 ID 自动接入主线。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更布局后运行 QuestSdbRegression；无结构证据不得跳过未知字段。
 */
package org.jfzr.world.quest;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public final class QuestSdbRules {
  public record Header(
      List<String> stages, String title, String subtitle, String category, String expandedCategory,
      int level, String beginDescription, String endDescription, List<String> begin, List<String> end,
      List<String> continuous, String acceptNpc, String completeNpc) {}

  public record Acceptance(
      String notice, int repeatCount, List<String> classes, float minimum, float maximum,
      String awakening, String secondFlag, List<String> exclusive, boolean exclusiveFlag,
      List<String> preceding, List<String> alternatives) {}

  public record Entry(Header header, Acceptance acceptance, QuestSdbBody body, int fields, int padding) {}

  private QuestSdbRules() {}

  public static Map<String, Entry> read(Path directory) throws Exception {
    return QuestSdbReader.read(directory, QuestSdbReader.Table.QuestList, QuestSdbRules::entry);
  }

  static Entry entry(QuestSdbReader reader) {
    var header = new Header(reader.array(reader::text), reader.text(), reader.text(),
        reader.text(), reader.text(), reader.integer(), reader.text(), reader.text(),
        reader.array(reader::text), reader.array(reader::text), reader.array(reader::text),
        reader.text(), reader.text());
    var acceptance = acceptance(reader);
    var body = QuestSdbBody.read(reader);
    int fields = reader.position();
    int padding = reader.remaining();
    reader.endWithPadding();
    return new Entry(header, acceptance, body, fields, padding);
  }

  private static Acceptance acceptance(QuestSdbReader reader) {
    // These reserved values were invariant across this corpus; no semantics inferred from them.
    reader.expect(1);
    requireByte(reader, 0);
    requireByte(reader, 0);
    String notice = reader.text();
    int repetitions = reader.integer();
    requireByte(reader, 0);
    requireByte(reader, 0);
    reader.expect(127);
    requireByte(reader, 0);
    var classes = reader.array(reader::text);
    float minimum = reader.decimal();
    float maximum = reader.decimal();
    reader.expect(0);
    reader.expect(-1);
    reader.expect(-1);
    String awakening = reader.text();
    String second = reader.text();
    reader.expect(0);
    reader.expect(0);
    reader.expect(0);
    reader.expect(0);
    reader.expect(1);
    requireByte(reader, 0);
    var exclusive = reader.array(reader::text);
    int flag = reader.unsignedByte();
    var preceding = reader.array(reader::text);
    var alternatives = reader.array(reader::text);
    if (flag > 1 || !reader.text().equals("NONE") || !reader.text().equals("AND")
        || !reader.text().equals("AND")) {
      throw new IllegalArgumentException("Unrecognized QuestList gate layout");
    }
    return new Acceptance(notice, repetitions, classes, minimum, maximum, awakening, second,
        exclusive, flag == 1, preceding, alternatives);
  }

  private static void requireByte(QuestSdbReader reader, int expected) {
    if (reader.unsignedByte() != expected) {
      throw new IllegalArgumentException("Unrecognized QuestList reserved byte");
    }
  }

  public static Map<String, Integer> differences(Map<String, Entry> source, UniversalQuestUniverse graph) {
    var counts = new TreeMap<String, Integer>();
    for (var entry : source.entrySet()) {
      var node = graph.nodes().get(entry.getKey());
      if (node == null) {
        counts.merge("binaryOnly", 1, Integer::sum);
        continue;
      }
      counts.merge("shared", 1, Integer::sum);
      compareHeader(entry.getValue().header(), node, counts);
      compareBody(entry.getValue().body(), node, counts);
      var accept = node.rule().accept();
      var prefix = entry.getValue().acceptance();
      count(counts, "acceptanceLevel", prefix.minimum() != node.minimum() || prefix.maximum() != node.maximum());
      count(counts, "classes", !prefix.classes().equals(accept.child("Classes").strings()));
      count(counts, "exclusive", !prefix.exclusive().equals(accept.child("InacceptableQuests").strings()));
      count(counts, "preceding", !prefix.preceding().equals(accept.child("PrecedingQuests").strings()));
      var alternatives = accept.child("PrecedingQuestsTypeOr").strings();
      count(counts, "alternatives", !prefix.alternatives().equals(alternatives));
    }
    return Map.copyOf(counts);
  }

  private static void compareHeader(Header header, UniversalQuestUniverse.Node node, Map<String, Integer> counts) {
    var root = node.rule().root();
    count(counts, "stages", !header.stages().equals(root.child("StageIds").strings()));
    count(counts, "category", !header.category().equals(node.rule().category()));
    count(counts, "level", header.level() != node.rule().level());
    count(counts, "title", !header.title().equals(root.value("MainTitle")));
    count(counts, "subtitle", !header.subtitle().equals(root.value("SubTitle")));
    count(counts, "beginDescription", !header.beginDescription().equals(root.value("BeginDesc")));
    count(counts, "endDescription", !header.endDescription().equals(root.value("EndDesc")));
    count(counts, "begin", !header.begin().equals(root.child("BeginDialog").child("Lines").strings()));
    count(counts, "end", !header.end().equals(root.child("EndDialog").child("Lines").strings()));
    count(counts, "acceptNpc", !header.acceptNpc().equals(root.value("AcceptNpc")));
    count(counts, "completeNpc", !header.completeNpc().equals(root.value("CompleteNpc")));
    count(counts, "continuous", !header.continuous().equals(root.child("ContinuousQuestList").strings()));
  }

  private static void compareBody(QuestSdbBody body, UniversalQuestUniverse.Node node,
      Map<String, Integer> counts) {
    var condition = node.rule().complete();
    var original = body.completion();
    count(counts, "difficulty", !original.difficulty().equals(condition.value("MinimumDifficulty")));
    count(counts, "completionClasses", !original.classes().equals(condition.child("Classes").strings()));
    var items = new TreeMap<String, Long>();
    for (var item : original.items()) {
      items.merge(item.id(), Integer.toUnsignedLong(item.amount()), Long::sum);
    }
    count(counts, "collection", !items.equals(node.items()));
    var npcs = condition.child("NpcConditions").children().stream()
        .map(entry -> new QuestSdbBody.Target(entry.value("Type"), entry.value("Key"),
            Math.toIntExact(entry.number("Value", 0)))).toList();
    var expected = original.npcs().stream().map(QuestSdbBody.NpcGoal::target).toList();
    count(counts, "npcGoals", !npcs.equals(expected));
    var reward = node.rule().root().child("CompleteReward");
    count(counts, "classChange", !reward.value("ChangeClass").equals(body.submission().changeClass()));
    count(counts, "titleReward", !reward.value("Title").equals(body.submission().title()));
    var cinematic = node.rule().root().child("CinematicDialogInfo");
    count(counts, "acceptScene", !cinematic.value("OnQuestAccepted").equals(body.scenes().accept()));
    count(counts, "completeScene", !cinematic.value("OnQuestCompleted").equals(body.scenes().complete()));
  }

  private static void count(Map<String, Integer> counts, String key, boolean different) {
    if (different) {
      counts.merge(key, 1, Integer::sum);
    }
  }
}
