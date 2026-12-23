// 【模块职责】流式读取原始关卡/任务执照 XML，将拥有者的规范字段写进现有 SQLite 事务。
// 【上游入口与下游输出】StageLicenseRulesImporter 校验源文件和摘要后调用；输出默认/难度/任务执照表。
// 【线程模型与不变量】不自行提交；保留字段校验、管理员覆盖及原有来源顺序。
// 【安全修改指南】更改解析规则须同时核对真实文件、表行和异常回滚。
package org.jfzr.data;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.jfzr.data.StageLicenseRulesImporter.Source;

final class StageLicenseDocument {
  private StageLicenseDocument() {}

  static void importFile(
      Connection connection, Path sourcePath, Source source)
      throws Exception {
    XMLInputFactory xmlInputFactory = XMLInputFactory.newFactory();
    xmlInputFactory.setProperty("javax.xml.stream.supportDTD", false);
    xmlInputFactory.setProperty("javax.xml.stream.isSupportingExternalEntities", false);
    xmlInputFactory.setXMLResolver(
        (publicId, systemId, baseUri, importFileKey) -> {
          throw new XMLStreamException("External XML references are forbidden");
        });

    try (InputStream input = Files.newInputStream(sourcePath);
        PreparedStatement insertStageDifficultyRule =
            connection.prepareStatement(
                "INSERT OR IGNORE INTO stage_difficulty_rule(stage_id,difficulty,rule_value,source)"
                    + " VALUES(?,?,?,?)");
        PreparedStatement insertQuestStageLicenseReward =
            connection.prepareStatement(
                "INSERT OR IGNORE INTO"
                    + " quest_stage_license_reward(quest_id,event,stage_id,difficulty,source)"
                    + " VALUES(?,?,?,?,?)");
        PreparedStatement insertStageDefaultLicense =
            connection.prepareStatement(
                "INSERT OR IGNORE INTO stage_default_license(class_code,stage_id,difficulty,source)"
                    + " VALUES(?,?,?,?)"); ) {
      XMLStreamReader reader = xmlInputFactory.createXMLStreamReader(input);

      try {
        parseLicenseDocument(
            reader,
            source,
            insertStageDifficultyRule,
            insertQuestStageLicenseReward,
            insertStageDefaultLicense);

        insertStageDifficultyRule.executeBatch();
        insertQuestStageLicenseReward.executeBatch();
        insertStageDefaultLicense.executeBatch();
      } finally {
        reader.close();
      }
    }
  }

  private static void batchDefaultLicenses(
      Element element,
      Source source,
      PreparedStatement insertStageDefaultLicense)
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
      PreparedStatement records,
      PreparedStatement defaults)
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
        Element rewardElement = readElement(reader, 0);
        Element licenses = rewardElement.child("LicensesToGive");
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

  private static Element readElement(XMLStreamReader reader, int depth)
      throws Exception {
    if (depth > 32) {
      throw new XMLStreamException("Static license subtree is too deep");
    } else {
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
  }

  private static void readDefaults(
      Element element,
      String classCode,
      String sourceFile,
      PreparedStatement statement)
      throws Exception {
    for (Element licenseEntry : element.children) {
      Element stageElement = licenseEntry.child("StageId");
      Element difficultyElement = licenseEntry.child("Difficulty");
      if (stageElement != null && difficultyElement != null) {
        String defaultStage = required(stageElement, "default stage").trim();
        String difficulty = required(difficultyElement, "default difficulty").trim();
        if (!defaultStage.isEmpty() && !difficulty.isEmpty()) {
          statement.setString(1, classCode);
          statement.setString(2, defaultStage);
          statement.setString(3, difficulty);
          statement.setString(4, sourceFile);
          statement.addBatch();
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
    if (element != null && element.value != null) {
      return element.value;
    } else {
      throw new IllegalArgumentException("Missing static " + fieldLabel);
    }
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
      PreparedStatement insertStageDifficultyRule,
      PreparedStatement insertQuestStageLicenseReward,
      PreparedStatement insertStageDefaultLicense)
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
      PreparedStatement records,
      PreparedStatement defaults,
      String recordId,
      List<Rule> stageRules,
      List<Reward> questRewards)
      throws Exception {
    if (recordId != null && !recordId.isBlank()) {
      if (!useDefaults && source.stages.contains(recordId)) {
        for (Rule currentRule : stageRules) {
          if (currentRule.difficulty.isEmpty()) {
            throw new IllegalArgumentException("Empty stage difficulty for " + recordId);
          }

          records.setString(1, recordId);
          records.setString(2, currentRule.difficulty);
          records.setString(3, currentRule.raw);
          records.setString(4, source.relative);
          records.addBatch();
        }
      }

      if (useDefaults && source.quests.contains(recordId)) {
        for (Reward currentReward : questRewards) {
          if (currentReward.stage.isEmpty() || currentReward.difficulty.isEmpty()) {
            throw new IllegalArgumentException("Empty quest license for " + recordId);
          }

          defaults.setString(1, recordId);
          defaults.setString(2, currentReward.event);
          defaults.setString(3, currentReward.stage);
          defaults.setString(4, currentReward.difficulty);
          defaults.setString(5, source.relative);
          defaults.addBatch();
        }
      }
    }
  }
}
