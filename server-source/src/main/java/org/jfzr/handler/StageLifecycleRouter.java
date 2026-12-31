// 【模块职责】建立副本进入会话并发布原版演员。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】先建立运行归属再派生怪物与演员；不改技能窗。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.VehicleValidationService;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.StageLicenseSync;
import org.jfzr.game.TutorialProgressSync;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.protocol.StageLicenseCodec;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;
import org.jfzr.util.Hex;
import org.jfzr.world.stage.StageEntryResourceTxn;
import static org.jfzr.handler.GameHandler.log;
import static org.jfzr.handler.OpcodeCatalog.*;

final class StageLifecycleRouter {
  private record RunStartNanos(String runId, long startedAtNanos) {}

  private static final Map<Session, RunStartNanos> RUN_START_NANOS =
      Collections.synchronizedMap(new WeakHashMap<>());

  static Long runStartNanos(Session session, String runId) {
    if (session == null || runId == null || runId.isBlank()) {
      return null;
    }
    RunStartNanos entry = RUN_START_NANOS.get(session);
    if (entry == null || !runId.equals(entry.runId())) {
      return null;
    }
    return entry.startedAtNanos();
  }

  static void recordRunStartNanos(Session session, String runId, long startedAtNanos) {
    if (session == null) {
      return;
    }
    if (runId == null || runId.isBlank()) {
      RUN_START_NANOS.remove(session);
      return;
    }
    RUN_START_NANOS.put(session, new RunStartNanos(runId, startedAtNanos));
  }

  private static final Set<Session> ENTRY_IN_PROGRESS =
      Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

  private static final class EntryTxnState {
    boolean roomPrepared;
    boolean resetApplied;
    boolean previousVillage;
    boolean targetVillage;
    String previousStage;
    String previousRunId;
    long previousCharacterId;
  }

  private record EntryStateSnapshot(
      StageLicenseDao.ReturnPoint pendingVillageReturn, int loadRound,
      boolean identityFrameSent, boolean tutorialASent, boolean round1TailSent,
      boolean postEnterSent, String currentStage, boolean villageEntry,
      boolean villageASent, boolean villageCSent, int dungeonDifficulty,
      boolean nextStageEntry, String dungeonRunId, long dungeonRunStartedAtMillis,
      String sectorResetStage, String combatSector, boolean combatBossSector,
      List<String> clearedSectors, String pendingSectorName,
      int[] pendingSectorTail, byte[] pendingLoadEndBody) {
    static EntryStateSnapshot capture(Session s) {
      return new EntryStateSnapshot(
          s.pendingVillageReturn(), s.loadRound(), s.identityFrameSent(), s.tutorialASent(),
          s.round1TailSent(), s.postEnterSent(), s.currentStage(), s.villageEntry(),
          s.villageASent(), s.villageCSent(), s.dungeonDifficulty(), s.nextStageEntry(),
          s.dungeonRunId(), s.dungeonRunStartedAtMillis(), s.sectorResetStage(),
          s.combatSector(), s.combatBossSector(), new ArrayList<>(s.clearedSectors()),
          s.pendingSectorName(), s.pendingSectorTail(), s.pendingLoadEndBody());
    }

    void restore(Session s) {
      s.pendingVillageReturn(pendingVillageReturn);
      s.loadRound(loadRound);
      s.identityFrameSent(identityFrameSent);
      s.tutorialASent(tutorialASent);
      s.round1TailSent(round1TailSent);
      s.postEnterSent(postEnterSent);
      s.currentStage(currentStage);
      s.villageEntry(villageEntry);
      s.villageASent(villageASent);
      s.villageCSent(villageCSent);
      s.dungeonDifficulty(dungeonDifficulty);
      s.nextStageEntry(nextStageEntry);
      s.dungeonRunId(dungeonRunId);
      s.dungeonRunStartedAtMillis(dungeonRunStartedAtMillis);
      s.sectorResetStage(sectorResetStage);
      s.combatSector(combatSector);
      s.combatBossSector(combatBossSector);
      s.clearedSectors().clear();
      s.clearedSectors().addAll(clearedSectors);
      s.pendingSectorName(pendingSectorName);
      s.pendingSectorTail(pendingSectorTail);
      s.pendingLoadEndBody(pendingLoadEndBody);
    }
  }

