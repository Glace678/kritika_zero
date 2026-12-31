/* 【模块职责】验证 L015SafeAppearanceCodec 的 >127B 外观帧补丁、缺键 0 色值兜底与 0xE036 CRC-16 验签边界。
 * 【上游入口与下游输出】独立运行无资产单元测试，覆盖正常路径、边界空值及篡改负例。
 * 【线程模型与不变量】纯内存单线程测试（仅衣柜色表用例使用自动清理的临时目录）；不依赖数据库或网络。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 L015SafeAppearanceCodec 时同步运行本测试，确保零越界与严格验签。
 */

package org.jfzr.expansion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.expansion.l015.L015SafeAppearanceCodec;
import org.jfzr.feature.AppearanceCatalog;
import org.jfzr.protocol.DyePointCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;

public final class L015SafeAppearanceCodecTest {
  private static final String PROP_LEGACY_UPLINKS = "jfzr.test.legacyUplinks";

  private L015SafeAppearanceCodecTest() {}

  public static void main(String[] args) throws Exception {
    verifyPatchAppleItemUidBoundaries();
    verifyPatchStatusFloatBoundaries();
    verifyWardrobeColorsSafeFallback();
    verifyDecodeDyeProductSafeCrc16();
    verifyDecodeDyeProductSafeLegacyUplinksGate();
    System.out.println("l015_safe_appearance_codec: all checks passed");
  }

  private static void verifyPatchAppleItemUidBoundaries() {
    int[] numbers = new int[] {0x1234, 0x5678, 0x9ABC};

    // 140B and 300B unmatched payloads must return null without byte-overflow AIOOBE.
    assertNull(
        L015SafeAppearanceCodec.patchAppleItemUidSafe(new byte[140], numbers),
        "140B unmatched apple payload");
    assertNull(
        L015SafeAppearanceCodec.patchAppleItemUidSafe(new byte[300], numbers),
        "300B unmatched apple payload");

    // Null / short payloads and short numbers array must safely return null.
    assertNull(L015SafeAppearanceCodec.patchAppleItemUidSafe(null, numbers), "null apple payload");
    assertNull(
        L015SafeAppearanceCodec.patchAppleItemUidSafe(new byte[11], numbers),
        "11B short apple payload");
    assertNull(
        L015SafeAppearanceCodec.patchAppleItemUidSafe(new byte[140], new int[] {1, 2}),
        "numbers length < 3");

    // Tag 24720 placed beyond byte 127 (offset 140) must be patched accurately.
    byte[] payload = new byte[180];
    int tagOffset = 140;
    writeU16LE(payload, tagOffset, 24720);
    byte[] snapshot = Arrays.copyOf(payload, payload.length);

    byte[] patched = L015SafeAppearanceCodec.patchAppleItemUidSafe(payload, numbers);
    assertTrue(patched != null, "patched apple payload should not be null");
    assertEquals(0x1234, readU16LE(patched, tagOffset + 4), "patched numbers[0] at offset 144");
    assertEquals(0x5678, readU16LE(patched, tagOffset + 6), "patched numbers[1] at offset 146");
    assertTrue(Arrays.equals(snapshot, payload), "input apple payload must not be mutated");

    // Parity check for <=127B payload against legacy RoleListBuilder.patchAppleItemUid.
    byte[] shortPayload = new byte[64];
    writeU16LE(shortPayload, 20, 24720);
    assertTrue(
        Arrays.equals(
            RoleListBuilder.patchAppleItemUid(shortPayload, numbers),
            L015SafeAppearanceCodec.patchAppleItemUidSafe(shortPayload, numbers)),
        "<=127B apple payload parity with legacy RoleAppearanceFrames");
  }

