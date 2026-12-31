// 【模块职责】展示副本结算并处理翻牌及已领取回执。
// 【上游入口与下游输出】GameHandler 调度，StageSettlementDao 登记和领取后发布奖励、背包及角色进度。
// 【线程模型与不变量】按当次 run 与角色读取；未提交的背包或奖励变化不得先发布。
// 【安全修改指南（供人类与轻量 AI 阅读）】验证背包满、同一卡重试与事务回滚，勿用任意奖励填缺项。

package org.jfzr.game;

import io.netty.channel.Channel;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.DailyMissionSync;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.EquipmentCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StageSettlementCodec;
import org.jfzr.session.Session;
import org.jfzr.session.StageRoom;
import org.slf4j.LoggerFactory;

public final class StageSettlementSync {
  private static final long[] OPEN_RETRY_DELAYS_MS = {250L, 500L, 1000L};
  private static final int MAX_OPEN_RETRIES = OPEN_RETRY_DELAYS_MS.length;

  private final GameContext context;
  private final StageSettlementDao rewards;
  private final org.jfzr.balance.RunMetrics.Weights scoreWeights;

  public StageSettlementSync(GameContext inputContext) {
    this.context = inputContext;
    this.scoreWeights =
        inputContext.database().solo().enabled()
            ? org.jfzr.balance.RunMetrics.Weights.load(
                java.nio.file.Path.of(inputContext.config().effectiveResourceRoot()))
            : null;
    this.rewards = new StageSettlementDao(inputContext.database());
  }

  public void open(Session session) {
    openInternal(session, 0);
  }

  private void openInternal(Session session, int attempt) {
    if (!scene(session) || !session.stageRoom().combat().isBossSector(session)
        || !session.stageRoom().combat().settlementDone()) {
      return;
    }
    String runId = session.dungeonRunId();
    if (runId == null || runId.isBlank()) {
      LoggerFactory.getLogger(StageSettlementSync.class).warn(
          "[settlement] open rejected due to missing dungeonRunId character={} stage={} sector={}",
          session.characterId(), session.currentStage(), session.combatSector());
      return;
    }
    long role = session.characterId();
    var prior = rewards.find(role, runId);
    var metrics = settlementMetrics(session, rewards.findPerformance(role, runId));
    String rank = displayRank(prior, metrics);
    StageSettlementDao.PreparedOpen opened =
        prepareAtomicOpen(session, role, runId, rank, metrics, attempt);
    if (opened == null) {
      return;
    }
    var committed = rewards.findPerformance(role, runId);
    if (committed != null) {
      metrics = committed;
    }
    var character = context.characters().findById(role);
    if (opened.licenseRecorded()) {
      StageLicenseSync.publish(context, session);
    }
    long score = metrics == null ? 0 : metrics.score();
    publishClear(session, character, opened.run(), metrics, score, Collections.nCopies(17, 0L), rank);
  }

  private StageSettlementDao.PreparedOpen prepareAtomicOpen(Session session, long role,
      String runId, String rank, org.jfzr.balance.RunMetrics.Snapshot metrics, int attempt) {
    try {
      String difficulty = context.stageLicenses().difficulty(session.dungeonDifficulty());
      return rewards.prepareOpen(role, runId, session.currentStage(), difficulty, rank, 4, metrics,
          DailyMissionSync.forStageSettlement(context));
    } catch (StageSettlementDao.RewardConfigurationException missingConfiguration) {
      LoggerFactory.getLogger(StageSettlementSync.class).warn(
          "[settlement] configured rewards unavailable for stage={} difficulty={}: {}",
          session.currentStage(), session.dungeonDifficulty(), missingConfiguration.getMessage());
      context.sendPacket(session, new Packet(3695, RoleListBuilder.wstr("当前副本奖励配置不完整，请联系管理员核对奖励表")));
      return null;
    } catch (RuntimeException failure) {
      LoggerFactory.getLogger(StageSettlementSync.class).warn(
          "[settlement] atomic open failed character={} run={} stage={} difficulty={} attempt={}: {}",
          role, runId, session.currentStage(), session.dungeonDifficulty(), attempt,
          failure.getMessage(), failure);
      recoverTransientOpenFailure(session, role, runId, attempt);
      return null;
    }
  }

