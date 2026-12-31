// 【职责】在录制开始时一次分配有限的匿名帧缓冲；以代次戳租约防 ABA 双重释放、归还清零并追踪超时泄漏。
// 【上下游】权威道场所有者以 tryBorrow/tryBorrowToken 取空块；编码线程写完后归还；RuntimeTelemetry 读取有界计数。
// 【不变量】不等待队列可用，不临时分配替代块；稳态借还 0 字节堆分配；超时扫描只计数不强行抢占。
// 【修改指南】不要把密码、原始网络消息或角色身份放入缓冲；验证入口为 RuntimePoolWitness 与 L049P18ArenaPoolSafetyTest。
package org.jfzr.runtime.p18;

import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

public final class ArenaPacketPool {
  private static final long BORROWED_MASK = 1L;
  private static final long LEGACY_BORROW_MASK = 1L << 62;
  private static final int SLOT_BITS = 16;
  private static final long SLOT_MASK = (1L << SLOT_BITS) - 1L;
  private static final long GENERATION_MASK = (1L << (63 - SLOT_BITS)) - 1L;

  private final ArrayBlockingQueue<int[][]> free;
  private final int[][][] ownedSlots;
  private final AtomicLong[] slotStates;
  private final long[] leaseStartNanos;
  private final AtomicLong[] reportedTimeoutState;
  private final LongSupplier nanoClock;
  private final AtomicInteger instanceActiveBorrowed = new AtomicInteger();
  private final AtomicLong instanceDoubleReleaseRejected = new AtomicLong();
  private final AtomicLong instanceLeaseTimeouts = new AtomicLong();

  private static final AtomicLong borrows = new AtomicLong();
  private static final AtomicLong misses = new AtomicLong();
  private static final AtomicLong activeBorrowed = new AtomicLong();
  private static final AtomicLong doubleReleaseRejected = new AtomicLong();
  private static final AtomicLong leaseTimeouts = new AtomicLong();

  public static final class Lease implements AutoCloseable {
    private final ArenaPacketPool owner;
    private final int[][] buffer;
    private final int slotIndex;
    private final long generation;
    private final AtomicBoolean released = new AtomicBoolean(false);

    private Lease(ArenaPacketPool owner, int[][] buffer, int slotIndex, long generation) {
      this.owner = owner;
      this.buffer = buffer;
      this.slotIndex = slotIndex;
      this.generation = generation;
    }

    public int[][] buffer() {
      return buffer;
    }

    @Override
    public void close() {
      if (!released.compareAndSet(false, true)) {
        return;
      }
      owner.releaseSlotByGeneration(slotIndex, generation, false);
    }
  }

  public ArenaPacketPool(int slots, int tracks, int fields) {
    this(slots, tracks, fields, System::nanoTime);
  }

  public ArenaPacketPool(int slots, int tracks, int fields, LongSupplier nanoClock) {
    if (slots < 1 || slots > 512 || tracks < 1 || tracks > 16 || fields != 11) {
      throw new IllegalArgumentException("bounded replay layout required");
    }
    if (nanoClock == null) {
      throw new IllegalArgumentException("nanoClock must not be null");
    }
    this.nanoClock = nanoClock;
    this.free = new ArrayBlockingQueue<>(slots);
    this.ownedSlots = new int[slots][][];
    this.slotStates = new AtomicLong[slots];
    this.leaseStartNanos = new long[slots];
    this.reportedTimeoutState = new AtomicLong[slots];
    for (int j = 0; j < slots; j++) {
      int[][] slot = new int[tracks][fields];
      ownedSlots[j] = slot;
      slotStates[j] = new AtomicLong(0L);
      reportedTimeoutState[j] = new AtomicLong(-1L);
      free.add(slot);
    }
  }

  private int indexOf(int[][] block) {
    for (int i = 0; i < ownedSlots.length; i++) {
      if (ownedSlots[i] == block) {
        return i;
      }
    }
    return -1;
  }

  private int pollSlotIndex() {
    var block = free.poll();
    if (block == null) { misses.incrementAndGet(); return -1; }
    int idx = indexOf(block);
    if (idx < 0) throw new IllegalStateException("anonymous replay buffer not owned by pool");
    return idx;
  }

