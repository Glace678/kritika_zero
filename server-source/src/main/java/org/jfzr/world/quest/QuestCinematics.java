/*
 * 【模块职责】解开每段电影对白、职业台词、头像、声音、时长与气泡；保留 XML 和 SDB 不一致的脚本。
 * 【上游入口与下游输出】读 CinematicDialogInfo.xml/.db，为 QuestSceneIndex 提供按 ID 匹配的只读脚本。
 * 【线程模型与不变量】离线线程构建；原始本地化键不等于译文，字段存在不等于资源可播放。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更布局后跑 QuestSdbRegression，逐条检查变体和零填充。
 */
package org.jfzr.world.quest;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRulesDao.Value;

public final class QuestCinematics {
  public record Variant(String classId, String text, String teller, String sound, String portrait,
      String bubble, String animation) {}

  public record Line(String teller, int position, String text, List<Variant> variants, String portrait,
      String sound, float seconds, List<Integer> removals, String bubble, String animation) {
    public Line {
      variants = List.copyOf(variants);
      removals = List.copyOf(removals);
      if (!Float.isFinite(seconds) || seconds < 0) {
        throw new IllegalArgumentException("Invalid cinematic duration");
      }
    }
  }

  public record Difference(Set<String> onlyXml, Set<String> onlySdb, Set<String> divergent,
      int changedLines, int changedVariants) {
    public Difference {
      onlyXml = Set.copyOf(onlyXml);
      onlySdb = Set.copyOf(onlySdb);
      divergent = Set.copyOf(divergent);
    }
  }

  private QuestCinematics() {}

  public static Map<String, List<Line>> binary(Path directory) throws Exception {
    return QuestSdbReader.read(directory, QuestSdbReader.Table.CinematicDialogInfo, QuestCinematics::script);
  }

  static List<Line> script(QuestSdbReader reader) {
    List<Line> lines = reader.array(() -> new Line(reader.text(), reader.integer(), reader.text(),
        reader.array(() -> variant(reader)), reader.text(), reader.text(), reader.decimal(),
        reader.array(reader::integer), reader.text(), reader.text()));
    reader.endWithPadding();
    return lines;
  }

  private static Variant variant(QuestSdbReader reader) {
    return new Variant(reader.text(), reader.text(), reader.text(), reader.text(), reader.text(),
        reader.text(), reader.text());
  }

  public static Map<String, List<Line>> xml(Path root) throws Exception {
    var document = QuestRulesDao.document(root.resolve("CinematicDialogInfo.xml"));
    var container = QuestRulesDao.read(document.getDocumentElement()).child("CinematicDialogInfos");
    var result = new LinkedHashMap<String, List<Line>>();
    for (Value row : container.children()) {
      String id = row.value("Id");
      var script = new ArrayList<Line>();
      for (Value line : row.child("Dialogs").children()) {
        script.add(xmlLine(line));
      }
      if (id.isBlank() || result.putIfAbsent(id, List.copyOf(script)) != null) {
        throw new IllegalArgumentException("Invalid cinematic ID: " + id);
      }
    }
    return Map.copyOf(result);
  }

  private static Line xmlLine(Value row) {
    var variants = new ArrayList<Variant>();
    for (Value variant : row.child("TextForClass").children()) {
      variants.add(new Variant(variant.value("ClassId"), variant.value("Text"), variant.value("TellerName"),
          variant.value("SoundPath"), variant.value("PortraitImagePath"), bubble(variant), animation(variant)));
    }
    var remove = row.child("RemoveDialogs").strings().stream().map(Integer::parseInt).toList();
    String duration = row.value("Duration");
    float seconds = duration.isBlank() ? 0 : Float.parseFloat(duration);
    return new Line(row.value("TellerName"), Math.toIntExact(row.number("Position", 0)), row.value("Text"),
        variants, row.value("PortraitImagePath"), row.value("SoundPath"), seconds, remove,
        bubble(row), animation(row));
  }

  // Compare the same fields as the binary default expansion. Do not normalize non-empty enum values.
  private static String bubble(Value row) {
    String value = row.value("DialogBubbleType");
    return value.isBlank() ? "NORMAL" : value;
  }

  private static String animation(Value row) {
    String value = row.value("DialogBubbleAnimationType");
    return value.isBlank() ? "DEFAULT" : value;
  }

  public static Difference compare(Map<String, List<Line>> xml, Map<String, List<Line>> binary) {
    var onlyXml = new TreeSet<>(xml.keySet());
    onlyXml.removeAll(binary.keySet());
    var onlySdb = new TreeSet<>(binary.keySet());
    onlySdb.removeAll(xml.keySet());
    var divergent = new TreeSet<String>();
    int changedLines = 0;
    int changedVariants = 0;
    for (String id : xml.keySet()) {
      var source = xml.get(id);
      var stored = binary.get(id);
      if (stored == null || source.equals(stored)) {
        continue;
      }
      divergent.add(id);
      changedLines += differentPositions(source, stored);
      for (int index = 0; index < Math.min(source.size(), stored.size()); index++) {
        changedVariants += differentPositions(source.get(index).variants(), stored.get(index).variants());
      }
    }
    return new Difference(onlyXml, onlySdb, divergent, changedLines, changedVariants);
  }

  private static int differentPositions(List<?> source, List<?> stored) {
    int count = Math.abs(source.size() - stored.size());
    for (int index = 0; index < Math.min(source.size(), stored.size()); index++) {
      if (!source.get(index).equals(stored.get(index))) {
        count++;
      }
    }
    return count;
  }
}