  static boolean isEntryInProgress(Session clientSession) {
    return clientSession != null && ENTRY_IN_PROGRESS.contains(clientSession);
  }

  static void clearEntryInProgress(Session clientSession) {
    if (clientSession != null) {
      ENTRY_IN_PROGRESS.remove(clientSession);
    }
  }

  static void cancelActiveTradeOnSceneChange(GameHandler game, Session session, String reason) {
    if (game == null || game.ctx == null || game.ctx.database() == null
        || session == null || session.characterId() <= 0) {
      return;
    }
    try {
      var cancelled =
          P12SocialService.tradeService(game.ctx.database())
              .cancelActiveTradeForCharacter(session.characterId());
      if (cancelled != null) {
        log.info(
            "[trade] scene-change rolled back trade={} char={} status={} reason={}",
            cancelled.tradeId(),
            session.characterId(),
            cancelled.status(),
            reason);
      }
    } catch (Exception failure) {
      log.warn(
          "[trade] scene-change cancel failed char={} reason={}: {}",
          session.characterId(),
          reason,
          failure.getMessage());
    }
  }

  private static boolean isSessionChannelActive(Session clientSession) {
    return clientSession != null
        && !clientSession.isRevoked()
        && clientSession.channel() != null
        && clientSession.channel().isActive();
  }

  private static void rejectEntry(GameHandler game, Session clientSession, String reason) {
    CharacterDao.Character character = clientSession != null && clientSession.characterId() > 0
        ? game.ctx.characters().findById((long) clientSession.characterId()) : null;
    String name = character == null ? "" : character.name();
    if (clientSession != null) {
      game.ctx.sendPacket(
          clientSession,
          new Packet(StageLicenseCodec.FAILED, StageLicenseCodec.failure(name, StageLicenseCodec.BLOCK_STAGE)));
      log.warn("[dungeon-entry] rejected char={} stage={} reason={}",
          clientSession.characterId(), clientSession.currentStage(), reason);
    }
  }

