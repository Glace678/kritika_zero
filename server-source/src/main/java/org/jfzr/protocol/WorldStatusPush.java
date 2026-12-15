/*
 * 【模块职责】构造世界状态服务的原生首次状态通知。
 * 【上游入口与下游输出】GameContext 在世界状态路径组装 0xFF6D，启动时调用 selfCheck。
 * 【线程模型与不变量】只编码网关可见状态，不签发会话；字符串和尾字段长度由原布局决定。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改字段后跑 Phase4TransportRegression 与禅式旅程登录前置检查。
 */
package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import org.jfzr.util.Hex;

public final class WorldStatusPush {
  public static final int OPCODE = 65389;
  private static final int FLAG0 = 15;
  private static final int FLAG1 = 65;
  private static final int FLAG2 = 3;
  private static final int FLAG3 = 178;
  private static final int TAIL_U32_1 = 500;
  private static final int TAIL_U32_2 = 77;
  private static final int TAIL_U32_3 = 256;
  private static final int TAIL_U32_4 = 256;
  private static final int TAIL_U8 = 0;

  private WorldStatusPush() {}

  public static byte[] buildBody(String bodyKey, String inputBodyKey, String localBodyKey) {
    PacketWriter packetWriter = new PacketWriter();
    packetWriter.u8(15).u8(65).u8(3).u8(178).u32(1L);
    wstr(packetWriter, bodyKey);
    wstr(packetWriter, bodyKey);
    wstr(packetWriter, inputBodyKey);
    wstr(packetWriter, localBodyKey);
    packetWriter.u32(500L).u32(77L).u32(256L).u32(256L).u8(0);
    return packetWriter.toByteArray();
  }

  public static void wstr(PacketWriter packetWriter, String wstrKey) {
    byte[] payload = (wstrKey + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    packetWriter.u16(payload.length / 2);
    packetWriter.bytes(payload);
  }

  public static void selfCheck() {
    byte[] body =
        buildBody("\u4e00\u533a \u5b8c\u7f8e\u4e16\u754c", "127.0.0.1:39036", "COMFORTABLE");
    String toHex = Hex.toHex(body, body.length - 17, 17);
    String text = "f40100004d000000000100000001000000";
    if (!text.equals(toHex)) {
      throw new IllegalStateException(
          "WorldInfo \u5c3e\u5b57\u6bb5\u4e0e\u672c\u5730\u5b9e\u6d4b\u4e0d\u7b26 | \u671f\u671b "
              + text
              + " | \u5b9e\u9645 "
              + toHex);
    } else {
      String currentToHex = Hex.toHex(body, 0, 8);
      if (!"0f4103b201000000".equals(currentToHex)) {
        throw new IllegalStateException(
            "WorldInfo \u5934\u90e8\u4e0e\u672c\u5730\u5b9e\u6d4b\u4e0d\u7b26 | \u5b9e\u9645 "
                + currentToHex);
      }
    }
  }
}
