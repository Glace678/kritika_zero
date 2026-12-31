/* 【模块职责】验证 StageCombatWire.buildDestroyActorsReply 按无符号 32 位语义解析并钳位计数。
 * 【上游入口与下游输出】直接调用 StageCombatWire.buildDestroyActorsReply 与 buildDestroyActorsFrame，断言 0xF7C0 字节布局。
 * 【线程模型与不变量】纯内存无状态单元测试；输出帧 u32 计数恒等于实际写入的 actor serial 个数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 0x8C56/0xF7C0 编解码后，编译并运行本类与 SectorHealthLifetimeRegression。
 */

package org.jfzr.protocol;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.jfzr.redteam.guards.L060_DestroyActorsWireGuard;

public final class DestroyActorsWireRegression {
  private static final short HEADER_TAG_A = 9281;
  private static final short HEADER_TAG_B = 14652;
  private static final short FOOTER_TAG_A = 25058;
  private static final short FOOTER_TAG_B = 14652;
  private static final int MAX_FRAME_BODY_BYTES = 65529;
  private static final int DESTROY_REPLY_OPCODE = 63424;

  public static void main(String[] args) {
    verifyNullAndTooShortPayloads();
    verifyShortPayloadUnsignedClamp();
    verifyPopulatedPayloadUnsignedClamp();
    verifyNormalFrameExactBytes();
    verifySubsetDeclaredCount();
    verifyMergeOverloadWithUnsignedCount();
    verifyMaxFrameForgedPayloadClampedTo64();
    verifyBossMergeAuthoritativePriorityAndFrameSafety();
    verifyBoundedLogSummaryOnHighCount();
    System.out.println("DESTROY_ACTORS_WIRE passed=true probe6_u32_clamp=true l060_wire_bounds=true");
  }

  private static void verifyNullAndTooShortPayloads() {
    require(StageCombatWire.buildDestroyActorsReply(null) == null, "null payload must return null");
    require(
        StageCombatWire.buildDestroyActorsReply(new byte[11]) == null,
        "payload shorter than 12 bytes must return null");
  }

  private static void verifyShortPayloadUnsignedClamp() {
    int[] counts = {0, 1, 0x7FFFFFFF, 0x80000000, 0xFFFFFFFF};
    int[] shortLengths = {12, 18};
    for (int length : shortLengths) {
      for (int declaredCount : counts) {
        byte[] payload = rawPayloadWithCount(length, declaredCount);
        byte[] reply = StageCombatWire.buildDestroyActorsReply(payload);
        assertReplyFrame(reply);
      }
    }
  }

  private static void verifyPopulatedPayloadUnsignedClamp() {
    int[] serials = {17, 18};
    int[] overflowCounts = {0x7FFFFFFF, 0x80000000, 0xFFFFFFFF};
    for (int declaredCount : overflowCounts) {
      byte[] payload = StageCombatWire.buildDestroyActorsFrame(serials);
      overwriteDeclaredCount(payload, declaredCount);
      byte[] reply = StageCombatWire.buildDestroyActorsReply(payload);
      assertReplyFrame(reply, 17, 18);
    }
  }

  private static void verifyNormalFrameExactBytes() {
    int[] serials = {101, 202, 0x80000001};
    byte[] frame = StageCombatWire.buildDestroyActorsFrame(serials);
    byte[] reply = StageCombatWire.buildDestroyActorsReply(frame);
    byte[] expected = expectedReplyBytes(serials);
    require(Arrays.equals(reply, expected), "normal serial list reply bytes changed");
    assertReplyFrame(reply, serials);
  }

  private static void verifySubsetDeclaredCount() {
    byte[] payload = StageCombatWire.buildDestroyActorsFrame(11, 22, 33);
    overwriteDeclaredCount(payload, 1);
    byte[] reply = StageCombatWire.buildDestroyActorsReply(payload);
    assertReplyFrame(reply, 11);
  }

  private static void verifyMergeOverloadWithUnsignedCount() {
    byte[] shortPayload = rawPayloadWithCount(12, 0xFFFFFFFF);
    byte[] mergedShort = StageCombatWire.buildDestroyActorsReply(shortPayload, new int[] {41, 42});
    assertReplyFrame(mergedShort, 41, 42);

    byte[] populated = StageCombatWire.buildDestroyActorsFrame(17, 18);
    overwriteDeclaredCount(populated, 0xFFFFFFFF);
    byte[] mergedPopulated = StageCombatWire.buildDestroyActorsReply(populated, new int[] {18, 19});
    assertReplyFrame(mergedPopulated, 17, 18, 19);
  }

