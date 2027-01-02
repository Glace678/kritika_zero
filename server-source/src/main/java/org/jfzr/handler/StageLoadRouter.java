// 【模块职责】管理加载、延迟分段与阶段就绪。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】延迟回调要核对当前房间/副本代次。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.protocol.EquipmentBuilder;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import static org.jfzr.handler.GameHandler.log;

final class StageLoadRouter {
  private record LoadedMark(
      int characterId, String runId, String stage, String sector, long sectorEntryGeneration) {}

  private static final Map<Session, LoadedMark> LOADED_MARKS =
      Collections.synchronizedMap(new WeakHashMap<>());

  static void clearLoadedMark(Session clientSession) {
    if (clientSession != null) {
      LOADED_MARKS.remove(clientSession);
    }
  }

  private static boolean hasPendingLoadRequest(Session clientSession) {
    if (clientSession.pendingSectorTail() != null || clientSession.pendingLoadEndBody() != null) {
      return true;
    }
    if (clientSession.villageEntry()) {
      return !clientSession.villageASent();
    }
    if (clientSession.loadRound() != 0) {
      return false;
    }
    String runId = clientSession.dungeonRunId();
    String entrySector = clientSession.entrySector();
    return (runId != null && !runId.isBlank())
        || (entrySector != null && !entrySector.isBlank());
  }

  private static LoadedMark buildLoadedMark(Session clientSession) {
    long generation =
        clientSession.stageRoom() != null && clientSession.stageRoom().combat() != null
            ? clientSession.stageRoom().combat().sectorEntryGeneration()
            : 0L;
    return new LoadedMark(
        clientSession.characterId(),
        clientSession.dungeonRunId(),
        clientSession.currentStage(),
        clientSession.combatSector(),
        generation);
  }

  private static boolean isDungeonLoadDuplicate(
      Session clientSession, LoadedMark currentMark, int opcode) {
    if (currentMark.equals(LOADED_MARKS.get(clientSession))) {
      log.info(
          "[Game]   忽略重复 StageLoaded(0x{})：同扇区代次已完成加载 stage={} sector={} gen={}",
          Integer.toHexString(opcode).toUpperCase(),
          currentMark.stage(),
          currentMark.sector(),
          currentMark.sectorEntryGeneration());
      return true;
    }
    return false;
  }

  private static void recordDungeonLoadMark(Session clientSession, LoadedMark currentMark) {
    if (clientSession != null && currentMark != null) {
      LOADED_MARKS.put(clientSession, currentMark);
    }
  }

  static void onStageLoadRequest(GameHandler game, Session clientSession, Packet packet) {
    log.info(
        "[Game] \u2605StageLoadRequest(0xFE97) \u6536\u5230 \u2192"
            + " \u56de\u8fdb\u56fe\u52a0\u8f7d\u6bb5");
    if (!hasPendingLoadRequest(clientSession)) {
      log.warn(
          "[Game]   忽略重复/非预期 0xFE97（无待发加载段，保持 LoadingGate 不变）village={} loadRound={}",
          clientSession.villageEntry(),
          clientSession.loadRound());
      return;
    }
    try {
      clientSession
          .gate()
          .close(
              clientSession,
              (targetSession, opcode, payload) ->
                  game.ctx.sendRaw(targetSession, new Packet(opcode, payload)),
              "0xFE97 LoadEnd");
      boolean sentTail = flushPendingSector(game, clientSession);
      schedulePendingLoadEnd(game, clientSession);
      if (clientSession.villageEntry()) {
        publishVillageEntryIfNeeded(game, clientSession);
        return;
      }

      int nextLoadRound = clientSession.nextLoadRound();
      if (nextLoadRound == 1) {
        String actorName = RoleSelection.currentName(game, clientSession);
        boolean currentSendTutorialASegment =
            StageLifecycleRouter.sendTutorialASegment(game, clientSession, actorName);
        log.info("[Game]   ★轮1（首个 0xFE97=92%）⇒ 教程关进图段下发={}", currentSendTutorialASegment);
      } else if (sentTail) {
        log.info("[Game] ChangeSector completed the pending tail once (round={})", nextLoadRound);
      } else if (nextLoadRound == 2) {
        log.info("[Game] repeated LoadEnd without a pending target (round={})", nextLoadRound);
      } else {
        log.warn("[Game]   ★轮{}：客户端重复 0xFE97（异常重爬），本端不再下发任何段", nextLoadRound);
      }
    } finally {
      StageLifecycleRouter.clearEntryInProgress(clientSession);
    }
  }

