/*
 * 【模块职责】把当前装备快照转换为在线装备变更和已捕获包的投影。
 * 【上游入口与下游输出】EquipmentActions 与 EnhanceSync 使用 0x4BE3 装备变化；GameContext 出站调用 rewrite。
 * 【线程模型与不变量】只使用会话当前装备快照，不更改库存；UID、槽位和角色绑定须一致。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改派发结构后跑 p4_feature_completion_e2e.py，核对装备、强化与重登。
 */
package org.jfzr.protocol;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.session.Session;

public final class EquipmentSync {
  private EquipmentSync() {}

  public static EquipmentCodec.Weapon weapon(EquipmentSnapshot equipmentSnapshot) {
    EquipmentSnapshot.Item item = equipmentSnapshot.mainWeapon();
    return item == null ? null : wireItem(item);
  }

  public static EquipmentCodec.Weapon wireItem(EquipmentSnapshot.Item item) {
    return new EquipmentCodec.Weapon(
        item.itemHash(),
        item.serial(),
        item.stackCount(),
        item.grade(),
        item.durability(),
        item.maxDurability(),
        item.enhanceLevel(),
        item.status(),
        item.enhanceFactors());
  }

  private static Map<Integer, EquipmentCodec.Weapon> allItems(EquipmentSnapshot equipmentSnapshot) {
    TreeMap sortedLookup = new TreeMap();

    for (EquipmentSnapshot.Item item : equipmentSnapshot.items()) {
      if (sortedLookup.put(equipmentSnapshot.slotIndex(item.slot()), wireItem(item)) != null) {
        throw new IllegalArgumentException("Duplicate equipped BASIC slot");
      }
    }

    return sortedLookup;
  }

  private static Map<Integer, EquipmentCodec.Weapon> actorItems(
      EquipmentSnapshot equipmentSnapshot) {
    Map lookup = allItems(equipmentSnapshot);
    if (equipmentSnapshot.mainWeapon() == null) {
      lookup.put(0, null);
    }

    return lookup;
  }

  public static Packet delta(
      EquipmentSnapshot equipmentSnapshot,
      String deltaKey,
      int deltaIndex,
      String slotIndex,
      boolean enabled) {
    EquipmentSnapshot.Item item = equipmentSnapshot.item(slotIndex);
    Map lookup =
        Map.of(
            "Key",
            Map.of("Tab", 0L, "Slot", (long) equipmentSnapshot.slotIndex(slotIndex)),
            "Value",
            InventoryItemBusiness.equipped(item));
    return new Packet(
        19427,
        ActorInventoryNativeCodec.encode(
            19427,
            Map.of(
                "PlayerId",
                deltaKey,
                "Serial",
                Integer.toUnsignedLong(deltaIndex),
                "EquipmentChangeType",
                enabled ? "EQUIP" : "UNEQUIP",
                "EquipInfo",
                List.of(lookup),
                "OldSubAvatarSlots",
                List.of(),
                "NewSubAvatarSlots",
                List.of(),
                "AvatarSetVisualEffectInfos",
                List.of())));
  }

  public static Packet rewrite(Session clientSession, Packet packet) {
    EquipmentSnapshot equipmentSnapshot = clientSession.equipmentSnapshot();
    if (equipmentSnapshot == null) {
      return packet;
    } else {
      return switch (packet.opcode()) {
        case 19427 ->
            !EquipmentCodec.equipmentChangeType(packet.body()).equals("INVALIDATE")
                ? packet
                : new Packet(
                    packet.opcode(),
                    EquipmentCodec.patchSetEquipmentSlots(
                        packet.body(), actorItems(equipmentSnapshot)));
        case 48117 ->
            new Packet(
                packet.opcode(),
                EquipmentCodec.patchPlayerEquipment(packet.body(), allItems(equipmentSnapshot)));
        case 56648 ->
            new Packet(
                packet.opcode(),
                EquipmentBuilder.build(
                    clientSession.account(), playerName(packet.body()), equipmentSnapshot));
        default -> packet;
      };
    }
  }

  private static String playerName(byte[] payload) {
    Object[] arguments = RoleListBuilder.readWstr(payload, 0);
    Object[] currentArguments = RoleListBuilder.readWstr(payload, (Integer) arguments[1]);
    return (String) currentArguments[0];
  }
}
