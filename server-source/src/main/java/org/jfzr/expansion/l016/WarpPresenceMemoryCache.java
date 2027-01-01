// 【模块职责】维护按角色隔离的内存踏门节流缓存与严格模式踏门时效查询。
// 【上游入口与下游输出】WarpGateGuardInterceptor 在 0x75AA 与 0xD753 路径读写本缓存，零 SQLite 访问。
// 【线程模型与不变量】ConcurrentHashMap + WeakReference<Session> 防泄漏；迟到旧门离门不抹除当前新门。
// 【安全修改指南】调整节流窗口或交叠离门规则后运行 L016WarpGateGuardTest 回归验证。
package org.jfzr.expansion.l016;

import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.session.Session;

public final class WarpPresenceMemoryCache {

  public enum ThrottleDecision {
    FORWARD,
    THROTTLED
  }

  private record CachedEntry(
      WeakReference<Session> owner,
      String stageId,
      String sectorId,
      String gateId,
      boolean stepIn,
      long updatedAtMs,
      long lastPersistedAtMs) {}

  private final ConcurrentHashMap<Long, CachedEntry> entries = new ConcurrentHashMap<>();

  public ThrottleDecision evaluateStepInThrottle(
      Session session,
      String stageId,
      String sectorId,
      String gateId,
      boolean stepIn,
      long nowMs,
      long throttleMs) {
    if (session == null
        || session.characterId() <= 0
        || stageId == null
        || sectorId == null
        || gateId == null) {
      return ThrottleDecision.FORWARD;
    }
    long charId = session.characterId();
    ThrottleDecision[] result = new ThrottleDecision[] {ThrottleDecision.FORWARD};
    entries.compute(
        charId,
        (id, current) ->
            transitionEntry(current, session, stageId, sectorId, gateId, stepIn, nowMs, throttleMs,
                result));
    return result[0];
  }

  private CachedEntry transitionEntry(
      CachedEntry current,
      Session session,
      String stageId,
      String sectorId,
      String gateId,
      boolean stepIn,
      long nowMs,
      long throttleMs,
      ThrottleDecision[] result) {
    if (isStaleForSession(current, session, stageId, sectorId)) {
      result[0] = ThrottleDecision.FORWARD;
      return new CachedEntry(
          new WeakReference<>(session), stageId, sectorId, gateId, stepIn, nowMs, nowMs);
    }
    if (current.gateId().equals(gateId)) {
      return handleSameGate(current, stepIn, nowMs, throttleMs, result);
    }
    return handleDifferentGate(
        current, session, stageId, sectorId, gateId, stepIn, nowMs, throttleMs, result);
  }

  private CachedEntry handleSameGate(
      CachedEntry current,
      boolean stepIn,
      long nowMs,
      long throttleMs,
      ThrottleDecision[] result) {
    if (current.stepIn() == stepIn) {
      result[0] = ThrottleDecision.THROTTLED;
      if (!stepIn) {
        return current;
      }
      return new CachedEntry(
          current.owner(),
          current.stageId(),
          current.sectorId(),
          current.gateId(),
          true,
          nowMs,
          current.lastPersistedAtMs());
    }
    if (isWithinThrottleWindow(nowMs, current.lastPersistedAtMs(), throttleMs)) {
      result[0] = ThrottleDecision.THROTTLED;
      return new CachedEntry(
          current.owner(),
          current.stageId(),
          current.sectorId(),
          current.gateId(),
          stepIn,
          nowMs,
          current.lastPersistedAtMs());
    }
    result[0] = ThrottleDecision.FORWARD;
    return new CachedEntry(
        current.owner(),
        current.stageId(),
        current.sectorId(),
        current.gateId(),
        stepIn,
        nowMs,
        nowMs);
  }