  private static void publishVillageEntryIfNeeded(GameHandler game, Session clientSession) {
    if (clientSession.villageASent()) {
      return;
    }

    CharacterDao.Character currentCharacter =
        clientSession.characterId() > 0
            ? game.ctx.characters().findById((long) clientSession.characterId())
            : null;
    clientSession.villageASent(true);
    StageBusinessFrames currentStageBusinessFrames = new StageBusinessFrames(game.ctx);
    game.ctx.sendPacket(clientSession, currentStageBusinessFrames.clock());

    for (Packet packet2 : currentStageBusinessFrames.questTail(clientSession)) {
      game.ctx.sendPacket(clientSession, packet2);
    }

    RoleIdentityFrames.sendIdentityFrame(game, clientSession, currentCharacter);
    RoleEquipmentFrames.sendSetEquipment(game, clientSession, currentCharacter, "village actor equipment");
    if (currentCharacter != null) {
      clientSession.equipmentSnapshot(game.ctx.equipment().snapshot(currentCharacter.id()));
      game.ctx.sendPacket(
          clientSession,
          new Packet(
              56648,
              EquipmentBuilder.build(
                  clientSession.account(),
                  currentCharacter.name(),
                  clientSession.equipmentSnapshot())));
    }

    TownServiceRouter.sendActualOtherPlayers(game, clientSession);
    log.info("[Game] village actor business state created");
  }

  static boolean flushPendingSector(GameHandler game, Session clientSession) {
    int[] sectorTail = clientSession.pendingSectorTail();
    if (sectorTail == null || sectorTail.length < 6) {
      return false;
    }

    clientSession.pendingSectorTail((int[]) null);
    int number = 0;
    if (sectorTail[4] == 1) {
      number += StagePresentationFrames.sendSynthesizedSpawns(game, clientSession);
    }

    StageBusinessFrames stageBusinessFrames = new StageBusinessFrames(game.ctx);
    boolean hasTower = clientSession.stageRoom().combat().hasTower();

    if (!hasTower) {
      for (Packet currentPacket : stageBusinessFrames.fixedNpcs(clientSession)) {
        game.ctx.sendPacket(clientSession, currentPacket);
        number++;
      }
    }

    if (!hasTower && !clientSession.combatBossSector()) {
      for (Packet localPacket : stageBusinessFrames.questTail(clientSession)) {
        game.ctx.sendPacket(clientSession, localPacket);
        number++;
      }
    }

    log.info(
        "[Game]   ★换区尾帧 #{}-#{} + #{}-#{} 已发 {} 帧（官方在 0xFE97 后 35ms 发）",
        new Object[] {sectorTail[0], sectorTail[1], sectorTail[2], sectorTail[3], number});
    clientSession.stageRoom().transfers().tailSent(clientSession);
    clientSession.stageRoom().waves().serverLanding(game.ctx, clientSession);
    String pendingReopenGate = clientSession.pendingReopenGate();
    if (pendingReopenGate != null
        && !pendingReopenGate.isBlank()
        && pendingReopenGate.equals(clientSession.combatSector())) {
      clientSession.pendingReopenGate(null);
      CombatActionRouter.sendWarpGateOpen(
          game,
          clientSession,
          "\u8fd4\u56de\u5df2\u6e05\u6247\u533a " + pendingReopenGate,
          false);
    }
    return true;
  }

  static void schedulePendingLoadEnd(GameHandler game, Session clientSession) {
    byte[] pendingLoadEndBody = clientSession.pendingLoadEndBody();
    if (pendingLoadEndBody != null) {
      clientSession.pendingLoadEndBody((byte[]) null);
      long delayMillis = Long.getLong("jfzr.changeSectorLoadEndDelayMs", 35L);
      clientSession.stageRoom().transfers().deferLoadEnd(clientSession, delayMillis, () -> {
        game.ctx.sendPacket(clientSession, new Packet(31622, pendingLoadEndBody));
        log.info("[Game] 0x7B86 ChangeSectorLoadEnd delay={}ms len={}", delayMillis, pendingLoadEndBody.length);
      });
    }
  }

  static byte[] buildAllLoadEndBody() {
    byte[] buffer = new byte[14];
    int number = (int) (System.currentTimeMillis() & 4294967295L);
    buffer[0] = (byte) (number & 0xFF);
    buffer[1] = (byte) (number >>> 8 & 0xFF);
    buffer[2] = (byte) (number >>> 16 & 0xFF);
    buffer[3] = (byte) (number >>> 24 & 0xFF);
    return buffer;
  }

  private static boolean canProcessStageLoaded(Session clientSession, int opcode) {
    if (clientSession.villageEntry()) {
      if (clientSession.villageCSent()) {
        log.info(
            "[Game]   忽略重复主城 StageLoaded(0x{})：本次进城尾段已下发 stage={}",
            Integer.toHexString(opcode).toUpperCase(),
            clientSession.currentStage());
        return false;
      }
      return true;
    }
    if (clientSession.pendingSectorTail() != null) {
      log.warn(
          "[Game]   忽略乱序 StageLoaded(0x{})：换区 0xFE97 尚未完成刷怪段 stage={} sector={}",
          Integer.toHexString(opcode).toUpperCase(),
          clientSession.currentStage(),
          clientSession.combatSector());
      return false;
    }
    if (clientSession.loadRound() <= 0) {
      log.warn(
          "[Game]   忽略乱序 StageLoaded(0x{})：首轮 0xFE97 尚未完成刷怪与脚本注册 stage={} sector={} loadRound={}",
          Integer.toHexString(opcode).toUpperCase(),
          clientSession.currentStage(),
          clientSession.combatSector(),
          clientSession.loadRound());
      return false;
    }
    return true;
  }

