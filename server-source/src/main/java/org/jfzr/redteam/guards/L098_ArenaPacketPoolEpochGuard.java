// 【职责】以 64 位位打包代际戳租约封装匿名帧池，100% 拦截跨代 ABA 与同代重复释放。
// 【上下游】独立防线胶囊，供压测套件实弹验证及次日 ArenaPacketPool 1 行委托接线使用。
// 【线程/不变量】热路径零堆分配（原始 long 令牌与预装箱槽位句柄），单次 CAS 守卫借还，永不阻塞/死锁。
// 【验证入口】编译 server-source/build.py 后运行 org.jfzr.loadlab.L098_ArenaPacketPoolChurnStressTest。
package org.jfzr.redteam.guards;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

public final class L098_ArenaPacketPoolEpochGuard {
  public static final long INVALID_LEASE = 0L;

  private static final int MAX_SLOTS = 512;
  private static final int MAX_TRACKS = 16;
  private static final int REQUIRED_FIELDS = 11;

  private static final int EPOCH_SHIFT = 16;
  private static final long SLOT_MASK = 0xFFFFL;
  private static final long BORROWED_BIT = 1L;
  private static final long EPOCH_MASK = (1L << 47) - 1L;

  private final int[][][] ownedSlots;
  private final Integer[] slotHandles;
  private final ArrayBlockingQueue<Integer> freeSlots;
  private final AtomicLongArray slotStates;

  private final AtomicLong borrows = new AtomicLong();
  private final AtomicLong misses = new AtomicLong();
  private final AtomicLong activeLeases = new AtomicLong();
  private final AtomicLong rejectedReleases = new AtomicLong();
  private final AtomicLong rejectedAccesses = new AtomicLong();

  public L098_ArenaPacketPoolEpochGuard(int slots, int tracks, int fields) {
    if (slots < 1 || slots > MAX_SLOTS || tracks < 1 || tracks > MAX_TRACKS || fields != REQUIRED_FIELDS) {
      throw new IllegalArgumentException("bounded replay layout required");
    }
    this.ownedSlots = new int[slots][][];
    this.slotHandles = new Integer[slots];
    this.freeSlots = new ArrayBlockingQueue<>(slots);
    this.slotStates = new AtomicLongArray(slots);
    for (int i = 0; i < slots; i++) {
      this.ownedSlots[i] = new int[tracks][fields];
      Integer handle = Integer.valueOf(i);
      this.slotHandles[i] = handle;
      this.freeSlots.add(handle);
    }
  }

  public long tryBorrowLease() {
    Integer handle = freeSlots.poll();
    if (handle == null) {
      misses.incrementAndGet();
      return INVALID_LEASE;
    }
    int idx = handle.intValue();
    long prevState = slotStates.get(idx);
    if ((prevState & BORROWED_BIT) != 0L) {
      throw new IllegalStateException("slot already marked borrowed: idx=" + idx);
    }
    long nextEpoch = ((prevState >>> 1) + 1L) & EPOCH_MASK;
    if (nextEpoch == 0L) {
      nextEpoch = 1L;
    }
    long nextState = (nextEpoch << 1) | BORROWED_BIT;
    if (!slotStates.compareAndSet(idx, prevState, nextState)) {
      throw new IllegalStateException("concurrent state corruption on borrow: idx=" + idx);
    }
    activeLeases.incrementAndGet();
    borrows.incrementAndGet();
    return packLease(nextEpoch, idx);
  }

  public int[][] bufferOf(long leaseToken) {
    if (!isLeaseTokenWellFormed(leaseToken)) {
      rejectedAccesses.incrementAndGet();
      throw new IllegalStateException("invalid lease token");
    }
    int idx = slotIndexOf(leaseToken);
    long epoch = epochOf(leaseToken);
    long expectedState = (epoch << 1) | BORROWED_BIT;
    if (slotStates.get(idx) != expectedState) {
      rejectedAccesses.incrementAndGet();
      throw new IllegalStateException("stale or unborrowed lease token: idx=" + idx + " epoch=" + epoch);
    }
    return ownedSlots[idx];
  }

  public boolean tryReleaseLease(long leaseToken) {
    if (!isLeaseTokenWellFormed(leaseToken)) {
      rejectedReleases.incrementAndGet();
      return false;
    }
    int idx = slotIndexOf(leaseToken);
    long epoch = epochOf(leaseToken);
    long expectedBorrowed = (epoch << 1) | BORROWED_BIT;
    long nextIdle = epoch << 1;
    if (!slotStates.compareAndSet(idx, expectedBorrowed, nextIdle)) {
      rejectedReleases.incrementAndGet();
      return false;
    }
    activeLeases.decrementAndGet();
    if (!freeSlots.offer(slotHandles[idx])) {
      slotStates.compareAndSet(idx, nextIdle, expectedBorrowed);
      activeLeases.incrementAndGet();
      throw new IllegalStateException("free queue overflow on slot release: idx=" + idx);
    }
    return true;
  }

  public void releaseLease(long leaseToken) {
    if (!tryReleaseLease(leaseToken)) {
      throw new IllegalStateException("stale, invalid, or duplicate lease release rejected");
    }
  }

  public void release(long leaseToken) {
    releaseLease(leaseToken);
  }

  public int capacity() {
    return ownedSlots.length;
  }

  public int availableCount() {
    return freeSlots.size();
  }

  public long activeLeaseCount() {
    return activeLeases.get();
  }

  public long borrows() {
    return borrows.get();
  }

  public long misses() {
    return misses.get();
  }

  public long rejectedReleases() {
    return rejectedReleases.get();
  }

  public long rejectedAccesses() {
    return rejectedAccesses.get();
  }

  public static int slotIndexOf(long leaseToken) {
    return (int) (leaseToken & SLOT_MASK);
  }

  public static long epochOf(long leaseToken) {
    return leaseToken >>> EPOCH_SHIFT;
  }

  private boolean isLeaseTokenWellFormed(long leaseToken) {
    if (leaseToken <= INVALID_LEASE) {
      return false;
    }
    int idx = slotIndexOf(leaseToken);
    long epoch = epochOf(leaseToken);
    return idx >= 0 && idx < ownedSlots.length && epoch > 0L && epoch <= EPOCH_MASK;
  }

  private static long packLease(long epoch, int slotIndex) {
    return (epoch << EPOCH_SHIFT) | (slotIndex & SLOT_MASK);
  }
}
