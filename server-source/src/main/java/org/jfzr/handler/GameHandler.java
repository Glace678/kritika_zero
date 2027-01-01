// 【模块职责】接受游戏连接并经唯一上行表分派。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】身份交接先于业务查表；不要跳过会话归属检查。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.feature.EquipmentActions;
import org.jfzr.feature.FeatureHandler;
import org.jfzr.feature.InventoryActions;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.feature.SkillActions;
import org.jfzr.feature.SpecialAttackStateService;
import org.jfzr.game.GameContext;
import org.jfzr.game.GuildHandler;
import org.jfzr.game.QuestSync;
import org.jfzr.game.StageSettlementSync;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Scope;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.protocol.PlayerManagement;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.pvp.PartyMiniGameService;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.arena.autobattle.AutoBattleRooms;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import static org.jfzr.handler.OpcodeCatalog.*;

public final class GameHandler implements StageHandler.DisconnectObserver {
  static final Logger log = LoggerFactory.getLogger(GameHandler.class);
  final GameContext ctx;
  final FeatureHandler features;
  final InventoryActions inventoryActions;
  final EquipmentActions equipmentActions;
  final QuestSync questSync;
  final GuildHandler guild;
  final SkillActions skills;
  final StageSettlementSync stageSettlement;
  static final boolean EXTRA_SWITCH_FRAMES =
      Boolean.parseBoolean(System.getProperty("jfzr.extraSwitchFrames", "true"));
  static final boolean SECTOR_SWITCH_ENABLED =
      Boolean.parseBoolean(System.getProperty("jfzr.sectorSwitch", "true"));
  static final boolean WARP_UPLINK_LOG =
      Boolean.parseBoolean(System.getProperty("jfzr.warpUplinkLog", "true"));
  static final boolean OFFICIAL_ONLY =
      Boolean.parseBoolean(System.getProperty("jfzr.officialOnly", "false"));
  static final boolean FCAA_PROBE =
      Boolean.parseBoolean(System.getProperty("jfzr.fcaaProbe", "false"));
  static final long FCAA_PROBE_INTERVAL_MS =
      Long.getLong("jfzr.fcaaProbeIntervalMs", 5000L);
  static final long AUDIT_LOG_WINDOW_MS =
      Math.max(0L, Long.getLong("jfzr.audit.logWindowMs", 5000L));
  private static final int MAX_TRACKED_AUDIT_OPCODES = 256;
  static final String MAX_CONSECUTIVE_ROUTE_FAILURES_PROP =
      "jfzr.game.maxConsecutiveRouteFailures";
  private static final int DEFAULT_MAX_CONSECUTIVE_ROUTE_FAILURES = 5;
  private final AtomicLong isolatedOpcodeHits = new AtomicLong();
  private final AtomicLong unregisteredOpcodeHits = new AtomicLong();
  private final AtomicLong loadingGateBlockedHits = new AtomicLong();
  private final AtomicLong sceneBlockedHits = new AtomicLong();
  private final AtomicLong loadingGateViolations = new AtomicLong();
  private final OpcodeRateLimiter isolatedLogLimiter =
      new OpcodeRateLimiter(MAX_TRACKED_AUDIT_OPCODES);
  private final OpcodeRateLimiter unregisteredLogLimiter =
      new OpcodeRateLimiter(MAX_TRACKED_AUDIT_OPCODES);
  private final OpcodeRateLimiter loadingGateLogLimiter =
      new OpcodeRateLimiter(MAX_TRACKED_AUDIT_OPCODES);
  private final OpcodeRateLimiter sceneGateLogLimiter =
      new OpcodeRateLimiter(MAX_TRACKED_AUDIT_OPCODES);
  private final OpcodeRateLimiter loadingGateViolationLogLimiter =
      new OpcodeRateLimiter(MAX_TRACKED_AUDIT_OPCODES);
  private final OpcodeRateLimiter unroutedDetailLimiter =
      new OpcodeRateLimiter(MAX_TRACKED_AUDIT_OPCODES);
  private final OpcodeRateLimiter nonOwnerLogLimiter =
      new OpcodeRateLimiter(MAX_TRACKED_AUDIT_OPCODES);
  static final int NOTICE_LIST_TAG = 960289610;
  static final int QUEST_STATE_FIELD_TAG = 57287;
  static final int QUEST_STATE_CONTAINER_TAG = 52878;
  static final int NPC_FRAME_SERIAL_OFF = 58;
  final org.jfzr.net.aoi.SpatialAoiGrid.Scenes aoi =
      Boolean.parseBoolean(System.getProperty("jfzr.p9.aoi", "true"))
          ? new org.jfzr.net.aoi.SpatialAoiGrid.Scenes()
          : null;
  final org.jfzr.admin.SqliteWriteBatchEngine endgameLane;
  final VillagePositionStream villagePositions;
  final org.jfzr.feature.zenith.EndlessRiftSessionService endlessRift =
      new org.jfzr.feature.zenith.EndlessRiftSessionService();
  final org.jfzr.party.PartyRuntimeService partyService;
  private final ConcurrentHashMap<String, Session> activeGameSessions = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, AtomicInteger> consecutiveRouteFailures =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, EnvelopeSequenceState> envelopeSequences =
      new ConcurrentHashMap<>();

  private static final class EnvelopeSequenceState {
    boolean initialized;
    int lastRawByte;
    long unwrappedSerial;
    long lastAtMs;

    synchronized long[] nextTimestampAndSerial(int rawSeqByte) {
      long nowMs = Math.max(0L, System.currentTimeMillis());
      if (nowMs < lastAtMs) {
        nowMs = lastAtMs;
      }
      lastAtMs = nowMs;
      if (!initialized) {
        initialized = true;
        lastRawByte = rawSeqByte;
        unwrappedSerial = rawSeqByte;
        return new long[] {nowMs, unwrappedSerial};
      }
      int forwardDelta = (rawSeqByte - lastRawByte) & 0xFF;
      if (forwardDelta == 0) {
        return new long[] {nowMs, unwrappedSerial};
      }
      if (forwardDelta <= 128) {
        unwrappedSerial += forwardDelta;
        lastRawByte = rawSeqByte;
        return new long[] {nowMs, unwrappedSerial};
      }
      return new long[] {nowMs, unwrappedSerial - (256 - forwardDelta)};
    }
  }
  private final ConcurrentHashMap<String, Session> pendingHandovers = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Set<Session>> drainingByAccount = new ConcurrentHashMap<>();
  private final Object[] accountLocks = createAccountLocks(64);

  public GameHandler(GameContext inputCtx) {
    this(inputCtx, null);
  }

