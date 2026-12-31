/* 【模块职责】提供 0x2DBC 与 0x4E4A 的协议来源隔离编解码器，强制区分玩家通道与系统/GM 通道。
 * 【上游入口与下游输出】上游由 GmCommunityOperations、ChatSync、P12ProgressionMiscService 接线调用；下游委托 P12BinaryWireCodec 与 BroadcastTextSanitizer。
 * 【线程模型与不变量】无状态静态编解码方法，线程安全；玩家路径固定 Type=1/ChannelName=WORLD，系统路径固定 Type=2/ChannelName=SYSTEM_NOTICE。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动后执行 python3 server-source/build.py 并运行 org.jfzr.expansion.L019BroadcastSanitizerTest。
 */
package org.jfzr.expansion.l019;

import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.economy.ChatSync;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;

/**
 * Origin-isolated S2C wire codec for {@code 0x2DBC} ({@code AnnonceSystem::WorldNoticeByUser}) and
 * {@code 0x4E4A} ({@code InventorySystem::BroadcastToWorld}).
 */
public final class L019S2cFrameCodec {
  public static final int OP_ANNONCE_WORLD_NOTICE =
      P12ProgressionMiscService.S2C_ANNONCE_WORLD_NOTICE;
  public static final int OP_BROADCAST_TO_WORLD = ChatSync.OP_BROADCAST_TO_WORLD;
  public static final String PLAYER_CHANNEL_NAME = "WORLD";
  public static final String SYSTEM_CHANNEL_NAME = "SYSTEM_NOTICE";
  public static final int MAX_PREMIUM_TYPE_CODE_POINTS = 32;

  public enum AnnonceNoticeType {
    PLAYER_EVENT(1),
    SYSTEM_GM_NOTICE(2);

    private final int wireCode;

    AnnonceNoticeType(int wireCode) {
      this.wireCode = wireCode;
    }

    public int wireCode() {
      return wireCode;
    }

    public static AnnonceNoticeType fromWireCode(int code) {
      if (code == PLAYER_EVENT.wireCode) {
        return PLAYER_EVENT;
      }
      if (code == SYSTEM_GM_NOTICE.wireCode) {
        return SYSTEM_GM_NOTICE;
      }
      throw new IllegalArgumentException("Unsupported 0x2DBC AnnonceNoticeType wire code: " + code);
    }
  }

  public enum WorldBroadcastOrigin {
    PLAYER_WORLD(PLAYER_CHANNEL_NAME),
    SYSTEM_NOTICE(SYSTEM_CHANNEL_NAME);

    private final String channelName;

    WorldBroadcastOrigin(String channelName) {
      this.channelName = channelName;
    }

    public String channelName() {
      return channelName;
    }

    public static WorldBroadcastOrigin fromChannelName(String channelName) {
      if (PLAYER_CHANNEL_NAME.equals(channelName)) {
        return PLAYER_WORLD;
      }
      if (SYSTEM_CHANNEL_NAME.equals(channelName)) {
        return SYSTEM_NOTICE;
      }
      throw new IllegalArgumentException("Unsupported 0x4E4A ChannelName: " + channelName);
    }
  }

  public record AnnonceWorldNoticeFrame(
      AnnonceNoticeType type,
      String playerId,
      long level,
      String targetItemName,
      long linkItemRdbSerial,
      long gold) {}

  public record BroadcastToWorldFrame(
      WorldBroadcastOrigin origin,
      String channelName,
      String playerId,
      String message,
      String premiumType,
      int senderVipStepType) {}

  private L019S2cFrameCodec() {}

  public static Packet encodePlayerEventAnnoncePush(
      String rawPlayerName, int characterId, int level, String rawTargetItemName) {
    String safePlayerId = BroadcastTextSanitizer.sanitizeSenderName(rawPlayerName, characterId);
    String safeItemName =
        BroadcastTextSanitizer.sanitizeSystemNotice(
            rawTargetItemName, BroadcastTextSanitizer.DEFAULT_PLAYER_MAX_CODE_POINTS);
    return encodeAnnonceFields(
        AnnonceNoticeType.PLAYER_EVENT, safePlayerId, Math.max(1, level), safeItemName);
  }

  public static Packet encodeSystemAnnoncePush(String rawActor, String rawMessage) {
    String safeActor = BroadcastTextSanitizer.sanitizeSystemLabel(rawActor);
    String safeMessage =
        BroadcastTextSanitizer.sanitizeSystemNotice(
            rawMessage, BroadcastTextSanitizer.DEFAULT_SYSTEM_MAX_CODE_POINTS);
    return encodeAnnonceFields(AnnonceNoticeType.SYSTEM_GM_NOTICE, safeActor, 1, safeMessage);
  }

  public static Packet encodeAnnoncePush(
      AnnonceNoticeType type,
      String rawActorOrPlayer,
      int characterId,
      int level,
      String rawContent) {
    if (type == null) {
      throw new IllegalArgumentException("AnnonceNoticeType must not be null");
    }
    if (type == AnnonceNoticeType.SYSTEM_GM_NOTICE) {
      return encodeSystemAnnoncePush(rawActorOrPlayer, rawContent);
    }
    return encodePlayerEventAnnoncePush(rawActorOrPlayer, characterId, level, rawContent);
  }

