// 【模块职责】管理单个角色在过场动画期间的输入/移动过场锁与无敌保护状态，提供原子加锁与批量回收能力。
// 【上游入口与下游输出】由 L018PartyCutsceneCoordinator 在开场、断线与超时路径调用；向战斗/受击校验暴露只读锁与无敌查询。
// 【线程模型与不变量】所有状态变更受内部 monitor 同步保护；锁与无敌保护严格绑定 dungeonRunId，释放后同步撤销无敌。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/src/test/java/org/jfzr/expansion/L018PartyCutsceneCoordinatorTest.java。

package org.jfzr.expansion.l018;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** Per-character cutscene lock and invulnerability protection ledger for L018. */
public final class L018CutsceneLockManager {
  public record CutsceneLock(
      int characterId,
      String dungeonRunId,
      String scriptId,
      long lockedAtMs,
      long hardDeadlineMs,
      boolean invulnerable) {}

  private static final L018CutsceneLockManager SHARED = new L018CutsceneLockManager();

  private final Object monitor = new Object();
  private final Map<Integer, CutsceneLock> locks = new HashMap<>();

  public static L018CutsceneLockManager shared() {
    return SHARED;
  }

  public CutsceneLock acquire(
      int characterId,
      String dungeonRunId,
      String scriptId,
      long lockedAtMs,
      long hardDeadlineMs) {
    validateAcquireArgs(characterId, dungeonRunId, scriptId, lockedAtMs, hardDeadlineMs);
    CutsceneLock lock =
        new CutsceneLock(characterId, dungeonRunId, scriptId, lockedAtMs, hardDeadlineMs, true);
    synchronized (monitor) {
      locks.put(characterId, lock);
    }
    return lock;
  }

  public void acquireAll(
      Collection<Integer> characterIds,
      String dungeonRunId,
      String scriptId,
      long lockedAtMs,
      long hardDeadlineMs) {
    if (characterIds == null || characterIds.isEmpty()) {
      throw new IllegalArgumentException("characterIds must not be empty");
    }
    for (Integer id : characterIds) {
      if (id == null) {
        throw new IllegalArgumentException("characterId must not be null");
      }
      validateAcquireArgs(id, dungeonRunId, scriptId, lockedAtMs, hardDeadlineMs);
    }
    synchronized (monitor) {
      for (Integer id : characterIds) {
        locks.put(
            id, new CutsceneLock(id, dungeonRunId, scriptId, lockedAtMs, hardDeadlineMs, true));
      }
    }
  }

  public boolean release(int characterId, String dungeonRunId) {
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive");
    }
    synchronized (monitor) {
      CutsceneLock existing = locks.get(characterId);
      if (existing == null) {
        return false;
      }
      if (dungeonRunId != null && !dungeonRunId.equals(existing.dungeonRunId())) {
        return false;
      }
      locks.remove(characterId);
      return true;
    }
  }

  public int releaseAllForRun(String dungeonRunId, Collection<Integer> characterIds) {
    if (dungeonRunId == null || dungeonRunId.isBlank()) {
      throw new IllegalArgumentException("dungeonRunId must not be blank");
    }
    int released = 0;
    synchronized (monitor) {
      if (characterIds != null) {
        for (Integer id : characterIds) {
          if (id != null && removeIfRunMatches(id, dungeonRunId)) {
            released++;
          }
        }
      }
    }
    return released;
  }

  public boolean isLocked(int characterId) {
    synchronized (monitor) {
      return locks.containsKey(characterId);
    }
  }

  public boolean isLocked(int characterId, long nowMs) {
    if (characterId <= 0) {
      return false;
    }
    synchronized (monitor) {
      CutsceneLock existing = locks.get(characterId);
      if (existing == null) {
        return false;
      }
      if (nowMs >= existing.hardDeadlineMs()) {
        locks.remove(characterId);
        return false;
      }
      return true;
    }
  }

  public boolean isInvulnerable(int characterId) {
    synchronized (monitor) {
      CutsceneLock lock = locks.get(characterId);
      return lock != null && lock.invulnerable();
    }
  }

  public Optional<CutsceneLock> currentLock(int characterId) {
    synchronized (monitor) {
      return Optional.ofNullable(locks.get(characterId));
    }
  }

  public int activeLockCount() {
    synchronized (monitor) {
      return locks.size();
    }
  }

  private boolean removeIfRunMatches(int characterId, String dungeonRunId) {
    CutsceneLock existing = locks.get(characterId);
    if (existing == null || !dungeonRunId.equals(existing.dungeonRunId())) {
      return false;
    }
    locks.remove(characterId);
    return true;
  }

  private static void validateAcquireArgs(
      int characterId,
      String dungeonRunId,
      String scriptId,
      long lockedAtMs,
      long hardDeadlineMs) {
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive");
    }
    if (dungeonRunId == null || dungeonRunId.isBlank()) {
      throw new IllegalArgumentException("dungeonRunId must not be blank");
    }
    if (scriptId == null || scriptId.isBlank()) {
      throw new IllegalArgumentException("scriptId must not be blank");
    }
    if (lockedAtMs < 0L || hardDeadlineMs < lockedAtMs) {
      throw new IllegalArgumentException("invalid lock timestamps");
    }
  }
}
