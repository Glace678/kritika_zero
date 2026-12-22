// 【模块职责】实时多频道聊天服务，支持世界/城镇/队伍/公会/私聊/喇叭(0xFE79->0x4E4A)与限频敏感词审计。
// 【上游入口与下游输出】游戏路由传入会话、消息或喇叭包；输出经转义的 S2C 回调、0x4E4A 帧与 SQLite 审计记录。
// 【线程模型与不变量】限频桶和敏感词集合受锁保护；发送者身份与频道归属只取自服务端会话与数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿信客户端伪造发信名；改 0xFE79/0x4E4A 字段须核对 wire_v2 与 ChatProtocol.as。

package org.jfzr.economy;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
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
  private static final int MAX_BUCKETS = 512;
  private static final long NORMAL_WINDOW = Duration.ofSeconds(5).toNanos();
  private static final long MEGAPHONE_WINDOW = Duration.ofSeconds(10).toNanos();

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
    ITEM_REJECTED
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

  private record ScopeKey(boolean town, String area, Object room) {}

  private record BucketKey(int characterId, Channel channel) {}

  private static final Map<Object, Map<BucketKey, ArrayDeque<Long>>> BUCKETS =
      new WeakHashMap<>();
  private static final Set<String> PROFANITY = ConcurrentHashMap.newKeySet();
  private static volatile PartyMemberResolver partyResolver;
  private static final Set<Database> INITIALIZED_DBS =
      java.util.Collections.newSetFromMap(new WeakHashMap<>());

  static {
    PROFANITY.addAll(List.of("spamword", "cheatgold", "hacktool"));
  }

  public static void setPartyResolver(PartyMemberResolver resolver) {
    partyResolver = resolver;
  }

  public static void setProfanityTerms(Set<String> terms) {
    PROFANITY.clear();
    if (terms == null) {
      return;
    }
    for (String term : terms) {
      if (term != null && !term.isBlank()) {
        PROFANITY.add(term.strip().toLowerCase(Locale.ROOT));
      }
    }
  }

  static ScopeKey scope(Session clientSession) {
    if (clientSession == null
        || clientSession.stage() != Stage.GAME
        || clientSession.playerSerial() == 0
        || clientSession.account().isEmpty()
        || clientSession.characterId() <= 0
        || clientSession.currentStage() == null
        || clientSession.currentStage().isBlank()
        || !clientSession.channel().isActive()) {
      return null;
    }
    return clientSession.villageEntry()
        ? new ScopeKey(true, clientSession.currentStage(), null)
        : new ScopeKey(false, clientSession.currentStage(), clientSession.stageRoom());
  }

  public static String plain(String text) {
    if (text == null || text.length() > MAX_RAW_LENGTH) {
      throw new IllegalArgumentException("Chat is too long");
    }
    String value = text.strip();
    int n = value.codePointCount(0, value.length());
    if (n == 0 || n > MAX_CODE_POINTS || hasControlOrFormat(value)) {
      throw new IllegalArgumentException("Invalid chat text");
    }
    String filtered = maskProfanity(value);
    return filtered.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  private static boolean hasControlOrFormat(String value) {
    return value
        .codePoints()
        .anyMatch(
            c ->
                Character.isISOControl(c)
                    || Character.getType(c) == Character.FORMAT
                    || Character.getType(c) == Character.SURROGATE
                    || c == 0x2028
                    || c == 0x2029);
  }

  private static String maskProfanity(String value) {
    String result = value;
    for (String term : PROFANITY) {
      if (term.isEmpty()) {
        continue;
      }
      int idx = result.toLowerCase(Locale.ROOT).indexOf(term);
      while (idx >= 0) {
        result = result.substring(0, idx) + "***" + result.substring(idx + term.length());
        idx = result.toLowerCase(Locale.ROOT).indexOf(term, idx + 3);
      }
    }
    return result;
  }

  private static long windowFor(Channel channel) {
    return channel == Channel.MEGAPHONE ? MEGAPHONE_WINDOW : NORMAL_WINDOW;
  }

  private static int limitFor(Channel channel) {
    if (channel == Channel.MEGAPHONE) {
      return 2;
    }
    if (channel == Channel.WHISPER) {
      return 6;
    }
    return 4;
  }

  private static synchronized boolean allow(Object ownerKey, int role, Channel channel, long now) {
    var map = BUCKETS.computeIfAbsent(ownerKey, k -> new HashMap<>());
    var key = new BucketKey(role, channel);
    long window = windowFor(channel);
    var deque = map.get(key);
    if (deque == null) {
      if (map.size() >= MAX_BUCKETS) {
        map.entrySet()
            .removeIf(
                e -> e.getValue().isEmpty() || now - e.getValue().peekLast() >= windowFor(e.getKey().channel()));
      }
      if (map.size() >= MAX_BUCKETS) {
        return false;
      }
      deque = new ArrayDeque<>();
      map.put(key, deque);
    }
    while (!deque.isEmpty() && now - deque.peekFirst() >= window) {
      deque.removeFirst();
    }
    if (deque.size() >= limitFor(channel)) {
      return false;
    }
    deque.addLast(now);
    return true;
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
    if (request.channel() == Channel.VILLAGE && handleSlashMeta(ctx, sender, request.rawText(), out)) {
      return new Result(Status.OK, 1, "SYSTEM", "");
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
    return route(null, db, sessions, sender, request, out);
  }

  private static boolean handleSlashMeta(
      GameContext ctx, Session sender, String raw, ChannelDelivery out) {
    if (raw == null || scope(sender) == null) {
      return false;
    }
    String message = raw.strip();
    if (message.equals("/perf") || message.equals("/perf report")) {
      String text =
          "本会话：收帧 " + sender.receivedFrames()
              + "；收字节 " + sender.receivedBytes()
              + "；发字节 " + sender.sentBytes();
      runOnPeer(sender, () -> out.send(sender, Channel.VILLAGE, "PERF", text, ""));
      return true;
    }
    if (message.equals("/room") || message.startsWith("/room ")) {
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
      return true;
    }
    return false;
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
      case "/gp" -> new ChatRequest(Channel.MEGAPHONE, "", rest, "standard");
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
    ScopeKey expected = scope(sender);
    if (expected == null) {
      return new Result(Status.INVALID_SENDER, 0, "", "");
    }
    String message;
    try {
      message = plain(req.rawText());
    } catch (IllegalArgumentException badText) {
      return new Result(Status.INVALID_TEXT, 0, "", "");
    }
    int owner = sender.characterId();
    Object rateKey = sessions;
    if (!allow(rateKey, owner, req.channel(), System.nanoTime())) {
      return new Result(Status.RATE_LIMITED, 0, "", message);
    }
    String senderName = resolveSenderName(ctx, db, sender, owner);
    if (senderName == null) {
      return new Result(Status.INVALID_SENDER, 0, "", message);
    }
    return dispatchToAudience(db, sessions, sender, expected, owner, senderName, req, message, out);
  }

  private static String resolveSenderName(GameContext ctx, Database db, Session sender, int owner) {
    CharacterDao dao = resolveCharDao(ctx, db);
    if (dao == null) {
      return null;
    }
    var selected = dao.findById(owner);
    if (selected == null) {
      return null;
    }
    var role = dao.findByLoginAndName(sender.account(), selected.name());
    if (role == null || role.id() != owner) {
      return null;
    }
    return plain(role.name());
  }

  private static CharacterDao resolveCharDao(GameContext ctx, Database db) {
    if (ctx != null) {
      return ctx.characters();
    }
    return db == null ? null : new CharacterDao(db);
  }

  private static Result dispatchToAudience(
      Database db,
      SessionManager sessions,
      Session sender,
      ScopeKey expected,
      int owner,
      String senderName,
      ChatRequest req,
      String message,
      ChannelDelivery out) {
    List<Session> recipients = new ArrayList<>();
    Status lookupStatus = collectRecipients(db, sessions, sender, expected, owner, req, recipients);
    if (lookupStatus != Status.OK) {
      return new Result(lookupStatus, 0, senderName, message);
    }
    String design = req.designType() == null ? "" : plainOptional(req.designType());
    int scheduled = 0;
    for (Session peer : recipients) {
      int recipientId = peer.characterId();
      scheduled++;
      runOnPeer(
          peer,
          () -> {
            if (sender.characterId() == owner
                && peer.characterId() == recipientId
                && scope(peer) != null
                && (req.channel() != Channel.VILLAGE || expected.equals(scope(peer)))) {
              out.send(peer, req.channel(), senderName, message, design);
            }
          });
    }
    recordAudit(db, req.channel(), owner, senderName, req.targetName(), message, design, scheduled);
    return new Result(Status.OK, scheduled, senderName, message);
  }

  private static Status collectRecipients(
      Database db,
      SessionManager sessions,
      Session sender,
      ScopeKey expected,
      int owner,
      ChatRequest req,
      List<Session> recipients) {
    if (req.channel() == Channel.GLOBAL || req.channel() == Channel.MEGAPHONE) {
      addActiveGameSessions(sessions, recipients);
      return Status.OK;
    }
    if (req.channel() == Channel.VILLAGE) {
      for (Session peer : sessions.byStage(Stage.GAME)) {
        if (expected.equals(scope(peer))) {
          recipients.add(peer);
        }
      }
      return Status.OK;
    }
    if (req.channel() == Channel.PARTY) {
      return collectParty(sessions, owner, recipients);
    }
    if (req.channel() == Channel.GUILD) {
      return collectGuild(db, sessions, owner, recipients);
    }
    return collectWhisper(db, sessions, sender, req.targetName(), recipients);
  }

  private static void addActiveGameSessions(SessionManager sessions, List<Session> recipients) {
    for (Session peer : sessions.byStage(Stage.GAME)) {
      if (scope(peer) != null) {
        recipients.add(peer);
      }
    }
  }

  private static Status collectParty(SessionManager sessions, int owner, List<Session> recipients) {
    PartyMemberResolver resolver = partyResolver;
    Set<Integer> members = resolver == null ? Set.of() : resolver.memberCharacterIds(owner);
    if (members == null || members.isEmpty()) {
      return Status.NO_PARTY;
    }
    for (Session peer : sessions.byStage(Stage.GAME)) {
      if (scope(peer) != null && members.contains(peer.characterId())) {
        recipients.add(peer);
      }
    }
    return recipients.isEmpty() ? Status.NO_PARTY : Status.OK;
  }

  private static Status collectGuild(
      Database db, SessionManager sessions, int owner, List<Session> recipients) {
    Set<Integer> members = guildMemberIds(db, owner);
    if (members.isEmpty()) {
      return Status.NO_GUILD;
    }
    for (Session peer : sessions.byStage(Stage.GAME)) {
      if (scope(peer) != null && members.contains(peer.characterId())) {
        recipients.add(peer);
      }
    }
    return recipients.isEmpty() ? Status.NO_GUILD : Status.OK;
  }

  private static Set<Integer> guildMemberIds(Database db, int characterId) {
    if (db == null) {
      return Set.of();
    }
    String sql =
        "SELECT m2.character_id FROM guild_member m1 "
            + "JOIN guild_member m2 ON m1.guild_id = m2.guild_id WHERE m1.character_id = ?";
    Set<Integer> out = new LinkedHashSet<>();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getInt(1));
        }
      }
    } catch (SQLException ex) {
      log.warn("[Chat] Guild lookup failed for char={}: {}", characterId, ex.getMessage());
      return Set.of();
    }
    return out;
  }

  private static Status collectWhisper(
      Database db, SessionManager sessions, Session sender, String targetName, List<Session> out) {
    if (targetName == null || targetName.isBlank()) {
      return Status.TARGET_OFFLINE;
    }
    String wanted = targetName.strip();
    CharacterDao dao = db == null ? null : new CharacterDao(db);
    Session match = null;
    for (Session peer : sessions.byStage(Stage.GAME)) {
      if (scope(peer) == null || dao == null) {
        continue;
      }
      var ch = dao.findById(peer.characterId());
      if (ch != null && wanted.equals(ch.name())) {
        match = peer;
        break;
      }
    }
    if (match == null) {
      return Status.TARGET_OFFLINE;
    }
    out.add(match);
    if (match != sender) {
      out.add(sender);
    }
    return Status.OK;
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
    return handleUseMegaphone(ctx.database(), ctx.sessions(), sender, packet, verifier, ctx::sendPacket);
  }

  public static Result handleUseMegaphone(
      Database db,
      SessionManager sessions,
      Session sender,
      Packet packet,
      MegaphoneItemVerifier verifier,
      java.util.function.BiConsumer<Session, Packet> packetSink) {
    if (packet == null || packet.opcode() != OP_USE_MEGAPHONE || scope(sender) == null) {
      return new Result(Status.INVALID_SENDER, 0, "", "");
    }
    MegaphoneRequest req;
    try {
      req = decodeUseMegaphone(packet.body());
    } catch (IllegalArgumentException badWire) {
      return new Result(Status.INVALID_TEXT, 0, "", "");
    }
    if (verifier != null && !verifier.consume(sender, req.tabCategory(), req.slotIndex())) {
      return new Result(Status.ITEM_REJECTED, 0, "", "");
    }
    ChatRequest chat = new ChatRequest(Channel.MEGAPHONE, "", req.message(), req.designType());
    return route(
        null,
        db,
        sessions,
        sender,
        chat,
        (peer, ch, name, text, design) ->
            packetSink.accept(peer, encodeBroadcastToWorld("WORLD", name, text, design, 0)));
  }

  private static String plainOptional(String value) {
    String stripped = value.strip();
    if (stripped.isEmpty()) {
      return "";
    }
    return stripped.length() > 32 ? stripped.substring(0, 32) : stripped;
  }

  private static String readWString(PacketReader r) {
    int count = r.u16();
    if (count == 0 || r.remaining() < count * 2) {
      throw new IllegalArgumentException("Invalid UTF-16LE wstring length");
    }
    byte[] raw = r.bytes(count * 2);
    if (raw[raw.length - 2] != 0 || raw[raw.length - 1] != 0) {
      throw new IllegalArgumentException("Unterminated UTF-16LE wstring");
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void writeWString(PacketWriter w, String text) {
    String safe = text == null ? "" : text;
    w.u16(safe.length() + 1);
    w.bytes(safe.getBytes(StandardCharsets.UTF_16LE));
    w.u16(0);
  }

  public static void ensureSchema(Database db) {
    if (db == null || db.isReadOnlySnapshot()) {
      return;
    }
    synchronized (INITIALIZED_DBS) {
      if (INITIALIZED_DBS.contains(db)) {
        return;
      }
      String ddl =
          "CREATE TABLE IF NOT EXISTS chat_audit_log ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "channel TEXT NOT NULL,"
              + "sender_char_id INTEGER NOT NULL,"
              + "sender_name TEXT NOT NULL,"
              + "target_name TEXT NOT NULL DEFAULT '',"
              + "message TEXT NOT NULL,"
              + "design_type TEXT NOT NULL DEFAULT '',"
              + "delivered_count INTEGER NOT NULL,"
              + "created_at_ms INTEGER NOT NULL)";
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(ddl);
        INITIALIZED_DBS.add(db);
      } catch (SQLException ex) {
        log.warn("[Chat] Failed to ensure chat_audit_log schema: {}", ex.getMessage());
      }
    }
  }

  private static void recordAudit(
      Database db,
      Channel channel,
      int senderId,
      String senderName,
      String targetName,
      String message,
      String designType,
      int delivered) {
    if (db == null || db.isReadOnlySnapshot()) {
      return;
    }
    ensureSchema(db);
    String sql =
        "INSERT INTO chat_audit_log(channel,sender_char_id,sender_name,target_name,"
            + "message,design_type,delivered_count,created_at_ms) VALUES(?,?,?,?,?,?,?,?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, channel.name());
      ps.setInt(2, senderId);
      ps.setString(3, senderName);
      ps.setString(4, targetName == null ? "" : targetName);
      ps.setString(5, message);
      ps.setString(6, designType == null ? "" : designType);
      ps.setInt(7, delivered);
      ps.setLong(8, System.currentTimeMillis());
      ps.executeUpdate();
    } catch (SQLException ex) {
      log.warn("[Chat] Failed to persist chat audit entry: {}", ex.getMessage());
    }
  }

  public static List<AuditEntry> recentHistory(Database db, Channel channel, int limit) {
    if (db == null || limit <= 0) {
      return List.of();
    }
    ensureSchema(db);
    int capped = Math.min(limit, 200);
    String sql =
        channel == null
            ? "SELECT id,channel,sender_char_id,sender_name,target_name,message,design_type,delivered_count,created_at_ms FROM chat_audit_log ORDER BY id DESC LIMIT ?"
            : "SELECT id,channel,sender_char_id,sender_name,target_name,message,design_type,delivered_count,created_at_ms FROM chat_audit_log WHERE channel=? ORDER BY id DESC LIMIT ?";
    List<AuditEntry> out = new ArrayList<>();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      if (channel == null) {
        ps.setInt(1, capped);
      } else {
        ps.setString(1, channel.name());
        ps.setInt(2, capped);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new AuditEntry(
              rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getString(4),
              rs.getString(5), rs.getString(6), rs.getString(7), rs.getInt(8), rs.getLong(9)));
        }
      }
    } catch (SQLException ex) {
      log.warn("[Chat] Failed to query chat audit history: {}", ex.getMessage());
    }
    return out;
  }

  private static void runOnPeer(Session peer, Runnable task) {
    if (peer.channel().eventLoop().inEventLoop()) {
      task.run();
    } else {
      peer.channel().eventLoop().execute(task);
    }
  }

  private ChatSync() {}
}