  public GameHandler(GameContext inputCtx, org.jfzr.admin.SqliteWriteBatchEngine lane) {
    this.endgameLane = lane;
    this.villagePositions = VillagePositionStream.configured(inputCtx);
    this.ctx = inputCtx;
    this.features = inputCtx.features();
    this.inventoryActions = new InventoryActions(inputCtx);
    this.equipmentActions = new EquipmentActions(inputCtx);
    this.questSync = new QuestSync(inputCtx);
    this.guild = new GuildHandler(inputCtx);
    this.skills = new SkillActions(inputCtx);
    this.stageSettlement = new StageSettlementSync(inputCtx);
    this.partyService = new org.jfzr.party.PartyRuntimeService(inputCtx);
    org.jfzr.economy.ChatSync.setPartyResolver(this.partyService::memberIdsOf);
    org.jfzr.fairplay.FairPlayBanStore.bindSessions(inputCtx.database(), inputCtx.sessions());
    org.jfzr.fairplay.FairPlayReportBridge.bindCaptchaIssuer(
        inputCtx.database(),
        session -> org.jfzr.feature.P12EventSessionService.issueCaptchaChallenge(inputCtx, session));
    SocialRuntimeBridge.bind(this);
  }

  @Override
  public Stage stage() {
    return Stage.GAME;
  }

  @Override
  public void onConnect(Session clientSession) {
    // The gateway handoff binds this connection; accepting a TCP socket is not authentication.
    this.ctx.sendWhoAreYou(clientSession, 2);
  }

  @Override
  public void onPacket(Session clientSession, Packet packet) {
    if (clientSession.isRevoked() || clientSession.shutdownRequested()) {
      closeChannelQuietly(clientSession);
      return;
    }
    if (clientSession.account().isEmpty()) {
      if (packet.opcode() != OP_SWITCH_CHANNEL
          || !this.ctx.loginFrames().claimSwitch(clientSession, packet.body())) {
        log.warn("[Game] Invalid or expired channel transfer");
        clientSession.revoke();
        closeChannelQuietly(clientSession);
        return;
      }
      resolveCanonicalAccount(clientSession);
      if (rejectSuspendedSwitch(clientSession)) {
        return;
      }
      if (!claimAccountSession(clientSession, packet)) {
        return;
      }
      try {
        this.ctx.observeReturneeLogin(clientSession);
      } catch (RuntimeException failure) {
        log.warn(
            "[Game] returnee login observation failed session={} account={}",
            sessionId(clientSession),
            sessionAccount(clientSession),
            failure);
        clientSession.revoke();
        closeChannelQuietly(clientSession);
        return;
      }
    } else if (packet.opcode() == OP_SWITCH_CHANNEL) {
      closeChannelQuietly(clientSession);
      return;
    }
    dispatchPacketInBatch(clientSession, packet);
  }

  private void dispatchPacketInBatch(Session clientSession, Packet packet) {
    try (GameBatch.Scope scope = GameBatch.forSession(this.ctx, clientSession)) {
      boolean succeeded = this.handlePacket(clientSession, packet);
      if (succeeded && org.jfzr.session.StageRoom.observationEnabled()) {
        clientSession.stageRoom().enableObservation();
      }
    }
  }

  private boolean rejectSuspendedSwitch(Session clientSession) {
    String remoteIp = extractRemoteIp(clientSession);
    var activeBan =
        org.jfzr.fairplay.FairPlayBanStore.activeBan(
            this.ctx.database(), clientSession.account(), 0L, remoteIp);
    if (activeBan == null) {
      return false;
    }
    log.warn(
        "[FairPlay] rejected suspended switch-channel account={} ip={} banId={} reason={}",
        clientSession.account(),
        remoteIp,
        activeBan.get("id"),
        activeBan.get("reason"));
    clientSession.revoke();
    closeChannelQuietly(clientSession);
    return true;
  }

  private static String extractRemoteIp(Session clientSession) {
    if (clientSession == null || clientSession.channel() == null) {
      return "";
    }
    var addr = clientSession.channel().remoteAddress();
    if (addr instanceof java.net.InetSocketAddress isa && isa.getAddress() != null) {
      return isa.getAddress().getHostAddress();
    }
    return "";
  }

  private static Object[] createAccountLocks(int stripes) {
    Object[] locks = new Object[stripes];
    for (int i = 0; i < stripes; i++) {
      locks[i] = new Object();
    }
    return locks;
  }

  static String normalizeAccountKey(String account) {
    return account == null ? "" : account.toLowerCase(Locale.ROOT);
  }

  private void resolveCanonicalAccount(Session session) {
    if (session == null
        || session.accountId() <= 0L
        || this.ctx == null
        || this.ctx.database() == null) {
      return;
    }
    long accountId = session.accountId();
    try (Connection connection = this.ctx.database().open();
        PreparedStatement select =
            connection.prepareStatement("SELECT login FROM account WHERE id = ? LIMIT 1")) {
      select.setLong(1, accountId);
      try (ResultSet rows = select.executeQuery()) {
        if (rows.next()) {
          String canonicalLogin = rows.getString(1);
          if (canonicalLogin != null && !canonicalLogin.isBlank()) {
            session.account(canonicalLogin);
            session.accountId(accountId);
          }
        }
      }
    } catch (SQLException failure) {
      log.warn(
          "[Game] canonical account lookup failed accountId={}: {}",
          accountId,
          failure.getMessage());
    }
  }

  private Object accountLock(String account) {
    String key = SessionManager.accountKey(account);
    return this.accountLocks[Math.floorMod(key.hashCode(), this.accountLocks.length)];
  }

  Session activeGameSession(String account) {
    String key = SessionManager.accountKey(account);
    if (key.isEmpty()) {
      return null;
    }
    return this.activeGameSessions.get(key);
  }

  boolean isActiveAccountOwner(Session session) {
    return session != null
        && !session.isRevoked()
        && this.ctx != null
        && this.ctx.sessions() != null
        && this.ctx.sessions().isActiveAccountOwner(session);
  }

  private boolean claimAccountSession(Session clientSession, Packet switchPacket) {
    String account = clientSession.account();
    String accountKey = SessionManager.accountKey(account);
    if (accountKey.isEmpty()) {
      return true;
    }
    Set<Session> syncEvicted = new LinkedHashSet<>();
    Set<Session> asyncEvicted = new LinkedHashSet<>();
    synchronized (accountLock(accountKey)) {
      if (clientSession.isRevoked()) {
        closeChannelQuietly(clientSession);
        return false;
      }
      Set<Session> evicted = collectDuplicateSessions(accountKey, clientSession);
      partitionAndRevokeSessions(accountKey, evicted, syncEvicted, asyncEvicted);
      if (clientSession.isRevoked()) {
        closeChannelQuietly(clientSession);
        return false;
      }
      if (asyncEvicted.isEmpty()) {
        completeOwnershipRegistration(accountKey, clientSession, syncEvicted);
      } else {
        this.pendingHandovers.put(accountKey, clientSession);
      }
      this.ctx.loginFrames().revokeSwitchTickets(account);
    }
    closeEvictedSessions(accountKey, clientSession, syncEvicted);
    if (asyncEvicted.isEmpty()) {
      return true;
    }
    dispatchAsyncEvictionDrain(accountKey, clientSession, switchPacket, asyncEvicted);
    return false;
  }

