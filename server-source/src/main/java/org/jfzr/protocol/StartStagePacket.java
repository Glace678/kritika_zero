/*
 * 【模块职责】解码进关请求的关卡句柄、难度、门名和重开、迷宫参数。
 * 【上游入口与下游输出】GameHandler.onStageEnterMid 收 0xD20F 后调用，再由 DungeonEntry 校验进关资格。
 * 【线程模型与不变量】无共享状态；布尔只能为 0 或 1，解析成功不等于进关授权。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持字段顺序和尾部长度，跑 zenith_native_journey.py。
 */
package org.jfzr.protocol;

public final class StartStagePacket {
  public static final int OFF_FLAG = 8;
  public static final int OFF_GATE_LEN = 9;
  public static final int OFF_GATE = 11;
  private static final int MIN_LEN = 11;

  private StartStagePacket() {}

  public static StartStagePacket.Result parse(byte[] payload) {
    if (payload != null && payload.length >= 25) {
      try {
        PacketReader packetReader = new PacketReader(payload);
        int u32 = (int) packetReader.u32();
        int currentU32 = (int) packetReader.u32();
        boolean currentFlag = flag(packetReader);
        String string = QuestCodec.readString(packetReader);
        boolean localFlag = flag(packetReader);
        boolean flag2 = flag(packetReader);
        boolean flag3 = flag(packetReader);
        boolean flag4 = flag(packetReader);
        int localU32 = (int) packetReader.u32();
        int u322 = (int) packetReader.u32();
        return packetReader.remaining() != 0 && packetReader.remaining() != 3
            ? null
            : new StartStagePacket.Result(
                u32,
                currentFlag,
                string,
                currentU32,
                localFlag,
                flag2,
                flag3,
                flag4,
                localU32,
                u322);
      } catch (IndexOutOfBoundsException | IllegalArgumentException runtimeException) {
        return null;
      }
    } else {
      return null;
    }
  }

  private static boolean flag(PacketReader packetReader) {
    int number = packetReader.u8();
    if (number > 1) {
      throw new IllegalArgumentException("Invalid StartStage boolean");
    } else {
      return number != 0;
    }
  }

  private static int readU16(byte[] payload, int offset) {
    return payload[offset] & 0xFF | (payload[offset + 1] & 0xFF) << 8;
  }

  private static int readU32(byte[] payload, int offset) {
    return payload[offset] & 0xFF
        | (payload[offset + 1] & 0xFF) << 8
        | (payload[offset + 2] & 0xFF) << 16
        | (payload[offset + 3] & 0xFF) << 24;
  }

  public static record Result(
      int handle,
      boolean firstEntry,
      String gateName,
      int difficulty,
      boolean restart,
      boolean intrusionItem,
      boolean stageEntrance,
      boolean insideStage,
      int parallelMazeStep,
      int affixLevel) {
    public String handleHex() {
      return "0x" + Integer.toHexString(this.handle).toUpperCase();
    }
  }
}
