// 【模块职责】提供 L071 队伍入本两阶段快照预检防线胶囊，将慢 DB 资格校验移出全局锁并以版本号 CAS 原子提交。
// 【上游入口与下游输出】供 PartyRuntimeService.startEnterWaiting 接线调用，输出阶段化决策与不可变入本快照。
// 【线程模型与不变量】阶段一/三仅在调用方 synchronized(state) 短锁内读写内存状态；阶段二严格在锁外执行，版本号变化必拒提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改频控阈值或版本校验顺序后须运行 server-source/build.py 与 L071_PartyLockContentionTest。

package org.jfzr.redteam.guards;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.function.LongSupplier;

/**
 * L071 two-phase party entry snapshot &amp; precheck defense capsule.
 *
 * <p>Eliminates global {@code synchronized (state)} head-of-line blocking during dungeon entry:
 *
 * <ol>
 *   <li>Phase 1 (short lock): verify leader identity, enforce per-party 1-second minimum start
 *       interval, and copy member IDs plus {@code partyVersion} into an immutable snapshot.
 *   <li>Phase 2 (lock-free): release the global lock and execute member DB eligibility prechecks.
 *   <li>Phase 3 (short lock CAS): re-acquire the global lock, verify {@code partyVersion} is
 *       unchanged, and atomically mark {@code enterWaiting = true}.
 * </ol>
 */
public final class L071_PartyEntrySnapshotGuard {
  public static final long DEFAULT_MIN_START_INTERVAL_MS = 1_000L;
  public static final long DEFAULT_MIN_START_INTERVAL_NS =
      TimeUnit.MILLISECONDS.toNanos(DEFAULT_MIN_START_INTERVAL_MS);

  public static final String REASON_OK = "OK";
  public static final String REASON_INVALID_ARGS = "INVALID_ARGS";
  public static final String REASON_PARTY_NOT_FOUND = "PARTY_NOT_FOUND";
  public static final String REASON_NOT_LEADER = "LEADER_ONLY";
  public static final String REASON_RUN_IN_PROGRESS = "RUN_IN_PROGRESS";
  public static final String REASON_ALREADY_ENTER_WAITING = "ALREADY_ENTER_WAITING";
  public static final String REASON_EMPTY_PARTY = "EMPTY_PARTY";
  public static final String REASON_RATE_LIMITED = "START_ENTER_RATE_LIMITED";
  public static final String REASON_PREREQ_DENIED = "ENTRY_PREREQ_DENIED";
  public static final String REASON_PRECHECK_ERROR = "ENTRY_PRECHECK_ERROR";
  public static final String REASON_PARTY_VERSION_CHANGED = "PARTY_STATE_CHANGED";

  public enum Phase {
    SNAPSHOT,
    PRECHECK,
    COMMIT
  }

  /** Immutable snapshot captured under the short global lock in Phase 1. */
  public record EntrySnapshot(
      int partySerial,
      int leaderCharId,
      String stageId,
      int stageHash,
      int difficulty,
      int parallelMazeStep,
      long partyVersion,
      List<Integer> memberCharIds,
      long capturedAtNs) {
    public EntrySnapshot {
      stageId = stageId == null ? "" : stageId;
      memberCharIds = memberCharIds == null ? List.of() : List.copyOf(memberCharIds);
    }
  }

  /** Result of a single member's lock-free DB eligibility precheck in Phase 2. */
  public record PrereqOutcome(boolean allowed, int failedMemberCharId, String reason) {
    private static final PrereqOutcome OK = new PrereqOutcome(true, 0, REASON_OK);

    public static PrereqOutcome allow() {
      return OK;
    }

    public static PrereqOutcome deny(int memberCharId, String reason) {
      String safeReason = (reason == null || reason.isBlank()) ? REASON_PREREQ_DENIED : reason;
      return new PrereqOutcome(false, memberCharId, safeReason);
    }
  }

  /** Structured result of the three-phase entry guard. */
  public record StartDecision(
      boolean allowed,
      Phase phase,
      String reason,
      EntrySnapshot snapshot,
      long retryAfterMs,
      int failedMemberCharId) {
    public static StartDecision allow(Phase phase, EntrySnapshot snapshot) {
      return new StartDecision(true, phase, REASON_OK, snapshot, 0L, 0);
    }

    public static StartDecision deny(
        Phase phase, String reason, EntrySnapshot snapshot, long retryAfterMs, int failedMember) {
      String safeReason = (reason == null || reason.isBlank()) ? REASON_INVALID_ARGS : reason;
      return new StartDecision(
          false, phase, safeReason, snapshot, Math.max(0L, retryAfterMs), failedMember);
    }
  }