  private Set<Session> collectDuplicateSessions(String accountKey, Session clientSession) {
    Set<Session> evicted = new LinkedHashSet<>();
    Session tracked = this.activeGameSessions.get(accountKey);
    if (tracked != null && tracked != clientSession) {
      evicted.add(tracked);
    }
    Session pending = this.pendingHandovers.get(accountKey);
    if (pending != null && pending != clientSession) {
      evicted.add(pending);
    }
    Set<Session> draining = this.drainingByAccount.get(accountKey);
    if (draining != null) {
      for (Session other : draining) {
        if (other != clientSession) {
          evicted.add(other);
        }
      }
    }
    Session owned = this.ctx.sessions().activeAccountOwner(accountKey);
    if (owned != null && owned != clientSession) {
      evicted.add(owned);
    }
    long accountId = clientSession.accountId();
    for (Session other : this.ctx.sessions().byStage(Stage.GAME)) {
      if (other != clientSession && isSameAccount(accountKey, accountId, other)) {
        evicted.add(other);
      }
    }
    return evicted;
  }

  private static boolean isSameAccount(String account, long accountId, Session other) {
    if (account.equalsIgnoreCase(other.account())) {
      return true;
    }
    return accountId > 0L && accountId == other.accountId();
  }

  private void partitionAndRevokeSessions(
      String accountKey,
      Set<Session> evicted,
      Set<Session> syncEvicted,
      Set<Session> asyncEvicted) {
    for (Session oldSession : evicted) {
      runEvictStep("revoke", accountKey, oldSession, oldSession::revoke);
      runEvictStep(
          "remove_active_session",
          accountKey,
          oldSession,
          () -> {
            this.activeGameSessions.remove(accountKey, oldSession);
            String oldKey = SessionManager.accountKey(oldSession.account());
            if (!oldKey.isEmpty() && !oldKey.equals(accountKey)) {
              this.activeGameSessions.remove(oldKey, oldSession);
            }
          });
      runEvictStep(
          "remove_pending_handover",
          accountKey,
          oldSession,
          () -> this.pendingHandovers.remove(accountKey, oldSession));
      runEvictStep(
          "release_ownership",
          accountKey,
          oldSession,
          () -> this.ctx.sessions().releaseAccountOwnership(oldSession));
      if (shouldDrainOnOwnerEventLoop(oldSession)) {
        asyncEvicted.add(oldSession);
        this.drainingByAccount
            .computeIfAbsent(accountKey, ignored -> new LinkedHashSet<>())
            .add(oldSession);
      } else {
        syncEvicted.add(oldSession);
        runEvictStep(
            "clean_shared_state", accountKey, oldSession, () -> cleanEvictedSharedState(oldSession));
      }
    }
  }

  private void completeOwnershipRegistration(
      String account, Session clientSession, Set<Session> syncEvicted) {
    this.pendingHandovers.remove(account, clientSession);
    this.activeGameSessions.put(account, clientSession);
    Session displaced = this.ctx.sessions().claimAccountOwnership(clientSession);
    if (displaced != null && displaced != clientSession && syncEvicted.add(displaced)) {
      displaced.revoke();
      cleanEvictedSharedState(displaced);
    }
  }

  private void dispatchAsyncEvictionDrain(
      String account, Session newSession, Packet switchPacket, Set<Session> asyncEvicted) {
    AtomicInteger remaining = new AtomicInteger(asyncEvicted.size());
    Runnable onOneDrained =
        () -> {
          if (remaining.decrementAndGet() == 0) {
            scheduleFinishHandover(account, newSession, switchPacket);
          }
        };
    for (Session oldSession : asyncEvicted) {
      log.info(
          "[Game] 账号顶号踢旧 account={} newSession={} previousSession={}",
          account,
          newSession.id(),
          oldSession.id());
      submitDrainOnOwnerLoop(account, oldSession, onOneDrained);
    }
  }

  private void submitDrainOnOwnerLoop(String account, Session oldSession, Runnable onDrained) {
    Runnable drainTask =
        () -> {
          try {
            cleanEvictedSharedState(oldSession);
            closeChannelQuietly(oldSession);
          } finally {
            clearDrainingSession(account, oldSession);
            onDrained.run();
          }
        };
    var channel = oldSession.channel();
    var loop = channel == null ? null : channel.eventLoop();
    if (channel == null
        || !channel.isRegistered()
        || loop == null
        || loop.isShuttingDown()
        || loop.inEventLoop()) {
      drainTask.run();
      return;
    }
    try {
      loop.execute(drainTask);
    } catch (RejectedExecutionException closing) {
      drainTask.run();
    }
  }

  private void scheduleFinishHandover(String account, Session newSession, Packet switchPacket) {
    if (newSession.isRevoked() || !isChannelActive(newSession)) {
      abortPendingHandover(account, newSession);
      return;
    }
    var loop = newSession.channel().eventLoop();
    if (loop == null || loop.isShuttingDown()) {
      abortPendingHandover(account, newSession);
      return;
    }
    if (loop.inEventLoop()) {
      finishHandoverOnNewLoop(account, newSession, switchPacket);
      return;
    }
    try {
      loop.execute(() -> finishHandoverOnNewLoop(account, newSession, switchPacket));
    } catch (RejectedExecutionException closing) {
      abortPendingHandover(account, newSession);
    }
  }

  private void finishHandoverOnNewLoop(String account, Session newSession, Packet switchPacket) {
    Set<Session> displacedSessions = new LinkedHashSet<>();
    boolean activated = false;
    synchronized (accountLock(account)) {
      if (!newSession.isRevoked()
          && this.pendingHandovers.get(account) == newSession
          && isChannelActive(newSession)) {
        completeOwnershipRegistration(account, newSession, displacedSessions);
        activated = true;
      } else {
        this.pendingHandovers.remove(account, newSession);
      }
    }
    if (!activated) {
      newSession.revoke();
      closeChannelQuietly(newSession);
      return;
    }
    closeEvictedSessions(account, newSession, displacedSessions);
    this.ctx.observeReturneeLogin(newSession);
    dispatchPacketInBatch(newSession, switchPacket);
  }

  private void abortPendingHandover(String account, Session newSession) {
    synchronized (accountLock(account)) {
      this.pendingHandovers.remove(account, newSession);
    }
    newSession.revoke();
    closeChannelQuietly(newSession);
  }

  private void clearDrainingSession(String account, Session oldSession) {
    synchronized (accountLock(account)) {
      Set<Session> draining = this.drainingByAccount.get(account);
      if (draining != null) {
        draining.remove(oldSession);
        if (draining.isEmpty()) {
          this.drainingByAccount.remove(account, draining);
        }
      }
    }
  }

  private static void closeEvictedSessions(
      String account, Session newSession, Set<Session> evicted) {
    for (Session oldSession : evicted) {
      log.info(
          "[Game] 账号顶号踢旧 account={} newSession={} previousSession={}",
          account,
          newSession.id(),
          oldSession.id());
      closeChannelQuietly(oldSession);
    }
  }

