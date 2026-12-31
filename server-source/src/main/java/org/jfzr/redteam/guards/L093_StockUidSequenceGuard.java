/* 【模块职责】提供提交后确认（commit-scoped）的库存 UID 单调序列守卫与事务级局部游标预留句柄。
 * 【上下游】合并窗口由 P12WaveStateDao.runAtomic 驱动事务提交/回滚，由 StockInventoryTransactions.allocateInventoryUidInTx 读取预留。
 * 【线程模型与不变量】依赖单写者串行写事务（SqliteWriteBatchEngine 单写队列或 SQLite BEGIN IMMEDIATE）；提交前绝不推进全局 committedSequence，回滚零漂移。
 * 【修改指南】修改后构建 server.jar 并运行 org.jfzr.loadlab.L093_StockUidRollbackDriftTest 验证回滚零漂移与多物品单调分配。
 */
package org.jfzr.redteam.guards;

import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

/**
 * Commit-scoped monotonic inventory UID allocator guard.
 *
 * <p>Allocations inside an active database transaction only advance the transaction-local {@link
 * TransactionCursor}. The global {@code committedSequence} is advanced via {@link
 * AtomicLong#accumulateAndGet} strictly after the enclosing SQLite transaction commits.
 */
public final class L093_StockUidSequenceGuard {
  public static final long DEFAULT_SPLIT_UID_FLOOR = 0x6000000000000000L;
  private static final L093_StockUidSequenceGuard SHARED = new L093_StockUidSequenceGuard();

  private final AtomicLong committedSequence;
  private final ThreadLocal<Reservation> activeReservation = new ThreadLocal<>();

  public L093_StockUidSequenceGuard() {
    this(0L);
  }

  public L093_StockUidSequenceGuard(long initialSequence) {
    if (initialSequence < 0L) {
      throw new IllegalArgumentException("initialSequence must be non-negative: " + initialSequence);
    }
    this.committedSequence = new AtomicLong(initialSequence);
  }

  public static L093_StockUidSequenceGuard shared() {
    return SHARED;
  }

  public long committedSequence() {
    return committedSequence.get();
  }

  public Reservation currentReservation() {
    return activeReservation.get();
  }

  public Reservation beginTransaction() {
    Reservation previous = activeReservation.get();
    Reservation reservation = new Reservation(this, previous);
    activeReservation.set(reservation);
    return reservation;
  }

  public long reserveInCurrentTransaction(long dbFloor) {
    return reserveInCurrentTransaction(dbFloor, DEFAULT_SPLIT_UID_FLOOR);
  }

  public long reserveInCurrentTransaction(long dbFloor, long splitUidFloor) {
    Reservation current = activeReservation.get();
    if (current == null) {
      throw new IllegalStateException(
          "No active L093_StockUidSequenceGuard transaction on current thread");
    }
    return current.reserveNextUid(dbFloor, splitUidFloor);
  }

  private void restoreThreadBinding(Reservation expected, Reservation previous) {
    if (activeReservation.get() != expected) {
      return;
    }
    if (previous == null) {
      activeReservation.remove();
    } else {
      activeReservation.set(previous);
    }
  }

  /** Tracks UID reservations made within a single uncommitted write transaction. */
  public static final class TransactionCursor {
    private boolean hasAllocated;
    private long maxAllocated;
    private int allocatedCount;

    public boolean hasAllocated() {
      return hasAllocated;
    }

    public long maxAllocated() {
      return maxAllocated;
    }

    public int allocatedCount() {
      return allocatedCount;
    }

    long nextCandidateFloor(long baseFloor) {
      return hasAllocated ? Math.max(baseFloor, maxAllocated) : baseFloor;
    }

    void recordAllocated(long uid) {
      maxAllocated = hasAllocated ? Math.max(maxAllocated, uid) : uid;
      hasAllocated = true;
      allocatedCount++;
    }
  }

  /** Transaction-scoped UID reservation handle; uncommitted instances roll back on close. */
  public static final class Reservation implements AutoCloseable {
    private enum State {
      ACTIVE,
      COMMITTED,
      ROLLED_BACK
    }

    private final L093_StockUidSequenceGuard guard;
    private final Reservation previous;
    private final TransactionCursor cursor = new TransactionCursor();
    private State state = State.ACTIVE;
    private boolean threadBound = true;

    private Reservation(L093_StockUidSequenceGuard guard, Reservation previous) {
      this.guard = guard;
      this.previous = previous;
    }

    public long reserveNextUid(long dbFloor) {
      return reserveNextUid(dbFloor, DEFAULT_SPLIT_UID_FLOOR);
    }

    public long reserveNextUid(long dbFloor, long splitUidFloor) {
      if (state != State.ACTIVE) {
        throw new IllegalStateException("UID reservation is no longer active: " + state);
      }
      if (dbFloor < 0L) {
        throw new IllegalArgumentException("dbFloor must be non-negative: " + dbFloor);
      }
      if (splitUidFloor <= 1L) {
        throw new IllegalArgumentException("splitUidFloor must be greater than 1: " + splitUidFloor);
      }
      long baseFloor = Math.max(guard.committedSequence.get(), dbFloor);
      long effectiveFloor = cursor.nextCandidateFloor(baseFloor);
      long candidate = effectiveFloor + 1L;
      if (candidate <= 0L || candidate >= splitUidFloor) {
        throw new BusinessRejectionException("Inventory UID space exhausted");
      }
      cursor.recordAllocated(candidate);
      return candidate;
    }

    public TransactionCursor cursor() {
      return cursor;
    }

    public boolean isActive() {
      return state == State.ACTIVE;
    }

    public boolean isCommitted() {
      return state == State.COMMITTED;
    }

    public boolean isRolledBack() {
      return state == State.ROLLED_BACK;
    }

    /** Detaches ThreadLocal binding while keeping reservation pending for batch onCommit hooks. */
    public void unbindFromCurrentThread() {
      if (!threadBound) {
        return;
      }
      threadBound = false;
      guard.restoreThreadBinding(this, previous);
    }

    public void commit() {
      if (state != State.ACTIVE) {
        throw new IllegalStateException("UID reservation already finished: " + state);
      }
      state = State.COMMITTED;
      unbindFromCurrentThread();
      if (cursor.hasAllocated()) {
        guard.committedSequence.accumulateAndGet(cursor.maxAllocated(), Math::max);
      }
    }

    public void rollback() {
      if (state != State.ACTIVE) {
        return;
      }
      state = State.ROLLED_BACK;
      unbindFromCurrentThread();
    }

    @Override
    public void close() {
      rollback();
    }
  }
}
