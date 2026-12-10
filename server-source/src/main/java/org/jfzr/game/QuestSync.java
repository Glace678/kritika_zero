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
  private final Map<Session, QuestSync.PendingStateChanges> pendingStateChanges = Collections.synchronizedMap(new WeakHashMap<>());

  public QuestSync(GameContext var1) {
    this.context = var1;
    this.rules = new QuestRulesDao(var1.database());
    this.runtime = var1.stageQuestRuntime();
  }

  public void registerStageAvailable(Session session, boolean firstStageLoad) {
    var role = this.character(session);
    if (role == null) return;
    try {
      String stage = session.currentStage();
      if (!firstStageLoad && (stage == null || stage.isBlank())) return;
      boolean indexed = this.runtime.hasStageIndex();
      List<String> candidates = firstStageLoad
          ? (indexed ? List.of() : this.context.quests().allQuestIds())
          : this.context.quests().questsOfStage(stage);
      long start = System.nanoTime();
      int added = indexed ? this.runtime.registerStageAvailable(role.id(), candidates, firstStageLoad)
          : this.runtime.registerAvailable(role.id(), candidates);
      if (org.jfzr.net.WireDiagnostics.metrics()) {
        log.info("[phase4] quest availability indexed={} first={} inserted={} ns={}",
            indexed, firstStageLoad, added, System.nanoTime() - start);
      }
    } catch (RuntimeException failure) {
      log.warn("[quest] Stage availability update failed: {}", failure.getMessage());
    }
  }

  public static void beforeActor(GameContext var0, Session var1) {
    if (var1.characterId() > 0) {
      QuestDao.Snapshot var2 = var0.quests().snapshot((long)var1.characterId());
      String var3 = var2.completed().stream().anyMatch(var1x -> var1x.questId().equals(var2.mainQuestId())) ? var2.mainQuestId() : "";
      var0.sendRaw(var1, new Packet(38903, RoleListBuilder.wstr(var3)));
      var0.sendRaw(var1, new Packet(5389, QuestCodec.completed(var2.completed())));
    }
  }

  public void accept(Session var1, byte[] var2) {
    CharacterDao.Character var3 = this.character(var1);
    if (var3 != null) {
      String var4;
      try {
        var4 = this.requestId(var2);
      } catch (RuntimeException var12) {
        log.warn("[quest] Invalid accept: {}", var12.getMessage());
        return;
      }

      QuestDao.Def var5 = this.context.quests().definition(var4);
      if (var5 != null && this.npcPresent(var1, var5.acceptNpc(), var4)) {
        try {
          QuestRuntimeDao.Outcome var6 = this.runtime.accept(var3.id(), var4);
          if (!var6.ok()) {
            this.acceptFailure(var1, var4, acceptFailureText(var6.code()));
            this.restore(var1);
            log.warn(
              "[quest] Accept rejected character={} player={} level={} class={} quest={} state={} code={}",
              new Object[]{
                var3.id(),
                var3.name(),
                var3.level(),
                this.context.classCodeOf(var3.classId()),
                var4,
                this.context.quests().stateOf(var3.id(), var4),
                var6.code()
              }
            );
            return;
          }

          this.publishReward(var1, var6);
          this.runtime.refresh(var3.id());
          QuestDao.Snapshot var7 = this.context.quests().snapshot(var3.id());
          boolean var8 = this.isPromotion(var4);
          boolean var9 = !var8 && !"Ep01Stage02_002".equals(var4);
          if (!var8 && !var9) {
            this.publishMainAndStates(var1, var7);
          }

          for (QuestDao.Active var11 : var7.active()) {
            if (var11.questId().equals(var4)) {
              if (var8) {
                if (var6.changed()) {
                  this.publishPromotionAccepted(var1, var3.name(), var11);
                }
              } else if (var9) {
                if (var6.changed()) {
                  this.publishOrdinaryActive(var1, var3.name(), var11);
                }
              } else {
                if (var6.changed() && "COMPLETABLE".equals(var11.state())) {
                  this.publishActive(var1, var3.name(), new QuestDao.Active(var4, "ACCEPTED", var11.objectives(), var11.stages()), true);
                }

                this.publishActive(var1, var3.name(), var11, true);
                if (var6.changed()) {
                  this.publishActive(var1, var3.name(), var11, false);
                }

                this.sendAcceptanceMarks(var1, var3.name(), var4);
              }
            }
          }

          if (var8 || var9) {
            this.publishMainAndStates(var1, var7);
          }

          this.publishLists(var1, var7);
          log.info("[quest] accept character={} quest={} changed={}", new Object[]{var3.id(), var4, var6.changed()});
        } catch (RuntimeException var13) {
          this.acceptFailure(
            var1,
            var4,
            "\u4efb\u52a1\u63a5\u53d6\u914d\u7f6e\u5904\u7406\u5931\u8d25\uff0c\u8bf7\u8054\u7cfb\u7ba1\u7406\u5458\u6838\u5bf9\u4efb\u52a1\u5956\u52b1"
          );
          log.error("[quest] Accept failed quest={}", var4, var13);
        }
      } else {
        this.acceptFailure(
          var1, var4, var5 == null ? "\u4efb\u52a1\u914d\u7f6e\u4e0d\u5b58\u5728" : "\u8bf7\u5728\u4efb\u52a1\u53d1\u5e03\u8005\u5904\u63a5\u53d6"
        );
        log.warn("[quest] Accept NPC mismatch quest={}", var4);
      }
    }
  }

  private void acceptFailure(Session var1, String var2, String var3) {
    this.context.sendPacket(var1, new Packet(3695, RoleListBuilder.wstr(var3 + "\uff08" + var2 + "\uff09")));
  }

  private static String acceptFailureText(String var0) {
    String[] var1 = var0.split("\\|", -1);
    String var2 = var1.length > 1 ? var1[1] : "";
    String var3 = var1[0];

    return switch (var3) {
      case "QUEST_LIMIT" -> "\u5df2\u63a5\u4efb\u52a1\u6570\u91cf\u8fbe\u5230\u4e0a\u9650";
      case "INVENTORY_FULL" -> "\u63a5\u53d6\u5956\u52b1\u6240\u9700\u80cc\u5305\u7a7a\u95f4\u4e0d\u8db3";
      case "ACCEPT_LEVEL_REQUIRED" -> "\u5f53\u524d\u89d2\u8272\u7b49\u7ea7\u4e3a"
      + var2
      + "\uff0c\u4efb\u52a1\u8981\u6c42\u7b49\u7ea7\u8303\u56f4"
      + (var1.length > 2 ? var1[2] : "");
      case "CLASS_REQUIRED" -> "\u5f53\u524d\u804c\u4e1a\u4e0d\u7b26\u5408\u8be5\u4efb\u52a1\u6761\u4ef6\uff1a" + var2;
      case "PRECEDING_QUEST_REQUIRED", "PRECEDING_QUEST_OR_REQUIRED" -> "\u5c1a\u672a\u5b8c\u6210\u524d\u7f6e\u4efb\u52a1\uff1a" + var2;
      case "QUEST_ALREADY_COMPLETED", "QUEST_CYCLE_COMPLETED" -> "\u8be5\u4efb\u52a1\u5df2\u5b8c\u6210\uff0c\u4e0d\u80fd\u91cd\u590d\u63a5\u53d6";
      case "EXCLUSIVE_QUEST_COMPLETED", "EXCLUSIVE_QUEST_ACTIVE" -> "\u4e0e\u5f53\u524d\u4efb\u52a1\u4e92\u65a5\uff1a" + var2;
      case "ACCEPT_ITEM_REQUIRED" -> "\u63a5\u53d6\u6240\u9700\u7269\u54c1\u4e0d\u8db3\uff1a" + var2;
      case "ACCEPT_LICENSE_REQUIRED" -> "\u5c1a\u672a\u53d6\u5f97\u4efb\u52a1\u6240\u9700\u526f\u672c\u8bb8\u53ef\uff1a" + var2;
      case "ACCEPT_CONDITION_UNSUPPORTED" -> "\u8be5\u4efb\u52a1\u63a5\u53d6\u6761\u4ef6\u5c1a\u672a\u5b9e\u73b0\uff1a" + var2;
      case "QUEST_STATE_INVALID" -> "\u5f53\u524d\u4efb\u52a1\u72b6\u6001\u65e0\u6cd5\u63a5\u53d6\uff1a" + var2;
      default -> "\u4efb\u52a1\u63a5\u53d6\u5931\u8d25\uff1a" + var0;
    };
  }

  public void restore(Session var1) {
    CharacterDao.Character var2 = this.character(var1);
    if (var2 != null) {
      HashSet var3 = new HashSet<>(this.runtime.refresh(var2.id()));
      QuestSync.PendingStateChanges var4 = this.pendingStateChanges.remove(var1);
      if (var4 != null && var4.character() == var2.id()) {
        var3.addAll(var4.quests());
      }

      QuestDao.Snapshot var5 = this.context.quests().snapshot(var2.id());
      this.publishMainAndStates(var1, var5);
      boolean var6 = false;

      for (QuestDao.Active var8 : var5.active()) {
        if (this.rules.find(var8.questId()) != null) {
          if (this.isPromotion(var8.questId())) {
            this.publishPromotionAccepted(var1, var2.name(), var8);
          } else if (!"Ep01Stage02_002".equals(var8.questId())) {
            if (var3.contains(var8.questId()) && "COMPLETABLE".equals(var8.state())) {
              this.context.sendPacket(var1, new Packet(59898, QuestCodec.genericActive(var2.name(), var8, true)));
            } else if (var3.contains(var8.questId()) && "ACCEPTED".equals(var8.state())) {
              var6 = true;
            }
          } else {
            this.publishActive(var1, var2.name(), var8, true);
          }
        }
      }

      if (var6) {
        this.context.sendPacket(var1, new Packet(2862, QuestCodec.loginAccepted(var1.account(), var2.name(), var5)));
      }

      this.publishLists(var1, var5);
      QuestAuxiliarySync.publish(this.context, var1);
    }
  }

  public void updateNotice(Session var1, byte[] var2) {
    CharacterDao.Character var3 = this.character(var1);
    if (var3 != null) {
      try {
        QuestCodec.NoticeChange var4 = QuestCodec.readNoticeChange(var2);
        List var5 = this.context.quests().snapshot(var3.id()).notices();
        ArrayList<String> var6 = new ArrayList<>(var5);
        var6.removeAll(var4.deleted());

        for (String var8 : var4.added()) {
          if (!var6.contains(var8)) {
            var6.add(var8);
          }
        }

        var6.removeIf(var1x -> {
          QuestDao.Def var2x = this.context.quests().definition(var1x);
          return var2x != null && "MAIN".equals(var2x.category());
        });
        this.context.quests().replaceNoticeList(var3.id(), var6);
        if (!var5.equals(var6)) {
          this.context.sendPacket(var1, new Packet(15742, QuestCodec.notice(var6)));
        }
      } catch (IllegalArgumentException var9) {
        log.warn("[quest] Notice change rejected: {}", var9.getMessage());
      }
    }
  }

  public void drainDeaths(Session var1) {
    List var2 = var1.takeQuestDeaths();
    CharacterDao.Character var3 = this.character(var1);
    if (var3 != null && !var2.isEmpty() && !var1.villageEntry()) {
      LinkedHashSet var4 = new LinkedHashSet();
      HashMap var5 = new HashMap();

      for (QuestDao.Active var7 : this.context.quests().snapshot(var3.id()).active()) {
        if ("ACCEPTED".equals(var7.state()) && this.runtime.allowsDifficulty(var7.questId(), var1.dungeonDifficulty())) {
          var5.put(var7.questId(), var7.objectives());
          this.context.quests().initializeObjectives(var3.id(), var7.questId());

          for (String var9 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var2)) {
            if (this.context.quests().recordKill(var3.id(), var7.questId(), var1.currentStage(), var9)) {
              var4.add(var7.questId());
            }
          }
        }
      }

      this.runtime.refresh(var3.id());
      if (!var4.isEmpty()) {
        QuestDao.Snapshot var11 = this.context.quests().snapshot(var3.id());

        for (QuestDao.Active var13 : var11.active()) {
          if (var4.contains(var13.questId())) {
            if (var13.questId().equals("Ep01Stage02_002")) {
              this.context.sendPacket(var1, new Packet(59898, QuestCodec.active(var3.name(), var13, true, this.frameFor(var13, true))));
              if ("COMPLETABLE".equals(var13.state())) {
                this.publishActive(var1, var3.name(), var13, true);
              }
            } else if (this.isPromotion(var13.questId())) {
              this.publishActive(var1, var3.name(), var13, true);
            } else {
              List<QuestDao.Objective> var14 = (List<QuestDao.Objective>)var5.get(var13.questId());
              List var10 = var13.objectives()
                .stream()
                .filter(
                  var1x -> var14.stream()
                      .noneMatch(var1xx -> var1xx.type().equals(var1x.type()) && var1xx.key().equals(var1x.key()) && var1xx.remaining() == var1x.remaining())
                )
                .toList();
              this.context.sendPacket(var1, new Packet(59898, QuestCodec.genericNpcProgress(var3.name(), var13, var10)));
              if ("COMPLETABLE".equals(var13.state())) {
                this.context.sendPacket(var1, new Packet(59898, QuestCodec.genericActive(var3.name(), var13, true)));
              }
            }
          }
        }

        this.publishState(var1, var11);
        log.info("[quest] kills character={} stage={} changed={}", new Object[]{var3.id(), var1.currentStage(), var4});
      }
    }
  }

  public void complete(Session var1, byte[] var2) {
    CharacterDao.Character var3 = this.character(var1);
    if (var3 != null) {
      QuestCodec.CompletionRequest var4;
      try {
        var4 = QuestCodec.readCompletion(var2);
      } catch (RuntimeException var9) {
        log.warn("[quest] Invalid submission: {}", var9.getMessage());
        return;
      }

      String var5 = var4.questId();
      QuestDao.Def var6 = this.context.quests().definition(var5);
      if (var6 == null) {
        this.completionFailure(var1, var5, 3);
      } else if (!this.npcPresent(var1, var6.completeNpc(), var5)) {
        this.completionFailure(var1, var5, 20);
        log.warn("[quest] Submission requires NPC {}", var6.completeNpc());
      } else if (var4.direct()) {
        this.completionFailure(var1, var5, 18);
      } else {
        QuestRuntimeDao.Outcome var7;
        try {
          var7 = this.runtime.complete(var3.id(), var5, var4.selectedItem(), false);
        } catch (RuntimeException ex) {
          this.completionFailure(var1, var5, 3);
          log.error("[quest] Submission failed quest={}", var5, ex);
          return;
        }
        if (!var7.ok()) {
          this.completionFailure(var1, var5, var7.code().equals("INVENTORY_FULL") ? 17 : (var7.code().equals("INVALID_SELECTION") ? 5 : 3));
          this.restore(var1);
          log.warn("[quest] Submission rejected quest={} code={}", var5, var7.code());
          return;
        }

        this.deliverCompletion(var1, var5, var7, false);
        log.info("[quest] submitted character={} quest={}", var3.id(), var5);
      }
    }
  }

  public void completeBatch(Session var1, byte[] var2) {
    CharacterDao.Character var3 = this.character(var1);
    if (var3 != null) {
      String var4;
      try {
        var4 = this.requestId(var2);
      } catch (RuntimeException var9) {
        this.context.sendPacket(var1, new Packet(2179, QuestCodec.batchResult("", 2)));
        return;
      }

      if (!var1.villageEntry()) {
        this.context.sendPacket(var1, new Packet(2179, QuestCodec.batchResult(var4, 8)));
      } else if (this.context.quests().completedHistory(var3.id()).contains(var4)) {
        this.restore(var1);
        this.context.sendPacket(var1, new Packet(2179, QuestCodec.batchResult(var4, 1)));
      } else {
        QuestRuntimeDao.Outcome var5;
        try {
          var5 = this.runtime.complete(var3.id(), var4, "", true);
        } catch (RuntimeException ex) {
          this.context.sendPacket(var1, new Packet(2179, QuestCodec.batchResult(var4, 7)));
          log.error("[quest] Batch failed quest={}", var4, ex);
          return;
        }
        if (!var5.ok()) {
          CharacterPromotionDao var6 = new CharacterPromotionDao(this.context.database());
          boolean var7 = var5.code().equals("INELIGIBLE") && var6.blocksMain(var3.id(), var4);
          int var8 = !var7 && !var5.code().equals("LEVEL_REQUIRED") ? (var5.code().equals("INELIGIBLE") ? 6 : 7) : 5;
          this.context.sendPacket(var1, new Packet(2179, QuestCodec.batchResult(var4, var8)));
          if (var7) {
            this.context.sendPacket(var1, new Packet(3695, RoleListBuilder.wstr(var6.requiredMessage())));
          }

          log.warn("[quest] Batch rejected quest={} code={} promotionRequired={}", new Object[]{var4, var5.code(), var7});
          return;
        }

        this.deliverCompletion(var1, var4, var5, true);
        log.info("[quest] Batch completed character={} quest={}", var3.id(), var4);
      }
    }
  }

  // A committed reward must not turn into a rejection if one downstream notification fails.
  private void deliverCompletion(Session session, String quest, QuestRuntimeDao.Outcome outcome, boolean batch) {
    afterCommit(quest, "reward", () -> this.publishReward(session, outcome));
    afterCommit(quest, "successors", () -> this.refreshSuccessors(session, quest));
    afterCommit(quest, "completion", () -> this.publishCompletion(session, quest, batch));
    afterCommit(quest, "snapshot", () -> this.restore(session));
    if (batch) afterCommit(quest, "receipt", () ->
        this.context.sendPacket(session, new Packet(2179, QuestCodec.batchResult(quest, 1))));
  }

  static void afterCommit(String quest, String step, Runnable delivery) {
    try {
      delivery.run();
    } catch (RuntimeException ex) {
      log.warn("[quest] {} not delivered for committed quest {}; reconnect will restore persisted state", step, quest, ex);
    }
  }

  public void giveUp(Session var1, byte[] var2) {
    CharacterDao.Character var3 = this.character(var1);
    if (var3 != null) {
      String var4;
      try {
        var4 = this.requestId(var2);
      } catch (RuntimeException var6) {
        log.warn("[quest] Invalid give-up", var6);
        return;
      }

      if (this.runtime.giveUp(var3.id(), var4)) {
        this.context.sendPacket(var1, new Packet(59898, QuestCodec.removed(var3.name(), var4, false, Instant.EPOCH)));
        this.restore(var1);
      }
    }
  }

  public void completedList(Session var1) {
    CharacterDao.Character var2 = this.character(var1);
    if (var2 != null) {
      this.context.sendPacket(var1, new Packet(5389, QuestCodec.completed(this.context.quests().snapshot(var2.id()).completed())));
    }
  }

  public void completedForNpc(Session var1, byte[] var2) {
    CharacterDao.Character var3 = this.character(var1);
    if (var3 != null) {
      try {
        NpcQuestHistoryCodec.Request var4 = NpcQuestHistoryCodec.read(var2);
        if (!var1.hasQuestNpc(var4.npcId())) {
          log.warn("[quest] NPC history requires a registered actor npc={}", var4.npcId());
          return;
        }

        List<QuestDao.Completed> var5 = this.context.quests().snapshot(var3.id()).completed();
        this.context.sendPacket(var1, new Packet(3104, NpcQuestHistoryCodec.reply(var4, var5)));
        log.info(
          "[quest] NPC history character={} npc={} requested={} completed={}",
          new Object[]{
            var3.id(), var4.npcId(), var4.hashes().size(), var5.stream().filter(var1x -> var4.hashes().contains(ItemHash.of(var1x.questId()))).count()
          }
        );
      } catch (RuntimeException var6) {
        log.warn("[quest] NPC history rejected: {}", var6.getMessage());
      }
    }
  }

  public void stageEvent(Session var1, boolean var2) {
    if (var1.characterId() > 0 && !var1.villageEntry()) {
      this.recordStageEvent(var1, var2);
      this.restore(var1);
    }
  }

  public void recordEntry(Session var1) {
    if (var1.characterId() > 0 && !var1.villageEntry()) {
      this.recordStageEvent(var1, false);
    }
  }

  private void recordStageEvent(Session var1, boolean var2) {
    long var3 = (long)var1.characterId();
    HashSet var5 = new HashSet();

    for (QuestDao.Active var7 : this.context.quests().snapshot(var3).active()) {
      if ("COMPLETABLE".equals(var7.state())) {
        var5.add(var7.questId());
      }
    }

    this.runtime.stageEvent(var3, var1.currentStage(), var1.dungeonDifficulty(), var2,
      var1.dungeonRunId(),var2?var1.stageRoom().metrics().questEvidence():null);
    LinkedHashSet var10 = new LinkedHashSet();
    QuestSync.PendingStateChanges var11 = this.pendingStateChanges.get(var1);
    if (var11 != null && var11.character() == var3) {
      var10.addAll(var11.quests());
    }

    for (QuestDao.Active var9 : this.context.quests().snapshot(var3).active()) {
      if ("COMPLETABLE".equals(var9.state()) != var5.contains(var9.questId()) && !"Ep01Stage02_002".equals(var9.questId()) && !this.isPromotion(var9.questId())
        )
       {
        var10.add(var9.questId());
      }
    }

    if (!var10.isEmpty()) {
      this.pendingStateChanges.put(var1, new QuestSync.PendingStateChanges(var3, Set.copyOf(var10)));
    }
  }

  private void refreshSuccessors(Session var1, String var2) {
    CharacterDao.Character var3 = this.character(var1);
    if (var3 != null) {
      ArrayList var4 = new ArrayList<>(this.context.quests().questsPrecedingOf(var2));
      var4.addAll(this.rules.ids());
      this.runtime.registerAvailable(var3.id(), var4);
      StageLicenseSync.publish(this.context, var1);
    }
  }

  private void publishCompletion(Session var1, String var2, boolean var3) {
    CharacterDao.Character var4 = this.character(var1);
    QuestDao.Snapshot var5 = this.context.quests().snapshot(var4.id());
    this.publishMainAndStates(var1, var5);
    if (var3) {
      QuestDao.Active var6 = new QuestDao.Active(var2, "ACCEPTED", List.of());
      this.context.sendPacket(var1, new Packet(59898, QuestCodec.genericActive(var4.name(), var6, true)));
    }

    this.context.sendPacket(var1, new Packet(59898, QuestCodec.removed(var4.name(), var2, true, Instant.now())));
  }

  private void publishReward(Session var1, QuestRuntimeDao.Outcome var2) {
    ClassPromotionSync.publish(this.context, var1, var2.promotion());

    for (RewardInventory.Removed var4 : var2.removed()) {
      byte[] var5 = var4.after() == null
        ? BackpackSender.buildDelete(var4.before(), var4.before().count())
        : BackpackSender.buildDefinition(var4.after(), var4.after().count());
      this.context.sendPacket(var1, new Packet(60812, var5));
    }

    for (FeatureDb.InventoryChange var8 : var2.items()) {
      this.context.sendPacket(var1, new Packet(60812, BackpackSender.buildAcquired(var8)));
    }

    if (var2.progression() != null) {
      CharacterProgressionDao.Change var7 = var2.progression();
      if (var2.promotion() != null) {
        CharacterProgressionDao.State var9 = this.context.progression().state((long)var1.characterId());
        var7 = new CharacterProgressionDao.Change(var7.applied(), var7.before(), var9, var7.amount());
      }

      ProgressionSync.publish(this.context, var1, var7);
    }

    if (var2.gold() != var2.oldGold()) {
      this.context.sendRaw(var1, new Packet(9317, ProgressionSync.playerInfo(this.character(var1).name(), 3, var2.gold(), var2.oldGold(), 8)));
    }

    QuestAuxiliarySync.publish(this.context, var1);
  }

  private void completionFailure(Session var1, String var2, int var3) {
    this.context.sendPacket(var1, new Packet(46427, QuestCodec.completionResult(var2, var3)));
  }

  private boolean npcPresent(Session var1, String var2, String var3) {
    return var2 == null || var2.isBlank() || var1.hasQuestNpc(var2);
  }

  private boolean isPromotion(String var1) {
    QuestRulesDao.Rule var2 = this.rules.find(var1);
    return var2 != null && !var2.reward("COMPLETE").value("ChangeClass").isBlank();
  }

  private void publishPromotionAccepted(Session var1, String var2, QuestDao.Active var3) {
    QuestDao.Active var4 = new QuestDao.Active(var3.questId(), "ACCEPTED", var3.objectives(), var3.stages());
    this.context.sendPacket(var1, new Packet(59898, QuestCodec.genericActive(var2, var4, false)));
    if ("COMPLETABLE".equals(var3.state())) {
      this.context.sendPacket(var1, new Packet(59898, QuestCodec.genericActive(var2, var3, true)));
    }
  }

  private void publishOrdinaryActive(Session var1, String var2, QuestDao.Active var3) {
    QuestDao.Active var4 = new QuestDao.Active(var3.questId(), "ACCEPTED", var3.objectives(), var3.stages());
    this.context.sendPacket(var1, new Packet(59898, QuestCodec.genericActive(var2, var4, false)));
    if ("COMPLETABLE".equals(var3.state())) {
      this.context.sendPacket(var1, new Packet(59898, QuestCodec.genericActive(var2, var3, true)));
    }
  }

  private void publishActive(Session var1, String var2, QuestDao.Active var3, boolean var4) {
    int var5 = this.frameFor(var3, false);
    this.context.sendPacket(var1, new Packet(59898, var4 ? QuestCodec.activeSnapshot(var2, var3, var5) : QuestCodec.active(var2, var3, false, var5)));
  }

  private int frameFor(QuestDao.Active var1, boolean var2) {
    String var3 = var2 ? "progress" : ("COMPLETABLE".equals(var1.state()) ? "ready" : "accept");
    QuestDao.Segment var4 = this.context.quests().frameSegment(var1.questId(), var3);
    if (var4 == null) {
      return var2 ? 481 : ("COMPLETABLE".equals(var1.state()) ? 483 : 385);
    } else if (var4.lo() != var4.hi()) {
      throw new IllegalStateException("Invalid quest template: " + var3);
    } else {
      return var4.lo();
    }
  }

  private void publishState(Session var1, QuestDao.Snapshot var2) {
    this.publishMainAndStates(var1, var2);
    this.publishLists(var1, var2);
  }

  private void publishMainAndStates(Session var1, QuestDao.Snapshot var2) {
    if (!var2.mainQuestId().isBlank()) {
      this.context.sendPacket(var1, new Packet(38903, RoleListBuilder.wstr(var2.mainQuestId())));
    }

    this.context.sendPacket(var1, new Packet(4227, QuestCodec.states(var2.states())));
  }

  private void publishLists(Session var1, QuestDao.Snapshot var2) {
    this.context.sendPacket(var1, new Packet(15742, QuestCodec.notice(var2.notices())));
    this.context.sendPacket(var1, new Packet(5389, QuestCodec.completed(var2.completed())));
    QuestSceneSync.publish(this.context, var1);
  }

  private void sendAcceptanceMarks(Session var1, String var2, String var3) {
    QuestDao.Segment var4 = this.context.quests().frameSegment(var3, "marks");
    if (var4 != null) {
      for (int var5 = var4.lo(); var5 <= var4.hi(); var5++) {
        GameBatch.Frame var6 = new ServerFrameCatalog(this.context).frame(var1, var5);
        if (var6 != null && var6.opcode() != 54262) {
          this.context.sendPacket(var1, new Packet(var6.opcode(), var6.body()));
        }
      }
    }
  }

  private CharacterDao.Character character(Session var1) {
    return var1.characterId() > 0 ? this.context.characters().findById((long)var1.characterId()) : null;
  }

  private String requestId(byte[] var1) {
    String var2 = QuestCodec.readString(new PacketReader(var1));
    if (this.rules.find(var2) == null) {
      throw new IllegalArgumentException("Unknown quest " + var2);
    } else {
      return var2;
    }
  }

  private static record PendingStateChanges(long character, Set<String> quests) {
  }
}
