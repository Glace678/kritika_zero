/* 【模块职责】验证 NativeRequestEnvelope 的空值/opcode 前置校验、长度边界与 CRC16 强制拦截。
 * 【上游入口与下游输出】独立运行无资产回归测试，不依赖数据库、网络或静态资源目录。
 * 【线程模型与不变量】纯内存单线程测试；非法封包或未通过 CRC16 的请求帧一律抛出 IllegalArgumentException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 NativeRequestEnvelope 后需在默认与 -Djfzr.test.legacyUplinks=true 两种模式下运行本测试。
 */

package org.jfzr.protocol;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.Arrays;
import org.jfzr.economy.zenith.EconomyWriteReplayGuard;
import org.jfzr.economy.zenith.EconomyWriteReplayGuard.VerifiedEnvelope;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class NativeRequestEnvelopeRegression {
  private static final int SAMPLE_OPCODE = 0x1234;
  private static final byte[] SAMPLE_PAYLOAD = new byte[] {0x11, 0x22, 0x33, 0x44};

  private NativeRequestEnvelopeRegression() {}

  public static void main(String[] args) {
    verifyNullAndArgumentBounds();
    verifyLegacyBypassDisabled();
    verifyValidEnvelopeAndBoundaries();
    verifyLengthBoundsAndTampering();
    verifyEconomyWriteReplayGuardWindow();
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

  private static void verifyEconomyWriteReplayGuardWindow() {
    // 离线无通道会话保持精确长度兼容且不被滑动窗口误拦
    Session offline = new Session("offline-guard", null, Stage.GAME);
    offline.characterId(11);
    Packet bare = new Packet(0x2878, SAMPLE_PAYLOAD);
    VerifiedEnvelope off1 = EconomyWriteReplayGuard.verifyEnvelope(offline, bare, 4, 4);
    VerifiedEnvelope off2 = EconomyWriteReplayGuard.verifyEnvelope(offline, bare, 4, 4);
    if (off1 == null || off2 == null || off1.online() || !Arrays.equals(SAMPLE_PAYLOAD, off1.payload())) {
      throw new AssertionError("offline exact-length payload must remain compatible");
    }

    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session online = new Session("online-guard", ch, Stage.GAME);
      online.account("guard-user");
      online.characterId(11);

      // 裸包在线连接必须拒绝
      if (EconomyWriteReplayGuard.verifyEnvelope(online, bare, 4, 4) != null) {
        throw new AssertionError("online bare packet must be rejected");
      }

      // 交替序号 1 -> 2 -> 1（跨 opcode）必须拦截
      Packet p1 = new Packet(0x2878, withValidTrailer(0x2878, SAMPLE_PAYLOAD, (byte) 1));
      Packet p2 = new Packet(0xBE87, withValidTrailer(0xBE87, SAMPLE_PAYLOAD, (byte) 2));
      VerifiedEnvelope v1 = EconomyWriteReplayGuard.verifyEnvelope(online, p1, 4, 4);
      VerifiedEnvelope v2 = EconomyWriteReplayGuard.verifyEnvelope(online, p2, 4, 4);
      if (v1 == null || !v1.online() || v1.seq() != 1 || v2 == null || v2.seq() != 2) {
        throw new AssertionError("seq=1 and seq=2 must be accepted");
      }
      if (EconomyWriteReplayGuard.verifyEnvelope(online, p1, 4, 4) != null) {
        throw new AssertionError("alternating replay seq 1->2->1 must be rejected");
      }

      // 窗口内未消费乱序 5 -> 4 放行，二次 4 拒绝
      Packet p5 = new Packet(0x2878, withValidTrailer(0x2878, SAMPLE_PAYLOAD, (byte) 5));
      Packet p4 = new Packet(0x2878, withValidTrailer(0x2878, SAMPLE_PAYLOAD, (byte) 4));
      if (EconomyWriteReplayGuard.verifyEnvelope(online, p5, 4, 4) == null
          || EconomyWriteReplayGuard.verifyEnvelope(online, p4, 4, 4) == null) {
        throw new AssertionError("unconsumed in-window seq=4 must be accepted");
      }
      if (EconomyWriteReplayGuard.verifyEnvelope(online, p4, 4, 4) != null) {
        throw new AssertionError("replayed in-window seq=4 must be rejected");
      }

      // 跨越 255 -> 0 -> 1 边界递进必须放行，且已消费的 255/254 回放必须拦截
      EconomyWriteReplayGuard.resetSession(online);
      for (int seq : new int[] {254, 255, 0, 1}) {
        Packet wrapped = new Packet(0x2878, withValidTrailer(0x2878, SAMPLE_PAYLOAD, (byte) seq));
        VerifiedEnvelope ok = EconomyWriteReplayGuard.verifyEnvelope(online, wrapped, 4, 4);
        if (ok == null || ok.seq() != seq) {
          throw new AssertionError("wraparound seq=" + seq + " must be accepted");
        }
      }
      for (int replayed : new int[] {255, 254, 0, 1}) {
        Packet dup = new Packet(0x2878, withValidTrailer(0x2878, SAMPLE_PAYLOAD, (byte) replayed));
        if (EconomyWriteReplayGuard.verifyEnvelope(online, dup, 4, 4) != null) {
          throw new AssertionError("replayed wraparound seq=" + replayed + " must be rejected");
        }
      }

      // 超出窗口宽度回退（highSeq=100, seq=20, delta=-80）必须拦截
      EconomyWriteReplayGuard.resetSession(online);
      Packet p100 = new Packet(0x2878, withValidTrailer(0x2878, SAMPLE_PAYLOAD, (byte) 100));
      Packet p20 = new Packet(0x2878, withValidTrailer(0x2878, SAMPLE_PAYLOAD, (byte) 20));
      if (EconomyWriteReplayGuard.verifyEnvelope(online, p100, 4, 4) == null) {
        throw new AssertionError("initial seq=100 must be accepted");
      }
      if (EconomyWriteReplayGuard.verifyEnvelope(online, p20, 4, 4) != null) {
        throw new AssertionError("out-of-window rollback seq=100->20 must be rejected");
      }
    } finally {
      ch.finishAndReleaseAll();
    }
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
