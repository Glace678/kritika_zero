/*
 * 【模块职责】按原始表流式导入默认副本执照、难度和任务执照奖励规则。
 * 【上游入口与下游输出】GameplayMigration 从静态源索引挑选 Stage 与 Quest 所属 XML，写 stage_default_license 等表。
 * 【线程模型与不变量】事务内刷新变更源；摘要校验可以并发，连接写入仍由调用线程串行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测绝对路径、越界、外部 XML 和缺默认数组，不授予玩家执照。
 */
package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageLicenseRulesImporter {
  private static final Logger log = LoggerFactory.getLogger(StageLicenseRulesImporter.class);
  private static final String IMPORT_VERSION = "stage-license-rules-v1";

  private StageLicenseRulesImporter() {}

  public static void apply(Database inputDatabase, String resourceRoot) {
    Path resourcePath =
        resourceRoot != null && !resourceRoot.isBlank()
            ? Path.of(resourceRoot).toAbsolutePath().normalize()
            : inputDatabase.file().getParent().resolve("../../Resource").normalize();

    try (Connection connection = inputDatabase.open()) {
      Path databaseRoot = resourcePath.resolve("Common/Database").toRealPath();
      connection.setAutoCommit(false);

      try {
        StageLicenseRulesImporter.Selection stageSources =
            selectSources(connection, "StageInfo", false);
        StageLicenseRulesImporter.Selection questSources =
            selectSources(connection, "Quest", true);
        TreeMap<String, StageLicenseRulesImporter.Source> sourcesByPath = new TreeMap<>();

        for (String relativeSource : stageSources.files()) {
          sourcesByPath.computeIfAbsent(relativeSource, StageLicenseRulesImporter.Source::new);
        }

        for (String questFile : questSources.files()) {
          sourcesByPath.computeIfAbsent(questFile, StageLicenseRulesImporter.Source::new);
        }

        stageSources
            .owners()
            .forEach(
                (stageId, stageFile) ->
                    ((StageLicenseRulesImporter.Source) sourcesByPath.get(stageFile))
                        .stages.add(stageId));
        questSources
            .owners()
            .forEach(
                (questId, questFile) ->
                    ((StageLicenseRulesImporter.Source) sourcesByPath.get(questFile))
                        .quests.add(questId));
        String generalFile =
            Files.exists(databaseRoot.resolve("GeneralInfo_CN.xml"))
                ? "GeneralInfo_CN.xml"
                : "GeneralInfo.xml";
        sourcesByPath.computeIfAbsent(generalFile, StageLicenseRulesImporter.Source::new).general =
            true;
        java.util.Map<String, String> prior = new java.util.HashMap<>();
        int importedCount =
            refreshChangedLicenseSources(connection, prior, sourcesByPath, databaseRoot);

        connection.commit();
        log.info(
            "[stage-license-import] Imported {} changed source files; administrator values"
                + " preserved",
            importedCount);
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "Import stage difficulty/license rules failed", currentFailure);
    }
  }

  private static int refreshChangedLicenseSources(
      Connection connection,
      Map<String, String> prior,
      TreeMap<String, StageLicenseRulesImporter.Source> sourcesByPath,
      Path databaseRoot)
      throws Exception {
    try (PreparedStatement stmt =
        connection.prepareStatement(
            "SELECT source,stamp FROM gameplay_import_state WHERE source LIKE ?")) {
      stmt.setString(1, IMPORT_VERSION + ":%");
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) {
          prior.put(rs.getString(1), rs.getString(2));
        }
      }
    }
    int importedCount = 0;
    var sourcesList = new ArrayList<StageLicenseRulesImporter.Source>(sourcesByPath.values());
    var resolvedPaths = new Path[sourcesList.size()];
    for (int idx = 0; idx < sourcesList.size(); idx++) {
      resolvedPaths[idx] = safeFile(databaseRoot, sourcesList.get(idx).relative);
    }
    String[] computedStamps = new String[sourcesList.size()];
    int threads =
        Math.min(
            Math.max(1, Runtime.getRuntime().availableProcessors()),
            Math.min(4, Math.max(1, sourcesList.size())));
    if (threads > 1 && sourcesList.size() >= 4) {
      var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
      try {
        var futures = new ArrayList<java.util.concurrent.Future<String>>(sourcesList.size());
        for (int idx = 0; idx < sourcesList.size(); idx++) {
          final Path sourcePath = resolvedPaths[idx];
          final StageLicenseRulesImporter.Source source = sourcesList.get(idx);
          futures.add(pool.submit(() -> stamp(sourcePath, source)));
        }
        for (int idx = 0; idx < futures.size(); idx++) {
          computedStamps[idx] = awaitLicenseStamp(futures.get(idx));
        }
      } finally {
        pool.shutdownNow();
      }
    } else {
      for (int idx = 0; idx < sourcesList.size(); idx++) {
        computedStamps[idx] = stamp(resolvedPaths[idx], sourcesList.get(idx));
      }
    }

    for (int idx = 0; idx < sourcesList.size(); idx++) {
      StageLicenseRulesImporter.Source currentSource = sourcesList.get(idx);
      Path resolvedSource = resolvedPaths[idx];
      String computedStamp = computedStamps[idx];
      String stampKey = "stage-license-rules-v1:" + currentSource.relative;
      if (!(!computedStamp.equals(prior.get(stampKey)))) {
        continue;
      }

      importFile(connection, resolvedSource, currentSource);

      try (PreparedStatement insertGameplayImportState =
          connection.prepareStatement(
              "INSERT INTO gameplay_import_state(source,stamp) VALUES(?,?) ON"
                  + " CONFLICT(source) DO UPDATE SET stamp=excluded.stamp")) {
        insertGameplayImportState.setString(1, stampKey);
        insertGameplayImportState.setString(2, computedStamp);
        insertGameplayImportState.executeUpdate();
      }

      importedCount++;
    }
    return importedCount;
  }

  private static StageLicenseRulesImporter.Selection selectSources(
      Connection connection, String tableName, boolean includeQuest) throws Exception {
    LinkedHashMap ownerPaths = new LinkedHashMap();
    LinkedHashSet sourceFiles = new LinkedHashSet();

    try (Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery("SELECT Id,src_file FROM " + tableName + " ORDER BY row_id"); ) {
      while (rows.next()) {
        String sourcePath = rows.getString(2);
        if (!(sourcePath != null && !sourcePath.isBlank())) {
          continue;
        }

        sourcePath = sourcePath.replace('\\', '/');
        sourceFiles.add(sourcePath);
        String recordId = rows.getString(1);
        if (recordId != null && !recordId.isBlank()) {
          String previousSource = (String) ownerPaths.get(recordId);
          if (previousSource == null
              || includeQuest && questPriority(sourcePath) < questPriority(previousSource)) {
            ownerPaths.put(recordId, sourcePath);
          }
        }
      }
    }

    return new StageLicenseRulesImporter.Selection(ownerPaths, sourceFiles);
  }

  private static int questPriority(String sourcePath) {
    String normalizedPath = sourcePath.toLowerCase(java.util.Locale.ROOT);
    if (normalizedPath.equals("quest/quest_cn.xml")) {
      return 0;
    } else {
      String fileName = normalizedPath.substring(normalizedPath.lastIndexOf(47) + 1);
      if (!fileName.startsWith("cn_") && !fileName.contains("_cn.") && !fileName.contains("_cn_")) {
        return normalizedPath.equals("quest/quest.xml") ? 2 : 3;
      } else {
        return 1;
      }
    }
  }

  private static Path safeFile(Path basePath, String relativeName) throws Exception {
    Path relativePath = Path.of(relativeName);
    if (relativePath.isAbsolute()) {
      throw new IllegalArgumentException("Absolute static source path: " + relativeName);
    } else {
      Path normalizedPath = basePath.resolve(relativePath).normalize();
      if (!normalizedPath.startsWith(basePath)) {
        throw new IllegalArgumentException("Static source escapes database root: " + relativeName);
      } else {
        Path realPath = normalizedPath.toRealPath();
        if (realPath.startsWith(basePath) && Files.isRegularFile(realPath)) {
          return realPath;
        } else {
          throw new IllegalArgumentException("Invalid static source file: " + relativeName);
        }
      }
    }
  }

  private static String stamp(Path sourcePath, StageLicenseRulesImporter.Source source)
      throws Exception {
    MessageDigest messageDigest = MessageDigest.getInstance("SHA-256");

    for (String stageId : source.stages) {
      messageDigest.update(("stage:" + stageId + "\u0000").getBytes(StandardCharsets.UTF_8));
    }

    for (String questId : source.quests) {
      messageDigest.update(("quest:" + questId + "\u0000").getBytes(StandardCharsets.UTF_8));
    }

    messageDigest.update((byte) (source.general ? 1 : 0));
    // Restored resources may keep both size and timestamp. Hash the bytes and their owner set with
    // a 64 KiB buffer.
    byte[] buf = new byte[65536];
    try (InputStream in = Files.newInputStream(sourcePath)) {
      int read;
      while ((read = in.read(buf)) != -1) {
        messageDigest.update(buf, 0, read);
      }
    }
    return sourcePath + ":" + HexFormat.of().formatHex(messageDigest.digest());
  }

  private static void importFile(
      Connection connection, Path sourcePath, StageLicenseRulesImporter.Source source)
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
      StageLicenseRulesImporter.Element element,
      StageLicenseRulesImporter.Source source,
      PreparedStatement insertStageDefaultLicense)
      throws Exception {
    for (StageLicenseRulesImporter.Element classPair : element.children) {
      if (!(isPair(classPair))) {
        continue;
      }

      String classCode =
          required(classPair.child("key"), "default license class").trim();
      if (classCode.isEmpty()) {
        throw new IllegalArgumentException("Empty default-license class");
      }

      StageLicenseRulesImporter.Element licenseArray = classPair.child("value");
      if (licenseArray == null) {
        throw new IllegalArgumentException("Missing per-class default-license array");
      }

      readDefaults(licenseArray, classCode, source.relative, insertStageDefaultLicense);
    }
  }

  private static void readRecord(
      XMLStreamReader reader,
      StageLicenseRulesImporter.Source source,
      boolean useDefaults,
      PreparedStatement records,
      PreparedStatement defaults)
      throws Exception {
    String recordId = null;
    ArrayList stageRules = new ArrayList();
    ArrayList questRewards = new ArrayList();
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
        StageLicenseRulesImporter.Element element = readElement(reader, 0);

        addStageDifficultyEntries(element, stageRules);

        depth--;
      } else if (useDefaults
          && (localName.equals("AcceptReward") || localName.equals("CompleteReward"))) {
        StageLicenseRulesImporter.Element rewardElement = readElement(reader, 0);
        StageLicenseRulesImporter.Element licenses = rewardElement.child("LicensesToGive");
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

  private static StageLicenseRulesImporter.Element readElement(XMLStreamReader reader, int depth)
      throws Exception {
    if (depth > 32) {
      throw new XMLStreamException("Static license subtree is too deep");
    } else {
      String localName = reader.getLocalName();
      String xmlType = reader.getAttributeValue(null, "type");
      String xmlValue = reader.getAttributeValue(null, "value");
      ArrayList children = new ArrayList();

      while (reader.hasNext()) {
        int nextEvent = reader.next();
        forbidDtd(nextEvent);
        if (nextEvent == 1) {
          children.add(readElement(reader, depth + 1));
        } else if (nextEvent == 2) {
          return new StageLicenseRulesImporter.Element(
              localName, xmlType, xmlValue, children);
        }
      }

      throw new XMLStreamException("Incomplete static license subtree");
    }
  }

  private static void readDefaults(
      StageLicenseRulesImporter.Element element,
      String classCode,
      String sourceFile,
      PreparedStatement statement)
      throws Exception {
    for (StageLicenseRulesImporter.Element licenseEntry : element.children) {
      StageLicenseRulesImporter.Element stageElement = licenseEntry.child("StageId");
      StageLicenseRulesImporter.Element difficultyElement = licenseEntry.child("Difficulty");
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

  private static boolean isPair(StageLicenseRulesImporter.Element element) {
    return element.name.equals("item") && "pair".equals(element.type);
  }

  private static String required(StageLicenseRulesImporter.Element element, String fieldLabel) {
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

  private static record Element(
      String name, String type, String value, List<StageLicenseRulesImporter.Element> children) {
    StageLicenseRulesImporter.Element child(String childName) {
      for (StageLicenseRulesImporter.Element element : this.children) {
        if (element.name.equals(childName)) {
          return element;
        }
      }

      return null;
    }
  }

  private static record Reward(String event, String stage, String difficulty) {}

  private static record Rule(String difficulty, String raw) {}

  private static record Selection(Map<String, String> owners, Set<String> files) {}

  private static final class Source {
    final String relative;
    final Set<String> stages = new TreeSet<>();
    final Set<String> quests = new TreeSet<>();
    boolean general;

    Source(String message) {
      this.relative = message;
    }
  }

  private static void parseLicenseDocument(
      XMLStreamReader reader,
      StageLicenseRulesImporter.Source source,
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
        StageLicenseRulesImporter.Element element = readElement(reader, 0);

        batchDefaultLicenses(element, source, insertStageDefaultLicense);
      }
    }
  }

  private static void addStageDifficultyEntries(
      StageLicenseRulesImporter.Element element, ArrayList entries) {
    for (StageLicenseRulesImporter.Element currentElement : element.children) {
      if (isPair(currentElement)) {
        entries.add(
            new StageLicenseRulesImporter.Rule(
                required(currentElement.child("key"), "difficulty").trim(),
                required(currentElement.child("value"), "difficulty rule")));
      }
    }
  }

  private static void addQuestLicenseEntries(
      String rewardTag, StageLicenseRulesImporter.Element licenses, ArrayList questRewards) {
    for (StageLicenseRulesImporter.Element licensePair : licenses.children) {
      if (isPair(licensePair)) {
        questRewards.add(
            new StageLicenseRulesImporter.Reward(
                rewardTag.equals("AcceptReward") ? "ACCEPT" : "COMPLETE",
                required(licensePair.child("key"), "reward stage").trim(),
                required(licensePair.child("value"), "reward difficulty").trim()));
      }
    }
  }

  private static void writeLicenseRecord(
      StageLicenseRulesImporter.Source source,
      boolean useDefaults,
      PreparedStatement records,
      PreparedStatement defaults,
      String recordId,
      ArrayList stageRules,
      ArrayList questRewards)
      throws Exception {
    if (recordId != null && !recordId.isBlank()) {
      if (!useDefaults && source.stages.contains(recordId)) {
        for (StageLicenseRulesImporter.Rule currentRule :
            (java.lang.Iterable<StageLicenseRulesImporter.Rule>)
                (java.lang.Iterable<?>) (stageRules)) {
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
        for (StageLicenseRulesImporter.Reward currentReward :
            (java.lang.Iterable<StageLicenseRulesImporter.Reward>)
                (java.lang.Iterable<?>) (questRewards)) {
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

  private static String awaitLicenseStamp(java.util.concurrent.Future<String> stampFuture)
      throws Exception {
    try {
      return stampFuture.get();
    } catch (java.util.concurrent.ExecutionException ee) {
      if (ee.getCause() instanceof Exception ex) {
        throw ex;
      }

      throw new IllegalStateException(ee.getCause());
    }
  }
}
