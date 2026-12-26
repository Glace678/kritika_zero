/* 【模块职责】按原始表流式导入默认副本执照、难度和任务执照奖励规则。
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
        int importedCount = refreshChangedLicenseSources(connection, databaseRoot);

        connection.commit();
        log.info(
            "[stage-license-import] Imported {} changed source files; administrator values"
                + " preserved",
            importedCount);
      } catch (Exception failure) {
        org.jfzr.data.dao.TransactionRollback.connection(connection, failure);
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "Import stage difficulty/license rules failed", currentFailure);
    }
  }

  private static TreeMap<String, Source> sourcesFor(Connection connection, Path root) throws Exception {
    var stages = selectSources(connection, "StageInfo", false);
    var quests = selectSources(connection, "Quest", true);
    var sources = new TreeMap<String, Source>();
    stages.files().forEach(file -> sources.computeIfAbsent(file, Source::new));
    quests.files().forEach(file -> sources.computeIfAbsent(file, Source::new));
    stages.owners().forEach((id, file) -> sources.get(file).stages.add(id));
    quests.owners().forEach((id, file) -> sources.get(file).quests.add(id));
    String general = Files.exists(root.resolve("GeneralInfo_CN.xml")) ? "GeneralInfo_CN.xml" : "GeneralInfo.xml";
    sources.computeIfAbsent(general, Source::new).general = true;
    return sources;
  }

  private record Input(Source owner, Path path, String stamp) {}

  private static Map<String, String> previousStamps(Connection connection) throws Exception {
    var prior = new java.util.HashMap<String, String>();
    String sql = "SELECT source,stamp FROM gameplay_import_state WHERE source LIKE ?";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setString(1, IMPORT_VERSION + ":%");
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          prior.put(rows.getString(1), rows.getString(2));
        }
      }
    }
    return prior;
  }

  static int refreshChangedLicenseSources(Connection connection, Path root) throws Exception {
    var sources = sourcesFor(connection, root);
    var prior = previousStamps(connection);
    var inputs = checkedInputs(root, sources.values());
    String sql = "INSERT INTO gameplay_import_state(source,stamp) VALUES(?,?) "
        + "ON CONFLICT(source) DO UPDATE SET stamp=excluded.stamp";
    int changed = 0;
    var importer = new StampReader();
    try (var update = connection.prepareStatement(sql)) {
      for (Input input : inputs) {
        String key = IMPORT_VERSION + ":" + input.owner().relative;
        if (input.stamp().equals(prior.get(key))) {
          continue;
        }
        // A restore can replace a source after the parallel preflight. Stamp the stream we parse.
        String imported = importer.importFile(connection, input);
        update.setString(1, key);
        update.setString(2, imported);
        if (update.executeUpdate() != 1) {
          throw new java.sql.SQLException("No import receipt stored for " + input.owner().relative);
        }
        changed++;
      }
    }
    return changed;
  }

  // Resolve every declared input through the same boundary before reading it. Only the
  // independent disk work is parallel; SQL still starts once *all* ordered inputs succeed.
  private static List<Input> checkedInputs(Path root, java.util.Collection<Source> sources)
      throws Exception {
    var ordered = List.copyOf(sources);
    int workers = Math.min(4, Runtime.getRuntime().availableProcessors());
    if (workers == 1 || ordered.size() < 4) {
      return checkGroup(root, ordered, new StampReader());
    }
    // Submit bounded adjacent groups; only the caller merges them in catalog order.
    int groupSize = Math.clamp(Math.ceilDiv(ordered.size(), workers * 8), 1, 16);
    var readers = ThreadLocal.withInitial(StampReader::new);
    var pool = java.util.concurrent.Executors.newFixedThreadPool(workers);
    try {
      var work = new ArrayList<java.util.concurrent.Future<List<Input>>>();
      for (int first = 0; first < ordered.size(); first += groupSize) {
        var group = ordered.subList(first, Math.min(ordered.size(), first + groupSize));
        work.add(pool.submit(() -> checkGroup(root, group, readers.get())));
      }
      var inputs = new ArrayList<Input>(ordered.size());
      for (var group : work) {
        inputs.addAll(awaitLicenseStamp(group));
      }
      return inputs;
    } finally {
      pool.shutdownNow();
    }
  }

  private static List<Input> checkGroup(Path root, List<Source> group, StampReader reader)
      throws Exception {
    var inputs = new ArrayList<Input>(group.size());
    for (var source : group) {
      inputs.add(reader.check(root, source));
    }
    return inputs;
  }

  private static Selection selectSources(
      Connection connection, String tableName, boolean includeQuest) throws Exception {
    var ownerPaths = new LinkedHashMap<String, String>();
    var sourceFiles = new LinkedHashSet<String>();

    try (Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery("SELECT Id,src_file FROM " + tableName + " ORDER BY row_id"); ) {
      while (rows.next()) {
        String sourcePath = rows.getString(2);
        if (sourcePath == null || sourcePath.isBlank()) {
          continue;
        }

        sourcePath = sourcePath.replace('\\', '/');
        sourceFiles.add(sourcePath);
        String recordId = rows.getString(1);
        if (recordId == null || recordId.isBlank()) {
          continue;
        }
        String previousSource = ownerPaths.get(recordId);
        if (previousSource == null
            || includeQuest && questPriority(sourcePath) < questPriority(previousSource)) {
          ownerPaths.put(recordId, sourcePath);
        }
      }
    }

    return new Selection(ownerPaths, sourceFiles);
  }

  private static int questPriority(String sourcePath) {
    String normalizedPath = sourcePath.toLowerCase(java.util.Locale.ROOT);
    if (normalizedPath.equals("quest/quest_cn.xml")) {
      return 0;
    }
    String fileName = normalizedPath.substring(normalizedPath.lastIndexOf('/') + 1);
    if (fileName.startsWith("cn_") || fileName.contains("_cn.") || fileName.contains("_cn_")) {
      return 1;
    }
    return normalizedPath.equals("quest/quest.xml") ? 2 : 3;
  }

  private static Path safeFile(Path basePath, String relativeName) throws Exception {
    Path relativePath = Path.of(relativeName);
    if (relativePath.isAbsolute()) {
      throw new IllegalArgumentException("Absolute static source path: " + relativeName);
    }
    Path normalizedPath = basePath.resolve(relativePath).normalize();
    if (!normalizedPath.startsWith(basePath)) {
      throw new IllegalArgumentException("Static source escapes database root: " + relativeName);
    }
    Path realPath = normalizedPath.toRealPath();
    if (!realPath.startsWith(basePath) || !Files.isRegularFile(realPath)) {
      throw new IllegalArgumentException("Invalid static source file: " + relativeName);
    }
    return realPath;
  }

  /** Each worker reads all file bytes using its own digest and bounded buffer. */
  private static final class StampReader {
    private final byte[] buffer = new byte[65536];
    private final MessageDigest messageDigest;

    StampReader() {
      try {
        messageDigest = MessageDigest.getInstance("SHA-256");
      } catch (java.security.NoSuchAlgorithmException unavailable) {
        throw new IllegalStateException("Java SHA-256 provider unavailable", unavailable);
      }
    }

    private void begin(Source source) {
      messageDigest.reset();

      for (String stageId : source.stages) {
        messageDigest.update(("stage:" + stageId + "\u0000").getBytes(StandardCharsets.UTF_8));
      }

      for (String questId : source.quests) {
        messageDigest.update(("quest:" + questId + "\u0000").getBytes(StandardCharsets.UTF_8));
      }

      messageDigest.update((byte) (source.general ? 1 : 0));
    }

    Input check(Path root, Source source) throws Exception {
      Path sourcePath = safeFile(root, source.relative);
      begin(source);
      try (InputStream in = Files.newInputStream(sourcePath)) {
        int read;
        while ((read = in.read(buffer)) != -1) {
          messageDigest.update(buffer, 0, read);
        }
      }
      return new Input(source, sourcePath, finish(sourcePath));
    }

    String importFile(Connection connection, Input input) throws Exception {
      begin(input.owner());
      try (var document = new java.security.DigestInputStream(Files.newInputStream(input.path()), messageDigest)) {
        StageLicenseDocument.importStream(connection, document, input.owner());
      }
      return finish(input.path());
    }

    private String finish(Path sourcePath) {
      return sourcePath + ":" + HexFormat.of().formatHex(messageDigest.digest());
    }
  }

  private record Selection(Map<String, String> owners, Set<String> files) {}

  static final class Source {
    final String relative;
    final Set<String> stages = new TreeSet<>();
    final Set<String> quests = new TreeSet<>();
    boolean general;

    Source(String message) {
      this.relative = message;
    }
  }

  private static List<Input> awaitLicenseStamp(java.util.concurrent.Future<List<Input>> stampFuture)
      throws Exception {
    try {
      return stampFuture.get();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw interrupted;
    } catch (java.util.concurrent.ExecutionException ee) {
      if (ee.getCause() instanceof Exception ex) {
        throw ex;
      }

      throw new IllegalStateException(ee.getCause());
    }
  }
}
