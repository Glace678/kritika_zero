package org.jfzr.handler.domain;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.combat.ChaosTower;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.feature.FeatureHandler;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.GameContext;
import org.jfzr.game.GuildSync;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.QuestSceneSync;
import org.jfzr.game.QuestSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.StageLicenseSync;
import org.jfzr.game.StarterQuestSync;
import org.jfzr.handler.OpcodeDispatcher;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.protocol.TutorialStages;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 关卡准入、副本与混沌之塔开局、场景资源加载（{@code StageLoadRequest} / {@code StageLoaded}）领域处理器。
 */
public final class StageDungeonDomainHandler {
  private static final Logger log = LoggerFactory.getLogger(StageDungeonDomainHandler.class);

  private static final int OP_STAGE_ENTER = 26606;
  private static final int OP_STAGE_ENTER_MID = 53775;
  private static final int OP_STAGE_LOAD_REQUEST = 65175;
  private static final int OP_STAGE_LOADED_PRIMARY = 36188;
  private static final int OP_STAGE_LOADED_SECONDARY = 36915;

  private static final int F_ALL_LOAD_END = 5623;
  private static final int F_VILLAGE_LOAD_END = 12378;
  private static final int F_CHANGE_SECTOR_LOAD_END = 31622;

  private record EntryRoute(boolean firstPlay, String stageId, String sectorId, boolean village) {}

  private final GameContext context;
  private final QuestSync questSync;
  private final StageSceneIdentityPublisher scenePublisher;
  private final StageSectorReturnHandler sectorReturnHandler;

  /** 构造关卡生命周期领域处理器。 */
  public StageDungeonDomainHandler(GameContext context, FeatureHandler features, QuestSync questSync) {
    this.context = Objects.requireNonNull(context, "context");
    Objects.requireNonNull(features, "features");
    this.questSync = Objects.requireNonNull(questSync, "questSync");
    this.scenePublisher = new StageSceneIdentityPublisher(context, features);
    this.sectorReturnHandler = new StageSectorReturnHandler(context, questSync);
  }

  /** 将关卡准入、加载、切图、返城与通关翻牌操作码注册至声明式分发器。 */
  public void register(OpcodeDispatcher.Builder builder) {
    builder
        .route(OP_STAGE_ENTER, this::onStageEnter)
        .route(OP_STAGE_ENTER_MID, this::onStageEnterMid)
        .route(OP_STAGE_LOAD_REQUEST, this::onStageLoadRequest)
        .routes(this::onStageLoaded, OP_STAGE_LOADED_PRIMARY, OP_STAGE_LOADED_SECONDARY);
    this.sectorReturnHandler.register(builder);
  }

  /** 下发扇区清场与传送门解锁协议序列（幂等防重）。 */
  public void sendWarpGateOpen(Session session) {
    this.sectorReturnHandler.sendWarpGateOpen(session);
  }

  /** 触发关卡领主击杀后的通关任务推进、新手完成标记与结算奖励面板下发。 */
  public void sendStageClearSettlement(Session session) {
    this.sectorReturnHandler.sendStageClearSettlement(session);
  }

  private EntryRoute resolveEntryRoute(CharacterDao.Character character) {
    String defaultVillage = this.context.stageInfos().setting("default_village");
    CharacterProgressDao.Progress progress = this.context.progress().find(character.id());
    boolean tutorialCompleted = progress != null && progress.tutorialDone();
    if (!tutorialCompleted && character.level() <= 1) {
      String tutorialStage = progress != null && progress.tutorialStage() != null && !progress.tutorialStage().isBlank()
          ? progress.tutorialStage()
          : TutorialStages.stageFor(character.classId());
      if (tutorialStage == null || tutorialStage.isBlank()) {
        tutorialStage = this.context.stageInfos().firstPlayableStage();
      }
      String startSector = this.context.stageInfos().startingSector(tutorialStage);
      return new EntryRoute(true, tutorialStage, startSector != null ? startSector : "Sector01", false);
    }
    String villageId = progress != null && progress.currentVillage() != null && !progress.currentVillage().isBlank()
        ? progress.currentVillage()
        : defaultVillage;
    String startSector = this.context.stageInfos().startingSector(villageId);
    return new EntryRoute(false, villageId, startSector != null ? startSector : "Sector01", true);
  }

