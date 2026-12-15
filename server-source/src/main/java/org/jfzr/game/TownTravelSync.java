// 【模块职责】处理村庄传送的起点、目标和回执。
// 【上游入口与下游输出】GameHandler 转入原生传送，按当前村庄与目的地构造 0x487D 等结果。
// 【线程模型与不变量】使用当前角色和场景记录；拒绝回应不能写入未证目的地。
// 【安全修改指南（供人类与轻量 AI 阅读）】追加路线须覆盖允许目的地和不满足条件的请求。

package org.jfzr.game;

import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class TownTravelSync {
  private TownTravelSync() {}

  public static boolean onPacket(GameContext gameContext, Session clientSession, Packet packet) {
    if (packet.opcode() != 60968 && packet.opcode() != 59232) {
      return false;
    } else {
      String text;
      try {
        PacketReader packetReader = new PacketReader(packet.body());
        String string = QuestCodec.readString(packetReader);
        if (packetReader.remaining() != 0 && packetReader.remaining() != 3) {
          throw new IllegalArgumentException("Unexpected town request tail");
        }

        if (packet.opcode() == 60968) {
          StageInfoDao.Destination destination =
              gameContext
                  .stageInfos()
                  .destination(clientSession.currentStage(), clientSession.combatSector(), string);
          text = destination == null ? null : destination.stageId();
        } else {
          text = string;
        }
      } catch (RuntimeException runtimeException) {
        fail(
            gameContext,
            clientSession,
            packet.opcode(),
            "\u57ce\u9547\u4f20\u9001\u8bf7\u6c42\u65e0\u6548");
        return true;
      }

      CharacterDao.Character character =
          gameContext.characters().findById((long) clientSession.characterId());
      StageLicenseDao.Stage stage =
          text == null ? null : gameContext.stageLicenses().stageByHash(ItemHash.of(text));
      if (character != null
          && clientSession.villageEntry()
          && stage != null
          && "VILLAGE".equals(stage.type())
          && !gameContext.stageLicenses().refresh(character.id()).stream()
              .noneMatch(license -> license.stageId().equals(stage.id()))) {
        String startingSector = gameContext.stageInfos().startingSector(text);
        resetVillageTravelState(clientSession, text, startingSector);
        gameContext.progress().recordVillageEnter(character.id(), text);
        if (packet.opcode() == 59232) {
          gameContext.sendPacket(
              clientSession, new Packet(58399, new PacketWriter().u32(0L).toByteArray()));
        }

        gameContext.sendPacket(clientSession, new Packet(18557, reply(0, text, startingSector)));
        return true;
      } else {
        fail(
            gameContext,
            clientSession,
            packet.opcode(),
            "\u5c1a\u672a\u89e3\u9501\u8be5\u57ce\u9547"
                + (stage == null
                    ? ""
                    : "\uff0c\u6240\u9700\u7b49\u7ea7\uff1a" + stage.minimumLevel()));
        return true;
      }
    }
  }

  private static void resetVillageTravelState(
      Session clientSession, String destinationStage, String startingSector) {
    clientSession.resetQuestActors();
    clientSession.pendingVillageReturn(null);
    clientSession.dungeonRunId(null);
    clientSession.dungeonRunStartedAtMillis(0L);
    clientSession.villageASent(false);
    clientSession.villageCSent(false);
    clientSession.identityFrameSent(false);
    clientSession.loadRound(0);
    clientSession.postEnterSent(false);
    clientSession.round1TailSent(false);
    clientSession.nextStageEntry(false);
    clientSession.sceneIdentity(null);
    clientSession.scenePosition(null);
    clientSession.sceneDirection(null);
    clientSession.sectorResetStage(null);
    clientSession.clearedSectors().clear();
    clientSession.pendingSectorTail(null);
    clientSession.pendingSectorName(null);
    clientSession.pendingLoadEndBody(null);
    clientSession.pendingSpawnBodies(null);
    clientSession.pendingReopenGate(null);
    clientSession.changeSectorLoadEndSent(false);
    clientSession.currentStage(destinationStage);
    clientSession.combatSector(startingSector);
    clientSession.combatBossSector(false);
    clientSession.leaveStageRoom();
  }

  private static void fail(
      GameContext gameContext, Session clientSession, int failIndex, String failKey) {
    gameContext.sendPacket(clientSession, new Packet(3695, RoleListBuilder.wstr(failKey)));
    if (failIndex == 59232) {
      gameContext.sendPacket(
          clientSession, new Packet(58399, new PacketWriter().u32(5L).toByteArray()));
    } else {
      gameContext.sendPacket(clientSession, new Packet(18557, reply(1, "", "")));
    }
  }

  public static byte[] reply(int replyIndex, String replyKey, String inputReplyKey) {
    return new PacketWriter()
        .u32((long) replyIndex)
        .bytes(RoleListBuilder.wstr(replyKey))
        .bytes(RoleListBuilder.wstr(inputReplyKey))
        .u32(System.currentTimeMillis())
        .u8(0)
        .fieldTag("BlockExpiration")
        .fieldTag("Apple::DateTime")
        .u64(0L)
        .toByteArray();
  }
}
