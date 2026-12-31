// 【模块职责】以 dungeonRunId 为键协调组队副本过场跳过投票、断线重连恢复、离队/中止清理、惰性超时与防重放。
// 【上游入口与下游输出】供副本开场、跳过回报、断线/重连/离队/中止回调与定时轮询调用；同步驱动 L018CutsceneLockManager 锁与无敌回收。
// 【线程模型与不变量】所有会话转移受内部 monitor 同步保护，锁序固定为 coordinator -> lockManager；硬超时上限严格钳制在 120_000ms，已完成剧本集合有界。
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
 * Coordinates party dungeon cutscene skip votes, disconnect/reconnect recovery, member leave/abort
 * cleanup, lazy hard-timeout reclamation, and replay prevention keyed by {@code dungeonRunId}.
 */
public final class L018PartyCutsceneCoordinator {
  public static final long MAX_HARD_TIMEOUT_MS = 120_000L;
  public static final int MAX_COMPLETED_RUNS = 4_096;

  public enum CutsceneDecision {
    WAITING,
    RELEASED_ALL_READY,
    RELEASED_AFTER_DISCONNECT,
    RELEASED_AFTER_MEMBER_LEFT,
    RELEASED_RUN_ABORTED,
    RELEASED_HARD_TIMEOUT,
    ALREADY_RELEASED,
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
          || decision == CutsceneDecision.RELEASED_AFTER_MEMBER_LEFT
          || decision == CutsceneDecision.RELEASED_RUN_ABORTED
          || decision == CutsceneDecision.RELEASED_HARD_TIMEOUT
          || decision == CutsceneDecision.ALREADY_RELEASED;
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
  private final Map<String, Set<String>> completedRunScripts =
      new LinkedHashMap<>(64, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Set<String>> eldest) {
          return size() > MAX_COMPLETED_RUNS;
        }
      };

