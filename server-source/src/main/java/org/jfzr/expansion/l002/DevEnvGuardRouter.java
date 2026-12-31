// 【模块职责】统一收口全部 9 条 DevEnvSystem 上行协议，按协议组精准分派至内存剖析守卫、作弊零容忍守卫与只读观战闭环。
// 【上游入口与下游输出】GameHandler 通过 UnifiedOpcodeDispatcher.Builder 注册与生命周期钩子调用；协调 MemoryProfileGuard、GmRoleLookup、FairPlayBridge 与 WatchModeRegistry。
// 【线程模型与不变量】无会话可变字段，静态路由表不可变；生产默认 Fail-Closed，绝不下发 0x3BCE，WatchLoadEnd 恒定 0x6B10 (27408)。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更任何路由或钩子签名后同步核对 docs/expansion_wiring/L002_wiring.md 并运行全部 3 份 L002 回归测试。

package org.jfzr.expansion.l002;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Scope;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Single authoritative zero-trust router for all 9 {@code DevEnvSystem} uplink opcodes:
 * <ul>
 *   <li>5 {@code *MemoryProfile} opcodes ({@code 0x084B}, {@code 0x0BE1}, {@code 0x1659}, {@code
 *       0x1CDE}, {@code 0xC323}) -> {@link L002MemoryProfileGuard}
 *   <li>3 high-risk cheat/probe opcodes ({@code 0x0C98}, {@code 0x88D2}, {@code 0xB0DA}) ->
 *       zero-tolerance cheat kill-switch (production closed by default, never emits {@code 0x3BCE})
 *   <li>1 watch-mode opcode ({@code 0x55C3}) -> read-only watch closure ({@code 0xE34F} + {@code
 *       0x6B10})
 * </ul>
 */
public final class DevEnvGuardRouter {
  private static final Logger log = LoggerFactory.getLogger(DevEnvGuardRouter.class);

  public static final String ROUTE_MEMORY_PROFILE = "devenv.memoryProfile";
  public static final String ROUTE_CHEAT_GUARD = "devenv.cheatGuard";
  public static final String ROUTE_WATCH_MODE = "devenv.watchMode";

  public static final String DEBUG_ENABLE_PROP = "jfzr.l002.devEnvDebugEnabled";
  public static final List<String> READONLY_COMMANDS = List.of("help", "status", "version");

  // 5 *MemoryProfile opcodes
  public static final int OP_UI_MEMORY_PROFILE = 0x084B; // 2123
  public static final int OP_TOTAL_MEMORY_PROFILE = 0x0BE1; // 3041
  public static final int OP_LUA_AND_SOUND_MEMORY_PROFILE = 0x1659; // 5721
  public static final int OP_FILE_BUFFER_MEMORY_PROFILE = 0x1CDE; // 7390
  public static final int OP_CACHE_MEMORY_PROFILE = 0xC323; // 49955

  // 3 high-risk cheat/probe opcodes
  public static final int OP_CHEAT = L002DevEnvCodec.OP_C2S_CHEAT; // 0x0C98 / 3224
  public static final int OP_CHEAT_OPTION_LIST = L002DevEnvCodec.OP_C2S_CHEAT_OPTION_LIST; // 0x88D2
  public static final int OP_CHEAT_COMMAND_LIST = L002DevEnvCodec.OP_C2S_CHEAT_COMMAND_LIST; // 0xB0DA

  // 1 read-only watch mode opcode
  public static final int OP_REQUEST_WATCH_MODE = L002WatchModeCodec.OP_REQUEST_WATCH_MODE; // 0x55C3

  public static final int[] MEMORY_PROFILE_OPCODES = {
    OP_UI_MEMORY_PROFILE,
    OP_TOTAL_MEMORY_PROFILE,
    OP_LUA_AND_SOUND_MEMORY_PROFILE,
    OP_FILE_BUFFER_MEMORY_PROFILE,
    OP_CACHE_MEMORY_PROFILE
  };