  private static boolean shouldDrainOnOwnerEventLoop(Session oldSession) {
    if (oldSession == null) {
      return false;
    }
    var channel = oldSession.channel();
    if (channel == null || !channel.isRegistered() || !channel.isActive()) {
      return false;
    }
    var loop = channel.eventLoop();
    return loop != null && !loop.isShuttingDown() && !loop.inEventLoop();
  }

  private static boolean isChannelActive(Session session) {
    return session != null && session.channel() != null && session.channel().isActive();
  }

  private void cleanEvictedSharedState(Session oldSession) {
    clearConsecutiveRouteFailures(oldSession);
    if (!oldSession.tryMarkSharedStateCleaned()) {
      return;
    }
    String account = sessionAccount(oldSession);
    runEvictStep(
        "cleanup_online_modes",
        account,
        oldSession,
        () -> cleanupOnlineModesOnDisconnect(oldSession));
    runEvictStep(
        "unbind_active_character",
        account,
        oldSession,
        () -> SessionGatewayRouter.unbindActiveCharacter(this, oldSession));
  }

  private static void runEvictStep(
      String step, String account, Session session, Runnable action) {
    try {
      action.run();
    } catch (RuntimeException failure) {
      log.warn(
          "[Game] eviction step failed step={} account={} session={} characterId={} error={}",
          step,
          account,
          sessionId(session),
          session == null ? -1 : session.characterId(),
          failure.getMessage());
    }
  }

  static void closeChannelQuietly(Session clientSession) {
    if (clientSession != null && clientSession.channel() != null) {
      clientSession.channel().close();
    }
  }
  private static final UnifiedOpcodeDispatcher<GameHandler> UPLINKS = buildRoutes();

  static UnifiedOpcodeDispatcher<GameHandler> buildRoutes() {
    var index = new UnifiedOpcodeDispatcher.Builder<GameHandler>(P12WaveRouter::isRedlineOpcode);
    FeatureCommandRouter.bindFeatures(index);
    SessionGatewayRouter.bindSessions(index);
    FeatureCommandRouter.bindProgression(index);
    StageLifecycleRouter.register(index);
    CombatActionRouter.register(index);
    TownServiceRouter.bindInventory(index);
    bindPhaseCEAndCombatRoutes(index);
    return index.freeze(
        P12BinaryWireCodec::supportsC2s,
        OpcodeCatalog::isPreCharacterAllowed,
        OpcodeCatalog::isAllowedDuringLoading,
        new Target<>("binary", Preparation.SESSION, FeatureCommandRouter::binaryRequest),
        new Target<>("unregistered", Preparation.UNREGISTERED, FeatureCommandRouter::noteUnroutedInput));
  }

  private static void bindPhaseCEAndCombatRoutes(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.game(
        "combat.statusBuffAction",
        (h, s, p) -> org.jfzr.feature.P12CombatReports.handle(h.ctx, s, p),
        2408, 26505, 55910, 46357, 55286, 13521, 23207, 47072, 63800, 56416,
        3165, 27871, 60248, 42293, 27432, 59922,
        1345, 5544, 30711, 61218, 64824, 48911, 4372,
        32596);
    index.game(
        "endgame.rift",
        (h, s, p) -> {
          Packet reply = h.endlessRift.handlePacket(h.ctx.database(), s.characterId(), p);
          if (reply != null) {
            h.ctx.sendPacket(s, reply);
          }
        },
        org.jfzr.feature.zenith.EndlessRiftSessionService.OP_RIFT_ENTER,
        org.jfzr.feature.zenith.EndlessRiftSessionService.OP_RIFT_MOVE,
        org.jfzr.feature.zenith.EndlessRiftSessionService.OP_RIFT_PROGRESS,
        org.jfzr.feature.zenith.EndlessRiftSessionService.OP_RIFT_CLAIM_REWARD,
        org.jfzr.feature.zenith.EndlessRiftSessionService.OP_RIFT_STATUS,
        org.jfzr.feature.zenith.EndlessRiftSessionService.OP_RIFT_EXIT);
    index.game(
        "social.party",
        (h, s, p) -> h.partyService.handle(s, p),
        org.jfzr.party.PartyModels.PARTY_C2S_OPCODES.stream().mapToInt(Integer::intValue).toArray());
    index.game(
        "social.megaphone",
        (h, s, p) ->
            org.jfzr.economy.ChatSync.handleUseMegaphone(
                h.ctx, s, p, megaphoneVerifier(h.ctx.database(), h.ctx::sendPacket)),
        org.jfzr.economy.ChatSync.OP_USE_MEGAPHONE);
    index.game(
        "aoi.movement",
        GameHandler::handleAoiMovement,
        0x66DC, 0xA8B2, 0x1379);
  }

  private void handleAoiMovement(Session session, Packet packet) {
    org.jfzr.data.Database db = ctx == null ? null : ctx.database();
    java.util.function.BiConsumer<Session, Packet> pullback =
        ctx == null
            ? null
            : (s, pkt) -> {
              if (s.channel() != null) {
                ctx.sendPacket(s, pkt);
              }
            };
    checkAndDispatchAoiMovement(db, session, packet, villagePositions, pullback);
  }

  public static boolean checkAndDispatchAoiMovement(
      org.jfzr.data.Database db,
      Session session,
      Packet packet,
      VillagePositionStream villagePositions,
      java.util.function.BiConsumer<Session, Packet> pullbackSender) {
    if (session == null || packet == null) {
      return false;
    }
    float[] pos = null;
    long clientTs = -1L;
    boolean validDecode = false;
    int opcode = packet.opcode();
    try {
      byte[] body = packet.body() == null ? new byte[0] : packet.body();
      if (opcode == org.jfzr.net.aoi.VillagePositionStream.OP_POSITION_SYNC) {
        var decoded = org.jfzr.net.aoi.VillagePositionStream.decodePositionSync(body);
        if (session.playerSerial() > 0 && decoded.serial() != session.playerSerial()) {
          return false;
        }
        pos = new float[] {decoded.x(), decoded.y(), decoded.z()};
        clientTs = Integer.toUnsignedLong(decoded.timeStamp());
        validDecode = true;
      } else if (opcode == org.jfzr.net.aoi.VillagePositionStream.OP_ACTION_SYNC) {
        var decoded = org.jfzr.net.aoi.VillagePositionStream.decodeActionSync(body);
        if (session.playerSerial() > 0 && decoded.serial() != session.playerSerial()) {
          return false;
        }
        pos = new float[] {decoded.x(), decoded.y(), decoded.z()};
        clientTs = Integer.toUnsignedLong(decoded.clientTime());
        validDecode = true;
      } else if (opcode == org.jfzr.net.aoi.VillagePositionStream.OP_DIRECTION_SYNC) {
        var decoded = org.jfzr.net.aoi.VillagePositionStream.decodeDirectionSync(body);
        if (session.playerSerial() > 0 && decoded.serial() != session.playerSerial()) {
          return false;
        }
        pos = new float[] {decoded.x(), decoded.y(), decoded.z()};
        validDecode = true;
      }
    } catch (IllegalArgumentException badWire) {
      if (badWire.getMessage() != null && badWire.getMessage().contains("Nonfinite")) {
        org.jfzr.fairplay.FairPlayReportBridge.checkPosition(
            db, session, new float[] {Float.NaN, Float.NaN, Float.NaN}, -1L);
      }
      return false;
    }

    if (validDecode) {
      org.jfzr.fairplay.Signal signal =
          org.jfzr.fairplay.FairPlayReportBridge.checkPosition(db, session, pos, clientTs);
      if (!signal.allowedEvent() && org.jfzr.fairplay.FairPlayReportBridge.enforceReportsEnabled()) {
        float[] lastValid = session.scenePosition();
        if (pullbackSender != null
            && lastValid != null
            && lastValid.length >= 3
            && session.playerSerial() > 0) {
          pullbackSender.accept(
              session,
              org.jfzr.net.aoi.VillagePositionStream.encodePositionSync(
                  session.playerSerial(), lastValid, (int) Math.max(0L, clientTs)));
        }
        return false;
      }
    }

    if (villagePositions != null) {
      villagePositions.onMovementUplink(session, packet);
    }
    if (opcode == org.jfzr.net.aoi.VillagePositionStream.OP_POSITION_SYNC && validDecode) {
      org.jfzr.feature.P12CombatReports.recordVerifiedPositionSync(session, pos, clientTs);
    }
    return true;
  }

