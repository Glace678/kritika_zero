/* 【模块职责】验证 L052_FrameContainerGuard 对 V5A/V5B/V5C 攻击向量的安全拦截及合法帧无损解码。
 * 【上游入口与下游输出】独立运行无资产回归测试，直接调用 L052_FrameContainerGuard 与 FrameCodec 对照基线，输出通过摘要。
 * 【线程模型与不变量】纯内存单线程测试；V5A/V5B 必须 0 AIOOBE 拦截，V5C 必须 0 走私命中，且耗时 <50ms、内存增量 <=4MiB。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 L052_FrameContainerGuard 时同步运行本测试与 server-source/build.py。
 */

package org.jfzr.redteam.fuzz;

import java.util.Arrays;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L052_FrameContainerGuard;

public final class L052_FrameContainerGuardTest {
  private static final int STANDARD_CONTAINER_MAGIC_OFFSET = 8;
  private static final int SMUGGLED_OPCODE = 0x5678;

  private L052_FrameContainerGuardTest() {}

  public static void main(String[] args) {
    // 预热 FrameCodec（含 SLF4J/Logback 静态初始化）与守卫类加载，避免把类初始化计入单次拦截耗时
    byte[] warmupFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x0001, new byte[0]);
    L052_FrameContainerGuard.validateSliceSafe(warmupFrame, 0, warmupFrame.length);

    Runtime runtime = Runtime.getRuntime();
    long memBefore = runtime.totalMemory() - runtime.freeMemory();
    long startNs = System.nanoTime();