  private void onStageEnter(Session session, Packet packet) {
    CharacterDao.Character character = DomainPacketSupport.findSelectedCharacter(this.context, session);
    if (character == null) {
      return;
    }
    EntryRoute route = this.resolveEntryRoute(character);
    session.currentStage(route.stageId());
    session.villageEntry(route.village());
    session.entrySector(route.sectorId());
    session.stageRoom().combat().setCurrentSector(session, route.sectorId());
    session.combatBossSector(!route.village() && this.context.stageInfos().bossSector(route.stageId(), route.sectorId()));
    session.identityFrameSent(false);
    session.loadRound(0);
    session.postEnterSent(false);
    session.round1TailSent(false);
    if (route.village()) {
      session.villageASent(false);
      session.villageCSent(false);
      this.context.progress().touchVillageOnLogin(character.id());
    } else {
      session.dungeonDifficulty(1);
      session.dungeonRunId(UUID.randomUUID().toString());
      session.dungeonRunStartedAtMillis(System.currentTimeMillis());
      session.stageRoom().combat().resetSectorClear();
    }
    if (!session.availableAllScanned()) {
      this.questSync.registerStageAvailable(session, true);
      session.availableAllScanned(true);
    }
    if (route.firstPlay() && StarterQuestSync.eligibleTransition(this.context, session)) {
      this.questSync.restore(session);
    }
    Packet joinPacket = new StageBusinessFrames(this.context)
        .joinVillage(session, route.stageId(), route.sectorId(), route.firstPlay(), false, false);
    this.context.sendPacket(session, joinPacket);
  }

