// 【模块职责】回归验证 StockBuildCatalog 职业归属元数据投影、64 位防溢出等级校验与入参边界拦截。
// 【上下游】直接测试 org.jfzr.feature.zenith.guides.StockBuildCatalog 与 SkillCast.Definition 契约。
// 【不变量】仅使用临时目录自建最小只读攻略库，不读写生产数据库或私有资产。
// 【修改指南】使用 build.py 编译后以 java org.jfzr.zenith.L030StockCatalogAuthorityTest 运行验证。
package org.jfzr.zenith;

import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;
import org.jfzr.combat.SkillCast;
import org.jfzr.feature.zenith.guides.StockBuildCatalog;

public final class L030StockCatalogAuthorityTest {
  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l030-stock-catalog-");
    try {
      Path catalogPath = dir.resolve("catalog.sqlite");
      String sha = createCatalog(catalogPath);
      verifyConstructorPrechecks(catalogPath, sha);
      try (var catalog = new StockBuildCatalog(catalogPath, sha)) {
        verifyClassMetadataProjection(catalog);
        verifyOverflowProtection(catalog);
        verifyNativeRoleValidation(catalog);
        verifyNumericAndRangeValidation(catalog);
      }
      System.out.println("L030_STOCK_CATALOG_AUTHORITY_OK");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyConstructorPrechecks(Path catalogPath, String validSha) {
    checkThrows(
        IllegalArgumentException.class,
        () -> new StockBuildCatalog(null, validSha),
        "source == null 必须立即抛出 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> new StockBuildCatalog(catalogPath, null),
        "expected == null 必须立即抛出 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> new StockBuildCatalog(catalogPath, "not-a-sha256"),
        "非 64 位 hex 的 expected 必须立即失败");
    checkThrows(
        IllegalArgumentException.class,
        () -> new StockBuildCatalog(catalogPath, validSha.toUpperCase(Locale.ROOT)),
        "大写十六进制 expected 必须立即失败");
    checkThrows(
        IllegalArgumentException.class,
        () -> new StockBuildCatalog(Path.of("/nonexistent/file.sqlite"), "abc"),
        "非法 expected 必须在文件 I/O 之前失败");
  }

  private static void verifyClassMetadataProjection(StockBuildCatalog catalog) throws Exception {
    SkillCast.Definition def = catalog.ability("WARRIOR", "FireSlash", 1, 70);
    check(def.hasClassConstraint(), "FireSlash 必须保留职业约束 hasClassConstraint() == true");
    check(def.permitsClass("WARRIOR"), "FireSlash 必须允许 WARRIOR");
    check(!def.permitsClass("MAGE"), "FireSlash 必须拒绝 MAGE");
    check("WARRIOR".equals(def.ownerClassType()), "ownerClassType 必须投影为 WARRIOR");
    check(def.usableClassTypes().equals(Set.of("WARRIOR")), "usableClassTypes 必须投影为 {WARRIOR}");
    check(def.minLevelToLearn() == 10, "minLevelToLearn 必须保留为 10");
    check(def.learnInterval() == 3, "learnInterval 必须保留为 3");
    check(def.requiredCharacterLevel(1) == 10L, "1 级技能所需角色等级应为 10");
    check(def.requiredCharacterLevel(2) == 13L, "2 级技能所需角色等级应为 13");
  }

  private static void verifyOverflowProtection(StockBuildCatalog catalog) {
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.ability("WARRIOR", "OverflowSkill", 50000, 1),
        "rank=50000 且 learn_interval=50000 在 1 级角色下必须拒绝（阻止 32 位 int 溢出绕过）");
  }

