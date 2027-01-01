// 【模块职责】收口 DevEnvSystem 9 条上行路由，实现 0x55C3 只读观战闭环与断线/关卡关闭回收入口。
// 【上游入口与下游输出】GameHandler 注册路由与断线钩子调用；协调 Codec、Registry、SnapshotBuilder 与 FairPlayBridge。
// 【线程模型与不变量】无会话可变字段；读取房主快照经 StageRoom.runOnOwner，观战准入与清理保持原子一致性。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更路由或清理钩子后复跑 L002WatchModeIsolationTest 并核对 docs/expansion_wiring/L002_wiring.md。

package org.jfzr.expansion.l002;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class DevEnvGuardRouter_PR997 {
  private static final Logger log = LoggerFactory.getLogger(DevEnvGuardRouter_PR997.class);

  public static final int OP_UI_MEMORY_PROFILE = 0x084B;          // 2123
  public static final int OP_TOTAL_MEMORY_PROFILE = 0x0BE1;       // 3041
  public static final int OP_CHEAT = 0x0C98;                      // 3224
  public static final int OP_LUA_SOUND_MEMORY_PROFILE = 0x1659;   // 5721
  public static final int OP_FILE_BUFFER_MEMORY_PROFILE = 0x1CDE; // 7390
  public static final int OP_REQUEST_WATCH_MODE = 0x55C3;         // 21955
  public static final int OP_CHEAT_OPTION_LIST = 0x88D2;          // 35026
  public static final int OP_CHEAT_COMMAND_LIST = 0xB0DA;         // 45274
  public static final int OP_CACHE_MEMORY_PROFILE = 0xC323;       // 49955

  public static final int[] ALL_DEV_ENV_OPCODES = {
    OP_UI_MEMORY_PROFILE,
    OP_TOTAL_MEMORY_PROFILE,
    OP_CHEAT,
    OP_LUA_SOUND_MEMORY_PROFILE,
    OP_FILE_BUFFER_MEMORY_PROFILE,
    OP_REQUEST_WATCH_MODE,
    OP_CHEAT_OPTION_LIST,
    OP_CHEAT_COMMAND_LIST,
    OP_CACHE_MEMORY_PROFILE
  };

  private static final int[] NON_WATCH_DEV_ENV_OPCODES = {
    OP_UI_MEMORY_PROFILE,
    OP_TOTAL_MEMORY_PROFILE,
    OP_CHEAT,
    OP_LUA_SOUND_MEMORY_PROFILE,
    OP_FILE_BUFFER_MEMORY_PROFILE,
    OP_CHEAT_OPTION_LIST,
    OP_CHEAT_COMMAND_LIST,
    OP_CACHE_MEMORY_PROFILE
  };

  private static final Map<GameHandler, GameContext> HANDLER_CONTEXTS =
      Collections.synchronizedMap(new WeakHashMap<>());

  private DevEnvGuardRouter_PR997() {}

  public record WatchHandleResult(
      boolean accepted,
      L002WatchModeRegistry.RejectReason rejectReason,
      L002WatchSnapshotBuilder.WatchSceneSnapshot snapshot) {}

  public static void bindContext(GameHandler handler, GameContext ctx) {
    if (handler != null && ctx != null) {
      HANDLER_CONTEXTS.put(handler, ctx);
    }
  }

  public static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    register(index, HANDLER_CONTEXTS::get);
  }

  public static void register(
      UnifiedOpcodeDispatcher.Builder<GameHandler> index,
      Function<GameHandler, GameContext> contextExtractor) {
    index.game(
        "devenv.watchMode",
        (handler, session, packet) ->
            handleRequestWatchMode(contextExtractor.apply(handler), session, packet),
        OP_REQUEST_WATCH_MODE);
    index.game(
        "devenv.guarded",
        (handler, session, packet) ->
            handleGuardedDevEnv(contextExtractor.apply(handler), session, packet),
        NON_WATCH_DEV_ENV_OPCODES);
  }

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
      L002FairPlayBridge_PR997.recordMalformedDevEnvPacket(db, session, OP_REQUEST_WATCH_MODE);
      sendSafe(sender, session, L002WatchModeCodec.encodeWatchModeResult(0, false));
      return new WatchHandleResult(false, L002WatchModeRegistry.RejectReason.INVALID_SESSION, null);
    }
    if (!req.enable()) {
      return handleWatchExit(registry, session, req.targetSerial(), sender);
    }
    return handleWatchEnter(registry, db, session, req, sender);
  }

  public static boolean handleGuardedDevEnv(GameContext ctx, Session session, Packet packet) {
    Database db = ctx == null ? null : ctx.database();
    return handleGuardedDevEnv(L002WatchModeRegistry.shared(), db, session, packet);
  }

  public static boolean handleGuardedDevEnv(
      L002WatchModeRegistry registry, Database db, Session session, Packet packet) {
    if (registry == null || session == null || packet == null) {
      return false;
    }
    if (!registry.isAuthorizedWatcher(db, session)) {
      L002FairPlayBridge_PR997.recordUnauthorizedWatchProbe(
          db, session, packet.opcode(), "devenv_non_gm");
      return false;
    }
    log.debug("[L002-DevEnv] authorized telemetry/cheat op=0x{} account={}",
        Integer.toHexString(packet.opcode()), session.account());
    return true;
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
        L002FairPlayBridge_PR997.recordUnauthorizedWatchProbe(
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
    AtomicReference<WatchHandleResult> syncResult = new AtomicReference<>();
    L002WatchSnapshotBuilder.captureAsync(
        policy.hostSession(),
        policy.expectedRoom(),
        snapshot ->
            syncResult.set(finishWatchEnter(registry, session, policy, snapshot, sender)));
    WatchHandleResult completed = syncResult.get();
    return completed != null
        ? completed
        : new WatchHandleResult(true, L002WatchModeRegistry.RejectReason.NONE, null);
  }

  private static WatchHandleResult finishWatchEnter(
      L002WatchModeRegistry registry,
      Session session,
      L002WatchModeRegistry.RoomWatchPolicy policy,
      L002WatchSnapshotBuilder.WatchSceneSnapshot snapshot,
      BiConsumer<Session, Packet> sender) {
    if (snapshot == null) {
      sendSafe(
          sender, session, L002WatchModeCodec.encodeWatchModeResult(policy.hostPlayerSerial(), false));
      return new WatchHandleResult(false, L002WatchModeRegistry.RejectReason.HOST_UNAVAILABLE, null);
    }
    L002WatchModeRegistry.WatchBinding binding = registry.tryBindSpectator(session, policy);
    if (binding == null) {
      sendSafe(
          sender, session, L002WatchModeCodec.encodeWatchModeResult(policy.hostPlayerSerial(), false));
      return new WatchHandleResult(false, L002WatchModeRegistry.RejectReason.HOST_UNAVAILABLE, null);
    }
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
}
