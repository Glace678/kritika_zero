/* 【模块职责】以外部生成的逐击样本直接调用房间同款 DamageFormulaEngine，不连接角色存档。
 * 【上游入口与下游输出】客户端对账工具传入资源根、输入表和新输出文件；通过相同的种子返回分量。
 * 【线程模型与不变量】单进程单流。每个样本用两种随机浮动重算，校验真实结算和分量投影相同。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保留非有限值拒绝、零暴击临界点及 vanilla 开关负对照。
 */

package org.jfzr.combat;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.combat.DamageFormulaEngine.Actor;
import org.jfzr.combat.DamageFormulaEngine.Attack;

public final class ZenithImpactProbe {
  private final FormulaTables tables;
  private final DamageFormulaEngine engine;

  private ZenithImpactProbe(Path root) {
    tables = FormulaTables.load(root);
    engine = new DamageFormulaEngine(tables, SingleplayerBalanceProfile.DEFAULT_PHASE4, true);
    require(engine.usesZenith(), "inactive test profile");
    require(!new DamageFormulaEngine(tables, SingleplayerBalanceProfile.VANILLA, true).usesZenith(), "vanilla");
    require(!new DamageFormulaEngine(tables, SingleplayerBalanceProfile.DEFAULT_PHASE4).usesZenith(), "opt-in");
  }

  private static void require(boolean value, String label) {
    if (!value) {
      throw new AssertionError(label);
    }
  }

  private static Actor attacker(double[] fields) {
    var map = new HashMap<String, Double>();
    map.put("AttackPower", fields[3]);
    map.put("PhysicalAttackPower", fields[4]);
    map.put("MagicAttackPower", fields[5]);
    map.put("DamagePlusRate", fields[6]);
    map.put("TierAttackPower", fields[7]);
    map.put("TierAdjustmentRate", fields[8]);
    map.put("DamagePlus", fields[9]);
    map.put("PenetrationRating", fields[12]);
    map.put("CriticalRating", fields[13]);
    map.put("CriticalBonusRate", fields[15]);
    map.put("CriticalDamageRate", fields[16]);
    map.put("CriticalDamageRatePlusToMonster", fields[17]);
    map.put("ElementalEnchantFireLevel", fields[18]);
    map.put("ElementalEnchantIceLevel", fields[23]);
    return new Actor((int) fields[1], true, "PLAYER", map);
  }

  private static Actor target(double[] fields, double minusRate) {
    var stats = Map.of(
        "Armor", fields[11], "EvadeCriticalRating", fields[14],
        "Resist_Fire", fields[19], "Resist_Ice", fields[24],
        "Airborne", (double) ((int) fields[20] & 4), "DamageMinusRate", minusRate);
    return new Actor((int) fields[2], false, "BOSS", stats);
  }

  private static Attack flags(double[] fields) {
    String elements = switch ((int) fields[22]) {
      case 0 -> "None";
      case 1 -> "Fire";
      case 2 -> "Ice Fire";
      default -> throw new IllegalArgumentException("element mask");
    };
    int bits = (int) fields[20];
    return new Attack(fields[10], (bits & 1) != 0, (bits & 16) != 0, elements, "",
        false, (bits & 2) != 0, (bits & 32) != 0, (bits & 8) != 0);
  }

  private void evaluate(String line, BufferedWriter output) throws Exception {
    String[] tokens = line.split("\t", -1);
    require(tokens.length == 36 || tokens.length == 37, "input field count");
    double[] fields = new double[25];
    for (int index = 0; index < fields.length; index++) {
      fields[index] = Double.parseDouble(tokens[index]);
      require(Double.isFinite(fields[index]), "finite sample");
    }
    var source = attacker(fields);
    double minusRate = tokens.length == 37 ? Double.parseDouble(tokens[36]) : 0;
    require(Double.isFinite(minusRate), "finite target reduction");
    var target = target(fields, minusRate);
    var flags = flags(fields);
    var details = ZenithImpact.evaluate(tables, source, target, flags, fields[21]);
    String admission = verifySettlement(source, target, flags, fields[21], details);
    output.write(tokens[0]);
    for (double value : new double[]{details.power(), details.skill(), details.defense(), details.criticalScale(),
        details.element(), details.tactical(), details.chance(), details.criticalLimit()}) {
      require(Double.isFinite(value), "non-finite calculation");
      output.write("\t" + value);
    }
    output.write("\t" + Boolean.compare(details.critical(), false) + "\t" + details.amount());
    if (tokens.length == 37) {
      output.write("\t" + admission);
    }
    output.write("\n");
  }

  private String verifySettlement(
      Actor source, Actor target, Attack flags, double draw, ZenithImpact.Result details) {
    if (source.get("AttackPower", 0) <= 0) {
      // The panel can project a positive physical/magical pair. Actual combat still rejects a missing base.
      try {
        engine.roll(source, target, flags, 0, draw);
      } catch (IllegalArgumentException expected) {
        require("Missing authoritative attack power".equals(expected.getMessage()), "unexpected rejection");
        return "projection_only";
      }
      throw new AssertionError("missing attack power reached actual settlement");
    }
    var low = engine.roll(source, target, flags, 0, draw);
    var high = engine.roll(source, target, flags, 1, draw);
    require(low.equals(high) && low.amount() == details.amount(), "actual settlement mismatch");
    require(low.backAttack() == flags.backAttack() && low.critical() == details.critical(), "flags");
    return "settled";
  }

  private void reject(Actor source, Actor target, Attack action, double draw) {
    try {
      engine.roll(source, target, action, 0, draw);
    } catch (IllegalArgumentException | ArithmeticException expected) {
      return;
    }
    throw new AssertionError("invalid numeric input accepted");
  }

  private void controls() {
    var target = new Actor(1, false, "BOSS", Map.of("Armor", 0d));
    var stock = new Actor(1, true, "PLAYER", Map.of("AttackPower", 100d));
    var attack = Attack.ORDINARY;
    require(!engine.roll(stock, target, attack, 0, 0).critical(), "zero critical chance");
    reject(stock, target, attack, Double.NaN);
    reject(stock, target, attack, Double.NEGATIVE_INFINITY);
    reject(stock, target, attack, Math.nextUp(1.0));
    reject(stock, target, new Attack(0x1p53, false, false), 0);
    reject(stock, target, new Attack(Double.MAX_VALUE, false, false), 0);
    reject(new Actor(1, true, "PLAYER", Map.of("AttackPower", Double.NaN)), target, attack, 0);
  }

  public static void main(String[] args) throws Exception {
    var runner = new ZenithImpactProbe(Path.of(args[0]));
    runner.controls();
    int count = 0;
    try (var input = Files.newBufferedReader(Path.of(args[1]), StandardCharsets.US_ASCII);
        var output = Files.newBufferedWriter(
            Path.of(args[2]), StandardCharsets.US_ASCII, StandardOpenOption.CREATE_NEW)) {
      for (String row; (row = input.readLine()) != null;) {
        runner.evaluate(row, output);
        count++;
      }
    }
    require(count >= 10000, "minimum test size");
    System.out.printf("pid=%d rows=%d%n", ProcessHandle.current().pid(), count);
  }
}
