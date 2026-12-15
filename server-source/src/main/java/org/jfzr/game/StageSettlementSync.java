// 【模块职责】展示副本结算并处理翻牌及已领取回执。
// 【上游入口与下游输出】GameHandler 调度，StageSettlementDao 登记和领取后发布奖励、背包及角色进度。
// 【线程模型与不变量】按当次 run 与角色读取；未提交的背包或奖励变化不得先发布。
// 【安全修改指南（供人类与轻量 AI 阅读）】验证背包满、同一卡重试与事务回滚，勿用任意奖励填缺项。

package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.EquipmentCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageSettlementCodec;
import org.jfzr.session.Session;
import org.slf4j.LoggerFactory;

public final class StageSettlementSync {
  private final GameContext context;
  private final StageSettlementDao rewards;
  private final FeatureDb inventory;
  private final org.jfzr.balance.RunMetrics.Weights scoreWeights;

  public StageSettlementSync(GameContext inputContext) {
    this.context = inputContext;
    this.scoreWeights =
        inputContext.database().solo().enabled()
            ? org.jfzr.balance.RunMetrics.Weights.load(
                java.nio.file.Path.of(inputContext.config().effectiveResourceRoot()))
            : null;
    this.rewards = new StageSettlementDao(inputContext.database());
    this.inventory = new FeatureDb(inputContext.database());
  }

  public void open(Session clientSession) {
    if (this.scene(clientSession)
        && clientSession.stageRoom().combat().isBossSector(clientSession)
        && clientSession.stageRoom().combat().settlementDone()) {
      if (clientSession.dungeonRunId() == null || clientSession.dungeonRunId().isBlank()) {
        clientSession.dungeonRunId(UUID.randomUUID().toString());
      }

      StageSettlementDao.Run currentRun =
          this.rewards.find((long) clientSession.characterId(), clientSession.dungeonRunId());
      org.jfzr.balance.RunMetrics.Snapshot persisted =
          this.rewards.findPerformance(
              (long) clientSession.characterId(), clientSession.dungeonRunId());
      org.jfzr.balance.RunMetrics.Snapshot metrics = settlementMetrics(clientSession, persisted);

      String rank = displayRank(currentRun, metrics);

      StageSettlementDao.Run preparedRun;
      try {
        preparedRun =
            this.rewards.prepare(
                (long) clientSession.characterId(),
                clientSession.dungeonRunId(),
                clientSession.currentStage(),
                this.context.stageLicenses().difficulty(clientSession.dungeonDifficulty()),
                rank,
                4,
                metrics);
      } catch (IllegalStateException illegalStateException) {
        LoggerFactory.getLogger(StageSettlementSync.class)
            .warn(
                "[settlement] configured rewards unavailable for stage={} difficulty={}: {}",
                new Object[] {
                  clientSession.currentStage(),
                  clientSession.dungeonDifficulty(),
                  illegalStateException.getMessage()
                });
        this.context.sendPacket(
            clientSession, new Packet(3695, RoleListBuilder.wstr("当前副本奖励配置不完整，请联系管理员核对奖励表")));
        return;
      }

      var committed =
          this.rewards.findPerformance(
              (long) clientSession.characterId(), clientSession.dungeonRunId());
      if (committed != null) {
        metrics = committed;
      }

      CharacterDao.Character currentCharacter =
          this.context.characters().findById((long) clientSession.characterId());
      long settlementScore = metrics == null ? 0 : metrics.score();
      List entries = Collections.nCopies(17, 0L);
      if (this.context
          .stageLicenses()
          .recordClear(
              (long) clientSession.characterId(),
              clientSession.dungeonRunId(),
              clientSession.currentStage(),
              preparedRun.difficulty())) {
        StageLicenseSync.publish(this.context, clientSession);
      }
      org.jfzr.feature.DailyMissionSync.stageCleared(
          this.context, clientSession, clientSession.currentStage(), clientSession.dungeonRunId());

      publishClear(clientSession, currentCharacter, preparedRun, metrics, settlementScore, entries, rank);
    }
  }

  private String displayRank(
      StageSettlementDao.Run currentRun, org.jfzr.balance.RunMetrics.Snapshot metrics) {
    if (currentRun != null) {
      return currentRun.rank();
    }
    if (metrics != null) {
      return metrics.nativeRank();
    }
    return this.rewards.defaultRank();
  }

