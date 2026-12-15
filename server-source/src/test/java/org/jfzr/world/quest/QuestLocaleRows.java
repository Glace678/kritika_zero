/*
 * 【模块职责】把演出十二职业槽与种子库的父行、子行和扁平列一一核对，另核本地化后的中文列。
 * 【上游入口与下游输出】只读 Dialog、TextForClassInfo、Quest、SubMissionInfo；输出分源计数，不导出译文。
 * 【线程模型与不变量】单连接只读；按脚本 ID 和行序关联，不以已有两个职业的文字推断其他职业。
 * 【安全修改指南（供人类与轻量 AI 阅读）】SdbImporter 或 LocalizeImporter 变更后先核对显式字段及拼接规则。
 */
package org.jfzr.world.quest;

import static org.jfzr.world.quest.QuestCorpusRegression.require;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;
import org.jfzr.data.Locale;
import org.jfzr.world.quest.QuestCinematics.Line;

final class QuestLocaleRows {
  private static final String ASSOCIATIONS = """
      SELECT c.Id,CAST(d._ordinal AS INTEGER),d.Text,d.TellerName,
          w.ClassId,w.Text,w.TellerName,d.TextForClass_ClassId,d.TextForClass_Text,d.TextForClass_TellerName
      FROM CinematicDialogInfo c JOIN Dialog d ON c.row_id=d._parent_row_id
      LEFT JOIN TextForClassInfo w ON w._parent_row_id=d.row_id AND w._parent_table='Dialog'
          AND w.src_file='CinematicDialogInfo.xml'
      WHERE c.src_file='CinematicDialogInfo.xml' AND d.src_file=c.src_file
      """;

  private QuestLocaleRows() {}

  private record Position(String id, int ordinal) {}

  static void verify(Connection seed, Map<String, List<Line>> scripts) throws SQLException {
    var seen = new HashSet<Position>();
    int variantRows = 0;
    int extraText = 0;
    try (var statement = seed.createStatement(); var rows = statement.executeQuery(ASSOCIATIONS)) {
      while (rows.next()) {
        String script = rows.getString(1);
        int ordinal = rows.getInt(2);
        require(seen.add(new Position(script, ordinal)), "Duplicate cinematic association");
        var line = scripts.get(script).get(ordinal);
        require(line.text().equals(key(rows, 3)) && line.teller().equals(key(rows, 4)), "Dialog base row");
        if (line.variants().isEmpty()) {
          require(key(rows, 5).isEmpty() && key(rows, 8).isEmpty(), "Nonexistent variant");
          continue;
        }
        variantRows++;
        require(line.variants().size() == 12, "Expected twelve XML variants");
        compareSlot(rows, line, 0, 5, "WARRIOR");
        compareSlot(rows, line, 1, 8, "THIEF");
        for (var variant : line.variants().subList(2, 12)) {
          if (!variant.text().isEmpty()) {
            require(Locale.zh(variant.text()) != null, "Untranslated additional slot");
            extraText++;
          }
        }
      }
    }
    require(seen.size() == 1480 && variantRows == 812 && extraText == 4469, "Variant coverage");
    System.out.printf("localeRows=%d variantRows=%d typedSlots=%d flattenedSlots=%d absentSlots=%d",
        seen.size(), variantRows, variantRows, variantRows, variantRows * 10);
    System.out.printf(" absentNonemptyText=%d absentEmptyText=%d%n", extraText, variantRows * 10 - extraText);
    columns(seed);
  }

  private static String key(ResultSet rows, int index) throws SQLException {
    return Objects.toString(rows.getString(index), "");
  }

  private static void compareSlot(ResultSet rows, Line line, int slot, int first, String profession)
      throws SQLException {
    var variant = line.variants().get(slot);
    require(variant.classId().equals(profession) && profession.equals(key(rows, first)), "Slot class");
    require(variant.text().equals(key(rows, first + 1)), "Slot text");
    require(variant.teller().equals(key(rows, first + 2)), "Slot speaker");
  }

  private static void columns(Connection seed) throws SQLException {
    columns(seed, "Quest", List.of("MainTitle", "SubTitle", "BeginDesc", "EndDesc", "ForceConditionDesc",
        "BeginDialog_Lines", "EndDialog_Lines", "Name", "Desc"));
    columns(seed, "SubMissionInfo", List.of("Desc"));
    columns(seed, "Dialog", List.of("Text", "TellerName", "TextForClass_Text", "TextForClass_TellerName"));
    columns(seed, "TextForClassInfo", List.of("Text", "TellerName"));
  }

  private static void columns(Connection seed, String table, List<String> names) throws SQLException {
    int nonempty = 0;
    int bound = 0;
    int multi = 0;
    String filter = table.equals("TextForClassInfo") ? " WHERE src_file='CinematicDialogInfo.xml'" : "";
    for (var name : names) {
      String sql = "SELECT " + name + "," + name + "_cn FROM " + table + filter;
      try (var statement = seed.createStatement(); var rows = statement.executeQuery(sql)) {
        while (rows.next()) {
          String key = key(rows, 1);
          String value = resolve(key);
          require(Objects.equals(value, rows.getString(2)), "Localized column mismatch " + table + "." + name);
          nonempty += key.isEmpty() ? 0 : 1;
          bound += value == null ? 0 : 1;
          multi += key.indexOf('|') >= 0 ? 1 : 0;
        }
      }
    }
    System.out.printf("localeTable=%s columns=%d nonempty=%d bound=%d unresolved=%d piped=%d mismatched=0%n",
        table, names.size(), nonempty, bound, nonempty - bound, multi);
  }

  private static String resolve(String key) {
    String direct = Locale.zh(key);
    if (direct != null || key.indexOf('|') < 0) {
      return direct;
    }
    var translated = new StringJoiner("|");
    for (String item : key.split("\\|", -1)) {
      String word = item.isEmpty() ? "" : Locale.zh(item);
      if (word == null) {
        return null;
      }
      translated.add(word);
    }
    return translated.toString();
  }
}
