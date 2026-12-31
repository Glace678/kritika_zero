// 【模块职责】提供 L008 团本防黑、双轨踢人、翻牌双门禁、复合事件监听链与复活重生令牌的单一接线门面及总控回退开关。
// 【上游入口与下游输出】由 GameHandler、CombatActionRouter、PartyAndRankActivity 与启动入口委派；串联 l008 子模块与存量基线服务。
// 【线程模型与不变量】无锁 DAO 缓存与同步幂等监听链挂载；-Djfzr.l008.enabled=false 时全部入口零副作用瞬时回退存量基线。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更门面签名或开关后同步更新 docs/expansion_wiring/L008_wiring.md 与 L008RaidFacadeWiringTest。
package org.jfzr.expansion.l008;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.game.ReviveSync;
import org.jfzr.game.StageSettlementSync;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.RaidEvent;
import org.jfzr.pvp.RaidInstanceService.RaidEventListener;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Unified single wiring facade for all L008 raid security and reliability modules. */
public final class L008RaidFacade {
  public static final String ENABLED_PROP = "jfzr.l008.enabled";
  private static final int S2C_AUTO_JOIN_DELAY = 4324;

  private static final Logger log = LoggerFactory.getLogger(L008RaidFacade.class);
  private static final Field GAME_HANDLER_CTX_FIELD = resolveGameHandlerCtxField();
  private static final ConcurrentHashMap<Database, P12WaveStateDao> DAO_CACHE =
      new ConcurrentHashMap<>();

  private static volatile P12WaveStateDao listenerDao;
  private static volatile RaidEventListener previousListener;
  private static volatile RaidEventListener installedListener;

