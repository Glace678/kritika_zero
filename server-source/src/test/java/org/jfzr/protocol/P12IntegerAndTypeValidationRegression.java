// 【模块职责】验证 P12ValueFields 有符号整数符号扩展、整数字宽边界校验与写路径非空错类型拒收。
// 【上游入口与下游输出】独立运行无资产回归测试，调用 P12BinaryWireCodec 与 P12ValueFields 并输出断言总数。
// 【线程模型与不变量】纯内存单线程测试；有符号负值必正确符号扩展，非空错类型与越界整数必抛 IllegalArgumentException，null 覆盖保持零值默认。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 P12ValueFields 标量读写或范围校验后用 java -ea -Xmx256m 运行本类复查。

package org.jfzr.protocol;

import java.util.List;
import java.util.Map;
import org.jfzr.protocol.P12BinaryWireCodec.FieldSpec;

public final class P12IntegerAndTypeValidationRegression {
  private static final int OP_AUTO_MATCHING = 0x027A;
  private static final int OP_DAMAGE = 0x493E;
  private static final int OP_DIRECTION_SYNC = 0x1379;
  private static final int OP_DETACH_BY_ID = 0x15A8;
  private static final int OP_COMPLETED_QUESTS_BY_PAGE = 0x4050;
  private static final int OP_GENERAL_RESULT = 0xAD06;
  private static final int OP_CHANGE_STATUS = 0x09DA;
  private static int assertions;

  private P12IntegerAndTypeValidationRegression() {}

  public static void main(String[] args) {
    verifySignedI32RoundTripAndWireSignExtension();
    verifySignedI8AndI16RoundTrip();
    verifyUnsignedUpperBoundsRoundTrip();
    verifyIntegerRangeRejection();
    verifyNonNullWrongTypeRejection();
    verifyNullOverridesDefaultZeroSemantics();
    System.out.println("P12IntegerAndTypeValidationRegression OK assertions=" + assertions);
  }

  private static void verifySignedI32RoundTripAndWireSignExtension() {
    byte[] rawNegOne = new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
    Map<String, Object> rawDecoded = P12BinaryWireCodec.decodeS2c(OP_AUTO_MATCHING, rawNegOne);
    Object rawResult = rawDecoded.get("Result");
    check(rawResult instanceof Integer, "0x027A raw 0xFFFFFFFF decodes as Integer");
    check(Integer.valueOf(-1).equals(rawResult), "0x027A raw 0xFFFFFFFF decodes as -1");

    int[] samples = {Integer.MIN_VALUE, -1, 0, 1, Integer.MAX_VALUE};
    for (int value : samples) {
      Packet pkt = P12BinaryWireCodec.encodeS2c(OP_AUTO_MATCHING, Map.of("Result", value));
      Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(OP_AUTO_MATCHING, pkt.body());
      check(
          Integer.valueOf(value).equals(decoded.get("Result")),
          "0x027A i32 round-trip Result=" + value);
    }
  }

  private static void verifySignedI8AndI16RoundTrip() {
    int[] i8Samples = {Byte.MIN_VALUE, -1, 0, 1, Byte.MAX_VALUE};
    for (int value : i8Samples) {
      Packet pkt = P12BinaryWireCodec.encodeS2c(OP_DAMAGE, Map.of("CallType", value));
      Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(OP_DAMAGE, pkt.body());
      check(
          Integer.valueOf(value).equals(decoded.get("CallType")),
          "0x493E i8 round-trip CallType=" + value);
    }

    int[] i16Samples = {Short.MIN_VALUE, -1, 0, 1, Short.MAX_VALUE};
    for (int value : i16Samples) {
      Packet pkt = P12BinaryWireCodec.encodeS2c(OP_DIRECTION_SYNC, Map.of("DirectionX", value));
      Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(OP_DIRECTION_SYNC, pkt.body());
      check(
          Integer.valueOf(value).equals(decoded.get("DirectionX")),
          "0x1379 i16 round-trip DirectionX=" + value);
    }
  }

  private static void verifyUnsignedUpperBoundsRoundTrip() {
    List<FieldSpec> u8Fields = List.of(new FieldSpec("FlagByte", "u8", 0, 0));
    for (int value : new int[] {0, 128, 255}) {
      Packet pkt = P12ValueFields.encodeFields(0xFF01, u8Fields, Map.of("FlagByte", value));
      Map<String, Object> decoded = P12ValueFields.decodeFields(0xFF01, u8Fields, pkt.body());
      check(Integer.valueOf(value).equals(decoded.get("FlagByte")), "u8 round-trip value=" + value);
    }

    Packet u16Pkt = P12BinaryWireCodec.encodeS2c(OP_DETACH_BY_ID, Map.of("Count", 65535));
    Map<String, Object> u16Dec = P12BinaryWireCodec.decodeS2c(OP_DETACH_BY_ID, u16Pkt.body());
    check(Integer.valueOf(65535).equals(u16Dec.get("Count")), "0x15A8 u16 upper bound 65535");

    Packet u32Pkt =
        P12BinaryWireCodec.encodeS2c(
            OP_COMPLETED_QUESTS_BY_PAGE, Map.of("CurrentPage", 0xFFFFFFFFL));
    Map<String, Object> u32Dec =
        P12BinaryWireCodec.decodeS2c(OP_COMPLETED_QUESTS_BY_PAGE, u32Pkt.body());
    check(
        Long.valueOf(0xFFFFFFFFL).equals(u32Dec.get("CurrentPage")),
        "0x4050 u32 upper bound 0xFFFFFFFFL");
  }