  private org.jfzr.balance.RunMetrics.Snapshot settlementMetrics(
      Session clientSession, org.jfzr.balance.RunMetrics.Snapshot persisted) {
    org.jfzr.balance.RunMetrics.Snapshot metrics;
    if (persisted != null) {
      metrics = persisted;
    } else {
      if (this.scoreWeights == null) {
        metrics = null;
      } else {
        metrics =
            clientSession
                .stageRoom()
                .metrics()
                .snapshot(
                    this.scoreWeights,
                    clientSession.dungeonRunStartedAtMillis() > 0
                        ? Math.max(
                            0L,
                            System.currentTimeMillis() - clientSession.dungeonRunStartedAtMillis())
                        : 0L,
                    org.jfzr.balance.SoloLootPolicy.difficulty(
                        this.context
                            .stageLicenses()
                            .difficulty(clientSession.dungeonDifficulty())));
      }
    }
    return metrics;
  }

  private void publishClear(
      Session clientSession,
      CharacterDao.Character currentCharacter,
      StageSettlementDao.Run localRun,
      org.jfzr.balance.RunMetrics.Snapshot metrics,
      long identifier,
      List entries,
      String text) {
    float amount =
        clientSession.dungeonRunStartedAtMillis() > 0L
            ? Math.max(
                0.0F,
                (float) (System.currentTimeMillis() - clientSession.dungeonRunStartedAtMillis())
                    / 1000.0F)
            : 0.0F;
    this.context.sendPacket(
        clientSession,
        new Packet(
            StageSettlementCodec.CLEAR,
            StageSettlementCodec.clear(
                new StageSettlementCodec.Clear(
                    amount,
                    amount,
                    identifier,
                    0L,
                    (float) identifier,
                    0.0F,
                    metrics == null ? 0L : metrics.kills(),
                    metrics == null ? 0L : metrics.hitsTaken(),
                    metrics == null ? 0L : metrics.deaths(),
                    metrics != null && metrics.kills() > 0 && metrics.hitsTaken() == 0,
                    text,
                    "",
                    currentCharacter.name(),
                    entries,
                    "",
                    0L,
                    false))));
    LoggerFactory.getLogger(StageSettlementSync.class)
        .info(
            "[settlement] prepared character={} run={} stage={} difficulty={} rank={} rewards={}",
            new Object[] {
              currentCharacter.id(),
              localRun.runId(),
              localRun.stageId(),
              localRun.difficulty(),
              text,
              localRun.rewardCount()
            });
  }

  public void claim(Session clientSession, byte[] payload) {
    if (this.scene(clientSession)
        && clientSession.dungeonRunId() != null
        && !clientSession.dungeonRunId().isBlank()) {
      int cardIndex;
      try {
        cardIndex = StageSettlementCodec.readIndex(payload);
      } catch (IllegalArgumentException illegalArgumentException) {
        return;
      }

      StageSettlementDao.Run currentRun =
          this.rewards.find((long) clientSession.characterId(), clientSession.dungeonRunId());
      if (currentRun != null
          && currentRun.stageId().equals(clientSession.currentStage())
          && currentRun
              .difficulty()
              .equals(this.context.stageLicenses().difficulty(clientSession.dungeonDifficulty()))) {
        StageSettlementDao.Claim currentClaim =
            this.rewards.claim(
                (long) clientSession.characterId(), clientSession.dungeonRunId(), cardIndex);
        if (!currentClaim.ok()) {
          if (currentClaim.code().equals("INVENTORY_FULL")) {
            this.context.sendPacket(
                clientSession, new Packet(3695, RoleListBuilder.wstr("背包空间不足，请清理背包后重新选择奖励")));
          }
        } else {
          byte[] receipt =
              this.rewards.receipt(
                  (long) clientSession.characterId(), clientSession.dungeonRunId(), cardIndex);
          if (currentClaim.replay() && receipt != null) {
            this.context.sendPacket(
                clientSession, new Packet(StageSettlementCodec.REWARD, receipt));
            StageServiceNpcSync.publish(this.context, clientSession);
          } else {
            publishFirstClaim(clientSession, currentClaim, cardIndex);
          }
        }
      }
    }
  }

