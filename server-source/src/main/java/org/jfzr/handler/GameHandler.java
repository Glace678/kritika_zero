// 【模块职责】接受游戏连接并经唯一上行表分派。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】身份交接先于业务查表；不要跳过会话归属检查。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
  private final Object switchEvictionLock = new Object();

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
      if (!evictDuplicateGameSessions(clientSession)) {
        return;
      }
      Session previous = this.ctx.sessions().claimAccountOwnership(clientSession);
      if (previous != null) {
        previous.revoke();
        closeChannelQuietly(previous);
        log.info(
            "[Game] 账号顶号踢旧 account={} newSession={} previousSession={}",
            clientSession.account(),
            clientSession.id(),
            previous.id());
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

  private boolean evictDuplicateGameSessions(Session clientSession) {
    String account = clientSession.account();
    if (account == null || account.isEmpty()) {
      return true;
    }
    Set<Session> evicted = new LinkedHashSet<>();
    synchronized (this.switchEvictionLock) {
      if (clientSession.isRevoked()) {
        closeChannelQuietly(clientSession);
        return false;
      }
      Session previous = this.activeGameSessions.put(account, clientSession);
      if (previous != null && previous != clientSession) {
        evicted.add(previous);
      }
      for (Session other : this.ctx.sessions().byStage(Stage.GAME)) {
        if (other != clientSession && account.equals(other.account())) {
          evicted.add(other);
        }
      }
      for (Session oldSession : evicted) {
        oldSession.revoke();
      }
    }
    for (Session oldSession : evicted) {
      log.warn(
          "[Game] Evicting duplicate game session account={} oldSession={} newSession={}",
          account,
          oldSession.id(),
          clientSession.id());
      closeChannelQuietly(oldSession);
    }
    return true;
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
        OpcodeCatalog::isPreCharacterAllowed,
        new Target<>("binary", Preparation.SESSION, FeatureCommandRouter::binaryRequest),
        new Target<>("unregistered", Preparation.SESSION, (h, s, p) -> FeatureCommandRouter.noteUnroutedInput(h, p)));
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
        (h, s, p) ->
            org.jfzr.economy.ChatSync.handleUseMegaphone(
                h.ctx, s, p, megaphoneVerifier(h.ctx.database(), h.ctx::sendPacket)),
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
    if (target == null || target.preparation() == Preparation.ISOLATED) {
      return;
    }
    dispatchTarget(session, packet, target, solo);
  }

  void dispatchTarget(
      Session session, Packet packet, Target<GameHandler> target, boolean solo) {
    int op = packet.opcode();
    if (target.requiresCharacter() && session.characterId() <= 0) {
      log.warn(
          "[Game] blocked pre-character packet route={} op={} session={} account={}",
          target.name(),
          packet.opcodeHex(),
          session.id(),
          session.account());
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
    } catch (Exception failure) {
      logRouteFailure(session, packet, target, failure);
      if (session.isRevoked()) {
        closeChannelQuietly(session);
      }
    }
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

  @Override
  public void onDisconnect(Session session) {
    if (session != null && !session.account().isEmpty()) {
      this.activeGameSessions.remove(session.account(), session);
    }
    boolean owned = this.ctx.sessions().releaseAccountOwnership(session);
    StageWarpPresence.forget(session);
    if (owned) {
      this.partyService.onDisconnect(session);
    }
    SessionGatewayRouter.onDisconnect(this, session, owned);
  }

  static record EntryRoute(String stage, String sector, boolean village) {}
}
