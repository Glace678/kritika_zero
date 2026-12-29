// 【模块职责】接受游戏连接并经唯一上行表分派。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】身份交接先于业务查表；不要跳过会话归属检查。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.feature.EquipmentActions;
import org.jfzr.feature.FeatureHandler;
import org.jfzr.feature.InventoryActions;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.SkillActions;
import org.jfzr.game.GameContext;
import org.jfzr.game.GuildHandler;
import org.jfzr.game.QuestSync;
import org.jfzr.game.StageSettlementSync;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Scope;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import static org.jfzr.handler.OpcodeCatalog.*;

public final class GameHandler implements StageHandler.DisconnectObserver {
  static final int INITIAL_SKILL_LEVEL = 1;
  static final int FIRST_SKILL_SLOT = 1;
  static final Logger log = LoggerFactory.getLogger(GameHandler.class);
  static final long ALL_LOAD_END_DELAY_MS = 50L;
  static final long TUTORIAL_A_FALLBACK_MS =
      Long.getLong("jfzr.tutorialAFallbackMs", 30000L);
  @Deprecated static final long TUTORIAL_A_DELAY_MS = 1500L;
  static final long JOIN_VILLAGE_FALLBACK_MS =
      Long.getLong("jfzr.joinVillageFallbackMs", 45000L);
  static final long JOIN_VILLAGE_DELAY_MS = Long.getLong("jfzr.joinVillageDelayMs", 6000L);
  final GameContext ctx;
  final FeatureHandler features;
  final InventoryActions inventoryActions;
  final EquipmentActions equipmentActions;
  final QuestSync questSync;
  final GuildHandler guild;
  final SkillActions skills;
  final StageSettlementSync stageSettlement;
  static final int CREATE_DEFAULT_LEVEL = 1;
  static final boolean EXTRA_SWITCH_FRAMES =
      Boolean.parseBoolean(System.getProperty("jfzr.extraSwitchFrames", "true"));
  static final boolean SWITCH_LOAD_END =
      Boolean.parseBoolean(System.getProperty("jfzr.switchLoadEnd", "true"));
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
  private final AtomicLong isolatedOpcodeHits = new AtomicLong();
  private final AtomicLong unregisteredOpcodeHits = new AtomicLong();
  private final OpcodeRateLimiter isolatedLogLimiter =
      new OpcodeRateLimiter(MAX_TRACKED_AUDIT_OPCODES);
  private final OpcodeRateLimiter unregisteredLogLimiter =
      new OpcodeRateLimiter(MAX_TRACKED_AUDIT_OPCODES);
  private final OpcodeRateLimiter unroutedDetailLimiter =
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
    if (clientSession.isRevoked()) {
      closeChannelQuietly(clientSession);
      return;
    }
    if (clientSession.account().isEmpty()) {
      if (packet.opcode() != OP_SWITCH_CHANNEL
          || !this.ctx.loginFrames().claimSwitch(clientSession, packet.body())) {
        log.warn("[Game] Invalid or expired channel transfer");
        closeChannelQuietly(clientSession);
        return;
      }
      if (rejectSuspendedSwitch(clientSession)) {
        return;
      }
      this.ctx.observeReturneeLogin(clientSession);
    } else if (packet.opcode() == OP_SWITCH_CHANNEL) {
      closeChannelQuietly(clientSession);
      return;
    }
    try (GameBatch.Scope scope = GameBatch.forSession(this.ctx, clientSession)) {
      this.handlePacket(clientSession, packet);
      if (org.jfzr.session.StageRoom.observationEnabled()) {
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

  private static void closeChannelQuietly(Session clientSession) {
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
          if (s.characterId() > 0) {
            Packet reply = h.endlessRift.handlePacket(h.ctx.database(), s.characterId(), p);
            if (reply != null) {
              h.ctx.sendPacket(s, reply);
            }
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
        (h, s, p) -> org.jfzr.economy.ChatSync.handleUseMegaphone(h.ctx, s, p, null),
        org.jfzr.economy.ChatSync.OP_USE_MEGAPHONE);
    index.game(
        "aoi.movement",
        (h, s, p) -> {
          h.villagePositions.onMovementUplink(s, p);
          if (p.opcode() == 0xA8B2) {
            org.jfzr.feature.P12CombatReports.handle(h.ctx, s, p);
          }
        },
        0x66DC, 0xA8B2, 0x1379);
  }

  public void handleSlashOrGmCommand(Session session, String raw) {
    if (session == null || raw == null || raw.isBlank()) {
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

  private void handlePacket(Session session, Packet packet) {
    int op = packet.opcode();
    boolean solo = ctx.database().solo().enabled();
    boolean expansion =
        solo
            && Phase9Wire.supports(op)
            && Boolean.parseBoolean(System.getProperty("jfzr.p9.endgame", "true"));
    var target = UPLINKS.resolve(op, solo, expansion);
    if (target == null) {
      return;
    }
    if (target.preparation() == Preparation.ISOLATED) {
      recordIsolatedOpcode(session, packet);
      return;
    }
    if (target.preparation() == Preparation.UNREGISTERED) {
      recordUnregisteredOpcode(session, packet, target);
      return;
    }
    try {
      if (target.preparation() != Preparation.IMMEDIATE) {
        TownServiceRouter.notePosition(this, session, packet);
      }
      if (solo && (op == 0xd20f || op == 0x67ee)) {
        EconomyPacketRouter.beforeStage(session);
      }
      if (target.preparation() == Preparation.SESSION) {
        SessionPreparation.prepareSession(this, session, packet);
      }
      target.action().run(this, session, packet);
    } catch (RuntimeException failure) {
      if (target.preparation() != Preparation.SESSION) {
        throw failure;
      }
      logRouteFailure(packet, target, failure);
    } catch (Exception failure) {
      logRouteFailure(packet, target, failure);
    }
  }

  private void logRouteFailure(Packet packet, Target<GameHandler> target, Exception failure) {
    log.error("[Game] route={} op={} size={}", target.name(), packet.opcodeHex(), packet.bodyLength(), failure);
  }

  long isolatedOpcodeHits() {
    return this.isolatedOpcodeHits.get();
  }

  long unregisteredOpcodeHits() {
    return this.unregisteredOpcodeHits.get();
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

  private void recordUnregisteredOpcode(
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
    try {
      target.action().run(this, session, packet);
    } catch (Exception failure) {
      logRouteFailure(packet, target, failure);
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
    StageWarpPresence.forget(session);
    this.partyService.onDisconnect(session);
    SessionGatewayRouter.onDisconnect(this, session);
  }

  static record EntryRoute(String stage, String sector, boolean village) {}
}
