// 【模块职责】实时多频道聊天服务，支持世界/城镇/队伍/公会/私聊/喇叭(0xFE79->0x4E4A)与限频敏感词审计。
// 【上游入口与下游输出】游戏路由传入会话、消息或喇叭包；输出经转义的 S2C 回调、0x4E4A 帧与 SQLite 审计记录。
// 【线程模型与不变量】限频桶和敏感词集合受锁保护；发送者身份与频道归属只取自服务端会话与数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿信客户端伪造发信名；改 0xFE79/0x4E4A 字段须核对 wire_v2 与 ChatProtocol.as。

package org.jfzr.economy;

import static org.jfzr.economy.ChatAudience.*;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Scene;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L074_ChatFloodAndLatencyGuard;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Live session-aware chat service supporting GLOBAL, VILLAGE, PARTY, GUILD, WHISPER, and MEGAPHONE.
 * Note: protocol_wire_v2_closed.json has no ChatSystem; only 0xFE79 (UseMegaphone) and 0x4E4A
 * (BroadcastToWorld) exist on the native Apple::Protocol wire. See docs/CHAT_PARTY_AOI_ROUTING.md.
 */
public final class ChatSync {
  private static final Logger log = LoggerFactory.getLogger(ChatSync.class);
  public static final int OP_USE_MEGAPHONE = 0xFE79;
  public static final int OP_BROADCAST_TO_WORLD = 0x4E4A;
  public static final int MAX_RAW_LENGTH = 480;
  public static final int MAX_CODE_POINTS = 120;
  private static final Map<SessionManager, L074_ChatFloodAndLatencyGuard> MEGAPHONE_GUARDS =
      new WeakHashMap<>();
  public enum Channel {
    GLOBAL,
    VILLAGE,
    PARTY,
    GUILD,
    WHISPER,
    MEGAPHONE
  }

  public enum Status {
    OK,
    INVALID_SENDER,
    INVALID_TEXT,
    RATE_LIMITED,
    TARGET_OFFLINE,
    NO_PARTY,
    NO_GUILD,
    ITEM_REJECTED,
    BLOCKED,
    MUTED
  }

  public interface Delivery {
    void send(Session peer, String senderName, String safePlainText);
  }

  @FunctionalInterface
  public interface ChannelDelivery {
    void send(Session peer, Channel channel, String senderName, String safePlainText, String designType);
  }

  @FunctionalInterface
  public interface PartyMemberResolver {
    Set<Integer> memberCharacterIds(int senderCharacterId);
  }

  @FunctionalInterface
  public interface MegaphoneItemVerifier {
    boolean consume(Session sender, int tabCategory, int slotIndex);
  }

  public record ChatRequest(Channel channel, String targetName, String rawText, String designType) {}

  public record MegaphoneRequest(int tabCategory, int slotIndex, String message, String designType) {}

  public record Result(Status status, int delivered, String senderName, String safeText) {}

  public record AuditEntry(
      long id,
      String channel,
      int senderCharId,
      String senderName,
      String targetName,
      String message,
      String designType,
      int delivered,
      long createdAtMs) {}

  public static void setPartyResolver(PartyMemberResolver resolver) {
    ChatAudience.setPartyResolver(resolver);
  }

  public static boolean registerOnlineName(String characterName, Session session) {
    return ChatAudience.onlineNameIndex().register(characterName, session);
  }

  public static boolean renameOnlineName(String oldName, String newName, Session session) {
    return ChatAudience.onlineNameIndex().rename(oldName, newName, session);
  }

  public static boolean unregisterOnlineName(Session session) {
    return ChatAudience.onlineNameIndex().unregister(session);
  }

  public static boolean unregisterOnlineName(String characterName, Session session) {
    return ChatAudience.onlineNameIndex().unregister(characterName, session);
  }

  static ChatAudience.ScopeKey scope(Session peer) {
    return ChatAudience.scope(peer);
  }

  public static void setProfanityTerms(Set<String> terms) {
    ChatMessagePolicy.setProfanityTerms(terms);
  }

  public static String plain(String text) {
    return ChatMessagePolicy.plain(text);
  }

  public static int broadcast(GameContext ctx, Session sender, String raw, Delivery out) {
    Objects.requireNonNull(out);
    Result res =
        sendChat(
            ctx,
            sender,
            new ChatRequest(Channel.VILLAGE, "", raw, ""),
            (peer, ch, name, text, design) -> out.send(peer, name, text));
    return res.delivered();
  }

