package org.jfzr.handler.domain;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.combat.ChaosTower;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.MonsterExperienceSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.StageSegmentSynthesizer;
import org.jfzr.game.StageSettlementSync;
import org.jfzr.game.TutorialProgressSync;
import org.jfzr.handler.OpcodeDispatcher;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.VillageReturnCodec;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 扇区切换（0xD753）、清场开门、回城（0x943F）、通关结算（0xBA2A/0x3BBF）与翻牌领奖（0x1B1D）领域处理器。
 */
public final class StageSectorReturnHandler {
  private static final Logger log = LoggerFactory.getLogger(StageSectorReturnHandler.class);
  private static final int OP_STAGE_REWARD = 6941;
  private static final int OP_STAGE_CLEAR = 15295;
  private static final int OP_RETURN_VILLAGE = 37951;
  private static final int OP_CHANGE_SECTOR = 55123;
  private static final int F_STAGE_CLEAR = 8773;
  private static final int F_RETURN_VILLAGE_ACK = 11111;
  private static final int F_SECTOR_CLEAR = 15710;
  private static final int F_ENABLE_WARP_GATE = 17361;
  private static final boolean EXTRA_SWITCH_FRAMES =
      Boolean.parseBoolean(System.getProperty("jfzr.extraSwitchFrames", "true"));
  private static final boolean SECTOR_SWITCH_ENABLED =
      Boolean.parseBoolean(System.getProperty("jfzr.sectorSwitch", "true"));
  private static final boolean OFFICIAL_ONLY =
      Boolean.parseBoolean(System.getProperty("jfzr.officialOnly", "false"));

  private final GameContext ctx;
  private final DomainPacketSupport support;
  private final StageSceneIdentityPublisher identityPublisher;
  private final StageSettlementSync stageSettlement;

  public StageSectorReturnHandler(
      DomainPacketSupport support,
      StageSceneIdentityPublisher identityPublisher,
      StageSettlementSync stageSettlement) {
    this.support = Objects.requireNonNull(support, "support");
    this.ctx = support.context();
    this.identityPublisher = Objects.requireNonNull(identityPublisher, "identityPublisher");
    this.stageSettlement = Objects.requireNonNull(stageSettlement, "stageSettlement");
  }

  /** 注册换区、回城、通关与结算翻牌操作码。 */
  public void registerRoutes(OpcodeDispatcher.Builder builder) {
    builder
        .route(OP_CHANGE_SECTOR, this::onChangeSector)
        .route(OP_RETURN_VILLAGE, this::onReturnVillage)
        .route(OP_STAGE_CLEAR, this::onStageClear)
        .route(OP_STAGE_REWARD, this::onStageReward);
  }