  public static final int[] CHEAT_GUARD_OPCODES = {
    OP_CHEAT, OP_CHEAT_OPTION_LIST, OP_CHEAT_COMMAND_LIST
  };

  public static final int[] ALL_DEV_ENV_OPCODES = {
    OP_UI_MEMORY_PROFILE,
    OP_TOTAL_MEMORY_PROFILE,
    OP_CHEAT,
    OP_LUA_AND_SOUND_MEMORY_PROFILE,
    OP_FILE_BUFFER_MEMORY_PROFILE,
    OP_REQUEST_WATCH_MODE,
    OP_CHEAT_OPTION_LIST,
    OP_CHEAT_COMMAND_LIST,
    OP_CACHE_MEMORY_PROFILE
  };

  private static final L002MemoryProfileGuard DEFAULT_MEMORY_GUARD = new L002MemoryProfileGuard();
  private static final Map<GameHandler, GameContext> HANDLER_CONTEXTS =
      Collections.synchronizedMap(new WeakHashMap<>());

  private final L002MemoryProfileGuard memoryProfileGuard;

  public record CheatGuardOutcome(
      boolean handled,
      boolean authorized,
      boolean replySent,
      String reason,
      L002FairPlayBridge.CheatEnforcementOutcome enforcement) {}

  public record WatchHandleResult(
      boolean accepted,
      L002WatchModeRegistry.RejectReason rejectReason,
      L002WatchSnapshotBuilder.WatchSceneSnapshot snapshot) {}

  public DevEnvGuardRouter() {
    this(DEFAULT_MEMORY_GUARD);
  }

  public DevEnvGuardRouter(L002MemoryProfileGuard memoryProfileGuard) {
    this.memoryProfileGuard =
        memoryProfileGuard == null ? DEFAULT_MEMORY_GUARD : memoryProfileGuard;
  }

  // ==================== Unified 9-Route Registration ====================

  public static void bindContext(GameHandler handler, GameContext ctx) {
    if (handler != null && ctx != null) {
      HANDLER_CONTEXTS.put(handler, ctx);
    }
  }