  /** Lock-free per-member DB precheck callback invoked during Phase 2. */
  @FunctionalInterface
  public interface MemberPrereqChecker {
    PrereqOutcome check(int memberCharId, EntrySnapshot snapshot);
  }

  /** Mutable per-party entry state accessed under {@code synchronized (state)}. */
  public static final class PartyEntryState {
    private final int partySerial;
    private int leaderCharId;
    private String stageId;
    private int stageHash;
    private int difficulty;
    private int parallelMazeStep;
    private long partyVersion;
    private boolean enterWaiting;
    private long enterWaitingStartedAtNs;
    private boolean activeRun;
    private final LinkedHashSet<Integer> memberCharIds = new LinkedHashSet<>();

    public PartyEntryState(
        int partySerial,
        int leaderCharId,
        String stageId,
        int stageHash,
        int difficulty,
        Collection<Integer> initialMembers) {
      if (partySerial <= 0 || leaderCharId <= 0) {
        throw new IllegalArgumentException("partySerial and leaderCharId must be positive");
      }
      this.partySerial = partySerial;
      this.leaderCharId = leaderCharId;
      this.stageId = stageId == null ? "" : stageId;
      this.stageHash = stageHash;
      this.difficulty = difficulty;
      this.partyVersion = 1L;
      this.memberCharIds.add(leaderCharId);
      if (initialMembers != null) {
        addValidMembers(initialMembers);
      }
    }

    public int partySerial() { return partySerial; }
    public int leaderCharId() { return leaderCharId; }
    public String stageId() { return stageId; }
    public int stageHash() { return stageHash; }
    public int difficulty() { return difficulty; }
    public int parallelMazeStep() { return parallelMazeStep; }
    public long partyVersion() { return partyVersion; }
    public boolean enterWaiting() { return enterWaiting; }
    public long enterWaitingStartedAtNs() { return enterWaitingStartedAtNs; }
    public boolean activeRun() { return activeRun; }
    public List<Integer> copyMemberCharIds() { return List.copyOf(memberCharIds); }
    public Set<Integer> memberView() { return Set.copyOf(memberCharIds); }

    public boolean addMember(int charId) {
      if (charId <= 0 || !memberCharIds.add(charId)) {
        return false;
      }
      partyVersion++;
      return true;
    }

    public boolean removeMember(int charId) {
      if (!memberCharIds.remove(charId)) {
        return false;
      }
      partyVersion++;
      return true;
    }

    public void changeLeader(int newLeaderCharId) {
      if (newLeaderCharId <= 0 || !memberCharIds.contains(newLeaderCharId)) {
        throw new IllegalArgumentException("new leader must be a current party member");
      }
      if (this.leaderCharId != newLeaderCharId) {
        this.leaderCharId = newLeaderCharId;
        partyVersion++;
      }
    }

    public void changeStage(String newStageId, int newStageHash, int newDifficulty) {
      this.stageId = newStageId == null ? "" : newStageId;
      this.stageHash = newStageHash;
      this.difficulty = newDifficulty;
      partyVersion++;
    }

    public void setActiveRun(boolean active) {
      if (this.activeRun != active) {
        this.activeRun = active;
        partyVersion++;
      }
    }

    public void clearEnterWaiting() {
      if (this.enterWaiting) {
        this.enterWaiting = false;
        this.enterWaitingStartedAtNs = 0L;
        partyVersion++;
      }
    }

    void markEnterWaiting(int mazeStep, long nowNs) {
      this.enterWaiting = true;
      this.enterWaitingStartedAtNs = nowNs;
      this.parallelMazeStep = mazeStep;
      this.partyVersion++;
    }

    private void addValidMembers(Collection<Integer> members) {
      for (Integer memberId : members) {
        if (memberId != null && memberId > 0) {
          this.memberCharIds.add(memberId);
        }
      }
    }
  }

