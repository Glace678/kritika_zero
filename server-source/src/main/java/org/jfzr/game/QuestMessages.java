// 【模块职责】按既有包格式发布任务、奖励和清单。
// 【上游入口与下游输出】由任务接取、提交和进度模块调用；不写任务库。
// 【线程模型与不变量】会话事件循环内输出；先提交业务再发送奖励与通知。
// 【安全修改指南（供人类与轻量 AI 阅读）】改输出顺序时对照任务恢复、晋级与重复提交回归。

package org.jfzr.game;

import java.util.List;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.ClassPromotionSync;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.QuestAuxiliarySync;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.session.Session;

final class QuestMessages {
  private final GameContext context;

  QuestMessages(GameContext context) {
    this.context = context;
  }

  void publishReward(Session clientSession, QuestRuntimeDao.Outcome inputOutcome) {
    ClassPromotionSync.publish(this.context, clientSession, inputOutcome.promotion());

    publishRemoved(clientSession, inputOutcome.removed());

    for (FeatureDb.InventoryChange inventoryChange : inputOutcome.items()) {
      context.sendPacket(
          clientSession, new Packet(60812, BackpackSender.buildAcquired(inventoryChange)));
    }

    if (inputOutcome.progression() != null) {
      CharacterProgressionDao.Change currentChange = inputOutcome.progression();
      if (inputOutcome.promotion() != null) {
        CharacterProgressionDao.State currentState =
            context.progression().state((long) clientSession.characterId());
        currentChange =
            new CharacterProgressionDao.Change(
                currentChange.applied(),
                currentChange.before(),
                currentState,
                currentChange.amount());
      }

      ProgressionSync.publish(this.context, clientSession, currentChange);
    }

    if (inputOutcome.gold() != inputOutcome.oldGold()) {
      context.sendRaw(
          clientSession,
          new Packet(
              9317,
              ProgressionSync.playerInfo(
                  QuestSync.currentCharacter(context, clientSession).name(),
                  3,
                  inputOutcome.gold(),
                  inputOutcome.oldGold(),
                  8)));
    }

    QuestAuxiliarySync.publish(this.context, clientSession);
  }

  void publishRemoved(Session clientSession, List<RewardInventory.Removed> removedItems) {
    for (RewardInventory.Removed removed : removedItems) {
      byte[] after =
          removed.after() == null
              ? BackpackSender.buildDelete(removed.before(), removed.before().count())
              : BackpackSender.buildDefinition(removed.after(), removed.after().count());
      context.sendPacket(clientSession, new Packet(60812, after));
    }
  }

  void publishAcceptedState(
      Session clientSession, String characterName, QuestDao.Active active) {
    QuestDao.Active currentActive =
        new QuestDao.Active(active.questId(), "ACCEPTED", active.objectives(), active.stages());
    context.sendPacket(
        clientSession,
        new Packet(
            59898, QuestCodec.genericActive(characterName, currentActive, false)));
    if ("COMPLETABLE".equals(active.state())) {
      context.sendPacket(
          clientSession,
          new Packet(59898, QuestCodec.genericActive(characterName, active, true)));
    }
  }

  void publishActive(
      Session clientSession, String publishActiveKey, QuestDao.Active active, boolean enabled) {
    int currentFrameFor = this.frameFor(active, false);
    context.sendPacket(
        clientSession,
        new Packet(
            59898,
            enabled
                ? QuestCodec.activeSnapshot(publishActiveKey, active, currentFrameFor)
                : QuestCodec.active(publishActiveKey, active, false, currentFrameFor)));
  }

  int frameFor(QuestDao.Active active, boolean progress) {
    boolean ready = "COMPLETABLE".equals(active.state());
    String kind = ready ? "ready" : "accept";
    int fallback = ready ? 483 : 385;
    if (progress) {
      kind = "progress";
      fallback = 481;
    }
    QuestDao.Segment segment = context.quests().frameSegment(active.questId(), kind);
    if (segment == null) {
      return fallback;
    }
    if (segment.lo() != segment.hi()) {
      throw new IllegalStateException("Invalid quest template: " + kind);
    }
    return segment.lo();
  }

  void publishState(Session clientSession, QuestDao.Snapshot inputSnapshot) {
    this.publishMainAndStates(clientSession, inputSnapshot);
    this.publishLists(clientSession, inputSnapshot);
  }

  void publishMainAndStates(Session clientSession, QuestDao.Snapshot inputSnapshot) {
    if (!inputSnapshot.mainQuestId().isBlank()) {
      context.sendPacket(
          clientSession, new Packet(38903, RoleListBuilder.wstr(inputSnapshot.mainQuestId())));
    }

    context.sendPacket(
        clientSession, new Packet(4227, QuestCodec.states(inputSnapshot.states())));
  }

  void publishLists(Session clientSession, QuestDao.Snapshot inputSnapshot) {
    context.sendPacket(
        clientSession, new Packet(15742, QuestCodec.notice(inputSnapshot.notices())));
    context.sendPacket(
        clientSession, new Packet(5389, QuestCodec.completed(inputSnapshot.completed())));
    QuestSceneSync.publish(this.context, clientSession);
  }

  void sendAcceptanceMarks(
      Session clientSession, String questId) {
    QuestDao.Segment segment =
        context.quests().frameSegment(questId, "marks");
    if (segment != null) {
      ServerFrameCatalog catalog = new ServerFrameCatalog(context);
      for (int index = segment.lo(); index <= segment.hi(); index++) {
        GameBatch.Frame frame = catalog.frame(clientSession, index);
        if (frame != null && frame.opcode() != 54262) {
          context.sendPacket(clientSession, new Packet(frame.opcode(), frame.body()));
        }
      }
    }
  }
}