  public static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    register(index, HANDLER_CONTEXTS::get);
  }

  public static <T> void register(
      UnifiedOpcodeDispatcher.Builder<T> index, Function<T, GameContext> contextExtractor) {
    Objects.requireNonNull(index, "index");
    Objects.requireNonNull(contextExtractor, "contextExtractor");
    index.register(
        Scope.ALL,
        ROUTE_MEMORY_PROFILE,
        Preparation.IMMEDIATE,
        (host, session, packet) ->
            handleMemoryProfile(contextExtractor.apply(host), session, packet),
        MEMORY_PROFILE_OPCODES);
    index.register(
        Scope.ALL,
        ROUTE_CHEAT_GUARD,
        Preparation.IMMEDIATE,
        (host, session, packet) -> handleCheatGuard(contextExtractor.apply(host), session, packet),
        CHEAT_GUARD_OPCODES);
    index.register(
        Scope.ALL,
        ROUTE_WATCH_MODE,
        Preparation.SESSION,
        (host, session, packet) ->
            handleRequestWatchMode(contextExtractor.apply(host), session, packet),
        OP_REQUEST_WATCH_MODE);
  }

  // ==================== Group 1: 5 *MemoryProfile Routes ====================

  public static boolean handleMemoryProfile(GameContext ctx, Session session, Packet packet) {
    if (packet == null || !isMemoryProfileOpcode(packet.opcode())) {
      return false;
    }
    Database db = ctx == null ? null : ctx.database();
    SessionManager sessions = ctx == null ? null : ctx.sessions();
    DEFAULT_MEMORY_GUARD.inspect(db, sessions, session, packet, System.currentTimeMillis());
    return true;
  }

  public boolean tryRoute(
      Database db, SessionManager sessions, Session session, Packet packet, long nowMs) {
    if (packet == null || !isMemoryProfileOpcode(packet.opcode())) {
      return false;
    }
    memoryProfileGuard.inspect(db, sessions, session, packet, nowMs);
    return true;
  }

  public L002MemoryProfileGuard.GuardOutcome routeOutcome(
      Database db, SessionManager sessions, Session session, Packet packet, long nowMs) {
    if (packet == null || !isMemoryProfileOpcode(packet.opcode())) {
      return null;
    }
    return memoryProfileGuard.inspect(db, sessions, session, packet, nowMs);
  }

  // ==================== Group 2: 3 High-Risk Cheat / Probe Routes ====================

  public static boolean isDebugEnabled() {
    return Boolean.parseBoolean(System.getProperty(DEBUG_ENABLE_PROP, "false").trim());
  }

  public static boolean handleCheatGuard(GameContext ctx, Session session, Packet packet) {
    Database db = ctx == null ? null : ctx.database();
    SessionManager sessions = ctx == null ? null : ctx.sessions();
    Consumer<Packet> sender = ctx == null ? null : reply -> ctx.sendPacket(session, reply);
    return handleCheatDirect(db, sessions, sender, session, packet).handled();
  }

  public static CheatGuardOutcome handleCheatDirect(
      Database db,
      SessionManager sessions,
      Consumer<Packet> sender,
      Session session,
      Packet packet) {
    if (packet == null || !isCheatGuardOpcode(packet.opcode())) {
      return new CheatGuardOutcome(false, false, false, "unmatched_opcode", null);
    }
    int opcode = packet.opcode();
    L002GmRoleLookup.AuthDecision auth = L002GmRoleLookup.authorize(db, session);
    if (!auth.allowed()) {
      return rejectUnauthorizedCheat(db, sessions, session, opcode, auth);
    }
    if (!isDebugEnabled()) {
      log.info(
          "[L002] Denied GM DevEnv packet (debug disabled) op=0x{} account={} role={}",
          Integer.toHexString(opcode).toUpperCase(),
          L002GmRoleLookup.normalizeAccount(session.account()),
          auth.role());
      return new CheatGuardOutcome(true, true, false, "debug_disabled", null);
    }
    return replyReadOnlyForGm(sender, session, packet, auth.role());
  }

  private static CheatGuardOutcome rejectUnauthorizedCheat(
      Database db,
      SessionManager sessions,
      Session session,
      int opcode,
      L002GmRoleLookup.AuthDecision auth) {
    String account = session == null ? "" : L002GmRoleLookup.normalizeAccount(session.account());
    long charId = session == null ? -1L : session.characterId();
    log.warn(
        "[L002] Blocked unauthorized DevEnv packet op=0x{} account={} charId={} reason={}",
        Integer.toHexString(opcode).toUpperCase(),
        account,
        charId,
        auth.reason());
    if ("revoked_session".equals(auth.reason()) || "banned".equals(auth.reason())) {
      L002FairPlayBridge.revokeAndClose(session);
      return new CheatGuardOutcome(
          true, false, false, auth.reason(), L002FairPlayBridge.CheatEnforcementOutcome.disconnectedOnly());
    }
    L002FairPlayBridge.CheatEnforcementOutcome enforcement =
        L002FairPlayBridge.reportCheatAndEnforce(db, sessions, session, opcode);
    return new CheatGuardOutcome(true, false, false, auth.reason(), enforcement);
  }

  private static CheatGuardOutcome replyReadOnlyForGm(
      Consumer<Packet> sender, Session session, Packet packet, L002GmRoleLookup.Role role) {
    int opcode = packet.opcode();
    Packet reply = buildReadOnlyReply(opcode, packet.body());
    boolean sent = false;
    if (sender != null && reply != null) {
      sender.accept(reply);
      sent = true;
    }
    String replyHex = reply == null ? "NONE" : Integer.toHexString(reply.opcode()).toUpperCase();
    log.info(
        "[L002] Served read-only GM DevEnv reply op=0x{} reply=0x{} account={} role={}",
        Integer.toHexString(opcode).toUpperCase(),
        replyHex,
        L002GmRoleLookup.normalizeAccount(session.account()),
        role);
    return new CheatGuardOutcome(true, true, sent, "gm_debug_readonly", null);
  }

  private static Packet buildReadOnlyReply(int opcode, byte[] c2sBody) {
    if (opcode == OP_CHEAT_COMMAND_LIST) {
      return L002DevEnvCodec.encodeCheatCommandList(READONLY_COMMANDS);
    }
    String requested = L002DevEnvCodec.extractOptionalCommandName(c2sBody);
    String command = requested.isEmpty() ? "status" : requested;
    if (opcode == OP_CHEAT_OPTION_LIST) {
      List<String> options = READONLY_COMMANDS.contains(command) ? List.of("readonly") : List.of();
      return L002DevEnvCodec.encodeCheatOptionList(command, true, options);
    }
    return L002DevEnvCodec.encodeCheatResult(command, "READONLY_GUARD_ONLY");
  }

  // ==================== Group 3: Read-Only Watch Mode (0x55C3) & Cleanup ====================

  public static WatchHandleResult handleRequestWatchMode(
      GameContext ctx, Session session, Packet packet) {
    Database db = ctx == null ? null : ctx.database();
    BiConsumer<Session, Packet> sender = ctx == null ? null : ctx::sendPacket;
    return handleRequestWatchMode(L002WatchModeRegistry.shared(), db, session, packet, sender);
  }

  public static WatchHandleResult handleRequestWatchMode(
      L002WatchModeRegistry registry,
      Database db,
      Session session,
      Packet packet,
      BiConsumer<Session, Packet> sender) {
    if (registry == null || session == null) {
      return new WatchHandleResult(false, L002WatchModeRegistry.RejectReason.INVALID_SESSION, null);
    }
    byte[] body = packet == null ? null : packet.body();
    L002WatchModeCodec.WatchModeRequest req = L002WatchModeCodec.decodeRequestWatchMode(body);
    if (req == null) {
      L002FairPlayBridge.recordMalformedDevEnvPacket(db, session, OP_REQUEST_WATCH_MODE);
      sendSafe(sender, session, L002WatchModeCodec.encodeWatchModeResult(0, false));
      return new WatchHandleResult(false, L002WatchModeRegistry.RejectReason.INVALID_SESSION, null);
    }
    if (!req.enable()) {
      return handleWatchExit(registry, session, req.targetSerial(), sender);
    }
    return handleWatchEnter(registry, db, session, req, sender);
  }

  public static void onSessionDisconnect(Session session) {
    onSessionDisconnect(L002WatchModeRegistry.shared(), session, null);
  }

  public static void onSessionDisconnect(
      L002WatchModeRegistry registry, Session session, BiConsumer<Session, Packet> sender) {
    if (registry != null && session != null) {
      registry.onSessionClosed(session, sender);
    }
  }

  public static void onHostStageClosed(Session hostSession) {
    onHostStageClosed(L002WatchModeRegistry.shared(), hostSession, null);
  }

  public static void onHostStageClosed(
      L002WatchModeRegistry registry, Session hostSession, BiConsumer<Session, Packet> sender) {
    if (registry != null && hostSession != null) {
      registry.onHostRoomClosed(hostSession, sender);
    }
  }

  private static WatchHandleResult handleWatchExit(
      L002WatchModeRegistry registry,
      Session session,
      int requestedSerial,
      BiConsumer<Session, Packet> sender) {
    L002WatchModeRegistry.WatchBinding removed = registry.unbindSpectator(session);
    int serial = removed != null ? removed.targetSerial() : requestedSerial;
    sendSafe(sender, session, L002WatchModeCodec.encodeWatchModeResult(serial, false));
    return new WatchHandleResult(true, L002WatchModeRegistry.RejectReason.NONE, null);
  }

  private static WatchHandleResult handleWatchEnter(
      L002WatchModeRegistry registry,
      Database db,
      Session session,
      L002WatchModeCodec.WatchModeRequest req,
      BiConsumer<Session, Packet> sender) {
    L002WatchModeRegistry.AccessDecision decision =
        registry.validateWatchAccess(db, session, req.targetSerial(), req.password());
    if (!decision.allowed()) {
      if (decision.reportFairPlay()) {
        L002FairPlayBridge.recordUnauthorizedWatchProbe(
            db, session, OP_REQUEST_WATCH_MODE, decision.reason().name());
      }
      sendSafe(sender, session, L002WatchModeCodec.encodeWatchModeResult(req.targetSerial(), false));
      return new WatchHandleResult(false, decision.reason(), null);
    }
    return completeWatchEnter(registry, session, decision.policy(), sender);
  }

  private static WatchHandleResult completeWatchEnter(
      L002WatchModeRegistry registry,
      Session session,
      L002WatchModeRegistry.RoomWatchPolicy policy,
      BiConsumer<Session, Packet> sender) {
    L002WatchSnapshotBuilder.WatchSceneSnapshot snapshot =
        L002WatchSnapshotBuilder.capture(policy.hostSession(), policy.expectedRoom());
    if (snapshot == null) {
      sendSafe(
          sender, session, L002WatchModeCodec.encodeWatchModeResult(policy.hostPlayerSerial(), false));
      return new WatchHandleResult(false, L002WatchModeRegistry.RejectReason.HOST_UNAVAILABLE, null);
    }
    registry.bindSpectator(session, policy);
    sendSafe(
        sender, session, L002WatchModeCodec.encodeWatchModeResult(policy.hostPlayerSerial(), true));
    sendSafe(
        sender,
        session,
        L002WatchModeCodec.encodeWatchLoadEnd(snapshot.startPosition(), snapshot.startDirection()));
    return new WatchHandleResult(true, L002WatchModeRegistry.RejectReason.NONE, snapshot);
  }

  private static void sendSafe(BiConsumer<Session, Packet> sender, Session session, Packet packet) {
    if (sender == null || session == null || packet == null) {
      return;
    }
    if (!session.isRevoked() && (session.channel() == null || session.channel().isActive())) {
      sender.accept(session, packet);
    }
  }

  // ==================== Opcode Classification Helpers ====================

  public static boolean isMemoryProfileOpcode(int opcode) {
    return switch (opcode) {
      case OP_UI_MEMORY_PROFILE,
          OP_TOTAL_MEMORY_PROFILE,
          OP_LUA_AND_SOUND_MEMORY_PROFILE,
          OP_FILE_BUFFER_MEMORY_PROFILE,
          OP_CACHE_MEMORY_PROFILE ->
          true;
      default -> false;
    };
  }

  public static boolean isCheatGuardOpcode(int opcode) {
    return opcode == OP_CHEAT
        || opcode == OP_CHEAT_OPTION_LIST
        || opcode == OP_CHEAT_COMMAND_LIST;
  }

  public static boolean isDevEnvOpcode(int opcode) {
    return isMemoryProfileOpcode(opcode)
        || isCheatGuardOpcode(opcode)
        || opcode == OP_REQUEST_WATCH_MODE;
  }

  public static String opcodeName(int opcode) {
    return switch (opcode) {
      case OP_UI_MEMORY_PROFILE -> "ToServer::DevEnvSystem::UiMemoryProfile";
      case OP_TOTAL_MEMORY_PROFILE -> "ToServer::DevEnvSystem::TotalMemoryProfile";
      case OP_LUA_AND_SOUND_MEMORY_PROFILE -> "ToServer::DevEnvSystem::LuaAndSoundMemoryProfile";
      case OP_FILE_BUFFER_MEMORY_PROFILE -> "ToServer::DevEnvSystem::FileBufferMemoryProfile";
      case OP_CACHE_MEMORY_PROFILE -> "ToServer::DevEnvSystem::CacheMemoryProfile";
      case OP_CHEAT -> "ToServer::DevEnvSystem::Cheat";
      case OP_CHEAT_OPTION_LIST -> "ToServer::DevEnvSystem::CheatOptionList";
      case OP_CHEAT_COMMAND_LIST -> "ToServer::DevEnvSystem::CheatCommandList";
      case OP_REQUEST_WATCH_MODE -> "ToServer::DevEnvSystem::RequestWatchMode";
      default -> "Unknown";
    };
  }
}
