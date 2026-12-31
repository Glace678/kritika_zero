/* 【模块职责】验证 P12ValueFields 对 f32/f64/vec2f/vec3f/vec4f 的有限性校验与向量双向编码对称性。
 * 【上游入口与下游输出】独立运行无资产回归测试，调用 P12BinaryWireCodec 编解码并输出通过计数。
 * 【线程模型与不变量】纯内存单线程测试；NaN/±Infinity/维度错配必须抛出 IllegalArgumentException，-0.0 与合法向量逐字节往返。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 P12ValueFields 时同步运行本测试、P12AllWavesRegression 与 P12DeepeningRegression。
 */

package org.jfzr.protocol;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class P12FloatAndVectorHardeningRegression {
  private static final int OP_ADD_BUFF = 0xBB4E;
  private static final int OP_START_STATUS_DELTA = 0x7171;
  private static final int OP_VILLAGE_POSITION_CHANGED = 0x46C5;
  private static final int OP_ADD_BUFF_FLOOR = 0xBF0F;

  private static final float[] NON_FINITE_FLOATS = {
    Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY
  };
  private static final double[] NON_FINITE_DOUBLES = {
    Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY
  };

  private static int assertions;

  private P12FloatAndVectorHardeningRegression() {}

  public static void main(String[] args) {
    verifyAddBuffF32Rejection();
    verifyStartStatusDeltaF64Rejection();
    verifyVillagePositionVec3fRejection();
    verifyAddBuffFloorVec2fRejection();
    verifyValidRoundTripsAndDefaults();
    System.out.println("p12_float_and_vector_hardening: all " + assertions + " assertions passed");
  }

  private static void verifyAddBuffF32Rejection() {
    for (float bad : NON_FINITE_FLOATS) {
      expectIllegalArg(
          "0xBB4E encode Duration=" + bad,
          () -> P12BinaryWireCodec.encodeS2c(OP_ADD_BUFF, Map.of("Duration", bad)));

      byte[] rawBody = buildAddBuffBody(Float.floatToRawIntBits(bad));
      expectIllegalArg(
          "0xBB4E decode Duration=" + bad,
          () -> P12BinaryWireCodec.decodeS2c(OP_ADD_BUFF, rawBody));
    }
    byte[] signalingNanBody = buildAddBuffBody(0x7FC00001);
    expectIllegalArg(
        "0xBB4E decode custom NaN bits",
        () -> P12BinaryWireCodec.decodeS2c(OP_ADD_BUFF, signalingNanBody));
  }

  private static void verifyStartStatusDeltaF64Rejection() {
    for (double bad : NON_FINITE_DOUBLES) {
      expectIllegalArg(
          "0x7171 encode Delta=" + bad,
          () -> P12BinaryWireCodec.encodeS2c(OP_START_STATUS_DELTA, Map.of("Delta", bad)));

      byte[] rawBody = buildStartStatusDeltaBody(Double.doubleToRawLongBits(bad));
      expectIllegalArg(
          "0x7171 decode Delta=" + bad,
          () -> P12BinaryWireCodec.decodeS2c(OP_START_STATUS_DELTA, rawBody));
    }
  }

  private static void verifyVillagePositionVec3fRejection() {
    for (int index = 0; index < 3; index++) {
      for (float bad : NON_FINITE_FLOATS) {
        float[] vec = {1.0F, 2.0F, 3.0F};
        vec[index] = bad;
        expectIllegalArg(
            "0x46C5 encode float[] Position[" + index + "]=" + bad,
            () -> P12BinaryWireCodec.encodeS2c(OP_VILLAGE_POSITION_CHANGED, Map.of("Position", vec)));

        List<Float> listVec = List.of(vec[0], vec[1], vec[2]);
        expectIllegalArg(
            "0x46C5 encode List Position[" + index + "]=" + bad,
            () -> P12BinaryWireCodec.encodeS2c(OP_VILLAGE_POSITION_CHANGED, Map.of("Position", listVec)));

        byte[] rawBody = buildVillagePositionBody(vec);
        expectIllegalArg(
            "0x46C5 decode Position[" + index + "]=" + bad,
            () -> P12BinaryWireCodec.decodeS2c(OP_VILLAGE_POSITION_CHANGED, rawBody));
      }
    }

    expectIllegalArg(
        "0x46C5 encode float[2] dim mismatch",
        () -> P12BinaryWireCodec.encodeS2c(
            OP_VILLAGE_POSITION_CHANGED, Map.of("Position", new float[] {1.0F, 2.0F})));
    expectIllegalArg(
        "0x46C5 encode float[4] dim mismatch",
        () -> P12BinaryWireCodec.encodeS2c(
            OP_VILLAGE_POSITION_CHANGED, Map.of("Position", new float[] {1.0F, 2.0F, 3.0F, 4.0F})));
    expectIllegalArg(
        "0x46C5 encode List(2) dim mismatch",
        () -> P12BinaryWireCodec.encodeS2c(
            OP_VILLAGE_POSITION_CHANGED, Map.of("Position", List.of(1.0F, 2.0F))));
    expectIllegalArg(
        "0x46C5 encode List(4) dim mismatch",
        () -> P12BinaryWireCodec.encodeS2c(
            OP_VILLAGE_POSITION_CHANGED, Map.of("Position", List.of(1.0F, 2.0F, 3.0F, 4.0F))));
    expectIllegalArg(
        "0x46C5 encode List with non-number",
        () -> P12BinaryWireCodec.encodeS2c(
            OP_VILLAGE_POSITION_CHANGED, Map.of("Position", List.of(1.0F, "bad", 3.0F))));
    expectIllegalArg(
        "0x46C5 encode List with null element",
        () -> P12BinaryWireCodec.encodeS2c(
            OP_VILLAGE_POSITION_CHANGED, Map.of("Position", Arrays.asList(1.0F, null, 3.0F))));
    expectIllegalArg(
        "0x46C5 encode wrong vector type",
        () -> P12BinaryWireCodec.encodeS2c(
            OP_VILLAGE_POSITION_CHANGED, Map.of("Position", "not-a-vector")));
  }

  private static void verifyAddBuffFloorVec2fRejection() {
    for (int index = 0; index < 2; index++) {
      for (float bad : NON_FINITE_FLOATS) {
        float[] vec2 = {1.5F, -2.5F};
        vec2[index] = bad;
        expectIllegalArg(
            "0xBF0F encode float[] HeightRange[" + index + "]=" + bad,
            () -> P12BinaryWireCodec.encodeS2c(OP_ADD_BUFF_FLOOR, Map.of("HeightRange", vec2)));

        List<Float> listVec2 = List.of(vec2[0], vec2[1]);
        expectIllegalArg(
            "0xBF0F encode List HeightRange[" + index + "]=" + bad,
            () -> P12BinaryWireCodec.encodeS2c(OP_ADD_BUFF_FLOOR, Map.of("HeightRange", listVec2)));

        byte[] rawBody = buildAddBuffFloorBody(vec2, new float[] {0.0F, 0.0F});
        expectIllegalArg(
            "0xBF0F decode HeightRange[" + index + "]=" + bad,
            () -> P12BinaryWireCodec.decodeS2c(OP_ADD_BUFF_FLOOR, rawBody));
      }
    }
    expectIllegalArg(
        "0xBF0F encode vec2f dim mismatch",
        () -> P12BinaryWireCodec.encodeS2c(
            OP_ADD_BUFF_FLOOR, Map.of("Center", new float[] {1.0F, 2.0F, 3.0F})));
  }

  private static void verifyValidRoundTripsAndDefaults() {
    Packet buffPkt = P12BinaryWireCodec.encodeS2c(OP_ADD_BUFF, Map.of("Duration", 12.75F));
    Map<String, Object> buffDec = P12BinaryWireCodec.decodeS2c(OP_ADD_BUFF, buffPkt.body());
    check(Float.compare((Float) buffDec.get("Duration"), 12.75F) == 0, "0xBB4E finite f32 round-trip");

    Packet negZeroF32 = P12BinaryWireCodec.encodeS2c(OP_ADD_BUFF, Map.of("Duration", -0.0F));
    Map<String, Object> negZeroF32Dec = P12BinaryWireCodec.decodeS2c(OP_ADD_BUFF, negZeroF32.body());
    check(
        Float.floatToRawIntBits((Float) negZeroF32Dec.get("Duration"))
            == Float.floatToRawIntBits(-0.0F),
        "0xBB4E -0.0F preserves sign bit");

    Packet deltaPkt =
        P12BinaryWireCodec.encodeS2c(OP_START_STATUS_DELTA, Map.of("Delta", -42.125D));
    Map<String, Object> deltaDec =
        P12BinaryWireCodec.decodeS2c(OP_START_STATUS_DELTA, deltaPkt.body());
    check(Double.compare((Double) deltaDec.get("Delta"), -42.125D) == 0, "0x7171 finite f64 round-trip");

    Packet negZeroF64 = P12BinaryWireCodec.encodeS2c(OP_START_STATUS_DELTA, Map.of("Delta", -0.0D));
    Map<String, Object> negZeroF64Dec =
        P12BinaryWireCodec.decodeS2c(OP_START_STATUS_DELTA, negZeroF64.body());
    check(
        Double.doubleToRawLongBits((Double) negZeroF64Dec.get("Delta"))
            == Double.doubleToRawLongBits(-0.0D),
        "0x7171 -0.0D preserves sign bit");

    verifyDefaultNullOverrides();
    verifyVec3fAndVec2fByteParityRoundTrip();
  }

  private static void verifyDefaultNullOverrides() {
    Packet defaultBuff = P12BinaryWireCodec.encodeS2c(OP_ADD_BUFF, null);
    Map<String, Object> defaultBuffDec = P12BinaryWireCodec.decodeS2c(OP_ADD_BUFF, defaultBuff.body());
    check(Float.compare((Float) defaultBuffDec.get("Duration"), 0.0F) == 0, "0xBB4E null overrides");

    Packet defaultDelta = P12BinaryWireCodec.encodeS2c(OP_START_STATUS_DELTA, null);
    Map<String, Object> defaultDeltaDec =
        P12BinaryWireCodec.decodeS2c(OP_START_STATUS_DELTA, defaultDelta.body());
    check(Double.compare((Double) defaultDeltaDec.get("Delta"), 0.0D) == 0, "0x7171 null overrides");

    Packet defaultPos = P12BinaryWireCodec.encodeS2c(OP_VILLAGE_POSITION_CHANGED, null);
    Map<String, Object> defaultPosDec =
        P12BinaryWireCodec.decodeS2c(OP_VILLAGE_POSITION_CHANGED, defaultPos.body());
    check(
        List.of(0.0F, 0.0F, 0.0F).equals(defaultPosDec.get("Position")),
        "0x46C5 null overrides default zero vec3f");
  }

  private static void verifyVec3fAndVec2fByteParityRoundTrip() {
    Map<String, Object> posOverrides = new LinkedHashMap<>();
    posOverrides.put("Serial", 77);
    posOverrides.put("Position", new float[] {1.5F, -2.25F, 3.75F});
    Packet original = P12BinaryWireCodec.encodeS2c(OP_VILLAGE_POSITION_CHANGED, posOverrides);
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(OP_VILLAGE_POSITION_CHANGED, original.body());
    check(
        List.of(1.5F, -2.25F, 3.75F).equals(decoded.get("Position")),
        "0x46C5 decode produces List<Float> matching input");

    Packet reencoded = P12BinaryWireCodec.encodeS2c(OP_VILLAGE_POSITION_CHANGED, decoded);
    check(
        Arrays.equals(original.body(), reencoded.body()),
        "0x46C5 re-encoding decoded List<Float> matches original bytes");

    Map<String, Object> floorOverrides = new LinkedHashMap<>();
    floorOverrides.put("HeightRange", new float[] {-1.25F, 4.5F});
    floorOverrides.put("Center", new float[] {10.0F, -20.5F});
    floorOverrides.put("Position", new float[] {1.0F, 2.0F, 3.0F});
    Packet floorOrig = P12BinaryWireCodec.encodeS2c(OP_ADD_BUFF_FLOOR, floorOverrides);
    Map<String, Object> floorDec = P12BinaryWireCodec.decodeS2c(OP_ADD_BUFF_FLOOR, floorOrig.body());
    Packet floorReenc = P12BinaryWireCodec.encodeS2c(OP_ADD_BUFF_FLOOR, floorDec);
    check(
        Arrays.equals(floorOrig.body(), floorReenc.body()),
        "0xBF0F re-encoding decoded vec2f/vec3f matches original bytes");
  }

  private static byte[] buildAddBuffBody(int durationRawBits) {
    return new PacketWriter()
        .u32(1)
        .u32(2)
        .u32(3)
        .u32(4)
        .u32(5)
        .u16(1)
        .u32(durationRawBits & 0xFFFFFFFFL)
        .u32(99)
        .toByteArray();
  }

  private static byte[] buildStartStatusDeltaBody(long deltaRawBits) {
    return new PacketWriter()
        .u32(10)
        .u32(20)
        .u32(30)
        .u64(deltaRawBits)
        .toByteArray();
  }

  private static byte[] buildVillagePositionBody(float[] position) {
    PacketWriter writer = new PacketWriter().u32(42);
    for (float component : position) {
      writer.u32(Float.floatToRawIntBits(component) & 0xFFFFFFFFL);
    }
    return writer.toByteArray();
  }

  private static byte[] buildAddBuffFloorBody(float[] heightRange, float[] center) {
    PacketWriter writer = new PacketWriter();
    writer.u16(12769).u16(54659); // Key|struct_hdr
    writer.u32(1).u32(2); // Creator, Serial
    writer.u16(54126).u16(28574); // Floor|struct_hdr
    writer.bytes(RoleListBuilder.wstr("FLOOR_01")); // InfoId
    writer.u32(100); // InfoHash
    writer.u16(29266).u16(P12BinaryWireCodec.ARRAY_TYPE_TAG).u32(0); // FloorPoints|array
    writer.u32(Float.floatToRawIntBits(heightRange[0]) & 0xFFFFFFFFL);
    writer.u32(Float.floatToRawIntBits(heightRange[1]) & 0xFFFFFFFFL);
    writer.u32(Float.floatToRawIntBits(center[0]) & 0xFFFFFFFFL);
    writer.u32(Float.floatToRawIntBits(center[1]) & 0xFFFFFFFFL);
    writer.f32(5.0F); // Radius
    writer.u16(17938).u16(7199); // Effect|struct_hdr
    writer.f32(0.0F).f32(0.0F).f32(0.0F); // Position
    writer.f32(0.0F).f32(0.0F).f32(0.0F); // Direction
    writer.f32(1.0F).f32(1.0F).f32(1.0F); // Scale
    writer.u8(0); // Following
    writer.f32(10.0F); // Duration
    return writer.toByteArray();
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
  }

  private static void expectIllegalArg(String label, Runnable action) {
    assertions++;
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
}