  static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.game("stage.reward", CombatActionRouter::onStageReward, OP_STAGE_REWARD);
    index.game("stage.clear", StageClearRewards::handle, OP_STAGE_CLEAR);
    index.game(
        "stage.tower",
        (h, s, p) -> s.stageRoom().combat().claimTowerBuff(p.body()),
        OP_STAGE_TOWER);
    index.game("stage.wave", CombatActionRouter::onRequestAdditionalNpcPop, OP_STAGE_WAVE);
    index.game("stage.warp", StageSectorRouter::onEnterPopStageWarpGate, OP_STAGE_WARP);
    index.game(
        "stage.license",
        (h, s, p) -> StageLicenseSync.publish(h.ctx, s),
        OP_STAGE_LICENSE_67B6,
        OP_STAGE_LICENSE_A84E);
    index.game("stage.enter", StageLifecycleRouter::onStageEnter, OP_STAGE_ENTER);
    index.game("stage.gate", StageSectorRouter::onStepInWarpGate, OP_STAGE_GATE);
    index.game("stage.destroy", CombatActionRouter::onDestroyActors, OP_STAGE_DESTROY);
    index.game(
        "stage.loaded", StageLoadRouter::onStageLoaded, OP_STAGE_LOAD_REPORT, OP_ACTORS_LOADED);
    index.game("stage.return", StageLifecycleRouter::onReturnVillage, OP_RETURN_VILLAGE);
    index.game("stage.restart", StageLifecycleRouter::onStageEnterMid, OP_STAGE_ENTER_MID);
    index.game("stage.sector", StageSectorRouter::onChangeSector, OP_STAGE_SECTOR);
    index.game("stage.load", StageLoadRouter::onStageLoadRequest, OP_STAGE_LOAD_REQUEST);
  }

  static void onStageEnterMid(GameHandler game, Session clientSession, Packet packet) {
    StartStagePacket.Result request = StartStagePacket.parse(packet.body());
    if (request != null
        && !request.restart()
        && clientSession.stageRoom().combat().hasTower()
        && request.handle() == org.jfzr.protocol.ItemHash.of(org.jfzr.combat.ChaosTower.ID)) {
      return;
    }
    if (!isSessionChannelActive(clientSession)) {
      rejectEntry(game, clientSession, "session channel inactive");
      return;
    }
    if (!ENTRY_IN_PROGRESS.add(clientSession)) {
      rejectEntry(game, clientSession, "stage entry already in progress");
      return;
    }
    boolean entered = false;
    try {
      org.jfzr.combat.ChaosTower[] preparedTower = new org.jfzr.combat.ChaosTower[1];
      Runnable beforeDebit = buildChaosTowerPrebuilder(game, clientSession, request, preparedTower);
      EntryTxnState state = new EntryTxnState();
      StageEntryResourceTxn.BeforeCommitHook beforeCommit =
          (conn, entryRecorded) ->
              prepareStageEntryInTxn(game, clientSession, request, preparedTower[0], conn, entryRecorded, state);
      StageLicenseDao.Stage authorized = DungeonEntry.authorize(
          game.ctx, clientSession, request, beforeDebit, beforeCommit,
          accepted -> deliverCommittedEntry(game, clientSession, request, accepted, preparedTower[0], state));
      entered = authorized != null;
    } finally {
      if (!entered) {
        ENTRY_IN_PROGRESS.remove(clientSession);
      }
    }
  }

  private static Runnable buildChaosTowerPrebuilder(
      GameHandler game,
      Session clientSession,
      StartStagePacket.Result request,
      org.jfzr.combat.ChaosTower[] preparedTower) {
    if (request == null
        || request.handle() != org.jfzr.protocol.ItemHash.of(org.jfzr.combat.ChaosTower.ID)) {
      return null;
    }
    return () ->
        preparedTower[0] =
            org.jfzr.combat.ChaosTower.create(
                game.ctx.database(),
                Path.of(game.ctx.config().effectiveResourceRoot()),
                clientSession.characterId(),
                request.difficulty(),
                ThreadLocalRandom.current());
  }

  private static void prepareStageEntryInTxn(
      GameHandler game, Session clientSession, StartStagePacket.Result request,
      org.jfzr.combat.ChaosTower route, Connection conn, boolean entryRecorded, EntryTxnState state)
      throws SQLException {
    if (!isSessionChannelActive(clientSession)) {
      throw new IllegalStateException("Session channel inactive before commit");
    }
    StageLicenseDao.Stage currentStage = game.ctx.stageLicenses().stageByHash(request.handle());
    String difficulty = game.ctx.stageLicenses().difficulty(request.difficulty());
    if (currentStage == null || difficulty == null) {
      throw new IllegalStateException("Unknown stage or difficulty during commit preparation");
    }
    state.previousRunId = clientSession.dungeonRunId();
    state.previousCharacterId = clientSession.characterId();
    EntryStateSnapshot snapshot = EntryStateSnapshot.capture(clientSession);
    boolean previousVillage = clientSession.villageEntry();
    String previousStage = clientSession.currentStage();
    boolean leavingVillage = previousVillage && "STAGE".equals(currentStage.type());
    boolean targetVillage = "VILLAGE".equals(currentStage.type());
    state.previousVillage = previousVillage;
    state.previousStage = previousStage;
    state.targetVillage = targetVillage;
    boolean dungeonReentry = !targetVillage && (!previousVillage || clientSession.dungeonDifficulty() != request.difficulty());
    if (!entryRecorded && !targetVillage
        && (leavingVillage || request.firstEntry() || request.restart()
            || dungeonReentry || !Objects.equals(previousStage, currentStage.id()))) {
      StageEntryResourceTxn.recordEntryInTxn(
          conn, (long) clientSession.characterId(), currentStage.id(), difficulty,
          previousVillage ? previousStage : null,
          leavingVillage ? VillageReturnSync.departure(clientSession) : null);
    }
    try {
      boolean reset = prepareStageEntry(game, clientSession, currentStage, request, route, true);
      if (reset) {
        resetRunState(clientSession);
      }
      configureStageSector(game, clientSession, clientSession.stageRoom().combat(), route, reset);
      state.resetApplied = reset;
      state.roomPrepared = true;
    } catch (RuntimeException failure) {
      snapshot.restore(clientSession);
      throw failure;
    }
  }

  private static void deliverCommittedEntry(
      GameHandler game, Session clientSession, StartStagePacket.Result request,
      DungeonEntry.FrameInput accepted, org.jfzr.combat.ChaosTower route, EntryTxnState state) {
    if (!state.roomPrepared) {
      state.previousRunId = clientSession.dungeonRunId();
      state.previousCharacterId = clientSession.characterId();
      state.previousVillage = clientSession.villageEntry();
      state.previousStage = clientSession.currentStage();
      state.targetVillage = "VILLAGE".equals(accepted.stage().type());
      boolean reset = prepareStageEntry(game, clientSession, accepted.stage(), request, route, true);
      if (reset) {
        resetRunState(clientSession);
      }
      configureStageSector(game, clientSession, clientSession.stageRoom().combat(), route, reset);
      state.resetApplied = reset;
    }
    dismountVehicleAfterEntryCommit(game, clientSession, state);
    cancelActiveTradeOnSceneChange(game, clientSession, "stage-enter-mid");
    if (state.resetApplied) {
      MonsterLootSync.purgeRunIfChanged(
          game.ctx, state.previousCharacterId, state.previousRunId, clientSession.dungeonRunId());
    }
    StageWarpPresence.clearCharacter(game.ctx.database(), clientSession);
    accepted.bindPractice(game.ctx, clientSession, request);
    if (!isSessionChannelActive(clientSession)) {
      log.error("[dungeon-entry] channel inactive after commit char={} stage={} runId={}",
          clientSession.characterId(), clientSession.currentStage(), clientSession.dungeonRunId());
      cleanupAfterSendFailure(clientSession);
      throw new IllegalStateException("Session channel inactive after commit");
    }
    if (clientSession.gate() != null) {
      clientSession.gate().open("StageEnterMid(0xD20F)");
    }
    try {
      RoleIdentityFrames.sendEnter151IfPending(game, clientSession);
      if (clientSession.villageEntry()) {
        for (int number : game.ctx.stageInfos().sequence("village.data")) {
          StagePresentationFrames.sendBusinessReference(game, clientSession, number);
        }
      } else {
        StagePresentationFrames.sendStageData(game, clientSession, request, accepted);
      }
      log.info("[Game] stage data generated from current business state stage={} difficulty={}",
          clientSession.currentStage(), clientSession.dungeonDifficulty());
    } catch (RuntimeException failure) {
      log.error("[dungeon-entry] post-commit frame delivery failed char={} stage={} runId={}: {}",
          clientSession.characterId(), clientSession.currentStage(), clientSession.dungeonRunId(),
          failure.getMessage(), failure);
      cleanupAfterSendFailure(clientSession);
      throw failure;
    }
  }

  private static void dismountVehicleAfterEntryCommit(
      GameHandler game, Session clientSession, EntryTxnState state) {
    if (state.targetVillage
        || !VehicleValidationService.clearRideStateOnSceneChange(
            game.ctx.database(), clientSession.characterId(), false)) {
      return;
    }
    int serial = clientSession.playerSerial();
    if (serial <= 0) {
      return;
    }
    Packet dismount =
        VehicleValidationService.buildRidePacket(VehicleValidationService.RESULT_OK, serial, 0);
    game.ctx.sendPacket(clientSession, dismount);
    if (state.previousVillage && state.previousStage != null && !state.previousStage.isBlank()) {
      for (Session peer : game.ctx.sessions().byStage(Stage.GAME)) {
        if (peer == null
            || peer == clientSession
            || !peer.villageEntry()
            || !state.previousStage.equals(peer.currentStage())
            || peer.channel() == null
            || !peer.channel().isActive()) {
          continue;
        }
        try {
          game.ctx.sendPacket(peer, dismount);
        } catch (RuntimeException failure) {
          log.warn(
              "[dungeon-entry] failed to broadcast dismount clientSession={} peer={} stage={}: {}",
              clientSession.id(),
              peer.id(),
              state.previousStage,
              failure.getMessage(),
              failure);
        }
      }
    }
  }

  private static void cleanupAfterSendFailure(Session clientSession) {
    if (clientSession.gate() != null) {
      clientSession.gate().discard("entry send failure");
    }
    clientSession.leaveStageRoom();
    if (clientSession.channel() != null && clientSession.channel().isOpen()) {
      clientSession.channel().close();
    }
  }

  static void onReturnVillage(GameHandler game, Session clientSession, Packet packet) {
    boolean leavingDungeon =
        !clientSession.villageEntry() || clientSession.dungeonRunId() != null;
    StageRoom previousRoom = clientSession.stageRoom();
    TownServiceRouter.onReturnVillage(game, clientSession, packet);
    if (leavingDungeon
        && clientSession.villageEntry()
        && clientSession.dungeonRunId() == null) {
      clientSession.combatPlayerHp(-1.0);
      clientSession.combatHits(0);
    }
    if (!clientSession.villageEntry()
        || clientSession.dungeonRunId() != null
        || clientSession.stageRoom() == previousRoom) {
      return;
    }
    if (previousRoom != null) {
      previousRoom.transfers().cancel();
    }
    cancelActiveTradeOnSceneChange(game, clientSession, "return-village");
    clientSession.monsterDeathOpenedDoor(false);
    clientSession.pendingSpawnBodies(null);
    clientSession.loadRound(0);
    clientSession.tutorialASent(false);
    clientSession.round1TailSent(false);
    clientSession.postEnterSent(false);
    clientSession.nextStageEntry(false);
    StageWarpPresence.clearCharacter(game.ctx.database(), clientSession);
    DungeonEntry.clearReceipt(clientSession);
    StageLoadRouter.clearLoadedMark(clientSession);
    clearEntryInProgress(clientSession);
  }
  private static void resetRunState(Session clientSession) {
    clientSession.stageRoom().transfers().resetRun(clientSession);
    clientSession.leaveStageRoom();
    clientSession.pendingSpawnBodies(null);
    clientSession.monsterDeathOpenedDoor(false);
    StageLoadRouter.clearLoadedMark(clientSession);
    if (!clientSession.villageEntry()) {
      String runId = UUID.randomUUID().toString();
      clientSession.dungeonRunId(runId);
      clientSession.dungeonRunStartedAtMillis(System.currentTimeMillis());
      recordRunStartNanos(clientSession, runId, System.nanoTime());
    } else {
      clientSession.dungeonRunId(null);
      clientSession.dungeonRunStartedAtMillis(0L);
      RUN_START_NANOS.remove(clientSession);
      DungeonEntry.clearReceipt(clientSession);
    }
    clientSession.combatPlayerHp(-1.0);
    clientSession.combatHits(0);
    clientSession.sectorResetStage(clientSession.currentStage());
    clientSession.stageRoom().combat().resetSectorClear();
    log.info("[Game]   ★进入关卡 {} ⇒ 已重置清场/怪物 Serial 状态（段下发前）", clientSession.currentStage());
  }

  private static void resetEntryFlags(
      Session clientSession, StageLicenseDao.Stage currentStage, boolean targetVillage) {
    if ("STAGE".equals(currentStage.type())) {
      clientSession.pendingVillageReturn(null);
    }
    clientSession.resetQuestActors();
    clientSession.loadRound(0);
    clientSession.identityFrameSent(false);
    clientSession.tutorialASent(false);
    clientSession.round1TailSent(false);
    clientSession.postEnterSent(false);
    clientSession.currentStage(currentStage.id());
    clientSession.villageEntry(targetVillage);
    if (targetVillage) {
      clientSession.villageASent(false);
      clientSession.villageCSent(false);
    }
  }

  static boolean prepareStageEntry(
      GameHandler game,
      Session clientSession,
      StageLicenseDao.Stage currentStage,
      StartStagePacket.Result request,
      org.jfzr.combat.ChaosTower route,
      boolean entryRecorded) {
    boolean firstEntry = request.firstEntry();
    boolean tutorialASent = clientSession.tutorialASent();
    boolean previousVillage = clientSession.villageEntry();
    boolean wasInDungeon = !previousVillage;
    int previousDifficulty = clientSession.dungeonDifficulty();
    boolean leavingVillage = previousVillage && "STAGE".equals(currentStage.type());
    String previousStage = clientSession.currentStage();
    String departureStage = previousVillage ? previousStage : null;
    StageLicenseDao.ReturnPoint returnPoint =
        leavingVillage ? VillageReturnSync.departure(clientSession) : null;
    boolean targetVillage = "VILLAGE".equals(currentStage.type());
    resetEntryFlags(clientSession, currentStage, targetVillage);

    clientSession.dungeonDifficulty(request.difficulty());
    clientSession.nextStageEntry(
        tutorialASent && !previousVillage && !Objects.equals(previousStage, currentStage.id()));
    boolean dungeonReentry =
        !targetVillage && (wasInDungeon || previousDifficulty != request.difficulty());
    if (!entryRecorded
        && !targetVillage
        && (leavingVillage
            || firstEntry
            || request.restart()
            || dungeonReentry
            || !Objects.equals(previousStage, currentStage.id()))) {
      game.ctx.stageLicenses().recordEntry(
          (long) clientSession.characterId(),
          currentStage.id(),
          game.ctx.stageLicenses().difficulty(request.difficulty()),
          departureStage,
          returnPoint);
    }

    log.info(
        "[dungeon-entry] selected stage={} difficulty={} first={} fromVillage={} gate={} previous={}",
        currentStage.id(), request.difficulty(), firstEntry, previousVillage,
        request.gateName(), previousStage);
    return route != null
        || leavingVillage
        || firstEntry
        || request.restart()
        || dungeonReentry
        || !clientSession.currentStage().equals(clientSession.sectorResetStage());
  }

  static void configureStageSector(
      GameHandler game,
      Session clientSession,
      org.jfzr.protocol.StageCombatState combat,
      org.jfzr.combat.ChaosTower route,
      boolean reset) {
    combat.configureEntryTower(clientSession, route);
    if (route != null) {
      clientSession.clearedSectors().clear();
      clientSession.clearWaveAckCounts();
      clientSession.monsterDeathOpenedDoor(false);
      clientSession.pendingSectorName(null);
      clientSession.pendingSectorTail(null);
      clientSession.pendingLoadEndBody(null);
    }
    String startingSector =
        route == null
            ? game.ctx.stageInfos().startingSector(clientSession.currentStage())
            : route.source().sector();
    if (reset
        && !clientSession.villageEntry()
        && startingSector != null
        && !startingSector.isBlank()) {
      combat.enterSectorAfterGate(clientSession, startingSector);
    } else {
      combat.setCurrentSector(clientSession, startingSector);
    }
    clientSession.combatBossSector(
        route == null
            ? game.ctx
                .stageInfos()
                .bossSector(clientSession.currentStage(), clientSession.combatSector())
            : route.last());
  }

  static boolean sendTutorialASegment(
      GameHandler game, Session clientSession, String unusedActorName) {
    if (clientSession.tutorialASent()) {
      return false;
    }
    clientSession.tutorialASent(true);
    CharacterDao.Character currentCharacter = CombatActionRouter.charOf(game, clientSession);
    RoleIdentityFrames.sendIdentityFrame(game, clientSession, currentCharacter);
    StageBusinessFrames stageBusinessFrames = new StageBusinessFrames(game.ctx);
    var combat = clientSession.stageRoom().combat();
    var tower = combat.hasTower() ? combat.tower() : null;
    if (tower != null) {
      for (Packet npc : tower.spawn(clientSession, false)) {
        game.ctx.sendPacket(clientSession, npc);
      }

      game.ctx.sendPacket(clientSession, stageBusinessFrames.loadEnd(clientSession));
      RoleEquipmentFrames.sendSetEquipment(
          game, clientSession, currentCharacter, "tower equipment");
      return true;
    }
    int npcCount = sendStandardActors(game, clientSession, stageBusinessFrames);
    RoleEquipmentFrames.sendSetEquipment(
        game, clientSession, currentCharacter, "stage actor equipment");
    log.info(
        "[Game] stage actor business packets: stage={} sector={} NPCs={}",
        new Object[] {clientSession.currentStage(), clientSession.combatSector(), npcCount});
    return true;
  }

  static int sendStandardActors(
      GameHandler game, Session clientSession, StageBusinessFrames frames) {
    boolean fixedSent = false;
    boolean baseSent = false;
    boolean questSent = false;
    boolean loadSent = false;
    int count = 0;
    for (int index : StagePresentationFrames.stageSegment(game, clientSession, "actor")) {
      int opcode = ServerFrameCatalog.opcodeAt(index);
      if (opcode == 38903 || opcode == 56143 || opcode == 5389) {
        if (!questSent && !clientSession.combatBossSector()) {
          publishActors(game, clientSession, frames.questTail(clientSession));
        }
        questSent = true;
        continue;
      }

      // A load-end must never overtake a missing actor group, even on sparse schedules.
      if ((opcode == 27988 || opcode == 40805) && !fixedSent) {
        count += publishActors(game, clientSession, frames.fixedNpcs(clientSession));
        fixedSent = true;
      }
      if ((opcode == 63236 || opcode == 40805) && !baseSent) {
        count += publishActors(game, clientSession, frames.baseNpcs(clientSession));
        baseSent = true;
      }
      if (opcode == 40805) {
        game.ctx.sendPacket(clientSession, frames.loadEnd(clientSession));
        loadSent = true;
      } else if (opcode != 27988 && opcode != 63236) {
        StagePresentationFrames.sendBusinessReference(game, clientSession, index);
      }
    }

    if (!questSent && !clientSession.combatBossSector()) {
      publishActors(game, clientSession, frames.questTail(clientSession));
    }
    if (!fixedSent) {
      count += publishActors(game, clientSession, frames.fixedNpcs(clientSession));
    }
    if (!baseSent) {
      count += publishActors(game, clientSession, frames.baseNpcs(clientSession));
    }
    if (!loadSent) {
      game.ctx.sendPacket(clientSession, frames.loadEnd(clientSession));
    }
    return count;
  }

  static int publishActors(GameHandler game, Session clientSession, List<Packet> packets) {
    int count = 0;
    for (Packet actorPacket : packets) {
      game.ctx.sendPacket(clientSession, actorPacket);
      count++;
    }
    return count;
  }

  static void onStageEnter(GameHandler game, Session clientSession, Packet packet) {
    log.info(
        "[Game] \u2605StageEnter(\u8fdb\u5173) \u6536\u5230 body={} \u2192 \u56de 0xA425"
            + " JoinVillage",
        Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 40)));
    CharacterDao.Character currentCharacter =
        clientSession.characterId() > 0
            ? game.ctx.characters().findById((long) clientSession.characterId())
            : null;
    if (currentCharacter == null) {
      log.warn("[Game]   进关失败：session 无有效角色（characterId={}）", clientSession.characterId());
      return;
    }
    if (rejectIfAlreadyEntered(clientSession)) {
      return;
    }
    cancelActiveTradeOnSceneChange(game, clientSession, "stage-enter");

    GameHandler.EntryRoute entryRoute = RoleSelection.resolveEntryRoute(game, currentCharacter);
    String currentStage = entryRoute.stage();
    String currentSector = entryRoute.sector();
    if (entryRoute.village()) {
      recordInitialVillageEnter(game, clientSession, currentCharacter, currentStage);
    } else {
      VehicleValidationService.dismountOnSceneChange(game.ctx, clientSession, false, null);
    }

    clientSession.villageEntry(entryRoute.village());
    clientSession.currentStage(currentStage);
    log.info(
        "[Game]   \u8fdb\u573a\u8def\u7ebf = {}\uff08stage={} sector={}\uff09",
        new Object[] {
          entryRoute.village() ? "\u8001\u89d2\u8272\u8fdb\u6751" : "\u6559\u7a0b\u5173",
          currentStage,
          currentSector
        });
    clientSession.entrySector(currentSector);
    clientSession.enter151Pending(true);
    if (clientSession.gate() != null) {
      clientSession.gate().open("StageEnter(0x67EE)");
    }
    log.info(
        "[Game]   #151 0xA425 立即放行（官方时序：JoinVillage→124ms→StartStage）stage={} sector={}",
        currentStage,
        currentSector);
    RoleIdentityFrames.sendEnter151IfPending(game, clientSession);
  }

  private static boolean rejectIfAlreadyEntered(Session clientSession) {
    String activeStage = clientSession.currentStage();
    String activeRunId = clientSession.dungeonRunId();
    boolean hasStage = activeStage != null && !activeStage.isBlank();
    boolean hasRunId = activeRunId != null && !activeRunId.isBlank();
    boolean hasTower =
        clientSession.stageRoom() != null
            && clientSession.stageRoom().combat() != null
            && clientSession.stageRoom().combat().hasTower();
    if (!hasStage && !hasRunId && !hasTower) {
      return false;
    }
    log.warn(
        "[Game]   拒绝重复 StageEnter(0x67EE)：会话已入场或处于副本态 characterId={} currentStage={} dungeonRunId={} hasTower={}",
        clientSession.characterId(),
        activeStage,
        activeRunId,
        hasTower);
    return true;
  }

  private static void recordInitialVillageEnter(
      GameHandler game,
      Session clientSession,
      CharacterDao.Character currentCharacter,
      String currentStage) {
    try {
      boolean currentState = game.ctx.tutorials().state(currentCharacter.id()).tutorialDone();
      boolean completeTutorial =
          currentState
              || "village".equalsIgnoreCase(System.getProperty("jfzr.entryRoute", "tutorial"));
      game.ctx.progress().recordVillageEnter(currentCharacter.id(), currentStage, completeTutorial);
      if (!currentState && completeTutorial) {
        TutorialProgressSync.publishCompletion(game.ctx, clientSession, currentCharacter.name());
      }
    } catch (RuntimeException runtimeException) {
      log.warn(
          "[Game]   \u8bb0\u5f55\u8fdb\u6751\u5931\u8d25: {}", runtimeException.getMessage());
    }
  }
}
