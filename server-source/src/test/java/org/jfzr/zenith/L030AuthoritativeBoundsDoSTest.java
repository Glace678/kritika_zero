/* 【模块职责】L030 权威入口与原表白名单双层前置限流回归测试，防止 SQLite 查询放大 DoS。
 * 【上游入口与下游输出】独立 main() 入口，验证 BuildcraftSynergyService、BuildCoachService 与 StockBuildCatalog 边界契约。
 * 【线程模型与不变量】单进程隔离运行，仅使用临时目录构造最小只读攻略库与公式目录，不触碰线上数据库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整权威入口或白名单上限常量时须同步更新本测试的正反边界断言。
 */

package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.combat.FormulaTables;
import org.jfzr.feature.zenith.BuildCoachService;
import org.jfzr.feature.zenith.BuildcraftSynergyService;
import org.jfzr.feature.zenith.BuildcraftSynergyService.ArchetypeActivation;
import org.jfzr.feature.zenith.BuildcraftSynergyService.ArchetypeRule;
import org.jfzr.feature.zenith.BuildcraftSynergyService.StatDelta;
import org.jfzr.feature.zenith.guides.StockBuildCatalog;

public final class L030AuthoritativeBoundsDoSTest {
  private static final StatDelta SAMPLE_BONUS = new StatDelta(500.0, 0.05, 0.10, 1000.0);
  private static final long FAST_FAIL_MS = 50L;
  private static final String MAX_LEN_ITEM_ID =
      "I" + "a".repeat(BuildcraftSynergyService.MAX_ID_LENGTH - 1);
  private static final String MAX_LEN_SKILL_ID =
      "S" + "b".repeat(BuildcraftSynergyService.MAX_ID_LENGTH - 1);

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkThrowsFast(
      long maxElapsedMs,
      String expectedField,
      String expectedLimit,
      ThrowingRunnable action,
      String msg) {
    long startNs = System.nanoTime();
    try {
      action.run();
    } catch (Throwable t) {
      long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
      if (!(t instanceof IllegalArgumentException)) {
        throw new AssertionError(
            "FAIL (" + msg + "): expected IllegalArgumentException, got " + t, t);
      }
      String detail = t.getMessage() == null ? "" : t.getMessage();
      check(
          detail.contains(expectedField) && detail.contains(expectedLimit),
          msg
              + " message must contain '"
              + expectedField
              + "' and '"
              + expectedLimit
              + "', got: "
              + detail);
      check(
          elapsedMs <= maxElapsedMs,
          msg + " rejected too slowly: " + elapsedMs + "ms > " + maxElapsedMs + "ms");
      return;
    }
    throw new AssertionError("FAIL (" + msg + "): expected IllegalArgumentException but succeeded");
  }

  private static Set<String> buildIdSet(String prefix, int count) {
    Set<String> ids = new LinkedHashSet<>(count);
    for (int i = 0; i < count; i++) {
      ids.add(prefix + i);
    }
    return ids;
  }