  private void onChangeSector(Session session, Packet packet) {
    if (!SECTOR_SWITCH_ENABLED) {
      return;
    }
    String stageId = session.currentStage();
    String currentSector = session.combatSector();
    String gateName = DomainPacketSupport.firstWString(packet.body());
    if (stageId == null || currentSector == null) {
      return;
    }
    StageCombatState combat = session.stageRoom().combat();
    ChaosTower tower = combat.tower();
    if (tower != null) {
      if (!combat.towerMayAdvance() || !tower.advance(gateName)) {
        return;
      }
      combat.resetSectorClear();
      combat.setCurrentSector(session, tower.source().sector());
      combat.resetWaveSerials();
      session.clearWaveAckCounts();
      session.combatBossSector(tower.last());
      session.monsterDeathOpenedDoor(false);
      session.changeSectorLoadEndSent(false);
      float[] pos = tower.center();
      session.scenePosition(pos);
      session.gate().open("Tower floor transition");
      this.ctx.sendPacket(session, tower.geometry(session));
      this.ctx.sendPacket(session, new StageBusinessFrames(this.ctx).clock());
      session.pendingSectorName(tower.source().sector());
      session.pendingSectorTail(new int[] {1, 0, 1, 0, 1, -1});
      session.pendingLoadEndBody(
          CombatHandler.buildChangeSectorLoadEnd(session.playerSerial(), pos[0], pos[1], pos[2], 0, 0, 1));
      return;
    }

    StageInfoDao.Destination dest = this.ctx.stageInfos().destination(stageId, currentSector, gateName);
    if (dest == null || !stageId.equals(dest.stageId())) {
      log.warn("[Game] No same-stage portal link: {}/{}/{}", stageId, currentSector, gateName);
      return;
    }
    StageSegmentSynthesizer.TransferPlan plan;
    try (Connection conn = this.ctx.database().open()) {
      plan = StageSegmentSynthesizer.sectorTransfer(conn, this.ctx.stageInfos(), stageId, dest.sectorId());
    } catch (SQLException ex) {
      throw new IllegalStateException("Read sector business content failed", ex);
    }
    if (plan == null) {
      return;
    }

    float[] spawn = this.ctx.stageInfos().spawn(dest);
    boolean alreadyCleared = session.clearedSectors().contains(stageId + "/" + dest.sectorId());
    if (alreadyCleared) {
      session.pendingReopenGate(dest.sectorId());
    }

    this.support.questSync().drainDeaths(session);
    MonsterExperienceSync.drain(this.ctx, session);
    session.stageRoom().combat().resetSectorClear();
    session.stageRoom().combat().setCurrentSector(session, dest.sectorId());
    session.combatBossSector(plan.boss());
    session.baseNpcIds(this.ctx.stageInfos().baseNpcs(stageId, dest.sectorId()));
    session.stageRoom().combat().resetWaveSerials();
    session.clearWaveAckCounts();
    this.support.sendSectorFrames(session, "pre");
    session.changeSectorLoadEndSent(false);
    session.gate().open("ChangeSector(0xD753)");
    if (EXTRA_SWITCH_FRAMES) {
      this.identityPublisher.sendIdentityFrameAt(session, this.support.charOf(session), spawn[0], spawn[1], spawn[2]);
    }

    session.scenePosition(new float[] {spawn[0], spawn[1], spawn[2]});
    session.sceneDirection(new float[] {spawn[3], 0.0F, spawn[4]});
    this.support.sendSetEquipment(session, this.support.charOf(session), "sector equipment");
    StageBusinessFrames businessFrames = new StageBusinessFrames(this.ctx);
    this.ctx.sendPacket(session, businessFrames.changeSector(session, dest));
    this.ctx.sendPacket(session, businessFrames.clock());
    session.pendingSectorName(dest.sectorId());
    session.pendingSectorTail(plan.pendingTail(alreadyCleared));
    session.pendingLoadEndBody(
        CombatHandler.buildChangeSectorLoadEnd(
            session.playerSerial(), spawn[0], spawn[1], spawn[2], spawn[3], 0.0F, spawn[4]));
    log.info("[Game] business portal {}/{}/{} -> {}/{} cleared={}",
        stageId, currentSector, gateName, stageId, dest.sectorId(), alreadyCleared);
  }

  private void resetDungeonStateOnReturnVillage(Session session) {
    String previousStage = session == null ? null : session.currentStage();
    session.leaveStageRoom();
    session.clearWaveAckCounts();
    session.pendingSectorTail(null);
    session.pendingSectorName(null);
    session.changeSectorLoadEndSent(false);
    session.combatBossSector(false);
    session.sectorResetStage(null);
    session.clearedSectors().clear();
    log.info("[Game]   ★返回城镇 ⇒ 已重置副本状态（原 stage={}）", previousStage);
  }

