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
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.game.PlayerStatusCalculator;
import org.sqlite.SQLiteConfig;

public final class EquipmentPresetPreview {
  private EquipmentPresetPreview() {}

  public static void main(String[] args) {
    if (args.length > 0 && args[0].equals("--compare-panel")) {
      comparePanel(args);
      return;
    }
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

  private record Panel(String profession, int level, Map<String, Double> values) {}

  private static void comparePanel(String[] args) {
    if (args.length != 5) {
      System.err.println("Usage: EquipmentPresetPreview --compare-panel BEFORE AFTER ACCOUNT_ID CHARACTER_ID");
      System.exit(2);
      return;
    }
    try {
      Path left = Path.of(args[1]).toAbsolutePath().normalize();
      Path right = Path.of(args[2]).toAbsolutePath().normalize();
      var before = snapshot(left);
      var after = snapshot(right);
      if (Files.isSameFile(left, right)) {
        throw new IllegalArgumentException("Two distinct stopped snapshots are required");
      }
      var owner = new EquipmentPresetDao.Owner(Long.parseLong(args[3]), Long.parseLong(args[4]));
      var config = ServerConfig.load();
      var oldPanel = readPanel(left, owner, config);
      var newPanel = readPanel(right, owner, config);
      checkUnchanged(left, before);
      checkUnchanged(right, after);
      printPanelDiff(oldPanel, newPanel);
    } catch (Exception unavailable) {
      System.err.println("Cannot compare: check stopped snapshots, ownership and matching game data.");
      System.exit(2);
    }
  }

  private static Panel readPanel(Path path, EquipmentPresetDao.Owner owner, ServerConfig config)
      throws Exception {
    String resource = config.effectiveResourceRoot();
    if (resource == null || resource.isBlank() || !Files.isDirectory(Path.of(resource))) {
      throw new IllegalArgumentException("Matching game resources are required");
    }
    try (var database = Database.readOnlySnapshot(path, config.soloBalance());
        var connection = database.open()) {
      if (!connection.isReadOnly()) {
        throw new SQLException("Expected SQLite read-only mode");
      }
      EquipmentPresetDao.requireOwner(connection, owner);
      var definition = panelRole(connection, owner);
      Path resourceRoot = Path.of(resource);
      if (Files.isRegularFile(resourceRoot.resolve("Common/Database/GuildInfo.xml"))) {
        SoloGuildProgress.attachSnapshotCatalog(database, resourceRoot);
      }
      var equipment = new EquipmentDao(database, resource).snapshotReadOnly(owner.character());
      var panel = new PlayerStatusCalculator(database, resource);
      var values = panel.calculate(definition.profession(), definition.level(), equipment).values();
      return new Panel(definition.profession(), definition.level(), values);
    }
  }

  private static Panel panelRole(Connection connection, EquipmentPresetDao.Owner owner)
      throws SQLException {
    try (var query = connection.prepareStatement(
        """
        SELECT c.Id,ch.level FROM game_character ch JOIN ClassInfo c
          ON c.ClassType=CAST(ch.class_id AS TEXT) WHERE ch.id=? AND ch.account_id=?
        """)) {
      query.setLong(1, owner.character());
      query.setLong(2, owner.account());
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Missing class definition");
        }
        String profession = rows.getString(1);
        int level = rows.getInt(2);
        if (profession == null || profession.isBlank() || level < 1 || rows.next()) {
          throw new IllegalArgumentException("Ambiguous class definition");
        }
        return new Panel(profession, level, Map.of());
      }
    }
  }

  private static void printPanelDiff(Panel before, Panel after) {
    if (!before.profession().equals(after.profession()) || before.level() != after.level()) {
      throw new IllegalArgumentException("Snapshots have different role progression");
    }
    var keys = new TreeSet<>(before.values().keySet());
    keys.addAll(after.values().keySet());
    validatePanel(before, keys);
    validatePanel(after, keys);
    System.out.println("STATUS\tBEFORE\tAFTER");
    for (String key : keys) {
      var oldValue = before.values().get(key);
      var newValue = after.values().get(key);
      if (!Objects.equals(oldValue, newValue)) {
        System.out.printf("%s\t%s\t%s%n", key, oldValue == null ? "-" : oldValue,
            newValue == null ? "-" : newValue);
      }
    }
  }

  private static void validatePanel(Panel panel, TreeSet<String> keys) {
    if (panel.values().isEmpty()) {
      throw new IllegalArgumentException("No calculated stats");
    }
    for (String key : keys) {
      var value = panel.values().get(key);
      if (!key.matches("[A-Za-z0-9_]+") || (value != null && !Double.isFinite(value))) {
        throw new IllegalArgumentException("Unsupported panel value");
      }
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