  public static Result sendChat(
      GameContext ctx, Session sender, ChatRequest request, ChannelDelivery out) {
    Objects.requireNonNull(ctx);
    Objects.requireNonNull(request);
    Objects.requireNonNull(out);
    if (request.channel() == Channel.VILLAGE
        && org.jfzr.feature.zenith.guides.CharacterBuildGuides.matches(request.rawText())) {
      return privateGuide(ctx, sender, request.rawText(), out);
    }
    if (request.channel() == Channel.VILLAGE) {
      Result slashMeta = handleSlashMeta(ctx, sender, request.rawText(), out);
      if (slashMeta != null) {
        return slashMeta;
      }
    }
    return route(ctx, ctx.database(), ctx.sessions(), sender, request, out);
  }

  public static Result sendChat(
      Database db,
      SessionManager sessions,
      Session sender,
      ChatRequest request,
      ChannelDelivery out) {
    Objects.requireNonNull(sessions);
    Objects.requireNonNull(request);
    Objects.requireNonNull(out);
    if (request.channel() == Channel.VILLAGE
        && org.jfzr.feature.zenith.guides.CharacterBuildGuides.matches(request.rawText())) {
      // This low-level router has no registered catalog or selected equipment owner.
      return new Result(Status.INVALID_TEXT, 0, "", "");
    }
    return route(null, db, sessions, sender, request, out);
  }

  private static Result privateGuide(GameContext ctx, Session sender, String raw, ChannelDelivery out) {
    try {
      if (scope(sender) == null) {
        return new Result(Status.INVALID_SENDER, 0, "", "");
      }
      String message;
      try {
        message = plain(raw);
      } catch (IllegalArgumentException invalid) {
        return new Result(Status.INVALID_TEXT, 0, "", "");
      }
      int owner = sender.characterId();
      var character = selectedCharacter(ctx, ctx.database(), sender, owner);
      if (character == null) {
        return new Result(Status.INVALID_SENDER, 0, "", "");
      }
      if (!ChatMessagePolicy.allow(ctx.sessions(), sender.account(), Channel.VILLAGE, System.nanoTime())) {
        return new Result(Status.RATE_LIMITED, 0, "", "");
      }
      boolean queued = ctx.characterGuides().submit(character, sender.equipmentSnapshot(), message,
          lines -> runOnPeer(sender, () -> {
            if (sender.characterId() == owner && scope(sender) != null) {
              for (String line : lines) {
                out.send(sender, Channel.VILLAGE, "GUIDE", plain(line), "");
              }
            }
          }));
      if (!queued) {
        return new Result(Status.RATE_LIMITED, 0, "GUIDE", "");
      }
      return new Result(Status.OK, 1, "GUIDE", "");
    } catch (RuntimeException ex) {
      return failUnexpected("privateGuide", Channel.VILLAGE, sender, ex);
    }
  }

  private static Result handleSlashMeta(
      GameContext ctx, Session sender, String raw, ChannelDelivery out) {
    try {
      if (raw == null || scope(sender) == null) {
        return null;
      }
      String message = raw.strip();
      boolean isPerf = message.equals("/perf") || message.equals("/perf report");
      boolean isRoom = message.equals("/room") || message.startsWith("/room ");
      if (!isPerf && !isRoom) {
        return null;
      }
      if (!ChatMessagePolicy.allow(ctx.sessions(), sender.account(), Channel.VILLAGE, System.nanoTime())) {
        return new Result(Status.RATE_LIMITED, 0, "", "");
      }
      if (isPerf) {
        String text =
            "本会话：收帧 " + sender.receivedFrames()
                + "；收字节 " + sender.receivedBytes()
                + "；发字节 " + sender.sentBytes();
        runOnPeer(sender, () -> out.send(sender, Channel.VILLAGE, "PERF", text, ""));
        return new Result(Status.OK, 1, "SYSTEM", "");
      }
      var view =
          ctx.roomInvites()
              .act(sender.characterId(), message, s -> !ctx.stageInfos().sectors(s).isEmpty(), System.nanoTime());
      runOnPeer(
          sender,
          () -> {
            for (String row : view.chatLines()) {
              out.send(sender, Channel.VILLAGE, "ROOM", plain(row), "");
            }
          });
      return new Result(Status.OK, 1, "SYSTEM", "");
    } catch (RuntimeException ex) {
      return failUnexpected("handleSlashMeta", Channel.VILLAGE, sender, ex);
    }
  }

