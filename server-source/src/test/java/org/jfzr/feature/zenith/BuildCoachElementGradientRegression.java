/* 【模块职责】BuildCoachService 元素边际收益首个有效元素解析专项回归测试。
 * 【上游入口与下游输出】独立 main() 入口，基于临时资源目录加载 FormulaTables 验证多 token 元素解析，退出码 0 代表全部断言通过。
 * 【线程模型与不变量】单进程隔离运行，仅使用临时目录并在退出时清理，不修改线上数据库或原版资源。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 BuildCoachService.gradients 元素解析规则时在此补齐正反例断言。
 */

package org.jfzr.feature.zenith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.SkillCast;

public final class BuildCoachElementGradientRegression {
  private static final double EPS = 1e-9;

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("build_coach_elem_grad_");
    try {
      BuildCoachService coach = new BuildCoachService(loadFormulaTables(tempDir));
      DamageFormulaEngine.Actor player =
          new DamageFormulaEngine.Actor(
              70, true, "PLAYER", Map.of("AttackPower", 1000.0, "CriticalBonusRate", 0.25));
      DamageFormulaEngine.Actor target =
          new DamageFormulaEngine.Actor(70, false, "NORMAL", Map.of("Armor", 500.0));

      verifyActiveElementCase(coach, player, target, "NONE FIRE", "FIRE");
      verifyActiveElementCase(coach, player, target, "  none   ICE ", "ICE");
      verifyActiveElementCase(coach, player, target, "FIRE", "FIRE");
      verifyActiveElementCase(coach, player, target, "FIRE ICE", "FIRE");

      verifyInactiveElementCase(coach, player, target, "NONE");
      verifyInactiveElementCase(coach, player, target, "NONE NONE");
      verifyInactiveElementCase(coach, player, target, "");
      verifyInactiveElementCase(coach, player, target, "   \t ");
      verifyInactiveElementCase(coach, player, target, null);

      System.out.println("BUILD_COACH_ELEMENT_GRADIENT_REGRESSION_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyActiveElementCase(
      BuildCoachService coach,
      DamageFormulaEngine.Actor player,
      DamageFormulaEngine.Actor target,
      String rawElemental,
      String expectedAttr) {
    SkillCast.Definition skill =
        new SkillCast.Definition("ElemSkill", 10, 1, 150.0, 10.0, 0.0, 5.0, rawElemental, "Slash");
    Map<String, Object> baseResult = coach.scenario(player, target, skill, 1);
    Map<String, Object> elemMarginal = extractElementMarginal(baseResult);

    String unit = (String) elemMarginal.get("unit");
    double diff = ((Number) elemMarginal.get("expected_damage_difference")).doubleValue();
    double dpsDiff = ((Number) elemMarginal.get("cooldown_only_dps_difference")).doubleValue();

    check(
        ("+1 first active native element level: " + expectedAttr).equals(unit),
        "raw='" + rawElemental + "' expected unit for " + expectedAttr + ", got: " + unit);
    check(
        diff > 0.0,
        "raw='" + rawElemental + "' expected positive element marginal diff, got: " + diff);

    var boostedStats = new HashMap<>(player.stats());
    boostedStats.put("ElementalEnchant" + expectedAttr + "Level", 1.0);
    DamageFormulaEngine.Actor boostedPlayer =
        new DamageFormulaEngine.Actor(player.level(), player.player(), player.rank(), boostedStats);
    Map<String, Object> boostedResult = coach.scenario(boostedPlayer, target, skill, 1);

    double beforeHit = ((Number) baseResult.get("expected_single_hit")).doubleValue();
    double afterHit = ((Number) boostedResult.get("expected_single_hit")).doubleValue();
    double manualDelta = afterHit - beforeHit;

    check(
        Math.abs(diff - manualDelta) <= EPS,
        "raw='" + rawElemental + "' expected diff " + manualDelta + ", got " + diff);
    double sec = ((Number) baseResult.get("ordinary_cooldown_seconds")).doubleValue();
    check(
        Math.abs(dpsDiff - (manualDelta / sec)) <= EPS,
        "raw='" + rawElemental + "' expected dpsDiff " + (manualDelta / sec) + ", got " + dpsDiff);
  }

  private static void verifyInactiveElementCase(
      BuildCoachService coach,
      DamageFormulaEngine.Actor player,
      DamageFormulaEngine.Actor target,
      String rawElemental) {
    SkillCast.Definition skill =
        new SkillCast.Definition("NoElemSkill", 10, 1, 150.0, 10.0, 0.0, 5.0, rawElemental, "Slash");
    Map<String, Object> result = coach.scenario(player, target, skill, 1);
    Map<String, Object> elemMarginal = extractElementMarginal(result);

    String unit = (String) elemMarginal.get("unit");
    double diff = ((Number) elemMarginal.get("expected_damage_difference")).doubleValue();
    double dpsDiff = ((Number) elemMarginal.get("cooldown_only_dps_difference")).doubleValue();

    check(
        "+1 first active native element level: ".equals(unit),
        "raw='" + rawElemental + "' expected empty active element unit, got: " + unit);
    check(
        Double.compare(diff, 0.0) == 0,
        "raw='" + rawElemental + "' expected 0.0 element diff, got: " + diff);
    check(
        Double.compare(dpsDiff, 0.0) == 0,
        "raw='" + rawElemental + "' expected 0.0 element dps diff, got: " + dpsDiff);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> extractElementMarginal(Map<String, Object> scenarioResult) {
    Map<String, Object> marginals = (Map<String, Object>) scenarioResult.get("marginals");
    return (Map<String, Object>) marginals.get("element");
  }

  private static FormulaTables loadFormulaTables(Path tempDir) throws IOException {
    Path coachRes = Files.createDirectories(tempDir.resolve("coach_res"));
    Path resourceMinimal = Path.of("resource-minimal/Common/Script/Formula");
    check(Files.isDirectory(resourceMinimal), "resource-minimal/Common/Script/Formula must exist");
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
        "<Root><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate/></item>"
            + "</StageDifficultySettings></Root>");
    return FormulaTables.load(coachRes);
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
