package org.jfzr.handler.domain;

import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.combat.ChaosTower;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.GameContext;
import org.jfzr.game.TutorialProgressSync;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.handler.OpcodeDispatcher;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 副本进场授权、进村路由（0x67EE）与选关启动（0xD20F）领域处理器。
 */
public final class StageDungeonDomainHandler {
  private static final Logger log = LoggerFactory.getLogger(StageDungeonDomainHandler.class);
  private static final int OP_STAGE_ENTER = 26606;
  private static final int OP_STAGE_ENTER_MID = 53775;

  private final GameContext ctx;
  private final DomainPacketSupport support;
  private final StageSceneIdentityPublisher identityPublisher;

  public StageDungeonDomainHandler(
      DomainPacketSupport support, StageSceneIdentityPublisher identityPublisher) {
    this.support = Objects.requireNonNull(support, "support");
    this.ctx = support.context();
    this.identityPublisher = Objects.requireNonNull(identityPublisher, "identityPublisher");
  }

  /** 向声明式分发器注册副本进场与选关操作码。 */
  public void registerRoutes(OpcodeDispatcher.Builder builder) {
    builder
        .route(OP_STAGE_ENTER, this::onStageEnter)
        .route(OP_STAGE_ENTER_MID, this::onStageEnterMid);
  }

  private void onStageEnter(Session session, Packet packet) {
    log.info(
        "[Game] ★StageEnter(进关) 收到 body={} → 回 0xA425 JoinVillage",
        Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 40)));
    CharacterDao.Character character =
        session.characterId() > 0 ? this.ctx.characters().findById((long) session.characterId()) : null;
    if (character == null) {
      log.warn("[Game]   进关失败：session 无有效角色（characterId={}）", session.characterId());
    }
    DomainPacketSupport.EntryRoute route = this.support.resolveEntryRoute(character);
    String stageId = route.stage();
    String sectorId = route.sector();
    if (route.village() && character != null) {
      try {
        boolean tutorialDone = this.ctx.tutorials().state(character.id()).tutorialDone();
        this.ctx.progress().recordVillageEnter(character.id(), stageId);
        if (!tutorialDone) {
          TutorialProgressSync.publishCompletion(this.ctx, session, character.name());
        }
      } catch (RuntimeException ex) {
        log.warn("[Game]   记录进村失败: {}", ex.getMessage());
      }
    }
    session.villageEntry(route.village());
    session.currentStage(stageId);
    log.info("[Game]   进场路线 = {}（stage={} sector={}）", route.village() ? "老角色进村" : "教程关", stageId, sectorId);
    session.entrySector(sectorId);
    session.enter151Pending(true);
    log.info("[Game]   #151 0xA425 立即放行（官方时序：JoinVillage→124ms→StartStage）stage={} sector={}", stageId, sectorId);
    this.identityPublisher.sendEnter151IfPending(session);
  }

  private void onStageEnterMid(Session session, Packet packet) {
    StartStagePacket.Result parsed = StartStagePacket.parse(packet.body());
    StageLicenseDao.Stage authorized = DungeonEntry.authorize(this.ctx, session, parsed);
    if (authorized == null) {
      return;
    }
    var combat = session.stageRoom().combat();
    if (combat.tower() != null && ChaosTower.ID.equals(authorized.id()) && !parsed.restart()) {
      return;
    }
    ChaosTower towerRoute =
        ChaosTower.ID.equals(authorized.id())
            ? ChaosTower.create(
                this.ctx.database(),
                Path.of(this.ctx.config().effectiveResourceRoot()),
                parsed.difficulty(),
                ThreadLocalRandom.current())
            : null;
    this.identityPublisher.sendEnter151IfPending(session);
    boolean firstEntry = parsed.firstEntry();
    boolean hadTutorialA = session.tutorialASent();
    boolean wasVillage = session.villageEntry();
    boolean fromVillageToStage = wasVillage && "STAGE".equals(authorized.type());
    String previousStage = session.currentStage();
    String originVillage = wasVillage ? previousStage : null;
    StageLicenseDao.ReturnPoint departure = fromVillageToStage ? VillageReturnSync.departure(session) : null;
    if ("STAGE".equals(authorized.type())) {
      session.pendingVillageReturn(null);
    }

    session.resetQuestActors();
    session.loadRound(0);
    session.identityFrameSent(false);
    session.tutorialASent(false);
    session.round1TailSent(false);
    session.postEnterSent(false);
    session.currentStage(authorized.id());
    session.villageEntry("VILLAGE".equals(authorized.type()));
    if (session.villageEntry()) {
      session.villageASent(false);
      session.villageCSent(false);
    }
    session.dungeonDifficulty(parsed.difficulty());
    session.nextStageEntry(hadTutorialA && !wasVillage && !Objects.equals(previousStage, authorized.id()));
    if (!session.villageEntry()
        && (fromVillageToStage || firstEntry || parsed.restart() || !Objects.equals(previousStage, authorized.id()))) {
      this.ctx.stageLicenses().recordEntry(
          (long) session.characterId(),
          authorized.id(),
          this.ctx.stageLicenses().difficulty(parsed.difficulty()),
          originVillage,
          departure);
    }

    log.info(
        "[dungeon-entry] selected stage={} difficulty={} first={} fromVillage={} gate={} previous={}",
        authorized.id(), parsed.difficulty(), firstEntry, wasVillage, parsed.gateName(), previousStage);
    boolean shouldResetRoom =
        towerRoute != null
            || fromVillageToStage
            || firstEntry
            || parsed.restart()
            || !session.currentStage().equals(session.sectorResetStage());
    if (shouldResetRoom) {
      if (!session.villageEntry()) {
        session.dungeonRunId(UUID.randomUUID().toString());
        session.dungeonRunStartedAtMillis(System.currentTimeMillis());
      }
      session.sectorResetStage(session.currentStage());
      session.stageRoom().combat().resetSectorClear();
      log.info("[Game]   ★进入关卡 {} ⇒ 已重置清场/怪物 Serial 状态（段下发前）", session.currentStage());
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
    combat.setCurrentSector(
        session,
        towerRoute == null ? this.ctx.stageInfos().startingSector(session.currentStage()) : towerRoute.source().sector());
    session.combatBossSector(
        towerRoute == null
            ? this.ctx.stageInfos().bossSector(session.currentStage(), session.combatSector())
            : towerRoute.last());
    if (session.villageEntry()) {
      for (int frameIndex : this.ctx.stageInfos().sequence("village.data")) {
        this.support.sendBusinessReference(session, frameIndex);
      }
    } else {
      this.support.sendStageData(session, parsed);
    }
    log.info(
        "[Game] stage data generated from current business state stage={} difficulty={}",
        session.currentStage(), session.dungeonDifficulty());
  }
}
