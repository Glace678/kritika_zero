// 【模块职责】流式读取原始关卡/任务执照 XML，将拥有者的规范字段写进现有 SQLite 事务。
// 【上游入口与下游输出】StageLicenseRulesImporter 校验源文件和摘要后调用；输出默认/难度/任务执照表。
// 【线程模型与不变量】不自行提交；保留字段校验、管理员覆盖及原有来源顺序。
// 【安全修改指南】更改解析规则须同时核对真实文件、表行和异常回滚。
package org.jfzr.data;

import java.io.InputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Objects;
import java.util.ArrayList;
import java.util.List;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.jfzr.data.StageLicenseRulesImporter.Source;
import org.jfzr.data.StageLicenseRulesImporter.Input;

final class StageLicenseDocument {
  private final XMLInputFactory xml = readerFactory();
  private final RowBatch rules;
  private final RowBatch rewards;
  private final RowBatch defaults;

  private StageLicenseDocument(RowBatch rules, RowBatch rewards, RowBatch defaults) {
    this.rules = rules;
    this.rewards = rewards;
    this.defaults = defaults;
  }

  private static XMLInputFactory readerFactory() {
    var factory = XMLInputFactory.newFactory();
    factory.setProperty("javax.xml.stream.supportDTD", false);
    factory.setProperty("javax.xml.stream.isSupportingExternalEntities", false);
    factory.setXMLResolver((publicId, systemId, baseUri, importFileKey) -> {
      throw new XMLStreamException("External XML references are forbidden");
    });
    return factory;
  }

  static void importAll(Connection connection, List<Input> changed) throws Exception {
    try (var insertRules = connection.prepareStatement("""
            INSERT OR IGNORE INTO stage_difficulty_rule(stage_id,difficulty,rule_value,source)
            VALUES(?,?,?,?)
            """);
        var readRules = connection.prepareStatement("""
            SELECT stage_id,difficulty,rule_value,source FROM stage_difficulty_rule
            WHERE stage_id=? AND difficulty=?
            """);
        var insertRewards = connection.prepareStatement("""
            INSERT OR IGNORE INTO quest_stage_license_reward(quest_id,event,stage_id,difficulty,source)
            VALUES(?,?,?,?,?)
            """);
        var readRewards = connection.prepareStatement("""
            SELECT quest_id,event,stage_id,difficulty,source FROM quest_stage_license_reward
            WHERE quest_id=? AND event=? AND stage_id=? AND difficulty=?
            """);
        var insertDefaults = connection.prepareStatement("""
            INSERT OR IGNORE INTO stage_default_license(class_code,stage_id,difficulty,source)
            VALUES(?,?,?,?)
            """);
        var readDefaults = connection.prepareStatement("""
            SELECT class_code,stage_id,difficulty,source FROM stage_default_license
            WHERE class_code=? AND stage_id=? AND difficulty=?
            """);
        var updateStamp = connection.prepareStatement("""
            INSERT INTO gameplay_import_state(source,stamp) VALUES(?,?)
            ON CONFLICT(source) DO UPDATE SET stamp=excluded.stamp
            """);
        var checkStamp = connection.prepareStatement(
            "SELECT stamp FROM gameplay_import_state WHERE source=?")) {
      var parser = new StageLicenseDocument(new RowBatch(insertRules, readRules, 2),
          new RowBatch(insertRewards, readRewards, 4), new RowBatch(insertDefaults, readDefaults, 3));
      var stamps = new StageLicenseRulesImporter.StampReader();
      for (Input input : changed) {
        // A restore can replace the file after preflight. Persist only the bytes actually consumed.
        String actual = stamps.importFile(parser, input);
        StageLicenseRulesImporter.storeStamp(updateStamp, checkStamp, input, actual);
      }
    }
  }

  void importStream(InputStream input, Source source) throws Exception {
    XMLStreamReader reader = xml.createXMLStreamReader(input);
    try {
      parseLicenseDocument(reader, source, rules, rewards, defaults);
      rules.flush();
      rewards.flush();
      defaults.flush();
    } finally {
      reader.close();
    }
  }

  // Preserve the original batch order and administrator overrides. A zero update is
  // legitimate only if the authored key actually exists; new rows must match the write.
  private static final class RowBatch {
    private final PreparedStatement insert;
    private final PreparedStatement read;
    private final int keys;
    private final List<String[]> entries = new ArrayList<>();

    RowBatch(PreparedStatement insert, PreparedStatement read, int keys) {
      this.insert = insert;
      this.read = read;
      this.keys = keys;
    }

    void add(String... values) throws SQLException {
      for (int i = 0; i < values.length; i++) {
        insert.setString(i + 1, values[i]);
      }
      insert.addBatch();
      entries.add(values);
    }