  private void onReturnVillage(Session session, Packet packet) {
    log.info("[Game] ★ReturnVillage(0x943F) 收到 body={}", Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 40)));
    MonsterExperienceSync.drain(this.ctx, session);
    this.resetDungeonStateOnReturnVillage(session);
    CharacterDao.Character character =
        session.characterId() > 0 ? this.ctx.characters().findById((long) session.characterId()) : null;
    String targetVillage = null;
    if (character != null) {
      try {
        targetVillage = this.ctx.stageLicenses().latestOriginVillage(character.id());
      } catch (RuntimeException ex) {
        log.warn("[Game]   读取回城来源城镇失败: {}", ex.getMessage());
      }
      if (targetVillage == null || targetVillage.isBlank()) {
        try {
          CharacterProgressDao.Progress progress = this.ctx.progress().find(character.id());
          if (progress != null && progress.currentVillage() != null && !progress.currentVillage().isBlank()) {
            targetVillage = progress.currentVillage();
          }
        } catch (RuntimeException ex) {
          log.warn("[Game]   读取最后所在城镇失败: {}", ex.getMessage());
        }
      }
    }
    if (targetVillage == null || targetVillage.isBlank()) {
      targetVillage = this.ctx.stageInfos().setting("default_village");
    }

    StageLicenseDao.ReturnPoint returnPoint =
        character == null ? null : this.ctx.stageLicenses().latestOriginPoint(character.id(), targetVillage);
    String targetSector = returnPoint == null ? this.ctx.stageInfos().startingSector(targetVillage) : returnPoint.sector();
    session.pendingVillageReturn(returnPoint);
    if (character != null) {
      try {
        boolean tutorialDone = this.ctx.tutorials().state(character.id()).tutorialDone();
        this.ctx.progress().recordVillageEnter(character.id(), targetVillage);
        if (!tutorialDone) {
          TutorialProgressSync.publishCompletion(this.ctx, session, character.name());
        }
      } catch (RuntimeException ex) {
        log.warn("[Game]   记录回村失败: {}", ex.getMessage());
      }
    }

    session.dungeonRunId(null);
    session.dungeonRunStartedAtMillis(0L);
    session.villageEntry(true);
    session.resetQuestActors();
    session.villageASent(false);
    session.villageCSent(false);
    session.identityFrameSent(false);
    session.currentStage(targetVillage);
    session.combatSector(targetSector);
    byte[] ackBody = VillageReturnCodec.success(targetVillage, targetSector, System.currentTimeMillis());
    this.ctx.sendPacket(session, new Packet(F_RETURN_VILLAGE_ACK, ackBody));
    log.info("[dungeon-return] 0x2B67 ReturnVillage village={} sector={} bytes={} acknowledges=0x943F",
        targetVillage, targetSector, ackBody.length);
  }

  private void onStageReward(Session session, Packet packet) {
    ChaosTower tower = session.stageRoom().combat().tower();
    if (tower != null) {
      tower.reserveServiceSlot(session);
    }
    this.stageSettlement.claim(session, packet.body());
    if (tower != null) {
      tower.publishService(this.ctx, session);
    }
  }

  private void onStageClear(Session session, Packet packet) {
    log.info("[Game] ★StageClear(0x3BBF) 收到 len={} body={}",
        packet.bodyLength(), Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 60)));
    CharacterDao.Character character =
        session.characterId() > 0 ? this.ctx.characters().findById((long) session.characterId()) : null;
    if (character != null) {
      this.ctx.progress().find(character.id());
      log.info("[Game]   ★通关：教程关结束时机已改为「角色第一次进入村庄」（此处不再标记 tutorial_done）");
    }
    byte[] body = packet.body();
    this.ctx.sendPacket(session, new Packet(F_STAGE_CLEAR, body == null ? new byte[0] : body));
    log.info("[Game]   StageClear → 已回 0x2245 应答 ({}B)", body == null ? 0 : body.length);
  }

  /** 使用预占/失败回退语义下发副本通关结算序列（保留 main PR #10 1584f32 修复）。 */
  public void sendStageClearSettlement(Session session) {
    StageCombatState state = session.stageRoom().combat();
    long claim = state.reserveSettlement();
    if (claim < 0L) {
      return;
    }
    ChaosTower tower = state.tower();
    if (tower != null) {
      try {
        tower.prepareSettlement(this.ctx, session);
      } catch (RuntimeException ex) {
        state.retrySettlement(claim);
        log.warn("[tower] reward preparation deferred; current settlement remains pending", ex);
        return;
      }
    }
    this.support.questSync().stageEvent(session, true);
    this.stageSettlement.open(session);
  }

  /** 下发扇区清场与传送门开启帧，并在全扇区清空时触发任务通关事件。 */
  public void sendWarpGateOpen(Session session, String triggerSource) {
    if (OFFICIAL_ONLY) {
      log.info("[Game] （Phase 1：跳过自加帧 0x3D5E/0x43D1，触发={}）", triggerSource);
      return;
    }
    this.ctx.sendPacket(session, new Packet(F_SECTOR_CLEAR, CombatHandler.buildSectorClear(0, "", false)));
    this.ctx.sendPacket(
        session, new Packet(F_ENABLE_WARP_GATE, CombatHandler.buildEnableWarpGate(CombatHandler.WARP_GATE_RESULT)));
    String stageId = session.currentStage();
    if (stageId != null
        && !this.ctx.stageInfos().sectors(stageId).isEmpty()
        && this.ctx.stageInfos().sectors(stageId).stream()
            .allMatch(sector -> session.clearedSectors().contains(stageId + "/" + sector))) {
      this.support.questSync().stageEvent(session, true);
    }
    log.info("[Game] ★★★已下发 0x3D5E SectorClear + 0x43D1 EnableWarpGate（开门，触发={}）", triggerSource);
  }
}
