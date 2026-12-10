package org.jfzr.handler.domain;

import java.util.Objects;
import org.jfzr.combat.ChaosTower;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.MonsterExperienceSync;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.QuestSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.StageSettlementSync;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.handler.OpcodeDispatcher;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.VillageReturnCodec;
import org.jfzr.session.Session;

/**
 * 副本扇区传送切图（55123）、返城状态清理（37951）、传送门开启与通关翻牌奖励结算（6941/15295）领域处理器。
 */
public final class StageSectorReturnHandler {
  private static final int OP_CHANGE_SECTOR = 55123;
  private static final int OP_RETURN_VILLAGE = 37951;
  private static final int OP_STAGE_REWARD = 6941;
  private static final int OP_STAGE_CLEAR = 15295;
  private static final int F_SECTOR_CLEAR = 15710;
  private static final int F_ENABLE_WARP_GATE = 17361;

  private final GameContext context;
  private final QuestSync questSync;
  private final StageSettlementSync stageSettlement;

  /** 构造扇区切换、返城与通关结算领域处理器。 */
  public StageSectorReturnHandler(GameContext context, QuestSync questSync) {
    this.context = Objects.requireNonNull(context, "context");
    this.questSync = Objects.requireNonNull(questSync, "questSync");
    this.stageSettlement = new StageSettlementSync(context);
  }

  /** 将切图、返城、通关与翻牌奖励操作码注册至声明式分发器。 */
  public void register(OpcodeDispatcher.Builder builder) {
    builder
        .route(OP_CHANGE_SECTOR, this::onChangeSector)
        .route(OP_RETURN_VILLAGE, this::onReturnVillage)
        .route(OP_STAGE_REWARD, this::onStageReward)
        .route(OP_STAGE_CLEAR, this::onStageClear);
  }

  /** 下发扇区清场与传送门解锁协议序列（幂等防重）。 */
  public void sendWarpGateOpen(Session session) {
    if (session.monsterDeathOpenedDoor()) {
      return;
    }
    if (session.stageRoom().combat().tower() != null && !session.stageRoom().combat().towerMayAdvance()) {
      return;
    }
    session.monsterDeathOpenedDoor(true);
    String sectorId = session.combatSector() != null ? session.combatSector() : "Sector01";
    this.context.sendPacket(session, new Packet(F_SECTOR_CLEAR, CombatHandler.buildSectorClear(session.playerSerial(), sectorId, false)));
    this.context.sendPacket(session, new Packet(F_ENABLE_WARP_GATE, CombatHandler.buildEnableWarpGate(1)));
  }

  /** 触发关卡领主击杀后的通关任务推进、新手完成标记与结算奖励面板下发。 */
  public void sendStageClearSettlement(Session session) {
    ChaosTower tower = session.stageRoom().combat().tower();
    if (tower != null) {
      tower.prepareSettlement(this.context, session);
    }
    this.questSync.stageEvent(session, true);
    DomainPacketSupport.markTutorialDone(this.context, this.questSync, session);
    this.stageSettlement.open(session);
  }

  private void onChangeSector(Session session, Packet packet) {
    if (session.villageEntry()) {
      return;
    }
    String currentStage = session.currentStage();
    String currentSector = session.combatSector();
    String warpGateId = DomainPacketSupport.readLeadingWString(packet.body());
    if (currentStage == null || currentSector == null || warpGateId.isEmpty()) {
      return;
    }

    var roomCombat = session.stageRoom().combat();
    ChaosTower tower = roomCombat.tower();
    if (tower != null) {
      if (!roomCombat.towerMayAdvance() || !tower.advance(warpGateId)) {
        return;
      }
      roomCombat.resetSectorClear();
      roomCombat.setCurrentSector(session, tower.source().sector());
      roomCombat.resetWaveSerials();
      session.clearWaveAckCounts();
      session.combatBossSector(tower.last());
      session.monsterDeathOpenedDoor(false);
      session.changeSectorLoadEndSent(false);
      float[] centerPos = tower.center();
      session.scenePosition(centerPos);
      session.gate().open("Tower floor transition");
      this.context.sendPacket(session, tower.geometry(session));
      this.context.sendPacket(session, new StageBusinessFrames(this.context).clock());
      session.pendingSectorName(tower.source().sector());
      session.pendingSectorTail(new int[]{1, 0, 1, 0, 1, -1});
      session.pendingLoadEndBody(
          CombatHandler.buildChangeSectorLoadEnd(session.playerSerial(), centerPos[0], centerPos[1], centerPos[2], 0, 0, 1));
      return;
    }

    StageInfoDao.Destination destination = this.context.stageInfos().destination(currentStage, currentSector, warpGateId);
    if (destination == null || !currentStage.equals(destination.stageId())) {
      return;
    }

    this.questSync.drainDeaths(session);
    MonsterLootSync.drain(this.context, session);
    MonsterExperienceSync.drain(this.context, session);

    session.clearedSectors().add(currentSector);
    roomCombat.resetSectorClear();
    roomCombat.setCurrentSector(session, destination.sectorId());
    boolean bossSector = this.context.stageInfos().bossSector(currentStage, destination.sectorId());
    session.combatBossSector(bossSector);
    session.baseNpcIds(this.context.stageInfos().baseNpcs(currentStage, destination.sectorId()));
    roomCombat.resetWaveSerials();
    session.clearWaveAckCounts();
    session.monsterDeathOpenedDoor(false);
    session.changeSectorLoadEndSent(false);

    float[] spawnCoords = this.context.stageInfos().spawn(destination);
    session.scenePosition(new float[]{spawnCoords[0], spawnCoords[1], spawnCoords[2]});
    if (spawnCoords.length >= 5) {
      session.sceneDirection(new float[]{spawnCoords[3], 0.0F, spawnCoords[4]});
    }
    session.gate().open("ChangeSector " + destination.sectorId());
    StageBusinessFrames stageFrames = new StageBusinessFrames(this.context);
    this.context.sendPacket(session, stageFrames.changeSector(session, destination));
    this.context.sendPacket(session, stageFrames.clock());
    session.pendingSectorName(destination.sectorId());
    session.pendingSectorTail(new int[]{1, 0, 1, 0, bossSector ? 0 : 1, -1});
    float dirX = spawnCoords.length >= 5 ? spawnCoords[3] : 0.0F;
    float dirZ = spawnCoords.length >= 5 ? spawnCoords[4] : 1.0F;
    session.pendingLoadEndBody(
        CombatHandler.buildChangeSectorLoadEnd(
            session.playerSerial(), spawnCoords[0], spawnCoords[1], spawnCoords[2], dirX, 0.0F, dirZ));
  }