  public static AnnonceWorldNoticeFrame decodeAnnoncePush(Packet packet) {
    if (packet == null || packet.opcode() != OP_ANNONCE_WORLD_NOTICE) {
      throw new IllegalArgumentException("Expected 0x2DBC AnnonceSystem::WorldNoticeByUser packet");
    }
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(OP_ANNONCE_WORLD_NOTICE, packet.body());
    int rawType = asInt(decoded.get("Type"));
    AnnonceNoticeType type = AnnonceNoticeType.fromWireCode(rawType);
    String playerId = asString(decoded.get("PlayerID"));
    long level = asLong(decoded.get("Level"));
    String targetItemName = asString(decoded.get("TargetItemName"));
    long linkItemSerial = asLong(decoded.get("LinkItemRdbSerial"));
    long gold = asLong(decoded.get("Gold"));
    return new AnnonceWorldNoticeFrame(
        type, playerId, level, targetItemName, linkItemSerial, gold);
  }

  public static Packet encodePlayerBroadcastToWorld(
      String rawSenderName,
      int characterId,
      String rawMessage,
      String premiumType,
      int vipStepType) {
    String safeSender = BroadcastTextSanitizer.sanitizeSenderName(rawSenderName, characterId);
    String safeMessage =
        BroadcastTextSanitizer.sanitizePlayerBody(
            rawMessage, BroadcastTextSanitizer.DEFAULT_PLAYER_MAX_CODE_POINTS);
    String safePremiumType = sanitizePremiumType(premiumType);
    return encodeBroadcastToWorldFields(
        WorldBroadcastOrigin.PLAYER_WORLD, safeSender, safeMessage, safePremiumType, vipStepType);
  }

  public static Packet encodeSystemBroadcastToWorld(String systemLabel, String rawMessage) {
    String safeLabel = BroadcastTextSanitizer.sanitizeSystemLabel(systemLabel);
    String safeMessage =
        BroadcastTextSanitizer.sanitizeSystemNotice(
            rawMessage, BroadcastTextSanitizer.DEFAULT_SYSTEM_MAX_CODE_POINTS);
    return encodeBroadcastToWorldFields(
        WorldBroadcastOrigin.SYSTEM_NOTICE, safeLabel, safeMessage, "", 0);
  }

  public static BroadcastToWorldFrame decodeBroadcastToWorld(Packet packet) {
    if (packet == null || packet.opcode() != OP_BROADCAST_TO_WORLD) {
      throw new IllegalArgumentException("Expected 0x4E4A InventorySystem::BroadcastToWorld packet");
    }
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(OP_BROADCAST_TO_WORLD, packet.body());
    String channelName = asString(decoded.get("ChannelName"));
    WorldBroadcastOrigin origin = WorldBroadcastOrigin.fromChannelName(channelName);
    String playerId = asString(decoded.get("PlayerId"));
    String message = asString(decoded.get("Message"));
    String premiumType = asString(decoded.get("PremiumType"));
    int vipStepType = asInt(decoded.get("SenderVipStepType"));
    return new BroadcastToWorldFrame(
        origin, channelName, playerId, message, premiumType, vipStepType);
  }

  private static Packet encodeAnnonceFields(
      AnnonceNoticeType type, String playerId, int level, String targetItemName) {
    LinkedHashMap<String, Object> values = new LinkedHashMap<>();
    values.put("Type", type.wireCode());
    values.put("PlayerID", playerId);
    values.put("Level", (long) Math.max(1, level));
    values.put("TargetItemName", targetItemName);
    values.put("Result", 0);
    values.put("LinkItemRdbSerial", 0L);
    values.put("Gold", 0L);
    return P12BinaryWireCodec.encodeS2c(OP_ANNONCE_WORLD_NOTICE, values);
  }

  private static Packet encodeBroadcastToWorldFields(
      WorldBroadcastOrigin origin,
      String playerId,
      String message,
      String premiumType,
      int vipStepType) {
    LinkedHashMap<String, Object> values = new LinkedHashMap<>();
    values.put("ChannelName", origin.channelName());
    values.put("PlayerId", playerId);
    values.put("Message", message);
    values.put("PremiumType", premiumType);
    values.put("SenderVipStepType", vipStepType);
    return P12BinaryWireCodec.encodeS2c(OP_BROADCAST_TO_WORLD, values);
  }

  private static String sanitizePremiumType(String premiumType) {
    if (premiumType == null || premiumType.isEmpty()) {
      return "";
    }
    if (BroadcastTextSanitizer.hasDisallowedCodePoint(premiumType)) {
      throw new IllegalArgumentException("PremiumType contains disallowed control/format chars");
    }
    String stripped = premiumType.strip();
    if (stripped.codePointCount(0, stripped.length()) > MAX_PREMIUM_TYPE_CODE_POINTS) {
      throw new IllegalArgumentException("PremiumType exceeds max length");
    }
    return BroadcastTextSanitizer.escapeRichText(stripped);
  }

  private static int asInt(Object value) {
    if (value instanceof Number number) {
      return number.intValue();
    }
    throw new IllegalArgumentException("Expected numeric wire field, got: " + value);
  }

  private static long asLong(Object value) {
    if (value instanceof Number number) {
      return number.longValue();
    }
    throw new IllegalArgumentException("Expected numeric wire field, got: " + value);
  }

  private static String asString(Object value) {
    return value == null ? "" : value.toString();
  }
}