  public static Result dispatchSlashCommand(
      GameContext ctx, Session sender, String raw, ChannelDelivery out) {
    ChatRequest req = parseSlash(raw);
    if (req == null) {
      return new Result(Status.INVALID_TEXT, 0, "", "");
    }
    return sendChat(ctx, sender, req, out);
  }

  public static ChatRequest parseSlash(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String text = raw.strip();
    if (!text.startsWith("/")) {
      return new ChatRequest(Channel.VILLAGE, "", text, "");
    }
    String[] parts = text.split("\\s+", 2);
    String cmd = parts[0].toLowerCase(Locale.ROOT);
    String rest = parts.length > 1 ? parts[1] : "";
    return switch (cmd) {
      case "/s" -> new ChatRequest(Channel.VILLAGE, "", rest, "");
      case "/p" -> new ChatRequest(Channel.PARTY, "", rest, "");
      case "/g" -> new ChatRequest(Channel.GUILD, "", rest, "");
      case "/all" -> new ChatRequest(Channel.GLOBAL, "", rest, "");
      case "/gp" -> null;
      case "/w" -> parseWhisper(rest);
      default -> new ChatRequest(Channel.VILLAGE, "", text, "");
    };
  }

  private static ChatRequest parseWhisper(String rest) {
    String[] args = rest.strip().split("\\s+", 2);
    if (args.length < 2 || args[0].isBlank() || args[1].isBlank()) {
      return null;
    }
    return new ChatRequest(Channel.WHISPER, args[0], args[1], "");
  }

  private static Result route(
      GameContext ctx,
      Database db,
      SessionManager sessions,
      Session sender,
      ChatRequest req,
      ChannelDelivery out) {
    try {
      if (req.channel() == Channel.MEGAPHONE) {
        return new Result(Status.ITEM_REJECTED, 0, "", "");
      }
      ScopeKey expected = scope(sender);
      if (expected == null) {
        return new Result(Status.INVALID_SENDER, 0, "", "");
      }
      String rawText = req.rawText();
      int rawLength = rawText == null ? 0 : rawText.length();
      String message;
      try {
        message = plain(rawText);
        ChatMessagePolicy.plainDesignType(req.designType());
      } catch (IllegalArgumentException badText) {
        if (rawLength > MAX_RAW_LENGTH) {
          observeProtocolMessage(db, sender, rawLength);
        }
        return new Result(Status.INVALID_TEXT, 0, "", "");
      }
      int owner = sender.characterId();
      String senderName = resolveSenderName(ctx, db, sender, owner);
      if (senderName == null) {
        return new Result(Status.INVALID_SENDER, 0, "", message);
      }
      if (isAccountSilenced(db, owner)) {
        return new Result(Status.MUTED, 0, senderName, "");
      }
      observeProtocolMessage(db, sender, rawLength);
      // Chat is allowed in all scenes (Scene.ANY checks length/rate only; scene-restricted routes check PHASE in GameHandler).
      org.jfzr.fairplay.EconomyAndProtocolValidator.Scene scene =
          (!sender.villageEntry() && sender.stageRoom() != null)
              ? org.jfzr.fairplay.EconomyAndProtocolValidator.Scene.STAGE
              : org.jfzr.fairplay.EconomyAndProtocolValidator.Scene.TOWN;
      org.jfzr.fairplay.FairPlayReportBridge.checkProtocolMessage(
          db,
          sender,
          scene,
          org.jfzr.fairplay.EconomyAndProtocolValidator.Scene.ANY,
          message.length(),
          MAX_RAW_LENGTH);
      if (!ChatMessagePolicy.allow(sessions, rateAccount(sender, owner), req.channel(), System.nanoTime())) {
        return new Result(Status.RATE_LIMITED, 0, "", message);
      }
      return dispatchToAudience(
          db, sessions, sender, expected, owner, senderName, req, message, "", out);
    } catch (RuntimeException ex) {
      return failUnexpected("route", req.channel(), sender, ex);
    }
  }

