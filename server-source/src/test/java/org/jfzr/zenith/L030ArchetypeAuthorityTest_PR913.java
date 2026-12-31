// 【模块职责】L030 流派权威核验回归测试：覆盖 StockBuildCatalog 只读职业白名单与协同/教练权威求值。
// 【上下游】独立 main() 入口，构造隔离临时 P18 SQLite 目录并验证 BuildcraftSynergyService 与 BuildCoachService。
// 【不变量】单进程隔离运行，仅操作临时目录并在退出前清理，绝不触碰线上 jfzr.db 或原版资产。
// 【修改指南】扩展职业归属、槽位去重或等级上下界契约时，同步补齐正反例与跨服务一致性断言。
package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jfzr.combat.FormulaTables;
import org.jfzr.feature.zenith.BuildCoachService;
import org.jfzr.feature.zenith.BuildcraftSynergyService;
import org.jfzr.feature.zenith.BuildcraftSynergyService.ArchetypeRule;
import org.jfzr.feature.zenith.BuildcraftSynergyService.StatDelta;
import org.jfzr.feature.zenith.guides.StockBuildCatalog;

public final class L030ArchetypeAuthorityTest_PR913 {
  private static final StatDelta BONUS = new StatDelta(1200.0, 0.08, 0.25, 3000.0);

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
    Path tempDir = Files.createTempDirectory("l030_archetype_authority_");
    try {
      Path catalogPath = tempDir.resolve("p18_catalog.sqlite");
      String sha = createP18Catalog(catalogPath);
      BuildCoachService coach = createCoach(tempDir);
      BuildcraftSynergyService synergy = new BuildcraftSynergyService();

      try (StockBuildCatalog catalog = new StockBuildCatalog(catalogPath, sha)) {
        verifyCatalogWhitelistApis(catalog);
        verifyLegitimateSameClassActivation(synergy, coach, catalog);
        verifyCrossClassAndForgedIdRejection(synergy, coach, catalog);
        verifyRuleRequiredClassMismatch(synergy, coach, catalog);
        verifySameSlotDeduplicationPreventsStacking(synergy, coach, catalog);
        verifyLevelBoundsExcludeIneligibleItems(synergy, coach, catalog);
        verifyBoundaryAndRegexValidation(synergy, coach, catalog);
      }
      System.out.println("L030_ARCHETYPE_AUTHORITY_TEST_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyCatalogWhitelistApis(StockBuildCatalog catalog) throws Exception {
    check(catalog.isClassRegistered("WARRIOR"), "WARRIOR 应为已注册原版职业");
    check(catalog.isClassRegistered("MAGE"), "MAGE 应为已注册原版职业");
    check(!catalog.isClassRegistered("UNKNOWN_CLASS"), "未知职业应返回 false");
    check(!catalog.isClassRegistered(null), "null 职业应返回 false");
    check(!catalog.isClassRegistered("BAD ID!"), "非法格式职业应返回 false");

    check(catalog.isSkillUsableByClass("WARRIOR", "DoubleSlash"), "战士应可使用 DoubleSlash");
    check(!catalog.isSkillUsableByClass("WARRIOR", "ArcaneBolt"), "战士不可使用法师技能 ArcaneBolt");
    check(!catalog.isSkillUsableByClass("WARRIOR", "FAKE_SKILL_999"), "伪造技能应返回 false");
    check(!catalog.isSkillUsableByClass("WARRIOR", "AMBIGUOUS_SKILL"), "同名多义技能应被拒绝");

    check(
        Optional.of("WEAPON").equals(
            catalog.resolveEquipSlotForClass("WARRIOR", "Equip_Sword_Myth", 70)),
        "70 级战士应可穿戴 Equip_Sword_Myth (WEAPON)");
    check(
        catalog.resolveEquipSlotForClass("WARRIOR", "Equip_Sword_Myth", 30).isEmpty(),
        "30 级低于 min_level=50 应返回 empty");
    check(
        catalog.resolveEquipSlotForClass("WARRIOR", "Equip_Staff_Arcane", 70).isEmpty(),
        "战士不可穿戴法师法杖");
    check(
        catalog.resolveEquipSlotForClass("WARRIOR", "FAKE_MAGE_STAFF_999", 70).isEmpty(),
        "伪造装备 ID 应返回 empty");
    check(
        catalog.resolveEquipSlotForClass("WARRIOR", "AMBIGUOUS_ITEM", 70).isEmpty(),
        "同名多义物品应返回 empty");
    System.out.println("[PASS] StockBuildCatalog 只读职业白名单接口核验通过");
  }

  private static void verifyLegitimateSameClassActivation(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog)
      throws Exception {
    ArchetypeRule rule =
        new ArchetypeRule(
            "BLADE_STORM",
            "Blade Storm",
            Set.of("Equip_Sword_Myth", "Equip_Ring_Tempest"),
            2,
            Set.of("DoubleSlash", "Whirlwind"),
            2,
            BONUS,
            "WARRIOR");
    Set<String> items = Set.of("Equip_Sword_Myth", "Equip_Ring_Tempest");
    Set<String> skills = Set.of("DoubleSlash", "Whirlwind");

    var acts =
        synergy.evaluateArchetypesAuthoritative("WARRIOR", 70, items, skills, List.of(rule), catalog);
    var diag =
        coach.diagnoseArchetypeAuthoritative("WARRIOR", 70, items, skills, rule, catalog);

    check(acts.size() == 1 && acts.get(0).activated(), "本职业合法装备与技能应激活流派");
    check(acts.get(0).matchedItems() == 2 && acts.get(0).matchedSkills() == 2, "匹配件数应为 2/2");
    check(acts.get(0).appliedBonus().equals(BONUS), "激活后应应用完整流派加成");
    check(diag.activated() && diag.missingItems().isEmpty() && diag.missingSkills().isEmpty(),
        "教练权威诊断应与协同求值一致返回已激活");
    check(
        diag.matchedItems().equals(List.of("Equip_Ring_Tempest", "Equip_Sword_Myth"))
            && diag.matchedSkills().equals(List.of("DoubleSlash", "Whirlwind")),
        "教练诊断匹配列表应包含全部合法装备与技能");
    System.out.println("[PASS] 本职业合法装备与技能正常激活流派");
  }

  private static void verifyCrossClassAndForgedIdRejection(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog)
      throws Exception {
    ArchetypeRule forgedAndCrossRule =
        new ArchetypeRule(
            "FORGED_MAGE_EXPLOIT",
            "Forged Mage Exploit",
            Set.of("Equip_Staff_Arcane", "FAKE_MAGE_STAFF_999"),
            1,
            Set.of("ArcaneBolt"),
            1,
            BONUS);
    Set<String> forgedItems = Set.of("Equip_Staff_Arcane", "FAKE_MAGE_STAFF_999");
    Set<String> crossSkills = Set.of("ArcaneBolt");

    var acts =
        synergy.evaluateArchetypesAuthoritative(
            "WARRIOR", 70, forgedItems, crossSkills, List.of(forgedAndCrossRule), catalog);
    var diag =
        coach.diagnoseArchetypeAuthoritative(
            "WARRIOR", 70, forgedItems, crossSkills, forgedAndCrossRule, catalog);

    check(acts.size() == 1 && !acts.get(0).activated(), "战士传入法师法杖与伪造 ID 不可激活");
    check(acts.get(0).matchedItems() == 0 && acts.get(0).matchedSkills() == 0,
        "跨职业与伪造装备/技能匹配数必须为 0");
    check(acts.get(0).appliedBonus().equals(StatDelta.ZERO), "未激活时加成必须为 ZERO");
    check(!diag.activated() && diag.matchedItems().isEmpty() && diag.matchedSkills().isEmpty(),
        "教练诊断必须过滤跨职业与伪造 ID 且不得计入 matched");
    System.out.println("[PASS] 跨职业装备/技能与伪造 ID (FAKE_MAGE_STAFF_999) 被权威链路拦截");
  }

  private static void verifyRuleRequiredClassMismatch(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog)
      throws Exception {
    ArchetypeRule mageOnlyRule =
        new ArchetypeRule(
            "MAGE_RING_MASTERY",
            "Mage Ring Mastery",
            Set.of("Equip_Ring_Tempest"),
            1,
            Set.of(),
            0,
            BONUS,
            "MAGE");
    Set<String> sharedRing = Set.of("Equip_Ring_Tempest");

    var warriorActs =
        synergy.evaluateArchetypesAuthoritative(
            "WARRIOR", 70, sharedRing, Set.of(), List.of(mageOnlyRule), catalog);
    var warriorDiag =
        coach.diagnoseArchetypeAuthoritative(
            "WARRIOR", 70, sharedRing, Set.of(), mageOnlyRule, catalog);
    check(!warriorActs.get(0).activated() && warriorActs.get(0).appliedBonus().equals(StatDelta.ZERO),
        "规则声明 requiredClassId=MAGE 时战士不得激活");
    check(!warriorDiag.activated(), "教练诊断在规则职业不匹配时也必须返回 activated=false");

    var mageActs =
        synergy.evaluateArchetypesAuthoritative(
            "MAGE", 70, sharedRing, Set.of(), List.of(mageOnlyRule), catalog);
    var mageDiag =
        coach.diagnoseArchetypeAuthoritative(
            "MAGE", 70, sharedRing, Set.of(), mageOnlyRule, catalog);
    check(mageActs.get(0).activated() && mageDiag.activated(),
        "同职业 MAGE 穿戴通用戒指应正常激活 MAGE 专属规则");
    System.out.println("[PASS] 规则 requiredClassId 职业归属约束校验通过");
  }

  private static void verifySameSlotDeduplicationPreventsStacking(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog)
      throws Exception {
    ArchetypeRule dualWeaponRule =
        new ArchetypeRule(
            "DUAL_WEAPON_STACK",
            "Dual Weapon Stack",
            Set.of("Equip_Sword_Myth", "Equip_Sword_Backup"),
            2,
            Set.of(),
            0,
            BONUS,
            "WARRIOR");
    Set<String> twoWeapons = new LinkedHashSet<>(List.of("Equip_Sword_Myth", "Equip_Sword_Backup"));

    Set<String> filtered = catalog.filterAuthoritativeItemsForClass("WARRIOR", 70, twoWeapons);
    check(filtered.size() == 1, "同一 WEAPON 槽位传入两把合法武器仅允许生效 1 件");

    var acts =
        synergy.evaluateArchetypesAuthoritative(
            "WARRIOR", 70, twoWeapons, Set.of(), List.of(dualWeaponRule), catalog);
    var diag =
        coach.diagnoseArchetypeAuthoritative(
            "WARRIOR", 70, twoWeapons, Set.of(), dualWeaponRule, catalog);

    check(!acts.get(0).activated() && acts.get(0).matchedItems() == 1
        && acts.get(0).appliedBonus().equals(StatDelta.ZERO),
        "同槽位两把武器不可凑齐 2 件激活流派");
    check(!diag.activated() && diag.matchedItems().size() == 1 && diag.missingItems().size() == 1,
        "教练诊断同槽位仅计入 1 件且报告 1 件缺失");
    System.out.println("[PASS] 同装备槽位去重阻止多件武器叠层");
  }

  private static void verifyLevelBoundsExcludeIneligibleItems(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog)
      throws Exception {
    ArchetypeRule rule =
        new ArchetypeRule(
            "HIGH_LEVEL_SWORD",
            "High Level Sword",
            Set.of("Equip_Sword_Myth"),
            1,
            Set.of("DoubleSlash"),
            1,
            BONUS,
            "WARRIOR");
    Set<String> items = Set.of("Equip_Sword_Myth");
    Set<String> skills = Set.of("DoubleSlash");

    var lowLvActs =
        synergy.evaluateArchetypesAuthoritative(
            "WARRIOR", 30, items, skills, List.of(rule), catalog);
    var lowLvDiag =
        coach.diagnoseArchetypeAuthoritative("WARRIOR", 30, items, skills, rule, catalog);
    check(!lowLvActs.get(0).activated() && lowLvActs.get(0).matchedItems() == 0,
        "角色等级 30 低于装备 min_level=50 时该装备必须被剔除");
    check(!lowLvDiag.activated() && lowLvDiag.matchedItems().isEmpty()
        && lowLvDiag.missingItems().equals(List.of("Equip_Sword_Myth")),
        "教练诊断在等级不足时不得计入高等级装备");

    var overLvActs =
        synergy.evaluateArchetypesAuthoritative(
            "WARRIOR", 120, items, skills, List.of(rule), catalog);
    check(!overLvActs.get(0).activated() && overLvActs.get(0).matchedItems() == 0,
        "角色等级 120 超过装备 max_level=100 时该装备必须被剔除");
    System.out.println("[PASS] 角色等级上下界校验生效");
  }

  private static void verifyBoundaryAndRegexValidation(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog) {
    ArchetypeRule validRule =
        new ArchetypeRule("VALID_RULE", "Valid", Set.of("Equip_Sword_Myth"), 1, Set.of(), 0, BONUS);

    checkThrows(
        IllegalArgumentException.class,
        () -> synergy.evaluateArchetypesAuthoritative("UNKNOWN", 70, Set.of(), Set.of(), List.of(), catalog),
        "未注册职业即使规则列表为空也应抛 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> synergy.evaluateArchetypesAuthoritative("WARRIOR", 0, Set.of(), Set.of(), List.of(validRule), catalog),
        "characterLevel=0 应被拒绝");
    checkThrows(
        IllegalArgumentException.class,
        () -> synergy.evaluateArchetypesAuthoritative("WARRIOR", 151, Set.of(), Set.of(), List.of(validRule), catalog),
        "characterLevel=151 应被拒绝");
    checkThrows(
        IllegalArgumentException.class,
        () -> synergy.evaluateArchetypesAuthoritative("WARRIOR", 70, Set.of(), Set.of(), List.of(validRule), null),
        "null catalog 应被拒绝");
    checkThrows(
        IllegalArgumentException.class,
        () -> coach.diagnoseArchetypeAuthoritative("WARRIOR", 70, Set.of(), Set.of(), validRule, null),
        "BuildCoachService null catalog 应被拒绝");
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeRule("BAD ID!", "Bad", Set.of("Equip_Sword_Myth"), 1, Set.of(), 0, BONUS),
        "非法正则 archetypeId 应被拒绝");
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeRule("GOOD_ID", "Bad Item", Set.of("DROP TABLE;"), 1, Set.of(), 0, BONUS),
        "非法正则 requiredItems ID 应被拒绝");
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeRule("GOOD_ID", "Bad Class", Set.of("Equip_Sword_Myth"), 1, Set.of(), 0, BONUS, "BAD CLASS!"),
        "非法正则 requiredClassId 应被拒绝");
    System.out.println("[PASS] 边界参数与静态 ID 正则校验通过");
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

  private static String createP18Catalog(Path file) throws Exception {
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
              + "('DoubleSlash','s1','WARRIOR',1,10,2,1,1.5,3.0),"
              + "('Whirlwind','s1','WARRIOR',15,10,2,1,2.2,6.0),"
              + "('ArcaneBolt','s2','MAGE',1,10,2,1,1.8,2.5),"
              + "('AMBIGUOUS_SKILL','s1','WARRIOR',1,10,2,1,1.0,1.0),"
              + "('AMBIGUOUS_SKILL','s2','WARRIOR',1,10,2,1,1.0,1.0)");
      st.execute("CREATE TABLE usable(id TEXT,src TEXT,class_id TEXT)");
      st.execute(
          "INSERT INTO usable VALUES"
              + "('DoubleSlash','s1','WARRIOR'),"
              + "('Whirlwind','s1','WARRIOR'),"
              + "('ArcaneBolt','s2','MAGE'),"
              + "('AMBIGUOUS_SKILL','s1','WARRIOR')");
      st.execute("CREATE TABLE item(id TEXT,part TEXT,category TEXT,min_level INTEGER,max_level INTEGER)");
      st.execute(
          "INSERT INTO item VALUES"
              + "('Equip_Sword_Myth','WEAPON','SWORD',50,100),"
              + "('Equip_Sword_Backup','WEAPON','SWORD',50,100),"
              + "('Equip_Ring_Tempest','RING','ACCESSORY',1,150),"
              + "('Equip_Staff_Arcane','WEAPON','STAFF',50,100),"
              + "('AMBIGUOUS_ITEM','WEAPON','SWORD',1,150),"
              + "('AMBIGUOUS_ITEM','WEAPON','SWORD',1,150)");
      st.execute("CREATE TABLE class_link(class_id TEXT,kind TEXT,target TEXT)");
      st.execute(
          "INSERT INTO class_link VALUES"
              + "('WARRIOR','category','SWORD'),"
              + "('WARRIOR','category','ACCESSORY'),"
              + "('MAGE','category','STAFF'),"
              + "('MAGE','category','ACCESSORY')");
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
