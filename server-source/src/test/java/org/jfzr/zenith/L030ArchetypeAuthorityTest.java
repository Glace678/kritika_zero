/* 【模块职责】L030 流派权威核验回归测试：验证 StockBuildCatalog 职业白名单与协同/教练权威入口一致性。
 * 【上游入口与下游输出】独立 main() 入口，仅读写临时 P18 SQLite 目录与公式目录，退出码 0 代表全部断言通过。
 * 【线程模型与不变量】单进程隔离运行，绝不修改线上 jfzr.db 或原版 Resource 文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】扩展流派权威校验规则时在此同步补齐正反例与边界断言。
 */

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
import org.jfzr.feature.zenith.guides.StockBuildCatalog;

public final class L030ArchetypeAuthorityTest {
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

  private static void checkThrowsMessage(
      Class<? extends Throwable> expected,
      String expectedMessageContains,
      String forbiddenMessageContains,
      ThrowingRunnable action,
      String msg) {
    try {
      action.run();
    } catch (Throwable t) {
      if (!expected.isInstance(t)) {
        throw new AssertionError(
            "FAIL (" + msg + "): expected " + expected.getSimpleName() + ", got " + t, t);
      }
      String actual = t.getMessage() == null ? "" : t.getMessage();
      check(
          actual.contains(expectedMessageContains),
          msg + ": expected message containing \"" + expectedMessageContains + "\", got \"" + actual + "\"");
      if (forbiddenMessageContains != null) {
        check(
            !actual.contains(forbiddenMessageContains),
            msg + ": unexpected message containing \"" + forbiddenMessageContains + "\", got \"" + actual + "\"");
      }
      return;
    }
    throw new AssertionError(
        "FAIL (" + msg + "): expected " + expected.getSimpleName() + " but succeeded");
  }

