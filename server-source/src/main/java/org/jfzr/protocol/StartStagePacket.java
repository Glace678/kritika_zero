package org.jfzr.protocol;

public final class StartStagePacket {
  public static final int OFF_FLAG = 8;
  public static final int OFF_GATE_LEN = 9;
  public static final int OFF_GATE = 11;
  private static final int MIN_LEN = 11;

  private StartStagePacket() {
  }

  public static StartStagePacket.Result parse(byte[] var0) {
    if (var0 != null && var0.length >= 25) {
      try {
        PacketReader var1 = new PacketReader(var0);
        int var2 = (int)var1.u32();
        int var3 = (int)var1.u32();
        boolean var4 = flag(var1);
        String var5 = QuestCodec.readString(var1);
        boolean var6 = flag(var1);
        boolean var7 = flag(var1);
        boolean var8 = flag(var1);
        boolean var9 = flag(var1);
        int var10 = (int)var1.u32();
        int var11 = (int)var1.u32();
        return var1.remaining() != 0 && var1.remaining() != 3
          ? null
          : new StartStagePacket.Result(var2, var4, var5, var3, var6, var7, var8, var9, var10, var11);
      } catch (IndexOutOfBoundsException | IllegalArgumentException var12) {
        return null;
      }
    } else {
      return null;
    }
  }

  private static boolean flag(PacketReader var0) {
    int var1 = var0.u8();
    if (var1 > 1) {
      throw new IllegalArgumentException("Invalid StartStage boolean");
    } else {
      return var1 != 0;
    }
  }

  private static int readU16(byte[] var0, int var1) {
    return var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8;
  }

  private static int readU32(byte[] var0, int var1) {
    return var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8 | (var0[var1 + 2] & 0xFF) << 16 | (var0[var1 + 3] & 0xFF) << 24;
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
    int affixLevel
  ) {
    public String handleHex() {
      return "0x" + Integer.toHexString(this.handle).toUpperCase();
    }
  }
}
