// 【模块职责】处理接受、恢复、提交和击杀进度的原生任务同步。
// 【上游入口与下游输出】GameHandler 分发请求，游戏任务 DAO 提供持久记录，QuestCodec 生成公告和任务列表。
// 【线程模型与不变量】任务提示按会话记录，操作须对应当前角色；死亡记录来自副本。
// 【安全修改指南（供人类与轻量 AI 阅读）】改提交路径要回归已完成与错误目标，不能以同步通知替代条件和奖励事务。

package org.jfzr.game;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NpcQuestHistoryCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.QuestAuxiliarySync;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class QuestSync {
  private static final Logger log = LoggerFactory.getLogger(QuestSync.class);
  private final GameContext context;
  private final QuestRulesDao rules;
  private final QuestRuntimeDao runtime;
  private final QuestMessages messages;
  private final QuestStageProgress stageProgress;
  private final QuestRequests requests;

  public QuestSync(GameContext context) {
    this.context = context;
    this.rules = new QuestRulesDao(context.database());
    this.runtime = context.stageQuestRuntime();
    this.messages = new QuestMessages(context);
    this.stageProgress = new QuestStageProgress(context, rules, messages);
    this.requests = new QuestRequests(context, rules, messages, this::restore);
  }

  public void registerStageAvailable(Session session, boolean firstStageLoad) {
    stageProgress.registerStageAvailable(session, firstStageLoad);
  }

  public void drainDeaths(Session session) {
    stageProgress.drainDeaths(session);
  }

  static CharacterDao.Character currentCharacter(GameContext context, Session session) {
    int id = session.characterId();
    return id > 0 ? context.characters().findById(id) : null;
  }

  public void accept(Session session, byte[] payload) {
    requests.accept(session, payload);
  }

  public void complete(Session session, byte[] payload) {
    requests.complete(session, payload);
  }

  public void completeBatch(Session session, byte[] payload) {
    requests.completeBatch(session, payload);
  }

  public void giveUp(Session session, byte[] payload) {
    requests.giveUp(session, payload);
  }

  public static void beforeActor(GameContext gameContext, Session clientSession) {
    if (clientSession.characterId() > 0) {
      QuestDao.Snapshot currentSnapshot =
          gameContext.quests().snapshot((long) clientSession.characterId());
      String displayedMainQuestId =
          currentSnapshot.completed().stream()
                  .anyMatch(
                      completedQuest ->
                          completedQuest.questId().equals(currentSnapshot.mainQuestId()))
              ? currentSnapshot.mainQuestId()
              : "";
      gameContext.sendRaw(clientSession, new Packet(38903, RoleListBuilder.wstr(displayedMainQuestId)));
      gameContext.sendRaw(
          clientSession, new Packet(5389, QuestCodec.completed(currentSnapshot.completed())));
    }
  }

  public void publishInventoryQuestChanges(Session session, int owner, java.util.Set<String> grantedItems) {
    if (grantedItems.isEmpty()) {
      return;
    }
    try {
      var role = QuestSync.currentCharacter(context, session);
      if (role == null || role.id() != owner) {
        return;
      }
      for (var active : context.quests().snapshot(role.id()).active()) {
        if (!"ACCEPTED".equals(active.state())) {
          continue;
        }
        var rule = rules.find(active.questId());
        if (rule != null && !java.util.Collections.disjoint(
            rule.complete().child("Items").pairs().keySet(), grantedItems)) {
          restore(session);
          return;
        }
      }
    } catch (RuntimeException notification) {
      log.warn("[quest] Unable to publish committed inventory quest progress", notification);
    }
  }

  public void restore(Session clientSession) {
    restore(clientSession, 0, Set.of());
  }

  public void publishCommittedQuestChanges(Session session, int owner, Set<String> quests) {
    if (quests.isEmpty() || owner <= 0 || session.characterId() != owner) {
      return;
    }
    try {
      restore(session, owner, quests);
    } catch (RuntimeException notification) {
      log.warn("[quest] Unable to publish committed pickup quest progress", notification);
    }
  }

  private void restore(Session clientSession, int owner, Set<String> quests) {
    CharacterDao.Character currentCharacter = QuestSync.currentCharacter(context, clientSession);
    if (currentCharacter != null && (owner == 0 || currentCharacter.id() == owner)) {
      Set<String> members = new HashSet<>(runtime.refresh(currentCharacter.id()));
      members.addAll(quests);
      members.addAll(stageProgress.takePending(clientSession, currentCharacter.id()));

      QuestDao.Snapshot currentSnapshot = context.quests().snapshot(currentCharacter.id());
      messages.publishMainAndStates(clientSession, currentSnapshot);
      boolean enabled = false;

      for (QuestDao.Active active : currentSnapshot.active()) {
        if (publishRestoredActive(clientSession, currentCharacter, members, active)) {
          enabled = true;
        }
      }

      if (enabled) {
        context.sendPacket(
            clientSession,
            new Packet(
                2862,
                QuestCodec.loginAccepted(
                    clientSession.account(), currentCharacter.name(), currentSnapshot)));
      }

      messages.publishLists(clientSession, currentSnapshot);
      QuestAuxiliarySync.publish(this.context, clientSession);
    }
  }

  private boolean publishRestoredActive(
      Session clientSession,
      CharacterDao.Character currentCharacter,
      Set<String> members,
      QuestDao.Active active) {
    String questId = active.questId();
    if (rules.find(questId) == null) {
      return false;
    }
    if (rules.isPromotion(questId)) {
      messages.publishAcceptedState(clientSession, currentCharacter.name(), active);
      return false;
    }
    if ("Ep01Stage02_002".equals(questId)) {
      messages.publishActive(clientSession, currentCharacter.name(), active, true);
      return false;
    }
    if (!members.contains(questId)) {
      return false;
    }
    if ("COMPLETABLE".equals(active.state())) {
      context.sendPacket(
          clientSession,
          new Packet(59898, QuestCodec.genericActive(currentCharacter.name(), active, true)));
      return false;
    }
    return "ACCEPTED".equals(active.state());
  }

  public void updateNotice(Session clientSession, byte[] payload) {
    CharacterDao.Character currentCharacter = QuestSync.currentCharacter(context, clientSession);
    if (currentCharacter == null) {
      return;
    }
    try {
      QuestCodec.NoticeChange noticeChange = QuestCodec.readNoticeChange(payload);
      List<String> entries = context.quests().snapshot(currentCharacter.id()).notices();
      ArrayList<String> currentEntries = new ArrayList<>(entries);
      currentEntries.removeAll(noticeChange.deleted());

      for (String addedQuestId : noticeChange.added()) {
        if (!currentEntries.contains(addedQuestId)) {
          currentEntries.add(addedQuestId);
        }
      }

      currentEntries.removeIf(
          updateNoticeKey -> {
            QuestDao.Def def = context.quests().definition(updateNoticeKey);
            return def != null && "MAIN".equals(def.category());
          });
      context.quests().replaceNoticeList(currentCharacter.id(), currentEntries);
      if (!entries.equals(currentEntries)) {
        context.sendPacket(
            clientSession, new Packet(15742, QuestCodec.notice(currentEntries)));
      }
    } catch (IllegalArgumentException illegalArgumentException) {
      log.warn("[quest] Notice change rejected: {}", illegalArgumentException.getMessage());
    }
  }

  static void afterCommit(String quest, String step, Runnable delivery) {
    try {
      delivery.run();
    } catch (RuntimeException ex) {
      log.warn(
          "[quest] {} not delivered for committed quest {}; reconnect will restore persisted state",
          step,
          quest,
          ex);
    }
  }

  public void completedList(Session clientSession) {
    CharacterDao.Character currentCharacter = QuestSync.currentCharacter(context, clientSession);
    if (currentCharacter != null) {
      context.sendPacket(
          clientSession,
          new Packet(
              5389,
              QuestCodec.completed(
                  context.quests().snapshot(currentCharacter.id()).completed())));
    }
  }

  public void completedForNpc(Session clientSession, byte[] payload) {
    CharacterDao.Character currentCharacter = QuestSync.currentCharacter(context, clientSession);
    if (currentCharacter == null) {
      return;
    }
    try {
      NpcQuestHistoryCodec.Request request = NpcQuestHistoryCodec.read(payload);
      if (!clientSession.hasQuestNpc(request.npcId())) {
        log.warn("[quest] NPC history requires a registered actor npc={}", request.npcId());
        return;
      }

      List<QuestDao.Completed> currentCompletedList =
          context.quests().snapshot(currentCharacter.id()).completed();
      context.sendPacket(
          clientSession,
          new Packet(3104, NpcQuestHistoryCodec.reply(request, currentCompletedList)));
      log.info(
          "[quest] NPC history character={} npc={} requested={} completed={}",
          new Object[] {
            currentCharacter.id(),
            request.npcId(),
            request.hashes().size(),
            currentCompletedList.stream()
                .filter(
                    completedQuest ->
                        request.hashes().contains(ItemHash.of(completedQuest.questId())))
                .count()
          });
    } catch (RuntimeException runtimeException) {
      log.warn("[quest] NPC history rejected: {}", runtimeException.getMessage());
    }
  }

  public void stageEvent(Session clientSession, boolean enabled) {
    stageEvent(clientSession, enabled, false);
  }

  public void stageEvent(Session clientSession, boolean enabled, boolean allSectorsCleared) {
    if (clientSession.characterId() > 0 && !clientSession.villageEntry()) {
      stageProgress.recordStageEvent(clientSession, enabled, allSectorsCleared);
      this.restore(clientSession);
    }
  }

  public void recordEntry(Session clientSession) {
    if (clientSession.characterId() > 0 && !clientSession.villageEntry()) {
      stageProgress.recordStageEvent(clientSession, false, false);
    }
  }

  public void dispatchSectorCinematic(Session clientSession, boolean cleared) {
    if (clientSession != null && clientSession.characterId() > 0 && !clientSession.villageEntry()) {
      stageProgress.dispatchSectorCinematic(clientSession, cleared);
    }
  }
}
