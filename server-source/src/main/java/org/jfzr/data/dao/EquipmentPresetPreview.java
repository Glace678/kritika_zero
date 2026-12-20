// 【模块职责】在已停服的单机 SQLite 上，仅预览已有普通装备预设。
// 【上游入口与下游输出】操作者显式提供授权的库与归属；仅输出装备定义与变化，不输出 UID。
// 【线程模型与不变量】一个离线快照，SQLite 以只读不可变模式打开，拒绝未合并的日志。
// 【安全修改指南】不可用于在线库或最终装备可用性推断；不新建表，不同步外观，不改任何包。
package org.jfzr.data.dao;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import org.sqlite.SQLiteConfig;

public final class EquipmentPresetPreview {
  private EquipmentPresetPreview() {}

  public static void main(String[] args) {
    if (args.length != 4) {
      System.err.println(
          "Usage (stop the server first): EquipmentPresetPreview DB ACCOUNT_ID CHARACTER_ID PRESET");
      System.exit(2);
      return;
    }
    try {
      var owner = new EquipmentPresetDao.Owner(Long.parseLong(args[1]), Long.parseLong(args[2]));
      var rows = read(Path.of(args[0]), owner, Integer.parseInt(args[3]));
      System.out.println("Offline comparison only; EQUIP does not guarantee that apply will succeed.");
      System.out.println("SLOT\tCURRENT\tDESIRED\tACTION");
      for (var row : rows) {
        System.out.printf("%s\t%s\t%s\t%s%n", display(row.slot()), display(row.current()),
            display(row.desired()), row.action());
      }
    } catch (IllegalArgumentException | IllegalStateException unavailable) {
      System.err.println("Cannot preview: ownership, preset, ordinary slots or offline state is unavailable.");
      System.exit(2);
    } catch (Exception unavailable) {
      System.err.println("Cannot read this offline SQLite database.");
      System.exit(2);
    }
  }

  private static List<EquipmentPresetDao.PreviewRow> read(
      Path input, EquipmentPresetDao.Owner owner, int preset) throws Exception {
    Path path = input.toAbsolutePath().normalize();
    var before = snapshot(path);
    List<EquipmentPresetDao.PreviewRow> rows;
    try (var connection = openReadOnly(path)) {
      rows = EquipmentPresetDao.previewOffline(connection, owner, preset);
    }
    checkUnchanged(path, before);
    return rows;
  }

  static Connection openReadOnly(Path path) throws SQLException {
    var url = "jdbc:sqlite:" + path.toUri().toASCIIString() + "?mode=ro&immutable=1";
    var config = new SQLiteConfig();
    config.setReadOnly(true);
    var connection = DriverManager.getConnection(url, config.toProperties());
    if (connection.isReadOnly()) {
      return connection;
    }
    connection.close();
    throw new SQLException("Expected SQLite read-only mode");
  }

  static void checkUnchanged(Path file, BasicFileAttributes before) throws IOException {
    var after = snapshot(file);
    if (before.size() != after.size() || !before.lastModifiedTime().equals(after.lastModifiedTime())
        || !Objects.equals(before.fileKey(), after.fileKey())) {
      throw new IllegalStateException("Offline database changed");
    }
  }

  static BasicFileAttributes snapshot(Path file) throws IOException {
    if (!file.equals(file.toRealPath()) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("Expected a regular local SQLite file");
    }
    requireMerged(file, "-wal");
    requireMerged(file, "-journal");
    return Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
  }

  private static void requireMerged(Path file, String suffix) throws IOException {
    var log = file.resolveSibling(file.getFileName() + suffix);
    if (Files.notExists(log, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    if (!Files.isRegularFile(log, LinkOption.NOFOLLOW_LINKS) || Files.size(log) != 0L) {
      throw new IllegalStateException("SQLite log was not merged");
    }
  }

  private static String display(String value) {
    return value == null ? "-" : value.replaceAll("\\p{Cntrl}", "?");
  }
}
