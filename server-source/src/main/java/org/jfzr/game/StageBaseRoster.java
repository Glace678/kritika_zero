// 【模块职责】生成据实配置的初始 NPC 并在本房间登记波次。
// 【上游入口与下游输出】StageBusinessFrames 交入本房间的会话与业务输入，沿用原有返回顺序。
// 【线程模型与不变量】不跨房间取状态，不向其他会话发布未提交的数据。
// 【安全修改指南】调整字段后复跑原有普通地图、固定角色与目录回归。
package org.jfzr.game;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.QuestSceneDao;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.NpcSpawnCodec;
import org.jfzr.protocol.NpcVitalSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.session.Session;

final class StageBaseRoster {
  private final GameContext context;

  StageBaseRoster(GameContext context) { this.context = context; }

  List<Packet> packets(Session clientSession, String currentStage, String currentSector) {
    var entries = new ArrayList<Packet>();
    try {
      List<Packet> currentEntries;
      org.jfzr.world.stage.StageActionCatalog actions;
      try (Connection connection = this.context.database().open()) {
        actions = this.context.stageInfos().scriptedActions(connection, currentStage, currentSector);
        List<SdbSectorReader.Pop> popList =
            context.stageInfos().preparedInitial(connection, currentStage, currentSector);
        clientSession.baseNpcIds(popList.stream().map(SdbSectorReader.Pop::npcId).toList());
        clientSession.combatBossSector(
            this.context.stageInfos().bossSector(currentStage, currentSector));
        int playerSerial = clientSession.playerSerial();
        if (playerSerial == 0) {
          throw new IllegalStateException("Base NPCs require the current player serial");
        }

        QuestSceneDao questSceneDao = new QuestSceneDao(this.context.database());
        CharacterPromotionDao characterPromotionDao =
            new CharacterPromotionDao(this.context.database());

        for (int index = 0; index < popList.size(); index++) {
          var pop = popList.get(index);
          if (pop.ordinal() != index) {
            throw new IllegalStateException(
                "Non-contiguous native PopInfo indices: " + currentStage + "/" + currentSector);
          }

          int baseSerial = clientSession.stageRoom().combat().baseSerial(index);
          QuestSceneDao.Scenery scenery =
              questSceneDao.scenery(
                  (long) clientSession.characterId(),
                  currentStage,
                  currentSector,
                  index,
                  clientSession.dungeonDifficulty());
          Packet packet = baseSpawnPacket(clientSession, index, baseSerial, playerSerial, scenery);
          if (characterPromotionDao.mentor(currentStage, pop.npcId())) {
            clientSession.trialMentor(baseSerial);
          }

          entries.add(NpcVitalSync.rewrite(this.context, clientSession, packet));
        }

        currentEntries = List.copyOf(entries);
      }
      clientSession.stageRoom().waves().bind(clientSession, context.stageInfos().catalog(), System.nanoTime());
      clientSession.stageRoom().waves().registerScripts(clientSession, actions, currentEntries);
      return currentEntries;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read stage base NPCs failed", sqlFailure);
    }
  }

  private static Packet baseSpawnPacket(
      Session clientSession,
      int index,
      int baseSerial,
      int playerSerial,
      QuestSceneDao.Scenery scenery) {
    if (scenery == null) {
      return buildPopPacket(index, baseSerial, playerSerial);
    }
    Packet packet = buildSceneryPacket(baseSerial, playerSerial, scenery);
    clientSession.questNpc(baseSerial, scenery.npc());
    return packet;
  }

  private static Packet buildSceneryPacket(
      int baseSerial, int playerSerial, QuestSceneDao.Scenery scenery) {
    NpcSpawnCodec.CreateNpc createNpc =
        NpcSpawnCodec.wave(
            scenery.npc(),
            scenery.action(),
            baseSerial,
            playerSerial,
            scenery.x(),
            scenery.z(),
            scenery.dx(),
            scenery.dy(),
            scenery.dz(),
            0L,
            scenery.sx(),
            scenery.sy(),
            scenery.sz());
    createNpc =
        new NpcSpawnCodec.CreateNpc(
            createNpc.npcId(),
            scenery.team(),
            createNpc.defaultActionId(),
            scenery.location(),
            createNpc.serial(),
            createNpc.masterSerial(),
            createNpc.requestSerial(),
            createNpc.ownerSerial(),
            createNpc.hp(),
            createNpc.mp(),
            createNpc.maxHp(),
            createNpc.maxMp(),
            ThreadLocalRandom.current().nextInt(),
            createNpc.level(),
            createNpc.miscIndex(),
            createNpc.position(),
            createNpc.direction(),
            createNpc.scale(),
            createNpc.flags(),
            createNpc.statusBundle(),
            createNpc.buffs());
    return new Packet(27988, NpcSpawnCodec.encode(createNpc));
  }

  static Packet buildPopPacket(int index, int baseSerial, int playerSerial) {
    NpcSpawnCodec.CreatePopInfoNpc createPopInfoNpc =
        NpcSpawnCodec.decodeCreatePopInfoNpc(
                CombatHandler.buildCreatePopInfoNpc(index, baseSerial, playerSerial, 0L, 0L))
            .value();
    return new Packet(
        63236,
        NpcSpawnCodec.encode(
            new NpcSpawnCodec.CreatePopInfoNpc(
                createPopInfoNpc.index(),
                createPopInfoNpc.serial(),
                createPopInfoNpc.stageMasterSerial(),
                ThreadLocalRandom.current().nextInt(),
                createPopInfoNpc.miscIndex(),
                createPopInfoNpc.maxHp(),
                createPopInfoNpc.hp(),
                createPopInfoNpc.scale(),
                createPopInfoNpc.buffs(),
                createPopInfoNpc.statusBundle())));
  }

}
