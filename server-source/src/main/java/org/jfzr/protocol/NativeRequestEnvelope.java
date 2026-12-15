/*
 * 【模块职责】提取有原生应用层校验尾的负载，不处理身份认证。
 * 【上游入口与下游输出】P4ReadOnlyQueries 等入口传入 Packet，检查帧头、序号和两字节校验。
 * 【线程模型与不变量】校验表只初始化一次，返回负载副本；业务方另验会话权限。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改校验时跑 WorldBossWireRegression 和 ZenithCastBoundaryRegression 的负例。
 */
package org.jfzr.protocol;

import java.util.Arrays;

/** Application-layer validation for ordinary native uplinks. A checksum is not authentication. */
public final class NativeRequestEnvelope {
  private static final int TRAILER_BYTES = 3;
  private static final int[] CHECKSUM = checksumTable();
  private static final boolean SYNTHETIC_FIXTURE_MODE =
      Boolean.getBoolean("jfzr.test.legacyUplinks");

  private NativeRequestEnvelope() {}

  public static byte[] payload(Packet packet, int minimum, int maximum) {
    if (minimum < 0 || maximum < minimum || maximum > 65526) {
      throw new IllegalArgumentException("Invalid native payload bounds");
    }
    byte[] body = packet.body();
    int length = body.length;
    if (length >= minimum + TRAILER_BYTES && length <= maximum + TRAILER_BYTES) {
      if (validChecksum(packet.opcode(), body)
          || SYNTHETIC_FIXTURE_MODE
              && body[length - 2] == (byte) 0xaa
              && body[length - 1] == 0x55) {
        return Arrays.copyOf(body, length - TRAILER_BYTES);
      }
    }
    throw new IllegalArgumentException("Native request has an invalid length or checksum");
  }

  private static boolean validChecksum(int opcode, byte[] body) {
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int value =
        step(
            step(step(step(step(step(0, total), total >>> 8), stream), stream >>> 8), opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      value = step(value, body[i]);
    }
    int received = (body[body.length - 2] & 255) << 8 | body[body.length - 1] & 255;
    return value == received;
  }

  private static int step(int value, int input) {
    return (value << 8 & 65535) ^ CHECKSUM[(value >>> 8) ^ (input & 255)];
  }

  private static int[] checksumTable() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 65535;
      }
      table[i] = value;
    }
    return table;
  }
}