  public static org.jfzr.economy.ChatSync.MegaphoneItemVerifier megaphoneVerifier(
      org.jfzr.data.Database db, java.util.function.BiConsumer<Session, Packet> packetSink) {
    return (sender, tab, slot) -> {
      if (sender == null || sender.characterId() <= 0) {
        return false;
      }
      org.jfzr.data.dao.ConsumableUseDao.Outcome outcome;
      try {
        outcome =
            new org.jfzr.data.dao.ConsumableUseDao(db)
                .consumeMegaphone(
                    (long) sender.characterId(),
                    tab,
                    slot,
                    sender.villageEntry(),
                    sender.combatPlayerHp() == 0.0);
        log.info(
            "[megaphone] char={} tab={} slot={} code={} effect={}",
            sender.characterId(),
            tab,
            slot,
            outcome.code(),
            outcome.effect());
      } catch (RuntimeException failure) {
        log.warn(
            "[megaphone] consume failed char={} tab={} slot={}: {}",
            sender.characterId(),
            tab,
            slot,
            failure.getMessage());
        return false;
      }
      if (!outcome.ok()) {
        return false;
      }
      packetSink.accept(
          sender,
          new Packet(
              60812,
              org.jfzr.protocol.ConsumableUseCodec.used(outcome.before(), outcome.remaining())));
      return true;
    };
  }

  public void handleSlashOrGmCommand(Session session, String raw) {
    if (session == null) {
      return;
    }
    if (!ensureActiveOwner(session, "command", null)) {
      return;
    }
    if (raw == null || raw.isBlank()) {
      return;
    }
    if (session.characterId() <= 0) {
      log.warn(
          "[Game] blocked pre-character command session={} account={}",
          session.id(),
          session.account());
      return;
    }
    if (session.gate() != null && session.gate().isOpen()) {
      if (this.loadingGateLogLimiter.tryAcquire(
          -1, System.currentTimeMillis(), AUDIT_LOG_WINDOW_MS)) {
        log.warn(
            "[Game] blocked command during loading gate session={} account={}",
            session.id(),
            session.account());
      }
      return;
    }
    if (raw.trim().startsWith("/gm")) {
      try {
        org.jfzr.admin.LiveGmOperator.dispatchInGameGmCommand(session, raw);
      } catch (Exception failure) {
        log.warn("[gm] command rejected for session={}: {}", session.id(), failure.getMessage());
      }
      return;
    }
    org.jfzr.economy.ChatSync.dispatchSlashCommand(this.ctx, session, raw,
        (peer, channel, author, text, design) -> this.ctx.sendPacket(peer,
            org.jfzr.economy.ChatSync.encodeBroadcastToWorld(channel.name(), author, text, design, 0)));
  }

  private boolean handlePacket(Session session, Packet packet) {
    if (!ensureActiveOwner(session, "packet", packet)) {
      return false;
    }
    int op = packet.opcode();
    boolean solo = ctx.database().solo().enabled();
    boolean expansion =
        solo
            && Phase9Wire.supports(op)
            && Phase9GameplayRouter.isEnabled();
    var target = UPLINKS.resolve(op, solo, expansion);
    if (target == null) {
      return true;
    }
    if (target.preparation() == Preparation.ISOLATED) {
      recordIsolatedOpcode(session, packet);
      return true;
    }
    if ("binary".equals(target.name()) && !P12WaveRouter.isEnabled()) {
      recordIsolatedOpcode(session, packet);
      return true;
    }
    if (target.preparation() == Preparation.UNREGISTERED) {
      if (blockNonOwner(session, packet, target)) {
        return false;
      }
      if (blockDuringLoading(session, packet, target)) {
        return true;
      }
      return recordUnregisteredOpcode(session, packet, target);
    }
    return dispatchTarget(session, packet, target, solo);
  }

  private boolean blockNonOwner(Session session, Packet packet, Target<GameHandler> target) {
    return !ensureActiveOwner(session, target.name(), packet);
  }

  private boolean blockDuringLoading(Session session, Packet packet, Target<GameHandler> target) {
    if (session.gate() != null && session.gate().isOpen() && !target.allowDuringLoading()) {
      recordLoadingGateBlocked(session, packet, target);
      return true;
    }
    return false;
  }

  private boolean ensureActiveOwner(Session session, String routeName, Packet packet) {
    if (session != null
        && !session.isRevoked()
        && !session.shutdownRequested()
        && this.ctx.sessions().isActiveAccountOwner(session)) {
      return true;
    }
    int op = packet == null ? -1 : packet.opcode();
    if (this.nonOwnerLogLimiter.tryAcquire(op, System.currentTimeMillis(), AUDIT_LOG_WINDOW_MS)) {
      log.warn(
          "[Game] blocked non-owner packet route={} op={} session={} account={}",
          routeName,
          packet == null ? "none" : packet.opcodeHex(),
          sessionId(session),
          sessionAccount(session));
    }
    if (session != null) {
      session.revoke();
      closeChannelQuietly(session);
    }
    return false;
  }

