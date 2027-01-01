// 【模块职责】回归验证 DamageFormulaEngine.attributes 移除 long 强转后的防溢出与合法属性增伤等价性。
// 【上游入口与下游输出】加载静态 FormulaTables，构造原版玩家与 NPC 伤害用例并断言输出与异常契约。
// 【线程模型与不变量】无连接、存档或全局状态；属性差值不得回绕，极端溢出必须饱和或抛出 ArithmeticException。
// 【安全修改指南（供人类与轻量 AI 阅读）】传入 Resource 或 resource-minimal 目录；保留正负极端抗性、物理路径与多属性常规回归用例。

package org.jfzr.combat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import org.jfzr.combat.DamageFormulaEngine.Actor;
import org.jfzr.combat.DamageFormulaEngine.Attack;

public final class DamageFormulaEngineElementalOverflowRegression {
  private static Path createMinimalResourceRoot(Path optionalSource) throws IOException {
    Path root = Files.createTempDirectory("damage-attr-overflow-res-");
    Path formulaDir = root.resolve("Common/Script/Formula");
    Path stageDir = root.resolve("Common/Database/Stage");
    Files.createDirectories(formulaDir);
    Files.createDirectories(stageDir);
    if (optionalSource != null
        && Files.isRegularFile(optionalSource.resolve("Common/Script/Formula/NpcStatus.lua"))
        && Files.isRegularFile(optionalSource.resolve("Common/Script/Formula/RequiredValueTable.lua"))) {
      Files.copy(optionalSource.resolve("Common/Script/Formula/NpcStatus.lua"),
          formulaDir.resolve("NpcStatus.lua"));
      Files.copy(optionalSource.resolve("Common/Script/Formula/RequiredValueTable.lua"),
          formulaDir.resolve("RequiredValueTable.lua"));
    } else {
      Files.writeString(formulaDir.resolve("NpcStatus.lua"),
          "NpcStatus[\"MaxHp\"][1].Basis = 1000;\n", StandardCharsets.ISO_8859_1);
      Files.writeString(formulaDir.resolve("RequiredValueTable.lua"),
          "RequiredArmorList[1] = 100;\n"
              + "Armor_BaseProbability = 0.0;\n"
              + "Armor_DeltaPerValueDiff = 0.0;\n"
              + "Armor_Min = 0.0;\n"
              + "Armor_Max = 0.8;\n"
              + "RequiredCriticalRatingList[1] = 100;\n"
              + "CriticalRating_BaseProbability = 0.05;\n"
              + "CriticalRating_DeltaPerValueDiff = 0.05;\n"
              + "CriticalRating_Min = 0.0;\n"
              + "CriticalRating_Max = 1.0;\n"
              + "RequiredEvadeCriticalRatingList[1] = 100;\n"
              + "EvadeCriticalRating_BaseProbability = 0.05;\n"
              + "EvadeCriticalRating_DeltaPerValueDiff = 0.05;\n"
              + "EvadeCriticalRating_Min = 0.0;\n"
              + "EvadeCriticalRating_Max = 1.0;\n",
          StandardCharsets.ISO_8859_1);
    }
    Files.writeString(stageDir.resolve("StageDifficultySettings.xml"),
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
  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void rejectOverflow(Runnable action, String label) {
    try {
      action.run();
    } catch (ArithmeticException expected) {
      return;
    }
    throw new AssertionError("expected ArithmeticException for " + label);
  }

  private static void verifyNegativeEnchantHighResist(DamageFormulaEngine engine) {
    Actor attacker = new Actor(1, true, "PLAYER", Map.of(
        "AttackPower", 100.0,
        "ElementalEnchantFireLevel", -10.0));
    Actor target = new Actor(1, false, "NORMAL", Map.of("Resist_Fire", 1e20));
    Attack fireAttack = new Attack(1.0, false, false, "Fire", "", false, false, false);

    var result = engine.roll(attacker, target, fireAttack, 1.0, 1.0);
    require(result.amount() == 100L,
        "negative enchant vs 1e20 resist must not wrap around, got: " + result);

    Actor extremeNegAttacker = new Actor(1, true, "PLAYER", Map.of(
        "AttackPower", 100.0,
        "ElementalEnchantFireLevel", -1e308));
    Actor extremePosTarget = new Actor(1, false, "NORMAL", Map.of("Resist_Fire", 1e308));
    var extremeNegResult = engine.roll(extremeNegAttacker, extremePosTarget, fireAttack, 1.0, 1.0);
    require(extremeNegResult.amount() == 100L,
        "-1e308 - 1e308 (-Infinity delta) must skip bonus safely, got: " + extremeNegResult);
  }

  private static void verifyPositiveEnchantExtremeNegativeResist(DamageFormulaEngine engine) {
    Attack fireAttack = new Attack(1.0, false, false, "Fire", "", false, false, false);
    Actor attacker = new Actor(1, true, "PLAYER", Map.of(
        "AttackPower", 100.0,
        "ElementalEnchantFireLevel", 50.0));

    for (double resist : new double[] {-1e20, -1e308}) {
      Actor target = new Actor(1, false, "NORMAL", Map.of("Resist_Fire", resist));
      var result = engine.roll(attacker, target, fireAttack, 1.0, 1.0);
      require(result.amount() == 10100L,
          "positive enchant vs resist=" + resist + " must saturate at 100x bonus (10100), got: " + result);
    }

    Actor extremePosAttacker = new Actor(1, true, "PLAYER", Map.of(
        "AttackPower", 100.0,
        "ElementalEnchantFireLevel", 1e308));
    Actor extremeNegTarget = new Actor(1, false, "NORMAL", Map.of("Resist_Fire", -1e308));
    var infDeltaResult = engine.roll(extremePosAttacker, extremeNegTarget, fireAttack, 1.0, 1.0);
    require(infDeltaResult.amount() == 10100L,
        "1e308 - (-1e308) (+Infinity delta) must saturate at 100x bonus (10100), got: " + infDeltaResult);

    Actor zeroRateAttacker = new Actor(1, true, "PLAYER", Map.of(
        "AttackPower", 100.0,
        "ElementalEnchantFireLevel", 1e308,
        "ElementalEnchantDamageBonus", 0.0));
    var zeroRateResult = engine.roll(zeroRateAttacker, extremeNegTarget, fireAttack, 1.0, 1.0);
    require(zeroRateResult.amount() == 100L,
        "+Infinity delta with rate=0.0 must not produce NaN, got: " + zeroRateResult);

    Actor hugePowerAttacker = new Actor(1, true, "PLAYER", Map.of(
        "AttackPower", 1e307,
        "ElementalEnchantFireLevel", 50.0));
    rejectOverflow(
        () -> engine.roll(hugePowerAttacker, extremeNegTarget, fireAttack, 1.0, 1.0),
        "non-finite damage after attribute bonus");
  }

  private static void verifyPhysicalAttributePath(DamageFormulaEngine engine) {
    Attack slashAttack = new Attack(1.0, false, false, "", "Slash", false, false, false);
    Actor negAttacker = new Actor(1, true, "PLAYER", Map.of(
        "AttackPower", 100.0,
        "PhysicalEnchantSlashLevel", -10.0));
    Actor highResistTarget = new Actor(1, false, "NORMAL", Map.of("Resist_Slash", 1e20));
    var underflowSafe = engine.roll(negAttacker, highResistTarget, slashAttack, 1.0, 1.0);
    require(underflowSafe.amount() == 100L,
        "physical negative enchant vs 1e20 resist must not wrap around, got: " + underflowSafe);

    Actor posAttacker = new Actor(1, true, "PLAYER", Map.of(
        "AttackPower", 100.0,
        "PhysicalEnchantSlashLevel", 50.0));
    Actor extremeNegResistTarget = new Actor(1, false, "NORMAL", Map.of("Resist_Slash", -1e20));
    var overflowSafe = engine.roll(posAttacker, extremeNegResistTarget, slashAttack, 1.0, 1.0);
    require(overflowSafe.amount() == 10100L,
        "physical positive enchant vs -1e20 resist must saturate at 10100, got: " + overflowSafe);
  }

  private static void verifyNormalMultiAttributeZeroRegression(DamageFormulaEngine engine) {
    // Player VANILLA path: Fire (100 - 30 = 70 -> +21%) then Ice (200 - 50 = 150 -> +45%)
    // 1000 * 1.21 = 1210; 1210 * 1.45 = 1754.5 -> floor = 1754
    Actor player = new Actor(1, true, "PLAYER", Map.of(
        "AttackPower", 1000.0,
        "ElementalEnchantFireLevel", 100.0,
        "ElementalEnchantIceLevel", 200.0));
    Actor npcTarget = new Actor(1, false, "NORMAL", Map.of(
        "Resist_Fire", 30.0,
        "Resist_Ice", 50.0));
    Attack multiElem = new Attack(1.0, false, false, "Fire Ice", "", false, false, false);
    var playerResult = engine.roll(player, npcTarget, multiElem, 1.0, 1.0);
    require(playerResult.amount() == 1754L,
        "player multi-elemental VANILLA regression mismatch, got: " + playerResult);

    // NPC attack path: uses ElementalEnchantLevel (120) against player Resist_Fire (20) & Resist_Ice (120)
    // Fire: delta=100 -> +30% => 1000 * 1.30 = 1300; Ice: delta=0 -> +0% => 1300
    Actor npcAttacker = new Actor(1, false, "NORMAL", Map.of(
        "AttackPower", 1000.0,
        "ElementalEnchantLevel", 120.0));
    Actor playerTarget = new Actor(1, true, "PLAYER", Map.of(
        "Resist_Fire", 20.0,
        "Resist_Ice", 120.0));
    var npcResult = engine.roll(npcAttacker, playerTarget, multiElem, 1.0, 1.0);
    require(npcResult.amount() == 1300L,
        "npc elemental attack regression mismatch, got: " + npcResult);

    // NPC elemental negative enchant vs high player resist must also not wrap around
    Actor negNpcAttacker = new Actor(1, false, "NORMAL", Map.of(
        "AttackPower", 100.0,
        "ElementalEnchantLevel", -10.0));
    Actor highResistPlayer = new Actor(1, true, "PLAYER", Map.of("Resist_Fire", 1e20));
    Attack fireOnly = new Attack(1.0, false, false, "Fire", "", false, false, false);
    var npcUnderflowSafe = engine.roll(negNpcAttacker, highResistPlayer, fireOnly, 1.0, 1.0);
    require(npcUnderflowSafe.amount() == 100L,
        "npc negative enchant vs 1e20 resist must not wrap around, got: " + npcUnderflowSafe);
  }

  private static void verifyIceShieldNonFinitePassthrough(DamageFormulaEngine engine) {
    Actor boss = new Actor(1, false, "BOSS", Map.of("AttackPower", 100.0));

    // Underflow to -Infinity via PlayerRageModeValue scaling must pass through applyIceShield and throw
    Actor rageUnderflowPlayer = new Actor(1, true, "PLAYER", Map.of(
        "IceShield_RemainArmor", 10.0,
        "DamageMinusFromBossMonster", Double.MAX_VALUE,
        "PlayerRageModeValue", 2.0));
    rejectOverflow(
        () -> engine.roll(boss, rageUnderflowPlayer, Attack.ORDINARY, 1.0, 1.0),
        "NPC -> Player -Infinity underflow with IceShield via PlayerRageModeValue");

    // Underflow to -Infinity directly inside adjustNpcDamage (doom armor + flat boss reduction)
    Actor doomUnderflowPlayer = new Actor(1, true, "PLAYER", Map.of(
        "IceShield_RemainArmor", 10.0,
        "DamageMinusFromBossMonster", Double.MAX_VALUE,
        "IsDoomDesert", 1.0,
        "Armor", Double.MAX_VALUE));
    rejectOverflow(
        () -> engine.roll(boss, doomUnderflowPlayer, Attack.ORDINARY, 1.0, 1.0),
        "NPC -> Player -Infinity underflow with IceShield via doom reduction");

    // Finite negative intermediate damage (-50.0) must still floor to 1L without throwing
    Actor finiteNegPlayer = new Actor(1, true, "PLAYER", Map.of(
        "IceShield_RemainArmor", 10.0,
        "DamageMinusFromBossMonster", 150.0));
    var finiteNegResult = engine.roll(boss, finiteNegPlayer, Attack.ORDINARY, 1.0, 1.0);
    require(finiteNegResult.amount() == 1L,
        "finite negative damage with IceShield must floor to 1L, got: " + finiteNegResult);

    // Normal finite damage with IceShield partial absorption (100 - 10 = 90)
    Actor shieldedPlayer = new Actor(1, true, "PLAYER", Map.of("IceShield_RemainArmor", 10.0));
    var absorbedResult = engine.roll(boss, shieldedPlayer, Attack.ORDINARY, 1.0, 1.0);
    require(absorbedResult.amount() == 90L,
        "normal finite damage with IceShield=10 must absorb to 90L, got: " + absorbedResult);

    // Normal finite damage fully absorbed by IceShield must keep 1L floor
    Actor lowAttackBoss = new Actor(1, false, "BOSS", Map.of("AttackPower", 10.0));
    var floorResult = engine.roll(lowAttackBoss, shieldedPlayer, Attack.ORDINARY, 1.0, 1.0);
    require(floorResult.amount() == 1L,
        "fully absorbed finite damage with IceShield=10 must keep 1L floor, got: " + floorResult);
  }

  public static void main(String[] args) throws Exception {
    Path supplied = args.length >= 1 ? Path.of(args[0]) : null;
    Path tempRoot = null;
    Path resourceRoot;
    if (supplied != null
        && Files.isRegularFile(supplied.resolve("Common/Database/Stage/StageDifficultySettings.xml"))) {
      resourceRoot = supplied;
    } else {
      tempRoot = createMinimalResourceRoot(supplied);
      resourceRoot = tempRoot;
    }
    try {
      var engine = new DamageFormulaEngine(FormulaTables.load(resourceRoot));
      verifyNegativeEnchantHighResist(engine);
      verifyPositiveEnchantExtremeNegativeResist(engine);
      verifyPhysicalAttributePath(engine);
      verifyNormalMultiAttributeZeroRegression(engine);
      verifyIceShieldNonFinitePassthrough(engine);
      System.out.println("PASS DamageFormulaEngineElementalOverflowRegression: 5/5 suites");
    } finally {
      if (tempRoot != null) {
        deleteTree(tempRoot);
      }
    }
  }
}
