/* 【模块职责】维护奇雷诺斯骑士团原版赛季结算排名档位、骑士团等级与奖励包定义。
 * 【上游入口与下游输出】供 L004KirenosRewardService_PR1001 解析排名档位并序列化账本 reward_payload_json。
 * 【线程模型与不变量】纯不可变静态表，线程安全；零积分、无排名或超百名严格返回空，绝不发保底奖励。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整档位区间或道具 ID 后运行 L004KirenosRewardSecurityTest_PR1001 验真。
 */

package org.jfzr.expansion.l004;

import java.util.List;
import java.util.Optional;

/** Original Kritika Kirenos Knights season settlement rank tiers (Top 100 only, no fallback). */
public final class L004KirenosTierTable_PR1001 {
  public static final int MAX_REWARD_RANK = 100;

  public record RewardItem(String itemId, int count) {
    public RewardItem {
      if (itemId == null || itemId.isBlank()) {
        throw new IllegalArgumentException("Reward itemId must not be blank");
      }
      if (count <= 0) {
        throw new IllegalArgumentException("Reward item count must be positive");
      }
    }
  }

  public record TierSpec(
      String tierId,
      String tierName,
      int minRank,
      int maxRank,
      int knightsLevel,
      long goldReward,
      List<RewardItem> items) {
    public TierSpec {
      items = List.copyOf(items);
    }

    public boolean matchesRank(int rank) {
      return rank >= minRank && rank <= maxRank;
    }
  }

  public record DeliveryRecord(String itemId, int count, String deliveryMode) {}

  private static final List<TierSpec> TIERS = List.of(
      new TierSpec(
          "KIRENOS_GOLD_NO1",
          "黄金骑士团",
          1,
          1,
          5,
          500_000L,
          List.of(
              new RewardItem("CN_Reward_Box_Kirenos_01_Bind", 1),
              new RewardItem("CN_Emblem_Kirenos_01_Bind", 1))),
      new TierSpec(
          "KIRENOS_SAPPHIRE_NO2",
          "蓝宝石骑士团",
          2,
          2,
          4,
          300_000L,
          List.of(
              new RewardItem("CN_Reward_Box_Kirenos_02_Bind", 1),
              new RewardItem("CN_Emblem_Kirenos_02_Bind", 1))),
      new TierSpec(
          "KIRENOS_EMERALD_NO3",
          "绿宝石骑士团",
          3,
          3,
          3,
          200_000L,
          List.of(
              new RewardItem("CN_Reward_Box_Kirenos_03_Bind", 1),
              new RewardItem("CN_Emblem_Kirenos_03_Bind", 1))),
      new TierSpec(
          "KIRENOS_SILVER_NO4_50",
          "银色骑士团",
          4,
          50,
          2,
          100_000L,
          List.of(
              new RewardItem("CN_Reward_Box_Kirenos_04_Bind", 1),
              new RewardItem("CN_Emblem_Kirenos_04_Bind", 1))),
      new TierSpec(
          "KIRENOS_BRONZE_NO51_100",
          "青铜骑士团",
          51,
          100,
          1,
          50_000L,
          List.of(
              new RewardItem("CN_Reward_Box_Kirenos_05_Bind", 1),
              new RewardItem("CN_Emblem_Kirenos_05_Bind", 1))));

  private L004KirenosTierTable_PR1001() {}

  public static List<TierSpec> allTiers() {
    return TIERS;
  }

  /** Resolves the original Kirenos tier; returns empty for zero DPS, rank <= 0, or rank > 100. */
  public static Optional<TierSpec> resolve(int rank, long dps) {
    if (dps <= 0L || rank <= 0 || rank > MAX_REWARD_RANK) {
      return Optional.empty();
    }
    for (TierSpec tier : TIERS) {
      if (tier.matchesRank(rank)) {
        return Optional.of(tier);
      }
    }
    return Optional.empty();
  }

  /** Builds a deterministic JSON audit payload for {@code l004_kirenos_reward_ledger}. */
  public static String toPayloadJson(
      TierSpec tier,
      int rank,
      long dps,
      int classType,
      List<DeliveryRecord> deliveries) {
    StringBuilder sb = new StringBuilder(256);
    sb.append("{\"tierId\":\"").append(escapeJson(tier.tierId())).append('"');
    sb.append(",\"tierName\":\"").append(escapeJson(tier.tierName())).append('"');
    sb.append(",\"rank\":").append(rank);
    sb.append(",\"dps\":").append(dps);
    sb.append(",\"classType\":").append(classType);
    sb.append(",\"knightsLevel\":").append(tier.knightsLevel());
    sb.append(",\"gold\":").append(tier.goldReward());
    sb.append(",\"items\":[");
    for (int i = 0; i < deliveries.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      appendDelivery(sb, deliveries.get(i));
    }
    sb.append("]}");
    return sb.toString();
  }

  private static void appendDelivery(StringBuilder sb, DeliveryRecord record) {
    sb.append("{\"itemId\":\"").append(escapeJson(record.itemId())).append('"');
    sb.append(",\"count\":").append(record.count());
    sb.append(",\"mode\":\"").append(escapeJson(record.deliveryMode())).append("\"}");
  }

  private static String escapeJson(String raw) {
    if (raw == null) {
      return "";
    }
    StringBuilder out = new StringBuilder(raw.length());
    for (int i = 0; i < raw.length(); i++) {
      char ch = raw.charAt(i);
      if (ch == '"' || ch == '\\') {
        out.append('\\').append(ch);
      } else {
        out.append(ch);
      }
    }
    return out.toString();
  }
}