  private static void observeProtocolMessage(Database db, Session sender, int rawLength) {
    Scene scene = sender.stageRoom() != null ? Scene.STAGE : Scene.TOWN;
    FairPlayReportBridge.checkProtocolMessage(
        db, sender, scene, Scene.ANY, rawLength, MAX_RAW_LENGTH);
  }

  public static MegaphoneRequest decodeUseMegaphone(byte[] body) {
    PacketReader r = new PacketReader(body);
    if (r.remaining() < 10) {
      throw new IllegalArgumentException("Truncated UseMegaphone (0xFE79) payload");
    }
    int tab = (int) r.u32();
    int slot = (short) r.u16();
    String msg = readWString(r);
    String design = r.remaining() >= 2 ? readWString(r) : "";
    return new MegaphoneRequest(tab, slot, msg, design);
  }

  public static Packet encodeUseMegaphone(int tab, int slot, String message, String designType) {
    PacketWriter w = new PacketWriter();
    w.u32(tab);
    w.u16(slot & 0xFFFF);
    writeWString(w, message == null ? "" : message);
    writeWString(w, designType == null ? "" : designType);
    return new Packet(OP_USE_MEGAPHONE, w.toByteArray());
  }

  public static Packet encodeBroadcastToWorld(
      String channelName, String playerId, String message, String premiumType, int vipStepType) {
    PacketWriter w = new PacketWriter();
    writeWString(w, channelName == null ? "" : channelName);
    writeWString(w, playerId == null ? "" : playerId);
    writeWString(w, message == null ? "" : message);
    writeWString(w, premiumType == null ? "" : premiumType);
    w.u32(vipStepType);
    return new Packet(OP_BROADCAST_TO_WORLD, w.toByteArray());
  }

  public static Result handleUseMegaphone(
      GameContext ctx, Session sender, Packet packet, MegaphoneItemVerifier verifier) {
    Objects.requireNonNull(ctx);
    return handleUseMegaphone(
        ctx, ctx.database(), ctx.sessions(), sender, packet, verifier, ctx::sendPacket);
  }

  public static Result handleUseMegaphone(
      Database db,
      SessionManager sessions,
      Session sender,
      Packet packet,
      MegaphoneItemVerifier verifier,
      java.util.function.BiConsumer<Session, Packet> packetSink) {
    return handleUseMegaphone(null, db, sessions, sender, packet, verifier, packetSink);
  }

  private static Result handleUseMegaphone(
      GameContext ctx,
      Database db,
      SessionManager sessions,
      Session sender,
      Packet packet,
      MegaphoneItemVerifier verifier,
      java.util.function.BiConsumer<Session, Packet> packetSink) {
    Objects.requireNonNull(sessions);
    Objects.requireNonNull(packetSink);
    ScopeKey expected;
    MegaphoneRequest req;
    String message;
    String sanitizedDesign;
    int owner;
    String senderName;
    String accountKey;
    long reserveStamp;
    try {
      expected = scope(sender);
      if (packet == null || packet.opcode() != OP_USE_MEGAPHONE || expected == null) {
        return new Result(Status.INVALID_SENDER, 0, "", "");
      }
      owner = sender.characterId();
      accountKey = rateAccount(sender, owner);
      L074_ChatFloodAndLatencyGuard guard = megaphoneGuard(sessions);
      long nowMs = System.currentTimeMillis();
      Status preCheck =
          guard.checkMegaphoneRawBoundsAndThrottle(
              accountKey,
              L074_ChatFloodAndLatencyGuard.peekMegaphoneMessageWCharCount(packet.body()),
              nowMs);
      if (preCheck != Status.OK) {
        return new Result(preCheck, 0, "", "");
      }
      try {
        req = decodeUseMegaphone(packet.body());
        message = plain(req.message());
        sanitizedDesign = ChatMessagePolicy.plainDesignType(req.designType());
      } catch (IllegalArgumentException badInput) {
        guard.recordMegaphoneReject(accountKey, nowMs);
        return new Result(Status.INVALID_TEXT, 0, "", "");
      }
      senderName = resolveSenderName(ctx, db, sender, owner);
      if (senderName == null) {
        return new Result(Status.INVALID_SENDER, 0, "", message);
      }
      if (isAccountSilenced(db, owner)) {
        return new Result(Status.MUTED, 0, senderName, "");
      }
      reserveStamp = System.nanoTime();
      if (!ChatMessagePolicy.tryReserveMegaphone(sessions, accountKey, reserveStamp)) {
        return new Result(Status.RATE_LIMITED, 0, "", message);
      }
    } catch (RuntimeException ex) {
      return failUnexpected("handleUseMegaphone", Channel.MEGAPHONE, sender, ex);
    }
    return consumeAndBroadcastMegaphone(
        db, sessions, sender, expected, owner, senderName, req, message, sanitizedDesign,
        accountKey, reserveStamp, verifier, packetSink);
  }

