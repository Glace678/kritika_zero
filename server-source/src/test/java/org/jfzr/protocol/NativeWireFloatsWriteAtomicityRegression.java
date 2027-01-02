/* 【模块职责】验证 NativeWireFloats 写路径在写入输出缓冲前先校验有限性，保证失败原子性与报错字节偏移准确。
 * 【上游入口与下游输出】独立运行无资产回归测试，直接驱动 NativeWireCodec.Wire 校验 f32/f64 读写路径并输出断言计数。
 * 【线程模型与不变量】纯内存单线程测试；非有限值写入必须零字节落盘且报起始偏移，读路径与合法有限值/-0.0 双向编码不变。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 NativeWireFloats 或 NativeWireCodec.Wire 后运行本测试与 P12FloatAndVectorHardeningRegression。
 */

package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.Map;

public final class NativeWireFloatsWriteAtomicityRegression {
  private static final float[] NON_FINITE_FLOATS = {
    Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY
  };
  private static final double[] NON_FINITE_DOUBLES = {
    Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY
  };

  private static int assertions;

  private NativeWireFloatsWriteAtomicityRegression() {}

  public static void main(String[] args) {
    verifyF32WriteAtomicityAtOffsetZero();
    verifyF32WriteAtomicityAfterPrefixAndOverflow();
    verifyF64WriteAtomicityAtOffsetZero();
    verifyF64WriteAtomicityAfterPrefix();
    verifyReadPathPreservesNonFiniteErrors();
    verifyFiniteAndNegativeZeroRoundTrip();
    System.out.println(
        "native_wire_floats_write_atomicity: all " + assertions + " assertions passed");
  }

  private static void verifyF32WriteAtomicityAtOffsetZero() {
    for (float bad : NON_FINITE_FLOATS) {
      NativeWireCodec.Wire wire = NativeWireCodec.Wire.writer(Map.of("Val", bad));
      assertWriteRejectedAtomically(wire, "Val", true, 0, 0, "", "Nonfinite float");
    }
  }

  private static void verifyF32WriteAtomicityAfterPrefixAndOverflow() {
    for (float bad : NON_FINITE_FLOATS) {
      Map<String, Object> root = new LinkedHashMap<>();
      root.put("Head", 123);
      root.put("Sub", Map.of("Val", bad));
      NativeWireCodec.Wire wire = NativeWireCodec.Wire.writer(root);
      wire.u32("Head");
      assertNestedWriteRejectedAtomically(wire, "Sub", "Val", true, 4, 1, "Sub", "Nonfinite float");
    }

    NativeWireCodec.Wire overflowWire =
        NativeWireCodec.Wire.writer(Map.of("Head", 7, "Val", Double.MAX_VALUE));
    overflowWire.u32("Head");
    assertWriteRejectedAtomically(overflowWire, "Val", true, 4, 1, "", "Nonfinite float");
  }

  private static void verifyF64WriteAtomicityAtOffsetZero() {
    for (double bad : NON_FINITE_DOUBLES) {
      NativeWireCodec.Wire wire = NativeWireCodec.Wire.writer(Map.of("Val", bad));
      assertWriteRejectedAtomically(wire, "Val", false, 0, 0, "", "Nonfinite double");
    }
  }

  private static void verifyF64WriteAtomicityAfterPrefix() {
    for (double bad : NON_FINITE_DOUBLES) {
      Map<String, Object> root = new LinkedHashMap<>();
      root.put("Head", 456);
      root.put("Sub", Map.of("Val", bad));
      NativeWireCodec.Wire wire = NativeWireCodec.Wire.writer(root);
      wire.u32("Head");
      assertNestedWriteRejectedAtomically(
          wire, "Sub", "Val", false, 4, 1, "Sub", "Nonfinite double");
    }
  }

  private static void verifyReadPathPreservesNonFiniteErrors() {
    for (float bad : NON_FINITE_FLOATS) {
      byte[] raw = encodeRawU32(Float.floatToRawIntBits(bad));
      NativeWireCodec.Wire reader = NativeWireCodec.Wire.reader(raw);
      IllegalArgumentException ex = expectIllegalArg("read f32=" + bad, () -> reader.f32("Val"));
      check(
          "Nonfinite float at  byte 4".equals(ex.getMessage()),
          "read f32 error message preserved: " + ex.getMessage());
      check(reader.position() == 4, "read f32 consumes 4 bytes before rejection");
    }

    for (double bad : NON_FINITE_DOUBLES) {
      byte[] raw = encodeRawU64(Double.doubleToRawLongBits(bad));
      NativeWireCodec.Wire reader = NativeWireCodec.Wire.reader(raw);
      IllegalArgumentException ex = expectIllegalArg("read f64=" + bad, () -> reader.f64("Val"));
      check(
          "Nonfinite double at  byte 8".equals(ex.getMessage()),
          "read f64 error message preserved: " + ex.getMessage());
      check(reader.position() == 8, "read f64 consumes 8 bytes before rejection");
    }
  }

