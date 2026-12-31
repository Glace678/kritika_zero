// 【模块职责】以 dungeonRunId 为键协调组队副本过场跳过投票、成员断线自动移出与硬超时全队强制释放。
// 【上游入口与下游输出】供副本开场、客户端跳过/完成回报、断线回调与定时轮询调用；同步驱动 L018CutsceneLockManager 锁与无敌回收。
// 【线程模型与不变量】所有会话转移受内部 monitor 同步保护，锁序固定为 coordinator -> lockManager；硬超时上限严格钳制在 120_000ms。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/src/test/java/org/jfzr/expansion/L018PartyCutsceneCoordinatorTest.java。

package org.jfzr.expansion.l018;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Coordinates party dungeon cutscene skip votes, disconnect auto-release, and hard-timeout
 * fallback keyed by {@code dungeonRunId}.
 */
public final class L018PartyCutsceneCoordinator {
  public static final long MAX_HARD_TIMEOUT_MS = 120_000L;

  public enum CutsceneDecision {
    WAITING,
    RELEASED_ALL_READY,
    RELEASED_AFTER_DISCONNECT,
    RELEASED_HARD_TIMEOUT,
    NOT_FOUND,
    IGNORED
  }

  public record CutsceneSnapshot(
      String dungeonRunId,
      int partySerial,
      String scriptId,
      long startedAtMs,
      long hardDeadlineMs,
      Set<Integer> activeOnlineMembers,
      Set<Integer> readyMembers,
      Set<Integer> disconnectedMembers,
      boolean released,
      CutsceneDecision releaseReason,
      long releasedAtMs) {}

  public record CoordinatorResult(
      CutsceneDecision decision,
      CutsceneSnapshot snapshot,
      Set<Integer> releasedCharacterIds) {
    public boolean isReleased() {
      return decision == CutsceneDecision.RELEASED_ALL_READY
          || decision == CutsceneDecision.RELEASED_AFTER_DISCONNECT
          || decision == CutsceneDecision.RELEASED_HARD_TIMEOUT;
    }
  }

  private static final class CutsceneSession {
    final String dungeonRunId;
    final int partySerial;
    final String scriptId;
    final long startedAtMs;
    final long hardDeadlineMs;
    final Set<Integer> activeOnlineMembers;
    final Set<Integer> readyMembers = new LinkedHashSet<>();
    final Set<Integer> disconnectedMembers = new LinkedHashSet<>();

    CutsceneSession(
        String dungeonRunId,
        int partySerial,
        String scriptId,
        long startedAtMs,
        long hardDeadlineMs,
        Set<Integer> onlineMembers) {
      this.dungeonRunId = dungeonRunId;
      this.partySerial = partySerial;
      this.scriptId = scriptId;
      this.startedAtMs = startedAtMs;
      this.hardDeadlineMs = hardDeadlineMs;
      this.activeOnlineMembers = new LinkedHashSet<>(onlineMembers);
    }

    CutsceneSnapshot snapshot(boolean released, CutsceneDecision reason, long releasedAtMs) {
      return new CutsceneSnapshot(
          dungeonRunId,
          partySerial,
          scriptId,
          startedAtMs,
          hardDeadlineMs,
          Collections.unmodifiableSet(new LinkedHashSet<>(activeOnlineMembers)),
          Collections.unmodifiableSet(new LinkedHashSet<>(readyMembers)),
          Collections.unmodifiableSet(new LinkedHashSet<>(disconnectedMembers)),
          released,
          reason,
          releasedAtMs);
    }
  }

  private final Object monitor = new Object();
  private final L018CutsceneLockManager lockManager;
  private final Map<String, CutsceneSession> activeSessions = new LinkedHashMap<>();

  public L018PartyCutsceneCoordinator() {
    this(L018CutsceneLockManager.shared());
  }

  public L018PartyCutsceneCoordinator(L018CutsceneLockManager lockManager) {
    this.lockManager = Objects.requireNonNull(lockManager, "lockManager");
  }

  public L018CutsceneLockManager lockManager() {
    return lockManager;
  }

  public CutsceneSnapshot beginPartyCutscene(
      String runId,
      int partySerial,
      Collection<Integer> onlineMemberIds,
      String scriptId,
      long startedAtMs,
      long hardTimeoutMs) {
    validateRunId(runId);
    if (partySerial <= 0) {
      throw new IllegalArgumentException("partySerial must be positive");
    }
    if (scriptId == null || scriptId.isBlank()) {
      throw new IllegalArgumentException("scriptId must not be blank");
    }
    if (startedAtMs < 0L || hardTimeoutMs < 0L) {
      throw new IllegalArgumentException("startedAtMs and hardTimeoutMs must be non-negative");
    }
    Set<Integer> normalizedMembers = normalizeMemberIds(onlineMemberIds);
    long effectiveTimeoutMs = Math.min(hardTimeoutMs, MAX_HARD_TIMEOUT_MS);
    long hardDeadlineMs = Math.addExact(startedAtMs, effectiveTimeoutMs);

    synchronized (monitor) {
      if (activeSessions.containsKey(runId)) {
        throw new IllegalStateException("Cutscene already active for dungeonRunId: " + runId);
      }
      lockManager.acquireAll(normalizedMembers, runId, scriptId, startedAtMs, hardDeadlineMs);
      CutsceneSession session =
          new CutsceneSession(
              runId, partySerial, scriptId, startedAtMs, hardDeadlineMs, normalizedMembers);
      activeSessions.put(runId, session);
      return session.snapshot(false, CutsceneDecision.WAITING, 0L);
    }
  }