  private final long minStartIntervalNs;
  private final LongSupplier clockNs;
  private final ConcurrentHashMap<Integer, Long> lastStartAttemptNs = new ConcurrentHashMap<>();

  public L071_PartyEntrySnapshotGuard() {
    this(DEFAULT_MIN_START_INTERVAL_NS, System::nanoTime);
  }

  public L071_PartyEntrySnapshotGuard(long minStartIntervalNs, LongSupplier clockNs) {
    if (minStartIntervalNs < 0L) {
      throw new IllegalArgumentException("minStartIntervalNs must be non-negative");
    }
    this.minStartIntervalNs = minStartIntervalNs;
    this.clockNs = Objects.requireNonNull(clockNs, "clockNs");
  }

  /**
   * Executes the full two-phase snapshot &amp; precheck flow with Phase 3 version CAS commit.
   *
   * <p>Caller must NOT hold {@code stateLock} when invoking this method so Phase 2 runs lock-free.
   */
  public StartDecision startEnterWaiting(
      Object stateLock,
      IntFunction<PartyEntryState> partyLookup,
      int partySerial,
      int requesterCharId,
      int parallelMazeStep,
      MemberPrereqChecker prereqChecker) {
    if (stateLock == null || partyLookup == null || prereqChecker == null || partySerial <= 0) {
      return StartDecision.deny(Phase.SNAPSHOT, REASON_INVALID_ARGS, null, 0L, 0);
    }
    if (Thread.holdsLock(stateLock)) {
      throw new IllegalStateException("stateLock must not be held when entering two-phase guard");
    }

    StartDecision phase1;
    synchronized (stateLock) {
      phase1 = captureSnapshotLocked(partyLookup.apply(partySerial), requesterCharId, parallelMazeStep);
    }
    if (!phase1.allowed()) {
      return phase1;
    }

    StartDecision phase2 = runPrecheckUnlocked(phase1.snapshot(), prereqChecker);
    if (!phase2.allowed()) {
      return phase2;
    }

    synchronized (stateLock) {
      return commitEnterWaitingLocked(partyLookup.apply(partySerial), phase1.snapshot());
    }
  }

  /**
   * Phase 1 (short lock): validates leader identity, enforces per-party 1-second minimum start
   * interval, and copies member IDs and {@code partyVersion} without performing DB I/O.
   */
  public StartDecision captureSnapshotLocked(
      PartyEntryState party, int requesterCharId, int parallelMazeStep) {
    StartDecision stateCheck = validatePartyForSnapshot(party, requesterCharId);
    if (stateCheck != null) {
      return stateCheck;
    }

    long nowNs = clockNs.getAsLong();
    long retryAfterMs = checkAndRecordStartInterval(party.partySerial(), nowNs);
    if (retryAfterMs > 0L) {
      return StartDecision.deny(Phase.SNAPSHOT, REASON_RATE_LIMITED, null, retryAfterMs, 0);
    }

    EntrySnapshot snapshot =
        new EntrySnapshot(
            party.partySerial(),
            party.leaderCharId(),
            party.stageId(),
            party.stageHash(),
            party.difficulty(),
            parallelMazeStep,
            party.partyVersion(),
            party.copyMemberCharIds(),
            nowNs);
    return StartDecision.allow(Phase.SNAPSHOT, snapshot);
  }

  /**
   * Phase 2 (lock-free): executes per-member DB eligibility prechecks outside the global lock.
   */
  public StartDecision runPrecheckUnlocked(
      EntrySnapshot snapshot, MemberPrereqChecker prereqChecker) {
    if (snapshot == null || prereqChecker == null || snapshot.memberCharIds().isEmpty()) {
      return StartDecision.deny(Phase.PRECHECK, REASON_INVALID_ARGS, snapshot, 0L, 0);
    }
    for (int memberCharId : snapshot.memberCharIds()) {
      StartDecision failure = evaluateSingleMember(memberCharId, snapshot, prereqChecker);
      if (failure != null) {
        return failure;
      }
    }
    return StartDecision.allow(Phase.PRECHECK, snapshot);
  }