  private static void verifyFiniteAndNegativeZeroRoundTrip() {
    float[] floats = {0.0F, -0.0F, 1.5F, -42.25F, Float.MIN_VALUE, Float.MAX_VALUE};
    double[] doubles = {0.0D, -0.0D, 3.125D, -12345.625D, Double.MIN_VALUE, Double.MAX_VALUE};

    for (float expected : floats) {
      NativeWireCodec.Wire writer = NativeWireCodec.Wire.writer(Map.of("F32", expected));
      float written = writer.f32("F32");
      writer.finish();
      check(writer.out.size() == 4, "f32 writes exact 4 bytes");
      check(
          Float.floatToRawIntBits(written) == Float.floatToRawIntBits(expected),
          "f32 write return preserves bits for " + expected);

      NativeWireCodec.Wire reader = NativeWireCodec.Wire.reader(writer.out.toByteArray());
      float decoded = reader.f32("F32");
      reader.finish();
      check(
          Float.floatToRawIntBits(decoded) == Float.floatToRawIntBits(expected),
          "f32 round-trip preserves bits for " + expected);
    }

    for (double expected : doubles) {
      NativeWireCodec.Wire writer = NativeWireCodec.Wire.writer(Map.of("F64", expected));
      double written = writer.f64("F64");
      writer.finish();
      check(writer.out.size() == 8, "f64 writes exact 8 bytes");
      check(
          Double.doubleToRawLongBits(written) == Double.doubleToRawLongBits(expected),
          "f64 write return preserves bits for " + expected);

      NativeWireCodec.Wire reader = NativeWireCodec.Wire.reader(writer.out.toByteArray());
      double decoded = reader.f64("F64");
      reader.finish();
      check(
          Double.doubleToRawLongBits(decoded) == Double.doubleToRawLongBits(expected),
          "f64 round-trip preserves bits for " + expected);
    }
  }

  private static void assertWriteRejectedAtomically(
      NativeWireCodec.Wire wire,
      String key,
      boolean isF32,
      int expectedOffset,
      int expectedFieldCount,
      String expectedPath,
      String expectedPrefix) {
    Runnable action = isF32 ? () -> wire.f32(key) : () -> wire.f64(key);
    IllegalArgumentException ex =
        expectIllegalArg("write " + (isF32 ? "f32" : "f64") + " at " + expectedOffset, action);
    check(wire.position() == expectedOffset, "wire.position() unchanged after rejection");
    check(wire.out.size() == expectedOffset, "wire.out.size() unchanged after rejection");
    check(wire.fields.size() == expectedFieldCount, "wire.fields unchanged after rejection");
    String expectedMessage = expectedPrefix + " at " + expectedPath + " byte " + expectedOffset;
    check(
        expectedMessage.equals(ex.getMessage()),
        "error message reports start offset: expected ["
            + expectedMessage
            + "] got ["
            + ex.getMessage()
            + "]");
  }

  private static void assertNestedWriteRejectedAtomically(
      NativeWireCodec.Wire wire,
      String nodeKey,
      String fieldKey,
      boolean isF32,
      int expectedOffset,
      int expectedFieldCount,
      String expectedPath,
      String expectedPrefix) {
    IllegalArgumentException ex =
        expectIllegalArg(
            "nested write " + (isF32 ? "f32" : "f64") + " at " + expectedOffset,
            () ->
                wire.node(
                    nodeKey,
                    child -> {
                      if (isF32) {
                        child.f32(fieldKey);
                      } else {
                        child.f64(fieldKey);
                      }
                    }));
    check(wire.position() == expectedOffset, "nested wire.position() unchanged after rejection");
    check(wire.out.size() == expectedOffset, "nested wire.out.size() unchanged after rejection");
    check(wire.fields.size() == expectedFieldCount, "nested wire.fields unchanged after rejection");
    String expectedMessage = expectedPrefix + " at " + expectedPath + " byte " + expectedOffset;
    check(
        expectedMessage.equals(ex.getMessage()),
        "nested error message reports start offset: expected ["
            + expectedMessage
            + "] got ["
            + ex.getMessage()
            + "]");
  }

  private static byte[] encodeRawU32(int bits) {
    byte[] raw = new byte[4];
    for (int i = 0; i < 4; i++) {
      raw[i] = (byte) (bits >>> (8 * i));
    }
    return raw;
  }

  private static byte[] encodeRawU64(long bits) {
    byte[] raw = new byte[8];
    for (int i = 0; i < 8; i++) {
      raw[i] = (byte) (bits >>> (8 * i));
    }
    return raw;
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
  }

  private static IllegalArgumentException expectIllegalArg(String label, Runnable action) {
    assertions++;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return expected;
    } catch (Throwable other) {
      throw new AssertionError(
          label + " threw " + other.getClass().getName() + " instead of IllegalArgumentException",
          other);
    }
    throw new AssertionError(label + " did not throw IllegalArgumentException");
  }
}
