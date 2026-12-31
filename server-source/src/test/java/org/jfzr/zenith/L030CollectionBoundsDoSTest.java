/* 【模块职责】L030 专项回归测试：验证协同与教练服务的集合规模上限、单条 ID 长度上限与重复规则 ID 拦截。
 * 【上游入口与下游输出】独立 main() 入口，直接调用 BuildcraftSynergyService 与 BuildCoachService，退出码 0 表示全部通过。
 * 【线程模型与不变量】无状态内存测试，仅使用临时目录加载公式表，绝不触碰线上数据库或原版资源。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整集合边界常量时需同步更新本测试的边界正反例断言。
 */

package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.combat.FormulaTables;
import org.jfzr.feature.zenith.BuildCoachService;
import org.jfzr.feature.zenith.BuildcraftSynergyService;
import org.jfzr.feature.zenith.BuildcraftSynergyService.ArchetypeActivation;
import org.jfzr.feature.zenith.BuildcraftSynergyService.ArchetypeRule;
import org.jfzr.feature.zenith.BuildcraftSynergyService.StatDelta;

public final class L030CollectionBoundsDoSTest {
  private static final StatDelta SAMPLE_BONUS = new StatDelta(500.0, 0.05, 0.10, 1000.0);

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
      Class<? extends Throwable> expected, long maxElapsedMs, ThrowingRunnable action, String msg) {
    long startNs = System.nanoTime();
    try {
      action.run();
    } catch (Throwable t) {
      long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
      if (!expected.isInstance(t)) {
        throw new AssertionError(
            "FAIL (" + msg + "): 期望 " + expected.getSimpleName() + ", 实际 " + t, t);
      }
      check(
          elapsedMs <= maxElapsedMs,
          msg + " 拦截耗时过长: " + elapsedMs + "ms > " + maxElapsedMs + "ms");
      return;
    }
    throw new AssertionError("FAIL (" + msg + "): 期望抛出 " + expected.getSimpleName() + " 但成功返回");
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
              Set.of("Item_" + i),
              1,
              Set.of("Skill_" + i),
              1,
              SAMPLE_BONUS));
    }
    return rules;
  }

  private static void verifySynergyCollectionBounds(BuildcraftSynergyService synergy) {
    ArchetypeRule baseRule =
        new ArchetypeRule(
            "BLADE_STORM",
            "Blade Storm",
            Set.of("Equip_Sword_Myth"),
            1,
            Set.of("DoubleSlash"),
            1,
            SAMPLE_BONUS);

    Set<String> fiveThousandItems = buildIdSet("Equip_", 5000);
    checkThrowsFast(
        IllegalArgumentException.class,
        200L,
        () -> synergy.evaluateArchetypes(fiveThousandItems, Set.of(), List.of(baseRule)),
        "传入 5000 件装备必须在毫秒级内被拒绝");
    checkThrowsFast(
        IllegalArgumentException.class,
        200L,
        () -> synergy.evaluateArchetypes(fiveThousandItems, Set.of(), List.of()),
        "规则为空时传入 5000 件装备也必须在毫秒级内被拒绝");

    Set<String> oversizedSkills =
        buildIdSet("Skill_", BuildcraftSynergyService.MAX_EQUIPPED_SKILLS + 1);
    checkThrowsFast(
        IllegalArgumentException.class,
        200L,
        () -> synergy.evaluateArchetypes(Set.of(), oversizedSkills, List.of(baseRule)),
        "超出 MAX_EQUIPPED_SKILLS 的技能集合必须被拒绝");
  }

  private static void verifyRuleAndActivationBounds(BuildcraftSynergyService synergy) {
    List<ArchetypeRule> threeHundredRules = buildRuleList(300);
    checkThrowsFast(
        IllegalArgumentException.class,
        200L,
        () -> synergy.evaluateArchetypes(Set.of("Item_0"), Set.of("Skill_0"), threeHundredRules),
        "传入 300 条规则必须在毫秒级内被拒绝");

    Set<String> oversizedRequired =
        buildIdSet("Req_", BuildcraftSynergyService.MAX_RULE_REQUIRED_IDS + 1);
    checkThrowsFast(
        IllegalArgumentException.class,
        200L,
        () -> new ArchetypeRule("OVER_REQ_ITEMS", "Over Items", oversizedRequired, 1, Set.of(), 0, SAMPLE_BONUS),
        "ArchetypeRule.requiredItems 超出上限必须被拒绝");
    checkThrowsFast(
        IllegalArgumentException.class,
        200L,
        () -> new ArchetypeRule("OVER_REQ_SKILLS", "Over Skills", Set.of(), 0, oversizedRequired, 1, SAMPLE_BONUS),
        "ArchetypeRule.requiredSkills 超出上限必须被拒绝");

    List<ArchetypeActivation> tooManyActivations = new ArrayList<>();
    for (int i = 0; i < BuildcraftSynergyService.MAX_ACTIVATIONS + 1; i++) {
      tooManyActivations.add(
          new ArchetypeActivation("ACT_" + i, "Act " + i, true, 1, 1, 0, 0, SAMPLE_BONUS));
    }
    checkThrowsFast(
        IllegalArgumentException.class,
        200L,
        () -> synergy.evaluateWithArchetypes(Map.of(), null, tooManyActivations),
        "evaluateWithArchetypes 超出 MAX_ACTIVATIONS 必须被拒绝");
  }

  private static void verifyDuplicateRuleIdsAndIdLengthBounds(BuildcraftSynergyService synergy) {
    ArchetypeRule ruleUpper =
        new ArchetypeRule("BLADE_STORM", "Upper", Set.of("Item_1"), 1, Set.of(), 0, SAMPLE_BONUS);
    ArchetypeRule ruleLower =
        new ArchetypeRule(" blade_storm ", "Lower", Set.of("Item_2"), 1, Set.of(), 0, SAMPLE_BONUS);
    checkThrowsFast(
        IllegalArgumentException.class,
        200L,
        () -> synergy.evaluateArchetypes(Set.of("Item_1"), Set.of(), List.of(ruleUpper, ruleLower)),
        "大小写与首尾空白变体的重复 archetypeId 规则必须被拒绝");

    String tooLongId = "A".repeat(BuildcraftSynergyService.MAX_ID_LENGTH + 1);
    checkThrowsFast(
        IllegalArgumentException.class,
        200L,
        () -> new ArchetypeRule(tooLongId, "TooLong", Set.of("Item_1"), 1, Set.of(), 0, SAMPLE_BONUS),
        "超长 archetypeId 必须被拒绝");
    checkThrowsFast(
        IllegalArgumentException.class,
        200L,
        () -> new ArchetypeRule("LONG_ITEM_RULE", "LongItem", Set.of(tooLongId), 1, Set.of(), 0, SAMPLE_BONUS),
        "ArchetypeRule 中超长 requiredItem ID 必须被拒绝");
    checkThrowsFast(
        IllegalArgumentException.class,
        200L,
        () -> synergy.evaluateArchetypes(Set.of(tooLongId), Set.of(), List.of(ruleUpper)),
        "evaluateArchetypes 中超长装备 ID 必须被拒绝");

    String exactMaxId = "B".repeat(BuildcraftSynergyService.MAX_ID_LENGTH);
    ArchetypeRule boundaryIdRule =
        new ArchetypeRule(" " + exactMaxId + " ", "Boundary", Set.of(" " + exactMaxId + " "), 1, Set.of(), 0, SAMPLE_BONUS);
    List<ArchetypeActivation> res =
        synergy.evaluateArchetypes(Set.of(exactMaxId), Set.of(), List.of(boundaryIdRule));
    check(res.size() == 1 && res.get(0).activated(), "恰好等于 MAX_ID_LENGTH 的 ID 应当正常通过");
  }

  private static void verifyExactMaxBoundariesPass(BuildcraftSynergyService synergy) {
    Set<String> maxItems = buildIdSet("Item_", BuildcraftSynergyService.MAX_EQUIPPED_ITEMS);
    Set<String> maxSkills = buildIdSet("Skill_", BuildcraftSynergyService.MAX_EQUIPPED_SKILLS);
    List<ArchetypeRule> maxRules = new ArrayList<>(BuildcraftSynergyService.MAX_RULES);
    for (int i = 0; i < BuildcraftSynergyService.MAX_RULES; i++) {
      String requiredItem = (i == 0) ? "Item_0" : "UnequippedItem_" + i;
      maxRules.add(
          new ArchetypeRule(
              "ARCH_" + i,
              "Archetype " + i,
              Set.of(requiredItem),
              1,
              Set.of("Skill_" + i),
              1,
              SAMPLE_BONUS));
    }
    List<ArchetypeActivation> acts = synergy.evaluateArchetypes(maxItems, maxSkills, maxRules);
    check(
        acts.size() == BuildcraftSynergyService.MAX_RULES
            && acts.size() == BuildcraftSynergyService.MAX_ACTIVATIONS,
        "恰好达到最大规则数与装备技能数时应当正常返回");
    long activeCount = acts.stream().filter(ArchetypeActivation::activated).count();
    check(activeCount == BuildcraftSynergyService.MAX_ACTIVE_ARCHETYPES,
        "满上限规则中仅应激活单个流派以满足单流派互斥契约，实际激活数: " + activeCount);
    var snap = synergy.evaluateWithArchetypes(Map.of(), null, acts);
    check(
        snap.totalAttackPower() > 0.0 && snap.totalAttackPower() == SAMPLE_BONUS.attackPower(),
        "恰好达到 MAX_ACTIVATIONS 且满足单流派互斥时应当正常汇总属性");
  }

  private static void verifyCoachBounds(Path tempDir) throws Exception {
    Path coachRes = Files.createDirectories(tempDir.resolve("coach_res"));
    Path resourceMinimal = Path.of("resource-minimal/Common/Script/Formula");
    check(Files.isDirectory(resourceMinimal), "缺少 resource-minimal/Common/Script/Formula 测试目录");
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

    BuildCoachService coach = new BuildCoachService(FormulaTables.load(coachRes));
    ArchetypeRule rule =
        new ArchetypeRule(
            "COACH_RULE",
            "Coach Rule",
            Set.of("Equip_Sword_Myth", "Equip_Ring_Tempest"),
            2,
            Set.of("DoubleSlash", "Whirlwind"),
            2,
            SAMPLE_BONUS);

    Set<String> fiveThousandItems = buildIdSet("Equip_", 5000);
    Set<String> fiveThousandSkills = buildIdSet("Skill_", 5000);
    checkThrowsFast(
        IllegalArgumentException.class,
        200L,
        () -> coach.diagnoseArchetype(fiveThousandItems, Set.of(), rule),
        "BuildCoachService.diagnoseArchetype 超长装备集合必须被拒绝");
    checkThrowsFast(
        IllegalArgumentException.class,
        200L,
        () -> coach.diagnoseArchetype(Set.of(), fiveThousandSkills, rule),
        "BuildCoachService.diagnoseArchetype 超长技能集合必须被拒绝");

    String tooLongId = "X".repeat(BuildcraftSynergyService.MAX_ID_LENGTH + 1);
    checkThrowsFast(
        IllegalArgumentException.class,
        200L,
        () -> coach.diagnoseArchetype(Set.of(tooLongId), Set.of(), rule),
        "BuildCoachService.diagnoseArchetype 超长单条 ID 必须被拒绝");

    var diag =
        coach.diagnoseArchetype(
            Set.of(" Equip_Sword_Myth "), Set.of(" DoubleSlash ", " Whirlwind "), rule);
    check(
        !diag.activated()
            && diag.matchedItems().equals(List.of("Equip_Sword_Myth"))
            && diag.missingItems().equals(List.of("Equip_Ring_Tempest"))
            && diag.matchedSkills().equals(List.of("DoubleSlash", "Whirlwind"))
            && diag.missingSkills().isEmpty(),
        "BuildCoachService.diagnoseArchetype 正常诊断与排序结果必须保持一致");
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

  public static void main(String[] args) throws Exception {
    BuildcraftSynergyService synergy = new BuildcraftSynergyService();
    verifySynergyCollectionBounds(synergy);
    verifyRuleAndActivationBounds(synergy);
    verifyDuplicateRuleIdsAndIdLengthBounds(synergy);
    verifyExactMaxBoundariesPass(synergy);
    Path tempDir = Files.createTempDirectory("l030_bounds_test_");
    try {
      verifyCoachBounds(tempDir);
    } finally {
      deleteTree(tempDir);
    }
    System.out.println("L030_COLLECTION_BOUNDS_DOS_TEST_PASSED");
  }
}
