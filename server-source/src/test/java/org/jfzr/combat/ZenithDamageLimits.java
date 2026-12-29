// 【模块职责】覆盖二进制浮点边界。2^63 与它的前一个浮点邻居没有相同的 long 转换语义。
// 【上游入口与下游输出】从真实静态曲线创建原版引擎；只调用命中诊断及服务端 PvE 伤害入口。
// 【线程模型与不变量】无连接、存档或全局设置。越界必须抛出算术异常而不是饱和截取。
// 【安全修改指南（供人类与轻量 AI 阅读）】提供 Resource 目录；保留上下两个邻居和有限入参相加溢出的负例。

package org.jfzr.combat;

import java.nio.file.Path;
import java.util.Map;
import org.jfzr.combat.DamageFormulaEngine.Actor;
import org.jfzr.combat.DamageFormulaEngine.Attack;

public final class ZenithDamageLimits {
  private static Actor player(double power) {
    return new Actor(1, true, "PLAYER", Map.of("AttackPower", power));
  }

  private static void reject(Runnable action) {
    try {
      action.run();
    } catch (ArithmeticException expected) {
      return;
    }
    throw new AssertionError("overflow was not rejected");
  }

  public static void main(String[] args) throws Exception {
    var engine = new DamageFormulaEngine(FormulaTables.load(Path.of(args[0])));
    Actor target = new Actor(1, false, "NORMAL", Map.of());
    Actor lower = player(Math.nextDown(0x1p63));
    var actual = engine.roll(lower, target, Attack.ORDINARY, 1, 1);
    if (actual.amount() != Long.MAX_VALUE - 1023L) {
      throw new AssertionError(actual);
    }

    reject(() -> engine.roll(player(0x1p63), target, Attack.ORDINARY, 1, 1));
    reject(() -> engine.roll(player(Math.nextUp(0x1p63)), target, Attack.ORDINARY, 1, 1));
    Actor overflow = new Actor(1, true, "PLAYER", Map.of(
        "ReduceDefenderEvadeRatingProbability", Double.MAX_VALUE, "MinusGrazeRate", Double.MAX_VALUE));
    reject(() -> engine.hitChance(overflow, target));

    Actor zeroCrit = new Actor(1, true, "PLAYER", Map.of(
        "AttackPower", 100.0, "CriticalRating", 0.0, "CriticalBonusRate", -1.0));
    if (engine.ordinaryCriticalChance(zeroCrit, target) != 0.0
        || engine.roll(zeroCrit, target, Attack.ORDINARY, 1, 0).critical()) {
      throw new AssertionError("0% crit chance must not trigger critical at criticalDraw=0.0");
    }

    var guarded = engine.roll(player(50), target, new Attack(1, false, true), 0, 1);
    if (guarded.amount() < 1L) {
      throw new AssertionError("guarded low damage must be at least 1L: " + guarded);
    }

    Actor highResist = new Actor(1, false, "NORMAL", Map.of("Resist_Fire", 100.0));
    Attack fireAttack = new Attack(1, false, false, "Fire", "", false, false, false);
    Actor baseBonus = new Actor(1, true, "PLAYER", Map.of(
        "AttackPower", 100.0, "ElementalEnchantDamageBonus", 0.0));
    Actor negBonus = new Actor(1, true, "PLAYER", Map.of(
        "AttackPower", 100.0, "ElementalEnchantDamageBonus", -0.5));
    var expectedFire = engine.roll(baseBonus, highResist, fireAttack, 1, 1);
    var actualFire = engine.roll(negBonus, highResist, fireAttack, 1, 1);
    if (actualFire.amount() != expectedFire.amount()) {
      throw new AssertionError("negative elemental bonus inflated damage: " + actualFire + " vs " + expectedFire);
    }

    System.out.println("finite boundaries: 4/4");
    System.out.println("formula edges: 3/3");
  }
}
