// 【模块职责】处理任务接取、提交、批量提交与放弃。
// 【上游入口与下游输出】接收 QuestSync 请求；由运行库作事务裁定，再调用 QuestMessages 发通知。
// 【线程模型与不变量】提交失败可回滚，通知失败不能把已提交的业务改报失败。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改时复测任务选择、背包、批量奖励以及重复提交。

package org.jfzr.game;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class QuestRequests {
  private static final Logger log = LoggerFactory.getLogger(QuestRequests.class);
  private final GameContext context;
  private final QuestRulesDao rules;
  private final QuestRuntimeDao runtime;
  private final QuestMessages messages;
  private final Consumer<Session> restore;

  QuestRequests(GameContext context, QuestRulesDao rules, QuestMessages messages, Consumer<Session> restore) {
    this.context = context;
    this.rules = rules;
    this.runtime = context.stageQuestRuntime();
    this.messages = messages;
    this.restore = restore;
  }

  void accept(Session session, byte[] payload) {
    var owner = QuestSync.currentCharacter(context, session);
    if (owner == null) {
      return;
    }
    String quest;
    try {
      quest = requestId(payload);
    } catch (RuntimeException failure) {
      log.warn("[quest] Invalid accept: {}", failure.getMessage());
      return;
    }
    var definition = context.quests().definition(quest);
    if (definition == null || !npcPresent(session, definition.acceptNpc())) {
      String reason = definition == null ? "任务配置不存在" : "请在任务发布者处接取";
      acceptFailure(session, quest, reason);
      return;
    }
    QuestRuntimeDao.Outcome result;
    try {
      result = runtime.accept(owner.id(), quest);
    } catch (RuntimeException failure) {
      acceptFailure(session, quest, "任务接取配置处理失败，请联系管理员核对任务奖励");
      log.error("[quest] Accept failed quest={}", quest, failure);
      return;
    }
    if (!result.ok()) {
      acceptFailure(session, quest, acceptFailureText(result.code()));
      restore.accept(session);
      log.warn("[quest] Accept rejected character={} quest={} code={}", owner.id(), quest, result.code());
      return;
    }
    // A notification failure cannot undo a committed reward or be announced as rejection.
    QuestSync.afterCommit(quest, "accept reward", () -> messages.publishReward(session, result));
    QuestSync.afterCommit(quest, "accept state", () -> publishAcceptedQuest(session, owner, quest, result));
    QuestSync.afterCommit(quest, "accept cinematic cue", () ->
        org.jfzr.world.quest.QuestCinematicDispatcher.shared().dispatchAccepted(
            context, session, owner, quest, result.changed()));
  }

  private void publishAcceptedQuest(
      Session clientSession,
      CharacterDao.Character currentCharacter,
      String text,
      QuestRuntimeDao.Outcome currentOutcome) {
    runtime.refresh(currentCharacter.id());
    QuestDao.Snapshot currentSnapshot = context.quests().snapshot(currentCharacter.id());
    boolean currentIsPromotion = rules.isPromotion(text);
    boolean enabled = !currentIsPromotion && !"Ep01Stage02_002".equals(text);
    if (!currentIsPromotion && !enabled) {
      messages.publishMainAndStates(clientSession, currentSnapshot);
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
      messages.publishMainAndStates(clientSession, currentSnapshot);
    }

    messages.publishLists(clientSession, currentSnapshot);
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
        messages.publishAcceptedState(clientSession, currentCharacter.name(), active);
      }
    } else if (enabled) {
      if (currentOutcome.changed()) {
        messages.publishAcceptedState(clientSession, currentCharacter.name(), active);
      }
    } else {
      if (currentOutcome.changed() && "COMPLETABLE".equals(active.state())) {
        messages.publishActive(
            clientSession,
            currentCharacter.name(),
            new QuestDao.Active(text, "ACCEPTED", active.objectives(), active.stages()),
            true);
      }

      messages.publishActive(clientSession, currentCharacter.name(), active, true);
      if (currentOutcome.changed()) {
        messages.publishActive(clientSession, currentCharacter.name(), active, false);
      }

      messages.sendAcceptanceMarks(clientSession, text);
    }
  }

  private void acceptFailure(
      Session clientSession, String acceptFailureKey, String inputAcceptFailureKey) {
    context.sendPacket(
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
      case "QUEST_REPEAT_LIMIT" ->
          "\u8be5\u91cd\u590d\u4efb\u52a1\u5df2\u8fbe\u5230\u53ef\u5b8c\u6210\u6b21\u6570\u4e0a\u9650";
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

  void complete(Session session, byte[] payload) {
    var character = QuestSync.currentCharacter(context, session);
    if (character == null) {
      return;
    }
    QuestCodec.CompletionRequest request;
    try {
      request = QuestCodec.readCompletion(payload);
    } catch (RuntimeException invalid) {
      log.warn("[quest] Invalid submission: {}", invalid.getMessage());
      return;
    }
    String quest = request.questId();
    var definition = context.quests().definition(quest);
    if (definition == null) {
      completionFailure(session, quest, 3);
      return;
    }
    if (!npcPresent(session, definition.completeNpc())) {
      completionFailure(session, quest, 20);
      log.warn("[quest] Submission requires NPC {}", definition.completeNpc());
      return;
    }
    if (request.direct()) {
      completionFailure(session, quest, 18);
      return;
    }
    completeSelected(session, character, request);
  }

  private void completeSelected(
      Session session, CharacterDao.Character character, QuestCodec.CompletionRequest request) {
    String quest = request.questId();
    QuestRuntimeDao.Outcome outcome;
    try {
      outcome = runtime.complete(character.id(), quest, request.selectedItem(), false);
    } catch (RuntimeException failure) {
      completionFailure(session, quest, 3);
      log.error("[quest] Submission failed quest={}", quest, failure);
      return;
    }
    if (!outcome.ok()) {
      completionFailure(session, quest, completionFailureCode(outcome.code()));
      restore.accept(session);
      log.warn("[quest] Submission rejected quest={} code={}", quest, outcome.code());
      return;
    }
    deliverCompletion(session, quest, outcome, false);
    QuestSync.afterCommit(quest, "local cinematic cue", () ->
        org.jfzr.world.quest.QuestCinematicDispatcher.shared().dispatchCompleted(
            context, session, character, quest, outcome.freshCompletionReceipt()));
    log.info("[quest] submitted character={} quest={}", character.id(), quest);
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

  void completeBatch(Session session, byte[] payload) {
    var character = QuestSync.currentCharacter(context, session);
    if (character == null) {
      return;
    }
    String quest;
    try {
      quest = requestId(payload);
    } catch (RuntimeException invalid) {
      sendBatchResult(session, "", 2);
      return;
    }
    if (!session.villageEntry()) {
      sendBatchResult(session, quest, 8);
      return;
    }
    if (context.quests().completedHistory(character.id()).contains(quest)) {
      restore.accept(session);
      sendBatchResult(session, quest, 1);
      return;
    }
    QuestRuntimeDao.Outcome outcome;
    try {
      outcome = runtime.complete(character.id(), quest, "", true);
    } catch (RuntimeException failure) {
      sendBatchResult(session, quest, 7);
      log.error("[quest] Batch failed quest={}", quest, failure);
      return;
    }
    if (!outcome.ok()) {
      reportBatchFailure(session, character.id(), quest, outcome.code());
      return;
    }
    deliverCompletion(session, quest, outcome, true);
    log.info("[quest] Batch completed character={} quest={}", character.id(), quest);
  }

  private void reportBatchFailure(Session session, long characterId, String quest, String outcome) {
    var promotion = new CharacterPromotionDao(context.database());
    boolean required = outcome.equals("INELIGIBLE") && promotion.blocksMain(characterId, quest);
    sendBatchResult(session, quest, batchFailureCode(required, outcome));
    if (required) {
      context.sendPacket(session, new Packet(3695, RoleListBuilder.wstr(promotion.requiredMessage())));
    }
    log.warn("[quest] Batch rejected quest={} code={} promotionRequired={}", quest, outcome, required);
  }

  private void sendBatchResult(Session session, String quest, int code) {
    context.sendPacket(session, new Packet(2179, QuestCodec.batchResult(quest, code)));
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

  private void deliverCompletion(
      Session session, String quest, QuestRuntimeDao.Outcome outcome, boolean batch) {
    QuestSync.afterCommit(quest, "reward", () -> messages.publishReward(session, outcome));
    QuestSync.afterCommit(quest, "successors", () -> this.refreshSuccessors(session, quest));
    QuestSync.afterCommit(quest, "completion", () -> this.publishCompletion(session, quest, batch));
    QuestSync.afterCommit(quest, "snapshot", () -> restore.accept(session));
    if (batch) {
      QuestSync.afterCommit(
          quest,
          "receipt",
          () ->
              context.sendPacket(session, new Packet(2179, QuestCodec.batchResult(quest, 1))));
    }
  }

  void giveUp(Session clientSession, byte[] payload) {
    CharacterDao.Character currentCharacter = QuestSync.currentCharacter(context, clientSession);
    if (currentCharacter == null) {
      return;
    }
    String requestedQuestId;
    try {
      requestedQuestId = this.requestId(payload);
    } catch (RuntimeException runtimeException) {
      log.warn("[quest] Invalid give-up", runtimeException);
      return;
    }

    QuestRuntimeDao.GiveUpOutcome outcome =
        runtime.giveUpWithOutcome(currentCharacter.id(), requestedQuestId);
    if (!outcome.changed()) {
      return;
    }
    if (!outcome.removed().isEmpty()) {
      messages.publishRemoved(clientSession, outcome.removed());
    }
    context.sendPacket(
        clientSession,
        new Packet(
            59898,
            QuestCodec.removed(
                currentCharacter.name(), requestedQuestId, false, Instant.EPOCH)));
    restore.accept(clientSession);
  }

  private void refreshSuccessors(Session clientSession, String refreshSuccessorsKey) {
    CharacterDao.Character currentCharacter = QuestSync.currentCharacter(context, clientSession);
    if (currentCharacter != null) {
      ArrayList<String> entries =
          new ArrayList<>(context.quests().questsPrecedingOf(refreshSuccessorsKey));
      entries.addAll(rules.ids());
      runtime.registerAvailable(currentCharacter.id(), entries);
      StageLicenseSync.publish(this.context, clientSession);
    }
  }

  private void publishCompletion(
      Session clientSession, String publishCompletionKey, boolean enabled) {
    CharacterDao.Character currentCharacter = QuestSync.currentCharacter(context, clientSession);
    QuestDao.Snapshot currentSnapshot = context.quests().snapshot(currentCharacter.id());
    messages.publishMainAndStates(clientSession, currentSnapshot);
    if (enabled) {
      QuestDao.Active active = new QuestDao.Active(publishCompletionKey, "ACCEPTED", List.of());
      context.sendPacket(
          clientSession,
          new Packet(59898, QuestCodec.genericActive(currentCharacter.name(), active, true)));
    }

    context.sendPacket(
        clientSession,
        new Packet(
            59898,
            QuestCodec.removed(
                currentCharacter.name(), publishCompletionKey, true, Instant.now())));
  }

  private void completionFailure(
      Session clientSession, String completionFailureKey, int completionFailureIndex) {
    context.sendPacket(
        clientSession,
        new Packet(
            46427, QuestCodec.completionResult(completionFailureKey, completionFailureIndex)));
  }

  private static boolean npcPresent(Session clientSession, String npcPresentKey) {
    return npcPresentKey == null
        || npcPresentKey.isBlank()
        || clientSession.hasQuestNpc(npcPresentKey);
  }

  private String requestId(byte[] payload) {
    String string = QuestCodec.readString(new PacketReader(payload));
    if (rules.find(string) == null) {
      throw new IllegalArgumentException("Unknown quest " + string);
    }
    return string;
  }
}
