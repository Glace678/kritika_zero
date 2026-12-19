// 【模块职责】处理接受、恢复、提交和击杀进度的原生任务同步。
// 【上游入口与下游输出】GameHandler 分发请求，游戏任务 DAO 提供持久记录，QuestCodec 生成公告和任务列表。
// 【线程模型与不变量】任务提示按会话记录，操作须对应当前角色；死亡记录来自副本。
// 【安全修改指南（供人类与轻量 AI 阅读）】改提交路径要回归已完成与错误目标，不能以同步通知替代条件和奖励事务。

package org.jfzr.game;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.ClassPromotionSync;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NpcQuestHistoryCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.QuestAuxiliarySync;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class QuestSync {
  private static final Logger log = LoggerFactory.getLogger(QuestSync.class);
  private final GameContext context;
  private final QuestRulesDao rules;
  private final QuestRuntimeDao runtime;
  private final Map<Session, QuestSync.PendingStateChanges> pendingStateChanges =
      Collections.synchronizedMap(new WeakHashMap<>());

  public QuestSync(GameContext inputContext) {
    this.context = inputContext;
    this.rules = new QuestRulesDao(inputContext.database());
    this.runtime = inputContext.stageQuestRuntime();
  }

  public void registerStageAvailable(Session session, boolean firstStageLoad) {
    var role = this.character(session);
    if (role == null) {
      return;
    }

    try {
      String stage = session.currentStage();
      if (!firstStageLoad && (stage == null || stage.isBlank())) {
        return;
      }

      if (firstStageLoad) {
        restoreCommittedHistory(session, role);
      }

      boolean indexed = this.runtime.hasStageIndex();
      List<String> candidates;
      if (firstStageLoad) {
        if (indexed) {
          candidates = List.of();
        } else {
          candidates = this.context.quests().allQuestIds();
        }

      } else {
        candidates = this.context.quests().questsOfStage(stage);
      }

      long start = System.nanoTime();
      int added =
          indexed
              ? this.runtime.registerStageAvailable(role.id(), candidates, firstStageLoad)
              : this.runtime.registerAvailable(role.id(), candidates);
      if (org.jfzr.net.WireDiagnostics.metrics()) {
        log.info(
            "[phase4] quest availability indexed={} first={} inserted={} ns={}",
            indexed,
            firstStageLoad,
            added,
            System.nanoTime() - start);
      }
    } catch (RuntimeException failure) {
      log.warn("[quest] Stage availability update failed: {}", failure.getMessage());
    }
  }

  private void restoreCommittedHistory(Session session, CharacterDao.Character owner) {
    if (session.stage() != org.jfzr.session.Stage.GAME || !session.channel().isActive()) {
      return;
    }
    try {
      org.jfzr.world.quest.QuestHistoryRepair.restoreCommitted(
          this.context.database(), session.characterId(), owner.accountId(), session.account());
    } catch (Exception failure) {
      log.warn("[quest] Historical receipt rehydration failed; leaving the current record unchanged");
    }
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

  public void accept(Session clientSession, byte[] payload) {
    CharacterDao.Character currentCharacter = this.character(clientSession);
    if (currentCharacter != null) {
      String requestedQuestId;
      try {
        requestedQuestId = this.requestId(payload);
      } catch (RuntimeException runtimeException) {
        log.warn("[quest] Invalid accept: {}", runtimeException.getMessage());
        return;
      }

      QuestDao.Def def = this.context.quests().definition(requestedQuestId);
      if (def != null && this.npcPresent(clientSession, def.acceptNpc(), requestedQuestId)) {
        try {
          QuestRuntimeDao.Outcome currentOutcome = this.runtime.accept(currentCharacter.id(), requestedQuestId);
          if (!currentOutcome.ok()) {
            this.acceptFailure(clientSession, requestedQuestId, acceptFailureText(currentOutcome.code()));
            this.restore(clientSession);
            log.warn(
                "[quest] Accept rejected character={} player={} level={} class={} quest={} state={}"
                    + " code={}",
                new Object[] {
                  currentCharacter.id(),
                  currentCharacter.name(),
                  currentCharacter.level(),
                  this.context.classCodeOf(currentCharacter.classId()),
                  requestedQuestId,
                  this.context.quests().stateOf(currentCharacter.id(), requestedQuestId),
                  currentOutcome.code()
                });
            return;
          }

          publishAcceptedQuest(clientSession, currentCharacter, requestedQuestId, currentOutcome);
        } catch (RuntimeException currentRuntimeException) {
          this.acceptFailure(clientSession, requestedQuestId, "任务接取配置处理失败，请联系管理员核对任务奖励");
          log.error("[quest] Accept failed quest={}", requestedQuestId, currentRuntimeException);
        }
      } else {
        this.acceptFailure(
            clientSession,
            requestedQuestId,
            def == null
                ? "\u4efb\u52a1\u914d\u7f6e\u4e0d\u5b58\u5728"
                : "\u8bf7\u5728\u4efb\u52a1\u53d1\u5e03\u8005\u5904\u63a5\u53d6");
        log.warn("[quest] Accept NPC mismatch quest={}", requestedQuestId);
      }
    }
  }

  private void publishAcceptedQuest(
      Session clientSession,
      CharacterDao.Character currentCharacter,
      String text,
      QuestRuntimeDao.Outcome currentOutcome) {
    this.publishReward(clientSession, currentOutcome);
    this.runtime.refresh(currentCharacter.id());
    QuestDao.Snapshot currentSnapshot = this.context.quests().snapshot(currentCharacter.id());
    boolean currentIsPromotion = this.isPromotion(text);
    boolean enabled = !currentIsPromotion && !"Ep01Stage02_002".equals(text);
    if (!currentIsPromotion && !enabled) {
      this.publishMainAndStates(clientSession, currentSnapshot);
    }

    for (QuestDao.Active active : currentSnapshot.active()) {
      if (active.questId().equals(text)) {
        publishMatchedAcceptance(
            clientSession,
            currentCharacter,
            text,
            currentOutcome,
            currentIsPromotion,
            enabled,
            active);
      }
    }

    if (currentIsPromotion || enabled) {
      this.publishMainAndStates(clientSession, currentSnapshot);
    }

    this.publishLists(clientSession, currentSnapshot);
    log.info(
        "[quest] accept character={} quest={} changed={}",
        new Object[] {currentCharacter.id(), text, currentOutcome.changed()});
  }

  private void publishMatchedAcceptance(
      Session clientSession,
      CharacterDao.Character currentCharacter,
      String text,
      QuestRuntimeDao.Outcome currentOutcome,
      boolean currentIsPromotion,
      boolean enabled,
      QuestDao.Active active) {
    if (currentIsPromotion) {
      if (currentOutcome.changed()) {
        this.publishPromotionAccepted(clientSession, currentCharacter.name(), active);
      }
    } else if (enabled) {
      if (currentOutcome.changed()) {
        this.publishOrdinaryActive(clientSession, currentCharacter.name(), active);
      }
    } else {
      if (currentOutcome.changed() && "COMPLETABLE".equals(active.state())) {
        this.publishActive(
            clientSession,
            currentCharacter.name(),
            new QuestDao.Active(text, "ACCEPTED", active.objectives(), active.stages()),
            true);
      }

      this.publishActive(clientSession, currentCharacter.name(), active, true);
      if (currentOutcome.changed()) {
        this.publishActive(clientSession, currentCharacter.name(), active, false);
      }

      this.sendAcceptanceMarks(clientSession, currentCharacter.name(), text);
    }
  }

  private void acceptFailure(
      Session clientSession, String acceptFailureKey, String inputAcceptFailureKey) {
    this.context.sendPacket(
        clientSession,
        new Packet(
            3695,
            RoleListBuilder.wstr(inputAcceptFailureKey + "\uff08" + acceptFailureKey + "\uff09")));
  }

  private static String acceptFailureText(String acceptFailureTextKey) {
    String[] split = acceptFailureTextKey.split("\\|", -1);
    String failureDetail = split.length > 1 ? split[1] : "";
    String currentText = split[0];

    return switch (currentText) {
      case "QUEST_LIMIT" -> "\u5df2\u63a5\u4efb\u52a1\u6570\u91cf\u8fbe\u5230\u4e0a\u9650";
      case "INVENTORY_FULL" ->
          "\u63a5\u53d6\u5956\u52b1\u6240\u9700\u80cc\u5305\u7a7a\u95f4\u4e0d\u8db3";
      case "ACCEPT_LEVEL_REQUIRED" ->
          "\u5f53\u524d\u89d2\u8272\u7b49\u7ea7\u4e3a"
              + failureDetail
              + "\uff0c\u4efb\u52a1\u8981\u6c42\u7b49\u7ea7\u8303\u56f4"
              + (split.length > 2 ? split[2] : "");
      case "CLASS_REQUIRED" ->
          "\u5f53\u524d\u804c\u4e1a\u4e0d\u7b26\u5408\u8be5\u4efb\u52a1\u6761\u4ef6\uff1a" + failureDetail;
      case "PRECEDING_QUEST_REQUIRED", "PRECEDING_QUEST_OR_REQUIRED" ->
          "\u5c1a\u672a\u5b8c\u6210\u524d\u7f6e\u4efb\u52a1\uff1a" + failureDetail;
      case "QUEST_ALREADY_COMPLETED", "QUEST_CYCLE_COMPLETED" ->
          "\u8be5\u4efb\u52a1\u5df2\u5b8c\u6210\uff0c\u4e0d\u80fd\u91cd\u590d\u63a5\u53d6";
      case "EXCLUSIVE_QUEST_COMPLETED", "EXCLUSIVE_QUEST_ACTIVE" ->
          "\u4e0e\u5f53\u524d\u4efb\u52a1\u4e92\u65a5\uff1a" + failureDetail;
      case "ACCEPT_ITEM_REQUIRED" ->
          "\u63a5\u53d6\u6240\u9700\u7269\u54c1\u4e0d\u8db3\uff1a" + failureDetail;
      case "ACCEPT_LICENSE_REQUIRED" ->
          "\u5c1a\u672a\u53d6\u5f97\u4efb\u52a1\u6240\u9700\u526f\u672c\u8bb8\u53ef\uff1a" + failureDetail;
      case "ACCEPT_CONDITION_UNSUPPORTED" ->
          "\u8be5\u4efb\u52a1\u63a5\u53d6\u6761\u4ef6\u5c1a\u672a\u5b9e\u73b0\uff1a" + failureDetail;
      case "QUEST_STATE_INVALID" ->
          "\u5f53\u524d\u4efb\u52a1\u72b6\u6001\u65e0\u6cd5\u63a5\u53d6\uff1a" + failureDetail;
      default -> "\u4efb\u52a1\u63a5\u53d6\u5931\u8d25\uff1a" + acceptFailureTextKey;
    };
  }

  /** Observe committed inventory gains without treating them as a quest submission. */
  public void publishInventoryQuestChanges(Session session, int owner, java.util.Set<String> grantedItems) {
    if (grantedItems.isEmpty()) {
      return;
    }
    try {
      var role = character(session);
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
    CharacterDao.Character currentCharacter = this.character(clientSession);
    if (currentCharacter != null && (owner == 0 || currentCharacter.id() == owner)) {
      HashSet members = new HashSet<>(this.runtime.refresh(currentCharacter.id()));
      members.addAll(quests);
      QuestSync.PendingStateChanges currentPendingStateChanges =
          this.pendingStateChanges.remove(clientSession);
      if (currentPendingStateChanges != null
          && currentPendingStateChanges.character() == currentCharacter.id()) {
        members.addAll(currentPendingStateChanges.quests());
      }

      QuestDao.Snapshot currentSnapshot = this.context.quests().snapshot(currentCharacter.id());
      this.publishMainAndStates(clientSession, currentSnapshot);
      boolean enabled = false;

      for (QuestDao.Active active : currentSnapshot.active()) {
        if (publishRestoredActive(clientSession, currentCharacter, members, active)) {
          enabled = true;
        }
      }

      if (enabled) {
        this.context.sendPacket(
            clientSession,
            new Packet(
                2862,
                QuestCodec.loginAccepted(
                    clientSession.account(), currentCharacter.name(), currentSnapshot)));
      }

      this.publishLists(clientSession, currentSnapshot);
      QuestAuxiliarySync.publish(this.context, clientSession);
    }
  }

  private boolean publishRestoredActive(
      Session clientSession,
      CharacterDao.Character currentCharacter,
      HashSet members,
      QuestDao.Active active) {
    if (this.rules.find(active.questId()) != null) {
      if (this.isPromotion(active.questId())) {
        this.publishPromotionAccepted(clientSession, currentCharacter.name(), active);
      } else if (!"Ep01Stage02_002".equals(active.questId())) {
        if (members.contains(active.questId()) && "COMPLETABLE".equals(active.state())) {
          this.context.sendPacket(
              clientSession,
              new Packet(59898, QuestCodec.genericActive(currentCharacter.name(), active, true)));
        } else if (members.contains(active.questId()) && "ACCEPTED".equals(active.state())) {
          return true;
        }
      } else {
        this.publishActive(clientSession, currentCharacter.name(), active, true);
      }
    }
    return false;
  }

  public void updateNotice(Session clientSession, byte[] payload) {
    CharacterDao.Character currentCharacter = this.character(clientSession);
    if (currentCharacter != null) {
      try {
        QuestCodec.NoticeChange noticeChange = QuestCodec.readNoticeChange(payload);
        List entries = this.context.quests().snapshot(currentCharacter.id()).notices();
        ArrayList<String> currentEntries = new ArrayList<>(entries);
        currentEntries.removeAll(noticeChange.deleted());

        for (String addedQuestId : noticeChange.added()) {
          if (!currentEntries.contains(addedQuestId)) {
            currentEntries.add(addedQuestId);
          }
        }

        currentEntries.removeIf(
            updateNoticeKey -> {
              QuestDao.Def def = this.context.quests().definition(updateNoticeKey);
              return def != null && "MAIN".equals(def.category());
            });
        this.context.quests().replaceNoticeList(currentCharacter.id(), currentEntries);
        if (!entries.equals(currentEntries)) {
          this.context.sendPacket(
              clientSession, new Packet(15742, QuestCodec.notice(currentEntries)));
        }
      } catch (IllegalArgumentException illegalArgumentException) {
        log.warn("[quest] Notice change rejected: {}", illegalArgumentException.getMessage());
      }
    }
  }

  public void drainDeaths(Session clientSession) {
    List entries = clientSession.takeQuestDeaths();
    CharacterDao.Character currentCharacter = this.character(clientSession);
    if (currentCharacter == null || entries.isEmpty() || clientSession.villageEntry()) {
      return;
    }
    LinkedHashSet members = new LinkedHashSet();
    HashMap lookup = new HashMap();

    for (QuestDao.Active active : this.context.quests().snapshot(currentCharacter.id()).active()) {
      if ("ACCEPTED".equals(active.state())
          && this.runtime.allowsDifficulty(active.questId(), clientSession.dungeonDifficulty())) {
        lookup.put(active.questId(), active.objectives());
        this.context.quests().initializeObjectives(currentCharacter.id(), active.questId());

        for (String text : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (entries)) {
          if (this.context
              .quests()
              .recordKill(
                  currentCharacter.id(), active.questId(), clientSession.currentStage(), text)) {
            members.add(active.questId());
          }
        }
      }
    }

    this.runtime.refresh(currentCharacter.id());
    if (!members.isEmpty()) {
      QuestDao.Snapshot currentSnapshot = this.context.quests().snapshot(currentCharacter.id());

      for (QuestDao.Active currentActive : currentSnapshot.active()) {
        if (members.contains(currentActive.questId())) {
          publishDeathQuestProgress(clientSession, currentCharacter, currentActive, lookup);
        }
      }

      this.publishState(clientSession, currentSnapshot);
      log.info(
          "[quest] kills character={} stage={} changed={}",
          new Object[] {currentCharacter.id(), clientSession.currentStage(), members});
    }
  }

  private void publishDeathQuestProgress(
      Session clientSession,
      CharacterDao.Character currentCharacter,
      QuestDao.Active currentActive,
      Map lookup) {
    if (currentActive.questId().equals("Ep01Stage02_002")) {
      this.context.sendPacket(
          clientSession,
          new Packet(
              59898,
              QuestCodec.active(
                  currentCharacter.name(),
                  currentActive,
                  true,
                  this.frameFor(currentActive, true))));
      if ("COMPLETABLE".equals(currentActive.state())) {
        this.publishActive(clientSession, currentCharacter.name(), currentActive, true);
      }
    } else if (this.isPromotion(currentActive.questId())) {
      this.publishActive(clientSession, currentCharacter.name(), currentActive, true);
    } else {
      List<QuestDao.Objective> objectiveList =
          (List<QuestDao.Objective>) lookup.get(currentActive.questId());
      List currentEntries =
          currentActive.objectives().stream()
              .filter(
                  objective ->
                      objectiveList.stream()
                          .noneMatch(
                              candidate ->
                                  candidate.type().equals(objective.type())
                                      && candidate.key().equals(objective.key())
                                      && candidate.remaining() == objective.remaining()))
              .toList();
      this.context.sendPacket(
          clientSession,
          new Packet(
              59898,
              QuestCodec.genericNpcProgress(
                  currentCharacter.name(), currentActive, currentEntries)));
      if ("COMPLETABLE".equals(currentActive.state())) {
        this.context.sendPacket(
            clientSession,
            new Packet(
                59898, QuestCodec.genericActive(currentCharacter.name(), currentActive, true)));
      }
    }
  }

  public void complete(Session clientSession, byte[] payload) {
    CharacterDao.Character currentCharacter = this.character(clientSession);
    if (currentCharacter != null) {
      QuestCodec.CompletionRequest completionRequest;
      try {
        completionRequest = QuestCodec.readCompletion(payload);
      } catch (RuntimeException runtimeException) {
        log.warn("[quest] Invalid submission: {}", runtimeException.getMessage());
        return;
      }

      String questId = completionRequest.questId();
      QuestDao.Def def = this.context.quests().definition(questId);
      if (def == null) {
        this.completionFailure(clientSession, questId, 3);
      } else if (!this.npcPresent(clientSession, def.completeNpc(), questId)) {
        this.completionFailure(clientSession, questId, 20);
        log.warn("[quest] Submission requires NPC {}", def.completeNpc());
      } else if (completionRequest.direct()) {
        this.completionFailure(clientSession, questId, 18);
      } else {
        QuestRuntimeDao.Outcome currentOutcome;
        try {
          currentOutcome =
              this.runtime.complete(
                  currentCharacter.id(), questId, completionRequest.selectedItem(), false);
        } catch (RuntimeException ex) {
          this.completionFailure(clientSession, questId, 3);
          log.error("[quest] Submission failed quest={}", questId, ex);
          return;
        }
        if (!currentOutcome.ok()) {
          int failureCode = completionFailureCode(currentOutcome.code());
          this.completionFailure(clientSession, questId, failureCode);
          this.restore(clientSession);
          log.warn("[quest] Submission rejected quest={} code={}", questId, currentOutcome.code());
          return;
        }

        this.deliverCompletion(clientSession, questId, currentOutcome, false);
        afterCommit(questId, "local cinematic cue", () ->
            org.jfzr.world.quest.QuestCinematicRecording.completed(
                this.context, clientSession, currentCharacter, questId, currentOutcome.freshCompletionReceipt()));
        log.info("[quest] submitted character={} quest={}", currentCharacter.id(), questId);
      }
    }
  }

  private static int completionFailureCode(String outcome) {
    if (outcome.equals("INVENTORY_FULL")) {
      return 17;
    }
    if (outcome.equals("INVALID_SELECTION")) {
      return 5;
    }
    return 3;
  }

  public void completeBatch(Session clientSession, byte[] payload) {
    CharacterDao.Character currentCharacter = this.character(clientSession);
    if (currentCharacter != null) {
      String requestedQuestId;
      try {
        requestedQuestId = this.requestId(payload);
      } catch (RuntimeException runtimeException) {
        this.context.sendPacket(clientSession, new Packet(2179, QuestCodec.batchResult("", 2)));
        return;
      }

      if (!clientSession.villageEntry()) {
        this.context.sendPacket(clientSession, new Packet(2179, QuestCodec.batchResult(requestedQuestId, 8)));
      } else if (this.context.quests().completedHistory(currentCharacter.id()).contains(requestedQuestId)) {
        this.restore(clientSession);
        this.context.sendPacket(clientSession, new Packet(2179, QuestCodec.batchResult(requestedQuestId, 1)));
      } else {
        QuestRuntimeDao.Outcome currentOutcome;
        try {
          currentOutcome = this.runtime.complete(currentCharacter.id(), requestedQuestId, "", true);
        } catch (RuntimeException ex) {
          this.context.sendPacket(clientSession, new Packet(2179, QuestCodec.batchResult(requestedQuestId, 7)));
          log.error("[quest] Batch failed quest={}", requestedQuestId, ex);
          return;
        }
        if (!currentOutcome.ok()) {
          CharacterPromotionDao characterPromotionDao =
              new CharacterPromotionDao(this.context.database());
          boolean enabled =
              currentOutcome.code().equals("INELIGIBLE")
                  && characterPromotionDao.blocksMain(currentCharacter.id(), requestedQuestId);
          int failureCode = batchFailureCode(enabled, currentOutcome.code());

          this.context.sendPacket(
              clientSession, new Packet(2179, QuestCodec.batchResult(requestedQuestId, failureCode)));
          if (enabled) {
            this.context.sendPacket(
                clientSession,
                new Packet(3695, RoleListBuilder.wstr(characterPromotionDao.requiredMessage())));
          }

          log.warn(
              "[quest] Batch rejected quest={} code={} promotionRequired={}",
              new Object[] {requestedQuestId, currentOutcome.code(), enabled});
          return;
        }

        this.deliverCompletion(clientSession, requestedQuestId, currentOutcome, true);
        log.info("[quest] Batch completed character={} quest={}", currentCharacter.id(), requestedQuestId);
      }
    }
  }

  private static int batchFailureCode(boolean promotionRequired, String outcome) {
    if (promotionRequired || outcome.equals("LEVEL_REQUIRED")) {
      return 5;
    }
    if (outcome.equals("INELIGIBLE")) {
      return 6;
    }
    return 7;
  }

  // A committed reward must not turn into a rejection if one downstream notification fails.
  private void deliverCompletion(
      Session session, String quest, QuestRuntimeDao.Outcome outcome, boolean batch) {
    afterCommit(quest, "reward", () -> this.publishReward(session, outcome));
    afterCommit(quest, "successors", () -> this.refreshSuccessors(session, quest));
    afterCommit(quest, "completion", () -> this.publishCompletion(session, quest, batch));
    afterCommit(quest, "snapshot", () -> this.restore(session));
    if (batch) {
      afterCommit(
          quest,
          "receipt",
          () ->
              this.context.sendPacket(session, new Packet(2179, QuestCodec.batchResult(quest, 1))));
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

  public void giveUp(Session clientSession, byte[] payload) {
    CharacterDao.Character currentCharacter = this.character(clientSession);
    if (currentCharacter != null) {
      String requestedQuestId;
      try {
        requestedQuestId = this.requestId(payload);
      } catch (RuntimeException runtimeException) {
        log.warn("[quest] Invalid give-up", runtimeException);
        return;
      }

      if (this.runtime.giveUp(currentCharacter.id(), requestedQuestId)) {
        this.context.sendPacket(
            clientSession,
            new Packet(
                59898, QuestCodec.removed(currentCharacter.name(), requestedQuestId, false, Instant.EPOCH)));
        this.restore(clientSession);
      }
    }
  }

  public void completedList(Session clientSession) {
    CharacterDao.Character currentCharacter = this.character(clientSession);
    if (currentCharacter != null) {
      this.context.sendPacket(
          clientSession,
          new Packet(
              5389,
              QuestCodec.completed(
                  this.context.quests().snapshot(currentCharacter.id()).completed())));
    }
  }

  public void completedForNpc(Session clientSession, byte[] payload) {
    CharacterDao.Character currentCharacter = this.character(clientSession);
    if (currentCharacter != null) {
      try {
        NpcQuestHistoryCodec.Request request = NpcQuestHistoryCodec.read(payload);
        if (!clientSession.hasQuestNpc(request.npcId())) {
          log.warn("[quest] NPC history requires a registered actor npc={}", request.npcId());
          return;
        }

        List<QuestDao.Completed> currentCompletedList =
            this.context.quests().snapshot(currentCharacter.id()).completed();
        this.context.sendPacket(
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
  }

  public void stageEvent(Session clientSession, boolean enabled) {
    if (clientSession.characterId() > 0 && !clientSession.villageEntry()) {
      this.recordStageEvent(clientSession, enabled);
      this.restore(clientSession);
    }
  }

  public void recordEntry(Session clientSession) {
    if (clientSession.characterId() > 0 && !clientSession.villageEntry()) {
      this.recordStageEvent(clientSession, false);
    }
  }

  private void recordStageEvent(Session clientSession, boolean enabled) {
    long characterId = (long) clientSession.characterId();
    HashSet members = new HashSet();

    for (QuestDao.Active active : this.context.quests().snapshot(characterId).active()) {
      if ("COMPLETABLE".equals(active.state())) {
        members.add(active.questId());
      }
    }

    this.runtime.stageEvent(
        characterId,
        clientSession.currentStage(),
        clientSession.dungeonDifficulty(),
        enabled,
        clientSession.dungeonRunId(),
        enabled ? clientSession.stageRoom().metrics().questEvidence() : null);
    LinkedHashSet currentMembers = new LinkedHashSet();
    QuestSync.PendingStateChanges currentPendingStateChanges =
        this.pendingStateChanges.get(clientSession);
    if (currentPendingStateChanges != null
        && currentPendingStateChanges.character() == characterId) {
      currentMembers.addAll(currentPendingStateChanges.quests());
    }

    for (QuestDao.Active currentActive : this.context.quests().snapshot(characterId).active()) {
      if ("COMPLETABLE".equals(currentActive.state()) != members.contains(currentActive.questId())
          && !"Ep01Stage02_002".equals(currentActive.questId())
          && !this.isPromotion(currentActive.questId())) {
        currentMembers.add(currentActive.questId());
      }
    }

    if (!currentMembers.isEmpty()) {
      this.pendingStateChanges.put(
          clientSession,
          new QuestSync.PendingStateChanges(characterId, Set.copyOf(currentMembers)));
    }
  }

  private void refreshSuccessors(Session clientSession, String refreshSuccessorsKey) {
    CharacterDao.Character currentCharacter = this.character(clientSession);
    if (currentCharacter != null) {
      ArrayList entries =
          new ArrayList<>(this.context.quests().questsPrecedingOf(refreshSuccessorsKey));
      entries.addAll(this.rules.ids());
      this.runtime.registerAvailable(currentCharacter.id(), entries);
      StageLicenseSync.publish(this.context, clientSession);
    }
  }

  private void publishCompletion(
      Session clientSession, String publishCompletionKey, boolean enabled) {
    CharacterDao.Character currentCharacter = this.character(clientSession);
    QuestDao.Snapshot currentSnapshot = this.context.quests().snapshot(currentCharacter.id());
    this.publishMainAndStates(clientSession, currentSnapshot);
    if (enabled) {
      QuestDao.Active active = new QuestDao.Active(publishCompletionKey, "ACCEPTED", List.of());
      this.context.sendPacket(
          clientSession,
          new Packet(59898, QuestCodec.genericActive(currentCharacter.name(), active, true)));
    }

    this.context.sendPacket(
        clientSession,
        new Packet(
            59898,
            QuestCodec.removed(
                currentCharacter.name(), publishCompletionKey, true, Instant.now())));
  }

  private void publishReward(Session clientSession, QuestRuntimeDao.Outcome inputOutcome) {
    ClassPromotionSync.publish(this.context, clientSession, inputOutcome.promotion());

    for (RewardInventory.Removed removed : inputOutcome.removed()) {
      byte[] after =
          removed.after() == null
              ? BackpackSender.buildDelete(removed.before(), removed.before().count())
              : BackpackSender.buildDefinition(removed.after(), removed.after().count());
      this.context.sendPacket(clientSession, new Packet(60812, after));
    }

    for (FeatureDb.InventoryChange inventoryChange : inputOutcome.items()) {
      this.context.sendPacket(
          clientSession, new Packet(60812, BackpackSender.buildAcquired(inventoryChange)));
    }

    if (inputOutcome.progression() != null) {
      CharacterProgressionDao.Change currentChange = inputOutcome.progression();
      if (inputOutcome.promotion() != null) {
        CharacterProgressionDao.State currentState =
            this.context.progression().state((long) clientSession.characterId());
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
      this.context.sendRaw(
          clientSession,
          new Packet(
              9317,
              ProgressionSync.playerInfo(
                  this.character(clientSession).name(),
                  3,
                  inputOutcome.gold(),
                  inputOutcome.oldGold(),
                  8)));
    }

    QuestAuxiliarySync.publish(this.context, clientSession);
  }

  private void completionFailure(
      Session clientSession, String completionFailureKey, int completionFailureIndex) {
    this.context.sendPacket(
        clientSession,
        new Packet(
            46427, QuestCodec.completionResult(completionFailureKey, completionFailureIndex)));
  }

  private boolean npcPresent(
      Session clientSession, String npcPresentKey, String inputNpcPresentKey) {
    return npcPresentKey == null
        || npcPresentKey.isBlank()
        || clientSession.hasQuestNpc(npcPresentKey);
  }

  private boolean isPromotion(String isPromotionKey) {
    QuestRulesDao.Rule rule = this.rules.find(isPromotionKey);
    return rule != null && !rule.reward("COMPLETE").value("ChangeClass").isBlank();
  }

  private void publishPromotionAccepted(
      Session clientSession, String publishPromotionAcceptedKey, QuestDao.Active active) {
    QuestDao.Active currentActive =
        new QuestDao.Active(active.questId(), "ACCEPTED", active.objectives(), active.stages());
    this.context.sendPacket(
        clientSession,
        new Packet(
            59898, QuestCodec.genericActive(publishPromotionAcceptedKey, currentActive, false)));
    if ("COMPLETABLE".equals(active.state())) {
      this.context.sendPacket(
          clientSession,
          new Packet(59898, QuestCodec.genericActive(publishPromotionAcceptedKey, active, true)));
    }
  }

  private void publishOrdinaryActive(
      Session clientSession, String publishOrdinaryActiveKey, QuestDao.Active active) {
    QuestDao.Active currentActive =
        new QuestDao.Active(active.questId(), "ACCEPTED", active.objectives(), active.stages());
    this.context.sendPacket(
        clientSession,
        new Packet(
            59898, QuestCodec.genericActive(publishOrdinaryActiveKey, currentActive, false)));
    if ("COMPLETABLE".equals(active.state())) {
      this.context.sendPacket(
          clientSession,
          new Packet(59898, QuestCodec.genericActive(publishOrdinaryActiveKey, active, true)));
    }
  }

  private void publishActive(
      Session clientSession, String publishActiveKey, QuestDao.Active active, boolean enabled) {
    int currentFrameFor = this.frameFor(active, false);
    this.context.sendPacket(
        clientSession,
        new Packet(
            59898,
            enabled
                ? QuestCodec.activeSnapshot(publishActiveKey, active, currentFrameFor)
                : QuestCodec.active(publishActiveKey, active, false, currentFrameFor)));
  }

  private int frameFor(QuestDao.Active active, boolean enabled) {
    String segmentKind;
    if (enabled) {
      segmentKind = "progress";
    } else {
      if ("COMPLETABLE".equals(active.state())) {
        segmentKind = "ready";
      } else {
        segmentKind = "accept";
      }
    }

    QuestDao.Segment segment = this.context.quests().frameSegment(active.questId(), segmentKind);
    if (segment == null) {
      if (enabled) {
        return 481;
      } else {
        if ("COMPLETABLE".equals(active.state())) {
          return 483;
        } else {
          return 385;
        }
      }

    } else if (segment.lo() != segment.hi()) {
      throw new IllegalStateException("Invalid quest template: " + segmentKind);
    } else {
      return segment.lo();
    }
  }

  private void publishState(Session clientSession, QuestDao.Snapshot inputSnapshot) {
    this.publishMainAndStates(clientSession, inputSnapshot);
    this.publishLists(clientSession, inputSnapshot);
  }

  private void publishMainAndStates(Session clientSession, QuestDao.Snapshot inputSnapshot) {
    if (!inputSnapshot.mainQuestId().isBlank()) {
      this.context.sendPacket(
          clientSession, new Packet(38903, RoleListBuilder.wstr(inputSnapshot.mainQuestId())));
    }

    this.context.sendPacket(
        clientSession, new Packet(4227, QuestCodec.states(inputSnapshot.states())));
  }

  private void publishLists(Session clientSession, QuestDao.Snapshot inputSnapshot) {
    this.context.sendPacket(
        clientSession, new Packet(15742, QuestCodec.notice(inputSnapshot.notices())));
    this.context.sendPacket(
        clientSession, new Packet(5389, QuestCodec.completed(inputSnapshot.completed())));
    QuestSceneSync.publish(this.context, clientSession);
  }

  private void sendAcceptanceMarks(
      Session clientSession, String sendAcceptanceMarksKey, String inputSendAcceptanceMarksKey) {
    QuestDao.Segment segment =
        this.context.quests().frameSegment(inputSendAcceptanceMarksKey, "marks");
    if (segment != null) {
      for (int index = segment.lo(); index <= segment.hi(); index++) {
        GameBatch.Frame frame = new ServerFrameCatalog(this.context).frame(clientSession, index);
        if (frame != null && frame.opcode() != 54262) {
          this.context.sendPacket(clientSession, new Packet(frame.opcode(), frame.body()));
        }
      }
    }
  }

  private CharacterDao.Character character(Session clientSession) {
    return clientSession.characterId() > 0
        ? this.context.characters().findById((long) clientSession.characterId())
        : null;
  }

  private String requestId(byte[] payload) {
    String string = QuestCodec.readString(new PacketReader(payload));
    if (this.rules.find(string) == null) {
      throw new IllegalArgumentException("Unknown quest " + string);
    } else {
      return string;
    }
  }

  private static record PendingStateChanges(long character, Set<String> quests) {}
}