  boolean dispatchTarget(
      Session session, Packet packet, Target<GameHandler> target, boolean solo) {
    int op = packet.opcode();
    if (!ensureActiveOwner(session, target.name(), packet)) {
      return false;
    }
    if (!OpcodeCatalog.isAllowedBeforeSecondPassword(op)
        && rejectIfSecondPasswordRequired(this, session, op, packet)) {
      return true;
    }
    var activeBan =
        org.jfzr.fairplay.FairPlayBanStore.checkLiveSessionBan(this.ctx.database(), session);
    if (activeBan != null) {
      log.warn(
          "[FairPlay] disconnected banned game session account={} charId={} route={} op={} banId={} reason={}",
          session.account(),
          session.characterId(),
          target.name(),
          packet.opcodeHex(),
          activeBan.get("id"),
          activeBan.get("reason"));
      session.revoke();
      closeChannelQuietly(session);
      return false;
    }
    if (target.requiresCharacter() && session.characterId() <= 0) {
      log.warn(
          "[Game] blocked pre-character packet route={} op={} session={} account={}",
          target.name(),
          packet.opcodeHex(),
          session.id(),
          session.account());
      return true;
    }
    boolean loadingOpen = session.gate() != null && session.gate().isOpen();
    if (blockOrDisconnectLoadingGate(session, packet, target)) {
      return !session.isRevoked();
    }
    if (blockDuringLoading(session, packet, target)) {
      return true;
    }
    org.jfzr.fairplay.Signal protocolSignal =
        checkRouteProtocolMessage(session, packet, target.name());
    if (shouldBlockProtocolSignal(protocolSignal)) {
      log.warn(
          "[FairPlay] blocked protocol violation kind={} route={} op={} charId={} session={} account={}",
          protocolSignal.kind(),
          target.name(),
          packet.opcodeHex(),
          session.characterId(),
          session.id(),
          session.account());
      return true;
    }
    ScenePolicy scenePolicy = OpcodeCatalog.scenePolicyFor(op, target.name());
    if (!scenePolicy.allows(session.villageEntry())) {
      recordSceneBlocked(session, packet, target, scenePolicy);
      return true;
    }
    if (isBlockedByPendingCaptcha(session, op, target.name())) {
      log.warn(
          "[FairPlay] blocked packet while captcha pending route={} op={} charId={} session={} account={}",
          target.name(),
          packet.opcodeHex(),
          session.characterId(),
          session.id(),
          session.account());
      return true;
    }
    try {
      if (target.preparation() != Preparation.IMMEDIATE
          && session.characterId() > 0
          && !loadingOpen) {
        TownServiceRouter.notePosition(this, session, packet);
      }
      if (solo && shouldClearRebuyBeforeStage(session, packet)) {
        EconomyPacketRouter.beforeStage(session);
      }
      if (target.preparation() == Preparation.SESSION) {
        SessionPreparation.prepareSession(this, session, packet);
      }
      target.action().run(this, session, packet);
      clearConsecutiveRouteFailures(session);
      return true;
    } catch (Exception failure) {
      handleRouteFailure(session, packet, target, loadingOpen, failure);
      return false;
    }
  }

  private void handleRouteFailure(
      Session session,
      Packet packet,
      Target<GameHandler> target,
      boolean gateWasOpen,
      Exception failure) {
    if (!gateWasOpen && session.gate() != null && session.gate().isOpen()) {
      session.gate().discard("route exception rollback");
    }
    logRouteFailure(session, packet, target, failure);
    int failures = recordConsecutiveRouteFailure(session);
    int threshold = maxConsecutiveRouteFailures();
    if (failures >= threshold) {
      log.warn(
          "[Game] route failure circuit breaker tripped route={} op={} session={} account={} failures={} threshold={}",
          target.name(),
          packet.opcodeHex(),
          session.id(),
          session.account(),
          failures,
          threshold);
      session.revoke();
    }
    if (session.isRevoked()) {
      clearConsecutiveRouteFailures(session);
      closeChannelQuietly(session);
    }
  }

  static int maxConsecutiveRouteFailures() {
    return Math.max(
        1,
        Integer.getInteger(
            MAX_CONSECUTIVE_ROUTE_FAILURES_PROP, DEFAULT_MAX_CONSECUTIVE_ROUTE_FAILURES));
  }

  int consecutiveRouteFailures(Session session) {
    if (session == null || session.id() == null) {
      return 0;
    }
    AtomicInteger counter = this.consecutiveRouteFailures.get(session.id());
    return counter == null ? 0 : counter.get();
  }

  private int recordConsecutiveRouteFailure(Session session) {
    if (session == null || session.id() == null) {
      return 0;
    }
    return this.consecutiveRouteFailures
        .computeIfAbsent(session.id(), ignored -> new AtomicInteger())
        .incrementAndGet();
  }

  private void clearConsecutiveRouteFailures(Session session) {
    if (session != null && session.id() != null) {
      this.consecutiveRouteFailures.remove(session.id());
      this.envelopeSequences.remove(session.id());
    }
  }

  private static boolean shouldClearRebuyBeforeStage(Session session, Packet packet) {
    if (session.characterId() <= 0) {
      return false;
    }
    int op = packet.opcode();
    if (op == OP_STAGE_ENTER_MID) {
      return StartStagePacket.parse(packet.body()) != null;
    }
    if (op == OP_STAGE_ENTER) {
      boolean hasStage = session.currentStage() != null && !session.currentStage().isBlank();
      boolean hasRunId = session.dungeonRunId() != null && !session.dungeonRunId().isBlank();
      boolean hasTower =
          session.stageRoom() != null
              && session.stageRoom().combat() != null
              && session.stageRoom().combat().hasTower();
      return !hasStage && !hasRunId && !hasTower;
    }
    return false;
  }

  static boolean rejectIfSecondPasswordRequired(
      GameHandler game, Session session, int opcode, Packet packet) {
    if (session == null
        || !session.secondPasswordRequired()
        || session.secondPasswordAuthenticated()) {
      return false;
    }
    log.warn(
        "[Game] blocked packet before second password auth op=0x{} session={} account={}",
        Integer.toHexString(opcode).toUpperCase(),
        sessionId(session),
        sessionAccount(session));
    sendSecondPasswordRejectedReply(game, session, opcode, packet);
    return true;
  }

  private static void sendSecondPasswordRejectedReply(
      GameHandler game, Session session, int opcode, Packet packet) {
    if (game == null || game.ctx == null) {
      return;
    }
    byte[] body = packet == null ? null : packet.body();
    switch (opcode) {
      case OP_SELECT_PLAYER -> {
        String playerId = RoleSelection.firstWString(body);
        Packet reply =
            NativeScalarCodec.encode(
                F_SELECT_PLAYER,
                Map.of("Result", 1L, "PlayerId", playerId, "BlockExpiration", 0L));
        game.ctx.sendPacket(session, reply);
      }
      case OP_CREATE_PLAYER ->
          game.ctx.sendPacket(session, new Packet(F_CREATE_PLAYER, CreateReplyBuilder.buildNg(6)));
      case OP_DELETE_PLAYER -> CharacterLifecycle.replyDelete(game, session, false, null);
      case OP_RESTORE_PLAYER ->
          CharacterLifecycle.replyRestore(
              game, session, false, PlayerManagement.readLeadingWString(body));
      default -> {}
    }
  }

