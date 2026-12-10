package org.jfzr.handler.domain;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.FeatureHandler;
import org.jfzr.game.GameContext;
import org.jfzr.game.GuildSync;
import org.jfzr.game.SessionSelectionSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.TutorialProgressSync;
import org.jfzr.handler.OpcodeDispatcher;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.InventoryBuilder;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PlayerManagement;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.protocol.TutorialStages;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 角色与登录生命周期领域处理器。
 * <p>负责频道切换握手、角色列表同步、角色创建/删除/恢复、进入游戏选角突发帧序列、
 * 时钟与基础参考帧同步，以及客户端新手引导与加载百分比上报。
 */
public final class RoleLifecycleDomainHandler {
  private static final Logger log = LoggerFactory.getLogger(RoleLifecycleDomainHandler.class);

  private static final int OP_SWITCH_CHANNEL = 46725;
  private static final int OP_BUSINESS_REF_6 = 48859;
  private static final int OP_BUSINESS_REF_7 = 30099;
  private static final int OP_STAGE_CLOCK = 43611;
  private static final int OP_LIST_PLAYERS = 58300;
  private static final int OP_CREATE_PLAYER = 52247;
  private static final int OP_DELETE_PLAYER = 14686;
  private static final int OP_RESTORE_PLAYER = 27262;
  private static final int OP_SELECT_PLAYER = 36015;
  private static final int OP_SET_TUTORIAL = 53327;
  private static final int OP_SYNC_PROGRESS = 2828;

  private final GameContext context;
  private final FeatureHandler features;

  /** 构造角色生命周期领域处理器。 */
  public RoleLifecycleDomainHandler(GameContext context, FeatureHandler features) {
    this.context = Objects.requireNonNull(context, "context");
    this.features = Objects.requireNonNull(features, "features");
  }

  /** 将角色与登录相关操作码注册至声明式分发器。 */
  public void register(OpcodeDispatcher.Builder builder) {
    builder
        .route(OP_SWITCH_CHANNEL, this::onSwitchChannel)
        .route(OP_BUSINESS_REF_6, (session, ignored) -> DomainPacketSupport.sendBusinessReference(this.context, session, 6))
        .route(OP_BUSINESS_REF_7, (session, ignored) -> DomainPacketSupport.sendBusinessReference(this.context, session, 7))
        .route(OP_STAGE_CLOCK, (session, ignored) -> this.context.sendPacket(session, new StageBusinessFrames(this.context).clock()))
        .route(OP_LIST_PLAYERS, this::onListPlayers)
        .route(OP_CREATE_PLAYER, this::onCreatePlayer)
        .route(OP_DELETE_PLAYER, this::onDeletePlayer)
        .route(OP_RESTORE_PLAYER, this::onRestorePlayer)
        .route(OP_SELECT_PLAYER, this::onSelectPlayer)
        .route(OP_SET_TUTORIAL, this::onSetTutorial)
        .route(OP_SYNC_PROGRESS, this::onSyncProgress);
  }

  private void onSwitchChannel(Session session, Packet packet) {
    log.info("[Game] Accepted channel handoff");
    ServerFrameCatalog catalog = new ServerFrameCatalog(this.context);
    for (int scheduleIndex = 1; scheduleIndex <= 5; scheduleIndex++) {
      GameBatch.Frame frame = catalog.frame(session, scheduleIndex);
      if (frame != null) {
        this.context.sendPacket(session, new Packet(frame.opcode(), frame.body()));
      }
    }
  }

  private void onListPlayers(Session session, Packet packet) {
    if (session.account().isEmpty()) {
      return;
    }
    ServerFrameCatalog catalog = new ServerFrameCatalog(this.context);
    for (int scheduleIndex = 8; scheduleIndex <= 13; scheduleIndex++) {
      GameBatch.Frame frame = catalog.frame(session, scheduleIndex);
      if (frame != null) {
        this.context.sendPacket(session, new Packet(frame.opcode(), frame.body()));
      }
    }
    RoleBusinessFrames roleFrames = new RoleBusinessFrames(this.context);
    for (CharacterDao.Character character : this.context.characters().listByLogin(session.account())) {
      GameBatch.registerWardrobe(this.context, character.id());
      RoleBusinessFrames.Snapshot snapshot = roleFrames.listSnapshot(session.account(), character, true);
      for (Packet rolePacket : roleFrames.listFive(snapshot)) {
        this.context.sendPacket(session, rolePacket);
      }
    }
    for (int scheduleIndex = 29; scheduleIndex <= 58; scheduleIndex++) {
      GameBatch.Frame frame = catalog.frame(session, scheduleIndex);
      if (frame != null) {
        this.context.sendPacket(session, new Packet(frame.opcode(), frame.body()));
      }
    }
  }