  private static void verifyPatchStatusFloatBoundaries() {
    // 140B and 300B unmatched payloads must return null without byte-overflow AIOOBE.
    assertNull(
        L015SafeAppearanceCodec.patchStatusFloatSafe(new byte[140], "MoveSpeed", 1.5f),
        "140B unmatched status payload");
    assertNull(
        L015SafeAppearanceCodec.patchStatusFloatSafe(new byte[300], "MoveSpeed", 1.5f),
        "300B unmatched status payload");

    // Null / short inputs must safely return null.
    assertNull(
        L015SafeAppearanceCodec.patchStatusFloatSafe(null, "MoveSpeed", 1.5f),
        "null status payload");
    assertNull(
        L015SafeAppearanceCodec.patchStatusFloatSafe(new byte[140], null, 1.5f), "null status key");
    assertNull(
        L015SafeAppearanceCodec.patchStatusFloatSafe(new byte[7], "MoveSpeed", 1.5f),
        "7B short status payload");

    // Tag 64627 + 52878 placed beyond byte 127 (offset 150) must write IEEE-754 float bits.
    String key = "MoveSpeed";
    byte[] keyBytes = (key + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    int charCount = key.length() + 1;
    int tagOffset = 150;
    byte[] payload = new byte[220];
    writeU16LE(payload, tagOffset, 64627);
    writeU16LE(payload, tagOffset + 2, 52878);
    writeU32LE(payload, tagOffset + 4, 1);
    int entryOffset = tagOffset + 8;
    writeU16LE(payload, entryOffset, charCount);
    System.arraycopy(keyBytes, 0, payload, entryOffset + 2, keyBytes.length);
    int floatOffset = entryOffset + 2 + charCount * 2;
    writeU32LE(payload, floatOffset, Float.floatToIntBits(1.0f));
    byte[] snapshot = Arrays.copyOf(payload, payload.length);

    float expectedAmount = 2.75f;
    byte[] patched =
        L015SafeAppearanceCodec.patchStatusFloatSafe(payload, key, expectedAmount);
    assertTrue(patched != null, "patched status payload should not be null");
    assertEquals(
        Float.floatToIntBits(expectedAmount),
        readU32LE(patched, floatOffset),
        "patched float bits at offset > 127");
    assertTrue(Arrays.equals(snapshot, payload), "input status payload must not be mutated");

    // Parity check for <=127B payload against legacy RoleListBuilder.patchStatusFloat.
    byte[] shortPayload = new byte[80];
    writeU16LE(shortPayload, 20, 64627);
    writeU16LE(shortPayload, 22, 52878);
    writeU32LE(shortPayload, 24, 1);
    writeU16LE(shortPayload, 28, charCount);
    System.arraycopy(keyBytes, 0, shortPayload, 30, keyBytes.length);
    writeU32LE(shortPayload, 30 + charCount * 2, Float.floatToIntBits(1.0f));
    assertTrue(
        Arrays.equals(
            RoleListBuilder.patchStatusFloat(shortPayload, key, expectedAmount),
            L015SafeAppearanceCodec.patchStatusFloatSafe(shortPayload, key, expectedAmount)),
        "<=127B status payload parity with legacy RoleAppearanceFrames");
  }

  private static void verifyWardrobeColorsSafeFallback() throws Exception {
    Path tempRoot = Files.createTempDirectory("l015-catalog-");
    try {
      Path dyeXml = tempRoot.resolve("Common/Database/Item/AvatarDyeColorInfo.xml");
      Files.createDirectories(dyeXml.getParent());
      String xml =
          "<Root><AvatarDyeColorInfo><ColorInfoList>"
              + "<item><key value=\"1\"/><value value=\"(0.25, 0.5, 0.75, 1.0)\"/></item>"
              + "</ColorInfoList></AvatarDyeColorInfo></Root>";
      Files.writeString(dyeXml, xml, StandardCharsets.UTF_8);

      AppearanceCatalog catalogWithoutKey0 = AppearanceCatalog.loadOrFallback(tempRoot);
      assertTrue(!catalogWithoutKey0.hasColor(0), "catalog must not contain key 0");
      assertTrue(catalogWithoutKey0.hasColor(1), "catalog must contain key 1");

      // Dye only channel 1 while channel 0 is undyed and key 0 is absent in catalog.
      List<Map<String, Float>> colors =
          L015SafeAppearanceCodec.wardrobeColorsSafe(catalogWithoutKey0, Map.of(1, 1));
      assertEquals(2, colors.size(), "channel 0..1 color count");
      assertRgba(AppearanceCatalog.DEFAULT_RGBA, colors.get(0), "channel 0 DEFAULT_RGBA fallback");
      assertRgba(List.of(0.25f, 0.5f, 0.75f, 1.0f), colors.get(1), "channel 1 explicit color");

      // Empty / null channels return empty list.
      assertTrue(
          L015SafeAppearanceCodec.wardrobeColorsSafe(catalogWithoutKey0, Map.of()).isEmpty(),
          "empty channels returns empty list");
      assertTrue(
          L015SafeAppearanceCodec.wardrobeColorsSafe(catalogWithoutKey0, null).isEmpty(),
          "null channels returns empty list");

      // Null catalog throws IllegalArgumentException.
      expectIllegalArg(
          "null catalog", () -> L015SafeAppearanceCodec.wardrobeColorsSafe(null, Map.of(1, 1)));
    } finally {
      deleteRecursively(tempRoot);
    }
  }

  private static void verifyDecodeDyeProductSafeCrc16() {
    String previousLegacy = System.getProperty(PROP_LEGACY_UPLINKS);
    try {
      System.clearProperty(PROP_LEGACY_UPLINKS);
      long expectedProduct = 0x10203040L;
      byte[] raw4 = u32Bytes(expectedProduct);
      Packet rawPacket = new Packet(DyePointCodec.REQUEST, raw4);

      // Default mode MUST reject 4-byte trailer-less packets without CRC-16.
      expectIllegalArg(
          "4B raw dye packet rejected by default",
          () -> L015SafeAppearanceCodec.decodeDyeProductSafe(rawPacket));

      // Valid 7-byte packet with genuine CRC-16 trailer is accepted.
      byte[] framed7 = withValidNativeTrailer(DyePointCodec.REQUEST, raw4);
      assertEquals(7, framed7.length, "framed dye packet length");
      Packet validFramed = new Packet(DyePointCodec.REQUEST, framed7);
      assertEqualsLong(
          expectedProduct,
          L015SafeAppearanceCodec.decodeDyeProductSafe(validFramed),
          "valid 7B CRC-16 dye packet");
      assertEqualsLong(
          DyePointCodec.product(framed7),
          L015SafeAppearanceCodec.decodeDyeProductSafe(validFramed),
          "valid 7B parity with DyePointCodec.product");

      // Tampered CRC-16 trailer on 7-byte packet MUST be rejected.
      byte[] tampered7 = Arrays.copyOf(framed7, framed7.length);
      tampered7[tampered7.length - 1] ^= 0x01;
      expectIllegalArg(
          "tampered 7B CRC-16 dye packet",
          () ->
              L015SafeAppearanceCodec.decodeDyeProductSafe(
                  new Packet(DyePointCodec.REQUEST, tampered7)));

      // Zero product ID and invalid lengths (including trailing garbage) MUST be rejected.
      byte[] zero7 = withValidNativeTrailer(DyePointCodec.REQUEST, u32Bytes(0L));
      expectIllegalArg(
          "zero product 7B packet",
          () -> L015SafeAppearanceCodec.decodeDyeProductSafe(new Packet(DyePointCodec.REQUEST, zero7)));
      byte[] trailingGarbage8 = Arrays.copyOf(framed7, 8);
      trailingGarbage8[7] = (byte) 0xFF;
      expectIllegalArg(
          "7B valid packet with trailing garbage byte",
          () ->
              L015SafeAppearanceCodec.decodeDyeProductSafe(
                  new Packet(DyePointCodec.REQUEST, trailingGarbage8)));
      assertInvalidDyePacketLengthsRejected();
    } finally {
      restoreSystemProperty(PROP_LEGACY_UPLINKS, previousLegacy);
    }
  }

  private static void verifyDecodeDyeProductSafeLegacyUplinksGate() {
    String previousLegacy = System.getProperty(PROP_LEGACY_UPLINKS);
    try {
      long expectedProduct = 12345L;
      byte[] raw4 = u32Bytes(expectedProduct);
      Packet rawPacket = new Packet(DyePointCodec.REQUEST, raw4);
      byte[] framed7 = withValidNativeTrailer(DyePointCodec.REQUEST, raw4);

      // Explicit false MUST still reject 4-byte raw packets.
      System.setProperty(PROP_LEGACY_UPLINKS, "false");
      expectIllegalArg(
          "4B raw dye packet rejected when legacyUplinks=false",
          () -> L015SafeAppearanceCodec.decodeDyeProductSafe(rawPacket));

      // Explicit true enables legacy 4-byte test fixture fallback while keeping strict checks.
      System.setProperty(PROP_LEGACY_UPLINKS, "true");
      assertEqualsLong(
          expectedProduct,
          L015SafeAppearanceCodec.decodeDyeProductSafe(rawPacket),
          "valid 4B dye packet accepted when legacyUplinks=true");
      expectIllegalArg(
          "zero product 4B packet rejected even when legacyUplinks=true",
          () ->
              L015SafeAppearanceCodec.decodeDyeProductSafe(
                  new Packet(DyePointCodec.REQUEST, u32Bytes(0L))));
      assertEqualsLong(
          expectedProduct,
          L015SafeAppearanceCodec.decodeDyeProductSafe(new Packet(DyePointCodec.REQUEST, framed7)),
          "valid 7B CRC-16 dye packet still accepted when legacyUplinks=true");

      byte[] tampered7 = Arrays.copyOf(framed7, framed7.length);
      tampered7[tampered7.length - 1] ^= 0x01;
      expectIllegalArg(
          "tampered 7B CRC-16 dye packet rejected even when legacyUplinks=true",
          () ->
              L015SafeAppearanceCodec.decodeDyeProductSafe(
                  new Packet(DyePointCodec.REQUEST, tampered7)));
      assertInvalidDyePacketLengthsRejected();
    } finally {
      restoreSystemProperty(PROP_LEGACY_UPLINKS, previousLegacy);
    }
  }

  private static void assertInvalidDyePacketLengthsRejected() {
    expectIllegalArg("null packet", () -> L015SafeAppearanceCodec.decodeDyeProductSafe(null));
    expectIllegalArg(
        "null body",
        () -> L015SafeAppearanceCodec.decodeDyeProductSafe(new Packet(DyePointCodec.REQUEST, null)));
    expectIllegalArg(
        "0B packet",
        () -> L015SafeAppearanceCodec.decodeDyeProductSafe(new Packet(DyePointCodec.REQUEST, new byte[0])));
    expectIllegalArg(
        "3B packet",
        () -> L015SafeAppearanceCodec.decodeDyeProductSafe(new Packet(DyePointCodec.REQUEST, new byte[3])));
    expectIllegalArg(
        "5B packet",
        () -> L015SafeAppearanceCodec.decodeDyeProductSafe(new Packet(DyePointCodec.REQUEST, new byte[5])));
    expectIllegalArg(
        "6B packet",
        () -> L015SafeAppearanceCodec.decodeDyeProductSafe(new Packet(DyePointCodec.REQUEST, new byte[6])));
    expectIllegalArg(
        "8B packet",
        () -> L015SafeAppearanceCodec.decodeDyeProductSafe(new Packet(DyePointCodec.REQUEST, new byte[8])));
  }

  private static void restoreSystemProperty(String key, String previousValue) {
    if (previousValue == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previousValue);
    }
  }

