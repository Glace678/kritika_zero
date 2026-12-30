// 【模块职责】核对普通组队空状态、各组合与目录页面的完整序列化字节。
// 【上游入口与下游输出】PartyModels 公开编码入口；用全新自造快照生成确定性摘要。
// 【不变量】编码保持字段顺序、容量与布尔状态，不连接任何原版客户端。
// 【修改指南】增加编码字段同时覆盖有队伍和无队伍的路径。
package org.jfzr.party;

import java.security.MessageDigest;
import java.util.List;
import java.util.HexFormat;
import org.jfzr.protocol.Packet;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;

public final class PartyWireRegression {
  private PartyWireRegression() {}

  public static void main(String[] args) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    var first = new MemberSnapshot(1, 11, "队长", 3, 50, 123, 456, 77, 89, "村庄",
        true, false, "", 4321, 98, 3);
    var second = new MemberSnapshot(2, 22, "第二位", 9, 40, 999, 1234, 33, 44, "城镇",
        false, true, "门", 6543, 12, 1);
    for (int i = 0; i < 192; i++) {
      var members = (i & 4) == 0 ? List.of(first) : List.of(first, second);
      var snapshot = fixture(i, members);
      record(digest, PartyModels.encodePartyInfoResult(null, (i & 1) != 0));
      record(digest, PartyModels.encodePartyInfoResult(snapshot, (i & 1) != 0));
      record(digest, PartyModels.encodePartyInfoListResult(List.of(snapshot), i + 1, i % 3));
    }
    System.out.println("OWNED_PARTY_WIRE_576 " + HexFormat.of().formatHex(digest.digest()));
  }

  private static PartySnapshot fixture(int i, List<MemberSnapshot> members) {
    return new PartySnapshot(i + 5, "房间" + i, "组队" + i, "区域", i * 31, "关卡",
        i % 10, 1 + i % 4, (i & 2) != 0, (i & 8) != 0,
        LootRule.values()[i % LootRule.values().length], 1, "队长", (i & 16) != 0, i % 3,
        members);
  }

  private static void record(MessageDigest digest, Packet packet) {
    digest.update((byte) (packet.opcode() & 255));
    digest.update((byte) (packet.opcode() >>> 8));
    digest.update(packet.body());
  }
}
