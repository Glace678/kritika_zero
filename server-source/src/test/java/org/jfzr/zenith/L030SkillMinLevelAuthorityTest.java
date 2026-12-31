// 【模块职责】L030 等级感知技能白名单权威回归测试：验证 StockBuildCatalog 与协同/教练权威入口对 skill.min_level 的严格校验。
// 【上下游】独立 main() 入口，构造临时 P18 SQLite 目录与公式目录，覆盖越级拦截、达标放行、异常数据防御与两参兼容。
// 【线程模型与不变量】单进程隔离运行，仅读写临时目录并在退出前清理，绝不触碰线上 jfzr.db 或原版资产。
// 【修改指南】执行 python3 server-source/build.py 后以 java org.jfzr.zenith.L030SkillMinLevelAuthorityTest 运行验证。
package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.jfzr.combat.FormulaTables;
import org.jfzr.feature.zenith.BuildCoachService;
import org.jfzr.feature.zenith.BuildcraftSynergyService;
import org.jfzr.feature.zenith.BuildcraftSynergyService.ArchetypeRule;
import org.jfzr.feature.zenith.BuildcraftSynergyService.StatDelta;
import org.jfzr.feature.zenith.guides.StockBuildCatalog;

public final class L030SkillMinLevelAuthorityTest {
  private static final StatDelta BONUS = new StatDelta(1500.0, 0.08, 0.25, 3200.0);

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String msg) {
    try {
      action.run();
    } catch (Throwable t) {
      if (expected.isInstance(t)) {
        return;
      }
      throw new AssertionError(
          "FAIL (" + msg + "): expected " + expected.getSimpleName() + ", got " + t, t);
    }
    throw new AssertionError(
        "FAIL (" + msg + "): expected " + expected.getSimpleName() + " but succeeded");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l030_skill_min_level_");
    try {
      Path catalogPath = tempDir.resolve("p18_catalog.sqlite");
      String sha = createCatalog(catalogPath);
      BuildCoachService coach = createCoach(tempDir);
      BuildcraftSynergyService synergy = new BuildcraftSynergyService();

      try (StockBuildCatalog catalog = new StockBuildCatalog(catalogPath, sha)) {
        verifyDirectLevelAwareApis(catalog);
        verifyAuthoritativeServicesBlockUnderlevelSkill(synergy, coach, catalog);
        verifyAuthoritativeServicesAllowEligibleLevel(synergy, coach, catalog);
        verifyCorruptedMinLevelSafelyRejected(synergy, coach, catalog);
        verifyInvalidLevelAndRoleThrow(catalog);
        verifyTwoArgBackwardCompatibility(catalog);
      }
      System.out.println("L030_SKILL_MIN_LEVEL_AUTHORITY_TEST_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyDirectLevelAwareApis(StockBuildCatalog catalog) throws Exception {
    check(
        !catalog.isSkillUsableByClass("WARRIOR", "AwakenSlash60", 1),
        "1 级战士不可使用 min_level=60 的 AwakenSlash60");
    check(
        !catalog.isSkillUsableByClass("WARRIOR", "AwakenSlash60", 59),
        "59 级战士不可使用 min_level=60 的 AwakenSlash60");
    check(
        catalog.isSkillUsableByClass("WARRIOR", "AwakenSlash60", 60),
        "60 级战士应可使用 min_level=60 的 AwakenSlash60");
    check(
        catalog.isSkillUsableByClass("WARRIOR", "AwakenSlash60", 70),
        "70 级战士应可使用 min_level=60 的 AwakenSlash60");
    check(
        catalog.isSkillUsableByClass("WARRIOR", "BasicStrike0", 1),
        "min_level=0 的合法技能在 1 级应可用");
    check(
        !catalog.isSkillUsableByClass("WARRIOR", "MageNova60", 70),
        "70 级战士不可使用法师技能 MageNova60");
    check(
        !catalog.isSkillUsableByClass("WARRIOR", "AmbiguousAwaken60", 70),
        "同名多义技能即使等级达标也应被拒绝");

    Set<String> lv1 =
        catalog.filterAuthoritativeSkillsForClass(
            "WARRIOR", 1, Set.of("AwakenSlash60", "BasicStrike0", "DoubleSlash"));
    check(
        lv1.equals(Set.of("BasicStrike0", "DoubleSlash")),
        "1 级白名单过滤应剔除 AwakenSlash60 并保留 0/1 级技能，实际=" + lv1);

    Set<String> lv59 =
        catalog.filterAuthoritativeSkillsForClass(
            "WARRIOR", 59, Set.of("AwakenSlash60", "DoubleSlash"));
    check(lv59.equals(Set.of("DoubleSlash")), "59 级白名单过滤应剔除 AwakenSlash60，实际=" + lv59);

    Set<String> lv60 =
        catalog.filterAuthoritativeSkillsForClass(
            "WARRIOR", 60, Set.of("AwakenSlash60", "DoubleSlash", "MageNova60"));
    check(
        lv60.equals(Set.of("AwakenSlash60", "DoubleSlash")),
        "60 级白名单过滤应放行 AwakenSlash60 并拒绝跨职业技能，实际=" + lv60);

    Set<String> lv70 =
        catalog.filterAuthoritativeSkillsForClass("WARRIOR", 70, Set.of("AwakenSlash60"));
    check(lv70.equals(Set.of("AwakenSlash60")), "70 级白名单过滤应放行 AwakenSlash60");
    System.out.println("[PASS] 等级感知技能白名单直调接口核验通过");
  }

  private static void verifyAuthoritativeServicesBlockUnderlevelSkill(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog)
      throws Exception {
    ArchetypeRule awakenRule =
        new ArchetypeRule(
            "AWAKEN_SLASH_ARCHETYPE",
            "Awaken Slash Archetype",
            Set.of("Equip_Sword_Lv1"),
            1,
            Set.of("AwakenSlash60"),
            1,
            BONUS,
            "WARRIOR");
    Set<String> items = Set.of("Equip_Sword_Lv1");
    Set<String> skills = Set.of("AwakenSlash60");

    for (int level : new int[] {1, 59}) {
      var acts =
          synergy.evaluateArchetypesAuthoritative(
              "WARRIOR", level, items, skills, List.of(awakenRule), catalog);
      var diag =
          coach.diagnoseArchetypeAuthoritative("WARRIOR", level, items, skills, awakenRule, catalog);
      check(
          acts.size() == 1 && !acts.getFirst().activated(),
          level + " 级战士提交 AwakenSlash60 不得激活流派");
      check(
          acts.getFirst().matchedSkills() == 0,
          level + " 级战士未达 min_level=60 的技能不得计入 matchedSkills");
      check(
          acts.getFirst().appliedBonus().equals(StatDelta.ZERO),
          level + " 级越级提交时加成必须为 ZERO");
      check(
          !diag.activated()
              && diag.matchedSkills().isEmpty()
              && diag.missingSkills().equals(List.of("AwakenSlash60")),
          level + " 级教练权威诊断必须返回 activated=false 并将 AwakenSlash60 列为缺失技能");
    }
    System.out.println("[PASS] 1 级与 59 级角色越级提交 min_level=60 技能被协同与教练权威入口拦截");
  }

  private static void verifyAuthoritativeServicesAllowEligibleLevel(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog)
      throws Exception {
    ArchetypeRule awakenRule =
        new ArchetypeRule(
            "AWAKEN_SLASH_ARCHETYPE",
            "Awaken Slash Archetype",
            Set.of("Equip_Sword_Lv1"),
            1,
            Set.of("AwakenSlash60"),
            1,
            BONUS,
            "WARRIOR");
    Set<String> items = Set.of("Equip_Sword_Lv1");
    Set<String> skills = Set.of("AwakenSlash60");

    for (int level : new int[] {60, 70}) {
      var acts =
          synergy.evaluateArchetypesAuthoritative(
              "WARRIOR", level, items, skills, List.of(awakenRule), catalog);
      var diag =
          coach.diagnoseArchetypeAuthoritative("WARRIOR", level, items, skills, awakenRule, catalog);
      check(
          acts.size() == 1 && acts.getFirst().activated() && acts.getFirst().matchedSkills() == 1,
          level + " 级合法战士应正常激活流派");
      check(
          acts.getFirst().appliedBonus().equals(BONUS),
          level + " 级合法战士激活后应应用完整流派加成");
      check(
          diag.activated()
              && diag.matchedSkills().equals(List.of("AwakenSlash60"))
              && diag.missingSkills().isEmpty(),
          level + " 级教练权威诊断应返回 activated=true 且 AwakenSlash60 在匹配列表中");
    }
    System.out.println("[PASS] 60 级与 70 级合法角色正常激活流派");
  }

  private static void verifyCorruptedMinLevelSafelyRejected(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog)
      throws Exception {
    String[] invalidSkills = {"BadNegMinLevel", "BadNullMinLevel", "BadTextMinLevel", "BadRealMinLevel"};
    for (String id : invalidSkills) {
      check(
          !catalog.isSkillUsableByClass("WARRIOR", id, 70),
          "异常 min_level 技能 " + id + " 必须被安全拒绝而非放行或抛 NPE");
    }
    Set<String> filtered =
        catalog.filterAuthoritativeSkillsForClass("WARRIOR", 70, Set.of(invalidSkills));
    check(filtered.isEmpty(), "所有异常 min_level 技能应全部被过滤为空集合，实际=" + filtered);

    ArchetypeRule corruptedRule =
        new ArchetypeRule(
            "CORRUPTED_SKILL_RULE",
            "Corrupted Skill Rule",
            Set.of(),
            0,
            Set.of("BadNegMinLevel", "BadNullMinLevel"),
            1,
            BONUS,
            "WARRIOR");
    var acts =
        synergy.evaluateArchetypesAuthoritative(
            "WARRIOR", 70, Set.of(), Set.of("BadNegMinLevel", "BadNullMinLevel"), List.of(corruptedRule), catalog);
    var diag =
        coach.diagnoseArchetypeAuthoritative(
            "WARRIOR", 70, Set.of(), Set.of("BadNegMinLevel", "BadNullMinLevel"), corruptedRule, catalog);
    check(!acts.getFirst().activated() && acts.getFirst().matchedSkills() == 0, "异常 min_level 技能不得激活流派");
    check(!diag.activated() && diag.matchedSkills().isEmpty(), "教练诊断对异常 min_level 技能不得计入匹配");
    System.out.println("[PASS] min_level 为负数、NULL、非数字或浮点数的异常数据被安全拒绝");
  }

  private static void verifyInvalidLevelAndRoleThrow(StockBuildCatalog catalog) {
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.isSkillUsableByClass("WARRIOR", "DoubleSlash", 0),
        "isSkillUsableByClass(level=0) 必须抛 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.isSkillUsableByClass("WARRIOR", "DoubleSlash", 151),
        "isSkillUsableByClass(level=151) 必须抛 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.filterAuthoritativeSkillsForClass("WARRIOR", 0, Set.of("DoubleSlash")),
        "filterAuthoritativeSkillsForClass(level=0) 必须抛 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.filterAuthoritativeSkillsForClass("WARRIOR", 151, Set.of("DoubleSlash")),
        "filterAuthoritativeSkillsForClass(level=151) 必须抛 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.filterAuthoritativeSkillsForClass("WARRIOR", 0, Set.of()),
        "filterAuthoritativeSkillsForClass 空集合且 level=0 也必须抛 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.isSkillUsableByClass("UNKNOWN_ROLE", "DoubleSlash", 60),
        "未知职业调用带等级 isSkillUsableByClass 必须抛 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> catalog.filterAuthoritativeSkillsForClass("UNKNOWN_ROLE", 60, Set.of("DoubleSlash")),
        "未知职业调用带等级 filterAuthoritativeSkillsForClass 必须抛 IllegalArgumentException");
    System.out.println("[PASS] 非法 level（0/151）与未知职业参数校验通过");
  }

  private static void verifyTwoArgBackwardCompatibility(StockBuildCatalog catalog) throws Exception {
    check(
        catalog.isSkillUsableByClass("WARRIOR", "AwakenSlash60"),
        "既有两参数 isSkillUsableByClass 保持仅校验职业归属");
    Set<String> legacyFiltered =
        catalog.filterAuthoritativeSkillsForClass(
            "WARRIOR", Set.of("AwakenSlash60", "DoubleSlash", "MageNova60"));
    check(
        legacyFiltered.equals(Set.of("AwakenSlash60", "DoubleSlash")),
        "既有两参数 filterAuthoritativeSkillsForClass 保持向后兼容，实际=" + legacyFiltered);
    System.out.println("[PASS] 两参数旧接口向后兼容性核验通过");
  }

  private static BuildCoachService createCoach(Path dir) throws Exception {
    Path coachRes = Files.createDirectories(dir.resolve("coach_res"));
    Path resourceMinimal = Path.of("resource-minimal/Common/Script/Formula");
    Path dstFormula = Files.createDirectories(coachRes.resolve("Common/Script/Formula"));
    try (var stream = Files.list(resourceMinimal)) {
      for (Path lua : stream.toList()) {
        if (Files.isRegularFile(lua)) {
          Files.copy(lua, dstFormula.resolve(lua.getFileName()));
        }
      }
    }
    Path stageDir = Files.createDirectories(coachRes.resolve("Common/Database/Stage"));
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<Root><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate/></item></StageDifficultySettings></Root>");
    return new BuildCoachService(FormulaTables.load(coachRes));
  }

  private static String createCatalog(Path file) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        var st = conn.createStatement()) {
      st.execute("PRAGMA application_id=" + 0x50313842);
      st.execute("PRAGMA user_version=1");
      st.execute("CREATE TABLE native_class(id TEXT)");
      st.execute("INSERT INTO native_class VALUES('WARRIOR'),('MAGE')");
      st.execute(
          "CREATE TABLE skill(id TEXT,src TEXT,owner TEXT,min_level INTEGER,max_rank INTEGER,"
              + "learn_interval INTEGER,hits INTEGER,power_rate REAL,cooldown REAL)");
      st.execute(
          "INSERT INTO skill VALUES"
              + "('BasicStrike0','s1','WARRIOR',0,10,2,1,1.0,2.0),"
              + "('DoubleSlash','s1','WARRIOR',1,10,2,1,1.5,3.0),"
              + "('AwakenSlash60','s1','WARRIOR',60,5,2,1,5.0,15.0),"
              + "('MageNova60','s2','MAGE',60,5,2,1,4.8,14.0),"
              + "('AmbiguousAwaken60','s1','WARRIOR',60,5,2,1,3.0,10.0),"
              + "('AmbiguousAwaken60','s3','WARRIOR',60,5,2,1,3.0,10.0),"
              + "('BadNegMinLevel','s1','WARRIOR',-5,10,2,1,1.5,3.0),"
              + "('BadNullMinLevel','s1','WARRIOR',NULL,10,2,1,1.5,3.0),"
              + "('BadTextMinLevel','s1','WARRIOR','sixty',10,2,1,1.5,3.0),"
              + "('BadRealMinLevel','s1','WARRIOR',10.5,10,2,1,1.5,3.0)");
      st.execute("CREATE TABLE usable(id TEXT,src TEXT,class_id TEXT)");
      st.execute(
          "INSERT INTO usable VALUES"
              + "('BasicStrike0','s1','WARRIOR'),"
              + "('DoubleSlash','s1','WARRIOR'),"
              + "('AwakenSlash60','s1','WARRIOR'),"
              + "('MageNova60','s2','MAGE'),"
              + "('AmbiguousAwaken60','s1','WARRIOR'),"
              + "('BadNegMinLevel','s1','WARRIOR'),"
              + "('BadNullMinLevel','s1','WARRIOR'),"
              + "('BadTextMinLevel','s1','WARRIOR'),"
              + "('BadRealMinLevel','s1','WARRIOR')");
      st.execute("CREATE TABLE item(id TEXT,part TEXT,category TEXT,min_level INTEGER,max_level INTEGER)");
      st.execute("INSERT INTO item VALUES('Equip_Sword_Lv1','WEAPON','SWORD',1,70)");
      st.execute("CREATE TABLE class_link(class_id TEXT,kind TEXT,target TEXT)");
      st.execute("INSERT INTO class_link VALUES('WARRIOR','category','SWORD')");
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
