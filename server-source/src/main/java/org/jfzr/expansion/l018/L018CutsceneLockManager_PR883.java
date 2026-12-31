/* 【模块职责】维护角色过场锁定态到期时间戳，为 L018 传送与切图守卫提供互斥状态查询。
 * 【上游入口与下游输出】过场脚本或测试写入角色锁定时长；L018VillageTeleportGuard 只读查询锁定态。
 * 【线程模型与不变量】基于 ConcurrentHashMap 线程安全读写；过期锁按 nowMs >= expiresAtMs 惰性清理，绝不误放行有效锁。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 并执行 org.jfzr.expansion.L018VillageTeleportGuardTest。
 */

package org.jfzr.expansion.l018;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe registry of per-character cutscene locks used to block village teleport escapes while
 * a cutscene is active.
 */
public final class L018CutsceneLockManager_PR883 {
  private static final L018CutsceneLockManager_PR883 SHARED = new L018CutsceneLockManager_PR883();

  private final ConcurrentHashMap<Integer, Long> lockExpiries = new ConcurrentHashMap<>();

  public L018CutsceneLockManager_PR883() {}

  public static L018CutsceneLockManager_PR883 shared() {
    return SHARED;
  }

  public static boolean isLocked(int characterId, long nowMs) {
    return SHARED.isCharacterLocked(characterId, nowMs);
  }

  public static void acquire(int characterId, long nowMs, long durationMs) {
    SHARED.acquireLock(characterId, nowMs, durationMs);
  }

  public static void release(int characterId) {
    SHARED.releaseLock(characterId);
  }

  public boolean isCharacterLocked(int characterId, long nowMs) {
    if (characterId <= 0) {
      return false;
    }
    Long expiresAt = lockExpiries.get(characterId);
    if (expiresAt == null) {
      return false;
    }
    if (nowMs >= expiresAt) {
      lockExpiries.remove(characterId, expiresAt);
      return false;
    }
    return true;
  }

  public void acquireLock(int characterId, long nowMs, long durationMs) {
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive");
    }
    if (durationMs <= 0L) {
      throw new IllegalArgumentException("durationMs must be positive");
    }
    long expiresAt = (durationMs > Long.MAX_VALUE - nowMs) ? Long.MAX_VALUE : nowMs + durationMs;
    acquireUntil(characterId, expiresAt);
  }

  public void acquireUntil(int characterId, long expiresAtMs) {
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive");
    }
    lockExpiries.merge(characterId, expiresAtMs, Math::max);
  }

  public void releaseLock(int characterId) {
    if (characterId > 0) {
      lockExpiries.remove(characterId);
    }
  }

  public void clear() {
    lockExpiries.clear();
  }
}
