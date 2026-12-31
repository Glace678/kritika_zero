/* 【模块职责】为 0x73DE 容器帧提供严格偏移 6 契约与外层容器/内层 C2S 双白名单防线，阻断任意 Opcode 走私。
 * 【上游入口与下游输出】供 ConnectionHandler.dispatchDecoded（L499）1 行接线替代 FrameCodec.unwrapContainer，输出经核验的内层 Packet 或 null。
 * 【线程模型与不变量】无状态纯函数，线程安全且热路径零额外分配；严格对齐偏移 6 全消费，心跳帧（0x0237）与任意异常帧 fail-closed 返回 null。
 * 【安全修改指南（供人类与轻量 AI 阅读）】维护外层容器白名单或内层 C2S 策略后，运行 build.py、本类 main 自测与 L051_R2ContainerSmuggleFuzzTest。
 */

package org.jfzr.redteam.guards;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.function.IntPredicate;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L051_R2ContainerAllowlistGuard {
  private static final Logger log = LoggerFactory.getLogger(L051_R2ContainerAllowlistGuard.class);

  public static final int STRICT_INNER_OFFSET = FrameCodec.HEADER_LEN;
  public static final int MIN_CONTAINER_FRAME_LEN = FrameCodec.HEADER_LEN * 2;
  public static final int OUTER_CONTAINER_STANDARD = 0x1001;
  public static final int OUTER_CONTAINER_EMPTY_BODY = 0x1002;

  private static final int OPCODE_SPACE_WORDS = 65536 / Long.SIZE;
  private static final byte[] EMPTY_BODY = new byte[0];
  private static final long[] DEFAULT_C2S_INNER_BITMAP = loadDefaultC2sInnerBitmap();

  private static final IntPredicate DEFAULT_OUTER_ALLOWLIST =
      L051_R2ContainerAllowlistGuard::isDefaultAllowedOuterOpcode;
  private static final IntPredicate DEFAULT_INNER_ALLOWLIST =
      L051_R2ContainerAllowlistGuard::isDefaultAllowedInnerOpcode;

  private L051_R2ContainerAllowlistGuard() {}

  /**
   * 严格偏移 6 解包（默认双白名单策略）：
   * 仅放行已核验的合法外层 0x73DE 容器 Opcode 与纯 C2S 内层 Opcode。
   */
  public static Packet safeUnwrapStrict(byte[] frameBytes, OpcodeRegistry opcodes) {
    return safeUnwrapStrict(frameBytes, opcodes, DEFAULT_OUTER_ALLOWLIST, DEFAULT_INNER_ALLOWLIST);
  }

  /**
   * 严格偏移 6 解包（可注入双白名单谓词重载）：
   * 任一参数缺失、心跳帧（0x0237）、非精确偏移 6 全消费或未命中双白名单均 fail-closed 返回 null。
   */
  public static Packet safeUnwrapStrict(
      byte[] frameBytes,
      OpcodeRegistry opcodes,
      IntPredicate allowedOuterOpcodes,
      IntPredicate allowedInnerOpcodes) {
    if (!isValidOuterFrame(frameBytes, opcodes, allowedOuterOpcodes, allowedInnerOpcodes)) {
      return null;
    }

    int innerTotalLen = readU16Le(frameBytes, STRICT_INNER_OFFSET);
    int expectedInnerLen = frameBytes.length - STRICT_INNER_OFFSET;
    if (innerTotalLen < FrameCodec.HEADER_LEN || innerTotalLen != expectedInnerLen) {
      return null;
    }

    int innerStreamHash = readU16Le(frameBytes, STRICT_INNER_OFFSET + 2);
    if (innerStreamHash != FrameCodec.HASH_NETSTREAM) {
      return null;
    }

    int innerOpcode = readU16Le(frameBytes, STRICT_INNER_OFFSET + 4);
    if (!opcodes.contains(innerOpcode) || !allowedInnerOpcodes.test(innerOpcode)) {
      return null;
    }

    int innerBodyStart = MIN_CONTAINER_FRAME_LEN;
    byte[] innerBody =
        innerBodyStart == frameBytes.length
            ? EMPTY_BODY
            : Arrays.copyOfRange(frameBytes, innerBodyStart, frameBytes.length);
    return new Packet(innerOpcode, innerBody);
  }

  /** 默认外层 0x73DE 容器 Opcode 白名单（热路径零分配，O(1) 判定）。 */
  public static boolean isDefaultAllowedOuterOpcode(int outerOpcode) {
    return switch (outerOpcode) {
      case OUTER_CONTAINER_STANDARD, OUTER_CONTAINER_EMPTY_BODY -> true;
      default -> false;
    };
  }

  /** 默认内层可嵌套 C2S Opcode 白名单（基于 /opcodes.csv 纯 C2S 位图，排除 S2C 及冲突编号）。 */
  public static boolean isDefaultAllowedInnerOpcode(int innerOpcode) {
    if ((innerOpcode & ~0xFFFF) != 0) {
      return false;
    }
    return (DEFAULT_C2S_INNER_BITMAP[innerOpcode >>> 6] & (1L << (innerOpcode & 63))) != 0L;
  }

  private static boolean isValidOuterFrame(
      byte[] frameBytes,
      OpcodeRegistry opcodes,
      IntPredicate allowedOuterOpcodes,
      IntPredicate allowedInnerOpcodes) {
    if (frameBytes == null
        || opcodes == null
        || allowedOuterOpcodes == null
        || allowedInnerOpcodes == null) {
      return false;
    }
    int len = frameBytes.length;
    if (len < MIN_CONTAINER_FRAME_LEN || len > FrameCodec.MAX_FRAME_U16) {
      return false;
    }
    if (readU16Le(frameBytes, 0) != len) {
      return false;
    }
    if (readU16Le(frameBytes, 2) != FrameCodec.HASH_COMPRESSED) {
      return false;
    }
    int outerOpcode = readU16Le(frameBytes, 4);
    if (outerOpcode == FrameCodec.OP_HEARTBEAT) {
      return false;
    }
    return allowedOuterOpcodes.test(outerOpcode);
  }

  private static int readU16Le(byte[] data, int pos) {
    return (data[pos] & 0xFF) | ((data[pos + 1] & 0xFF) << 8);
  }

  private static long[] loadDefaultC2sInnerBitmap() {
    long[] c2sBits = new long[OPCODE_SPACE_WORDS];
    long[] s2cBits = new long[OPCODE_SPACE_WORDS];
    InputStream source = L051_R2ContainerAllowlistGuard.class.getResourceAsStream("/opcodes.csv");
    if (source == null) {
      log.warn("未找到内置 /opcodes.csv，默认内层白名单将保持 fail-closed 空集");
      return c2sBits;
    }
    try (BufferedReader reader =
        new BufferedReader(new InputStreamReader(source, StandardCharsets.UTF_8))) {
      populateDirectionBitmaps(reader, c2sBits, s2cBits);
    } catch (IOException ioError) {
      log.warn("读取 /opcodes.csv 失败，默认内层白名单回退 fail-closed 空集: {}", ioError.getMessage());
      Arrays.fill(c2sBits, 0L);
      return c2sBits;
    }
    for (int i = 0; i < OPCODE_SPACE_WORDS; i++) {
      c2sBits[i] &= ~s2cBits[i];
    }
    clearBit(c2sBits, FrameCodec.OP_HEARTBEAT);
    return c2sBits;
  }

  private static void populateDirectionBitmaps(
      BufferedReader reader, long[] c2sBits, long[] s2cBits) throws IOException {
    String row;
    while ((row = reader.readLine()) != null) {
      String trimmed = row.trim();
      if (trimmed.isEmpty() || trimmed.startsWith("#")) {
        continue;
      }
      parseDirectionRow(trimmed, c2sBits, s2cBits);
    }
  }

  private static void parseDirectionRow(String row, long[] c2sBits, long[] s2cBits) {
    String[] fields = row.split(",", 5);
    if (fields.length < 3) {
      return;
    }
    String rawId = fields[0].trim();
    if (rawId.isEmpty() || rawId.equalsIgnoreCase("TBD")) {
      return;
    }
    int id;
    try {
      id = Integer.decode(rawId);
    } catch (NumberFormatException ignored) {
      return;
    }
    if ((id & ~0xFFFF) != 0) {
      return;
    }
    String direction = fields[2].trim();
    if ("C2S".equalsIgnoreCase(direction)) {
      setBit(c2sBits, id);
    } else if ("S2C".equalsIgnoreCase(direction)) {
      setBit(s2cBits, id);
    }
  }

  private static void setBit(long[] bitmap, int opcode) {
    bitmap[opcode >>> 6] |= 1L << (opcode & 63);
  }

  private static void clearBit(long[] bitmap, int opcode) {
    bitmap[opcode >>> 6] &= ~(1L << (opcode & 63));
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L051_R2ContainerAllowlistGuard 自测失败: " + message);
    }
  }

  private static byte[] buildContainer(int outerOpcode, byte[] innerFrame) {
    return FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, outerOpcode, innerFrame);
  }

  public static void main(String[] args) {
    OpcodeRegistry opcodes = OpcodeRegistry.load();
    int validC2sOp = 0x008D; // QuestSystem::GiveUp (C2S)
    int s2cSmuggleOp = 0x945D; // SessionSystem::WhoAreYou (S2C)
    require(opcodes.contains(validC2sOp) && isDefaultAllowedInnerOpcode(validC2sOp), "C2S 白名单未命中");
    require(opcodes.contains(s2cSmuggleOp) && !isDefaultAllowedInnerOpcode(s2cSmuggleOp), "S2C 必须被拒绝");

    byte[] body = new byte[] {0x11, 0x22, 0x33, 0x44};
    byte[] validInner = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, validC2sOp, body);
    byte[] validContainer = buildContainer(OUTER_CONTAINER_STANDARD, validInner);
    Packet unwrapped = safeUnwrapStrict(validContainer, opcodes);
    require(unwrapped != null && unwrapped.opcode() == validC2sOp, "合法白名单容器应解包成功");
    require(Arrays.equals(body, unwrapped.body()), "合法容器载荷应逐字节一致");

    byte[] emptyInner = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, validC2sOp, EMPTY_BODY);
    Packet unwrappedEmpty = safeUnwrapStrict(buildContainer(OUTER_CONTAINER_EMPTY_BODY, emptyInner), opcodes);
    require(unwrappedEmpty != null && unwrappedEmpty.bodyLength() == 0, "空包体合法容器应解包成功");

    byte[] probe5ForgedOuter = buildContainer(0x1111, validInner);
    require(safeUnwrapStrict(probe5ForgedOuter, opcodes) == null, "非白名单外层 0x1111 必须拦截");

    byte[] s2cInner = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, s2cSmuggleOp, new byte[] {(byte) 0xCA, (byte) 0xFE});
    require(safeUnwrapStrict(buildContainer(OUTER_CONTAINER_STANDARD, s2cInner), opcodes) == null, "S2C 内层 0x945D 必须拦截");

    byte[] hb = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, validInner);
    require(safeUnwrapStrict(hb, opcodes, op -> true, op -> true) == null, "心跳帧 0x0237 一律返回 null");

    byte[] shifted = new byte[2 + validInner.length];
    System.arraycopy(validInner, 0, shifted, 2, validInner.length);
    require(safeUnwrapStrict(buildContainer(OUTER_CONTAINER_STANDARD, shifted), opcodes) == null, "偏移 8/10/12 垃圾前缀必须拦截");

    Packet customAllowed =
        safeUnwrapStrict(probe5ForgedOuter, opcodes, op -> op == 0x1111, op -> op == validC2sOp);
    require(customAllowed != null && customAllowed.opcode() == validC2sOp, "可注入谓词重载应按策略放行");
    require(safeUnwrapStrict(null, opcodes) == null, "null 帧必须返回 null");
    require(safeUnwrapStrict(validContainer, null) == null, "null 注册表必须返回 null");
    require(safeUnwrapStrict(validContainer, opcodes, null, op -> true) == null, "null 外层谓词必须返回 null");
    require(safeUnwrapStrict(validContainer, opcodes, op -> true, null) == null, "null 内层谓词必须返回 null");

    System.out.println("L051_R2ContainerAllowlistGuard self-test PASS");
  }
}