  private void resetDungeonStateOnReturnVillage(Session session) {
    session.leaveStageRoom();
    session.clearWaveAckCounts();
    session.pendingSectorTail(null);
    session.pendingSectorName(null);
    session.pendingLoadEndBody(null);
    session.pendingSpawnBodies(null);
    session.pendingReopenGate(null);
    session.changeSectorLoadEndSent(false);
    session.monsterDeathOpenedDoor(false);
    session.clearedSectors().clear();
    session.resetQuestActors();
    session.dungeonRunId(null);
    session.dungeonRunStartedAtMillis(0L);
  }

  private void onReturnVillage(Session session, Packet packet) {
    CharacterDao.Character character = DomainPacketSupport.findSelectedCharacter(this.context, session);
    if (character == null) {
      return;
    }
    this.questSync.drainDeaths(session);
    MonsterLootSync.drain(this.context, session);
    MonsterExperienceSync.drain(this.context, session);

    StageLicenseDao.ReturnPoint returnPoint = VillageReturnSync.departure(session);
    CharacterProgressDao.Progress progress = this.context.progress().find(character.id());
    String villageId = returnPoint != null && returnPoint.village() != null && !returnPoint.village().isBlank()
        ? returnPoint.village()
        : (progress != null && progress.currentVillage() != null && !progress.currentVillage().isBlank()
            ? progress.currentVillage()
            : this.context.stageInfos().setting("default_village"));
    String sectorId = returnPoint != null && returnPoint.sector() != null && !returnPoint.sector().isBlank()
        ? returnPoint.sector()
        : this.context.stageInfos().startingSector(villageId);
    if (sectorId == null || sectorId.isBlank()) {
      sectorId = "Sector01";
    }

    DomainPacketSupport.markTutorialDone(this.context, this.questSync, session);
    this.resetDungeonStateOnReturnVillage(session);
    session.currentStage(villageId);
    session.villageEntry(true);
    session.villageASent(false);
    session.villageCSent(false);
    session.identityFrameSent(false);
    session.combatBossSector(false);
    session.stageRoom().combat().setCurrentSector(session, sectorId);
    if (returnPoint != null) {
      session.pendingVillageReturn(returnPoint);
    }
    this.context.progress().recordVillageEnter(character.id(), villageId);

    long timestamp = System.currentTimeMillis() & 0xFFFFFFFFL;
    this.context.sendPacket(session, new Packet(VillageReturnCodec.RESULT, VillageReturnCodec.success(villageId, sectorId, timestamp)));
  }

  private void onStageReward(Session session, Packet packet) {
    ChaosTower tower = session.stageRoom().combat().tower();
    if (tower != null) {
      tower.reserveServiceSlot(session);
    }
    this.stageSettlement.claim(session, packet.body());
    if (tower != null) {
      tower.publishService(this.context, session);
    }
    DomainPacketSupport.markTutorialDone(this.context, this.questSync, session);
  }

  private void onStageClear(Session session, Packet packet) {
    if (session.stageRoom().combat().takeSettlementRequested() || session.stageRoom().combat().settlementDone()) {
      this.sendStageClearSettlement(session);
    }
  }
}
