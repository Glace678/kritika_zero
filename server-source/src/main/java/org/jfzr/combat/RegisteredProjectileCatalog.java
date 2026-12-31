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
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;

public final class RegisteredProjectileCatalog {
  private static final Logger LOG = LoggerFactory.getLogger(RegisteredProjectileCatalog.class);
  static final double MAX_PROJECTILE_RATE = 100_000.0;
  public static final double DEFAULT_SPEED = 0.0;
  public static final double DEFAULT_LIFE_TIME = 5.0;
  public static final int DEFAULT_MAX_PIERCE = 8;
  public static final int MAX_ALLOWED_PIERCE = 64;
  public static final double DEFAULT_MAX_RANGE = 4000.0;
  private static final double MAX_ALLOWED_SPEED = 50_000.0;
  private static final double MAX_ALLOWED_LIFE_TIME = 60.0;
  private static final double MAX_ALLOWED_RANGE = 10_000.0;

  public record ProjectileSpec(double speed, double lifeTime, int maxPierce, double maxRange) {
    public static final ProjectileSpec DEFAULT =
        new ProjectileSpec(DEFAULT_SPEED, DEFAULT_LIFE_TIME, DEFAULT_MAX_PIERCE, DEFAULT_MAX_RANGE);
    public static final ProjectileSpec RESTRICTED =
        new ProjectileSpec(DEFAULT_SPEED, DEFAULT_LIFE_TIME, 1, DEFAULT_MAX_RANGE);
  }

  private record PartialSpec(double speed, double lifeTime, int maxPierce, double maxRange) {
    PartialSpec merge(PartialSpec other) {
      return new PartialSpec(
          maxPresent(speed, other.speed),
          maxPresent(lifeTime, other.lifeTime),
          Math.max(maxPierce, other.maxPierce),
          maxPresent(maxRange, other.maxRange));
    }

    ProjectileSpec toSpec(double configuredRange) {
      return new ProjectileSpec(
          Double.isFinite(speed) ? speed : DEFAULT_SPEED,
          Double.isFinite(lifeTime) ? lifeTime : DEFAULT_LIFE_TIME,
          maxPierce > 0 ? maxPierce : DEFAULT_MAX_PIERCE,
          resolveRange(maxRange, configuredRange));
    }

    private static double maxPresent(double left, double right) {
      if (!Double.isFinite(left)) {
        return right;
      }
      if (!Double.isFinite(right)) {
        return left;
      }
      return Math.max(left, right);
    }

    private static double resolveRange(double explicitRange, double configuredRange) {
      if (Double.isFinite(explicitRange)) {
        return explicitRange;
      }
      if (Double.isFinite(configuredRange) && configuredRange > 0.0) {
        return Math.min(configuredRange, MAX_ALLOWED_RANGE);
      }
      return DEFAULT_MAX_RANGE;
    }
  }

  enum LegacyRatesStatus {
    MISSING,
    VALID,
    UNTRUSTED
  }

  private RegisteredProjectileCatalog() {}

  private record Catalog(
      Map<String, List<Double>> rates,
      Map<String, ProjectileSpec> specs,
      Map<String, Double> maxRanges,
      Set<String> untrusted,
      boolean malformed) {}

  private static final Map<Path, Catalog> PROJECTILES = new ConcurrentHashMap<>();

  static boolean isValidRate(double rate) {
    return Double.isFinite(rate) && rate > 0 && rate <= MAX_PROJECTILE_RATE;
  }

