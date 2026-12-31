// 【模块职责】定义《疾风之刃》原版奇雷诺斯骑士团赛季结算排名档位表与发奖回执 JSON 序列化。
// 【上游入口与下游输出】供 L004KirenosRewardService 按已归档排名与 DPS 解析档位并写入幂等账本回执。
// 【线程模型与不变量】全静态不可变表；零积分、非正名次或 100 名外一律返回空，绝不提供保底档位。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更档位区间或道具 ID 后运行 L004KirenosRewardSecurityTest 校验。

package org.jfzr.expansion.l004;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 原版奇雷诺斯骑士团赛季结算档位表（NO.1~NO.100，严禁零分或超百名保底）。 */
public final class L004KirenosTierTable {
  public static final int MAX_RANKED_POSITION = 100;
  private static final Pattern RECEIPT_ITEM_PATTERN = Pattern.compile(
      "\\{\\s*\"itemId\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"\\s*,\\s*"
          + "\"quantity\"\\s*:\\s*(\\d+)\\s*,\\s*"
          + "\"delivered\"\\s*:\\s*(true|false)\\s*\\}");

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
    public TierSpec {
      items = List.copyOf(items);
    }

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

  /** 解析账本 reward_payload_json 中的 items 回执数组，供待补发道具核销使用。 */
  public static List<GrantedItemReceipt> parseGrantedItemReceipts(String rewardPayloadJson) {
    if (rewardPayloadJson == null || rewardPayloadJson.isBlank()) {
      return List.of();
    }
    int[] bounds = findItemsArrayBounds(rewardPayloadJson);
    if (bounds == null) {
      return List.of();
    }
    String slice = rewardPayloadJson.substring(bounds[0], bounds[1]);
    Matcher matcher = RECEIPT_ITEM_PATTERN.matcher(slice);
    List<GrantedItemReceipt> out = new ArrayList<>();
    while (matcher.find()) {
      String itemId = unescapeJson(matcher.group(1));
      int quantity = Integer.parseInt(matcher.group(2));
      boolean delivered = Boolean.parseBoolean(matcher.group(3));
      if (!itemId.isBlank() && quantity > 0) {
        out.add(new GrantedItemReceipt(itemId, quantity, delivered));
      }
    }
    return List.copyOf(out);
  }

  /** 判断回执列表中是否存在尚未入包的待补发道具。 */
  public static boolean hasPendingItems(List<GrantedItemReceipt> receipts) {
    for (GrantedItemReceipt receipt : receipts) {
      if (!receipt.deliveredToInventory()) {
        return true;
      }
    }
    return false;
  }

  /** 原地替换 reward_payload_json 中的 items 数组，保留档位、名次与金币审计字段。 */
  public static String replaceReceiptItemsJson(
      String rewardPayloadJson, List<GrantedItemReceipt> updatedReceipts) {
    int[] bounds = findItemsArrayBounds(rewardPayloadJson);
    if (bounds == null) {
      throw new IllegalStateException("Ledger reward_payload_json missing items array");
    }
    StringBuilder sb = new StringBuilder(rewardPayloadJson.length() + 64);
    sb.append(rewardPayloadJson, 0, bounds[0]);
    appendItemsJson(sb, updatedReceipts);
    sb.append(rewardPayloadJson, bounds[1], rewardPayloadJson.length());
    return sb.toString();
  }

  private static int[] findItemsArrayBounds(String json) {
    int keyIdx = json.indexOf("\"items\"");
    if (keyIdx < 0) {
      return null;
    }
    int openBracket = json.indexOf('[', keyIdx);
    if (openBracket < 0) {
      return null;
    }
    int closeBracket = json.indexOf(']', openBracket + 1);
    if (closeBracket < 0) {
      return null;
    }
    return new int[] {openBracket + 1, closeBracket};
  }

  private static String unescapeJson(String escaped) {
    if (escaped == null || escaped.indexOf('\\') < 0) {
      return escaped == null ? "" : escaped;
    }
    return escaped.replace("\\\"", "\"").replace("\\\\", "\\");
  }

  private static String escapeJson(String raw) {
    if (raw == null) {
      return "";
    }
    return raw.replace("\\", "\\\\").replace("\"", "\\\"");
  }
}
