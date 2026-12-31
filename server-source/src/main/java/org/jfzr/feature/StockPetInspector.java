// 【模块职责】以固定原表和独立摘要导出可比对的远征规则，不读取任何玩家数据库。
// 【上下游】机主合法明文 Resource 根、DBList 和远征表散列；输出 UTF-8 的规范 TSV。
// 【不变量】奖励行保留原次序、十进制和缺省标记；本工具不能设置余额、开任务或发奖。
// 【修改指南】表演示与实际玩家派遣/领取分开，不把表权重误当成已证的抽签协议。
package org.jfzr.feature;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;

public final class StockPetInspector {
  public record Summary(
      int areaCount,
      int rewardTableCount,
      int rewardRowCount,
      int repeatFactor,
      String specialClaimItem,
      int claimCostCount) {}

  private StockPetInspector() {}

  public static Summary validate(StockPetExpeditions.Catalog catalog) {
    if (catalog == null || catalog.areas().isEmpty()) {
      throw new IllegalArgumentException("expedition catalog has no areas");
    }
    if (catalog.repeatFactor() < 0) {
      throw new IllegalArgumentException("invalid expedition repeat factor");
    }
    if (catalog.specialClaimItem() == null || catalog.specialClaimItem().isBlank()) {
      throw new IllegalArgumentException("missing special claim item");
    }
    for (var area : catalog.areas().values()) {
      if (area.durationMinutes() <= 0 || area.needCharm() < 0) {
        throw new IllegalArgumentException("invalid area parameters for area " + area.id());
      }
      if (catalog.rewardsForArea(area.id()).isEmpty()) {
        throw new IllegalArgumentException("empty reward table for area " + area.id());
      }
    }
    for (var entry : catalog.claimCosts().entrySet()) {
      if (entry.getKey() == null
          || entry.getKey().isBlank()
          || entry.getValue() == null
          || entry.getValue() < 0) {
        throw new IllegalArgumentException("invalid special claim cost");
      }
    }
    int rewardRowCount = 0;
    for (var rows : catalog.rewards().values()) {
      rewardRowCount += rows.size();
    }
    return new Summary(
        catalog.areas().size(),
        catalog.rewards().size(),
        rewardRowCount,
        catalog.repeatFactor(),
        catalog.specialClaimItem(),
        catalog.claimCosts().size());
  }

  public static List<String> formatTsv(StockPetExpeditions.Catalog catalog) {
    List<String> lines = new ArrayList<>();
    lines.add("META\t" + catalog.repeatFactor() + "\t" + catalog.specialClaimItem());
    for (var cost : new TreeMap<>(catalog.claimCosts()).entrySet()) {
      lines.add("COST\t" + cost.getKey() + "\t" + cost.getValue());
    }
    for (var area : new TreeMap<>(catalog.areas()).values()) {
      lines.add(
          String.format(
              Locale.ROOT,
              "AREA\t%d\t%d\t%d\t%d\t%s\t%s",
              area.id(),
              area.durationMinutes(),
              area.seconds(),
              area.needCharm(),
              area.rewardTable(),
              area.nameKey()));
    }
    for (var group : new TreeMap<>(catalog.rewards()).entrySet()) {
      int index = 0;
      for (var row : group.getValue()) {
        lines.add(
            String.format(
                Locale.ROOT,
                "ROW\t%s\t%d\t%s\t%d\t%s\t%s\t%s",
                group.getKey(),
                ++index,
                row.item(),
                row.quantity(),
                row.weight().toPlainString(),
                row.special(),
                row.shown()));
      }
    }
    return List.copyOf(lines);
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 3) {
      throw new IllegalArgumentException("Resource-root DBList-sha256 pet-table-sha256");
    }
    var catalog = StockPetExpeditions.load(Path.of(args[0]), args[1], args[2]);
    validate(catalog);
    for (String line : formatTsv(catalog)) {
      System.out.println(line);
    }
  }
}
