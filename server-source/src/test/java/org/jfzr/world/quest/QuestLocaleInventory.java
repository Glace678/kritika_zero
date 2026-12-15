/*
 * 【模块职责】统计各源键值覆盖，区分空槽、未映射键、韩文残留与可疑符号，禁止输出素材正文。
 * 【上游入口与下游输出】QuestLocaleRegression 传入只读根与解码表；输出分母、去重键计数及触发复查项。
 * 【线程模型与不变量】单线程分源累积，三张 SDB 与 XML 不跨源相加；问号或方框不能证明实际缺字。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增可见字段时同步核实 XML type 和二进制布局，再复核准确分母。
 */
package org.jfzr.world.quest;

import static org.jfzr.world.quest.QuestCorpusRegression.require;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Locale;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRulesDao.Value;
import org.jfzr.world.quest.QuestCinematics.Line;

final class QuestLocaleInventory {
  private final Set<String> seen = new HashSet<>();
  private final Set<String> absent = new HashSet<>();
  private int fields;
  private int empty;
  private int unresolved;
  private int translatedHangul;
  private long hangulPoints;
  private int rawHangul;
  private int replacement;
  private int squares;
  private int question;
  private int placeholders;
  private int blank;

  private QuestLocaleInventory() {}

  static void verify(Path root, QuestReferenceIndex.Snapshot source, Map<String, List<Line>> xml,
      Map<String, List<Line>> binary, Connection reference) throws Exception {
    dictionary(reference);
    var catalog = QuestXmlCorpus.read(root);
    var all = new QuestLocaleInventory();
    for (var file : catalog.sources()) {
      var document = QuestRulesDao.document(root.resolve(file.path()));
      all.visit(QuestRulesDao.read(document.getDocumentElement()));
    }
    all.check("allQuestXml", 39417, 33, 107, 60);
    var enabled = new QuestLocaleInventory();
    for (var definition : catalog.enabled().values()) {
      enabled.visit(definition.rule().root());
    }
    enabled.check("enabledQuestXml", 24033, 32, 44, 34);
    require(enabled.translatedHangul == 2 && enabled.hangulPoints == 14, "Localized Hangul");
    require(enabled.rawHangul == 2, "Literal Hangul in quest keys");
    var quests = new QuestLocaleInventory();
    var shared = new QuestLocaleInventory();
    var separate = new QuestLocaleInventory();
    source.binaryQuests().forEach((id, quest) -> {
      quests.addQuest(quest);
      var subset = source.enabled().contains(id) ? shared : separate;
      subset.addQuest(quest);
    });
    quests.check("questListSdb", 5482, 425, 781, 781);
    shared.check("questListShared", 4530, 346, 4, 4);
    separate.check("questListBinaryOnly", 952, 79, 777, 777);
    dialogs("dialogXml", xml);
    dialogs("dialogSdb", binary);
    var extraDialog = new QuestLocaleInventory();
    for (String id : source.dialogDifferences().onlySdb()) {
      binary.get(id).forEach(extraDialog::addLine);
    }
    extraDialog.check("dialogBinaryOnly", 2, 0, 2, 2);
    missions("missionXml", QuestSubMissions.xml(root));
    missions("missionSdb", source.missions());
  }

  private static void dictionary(Connection reference) throws SQLException {
    var dictionary = new QuestLocaleInventory();
    String sql = "SELECT key,zh FROM locale_text";
    try (var statement = reference.createStatement(); var rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        String key = rows.getString(1);
        String actual = Locale.zh(key);
        require(actual != null && actual.equals(rows.getString(2)), "Dictionary != static seed");
        dictionary.add(key);
      }
    }
    dictionary.check("fontZhHans", 292721, 0, 0, 0);
    require(dictionary.seen.size() == Locale.size(), "Missing dictionary entries");
    require(dictionary.translatedHangul == 12 && dictionary.hangulPoints == 102, "Dictionary Hangul");
  }

  private void addQuest(QuestSdbRules.Entry row) {
    var header = row.header();
    add(header.title());
    add(header.subtitle());
    add(header.beginDescription());
    add(header.endDescription());
    header.begin().forEach(this::add);
    header.end().forEach(this::add);
    add(row.body().completion().forceDescription());
  }

  private void addLine(Line line) {
    add(line.teller());
    add(line.text());
    for (var variant : line.variants()) {
      add(variant.teller());
      add(variant.text());
    }
  }

  private static void dialogs(String name, Map<String, List<Line>> scripts) {
    var counts = new QuestLocaleInventory();
    for (var script : scripts.values()) {
      script.forEach(counts::addLine);
    }
    if (name.equals("dialogXml")) {
      counts.check(name, 22448, 15279, 0, 0);
    } else {
      counts.check(name, 22450, 15273, 2, 2);
    }
  }

  private static void missions(String name, Map<String, QuestSubMissions.Mission> missions) {
    var counts = new QuestLocaleInventory();
    missions.values().forEach(mission -> counts.add(mission.description()));
    counts.check(name, 301, 0, 8, 8);
  }

  private void visit(Value node) {
    if ("locale".equals(node.type())) {
      add(node.text());
    }
    node.children().forEach(this::visit);
  }

  private void add(String key) {
    fields++;
    if (key.isEmpty()) {
      empty++;
      return;
    }
    String translated = Locale.zh(key);
    if (translated == null) {
      unresolved++;
      absent.add(key);
    }
    if (!seen.add(key)) {
      return;
    }
    if (hangul(key) != 0) {
      rawHangul++;
    }
    if (translated != null) {
      inspect(translated);
    }
  }

  private static long hangul(String value) {
    return value.codePoints().filter(code -> code >= 0xAC00 && code <= 0xD7A3).count();
  }

  private void inspect(String translated) {
    long points = hangul(translated);
    if (points > 0) {
      translatedHangul++;
      hangulPoints += points;
    }
    if (translated.indexOf(0xFFFD) >= 0) {
      replacement++;
    }
    if (translated.indexOf(0x25A1) >= 0) {
      squares++;
    }
    if (translated.contains("???")) {
      question++;
    }
    if (translated.contains("UI_STRING_KEY_")) {
      placeholders++;
    }
    if (translated.isBlank()) {
      blank++;
    }
  }

  private void print(String name) {
    System.out.printf("localeSource=%s fields=%d empty=%d hits=%d unresolved=%d unique=%d uniqueUnmapped=%d",
        name, fields, empty, fields - empty - unresolved, unresolved, seen.size(), absent.size());
    System.out.printf(" rawHangulKeys=%d translatedHangulKeys=%d hangulPoints=%d replacement=%d",
        rawHangul, translatedHangul, hangulPoints, replacement);
    System.out.printf(" squareReview=%d tripleQuestionReview=%d placeholders=%d blankTranslation=%d%n",
        squares, question, placeholders, blank);
  }

  private void check(String name, int expected, int blanks, int missing, int uniqueMissing) {
    print(name);
    require(fields == expected && empty == blanks, "Locale field count changed " + name);
    require(unresolved == missing && absent.size() == uniqueMissing, "Locale key inventory changed " + name);
  }
}