  /**
   * Phase 3 (short lock CAS): verifies {@code partyVersion} and party state are unchanged since
   * Phase 1, then atomically sets {@code enterWaiting = true}.
   */
  public StartDecision commitEnterWaitingLocked(PartyEntryState party, EntrySnapshot snapshot) {
    if (snapshot == null) {
      return StartDecision.deny(Phase.COMMIT, REASON_INVALID_ARGS, null, 0L, 0);
    }
    if (party == null) {
      return StartDecision.deny(Phase.COMMIT, REASON_PARTY_NOT_FOUND, snapshot, 0L, 0);
    }
    if (party.leaderCharId() != snapshot.leaderCharId()) {
      return StartDecision.deny(Phase.COMMIT, REASON_NOT_LEADER, snapshot, 0L, 0);
    }
    if (party.activeRun()) {
      return StartDecision.deny(Phase.COMMIT, REASON_RUN_IN_PROGRESS, snapshot, 0L, 0);
    }
    if (party.enterWaiting()) {
      return StartDecision.deny(Phase.COMMIT, REASON_ALREADY_ENTER_WAITING, snapshot, 0L, 0);
    }
    if (party.partyVersion() != snapshot.partyVersion()) {
      return StartDecision.deny(Phase.COMMIT, REASON_PARTY_VERSION_CHANGED, snapshot, 0L, 0);
    }
    party.markEnterWaiting(snapshot.parallelMazeStep(), clockNs.getAsLong());
    return StartDecision.allow(Phase.COMMIT, snapshot);
  }

  /** Removes per-party rate-limit tracking when a party is disbanded. */
  public void clearPartyThrottle(int partySerial) {
    lastStartAttemptNs.remove(partySerial);
  }

  private StartDecision validatePartyForSnapshot(PartyEntryState party, int requesterCharId) {
    if (requesterCharId <= 0) {
      return StartDecision.deny(Phase.SNAPSHOT, REASON_INVALID_ARGS, null, 0L, 0);
    }
    if (party == null) {
      return StartDecision.deny(Phase.SNAPSHOT, REASON_PARTY_NOT_FOUND, null, 0L, 0);
    }
    if (party.leaderCharId() != requesterCharId) {
      return StartDecision.deny(Phase.SNAPSHOT, REASON_NOT_LEADER, null, 0L, 0);
    }
    if (party.activeRun()) {
      return StartDecision.deny(Phase.SNAPSHOT, REASON_RUN_IN_PROGRESS, null, 0L, 0);
    }
    if (party.enterWaiting()) {
      return StartDecision.deny(Phase.SNAPSHOT, REASON_ALREADY_ENTER_WAITING, null, 0L, 0);
    }
    if (party.copyMemberCharIds().isEmpty()) {
      return StartDecision.deny(Phase.SNAPSHOT, REASON_EMPTY_PARTY, null, 0L, 0);
    }
    return null;
  }

  private long checkAndRecordStartInterval(int partySerial, long nowNs) {
    if (minStartIntervalNs == 0L) {
      lastStartAttemptNs.put(partySerial, nowNs);
      return 0L;
    }
    Long previousNs = lastStartAttemptNs.get(partySerial);
    if (previousNs != null) {
      long elapsedNs = nowNs - previousNs;
      if (elapsedNs >= 0L && elapsedNs < minStartIntervalNs) {
        long remainingNs = minStartIntervalNs - elapsedNs;
        return Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNs + 999_999L));
      }
    }
    lastStartAttemptNs.put(partySerial, nowNs);
    return 0L;
  }

  private StartDecision evaluateSingleMember(
      int memberCharId, EntrySnapshot snapshot, MemberPrereqChecker prereqChecker) {
    PrereqOutcome outcome;
    try {
      outcome = prereqChecker.check(memberCharId, snapshot);
    } catch (RuntimeException ex) {
      String reason = REASON_PRECHECK_ERROR + ":" + ex.getClass().getSimpleName();
      return StartDecision.deny(Phase.PRECHECK, reason, snapshot, 0L, memberCharId);
    }
    if (outcome == null) {
      return StartDecision.deny(Phase.PRECHECK, REASON_PREREQ_DENIED, snapshot, 0L, memberCharId);
    }
    if (!outcome.allowed()) {
      int failedId = outcome.failedMemberCharId() > 0 ? outcome.failedMemberCharId() : memberCharId;
      return StartDecision.deny(Phase.PRECHECK, outcome.reason(), snapshot, 0L, failedId);
    }
    return null;
  }
}
