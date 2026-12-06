package org.jfzr.protocol;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.session.Session;

public final class EquipmentSync {
  private EquipmentSync() {
  }

  public static EquipmentCodec.Weapon weapon(EquipmentSnapshot var0) {
    EquipmentSnapshot.Item var1 = var0.mainWeapon();
    return var1 == null ? null : wireItem(var1);
  }

  public static EquipmentCodec.Weapon wireItem(EquipmentSnapshot.Item var0) {
    return new EquipmentCodec.Weapon(
      var0.itemHash(),
      var0.serial(),
      var0.stackCount(),
      var0.grade(),
      var0.durability(),
      var0.maxDurability(),
      var0.enhanceLevel(),
      var0.status(),
      var0.enhanceFactors()
    );
  }

  private static Map<Integer, EquipmentCodec.Weapon> allItems(EquipmentSnapshot var0) {
    TreeMap var1 = new TreeMap();

    for (EquipmentSnapshot.Item var3 : var0.items()) {
      if (var1.put(var0.slotIndex(var3.slot()), wireItem(var3)) != null) {
        throw new IllegalArgumentException("Duplicate equipped BASIC slot");
      }
    }

    return var1;
  }

  private static Map<Integer, EquipmentCodec.Weapon> actorItems(EquipmentSnapshot var0) {
    Map var1 = allItems(var0);
    if (var0.mainWeapon() == null) {
      var1.put(0, null);
    }

    return var1;
  }

  public static Packet delta(EquipmentSnapshot var0, String var1, int var2, String var3, boolean var4) {
    EquipmentSnapshot.Item var5 = var0.item(var3);
    Map var6 = Map.of("Key", Map.of("Tab", 0L, "Slot", (long)var0.slotIndex(var3)), "Value", InventoryItemBusiness.equipped(var5));
    return new Packet(
      19427,
      ActorInventoryNativeCodec.encode(
        19427,
        Map.of(
          "PlayerId",
          var1,
          "Serial",
          Integer.toUnsignedLong(var2),
          "EquipmentChangeType",
          var4 ? "EQUIP" : "UNEQUIP",
          "EquipInfo",
          List.of(var6),
          "OldSubAvatarSlots",
          List.of(),
          "NewSubAvatarSlots",
          List.of(),
          "AvatarSetVisualEffectInfos",
          List.of()
        )
      )
    );
  }

  public static Packet rewrite(Session var0, Packet var1) {
    EquipmentSnapshot var2 = var0.equipmentSnapshot();
    if (var2 == null) {
      return var1;
    } else {
      return switch (var1.opcode()) {
        case 19427 -> !EquipmentCodec.equipmentChangeType(var1.body()).equals("INVALIDATE")
        ? var1
        : new Packet(var1.opcode(), EquipmentCodec.patchSetEquipmentSlots(var1.body(), actorItems(var2)));
        case 48117 -> new Packet(var1.opcode(), EquipmentCodec.patchPlayerEquipment(var1.body(), allItems(var2)));
        case 56648 -> new Packet(var1.opcode(), EquipmentBuilder.build(var0.account(), playerName(var1.body()), var2));
        default -> var1;
      };
    }
  }

  private static String playerName(byte[] var0) {
    Object[] var1 = RoleListBuilder.readWstr(var0, 0);
    Object[] var2 = RoleListBuilder.readWstr(var0, (Integer)var1[1]);
    return (String)var2[0];
  }
}
