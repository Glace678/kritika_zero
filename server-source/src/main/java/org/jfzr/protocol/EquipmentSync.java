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