  public L018PartyCutsceneCoordinator() {
    this(new L018CutsceneLockManager());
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
    validateNowMs(startedAtMs);
    Set<Integer> normalizedMembers = normalizeMemberIds(onlineMemberIds);

    synchronized (monitor) {
      CutsceneSession existing = activeSessions.get(runId);
      if (existing != null) {
        if (startedAtMs < existing.hardDeadlineMs) {
          throw new IllegalStateException("Cutscene already active for dungeonRunId: " + runId);
        }
        releaseSessionLocked(existing, CutsceneDecision.RELEASED_HARD_TIMEOUT, startedAtMs, Set.of(), true);
      }
      if (isScriptCompletedLocked(runId, scriptId)) {
        return immediateReleasedSnapshot(
            runId, partySerial, scriptId, startedAtMs, normalizedMembers, CutsceneDecision.ALREADY_RELEASED);
      }
      if (hardTimeoutMs <= 0L) {
        recordCompletedScriptLocked(runId, scriptId);
        return immediateReleasedSnapshot(
            runId, partySerial, scriptId, startedAtMs, normalizedMembers, CutsceneDecision.RELEASED_HARD_TIMEOUT);
      }
      long hardDeadlineMs = Math.addExact(startedAtMs, Math.min(hardTimeoutMs, MAX_HARD_TIMEOUT_MS));
      for (int memberId : normalizedMembers) {
        evictMemberFromOtherSessionsLocked(memberId, runId, startedAtMs);
      }
      lockManager.acquireAll(normalizedMembers, runId, scriptId, startedAtMs, hardDeadlineMs);
      CutsceneSession session =
          new CutsceneSession(runId, partySerial, scriptId, startedAtMs, hardDeadlineMs, normalizedMembers);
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
        return notFoundResult();
      }
      if (!session.activeOnlineMembers.contains(characterId)) {
        return ignoredResult(session);
      }
      session.readyMembers.add(characterId);
      return resolveOrWaitLocked(session, CutsceneDecision.RELEASED_ALL_READY, nowMs, Set.of());
    }
  }

  public CoordinatorResult onMemberDisconnected(String runId, int characterId, long nowMs) {
    validateRunId(runId);
    validateCharacterId(characterId);
    synchronized (monitor) {
      CutsceneSession session = activeSessions.get(runId);
      if (session == null) {
        return notFoundResult();
      }
      if (!session.activeOnlineMembers.remove(characterId)) {
        return ignoredResult(session);
      }
      session.readyMembers.remove(characterId);
      session.disconnectedMembers.add(characterId);
      lockManager.release(characterId, runId);
      return resolveOrWaitLocked(
          session, CutsceneDecision.RELEASED_AFTER_DISCONNECT, nowMs, Set.of(characterId));
    }
  }

  public CoordinatorResult onMemberReconnected(String runId, int characterId, long nowMs) {
    validateRunId(runId);
    validateCharacterId(characterId);
    validateNowMs(nowMs);
    synchronized (monitor) {
      CutsceneSession session = activeSessions.get(runId);
      if (session == null) {
        CutsceneDecision decision =
            completedRunScripts.containsKey(runId)
                ? CutsceneDecision.ALREADY_RELEASED
                : CutsceneDecision.NOT_FOUND;
        return new CoordinatorResult(decision, null, Set.of());
      }
      if (nowMs >= session.hardDeadlineMs) {
        return releaseSessionLocked(session, CutsceneDecision.RELEASED_HARD_TIMEOUT, nowMs, Set.of(), true);
      }
      if (session.activeOnlineMembers.contains(characterId)) {
        return waitingResult(session, Set.of());
      }
      if (!session.disconnectedMembers.remove(characterId)) {
        return ignoredResult(session);
      }
      evictMemberFromOtherSessionsLocked(characterId, runId, nowMs);
      session.activeOnlineMembers.add(characterId);
      lockManager.acquire(characterId, runId, session.scriptId, nowMs, session.hardDeadlineMs);
      return waitingResult(session, Set.of());
    }
  }

  public CoordinatorResult onMemberLeft(String runId, int characterId, long nowMs) {
    validateRunId(runId);
    validateCharacterId(characterId);
    validateNowMs(nowMs);
    synchronized (monitor) {
      CutsceneSession session = activeSessions.get(runId);
      if (session == null) {
        return notFoundResult();
      }
      boolean wasOnline = session.activeOnlineMembers.remove(characterId);
      boolean wasDisconnected = session.disconnectedMembers.remove(characterId);
      session.readyMembers.remove(characterId);
      if (!wasOnline && !wasDisconnected) {
        return ignoredResult(session);
      }
      boolean lockReleased = lockManager.release(characterId, runId);
      Set<Integer> alreadyReleased = (wasOnline || lockReleased) ? Set.of(characterId) : Set.of();
      return resolveOrWaitLocked(
          session, CutsceneDecision.RELEASED_AFTER_MEMBER_LEFT, nowMs, alreadyReleased);
    }
  }

  public CoordinatorResult onRunAborted(String runId, long nowMs) {
    validateRunId(runId);
    validateNowMs(nowMs);
    synchronized (monitor) {
      CutsceneSession session = activeSessions.get(runId);
      completedRunScripts.remove(runId);
      if (session == null) {
        return notFoundResult();
      }
      return releaseSessionLocked(session, CutsceneDecision.RELEASED_RUN_ABORTED, nowMs, Set.of(), false);
    }
  }

  public boolean isLocked(long characterId, long nowMs) {
    return evaluateLockState(characterId, nowMs, false);
  }

  public boolean isInvincible(long characterId, long nowMs) {
    return evaluateLockState(characterId, nowMs, true);
  }

  public CoordinatorResult pollTimeout(String runId, long nowMs) {
    validateRunId(runId);
    synchronized (monitor) {
      CutsceneSession session = activeSessions.get(runId);
      if (session == null) {
        return notFoundResult();
      }
      if (nowMs >= session.hardDeadlineMs) {
        return releaseSessionLocked(session, CutsceneDecision.RELEASED_HARD_TIMEOUT, nowMs, Set.of(), true);
      }
      return waitingResult(session, Set.of());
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
        results.add(releaseSessionLocked(session, CutsceneDecision.RELEASED_HARD_TIMEOUT, nowMs, Set.of(), true));
      }
      return List.copyOf(results);
    }
  }

  public Optional<CutsceneSnapshot> activeSession(String runId) {
    validateRunId(runId);
    synchronized (monitor) {
      CutsceneSession session = activeSessions.get(runId);
      return session == null ? Optional.empty() : Optional.of(session.snapshot(false, CutsceneDecision.WAITING, 0L));
    }
  }

  public int activeSessionCount() {
    synchronized (monitor) {
      return activeSessions.size();
    }
  }

  private CoordinatorResult resolveOrWaitLocked(
      CutsceneSession session, CutsceneDecision readyReason, long nowMs, Set<Integer> alreadyReleased) {
    if (session.readyMembers.containsAll(session.activeOnlineMembers)) {
      return releaseSessionLocked(session, readyReason, nowMs, alreadyReleased, true);
    }
    if (nowMs >= session.hardDeadlineMs) {
      return releaseSessionLocked(session, CutsceneDecision.RELEASED_HARD_TIMEOUT, nowMs, alreadyReleased, true);
    }
    return waitingResult(session, alreadyReleased);
  }

  private boolean evaluateLockState(long characterId, long nowMs, boolean requireInvincible) {
    if (characterId <= 0L || characterId > Integer.MAX_VALUE) {
      return false;
    }
    int charId = (int) characterId;
    synchronized (monitor) {
      CutsceneSession session = findActiveSessionForMemberLocked(charId);
      if (session != null && nowMs >= session.hardDeadlineMs) {
        releaseSessionLocked(session, CutsceneDecision.RELEASED_HARD_TIMEOUT, nowMs, Set.of(), true);
        return false;
      }
      Optional<L018CutsceneLockManager.CutsceneLock> lockOpt = lockManager.currentLock(charId);
      if (lockOpt.isEmpty()) {
        return false;
      }
      L018CutsceneLockManager.CutsceneLock lock = lockOpt.get();
      if (nowMs >= lock.hardDeadlineMs()) {
        lockManager.release(charId, lock.dungeonRunId());
        return false;
      }
      return !requireInvincible || lock.invulnerable();
    }
  }

  private CutsceneSession findActiveSessionForMemberLocked(int characterId) {
    for (CutsceneSession session : activeSessions.values()) {
      if (session.activeOnlineMembers.contains(characterId)) {
        return session;
      }
    }
    return null;
  }

  private void evictMemberFromOtherSessionsLocked(int characterId, String targetRunId, long nowMs) {
    for (CutsceneSession oldSession : new ArrayList<>(activeSessions.values())) {
      if (oldSession.dungeonRunId.equals(targetRunId)) {
        continue;
      }
      boolean wasOnline = oldSession.activeOnlineMembers.remove(characterId);
      boolean wasDisconnected = oldSession.disconnectedMembers.remove(characterId);
      if (!wasOnline && !wasDisconnected) {
        continue;
      }
      oldSession.readyMembers.remove(characterId);
      boolean lockReleased = lockManager.release(characterId, oldSession.dungeonRunId);
      Set<Integer> alreadyReleased = (wasOnline || lockReleased) ? Set.of(characterId) : Set.of();
      resolveOrWaitLocked(oldSession, CutsceneDecision.RELEASED_AFTER_MEMBER_LEFT, nowMs, alreadyReleased);
    }
  }

  private CoordinatorResult releaseSessionLocked(
      CutsceneSession session,
      CutsceneDecision reason,
      long nowMs,
      Set<Integer> alreadyReleased,
      boolean recordCompleted) {
    Set<Integer> released = new LinkedHashSet<>(alreadyReleased);
    released.addAll(session.activeOnlineMembers);
    lockManager.releaseAllForRun(session.dungeonRunId, session.activeOnlineMembers);
    activeSessions.remove(session.dungeonRunId);
    if (recordCompleted) {
      recordCompletedScriptLocked(session.dungeonRunId, session.scriptId);
    }
    return new CoordinatorResult(reason, session.snapshot(true, reason, nowMs), Collections.unmodifiableSet(released));
  }

  private boolean isScriptCompletedLocked(String runId, String scriptId) {
    Set<String> scripts = completedRunScripts.get(runId);
    return scripts != null && scripts.contains(scriptId);
  }

  private void recordCompletedScriptLocked(String runId, String scriptId) {
    completedRunScripts.computeIfAbsent(runId, ignored -> new LinkedHashSet<>()).add(scriptId);
  }

  private static CoordinatorResult notFoundResult() {
    return new CoordinatorResult(CutsceneDecision.NOT_FOUND, null, Set.of());
  }

  private static CoordinatorResult ignoredResult(CutsceneSession session) {
    return new CoordinatorResult(CutsceneDecision.IGNORED, session.snapshot(false, CutsceneDecision.WAITING, 0L), Set.of());
  }

  private static CoordinatorResult waitingResult(CutsceneSession session, Set<Integer> released) {
    return new CoordinatorResult(CutsceneDecision.WAITING, session.snapshot(false, CutsceneDecision.WAITING, 0L), released);
  }

  private static CutsceneSnapshot immediateReleasedSnapshot(
      String runId,
      int partySerial,
      String scriptId,
      long startedAtMs,
      Set<Integer> normalizedMembers,
      CutsceneDecision reason) {
    return new CutsceneSnapshot(
        runId, partySerial, scriptId, startedAtMs, startedAtMs,
        Collections.unmodifiableSet(new LinkedHashSet<>(normalizedMembers)),
        Set.of(), Set.of(), true, reason, startedAtMs);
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

  private static void validateNowMs(long nowMs) {
    if (nowMs < 0L) {
      throw new IllegalArgumentException("nowMs must be non-negative");
    }
  }
}
