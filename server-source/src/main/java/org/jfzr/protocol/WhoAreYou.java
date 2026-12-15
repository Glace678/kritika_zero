/*
 * 【模块职责】构造与解析连接开头的原生身份提示包。
 * 【上游入口与下游输出】GameContext.sendWhoAreYou 在网关与游戏连接发 0x945D，包体 24 字节。
 * 【线程模型与不变量】此包不认证账户；保留服务类型、时间字段及头长，启动自检布局。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改布局跑 Phase4TransportRegression 与 zenith_native_journey.py 的正常交接。
 */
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

  private WhoAreYou() {}

  public static byte[] buildBody(
      int bodyIndex, int inputBodyIndex, int localBodyIndex, long bodyId) {
    if (bodyIndex != 1 && bodyIndex != 2) {
      throw new IllegalArgumentException(
          "GameServiceType \u53ea\u80fd\u4e3a 1(\u7f51\u5173) \u6216 2(\u6e38\u620f\u670d)\uff0c\u5b9e\u9645 "
              + bodyIndex);
    } else {
      PacketWriter packetWriter = new PacketWriter();
      packetWriter.u32((long) bodyIndex & 4294967295L);
      packetWriter.u32((long) inputBodyIndex & 4294967295L);
      packetWriter.u32((long) localBodyIndex & 4294967295L);
      packetWriter.u16(63730);
      packetWriter.u64(bodyId);
      packetWriter.u16(70);
      return packetWriter.toByteArray();
    }
  }

  public static byte[] buildBody(int bodyIndex) {
    return buildBody(bodyIndex, -118295816, -118295816, 4915326323185448665L);
  }

  public static byte[] buildFrame(int frameIndex) {
    return FrameCodec.assemble(21984, 37981, FrameCodec.tail(37981, buildBody(frameIndex)));
  }

  public static WhoAreYou.Parsed parse(byte[] payload) {
    if (payload == null) {
      throw new IllegalStateException("WhoAreYou body \u4e3a null");
    } else if (payload.length != 24) {
      throw new IllegalStateException(
          "WhoAreYou body \u957f\u5ea6\u5e94\u4e3a 24\uff0c\u5b9e\u9645 " + payload.length);
    } else {
      PacketReader packetReader = new PacketReader(payload);
      long u32 = packetReader.u32();
      long currentU32 = packetReader.u32();
      long localU32 = packetReader.u32();
      int u16 = packetReader.u16();
      long u64 = packetReader.u64();
      int currentU16 = packetReader.u16();
      if (u16 != 63730) {
        throw new IllegalStateException(
            String.format(
                "WhoAreYou ServerTime \u6807\u7b7e\u5e94\u4e3a 0x%04X\uff0c\u5b9e\u9645 0x%04X",
                63730, u16));
      } else if (currentU16 != 70) {
        throw new IllegalStateException(
            String.format(
                "WhoAreYou \u5c3e\u5b57\u6bb5\u5e94\u4e3a 0x%04X\uff0c\u5b9e\u9645 0x%04X",
                70, currentU16));
      } else {
        return new WhoAreYou.Parsed((int) u32, (int) currentU32, (int) localU32, u64, currentU16);
      }
    }
  }

  public static void selfCheck() {
    byte[] currentBody = buildBody(1);
    if (currentBody.length != 24) {
      throw new IllegalStateException(
          "WhoAreYou body \u957f\u5ea6\u5e94\u4e3a 24\uff0c\u5b9e\u9645 " + currentBody.length);
    }
    WhoAreYou.Parsed parsed = parse(currentBody);
    if (parsed.gameServiceType() != 1) {
      throw new IllegalStateException("WhoAreYou GST \u81ea\u68c0\u5931\u8d25");
    }
    if (parsed.encKey() != -118295816) {
      throw new IllegalStateException("WhoAreYou EncKey \u81ea\u68c0\u5931\u8d25");
    }
    if (parsed.decKey() != -118295816) {
      throw new IllegalStateException("WhoAreYou DecKey \u81ea\u68c0\u5931\u8d25");
    }
    if (parsed.serverTime() != 4915326323185448665L) {
      throw new IllegalStateException("WhoAreYou ServerTime \u81ea\u68c0\u5931\u8d25");
    }
    String text = "01000000f8f2f2f8f8f2f2f8f2f8d97698983fbf36444600";
    String toHex = Hex.toHex(currentBody);
    if (!text.equals(toHex)) {
      throw new IllegalStateException(
          "WhoAreYou body \u4e0e\u672c\u5730\u5b9e\u6d4b\u4e0d\u7b26 | \u671f\u671b "
              + text
              + " | \u5b9e\u9645 "
              + toHex);
    }
    String currentText = "02000000f8f2f2f8f8f2f2f8f2f8d97698983fbf36444600";
    String currentToHex = Hex.toHex(buildBody(2));
    if (!currentText.equals(currentToHex)) {
      throw new IllegalStateException(
          "WhoAreYou(GST=2) body \u4e0e\u672c\u5730\u5b9e\u6d4b\u4e0d\u7b26 | \u671f\u671b "
              + currentText
              + " | \u5b9e\u9645 "
              + currentToHex);
    }
    if ((currentBody[0] & 255) == 93 && (currentBody[1] & 255) == 148) {
      throw new IllegalStateException(
          "WhoAreYou body \u5f00\u5934\u51fa\u73b0\u4e86 0x945D\uff08\u5386\u53f2\u9519\u6cd5\uff09");
    }
    if (63730 != OpcodeHash.hash16("ServerTime")) {
      throw new IllegalStateException(
          "ServerTime \u6807\u7b7e\u5e94\u4e3a 0x"
              + Integer.toHexString(OpcodeHash.hash16("ServerTime")));
    }
    checkFrameHeader();
  }

  private static void checkFrameHeader() {
    byte[] frame = buildFrame(1);
    if (frame.length != 30) {
      throw new IllegalStateException(
          "WhoAreYou \u6574\u5e27\u957f\u5ea6\u5e94\u4e3a 30\uff0c\u5b9e\u9645 " + frame.length);
    }
    if (FrameCodec.peekTotalLength(frame) != 30) {
      throw new IllegalStateException("WhoAreYou \u5e27\u5934\u957f\u5ea6\u5b57\u6bb5\u9519\u8bef");
    }
    if (FrameCodec.peekStreamHash(frame) != 21984) {
      throw new IllegalStateException("WhoAreYou \u6d41\u54c8\u5e0c\u9519\u8bef");
    }
    if (FrameCodec.peekOpcode(frame) != 37981) {
      throw new IllegalStateException("WhoAreYou opcode \u9519\u8bef");
    }
  }

  public static String describe(byte[] payload) {
    if (payload != null && payload.length >= 24) {
      PacketReader packetReader = new PacketReader(payload);
      return String.format(
          "GST=%d EncKey=0x%08X DecKey=0x%08X timeTag=0x%04X time=0x%016X tail=0x%04X",
          packetReader.u32(),
          packetReader.u32(),
          packetReader.u32(),
          packetReader.u16(),
          packetReader.u64(),
          packetReader.u16());
    } else {
      return "body \u975e\u6cd5(" + (payload == null ? "null" : payload.length) + ")";
    }
  }

  public static record Parsed(
      int gameServiceType, int encKey, int decKey, long serverTime, int tail) {}
}
