package org.jfzr.handler;

import java.util.Objects;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.feature.EquipmentActions;
import org.jfzr.feature.FeatureHandler;
import org.jfzr.feature.InventoryActions;
import org.jfzr.feature.P4FeatureRouter;
import org.jfzr.feature.SkillActions;
import org.jfzr.feature.p5.P5ProtocolRouter;
import org.jfzr.game.EnhanceSync;
import org.jfzr.game.GameContext;
import org.jfzr.game.GuildHandler;
import org.jfzr.game.MailInboxSync;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.QuestSync;
import org.jfzr.game.SessionSelectionSync;
import org.jfzr.game.StageServiceNpcSync;
import org.jfzr.game.StageSettlementSync;
import org.jfzr.game.TownShopSync;
import org.jfzr.game.TownTravelSync;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.handler.domain.DomainPacketSupport;
import org.jfzr.handler.domain.DungeonCombatDomainHandler;
import org.jfzr.handler.domain.InventorySkillDomainHandler;
import org.jfzr.handler.domain.RoleLifecycleDomainHandler;
import org.jfzr.handler.domain.StageDungeonDomainHandler;
import org.jfzr.handler.domain.StageLoadingDomainHandler;
import org.jfzr.handler.domain.StageSceneIdentityPublisher;
import org.jfzr.handler.domain.StageSectorReturnHandler;
import org.jfzr.handler.domain.TownSocialDomainHandler;
import org.jfzr.protocol.ClientUplinkTable;
import org.jfzr.protocol.FcaaProbe;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 游戏主服阶段（{@link Stage#GAME}）声明式分发外壳。
 * <p>保留与 {@code main} 100% 行为一致的鉴权、拦截链、65536 槽位 O(1) 操作码路由与异常防护，
 * 同时通过 {@link OpcodeDispatcher} 扩展钩子无侵入挂载 {@link P5ProtocolRouter}。
 */
public final class GameHandler implements StageHandler {
  private static final Logger log = LoggerFactory.getLogger(GameHandler.class);
  private static final int OP_SWITCH_CHANNEL = 46725;
  private static final int OP_STAGE_SERVICE_NPC = 50784;
  private static final int OP_FCAA_PROBE_TRIGGER = 4985;
  private static final boolean FCAA_PROBE = Boolean.parseBoolean(System.getProperty("jfzr.fcaaProbe", "false"));
  private static final long FCAA_PROBE_INTERVAL_MS = Long.getLong("jfzr.fcaaProbeIntervalMs", 5000L);

  private final GameContext ctx;
  private final DomainPacketSupport support;
  private final EquipmentActions equipmentActions;
  private final OpcodeDispatcher dispatcher;

  public GameHandler(GameContext context) {
    this.ctx = Objects.requireNonNull(context, "context");
    FeatureHandler features = context.features();
    InventoryActions inventoryActions = new InventoryActions(context);
    this.equipmentActions = new EquipmentActions(context);
    QuestSync questSync = new QuestSync(context);
    StageSettlementSync stageSettlement = new StageSettlementSync(context);

    this.support = new DomainPacketSupport(context, features, questSync);
    StageSceneIdentityPublisher identityPublisher = new StageSceneIdentityPublisher(this.support);
    StageSectorReturnHandler sectorReturnHandler =
        new StageSectorReturnHandler(this.support, identityPublisher, stageSettlement);
    RoleLifecycleDomainHandler roleLifecycleHandler =
        new RoleLifecycleDomainHandler(this.support, identityPublisher);
    StageDungeonDomainHandler stageDungeonHandler =
        new StageDungeonDomainHandler(this.support, identityPublisher);
    StageLoadingDomainHandler stageLoadingHandler =
        new StageLoadingDomainHandler(this.support, identityPublisher, sectorReturnHandler);
    DungeonCombatDomainHandler dungeonCombatHandler =
        new DungeonCombatDomainHandler(this.support, sectorReturnHandler);
    TownSocialDomainHandler townSocialHandler = new TownSocialDomainHandler(this.support);
    InventorySkillDomainHandler inventorySkillHandler =
        new InventorySkillDomainHandler(this.support, inventoryActions);

    OpcodeDispatcher.Builder builder = OpcodeDispatcher.builder(context);
    builder.addPreInterceptor(this::preDispatchIntercept);
    builder.addDomainInterceptor(this::domainSubsystemIntercept);
    roleLifecycleHandler.registerRoutes(builder);
    stageDungeonHandler.registerRoutes(builder);
    stageLoadingHandler.registerRoutes(builder);
    sectorReturnHandler.registerRoutes(builder);
    dungeonCombatHandler.registerRoutes(builder);
    townSocialHandler.registerRoutes(builder);
    inventorySkillHandler.registerRoutes(builder);
    builder.fallback(this::handleFallback);

    this.dispatcher = builder.build();
    this.dispatcher.registerExtensionRouter(P5ProtocolRouter::handle);
  }

  /** 返回当前游戏主服声明式操作码分发器实例。 */
  public OpcodeDispatcher dispatcher() {
    return this.dispatcher;
  }

  @Override
  public Stage stage() {
    return Stage.GAME;
  }

  @Override
  public void onConnect(Session session) {
    // The gateway handoff binds this connection; accepting a TCP socket is not authentication.
    this.ctx.sendWhoAreYou(session, 2);
  }

  @Override
  public void onPacket(Session session, Packet packet) {
    if (session.account().isEmpty()) {
      if (packet.opcode() != OP_SWITCH_CHANNEL || !this.ctx.loginFrames().claimSwitch(session, packet.body())) {
        log.warn("[Game] Invalid or expired channel transfer");
        session.channel().close();
        return;
      }
    } else if (packet.opcode() == OP_SWITCH_CHANNEL) {
      session.channel().close();
      return;
    }
    try (GameBatch.Scope ignored = GameBatch.forSession(this.ctx, session)) {
      this.dispatcher.dispatch(session, packet);
    } catch (Throwable err) {
      log.error(
          "[Game] ★处理 op=0x{} 抛异常（已吞掉，保持连接）: {}",
          Integer.toHexString(packet.opcode()).toUpperCase(),
          err.toString());
      log.error("[Game]   完整帧 hex={}", Hex.toHex(packet.body(), 0, packet.bodyLength()));
      for (StackTraceElement frame : err.getStackTrace()) {
        log.error("[Game]     at {}", frame);
      }
    }
  }

  @Override
  public void onDisconnect(Session session) {
    if (session != null) {
      session.leaveStageRoom();
    }
    log.info("[Game] 断开 {}", session);
    if (session != null && session.characterId() > 0) {
      try {
        this.ctx.progress().touchVillageOnExit((long) session.characterId(), session.currentStage(), session.villageEntry());
        log.info(
            "[Game]   退出已固化城镇：char={} 当前={} inVillage={}",
            session.characterId(), session.currentStage(), session.villageEntry());
      } catch (RuntimeException ex) {
        log.warn("[Game]   退出写城镇失败: {}", ex.getMessage());
      }
    }
  }

  private boolean preDispatchIntercept(GameContext context, Session session, Packet packet) {
    if (P4FeatureRouter.handle(context, session, packet)) {
      return true;
    }
    if (!session.villageEntry() && LootPositionCodec.supports(packet.opcode())) {
      session.stageRoom().combat().observeMotion(session, packet);
    }
    VillageReturnSync.notePosition(session, packet);
    MonsterLootSync.notePosition(session, packet);
    if (EnhanceSync.handle(context, session, packet)) {
      return true;
    }
    if (TownShopSync.handle(context, session, packet)) {
      return true;
    }
    return EconomyPacketRouter.tryHandle(context, session, packet);
  }

  private boolean domainSubsystemIntercept(GameContext context, Session session, Packet packet) {
    if (SessionSelectionSync.onPacket(context, session, packet)) {
      return true;
    }
    if (MailInboxSync.onPacket(context, session, packet)) {
      return true;
    }
    if (TownTravelSync.onPacket(context, session, packet)) {
      return true;
    }
    if (new GuildHandler(context).handle(session, packet.opcode(), packet.body())) {
      return true;
    }
    if (packet.opcode() == OP_STAGE_SERVICE_NPC) {
      if (packet.bodyLength() == 0 || packet.bodyLength() == 3) {
        var tower = session.stageRoom().combat().tower();
        if (tower == null) {
          StageServiceNpcSync.publish(context, session);
        } else {
          tower.publishService(context, session);
        }
      }
      return true;
    }
    if (new SkillActions(context).onPacket(session, packet)) {
      return true;
    }
    if (this.equipmentActions.onPacket(session, packet)) {
      return true;
    }
    if (!session.keepAliveStarted()) {
      session.keepAliveStarted(true);
      context.startKeepAlive(session);
    }
    if (FCAA_PROBE && packet.opcode() == OP_FCAA_PROBE_TRIGGER) {
      long now = System.currentTimeMillis();
      if (now - session.diagnosticProbeMillis() >= FCAA_PROBE_INTERVAL_MS) {
        session.diagnosticProbeMillis(now);
        byte[] probeBytes = FcaaProbe.build();
        context.sendRaw(session, probeBytes);
        log.info("[Game] ★FCAA 探针已下发（{}）", FcaaProbe.describe(probeBytes));
      }
    }
    this.support.dumpUplink(packet.opcode(), packet.body());
    return false;
  }

  private void handleFallback(GameContext context, Session session, Packet packet) {
    int opcode = packet.opcode();
    if (ClientUplinkTable.known(opcode)) {
      int disposition = ClientUplinkTable.disposition(opcode);
      log.info(
          "[Game] 已登记上行 op=0x{} [{}] 处置={} len={} body={}",
          Integer.toHexString(opcode).toUpperCase(),
          ClientUplinkTable.name(opcode),
          disposition == 1 ? "需应答" : "只记录",
          packet.bodyLength(),
          Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 48)));
      log.debug("[Game]   备注: {}", ClientUplinkTable.note(opcode));
    } else {
      context.recordUnhandledOpcode(opcode);
      this.support.dumpUplink(opcode, packet.body());
      log.info(
          "[Game] 未实现 op=0x{} len={} body={}",
          Integer.toHexString(opcode).toUpperCase(),
          packet.bodyLength(),
          Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 80)));
    }
  }
}
