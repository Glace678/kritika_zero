// 【模块职责】按实际地图进入、怪物死亡和通关刷新任务目标。
// 【上游入口与下游输出】接收会话生命周期与击杀事实，仅把已提交的变化反馈给 QuestSync。
// 【线程模型与不变量】待通知目标按会话和角色绑定；切换角色不重放上个角色的进度。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更前后对比普通任务、晋级任务、重复击杀与切号恢复。

package org.jfzr.game;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class QuestStageProgress {
  private static final Logger log = LoggerFactory.getLogger(QuestStageProgress.class);
  private final GameContext context;
  private final QuestRulesDao rules;
  private final QuestRuntimeDao runtime;
  private final QuestMessages messages;
  private final Map<Session, PendingStateChanges> pendingStateChanges =
      Collections.synchronizedMap(new WeakHashMap<>());

  QuestStageProgress(GameContext context, QuestRulesDao rules, QuestMessages messages) {
    this.context = context;
    this.rules = rules;
    this.runtime = context.stageQuestRuntime();
    this.messages = messages;
  }

  Set<String> takePending(Session session, long characterId) {
    var pending = pendingStateChanges.remove(session);
    if (pending == null || pending.character() != characterId) {
      return Set.of();
    }
    return pending.quests();
  }

  private record PendingStateChanges(long character, Set<String> quests) {}

  void registerStageAvailable(Session session, boolean firstStageLoad) {
    var role = QuestSync.currentCharacter(context, session);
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

      boolean indexed = runtime.hasStageIndex();
      List<String> candidates;
      if (firstStageLoad) {
        if (indexed) {
          candidates = List.of();
        } else {
          candidates = context.quests().allQuestIds();
        }

      } else {
        candidates = context.quests().questsOfStage(stage);
      }

      long start = System.nanoTime();
      int added =
          indexed
              ? runtime.registerStageAvailable(role.id(), candidates, firstStageLoad)
              : runtime.registerAvailable(role.id(), candidates);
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
          context.database(), session.characterId(), owner.accountId(), session.account());
    } catch (Exception failure) {
      log.warn("[quest] Historical receipt rehydration failed; leaving the current record unchanged");
    }
  }

  void drainDeaths(Session clientSession) {
    var combat = clientSession.stageRoom().combat();
    List<String> entries = clientSession.pendingQuestDeaths();
    List<String> summons = combat.pendingSummonedDeaths();
    if (entries.isEmpty() && summons.isEmpty()) return;
    CharacterDao.Character currentCharacter = QuestSync.currentCharacter(context, clientSession);
    String runId = clientSession.dungeonRunId();
    if (currentCharacter == null || clientSession.villageEntry() || runId == null || runId.isBlank()) {
      clientSession.commitQuestDeaths(entries);
      combat.commitSummonedDeaths(summons);
      return;
    }
    Map<String, List<QuestDao.Objective>> lookup = new java.util.LinkedHashMap<>();
    if (!entries.isEmpty()) {
      collectActiveQuests(currentCharacter, clientSession.dungeonDifficulty(), lookup);
    }
    Set<String> members = context.quests().recordDeathBatch(currentCharacter.id(),
        List.copyOf(lookup.keySet()), clientSession.currentStage(), entries, summons, clientSession.dungeonDifficulty());
    // The event loop releases exactly the prefix committed by this transaction, not later arrivals.
    clientSession.commitQuestDeaths(entries);
    combat.commitSummonedDeaths(summons);
    runtime.refresh(currentCharacter.id());
    if (!members.isEmpty()) {
      QuestDao.Snapshot currentSnapshot = context.quests().snapshot(currentCharacter.id());

      for (QuestDao.Active currentActive : currentSnapshot.active()) {
        if (members.contains(currentActive.questId())) {
          publishDeathQuestProgress(clientSession, currentCharacter, currentActive, lookup);
        }
      }

      messages.publishState(clientSession, currentSnapshot);
      log.info(
          "[quest] kills character={} stage={} changed={}",
          new Object[] {currentCharacter.id(), clientSession.currentStage(), members});
    }
    dispatchKillCinematics(clientSession, currentCharacter, lookup.keySet(), entries);
  }

  private void dispatchKillCinematics(
      Session clientSession,
      CharacterDao.Character currentCharacter,
      Set<String> activeQuests,
      List<String> entries) {
    Set<String> killedNpcs = new LinkedHashSet<>(entries);
    for (String questId : activeQuests) {
      for (String npcId : killedNpcs) {
        QuestSync.afterCommit(questId, "kill cinematic cue", () ->
            org.jfzr.world.quest.QuestCinematicDispatcher.shared().dispatchKillNpc(
                context, clientSession, currentCharacter, questId, npcId));
      }
    }
  }

  private void collectActiveQuests(CharacterDao.Character character, int difficulty,
      Map<String, List<QuestDao.Objective>> lookup) {
    for (QuestDao.Active active : context.quests().snapshot(character.id()).active()) {
      if ("ACCEPTED".equals(active.state()) && runtime.allowsDifficulty(active.questId(), difficulty)) {
        lookup.put(active.questId(), active.objectives());
      }
    }
  }

  private void publishDeathQuestProgress(
      Session clientSession,
      CharacterDao.Character currentCharacter,
      QuestDao.Active currentActive,
      Map<String, List<QuestDao.Objective>> lookup) {
    if (currentActive.questId().equals("Ep01Stage02_002")) {
      context.sendPacket(
          clientSession,
          new Packet(
              59898,
              QuestCodec.active(
                  currentCharacter.name(),
                  currentActive,
                  true,
                  messages.frameFor(currentActive, true))));
      if ("COMPLETABLE".equals(currentActive.state())) {
        messages.publishActive(clientSession, currentCharacter.name(), currentActive, true);
      }
    } else if (rules.isPromotion(currentActive.questId())) {
      messages.publishActive(clientSession, currentCharacter.name(), currentActive, true);
    } else {
      List<QuestDao.Objective> objectiveList =
          lookup.getOrDefault(currentActive.questId(), List.of());
      List<QuestDao.Objective> currentEntries =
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
      if (!currentEntries.isEmpty()) {
        context.sendPacket(
            clientSession,
            new Packet(
                59898,
                QuestCodec.genericNpcProgress(
                    currentCharacter.name(), currentActive, currentEntries)));
      }
      if ("COMPLETABLE".equals(currentActive.state())) {
        context.sendPacket(
            clientSession,
            new Packet(
                59898, QuestCodec.genericActive(currentCharacter.name(), currentActive, true)));
      }
    }
  }

  void recordStageEvent(Session clientSession, boolean enabled, boolean allSectorsCleared) {
    long characterId = (long) clientSession.characterId();
    String runId = clientSession.dungeonRunId();
    if (runId == null || runId.isBlank()) {
      log.warn(
          "Skipped quest stage event with blank dungeonRunId: character={} stage={} cleared={}",
          characterId, clientSession.currentStage(), enabled);
      return;
    }
    Set<String> members = new HashSet<>();

    for (QuestDao.Active active : context.quests().snapshot(characterId).active()) {
      if ("COMPLETABLE".equals(active.state())) {
        members.add(active.questId());
      }
    }

    runtime.stageEvent(
        characterId,
        clientSession.currentStage(),
        clientSession.dungeonDifficulty(),
        enabled,
        runId,
        enabled ? clientSession.stageRoom().metrics().questEvidence() : null,
        enabled && allSectorsCleared);
    Set<String> currentMembers = new LinkedHashSet<>();
    PendingStateChanges currentPendingStateChanges =
        this.pendingStateChanges.get(clientSession);
    if (currentPendingStateChanges != null
        && currentPendingStateChanges.character() == characterId) {
      currentMembers.addAll(currentPendingStateChanges.quests());
    }

    for (QuestDao.Active currentActive : context.quests().snapshot(characterId).active()) {
      if ("COMPLETABLE".equals(currentActive.state()) != members.contains(currentActive.questId())
          && !"Ep01Stage02_002".equals(currentActive.questId())
          && !rules.isPromotion(currentActive.questId())) {
        currentMembers.add(currentActive.questId());
      }
    }

    if (!currentMembers.isEmpty()) {
      this.pendingStateChanges.put(
          clientSession,
          new PendingStateChanges(characterId, Set.copyOf(currentMembers)));
    }
    dispatchSectorCinematic(clientSession, enabled);
  }

  void dispatchSectorCinematic(Session clientSession, boolean cleared) {
    if (clientSession == null || clientSession.characterId() <= 0 || clientSession.villageEntry()) {
      return;
    }
    String stage = clientSession.currentStage();
    String sector = clientSession.combatSector();
    if (stage == null || stage.isBlank() || sector == null || sector.isBlank()) {
      return;
    }
    int difficulty = clientSession.dungeonDifficulty();
    var phase = cleared
        ? org.jfzr.world.quest.QuestSceneIndex.When.CLEAR_SECTOR
        : org.jfzr.world.quest.QuestSceneIndex.When.ENTER_SECTOR;
    QuestSync.afterCommit(stage, "sector cinematic cue", () -> {
      CharacterDao.Character role = QuestSync.currentCharacter(context, clientSession);
      if (role == null) {
        return;
      }
      org.jfzr.world.quest.QuestCinematicDispatcher.shared().dispatchSectorEvent(
          context, clientSession, role, phase, stage, sector, difficulty);
    });
  }
}
