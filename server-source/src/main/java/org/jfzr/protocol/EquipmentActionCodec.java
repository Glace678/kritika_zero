package org.jfzr.protocol;

public final class EquipmentActionCodec {
  public static final int EQUIP = 50234;
  public static final int UNEQUIP = 43566;
  public static final int EQUIP_RESULT = 52575;
  public static final int UNEQUIP_RESULT = 17932;

  private EquipmentActionCodec() {
  }

  public static EquipmentActionCodec.Request read(byte[] var0) {
    PacketReader var1 = new PacketReader(var0);
    String var2 = QuestCodec.readString(var1);
    int var3 = var1.u16();
    String var4 = QuestCodec.readString(var1);
    int var5 = var1.u16();
    if (var1.remaining() != 0 && var1.remaining() != 3) {
      throw new IllegalArgumentException("Unexpected equip request footer");
    } else {
      return new EquipmentActionCodec.Request(var2, var3, var4, var5);
    }
  }

  public static byte[] result(int var0) {
    return new PacketWriter().u32((long)var0).fieldTag("BlockExpiration").u16(30425).u64(0L).toByteArray();
  }

  public static record Request(String equipTab, int equipSlot, String inventoryTab, int inventorySlot) {
  }
}
