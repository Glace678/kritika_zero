// 【模块职责】只读普通施法所用的登记投射物倍率；旧目录没有清单时支持按文件名读取。
// 【上游入口与下游输出】SkillCast 请求技能的倍率序列；SQL 仅补没有显式 XML 的旧结构。
// 【线程模型与不变量】每个资源根缓存不可变有序列表；显式空清单与缺失清单含义不同。
// 【安全修改指南（供人类与轻量 AI 阅读）】改登记或倍率后核对全部原始行及顺序；不能递归引入未登记编辑副本。
package org.jfzr.combat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.w3c.dom.Element;

final class RegisteredProjectileCatalog {
  private RegisteredProjectileCatalog() {}

  private static final Map<Path, Map<String, List<Double>>> PROJECTILES = new ConcurrentHashMap<>();

  private static List<Path> projectileFiles(Path root) throws Exception {
    Path database = root.resolve("Common/Database");
    Path manifest = database.resolve("ProjectileList.xml");
    if (Files.notExists(manifest)) {
      return legacyFiles(database.resolve("Projectile"));
    }
    var lists = CombatXml.children(CombatXml.load(manifest), "ProjectileList");
    if (lists.size() != 1 || !"array".equals(lists.getFirst().getAttribute("type"))) {
      throw new IOException("Expected one registered ProjectileList array");
    }
    Set<Path> ordered = new LinkedHashSet<>();
    for (Element entry : CombatXml.children(lists.getFirst(), "item")) {
      if (!"resource".equals(entry.getAttribute("type"))) {
        continue;
      }
      Path file = registeredFile(database, entry.getAttribute("value"));
      if (!Files.isRegularFile(file)) {
        throw new IOException("Missing registered projectile table: " + file.getFileName());
      }
      ordered.add(file);
    }
    return List.copyOf(ordered);
  }

  private static Path registeredFile(Path database, String entry) throws IOException {
    int separator = entry.indexOf('|');
    String value = separator < 0 ? entry.trim() : entry.substring(0, separator).trim();
    if (value.startsWith("/Database/")) {
      value = value.substring("/Database/".length());
    } else if (value.startsWith("/")) {
      value = value.substring(1);
    }
    Path file = database.resolve(value).normalize();
    if (value.isEmpty() || !file.startsWith(database) || !value.endsWith(".xml")) {
      throw new IOException("Invalid registered projectile table name");
    }
    return file;
  }

  private static List<Path> legacyFiles(Path folder) throws IOException {
    if (!Files.isDirectory(folder)) {
      return List.of();
    }
    try (var files = Files.walk(folder)) {
      return files.filter(Files::isRegularFile)
          .filter(path -> path.toString().endsWith(".xml"))
          .sorted()
          .toList();
    }
  }

  static Map<String, List<Double>> rates(Path root) {
    return PROJECTILES.computeIfAbsent(root.toAbsolutePath().normalize(),
        RegisteredProjectileCatalog::readProjectileCatalog);
  }

  private static Map<String, List<Double>> readProjectileCatalog(Path inputPath) {
    Map<String, List<Double>> all = new HashMap<>();
    try {
      for (Path path : projectileFiles(inputPath)) {
        readProjectileFile(path, all);
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot read configured projectiles", failure);
    }
    all.replaceAll((skillId, entries) -> List.copyOf(entries));
    return Map.copyOf(all);
  }

  private static void readProjectileFile(Path path, Map<String, List<Double>> all) {
    Element doc;
    try {
      doc = CombatXml.load(path);
    } catch (Exception malformed) {
      org.slf4j.LoggerFactory.getLogger(SkillCast.class)
          .debug(
              "Skipping malformed projectile XML {}: {}",
              path.getFileName(),
              malformed.getMessage());
      return;
    }
    var items = doc.getElementsByTagName("item");
    for (int i = 0; i < items.getLength(); i++) {
      addProjectile((Element) items.item(i), all);
    }
  }

  private static void addProjectile(Element currentElement, Map<String, List<Double>> all) {
    if (!currentElement.getAttribute("type").endsWith("::Projectile")
        || CombatXml.val(currentElement, "Id").isBlank()) {
      return;
    }

    var ids = CombatXml.child(currentElement, "SkillIds");
    if (ids == null) {
      return;
    }

    List<String> matched = new ArrayList<>();
    if (!ids.getAttribute("value").isBlank()) {
      matched.add(ids.getAttribute("value"));
    }

    for (var skill : CombatXml.children(ids, "item")) {
      matched.add(skill.getAttribute("value"));
    }

    double rate;
    try {
      rate = Double.parseDouble(CombatXml.val(currentElement, "AttackPowerRate"));
    } catch (NumberFormatException unknown) {
      rate = Double.NaN;
    }
    for (String id : matched) {
      if (!id.isBlank()) {
        all.computeIfAbsent(id, unused -> new ArrayList<>()).add(rate);
      }
    }
  }

  static boolean appendLegacyRates(
      Connection connection, String skillId, List<Double> projectile) throws SQLException {
    try (PreparedStatement readRates =
        connection.prepareStatement(
            """
                SELECT AttackPowerRate FROM Projectile
                WHERE SkillIds=? AND AttackPowerRate IS NOT NULL
                ORDER BY src_file, CAST(_ordinal AS INTEGER), row_id LIMIT 257
                """)) {
      readRates.setString(1, skillId);
      try (ResultSet rows = readRates.executeQuery()) {
        while (rows.next()) {
          projectile.add(rows.getDouble(1));
        }
      }
      return true;
    } catch (SQLException failure) {
      if (failure.getErrorCode() != org.sqlite.SQLiteErrorCode.SQLITE_ERROR.code
          || hasLegacyProjectileColumns(connection)) {
        throw failure;
      }
      return false;
    }
  }

  private static boolean hasLegacyProjectileColumns(Connection connection) throws SQLException {
    try (var check = connection.prepareStatement(
        """
        SELECT count(*) FROM pragma_table_info('Projectile')
        WHERE lower(name) IN ('attackpowerrate','skillids','src_file','_ordinal','row_id')
        """);
        var rows = check.executeQuery()) {
      return rows.next() && rows.getInt(1) == 5;
    }
  }
}