    verifyV5ANegativeAndInvalidBounds();
    verifyV5BOverflowAvailable();
    verifyV5CDecoyMagicSmuggling();
    verifyContainerHeaderAndOffsetRejects();
    verifyValidFramesAndStandardContainers();

    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
    long memAfter = runtime.totalMemory() - runtime.freeMemory();
    long memDeltaBytes = Math.max(0L, memAfter - memBefore);
    assertTrue(elapsedMs < 50L, "elapsedMs must be < 50ms, actual=" + elapsedMs);
    assertTrue(memDeltaBytes <= 4L * 1024L * 1024L, "memDeltaBytes must be <= 4MiB");
    System.out.println(
        "L052_FrameContainerGuardTest PASS: V5A/V5B/V5C blocked (0 AIOOBE, 0 smuggle), "
            + "valid frames restored, elapsedMs="
            + elapsedMs);
  }

  private static void verifyV5ANegativeAndInvalidBounds() {
    byte[] validNetFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x1234, new byte[] {1, 2});

    // 兼容主干已修复（抛出 IllegalArgumentException）与旧基线（抛出 ArrayIndexOutOfBoundsException），均不得静默通过
    boolean frameCodecRejected = false;
    try {
      FrameCodec.validate(validNetFrame, -1, 6);
    } catch (IllegalArgumentException | ArrayIndexOutOfBoundsException expected) {
      frameCodecRejected = true;
    }
    assertTrue(frameCodecRejected, "FrameCodec.validate must reject negative offset");

    // 守卫拦截：负偏移、负可用长度、空数组、越界起点均受控拒绝，0 次 AIOOBE
    expectIllegalArg("V5A negative offset -1", () -> L052_FrameContainerGuard.validateSliceSafe(validNetFrame, -1, 6));
    expectIllegalArg("V5A negative offset -100", () -> L052_FrameContainerGuard.validateSliceSafe(validNetFrame, -100, 6));
    expectIllegalArg("V5A negative available", () -> L052_FrameContainerGuard.validateSliceSafe(validNetFrame, 0, -1));
    expectIllegalArg("V5A null frame", () -> L052_FrameContainerGuard.validateSliceSafe(null, 0, 6));
    expectIllegalArg(
        "V5A offset > length",
        () -> L052_FrameContainerGuard.validateSliceSafe(validNetFrame, validNetFrame.length + 1, 0));
  }

  private static void verifyV5BOverflowAvailable() {
    byte[] shortBuf = new byte[8];
    shortBuf[0] = 32;
    shortBuf[1] = 0;
    shortBuf[2] = (byte) (FrameCodec.HASH_NETSTREAM & 0xFF);
    shortBuf[3] = (byte) (FrameCodec.HASH_NETSTREAM >>> 8);
    shortBuf[4] = 0x34;
    shortBuf[5] = 0x12;

    // 兼容主干 FrameCodec.validate 修复后直接抛出受控 IllegalArgumentException，不再强依赖旧基线误返 ok()
    try {
      FrameCodec.validate(shortBuf, 0, 64);
    } catch (IllegalArgumentException tolerated) {
      // 主干已收敛越界切片校验
    }

    // 守卫拦截：available 超出 frame.length - offset 与整数加法溢出均被拦截
    expectIllegalArg("V5B available > length", () -> L052_FrameContainerGuard.validateSliceSafe(shortBuf, 0, 64));
    expectIllegalArg("V5B offset+available > length", () -> L052_FrameContainerGuard.validateSliceSafe(shortBuf, 4, 5));
    expectIllegalArg(
        "V5B int overflow offset+available",
        () -> L052_FrameContainerGuard.validateSliceSafe(shortBuf, 4, Integer.MAX_VALUE));
  }

  private static void verifyV5CDecoyMagicSmuggling() {
    // 构造 0x73DE 容器帧：合法偏移 8 处无魔数，而在负载偏移 14 处嵌入诱饵 0xE0 0x55 + 走私 opcode 0x5678
    byte[] outerBody = new byte[16];
    outerBody[0] = 0x00;
    outerBody[1] = 0x00;
    outerBody[2] = 0x11;
    outerBody[3] = 0x22;
    outerBody[8] = (byte) 0xE0;
    outerBody[9] = 0x55;
    outerBody[10] = (byte) (SMUGGLED_OPCODE & 0xFF);
    outerBody[11] = (byte) (SMUGGLED_OPCODE >>> 8);
    outerBody[12] = (byte) 0xAA;
    outerBody[13] = (byte) 0xBB;
    byte[] smuggleFrame = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, 0x0999, outerBody);

    // 兼容主干 FrameCodec.unwrapContainer 已拒绝走私（返回 null）或旧基线命中诱饵，不再强依赖旧漏洞
    Packet baselineInner = FrameCodec.unwrapContainer(smuggleFrame);
    if (baselineInner != null) {
      assertEquals(SMUGGLED_OPCODE, baselineInner.opcode(), "legacy baseline V5C smuggled opcode");
    }

    // 守卫拦截：仅核对合法偏移 8，拒绝负载区诱饵魔数
    Packet guarded = L052_FrameContainerGuard.unwrapContainerStrict(smuggleFrame, STANDARD_CONTAINER_MAGIC_OFFSET);
    assertTrue(guarded == null, "V5C decoy magic in payload must be rejected");
  }

  private static void verifyContainerHeaderAndOffsetRejects() {
    byte[] validContainer = buildContainerFrame(0x0101, 2, 0x2345, new byte[] {9, 8, 7});

    // 总长不一致（篡改帧头 totalLength）
    byte[] badTotalLen = Arrays.copyOf(validContainer, validContainer.length);
    badTotalLen[0] = (byte) (validContainer.length + 2);
    assertTrue(
        L052_FrameContainerGuard.unwrapContainerStrict(badTotalLen, STANDARD_CONTAINER_MAGIC_OFFSET) == null,
        "mismatched totalLength must be rejected");

    // 心跳帧（0x73DE + OP_HEARTBEAT）不得被容器解包
    byte[] heartbeat = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[8]);
    assertTrue(
        L052_FrameContainerGuard.unwrapContainerStrict(heartbeat, STANDARD_CONTAINER_MAGIC_OFFSET) == null,
        "heartbeat must not be unwrapped");

    // 普通 0x55E0 帧不得走容器解包
    byte[] normalFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x1111, new byte[] {1, 2, 3, 4, 5, 6});
    assertTrue(
        L052_FrameContainerGuard.unwrapContainerStrict(normalFrame, STANDARD_CONTAINER_MAGIC_OFFSET) == null,
        "HASH_NETSTREAM must not be unwrapped");

    // 非法 expectedMagicOffset（负值、落入外层头、越界）
    assertTrue(L052_FrameContainerGuard.unwrapContainerStrict(validContainer, -1) == null, "negative offset rejected");
    assertTrue(L052_FrameContainerGuard.unwrapContainerStrict(validContainer, 4) == null, "header offset rejected");
    assertTrue(
        L052_FrameContainerGuard.unwrapContainerStrict(validContainer, validContainer.length - 3) == null,
        "truncated inner header rejected");
    assertTrue(L052_FrameContainerGuard.unwrapContainerStrict(null, STANDARD_CONTAINER_MAGIC_OFFSET) == null, "null rejected");
  }

  private static void verifyValidFramesAndStandardContainers() {
    // 合法 HASH_NETSTREAM 普通帧与心跳帧经 validateSliceSafe 无损通过
    byte[] netFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x4321, new byte[] {0x10, 0x20, 0x30});
    FrameCodec.Verdict netVerdict = L052_FrameContainerGuard.validateSliceSafe(netFrame, 0, netFrame.length);
    assertTrue(netVerdict.ok(), "valid HASH_NETSTREAM must pass validateSliceSafe");
    assertEquals(0x4321, netVerdict.header().opcode(), "valid HASH_NETSTREAM opcode");

    byte[] hbFrame = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
    FrameCodec.Verdict hbVerdict = L052_FrameContainerGuard.validateSliceSafe(hbFrame, 0, hbFrame.length);
    assertTrue(hbVerdict.ok(), "valid heartbeat must pass validateSliceSafe");
    assertEquals(FrameCodec.OP_HEARTBEAT, hbVerdict.header().opcode(), "valid heartbeat opcode");

    // 非零合法偏移切片校验
    byte[] padded = new byte[4 + netFrame.length];
    System.arraycopy(netFrame, 0, padded, 4, netFrame.length);
    FrameCodec.Verdict slicedVerdict = L052_FrameContainerGuard.validateSliceSafe(padded, 4, netFrame.length);
    assertTrue(slicedVerdict.ok(), "valid non-zero offset slice must pass");

    // 不足 6 字节合法切片返回 NEED_MORE
    FrameCodec.Verdict needMore = L052_FrameContainerGuard.validateSliceSafe(netFrame, 0, 3);
    assertEquals(FrameCodec.Reject.NEED_MORE, needMore.reject(), "short valid slice returns NEED_MORE");

    // 标准偏移 8 容器帧 100% 无损解包
    byte[] innerPayload = new byte[] {0x01, 0x02, 0x03, 0x04};
    byte[] stdContainer = buildContainerFrame(0x0101, 2, 0x3456, innerPayload);
    Packet unwrapped = L052_FrameContainerGuard.unwrapContainerStrict(stdContainer, STANDARD_CONTAINER_MAGIC_OFFSET);
    assertTrue(unwrapped != null, "standard container must unwrap");
    assertEquals(0x3456, unwrapped.opcode(), "unwrapped inner opcode");
    assertTrue(Arrays.equals(innerPayload, unwrapped.body()), "unwrapped inner body must match");

    // 紧邻外层头的偏移 6 空包体容器帧也能无损解包
    byte[] compactContainer = buildContainerFrame(0x0102, 0, 0x7777, new byte[0]);
    Packet compactUnwrapped = L052_FrameContainerGuard.unwrapContainerStrict(compactContainer, FrameCodec.HEADER_LEN);
    assertTrue(compactUnwrapped != null, "compact offset=6 container must unwrap");
    assertEquals(0x7777, compactUnwrapped.opcode(), "compact inner opcode");
    assertEquals(0, compactUnwrapped.bodyLength(), "compact inner body empty");
  }

  private static byte[] buildContainerFrame(
      int outerOpcode, int prefixBytes, int innerOpcode, byte[] innerBody) {
    byte[] body = new byte[prefixBytes + 4 + innerBody.length];
    body[prefixBytes] = (byte) 0xE0;
    body[prefixBytes + 1] = 0x55;
    body[prefixBytes + 2] = (byte) (innerOpcode & 0xFF);
    body[prefixBytes + 3] = (byte) (innerOpcode >>> 8);
    System.arraycopy(innerBody, 0, body, prefixBytes + 4, innerBody.length);
    return FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, outerOpcode, body);
  }

  private static void expectIllegalArg(String label, Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  private static void assertTrue(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    if (!expected.equals(actual)) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}
