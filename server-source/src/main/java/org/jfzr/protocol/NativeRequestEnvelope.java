/* 【模块职责】提取有原生应用层校验尾的负载，不处理身份认证。
 * 【上游入口与下游输出】P4ReadOnlyQueries 等入口传入 Packet，校验帧长度边界与覆盖帧头、负载及序号字节的 CRC16；不执行有状态序号单调性校验或会话鉴权。
 * 【线程模型与不变量】校验表只初始化一次，返回负载副本；业务方另验会话权限。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改校验时跑 NativeRequestEnvelopeRegression、WorldBossWireRegression 和 ZenithCastBoundaryRegression 的负例。
 */

package org.jfzr.protocol;

import java.util.Arrays;

/** Application-layer validation for ordinary native uplinks. A checksum is not authentication. */
public final class NativeRequestEnvelope {
  private static final int TRAILER_BYTES = 3;
  private static final int[] CHECKSUM = checksumTable();

  private NativeRequestEnvelope() {}

  public static byte[] payload(Packet packet, int minimum, int maximum) {
    if (minimum < 0 || maximum < minimum || maximum > 65526) {
      throw new IllegalArgumentException("Invalid native payload bounds");
    }
    if (packet == null) {
      throw new IllegalArgumentException("Native request packet must not be null");
    }
    byte[] body = packet.body();
    if (body == null) {
      throw new IllegalArgumentException("Native request body must not be null");
    }
    int opcode = packet.opcode();
    if (opcode < 0 || opcode > 0xFFFF) {
      throw new IllegalArgumentException("Invalid native request opcode: " + opcode);
    }
    int length = body.length;
    if (length >= minimum + TRAILER_BYTES
        && length <= maximum + TRAILER_BYTES
        && validChecksum(opcode, body)) {
      return Arrays.copyOf(body, length - TRAILER_BYTES);
    }
    throw new IllegalArgumentException("Native request has an invalid length or checksum");
  }

  /**
   * Returns the 8-bit client sequence byte (0..255) when the packet carries a valid native
   * envelope trailer (3-byte [seq, crcHi, crcLo]), or -1 otherwise.
   */
  public static int sequenceByteIfValid(Packet packet) {
    if (packet == null) {
      return -1;
    }
    byte[] body = packet.body();
    int opcode = packet.opcode();
    if (body == null || body.length < TRAILER_BYTES || opcode < 0 || opcode > 0xFFFF) {
      return -1;
    }
    if (!validChecksum(opcode, body)) {
      return -1;
    }
    return body[body.length - TRAILER_BYTES] & 0xFF;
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
