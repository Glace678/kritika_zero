// 【模块职责】在 0x4498 撞码入口按线格式特征无损消歧 UseSoulStone 与 RequestProductList，并向下兼容 0x4496。
// 【上游入口与下游输出】供路由挂载层（受 -Djfzr.l011.soul.enabled 控制）调用；分流至灵魂石 0xD47C 或拍卖行 0x004F。
// 【线程模型与不变量】纯无状态静态方法，线程安全；8 字节 II 载荷与 >=45 字节 IISIIIIISIAB 载荷结构完全互斥。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止放宽数量 [1,20] 与 CRC 校验；变更后运行 L011SoulProtocolWireTest。
package org.jfzr.expansion.l011;

import java.util.Arrays;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

/**
 * Lossless wire-shape disambiguator for colliding C2S opcode {@code 0x4498}:
 *
 * <ul>
 *   <li>{@code CollectionSystem::UseSoulStone} ({@code II}, fixed 8-byte payload, slot >= 0,
 *       count in [1, 20]) -&gt; response {@code 0xD47C}
 *   <li>{@code MarketSystem::RequestProductList} ({@code IISIIIIISIAB}, minimum 45-byte payload)
 *       -&gt; response {@code 0x004F}
 * </ul>
 *
 * <p>Also preserves full backward compatibility for legacy {@code 0x4496} soul stone requests.
 */
public final class L011Opcode0x4498Disambiguator {
  public static final String ENABLED_PROPERTY = "jfzr.l011.soul.enabled";

  public static final int OPCODE_COLLISION = 0x4498;
  public static final int OPCODE_LEGACY_USE_SOUL_STONE = 0x4496;
  public static final int RESPONSE_USE_SOUL_STONE = 0xD47C;
  public static final int RESPONSE_REQUEST_PRODUCT_LIST = 0x004F;

  public static final int USE_SOUL_STONE_PAYLOAD_LEN = 8;
  public static final int MIN_SOUL_STONE_COUNT = 1;
  public static final int MAX_SOUL_STONE_COUNT = 20;
  public static final int MIN_MARKET_REQUEST_PAYLOAD_LEN = 45;
  private static final int MAX_PAYLOAD_LEN = 16384;

  private L011Opcode0x4498Disambiguator() {}

  public enum Target {
    USE_SOUL_STONE,
    MARKET_REQUEST_PRODUCT_LIST
  }

  public record UseSoulStonePayload(int slot, int count) {
    public UseSoulStonePayload {
      if (slot < 0) {
        throw new IllegalArgumentException("UseSoulStone slot must be >= 0: " + slot);
      }
      if (count < MIN_SOUL_STONE_COUNT || count > MAX_SOUL_STONE_COUNT) {
        throw new IllegalArgumentException(
            "UseSoulStone count must be in ["
                + MIN_SOUL_STONE_COUNT
                + ", "
                + MAX_SOUL_STONE_COUNT
                + "]: "
                + count);
      }
    }
  }

  public record Resolution(
      Target target,
      int incomingOpcode,
      int responseOpcode,
      UseSoulStonePayload soulStone,
      Phase9Wire.Request marketRequest) {
    public boolean isUseSoulStone() {
      return target == Target.USE_SOUL_STONE;
    }

    public boolean isMarketRequestProductList() {
      return target == Target.MARKET_REQUEST_PRODUCT_LIST;
    }
  }

  public static boolean isEnabled() {
    String raw = System.getProperty(ENABLED_PROPERTY);
    return raw == null || raw.isBlank() || Boolean.parseBoolean(raw.trim());
  }

  /**
   * Validates the native CRC-16 envelope of {@code packet} and classifies it into either {@code
   * CollectionSystem::UseSoulStone} or {@code MarketSystem::RequestProductList}.
   */
  public static Resolution classify(Packet packet) {
    if (packet == null) {
      throw new IllegalArgumentException("Packet must not be null");
    }
    byte[] payload = NativeRequestEnvelope.payload(packet, 0, MAX_PAYLOAD_LEN);
    return classifyPayload(packet.opcode(), payload);
  }

