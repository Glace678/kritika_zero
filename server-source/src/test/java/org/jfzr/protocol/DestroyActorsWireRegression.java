/* 【模块职责】验证 StageCombatWire.buildDestroyActorsReply 按无符号 32 位语义解析并钳位计数。
 * 【上游入口与下游输出】直接调用 StageCombatWire.buildDestroyActorsReply 与 buildDestroyActorsFrame，断言 0xF7C0 字节布局。
 * 【线程模型与不变量】纯内存无状态单元测试；输出帧 u32 计数恒等于实际写入的 actor serial 个数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 0x8C56/0xF7C0 编解码后，编译并运行本类与 SectorHealthLifetimeRegression。
 */

package org.jfzr.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

public final class DestroyActorsWireRegression {
  private static final short HEADER_TAG_A = 9281;
  private static final short HEADER_TAG_B = 14652;
  private static final short FOOTER_TAG_A = 25058;
  private static final short FOOTER_TAG_B = 14652;

  public static void main(String[] args) {
    verifyNullAndTooShortPayloads();
    verifyShortPayloadUnsignedClamp();
    verifyPopulatedPayloadUnsignedClamp();
    verifyNormalFrameExactBytes();
    verifySubsetDeclaredCount();
    verifyMergeOverloadWithUnsignedCount();
    System.out.println("DESTROY_ACTORS_WIRE passed=true probe6_u32_clamp=true");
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
