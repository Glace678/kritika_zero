/* 【模块职责】提供无状态的安全外观帧补丁、衣柜通道色值兜底与 0xE036 染色购买 CRC-16 验签解码包装。
 * 【上游入口与下游输出】供 RoleAppearanceFrames、RoleWardrobeView 与 DyePointService 委托调用；复用 AppearanceCatalog 与 NativeRequestEnvelope。
 * 【线程模型与不变量】纯无状态静态方法，输入字节数组仅返回副本而不原地修改；100% 保持原版小端二进制协议布局不变。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更偏移扫描、色值回退或 0xE036 验签规则后，必须运行 org.jfzr.expansion.L015SafeAppearanceCodecTest。
 */

package org.jfzr.expansion.l015;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.feature.AppearanceCatalog;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

/**
 * Stateless safe appearance frame patcher, wardrobe color resolver, and 0xE036 CRC-16 decoder.
 */
public final class L015SafeAppearanceCodec {
  private static final int APPLE_ITEM_TAG = 24720;
  private static final int STATUS_BUNDLE_TAG_LO = 64627;
  private static final int STATUS_BUNDLE_TAG_HI = 52878;
  private static final int DYE_PRODUCT_RAW_LEN = 4;
  private static final String PROP_LEGACY_UPLINKS = "jfzr.test.legacyUplinks";

  private L015SafeAppearanceCodec() {}

  /**
   * Patches the apple item UID fields using an {@code int} offset counter to avoid signed
   * {@code byte} overflow on payloads longer than 127 bytes.
   */
  public static byte[] patchAppleItemUidSafe(byte[] inputPayload, int[] numbers) {
    if (inputPayload == null || numbers == null || numbers.length < 3 || inputPayload.length < 12) {
      return null;
    }
    byte[] currentPayload = Arrays.copyOf(inputPayload, inputPayload.length);
    for (int offset = 0; offset + 12 <= currentPayload.length; offset += 2) {
      if (readU16LE(currentPayload, offset) == APPLE_ITEM_TAG) {
        writeU16LE(currentPayload, offset + 4, numbers[0]);
        writeU16LE(currentPayload, offset + 6, numbers[1]);
        return currentPayload;
      }
    }
    return null;
  }

  /**
   * Patches a status float entry in a status bundle using an {@code int} offset counter to avoid
   * signed {@code byte} overflow on payloads longer than 127 bytes.
   */
  public static byte[] patchStatusFloatSafe(byte[] inputPayload, String key, float amount) {
    if (inputPayload == null || key == null || inputPayload.length < 8) {
      return null;
    }
    byte[] currentPayload = Arrays.copyOf(inputPayload, inputPayload.length);
    for (int offset = 0; offset + 8 <= currentPayload.length; offset += 2) {
      if (readU16LE(currentPayload, offset) != STATUS_BUNDLE_TAG_LO) {
        continue;
      }
      if (readU16LE(currentPayload, offset + 2) == STATUS_BUNDLE_TAG_HI
          && patchStatusFloatBundle(currentPayload, offset, key, amount)) {
        return currentPayload;
      }
    }
    return null;
  }

  /**
   * Resolves wardrobe channel RGBA colors from channel {@code 0..max}, delegating to
   * {@link AppearanceCatalog#resolveColor(int)} so missing base key {@code 0} falls back to
   * {@link AppearanceCatalog#DEFAULT_RGBA} instead of throwing {@link IllegalStateException}.
   */
  public static List<Map<String, Float>> wardrobeColorsSafe(
      AppearanceCatalog catalog, Map<Integer, Integer> channels) {
    if (catalog == null) {
      throw new IllegalArgumentException("Appearance catalog is required");
    }
    if (channels == null || channels.isEmpty()) {
      return List.of();
    }
    int max =
        channels.keySet().stream()
            .filter(Objects::nonNull)
            .mapToInt(Integer::intValue)
            .max()
            .orElse(-1);
    if (max < 0) {
      return List.of();
    }
    var colors = new ArrayList<Map<String, Float>>(max + 1);
    for (int channel = 0; channel <= max; channel++) {
      Integer colorId = channels.getOrDefault(channel, 0);
      List<Float> rgba = catalog.resolveColor(colorId == null ? 0 : colorId);
      if (rgba == null || rgba.size() < 4) {
        rgba = AppearanceCatalog.DEFAULT_RGBA;
      }
      colors.add(
          Map.of("R", rgba.get(0), "G", rgba.get(1), "B", rgba.get(2), "A", rgba.get(3)));
    }
    return colors;
  }

  /**
   * Decodes a 0xE036 dye product purchase packet.
   *
   * <p>By default, requests are validated via {@link NativeRequestEnvelope#payload(Packet, int, int)}
   * to enforce the 3-byte {@code [seq][crc16]} trailer (7 bytes total), rejecting 4-byte raw
   * packets without CRC-16 trailers. 4-byte trailer-less legacy test packets are only accepted when
   * {@code -Djfzr.test.legacyUplinks=true} is explicitly set. Invalid lengths, mismatched CRC-16
   * trailers, or product ID {@code 0} throw {@link IllegalArgumentException}.
   */
  public static long decodeDyeProductSafe(Packet packet) {
    if (packet == null || packet.body() == null) {
      throw new IllegalArgumentException("Missing dye purchase packet");
    }
    byte[] body = packet.body();
    byte[] payload;
    if (body.length == DYE_PRODUCT_RAW_LEN && Boolean.getBoolean(PROP_LEGACY_UPLINKS)) {
      payload = body;
    } else {
      payload = NativeRequestEnvelope.payload(packet, DYE_PRODUCT_RAW_LEN, DYE_PRODUCT_RAW_LEN);
    }
    long productId = new PacketReader(payload).u32();
    if (productId == 0L) {
      throw new IllegalArgumentException("Missing dye product");
    }
    return productId;
  }

  private static boolean patchStatusFloatBundle(
      byte[] currentPayload, int offset, String key, float amount) {
    int count = readU32LE(currentPayload, offset + 4);
    int index = offset + 8;
    for (int i = 0; i < count && index + 4 <= currentPayload.length; i++) {
      int charCount = readU16LE(currentPayload, index);
      if (charCount < 1 || charCount > 64) {
        break;
      }
      int strStart = index + 2;
      int valOffset = strStart + charCount * 2;
      if (valOffset + 4 > currentPayload.length) {
        break;
      }
      String text =
          new String(currentPayload, strStart, charCount * 2 - 2, StandardCharsets.UTF_16LE);
      if (key.equals(text)) {
        writeU32LE(currentPayload, valOffset, Float.floatToIntBits(amount));
        return true;
      }
      index = valOffset + 4;
    }
    return false;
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
}