  private void recoverTransientOpenFailure(Session session, long role, String runId, int attempt) {
    StageRoom room = session.stageRoom();
    StageCombatState combat = room.combat();
    long retryEpoch = combat.settlementEpoch();
    Channel channel = session.channel();
    if (channel == null) {
      combat.retrySettlement(retryEpoch);
      return;
    }
    room.runOnOwner(() -> combat.retrySettlement(retryEpoch));
    if (attempt >= MAX_OPEN_RETRIES) {
      LoggerFactory.getLogger(StageSettlementSync.class).warn(
          "[settlement] retry budget exhausted character={} run={} stage={} retries={}; settlement remains pending",
          role, runId, session.currentStage(), attempt);
      return;
    }
    if (!channel.isActive() || session.shutdownRequested()) {
      return;
    }
    String stageId = session.currentStage();
    int difficulty = session.dungeonDifficulty();
    long delayMs = OPEN_RETRY_DELAYS_MS[attempt];
    try {
      channel.eventLoop().schedule(
          () -> retryOpenOnOwner(
              session, room, combat, retryEpoch, role, runId, stageId, difficulty, attempt),
          delayMs,
          TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException closing) {
      LoggerFactory.getLogger(StageSettlementSync.class).warn(
          "[settlement] retry schedule rejected character={} run={} attempt={}",
          role, runId, attempt + 1);
    }
  }

  private void retryOpenOnOwner(Session session, StageRoom room, StageCombatState combat,
      long retryEpoch, long role, String runId, String stageId, int difficulty, int attempt) {
    Channel channel = session.channel();
    if (channel == null || !channel.isActive() || session.shutdownRequested()) {
      return;
    }
    if (session.stageRoom() != room || session.characterId() != role
        || !Objects.equals(session.dungeonRunId(), runId)
        || !Objects.equals(session.currentStage(), stageId)
        || session.dungeonDifficulty() != difficulty || !scene(session)) {
      return;
    }
    long claim = combat.reserveSettlement(retryEpoch);
    if (claim < 0) {
      return;
    }
    openInternal(session, attempt + 1);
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
    if (persisted != null || scoreWeights == null) {
      return persisted;
    }
    long start = clientSession.dungeonRunStartedAtMillis();
    long elapsed = start > 0 ? Math.max(0L, System.currentTimeMillis() - start) : 0L;
    var difficulty = context.stageLicenses().difficulty(clientSession.dungeonDifficulty());
    return clientSession.stageRoom().metrics().snapshot(
        scoreWeights, elapsed, org.jfzr.balance.SoloLootPolicy.difficulty(difficulty));
  }

  private void publishClear(
      Session clientSession,
      CharacterDao.Character currentCharacter,
      StageSettlementDao.Run localRun,
      org.jfzr.balance.RunMetrics.Snapshot metrics,
      long identifier,
      List<Long> entries,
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

  public void claim(Session session, byte[] payload) {
    if (!scene(session) || session.dungeonRunId() == null || session.dungeonRunId().isBlank()) {
      return;
    }
    int index;
    try {
      index = StageSettlementCodec.readIndex(payload);
    } catch (IllegalArgumentException invalidSelection) {
      return;
    }
    long role = session.characterId();
    String runId = session.dungeonRunId();
    var run = rewards.find(role, runId);
    if (run == null || !run.stageId().equals(session.currentStage())
        || !run.difficulty().equals(context.stageLicenses().difficulty(session.dungeonDifficulty()))) {
      return;
    }
    var claim = rewards.claim(role, runId, index);
    if (!claim.ok()) {
      if ("INVENTORY_FULL".equals(claim.code())) {
        context.sendPacket(session, new Packet(3695, RoleListBuilder.wstr("背包空间不足，请清理背包后重新选择奖励")));
      }
      return;
    }
    if (claim.replay()) {
      byte[] receipt = rewards.receipt(role, runId, index);
      if (receipt != null) {
        context.sendPacket(session, new Packet(StageSettlementCodec.REWARD, receipt));
        StageServiceNpcSync.publish(context, session);
        return;
      }
    }
    publishFirstClaim(session, claim, index);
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

    var entries = new ArrayList<StageSettlementCodec.RewardItem>();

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

  private StageSettlementCodec.RewardItem encodeCommittedReward(Session session,
      StageSettlementDao.Reward reward) {
    if ("NONE".equals(reward.kind())) {
      return new StageSettlementCodec.RewardItem(reward.rewardType(), EquipmentCodec.encodeItem(null));
    }
    boolean gold = "GOLD".equals(reward.kind());
    int itemHash = ItemHash.of(gold ? "Gold" : reward.itemId());
    long serial = reward.inventoryId() == null ? 0L : reward.inventoryId();
    var status = new TreeMap<String, Float>();
    reward.statuses().forEach((key, value) -> status.put(key, value.floatValue()));
    String grade = gold ? "LOW" : reward.grade();
    float durability = 0;
    if (!gold) {
      var metadata = context.equipment().committedRewardMetadata(session.characterId(), serial, itemHash);
      if (metadata == null) {
        durability = definitionDurability(reward.itemRowId());
      } else {
        grade = metadata.grade();
        durability = metadata.durability() == null ? 0 : metadata.durability();
        if (metadata.status() != null) {
          status.putAll(metadata.status());
        }
      }
    }
    var item = new EquipmentCodec.Weapon(itemHash, serial, gold ? 1 : reward.count(), grade, durability, status);
    return new StageSettlementCodec.RewardItem(reward.rewardType(),
        StageSettlementCodec.item(item, gold ? reward.gold() : 0L));
  }

  private float definitionDurability(long rowId) {
    try (var connection = context.database().open(); var find = connection.prepareStatement(
        "SELECT EquipInfo_MaxDurability FROM ItemInfo WHERE row_id=?")) {
      find.setLong(1, rowId);
      try (var rows = find.executeQuery()) {
        return rows.next() ? rows.getFloat(1) : 0;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read committed reward definition failed", failure);
    }
  }

  private boolean scene(Session clientSession) {
    return clientSession.characterId() > 0
        && !clientSession.villageEntry()
        && clientSession.currentStage() != null
        && !clientSession.currentStage().isBlank()
        && this.context.characters().findById((long) clientSession.characterId()) != null;
  }
}
