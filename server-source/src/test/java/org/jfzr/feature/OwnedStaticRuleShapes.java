// 【模块职责】用完整原始可读静态规则比较重构前后的字段投影，不读任何玩家数据。
// 【上游入口】机主指定的只读 Resource；日常规则和收藏目录由当前生产解析器加载。
// 【不变量】摘要涵盖全部明确原字段，稳定排序仅用于比较，不改变产品逻辑顺序。
// 【复核】相同静态源旧新输出须一致；本例不是客户端或奖励落盘验收。
package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.TreeSet;

public final class OwnedStaticRuleShapes {
  private OwnedStaticRuleShapes() {}

  public static void main(String[] args) throws Exception {
    Path root = Path.of(args[0]);
    var daily = DailyMissionRules.load(root);
    var collections = CollectionPassiveService.catalog(root.toString());
    if (daily.rules().isEmpty() || collections.isEmpty()) {
      throw new AssertionError("Expected real static rule catalogues");
    }
    MessageDigest first = MessageDigest.getInstance("SHA-256");
    MessageDigest second = MessageDigest.getInstance("SHA-256");
    for (var rule : new TreeMap<>(daily.rules()).values()) {
      add(first, rule.id(), rule.period(), rule.minLevel(), rule.maxLevel(), rule.completeLevel(),
          rule.completeMaxLevel(), rule.prerequisite(), new TreeSet<>(rule.days()), rule.event(),
          new TreeMap<>(rule.targets()), rule.reward().gold(), rule.reward().xp(), rule.reward().points(),
          new TreeMap<>(rule.reward().items()));
    }
    for (var pair : new TreeMap<>(collections).entrySet()) {
      var row = pair.getValue();
      add(second, pair.getKey(), row.category(), row.id(), new TreeSet<>(row.targetItems()),
          new TreeMap<>(row.rewardStatus()), new TreeSet<>(row.registrations()));
    }
    System.out.printf("OWNED_DAILY_SHAPES rows=%d unsupported=%d sha=%s%n",
        daily.rules().size(), daily.unsupported(), HexFormat.of().formatHex(first.digest()));
    System.out.printf("OWNED_COLLECTION_SHAPES rows=%d sha=%s%n",
        collections.size(), HexFormat.of().formatHex(second.digest()));
  }

  private static void add(MessageDigest digest, Object... fields) {
    for (Object value : fields) {
      byte[] raw = String.valueOf(value).getBytes(StandardCharsets.UTF_8);
      digest.update((byte) (raw.length >>> 24));
      digest.update((byte) (raw.length >>> 16));
      digest.update((byte) (raw.length >>> 8));
      digest.update((byte) raw.length);
      digest.update(raw);
    }
    digest.update((byte) 0);
  }
}
