// 【模块职责】只读解析 0x75AA 踏门请求与 0xD753 切区请求的门名和状态。
// 【上游入口与下游输出】WarpGateGuardInterceptor 调用；0xD753 委托 StagePortals.requestedGate，0x75AA 等价复用原有解码规则。
// 【线程模型与不变量】无共享可变状态，仅读取报文副本并限制最大 256 字符且剔除 NUL。
// 【安全修改指南】协议帧格式变化时须与 StageSectorRouter.parseStepInWarpGate 及 StagePortals 保持一致。
package org.jfzr.expansion.l016;

import java.nio.charset.StandardCharsets;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.world.stage.StagePortals;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class WarpGatePacketParser {

  private static final Logger log = LoggerFactory.getLogger(WarpGatePacketParser.class);
  private static final int MAX_WARP_GATE_CHARS = 256;
  private static final int LEGACY_GATE_OFFSET = 15;

  public record StepInRequest(String playerId, boolean stepIn, String gateId) {}

  private WarpGatePacketParser() {}

  public static String parseChangeSectorGate(Packet packet) {
    return StagePortals.requestedGate(packet);
  }

  public static StepInRequest parseStepIn(Packet packet) {
    byte[] body = packet == null || packet.body() == null ? new byte[0] : packet.body();
    if (body.length < 5) {
      return new StepInRequest("", true, "");
    }
    try {
      PacketReader reader = new PacketReader(body);
      String playerId = readPrefixedUtf16(reader);
      if (reader.remaining() >= 3) {
        boolean stepIn = reader.u8() != 0;
        String gateId = readPrefixedUtf16(reader);
        if (!gateId.isBlank() && reader.remaining() <= 3) {
          return new StepInRequest(playerId, stepIn, gateId);
        }
      }
    } catch (RuntimeException ex) {
      log.debug("[l016] 0x75AA strict parse fallback: {}", ex.getMessage());
    }
    return new StepInRequest("", true, readLegacyStepInGate(body));
  }

  private static String readPrefixedUtf16(PacketReader reader) {
    if (reader.remaining() < 2) {
      throw new IllegalArgumentException("Missing utf16 length");
    }
    int chars = reader.u16();
    if (chars < 0 || chars > MAX_WARP_GATE_CHARS || chars * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid utf16 length");
    }
    byte[] raw = reader.bytes(chars * 2);
    return new String(raw, StandardCharsets.UTF_16LE).replace("\u0000", "");
  }

  private static String readLegacyStepInGate(byte[] body) {
    if (body.length < LEGACY_GATE_OFFSET + 2) {
      return "";
    }
    int chars = (body[LEGACY_GATE_OFFSET] & 255) | ((body[LEGACY_GATE_OFFSET + 1] & 255) << 8);
    if (chars <= 0
        || chars > MAX_WARP_GATE_CHARS
        || LEGACY_GATE_OFFSET + 2 + chars * 2 > body.length) {
      return "";
    }
    return new String(body, LEGACY_GATE_OFFSET + 2, chars * 2, StandardCharsets.UTF_16LE)
        .replace("\u0000", "");
  }
}