  public CoordinatorResult recordMemberReady(String runId, int characterId, long nowMs) {
    validateRunId(runId);
    validateCharacterId(characterId);
    synchronized (monitor) {
      CutsceneSession session = activeSessions.get(runId);
      if (session == null) {
        return new CoordinatorResult(CutsceneDecision.NOT_FOUND, null, Set.of());
      }
      if (!session.activeOnlineMembers.contains(characterId)) {
        return new CoordinatorResult(
            CutsceneDecision.IGNORED,
            session.snapshot(false, CutsceneDecision.WAITING, 0L),
            Set.of());
      }
      session.readyMembers.add(characterId);
      if (session.readyMembers.containsAll(session.activeOnlineMembers)) {
        return releaseSessionLocked(session, CutsceneDecision.RELEASED_ALL_READY, nowMs, Set.of());
      }
      if (nowMs >= session.hardDeadlineMs) {
        return releaseSessionLocked(
            session, CutsceneDecision.RELEASED_HARD_TIMEOUT, nowMs, Set.of());
      }
      return new CoordinatorResult(
          CutsceneDecision.WAITING,
          session.snapshot(false, CutsceneDecision.WAITING, 0L),
          Set.of());
    }
  }

  public CoordinatorResult onMemberDisconnected(String runId, int characterId, long nowMs) {
    validateRunId(runId);
    validateCharacterId(characterId);
    synchronized (monitor) {
      CutsceneSession session = activeSessions.get(runId);
      if (session == null) {
        return new CoordinatorResult(CutsceneDecision.NOT_FOUND, null, Set.of());
      }
      if (!session.activeOnlineMembers.remove(characterId)) {
        return new CoordinatorResult(
            CutsceneDecision.IGNORED,
            session.snapshot(false, CutsceneDecision.WAITING, 0L),
            Set.of());
      }
      session.readyMembers.remove(characterId);
      session.disconnectedMembers.add(characterId);
      lockManager.release(characterId, runId);

      if (session.readyMembers.containsAll(session.activeOnlineMembers)) {
        return releaseSessionLocked(
            session, CutsceneDecision.RELEASED_AFTER_DISCONNECT, nowMs, Set.of(characterId));
      }
      if (nowMs >= session.hardDeadlineMs) {
        return releaseSessionLocked(
            session, CutsceneDecision.RELEASED_HARD_TIMEOUT, nowMs, Set.of(characterId));
      }
      return new CoordinatorResult(
          CutsceneDecision.WAITING,
          session.snapshot(false, CutsceneDecision.WAITING, 0L),
          Set.of(characterId));
    }
  }

  public CoordinatorResult pollTimeout(String runId, long nowMs) {
    validateRunId(runId);
    synchronized (monitor) {
      CutsceneSession session = activeSessions.get(runId);
      if (session == null) {
        return new CoordinatorResult(CutsceneDecision.NOT_FOUND, null, Set.of());
      }
      if (nowMs >= session.hardDeadlineMs) {
        return releaseSessionLocked(
            session, CutsceneDecision.RELEASED_HARD_TIMEOUT, nowMs, Set.of());
      }
      return new CoordinatorResult(
          CutsceneDecision.WAITING,
          session.snapshot(false, CutsceneDecision.WAITING, 0L),
          Set.of());
    }
  }

  public List<CoordinatorResult> pollAllTimeouts(long nowMs) {
    synchronized (monitor) {
      List<CutsceneSession> expired = new ArrayList<>();
      for (CutsceneSession session : activeSessions.values()) {
        if (nowMs >= session.hardDeadlineMs) {
          expired.add(session);
        }
      }
      List<CoordinatorResult> results = new ArrayList<>(expired.size());
      for (CutsceneSession session : expired) {
        results.add(
            releaseSessionLocked(
                session, CutsceneDecision.RELEASED_HARD_TIMEOUT, nowMs, Set.of()));
      }
      return List.copyOf(results);
    }
  }

  public Optional<CutsceneSnapshot> activeSession(String runId) {
    validateRunId(runId);
    synchronized (monitor) {
      CutsceneSession session = activeSessions.get(runId);
      if (session == null) {
        return Optional.empty();
      }
      return Optional.of(session.snapshot(false, CutsceneDecision.WAITING, 0L));
    }
  }

  public int activeSessionCount() {
    synchronized (monitor) {
      return activeSessions.size();
    }
  }

  private CoordinatorResult releaseSessionLocked(
      CutsceneSession session,
      CutsceneDecision reason,
      long nowMs,
      Set<Integer> alreadyReleased) {
    Set<Integer> released = new LinkedHashSet<>(alreadyReleased);
    released.addAll(session.activeOnlineMembers);
    lockManager.releaseAllForRun(session.dungeonRunId, session.activeOnlineMembers);
    activeSessions.remove(session.dungeonRunId);
    CutsceneSnapshot snapshot = session.snapshot(true, reason, nowMs);
    return new CoordinatorResult(reason, snapshot, Collections.unmodifiableSet(released));
  }

  private static Set<Integer> normalizeMemberIds(Collection<Integer> onlineMemberIds) {
    if (onlineMemberIds == null || onlineMemberIds.isEmpty()) {
      throw new IllegalArgumentException("onlineMemberIds must not be empty");
    }
    Set<Integer> normalized = new LinkedHashSet<>();
    for (Integer id : onlineMemberIds) {
      if (id == null || id <= 0) {
        throw new IllegalArgumentException("every memberId must be a positive integer");
      }
      normalized.add(id);
    }
    return normalized;
  }

  private static void validateRunId(String runId) {
    if (runId == null || runId.isBlank()) {
      throw new IllegalArgumentException("runId must not be blank");
    }
  }

  private static void validateCharacterId(int characterId) {
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive");
    }
  }
}
