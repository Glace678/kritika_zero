// 【模块职责】把本机明确输入的假设面板送入真实普通 PvE 计算器，不读取任何玩家账户。
// 【上下游】复用同一职业真值库、公式目录和导师；返回数值的含义与限制而非虚构推荐。
// 【不变量】所有者、攻击和对手参数清楚区分；只评价已证明的一段技能接触，不编手法。
// 【修改指南】任何实战角色接线应复用 selected 快照入口，不得用自行填的面板冒称实测。
package org.jfzr.feature.zenith.guides;

import java.sql.SQLException;
import java.util.*;
import org.jfzr.combat.*;
import org.jfzr.feature.zenith.BuildCoachService;

final class GuideCoachConsole {
  private final StockBuildCatalog stock;
  private final BuildCoachService coach;

  GuideCoachConsole(StockBuildCatalog stock, BuildCoachService coach) {
    this.stock = stock;
    this.coach = coach;
  }

  Object evaluate(String role, String command) throws SQLException {
    String[] v = command.strip().split(" +");
    if (v.length == 3 && v[1].equals("skills")) {
      return stock.diagnosticSkills(role, Integer.parseInt(v[2]));
    }
    GuideDocument.require(
        v.length == 11,
        "/coach SKILL RANK LEVEL TARGET_LEVEL ATK CRIT_BONUS CRIT_MULT ELEM_LEVEL TARGET_ARMOR"
            + " TARGET_RESIST");
    int rank = Integer.parseInt(v[2]),
        level = Integer.parseInt(v[3]),
        defender = Integer.parseInt(v[4]);
    GuideDocument.require(defender >= 1 && defender <= 150, "invalid target level");
    var skill = stock.ability(role, v[1], rank, level);
    String attr = skill.element().strip().split(" +")[0];
    var stats =
        Map.of(
            "AttackPower",
            number(v[5]),
            "CriticalBonusRate",
            number(v[6]),
            "CriticalDamageRate",
            number(v[7]),
            "ElementalEnchant" + attr + "Level",
            number(v[8]));
    var own = new DamageFormulaEngine.Actor(level, true, "PLAYER", stats);
    var foe =
        new DamageFormulaEngine.Actor(
            defender,
            false,
            "NORMAL",
            Map.of("Armor", number(v[9]), "Resist_" + attr, number(v[10])));
    return coach.scenario(own, foe, skill, rank);
  }

  static double number(String text) {
    double v = Double.parseDouble(text);
    GuideDocument.require(
        Double.isFinite(v) && Math.abs(v) <= 1e9, "finite scenario number required");
    return v;
  }
}
