package org.jfzr.handler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Objects;
import java.util.function.BiPredicate;
import org.jfzr.feature.FeatureHandler;
import org.jfzr.feature.P4FeatureRouter;
import org.jfzr.game.GameContext;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.QuestSync;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.handler.domain.DungeonCombatDomainHandler;
import org.jfzr.handler.domain.InventorySkillDomainHandler;
import org.jfzr.handler.domain.RoleLifecycleDomainHandler;
import org.jfzr.handler.domain.StageDungeonDomainHandler;
import org.jfzr.handler.domain.TownSocialDomainHandler;
import org.jfzr.protocol.ClientUplinkTable;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.FramePrivacy;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.WarpGateTable;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 游戏主阶段（{@code Stage.GAME}）网络会话入口门面。
 * <p>负责连接握手、频道票据鉴权、写批次作用域封装与离线城镇持久化，并将业务协议通过声明式
 * {@link OpcodeDispatcher} 分发至 {@code org.jfzr.handler.domain.*} 高内聚业务域处理器。
 */
public final class GameHandler implements StageHandler {
  private static final Logger log = LoggerFactory.getLogger(GameHandler.class);
  private static final int OP_SWITCH_CHANNEL = 46725;

  private final GameContext context;
  private final FeatureHandler features;
  private final OpcodeDispatcher dispatcher;

  /**
   * 初始化游戏主处理器，绑定全局上下文资源并构建声明式操作码分发器。
   *
   * @param context 游戏全局上下文
   */
  public GameHandler(GameContext context) {
    this.context = Objects.requireNonNull(context, "context");
    CreateReplyBuilder.bind(context);
    WarpGateTable.bindResourceRoot(context.config().effectiveResourceRoot());
    this.features = context.features();

    QuestSync questSync = new QuestSync(context);
    RoleLifecycleDomainHandler roleDomain = new RoleLifecycleDomainHandler(context, this.features);
    TownSocialDomainHandler townDomain = new TownSocialDomainHandler(context, this.features, questSync);
    InventorySkillDomainHandler inventoryDomain = new InventorySkillDomainHandler(context, this.features);
    StageDungeonDomainHandler stageDomain = new StageDungeonDomainHandler(context, this.features, questSync);
    DungeonCombatDomainHandler combatDomain = new DungeonCombatDomainHandler(context, questSync, stageDomain);
    OpcodeDispatcher.Builder builder = OpcodeDispatcher.builder(context)
        .addPreInterceptor(this::interceptDiagnosticsAndP4)
        .addPreInterceptor(this::observePlayerMotion);
    roleDomain.register(builder);
    townDomain.register(builder);
    inventoryDomain.register(builder);
    stageDomain.register(builder);
    combatDomain.register(builder);
    builder.fallback(this::handleUnroutedPacket);
    this.dispatcher = builder.build();
    this.dispatcher.registerExtensionRouter(org.jfzr.feature.p5.P5ProtocolRouter::handle);
  }

  /**
   * 构建场景角色实体创建帧（0x1DD9 / 7641 {@code StageSystem::CreatePlayer}）。
   * <p>保留字面量 {@code new Packet(7641, ...)} 以满足 {@code frame_inventory.py} 静态目录扫描契约。
   *
   * @param body 角色场景帧序列化负载
   * @return 7641 协议包实例
   */
  public static Packet createStageActorPacket(byte[] body) {
    return new Packet(7641, body);
  }

  /** 返回内部声明式操作码分发器实例。 */
  public OpcodeDispatcher dispatcher() {
    return this.dispatcher;
  }

  /** 注册阶段扩展协议路由器钩子（供阶段 2 挂载 {@code S03} 的 {@code P5ProtocolRouter}）。 */
  public void registerExtensionRouter(OpcodeDispatcher.ExtensionRouter router) {
    this.dispatcher.registerExtensionRouter(router);
  }

  /** 注册双参数轻量阶段扩展协议路由器钩子。 */
  public void registerExtensionRouter(BiPredicate<Session, Packet> sessionRouter) {
    this.dispatcher.registerExtensionRouter(sessionRouter);
  }

  @Override
  public Stage stage() {
    return Stage.GAME;
  }

  @Override
  public void onConnect(Session session) {
    this.context.sendWhoAreYou(session, 2);
  }

  @Override
  public void onPacket(Session session, Packet packet) {
    if (session.account().isEmpty()) {
      if (packet.opcode() != OP_SWITCH_CHANNEL || !this.context.loginFrames().claimSwitch(session, packet.body())) {
        log.warn("[Game] Invalid or expired channel transfer");
        session.channel().close();
        return;
      }
    } else if (packet.opcode() == OP_SWITCH_CHANNEL) {
      session.channel().close();
      return;
    }
    try (GameBatch.Scope ignoredScope = GameBatch.forSession(this.context, session)) {
      this.dispatcher.dispatch(session, packet);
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
        this.context.progress().touchVillageOnExit((long) session.characterId(), session.currentStage(), session.villageEntry());
      } catch (RuntimeException exitError) {
        log.warn("[Game] 记录离线城镇状态失败: {}", exitError.getMessage());
      }
    }
  }

  private boolean interceptDiagnosticsAndP4(GameContext activeContext, Session session, Packet packet) {
    this.dumpUplink(packet.opcode());
    return P4FeatureRouter.handle(activeContext, session, packet);
  }

  private boolean observePlayerMotion(GameContext ignoredContext, Session session, Packet packet) {
    if (!session.villageEntry() && LootPositionCodec.supports(packet.opcode())) {
      session.stageRoom().combat().observeMotion(session, packet);
    }
    VillageReturnSync.notePosition(session, packet);
    MonsterLootSync.notePosition(session, packet);
    return false;
  }

  private void handleUnroutedPacket(GameContext activeContext, Session session, Packet packet) {
    if (!this.features.onUplink(session, packet)) {
      if (!ClientUplinkTable.known(packet.opcode())) {
        activeContext.recordUnhandledOpcode(packet.opcode());
      }
    }
  }

  private void dumpUplink(int opcode) {
    if (!Boolean.getBoolean("jfzr.diagnostics.frames") || FramePrivacy.sensitive(opcode)) {
      return;
    }
    try {
      Path dumpDirectory = Paths.get("docs", "uplink_dump");
      Files.createDirectories(dumpDirectory);
    } catch (Exception ignored) {
    }
  }
}