  private static List<ArchetypeRule> buildRuleList(int count) {
    List<ArchetypeRule> rules = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      rules.add(
          new ArchetypeRule(
              "ARCH_" + i,
              "Archetype " + i,
              Set.of("Equip_Sword_Myth"),
              1,
              Set.of("DoubleSlash"),
              1,
              SAMPLE_BONUS,
              "WARRIOR"));
    }
    return rules;
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l030_auth_bounds_dos_");
    try {
      Path catalogPath = tempDir.resolve("p18_catalog.sqlite");
      String sha = createAuthorityCatalog(catalogPath);
      BuildCoachService coach = createCoach(tempDir);
      BuildcraftSynergyService synergy = new BuildcraftSynergyService();

      try (StockBuildCatalog catalog = new StockBuildCatalog(catalogPath, sha)) {
        // Warm up JIT / classloading on valid tiny call before measuring latency
        catalog.filterAuthoritativeItemsForClass("WARRIOR", 70, Set.of("Equip_Sword_Myth"));
        catalog.filterAuthoritativeSkillsForClass("WARRIOR", Set.of("DoubleSlash"));

        verifyOffByOneAndIdLengthRejections(synergy, coach, catalog);
        verifyLargeCollectionDoSRejections(synergy, coach, catalog);
        verifyExactBoundariesPass(synergy, coach, catalog);
        verifyBackwardCompatibility(catalog);
      }
      System.out.println("L030_AUTHORITATIVE_BOUNDS_DOS_TEST_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyOffByOneAndIdLengthRejections(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog) {
    ArchetypeRule rule =
        new ArchetypeRule(
            "BLADE_STORM",
            "Blade Storm",
            Set.of("Equip_Sword_Myth"),
            1,
            Set.of("DoubleSlash"),
            1,
            SAMPLE_BONUS,
            "WARRIOR");

    Set<String> items65 = buildIdSet("Item_", BuildcraftSynergyService.MAX_EQUIPPED_ITEMS + 1);
    Set<String> skills129 = buildIdSet("Skill_", BuildcraftSynergyService.MAX_EQUIPPED_SKILLS + 1);
    List<ArchetypeRule> rules65 = buildRuleList(BuildcraftSynergyService.MAX_RULES + 1);
    String tooLongItem = "I".repeat(BuildcraftSynergyService.MAX_ID_LENGTH + 1);
    String tooLongSkill = "S".repeat(BuildcraftSynergyService.MAX_ID_LENGTH + 1);

    checkThrowsFast(
        FAST_FAIL_MS,
        "equippedItemIds",
        "64",
        () ->
            synergy.evaluateArchetypesAuthoritative(
                "WARRIOR", 70, items65, Set.of(), List.of(rule), catalog),
        "evaluateArchetypesAuthoritative 65 items");
    checkThrowsFast(
        FAST_FAIL_MS,
        "equippedItemIds",
        "64",
        () ->
            synergy.evaluateArchetypesAuthoritative(
                "WARRIOR", 70, items65, Set.of(), List.of(), catalog),
        "evaluateArchetypesAuthoritative 65 items with empty rules");
    checkThrowsFast(
        FAST_FAIL_MS,
        "equippedSkillIds",
        "128",
        () ->
            synergy.evaluateArchetypesAuthoritative(
                "WARRIOR", 70, Set.of(), skills129, List.of(rule), catalog),
        "evaluateArchetypesAuthoritative 129 skills");
    checkThrowsFast(
        FAST_FAIL_MS,
        "rules",
        "64",
        () ->
            synergy.evaluateArchetypesAuthoritative(
                "WARRIOR", 70, Set.of(), Set.of(), rules65, catalog),
        "evaluateArchetypesAuthoritative 65 rules");
    checkThrowsFast(
        FAST_FAIL_MS,
        "equippedItemIds",
        "128",
        () ->
            synergy.evaluateArchetypesAuthoritative(
                "WARRIOR", 70, Set.of(tooLongItem), Set.of(), List.of(rule), catalog),
        "evaluateArchetypesAuthoritative 129-char item ID");
    checkThrowsFast(
        FAST_FAIL_MS,
        "equippedSkillIds",
        "128",
        () ->
            synergy.evaluateArchetypesAuthoritative(
                "WARRIOR", 70, Set.of(), Set.of(tooLongSkill), List.of(rule), catalog),
        "evaluateArchetypesAuthoritative 129-char skill ID");

    checkThrowsFast(
        FAST_FAIL_MS,
        "equippedItems",
        "64",
        () ->
            coach.diagnoseArchetypeAuthoritative(
                "WARRIOR", 70, items65, Set.of(), rule, catalog),
        "diagnoseArchetypeAuthoritative 65 items");
    checkThrowsFast(
        FAST_FAIL_MS,
        "equippedSkills",
        "128",
        () ->
            coach.diagnoseArchetypeAuthoritative(
                "WARRIOR", 70, Set.of(), skills129, rule, catalog),
        "diagnoseArchetypeAuthoritative 129 skills");
    checkThrowsFast(
        FAST_FAIL_MS,
        "equippedItems",
        "128",
        () ->
            coach.diagnoseArchetypeAuthoritative(
                "WARRIOR", 70, Set.of(tooLongItem), Set.of(), rule, catalog),
        "diagnoseArchetypeAuthoritative 129-char item ID");
    checkThrowsFast(
        FAST_FAIL_MS,
        "equippedSkills",
        "128",
        () ->
            coach.diagnoseArchetypeAuthoritative(
                "WARRIOR", 70, Set.of(), Set.of(tooLongSkill), rule, catalog),
        "diagnoseArchetypeAuthoritative 129-char skill ID");

    checkThrowsFast(
        FAST_FAIL_MS,
        "itemIds",
        "64",
        () -> catalog.filterAuthoritativeItemsForClass("WARRIOR", 70, items65),
        "filterAuthoritativeItemsForClass 65 items");
    checkThrowsFast(
        FAST_FAIL_MS,
        "itemIds",
        "128",
        () -> catalog.filterAuthoritativeItemsForClass("WARRIOR", 70, Set.of(tooLongItem)),
        "filterAuthoritativeItemsForClass 129-char item ID");
    checkThrowsFast(
        FAST_FAIL_MS,
        "skillIds",
        "128",
        () -> catalog.filterAuthoritativeSkillsForClass("WARRIOR", skills129),
        "filterAuthoritativeSkillsForClass 129 skills");
    checkThrowsFast(
        FAST_FAIL_MS,
        "skillIds",
        "128",
        () -> catalog.filterAuthoritativeSkillsForClass("WARRIOR", Set.of(tooLongSkill)),
        "filterAuthoritativeSkillsForClass 129-char skill ID");
    System.out.println("[PASS] Off-by-one and 129-char ID rejections across all 4 authoritative APIs");
  }

  private static void verifyLargeCollectionDoSRejections(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog) {
    ArchetypeRule rule =
        new ArchetypeRule(
            "DOS_GUARD",
            "DoS Guard",
            Set.of("Equip_Sword_Myth"),
            1,
            Set.of("DoubleSlash"),
            1,
            SAMPLE_BONUS,
            "WARRIOR");

    Set<String> fiveThousandItems = buildIdSet("FakeItem_", 5000);
    Set<String> fiveThousandSkills = buildIdSet("FakeSkill_", 5000);

    checkThrowsFast(
        FAST_FAIL_MS,
        "equippedItemIds",
        "64",
        () ->
            synergy.evaluateArchetypesAuthoritative(
                "WARRIOR", 70, fiveThousandItems, fiveThousandSkills, List.of(rule), catalog),
        "evaluateArchetypesAuthoritative 5000 items + 5000 skills");
    checkThrowsFast(
        FAST_FAIL_MS,
        "equippedSkillIds",
        "128",
        () ->
            synergy.evaluateArchetypesAuthoritative(
                "WARRIOR", 70, Set.of("Equip_Sword_Myth"), fiveThousandSkills, List.of(rule), catalog),
        "evaluateArchetypesAuthoritative 5000 skills");
    checkThrowsFast(
        FAST_FAIL_MS,
        "equippedItems",
        "64",
        () ->
            coach.diagnoseArchetypeAuthoritative(
                "WARRIOR", 70, fiveThousandItems, fiveThousandSkills, rule, catalog),
        "diagnoseArchetypeAuthoritative 5000 items + 5000 skills");
    checkThrowsFast(
        FAST_FAIL_MS,
        "equippedSkills",
        "128",
        () ->
            coach.diagnoseArchetypeAuthoritative(
                "WARRIOR", 70, Set.of("Equip_Sword_Myth"), fiveThousandSkills, rule, catalog),
        "diagnoseArchetypeAuthoritative 5000 skills");
    checkThrowsFast(
        FAST_FAIL_MS,
        "itemIds",
        "64",
        () -> catalog.filterAuthoritativeItemsForClass("WARRIOR", 70, fiveThousandItems),
        "filterAuthoritativeItemsForClass 5000 items");
    checkThrowsFast(
        FAST_FAIL_MS,
        "skillIds",
        "128",
        () -> catalog.filterAuthoritativeSkillsForClass("WARRIOR", fiveThousandSkills),
        "filterAuthoritativeSkillsForClass 5000 skills");
    System.out.println("[PASS] 5,000-element DoS collections rejected within " + FAST_FAIL_MS + "ms");
  }

  private static void verifyExactBoundariesPass(
      BuildcraftSynergyService synergy, BuildCoachService coach, StockBuildCatalog catalog)
      throws Exception {
    Set<String> items64 = new LinkedHashSet<>(BuildcraftSynergyService.MAX_EQUIPPED_ITEMS);
    items64.add("Equip_Sword_Myth");
    items64.add(" " + MAX_LEN_ITEM_ID + " ");
    for (int i = 0; items64.size() < BuildcraftSynergyService.MAX_EQUIPPED_ITEMS; i++) {
      items64.add("FillerItem_" + i);
    }

    Set<String> skills128 = new LinkedHashSet<>(BuildcraftSynergyService.MAX_EQUIPPED_SKILLS);
    skills128.add("DoubleSlash");
    skills128.add(" " + MAX_LEN_SKILL_ID + " ");
    for (int i = 0; skills128.size() < BuildcraftSynergyService.MAX_EQUIPPED_SKILLS; i++) {
      skills128.add("FillerSkill_" + i);
    }

    Set<String> filteredItems =
        catalog.filterAuthoritativeItemsForClass("WARRIOR", 70, items64);
    check(
        filteredItems.equals(Set.of("Equip_Sword_Myth", MAX_LEN_ITEM_ID)),
        "64 items with 128-char valid item must pass filterAuthoritativeItemsForClass");

    Set<String> filteredSkills =
        catalog.filterAuthoritativeSkillsForClass("WARRIOR", skills128);
    check(
        filteredSkills.equals(Set.of("DoubleSlash", MAX_LEN_SKILL_ID)),
        "128 skills with 128-char valid skill must pass filterAuthoritativeSkillsForClass");

    ArchetypeRule boundaryRule =
        new ArchetypeRule(
            "BOUNDARY_ARCH",
            "Boundary Archetype",
            Set.of("Equip_Sword_Myth", MAX_LEN_ITEM_ID),
            2,
            Set.of("DoubleSlash", MAX_LEN_SKILL_ID),
            2,
            SAMPLE_BONUS,
            "WARRIOR");

    List<ArchetypeRule> rules64 = new ArrayList<>(BuildcraftSynergyService.MAX_RULES);
    rules64.add(boundaryRule);
    for (int i = 1; i < BuildcraftSynergyService.MAX_RULES; i++) {
      rules64.add(
          new ArchetypeRule(
              "EXTRA_" + i,
              "Extra " + i,
              Set.of("Equip_Sword_Myth"),
              1,
              Set.of("DoubleSlash"),
              1,
              SAMPLE_BONUS,
              "WARRIOR"));
    }

    List<ArchetypeActivation> activations =
        synergy.evaluateArchetypesAuthoritative("WARRIOR", 70, items64, skills128, rules64, catalog);
    check(
        activations.size() == BuildcraftSynergyService.MAX_RULES
            && activations.getFirst().activated()
            && activations.getFirst().matchedItems() == 2
            && activations.getFirst().matchedSkills() == 2,
        "Exact boundary (64 items, 128 skills, 128-char IDs, 64 rules) must pass synergy");

    var diagnosis =
        coach.diagnoseArchetypeAuthoritative(
            "WARRIOR", 70, items64, skills128, boundaryRule, catalog);
    check(
        diagnosis.activated()
            && diagnosis.matchedItems().size() == 2
            && diagnosis.missingItems().isEmpty()
            && diagnosis.matchedSkills().size() == 2
            && diagnosis.missingSkills().isEmpty(),
        "Exact boundary (64 items, 128 skills, 128-char IDs) must pass coach");
    System.out.println("[PASS] Exact boundaries (64 items, 128 skills, 128-char IDs, 64 rules) accepted");
  }

  private static void verifyBackwardCompatibility(StockBuildCatalog catalog) throws Exception {
    check(
        catalog.filterAuthoritativeItemsForClass("WARRIOR", 70, null).isEmpty(),
        "null itemIds must return empty Set.of()");
    check(
        catalog.filterAuthoritativeItemsForClass("WARRIOR", 70, Set.of()).isEmpty(),
        "empty itemIds must return empty Set.of()");
    check(
        catalog.filterAuthoritativeSkillsForClass("WARRIOR", null).isEmpty(),
        "null skillIds must return empty Set.of()");
    check(
        catalog.filterAuthoritativeSkillsForClass("WARRIOR", Set.of()).isEmpty(),
        "empty skillIds must return empty Set.of()");

    try {
      catalog.filterAuthoritativeItemsForClass("UNKNOWN_ROLE", 70, Set.of());
      throw new AssertionError("Expected IllegalArgumentException for unknown role with empty items");
    } catch (IllegalArgumentException expected) {
      // expected
    }
    try {
      catalog.filterAuthoritativeSkillsForClass("UNKNOWN_ROLE", Set.of());
      throw new AssertionError("Expected IllegalArgumentException for unknown role with empty skills");
    } catch (IllegalArgumentException expected) {
      // expected
    }
    System.out.println("[PASS] Backward compatibility checks");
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
      st.execute("INSERT INTO native_class VALUES('WARRIOR')");
      st.execute(
          "CREATE TABLE skill(id TEXT,src TEXT,owner TEXT,min_level INTEGER,max_rank INTEGER,"
              + "learn_interval INTEGER,hits INTEGER,power_rate REAL,cooldown REAL)");
      st.execute(
          "INSERT INTO skill VALUES"
              + "('DoubleSlash','s1','WARRIOR',1,10,2,1,1.5,3.0),"
              + "('"
              + MAX_LEN_SKILL_ID
              + "','s1','WARRIOR',1,10,2,1,1.5,3.0)");
      st.execute("CREATE TABLE usable(id TEXT,src TEXT,class_id TEXT)");
      st.execute(
          "INSERT INTO usable VALUES"
              + "('DoubleSlash','s1','WARRIOR'),"
              + "('"
              + MAX_LEN_SKILL_ID
              + "','s1','WARRIOR')");
      st.execute("CREATE TABLE item(id TEXT,part TEXT,category TEXT,min_level INTEGER,max_level INTEGER)");
      st.execute(
          "INSERT INTO item VALUES"
              + "('Equip_Sword_Myth','WEAPON','SWORD',1,70),"
              + "('"
              + MAX_LEN_ITEM_ID
              + "','RING','ACCESSORY',1,70)");
      st.execute("CREATE TABLE class_link(class_id TEXT,kind TEXT,target TEXT)");
      st.execute(
          "INSERT INTO class_link VALUES"
              + "('WARRIOR','category','SWORD'),"
              + "('WARRIOR','category','ACCESSORY')");
    }
    byte[] raw = Files.readAllBytes(file);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