  private static boolean isBlockedByPendingCaptcha(Session session, int opcode, String routeName) {
    if (session == null || session.characterId() <= 0) {
      return false;
    }
    if (!org.jfzr.feature.P12EventSessionService.hasPendingCaptcha(session.characterId())) {
      return false;
    }
    return !isCaptchaWhitelistedRoute(opcode, routeName);
  }

  private static boolean isCaptchaWhitelistedRoute(int opcode, String routeName) {
    if (opcode == org.jfzr.feature.P12EventSessionService.OP_VALIDATE_CAPTCHA
        || opcode == org.jfzr.feature.P12EventSessionService.OP_ISSUE_CAPTCHA
        || opcode == OP_REQUEST_SERVER_TIME
        || opcode == OP_LOGOFF
        || opcode == 0x0A45
        || opcode == 0xE349) {
      return true;
    }
    if (routeName == null) {
      return false;
    }
    return switch (routeName) {
      case "gateway.clock", "gateway.logoff", "gateway.list", "gateway.confirm" -> true;
      default -> false;
    };
  }

  private boolean shouldBlockProtocolSignal(org.jfzr.fairplay.Signal signal) {
    if (signal == null || signal.allowedEvent()) {
      return false;
    }
    return signal.hard()
        || org.jfzr.fairplay.FairPlayReportBridge.isEnforceEnabled(this.ctx.database());
  }

  private org.jfzr.fairplay.Signal checkRouteProtocolMessage(
      Session session, Packet packet, String routeName) {
    org.jfzr.fairplay.EconomyAndProtocolValidator.Scene required =
        requiredProtocolScene(packet.opcode(), routeName);
    if (required == null) {
      return org.jfzr.fairplay.Signal.OK;
    }
    org.jfzr.fairplay.EconomyAndProtocolValidator.Scene actual =
        (session.villageEntry() || session.stageRoom() == null)
            ? org.jfzr.fairplay.EconomyAndProtocolValidator.Scene.TOWN
            : org.jfzr.fairplay.EconomyAndProtocolValidator.Scene.STAGE;
    int rawSeqByte = org.jfzr.protocol.NativeRequestEnvelope.sequenceByteIfValid(packet);
    if (rawSeqByte >= 0 && session.id() != null) {
      EnvelopeSequenceState seqState =
          this.envelopeSequences.computeIfAbsent(session.id(), ignored -> new EnvelopeSequenceState());
      long[] tsAndSerial = seqState.nextTimestampAndSerial(rawSeqByte);
      return org.jfzr.fairplay.FairPlayReportBridge.checkProtocolMessage(
          this.ctx.database(),
          session,
          tsAndSerial[0],
          tsAndSerial[1],
          actual,
          required,
          packet.bodyLength(),
          4096L);
    }
    return org.jfzr.fairplay.FairPlayReportBridge.checkProtocolMessage(
        this.ctx.database(), session, actual, required, packet.bodyLength(), 4096L);
  }

  private static org.jfzr.fairplay.EconomyAndProtocolValidator.Scene requiredProtocolScene(
      int opcode, String routeName) {
    if (routeName == null) {
      return null;
    }
    return switch (routeName) {
      case "economy.order",
          "character.bank",
          "economy.shop",
          "economy.enhance",
          "economy.dye",
          "economy.catalog",
          "endgame.Market",
          "endgame.Fishing",
          "endgame.Plant",
          "endgame.Collection",
          "endgame.Force",
          "town.travel" ->
          org.jfzr.fairplay.EconomyAndProtocolValidator.Scene.TOWN;
      case "combat.statusBuffAction",
          "endgame.rift",
          "combat.cast",
          "combat.report",
          "combat.contact",
          "combat.revive",
          "stage.reward",
          "stage.clear",
          "stage.wave",
          "stage.sector",
          "stage.destroy",
          "stage.gate",
          "stage.tower" ->
          org.jfzr.fairplay.EconomyAndProtocolValidator.Scene.STAGE;
      case "inventory.move",
          "inventory.pickup",
          "inventory.package",
          "inventory.change",
          "feature.request" ->
          org.jfzr.fairplay.EconomyAndProtocolValidator.Scene.ANY;
      default -> {
        ScenePolicy policy = OpcodeCatalog.scenePolicyFor(opcode, routeName);
        if (policy == ScenePolicy.TOWN_ONLY) {
          yield org.jfzr.fairplay.EconomyAndProtocolValidator.Scene.TOWN;
        }
        if (policy == ScenePolicy.DUNGEON_ONLY) {
          yield org.jfzr.fairplay.EconomyAndProtocolValidator.Scene.STAGE;
        }
        yield null;
      }
    };
  }

  private void logRouteFailure(
      Session session, Packet packet, Target<GameHandler> target, Exception failure) {
    log.error(
        "[Game] route={} prep={} op={} session={} account={} size={}",
        target.name(),
        target.preparation(),
        packet.opcodeHex(),
        session.id(),
        session.account(),
        packet.bodyLength(),
        failure);
  }

  long isolatedOpcodeHits() {
    return this.isolatedOpcodeHits.get();
  }

  long unregisteredOpcodeHits() {
    return this.unregisteredOpcodeHits.get();
  }

  long loadingGateBlockedHits() {
    return this.loadingGateBlockedHits.get();
  }

  long sceneBlockedHits() {
    return this.sceneBlockedHits.get();
  }

  private void recordSceneBlocked(
      Session session, Packet packet, Target<GameHandler> target, ScenePolicy policy) {
    long hits = this.sceneBlockedHits.incrementAndGet();
    if (this.sceneGateLogLimiter.tryAcquire(
        packet.opcode(), System.currentTimeMillis(), AUDIT_LOG_WINDOW_MS)) {
      log.warn(
          "[Game] blocked wrong-scene packet route={} op={} policy={} inTown={} session={} account={} hits={}",
          target.name(),
          packet.opcodeHex(),
          policy,
          session.villageEntry(),
          sessionId(session),
          sessionAccount(session),
          hits);
    }
  }

  long loadingGateViolations() {
    return this.loadingGateViolations.get();
  }

  private boolean blockOrDisconnectLoadingGate(
      Session session, Packet packet, Target<GameHandler> target) {
    var gate = session.gate();
    if (gate == null) {
      return false;
    }
    boolean gateOpen = gate.isOpen();
    if (gate.expired() || gate.overflowed()) {
      closeLoadingGateViolation(session, packet, target, gate.overflowed() ? "overflow" : "timeout");
      return true;
    }
    if (gateOpen && !target.allowDuringLoading()) {
      recordLoadingGateBlocked(session, packet, target);
      return true;
    }
    return false;
  }

  private void closeLoadingGateViolation(
      Session session, Packet packet, Target<GameHandler> target, String reason) {
    long hits = this.loadingGateViolations.incrementAndGet();
    if (this.loadingGateViolationLogLimiter.tryAcquire(
        packet.opcode(), System.currentTimeMillis(), AUDIT_LOG_WINDOW_MS)) {
      log.warn(
          "[Game] closing session due to loading gate {} route={} op={} session={} account={} hits={}",
          reason,
          target.name(),
          packet.opcodeHex(),
          sessionId(session),
          sessionAccount(session),
          hits);
    }
    session.revoke();
    closeChannelQuietly(session);
  }