  private static void verifyMaxFrameForgedPayloadClampedTo64() {
    byte[] forgedPayload = buildMaxFrameForgedPayload(100_000, 16_377, 0xFFFFFFFF);
    require(forgedPayload.length == MAX_FRAME_BODY_BYTES, "forged payload must be 65529 bytes");
    byte[] reply = StageCombatWire.buildDestroyActorsReply(forgedPayload);
    require(reply != null, "forged payload reply must not be null");
    require(
        reply.length <= L060_DestroyActorsWireGuard.MAX_REPLY_BYTES,
        "reply bytes must be <= 272, got " + reply.length);
    int[] expectedFirst64 = sequentialSerials(100_000, L060_DestroyActorsWireGuard.MAX_DESTROY_SERIALS_PER_PACKET);
    assertReplyFrame(reply, expectedFirst64);
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, DESTROY_REPLY_OPCODE, reply);
    require(frame.length == reply.length + 6, "outbound frame length mismatch");
  }

  private static void verifyBossMergeAuthoritativePriorityAndFrameSafety() {
    byte[] forgedPayload = buildMaxFrameForgedPayload(200_000, 16_377, 0xFFFFFFFF);
    int[] bossSurvivors = {900_001, 900_002};
    byte[] merged = StageCombatWire.buildDestroyActorsReply(forgedPayload, bossSurvivors);
    require(merged != null, "boss merged reply must not be null");
    require(
        merged.length <= MAX_FRAME_BODY_BYTES,
        "merged reply must fit outbound frame limit, got " + merged.length);
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, DESTROY_REPLY_OPCODE, merged);
    require(frame.length == merged.length + 6, "boss merged frame length mismatch");
    Set<Integer> decoded = decodeReplySerialSet(merged);
    require(decoded.size() == 66, "expected 64 clamped forged + 2 survivors, got " + decoded.size());
    require(decoded.contains(900_001) && decoded.contains(900_002), "authoritative survivors missing");

    int[] maxAuthoritative = sequentialSerials(1_000_000, 16_378);
    byte[] saturatedMerge = StageCombatWire.buildDestroyActorsReply(forgedPayload, maxAuthoritative);
    require(
        saturatedMerge.length <= MAX_FRAME_BODY_BYTES,
        "saturated merge must fit outbound frame limit, got " + saturatedMerge.length);
    FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, DESTROY_REPLY_OPCODE, saturatedMerge);
    Set<Integer> saturatedSet = decodeReplySerialSet(saturatedMerge);
    require(saturatedSet.size() == 16_378, "saturated merge must retain all 16378 authoritative actors");
    require(
        saturatedSet.contains(1_000_000) && saturatedSet.contains(1_016_377),
        "authoritative actors must not be crowded out by forged client serials");
    require(!saturatedSet.contains(200_000), "forged serial must yield to authoritative actors at cap");

    int[] overflowAuthoritative = sequentialSerials(2_000_000, 16_400);
    byte[] cappedMerge = StageCombatWire.buildDestroyActorsReply(forgedPayload, overflowAuthoritative);
    require(
        cappedMerge.length <= MAX_FRAME_BODY_BYTES,
        "overflow authoritative merge must still fit outbound frame limit, got " + cappedMerge.length);
    FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, DESTROY_REPLY_OPCODE, cappedMerge);
  }

  private static void verifyBoundedLogSummaryOnHighCount() {
    Logger logger = (Logger) CombatHandler.log;
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      byte[] forgedPayload = buildMaxFrameForgedPayload(300_000, 16_377, 0xFFFFFFFF);
      StageCombatWire.buildDestroyActorsReply(forgedPayload);
      require(appender.list.size() == 1, "expected 1 log line for single-arg call, got " + appender.list.size());
      String singleMsg = appender.list.get(0).getFormattedMessage();
      require(singleMsg.length() < 1024, "single-arg log line exceeded 1KB: " + singleMsg.length());
      require(singleMsg.contains("300000") && singleMsg.contains("300015"), "first 16 serials missing");
      require(!singleMsg.contains("300016"), "17th serial must not appear in bounded log");
      require(singleMsg.contains("... (+48 more)"), "missing single-arg truncation suffix: " + singleMsg);

      appender.list.clear();
      StageCombatWire.buildDestroyActorsReply(forgedPayload, new int[] {900_001, 900_002});
      require(
          appender.list.size() == 1,
          "expected 1 log line for merged call without duplicate client dump, got " + appender.list.size());
      String mergedMsg = appender.list.get(0).getFormattedMessage();
      require(mergedMsg.length() < 1024, "merged log line exceeded 1KB: " + mergedMsg.length());
      require(mergedMsg.contains("300000") && mergedMsg.contains("300015"), "first 16 merged serials missing");
      require(!mergedMsg.contains("300016"), "17th merged serial must not appear in bounded log");
      require(mergedMsg.contains("... (+50 more)"), "missing merged truncation suffix: " + mergedMsg);
    } finally {
      logger.detachAppender(appender);
      appender.stop();
    }
  }

  private static byte[] buildMaxFrameForgedPayload(int startSerial, int serialCount, int declaredCount) {
    byte[] payload = new byte[MAX_FRAME_BODY_BYTES];
    ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort(HEADER_TAG_A);
    buf.putShort(HEADER_TAG_B);
    buf.putInt(declaredCount);
    for (int i = 0; i < serialCount; i++) {
      buf.putInt(startSerial + i);
    }
    return payload;
  }

  private static int[] sequentialSerials(int start, int count) {
    int[] serials = new int[count];
    for (int i = 0; i < count; i++) {
      serials[i] = start + i;
    }
    return serials;
  }

  private static Set<Integer> decodeReplySerialSet(byte[] reply) {
    ByteBuffer fields = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN);
    require(fields.getShort() == HEADER_TAG_A && fields.getShort() == HEADER_TAG_B, "header tags");
    int count = fields.getInt();
    require(reply.length == 16 + count * 4, "decoded reply length mismatch");
    Set<Integer> serials = new HashSet<>(count * 2);
    for (int i = 0; i < count; i++) {
      serials.add(fields.getInt());
    }
    require(fields.getShort() == FOOTER_TAG_A && fields.getShort() == FOOTER_TAG_B, "footer tags");
    require(fields.getInt() == 0 && !fields.hasRemaining(), "trailing footer bytes");
    return serials;
  }

  private static byte[] rawPayloadWithCount(int length, int declaredCount) {
    byte[] payload = new byte[length];
    overwriteDeclaredCount(payload, declaredCount);
    return payload;
  }

  private static void overwriteDeclaredCount(byte[] payload, int declaredCount) {
    ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN).putInt(4, declaredCount);
  }

  private static byte[] expectedReplyBytes(int... serials) {
    PacketWriter writer = new PacketWriter();
    writer.u16(HEADER_TAG_A);
    writer.u16(HEADER_TAG_B);
    writer.u32(Integer.toUnsignedLong(serials.length));
    for (int serial : serials) {
      writer.u32(Integer.toUnsignedLong(serial));
    }
    writer.u16(FOOTER_TAG_A);
    writer.u16(FOOTER_TAG_B);
    writer.u32(0L);
    return writer.toByteArray();
  }

  private static void assertReplyFrame(byte[] reply, int... expectedSerials) {
    require(reply != null, "reply must not be null");
    int expectedLength = 16 + expectedSerials.length * 4;
    require(
        reply.length == expectedLength,
        "unexpected reply length " + reply.length + " != " + expectedLength);
    ByteBuffer fields = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN);
    require(fields.getShort() == HEADER_TAG_A && fields.getShort() == HEADER_TAG_B, "header tags");
    long emittedCount = Integer.toUnsignedLong(fields.getInt());
    require(
        emittedCount == expectedSerials.length,
        "emitted u32 count " + emittedCount + " != " + expectedSerials.length);
    for (int expected : expectedSerials) {
      int actual = fields.getInt();
      require(actual == expected, "serial " + actual + " != " + expected);
    }
    require(fields.getShort() == FOOTER_TAG_A && fields.getShort() == FOOTER_TAG_B, "footer tags");
    require(fields.getInt() == 0 && !fields.hasRemaining(), "trailing footer bytes");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
