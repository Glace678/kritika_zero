/* 【模块职责】L030 专项回归测试：验证 BuildCoachService 空参、等级越界、非有限冷却/倍率、暴击溢出与空属性防御。
 * 【上游入口与下游输出】独立 main() 入口，基于临时资源目录加载 FormulaTables，退出码 0 代表全部断言通过。
 * 【线程模型与不变量】单进程隔离运行，仅使用临时目录并在退出时清理，不触碰线上数据库或原版资源。
 * 【安全修改指南（供人类与轻量 AI 阅读）】扩展 BuildCoachService 边界校验时在此补充正反例断言。
 */

package org.jfzr.zenith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.SkillCast;
import org.jfzr.feature.zenith.BuildCoachService;
import org.jfzr.game.PlayerStatusCalculator;

public final class L030BuildCoachGuardTest {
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

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l030_build_coach_guard_");
    try {
      BuildCoachService coach = new BuildCoachService(loadFormulaTables(tempDir));
      DamageFormulaEngine.Actor player =
          new DamageFormulaEngine.Actor(
              70, true, "PLAYER", Map.of("AttackPower", 1000.0, "CriticalBonusRate", 0.25));
      DamageFormulaEngine.Actor target =
          new DamageFormulaEngine.Actor(70, false, "NORMAL", Map.of("Armor", 500.0));
      SkillCast.Definition validSkill =
          new SkillCast.Definition("TestSlash", 10, 1, 150.0, 10.0, 0.0, 5.0, "Fire", "Slash");

      verifyNonFiniteAndOutOfRangeCooldown(coach, player, target);
      verifyNonFiniteAndNonPositivePowerRate(coach, player, target);
      verifyCriticalOverflowGuard(coach, target, validSkill);
      verifyNullElementalSafeGradient(coach, player, target);
      verifySelectedAndNullArgGuards(coach, player, target, validSkill);

      System.out.println("L030_BUILD_COACH_GUARD_TEST_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyNonFiniteAndOutOfRangeCooldown(
      BuildCoachService coach,
      DamageFormulaEngine.Actor player,
      DamageFormulaEngine.Actor target) {
    SkillCast.Definition infCooldown =
        new SkillCast.Definition(
            "InfCdSkill", 10, 1, 150.0, 10.0, 0.0, Double.POSITIVE_INFINITY, "Fire", "Slash");
    SkillCast.Definition nanCooldown =
        new SkillCast.Definition(
            "NanCdSkill", 10, 1, 150.0, 10.0, 0.0, Double.NaN, "Fire", "Slash");
    SkillCast.Definition negCooldown =
        new SkillCast.Definition("NegCdSkill", 10, 1, 150.0, 10.0, 0.0, -1.0, "Fire", "Slash");
    SkillCast.Definition hugeCooldown =
        new SkillCast.Definition(
            "HugeCdSkill", 10, 1, 150.0, 10.0, 0.0, 86401.0, "Fire", "Slash");

    checkThrows(
        IllegalArgumentException.class,
        () -> coach.scenario(player, target, infCooldown, 1),
        "POSITIVE_INFINITY cooldown must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> coach.scenario(player, target, nanCooldown, 1),
        "NaN cooldown must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> coach.scenario(player, target, negCooldown, 1),
        "Negative cooldown must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> coach.scenario(player, target, hugeCooldown, 1),
        "Cooldown above 86400s must throw IllegalArgumentException");
  }

  private static void verifyNonFiniteAndNonPositivePowerRate(
      BuildCoachService coach,
      DamageFormulaEngine.Actor player,
      DamageFormulaEngine.Actor target) {
    SkillCast.Definition infRate =
        new SkillCast.Definition(
            "InfRateSkill", 10, 1, Double.POSITIVE_INFINITY, 0.0, 0.0, 5.0, "Fire", "Slash");
    SkillCast.Definition nanRate =
        new SkillCast.Definition(
            "NanRateSkill", 10, 1, Double.NaN, 0.0, 0.0, 5.0, "Fire", "Slash");
    SkillCast.Definition zeroRate =
        new SkillCast.Definition("ZeroRateSkill", 10, 1, 0.0, 0.0, 0.0, 5.0, "Fire", "Slash");

    checkThrows(
        IllegalArgumentException.class,
        () -> coach.scenario(player, target, infRate, 1),
        "Infinite powerRate must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> coach.scenario(player, target, nanRate, 1),
        "NaN powerRate must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> coach.scenario(player, target, zeroRate, 1),
        "Zero powerRate must throw IllegalArgumentException");
  }

  private static void verifyCriticalOverflowGuard(
      BuildCoachService coach,
      DamageFormulaEngine.Actor target,
      SkillCast.Definition validSkill) {
    DamageFormulaEngine.Actor overflowCritPlayer =
        new DamageFormulaEngine.Actor(
            70, true, "PLAYER", Map.of("AttackPower", 1000.0, "CriticalBonusRate", 1e308));
    checkThrows(
        IllegalArgumentException.class,
        () -> coach.scenario(overflowCritPlayer, target, validSkill, 1),
        "CriticalBonusRate=1e308 must throw IllegalArgumentException instead of outputting Infinity");
  }

  private static void verifyNullElementalSafeGradient(
      BuildCoachService coach,
      DamageFormulaEngine.Actor player,
      DamageFormulaEngine.Actor target) {
    SkillCast.Definition nullElemSkill =
        new SkillCast.Definition("NullElemSkill", 10, 1, 150.0, 10.0, 0.0, 5.0, null, "Slash");
    Map<String, Object> result = coach.scenario(player, target, nullElemSkill, 1);
    check(result != null, "scenario with null element must return a result map");
    @SuppressWarnings("unchecked")
    Map<String, Object> marginals = (Map<String, Object>) result.get("marginals");
    @SuppressWarnings("unchecked")
    Map<String, Object> elemMarginal = (Map<String, Object>) marginals.get("element");
    double elemDiff = ((Number) elemMarginal.get("expected_damage_difference")).doubleValue();
    check(
        Double.compare(elemDiff, 0.0) == 0,
        "null element marginal expected_damage_difference must be 0.0, got " + elemDiff);
  }

  private static void verifySelectedAndNullArgGuards(
      BuildCoachService coach,
      DamageFormulaEngine.Actor player,
      DamageFormulaEngine.Actor target,
      SkillCast.Definition validSkill) {
    PlayerStatusCalculator.Result validStatus =
        new PlayerStatusCalculator.Result(
            Map.of("AttackPower", 1000.0, "CriticalBonusRate", 0.25), "rev-1");

    checkThrows(
        IllegalArgumentException.class,
        () -> coach.selected(null, 70, target, validSkill, 1),
        "selected(null, ...) must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> coach.selected(validStatus, 0, target, validSkill, 1),
        "selected with level 0 must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> coach.selected(validStatus, 151, target, validSkill, 1),
        "selected with level 151 must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> coach.selected(validStatus, 70, null, validSkill, 1),
        "selected with null target must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> coach.selected(validStatus, 70, target, null, 1),
        "selected with null skill must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> coach.scenario(null, target, validSkill, 1),
        "scenario with null attacker must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> coach.scenario(player, null, validSkill, 1),
        "scenario with null target must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> coach.scenario(player, target, null, 1),
        "scenario with null skill must throw IllegalArgumentException");

    Map<String, Object> ok = coach.selected(validStatus, 70, target, validSkill, 1);
    check(
        "selected_equipment_projection".equals(ok.get("source")),
        "valid selected() call must succeed and return selected_equipment_projection");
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