  private void recordLoadingGateBlocked(
      Session session, Packet packet, Target<GameHandler> target) {
    long hits = this.loadingGateBlockedHits.incrementAndGet();
    if (this.loadingGateLogLimiter.tryAcquire(
        packet.opcode(), System.currentTimeMillis(), AUDIT_LOG_WINDOW_MS)) {
      log.warn(
          "[Game] blocked packet during loading gate route={} op={} session={} account={} hits={}",
          target.name(),
          packet.opcodeHex(),
          sessionId(session),
          sessionAccount(session),
          hits);
    }
  }

  boolean shouldLogUnroutedDetail(int opcode) {
    return this.unroutedDetailLimiter.tryAcquire(
        opcode, System.currentTimeMillis(), AUDIT_LOG_WINDOW_MS);
  }

  private void recordIsolatedOpcode(Session session, Packet packet) {
    long hits = this.isolatedOpcodeHits.incrementAndGet();
    if (this.isolatedLogLimiter.tryAcquire(
        packet.opcode(), System.currentTimeMillis(), AUDIT_LOG_WINDOW_MS)) {
      log.warn(
          "[Game] rejected isolated opcode op={} session={} account={} hits={}",
          packet.opcodeHex(),
          sessionId(session),
          sessionAccount(session),
          hits);
    }
  }

  private boolean recordUnregisteredOpcode(
      Session session, Packet packet, Target<GameHandler> target) {
    long hits = this.unregisteredOpcodeHits.incrementAndGet();
    if (this.unregisteredLogLimiter.tryAcquire(
        packet.opcode(), System.currentTimeMillis(), AUDIT_LOG_WINDOW_MS)) {
      log.warn(
          "[Game] rejected unregistered opcode op={} session={} account={} hits={}",
          packet.opcodeHex(),
          sessionId(session),
          sessionAccount(session),
          hits);
    }
    if (session == null || session.characterId() <= 0) {
      return true;
    }
    try {
      target.action().run(this, session, packet);
      return true;
    } catch (Exception failure) {
      logRouteFailure(session, packet, target, failure);
      return false;
    }
  }

  private static String sessionId(Session session) {
    return session == null ? "?" : session.id();
  }

  private static String sessionAccount(Session session) {
    return session == null ? "" : session.account();
  }

  private static final class OpcodeRateLimiter {
    private final int maxTracked;
    private final ConcurrentHashMap<Integer, AtomicLong> lastLogMsByOpcode =
        new ConcurrentHashMap<>();
    private final AtomicLong overflowLastLogMs = new AtomicLong(0L);

    private OpcodeRateLimiter(int maxTracked) {
      this.maxTracked = maxTracked;
    }

    boolean tryAcquire(int opcode, long nowMs, long windowMs) {
      AtomicLong slot = this.lastLogMsByOpcode.get(opcode);
      if (slot == null && this.lastLogMsByOpcode.size() < this.maxTracked) {
        slot = this.lastLogMsByOpcode.computeIfAbsent(opcode, ignored -> new AtomicLong(0L));
      }
      AtomicLong target = slot != null ? slot : this.overflowLastLogMs;
      while (true) {
        long prev = target.get();
        if (prev > 0L && nowMs - prev < windowMs) {
          return false;
        }
        if (target.compareAndSet(prev, nowMs)) {
          return true;
        }
      }
    }
  }

  @Override
  public void onDisconnect(Session session) {
    clearConsecutiveRouteFailures(session);
    org.jfzr.fairplay.FairPlayBanStore.clearSessionRecheck(session);
    if (session == null) {
      SessionGatewayRouter.onDisconnect(this, null, false);
      return;
    }
    String accountKey = SessionManager.accountKey(session.account());
    if (accountKey.isEmpty()) {
      boolean owned = this.ctx.sessions().releaseAccountOwnership(session);
      SessionGatewayRouter.onDisconnect(this, session, owned);
      return;
    }
    synchronized (accountLock(accountKey)) {
      this.pendingHandovers.remove(accountKey, session);
      boolean removedActive = this.activeGameSessions.remove(accountKey, session);
      boolean owned = this.ctx.sessions().releaseAccountOwnership(session);
      boolean shouldCleanSharedState = owned && session.tryMarkSharedStateCleaned();
      if ((removedActive || owned) && !session.switchPending()) {
        this.ctx.loginFrames().revokeSwitchTickets(session.account());
      }
      if (shouldCleanSharedState) {
        cleanupOnlineModesOnDisconnect(session);
      }
      SessionGatewayRouter.onDisconnect(this, session, shouldCleanSharedState);
    }
  }

  void cleanupOnlineModesOnDisconnect(Session session) {
    if (session == null || session.characterId() <= 0 || this.ctx == null || this.ctx.database() == null) {
      return;
    }
    int characterId = session.characterId();
    var lane = this.endgameLane != null
        ? this.endgameLane
        : P12WaveRouter.batchEngineFor(this.ctx.database());
    P12WaveStateDao dao = new P12WaveStateDao(this.ctx.database(), lane);
    runDisconnectCleanup("pvp", session, characterId, () -> PvpMatchService.onDisconnect(dao, characterId));
    runDisconnectCleanup("raid", session, characterId, () -> RaidInstanceService.onDisconnect(dao, characterId));
    runDisconnectCleanup("minigame", session, characterId, () -> PartyMiniGameService.onDisconnect(dao, characterId));
    runDisconnectCleanup("autobattle", session, characterId, () -> AutoBattleRooms.onDisconnect(dao, characterId));
    runDisconnectCleanup(
        "special_attack",
        session,
        characterId,
        () -> SpecialAttackStateService.resetActiveSession(dao, characterId, System.currentTimeMillis()));
    if (this.endlessRift != null) {
      runDisconnectCleanup(
          "endless_rift", session, characterId, () -> this.endlessRift.disconnectSession(characterId));
    }
    runDisconnectCleanup(
        "interactive_npc",
        session,
        characterId,
        () -> org.jfzr.feature.InteractiveNpcService.onDisconnect(session));
    runDisconnectCleanup(
        "auto_battle_state",
        session,
        characterId,
        () -> P12ProgressionMiscService.clearAutoBattleState(characterId));
    runDisconnectCleanup(
        "awakening_state",
        session,
        characterId,
        () -> Phase8GameplayRouter.clearAwakeningState(characterId));
  }

  private static void runDisconnectCleanup(
      String module, Session session, int characterId, Runnable action) {
    try {
      action.run();
    } catch (RuntimeException failure) {
      log.warn(
          "[Game] disconnect cleanup failed module={} session={} characterId={} error={}",
          module,
          sessionId(session),
          characterId,
          failure.getMessage());
    }
  }

  public static void clearStageLoadedMark(Session session) {
    StageLoadRouter.clearLoadedMark(session);
  }

  static record EntryRoute(String stage, String sector, boolean village) {}
}