  private static void verifyIntegerRangeRejection() {
    List<FieldSpec> u8Fields = List.of(new FieldSpec("FlagByte", "u8", 0, 0));
    expectIllegalArg(
        "reject u8=-1",
        () -> P12ValueFields.encodeFields(0xFF01, u8Fields, Map.of("FlagByte", -1)));
    expectIllegalArg(
        "reject u8=256",
        () -> P12ValueFields.encodeFields(0xFF01, u8Fields, Map.of("FlagByte", 256)));

    expectIllegalArg(
        "reject i8=-129",
        () -> P12BinaryWireCodec.encodeS2c(OP_DAMAGE, Map.of("CallType", -129)));
    expectIllegalArg(
        "reject i8=128",
        () -> P12BinaryWireCodec.encodeS2c(OP_DAMAGE, Map.of("CallType", 128)));

    expectIllegalArg(
        "reject u16=-1",
        () -> P12BinaryWireCodec.encodeS2c(OP_DETACH_BY_ID, Map.of("Count", -1)));
    expectIllegalArg(
        "reject u16=65536",
        () -> P12BinaryWireCodec.encodeS2c(OP_DETACH_BY_ID, Map.of("Count", 65536)));

    expectIllegalArg(
        "reject i16=-32769",
        () -> P12BinaryWireCodec.encodeS2c(OP_DIRECTION_SYNC, Map.of("DirectionX", -32769)));
    expectIllegalArg(
        "reject i16=32768",
        () -> P12BinaryWireCodec.encodeS2c(OP_DIRECTION_SYNC, Map.of("DirectionX", 32768)));

    expectIllegalArg(
        "reject u32=-1",
        () -> P12BinaryWireCodec.encodeS2c(OP_COMPLETED_QUESTS_BY_PAGE, Map.of("CurrentPage", -1)));
    expectIllegalArg(
        "reject u32=0x100000000L",
        () ->
            P12BinaryWireCodec.encodeS2c(
                OP_COMPLETED_QUESTS_BY_PAGE, Map.of("CurrentPage", 0x1_0000_0000L)));

    expectIllegalArg(
        "reject i32=Integer.MIN_VALUE-1L",
        () ->
            P12BinaryWireCodec.encodeS2c(
                OP_AUTO_MATCHING, Map.of("Result", (long) Integer.MIN_VALUE - 1L)));
    expectIllegalArg(
        "reject i32=Integer.MAX_VALUE+1L",
        () ->
            P12BinaryWireCodec.encodeS2c(
                OP_AUTO_MATCHING, Map.of("Result", (long) Integer.MAX_VALUE + 1L)));
  }

  private static void verifyNonNullWrongTypeRejection() {
    expectIllegalArg(
        "reject bool field with String",
        () -> P12BinaryWireCodec.encodeS2c(OP_DAMAGE, Map.of("ShowUi", "true")));
    expectIllegalArg(
        "reject i32 field with String",
        () -> P12BinaryWireCodec.encodeS2c(OP_AUTO_MATCHING, Map.of("Result", "123")));
    expectIllegalArg(
        "reject i32 field with Boolean",
        () -> P12BinaryWireCodec.encodeS2c(OP_AUTO_MATCHING, Map.of("Result", Boolean.TRUE)));
    expectIllegalArg(
        "reject u32 field with String",
        () ->
            P12BinaryWireCodec.encodeS2c(
                OP_COMPLETED_QUESTS_BY_PAGE, Map.of("CurrentPage", "1")));
    expectIllegalArg(
        "reject wstring field with Integer",
        () -> P12BinaryWireCodec.encodeS2c(OP_GENERAL_RESULT, Map.of("Result", 0)));
    expectIllegalArg(
        "reject narrow string field with Integer",
        () -> P12BinaryWireCodec.encodeS2c(OP_CHANGE_STATUS, Map.of("Value", 42)));
  }

  private static void verifyNullOverridesDefaultZeroSemantics() {
    Packet autoDefault = P12BinaryWireCodec.encodeS2c(OP_AUTO_MATCHING, null);
    Map<String, Object> autoDec =
        P12BinaryWireCodec.decodeS2c(OP_AUTO_MATCHING, autoDefault.body());
    check(Integer.valueOf(0).equals(autoDec.get("Result")), "null overrides default i32=0");

    Packet damageDefault = P12BinaryWireCodec.encodeS2c(OP_DAMAGE, Map.of());
    Map<String, Object> damageDec = P12BinaryWireCodec.decodeS2c(OP_DAMAGE, damageDefault.body());
    check(Integer.valueOf(0).equals(damageDec.get("CallType")), "empty overrides default i8=0");
    check(Boolean.FALSE.equals(damageDec.get("ShowUi")), "empty overrides default bool=false");

    Packet generalDefault = P12BinaryWireCodec.encodeS2c(OP_GENERAL_RESULT, null);
    Map<String, Object> generalDec =
        P12BinaryWireCodec.decodeS2c(OP_GENERAL_RESULT, generalDefault.body());
    check("".equals(generalDec.get("Result")), "null overrides default wstring=\"\"");
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12 integer/type check failed: " + label);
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