  private static void verifyNativeRoleValidation(StockBuildCatalog catalog) throws Exception {
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.diagnosticSkills("INVALID_ROLE_XYZ", 70),
        "diagnosticSkills 必须拒绝未知职业");
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.preset("INVALID_ROLE_XYZ"),
        "preset 必须拒绝未知职业");
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.ability("INVALID_ROLE_XYZ", "FireSlash", 1, 70),
        "ability 必须拒绝未知职业");
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.diagnosticSkills("DUP_CLASS", 70),
        "diagnosticSkills 必须拒绝 native_class 中重复的非唯一职业");
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.preset("DUP_CLASS"),
        "preset 必须拒绝 native_class 中重复的非唯一职业");
    check(catalog.diagnosticSkills("WARRIOR", 70).contains("FireSlash"), "合法职业应返回已登记技能");
    check(!catalog.preset("WARRIOR").isBlank(), "合法职业应返回参考卡");
  }

  private static void verifyNumericAndRangeValidation(StockBuildCatalog catalog) {
    String[] badSkills = {
      "BadNegMinLevel",
      "BadNegInterval",
      "BadZeroHits",
      "BadZeroPower",
      "BadNegMp",
      "BadNegCooldown",
      "BadInfPower",
      "BadInfGrowth"
    };
    for (String skillId : badSkills) {
      checkThrows(
          IllegalArgumentException.class,
          () -> catalog.ability("WARRIOR", skillId, 1, 70),
          "非法字段技能 " + skillId + " 必须抛出 IllegalArgumentException");
    }
  }

  private static String createCatalog(Path file) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        var st = conn.createStatement()) {
      st.execute("PRAGMA application_id=" + 0x50313842);
      st.execute("PRAGMA user_version=1");
      st.execute("CREATE TABLE native_class(id TEXT)");
      st.execute("INSERT INTO native_class VALUES('WARRIOR'),('MAGE'),('DUP_CLASS'),('DUP_CLASS')");
      st.execute(
          "CREATE TABLE skill(id TEXT,src TEXT,owner TEXT,min_level INTEGER,max_rank INTEGER,"
              + "learn_interval INTEGER,hits INTEGER,power_rate REAL,power_growth REAL,"
              + "mp REAL,cooldown REAL,element TEXT,physical TEXT)");
      st.execute("CREATE TABLE usable(id TEXT,src TEXT,class_id TEXT)");
      st.execute("CREATE TABLE preset(role TEXT,card TEXT)");

      insertSkill(st, "FireSlash", "s1", "WARRIOR", 10, 20, 3, 1, 180.0, 12.5, 45.0, 6.0, "FIRE", "SLASH");
      insertSkill(st, "OverflowSkill", "s1", "WARRIOR", 1, 60000, 50000, 1, 120.0, 5.0, 10.0, 2.0, "NONE", "SLASH");
      insertSkill(st, "BadNegMinLevel", "s1", "WARRIOR", -1, 10, 2, 1, 100.0, 5.0, 10.0, 2.0, "NONE", "SLASH");
      insertSkill(st, "BadNegInterval", "s1", "WARRIOR", 1, 10, -2, 1, 100.0, 5.0, 10.0, 2.0, "NONE", "SLASH");
      insertSkill(st, "BadZeroHits", "s1", "WARRIOR", 1, 10, 2, 0, 100.0, 5.0, 10.0, 2.0, "NONE", "SLASH");
      insertSkill(st, "BadZeroPower", "s1", "WARRIOR", 1, 10, 2, 1, 0.0, 5.0, 10.0, 2.0, "NONE", "SLASH");
      insertSkill(st, "BadNegMp", "s1", "WARRIOR", 1, 10, 2, 1, 100.0, 5.0, -5.0, 2.0, "NONE", "SLASH");
      insertSkill(st, "BadNegCooldown", "s1", "WARRIOR", 1, 10, 2, 1, 100.0, 5.0, 10.0, -1.0, "NONE", "SLASH");
      st.execute(
          "INSERT INTO skill VALUES('BadInfPower','s1','WARRIOR',1,10,2,1,1e999,5.0,10.0,2.0,'NONE','SLASH')");
      st.execute("INSERT INTO usable VALUES('BadInfPower','s1','WARRIOR')");
      st.execute(
          "INSERT INTO skill VALUES('BadInfGrowth','s1','WARRIOR',1,10,2,1,100.0,-1e999,10.0,2.0,'NONE','SLASH')");
      st.execute("INSERT INTO usable VALUES('BadInfGrowth','s1','WARRIOR')");
      st.execute("INSERT INTO preset VALUES('WARRIOR','[1,\"WARRIOR\",\"Stock\",[[15,[], [],[],[]],[50,[],[],[],[]],[70,[],[],[],[]]]]')");
      st.execute("INSERT INTO preset VALUES('DUP_CLASS','[1,\"DUP_CLASS\",\"Dup\",[[15,[],[],[],[]],[50,[],[],[],[]],[70,[],[],[],[]]]]')");
    }
    byte[] raw = Files.readAllBytes(file);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
  }

  private static void insertSkill(
      Statement st,
      String id,
      String src,
      String owner,
      int minLevel,
      int maxRank,
      int learnInterval,
      int hits,
      double powerRate,
      double powerGrowth,
      double mp,
      double cooldown,
      String element,
      String physical)
      throws SQLException {
    st.execute(
        "INSERT INTO skill VALUES('"
            + id
            + "','"
            + src
            + "','"
            + owner
            + "',"
            + minLevel
            + ","
            + maxRank
            + ","
            + learnInterval
            + ","
            + hits
            + ","
            + powerRate
            + ","
            + powerGrowth
            + ","
            + mp
            + ","
            + cooldown
            + ",'"
            + element
            + "','"
            + physical
            + "')");
    st.execute("INSERT INTO usable VALUES('" + id + "','" + src + "','" + owner + "')");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void checkThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (Throwable actual) {
      if (expected.isInstance(actual)) {
        return;
      }
      throw new AssertionError(
          message + " (expected " + expected.getSimpleName() + ", got " + actual + ")", actual);
    }
    throw new AssertionError(message + " (no exception thrown)");
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      var paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
