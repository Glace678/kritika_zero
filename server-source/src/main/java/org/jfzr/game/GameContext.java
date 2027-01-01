// 【模块职责】组装游戏会话的数据库入口和服务对象，集中发布协议帧。
// 【上游入口与下游输出】GatewayHandler 和 GameHandler 消费角色、进度与副本 DAO；按帧名识别协议。
// 【线程模型与不变量】数据库延迟初始化受同步保护，跨线程写回会话事件循环并可合并批次。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增帧同步时保留已有会话顺序和批次边界，复跑 Phase4TransportRegression。

package org.jfzr.game;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.jfzr.config.ServerConfig;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.crypto.SboxCryptorGenerator;
import org.jfzr.data.Database;
import org.jfzr.data.Locale;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.CharacterTutorialDao;
import org.jfzr.data.dao.ClassSkillDao;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.FrameUidDao;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.PopStageDao;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.data.dao.WeaponUidDao;
import org.jfzr.feature.FeatureHandler;
import org.jfzr.net.WireDiagnostics;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.InventoryCapacitySync;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.LoginBusinessFrames;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.RoleTemplates;
import org.jfzr.protocol.StreamHash;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.protocol.WhoAreYou;
import org.jfzr.protocol.WorldStatusPush;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GameContext implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(GameContext.class);
  private final GameMessageDelivery delivery = new GameMessageDelivery(this);
  private final GameRolePresentation presentation = new GameRolePresentation(this);
  private final GameFrameJournal journal = new GameFrameJournal();
  private final GameCatalogIndexes catalogs = new GameCatalogIndexes(this);
  private final ServerConfig config;
  private final Database database;
  private final AccountDao accounts;
  private final CharacterDao characters;
  private final CharacterProgressionDao progression;
  private final CharacterProgressDao progressDao;
  private final CharacterTutorialDao tutorialDao;
  private final GamePlayerServices players = new GamePlayerServices(this);

  public org.jfzr.feature.zenith.guides.CharacterBuildGuides characterGuides() { return players.guides; }

  public org.jfzr.feature.room.RoomInviteLobbyService roomInvites() { return players.invites; }

  private final StageLicenseDao stageLicenseDao;
  private final SessionManager sessions = new SessionManager();

  public void observeReturneeLogin(Session session) { players.observeReturneeLogin(session); }

  public void observeReturneeSelection(Session session, long owner) {
    players.observeReturneeSelection(session, owner);
  }

  public void observeReturneeExit(Session session) { players.observeReturneeExit(session); }

  public void stopReturneeExitObservations() { players.stopReturneeExitObservations(); }
  private final OpcodeRegistry opcodes;
  private final FrameUidDao frameUids;
  private final InventoryDao inventories;
  private final FeatureHandler features;
  private final ClassSkillDao classSkills;
  private final WeaponUidDao weaponUids;
  private final StageInfoDao stageInfos;
  private final QuestDao questDao;
  private final PopStageDao popStageDao;
  private final EquipmentDao equipmentDao;
  private final PlayerStatusCalculator playerStatuses;
  private final org.jfzr.combat.SkillBlessingBook skillBlessings;
  private final org.jfzr.combat.NativeLaunchBook nativeLaunches;
  private final org.jfzr.physics.authored.PracticeSceneBackend authoredPractice;
  private final org.jfzr.feature.zenith.ZenithPillarHub zenithPillars;
  private final FrameCodec frameCodec;
  private final LoginBusinessFrames loginFrames;
  private final Set<Integer> unhandledOpcodes = ConcurrentHashMap.newKeySet();
  private static final Set<Integer> OTHER_ACTOR_OPCODES = Set.of(1477);
  private static final String OFFICIAL_ROLE = "\u6d6e\u751f\u5982\u68a6\u5f61";

  private GameContext(ServerConfig serverConfig, Database inputDatabase) {
    this(serverConfig, inputDatabase, WaveSpawner.prepareResourceRoot(serverConfig.effectiveResourceRoot()));
  }

  GameContext(ServerConfig serverConfig, Database inputDatabase, WaveSpawner.View stages) {
    this.config = serverConfig;
    this.database = inputDatabase;
    try {
      NpcClassifier.bindSources(serverConfig.effectiveResourceRoot(), inputDatabase);
      WaveSpawner.publish(stages);
      this.accounts = new AccountDao(inputDatabase);
      this.characters = new CharacterDao(inputDatabase);
      this.progression = new CharacterProgressionDao(inputDatabase);
      this.progressDao = new CharacterProgressDao(inputDatabase);
      this.tutorialDao = new CharacterTutorialDao(inputDatabase);
      this.stageLicenseDao = new StageLicenseDao(inputDatabase);
      this.opcodes = OpcodeRegistry.load();
      this.frameUids = new FrameUidDao(inputDatabase);
      this.inventories = new InventoryDao(inputDatabase);
      this.classSkills = new ClassSkillDao(inputDatabase);
      this.weaponUids = new WeaponUidDao(inputDatabase);
      this.stageInfos = new StageInfoDao(inputDatabase);
      GameStartupData.registerQuestNpcs(inputDatabase);
      this.questDao = new QuestDao(inputDatabase);
      this.popStageDao = new PopStageDao(inputDatabase);
      this.equipmentDao = new EquipmentDao(inputDatabase, serverConfig.resourceRoot());
      InventoryItemBusiness.bind(inputDatabase, this.equipmentDao);
      this.playerStatuses = new PlayerStatusCalculator(inputDatabase, serverConfig.resourceRoot());
      var resourcePath = Path.of(serverConfig.effectiveResourceRoot());
      this.skillBlessings = org.jfzr.combat.SkillBlessingBook.load(inputDatabase, resourcePath);
      this.nativeLaunches = org.jfzr.combat.NativeLaunchBook.load(inputDatabase, resourcePath);
      this.frameUids.ensureSchema();
      RoleTemplates.bindDatabase(inputDatabase);
      FrameCodec.Mode codecMode = serverConfig.frameMode() == ServerConfig.FrameMode.DUMP
          ? FrameCodec.Mode.DUMP : FrameCodec.Mode.FRAMED;
      this.frameCodec = new FrameCodec(codecMode, serverConfig.frameDumpLimit());
      this.authoredPractice = org.jfzr.physics.authored.PracticeSceneBackend.configured(
          nativeLaunches.verifiedPracticeTimeline());
      this.zenithPillars = org.jfzr.feature.zenith.ZenithPillarHub.create(resourcePath);
      this.loginFrames = new LoginBusinessFrames(this);
      this.features = new FeatureHandler(this);
      players.beginReturneeTracking(serverConfig, inputDatabase);
      log.info("角色资料使用独立编码器与持久化业务数据");
      CreateReplyBuilder.bind(this);
    } catch (RuntimeException | Error failure) {
      closeOwnedResources(failure);
      throw failure;
    }
  }

  void usePreloadedQuests(QuestRuntimeDao ready) { catalogs.accept(ready); }

  // Game-event-loop publication, batching, ordinary balances and status.
  public WriteBatchScope writeBatch(Session session) { return delivery.writeBatch(session); }
  private static boolean enqueueIfOffLoop(Session session, Runnable task) {
    return GameMessageDelivery.enqueueIfOffLoop(session, task);
  }
  private static Packet detached(Packet packet) { return GameMessageDelivery.detached(packet); }
  public void sendPacket(Session clientSession, Packet inputPacket) { delivery.sendPacket(clientSession, inputPacket); }
  public io.netty.channel.ChannelFuture sendPacketAndClose(Session clientSession, Packet inputPacket) {
    return delivery.sendPacketAndClose(clientSession, inputPacket);
  }
  public io.netty.channel.ChannelFuture sendPacketRevokeAndClose(
      Session clientSession, Packet inputPacket) {
    return delivery.sendPacketRevokeAndClose(clientSession, inputPacket);
  }
  public void sendInventoryDefinition(Session clientSession, byte[] payload) {
    delivery.sendInventoryDefinition(clientSession, payload);
  }
  private void sendPacket(Session clientSession, Packet inputPacket, boolean allowInventory) {
    delivery.sendPacket(clientSession, inputPacket, allowInventory);
  }
  public void sendWorldStatus(Session clientSession) { delivery.sendWorldStatus(clientSession); }
  public void startKeepAlive(Session session) { delivery.startKeepAlive(session); }

  // Published actor pose, localized role display and class presentation.
  private void observeOutgoingActorFrame(Session clientSession, Packet inputPacket) {
    presentation.observeOutgoingActorFrame(clientSession, inputPacket);
  }
  public int classIdOf(String inputClassCode) { return presentation.classIdOf(inputClassCode); }
  public String defaultStageOf(int inputClassId) { return presentation.defaultStageOf(inputClassId); }
  public void seedAppearanceFromFrames(long characterId, String characterName) {
    presentation.seedAppearanceFromFrames(characterId, characterName);
  }
  public String classCodeOf(int inputClassId) { return presentation.classCodeOf(inputClassId); }

  // Optional owned frame journal and orderly writer shutdown.
  private void appendFrameHex(Session clientSession, int inputOpcode, byte[] frameBytes) {
    journal.appendFrameHex(clientSession, inputOpcode, frameBytes);
  }

  // Prepare database, stage resources and quest index before startup completes.
  private static GameContext openGameData(ServerConfig config) { return GameStartupData.openGameData(config); }

  // Lazy quest data and atomic publication of the preloaded stage index.
  QuestRuntimeDao stageQuestRuntime() { return catalogs.stageQuestRuntime(); }
  public synchronized void preloadStages() throws SQLException { catalogs.preloadStages(); }
  StageEntryIndex stageEntryIndex() { return catalogs.stageEntryIndex(); }

  public org.jfzr.feature.zenith.ZenithPillarHub zenithPillars() { return this.zenithPillars; }
  public static GameContext create(ServerConfig serverConfig) {
    WhoAreYou.selfCheck();
    WorldStatusPush.selfCheck();
    SboxCryptorGenerator.verify();
    if (!StreamHash.selfCheck()) {
      throw new IllegalStateException("StreamHash \u81ea\u68c0\u5931\u8d25");
    }
    Locale.preloadAsync(serverConfig.resourceRoot());
    GameContext gameContext = openGameData(serverConfig);
    try {
      log.info(
          "\u4e0a\u4e0b\u6587\u5c31\u7eea | \u5e27\u6a21\u5f0f={} | opcode \u8868={} \u6761 |"
              + " WhoAreYou={}",
          new Object[] {
            gameContext.frameCodec.mode(),
            gameContext.opcodes.size(),
            WhoAreYou.describe(WhoAreYou.buildBody(1))
          });
      return gameContext;
    } catch (RuntimeException | Error failure) {
      gameContext.closeOwnedResources(failure);
      throw failure;
    }
  }

  public int frameUidOf(String frameName) {
    return this.frameUids.frameUidOf(frameName);
  }

  public ServerConfig config() { return this.config; }
  public Database database() { return this.database; }
  public AccountDao accounts() { return this.accounts; }
  public CharacterDao characters() { return this.characters; }
  public CharacterProgressionDao progression() { return this.progression; }
  public CharacterProgressDao progress() { return this.progressDao; }
  public CharacterTutorialDao tutorials() { return this.tutorialDao; }
  public StageLicenseDao stageLicenses() { return this.stageLicenseDao; }
  public InventoryDao inventories() { return this.inventories; }
  public FeatureHandler features() { return this.features; }
  public ClassSkillDao classSkills() { return this.classSkills; }
  public WeaponUidDao weaponUids() { return this.weaponUids; }
  public StageInfoDao stageInfos() { return this.stageInfos; }
  public QuestDao quests() { return this.questDao; }
  public PopStageDao popStages() { return this.popStageDao; }
  public EquipmentDao equipment() { return this.equipmentDao; }
  public org.jfzr.combat.NativeLaunchBook nativeLaunches() {
    return nativeLaunches;
  }

  public org.jfzr.physics.authored.PracticeSceneBackend authoredPractice() {
    return authoredPractice;
  }

  public org.jfzr.combat.SkillBlessingBook skillBlessings() {
    return skillBlessings;
  }

  public PlayerStatusCalculator playerStatuses() { return this.playerStatuses; }
  public SessionManager sessions() { return this.sessions; }
  public OpcodeRegistry opcodes() { return this.opcodes; }
  public FrameCodec frameCodec() {
    return this.frameCodec;
  }

  public LoginBusinessFrames loginFrames() {
    return this.loginFrames;
  }

  public Set<Integer> unhandledOpcodes() { return this.unhandledOpcodes; }
  public void recordUnhandledOpcode(int inputOpcode) {
    this.unhandledOpcodes.add(inputOpcode);
  }

  public void sendRaw(Session clientSession, Packet inputPacket) {
    if (!clientSession.channel().eventLoop().inEventLoop()) {
      Packet copy = detached(inputPacket);
      if (enqueueIfOffLoop(clientSession, () -> this.sendRaw(clientSession, copy))) {
        return;
      }
    }
    if (inputPacket.opcode() == 7641) {
      QuestSync.beforeActor(this, clientSession);
    }

    inputPacket = ActorEquipmentStatusSync.rewriteCapturedStatus(clientSession, inputPacket);
    if (!OTHER_ACTOR_OPCODES.contains(inputPacket.opcode())) {
      observeOutgoingActorFrame(clientSession, inputPacket);

      byte[] currentBody = inputPacket.body();
      byte[] packetBuffer = FrameCodec.packetBuffer(21984, inputPacket.opcode(), currentBody);
      if (clientSession.cryptEnabled()) {
        clientSession.enc().encodeInPlace(packetBuffer, 4, packetBuffer.length - 4);
      }

      clientSession.countTx(packetBuffer.length);
      clientSession.countTxFrame();
      if (WireDiagnostics.frames()) {
        appendFrameHex(clientSession, inputPacket.opcode(), inputPacket.body());
        log.info(
            "[{}] \u53d1\u5e27 op=0x{} len={} body={} {}",
            new Object[] {
              clientSession,
              Integer.toHexString(inputPacket.opcode()).toUpperCase(),
              packetBuffer.length,
              org.jfzr.protocol.FramePrivacy.preview(inputPacket.opcode(), currentBody),
              clientSession.cryptEnabled() ? "(\u5df2\u52a0\u5bc6)" : "(\u660e\u6587)"
            });
      }
      WriteBatchScope.write(clientSession.channel(), packetBuffer);
      if (inputPacket.opcode() == 40805) {
        clientSession.stageRoom().finishInitialRoster(inputPacket.body());
      }
      ActorEquipmentStatusSync.afterPacket(this, clientSession, inputPacket);
      ProgressionSync.afterPacket(this, clientSession, inputPacket);
      GuildSync.afterPacket(this, clientSession, inputPacket);
      TownCombatPowerSync.afterPacket(this, clientSession, inputPacket);
      if (inputPacket.opcode() == 7641) {
        InventoryCapacitySync.publish(this, clientSession);
      }
    }
  }

  public void sendRaw(Session clientSession, byte[] frameBytes) {
    if (!clientSession.channel().eventLoop().inEventLoop()) {
      byte[] copy = frameBytes.clone();
      if (enqueueIfOffLoop(clientSession, () -> this.sendRaw(clientSession, copy))) {
        return;
      }
    }
    clientSession.countTx(frameBytes.length);
    WriteBatchScope.write(clientSession.channel(), frameBytes);
  }

  public void sendWhoAreYou(Session clientSession, int serviceType) {
    if (enqueueIfOffLoop(clientSession, () -> this.sendWhoAreYou(clientSession, serviceType))) {
      return;
    }

    byte[] identityFrame =
        WhoAreYou.buildBody(serviceType, -118295816, -118295816, 4915326323185448665L);
    byte[] assemble = FrameCodec.assemble(21984, 37981, FrameCodec.tail(37981, identityFrame));

    try {
      WhoAreYou.Parsed parsed = WhoAreYou.parse(identityFrame);
      if (parsed.gameServiceType() != serviceType
          || parsed.encKey() != -118295816
          || parsed.decKey() != -118295816) {
        throw new IllegalStateException("WhoAreYou \u81ea\u6821\u9a8c\u4e0d\u4e00\u81f4");
      }
    } catch (RuntimeException runtimeException) {
      log.error(
          "[\u63e1\u624b] WhoAreYou"
              + " \u81ea\u68c0\u5931\u8d25\uff0c\u62d2\u7edd\u4e0b\u53d1\u5e76\u65ad\u5f00: {}",
          runtimeException.getMessage());
      clientSession.channel().close();
      return;
    }

    log.info(
        "[{}] \u4e0b\u53d1 WhoAreYou (\u660e\u6587) GST={} frame={}B {}",
        new Object[] {
          clientSession.stage().label(),
          serviceType,
          assemble.length,
          WhoAreYou.describe(identityFrame)
        });
    log.debug("[\u63e1\u624b] WhoAreYou \u6574\u5e27(\u660e\u6587) = {}", Hex.toHex(assemble));
    clientSession.countTx(assemble.length);
    clientSession.countTxFrame();
    clientSession.handshakeMeta(serviceType, 4915326323185448665L, assemble);
    clientSession
        .channel()
        .writeAndFlush(Unpooled.wrappedBuffer(assemble))
        .addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
    clientSession.enableCrypt(-118295816, -118295816);
    clientSession.handshakeDone(true);
    this.assertCryptorStart(clientSession, -118295816, -118295816);
  }

  private void assertCryptorStart(Session clientSession, int firstOffset, int expectedOffset) {
    if (clientSession.enc() instanceof SboxCryptor sboxCryptor) {
      if (sboxCryptor.keyInit() != expectedOffset) {
        log.error(
            "[握手] ★下行加密起点 {} != body DecKey 0x{} —— 首帧将错位",
            sboxCryptor.keyInit(),
            Integer.toHexString(expectedOffset));
      }
    } else {
      log.warn("[握手] 下行加密器为 {}（非 SboxCryptor）—— 本次未启用流加密", clientSession.enc().name());
    }

    if (clientSession.dec() instanceof SboxCryptor currentSboxCryptor) {
      if (currentSboxCryptor.keyInit() != firstOffset) {
        log.error(
            "[握手] ★上行解密起点 {} != body EncKey 0x{} —— 首帧将错位",
            currentSboxCryptor.keyInit(),
            Integer.toHexString(firstOffset));
      }
    } else {
      log.warn("[握手] 上行解密器为 {}（非 SboxCryptor）—— 本次未启用流解密", clientSession.dec().name());
    }
  }

  public void startAutoAdvance(Session clientSession) {
    if (!this.config.autoAdvanceEnabled() || clientSession == null || clientSession.channel() == null) {
      return;
    }
    long autoAdvanceSec = (long) this.config.autoAdvanceSec();
    clientSession
        .channel()
        .eventLoop()
        .schedule(
            () -> runAutoAdvance(clientSession, autoAdvanceSec),
            autoAdvanceSec,
            TimeUnit.SECONDS);
  }

  private void runAutoAdvance(Session clientSession, long autoAdvanceSec) {
    if (!clientSession.channel().isActive()
        || clientSession.shutdownRequested()
        || clientSession.isRevoked()) {
      return;
    }
    if (clientSession.switchChannelRequested()) {
      log.info("[AutoAdvance] 客户端已自行请求切频道 —— 无需推进");
      return;
    }
    clientSession.switchChannelRequested(true);
    try {
      Packet currentPacket = this.loginFrames.allowSwitchChannel(clientSession);
      log.info(
          "[AutoAdvance] ★客户端 {}s 内未请求切频道 → 主动下发 AllowSwitchChannel(0x706C)"
              + " 引导进入游戏服",
          autoAdvanceSec);
      this.sendPacketRevokeAndClose(clientSession, currentPacket);
    } catch (IllegalArgumentException rejected) {
      log.debug(
          "[AutoAdvance] 拒绝自动切频 account='{}' reason={}",
          clientSession.account(),
          rejected.getMessage());
      clientSession.revoke();
      this.sessions.remove(clientSession);
      if (clientSession.channel() != null) {
        clientSession.channel().close();
      }
    }
  }

  @Override
  public void close() {
    log.info("\u5173\u95ed\u4e0a\u4e0b\u6587");
    closeOwnedResources(null);
  }

  private void closeOwnedResources(Throwable primaryFailure) {
    runCleanupStep(() -> this.features.close(), primaryFailure);
    runCleanupStep(() -> players.guides.close(), primaryFailure);
    runCleanupStep(() -> players.closeReturneeTracking(), primaryFailure);
    runCleanupStep(journal::close, primaryFailure);
    if (authoredPractice != null) {
      runCleanupStep(authoredPractice::close, primaryFailure);
    }
    if (zenithPillars != null) {
      runCleanupStep(zenithPillars::detachIfActive, primaryFailure);
    }
    if (database != null) {
      runCleanupStep(database::close, primaryFailure);
    }
  }

  private static void runCleanupStep(Runnable action, Throwable primaryFailure) {
    try {
      action.run();
    } catch (RuntimeException | Error closeFailure) {
      if (primaryFailure != null) {
        primaryFailure.addSuppressed(closeFailure);
      } else {
        log.warn("关闭上下文子资源失败", closeFailure);
      }
    }
  }

  private void closeQuietly(String label, Runnable step) {
    try {
      step.run();
    } catch (RuntimeException | Error failure) {
      log.warn("关闭步骤 {} 失败: {}", label, failure.getMessage(), failure);
    }
  }
}
