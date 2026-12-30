// 【模块职责】发布任务场景的标记和有配置的演出。
// 【上游入口与下游输出】QuestSync 调用；QuestSceneCodec 编码场景信息与标记 0xD3F6。
// 【线程模型与不变量】以当前角色任务快照为依据；场景投影不等于任务条件完成。
// 【安全修改指南（供人类与轻量 AI 阅读）】追加场景时核对任务 ID、场景资源与无配置拒绝分支。

package org.jfzr.game;

import java.util.List;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.QuestSceneDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.QuestSceneCodec;
import org.jfzr.session.Session;

public final class QuestSceneSync {
  private QuestSceneSync() {}

  public static boolean sendConfiguredScenery(
      GameContext gameContext,
      Session clientSession,
      int sendConfiguredSceneryIndex,
      int inputSendConfiguredSceneryIndex,
      int localSendConfiguredSceneryIndex,
      long sendConfiguredSceneryId) {
    if (clientSession.characterId() > 0 && !clientSession.villageEntry()) {
      QuestSceneDao.Scenery scenery =
          new QuestSceneDao(gameContext.database())
              .scenery(
                  (long) clientSession.characterId(),
                  clientSession.currentStage(),
                  clientSession.combatSector(),
                  sendConfiguredSceneryIndex,
                  clientSession.dungeonDifficulty());
      if (scenery == null) {
        return false;
      } else {
        clientSession.questNpc(inputSendConfiguredSceneryIndex, scenery.npc());
        gameContext.sendPacket(
            clientSession,
            new Packet(
                27988,
                QuestSceneCodec.scenery(
                    scenery,
                    inputSendConfiguredSceneryIndex,
                    localSendConfiguredSceneryIndex,
                    sendConfiguredSceneryId)));
        return true;
      }
    } else {
      return false;
    }
  }

  public static List<QuestSceneDao.DynamicSpawn> dynamicSpawns(
      GameContext gameContext, Session clientSession) {
    if (clientSession.characterId() <= 0 || clientSession.villageEntry()) {
      return List.of();
    }
    return new QuestSceneDao(gameContext.database())
        .dynamicSpawns(
            (long) clientSession.characterId(),
            clientSession.currentStage(),
            clientSession.combatSector(),
            clientSession.dungeonDifficulty());
  }

  public static void publish(GameContext gameContext, Session clientSession) {
    if (clientSession.characterId() > 0) {
      CharacterDao.Character character =
          gameContext.characters().findById((long) clientSession.characterId());
      if (character != null) {
        List entries =
            clientSession.villageEntry()
                ? List.of()
                : new QuestSceneDao(gameContext.database())
                    .targetSectors(
                        character.id(),
                        clientSession.currentStage(),
                        clientSession.dungeonDifficulty());
        gameContext.sendPacket(
            clientSession, new Packet(54262, QuestSceneCodec.marks(character.name(), entries)));
      }
    }
  }
}
