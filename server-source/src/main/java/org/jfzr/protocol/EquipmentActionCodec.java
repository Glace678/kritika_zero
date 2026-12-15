/*
 * 【模块职责】读取装备穿脱请求与结果包体。
 * 【上游入口与下游输出】EquipmentActions 消费装备、卸装请求，再根据业务结果生成回执。
 * 【线程模型与不变量】只读布局；不改装备归属或物品序号，不代替穿戴资格判断。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更布局后跑 Phase8PlayabilityRegression 和 p4_feature_completion_e2e.py。
 */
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