  private CachedEntry handleDifferentGate(
      CachedEntry current,
      Session session,
      String stageId,
      String sectorId,
      String gateId,
      boolean stepIn,
      long nowMs,
      long throttleMs,
      ThrottleDecision[] result) {
    boolean throttled = isWithinThrottleWindow(nowMs, current.lastPersistedAtMs(), throttleMs);
    result[0] = throttled ? ThrottleDecision.THROTTLED : ThrottleDecision.FORWARD;
    if (!stepIn && current.stepIn()) {
      // Preserve StageWarpPresence invariant: a late leave on an old gate must not erase current.
      return current;
    }
    long persistedAt = throttled ? current.lastPersistedAtMs() : nowMs;
    return new CachedEntry(
        new WeakReference<>(session), stageId, sectorId, gateId, stepIn, nowMs, persistedAt);
  }

  public boolean hasActiveStepIn(
      Session session, String stageId, String sectorId, String gateId) {
    if (session == null
        || session.characterId() <= 0
        || stageId == null
        || sectorId == null
        || gateId == null) {
      return false;
    }
    CachedEntry entry = entries.get((long) session.characterId());
    if (entry == null || isStaleForSession(entry, session, stageId, sectorId)) {
      return false;
    }
    return entry.stepIn() && entry.gateId().equals(gateId);
  }

  public void revokeStepIn(
      Session session, String stageId, String sectorId, String gateId, long nowMs) {
    if (session == null
        || session.characterId() <= 0
        || stageId == null
        || sectorId == null
        || gateId == null) {
      return;
    }
    long charId = session.characterId();
    entries.computeIfPresent(
        charId,
        (id, entry) -> {
          if (isStaleForSession(entry, session, stageId, sectorId)) {
            return null;
          }
          if (!entry.stepIn() || !entry.gateId().equals(gateId)) {
            return entry;
          }
          return new CachedEntry(
              entry.owner(),
              entry.stageId(),
              entry.sectorId(),
              entry.gateId(),
              false,
              nowMs,
              entry.lastPersistedAtMs());
        });
  }

  public boolean hasFreshStepIn(
      Session session,
      String stageId,
      String sectorId,
      String gateId,
      long nowMs,
      long ttlMs) {
    if (session == null
        || session.characterId() <= 0
        || stageId == null
        || sectorId == null
        || gateId == null) {
      return false;
    }
    long charId = session.characterId();
    CachedEntry entry = entries.get(charId);
    if (entry == null) {
      return false;
    }
    if (isStaleForSession(entry, session, stageId, sectorId)) {
      entries.remove(charId, entry);
      return false;
    }
    if (!entry.stepIn() || !entry.gateId().equals(gateId)) {
      return false;
    }
    return nowMs >= entry.updatedAtMs() && (nowMs - entry.updatedAtMs()) <= Math.max(0L, ttlMs);
  }

  public void clear(Session session) {
    if (session == null || session.characterId() <= 0) {
      return;
    }
    long charId = session.characterId();
    entries.computeIfPresent(
        charId,
        (id, entry) -> {
          Session owner = entry.owner().get();
          return owner == null || owner == session ? null : entry;
        });
  }

  public boolean hasEntry(Session session) {
    if (session == null || session.characterId() <= 0) {
      return false;
    }
    CachedEntry entry = entries.get((long) session.characterId());
    if (entry == null) {
      return false;
    }
    Session owner = entry.owner().get();
    if (owner == null || owner.characterId() != session.characterId()) {
      entries.remove((long) session.characterId(), entry);
      return false;
    }
    return owner == session;
  }

  private static boolean isStaleForSession(
      CachedEntry entry, Session session, String stageId, String sectorId) {
    if (entry == null) {
      return true;
    }
    Session owner = entry.owner().get();
    return owner == null
        || owner != session
        || owner.characterId() != session.characterId()
        || !entry.stageId().equals(stageId)
        || !entry.sectorId().equals(sectorId);
  }

  private static boolean isWithinThrottleWindow(long nowMs, long lastPersistedAtMs, long throttleMs) {
    return throttleMs > 0L && nowMs >= lastPersistedAtMs && (nowMs - lastPersistedAtMs) < throttleMs;
  }
}
