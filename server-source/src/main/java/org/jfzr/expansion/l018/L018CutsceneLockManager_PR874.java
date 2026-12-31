// 【模块职责】管理角色过场无敌演出锁的获取、超时检查与断线强制释放，防止演出锁残留卡死角色操作。
// 【上游入口与下游输出】由 L018CueQueueManager 在战斗过场派发、完成与断线恢复路径调用；不改动存量会话或战斗类。
// 【线程模型与不变量】内部基于 ConcurrentHashMap 线程安全；每个 characterId 最多持有一把活跃锁，断线路径 100% 释放。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改锁释放或超时逻辑后运行 L018CueQueueAndTimelineTest 核验断线解锁不变量。

package org.jfzr.expansion.l018;

import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.world.quest.QuestSceneIndex.When;

public final class L018CutsceneLockManager_PR874 {
  public static final long DEFAULT_LOCK_TIMEOUT_MS = L018MultiLaneTimelineProjector.MAX_DURATION_MS;

  public record CutsceneLock(
      long characterId,
      String dungeonRunId,
      String questId,
      When phase,
      String scriptId,
      long acquiredAtMs,
      long maxDurationMs) {
    public CutsceneLock {
      if (characterId <= 0L) {
        throw new IllegalArgumentException("characterId must be positive");
      }
      dungeonRunId = dungeonRunId == null ? "" : dungeonRunId;
      if (questId == null || questId.isBlank()) {
        throw new IllegalArgumentException("Missing questId");
      }
      Objects.requireNonNull(phase, "phase");
      if (scriptId == null || scriptId.isBlank()) {
        throw new IllegalArgumentException("Missing scriptId");
      }
      if (maxDurationMs <= 0L) {
        throw new IllegalArgumentException("maxDurationMs must be positive");
      }
    }

    public boolean isExpiredAt(long nowMs) {
      return nowMs - acquiredAtMs >= maxDurationMs;
    }
  }

  private final Clock clock;
  private final ConcurrentHashMap<Long, CutsceneLock> activeLocks = new ConcurrentHashMap<>();

  public L018CutsceneLockManager_PR874() {
    this(Clock.systemUTC());
  }

  public L018CutsceneLockManager_PR874(Clock clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  public CutsceneLock acquire(
      long characterId,
      String dungeonRunId,
      String questId,
      When phase,
      String scriptId,
      long maxDurationMs) {
    long clampedDuration = Math.min(Math.max(1L, maxDurationMs), DEFAULT_LOCK_TIMEOUT_MS);
    var lock = new CutsceneLock(
        characterId,
        dungeonRunId,
        questId,
        phase,
        scriptId,
        clock.millis(),
        clampedDuration);
    activeLocks.put(characterId, lock);
    return lock;
  }

  public Optional<CutsceneLock> release(long characterId) {
    return Optional.ofNullable(activeLocks.remove(characterId));
  }

  public boolean releaseOnDisconnect(long characterId) {
    return activeLocks.remove(characterId) != null;
  }

  public boolean isLocked(long characterId) {
    return activeLocks.containsKey(characterId);
  }

  public Optional<CutsceneLock> activeLock(long characterId) {
    return Optional.ofNullable(activeLocks.get(characterId));
  }

  public boolean releaseIfExpired(long characterId) {
    CutsceneLock current = activeLocks.get(characterId);
    if (current == null || !current.isExpiredAt(clock.millis())) {
      return false;
    }
    return activeLocks.remove(characterId, current);
  }

  public int activeLockCount() {
    return activeLocks.size();
  }
}
