package org.jfzr.zenith;

import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;
import org.jfzr.combat.SkillCast;
import org.jfzr.feature.zenith.guides.StockBuildCatalog;

public final class L030StockCatalogAuthorityTest_PR939 {
  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError(message);
    }
  }

  private static void checkThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (Throwable ex) {
      if (expected.isInstance(ex)) {
        return;
      }
      throw new AssertionError(
          message + " (expected " + expected.getSimpleName() + ", got " + ex + ")", ex);
    }
    throw new AssertionError(message + " (expected " + expected.getSimpleName() + ", nothing thrown)");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l030-stock-catalog-");
    try {
      Path catalogPath = dir.resolve("catalog.sqlite");
      String sha = createFixtureCatalog(catalogPath);
      verifyConstructorPreChecks(catalogPath, sha);
      try (var catalog = new StockBuildCatalog(catalogPath, sha)) {
        verifyClassMetadataProjection(catalog);
        verifyOverflowBypassRejected(catalog);
        verifyRoleValidation(catalog);
        verifyNumericBoundsAndFiniteness(catalog);
      }
      System.out.println("[PASS] L030StockCatalogAuthorityTest_PR939");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyConstructorPreChecks(Path catalogPath, String validSha) {
    checkThrows(
        IllegalArgumentException.class,
        () -> new StockBuildCatalog(null, validSha),
        "null source must fail immediately with IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> new StockBuildCatalog(catalogPath, null),
        "null expected SHA-256 must fail immediately with IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> new StockBuildCatalog(catalogPath, "not-a-sha"),
        "short non-hex expected SHA-256 must fail immediately");
    checkThrows(
        IllegalArgumentException.class,
        () -> new StockBuildCatalog(catalogPath, "A".repeat(64)),
        "uppercase 64-char expected SHA-256 must fail immediately");
    checkThrows(
        IllegalArgumentException.class,
        () -> new StockBuildCatalog(catalogPath, "g".repeat(64)),
        "non-hex 64-char expected SHA-256 must fail immediately");
  }

  private static void verifyClassMetadataProjection(StockBuildCatalog catalog) throws Exception {
    SkillCast.Definition def = catalog.ability("WARRIOR", "FireSlash", 1, 70);
    check(def.hasClassConstraint(), "FireSlash must retain class constraint");
    check(def.permitsClass("WARRIOR"), "FireSlash must permit WARRIOR");
    check(!def.permitsClass("MAGE"), "FireSlash must reject MAGE");
    check("WARRIOR".equals(def.ownerClassType()), "ownerClassType must match native owner");
    check(def.usableClassTypes().equals(Set.of("WARRIOR")), "usableClassTypes must match usable table");
    check(def.minLevelToLearn() == 10, "minLevelToLearn must be preserved");
    check(def.learnInterval() == 3, "learnInterval must be preserved");
    check(def.requiredCharacterLevel(2) == 13L, "requiredCharacterLevel(2) must equal 13");
  }

  private static void verifyOverflowBypassRejected(StockBuildCatalog catalog) {
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.ability("WARRIOR", "OverflowSlash", 50000, 1),
        "rank=50000 learn_interval=50000 at level 1 must not wrap int and bypass level check");
  }

  private static void verifyRoleValidation(StockBuildCatalog catalog) {
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.diagnosticSkills("INVALID_ROLE_XYZ", 70),
        "diagnosticSkills must reject unknown role");
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.preset("INVALID_ROLE_XYZ"),
        "preset must reject unknown role");
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.ability("INVALID_ROLE_XYZ", "FireSlash", 1, 70),
        "ability must reject unknown role");
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.diagnosticSkills("AMBIG_ROLE", 70),
        "diagnosticSkills must reject ambiguous native_class role");
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.preset("AMBIG_ROLE"),
        "preset must reject ambiguous native_class role");
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.diagnosticSkills(null, 70),
        "diagnosticSkills must reject null role");
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.preset("bad role!"),
        "preset must reject unsafe role ID");
  }

  private static void verifyNumericBoundsAndFiniteness(StockBuildCatalog catalog) {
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
    for (String badSkill : badSkills) {
      checkThrows(
          IllegalArgumentException.class,
          () -> catalog.ability("WARRIOR", badSkill, 1, 70),
          "ability must reject invalid numeric skill: " + badSkill);
    }
  }

  private static String createFixtureCatalog(Path file) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        var st = conn.createStatement()) {
      st.execute("PRAGMA application_id=" + 0x50313842);
      st.execute("PRAGMA user_version=1");
      st.execute("CREATE TABLE native_class(id TEXT)");
      st.execute("INSERT INTO native_class VALUES('WARRIOR')");
      st.execute("INSERT INTO native_class VALUES('MAGE')");
      st.execute("INSERT INTO native_class VALUES('AMBIG_ROLE')");
      st.execute("INSERT INTO native_class VALUES('AMBIG_ROLE')");

      st.execute("""
          CREATE TABLE skill(
            id TEXT, src TEXT, owner TEXT,
            min_level INTEGER, max_rank INTEGER, learn_interval INTEGER,
            hits INTEGER, power_rate REAL, power_growth REAL,
            mp REAL, cooldown REAL, element TEXT, physical TEXT)
          """);
      st.execute("""
          INSERT INTO skill VALUES
          ('FireSlash','s1','WARRIOR',10,20,3,1,240.0,15.0,30.0,6.0,'Fire','Slash'),
          ('OverflowSlash','s1','WARRIOR',1,60000,50000,1,150.0,10.0,10.0,2.0,'Fire','Slash'),
          ('BadNegMinLevel','s1','WARRIOR',-1,10,2,1,150.0,10.0,10.0,2.0,'Fire','Slash'),
          ('BadNegInterval','s1','WARRIOR',1,10,-2,1,150.0,10.0,10.0,2.0,'Fire','Slash'),
          ('BadZeroHits','s1','WARRIOR',1,10,2,0,150.0,10.0,10.0,2.0,'Fire','Slash'),
          ('BadZeroPower','s1','WARRIOR',1,10,2,1,0.0,10.0,10.0,2.0,'Fire','Slash'),
          ('BadNegMp','s1','WARRIOR',1,10,2,1,150.0,10.0,-1.0,2.0,'Fire','Slash'),
          ('BadNegCooldown','s1','WARRIOR',1,10,2,1,150.0,10.0,10.0,-0.5,'Fire','Slash'),
          ('BadInfPower','s1','WARRIOR',1,10,2,1,1e999,10.0,10.0,2.0,'Fire','Slash'),
          ('BadInfGrowth','s1','WARRIOR',1,10,2,1,150.0,1e999,10.0,2.0,'Fire','Slash')
          """);

      st.execute("CREATE TABLE usable(id TEXT, src TEXT, class_id TEXT)");
      st.execute("""
          INSERT INTO usable VALUES
          ('FireSlash','s1','WARRIOR'),
          ('OverflowSlash','s1','WARRIOR'),
          ('BadNegMinLevel','s1','WARRIOR'),
          ('BadNegInterval','s1','WARRIOR'),
          ('BadZeroHits','s1','WARRIOR'),
          ('BadZeroPower','s1','WARRIOR'),
          ('BadNegMp','s1','WARRIOR'),
          ('BadNegCooldown','s1','WARRIOR'),
          ('BadInfPower','s1','WARRIOR'),
          ('BadInfGrowth','s1','WARRIOR')
          """);

      st.execute("CREATE TABLE preset(role TEXT, card TEXT)");
      st.execute("INSERT INTO preset VALUES('WARRIOR','[1,\"WARRIOR\",\"Ref\",[]]')");
      st.execute("INSERT INTO preset VALUES('AMBIG_ROLE','[1,\"AMBIG_ROLE\",\"Ref\",[]]')");
    }
    byte[] raw = Files.readAllBytes(file);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