  private static Result consumeAndBroadcastMegaphone(
      Database db, SessionManager sessions, Session sender, ScopeKey expected, int owner,
      String senderName, MegaphoneRequest req, String message, String sanitizedDesign,
      String accountKey, long reserveStamp, MegaphoneItemVerifier verifier,
      java.util.function.BiConsumer<Session, Packet> packetSink) {
    boolean consumed = false;
    try {
      consumed = verifier != null && verifier.consume(sender, req.tabCategory(), req.slotIndex());
    } finally {
      if (!consumed) {
        ChatMessagePolicy.releaseMegaphoneReject(
            sessions, accountKey, reserveStamp, System.nanoTime());
      }
    }
    if (!consumed) {
      return new Result(Status.ITEM_REJECTED, 0, "", "");
    }
    try {
      ChatRequest chat = new ChatRequest(Channel.MEGAPHONE, "", req.message(), sanitizedDesign);
      Packet broadcastPacket =
          encodeBroadcastToWorld("WORLD", senderName, message, sanitizedDesign, 0);
      return dispatchToAudience(
          db, sessions, sender, expected, owner, senderName, chat, message, sanitizedDesign,
          (peer, ch, name, text, design) -> packetSink.accept(peer, broadcastPacket));
    } catch (RuntimeException ex) {
      return failUnexpected("handleUseMegaphone", Channel.MEGAPHONE, sender, ex);
    }
  }

  private static Result failUnexpected(
      String operation, Channel channel, Session sender, RuntimeException ex) {
    int charId = sender == null ? -1 : sender.characterId();
    log.warn(
        "[Chat] Unexpected runtime error in {} (channel={}, characterId={}, errorType={}): {}",
        operation, channel, charId, ex.getClass().getSimpleName(), ex.getMessage());
    return new Result(Status.INVALID_SENDER, 0, "", "");
  }

  private static String readWString(PacketReader r) {
    int count = r.u16();
    if (count == 0 || count > MAX_RAW_LENGTH + 1 || r.remaining() < count * 2) {
      throw new IllegalArgumentException("Invalid UTF-16LE wstring length");
    }
    byte[] raw = r.bytes(count * 2);
    if (raw[raw.length - 2] != 0 || raw[raw.length - 1] != 0) {
      throw new IllegalArgumentException("Unterminated UTF-16LE wstring");
    }
    try {
      String decoded =
          StandardCharsets.UTF_16LE
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(raw, 0, raw.length - 2))
              .toString();
      if (decoded.indexOf('\0') >= 0) {
        throw new IllegalArgumentException("Embedded NUL in UTF-16LE wstring");
      }
      return decoded;
    } catch (CharacterCodingException ex) {
      throw new IllegalArgumentException("Malformed UTF-16LE wstring", ex);
    }
  }

  private static void writeWString(PacketWriter w, String text) {
    String safe = text == null ? "" : text;
    w.u16(safe.length() + 1);
    w.bytes(safe.getBytes(StandardCharsets.UTF_16LE));
    w.u16(0);
  }

  public static void ensureSchema(Database db) {
    ChatHistory.ensureSchema(db);
  }

  public static List<AuditEntry> recentHistory(Database db, Channel channel, int limit) {
    return ChatHistory.recentHistory(db, channel, limit);
  }

  private ChatSync() {}

  private static L074_ChatFloodAndLatencyGuard megaphoneGuard(SessionManager sessions) {
    synchronized (MEGAPHONE_GUARDS) {
      return MEGAPHONE_GUARDS.computeIfAbsent(sessions, k -> new L074_ChatFloodAndLatencyGuard());
    }
  }

  private static String rateAccount(Session sender, int owner) {
    String acc = sender == null ? null : sender.account();
    return (acc == null || acc.isBlank()) ? ("role:" + owner) : acc;
  }
}
