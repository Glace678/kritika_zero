// 【模块职责】以原表和外部 SHA-256 打开只读攻略投影，提供职业、原表参考卡及验证入口。
// 【上下游】生产 Java 主干和本机命令→此处；不挂接玩家角色库，不解包或打开游戏保护资源。
// 【不变量】只读、不可变、单所有者连接；职业可用与仅 ID 存在是两件事。
// 【修改指南】新表要有来源声明与原生数据类型；绝不拿显示名或套装引用当已确认物品定义。
package org.jfzr.feature.zenith.guides;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.sql.*;
import java.util.*;
import org.jfzr.admin.AdminSupport;

public final class StockBuildCatalog implements AutoCloseable {
  private final Connection db;

  public StockBuildCatalog(Path source, String expected) throws IOException, SQLException {
    GuideDocument.require(
        source != null && expected != null && expected.matches("[0-9a-f]{64}"),
        "invalid private build catalog source or SHA-256");
    if (Files.isSymbolicLink(source)
        || !Files.isRegularFile(source)
        || Files.size(source) > 32 * 1024 * 1024L
        || !digest(source).equals(expected)) {
      throw new IOException("private build catalog does not match separate SHA-256");
    }
    var opened =
        DriverManager.getConnection(
            "jdbc:sqlite:"
                + source.toAbsolutePath().toUri().toASCIIString()
                + "?mode=ro&immutable=1");
    try (var init = opened.createStatement()) {
      init.execute("PRAGMA trusted_schema=OFF");
      init.execute("PRAGMA query_only=ON");
      GuideDocument.require(
          AdminSupport.scalar(opened, "PRAGMA application_id") == 0x50313842
              && AdminSupport.scalar(opened, "PRAGMA user_version") == 1,
          "not a P18 build catalog");
      db = opened;
    } catch (SQLException | RuntimeException e) {
      opened.close();
      throw e;
    }
  }

