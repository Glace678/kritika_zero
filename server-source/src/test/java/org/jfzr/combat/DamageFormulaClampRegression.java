// 【模块职责】验证 DamageFormulaEngine 传统伤害路径的非负乘区、负冰盾、阶位攻击力及背击倍率边界钳制。
// 【上游入口与下游输出】加载本地公式目录构造 VANILLA 与 Zenith 引擎，断言对抗边界用例与正常合法连招零回归。
// 【线程模型与不变量】无共享状态、无数据库连接；全部异常边界不得触发双负翻转或无界放大。
// 【安全修改指南（供人类与轻量 AI 阅读）】传入包含 Formula 脚本与 StageDifficultySettings.xml 的资源根；改动 DamageFormulaEngine 后同步运行本测试与 ZenithDamageLimits。

package org.jfzr.combat;

import java.nio.file.Path;
import java.util.Map;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.combat.DamageFormulaEngine.Actor;
import org.jfzr.combat.DamageFormulaEngine.Attack;

public final class DamageFormulaClampRegression {
  private static void checkEquals(String label, long expected, long actual) {
    if (expected != actual) {
      throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
    }
  }

  private static void expectArithmetic(String label, Runnable action) {
    try {
      action.run();
    } catch (ArithmeticException expected) {
      return;
    }
    throw new AssertionError(label + ": expected ArithmeticException");
  }

  private static void verifyPlayerMultiplierClamps(
      DamageFormulaEngine vanilla, DamageFormulaEngine zenith) {
    Actor negPlusPlayer =
        new Actor(1, true, "PLAYER", Map.of("AttackPower", 1000.0, "DamagePlusRate", -11.0));
    Actor immuneBoss = new Actor(1, false, "BOSS", Map.of("DamageMinusRate", 2.0));
    long doubleNeg = vanilla.roll(negPlusPlayer, immuneBoss, Attack.ORDINARY, 1.0, 1.0).amount();
    checkEquals("double-negative sign flip", 1L, doubleNeg);

    Actor basePlayer = new Actor(1, true, "PLAYER", Map.of("AttackPower", 1000.0));
    Actor negMinusBoss = new Actor(1, false, "BOSS", Map.of("DamageMinusRate", -5.0));
    long vanillaNegMinus =
        vanilla.roll(basePlayer, negMinusBoss, Attack.ORDINARY, 1.0, 1.0).amount();
    long zenithNegMinus = zenith.roll(basePlayer, negMinusBoss, Attack.ORDINARY, 1.0, 1.0).amount();
    checkEquals("VANILLA negative DamageMinusRate", 1000L, vanillaNegMinus);
    checkEquals("Zenith negative DamageMinusRate", 1000L, zenithNegMinus);

    Actor subClampPlayer = new Actor(
        1,
        true,
        "PLAYER",
        Map.of(
            "AttackPower", 1000.0,
            "DamagePlusRateToBossMonster", -3.0,
            "DamagePlus", -500.0,
            "DamagePlusRateToSuperArmor", -2.0,
            "DamagePlusRateForCounter", -2.0));
    Attack saCounter = new Attack(1.0, false, false, "", "", true, true, false);
    long clampedSub = vanilla.roll(subClampPlayer, immuneBoss, saCounter, 1.0, 1.0).amount();
    checkEquals("negative target/superArmor/counter/flat clamps", 1L, clampedSub);
  }

  private static void verifyNpcAndIceShieldClamps(DamageFormulaEngine vanilla) {
    Actor boss = new Actor(1, false, "BOSS", Map.of("AttackPower", 1000.0));
    Actor doubleReducedPlayer = new Actor(
        1,
        true,
        "PLAYER",
        Map.of("DamageMinusRate", 1.5, "DamageMinusRateFromBossMonster", 1.5));
    long npcDoubleNeg =
        vanilla.roll(boss, doubleReducedPlayer, Attack.ORDINARY, 1.0, 1.0).amount();
    checkEquals("NPC double >100% reduction", 1L, npcDoubleNeg);

    Actor noShieldPlayer =
        new Actor(1, true, "PLAYER", Map.of("IceShield_RemainArmor", 0.0));
    Actor negShieldPlayer =
        new Actor(1, true, "PLAYER", Map.of("IceShield_RemainArmor", -5000.0));
    long noShieldDmg = vanilla.roll(boss, noShieldPlayer, Attack.ORDINARY, 1.0, 1.0).amount();
    long negShieldDmg = vanilla.roll(boss, negShieldPlayer, Attack.ORDINARY, 1.0, 1.0).amount();
    checkEquals("negative IceShield_RemainArmor equals zero shield", noShieldDmg, negShieldDmg);

    Actor posShieldPlayer =
        new Actor(1, true, "PLAYER", Map.of("IceShield_RemainArmor", 300.0));
    long posShieldDmg = vanilla.roll(boss, posShieldPlayer, Attack.ORDINARY, 1.0, 1.0).amount();
    checkEquals("positive IceShield_RemainArmor reduction", 700L, posShieldDmg);
  }

