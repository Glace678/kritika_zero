// 【模块职责】提供以 (Session, characterId) 为粒度的代次感知进本互斥锁与修正回滚顺序的会话快照胶囊（V2）。
// 【上游入口与下游输出】供维护窗口接线 StageLifecycleRouter、CrossStageTransfer、SessionSelectionSync 与 DungeonEntry；仅读写 Session 公开状态。
// 【线程模型与不变量】所有锁表操作在单监视器下原子完成；使用 WeakHashMap 与 WeakReference<Session> 防断线泄漏，先恢复 dungeonRunId 再恢复 loadRound 等加载态。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改锁状态机或快照字段顺序后须复跑 org.jfzr.redteam.race.L084_MainlineParityRaceTest。

package org.jfzr.redteam.guards;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.session.Session;

/**
 * Generation-aware session entry lock and rollback snapshot guard (L084 V2).
 *
 * <p>Fixes the rollback ordering bug in {@code L084_SessionEntryLockGuard}: {@link
 * SessionSnapshot#restore(Session)} restores {@code dungeonRunId} before {@code loadRound} and
 * loading/sector flags so {@code SessionDungeonProgress.dungeonRunId(String)} does not wipe the
 * restored {@code loadRound} back to {@code 0}.
 */
public final class L084_SessionEntryLockGuardV2 {
  private static final AtomicLong NEXT_GENERATION = new AtomicLong(1L);
  private static final WeakHashMap<Session, EntryLease> ACTIVE_LEASES = new WeakHashMap<>();

  private L084_SessionEntryLockGuardV2() {}

  @FunctionalInterface
  public interface CheckedAction<T, E extends Throwable> {
    T run() throws E;
  }

  /**
   * Generation-tagged lease bound to a specific {@code (Session, characterId)} pair. Holds only a
   * {@link WeakReference} to the session so {@link WeakHashMap} entries can be garbage collected.
   */
  public static final class EntryLease implements AutoCloseable {
    private final WeakReference<Session> sessionRef;
    private final int characterId;
    private final long generation;
    private final AtomicBoolean active = new AtomicBoolean(true);

    private EntryLease(Session session, int characterId, long generation) {
      this.sessionRef = new WeakReference<>(session);
      this.characterId = characterId;
      this.generation = generation;
    }

    public int characterId() {
      return characterId;
    }

    public long generation() {
      return generation;
    }

    public boolean isValid() {
      if (!active.get()) {
        return false;
      }
      Session session = sessionRef.get();
      if (!isSessionEligible(session) || session.characterId() != characterId) {
        return false;
      }
      synchronized (ACTIVE_LEASES) {
        return ACTIVE_LEASES.get(session) == this;
      }
    }

    private void invalidate() {
      active.set(false);
    }

    @Override
    public void close() {
      if (!active.compareAndSet(true, false)) {
        return;
      }
      Session session = sessionRef.get();
      if (session == null) {
        return;
      }
      synchronized (ACTIVE_LEASES) {
        EntryLease current = ACTIVE_LEASES.get(session);
        if (current == this) {
          ACTIVE_LEASES.remove(session);
        }
      }
    }
  }

  /** Captures mutable stage/dungeon fields on {@link Session} for atomic rollback on commit error. */
  public record SessionSnapshot(
      int characterId,
      StageLicenseDao.ReturnPoint pendingVillageReturn,
      int loadRound,
      boolean identityFrameSent,
      boolean tutorialASent,
      boolean round1TailSent,
      boolean postEnterSent,
      String currentStage,
      boolean villageEntry,
      boolean villageASent,
      boolean villageCSent,
      int dungeonDifficulty,
      boolean nextStageEntry,
      String dungeonRunId,
      long dungeonRunStartedAtMillis,
      String sectorResetStage,
      String combatSector,
      boolean combatBossSector,
      List<String> clearedSectors,
      String pendingSectorName,
      int[] pendingSectorTail,
      byte[] pendingLoadEndBody,
      float[] scenePosition,
      float[] sceneDirection) {

    public static SessionSnapshot capture(Session session) {
      Objects.requireNonNull(session, "session");
      int[] sectorTail = cloneInts(session.pendingSectorTail());
      byte[] loadEndBody = cloneBytes(session.pendingLoadEndBody());
      float[] position = cloneFloats(session.scenePosition());
      float[] direction = cloneFloats(session.sceneDirection());
      return new SessionSnapshot(
          session.characterId(),
          session.pendingVillageReturn(),
          session.loadRound(),
          session.identityFrameSent(),
          session.tutorialASent(),
          session.round1TailSent(),
          session.postEnterSent(),
          session.currentStage(),
          session.villageEntry(),
          session.villageASent(),
          session.villageCSent(),
          session.dungeonDifficulty(),
          session.nextStageEntry(),
          session.dungeonRunId(),
          session.dungeonRunStartedAtMillis(),
          session.sectorResetStage(),
          session.combatSector(),
          session.combatBossSector(),
          new ArrayList<>(session.clearedSectors()),
          session.pendingSectorName(),
          sectorTail,
          loadEndBody,
          position,
          direction);
    }

    public void restore(Session session) {
      Objects.requireNonNull(session, "session");
      if (session.characterId() != characterId) {
        return;
      }
      // 必须先恢复 dungeonRunId，避免 SessionDungeonProgress.dungeonRunId 变更时将
      // loadRound、clearedSectors、pendingSectorName/Tail、pendingLoadEndBody 清零。
      session.dungeonRunId(dungeonRunId);
      session.dungeonRunStartedAtMillis(dungeonRunStartedAtMillis);
      session.pendingVillageReturn(pendingVillageReturn);
      session.loadRound(loadRound);
      session.identityFrameSent(identityFrameSent);
      session.tutorialASent(tutorialASent);
      session.round1TailSent(round1TailSent);
      session.postEnterSent(postEnterSent);
      session.currentStage(currentStage);
      session.villageEntry(villageEntry);
      session.villageASent(villageASent);
      session.villageCSent(villageCSent);
      session.dungeonDifficulty(dungeonDifficulty);
      session.nextStageEntry(nextStageEntry);
      session.sectorResetStage(sectorResetStage);
      session.combatSector(combatSector);
      session.combatBossSector(combatBossSector);
      session.clearedSectors().clear();
      session.clearedSectors().addAll(clearedSectors);
      session.pendingSectorName(pendingSectorName);
      session.pendingSectorTail(cloneInts(pendingSectorTail));
      session.pendingLoadEndBody(cloneBytes(pendingLoadEndBody));
      session.scenePosition(cloneFloats(scenePosition));
      session.sceneDirection(cloneFloats(sceneDirection));
    }
  }

