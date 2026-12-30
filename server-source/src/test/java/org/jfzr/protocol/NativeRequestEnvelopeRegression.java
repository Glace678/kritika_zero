/* 【模块职责】验证 NativeRequestEnvelope 的空值/opcode 前置校验、长度边界与 CRC16 强制拦截。
 * 【上游入口与下游输出】独立运行无资产回归测试，不依赖数据库、网络或静态资源目录。
 * 【线程模型与不变量】纯内存单线程测试；非法封包或未通过 CRC16 的请求帧一律抛出 IllegalArgumentException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 NativeRequestEnvelope 后需在默认与 -Djfzr.test.legacyUplinks=true 两种模式下运行本测试。
 */

package org.jfzr.protocol;

import java.util.Arrays;

public final class NativeRequestEnvelopeRegression {
  private static final int SAMPLE_OPCODE = 0x1234;
  private static final byte[] SAMPLE_PAYLOAD = new byte[] {0x11, 0x22, 0x33, 0x44};

  private NativeRequestEnvelopeRegression() {}

  public static void main(String[] args) {
    verifyNullAndArgumentBounds();
    verifyLegacyBypassDisabled();
    verifyValidEnvelopeAndBoundaries();
    verifyLengthBoundsAndTampering();
    System.out.println("native_request_envelope: all checks passed");
  }

  private static void verifyNullAndArgumentBounds() {
    byte[] validBody = withValidTrailer(SAMPLE_OPCODE, SAMPLE_PAYLOAD, (byte) 7);
    Packet validPacket = new Packet(SAMPLE_OPCODE, validBody);

    expectIllegalArg("null packet", () -> NativeRequestEnvelope.payload(null, 0, 10));
    expectIllegalArg(
        "null body", () -> NativeRequestEnvelope.payload(new Packet(SAMPLE_OPCODE, null), 0, 10));
    expectIllegalArg(
        "negative opcode -1",
        () -> NativeRequestEnvelope.payload(new Packet(-1, validBody), 0, 10));
    expectIllegalArg(
        "opcode 0x10000 overflow",
        () -> NativeRequestEnvelope.payload(new Packet(0x10000, validBody), 0, 10));
    expectIllegalArg(
        "negative minimum", () -> NativeRequestEnvelope.payload(validPacket, -1, 10));
    expectIllegalArg(
        "maximum < minimum", () -> NativeRequestEnvelope.payload(validPacket, 10, 5));
    expectIllegalArg(
        "maximum > 65526", () -> NativeRequestEnvelope.payload(validPacket, 0, 65527));
  }

  private static void verifyLegacyBypassDisabled() {
    byte[] forgedBody = Arrays.copyOf(SAMPLE_PAYLOAD, SAMPLE_PAYLOAD.length + 3);
    forgedBody[forgedBody.length - 3] = 0x28;
    forgedBody[forgedBody.length - 2] = (byte) 0xAA;
    forgedBody[forgedBody.length - 1] = 0x55;
    // 确保伪造帧的 0xAA55 尾字节确实不等于真实 CRC16
    byte[] genuineBody = withValidTrailer(SAMPLE_OPCODE, SAMPLE_PAYLOAD, (byte) 0x28);
    if (Arrays.equals(forgedBody, genuineBody)) {
      throw new AssertionError("forged 0xAA55 trailer unexpectedly matched genuine CRC16");
    }
    Packet forgedPacket = new Packet(SAMPLE_OPCODE, forgedBody);
    expectIllegalArg(
        "0xAA 0x55 trailer bypass rejected (legacyUplinks="
            + Boolean.getBoolean("jfzr.test.legacyUplinks")
            + ")",
        () -> NativeRequestEnvelope.payload(forgedPacket, 0, 16));
  }

