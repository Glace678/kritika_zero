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
    System.out.println("finite boundaries: 4/4");
  }
}
