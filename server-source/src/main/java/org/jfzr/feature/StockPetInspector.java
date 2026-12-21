// 【模块职责】以固定原表和独立摘要导出可比对的远征规则，不读取任何玩家数据库。
// 【上下游】机主合法明文 Resource 根、DBList 和远征表散列；输出 UTF-8 的规范 TSV。
// 【不变量】奖励行保留原次序、十进制和缺省标记；本工具不能设置余额、开任务或发奖。
// 【修改指南】表演示与实际玩家派遣/领取分开，不把表权重误当成已证的抽签协议。
package org.jfzr.feature;

import java.nio.file.Path;
import java.util.TreeMap;

public final class StockPetInspector {
  private StockPetInspector() {}

  public static void main(String[] args) throws Exception {
    if (args.length != 3) {
      throw new IllegalArgumentException("Resource-root DBList-sha256 pet-table-sha256");
    }
    var catalog = StockPetExpeditions.load(Path.of(args[0]), args[1], args[2]);
    System.out.println("META\t" + catalog.repeatFactor() + "\t" + catalog.specialClaimItem());
    for (var cost : new TreeMap<>(catalog.claimCosts()).entrySet()) {
      System.out.println("COST\t" + cost.getKey() + "\t" + cost.getValue());
    }
    for (var area : new TreeMap<>(catalog.areas()).values()) {
      System.out.printf(
          "AREA\t%d\t%d\t%d\t%d\t%s\t%s%n",
          area.id(),
          area.durationMinutes(),
          area.seconds(),
          area.needCharm(),
          area.rewardTable(),
          area.nameKey());
    }
    for (var group : new TreeMap<>(catalog.rewards()).entrySet()) {
      int index = 0;
      for (var row : group.getValue()) {
        System.out.printf(
            "ROW\t%s\t%d\t%s\t%d\t%s\t%s\t%s%n",
            group.getKey(),
            ++index,
            row.item(),
            row.quantity(),
            row.weight().toPlainString(),
            row.special(),
            row.shown());
      }
    }
  }
}