  private static boolean isImprintingVariant(String projectileId) {
    return ("_" + projectileId + "_").contains("_Imprinting_");
  }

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
    return load(root).rates();
  }

  public static ProjectileSpec spec(Path root, String skillId) {
    if (root == null || skillId == null || skillId.isBlank() || !Files.isDirectory(root)) {
      return ProjectileSpec.DEFAULT;
    }
    Catalog catalog;
    try {
      catalog = load(root);
    } catch (IllegalStateException failure) {
      LOG.warn("Projectile spec catalog unavailable for {}; applying restricted spec: {}",
          skillId, failure.getMessage());
      return ProjectileSpec.RESTRICTED;
    }
    if (catalog.malformed() || catalog.untrusted().contains(skillId)) {
      LOG.warn("Projectile spec catalog untrusted or malformed for {}; applying restricted spec",
          skillId);
      return ProjectileSpec.RESTRICTED;
    }
    return catalog.specs().getOrDefault(skillId, ProjectileSpec.DEFAULT);
  }

  static boolean isUntrusted(Path root, String skillId) {
    Catalog catalog = load(root);
    return catalog.malformed() || catalog.untrusted().contains(skillId);
  }

  public static double maxRange(Path root, String skillId) {
    if (root == null || skillId == null || skillId.isBlank() || !Files.isDirectory(root)) {
      return Double.NaN;
    }
    try {
      return load(root).maxRanges().getOrDefault(skillId, Double.NaN);
    } catch (IllegalStateException failure) {
      org.slf4j.LoggerFactory.getLogger(RegisteredProjectileCatalog.class)
          .debug("Projectile range catalog unavailable for {}: {}", skillId, failure.getMessage());
      return Double.NaN;
    }
  }

  private static Catalog load(Path root) {
    return PROJECTILES.computeIfAbsent(root.toAbsolutePath().normalize(),
        RegisteredProjectileCatalog::readProjectileCatalog);
  }

  private static Catalog readProjectileCatalog(Path inputPath) {
    Map<String, List<Double>> all = new HashMap<>();
    Map<String, PartialSpec> partials = new HashMap<>();
    Map<String, Double> maxRanges = new HashMap<>();
    Set<String> untrusted = new HashSet<>();
    boolean malformed = false;
    try {
      for (Path path : projectileFiles(inputPath)) {
        if (!readProjectileFile(path, all, partials, maxRanges, untrusted)) {
          malformed = true;
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot read configured projectiles", failure);
    }
    all.replaceAll((skillId, entries) -> List.copyOf(entries));
    Map<String, ProjectileSpec> specs = finalizeSpecs(partials, maxRanges);
    return new Catalog(
        Map.copyOf(all), Map.copyOf(specs), Map.copyOf(maxRanges), Set.copyOf(untrusted), malformed);
  }

  private static Map<String, ProjectileSpec> finalizeSpecs(
      Map<String, PartialSpec> partials, Map<String, Double> maxRanges) {
    Map<String, ProjectileSpec> specs = new HashMap<>(partials.size());
    for (var entry : partials.entrySet()) {
      double configuredRange = maxRanges.getOrDefault(entry.getKey(), Double.NaN);
      specs.put(entry.getKey(), entry.getValue().toSpec(configuredRange));
    }
    return specs;
  }

  private static boolean readProjectileFile(
      Path path,
      Map<String, List<Double>> all,
      Map<String, PartialSpec> partials,
      Map<String, Double> maxRanges,
      Set<String> untrusted) {
    Element doc;
    try {
      doc = CombatXml.load(path);
    } catch (Exception malformed) {
      org.slf4j.LoggerFactory.getLogger(SkillCast.class)
          .warn(
              "Skipping malformed projectile XML {}; marking catalog untrusted: {}",
              path.getFileName(),
              malformed.getMessage());
      return false;
    }
    var items = doc.getElementsByTagName("item");
    for (int i = 0; i < items.getLength(); i++) {
      addProjectile((Element) items.item(i), all, partials, maxRanges, untrusted);
    }
    return true;
  }

  private static void addProjectile(
      Element currentElement,
      Map<String, List<Double>> all,
      Map<String, PartialSpec> partials,
      Map<String, Double> maxRanges,
      Set<String> untrusted) {
    String projectileId = CombatXml.val(currentElement, "Id");
    if (!currentElement.getAttribute("type").endsWith("::Projectile") || projectileId.isBlank()) {
      return;
    }
    String projectileType = CombatXml.val(currentElement, "Type").trim();
    if ((!projectileType.isEmpty() && !"ATTACK".equals(projectileType))
        || isImprintingVariant(projectileId)) {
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

    double rate = parseDoubleOrNaN(CombatXml.val(currentElement, "AttackPowerRate"));
    boolean invalidRate = !isValidRate(rate);
    PartialSpec parsedSpec = parseSpec(currentElement);
    double configuredRange = parseProjectileRange(currentElement);
    for (String id : matched) {
      if (!id.isBlank()) {
        all.computeIfAbsent(id, unused -> new ArrayList<>()).add(rate);
        partials.merge(id, parsedSpec, PartialSpec::merge);
        if (Double.isFinite(configuredRange) && configuredRange > 0.0) {
          maxRanges.merge(id, configuredRange, Math::max);
        }
        if (invalidRate) {
          untrusted.add(id);
        }
      }
    }
  }

  private static PartialSpec parseSpec(Element element) {
    double speed = parsePositiveBound(element, MAX_ALLOWED_SPEED, Double.NaN, "Speed");
    double lifeTime =
        parsePositiveBound(element, MAX_ALLOWED_LIFE_TIME, Double.NaN, "LifeTime", "Duration");
    double rawPierce =
        parsePositiveBound(
            element, MAX_ALLOWED_PIERCE, Double.NaN, "MaxHitCount", "PierceCount", "PenetrateCount");
    int maxPierce = Double.isFinite(rawPierce)
        ? (int) Math.clamp(Math.round(rawPierce), 1L, MAX_ALLOWED_PIERCE)
        : 0;
    double maxRange =
        parsePositiveBound(element, MAX_ALLOWED_RANGE, Double.NaN, "Range", "MaxRange");
    return new PartialSpec(speed, lifeTime, maxPierce, maxRange);
  }

  private static double parsePositiveBound(
      Element element, double upperBound, double fallback, String... keys) {
    for (String key : keys) {
      String raw = CombatXml.val(element, key);
      if (raw == null || raw.isBlank()) {
        continue;
      }
      double value = parseDoubleOrNaN(raw);
      if (Double.isFinite(value) && value > 0.0) {
        return Math.min(value, upperBound);
      }
    }
    return fallback;
  }

  private static double parseDoubleOrNaN(String raw) {
    if (raw == null || raw.isBlank()) {
      return Double.NaN;
    }
    try {
      return Double.parseDouble(raw.trim());
    } catch (NumberFormatException unknown) {
      return Double.NaN;
    }
  }

  private static double parseProjectileRange(Element currentElement) {
    double best = Math.max(
        Math.max(
            positiveNumber(CombatXml.val(currentElement, "MaxDistance")),
            positiveNumber(CombatXml.val(currentElement, "MaxRange"))),
        Math.max(
            positiveNumber(CombatXml.val(currentElement, "Range")),
            positiveNumber(CombatXml.val(currentElement, "AttackRange"))));
    double speed = positiveNumber(CombatXml.val(currentElement, "Speed"));
    double lifetime = Math.max(
        positiveNumber(CombatXml.val(currentElement, "LifeTime")),
        Math.max(
            positiveNumber(CombatXml.val(currentElement, "Duration")),
            positiveNumber(CombatXml.val(currentElement, "TimeToLive"))));
    if (speed > 0.0 && lifetime > 0.0) {
      double reach = speed * lifetime + Math.max(0.0, positiveNumber(CombatXml.val(currentElement, "Collision_Value")));
      if (Double.isFinite(reach)) {
        best = Math.max(best, reach);
      }
    }
    return best > 0.0 ? best : Double.NaN;
  }

  private static double positiveNumber(String raw) {
    if (raw == null || raw.isBlank()) {
      return 0.0;
    }
    try {
      double value = Double.parseDouble(raw.trim());
      return Double.isFinite(value) && value > 0.0 ? value : 0.0;
    } catch (NumberFormatException invalid) {
      return 0.0;
    }
  }

  static LegacyRatesStatus appendLegacyRates(
      Connection connection, String skillId, List<Double> projectile) throws SQLException {
    String sql = legacyRatesSql(connection);
    boolean untrusted = false;
    try (PreparedStatement readRates = connection.prepareStatement(sql)) {
      readRates.setString(1, skillId);
      try (ResultSet rows = readRates.executeQuery()) {
        while (rows.next()) {
          double rate = parseLegacyRate(rows);
          projectile.add(rate);
          if (!isValidRate(rate)) {
            untrusted = true;
          }
        }
      }
      return untrusted ? LegacyRatesStatus.UNTRUSTED : LegacyRatesStatus.VALID;
    } catch (SQLException failure) {
      if (failure.getErrorCode() != org.sqlite.SQLiteErrorCode.SQLITE_ERROR.code
          || hasLegacyProjectileColumns(connection)) {
        throw failure;
      }
      return LegacyRatesStatus.MISSING;
    }
  }

  private static double parseLegacyRate(ResultSet rows) throws SQLException {
    String raw = rows.getString(1);
    if (raw == null) {
      return Double.NaN;
    }
    try {
      return Double.parseDouble(raw.trim());
    } catch (NumberFormatException invalid) {
      return Double.NaN;
    }
  }

  private static String legacyRatesSql(Connection connection) throws SQLException {
    Set<String> columns = projectileColumns(connection);
    StringBuilder sql = new StringBuilder(
        "SELECT AttackPowerRate FROM Projectile WHERE SkillIds=? AND AttackPowerRate IS NOT NULL");
    if (columns.contains("type")) {
      sql.append(" AND (Type IS NULL OR Type = '' OR Type = 'ATTACK')");
    }
    if (columns.contains("id")) {
      sql.append(" AND instr('_' || coalesce(Id, '') || '_', '_Imprinting_') = 0");
    }
    sql.append(" ORDER BY src_file, CAST(_ordinal AS INTEGER), row_id LIMIT 257");
    return sql.toString();
  }

  private static Set<String> projectileColumns(Connection connection) throws SQLException {
    Set<String> columns = new HashSet<>();
    try (var check = connection.prepareStatement(
        "SELECT lower(name) FROM pragma_table_info('Projectile')");
        var rows = check.executeQuery()) {
      while (rows.next()) {
        columns.add(rows.getString(1));
      }
    }
    return columns;
  }

  private static boolean hasLegacyProjectileColumns(Connection connection) throws SQLException {
    return projectileColumns(connection)
        .containsAll(List.of("attackpowerrate", "skillids", "src_file", "_ordinal", "row_id"));
  }
}