  /**
   * Attempts to acquire the entry lock for {@code (session, session.characterId())}.
   *
   * <p>Non-blocking and non-reentrant: if the same {@code (session, characterId)} already holds a
   * valid lease, returns {@link Optional#empty()} immediately rather than deadlocking. If the
   * session switched to a different character, the stale lease is automatically invalidated.
   */
  public static Optional<EntryLease> tryAcquire(Session session) {
    if (session == null) {
      return Optional.empty();
    }
    if (!isSessionEligible(session)) {
      releaseOnReset(session);
      return Optional.empty();
    }
    int characterId = session.characterId();
    if (characterId <= 0) {
      releaseOnReset(session);
      return Optional.empty();
    }
    synchronized (ACTIVE_LEASES) {
      EntryLease existing = ACTIVE_LEASES.get(session);
      if (existing != null && existing.active.get() && existing.characterId == characterId) {
        return Optional.empty();
      }
      if (existing != null) {
        existing.invalidate();
      }
      long generation = NEXT_GENERATION.getAndIncrement();
      EntryLease lease = new EntryLease(session, characterId, generation);
      ACTIVE_LEASES.put(session, lease);
      return Optional.of(lease);
    }
  }

  /** Releases and invalidates any active entry lease when resetting or switching characters. */
  public static void releaseOnReset(Session session) {
    if (session == null) {
      return;
    }
    synchronized (ACTIVE_LEASES) {
      EntryLease removed = ACTIVE_LEASES.remove(session);
      if (removed != null) {
        removed.invalidate();
      }
    }
  }

  /** Explicit disconnect cleanup hook for Netty {@code channelInactive}. */
  public static void onChannelInactive(Session session) {
    releaseOnReset(session);
  }

  /**
   * Executes {@code action} with a pre-captured {@link SessionSnapshot}. If {@code action} throws
   * any {@link Throwable} (such as {@link java.sql.SQLException} on commit failure), the session
   * state is restored before rethrowing.
   */
  public static <T, E extends Throwable> T withSessionRollbackSnapshot(
      Session session, CheckedAction<T, E> action) throws E {
    Objects.requireNonNull(session, "session");
    Objects.requireNonNull(action, "action");
    SessionSnapshot snapshot = SessionSnapshot.capture(session);
    try {
      return action.run();
    } catch (Throwable failure) {
      snapshot.restore(session);
      throw failure;
    }
  }

  /** Returns {@code true} if {@code session} holds a valid active lease for its current character. */
  public static boolean isLocked(Session session) {
    if (!isSessionEligible(session) || session.characterId() <= 0) {
      return false;
    }
    int characterId = session.characterId();
    synchronized (ACTIVE_LEASES) {
      EntryLease current = ACTIVE_LEASES.get(session);
      return current != null && current.active.get() && current.characterId == characterId;
    }
  }

  /** Returns the active lease generation token for {@code session}, or {@code -1L} if unlocked. */
  public static long activeGeneration(Session session) {
    if (session == null) {
      return -1L;
    }
    synchronized (ACTIVE_LEASES) {
      EntryLease current = ACTIVE_LEASES.get(session);
      if (current == null || !current.active.get()) {
        return -1L;
      }
      return current.generation;
    }
  }

  /** Returns the number of currently tracked sessions (for leak diagnostics and tests). */
  public static int trackedSessionCount() {
    synchronized (ACTIVE_LEASES) {
      return ACTIVE_LEASES.size();
    }
  }

  private static boolean isSessionEligible(Session session) {
    return session != null
        && !session.isRevoked()
        && session.channel() != null
        && session.channel().isActive();
  }

  private static int[] cloneInts(int[] value) {
    return value == null ? null : value.clone();
  }

  private static byte[] cloneBytes(byte[] value) {
    return value == null ? null : value.clone();
  }

  private static float[] cloneFloats(float[] value) {
    return value == null ? null : value.clone();
  }
}
