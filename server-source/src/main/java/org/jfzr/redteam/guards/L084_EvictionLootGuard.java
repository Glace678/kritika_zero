// 【模块职责】提供顶号驱逐的 EventLoop 串行调度与拾取入口不可变快照，消除跨线程重置竞态。
// 【上游入口与下游输出】供 GameHandler 驱逐清理与 MonsterLootSync 拾取链路接线，复用原有 DAO 与发包协议。
// 【线程模型与不变量】旧会话清理强制串行于旧连接 EventLoop；通道关闭或事件循环终止时同步降级不丢任务。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 StageEntryClearLootRaceTest 验证 32 线程抢拾与 40 轮跨线程压测。

package org.jfzr.redteam.guards;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import java.util.concurrent.RejectedExecutionException;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.GameContext;
import org.jfzr.game.QuestSync;
import org.jfzr.protocol.GroundLootCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L084_EvictionLootGuard {
  private static final Logger log = LoggerFactory.getLogger(L084_EvictionLootGuard.class);

  public record PickupSnapshot(int characterId, String runId, String sectorId) {
    public boolean isValid() {
      return characterId > 0 && runId != null && !runId.isBlank();
    }
  }

  private L084_EvictionLootGuard() {}

  /**
   * Serializes eviction cleanup on {@code oldSession}'s Netty EventLoop when available.
   * Falls back to synchronous execution if the channel is closed/unregistered or the EventLoop
   * is terminated or rejects the task, so cleanup is never silently dropped.
   *
   * @return {@code true} if dispatched asynchronously to the EventLoop, {@code false} if executed
   *     synchronously on the caller thread (or skipped when inputs are null).
   */
  public static boolean scheduleEvictionReset(Session oldSession, Runnable resetAction) {
    if (oldSession == null || resetAction == null) {
      return false;
    }
    EventLoop eventLoop = resolveActiveEventLoop(oldSession.channel());
    if (eventLoop == null || eventLoop.inEventLoop()) {
      resetAction.run();
      return false;
    }
    try {
      eventLoop.execute(resetAction);
      return true;
    } catch (RejectedExecutionException rejected) {
      log.warn(
          "[L084] EventLoop rejected eviction reset for session={}, falling back synchronously: {}",
          oldSession.id(),
          rejected.getMessage());
      resetAction.run();
      return false;
    }
  }

  /**
   * Captures an immutable snapshot of pickup-critical session fields once at entry so downstream
   * DAO claim and result publication never re-read concurrently mutated session state.
   */
  public static PickupSnapshot capturePickupSnapshot(Session session) {
    if (session == null) {
      return new PickupSnapshot(-1, null, null);
    }
    return new PickupSnapshot(
        session.characterId(), session.dungeonRunId(), session.combatSector());
  }

  /**
   * Guarded pickup entrypoint mirroring {@code MonsterLootSync.pickup} while freezing
   * {@code characterId}/{@code runId}/{@code sectorId} in a single {@link PickupSnapshot}.
   */
  public static void pickup(
      GameContext gameContext, QuestSync quests, Session clientSession, byte[] payload) {
    int serial;
    try {
      serial = GroundLootCodec.request(payload);
    } catch (IllegalArgumentException invalidPayload) {
      return;
    }
    PickupSnapshot snapshot = capturePickupSnapshot(clientSession);
    if (!snapshot.isValid() || clientSession.villageEntry()) {
      rejectPickup(gameContext, clientSession, serial, 2);
      return;
    }
    if (clientSession.combatPlayerHp() == 0.0) {
      rejectPickup(gameContext, clientSession, serial, 1);
      return;
    }
    if (!clientSession.lootActorSent(serial)) {
      rejectPickup(gameContext, clientSession, serial, 2);
      return;
    }
    float[] position = clientSession.scenePosition();
    if (!FairPlayReportBridge.isWithinBounds(position)) {
      rejectPickup(gameContext, clientSession, serial, 2);
      return;
    }
    MonsterLootDao.Claim claim = claimWithSnapshot(gameContext, snapshot, serial, position);
    if (claim == null) {
      rejectPickup(gameContext, clientSession, serial, 2);
      return;
    }
    publishPickupResult(gameContext, quests, clientSession, snapshot, serial, claim);
  }

  /**
   * Publishes pickup results using the frozen {@link PickupSnapshot} and safely guards against
   * a missing/null {@link CharacterDao.Character} record during gold delta notification.
   */
  public static void publishPickupResult(
      GameContext gameContext,
      QuestSync quests,
      Session clientSession,
      PickupSnapshot snapshot,
      int serial,
      MonsterLootDao.Claim claim) {
    int owner = snapshot.characterId();
    for (FeatureDb.InventoryChange inventoryChange : claim.changes()) {
      gameContext.sendPacket(
          clientSession, new Packet(60812, BackpackSender.buildAcquired(inventoryChange)));
    }
    if (claim.afterGold() != claim.beforeGold()) {
      publishGoldDeltaSafely(gameContext, clientSession, owner, serial, claim);
    }
    gameContext.sendPacket(
        clientSession, new Packet(51373, GroundLootCodec.result(serial, claim.result())));
    if (claim.result() == 0) {
      gameContext.sendPacket(clientSession, new Packet(63424, GroundLootCodec.remove(serial)));
      if (quests != null) {
        quests.publishCommittedQuestChanges(clientSession, owner, claim.changedQuests());
      }
    }
    log.info(
        "[loot] pickup character={} serial={} result={} replay={}",
        owner,
        serial,
        claim.result(),
        claim.replay());
  }

  private static MonsterLootDao.Claim claimWithSnapshot(
      GameContext gameContext, PickupSnapshot snapshot, int serial, float[] position) {
    try {
      return new MonsterLootDao(gameContext.database())
          .claim(
              snapshot.characterId(),
              snapshot.runId(),
              snapshot.sectorId(),
              serial,
              position[0],
              position[1],
              position[2]);
    } catch (IllegalStateException failure) {
      log.warn(
          "[loot] pickup failed character={} serial={} cause={}",
          snapshot.characterId(),
          serial,
          failure.getMessage());
      return null;
    }
  }

  private static void publishGoldDeltaSafely(
      GameContext gameContext,
      Session clientSession,
      int owner,
      int serial,
      MonsterLootDao.Claim claim) {
    CharacterDao.Character currentCharacter =
        owner > 0 ? gameContext.characters().findById((long) owner) : null;
    if (currentCharacter == null || currentCharacter.name() == null) {
      log.warn(
          "[L084] skipped gold sync for missing character snapshotChar={} serial={}",
          owner,
          serial);
      return;
    }
    gameContext.sendRaw(
        clientSession,
        new Packet(
            9317,
            ProgressionSync.playerInfo(
                currentCharacter.name(), 3, claim.afterGold(), claim.beforeGold(), 1)));
  }

  private static void rejectPickup(
      GameContext gameContext, Session clientSession, int serial, int code) {
    gameContext.sendPacket(clientSession, new Packet(51373, GroundLootCodec.result(serial, code)));
  }

  private static EventLoop resolveActiveEventLoop(Channel channel) {
    if (channel == null || !channel.isRegistered()) {
      return null;
    }
    EventLoop eventLoop;
    try {
      eventLoop = channel.eventLoop();
    } catch (IllegalStateException unregistered) {
      return null;
    }
    if (eventLoop == null
        || eventLoop.isShuttingDown()
        || eventLoop.isShutdown()
        || eventLoop.isTerminated()) {
      return null;
    }
    return eventLoop;
  }
}