  private void onCreatePlayer(Session session, Packet packet) {
    if (session.account().isEmpty()) {
      return;
    }
    byte[] body = packet.body();
    String roleName = PlayerManagement.readLeadingWString(body);
    int classType = PlayerManagement.parseClassType(body, roleName);
    int gender = PlayerManagement.parsePlayerGender(body, roleName);
    if (roleName == null || roleName.isBlank() || classType <= 0 || classType > PlayerManagement.MAX_CLASS_TYPE) {
      this.context.sendPacket(session, new Packet(1230, CreateReplyBuilder.buildNg(1)));
      return;
    }
    if (this.context.characters().nameExists(session.account(), roleName)) {
      this.context.sendPacket(session, new Packet(1230, CreateReplyBuilder.buildNg(2)));
      return;
    }
    int freeSlot = this.context.characters().nextFreeSlot(session.account());
    if (freeSlot < 0) {
      this.context.sendPacket(session, new Packet(1230, CreateReplyBuilder.buildNg(3)));
      return;
    }
    PlayerManagement.Customizing customizing = PlayerManagement.parseCustomizing(body, roleName);
    int[] partHashes = PlayerManagement.parseAppearance(body, roleName);
    int[] partColors = PlayerManagement.parseAppearanceColors(body, roleName);
    CharacterDao.Character created = this.context.characters().create(
        session.account(),
        freeSlot,
        roleName,
        classType,
        gender > 0 ? gender : 1,
        partHashes != null ? partHashes : new int[7],
        partColors != null ? partColors : new int[7]);
    this.context.equipment().ensureDefaults(created.id(), created.classId());
    if (customizing != null) {
      new RoleBusinessFrames(this.context).saveCustomizing(created.id(), customizing);
    } else {
      this.context.seedAppearanceFromFrames(created.id(), this.context.classCodeOf(created.classId()));
    }
    String tutorialStage = TutorialStages.stageFor(created.classId());
    this.context.progress().upsert(created.id(), tutorialStage, this.context.stageInfos().setting("default_village"), false);
    this.context.stageLicenses().refresh(created.id());
    this.context.sendPacket(session, new Packet(1230, CreateReplyBuilder.buildOk(this.context, session.account(), created)));
  }

  private void onDeletePlayer(Session session, Packet packet) {
    String roleName = DomainPacketSupport.readLeadingWString(packet.body());
    boolean deleted = !roleName.isEmpty()
        && !session.account().isEmpty()
        && this.context.characters().markDeleted(session.account(), roleName);
    long remainingSeconds = deleted ? this.context.characters().deleteRemainingSeconds(session.account(), roleName) : 0L;
    this.context.sendPacket(
        session,
        NativeScalarCodec.encode(
            43570,
            Map.of("Result", deleted ? 0L : 1L, "PlayerId", roleName, "RemainTimeSec", remainingSeconds)));
  }

  private void onRestorePlayer(Session session, Packet packet) {
    String roleName = DomainPacketSupport.readLeadingWString(packet.body());
    boolean restored = !roleName.isEmpty()
        && !session.account().isEmpty()
        && this.context.characters().restore(session.account(), roleName);
    this.context.sendPacket(
        session,
        NativeScalarCodec.encode(11629, Map.of("Result", restored ? 0L : 1L, "PlayerId", roleName)));
  }

  private void onSelectPlayer(Session session, Packet packet) {
    String roleName = DomainPacketSupport.readLeadingWString(packet.body());
    if (roleName.isEmpty() || session.account().isEmpty()) {
      return;
    }
    SessionSelectionSync.reset(session);
    CharacterDao.Character selectedCharacter = this.context.characters().findByLoginAndName(session.account(), roleName);
    if (selectedCharacter == null) {
      return;
    }
    AccountDao.Account account = this.context.accounts().findOrCreate(session.account(), "");
    if (account != null) {
      session.accountId(account.id());
    }
    session.characterId((int) selectedCharacter.id());
    session.playerSelected(true);
    session.equipmentSnapshot(this.context.equipment().snapshot(selectedCharacter.id()));
    this.features.onCharacterReady(session);

    GameBatch.registerWardrobe(this.context, selectedCharacter.id());
    ServerFrameCatalog burstCatalog = new ServerFrameCatalog(this.context).readOnlyBurst(session);
    for (int scheduleIndex = 59; scheduleIndex <= 147; scheduleIndex++) {
      if (scheduleIndex == 146) {
        continue;
      }
      if (scheduleIndex == 62) {
        CharacterDao.Character activeCharacter = this.context.characters().findById((long) session.characterId());
        if (FeatureConfig.INVENTORY_DYNAMIC) {
          this.features.pushInventory(session);
        } else {
          try (var connection = this.context.database().open()) {
            for (int tabIndex = 0; tabIndex < 13; tabIndex++) {
              int capacity = InventoryCapacityDao.capacity(connection, activeCharacter.id(), tabIndex);
              this.context.sendPacket(
                  session,
                  new Packet(63012, InventoryBuilder.build(session.account(), activeCharacter.name(), tabIndex, List.of(), capacity)));
            }
          } catch (Exception snapshotError) {
            throw new IllegalStateException("Unable to snapshot inventory capacities", snapshotError);
          }
        }
      }
      GameBatch.Frame frame = burstCatalog.frame(session, scheduleIndex);
      if (frame != null) {
        this.context.sendPacket(session, new Packet(frame.opcode(), frame.body()));
      }
    }
    GuildSync.snapshot(this.context, session, false);
  }

  private void onSetTutorial(Session session, Packet packet) {
    CharacterDao.Character character = DomainPacketSupport.findSelectedCharacter(this.context, session);
    if (character == null) {
      return;
    }
    TutorialProgressSync.Report report = TutorialProgressSync.parseReport(packet.body());
    if (report != null && character.name().equals(report.playerId()) && !report.tutorialId().isEmpty()) {
      TutorialProgressSync.publishCompletion(this.context, session, report.tutorialId());
    }
  }

  private void onSyncProgress(Session session, Packet packet) {
    if (packet.bodyLength() >= 4) {
      long percentage = new PacketReader(packet.body()).u32();
      this.context.sendPacket(
          session,
          NativeScalarCodec.encode(
              4456,
              Map.of("ActorSerial", Integer.toUnsignedLong(session.playerSerial()), "Percentage", percentage)));
    }
  }
}
