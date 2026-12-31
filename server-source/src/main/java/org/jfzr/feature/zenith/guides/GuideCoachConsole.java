// 【模块职责】把本机明确输入的假设面板送入真实普通 PvE 计算器，不读取任何玩家账户。
// 【上下游】复用同一职业真值库、公式目录和导师；返回数值的含义与限制而非虚构推荐。
// 【不变量】所有者、攻击和对手参数清楚区分；只评价已证明的一段技能接触，不编手法。
// 【修改指南】任何实战角色接线应复用 selected 快照入口，不得用自行填的面板冒称实测。
package org.jfzr.feature.zenith.guides;

import java.sql.SQLException;
import java.util.*;
import org.jfzr.combat.*;
import org.jfzr.feature.zenith.BuildCoachService;

public final class GuideCoachConsole {
  private final StockBuildCatalog stock;
  private final BuildCoachService coach;

  public GuideCoachConsole(StockBuildCatalog stock, BuildCoachService coach) {
    this.stock = stock;
    this.coach = coach;
  }

  public Object evaluate(String role, String command) throws SQLException {
    GuideDocument.require(role != null && !role.isBlank(), "role required");
    GuideDocument.require(command != null && !command.isBlank(), "command required");
    String[] v = command.strip().split("\\s+");
    GuideDocument.require("/coach".equals(v[0]), "expected /coach command");
    if (v.length == 3 && v[1].equals("skills")) {
      return stock.diagnosticSkills(role, parseInt(v[2], "character level"));
    }
    GuideDocument.require(
        v.length == 11,
        "/coach SKILL RANK LEVEL TARGET_LEVEL ATK CRIT_BONUS CRIT_MULT ELEM_LEVEL TARGET_ARMOR"
            + " TARGET_RESIST");
    int rank = parseInt(v[2], "skill rank");
    int level = parseInt(v[3], "character level");
    int defender = parseInt(v[4], "target level");
    GuideDocument.require(defender >= 1 && defender <= 150, "invalid target level");
    var skill = stock.ability(role, v[1], rank, level);
    String attr = skill.element().strip().split("\\s+")[0];
    var stats =
        Map.of(
            "AttackPower",
            bounded(v[5], 0.0, 1e9, true, "attack power"),
            "CriticalBonusRate",
            bounded(v[6], 0.0, 10.0, false, "crit bonus rate"),
            "CriticalDamageRate",
            bounded(v[7], 1.0, 100.0, false, "crit damage multiplier"),
            "ElementalEnchant" + attr + "Level",
            bounded(v[8], 0.0, 1e6, false, "elemental enchant level"));
    var own = new DamageFormulaEngine.Actor(level, true, "PLAYER", stats);
    var foe =
        new DamageFormulaEngine.Actor(
            defender,
            false,
            "NORMAL",
            Map.of("Armor", number(v[9]), "Resist_" + attr, number(v[10])));
    return coach.scenario(own, foe, skill, rank);
  }

  public static double number(String text) {
    return bounded(text, 0.0, 1e9, false, "scenario number");
  }

  private static double bounded(
      String text, double min, double max, boolean strictMin, String label) {
    GuideDocument.require(text != null && !text.isBlank(), "invalid " + label);
    double v;
    try {
      v = Double.parseDouble(text);
    } catch (NumberFormatException error) {
      throw new IllegalArgumentException("invalid " + label, error);
    }
    boolean aboveMin = strictMin ? v > min : v >= min;
    GuideDocument.require(
        Double.isFinite(v) && aboveMin && v <= max, label + " out of range");
    return v;
  }

  private static int parseInt(String text, String label) {
    GuideDocument.require(text != null && !text.isBlank(), "invalid " + label);
    try {
      return Integer.parseInt(text);
    } catch (NumberFormatException error) {
      throw new IllegalArgumentException("invalid " + label, error);
    }
  }
}
