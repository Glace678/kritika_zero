// 【模块职责】区分服务器常规运行和新库导入入口。
// 【上游入口与下游输出】命令行 main 分流 Bootstrap 或 importFresh，明确输入库范围。
// 【线程模型与不变量】入口同步检查；全新导入不得覆盖已使用的库。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整参数时对空目录验证读取和正式退出。
package org.jfzr;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.combat.FloorCatalog;
import org.jfzr.combat.PetFloorActions;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.Locale;
import org.jfzr.data.ReturneePolicyAudit;
import org.jfzr.data.sdb.LocalizeImporter;
import org.jfzr.data.sdb.RelationBuilder;
import org.jfzr.data.sdb.SdbImporter;
import org.jfzr.stage.RiftPreview;
import org.jfzr.world.stage.CoopCorrectionPreview;

/** Dispatch offline maintenance before a live gameplay context can open the catalog. */
public final class ServerEntry {
  private ServerEntry() {}

  public static void main(String[] args) throws Exception {
    AdminControlPlane.ensureHttpTimeoutsConfigured();
    if (Arrays.asList(args).contains("--preview-coop-correction")) {
      CoopCorrectionPreview.run(args, System.out);
      return;
    }
    if (Arrays.asList(args).contains("--plan-rift")) {
      RiftPreview.run(args, System.out);
      return;
    }
    if (Arrays.asList(args).contains("--inspect-floors")) {
      if (args.length != 2 || !args[0].equals("--inspect-floors")) {
        throw new IllegalArgumentException("Expected --inspect-floors <static-Sdb-directory>");
      }
      FloorCatalog.inspect(Path.of(args[1]), System.out);
      return;
    }
    if (Arrays.asList(args).contains("--inspect-pet-floors")) {
      if (args.length != 2 || !args[0].equals("--inspect-pet-floors")) {
        throw new IllegalArgumentException("Expected --inspect-pet-floors <static-Sdb-directory>");
      }
      PetFloorActions.inspect(Path.of(args[1]), System.out);
      return;
    }
    if (Arrays.asList(args).contains("--inspect-returnee")) {
      if (args.length != 3 || !args[0].equals("--inspect-returnee")) {
        throw new IllegalArgumentException(
            "Expected --inspect-returnee <reviewed-ReturneeInfo.xml> <ItemList.db>");
      }
      ReturneePolicyAudit.inspect(Path.of(args[1]), Path.of(args[2]), System.out);
      return;
    }
    if (!Arrays.asList(args).contains("--import-sdb")) {
      Bootstrap.main(args);
      return;
    }
    if (args.length != 1) {
      throw new IllegalArgumentException("--import-sdb must run alone");
    }

    importFresh(ServerConfig.load());
  }

  static void importFresh(ServerConfig config) throws Exception {
    Path root = Path.of(config.effectiveResourceRoot()).toAbsolutePath().normalize();
    Path catalog = root.resolve("Common/Database");
    if (!Files.isDirectory(catalog)) {
      throw new IllegalArgumentException("Missing resource catalog: <redacted>/Common/Database");
    }

    Path target = Path.of(config.databasePath()).toAbsolutePath().normalize();
    Path targetParent = target.getParent();
    if (targetParent == null) {
      throw new IllegalArgumentException("Invalid database target directory");
    }
    verifySafeAncestorDirectories(targetParent, false);
    Files.createDirectories(targetParent);
    verifySafeAncestorDirectories(targetParent, true);
    requireUnused(target);

    Path staging = Files.createTempDirectory(targetParent, ".sdb-build-");
    Path staged = staging.resolve("catalog.db");
    boolean keepStaging = "true".equals(System.getProperty("jfzr.import.keepStagingOnError"));
    try {
      importIntoStaging(config, root, catalog, staged);
      Path wal = staging.resolve("catalog.db-wal");
      if (Files.exists(wal) && Files.size(wal) > 0) {
        throw new IllegalStateException("Uncheckpointed database in staging directory");
      }
      requireUnused(target);
      Files.createLink(target, staged);
      Files.delete(staged);
      Files.deleteIfExists(wal);
      Files.deleteIfExists(staging.resolve("catalog.db-shm"));
      Files.delete(staging);
      System.out.println("Validated catalog written to " + target.getFileName());
    } catch (Exception ex) {
      Exception toThrow = wrapImportFailure(ex, keepStaging);
      if (!keepStaging) {
        cleanupStaging(staging, toThrow);
      }
      throw toThrow;
    }
  }

  private static void importIntoStaging(
      ServerConfig config, Path root, Path catalog, Path staged) throws Exception {
    try (Database db = new Database(staged.toString(), config.soloBalance())) {
      db.applySchema();
      var imported = new SdbImporter(db).importAll(catalog);
      if (imported.isEmpty()) {
        throw new IllegalStateException("No catalog rows were imported");
      }
      Locale.load(root.toString());
      new LocalizeImporter(db).localizeAll();
      new RelationBuilder(db).build();
      verifyIntegrity(db);
      System.out.println("Catalog tables imported: " + imported.size());
    }
  }

  private static void verifyIntegrity(Database db) throws Exception {
    try (var connection = db.open();
        var sql = connection.createStatement();
        var check = sql.executeQuery("PRAGMA integrity_check")) {
      if (!check.next() || !"ok".equals(check.getString(1))) {
        throw new IllegalStateException("Catalog integrity check failed");
      }
    }
  }

  private static Exception wrapImportFailure(Exception ex, boolean keepStaging) {
    if (ex instanceof java.nio.file.FileAlreadyExistsException) {
      return ex;
    }
    String message =
        keepStaging ? "Import failed; staging retained for diagnostics" : "Import failed";
    return new IllegalStateException(message, ex);
  }

  private static void verifySafeAncestorDirectories(Path directory, boolean requireAllExist)
      throws Exception {
    Path normalized = directory.toAbsolutePath().normalize();
    Path cursor = normalized.getRoot();
    if (cursor == null || !checkSafeDirectoryNode(cursor, true)) {
      throw new IllegalArgumentException("Unsafe database target parent directory");
    }
    for (Path part : normalized) {
      cursor = cursor.resolve(part);
      if (!checkSafeDirectoryNode(cursor, requireAllExist)) {
        if (!requireAllExist && !Files.exists(cursor, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
          return;
        }
        throw new IllegalArgumentException("Unsafe database target parent directory");
      }
    }
  }

  private static boolean checkSafeDirectoryNode(Path node, boolean requireExist) throws Exception {
    try {
      var attrs =
          Files.readAttributes(
              node,
              java.nio.file.attribute.BasicFileAttributes.class,
              java.nio.file.LinkOption.NOFOLLOW_LINKS);
      return !attrs.isSymbolicLink() && attrs.isDirectory();
    } catch (java.nio.file.NoSuchFileException missing) {
      return !requireExist;
    }
  }

  private static void cleanupStaging(Path staging, Throwable primary) {
    if (staging == null || !Files.exists(staging, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    try (var stream = Files.walk(staging)) {
      for (Path path : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    } catch (Exception cleanupFailure) {
      primary.addSuppressed(cleanupFailure);
    }
  }

  private static void requireUnused(Path target) throws Exception {
    for (String suffix : new String[] {"", "-wal", "-shm", "-journal"}) {
      Path candidate = Path.of(target.toString() + suffix);
      if (Files.exists(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
        throw new java.nio.file.FileAlreadyExistsException(maskedFileName(candidate));
      }
    }
  }

  private static String maskedFileName(Path path) {
    Path fileName = path == null ? null : path.getFileName();
    return fileName == null ? "<redacted>" : "<redacted>/" + fileName;
  }
}