    void flush() throws SQLException {
      if (entries.isEmpty()) {
        return;
      }
      int[] changed = insert.executeBatch();
      if (changed.length != entries.size()) {
        throw new SQLException("Incomplete static stage row batch");
      }
      for (int index = 0; index < changed.length; index++) {
        verify(entries.get(index), changed[index]);
      }
      insert.clearBatch();
      entries.clear();
    }

    private void verify(String[] values, int changed) throws SQLException {
      if (changed != 0 && changed != 1) {
        throw new SQLException("Unexpected static stage write count");
      }
      for (int i = 0; i < keys; i++) {
        read.setString(i + 1, values[i]);
      }
      try (var row = read.executeQuery()) {
        if (!row.next()) {
          throw new SQLException("Static stage rule was not persisted: " + values[0]);
        }
        if (changed == 1) {
          verifyNewRow(row, values);
        }
      }
    }

    private static void verifyNewRow(java.sql.ResultSet row, String[] values) throws SQLException {
      for (int i = 0; i < values.length; i++) {
        if (!Objects.equals(row.getString(i + 1), values[i])) {
          throw new SQLException("Static stage rule changed while writing: " + values[0]);
        }
      }
    }
  }

  private static void batchDefaultLicenses(
      Element element,
      Source source,
      RowBatch insertStageDefaultLicense)
      throws Exception {
    for (Element classPair : element.children) {
      if (!(isPair(classPair))) {
        continue;
      }

      String classCode =
          required(classPair.child("key"), "default license class").trim();
      if (classCode.isEmpty()) {
        throw new IllegalArgumentException("Empty default-license class");
      }

      Element licenseArray = classPair.child("value");
      if (licenseArray == null) {
        throw new IllegalArgumentException("Missing per-class default-license array");
      }

      readDefaults(licenseArray, classCode, source.relative, insertStageDefaultLicense);
    }
  }

  private static void readRecord(
      XMLStreamReader reader,
      Source source,
      boolean useDefaults,
      RowBatch records,
      RowBatch defaults)
      throws Exception {
    String recordId = null;
    var stageRules = new ArrayList<Rule>();
    var questRewards = new ArrayList<Reward>();
    int depth = 1;

    while (reader.hasNext() && depth > 0) {
      int xmlEvent = reader.next();
      forbidDtd(xmlEvent);
      if (xmlEvent == 2) {
        depth--;
        continue;
      }
      if (xmlEvent != 1 || ++depth != 2) {
        continue;
      }
      String localName = reader.getLocalName();
      if (localName.equals("Id")) {
        recordId = reader.getAttributeValue(null, "value");
      } else if (!useDefaults && localName.equals("DifficultyInfos")) {
        Element element = readElement(reader, 0);

        addStageDifficultyEntries(element, stageRules);

        depth--;
      } else if (useDefaults
          && (localName.equals("AcceptReward") || localName.equals("CompleteReward"))) {
        Element licenses = rewardLicenses(reader);
        if (licenses != null) {
          addQuestLicenseEntries(localName, licenses, questRewards);
        }

        depth--;
      }
    }

    if (depth != 0) {
      throw new XMLStreamException("Incomplete static record");
    }
    writeLicenseRecord(
        source, useDefaults, records, defaults, recordId, stageRules, questRewards);
  }

  // Other reward fields are not license rules, but still obey the same XML depth limit.
  // Only the first direct LicensesToGive field owns this quest's license pairs.
  private static Element rewardLicenses(XMLStreamReader reader) throws Exception {
    Element licenses = null;
    int depth = 0;
    while (reader.hasNext()) {
      int event = reader.next();
      forbidDtd(event);
      if (event == XMLStreamReader.START_ELEMENT) {
        depth++;
        if (depth > 32) {
          throw new XMLStreamException("Static license subtree is too deep");
        }
        if (depth == 1 && licenses == null && reader.getLocalName().equals("LicensesToGive")) {
          licenses = readElement(reader, depth);
          depth--;
        }
      } else if (event == XMLStreamReader.END_ELEMENT) {
        if (depth == 0) {
          return licenses;
        }
        depth--;
      }
    }
    throw new XMLStreamException("Incomplete static license subtree");
  }

  private static Element readElement(XMLStreamReader reader, int depth)
      throws Exception {
    if (depth > 32) {
      throw new XMLStreamException("Static license subtree is too deep");
    }
    String localName = reader.getLocalName();
    String xmlType = reader.getAttributeValue(null, "type");
    String xmlValue = reader.getAttributeValue(null, "value");
    var children = new ArrayList<Element>();

    while (reader.hasNext()) {
      int nextEvent = reader.next();
      forbidDtd(nextEvent);
      if (nextEvent == 1) {
        children.add(readElement(reader, depth + 1));
      } else if (nextEvent == 2) {
        return new Element(
            localName, xmlType, xmlValue, children);
      }
    }

    throw new XMLStreamException("Incomplete static license subtree");
  }