  private static Set<String> buildIdSet(String prefix, int count) {
    Set<String> ids = new LinkedHashSet<>(count);
    for (int i = 0; i < count; i++) {
      ids.add(prefix + i);
    }
    return ids;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l030_archetype_authority_");
    try {
      Path catalogPath = tempDir.resolve("p18_catalog.sqlite");
      String sha = createAuthorityCatalog(catalogPath);
      BuildCoachService coach = createCoach(tempDir);
      var synergy = new BuildcraftSynergyService();

      try (var catalog = new StockBuildCatalog(catalogPath, sha)) {
        verifyCatalogWhitelist(catalog);
        verifySameClassActivation(synergy, coach, catalog);
        verifyCrossClassAndForgedRejection(synergy, coach, catalog);
        verifySameSlotDeduplication(synergy, coach, catalog);
        verifyLevelBoundsFiltering(synergy, coach, catalog);
        verifyRuleRequiredClassBinding(synergy, coach, catalog);
        verifyInputValidation(synergy, coach, catalog);
        verifyArchetypeRuleSinglePassBounds();
      }
      System.out.println("L030_ARCHETYPE_AUTHORITY_TEST_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyCatalogWhitelist(StockBuildCatalog catalog) throws Exception {
    check(catalog.isClassRegistered("WARRIOR"), "WARRIOR should be registered");
    check(catalog.isClassRegistered("MAGE"), "MAGE should be registered");
    check(!catalog.isClassRegistered("ASSASSIN"), "Unregistered class should return false");
    check(!catalog.isClassRegistered("BAD ROLE!"), "Malformed class ID should return false");
    check(!catalog.isClassRegistered(null), "Null class ID should return false");

    check(catalog.isSkillUsableByClass("WARRIOR", "DoubleSlash"), "Warrior can use DoubleSlash");
    check(!catalog.isSkillUsableByClass("WARRIOR", "Fireball"), "Warrior cannot use Mage Fireball");
    check(!catalog.isSkillUsableByClass("WARRIOR", "FAKE_SKILL_999"), "Forged skill rejected");
    check(!catalog.isSkillUsableByClass("WARRIOR", "AmbiguousSkill"), "Ambiguous skill rejected");
    check(catalog.isSkillUsableByClass("MAGE", "Fireball"), "Mage can use Fireball");

    check(
        Optional.of("WEAPON").equals(catalog.resolveEquipSlotForClass("WARRIOR", "Equip_Sword_Myth", 70)),
        "Warrior weapon should resolve to WEAPON slot");
    check(
        catalog.resolveEquipSlotForClass("WARRIOR", "Equip_Staff_Arcane", 70).isEmpty(),
        "Mage staff must not resolve for Warrior");
    check(
        catalog.resolveEquipSlotForClass("WARRIOR", "FAKE_MAGE_STAFF_999", 70).isEmpty(),
        "Forged item must not resolve");
    check(
        catalog.resolveEquipSlotForClass("WARRIOR", "Equip_Ring_Tempest", 49).isEmpty(),
        "Item below min_level must not resolve");
    check(
        Optional.of("RING").equals(catalog.resolveEquipSlotForClass("WARRIOR", "Equip_Ring_Tempest", 50)),
        "Item at exact min_level should resolve");
    check(
        catalog.resolveEquipSlotForClass("WARRIOR", "Equip_Ring_Tempest", 71).isEmpty(),
        "Item above max_level must not resolve");

    Set<String> dedupedWeapons =
        catalog.filterAuthoritativeItemsForClass(
            "WARRIOR", 70, Set.of("Equip_Sword_Myth", "Equip_Sword_Alt"));
    check(dedupedWeapons.size() == 1, "Two weapons in same WEAPON slot must collapse to 1");
    System.out.println("[PASS] StockBuildCatalog read-only whitelist verification");
  }

  private static void verifySameClassActivation(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog)
      throws Exception {
    var bonus = new BuildcraftSynergyService.StatDelta(1200.0, 0.08, 0.25, 3000.0);
    var rule =
        new BuildcraftSynergyService.ArchetypeRule(
            "BLADE_STORM",
            "Blade Storm",
            Set.of("Equip_Sword_Myth", "Equip_Ring_Tempest"),
            2,
            Set.of("DoubleSlash", "Whirlwind"),
            2,
            bonus,
            "WARRIOR");
    Set<String> items = Set.of("Equip_Sword_Myth", "Equip_Ring_Tempest");
    Set<String> skills = Set.of("DoubleSlash", "Whirlwind");

    var acts = synergy.evaluateArchetypesAuthoritative("WARRIOR", 70, items, skills, List.of(rule), catalog);
    var diag = coach.diagnoseArchetypeAuthoritative("WARRIOR", 70, items, skills, rule, catalog);
    check(acts.size() == 1 && acts.getFirst().activated(), "Valid Warrior build must activate");
    check(acts.getFirst().matchedItems() == 2 && acts.getFirst().matchedSkills() == 2, "Matched counts == 2");
    check(acts.getFirst().appliedBonus().attackPower() == 1200.0, "Activation bonus must apply");
    check(
        diag.activated() && diag.matchedItems().size() == 2 && diag.missingItems().isEmpty()
            && diag.matchedSkills().size() == 2 && diag.missingSkills().isEmpty(),
        "Coach diagnosis must match authoritative activation");
    System.out.println("[PASS] Same-class authoritative activation & diagnosis");
  }

  private static void verifyCrossClassAndForgedRejection(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog)
      throws Exception {
    var bonus = new BuildcraftSynergyService.StatDelta(2000.0, 0.10, 0.30, 5000.0);
    var forgedRule =
        new BuildcraftSynergyService.ArchetypeRule(
            "ARCANE_EXPLOIT",
            "Arcane Exploit",
            Set.of("Equip_Staff_Arcane", "FAKE_MAGE_STAFF_999"),
            1,
            Set.of("Fireball"),
            1,
            bonus);
    Set<String> items = Set.of("Equip_Staff_Arcane", "FAKE_MAGE_STAFF_999");
    Set<String> skills = Set.of("Fireball");

    var acts = synergy.evaluateArchetypesAuthoritative("WARRIOR", 70, items, skills, List.of(forgedRule), catalog);
    var diag = coach.diagnoseArchetypeAuthoritative("WARRIOR", 70, items, skills, forgedRule, catalog);
    check(!acts.getFirst().activated(), "Cross-class and forged IDs must not activate for WARRIOR");
    check(acts.getFirst().matchedItems() == 0 && acts.getFirst().matchedSkills() == 0, "All forged/cross-class IDs filtered");
    check(acts.getFirst().appliedBonus().equals(BuildcraftSynergyService.StatDelta.ZERO), "Bonus must be ZERO");
    check(
        !diag.activated() && diag.matchedItems().isEmpty() && diag.matchedSkills().isEmpty(),
        "Coach diagnosis must report activated=false and empty matched lists");
    System.out.println("[PASS] Cross-class & forged ID rejection");
  }

  private static void verifySameSlotDeduplication(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog)
      throws Exception {
    var bonus = new BuildcraftSynergyService.StatDelta(1500.0, 0.05, 0.15, 1000.0);
    var dualWeaponRule =
        new BuildcraftSynergyService.ArchetypeRule(
            "DOUBLE_WEAPON_STACK",
            "Double Weapon Stack",
            Set.of("Equip_Sword_Myth", "Equip_Sword_Alt"),
            2,
            Set.of(),
            0,
            bonus,
            "WARRIOR");
    Set<String> twoWeapons = Set.of("Equip_Sword_Myth", "Equip_Sword_Alt");

    var acts =
        synergy.evaluateArchetypesAuthoritative("WARRIOR", 70, twoWeapons, Set.of(), List.of(dualWeaponRule), catalog);
    var diag =
        coach.diagnoseArchetypeAuthoritative("WARRIOR", 70, twoWeapons, Set.of(), dualWeaponRule, catalog);
    check(!acts.getFirst().activated() && acts.getFirst().matchedItems() == 1,
        "Same WEAPON slot must only count 1 item");
    check(acts.getFirst().appliedBonus().equals(BuildcraftSynergyService.StatDelta.ZERO),
        "Stacked same-slot items must not grant bonus");
    check(!diag.activated() && diag.matchedItems().size() == 1 && diag.missingItems().size() == 1,
        "Coach diagnosis must reflect 1 matched and 1 missing for same-slot stacking");
    System.out.println("[PASS] Same-slot equipment deduplication");
  }

  private static void verifyLevelBoundsFiltering(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog)
      throws Exception {
    var bonus = new BuildcraftSynergyService.StatDelta(1000.0, 0.05, 0.10, 500.0);
    var rule =
        new BuildcraftSynergyService.ArchetypeRule(
            "TEMPEST_SET",
            "Tempest Set",
            Set.of("Equip_Sword_Myth", "Equip_Ring_Tempest"),
            2,
            Set.of("DoubleSlash"),
            1,
            bonus,
            "WARRIOR");
    Set<String> items = Set.of("Equip_Sword_Myth", "Equip_Ring_Tempest");
    Set<String> skills = Set.of("DoubleSlash");

    var lowActs = synergy.evaluateArchetypesAuthoritative("WARRIOR", 40, items, skills, List.of(rule), catalog);
    var lowDiag = coach.diagnoseArchetypeAuthoritative("WARRIOR", 40, items, skills, rule, catalog);
    check(!lowActs.getFirst().activated() && lowActs.getFirst().matchedItems() == 1,
        "Level 40 character must not count min_level=50 ring");
    check(
        !lowDiag.activated()
            && lowDiag.matchedItems().equals(List.of("Equip_Sword_Myth"))
            && lowDiag.missingItems().equals(List.of("Equip_Ring_Tempest")),
        "Coach must report min_level=50 ring as missing at level 40");

    var okActs = synergy.evaluateArchetypesAuthoritative("WARRIOR", 50, items, skills, List.of(rule), catalog);
    var okDiag = coach.diagnoseArchetypeAuthoritative("WARRIOR", 50, items, skills, rule, catalog);
    check(okActs.getFirst().activated() && okDiag.activated(),
        "Level 50 character must activate when meeting min_level=50");
    System.out.println("[PASS] Character level bounds filtering");
  }

  private static void verifyRuleRequiredClassBinding(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog)
      throws Exception {
    var bonus = new BuildcraftSynergyService.StatDelta(800.0, 0.04, 0.10, 1200.0);
    var mageOnlyRule =
        new BuildcraftSynergyService.ArchetypeRule(
            "MAGE_AMULET_PACT",
            "Mage Amulet Pact",
            Set.of("Equip_Amulet_Shared"),
            1,
            Set.of(),
            0,
            bonus,
            "MAGE");
    Set<String> sharedItem = Set.of("Equip_Amulet_Shared");

    var warriorActs =
        synergy.evaluateArchetypesAuthoritative("WARRIOR", 70, sharedItem, Set.of(), List.of(mageOnlyRule), catalog);
    var warriorDiag =
        coach.diagnoseArchetypeAuthoritative("WARRIOR", 70, sharedItem, Set.of(), mageOnlyRule, catalog);
    check(!warriorActs.getFirst().activated()
        && warriorActs.getFirst().appliedBonus().equals(BuildcraftSynergyService.StatDelta.ZERO),
        "WARRIOR must not activate MAGE-bound rule even with shared item");
    check(!warriorDiag.activated(), "Coach must also report activated=false for mismatched rule class");

    var mageActs =
        synergy.evaluateArchetypesAuthoritative("MAGE", 70, sharedItem, Set.of(), List.of(mageOnlyRule), catalog);
    var mageDiag =
        coach.diagnoseArchetypeAuthoritative("MAGE", 70, sharedItem, Set.of(), mageOnlyRule, catalog);
    check(mageActs.getFirst().activated() && mageDiag.activated(),
        "MAGE must activate MAGE-bound rule with valid shared item");
    System.out.println("[PASS] Rule requiredClassId binding verification");
  }

  private static void verifyInputValidation(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog) {
    var bonus = new BuildcraftSynergyService.StatDelta(100.0, 0.01, 0.05, 100.0);
    var rule =
        new BuildcraftSynergyService.ArchetypeRule(
            "VALID_RULE", "Valid Rule", Set.of("Equip_Sword_Myth"), 1, Set.of(), 0, bonus);

    checkThrows(
        IllegalArgumentException.class,
        () -> synergy.evaluateArchetypesAuthoritative("UNKNOWN", 70, Set.of(), Set.of(), List.of(rule), catalog),
        "Unregistered role must be rejected");
    checkThrows(
        IllegalArgumentException.class,
        () -> synergy.evaluateArchetypesAuthoritative("WARRIOR", 0, Set.of(), Set.of(), List.of(rule), catalog),
        "Level 0 must be rejected");
    checkThrows(
        IllegalArgumentException.class,
        () -> synergy.evaluateArchetypesAuthoritative("WARRIOR", 151, Set.of(), Set.of(), List.of(rule), catalog),
        "Level 151 must be rejected");
    checkThrows(
        IllegalArgumentException.class,
        () -> synergy.evaluateArchetypesAuthoritative("WARRIOR", 70, Set.of(), Set.of(), List.of(rule), null),
        "Null catalog must be rejected");
    checkThrows(
        IllegalArgumentException.class,
        () -> coach.diagnoseArchetypeAuthoritative("WARRIOR", 70, Set.of(), Set.of(), rule, null),
        "Null catalog in coach must be rejected");
    checkThrows(
        IllegalArgumentException.class,
        () -> new BuildcraftSynergyService.ArchetypeRule(
            "BAD RULE!", "Bad", Set.of("Equip_Sword_Myth"), 1, Set.of(), 0, bonus),
        "Malformed archetypeId must be rejected");
    checkThrows(
        IllegalArgumentException.class,
        () -> new BuildcraftSynergyService.ArchetypeRule(
            "VALID_ID", "Bad Class", Set.of("Equip_Sword_Myth"), 1, Set.of(), 0, bonus, "BAD CLASS!"),
        "Malformed requiredClassId must be rejected");
    System.out.println("[PASS] Authoritative input and native ID validation");
  }

  private static void verifyArchetypeRuleSinglePassBounds() {
    var bonus = new BuildcraftSynergyService.StatDelta(100.0, 0.01, 0.05, 100.0);
    Set<String> items65 = buildIdSet("Item_", BuildcraftSynergyService.MAX_RULE_REQUIRED_IDS + 1);
    Set<String> items129 = buildIdSet("Item_", BuildcraftSynergyService.MAX_EQUIPPED_SKILLS + 1);
    String expectedItemErr =
        "requiredItems exceeds max size " + BuildcraftSynergyService.MAX_RULE_REQUIRED_IDS;
    String expectedSkillErr =
        "requiredSkills exceeds max size " + BuildcraftSynergyService.MAX_RULE_REQUIRED_IDS;
    String wrongErr = "ids exceeds max size " + BuildcraftSynergyService.MAX_EQUIPPED_SKILLS;

    checkThrowsMessage(
        IllegalArgumentException.class,
        expectedItemErr,
        wrongErr,
        () -> new BuildcraftSynergyService.ArchetypeRule(
            "OVER_65", "Over 65", items65, 1, Set.of(), 0, bonus),
        "65 requiredItems must report requiredItems exceeds max size 64");
    checkThrowsMessage(
        IllegalArgumentException.class,
        expectedItemErr,
        wrongErr,
        () -> new BuildcraftSynergyService.ArchetypeRule(
            "OVER_129", "Over 129", items129, 1, Set.of(), 0, bonus),
        "129 requiredItems must report requiredItems exceeds max size 64 instead of ids 128");
    checkThrowsMessage(
        IllegalArgumentException.class,
        expectedSkillErr,
        wrongErr,
        () -> new BuildcraftSynergyService.ArchetypeRule(
            "OVER_SKILLS_65", "Over 65", Set.of(), 0, items65, 1, bonus),
        "65 requiredSkills must report requiredSkills exceeds max size 64");
    checkThrowsMessage(
        IllegalArgumentException.class,
        expectedSkillErr,
        wrongErr,
        () -> new BuildcraftSynergyService.ArchetypeRule(
            "OVER_SKILLS_129", "Over 129", Set.of(), 0, items129, 1, bonus),
        "129 requiredSkills must report requiredSkills exceeds max size 64 instead of ids 128");

    Set<String> items64 = buildIdSet("Item_", BuildcraftSynergyService.MAX_RULE_REQUIRED_IDS);
    var exactMaxRule =
        new BuildcraftSynergyService.ArchetypeRule(
            " EXACT_64 ", "Exact 64", items64, 64, null, 0, bonus, " WARRIOR ");
    check("EXACT_64".equals(exactMaxRule.archetypeId()), "archetypeId whitespace must be stripped");
    check("WARRIOR".equals(exactMaxRule.requiredClassId()), "requiredClassId whitespace must be stripped");
    check(exactMaxRule.requiredItems().size() == 64, "64 valid requiredItems must be preserved");
    check(exactMaxRule.requiredSkills().isEmpty(), "null requiredSkills must normalize to empty set");

    var unrestricted =
        new BuildcraftSynergyService.ArchetypeRule("ANY_CLASS", "Any", null, 0, Set.of(), 0, bonus, null);
    check(unrestricted.requiredClassId() == null && unrestricted.requiredItems().isEmpty(),
        "null requiredClassId and null requiredItems must be allowed");

    checkThrows(
        IllegalArgumentException.class,
        () -> new BuildcraftSynergyService.ArchetypeRule(
            "BAD_ITEM", "Bad", Set.of("DROP TABLE;"), 1, Set.of(), 0, bonus),
        "Invalid format ID in requiredItems must be rejected");
    checkThrows(
        IllegalArgumentException.class,
        () -> new BuildcraftSynergyService.ArchetypeRule(
            "BAD_SKILL", "Bad", Set.of(), 0, Set.of("BAD SKILL!"), 1, bonus),
        "Invalid format ID in requiredSkills must be rejected");
    check(
        BuildcraftSynergyService.isValidId("Equip_Sword.01")
            && BuildcraftSynergyService.isValidNativeId("Equip_Sword.01")
            && !BuildcraftSynergyService.isValidId("BAD ID!")
            && !BuildcraftSynergyService.isValidId(null),
        "isValidId must delegate consistently to isValidNativeId");
    System.out.println("[PASS] ArchetypeRule single-pass bounds and ID validation");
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

  private static String createAuthorityCatalog(Path file) throws Exception {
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
              + "('Whirlwind','s1','WARRIOR',10,10,2,1,2.0,6.0),"
              + "('Fireball','s2','MAGE',1,10,2,1,1.8,4.0),"
              + "('AmbiguousSkill','s1','WARRIOR',1,10,2,1,1.2,2.0),"
              + "('AmbiguousSkill','s3','WARRIOR',1,10,2,1,1.2,2.0)");
      st.execute("CREATE TABLE usable(id TEXT,src TEXT,class_id TEXT)");
      st.execute(
          "INSERT INTO usable VALUES"
              + "('DoubleSlash','s1','WARRIOR'),"
              + "('Whirlwind','s1','WARRIOR'),"
              + "('Fireball','s2','MAGE'),"
              + "('AmbiguousSkill','s1','WARRIOR')");
      st.execute("CREATE TABLE item(id TEXT,part TEXT,category TEXT,min_level INTEGER,max_level INTEGER)");
      st.execute(
          "INSERT INTO item VALUES"
              + "('Equip_Sword_Myth','WEAPON','SWORD',1,70),"
              + "('Equip_Sword_Alt','WEAPON','SWORD',1,70),"
              + "('Equip_Ring_Tempest','RING','ACCESSORY',50,70),"
              + "('Equip_Staff_Arcane','WEAPON','STAFF',1,70),"
              + "('Equip_Amulet_Shared','NECKLACE','SHARED_ACC',1,70)");
      st.execute("CREATE TABLE class_link(class_id TEXT,kind TEXT,target TEXT)");
      st.execute(
          "INSERT INTO class_link VALUES"
              + "('WARRIOR','category','SWORD'),"
              + "('WARRIOR','category','ACCESSORY'),"
              + "('WARRIOR','category','SHARED_ACC'),"
              + "('MAGE','category','STAFF'),"
              + "('MAGE','category','SHARED_ACC')");
    }
    byte[] raw = Files.readAllBytes(file);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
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