  private long markSlotBorrowed(int idx, boolean legacy) {
    long prev = slotStates[idx].get();
    if ((prev & BORROWED_MASK) != 0L) throw new IllegalStateException("anonymous replay buffer already borrowed");
    long nextGen = ((prev >>> 1) + 1L) & GENERATION_MASK;
    long modeBit = legacy ? LEGACY_BORROW_MASK : 0L;
    long nextState = (nextGen << 1) | BORROWED_MASK | modeBit;
    leaseStartNanos[idx] = nanoClock.getAsLong();
    if (!slotStates[idx].compareAndSet(prev, nextState)) throw new IllegalStateException("anonymous replay buffer already borrowed");
    borrows.incrementAndGet();
    instanceActiveBorrowed.incrementAndGet();
    activeBorrowed.incrementAndGet();
    return nextGen;
  }

  private void releaseSlotByGeneration(int idx, long generation, boolean throwOnMismatch) {
    long expectedBorrowed = (generation << 1) | BORROWED_MASK;
    long expectedFree = nextFreeState(generation);
    if (!slotStates[idx].compareAndSet(expectedBorrowed, expectedFree)) {
      recordRejectedDoubleRelease();
      if (throwOnMismatch) throw new IllegalStateException("anonymous replay lease generation mismatch");
      return;
    }
    completeRelease(idx, ownedSlots[idx]);
  }

  public int[][] bufferOf(long token) {
    if (token < 0L) {
      throw new IllegalArgumentException("invalid arena lease token");
    }
    int idx = slotIndexOf(token);
    if (idx < 0 || idx >= ownedSlots.length) {
      throw new IllegalArgumentException("invalid arena lease token");
    }
    long expectedState = (generationOf(token) << 1) | 1L;
    if (slotStates[idx].get() != expectedState) {
      throw new IllegalStateException("arena lease token expired or released");
    }
    return ownedSlots[idx];
  }

  public boolean releaseToken(long token) {
    if (token < 0L) {
      recordRejectedDoubleRelease();
      return false;
    }
    int idx = slotIndexOf(token);
    if (idx < 0 || idx >= ownedSlots.length) {
      recordRejectedDoubleRelease();
      return false;
    }
    long generation = generationOf(token);
    long expectedState = (generation << 1) | 1L;
    if (!slotStates[idx].compareAndSet(expectedState, nextFreeState(generation))) {
      recordRejectedDoubleRelease();
      return false;
    }
    completeRelease(idx, ownedSlots[idx]);
    return true;
  }

  /**
   * Borrows a pooled frame buffer without a generation token.
   *
   * @deprecated Tokenless borrow/release reuses {@code int[][]} object identity and cannot prevent
   *     same-mode ABA hijacking when two tokenless callers share a slot. Use {@link
   *     #tryBorrowToken()}/{@link #releaseToken(long)} or {@link #tryBorrowLease()}/{@link
   *     #release(Lease)} for new code and when migrating legacy callers such as {@code
   *     DojoReplayCapture}.
   */
  @Deprecated(forRemoval = false)
  public int[][] tryBorrow() {
    int idx = pollSlotIndex();
    if (idx < 0) {
      return null;
    }
    markSlotBorrowed(idx, true);
    return ownedSlots[idx];
  }

  public Lease tryBorrowLease() {
    int idx = pollSlotIndex();
    if (idx < 0) return null;
    return new Lease(this, ownedSlots[idx], idx, markSlotBorrowed(idx, false));
  }

  private static long encodeToken(int slotIndex, long generation) {
    return ((generation & GENERATION_MASK) << SLOT_BITS) | (slotIndex & SLOT_MASK);
  }

  private static int slotIndexOf(long token) {
    return (int) (token & SLOT_MASK);
  }

  private static long generationOf(long token) {
    return token >>> SLOT_BITS;
  }

  private static long nextFreeState(long generation) {
    return ((generation + 1L) & GENERATION_MASK) << 1;
  }

  private static void clearBlock(int[][] block) {
    for (int[] track : block) {
      Arrays.fill(track, 0);
    }
  }

  private void recordRejectedDoubleRelease() {
    instanceDoubleReleaseRejected.incrementAndGet();
    doubleReleaseRejected.incrementAndGet();
  }

