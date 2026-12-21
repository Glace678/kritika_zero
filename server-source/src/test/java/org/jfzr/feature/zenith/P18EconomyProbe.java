// 只读见证：实际 Java 等级天平与单机经济输出。输出目的地由调用方新建；不读写角色。
package org.jfzr.feature.zenith;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import org.jfzr.balance.SoloEconomy;

public final class P18EconomyProbe {
  public static void main(String[] args) throws Exception {
    if (args.length == 1) {
      CrossLevelBalanceEngine.loadFromResourceRoot(Path.of(args[0]));
      return;
    }
    var engine = CrossLevelBalanceEngine.loadFromResourceRoot(Path.of(args[0]));
    try (var out = new PrintWriter(Files.newBufferedWriter(Path.of(args[1])))) {
      for (int level = 15; level <= 75; level++) {
        var row = engine.curveFor(level);
        out.print(level);
        for (var component : row.getClass().getRecordComponents()) {
          if (component.getType().equals(double.class)) {
            out.print("\t" + component.getAccessor().invoke(row));
          }
        }
        out.println();
      }
    }
    try (var out = new PrintWriter(Files.newBufferedWriter(Path.of(args[2])))) {
      for (int n = 1; n <= 150; n++) {
        for (String grade : args[3].split(",")) {
          writeFees(out, n, grade);
        }
      }
    }
    ratios(engine, Path.of(args[4]));
    for (String name : new String[] {"missing", "duplicate", "zero", "nonfinite", "wrong-column"}) {
      try {
        CrossLevelBalanceEngine.loadFromResourceRoot(Path.of(args[5], name));
        throw new AssertionError("accepted invalid source: " + name);
      } catch (IllegalArgumentException expected) {
        System.out.println("rejected " + name + ": " + expected.getMessage());
      }
    }
  }

  private static void ratios(CrossLevelBalanceEngine engine, Path file) throws Exception {
    try (var out = new PrintWriter(Files.newBufferedWriter(file))) {
      for (int member = 15; member <= 75; member++) {
        for (int anchor = 15; anchor <= 75; anchor++) {
          var v = engine.scaleMember(77L, member, anchor, 1, 1, 1, 1, 1, 1, 1);
          out.println(
              member
                  + "\t"
                  + anchor
                  + "\t"
                  + v.attackPower()
                  + "\t"
                  + v.armor()
                  + "\t"
                  + v.maxHp()
                  + "\t"
                  + v.maxMp()
                  + "\t"
                  + v.criticalRating()
                  + "\t"
                  + v.attackSpeed()
                  + "\t"
                  + v.moveSpeed()
                  + "\t"
                  + v.contributionWeight()
                  + "\t"
                  + v.dropProtected());
        }
      }
    }
  }

  private static void writeFees(PrintWriter out, int level, String grade) {
    for (int step : new int[] {0, 7, 15}) {
      out.printf(
          "%d\t%s\t%d\t%d\t%d\t%d%n",
          level,
          grade,
          step,
          SoloEconomy.sell(level, grade, "COMMON"),
          SoloEconomy.sell(level, grade, "EQUIPMENT"),
          SoloEconomy.enhanceFee(level, step));
    }
  }
}