  private L008RaidFacade() {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_PROP, "true"));
  }

  public static P12WaveStateDao resolveDao(Database db) {
    if (db == null) {
      return null;
    }
    return DAO_CACHE.computeIfAbsent(
        db, database -> new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database)));
  }

  public static void registerRoutes(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    registerRoutes(index, L008RaidFacade::extractContext);
  }

  public static void registerRoutes(
      UnifiedOpcodeDispatcher.Builder<GameHandler> index,
      Function<GameHandler, GameContext> contextResolver) {
    Objects.requireNonNull(index, "index");
    Objects.requireNonNull(contextResolver, "contextResolver");
    index.game(
        "l008.raid.kick",
        (handler, session, packet) -> dispatchKick(contextResolver.apply(handler), session, packet),
        L008KickWireAdapter.OP_STD_KICK_MEMBER,
        L008KickWireAdapter.OP_STD_ANSWER_KICK,
        L008KickWireAdapter.OP_LEGACY_KICK_MEMBER,
        L008KickWireAdapter.OP_LEGACY_ANSWER_KICK,
        L008KickWireAdapter.OP_CANCEL_KICK);
    index.game(
        "l008.raid.simpleInfo",
        (handler, session, packet) ->
            dispatchSimpleInfo(contextResolver.apply(handler), session, packet),
        L008SimpleInfoAuthGuard.OP_REQ_SIMPLE_INFO);
    index.game(
        "l008.raid.autoJoinDelay",
        (handler, session, packet) ->
            dispatchAutoJoinDelay(contextResolver.apply(handler), session, packet),
        RaidInstanceService.OP_AUTO_JOIN_DELAY);
  }

  public static void dispatchKick(GameContext ctx, Session session, Packet packet) {
    if (ctx == null || session == null || packet == null) {
      return;
    }
    if (!isEnabled() || !L008RaidExpansionModule.isEnabled()) {
      P12WaveRouter.tryHandle(ctx, session, packet);
      return;
    }
    P12WaveStateDao dao = resolveDao(ctx.database());
    dispatchKick(
        dao,
        session,
        packet,
        reply -> ctx.sendPacket(session, reply),
        System.currentTimeMillis());
  }

  public static Packet dispatchKick(
      P12WaveStateDao dao,
      Session session,
      Packet packet,
      Consumer<Packet> replySink,
      long nowMs) {
    if (dao == null || session == null || packet == null) {
      return null;
    }
    if (!isEnabled() || !L008RaidExpansionModule.isEnabled()) {
      return null;
    }
    int opcode = packet.opcode();
    if (opcode != L008KickWireAdapter.OP_CANCEL_KICK) {
      var policyCheck =
          L008AntiKickPolicyEngine.checkKickPolicyBeforeWire(
              dao, session.characterId(), opcode, packet.body(), replySink, nowMs);
      if (!policyCheck.allowed()) {
        Packet rejected = encodePolicyRejection(opcode, policyCheck.resultCode());
        if (replySink != null && rejected != null) {
          replySink.accept(rejected);
        }
        return rejected;
      }
    }
    return L008KickWireAdapter.handlePacket(dao, session, packet, replySink);
  }

  public static void dispatchSimpleInfo(GameContext ctx, Session session, Packet packet) {
    if (ctx == null || session == null || packet == null) {
      return;
    }
    if (!isEnabled() || !L008RaidExpansionModule.isEnabled()) {
      P12WaveRouter.tryHandle(ctx, session, packet);
      return;
    }
    P12WaveStateDao dao = resolveDao(ctx.database());
    L008SimpleInfoAuthGuard.handleSimpleInfo(
        dao, session, packet, reply -> ctx.sendPacket(session, reply));
  }

  public static void dispatchAutoJoinDelay(GameContext ctx, Session session, Packet packet) {
    if (ctx == null || session == null || packet == null) {
      return;
    }
    if (!isEnabled() || !L008DisconnectDelayManager.isEnabled()) {
      P12WaveRouter.tryHandle(ctx, session, packet);
      return;
    }
    P12WaveStateDao dao = resolveDao(ctx.database());
    Map<String, Object> overrides = new LinkedHashMap<>();
    L008DisconnectDelayManager.handleAutoJoinDelay(dao, session.characterId(), session, overrides);
    Packet reply = P12BinaryWireCodec.encodeS2c(S2C_AUTO_JOIN_DELAY, overrides);
    if (reply != null) {
      ctx.sendPacket(session, reply);
    }
  }

  public static boolean beforeRaidPacket(
      P12WaveStateDao dao,
      int characterId,
      Session session,
      Packet packet,
      Map<String, Object> overrides) {
    if (!isEnabled() || dao == null || packet == null || overrides == null) {
      return false;
    }
    int opcode = packet.opcode();
    if (opcode == L008MemberPowerSanitizer.OP_UPDATE_MEMBER_INFO) {
      CharacterDao characterDao = new CharacterDao(dao.database());
      L008MemberPowerSanitizer.sanitizeAndDispatch(
          dao, characterDao, characterId, session, packet, overrides);
      return true;
    }
    if (L008AntiKickPolicyEngine.supports(opcode)) {
      return L008AntiKickPolicyEngine.tryIntercept(dao, characterId, session, packet, overrides);
    }
    if (opcode == RaidInstanceService.OP_AUTO_JOIN_DELAY && L008DisconnectDelayManager.isEnabled()) {
      L008DisconnectDelayManager.handleAutoJoinDelay(dao, characterId, session, overrides);
      return true;
    }
    return false;
  }

  public static boolean guardStageSettlementClaim(
      GameContext ctx,
      StageSettlementSync sync,
      Session session,
      byte[] payload,
      int activeRaidSerial) {
    P12WaveStateDao dao = ctx == null ? null : resolveDao(ctx.database());
    return guardStageSettlementClaim(ctx, dao, sync, session, payload, activeRaidSerial);
  }

  public static boolean guardStageSettlementClaim(
      GameContext ctx,
      P12WaveStateDao dao,
      StageSettlementSync sync,
      Session session,
      byte[] payload,
      int activeRaidSerial) {
    if (session == null) {
      return false;
    }
    if (!isEnabled()) {
      if (sync != null) {
        sync.claim(session, payload);
      }
      return true;
    }
    if (!L008SettlementClaimGuard.checkAliveOrReject(ctx, session)) {
      return false;
    }
    if (activeRaidSerial > 0 && dao != null) {
      L008RaidSettlementCoordinator coordinator = new L008RaidSettlementCoordinator(dao, ctx);
      return coordinator.guardStageSettlementClaim(sync, session, payload, activeRaidSerial);
    }
    if (sync != null) {
      sync.claim(session, payload);
    }
    return true;
  }

  public static boolean guardStageSettlementOpen(
      GameContext ctx,
      StageSettlementSync sync,
      Session session,
      int activeRaidSerial) {
    P12WaveStateDao dao = ctx == null ? null : resolveDao(ctx.database());
    return guardStageSettlementOpen(ctx, dao, sync, session, activeRaidSerial);
  }

  public static boolean guardStageSettlementOpen(
      GameContext ctx,
      P12WaveStateDao dao,
      StageSettlementSync sync,
      Session session,
      int activeRaidSerial) {
    if (session == null) {
      return false;
    }
    if (!isEnabled()) {
      if (sync != null) {
        sync.open(session);
      }
      return true;
    }
    if (!L008SettlementClaimGuard.checkAliveOrReject(ctx, session)) {
      return false;
    }
    if (activeRaidSerial > 0 && dao != null) {
      L008RaidSettlementCoordinator coordinator = new L008RaidSettlementCoordinator(dao, ctx);
      return coordinator.guardStageSettlementOpen(sync, session, activeRaidSerial);
    }
    if (sync != null) {
      sync.open(session);
    }
    return true;
  }

  public static int resolveActiveRaidSerial(Database db, Session session) {
    if (db == null || session == null || session.characterId() <= 0) {
      return 0;
    }
    P12WaveStateDao dao = resolveDao(db);
    var active = new L008RaidReviveStore(dao).findActiveRaidReadOnly(session.characterId());
    return active == null ? 0 : active.raidSerial();
  }

  public static synchronized void installEventListeners(Database db) {
    if (db == null) {
      return;
    }
    installEventListeners(resolveDao(db));
  }

  public static synchronized void installEventListeners(P12WaveStateDao dao) {
    if (dao == null) {
      return;
    }
    listenerDao = dao;
    L008RaidS2cBroadcaster.bindDao(dao);
    if (installedListener != null && RaidInstanceService.eventListener() == installedListener) {
      return;
    }
    RaidEventListener baseline = RaidInstanceService.eventListener();
    previousListener = baseline;
    RaidEventListener composite = event -> dispatchCompositeEvent(event, baseline);
    installedListener = composite;
    RaidInstanceService.setEventListener(composite);
  }

  public static synchronized void uninstallEventListeners() {
    if (installedListener != null && RaidInstanceService.eventListener() == installedListener) {
      RaidInstanceService.setEventListener(previousListener);
    }
    installedListener = null;
    previousListener = null;
    listenerDao = null;
  }

  public static void handleRevive(GameContext ctx, Session session, byte[] body) {
    if (ctx == null || session == null) {
      return;
    }
    if (!isEnabled()) {
      ReviveSync.handle(ctx, session, body);
      return;
    }
    L008RaidReviveCoordinator.handle(ctx, session, body);
  }

  public static void handleP12CombatReport(GameContext ctx, Session session, Packet packet) {
    if (packet == null) {
      return;
    }
    if (!isEnabled()) {
      P12CombatReports.handle(ctx, session, packet);
      return;
    }
    L008P12ReportGuard.handle(ctx, session, packet);
  }

  public static void onDisconnect(GameContext ctx, Session session) {
    if (ctx == null || session == null || ctx.database() == null) {
      return;
    }
    onDisconnect(resolveDao(ctx.database()), session);
  }

  public static void onDisconnect(P12WaveStateDao dao, Session session) {
    if (dao == null || session == null || session.characterId() <= 0) {
      return;
    }
    int characterId = session.characterId();
    if (!isEnabled()) {
      RaidInstanceService.onDisconnect(dao, characterId);
      return;
    }
    L008RaidS2cBroadcaster.unregisterSession(characterId);
    L008RebirthTokenRegistry.clear(session);
    boolean delayed = L008DisconnectDelayManager.onDisconnect(dao, characterId, "");
    if (!delayed) {
      RaidInstanceService.onDisconnect(dao, characterId);
    }
  }

  private static void dispatchCompositeEvent(RaidEvent event, RaidEventListener baseline) {
    if (event == null) {
      return;
    }
    P12WaveStateDao dao = listenerDao;
    if (isEnabled() && dao != null) {
      runIsolated("voteCoordinator", () -> L008TimeoutAndVoteCoordinator.handleRaidEvent(dao, event));
      runIsolated("delayReconciler", () -> L008DelayReconciler.handleRaidEvent(dao, event));
      runIsolated("s2cBroadcaster", () -> L008RaidS2cBroadcaster.handleRaidEvent(event));
      runIsolated("reviveCoordinator", () -> handleReviveLifecycleEvent(dao, event));
    }
    if (baseline != null) {
      runIsolated("baselineListener", () -> baseline.onEvent(event));
    }
  }

  private static void handleReviveLifecycleEvent(P12WaveStateDao dao, RaidEvent event) {
    RaidEventType type = event.type();
    if (type != RaidEventType.STARTED && type != RaidEventType.STAGE_ADVANCED) {
      return;
    }
    if (event.raidSerial() <= 0 || dao.database() == null) {
      return;
    }
    int phase = event.targetId() > 0 ? event.targetId() : 1;
    L008RaidReviveCoordinator coordinator = L008RaidReviveCoordinator.forDatabase(dao.database());
    L008RaidRevivePolicy policy = coordinator.policy();
    coordinator.initializeRaidPhase(
        event.raidSerial(), phase, policy.defaultRaidLimit(), policy.defaultPhaseLimit());
  }

  private static void runIsolated(String name, Runnable step) {
    try {
      step.run();
    } catch (RuntimeException failure) {
      log.warn("[l008-facade] listener={} failed: {}", name, failure.getMessage(), failure);
    }
  }

  private static Packet encodePolicyRejection(int c2sOpcode, int resultCode) {
    if (c2sOpcode == L008KickWireAdapter.OP_STD_KICK_MEMBER
        || c2sOpcode == L008KickWireAdapter.OP_LEGACY_KICK_MEMBER) {
      return L008KickWireAdapter.encodeKickReply(c2sOpcode, resultCode, 0L);
    }
    if (c2sOpcode == L008KickWireAdapter.OP_STD_ANSWER_KICK
        || c2sOpcode == L008KickWireAdapter.OP_LEGACY_ANSWER_KICK) {
      return L008KickWireAdapter.encodeAnswerKickReply(c2sOpcode, resultCode, 0, 0L);
    }
    return null;
  }

  private static GameContext extractContext(GameHandler handler) {
    if (handler == null || GAME_HANDLER_CTX_FIELD == null) {
      return null;
    }
    try {
      return (GameContext) GAME_HANDLER_CTX_FIELD.get(handler);
    } catch (IllegalAccessException failure) {
      throw new IllegalStateException("Unable to read GameHandler.ctx", failure);
    }
  }

  private static Field resolveGameHandlerCtxField() {
    try {
      Field field = GameHandler.class.getDeclaredField("ctx");
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException failure) {
      throw new ExceptionInInitializerError(failure);
    }
  }
}