  static void onStageLoaded(GameHandler game, Session clientSession, Packet packet) {
    log.info(
        "[Game] \u2605StageLoaded(0x{}) \u6536\u5230 \u2192 \u56de\u540e\u7eed\u6bb5",
        Integer.toHexString(packet.opcode()).toUpperCase());
    if (!canProcessStageLoaded(clientSession, packet.opcode())) {
      return;
    }
    if (clientSession.combatSector() == null) {
      clientSession
          .stageRoom()
          .combat()
          .setCurrentSector(
              clientSession, game.ctx.stageInfos().startingSector(clientSession.currentStage()));
    }
    LoadedMark currentMark = null;
    if (!clientSession.villageEntry()) {
      currentMark = buildLoadedMark(clientSession);
      if (isDungeonLoadDuplicate(clientSession, currentMark, packet.opcode())) {
        return;
      }
    }
    try {
      if (!clientSession.availableAllScanned()) {
        clientSession.availableAllScanned(true);
        FeatureCommandRouter.registerAvailableQuests(game, clientSession, true);
        FeatureCommandRouter.acceptFirstMainQuestIfNeeded(game, clientSession);
      } else {
        FeatureCommandRouter.registerAvailableQuests(game, clientSession, false);
      }

      clientSession
          .gate()
          .close(
              clientSession,
              (inputClientSession, onStageLoadedIndex, payload) ->
                  game.ctx.sendRaw(inputClientSession, new Packet(onStageLoadedIndex, payload)),
              "0x9033 ActorsLoaded");
      boolean changedSector = clientSession.pendingSectorName() != null;
      if (changedSector) {
        StagePresentationFrames.sendSectorFrames(game, clientSession, "post");
        clientSession.pendingSectorName(null);
        clientSession.stageRoom().transfers().actorsLoaded(clientSession);
      }
      schedulePendingLoadEnd(game, clientSession);
      if (clientSession.villageEntry()) {
        TownServiceRouter.publishVillageTail(game, clientSession);
      } else {
        completeDungeonLoad(game, clientSession, changedSector);
        recordDungeonLoadMark(clientSession, currentMark);
        clientSession.stageRoom().waves().serverLanding(game.ctx, clientSession);
      }
      game.questSync.restore(clientSession);
    } finally {
      StageLifecycleRouter.clearEntryInProgress(clientSession);
    }
  }

  static void completeDungeonLoad(GameHandler game, Session clientSession, boolean changedSector) {
    if (!clientSession.round1TailSent() && !changedSector) {
      clientSession.round1TailSent(true);
      game.questSync.recordEntry(clientSession);
      byte flag = 0;
      StagePresentationFrames.sendStageFrames(game, clientSession, "entry_post");
      log.info(
          "[Game]   ★轮1 尾段 #188-218 已下发 {} 帧（含 #217 0x9A08 ChangeSector→Sector02）",
          Integer.valueOf(flag));
    } else {
      log.info("[Game]   \u8f6e1 \u5c3e\u6bb5\u5df2\u53d1\u8fc7\uff0c\u8df3\u8fc7");
    }

    clientSession.stageRoom().transfers().deferAllLoaded(clientSession, 50L, () -> {
      byte[] allLoadEndBody = buildAllLoadEndBody();
      game.ctx.sendPacket(clientSession, new Packet(0x15F7, allLoadEndBody));
      MonsterLootSync.restore(game.ctx, clientSession);
      log.info("[Game] 已回 0x15F7 AllLoadEnd ({}B)", allLoadEndBody.length);
    });
    log.info(
        "[Game]   0x9033 ActorsLoaded \u5df2\u6536 \u21d2 \u6392\u7a0b 0x15F7"
            + " AllLoadEnd\uff08+{}ms\uff09",
        50L);
    if (clientSession.postEnterSent()) {
      log.info(
          "[Game]  "
              + " \u8fdb\u56fe\u540e\u73a9\u6cd5\u5e27\u5df2\u8865\u53d1\u8fc7\uff0c\u8df3\u8fc7");
    } else {
      clientSession.postEnterSent(true);
      clientSession.stageRoom().transfers().deferEntryTail(clientSession, 2000L, () -> {
        StagePresentationFrames.sendStageFrames(game, clientSession, "entry_delayed");
        log.info("[Game] 当前房间进图后的延迟玩法帧已补发");
      });
    }
  }
}
