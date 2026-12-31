// 【职责】验证普通物品包请求与关卡奖励的已有字段、顺序和拒绝原因。
// 【输入输出】自造玩家名、数量与空物品结构；同一真实JDK回归在改动前后JAR运行。
// 【不变量】正常字节、字段和值不变；每种无效业务输入仍保留原拒绝。
// 【复核】本地编解码器不写存档，不替代旧客户端或游戏战斗。
package org.jfzr.protocol;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

public final class OrdinaryRewardRequestRegression {
  private static void require(boolean passed, String reason) {
    if (!passed) {
      throw new AssertionError(reason);
    }
  }

  private static void refused(Runnable parse, String reason) {
    try {
      parse.run();
    } catch (IllegalArgumentException failure) {
      require(reason.equals(failure.getMessage()), "ordinary rejection changed: " + failure);
      return;
    }
    throw new AssertionError("ordinary malformed content accepted: " + reason);
  }

  private static PacketWriter packageHeader(String item, String map, int count) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(item))
        .bytes(RoleListBuilder.wstr("OwnedRequirement")).fieldTag(map)
        .fieldTag("associative_array").u32(count);
  }

  private static PacketWriter selection(PacketWriter out, String key, int quantity) {
    return out.bytes(RoleListBuilder.wstr(key)).u32(quantity);
  }

  private static byte[] packageTail(PacketWriter out, int count, int cash, int suffix) {
    return out.u32(count).u32(3).u16(7).u8(cash).bytes(new byte[suffix]).toByteArray();
  }

  private static void ordinaryPackages(MessageDigest digest) {
    for (int suffix : new int[] {0, 3}) {
      for (int cash : new int[] {0, 1}) {
        var writer = packageHeader("OwnedPack", "SelectItemIds", 2);
        selection(writer, "OwnedA", 3);
        selection(writer, "OwnedB", 5);
        byte[] wire = packageTail(writer, 4, cash, suffix);
        var result = PackageUseCodec.request(wire);
        require(result.item().equals("OwnedPack") && result.require().equals("OwnedRequirement"),
            "package identities differ");
        require(result.selected().equals(Map.of("OwnedA", 3, "OwnedB", 5))
            && result.count() == 4 && result.tab() == 3 && result.slot() == 7
            && result.cash() == (cash != 0), "package fields differ");
        digest.update(wire);
      }
    }
  }

  private static void rejectedPackages() {
    refused(() -> PackageUseCodec.request(packageTail(packageHeader("A", "Other", 0), 1, 0, 0)),
        "Invalid package selection map");
    refused(() -> PackageUseCodec.request(packageTail(packageHeader("A", "SelectItemIds", 1025), 1, 0, 0)),
        "Invalid package selection count");
    var duplicate = packageHeader("A", "SelectItemIds", 2);
    selection(duplicate, "B", 1);
    selection(duplicate, "B", 1);
    refused(() -> PackageUseCodec.request(packageTail(duplicate, 1, 0, 0)),
        "Invalid package item selection");
    var zero = selection(packageHeader("A", "SelectItemIds", 1), "B", 0);
    refused(() -> PackageUseCodec.request(packageTail(zero, 1, 0, 0)), "Invalid package item selection");
    refused(() -> PackageUseCodec.request(packageTail(packageHeader("", "SelectItemIds", 0), 1, 0, 0)),
        "Invalid package request tail");
    refused(() -> PackageUseCodec.request(packageTail(packageHeader("A", "SelectItemIds", 0), 1, 2, 0)),
        "Invalid package request tail");
    refused(() -> PackageUseCodec.request(packageTail(packageHeader("A", "SelectItemIds", 0), 1, 0, 1)),
        "Invalid package request tail");
  }

  private static void ordinaryRewards(MessageDigest digest) {
    byte[] emptyItem = new PacketWriter().u16(24720).u16(0).u32(0).toByteArray();
    for (int count : new int[] {0, 1, 16}) {
      var items = new ArrayList<StageSettlementCodec.RewardItem>();
      for (int index = 0; index < count; index++) {
        items.add(new StageSettlementCodec.RewardItem(index % 3, emptyItem));
      }
      var original = new StageSettlementCodec.Reward("OwnedPlayer", items, "OwnedMvp", 2);
      byte[] wire = StageSettlementCodec.reward(original);
      var result = StageSettlementCodec.readReward(wire);
      require(result.player().equals(original.player()) && result.mvp().equals(original.mvp())
          && result.index() == original.index() && result.items().size() == count, "reward fields differ");
      require(Arrays.equals(wire, StageSettlementCodec.reward(result)), "reward byte round trip differs");
      digest.update(wire);
    }
  }

  private static PacketWriter rewardHeader(int ownerCount, String ownerTag, int items) {
    return new PacketWriter().fieldTag("RewardItems").u16(14652).u32(ownerCount)
        .fieldTag(ownerTag).u16(45978).bytes(RoleListBuilder.wstr("Owned"))
        .fieldTag("value").u16(14652).u32(items);
  }

  private static void rejectedRewards() {
    refused(() -> StageSettlementCodec.readReward(rewardHeader(0, "item_0", 0).toByteArray()),
        "Expected one local reward owner");
    refused(() -> StageSettlementCodec.readReward(rewardHeader(1, "other", 0).toByteArray()),
        "Invalid reward owner pair");
    refused(() -> StageSettlementCodec.readReward(rewardHeader(1, "item_0", 17).toByteArray()),
        "Invalid rewards count");
    var wrongItem = rewardHeader(1, "item_0", 1).fieldTag("other").fieldTag("Apple::StageRewardItem");
    refused(() -> StageSettlementCodec.readReward(wrongItem.toByteArray()), "Invalid StageRewardItem");
    var missingItem = rewardHeader(1, "item_0", 1).fieldTag("item_0")
        .fieldTag("Apple::StageRewardItem").u32(1).fieldTag("other");
    refused(() -> StageSettlementCodec.readReward(missingItem.toByteArray()), "Missing Item field");
    byte[] suffix = StageSettlementCodec.reward(new StageSettlementCodec.Reward("Owned", List.of(), "", 0));
    refused(() -> StageSettlementCodec.readReward(Arrays.copyOf(suffix, suffix.length + 1)),
        "Unread reward suffix");
  }

  public static void main(String[] args) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    ordinaryPackages(digest);
    ordinaryRewards(digest);
    rejectedPackages();
    rejectedRewards();
    System.out.println("OWNED_REWARD_REQUEST ordinary7 rejected13 " + HexFormat.of().formatHex(digest.digest()));
  }
}
