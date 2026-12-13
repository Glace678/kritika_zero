package org.jfzr.protocol;

public final class EquipmentActionCodec {
  public static final int EQUIP = 50234;
  public static final int UNEQUIP = 43566;
  public static final int EQUIP_RESULT = 52575;
  public static final int UNEQUIP_RESULT = 17932;

  private EquipmentActionCodec() {}

  public static EquipmentActionCodec.Request read(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload);
    String string = QuestCodec.readString(packetReader);
    int u16 = packetReader.u16();
    String currentString = QuestCodec.readString(packetReader);
    int currentU16 = packetReader.u16();
    if (packetReader.remaining() != 0 && packetReader.remaining() != 3) {
      throw new IllegalArgumentException("Unexpected equip request footer");
    } else {
      return new EquipmentActionCodec.Request(string, u16, currentString, currentU16);
    }
  }

  public static byte[] result(int resultIndex) {
    return new PacketWriter()
        .u32((long) resultIndex)
        .fieldTag("BlockExpiration")
        .u16(30425)
        .u64(0L)
        .toByteArray();
  }

  public static record Request(
      String equipTab, int equipSlot, String inventoryTab, int inventorySlot) {}
}