  private static byte[] u32Bytes(long value) {
    return new byte[] {
      (byte) (value & 0xFF),
      (byte) ((value >>> 8) & 0xFF),
      (byte) ((value >>> 16) & 0xFF),
      (byte) ((value >>> 24) & 0xFF)
    };
  }

  private static byte[] withValidNativeTrailer(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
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

  private static int readU16LE(byte[] payload, int offset) {
    return (payload[offset] & 0xFF) | ((payload[offset + 1] & 0xFF) << 8);
  }

  private static int readU32LE(byte[] payload, int offset) {
    return (payload[offset] & 0xFF)
        | ((payload[offset + 1] & 0xFF) << 8)
        | ((payload[offset + 2] & 0xFF) << 16)
        | ((payload[offset + 3] & 0xFF) << 24);
  }

  private static void writeU16LE(byte[] payload, int offset, int value) {
    payload[offset] = (byte) (value & 0xFF);
    payload[offset + 1] = (byte) ((value >>> 8) & 0xFF);
  }

  private static void writeU32LE(byte[] payload, int offset, int value) {
    payload[offset] = (byte) (value & 0xFF);
    payload[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    payload[offset + 2] = (byte) ((value >>> 16) & 0xFF);
    payload[offset + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  private static void assertRgba(List<Float> expected, Map<String, Float> actual, String label) {
    assertTrue(
        Float.compare(expected.get(0), actual.get("R")) == 0
            && Float.compare(expected.get(1), actual.get("G")) == 0
            && Float.compare(expected.get(2), actual.get("B")) == 0
            && Float.compare(expected.get(3), actual.get("A")) == 0,
        label + ": expected " + expected + ", got " + actual);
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

  private static void assertNull(Object actual, String label) {
    if (actual != null) {
      throw new AssertionError(label + ": expected null, got " + actual);
    }
  }

  private static void assertTrue(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError(label);
    }
  }

  private static void assertEquals(int expected, int actual, String label) {
    if (expected != actual) {
      throw new AssertionError(label + ": expected " + expected + ", got " + actual);
    }
  }

  private static void assertEqualsLong(long expected, long actual, String label) {
    if (expected != actual) {
      throw new AssertionError(label + ": expected " + expected + ", got " + actual);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
