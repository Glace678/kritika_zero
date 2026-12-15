/*
 * 【模块职责】编解码地面掉落、拾取请求及移除实体包。
 * 【上游入口与下游输出】MonsterLootSync 用 0x75A0 下发掉落、读取 0x825B，并用 0xC8AD 回拾取结果。
 * 【线程模型与不变量】只编解码；物品归属、实际入包和重复拾取由业务与事务层决定。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改结构时跑 zenith_native_journey.py 的拾取闭环，核对所有者、序号和子物品。
 */
package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class GroundLootCodec {
  public static final int DROP = 30112;
  public static final int PICKUP = 51373;
  public static final int REQUEST = 33371;

  private GroundLootCodec() {}

  public static int request(byte[] payload) {
    if (payload != null && (payload.length == 4 || payload.length == 7)) {
      return (int) new PacketReader(payload).u32();
    } else {
      throw new IllegalArgumentException(
          "Pickup requires one serial plus optional3B client trailer");
    }
  }

  public static byte[] result(int resultIndex, int inputResultIndex) {
    return new PacketWriter().u32((long) resultIndex).u32((long) inputResultIndex).toByteArray();
  }

  public static byte[] drops(List<GroundLootCodec.Drop> dropList) {
    PacketWriter packetWriter =
        new PacketWriter().u16(38690).u16(14652).u32((long) dropList.size());

    for (int index = 0; index < dropList.size(); index++) {
      GroundLootCodec.Drop currentDrop = (GroundLootCodec.Drop) dropList.get(index);
      packetWriter
          .fieldTag("item_" + index)
          .u16(38995)
          .u32((long) currentDrop.serial())
          .bytes(RoleListBuilder.wstr(""))
          .bytes(RoleListBuilder.wstr(""));
      vector(packetWriter, 24010, currentDrop.x(), currentDrop.y(), currentDrop.z());
      vector(packetWriter, 18081, currentDrop.dx(), currentDrop.dy(), currentDrop.dz());
      vector(packetWriter, 47276, 1.0F, 1.0F, 1.0F);
      packetWriter
          .u32(4L)
          .fieldTag("Buffs")
          .u16(28627)
          .fieldTag("List")
          .fieldTag("array")
          .u32(0L)
          .u32(0L)
          .bytes(RoleListBuilder.wstr(""))
          .u32(0L)
          .bytes(RoleListBuilder.wstr("UNKNOWN"))
          .u32(1L)
          .u16(17421)
          .u32(214780095L)
          .u8(0)
          .u64(0L)
          .u64(0L)
          .u8(0)
          .u32(0L)
          .u32(0L)
          .u8(1)
          .u32((long) currentDrop.owner())
          .u16(52394)
          .bytes(currentDrop.item())
          .u32((long) currentDrop.rank());
    }

    return packetWriter.toByteArray();
  }

  public static List<GroundLootCodec.Drop> readDrops(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload);
    expect(packetReader.u16() == 38690 && packetReader.u16() == 14652);
    int u32 = (int) packetReader.u32();
    expect(u32 >= 0 && u32 <= 4096);
    ArrayList entries = new ArrayList();

    for (int index = 0; index < u32; index++) {
      entries.add(readDrop(payload, packetReader, index));
    }
    expect(packetReader.remaining() == 0);
    return List.copyOf(entries);
  }

  private static GroundLootCodec.Drop readDrop(
      byte[] payload, PacketReader packetReader, int index) {
    expect(packetReader.u16() == OpcodeHash.hash16("item_" + index) && packetReader.u16() == 38995);
    int currentU32 = (int) packetReader.u32();
    expect(
        QuestCodec.readString(packetReader).isEmpty()
            && QuestCodec.readString(packetReader).isEmpty());
    expect(packetReader.u16() == 24010);
    float currentF32 = f32(packetReader);
    float localF32 = f32(packetReader);
    float f322 = f32(packetReader);
    expect(packetReader.u16() == 18081);
    float f323 = f32(packetReader);
    float f324 = f32(packetReader);
    float f325 = f32(packetReader);
    readFixedDropActorTail(packetReader);
    int localU32 = (int) packetReader.u32();
    expect(packetReader.u16() == 52394);
    int position = packetReader.position();
    StageSettlementCodec.readItem(packetReader);
    byte[] copyOfRange = Arrays.copyOfRange(payload, position, packetReader.position());
    int u322 = (int) packetReader.u32();
    return new GroundLootCodec.Drop(
        currentU32, currentF32, localF32, f322, f323, f324, f325, localU32, u322, copyOfRange);
  }

  private static void readFixedDropActorTail(PacketReader packetReader) {
    expect(
        packetReader.u16() == 47276
            && f32(packetReader) == 1.0F
            && f32(packetReader) == 1.0F
            && f32(packetReader) == 1.0F
            && packetReader.u32() == 4L);
    expect(
        packetReader.u16() == OpcodeHash.hash16("Buffs")
            && packetReader.u16() == 28627
            && packetReader.u16() == OpcodeHash.hash16("List")
            && packetReader.u16() == OpcodeHash.hash16("array")
            && packetReader.u32() == 0L
            && packetReader.u32() == 0L);
    expect(
        QuestCodec.readString(packetReader).isEmpty()
            && packetReader.u32() == 0L
            && QuestCodec.readString(packetReader).equals("UNKNOWN")
            && packetReader.u32() == 1L);
    expect(
        packetReader.u16() == 17421
            && packetReader.u32() == 214780095L
            && packetReader.u8() == 0
            && packetReader.u64() == 0L
            && packetReader.u64() == 0L
            && packetReader.u8() == 0
            && packetReader.u32() == 0L
            && packetReader.u32() == 0L
            && packetReader.u8() == 1);
  }

  public static byte[] remove(int removeIndex) {
    return new PacketWriter()
        .u16(9281)
        .u16(14652)
        .u32(1L)
        .u32((long) removeIndex)
        .u16(25058)
        .u16(14652)
        .u32(0L)
        .toByteArray();
  }

  private static float f32(PacketReader packetReader) {
    return Float.intBitsToFloat((int) packetReader.u32());
  }

  private static void vector(
      PacketWriter packetWriter,
      int vectorIndex,
      float amount,
      float inputAmount,
      float localAmount) {
    packetWriter.u16(vectorIndex).f32(amount).f32(inputAmount).f32(localAmount);
  }

  private static void expect(boolean enabled) {
    if (!enabled) {
      throw new IllegalArgumentException("Unsupported native ground-drop representation");
    }
  }

  public static record Drop(
      int serial,
      float x,
      float y,
      float z,
      float dx,
      float dy,
      float dz,
      int owner,
      int rank,
      byte[] item) {}
}
