// 【模块职责】组装游戏会话的数据库入口和服务对象，集中发布协议帧。
// 【上游入口与下游输出】GatewayHandler 和 GameHandler 消费角色、进度与副本 DAO；按帧名识别协议。
// 【线程模型与不变量】数据库延迟初始化受同步保护，跨线程写回会话事件循环并可合并批次。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增帧同步时保留已有会话顺序和批次边界，复跑 Phase4TransportRegression。

package org.jfzr.game;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.jfzr.config.ServerConfig;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.crypto.SboxCryptorGenerator;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.GameplayMigration;
import org.jfzr.data.Locale;
import org.jfzr.data.RoleProtocolMigration;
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
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureHandler;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.feature.FeatureSchema;
import org.jfzr.net.KeepAliveScheduler;
import org.jfzr.net.WireDiagnostics;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.EquipmentSync;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.InventoryCapacitySync;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.InventoryItemMetadataSync;
import org.jfzr.protocol.LoginBusinessFrames;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.NpcVitalSync;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.QuestEquipUnlockSnapshot;
import org.jfzr.protocol.QuestLoginSync;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.RoleTemplates;
import org.jfzr.protocol.SkillBuilder;
import org.jfzr.protocol.StreamHash;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.protocol.TutorialNoticeCodec;
import org.jfzr.protocol.WhoAreYou;
import org.jfzr.protocol.WorldStatusPush;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GameContext implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(GameContext.class);
  private final ServerConfig config;
  private final Database database;
  private final AccountDao accounts;
  private final CharacterDao characters;
  private final CharacterProgressionDao progression;
  private final CharacterProgressDao progressDao;
  private final CharacterTutorialDao tutorialDao;
  private final org.jfzr.feature.zenith.guides.CharacterBuildGuides characterGuides =
      new org.jfzr.feature.zenith.guides.CharacterBuildGuides(this);

  public org.jfzr.feature.zenith.guides.CharacterBuildGuides characterGuides() {
    return characterGuides;
  }

  private final org.jfzr.feature.room.RoomInviteLobbyService roomInvites =
      new org.jfzr.feature.room.RoomInviteLobbyService();

  public org.jfzr.feature.room.RoomInviteLobbyService roomInvites() {
    return roomInvites;
  }

  private final StageLicenseDao stageLicenseDao;
  private final SessionManager sessions = new SessionManager();
  private final ReturneeExitObserver returneeExits;

  public void observeReturneeLogin(Session session) {
    if (returneeExits != null) {
      returneeExits.accepted(session.id(), session.account());
    }
  }

  public void observeReturneeSelection(Session session, long owner) {
    if (returneeExits != null) {
      returneeExits.selected(session.id(), owner);
    }
  }

  public void observeReturneeExit(Session session) {
    if (returneeExits != null) {
      returneeExits.disconnected(session.id());
    }
  }

  public void stopReturneeExitObservations() {
    if (returneeExits != null) {
      returneeExits.stopAccepting();
    }
  }
  private final OpcodeRegistry opcodes;
  private final FrameUidDao frameUids;
  private final InventoryDao inventories;
  private final FeatureHandler features;
  private final ClassSkillDao classSkills;
  private final WeaponUidDao weaponUids;
  private final StageInfoDao stageInfos;
  private volatile StageEntryIndex stageEntryIndex;
  private final QuestDao questDao;
  private volatile QuestRuntimeDao stageQuestRuntime;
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
  private final Object FRAME_LOG_LOCK = new Object();
  private BufferedWriter frameLog;
  private static final Set<Integer> OTHER_ACTOR_OPCODES = Set.of(1477);
  private static final String OFFICIAL_ROLE = "\u6d6e\u751f\u5982\u68a6\u5f61";

  private GameContext(ServerConfig serverConfig, Database inputDatabase) {
    this(serverConfig, inputDatabase, WaveSpawner.prepareResourceRoot(serverConfig.effectiveResourceRoot()));
  }

  private GameContext(ServerConfig serverConfig, Database inputDatabase, WaveSpawner.View stages) {
    this.config = serverConfig;
    this.database = inputDatabase;
    NpcClassifier.bindResourceRoot(serverConfig.effectiveResourceRoot());
    WaveSpawner.publish(stages);
    NpcClassifier.bindDatabase(inputDatabase);
    this.accounts = new AccountDao(inputDatabase);
    this.characters = new CharacterDao(inputDatabase);
    this.progression = new CharacterProgressionDao(inputDatabase);
    this.progressDao = new CharacterProgressDao(inputDatabase);
    this.tutorialDao = new CharacterTutorialDao(inputDatabase);
    this.stageLicenseDao = new StageLicenseDao(inputDatabase);
    this.opcodes = OpcodeRegistry.load();
    this.frameUids = new FrameUidDao(inputDatabase);
    this.inventories = new InventoryDao(inputDatabase);
    this.features = new FeatureHandler(this);
    this.classSkills = new ClassSkillDao(inputDatabase);
    this.weaponUids = new WeaponUidDao(inputDatabase);
    this.stageInfos = new StageInfoDao(inputDatabase);

    try {
      LinkedHashSet members = new LinkedHashSet();

      try (Connection connection = inputDatabase.open();
          PreparedStatement findQuest =
              connection.prepareStatement(
                  "SELECT DISTINCT AcceptNpc FROM Quest WHERE AcceptNpc IS NOT NULL AND AcceptNpc"
                      + " <> '' UNION SELECT DISTINCT CompleteNpc FROM Quest WHERE CompleteNpc IS"
                      + " NOT NULL AND CompleteNpc <> ''");
          ResultSet rows = findQuest.executeQuery(); ) {
        while (rows.next()) {
          members.add(rows.getString(1));
        }
      }

      NpcClassifier.markQuestNpcs(members);
    } catch (SQLException | RuntimeException failure) {
      log.warn(
          "[ctx] \u6ce8\u5165\u4efb\u52a1 NPC \u540d\u5355\u5931\u8d25: {}", failure.getMessage());
    }

    this.questDao = new QuestDao(inputDatabase);
    this.popStageDao = new PopStageDao(inputDatabase);
    this.equipmentDao = new EquipmentDao(inputDatabase, serverConfig.resourceRoot());
    InventoryItemBusiness.bind(inputDatabase, this.equipmentDao);
    this.playerStatuses = new PlayerStatusCalculator(inputDatabase, serverConfig.resourceRoot());
    this.skillBlessings = org.jfzr.combat.SkillBlessingBook.load(
        inputDatabase, java.nio.file.Path.of(serverConfig.effectiveResourceRoot()));
    this.nativeLaunches = org.jfzr.combat.NativeLaunchBook.load(
        inputDatabase, java.nio.file.Path.of(serverConfig.effectiveResourceRoot()));
    SkillBuilder.bindDao(this.classSkills);
    this.frameUids.ensureSchema();
    RoleTemplates.bindDatabase(inputDatabase);
    CreateReplyBuilder.bind(this);
    log.info("角色资料使用独立编码器与持久化业务数据");
    this.frameCodec =
        new FrameCodec(
            serverConfig.frameMode() == ServerConfig.FrameMode.DUMP
                ? FrameCodec.Mode.DUMP
                : FrameCodec.Mode.FRAMED,
            serverConfig.frameDumpLimit());
    this.loginFrames = new LoginBusinessFrames(this);
    this.returneeExits = ReturneeExitObserver.create(serverConfig, inputDatabase);
    this.authoredPractice = org.jfzr.physics.authored.PracticeSceneBackend.configured(
        nativeLaunches.verifiedPracticeTimeline());
    this.zenithPillars = org.jfzr.feature.zenith.ZenithPillarHub.create(
        java.nio.file.Path.of(serverConfig.effectiveResourceRoot()));
  }

  public org.jfzr.feature.zenith.ZenithPillarHub zenithPillars() {
    return this.zenithPillars;
  }

  private static GameContext openGameData(ServerConfig config) {
    // Static stage/NPC XML and a migrated SQLite file share no mutable data.
    // Both must finish before publishing the view, creating handlers, or listening.
    var thread = Thread.ofVirtual().name("jfzr-stage-catalog").factory();
    try (var reader = Executors.newThreadPerTaskExecutor(thread)) {
      var stages = CompletableFuture.supplyAsync(
          () -> WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot()), reader);
      var database = new Database(config.databasePath(), config.soloBalance());
      try {
        database.applySchema();
        org.jfzr.balance.SoloQuality.activate(database);
        EquipmentMigration.apply(database, config.resourceRoot());
        GameplayMigration.apply(database, config.resourceRoot());
        FeatureSchema.apply(database, config.effectiveResourceRoot());
        // The quest index reads only committed migrated catalog rows. No session or listener exists yet.
        var quests = CompletableFuture.supplyAsync(() -> new QuestRuntimeDao(database, true), reader);
        var context = stages.thenApply(view -> new GameContext(config, database, view));
        CompletableFuture.allOf(quests, context).join();
        var ready = context.join();
        ready.stageQuestRuntime = quests.join();
        return ready;
      } catch (RuntimeException | Error failure) {
        database.close();
        throw failure;
      }
    }
  }

  public static GameContext create(ServerConfig serverConfig) {
    Locale.preloadAsync(serverConfig.resourceRoot());
    GameContext gameContext = openGameData(serverConfig);
    WhoAreYou.selfCheck();
    WorldStatusPush.selfCheck();
    SboxCryptorGenerator.verify();
    if (!StreamHash.selfCheck()) {
      throw new IllegalStateException("StreamHash \u81ea\u68c0\u5931\u8d25");
    } else {
      log.info(
          "\u4e0a\u4e0b\u6587\u5c31\u7eea | \u5e27\u6a21\u5f0f={} | opcode \u8868={} \u6761 |"
              + " WhoAreYou={}",
          new Object[] {
            gameContext.frameCodec.mode(),
            gameContext.opcodes.size(),
            WhoAreYou.describe(WhoAreYou.buildBody(1))
          });
      return gameContext;
    }
  }

  public int frameUidOf(String frameName) {
    return this.frameUids.frameUidOf(frameName);
  }

  private void appendFrameHex(Session clientSession, int inputOpcode, byte[] frameBytes) {
    if (!Boolean.getBoolean("jfzr.diagnostics.frames")
        || org.jfzr.protocol.FramePrivacy.sensitive(inputOpcode)) {
      return;
    }

    if (!Boolean.getBoolean("jfzr.trace.frames")) {
      return;
    }

    try {
      StringBuilder hexText = new StringBuilder(frameBytes.length * 2 + 32);
      hexText.append("op=0x").append(Integer.toHexString(inputOpcode).toUpperCase());
      hexText.append(" bodyLen=").append(frameBytes.length);
      hexText.append(" body_hex=");
      hexText.append(HexFormat.of().formatHex(frameBytes));
      hexText.append('\n');
      synchronized (FRAME_LOG_LOCK) {
        if (frameLog == null) {
          Files.createDirectories(Path.of("logs"));
          frameLog =
              Files.newBufferedWriter(
                  Path.of("logs/frames_sent.hex"),
                  StandardCharsets.UTF_8,
                  StandardOpenOption.CREATE,
                  StandardOpenOption.APPEND);
        }

        frameLog.write(hexText.toString());
        frameLog.flush();
      }
    } catch (Throwable failure) {
    }
  }

  public ServerConfig config() {
    return this.config;
  }

  public Database database() {
    return this.database;
  }

  QuestRuntimeDao stageQuestRuntime() {
    // GameHandler owns the first QuestSync before listener startup. Short-lived
    // QuestSync helpers (for example, level-up restore) must never rebuild this.
    QuestRuntimeDao current = this.stageQuestRuntime;
    if (current != null) {
      return current;
    }

    synchronized (this) {
      if (this.stageQuestRuntime == null) {
        this.stageQuestRuntime = new QuestRuntimeDao(this.database, true);
      }
      return this.stageQuestRuntime;
    }
  }

  public AccountDao accounts() {
    return this.accounts;
  }

  public CharacterDao characters() {
    return this.characters;
  }

  public CharacterProgressionDao progression() {
    return this.progression;
  }

  public CharacterProgressDao progress() {
    return this.progressDao;
  }

  public CharacterTutorialDao tutorials() {
    return this.tutorialDao;
  }

  public StageLicenseDao stageLicenses() {
    return this.stageLicenseDao;
  }

  public InventoryDao inventories() {
    return this.inventories;
  }

  public FeatureHandler features() {
    return this.features;
  }

  public ClassSkillDao classSkills() {
    return this.classSkills;
  }

  public WeaponUidDao weaponUids() {
    return this.weaponUids;
  }

  /** Static SDB only. Run after import/migrations and before accepting the first session. */
  public synchronized void preloadStages() throws SQLException {
    if (stageEntryIndex != null || Boolean.getBoolean("jfzr.p14.stageSqlFallback")) {
      return;
    }

    StageEntryIndex snapshot;
    try (var connection = database.open()) {
      snapshot = StageEntryIndex.read(connection);
      stageInfos.preloadExploration(connection);
      if (snapshot != null) {
        stageInfos.preloadStartingPositions(connection);
      }
    }

    if (snapshot != null && Boolean.getBoolean("jfzr.p9.physics")) {
      org.jfzr.physics.StagePreloadCache.get(database);
    }
    stageEntryIndex = snapshot;
  }

  StageEntryIndex stageEntryIndex() {
    return stageEntryIndex;
  }

  public StageInfoDao stageInfos() {
    return this.stageInfos;
  }

  public QuestDao quests() {
    return this.questDao;
  }

  public PopStageDao popStages() {
    return this.popStageDao;
  }

  public EquipmentDao equipment() {
    return this.equipmentDao;
  }

  public org.jfzr.combat.NativeLaunchBook nativeLaunches() {
    return nativeLaunches;
  }

  public org.jfzr.physics.authored.PracticeSceneBackend authoredPractice() {
    return authoredPractice;
  }

  public org.jfzr.combat.SkillBlessingBook skillBlessings() {
    return skillBlessings;
  }

  public PlayerStatusCalculator playerStatuses() {
    return this.playerStatuses;
  }

  public SessionManager sessions() {
    return this.sessions;
  }

  public OpcodeRegistry opcodes() {
    return this.opcodes;
  }

  public FrameCodec frameCodec() {
    return this.frameCodec;
  }

  public LoginBusinessFrames loginFrames() {
    return this.loginFrames;
  }

  public Set<Integer> unhandledOpcodes() {
    return this.unhandledOpcodes;
  }

  public void recordUnhandledOpcode(int inputOpcode) {
    this.unhandledOpcodes.add(inputOpcode);
  }

  private Packet rewriteCashInfo(Session clientSession, Packet inputPacket) {
    try {
      String accountName = clientSession == null ? null : clientSession.account();
      if (accountName != null && !accountName.isEmpty()) {
        long accountId = this.accounts().findOrCreate(accountName, "").id();
        FeatureDb featureDb = new FeatureDb(this.database());
        return new Packet(
            inputPacket.opcode(),
            FeaturePackets.cashInfo(
                featureDb.cashPoint(accountId), featureDb.boundCashPoint(accountId)));
      } else {
        return inputPacket;
      }
    } catch (RuntimeException runtimeException) {
      return inputPacket;
    }
  }

  public WriteBatchScope writeBatch(Session session) {
    return WriteBatchScope.open(session.channel());
  }

  /** Queue cross-channel writes before any session-sensitive frame processing. */
  private static boolean enqueueIfOffLoop(Session session, Runnable task) {
    if (session.channel().eventLoop().inEventLoop()) {
      return false;
    }

    try {
      session
          .channel()
          .eventLoop()
          .execute(
              () -> {
                if (session.channel().isActive()) {
                  task.run();
                }
              });
    } catch (RejectedExecutionException stopped) {
      session.channel().close();
    }
    return true;
  }

  private static Packet detached(Packet packet) {
    return new Packet(packet.opcode(), packet.body() == null ? null : packet.body().clone());
  }

  public void sendPacket(Session clientSession, Packet inputPacket) {
    this.sendPacket(clientSession, inputPacket, false);
  }

  public void sendInventoryDefinition(Session clientSession, byte[] payload) {
    this.sendPacket(clientSession, new Packet(60812, payload), true);
  }

  private void sendPacket(Session clientSession, Packet inputPacket, boolean allowInventory) {
    if (clientSession == null) {
      return;
    }

    if (!clientSession.channel().eventLoop().inEventLoop()) {
      Packet copy = detached(inputPacket);
      if (enqueueIfOffLoop(
          clientSession, () -> this.sendPacket(clientSession, copy, allowInventory))) {
        return;
      }
    }
    if (!ProgressionSync.isCapturedExperience(this, clientSession, inputPacket)) {
      inputPacket = NpcVitalSync.rewrite(this, clientSession, inputPacket);
      inputPacket = ProgressionSync.rewrite(this, clientSession, inputPacket);
      inputPacket = InventoryCapacitySync.rewrite(this, clientSession, inputPacket);
      inputPacket = TownCombatPowerSync.rewrite(this, inputPacket);
      inputPacket = QuestEquipUnlockSnapshot.rewrite(this, clientSession, inputPacket);
      if (inputPacket.opcode() == 61256) {
        inputPacket = this.rewriteCashInfo(clientSession, inputPacket);
      }

      inputPacket = EquipmentSync.rewrite(clientSession, inputPacket);
      inputPacket = TutorialProgressSync.rewrite(this, clientSession, inputPacket);
      inputPacket = StageLicenseSync.rewrite(this, clientSession, inputPacket);
      inputPacket = QuestLoginSync.rewrite(this, clientSession, inputPacket);
      if (inputPacket.opcode() == 16326) {
        try {
          inputPacket =
              new Packet(
                  inputPacket.opcode(),
                  TutorialNoticeCodec.merge(
                      inputPacket.body(), this.features.db().suppressedTutorialNotices()));
        } catch (IllegalArgumentException illegalArgumentException) {
          log.warn(
              "[TutorialNotice] appearance layout not rewritten: {}",
              illegalArgumentException.getMessage());
        }
      }

      if (inputPacket.opcode() == 60812 && WireDiagnostics.frames()) {
        byte[] currentBody = inputPacket.body();
        long identifier = -1L;
        if (currentBody != null && currentBody.length >= 279) {
          identifier =
              (long) currentBody[275] & 255L
                  | ((long) currentBody[276] & 255L) << 8
                  | ((long) currentBody[277] & 255L) << 16
                  | ((long) currentBody[278] & 255L) << 24;
        }

        StringBuilder textBuilder = new StringBuilder();
        if (currentBody != null) {
          for (int index = 0; index < currentBody.length && index < 24; index++) {
            textBuilder.append(String.format("%02x", currentBody[index] & 255));
          }
        }

        log.info(
            "[ed8c] len={} reason={} head={}",
            new Object[] {currentBody == null ? -1 : currentBody.length, identifier, textBuilder});
      }

      if (!allowInventory) {
        inputPacket = InventoryItemMetadataSync.rewrite(this, clientSession, inputPacket);
      }

      if (clientSession.gate() == null
          || !clientSession.gate().intercept(inputPacket.opcode(), inputPacket.body())) {
        this.sendRaw(clientSession, inputPacket);
      }
    }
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

  private void observeOutgoingActorFrame(Session clientSession, Packet inputPacket) {
    int npcSerial = 0;
    if (inputPacket.opcode() == 63236 && inputPacket.body().length >= 8) {
      int popInfoIndex = CombatHandler.readU32Static(inputPacket.body(), 0);
      int baseNpcSerial = CombatHandler.readU32Static(inputPacket.body(), 4);
      if (clientSession.baseNpcIds().isEmpty()) {
        clientSession.baseNpcIds(
            this.stageInfos.baseNpcs(clientSession.currentStage(), clientSession.combatSector()));
        clientSession.combatBossSector(
            this.stageInfos.bossSector(clientSession.currentStage(), clientSession.combatSector()));
      }

      clientSession.questNpc(
          baseNpcSerial,
          this.questDao.npcForPopInfo(
              clientSession.currentStage(), clientSession.combatSector(), popInfoIndex));
      npcSerial = baseNpcSerial;
    } else if (inputPacket.opcode() == 27988) {
      PacketReader packetReader = new PacketReader(inputPacket.body());

      for (int index = 0; index < 4; index++) {
        QuestCodec.readString(packetReader);
      }

      npcSerial = (int) packetReader.u32();
    }

    clientSession
        .stageRoom()
        .combat()
        .noteFrame(clientSession, 0, inputPacket.opcode(), inputPacket.body());
    MonsterLootSync.noteSpawn(this, clientSession, inputPacket);
    if (npcSerial != 0
        && this.stageInfos.bossNpc(
            clientSession.currentStage(),
            clientSession.combatSector(),
            clientSession.questNpcId(npcSerial))) {
      clientSession.stageRoom().combat().setBossSerial(npcSerial);
    }
  }

  private byte[] localizeIdentity(Session clientSession, byte[] frameBytes) {
    if (frameBytes != null && frameBytes.length >= 12) {
      String currentSessionLocalName = this.sessionLocalName(clientSession);
      if (currentSessionLocalName == null
          || currentSessionLocalName.isEmpty()
          || "\u6d6e\u751f\u5982\u68a6\u5f61".equals(currentSessionLocalName)) {
        return frameBytes;
      } else {
        return indexOfWstr(frameBytes, "\u6d6e\u751f\u5982\u68a6\u5f61") < 0
            ? frameBytes
            : RoleListBuilder.replaceAllWStrings(
                frameBytes, "\u6d6e\u751f\u5982\u68a6\u5f61", currentSessionLocalName);
      }
    } else {
      return frameBytes;
    }
  }

  private String sessionLocalName(Session clientSession) {
    try {
      int characterId = clientSession.characterId();
      if (characterId <= 0) {
        return null;
      } else {
        CharacterDao.Character currentCharacter = this.characters.findById((long) characterId);
        return currentCharacter != null ? currentCharacter.name() : null;
      }
    } catch (RuntimeException runtimeException) {
      return null;
    }
  }

  private static int indexOfWstr(byte[] frameBytes, String text) {
    if (text == null || text.isEmpty()) {
      return -1;
    }
    int encodedLength = text.length() + 1;
    for (int offset = 0; offset + 2 <= frameBytes.length; offset++) {
      int lengthField = frameBytes[offset] & 255 | (frameBytes[offset + 1] & 255) << 8;
      if (lengthField == encodedLength && matchesWstr(frameBytes, offset + 2, text)) {
        return offset;
      }
    }
    return -1;
  }

  private static boolean matchesWstr(byte[] frameBytes, int start, String text) {
    if (start + text.length() * 2 > frameBytes.length) {
      return false;
    }
    for (int index = 0; index < text.length(); index++) {
      int offset = start + index * 2;
      int codeUnit = frameBytes[offset] & 255 | (frameBytes[offset + 1] & 255) << 8;
      if (codeUnit != text.charAt(index)) {
        return false;
      }
    }
    return true;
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

  public void sendWorldStatus(Session clientSession) {
    String gatewayAddress = this.config.advertiseHost() + ":" + this.config.gatewayPort();
    byte[] statusPayload =
        WorldStatusPush.buildBody(
            this.config.worldName(), gatewayAddress, this.config.worldStatusText());
    log.info(
        "[WorldStatus] \u63a8\u9001 WorldInfo: \u4e16\u754c\u540d='{}' \u7f51\u5173={}"
            + " \u72b6\u6001={} body={}B",
        new Object[] {
          this.config.worldName(),
          gatewayAddress,
          this.config.worldStatusText(),
          statusPayload.length
        });
    this.sendPacket(clientSession, new Packet(65389, statusPayload));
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

  public int classIdOf(String inputClassCode) {
    if (inputClassCode != null && !inputClassCode.isBlank()) {
      try (Connection connection = this.database.open();
          PreparedStatement findClassInfo =
              connection.prepareStatement(
                  "SELECT ClassType FROM ClassInfo WHERE Id = ? LIMIT 1"); ) {
        findClassInfo.setString(1, inputClassCode);

        try (ResultSet rows = findClassInfo.executeQuery()) {
          if (rows.next()) {
            String storedClassId = rows.getString(1);
            return storedClassId == null ? 0 : Integer.parseInt(storedClassId.trim());
          }
        }
      } catch (Exception failure) {
        log.warn(
            "\u67e5 ClassInfo \u5931\u8d25 classCode={}: {}", inputClassCode, failure.toString());
      }

      log.warn("ClassInfo \u4e2d\u65e0\u804c\u4e1a\u7801 {}\uff0cclassId \u8bb0 0", inputClassCode);
      return 0;
    } else {
      return 0;
    }
  }

  public String defaultStageOf(int inputClassId) {
    String classCode = this.classCodeOf(inputClassId);
    if (classCode != null
        && !classCode.isBlank()
        && !"UNKNOWN".equals(classCode)) {
      try (Connection connection = this.database.open();
          PreparedStatement findClassInfo =
              connection.prepareStatement(
                  "SELECT ci.DefaultStage FROM ClassInfo ci JOIN StageInfo t ON"
                      + " t.Id=ci.DefaultStage WHERE ci.Id=? ORDER BY ci.row_id,t.row_id"
                      + " LIMIT 1"); ) {
        findClassInfo.setString(1, classCode);

        try (ResultSet rows = findClassInfo.executeQuery()) {
          if (rows.next()) {
            String stageName = rows.getString(1);
            return stageName != null && !stageName.isBlank() ? stageName : null;
          } else {
            return null;
          }
        }
      } catch (Exception failure) {
        log.warn(
            "\u67e5 ClassInfo.DefaultStage \u5931\u8d25 classId={}: {}",
            inputClassId,
            failure.toString());
        return null;
      }
    } else {
      return null;
    }
  }

  public void seedAppearanceFromFrames(long characterId, String characterName) {
    CharacterDao.Character character = this.characters.findById(characterId);
    if (character != null && character.name().equals(characterName)) {
      RoleProtocolMigration.apply(this.database, this.config.resourceRoot());
      this.equipmentDao.ensureDefaults(character.id(), character.classId());
      log.info(
          "[seed] Existing character business state initialized without captured identities: {}",
          characterName);
    } else {
      throw new IllegalArgumentException("Unknown character identity");
    }
  }

  public String classCodeOf(int inputClassId) {
    try (Connection connection = this.database.open();
        PreparedStatement findClassInfo =
            connection.prepareStatement("SELECT Id FROM ClassInfo WHERE ClassType = ? LIMIT 1"); ) {
      findClassInfo.setString(1, String.valueOf(inputClassId));

      try (ResultSet rows = findClassInfo.executeQuery()) {
        if (rows.next()) {
          return rows.getString(1);
        }
      }
    } catch (Exception failure) {
      log.warn("\u67e5 ClassInfo \u5931\u8d25 classId={}: {}", inputClassId, failure.toString());
    }

    log.warn(
        "ClassInfo \u4e2d\u65e0 ClassType={}\uff0c\u804c\u4e1a\u7801\u56de\u9000\u4e3a UNKNOWN",
        inputClassId);
    return "UNKNOWN";
  }

  public void startAutoAdvance(Session clientSession) {
    if (this.config.autoAdvanceEnabled()) {
      long autoAdvanceSec = (long) this.config.autoAdvanceSec();
      clientSession
          .channel()
          .eventLoop()
          .schedule(
              () -> {
                if (clientSession.channel().isActive()) {
                  if (!clientSession.shutdownRequested()) {
                    if (clientSession.switchChannelRequested()) {
                      log.info("[AutoAdvance] 客户端已自行请求切频道 —— 无需推进");
                    } else {
                      Packet currentPacket = this.loginFrames.allowSwitchChannel(clientSession);
                      log.info(
                          "[AutoAdvance] ★客户端 {}s 内未请求切频道 → 主动下发 AllowSwitchChannel(0x706C)"
                              + " 引导进入游戏服",
                          autoAdvanceSec);
                      this.sendPacket(clientSession, currentPacket);
                    }
                  }
                }
              },
              autoAdvanceSec,
              TimeUnit.SECONDS);
    }
  }

  public void startKeepAlive(Session session) {
    if (!this.config.keepAliveEnabled() || !session.handshakeDone() || !session.cryptEnabled()) {
      return;
    }

    if (enqueueIfOffLoop(session, () -> this.startKeepAlive(session))) {
      return;
    }

    session.keepAliveStarted(true);
    // The existing keepalive is a transport message, not a gameplay burst. A scene gate
    // must not hold it behind pending world packets while the client is still loading.
    KeepAliveScheduler.start(
        session.channel(),
        this.config.keepAliveSec(),
        () -> this.sendRaw(session, new Packet(29539, new byte[0])));
  }

  @Override
  public void close() {
    log.info("\u5173\u95ed\u4e0a\u4e0b\u6587");
    synchronized (FRAME_LOG_LOCK) {
      if (frameLog != null) {
        try {
          frameLog.close();
        } catch (IOException ioException) {
          log.warn("Frame log close failed", ioException);
        } finally {
          frameLog = null;
        }
      }
    }
    if (authoredPractice != null) {
      authoredPractice.close();
    }
    if (zenithPillars != null) {
      zenithPillars.detachIfActive();
    }
    this.characterGuides.close();
    this.features.close();
    if (returneeExits != null) {
      returneeExits.close();
    }
    this.database.close();
  }
}