  private static void verifyTierPowerAndBackAttackClamps(DamageFormulaEngine vanilla) {
    Actor target = new Actor(1, false, "NORMAL", Map.of());
    Actor negTierPlayer =
        new Actor(1, true, "PLAYER", Map.of("AttackPower", 1000.0, "TierAttackPower", -5000.0));
    long negTierDmg = vanilla.roll(negTierPlayer, target, Attack.ORDINARY, 1.0, 1.0).amount();
    checkEquals("negative TierAttackPower", 1L, negTierDmg);

    Actor overflowTierPlayer = new Actor(
        1,
        true,
        "PLAYER",
        Map.of(
            "AttackPower", 1000.0,
            "TierAttackPower", Double.MAX_VALUE,
            "TierAdjustmentRate", 2.0));
    expectArithmetic(
        "overflowing TierAttackPower",
        () -> vanilla.roll(overflowTierPlayer, target, Attack.ORDINARY, 1.0, 1.0));

    Attack backAtk = new Attack(1.0, true, false);
    Actor hugeBackPlayer =
        new Actor(1, true, "PLAYER", Map.of("AttackPower", 1000.0, "BackAtkDmgRate", 1e9));
    long hugeBackDmg = vanilla.roll(hugeBackPlayer, target, backAtk, 1.0, 1.0).amount();
    checkEquals("VANILLA huge BackAtkDmgRate clamped to 25.0", 25000L, hugeBackDmg);

    Actor negBackPlayer =
        new Actor(1, true, "PLAYER", Map.of("AttackPower", 1000.0, "BackAtkDmgRate", -10.0));
    long negBackDmg = vanilla.roll(negBackPlayer, target, backAtk, 1.0, 1.0).amount();
    checkEquals("VANILLA negative BackAtkDmgRate clamped to 1.0", 1000L, negBackDmg);
  }

  private static void verifyNormalZeroRegression(DamageFormulaEngine vanilla) {
    Actor player = new Actor(
        1,
        true,
        "PLAYER",
        Map.of(
            "AttackPower", 1000.0,
            "DamagePlusRate", 0.5,
            "DamagePlusRateToBossMonster", 0.2,
            "DamagePlus", 50.0,
            "BackAtkDmgRate", 2.0));
    Actor boss = new Actor(1, false, "BOSS", Map.of("DamageMinusRate", 0.25));
    Attack backAtk = new Attack(1.0, true, false);
    // 1000 * 1.5 * 0.75 * 1.2 + 50 = 1400; backAttack 2.0 => 2800
    long playerDmg = vanilla.roll(player, boss, backAtk, 1.0, 1.0).amount();
    checkEquals("normal player combo", 2800L, playerDmg);

    Actor npc = new Actor(1, false, "BOSS", Map.of("AttackPower", 1000.0));
    Actor defender = new Actor(
        1,
        true,
        "PLAYER",
        Map.of(
            "DamageMinusRate", 0.2,
            "DamageMinusRateFromBossMonster", 0.25,
            "IceShield_RemainArmor", 100.0));
    // 1000 * 0.8 * 0.75 = 600; ice shield 100 => 500
    long npcDmg = vanilla.roll(npc, defender, Attack.ORDINARY, 1.0, 1.0).amount();
    checkEquals("normal NPC damage with shield", 500L, npcDmg);
  }

  public static void main(String[] args) {
    FormulaTables tables = FormulaTables.load(Path.of(args[0]));
    var vanilla = new DamageFormulaEngine(tables, SingleplayerBalanceProfile.VANILLA, false);
    var zenith = new DamageFormulaEngine(tables, SingleplayerBalanceProfile.DEFAULT_PHASE4, true);

    verifyPlayerMultiplierClamps(vanilla, zenith);
    verifyNpcAndIceShieldClamps(vanilla);
    verifyTierPowerAndBackAttackClamps(vanilla);
    verifyNormalZeroRegression(vanilla);

    System.out.println("damage formula clamp regression: PASS");
  }
}
