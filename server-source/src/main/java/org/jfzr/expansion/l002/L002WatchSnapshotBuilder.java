// 【模块职责】安全提取房主会话与副本房间的只读场景坐标、朝向、关卡与血量快照。
// 【上游入口与下游输出】DevEnvGuardRouter_PR997 在观战准入后调用，输出不可变 WatchSceneSnapshot 供 0x6B10 与状态同步。
// 【线程模型与不变量】遵循 StageRoom.runOnOwner 单房主事件循环约束，只读采集绝不跨线程修改 StageCombatState。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改快照字段时保持防御性拷贝与非有限值兜底，并复跑 L002WatchModeIsolationTest。

package org.jfzr.expansion.l002;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import io.netty.util.concurrent.FastThreadLocalThread;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.StageRoom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L002WatchSnapshotBuilder {
  private static final Logger log = LoggerFactory.getLogger(L002WatchSnapshotBuilder.class);
  private static final long DEFAULT_TIMEOUT_MS = 250L;

  private L002WatchSnapshotBuilder() {}

  public record WatchSceneSnapshot(
      int targetSerial,
      float[] startPosition,
      float[] startDirection,
      String stageId,
      int stageHash,
      String sectorId,
      double playerHp,
      double playerMp,
      Map<Integer, Double> monsterHpBySerial,
      int aliveMonsterCount) {
    public WatchSceneSnapshot {
      startPosition = copyVec3(startPosition, 0.0f, 0.0f, 0.0f);
      startDirection = copyVec3(startDirection, 0.0f, 0.0f, 1.0f);
      stageId = stageId == null ? "" : stageId;
      sectorId = sectorId == null ? "" : sectorId;
      monsterHpBySerial = monsterHpBySerial == null
          ? Map.of()
          : Collections.unmodifiableMap(new LinkedHashMap<>(monsterHpBySerial));
    }

    @Override
    public float[] startPosition() {
      return startPosition.clone();
    }

    @Override
    public float[] startDirection() {
      return startDirection.clone();
    }
  }

  public static WatchSceneSnapshot capture(Session host, StageRoom expectedRoom) {
    return capture(host, expectedRoom, DEFAULT_TIMEOUT_MS);
  }

  public static WatchSceneSnapshot capture(Session host, StageRoom expectedRoom, long timeoutMs) {
    if (!isHostRoomConsistent(host, expectedRoom)) {
      return null;
    }
    Channel channel = host.channel();
    if (!channel.isRegistered()) {
      return null;
    }
    if (channel.eventLoop().inEventLoop()) {
      WatchSceneSnapshot[] holder = new WatchSceneSnapshot[1];
      runCaptureOnOwnerLane(host, expectedRoom, snapshot -> holder[0] = snapshot);
      return holder[0];
    }
    if (Thread.currentThread() instanceof FastThreadLocalThread) {
      log.warn("[L002-Snapshot] refusing blocking cross-event-loop capture host={}", host.id());
      return null;
    }
    CompletableFuture<WatchSceneSnapshot> future = new CompletableFuture<>();
    captureAsync(host, expectedRoom, future::complete);
    try {
      return future.get(Math.max(10L, timeoutMs), TimeUnit.MILLISECONDS);
    } catch (Exception ex) {
      log.warn("[L002-Snapshot] owner-lane snapshot capture failed host={} error={}",
          host.id(), ex.getMessage());
      return null;
    }
  }

  public static void captureAsync(
      Session host, StageRoom expectedRoom, Consumer<WatchSceneSnapshot> callback) {
    if (callback == null) {
      return;
    }
    AtomicBoolean completed = new AtomicBoolean(false);
    Consumer<WatchSceneSnapshot> completeOnce = snapshot -> {
      if (completed.compareAndSet(false, true)) {
        callback.accept(snapshot);
      }
    };
    if (!isHostRoomConsistent(host, expectedRoom) || !host.channel().isRegistered()) {
      completeOnce.accept(null);
      return;
    }
    EventLoop ownerLane = host.channel().eventLoop();
    if (ownerLane.inEventLoop()) {
      runCaptureOnOwnerLane(host, expectedRoom, completeOnce);
      return;
    }
    try {
      ownerLane.execute(() -> runCaptureOnOwnerLane(host, expectedRoom, completeOnce));
    } catch (RejectedExecutionException rejected) {
      log.warn("[L002-Snapshot] owner-lane execute rejected host={} error={}",
          host.id(), rejected.getMessage());
      completeOnce.accept(null);
    }
  }

  private static void runCaptureOnOwnerLane(
      Session host, StageRoom expectedRoom, Consumer<WatchSceneSnapshot> completeOnce) {
    WatchSceneSnapshot[] holder = new WatchSceneSnapshot[1];
    try {
      if (isHostRoomConsistent(host, expectedRoom)) {
        expectedRoom.runOnOwner(() -> holder[0] = readOnOwnerLane(host, expectedRoom));
      }
    } catch (RuntimeException ex) {
      log.warn("[L002-Snapshot] owner-lane snapshot capture error host={} error={}",
          host == null ? "null" : host.id(), ex.getMessage());
      holder[0] = null;
    } finally {
      completeOnce.accept(holder[0]);
    }
  }

  private static WatchSceneSnapshot readOnOwnerLane(Session host, StageRoom expectedRoom) {
    if (!isHostRoomConsistent(host, expectedRoom)) {
      return null;
    }
    String stageId = host.currentStage() == null ? "" : host.currentStage();
    int stageHash = stageId.isEmpty() ? 0 : (int) OpcodeHash.hash(stageId);
    String sectorId = resolveSector(host);
    Map<Integer, Double> monsterHps = collectMonsterHp(host, expectedRoom.combat());
    int aliveCount = expectedRoom.combat() == null ? 0 : expectedRoom.combat().sectorAliveCount();
    return new WatchSceneSnapshot(
        host.playerSerial(),
        host.scenePosition(),
        host.sceneDirection(),
        stageId,
        stageHash,
        sectorId,
        host.combatPlayerHp(),
        host.combatPlayerMp(),
        monsterHps,
        Math.max(aliveCount, monsterHps.size()));
  }

  private static Map<Integer, Double> collectMonsterHp(Session host, StageCombatState combat) {
    if (combat == null) {
      return Map.of();
    }
    Map<Integer, String> monsters = combat.monsterSerials();
    if (monsters == null || monsters.isEmpty()) {
      return Map.of();
    }
    LinkedHashMap<Integer, Double> result = new LinkedHashMap<>(monsters.size());
    for (Integer serial : monsters.keySet()) {
      if (serial == null || serial <= 0) {
        continue;
      }
      double hp = host.combatMonsterHp(serial);
      if (Double.isFinite(hp)) {
        result.put(serial, hp);
      }
    }
    return result;
  }

  private static String resolveSector(Session host) {
    if (host.combatSector() != null && !host.combatSector().isBlank()) {
      return host.combatSector();
    }
    return host.entrySector() == null ? "" : host.entrySector();
  }

  private static boolean isHostRoomConsistent(Session host, StageRoom expectedRoom) {
    return host != null
        && expectedRoom != null
        && !host.isRevoked()
        && !host.shutdownRequested()
        && !host.villageEntry()
        && host.channel() != null
        && host.channel().isActive()
        && host.stageRoom() == expectedRoom;
  }

  private static float[] copyVec3(float[] vec, float defX, float defY, float defZ) {
    if (vec == null || vec.length < 3) {
      return new float[] {defX, defY, defZ};
    }
    float x = Float.isFinite(vec[0]) ? vec[0] : defX;
    float y = Float.isFinite(vec[1]) ? vec[1] : defY;
    float z = Float.isFinite(vec[2]) ? vec[2] : defZ;
    return new float[] {x, y, z};
  }
}