  private void publishFirstClaim(
      Session clientSession, StageSettlementDao.Claim currentClaim, int number) {
    for (FeatureDb.InventoryChange inventoryChange : currentClaim.changes()) {
      this.context.sendPacket(
          clientSession, new Packet(60812, BackpackSender.buildAcquired(inventoryChange)));
    }

    CharacterDao.Character currentCharacter =
        this.context.characters().findById((long) clientSession.characterId());
    if (currentClaim.progression() != null && currentClaim.progression().amount() > 0) {
      ProgressionSync.publish(this.context, clientSession, currentClaim.progression());
    }

    if (currentClaim.goldAfter() != currentClaim.goldBefore()) {
      this.context.sendRaw(
          clientSession,
          new Packet(
              9317,
              ProgressionSync.playerInfo(
                  currentCharacter.name(),
                  3,
                  currentClaim.goldAfter(),
                  currentClaim.goldBefore(),
                  1)));
    }

    ArrayList entries = new ArrayList();

    for (StageSettlementDao.Reward currentReward :
        currentClaim.run().cards().get(number).rewards()) {
      entries.add(encodeCommittedReward(clientSession, currentReward));
    }

    byte[] rewardReceipt =
        StageSettlementCodec.reward(
            new StageSettlementCodec.Reward(
                currentCharacter.name(), entries, currentCharacter.name(), number));
    rewardReceipt =
        this.rewards.saveReceipt(
            (long) clientSession.characterId(), clientSession.dungeonRunId(), number, rewardReceipt);
    this.context.sendPacket(clientSession, new Packet(StageSettlementCodec.REWARD, rewardReceipt));
    StageServiceNpcSync.publish(this.context, clientSession);
  }

  private StageSettlementCodec.RewardItem encodeCommittedReward(
      Session clientSession, StageSettlementDao.Reward currentReward) {
    if (currentReward.kind().equals("NONE")) {
      return new StageSettlementCodec.RewardItem(
          currentReward.rewardType(), EquipmentCodec.encodeItem(null));
    }
    boolean goldReward = currentReward.kind().equals("GOLD");
    String rewardItemId = goldReward ? "Gold" : currentReward.itemId();
    long inventoryId = currentReward.inventoryId() == null ? 0L : currentReward.inventoryId();
    TreeMap sortedLookup = new TreeMap();
    currentReward
        .statuses()
        .forEach((statusKey, doubleValue) -> sortedLookup.put(statusKey, doubleValue.floatValue()));
    float rewardDurability = 0.0F;
    String rewardGrade = goldReward ? "LOW" : currentReward.grade();
    if (!goldReward) {
      FeatureDb.InvRow invRow =
          this.inventory.inventory((long) clientSession.characterId()).stream()
              .filter(row -> row.id() == inventoryId)
              .findFirst()
              .orElse(null);
      EquipmentDao.InventoryMetadata inventoryMetadata =
          invRow == null
              ? null
              : this.context
                  .equipment()
                  .inventoryMetadata(
                      (long) clientSession.characterId(),
                      inventoryId,
                      invRow.tab(),
                      ItemHash.of(rewardItemId));
      if (inventoryMetadata != null) {
        if (inventoryMetadata.status() != null) {
          sortedLookup.putAll(inventoryMetadata.status());
        }

        if (inventoryMetadata.durability() != null) {
          rewardDurability = inventoryMetadata.durability();
        }

        rewardGrade = inventoryMetadata.grade();
      } else {
        try (Connection connection = this.context.database().open();
            PreparedStatement findItemInfo =
                connection.prepareStatement(
                    "SELECT EquipInfo_MaxDurability FROM ItemInfo WHERE row_id=?"); ) {
          findItemInfo.setLong(1, currentReward.itemRowId());

          try (ResultSet rows = findItemInfo.executeQuery()) {
            rewardDurability = rows.next() ? rows.getFloat(1) : rewardDurability;
          }
        } catch (SQLException sqlFailure) {
          throw new IllegalStateException("Read committed reward definition failed", sqlFailure);
        }
      }
    }

    EquipmentCodec.Weapon weapon =
        new EquipmentCodec.Weapon(
            ItemHash.of(rewardItemId),
            inventoryId,
            goldReward ? 1 : currentReward.count(),
            rewardGrade,
            rewardDurability,
            sortedLookup);
    return new StageSettlementCodec.RewardItem(
        currentReward.rewardType(),
        StageSettlementCodec.item(weapon, goldReward ? currentReward.gold() : 0L));
  }

  private boolean scene(Session clientSession) {
    return clientSession.characterId() > 0
        && !clientSession.villageEntry()
        && clientSession.currentStage() != null
        && !clientSession.currentStage().isBlank()
        && this.context.characters().findById((long) clientSession.characterId()) != null;
  }
}
