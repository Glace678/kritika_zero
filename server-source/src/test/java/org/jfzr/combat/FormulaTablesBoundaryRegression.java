// 【模块职责】验证 FormulaTables 的 rating、armorBasis 与 npc 边界校验及正常查表零回归。
// 【上游入口与下游输出】使用临时合成 Lua/XML 夹具加载 FormulaTables，不依赖外部 Resource 目录。
// 【线程模型与不变量】每次运行使用独立临时目录并在 finally 清理；非法输入与异常表值必须抛 IllegalArgumentException。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动 FormulaTables 校验后运行本测试与 ZenithDamageLimits，保留负有限评分钳制与合法零值属性。

package org.jfzr.combat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

public final class FormulaTablesBoundaryRegression {
  private static Path createFixtureRoot() throws IOException {
    Path root = Files.createTempDirectory("formula-tables-boundary-");
    Path formulaDir = root.resolve("Common/Script/Formula");
    Path stageDir = root.resolve("Common/Database/Stage");
    Files.createDirectories(formulaDir);
    Files.createDirectories(stageDir);

    Files.writeString(
        formulaDir.resolve("NpcStatus.lua"),
        """
        NpcStatus["MaxHp"][1].Basis = 1000;
        NpcStatus["MaxHp"][1].EliteRate = 2.5;
        NpcStatus["MaxHp"][2].Basis = 2000;
        NpcStatus["MaxHp"][2].BossRate = 5.0;
        NpcStatus["MaxHp"].Melee = 1.2;
        NpcStatus["AttackPower"][1] = 150;
        NpcStatus["AttackPower"].Basis = 100;
        NpcStatus["AttackPower"].Increment = 25;
        NpcStatus["AttackPower"].Melee = 1.5;
        NpcStatus["AttackPower"].BossRate = 2.0;
        NpcStatus["CriticalRating"].Basis = 0;
        NpcStatus["CriticalRating"].Increment = 0;
        NpcStatus["CriticalRating"].Melee = 1.0;
        NpcStatus["NegativeStat"].Basis = -50;
        NpcStatus["NegativeStat"].Increment = 0;
        NpcStatus["NegativeStat"].Melee = 1.0;
        NpcStatus["OverflowStat"].Basis = 1e308;
        NpcStatus["OverflowStat"].Increment = 0;
        NpcStatus["OverflowStat"].Melee = 10.0;
        """,
        StandardCharsets.ISO_8859_1);

    Files.writeString(
        formulaDir.resolve("RequiredValueTable.lua"),
        """
        RequiredArmorList[1] = 100;
        RequiredArmorList[2] = 0;
        RequiredArmorList[3] = -100;
        RequiredCriticalRatingList[1] = 200;
        CriticalRating_BaseProbability = 0.05;
        CriticalRating_DeltaPerValueDiff = 0.10;
        CriticalRating_Min = 0.02;
        CriticalRating_Max = 0.95;
        RequiredOverflowRatingList[1] = 1e-300;
        OverflowRating_BaseProbability = 0.05;
        OverflowRating_DeltaPerValueDiff = 1.0;
        OverflowRating_Min = 0.0;
        OverflowRating_Max = 1.0;
        RequiredZeroDeltaRatingList[1] = 1e-300;
        ZeroDeltaRating_BaseProbability = 0.05;
        ZeroDeltaRating_DeltaPerValueDiff = 0.0;
        ZeroDeltaRating_Min = 0.0;
        ZeroDeltaRating_Max = 1.0;
        RequiredBadBoundsRatingList[1] = 100;
        BadBoundsRating_BaseProbability = 0.5;
        BadBoundsRating_DeltaPerValueDiff = 0.1;
        BadBoundsRating_Min = 0.9;
        BadBoundsRating_Max = 0.1;
        """,
        StandardCharsets.ISO_8859_1);

    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<Root><StageDifficultySettings>"
            + "<item><Id value=\"NORMAL\"/><StatusIncreaseRate/></item>"
            + "</StageDifficultySettings></Root>\n",
        StandardCharsets.UTF_8);

