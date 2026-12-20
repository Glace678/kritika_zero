// 【模块职责】在新副本上保存或应用普通装备预设；不写输入库或已存在目标。
// 【上游入口与下游输出】操作者指定已停服的本机 SQLite、已有账号角色、预设编号和新文件名。
// 【线程模型与不变量】私有临时目录中完成 SQLite 事务、关闭与检查后，以无覆盖硬链接发布。
// 【安全修改指南】不自动识别在线状态，也不发布原库或 UID；保持既有普通穿戴和归属规则。
package org.jfzr.data.dao;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.slf4j.LoggerFactory;

public final class EquipmentPresetCopy {
  private static final String FEATURE = "jfzr.p14.ordinaryEquipmentPresets";

  private EquipmentPresetCopy() {}

  private enum Operation { SAVE, APPLY }

  public static void main(String[] args) {
    if (args.length != 6) {
      System.err.println(
          "Usage (stop server first): EquipmentPresetCopy save|apply DB ACCOUNT CHARACTER PRESET NEW_DB");
      System.exit(2);
      return;
    }
    try {
      Operation command = Operation.valueOf(args[0].toUpperCase(java.util.Locale.ROOT));
      Path input = Path.of(args[1]).toAbsolutePath().normalize();
      var owner = new EquipmentPresetDao.Owner(Long.parseLong(args[2]), Long.parseLong(args[3]));
      int preset = Integer.parseInt(args[4]);
      Path output = Path.of(args[5]).toAbsolutePath().normalize();
      int count = publish(command, input, owner, preset, output);
      System.out.printf("Published new standalone database. %s: %d ordinary equipment slots.%n", command, count);
    } catch (Exception unavailable) {
      System.err.println("No output published: check stopped database, ownership, rules, preset and new target.");
      System.exit(2);
    }
  }

  private static int publish(Operation command, Path input, EquipmentPresetDao.Owner owner, int preset,
      Path output) throws Exception {
    var original = EquipmentPresetPreview.snapshot(input);
    Path directory = checkOutput(output);
    var rules = preflight(command, input, owner, preset);
    var workspace = Files.createTempDirectory(directory, ".equipment-preset-",
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    var copy = workspace.resolve("stage.db");
    try {
      Files.copy(input, copy);
      Files.setPosixFilePermissions(copy, PosixFilePermissions.fromString("rw-------"));
      if (Files.mismatch(input, copy) != -1L) {
        throw new IOException("Source changed while copying");
      }
      EquipmentPresetPreview.checkUnchanged(input, original);
      int touched = change(command, copy, owner, preset, rules);
      EquipmentPresetPreview.snapshot(copy);
      try (var file = FileChannel.open(copy, StandardOpenOption.WRITE)) {
        file.force(true);
      }
      EquipmentPresetPreview.checkUnchanged(input, original);
      checkOutput(output);
      Files.createLink(output, copy);
      return touched;
    } finally {
      cleanup(workspace, copy);
    }
  }

  private static Path checkOutput(Path output) throws IOException {
    Path directory = output.getParent();
    if (directory == null || !directory.equals(directory.toRealPath())
        || !output.getFileName().toString().matches(".+\\.(db|sqlite|sqlite3)")) {
      throw new IllegalArgumentException("Output must name a new SQLite file in an existing regular directory");
    }
    for (String suffix : java.util.List.of("", "-wal", "-shm", "-journal")) {
      var candidate = output.resolveSibling(output.getFileName() + suffix);
      if (!Files.notExists(candidate, LinkOption.NOFOLLOW_LINKS)) {
        throw new IllegalArgumentException("Output name or companion is in use");
      }
    }
    return directory;
  }

  private static org.jfzr.balance.SoloBalance preflight(Operation command, Path input,
      EquipmentPresetDao.Owner owner, int preset) throws Exception {
    var rules = ServerConfig.load().soloBalance();
    if (!Boolean.getBoolean(FEATURE) || !rules.enabled()) {
      throw new IllegalStateException("Explicit ordinary equipment preset flag and solo rules required");
    }
    EquipmentPresetDao.validateSelection(owner, preset);
    try (var readonly = EquipmentPresetPreview.openReadOnly(input)) {
      if (command == Operation.APPLY) {
        EquipmentPresetDao.previewOffline(readonly, owner, preset);
      } else {
        EquipmentPresetDao.requireOwner(readonly, owner);
      }
    }
    return rules;
  }

  private static int change(Operation command, Path copy, EquipmentPresetDao.Owner owner, int preset,
      org.jfzr.balance.SoloBalance rules) throws Exception {
    if (LoggerFactory.getLogger(Database.class) instanceof ch.qos.logback.classic.Logger logger) {
      logger.setLevel(ch.qos.logback.classic.Level.OFF);
    }
    try (var db = new Database(copy.toString(), rules)) {
      var dao = new EquipmentPresetDao(db);
      if (command == Operation.SAVE) {
        return dao.save(owner, preset).size();
      }
      return dao.apply(owner, preset).size();
    }
  }

  private static void cleanup(Path workspace, Path copy) {
    try {
      Files.deleteIfExists(copy.resolveSibling("stage.db-wal"));
      Files.deleteIfExists(copy.resolveSibling("stage.db-shm"));
      Files.deleteIfExists(copy.resolveSibling("stage.db-journal"));
      Files.deleteIfExists(copy);
      Files.deleteIfExists(workspace);
    } catch (IOException unavailable) {
      System.err.println("A private temporary directory could not be removed automatically.");
    }
  }
}
