// 【模块职责】验证 P12ValueFields 固定容器防零宽/溢出放大与宽窄字符串 NUL/长度上限校验。
// 【上游入口与下游输出】main 构造定向畸形载荷与合法双向报文，调用 P12BinaryWireCodec 编解码并输出断言总数。
// 【线程模型与不变量】纯内存无状态回归，不触碰数据库或网络；非法容器或字符串必抛 IllegalArgumentException。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 P12ValueFields 容器或字符串规则后用 java -Xmx256m 运行本类复查。

package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

public final class P12ContainerAndStringHardeningRegression {
  private static final int OP_VERIFY_EVENT_OPTION_RESULT = 0x421A;
  private static final int OP_SET_LICENSES = 0x53F6;
  private static final int OP_GENERAL_RESULT = 0xAD06;
  private static final int OP_CHANGE_STATUS = 0x09DA;
  private static final int OP_SET_NPC_RENDER_INFO_END = 29539;
  private static final int MAX_WIRE_STRING_LENGTH = 65534;
  private static final int MAX_CONTAINER_ELEMENTS = 65535;
  private static int assertions;

  private P12ContainerAndStringHardeningRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12 hardening check failed: " + label);
    }
  }

  private static void expectIllegalArgument(Runnable action, String label) {
    boolean threw = false;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      threw = true;
    }
    check(threw, label);
  }

  private static byte[] buildContainerHeader(String fieldName, int typeTag, long count) {
    return new PacketWriter()
        .u16(OpcodeHash.hash16(fieldName))
        .u16(typeTag)
        .u32(count)
        .toByteArray();
  }

  private static void verifyZeroWidthAndOverflowContainers() {
    byte[] arrayPayload8B =
        buildContainerHeader("Results", P12BinaryWireCodec.ARRAY_TYPE_TAG, MAX_CONTAINER_ELEMENTS);
    check(arrayPayload8B.length == 8, "8-byte array amplification payload");
    expectIllegalArgument(
        () -> P12BinaryWireCodec.decodeFixedArrayS2c(
            OP_VERIFY_EVENT_OPTION_RESULT, arrayPayload8B, 0, false),
        "reject zero-width array amplification payload");

    byte[] emptyArrayHeader =
        buildContainerHeader("Results", P12BinaryWireCodec.ARRAY_TYPE_TAG, 0L);
    expectIllegalArgument(
        () -> P12BinaryWireCodec.decodeFixedArrayS2c(
            OP_VERIFY_EVENT_OPTION_RESULT, emptyArrayHeader, 0, false),
        "reject zero-width array even when count == 0");

    byte[] mapPayload8B =
        buildContainerHeader("Licenses", P12BinaryWireCodec.MAP_TYPE_TAG, MAX_CONTAINER_ELEMENTS);
    check(mapPayload8B.length == 8, "8-byte map amplification payload");
    expectIllegalArgument(
        () -> P12BinaryWireCodec.decodeFixedMapS2c(
            OP_SET_LICENSES, mapPayload8B, 0, 0, false, false),
        "reject zero-width map amplification payload");

    byte[] emptyMapHeader =
        buildContainerHeader("Licenses", P12BinaryWireCodec.MAP_TYPE_TAG, 0L);
    expectIllegalArgument(
        () -> P12BinaryWireCodec.decodeFixedMapS2c(
            OP_SET_LICENSES, emptyMapHeader, 0, 0, false, false),
        "reject zero-width map even when count == 0");

    expectIllegalArgument(
        () -> P12BinaryWireCodec.decodeFixedArrayS2c(
            OP_VERIFY_EVENT_OPTION_RESULT, arrayPayload8B, Integer.MAX_VALUE, true),
        "reject int32 overflow in decodeFixedArrayS2c");

    expectIllegalArgument(
        () -> P12BinaryWireCodec.decodeFixedMapS2c(
            OP_SET_LICENSES, mapPayload8B, Integer.MAX_VALUE, 1, false, false),
        "reject int32 overflow in decodeFixedMapS2c");
  }

  private static void verifyContainerEncodeBounds() {
    List<byte[]> oversizedArray = new ArrayList<>(MAX_CONTAINER_ELEMENTS + 1);
    byte[] item = new byte[4];
    for (int index = 0; index <= MAX_CONTAINER_ELEMENTS; index++) {
      oversizedArray.add(item);
    }
    expectIllegalArgument(
        () -> P12BinaryWireCodec.encodeS2c(
            OP_VERIFY_EVENT_OPTION_RESULT,
            Map.of("Results", P12BinaryWireCodec.ContainerPayload.arrayOf(oversizedArray, 0))),
        "reject array encode count > 65535");

    List<Map.Entry<byte[], byte[]>> oversizedMap = new ArrayList<>(MAX_CONTAINER_ELEMENTS + 1);
    Map.Entry<byte[], byte[]> entry = Map.entry(item, item);
    for (int index = 0; index <= MAX_CONTAINER_ELEMENTS; index++) {
      oversizedMap.add(entry);
    }
    expectIllegalArgument(
        () -> P12BinaryWireCodec.encodeS2c(
            OP_SET_LICENSES,
            Map.of("Licenses", P12BinaryWireCodec.ContainerPayload.mapOf(oversizedMap))),
        "reject map encode count > 65535");
  }

  private static void verifyEmbeddedNulStringDecodeRejection() {
    byte[] embeddedWideBody = new PacketWriter()
        .u16(4)
        .bytes("A\0B".getBytes(StandardCharsets.UTF_16LE))
        .u16(0)
        .u16(1)
        .u16(0)
        .u16(1)
        .u16(0)
        .toByteArray();
    expectIllegalArgument(
        () -> P12BinaryWireCodec.decodeS2c(OP_GENERAL_RESULT, embeddedWideBody),
        "reject wide string with embedded NUL on 0xAD06 decode");

    byte[] embeddedNarrowBody = new PacketWriter()
        .u32(1001L)
        .u32(7L)
        .u16(4)
        .bytes("A\0B".getBytes(StandardCharsets.ISO_8859_1))
        .u8(0)
        .u8(1)
        .toByteArray();
    expectIllegalArgument(
        () -> P12BinaryWireCodec.decodeS2c(OP_CHANGE_STATUS, embeddedNarrowBody),
        "reject narrow string with embedded NUL on 0x09DA decode");
  }

  private static void verifyStringEncodeRejection() {
    String tooLong = "a".repeat(MAX_WIRE_STRING_LENGTH + 1);
    expectIllegalArgument(
        () -> P12BinaryWireCodec.encodeS2c(OP_GENERAL_RESULT, Map.of("ResultType", tooLong)),
        "reject wide string length 65535 on 0xAD06 encode");
    expectIllegalArgument(
        () -> P12BinaryWireCodec.encodeS2c(OP_GENERAL_RESULT, Map.of("Result", "ok\0bad")),
        "reject wide string with embedded NUL on 0xAD06 encode");

    expectIllegalArgument(
        () -> P12BinaryWireCodec.encodeS2c(OP_CHANGE_STATUS, Map.of("Value", tooLong)),
        "reject narrow string length 65535 on 0x09DA encode");
    expectIllegalArgument(
        () -> P12BinaryWireCodec.encodeS2c(OP_CHANGE_STATUS, Map.of("Value", "ok\0bad")),
        "reject narrow string with embedded NUL on 0x09DA encode");
    expectIllegalArgument(
        () -> P12BinaryWireCodec.encodeS2c(OP_CHANGE_STATUS, Map.of("Value", "中文")),
        "reject non-ISO-8859-1 char in narrow string on 0x09DA encode");
  }

  private static void verifyValidContainersAndStringsRoundTrip() {
    byte[] elem1 = new PacketWriter().u64(0x1122334455667788L).toByteArray();
    byte[] elem2 = new PacketWriter().u64(0x8877665544332211L).toByteArray();
    Packet nonEmptyArray = P12BinaryWireCodec.encodeS2c(
        OP_VERIFY_EVENT_OPTION_RESULT,
        Map.of("Results", P12BinaryWireCodec.ContainerPayload.arrayOf(List.of(elem1, elem2), 0x1234)));
    List<byte[]> decodedItems = P12BinaryWireCodec.decodeFixedArrayS2c(
        OP_VERIFY_EVENT_OPTION_RESULT, nonEmptyArray.body(), 8, true);
    check(decodedItems.size() == 2, "valid non-empty array count == 2");
    check(Arrays.equals(decodedItems.get(0), elem1), "valid array item 0 matches");
    check(Arrays.equals(decodedItems.get(1), elem2), "valid array item 1 matches");

    Packet emptyArray = P12BinaryWireCodec.encodeS2c(OP_VERIFY_EVENT_OPTION_RESULT, Map.of());
    List<byte[]> decodedEmptyArray = P12BinaryWireCodec.decodeFixedArrayS2c(
        OP_VERIFY_EVENT_OPTION_RESULT, emptyArray.body(), 8, true);
    check(decodedEmptyArray.isEmpty(), "valid empty array decodes to empty list");

    byte[] k1 = new PacketWriter().u32(11L).toByteArray();
    byte[] v1 = new PacketWriter().u32(22L).toByteArray();
    byte[] k2 = new PacketWriter().u32(33L).toByteArray();
    byte[] v2 = new PacketWriter().u32(44L).toByteArray();
    Packet nonEmptyMap = P12BinaryWireCodec.encodeS2c(
        OP_SET_LICENSES,
        Map.of("Licenses", P12BinaryWireCodec.ContainerPayload.mapOf(
            List.of(Map.entry(k1, v1), Map.entry(k2, v2)))));
    List<Map.Entry<byte[], byte[]>> decodedMap = P12BinaryWireCodec.decodeFixedMapS2c(
        OP_SET_LICENSES, nonEmptyMap.body(), 4, 4);
    check(decodedMap.size() == 2, "valid non-empty map count == 2");
    check(Arrays.equals(decodedMap.get(0).getKey(), k1), "valid map key 0 matches");
    check(Arrays.equals(decodedMap.get(0).getValue(), v1), "valid map value 0 matches");
    check(Arrays.equals(decodedMap.get(1).getKey(), k2), "valid map key 1 matches");
    check(Arrays.equals(decodedMap.get(1).getValue(), v2), "valid map value 1 matches");

    Packet emptyMap = P12BinaryWireCodec.encodeS2c(OP_SET_LICENSES, Map.of());
    List<Map.Entry<byte[], byte[]>> decodedEmptyMap = P12BinaryWireCodec.decodeFixedMapS2c(
        OP_SET_LICENSES, emptyMap.body(), 4, 4);
    check(decodedEmptyMap.isEmpty(), "valid empty map decodes to empty list");

    Packet widePkt = P12BinaryWireCodec.encodeS2c(
        OP_GENERAL_RESULT,
        Map.of("ResultType", "", "Result", "OK_ASCII", "Param", "中文参数_测试"));
    Map<String, Object> wideDecoded = P12BinaryWireCodec.decodeS2c(OP_GENERAL_RESULT, widePkt.body());
    check("".equals(wideDecoded.get("ResultType")), "empty wide string round-trip");
    check("OK_ASCII".equals(wideDecoded.get("Result")), "ASCII wide string round-trip");
    check("中文参数_测试".equals(wideDecoded.get("Param")), "Chinese wide string round-trip");

    Packet narrowEmptyPkt = P12BinaryWireCodec.encodeS2c(
        OP_CHANGE_STATUS,
        Map.of("ActorSerial", 7, "Key", 2, "Value", "", "IsRevive", false));
    Map<String, Object> narrowEmptyDecoded =
        P12BinaryWireCodec.decodeS2c(OP_CHANGE_STATUS, narrowEmptyPkt.body());
    check("".equals(narrowEmptyDecoded.get("Value")), "empty narrow string round-trip");

    String maxLen = "x".repeat(MAX_WIRE_STRING_LENGTH);
    Packet maxWidePkt = P12BinaryWireCodec.encodeS2c(OP_GENERAL_RESULT, Map.of("Result", maxLen));
    Map<String, Object> maxWideDecoded =
        P12BinaryWireCodec.decodeS2c(OP_GENERAL_RESULT, maxWidePkt.body());
    check(maxLen.equals(maxWideDecoded.get("Result")), "max-length 65534 wide string round-trip");

    Packet maxNarrowPkt = P12BinaryWireCodec.encodeS2c(OP_CHANGE_STATUS, Map.of("Value", maxLen));
    Map<String, Object> maxNarrowDecoded =
        P12BinaryWireCodec.decodeS2c(OP_CHANGE_STATUS, maxNarrowPkt.body());
    check(maxLen.equals(maxNarrowDecoded.get("Value")), "max-length 65534 narrow string round-trip");
  }

  private static void verifyNullBodyDecodeRejection() {
    expectIllegalArgument(
        () -> P12ValueFields.decodeFields(0x1234, List.of(), null),
        "reject null body on zero-field decodeFields");
    Map<String, Object> emptyZeroField =
        P12ValueFields.decodeFields(0x1234, List.of(), new byte[0]);
    check(emptyZeroField.isEmpty(), "empty byte[] on zero-field decodeFields returns empty map");

    expectIllegalArgument(
        () -> P12BinaryWireCodec.decodeS2c(OP_SET_NPC_RENDER_INFO_END, null),
        "reject null body on zero-field S2C opcode");
    Map<String, Object> emptyS2c =
        P12BinaryWireCodec.decodeS2c(OP_SET_NPC_RENDER_INFO_END, new byte[0]);
    check(emptyS2c.isEmpty(), "empty byte[] on zero-field S2C opcode returns empty map");

    expectIllegalArgument(
        () -> P12BinaryWireCodec.decodeFixedArrayS2c(OP_VERIFY_EVENT_OPTION_RESULT, null, 8, true),
        "reject null body on decodeFixedArrayS2c");
    expectIllegalArgument(
        () -> P12BinaryWireCodec.decodeFixedMapS2c(OP_SET_LICENSES, null, 4, 4),
        "reject null body on decodeFixedMapS2c 4-arg");
    expectIllegalArgument(
        () -> P12BinaryWireCodec.decodeFixedMapS2c(OP_SET_LICENSES, null, 4, 4, false, false),
        "reject null body on decodeFixedMapS2c 6-arg");
  }

  private static void verifyNullContainerEntryRejection() {
    List<byte[]> arrayWithNull = Arrays.asList((byte[]) null);
    expectIllegalArgument(
        () -> P12BinaryWireCodec.encodeS2c(
            OP_VERIFY_EVENT_OPTION_RESULT,
            Map.of("Results", new P12BinaryWireCodec.ContainerPayload(arrayWithNull, List.of(), 0))),
        "reject null item in writeArrayField");

    byte[] validBytes = new PacketWriter().u32(1L).toByteArray();
    List<Map.Entry<byte[], byte[]>> mapWithNullEntry =
        Arrays.asList((Map.Entry<byte[], byte[]>) null);
    expectIllegalArgument(
        () -> P12BinaryWireCodec.encodeS2c(
            OP_SET_LICENSES,
            Map.of("Licenses", new P12BinaryWireCodec.ContainerPayload(List.of(), mapWithNullEntry, 0))),
        "reject null entry in writeMapField");
    expectIllegalArgument(
        () -> P12BinaryWireCodec.encodeS2c(
            OP_SET_LICENSES,
            Map.of("Licenses", P12BinaryWireCodec.ContainerPayload.mapOf(
                List.of(new AbstractMap.SimpleEntry<>(null, validBytes))))),
        "reject null key in writeMapField");
    expectIllegalArgument(
        () -> P12BinaryWireCodec.encodeS2c(
            OP_SET_LICENSES,
            Map.of("Licenses", P12BinaryWireCodec.ContainerPayload.mapOf(
                List.of(new AbstractMap.SimpleEntry<>(validBytes, null))))),
        "reject null value in writeMapField");

    Packet explicitEmptyArray = P12BinaryWireCodec.encodeS2c(
        OP_VERIFY_EVENT_OPTION_RESULT,
        Map.of("Results", P12BinaryWireCodec.ContainerPayload.arrayOf(List.of(), 0)));
    check(
        P12BinaryWireCodec.decodeFixedArrayS2c(
            OP_VERIFY_EVENT_OPTION_RESULT, explicitEmptyArray.body(), 8, false).isEmpty(),
        "explicit empty ContainerPayload array encodes u32(0L)");

    Packet explicitEmptyMap = P12BinaryWireCodec.encodeS2c(
        OP_SET_LICENSES,
        Map.of("Licenses", P12BinaryWireCodec.ContainerPayload.mapOf(List.of())));
    check(
        P12BinaryWireCodec.decodeFixedMapS2c(OP_SET_LICENSES, explicitEmptyMap.body(), 4, 4).isEmpty(),
        "explicit empty ContainerPayload map encodes u32(0L)");
  }

  public static void main(String[] args) {
    verifyZeroWidthAndOverflowContainers();
    verifyContainerEncodeBounds();
    verifyEmbeddedNulStringDecodeRejection();
    verifyStringEncodeRejection();
    verifyValidContainersAndStringsRoundTrip();
    verifyNullBodyDecodeRejection();
    verifyNullContainerEntryRejection();
    System.out.println("P12ContainerAndStringHardeningRegression OK assertions=" + assertions);
  }
}