    return root;
  }

  private static void deleteTree(Path root) throws IOException {
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void expectIllegalArgument(String label, Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  private static void expectExact(String label, double actual, double expected) {
    if (Double.doubleToLongBits(actual) != Double.doubleToLongBits(expected)) {
      throw new AssertionError(label + ": expected " + expected + ", got " + actual);
    }
  }

  private static void checkRatingBoundaries(FormulaTables tables) {
    expectIllegalArgument("rating NaN", () -> tables.rating("CriticalRating", Double.NaN, 1));
    expectIllegalArgument(
        "rating +Inf", () -> tables.rating("CriticalRating", Double.POSITIVE_INFINITY, 1));
    expectIllegalArgument(
        "rating -Inf", () -> tables.rating("CriticalRating", Double.NEGATIVE_INFINITY, 1));
    expectIllegalArgument(
        "rating intermediate overflow to +Inf",
        () -> tables.rating("OverflowRating", Double.MAX_VALUE, 1));
    expectIllegalArgument(
        "rating intermediate Inf * 0.0 -> NaN",
        () -> tables.rating("ZeroDeltaRating", Double.MAX_VALUE, 1));
    expectIllegalArgument(
        "rating min > max", () -> tables.rating("BadBoundsRating", 100.0, 1));

    // Negative finite rating must remain allowed and clamp to Min.
    expectExact("negative finite rating clamp", tables.rating("CriticalRating", -50.0, 1), 0.02);
    // Valid rating lookups must match baseline formula bit-for-bit.
    double expectedNormal = Math.clamp(0.05 + (400.0 / 200.0 - 1.0) * 0.10, 0.02, 0.95);
    expectExact("valid rating lookup", tables.rating("CriticalRating", 400.0, 1), expectedNormal);
    expectExact("valid rating upper clamp", tables.rating("CriticalRating", 5000.0, 1), 0.95);
  }

  private static void checkArmorBasisBoundaries(FormulaTables tables) {
    expectExact("valid armorBasis level 1", tables.armorBasis(1), 100.0);
    expectIllegalArgument("armorBasis zero", () -> tables.armorBasis(2));
    expectIllegalArgument("armorBasis negative", () -> tables.armorBasis(3));
  }

  private static void checkNpcBoundaries(FormulaTables tables) {
    expectIllegalArgument("npc level 0", () -> tables.npc("MaxHp", 0, "Melee", "NORMAL"));
    expectIllegalArgument("npc level -3", () -> tables.npc("MaxHp", -3, "Melee", "NORMAL"));
    expectIllegalArgument(
        "npc negative stat", () -> tables.npc("NegativeStat", 1, "Melee", "NORMAL"));
    expectIllegalArgument(
        "npc overflow stat", () -> tables.npc("OverflowStat", 1, "Melee", "NORMAL"));

    // Legitimate 0.0 stat value must be accepted.
    expectExact("npc zero stat", tables.npc("CriticalRating", 1, "Melee", "NORMAL"), 0.0);

    // Valid NPC lookups across MaxHp, explicit level, linear progression, and rank rates.
    expectExact("npc MaxHp elite", tables.npc("MaxHp", 1, "Melee", "ELITE"), 1000.0 * 1.2 * 2.5);
    expectExact("npc MaxHp boss", tables.npc("MaxHp", 2, "Melee", "BOSS"), 2000.0 * 1.2 * 5.0);
    expectExact(
        "npc explicit level stat",
        tables.npc("AttackPower", 1, "Melee", "NORMAL"),
        150.0 * 1.5);
    expectExact(
        "npc linear progression boss",
        tables.npc("AttackPower", 3, "Melee", "BOSS"),
        (100.0 + 2 * 25.0) * 1.5 * 2.0);
  }

  public static void main(String[] args) throws Exception {
    Path root = createFixtureRoot();
    try {
      FormulaTables tables = FormulaTables.load(root);
      checkRatingBoundaries(tables);
      checkArmorBasisBoundaries(tables);
      checkNpcBoundaries(tables);
      System.out.println("FormulaTables boundary checks: PASS");
    } finally {
      deleteTree(root);
    }
  }
}