  private static void verifyValidEnvelopeAndBoundaries() {
    byte[] body = withValidTrailer(SAMPLE_OPCODE, SAMPLE_PAYLOAD, (byte) 0x5A);
    byte[] extracted = NativeRequestEnvelope.payload(new Packet(SAMPLE_OPCODE, body), 4, 4);
    assertBytesEquals(SAMPLE_PAYLOAD, extracted, "exact bounds payload");

    extracted[0] ^= (byte) 0xFF;
    if (body[0] != SAMPLE_PAYLOAD[0]) {
      throw new AssertionError("returned payload was not a defensive copy");
    }

    byte[] emptyBody = withValidTrailer(0x0000, new byte[0], (byte) 0x01);
    byte[] emptyExtracted = NativeRequestEnvelope.payload(new Packet(0x0000, emptyBody), 0, 0);
    assertBytesEquals(new byte[0], emptyExtracted, "empty payload with opcode 0x0000");

    byte[] maxOpPayload = new byte[] {0x7F};
    byte[] maxOpBody = withValidTrailer(0xFFFF, maxOpPayload, (byte) 0xFF);
    byte[] maxOpExtracted =
        NativeRequestEnvelope.payload(new Packet(0xFFFF, maxOpBody), 0, 65526);
    assertBytesEquals(maxOpPayload, maxOpExtracted, "payload with opcode 0xFFFF and max bound");
  }

  private static void verifyLengthBoundsAndTampering() {
    byte[] body = withValidTrailer(SAMPLE_OPCODE, SAMPLE_PAYLOAD, (byte) 0x19);
    Packet packet = new Packet(SAMPLE_OPCODE, body);

    expectIllegalArg(
        "body shorter than trailer (2B)",
        () -> NativeRequestEnvelope.payload(new Packet(SAMPLE_OPCODE, new byte[2]), 0, 10));
    expectIllegalArg(
        "length below minimum + 3", () -> NativeRequestEnvelope.payload(packet, 5, 10));
    expectIllegalArg(
        "length above maximum + 3 (trailing smuggling)",
        () -> NativeRequestEnvelope.payload(packet, 0, 3));

    byte[] payloadFlipped = body.clone();
    payloadFlipped[1] ^= 0x01;
    expectIllegalArg(
        "flipped payload bit",
        () -> NativeRequestEnvelope.payload(new Packet(SAMPLE_OPCODE, payloadFlipped), 0, 10));

    byte[] seqFlipped = body.clone();
    seqFlipped[seqFlipped.length - 3] ^= 0x01;
    expectIllegalArg(
        "flipped sequence bit",
        () -> NativeRequestEnvelope.payload(new Packet(SAMPLE_OPCODE, seqFlipped), 0, 10));

    byte[] crcHiFlipped = body.clone();
    crcHiFlipped[crcHiFlipped.length - 2] ^= 0x01;
    expectIllegalArg(
        "flipped CRC high byte bit",
        () -> NativeRequestEnvelope.payload(new Packet(SAMPLE_OPCODE, crcHiFlipped), 0, 10));

    byte[] crcLoFlipped = body.clone();
    crcLoFlipped[crcLoFlipped.length - 1] ^= 0x01;
    expectIllegalArg(
        "flipped CRC low byte bit",
        () -> NativeRequestEnvelope.payload(new Packet(SAMPLE_OPCODE, crcLoFlipped), 0, 10));

    expectIllegalArg(
        "mismatched opcode",
        () -> NativeRequestEnvelope.payload(new Packet(SAMPLE_OPCODE + 1, body), 0, 10));
  }

  private static byte[] withValidTrailer(int opcode, byte[] payload, byte seq) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = seq;
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    crc = crc16Step(crc, total);
    crc = crc16Step(crc, total >>> 8);
    crc = crc16Step(crc, stream);
    crc = crc16Step(crc, stream >>> 8);
    crc = crc16Step(crc, opcode);
    crc = crc16Step(crc, opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crc16Step(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static int crc16Step(int crc, int input) {
    crc ^= (input & 0xFF) << 8;
    for (int bit = 0; bit < 8; bit++) {
      int poly = (crc & 0x8000) != 0 ? 0x8005 : 0;
      crc = ((crc << 1) ^ poly) & 0xFFFF;
    }
    return crc;
  }

  private static void expectIllegalArg(String label, Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Throwable other) {
      throw new AssertionError(
          label + " threw " + other.getClass().getName() + " instead of IllegalArgumentException",
          other);
    }
    throw new AssertionError(label + " did not throw IllegalArgumentException");
  }

  private static void assertBytesEquals(byte[] expected, byte[] actual, String label) {
    if (!Arrays.equals(expected, actual)) {
      throw new AssertionError(
          label
              + ": expected "
              + Arrays.toString(expected)
              + ", got "
              + Arrays.toString(actual));
    }
  }
}