  private static void readDefaults(
      Element element,
      String classCode,
      String sourceFile,
      RowBatch statement)
      throws Exception {
    for (Element licenseEntry : element.children) {
      Element stageElement = licenseEntry.child("StageId");
      Element difficultyElement = licenseEntry.child("Difficulty");
      if (stageElement != null && difficultyElement != null) {
        String defaultStage = required(stageElement, "default stage").trim();
        String difficulty = required(difficultyElement, "default difficulty").trim();
        if (!defaultStage.isEmpty() && !difficulty.isEmpty()) {
          statement.add(classCode, defaultStage, difficulty, sourceFile);
          continue;
        }

        throw new IllegalArgumentException("Empty default-license value");
      }

      throw new IllegalArgumentException("Malformed default-license item");
    }
  }

  private static boolean isPair(Element element) {
    return element.name.equals("item") && "pair".equals(element.type);
  }

  private static String required(Element element, String fieldLabel) {
    if (element == null || element.value == null) {
      throw new IllegalArgumentException("Missing static " + fieldLabel);
    }
    return element.value;
  }

  private static void forbidDtd(int xmlEvent) throws XMLStreamException {
    if (xmlEvent == 11) {
      throw new XMLStreamException("DTD is forbidden in static license sources");
    }
  }

  private record Element(
      String name, String type, String value, List<Element> children) {
    Element child(String childName) {
      for (Element element : this.children) {
        if (element.name.equals(childName)) {
          return element;
        }
      }

      return null;
    }
  }

  private record Reward(String event, String stage, String difficulty) {}

  private record Rule(String difficulty, String raw) {}

  private static void parseLicenseDocument(
      XMLStreamReader reader,
      Source source,
      RowBatch insertStageDifficultyRule,
      RowBatch insertQuestStageLicenseReward,
      RowBatch insertStageDefaultLicense)
      throws Exception {
    while (reader.hasNext()) {
      int eventType = reader.next();
      forbidDtd(eventType);
      if (!(eventType == 1)) {
        continue;
      }

      String attributeValue = reader.getAttributeValue(null, "type");
      if (attributeValue != null && attributeValue.endsWith("::StageInfo")) {
        readRecord(
            reader, source, false, insertStageDifficultyRule, insertQuestStageLicenseReward);
      } else if (attributeValue != null && attributeValue.endsWith("::Quest")) {
        readRecord(
            reader, source, true, insertStageDifficultyRule, insertQuestStageLicenseReward);
      } else if (source.general && reader.getLocalName().equals("DefaultLicenses")) {
        readDefaults(readElement(reader, 0), "", source.relative, insertStageDefaultLicense);
      } else if (source.general && reader.getLocalName().equals("DefaultLicensesByClass")) {
        Element element = readElement(reader, 0);

        batchDefaultLicenses(element, source, insertStageDefaultLicense);
      }
    }
  }

  private static void addStageDifficultyEntries(
      Element element, List<Rule> entries) {
    for (Element currentElement : element.children) {
      if (isPair(currentElement)) {
        entries.add(
            new Rule(
                required(currentElement.child("key"), "difficulty").trim(),
                required(currentElement.child("value"), "difficulty rule")));
      }
    }
  }

  private static void addQuestLicenseEntries(
      String rewardTag, Element licenses, List<Reward> questRewards) {
    for (Element licensePair : licenses.children) {
      if (isPair(licensePair)) {
        questRewards.add(
            new Reward(
                rewardTag.equals("AcceptReward") ? "ACCEPT" : "COMPLETE",
                required(licensePair.child("key"), "reward stage").trim(),
                required(licensePair.child("value"), "reward difficulty").trim()));
      }
    }
  }

  private static void writeLicenseRecord(
      Source source,
      boolean useDefaults,
      RowBatch records,
      RowBatch defaults,
      String recordId,
      List<Rule> stageRules,
      List<Reward> questRewards)
      throws Exception {
    if (recordId == null || recordId.isBlank()) {
      return;
    }
    if (!useDefaults && source.stages.contains(recordId)) {
      for (Rule currentRule : stageRules) {
        if (currentRule.difficulty.isEmpty()) {
          throw new IllegalArgumentException("Empty stage difficulty for " + recordId);
        }

        records.add(recordId, currentRule.difficulty, currentRule.raw, source.relative);
      }
    }

    if (useDefaults && source.quests.contains(recordId)) {
      for (Reward currentReward : questRewards) {
        if (currentReward.stage.isEmpty() || currentReward.difficulty.isEmpty()) {
          throw new IllegalArgumentException("Empty quest license for " + recordId);
        }

        defaults.add(recordId, currentReward.event, currentReward.stage,
            currentReward.difficulty, source.relative);
      }
    }
  }
}