  private void onStageEnterMid(Session session, Packet packet) {
    StartStagePacket.Result startRequest = StartStagePacket.parse(packet.body());
    if (startRequest == null) {
      return;
    }
    StageLicenseDao.Stage targetStage = DungeonEntry.authorize(this.context, session, startRequest);
    if (targetStage == null) {
      return;
    }
    var combat = session.stageRoom().combat();
    if (combat.tower() != null && ChaosTower.ID.equals(targetStage.id()) && !startRequest.restart()) {
      return;
    }
    ChaosTower towerRoute = ChaosTower.ID.equals(targetStage.id())
        ? ChaosTower.create(
            this.context.database(),
            Path.of(this.context.config().effectiveResourceRoot()),
            startRequest.difficulty(),
            ThreadLocalRandom.current())
        : null;

    if (session.enter151Pending()) {
      session.enter151Pending(false);
    }
    boolean firstEntry = startRequest.firstEntry();
    boolean tutorialLoaded = session.tutorialASent();
    boolean wasInVillage = session.villageEntry();
    String previousStage = session.currentStage();
    boolean stageChanged = wasInVillage || previousStage == null || !previousStage.equals(targetStage.id());
    if (wasInVillage) {
      session.captureVillageGateReturn();
    }
    session.resetQuestActors();
    session.identityFrameSent(false);
    session.loadRound(0);
    session.round1TailSent(false);
    session.postEnterSent(false);
    session.currentStage(targetStage.id());
    session.villageEntry("VILLAGE".equals(targetStage.type()));
    if (session.villageEntry()) {
      session.villageASent(false);
      session.villageCSent(false);
    }
    session.dungeonDifficulty(startRequest.difficulty());
    session.nextStageEntry(tutorialLoaded && !wasInVillage && !Objects.equals(previousStage, targetStage.id()));

    boolean shouldResetRun = towerRoute != null
        || stageChanged
        || firstEntry
        || startRequest.restart()
        || !session.currentStage().equals(session.sectorResetStage());
    if (shouldResetRun) {
      if (!session.villageEntry()) {
        session.dungeonRunId(UUID.randomUUID().toString());
        session.dungeonRunStartedAtMillis(System.currentTimeMillis());
        session.stageRoom().metrics().reset();
      }
      session.sectorResetStage(session.currentStage());
      session.clearedSectors().clear();
      session.clearWaveAckCounts();
      session.monsterDeathOpenedDoor(false);
      session.pendingSectorName(null);
      session.pendingSectorTail(null);
      session.pendingLoadEndBody(null);
      session.changeSectorLoadEndSent(false);
      combat.resetSectorClear();
      combat.resetWaveSerials();
    }

    combat.tower(towerRoute);
    if (towerRoute != null) {
      session.clearedSectors().clear();
      session.clearWaveAckCounts();
      session.monsterDeathOpenedDoor(false);
      session.pendingSectorName(null);
      session.pendingSectorTail(null);
      session.pendingLoadEndBody(null);
    }
    String startingSector = towerRoute == null
        ? this.context.stageInfos().startingSector(session.currentStage())
        : towerRoute.source().sector();
    if (startingSector == null || startingSector.isBlank()) {
      startingSector = "Sector01";
    }
    combat.setCurrentSector(session, startingSector);
    session.combatBossSector(
        towerRoute == null
            ? this.context.stageInfos().bossSector(session.currentStage(), session.combatSector())
            : towerRoute.last());

    if (session.villageEntry()) {
      for (int scheduleIndex : this.context.stageInfos().sequence("village.data")) {
        DomainPacketSupport.sendBusinessReference(this.context, session, scheduleIndex);
      }
    } else {
      session.gate().open("StartStage " + session.currentStage());
      this.questSync.recordEntry(session);
      this.questSync.stageEvent(session, false);
      this.questSync.registerStageAvailable(session, false);
      this.scenePublisher.sendStageData(session, startRequest);
    }
  }

  private void onStageLoadRequest(Session session, Packet packet) {
    CharacterDao.Character character = DomainPacketSupport.findSelectedCharacter(this.context, session);
    if (character == null) {
      return;
    }
    StageBusinessFrames stageFrames = new StageBusinessFrames(this.context);

    if (session.villageEntry()) {
      for (int scheduleIndex = 629; scheduleIndex <= 632; scheduleIndex++) {
        DomainPacketSupport.sendBusinessReference(this.context, session, scheduleIndex);
      }
      this.scenePublisher.sendIdentityFrame(session, character);
      this.scenePublisher.sendSetEquipment(session, character);
      this.scenePublisher.sendActualOtherPlayers(session);
      GameBatch.registerWardrobe(this.context, character.id());
      RoleBusinessFrames roleFrames = new RoleBusinessFrames(this.context);
      RoleBusinessFrames.Snapshot snapshot = roleFrames.snapshot(session.account(), character, true);
      for (Packet rolePacket : roleFrames.listFive(snapshot)) {
        this.context.sendPacket(session, rolePacket);
      }
      session.villageASent(true);
      return;
    }

    if (session.pendingSectorTail() != null || session.pendingLoadEndBody() != null) {
      if (!session.identityFrameSent()) {
        this.scenePublisher.sendIdentityFrame(session, character);
      }
      this.scenePublisher.sendSynthesizedSpawns(session);
      for (Packet fixedNpcPacket : session.stageRoom().combat().tower() == null ? stageFrames.fixedNpcs(session) : List.<Packet>of()) {
        this.context.sendPacket(session, fixedNpcPacket);
      }
      if (session.stageRoom().combat().tower() == null && !session.combatBossSector()) {
        for (Packet questTailPacket : stageFrames.questTail(session)) {
          this.context.sendPacket(session, questTailPacket);
        }
      }
      byte[] changeEndBody = session.pendingLoadEndBody();
      if (changeEndBody == null) {
        float[] startPos = this.scenePublisher.stageStartPosition(character, session);
        changeEndBody = CombatHandler.buildChangeSectorLoadEnd(session.playerSerial(), startPos[0], startPos[1], startPos[2], 0, 0, 1);
      }
      this.context.sendPacket(session, new Packet(F_CHANGE_SECTOR_LOAD_END, changeEndBody));
      session.changeSectorLoadEndSent(true);
      session.pendingLoadEndBody(null);
      session.pendingSectorTail(null);
      return;
    }

    this.scenePublisher.sendIdentityFrame(session, character);
    this.scenePublisher.sendSetEquipment(session, character);
    this.scenePublisher.sendSynthesizedSpawns(session);
    for (Packet fixedNpcPacket : session.stageRoom().combat().tower() == null ? stageFrames.fixedNpcs(session) : List.<Packet>of()) {
      this.context.sendPacket(session, fixedNpcPacket);
    }
    if (session.stageRoom().combat().tower() == null && !session.combatBossSector()) {
      for (Packet questTailPacket : stageFrames.questTail(session)) {
        this.context.sendPacket(session, questTailPacket);
      }
    }
    this.context.sendPacket(session, stageFrames.loadEnd(session));
    session.tutorialASent(true);
  }