  private static String digest(Path source) throws IOException {
    try {
      var d = MessageDigest.getInstance("SHA-256");
      try (var in = new DigestInputStream(Files.newInputStream(source), d)) {
        in.transferTo(OutputStream.nullOutputStream());
      }
      return HexFormat.of().formatHex(d.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("JDK SHA-256 required", e);
    }
  }

  private String requireNativeRole(String role) throws SQLException {
    String clean = GuideDocument.safeId(role);
    GuideDocument.require(
        AdminSupport.scalar(db, "SELECT count(*) FROM native_class WHERE id=?", clean) == 1,
        "unknown or ambiguous original class");
    return clean;
  }

  public List<String> roles() throws SQLException {
    return AdminSupport.rows(
            db, "SELECT id FROM native_class GROUP BY id HAVING count(*)=1 ORDER BY id")
        .stream()
        .map(r -> (String) r.get("id"))
        .toList();
  }

  /** 普通用户选择技能时只给出本职业当前能学、且单段系数已登记的选项。 */
  public List<String> diagnosticSkills(String role, int level) throws SQLException {
    String cleanRole = requireNativeRole(role);
    GuideDocument.require(level >= 1 && level <= 150, "invalid character level");
    String query = """
        SELECT s.id FROM skill s
        WHERE s.hits=1 AND s.power_rate>0 AND s.cooldown>=0 AND s.max_rank>=1
          AND s.min_level<=? AND (SELECT count(*) FROM skill x WHERE x.id=s.id)=1
          AND EXISTS(SELECT 1 FROM usable u
                     WHERE u.id=s.id AND u.src=s.src AND u.class_id=?)
        ORDER BY CASE WHEN s.owner=? THEN 0 ELSE 1 END, s.min_level DESC, s.id
        """;
    return AdminSupport.rows(db, query, level, cleanRole, cleanRole).stream()
        .map(row -> (String) row.get("id"))
        .toList();
  }

  public String preset(String role) throws SQLException {
    String cleanRole = requireNativeRole(role);
    var rows = AdminSupport.rows(db, "SELECT card FROM preset WHERE role=?", cleanRole);
    GuideDocument.require(rows.size() == 1, "no original reference card for this class");
    return (String) rows.get(0).get("card");
  }

  private static boolean isValidId(String id) {
    return id != null && id.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");
  }

  private void requireValidRole(String role) throws SQLException {
    GuideDocument.safeId(role);
    GuideDocument.require(
        AdminSupport.scalar(db, "SELECT count(*) FROM native_class WHERE id=?", role) == 1,
        "unknown or ambiguous original class");
  }

  public boolean isClassRegistered(String role) throws SQLException {
    if (!isValidId(role)) {
      return false;
    }
    return AdminSupport.scalar(db, "SELECT count(*) FROM native_class WHERE id=?", role) == 1;
  }

  /** 仅校验技能是否存在且属于该职业；流派权威判定应使用带 {@code level} 参数的重载。 */
  public boolean isSkillUsableByClass(String role, String skillId) throws SQLException {
    requireValidRole(role);
    return isSkillUsableVerified(role, skillId, null);
  }

  /** 校验技能在原表中唯一存在、属于该职业且角色等级满足原表 {@code skill.min_level}。 */
  public boolean isSkillUsableByClass(String role, String skillId, int level) throws SQLException {
    requireValidRole(role);
    GuideDocument.require(level >= 1 && level <= 150, "invalid character level");
    return isSkillUsableVerified(role, skillId, level);
  }

  private boolean isSkillUsableVerified(String role, String skillId, Integer level)
      throws SQLException {
    if (!isValidId(skillId)) {
      return false;
    }
    String sql =
        level == null
            ? "SELECT src FROM skill WHERE id=?"
            : "SELECT src, min_level FROM skill WHERE id=?";
    var rows = AdminSupport.rows(db, sql, skillId);
    if (rows.size() != 1) {
      return false;
    }
    var row = rows.getFirst();
    if (level != null && !meetsMinLevel(row.get("min_level"), level)) {
      return false;
    }
    return AdminSupport.scalar(
            db,
            "SELECT count(*) FROM usable WHERE id=? AND src=? AND class_id=?",
            skillId,
            row.get("src"),
            role)
        > 0;
  }

  private static boolean meetsMinLevel(Object rawMinLevel, int level) {
    if (!(rawMinLevel instanceof Integer || rawMinLevel instanceof Long)) {
      return false;
    }
    long minLevel = ((Number) rawMinLevel).longValue();
    return minLevel >= 0 && level >= minLevel;
  }

  public Optional<String> resolveEquipSlotForClass(String role, String itemId, int level)
      throws SQLException {
    requireValidRole(role);
    GuideDocument.require(level >= 1 && level <= 150, "invalid character level");
    return resolveEquipSlotVerified(role, itemId, level);
  }

  private Optional<String> resolveEquipSlotVerified(String role, String itemId, int level)
      throws SQLException {
    if (!isValidId(itemId)) {
      return Optional.empty();
    }
    var rows =
        AdminSupport.rows(
            db, "SELECT part,category,min_level,max_level FROM item WHERE id=?", itemId);
    if (rows.size() != 1) {
      return Optional.empty();
    }
    var row = rows.getFirst();
    if (!(row.get("part") instanceof String part) || part.isBlank()) {
      return Optional.empty();
    }
    if (!(row.get("min_level") instanceof Number minN)
        || !(row.get("max_level") instanceof Number maxN)) {
      return Optional.empty();
    }
    if (level < minN.intValue() || level > maxN.intValue()) {
      return Optional.empty();
    }
    long linked =
        AdminSupport.scalar(
            db,
            "SELECT count(*) FROM class_link WHERE class_id=? AND kind='category' AND target=?",
            role,
            row.get("category"));
    return linked > 0 ? Optional.of(part) : Optional.empty();
  }

  public Set<String> filterAuthoritativeItemsForClass(String role, int level, Set<String> itemIds)
      throws SQLException {
    requireValidRole(role);
    GuideDocument.require(level >= 1 && level <= 150, "invalid character level");
    List<String> candidates = normalizedSortedIds(itemIds);
    if (candidates.isEmpty()) {
      return Set.of();
    }
    Set<String> occupiedSlots = new HashSet<>();
    Set<String> accepted = new LinkedHashSet<>();
    for (String id : candidates) {
      Optional<String> slot = resolveEquipSlotVerified(role, id, level);
      if (slot.isPresent() && occupiedSlots.add(slot.get())) {
        accepted.add(id);
      }
    }
    return accepted.isEmpty() ? Set.of() : Collections.unmodifiableSet(accepted);
  }

  /** 仅校验技能是否存在且属于该职业；流派权威判定应使用带 {@code level} 参数的重载。 */
  public Set<String> filterAuthoritativeSkillsForClass(String role, Set<String> skillIds)
      throws SQLException {
    requireValidRole(role);
    return filterSkillsVerified(role, null, skillIds);
  }

  /** 按职业与角色等级过滤权威技能白名单，剔除未达原表 {@code skill.min_level} 或非法条目。 */
  public Set<String> filterAuthoritativeSkillsForClass(
      String role, int level, Set<String> skillIds) throws SQLException {
    requireValidRole(role);
    GuideDocument.require(level >= 1 && level <= 150, "invalid character level");
    return filterSkillsVerified(role, level, skillIds);
  }

  private Set<String> filterSkillsVerified(String role, Integer level, Set<String> skillIds)
      throws SQLException {
    List<String> candidates = normalizedSortedIds(skillIds);
    if (candidates.isEmpty()) {
      return Set.of();
    }
    Set<String> accepted = new LinkedHashSet<>();
    for (String id : candidates) {
      if (isSkillUsableVerified(role, id, level)) {
        accepted.add(id);
      }
    }
    return accepted.isEmpty() ? Set.of() : Collections.unmodifiableSet(accepted);
  }

  private static List<String> normalizedSortedIds(Set<String> raw) {
    if (raw == null || raw.isEmpty()) {
      return List.of();
    }
    Set<String> unique = new TreeSet<>();
    for (String id : raw) {
      if (id != null && !id.isBlank()) {
        unique.add(id.strip());
      }
    }
    return unique.isEmpty() ? List.of() : List.copyOf(unique);
  }

  public GuideDocument verify(String selectedRole, String source) throws SQLException {
    var g = GuideDocument.parse(db, source);
    GuideDocument.require(g.role().equals(selectedRole), "guide belongs to a different class");
    String cleanRole = requireNativeRole(g.role());
    new NativeGuideVerifier(db, cleanRole).verify(g.stages());
    return g;
  }

  /** 导师只用明确登记、能在当前职业／等级学的技能；不推断 projectile 的分段倍率。 */
  public org.jfzr.combat.SkillCast.Definition ability(String role, String id, int rank, int level)
      throws SQLException {
    String cleanRole = requireNativeRole(role);
    String cleanId = GuideDocument.safeId(id);
    var rows = AdminSupport.rows(db, "SELECT * FROM skill WHERE id=?", cleanId);
    GuideDocument.require(rows.size() == 1, "unknown or ambiguous original skill");
    var row = rows.getFirst();
    Set<String> usableClasses = usableClasses(cleanId, row.get("src"));
    GuideDocument.require(
        usableClasses.contains(cleanRole), "skill not registered for this class");
    int max = intField(row, "max_rank");
    int minLevel = intField(row, "min_level");
    int learnInterval = intField(row, "learn_interval");
    int hits = intField(row, "hits");
    GuideDocument.require(
        max >= 1 && minLevel >= 0 && learnInterval >= 0 && hits >= 1,
        "invalid native skill bounds");
    GuideDocument.require(
        rank >= 1 && rank <= max && level >= 1 && level <= 150, "invalid rank or level");
    long minimum =
        Math.addExact((long) minLevel, Math.multiplyExact(rank - 1L, (long) learnInterval));
    GuideDocument.require(level >= minimum, "rank not available at this level");
    double powerRate = finiteField(row, "power_rate");
    double powerGrowth = finiteField(row, "power_growth");
    double mp = finiteField(row, "mp");
    double cooldown = finiteField(row, "cooldown");
    GuideDocument.require(
        powerRate > 0 && mp >= 0 && cooldown >= 0, "invalid native skill numeric values");
    Object owner = row.get("owner");
    String ownerClassType = owner == null ? "" : owner.toString();
    return new org.jfzr.combat.SkillCast.Definition(
        cleanId,
        max,
        hits,
        powerRate,
        powerGrowth,
        mp,
        cooldown,
        nativeAttr(row, "element"),
        nativeAttr(row, "physical"),
        ownerClassType,
        usableClasses,
        minLevel,
        learnInterval);
  }

  private Set<String> usableClasses(String id, Object src) throws SQLException {
    var classes = new LinkedHashSet<String>();
    for (var u :
        AdminSupport.rows(db, "SELECT class_id FROM usable WHERE id=? AND src=?", id, src)) {
      Object cls = u.get("class_id");
      if (cls != null && !cls.toString().isBlank()) {
        classes.add(cls.toString());
      }
    }
    return Set.copyOf(classes);
  }

  private static Number field(Map<String, Object> row, String key) {
    GuideDocument.require(row.get(key) instanceof Number, "missing native skill field: " + key);
    return (Number) row.get(key);
  }

  private static int intField(Map<String, Object> row, String key) {
    long value = field(row, key).longValue();
    GuideDocument.require(
        value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE,
        "native skill integer field out of range: " + key);
    return (int) value;
  }

  private static double finiteField(Map<String, Object> row, String key) {
    double value = field(row, key).doubleValue();
    GuideDocument.require(Double.isFinite(value), "non-finite native skill field: " + key);
    return value;
  }

  private static String nativeAttr(Map<String, Object> row, String key) {
    Object s = row.get(key);
    return s == null ? "" : s.toString().toUpperCase(Locale.ROOT);
  }

  public void close() throws SQLException {
    db.close();
  }
}