  /**
   * Classifies a trailer-stripped payload for {@code 0x4498} or legacy {@code 0x4496}.
   */
  public static Resolution classifyPayload(int opcode, byte[] payload) {
    if (payload == null) {
      throw new IllegalArgumentException("Payload must not be null");
    }
    if (opcode == OPCODE_LEGACY_USE_SOUL_STONE) {
      UseSoulStonePayload parsed = parseUseSoulStone(payload);
      return new Resolution(
          Target.USE_SOUL_STONE, opcode, RESPONSE_USE_SOUL_STONE, parsed, null);
    }
    if (opcode != OPCODE_COLLISION) {
      throw new IllegalArgumentException(
          "Unsupported opcode for L011 0x4498 disambiguator: 0x" + Integer.toHexString(opcode));
    }

    if (payload.length == USE_SOUL_STONE_PAYLOAD_LEN) {
      UseSoulStonePayload parsed = parseUseSoulStone(payload);
      return new Resolution(
          Target.USE_SOUL_STONE, opcode, RESPONSE_USE_SOUL_STONE, parsed, null);
    }

    if (payload.length < MIN_MARKET_REQUEST_PAYLOAD_LEN) {
      throw new IllegalArgumentException(
          "0x4498 payload length "
              + payload.length
              + " matches neither UseSoulStone(8) nor RequestProductList(>="
              + MIN_MARKET_REQUEST_PAYLOAD_LEN
              + ")");
    }

    Phase9Wire.Request marketReq = Phase9Wire.parse(OPCODE_COLLISION, payload);
    return new Resolution(
        Target.MARKET_REQUEST_PRODUCT_LIST,
        opcode,
        RESPONSE_REQUEST_PRODUCT_LIST,
        null,
        marketReq);
  }

  /**
   * Normalizes an incoming {@code 0x4498} packet for downstream {@code Phase9GameplayRouter}
   * dispatch without modifying shared router code. When {@link #isEnabled()} is true and {@code
   * packet} is a valid {@code 0x4498} {@code UseSoulStone} request, returns a freshly CRC-framed
   * {@code 0x4496} packet carrying the identical 8-byte {@code II} payload; otherwise returns
   * {@code packet} unchanged.
   */
  public static Packet normalizeForRouter(Packet packet) {
    if (packet == null || !isEnabled() || packet.opcode() != OPCODE_COLLISION) {
      return packet;
    }
    byte[] payload = NativeRequestEnvelope.payload(packet, 0, MAX_PAYLOAD_LEN);
    Resolution resolution = classifyPayload(packet.opcode(), payload);
    if (resolution.isUseSoulStone()) {
      return buildFramedPacket(OPCODE_LEGACY_USE_SOUL_STONE, payload);
    }
    return packet;
  }

  /**
   * Encodes a {@code UseSoulStone(slot, count)} payload as an 8-byte {@code II} buffer.
   */
  public static byte[] encodeUseSoulStonePayload(int slot, int count) {
    UseSoulStonePayload validated = new UseSoulStonePayload(slot, count);
    return new PacketWriter()
        .u32(Integer.toUnsignedLong(validated.slot()))
        .u32(Integer.toUnsignedLong(validated.count()))
        .toByteArray();
  }

  /**
   * Wraps a raw payload with the native 3-byte trailer (1-byte sequence + 2-byte CRC-16) accepted
   * by {@link NativeRequestEnvelope}.
   */
  public static Packet buildFramedPacket(int opcode, byte[] payload) {
    if (payload == null) {
      throw new IllegalArgumentException("Payload must not be null");
    }
    byte[] framed = Arrays.copyOf(payload, payload.length + 3);
    int crc = computeCrc16(opcode, payload, framed.length);
    framed[framed.length - 2] = (byte) (crc >>> 8);
    framed[framed.length - 1] = (byte) crc;
    return new Packet(opcode, framed);
  }

  private static UseSoulStonePayload parseUseSoulStone(byte[] payload) {
    if (payload.length != USE_SOUL_STONE_PAYLOAD_LEN) {
      throw new IllegalArgumentException(
          "UseSoulStone requires exactly "
              + USE_SOUL_STONE_PAYLOAD_LEN
              + " bytes, got "
              + payload.length);
    }
    PacketReader reader = new PacketReader(payload);
    int slot = (int) reader.u32();
    int count = (int) reader.u32();
    return new UseSoulStonePayload(slot, count);
  }

  private static int computeCrc16(int opcode, byte[] payload, int bodyLen) {
    int crc = 0;
    byte[] headerAndBody =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + bodyLen)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode)
            .bytes(payload)
            .u8(0)
            .toByteArray();
    for (byte v : headerAndBody) {
      crc ^= (v & 0xFF) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
    }
    return crc;
  }
}