  private void onStageLoaded(Session session, Packet packet) {
    if (session.combatSector() == null && session.currentStage() != null) {
      session.stageRoom().combat().setCurrentSector(session, this.context.stageInfos().startingSector(session.currentStage()));
    }
    CharacterDao.Character character = DomainPacketSupport.findSelectedCharacter(this.context, session);
    if (character == null) {
      return;
    }

    if (session.villageEntry()) {
      if (!session.villageCSent()) {
        session.villageCSent(true);
        try (var ignoredBatch = this.context.writeBatch(session)) {
          for (Packet fixedNpcPacket : new StageBusinessFrames(this.context).fixedNpcs(session)) {
            this.context.sendPacket(session, fixedNpcPacket);
          }
          this.context.sendPacket(session, new Packet(F_VILLAGE_LOAD_END, new byte[0]));
          log.info("[Game]   ★已下发 0x305A VillageLoadEnd (0B) —— 通知客户端关闭城镇加载页");

          ServerFrameCatalog villageCatalog = new ServerFrameCatalog(this.context);
          for (int scheduleIndex = 653; scheduleIndex <= 738; scheduleIndex++) {
            int opcode = ServerFrameCatalog.opcodeAt(scheduleIndex);
            if (opcode != 27988 && opcode != 24299 && opcode != 3872) {
              GameBatch.Frame refFrame = villageCatalog.frame(session, scheduleIndex);
              if (refFrame != null) {
                this.context.sendPacket(session, new Packet(refFrame.opcode(), refFrame.body()));
              }
            }
          }
        }
        this.questSync.restore(session);
        QuestSceneSync.publish(this.context, session);
        StageLicenseSync.publish(this.context, session);
        GuildSync.publish(this.context, session);
      }
      session.gate().close(session, (targetSession, opcode, body) -> this.context.sendRaw(targetSession, new Packet(opcode, body)), "Village StageLoaded");
      return;
    }

    session.stageRoom().combat().flushPendingAlive(session);
    this.questSync.restore(session);
    QuestSceneSync.publish(this.context, session);
    MonsterLootSync.restore(this.context, session);
    ActorEquipmentStatusSync.publish(this.context, session);
    session.gate().close(session, (targetSession, opcode, body) -> this.context.sendRaw(targetSession, new Packet(opcode, body)), "Dungeon StageLoaded");
    this.context.sendPacket(session, new Packet(F_ALL_LOAD_END, new byte[0]));
    if (session.stageRoom().combat().sectorAliveCount() == 0
        && !session.combatBossSector()
        && !session.monsterDeathOpenedDoor()) {
      this.sendWarpGateOpen(session);
    }
  }
}
