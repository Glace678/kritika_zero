package org.jfzr.protocol;

import org.jfzr.util.Hex;

public final class WhoAreYou {
  public static final int OPCODE = 37981;
  public static final int BODY_LEN = 24;
  public static final int FRAME_LEN = 30;
  public static final int SERVERTIME_TAG = 63730;
  public static final int TAIL = 70;
  public static final int GST_GATEWAY = 1;
  public static final int GST_GAME = 2;
  public static final int DEFAULT_ENC_KEY = -118295816;
  public static final int DEFAULT_DEC_KEY = -118295816;
  public static final long DEFAULT_SERVER_TIME = 4915326323185448665L;
  public static final int OFF_GST = 0;
  public static final int OFF_ENC_KEY = 4;
  public static final int OFF_DEC_KEY = 8;
  public static final int OFF_TIME_TAG = 12;
  public static final int OFF_TIME_VALUE = 14;
  public static final int OFF_TAIL = 22;

  private WhoAreYou() {
  }

  public static byte[] buildBody(int var0, int var1, int var2, long var3) {
    if (var0 != 1 && var0 != 2) {
      throw new IllegalArgumentException("GameServiceType \u53ea\u80fd\u4e3a 1(\u7f51\u5173) \u6216 2(\u6e38\u620f\u670d)\uff0c\u5b9e\u9645 " + var0);
    } else {
      PacketWriter var5 = new PacketWriter();
      var5.u32((long)var0 & 4294967295L);
      var5.u32((long)var1 & 4294967295L);
      var5.u32((long)var2 & 4294967295L);
      var5.u16(63730);
      var5.u64(var3);
      var5.u16(70);
      return var5.toByteArray();
    }
  }

  public static byte[] buildBody(int var0) {
    return buildBody(var0, -118295816, -118295816, 4915326323185448665L);
  }

  public static byte[] buildFrame(int var0) {
    return FrameCodec.assemble(21984, 37981, FrameCodec.tail(37981, buildBody(var0)));
  }

  public static WhoAreYou.Parsed parse(byte[] var0) {
    if (var0 == null) {
      throw new IllegalStateException("WhoAreYou body \u4e3a null");
    } else if (var0.length != 24) {
      throw new IllegalStateException("WhoAreYou body \u957f\u5ea6\u5e94\u4e3a 24\uff0c\u5b9e\u9645 " + var0.length);
    } else {
      PacketReader var1 = new PacketReader(var0);
      long var2 = var1.u32();
      long var4 = var1.u32();
      long var6 = var1.u32();
      int var8 = var1.u16();
      long var9 = var1.u64();
      int var11 = var1.u16();
      if (var8 != 63730) {
        throw new IllegalStateException(String.format("WhoAreYou ServerTime \u6807\u7b7e\u5e94\u4e3a 0x%04X\uff0c\u5b9e\u9645 0x%04X", 63730, var8));
      } else if (var11 != 70) {
        throw new IllegalStateException(String.format("WhoAreYou \u5c3e\u5b57\u6bb5\u5e94\u4e3a 0x%04X\uff0c\u5b9e\u9645 0x%04X", 70, var11));
      } else {
        return new WhoAreYou.Parsed((int)var2, (int)var4, (int)var6, var9, var11);
      }
    }
  }

  public static void selfCheck() {
    byte[] var0 = buildBody(1);
    if (var0.length != 24) {
      throw new IllegalStateException("WhoAreYou body \u957f\u5ea6\u5e94\u4e3a 24\uff0c\u5b9e\u9645 " + var0.length);
    } else {
      WhoAreYou.Parsed var1 = parse(var0);
      if (var1.gameServiceType() != 1) {
        throw new IllegalStateException("WhoAreYou GST \u81ea\u68c0\u5931\u8d25");
      } else if (var1.encKey() != -118295816) {
        throw new IllegalStateException("WhoAreYou EncKey \u81ea\u68c0\u5931\u8d25");
      } else if (var1.decKey() != -118295816) {
        throw new IllegalStateException("WhoAreYou DecKey \u81ea\u68c0\u5931\u8d25");
      } else if (var1.serverTime() != 4915326323185448665L) {
        throw new IllegalStateException("WhoAreYou ServerTime \u81ea\u68c0\u5931\u8d25");
      } else {
        String var2 = "01000000f8f2f2f8f8f2f2f8f2f8d97698983fbf36444600";
        String var3 = Hex.toHex(var0);
        if (!var2.equals(var3)) {
          throw new IllegalStateException("WhoAreYou body \u4e0e\u672c\u5730\u5b9e\u6d4b\u4e0d\u7b26 | \u671f\u671b " + var2 + " | \u5b9e\u9645 " + var3);
        } else {
          String var4 = "02000000f8f2f2f8f8f2f2f8f2f8d97698983fbf36444600";
          String var5 = Hex.toHex(buildBody(2));
          if (!var4.equals(var5)) {
            throw new IllegalStateException(
              "WhoAreYou(GST=2) body \u4e0e\u672c\u5730\u5b9e\u6d4b\u4e0d\u7b26 | \u671f\u671b " + var4 + " | \u5b9e\u9645 " + var5
            );
          } else if ((var0[0] & 255) == 93 && (var0[1] & 255) == 148) {
            throw new IllegalStateException("WhoAreYou body \u5f00\u5934\u51fa\u73b0\u4e86 0x945D\uff08\u5386\u53f2\u9519\u6cd5\uff09");
          } else if (63730 != OpcodeHash.hash16("ServerTime")) {
            throw new IllegalStateException("ServerTime \u6807\u7b7e\u5e94\u4e3a 0x" + Integer.toHexString(OpcodeHash.hash16("ServerTime")));
          } else {
            byte[] var6 = buildFrame(1);
            if (var6.length != 30) {
              throw new IllegalStateException("WhoAreYou \u6574\u5e27\u957f\u5ea6\u5e94\u4e3a 30\uff0c\u5b9e\u9645 " + var6.length);
            } else if (FrameCodec.peekTotalLength(var6) != 30) {
              throw new IllegalStateException("WhoAreYou \u5e27\u5934\u957f\u5ea6\u5b57\u6bb5\u9519\u8bef");
            } else if (FrameCodec.peekStreamHash(var6) != 21984) {
              throw new IllegalStateException("WhoAreYou \u6d41\u54c8\u5e0c\u9519\u8bef");
            } else if (FrameCodec.peekOpcode(var6) != 37981) {
              throw new IllegalStateException("WhoAreYou opcode \u9519\u8bef");
            }
          }
        }
      }
    }
  }

  public static String describe(byte[] var0) {
    if (var0 != null && var0.length >= 24) {
      PacketReader var1 = new PacketReader(var0);
      return String.format(
        "GST=%d EncKey=0x%08X DecKey=0x%08X timeTag=0x%04X time=0x%016X tail=0x%04X", var1.u32(), var1.u32(), var1.u32(), var1.u16(), var1.u64(), var1.u16()
      );
    } else {
      return "body \u975e\u6cd5(" + (var0 == null ? "null" : var0.length) + ")";
    }
  }

  public static record Parsed(int gameServiceType, int encKey, int decKey, long serverTime, int tail) {
  }
}