  private void completeRelease(int idx, int[][] block) {
    clearBlock(block);
    leaseStartNanos[idx] = 0L;
    instanceActiveBorrowed.decrementAndGet();
    activeBorrowed.decrementAndGet();
    if (!free.offer(block)) {
      throw new IllegalStateException("anonymous replay buffer queue overflow");
    }
  }

  public long tryBorrowToken() {
    int idx = pollSlotIndex();
    if (idx < 0) {
      return -1L;
    }
    return encodeToken(idx, markSlotBorrowed(idx, false));
  }

  /**
   * Releases a pooled frame buffer previously borrowed via {@link #tryBorrow()}.
   *
   * @deprecated Tokenless borrow/release reuses {@code int[][]} object identity and cannot prevent
   *     same-mode ABA hijacking among tokenless callers. Slots borrowed via {@link
   *     #tryBorrowToken()} or {@link #tryBorrowLease()} are isolated and cannot be released through
   *     this method. Use {@link #releaseToken(long)} or {@link #release(Lease)} for new code and
   *     when migrating legacy callers such as {@code DojoReplayCapture}.
   */
  @Deprecated(forRemoval = false)
  public void release(int[][] block) {
    if (block == null) {
      throw new IllegalArgumentException("anonymous replay buffer must not be null");
    }
    int idx = indexOf(block);
    if (idx < 0) {
      throw new IllegalArgumentException("anonymous replay buffer not owned by pool");
    }
    long state = slotStates[idx].get();
    if ((state & BORROWED_MASK) == 0L) {
      recordRejectedDoubleRelease();
      throw new IllegalStateException("anonymous replay buffer returned twice");
    }
    if ((state & LEGACY_BORROW_MASK) == 0L) {
      recordRejectedDoubleRelease();
      throw new IllegalStateException("anonymous replay buffer held by generation-guarded lease");
    }
    long nextState = nextFreeState((state >>> 1) & GENERATION_MASK);
    if (!slotStates[idx].compareAndSet(state, nextState)) {
      recordRejectedDoubleRelease();
      throw new IllegalStateException("anonymous replay buffer returned twice");
    }
    completeRelease(idx, block);
  }

  public int scanExpiredLeases(long timeoutNanos) {
    if (timeoutNanos < 0L) {
      throw new IllegalArgumentException("timeoutNanos must be non-negative");
    }
    long now = nanoClock.getAsLong();
    int expired = 0;
    for (int i = 0; i < slotStates.length; i++) {
      long state = slotStates[i].get();
      if ((state & BORROWED_MASK) == 0L) {
        continue;
      }
      long start = leaseStartNanos[i];
      if (slotStates[i].get() != state || now - start <= timeoutNanos) {
        continue;
      }
      expired++;
      long reported = reportedTimeoutState[i].get();
      if (reported != state && reportedTimeoutState[i].compareAndSet(reported, state)) {
        instanceLeaseTimeouts.incrementAndGet();
        leaseTimeouts.incrementAndGet();
      }
    }
    return expired;
  }

  public int capacity() {
    return ownedSlots.length;
  }

  public int activeLeases() {
    return instanceActiveBorrowed.get();
  }

  public long rejectedDoubleReleases() {
    return instanceDoubleReleaseRejected.get();
  }

  public long expiredLeaseCount() {
    return instanceLeaseTimeouts.get();
  }

  public void release(Lease lease) {
    if (lease == null) {
      throw new IllegalArgumentException("anonymous replay lease must not be null");
    }
    if (lease.owner != this) {
      throw new IllegalArgumentException("anonymous replay lease not owned by pool");
    }
    if (!lease.released.compareAndSet(false, true)) {
      recordRejectedDoubleRelease();
      throw new IllegalStateException("anonymous replay lease already released");
    }
    releaseSlotByGeneration(lease.slotIndex, lease.generation, true);
  }

  public static long borrows() {
    return borrows.get();
  }

  public static long misses() {
    return misses.get();
  }

  public static long activeBorrowed() {
    return activeBorrowed.get();
  }

  public static long doubleReleaseRejected() {
    return doubleReleaseRejected.get();
  }

  public static long leaseTimeouts() {
    return leaseTimeouts.get();
  }
}
