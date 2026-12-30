// 【职责】回归普通容量、资源观察、空装备槽和通知字段；不涉及授权与原客户端。
// 【输入输出】完全自造普通会话与展示字节；原新JDK运行并比对结果。
// 【不变量】非本角色资源不更新，空槽原标签不变，通知拒绝原因不变。
// 【复核】既有W03业务夹具另跑，不把本测试冒称原版客户端体验。
package org.jfzr.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class OrdinaryResourcePresentationRegression {
  private static void require(boolean passed, String reason) {
    if (!passed) {
      throw new AssertionError(reason);
    }
  }

  private static void notices(MessageDigest digest) {
    var notice = new WorldNoticeCodec.Notice(123, "Owned", 40, "Item", List.of("A", "B"), 77, 500);
    byte[] wire = WorldNoticeCodec.encode(notice);
    require(notice.equals(WorldNoticeCodec.decode(wire)), "ordinary notice fields");
    digest.update(wire);
    rejected(Arrays.copyOf(wire, wire.length + 1), "unread notice bytes");
    rejected(Arrays.copyOf(wire, wire.length - 1), "truncated notice");
    rejected(new byte[]{0, 0, 0, 0, 0, 0}, "notice string length");
  }

  private static void rejected(byte[] payload, String expected) {
    try {
      WorldNoticeCodec.decode(payload);
    } catch (IllegalArgumentException failure) {
      require(expected.equals(failure.getMessage()), "ordinary notice refusal differs");
      return;
    }
    throw new AssertionError("invalid notice accepted");
  }

  private static void emptySlots(MessageDigest digest) {
    byte[] wire = new byte[92];
    int offset = 4, status = 44;
    var view = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN);
    view.putInt(offset, -829493343);
    view.putInt(offset + 8, -1281723469);
    view.putInt(status, -829490061);
    wire[91] = 9;
    byte[] before = wire.clone();
    byte[] changed = RoleEquipmentSlots.clearEquipSlotAsEmptyWString(wire, offset);
    require(changed != null && changed.length == offset + 24 + wire.length - status,
        "ordinary empty-slot size");
    require(Arrays.equals(before, wire) && changed[changed.length - 1] == 9, "ordinary input changed");
    require(RoleTextFields.readU32(changed, offset + 24) == -829490061, "remaining status changed");
    digest.update(changed);
    require(RoleEquipmentSlots.clearEquipSlotAsEmptyWString(null, offset) == null, "null slot");
    require(RoleEquipmentSlots.clearEquipSlotAsEmptyWString(new byte[20], offset) == null, "short slot");
    require(RoleEquipmentSlots.clearEquipSlotAsEmptyWString(new byte[92], offset) == null, "wrong main tag");
    view.putInt(status, 0);
    require(RoleEquipmentSlots.clearEquipSlotAsEmptyWString(wire, offset) == null, "missing status");
  }

  private static void resources() {
    Session session = new Session("OwnedFixture", null, Stage.GAME);
    session.characterId(1);
    session.playerSerial(123);
    session.combatPlayerHp(7);
    session.combatPlayerMp(8);
    var status = new Packet(8730, StatusBundleCodec.build(123, Map.of("Hp", 50.0, "Mp", 30.0)));
    ConsumableResourceSync.afterPacket(null, session, status);
    require(session.combatPlayerHp() == 50 && session.combatPlayerMp() == 30, "ordinary status");
    var other = new Packet(8730, StatusBundleCodec.build(124, Map.of("Hp", 1.0, "Mp", 1.0)));
    ConsumableResourceSync.afterPacket(null, session, other);
    require(session.combatPlayerHp() == 50 && session.combatPlayerMp() == 30, "other actor status");
    var health = new Packet(59254, new PacketWriter().u32(123).u64(88).toByteArray());
    ConsumableResourceSync.afterPacket(null, session, health);
    require(session.combatPlayerHp() == 88 && session.combatPlayerMp() == 30, "ordinary health");
    ConsumableResourceSync.afterPacket(null, session, new Packet(59254, new byte[11]));
    require(session.combatPlayerHp() == 88, "short health observation");
    session.characterId(0);
    require(InventoryCapacitySync.rewrite(null, session, status) == status, "unselected display");
    session.characterId(1);
    var unrelated = new Packet(9317, new PacketWriter().bytes(RoleListBuilder.wstr("Owned")).u32(40)
        .toByteArray());
    require(InventoryCapacitySync.rewrite(null, session, unrelated) == unrelated, "unrelated capacity key");
  }

  public static void main(String[] args) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    notices(digest);
    emptySlots(digest);
    resources();
    System.out.println("OWNED_RESOURCE_PRESENTATION regular-and-refused "
        + HexFormat.of().formatHex(digest.digest()));
  }
}
