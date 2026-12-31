// 【模块职责】定义《疾风之刃》原版奇雷诺斯骑士团赛季结算排名档位表与发奖回执 JSON 序列化。
// 【上游入口与下游输出】供 L004KirenosRewardService 按已归档排名与 DPS 解析档位并写入幂等账本回执。
// 【线程模型与不变量】全静态不可变表；零积分、非正名次或 100 名外一律返回空，绝不提供保底档位。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更档位区间或道具 ID 后运行 L004KirenosRewardSecurityTest 校验。

package org.jfzr.expansion.l004;

import java.util.List;
import java.util.Optional;

/** 原版奇雷诺斯骑士团赛季结算档位表（NO.1~NO.100，严禁零分或超百名保底）。 */
public final class L004KirenosTierTable {
  public static final int MAX_RANKED_POSITION = 100;

  public record RewardItemSpec(String itemId, int quantity) {
    public RewardItemSpec {
      if (itemId == null || itemId.isBlank() || quantity <= 0) {
        throw new IllegalArgumentException("Invalid reward item spec");
      }
    }
  }

  public record TierSpec(
      String tierId,
      String displayName,
      int minRank,
      int maxRank,
      int knightsLevel,
      long goldReward,
      List<RewardItemSpec> items) {
    public boolean matchesRank(int rank) {
      return rank >= minRank && rank <= maxRank;
    }
  }

  public record GrantedItemReceipt(String itemId, int quantity, boolean deliveredToInventory) {}

  private static final List<TierSpec> TIERS = List.of(
      new TierSpec(
          "GOLD_KNIGHTS",
          "黄金骑士团",
          1,
          1,
          10,
          500_000L,
          List.of(
              new RewardItemSpec("CN_Reward_Box_Kirenos_01_Bind", 1),
              new RewardItemSpec("CN_Emblem_Kirenos_01_Bind", 1))),
      new TierSpec(
          "SAPPHIRE_KNIGHTS",
          "蓝宝石骑士团",
          2,
          2,
          9,
          350_000L,
          List.of(
              new RewardItemSpec("CN_Reward_Box_Kirenos_02_Bind", 1),
              new RewardItemSpec("CN_Emblem_Kirenos_02_Bind", 1))),
      new TierSpec(
          "EMERALD_KNIGHTS",
          "绿宝石骑士团",
          3,
          3,
          8,
          250_000L,
          List.of(
              new RewardItemSpec("CN_Reward_Box_Kirenos_03_Bind", 1),
              new RewardItemSpec("CN_Emblem_Kirenos_03_Bind", 1))),
      new TierSpec(
          "SILVER_KNIGHTS",
          "银色骑士团",
          4,
          50,
          6,
          120_000L,
          List.of(
              new RewardItemSpec("CN_Reward_Box_Kirenos_04_Bind", 1),
              new RewardItemSpec("CN_Emblem_Kirenos_04_Bind", 1),
              new RewardItemSpec("CN_Kirenos_RankTitle_Item_Top50", 1))),
      new TierSpec(
          "BRONZE_KNIGHTS",
          "青铜骑士团",
          51,
          100,
          4,
          50_000L,
          List.of(
              new RewardItemSpec("CN_Reward_Box_Kirenos_05_Bind", 1),
              new RewardItemSpec("CN_Emblem_Kirenos_05_Bind", 1),
              new RewardItemSpec("CN_Kirenos_RankTitle_Item_Top100", 1))));

  private L004KirenosTierTable() {}

  public static List<TierSpec> allTiers() {
    return TIERS;
  }

  /** 按原版排名区间与正数 DPS 匹配档位；零积分、非正名次或 100 名外返回空。 */
  public static Optional<TierSpec> resolve(int rank, long dps) {
    if (rank < 1 || rank > MAX_RANKED_POSITION || dps <= 0L) {
      return Optional.empty();
    }
    for (TierSpec tier : TIERS) {
      if (tier.matchesRank(rank)) {
        return Optional.of(tier);
      }
    }
    return Optional.empty();
  }

  /** 生成可审计、可重放的领奖回执 JSON。 */
  public static String toRewardPayloadJson(
      TierSpec tier,
      int rank,
      long dps,
      int classType,
      long goldGranted,
      List<GrantedItemReceipt> receipts) {
    StringBuilder sb = new StringBuilder(256);
    sb.append('{');
    sb.append("\"tierId\":\"").append(escapeJson(tier.tierId())).append('"');
    sb.append(",\"rank\":").append(rank);
    sb.append(",\"dps\":").append(dps);
    sb.append(",\"classType\":").append(classType);
    sb.append(",\"knightsLevel\":").append(tier.knightsLevel());
    sb.append(",\"goldGranted\":").append(goldGranted);
    sb.append(",\"items\":[");
    appendItemsJson(sb, receipts);
    sb.append("]}");
    return sb.toString();
  }

  private static void appendItemsJson(StringBuilder sb, List<GrantedItemReceipt> receipts) {
    for (int i = 0; i < receipts.size(); i++) {
      GrantedItemReceipt item = receipts.get(i);
      if (i > 0) {
        sb.append(',');
      }
      sb.append("{\"itemId\":\"").append(escapeJson(item.itemId())).append('"');
      sb.append(",\"quantity\":").append(item.quantity());
      sb.append(",\"delivered\":").append(item.deliveredToInventory());
      sb.append('}');
    }
  }

  private static String escapeJson(String raw) {
    if (raw == null) {
      return "";
    }
    return raw.replace("\\", "\\\\").replace("\"", "\\\"");
  }
}
