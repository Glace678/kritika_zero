package org.jfzr.handler.domain;

import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.QuestSync;
import org.jfzr.game.StarterQuestSync;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PlayerManagement;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.protocol.TutorialStages;
import org.jfzr.session.Session;

/**
 * 游戏阶段各业务域处理器的无状态共享协议与角色辅助工具。
 */
public final class DomainPacketSupport {
  private DomainPacketSupport() {}

  /** 查询会话当前已选定的数据库角色实体。 */
  public static CharacterDao.Character findSelectedCharacter(GameContext context, Session session) {
    return session == null || session.characterId() <= 0
        ? null
        : context.characters().findById((long) session.characterId());
  }

  /** 按服务端帧调度表序号构建并下发对应的参考业务帧。 */
  public static void sendBusinessReference(GameContext context, Session session, int scheduleIndex) {
    GameBatch.Frame referenceFrame = new ServerFrameCatalog(context).frame(session, scheduleIndex);
    if (referenceFrame != null) {
      context.sendPacket(session, new Packet(referenceFrame.opcode(), referenceFrame.body()));
    }
  }

  /** 安全解码协议包首部 UTF-16LE 宽字符串（兼容标准 Quest 编码与前置无终止符回退解析）。 */
  public static String readLeadingWString(byte[] payload) {
    if (payload == null || payload.length < 2) {
      return "";
    }
    try {
      return QuestCodec.readString(new PacketReader(payload));
    } catch (RuntimeException decodeFailure) {
      String fallback = PlayerManagement.readLeadingWString(payload);
      return fallback == null ? "" : fallback;
    }
  }

  /** 将当前角色的新手教学进度标记为已完成，并在满足起始主线跃迁条件时同步任务列表。 */
  public static void markTutorialDone(GameContext context, QuestSync questSync, Session session) {
    CharacterDao.Character character = findSelectedCharacter(context, session);
    if (character == null) {
      return;
    }
    CharacterProgressDao.Progress progress = context.progress().find(character.id());
    if (progress == null || !progress.tutorialDone()) {
      String tutorialStage = progress != null && progress.tutorialStage() != null
          ? progress.tutorialStage()
          : TutorialStages.stageFor(character.classId());
      String currentVillage = progress != null && progress.currentVillage() != null
          ? progress.currentVillage()
          : context.stageInfos().setting("default_village");
      context.progress().upsert(character.id(), tutorialStage, currentVillage, true);
    }
    if (StarterQuestSync.eligibleTransition(context, session)) {
      questSync.restore(session);
    }
  }
}
