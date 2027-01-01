// 【职责】以原始 long 纪元令牌、无锁 O(1) 有界环、归还原地清零与全路径双释放遥测统一守护匿名帧池。
// 【上下游】独立零冲突防线胶囊，供实弹契约门禁验证及次日 ArenaPacketPool / RuntimeTelemetry 最小接线复用。
// 【线程/不变量】热路径 0 字节堆分配；释放 CAS 成功后、重入空闲环前原地 Arrays.fill 清零；非法/过期/重复释放 100% 计入拒收计数。
// 【验证入口】python3 server-source/build.py 后运行 org.jfzr.loadlab.L098_ZeroAllocAndScrubContractTest。
package org.jfzr.redteam.guards;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

public final class L098_ZeroAllocScrubbedEpochGuard {
  public static final long INVALID_TOKEN = 0L;

  public static final String KEY_CAPACITY = "anonymous_pool_capacity";
  public static final String KEY_AVAILABLE = "anonymous_pool_available";
  public static final String KEY_IN_USE = "anonymous_pool_in_use";
  public static final String KEY_BORROWS = "anonymous_pool_borrows";
  public static final String KEY_MISSES = "anonymous_pool_misses";
  public static final String KEY_ACTIVE_BORROWED = "pool_active_borrowed";
  public static final String KEY_DOUBLE_RELEASE_REJECTED = "pool_double_release_rejected";
  public static final String KEY_DOUBLE_FREE_REJECTED = "anonymous_pool_double_free_rejected";
  public static final String KEY_ABA_REJECTED = "anonymous_pool_aba_rejected";
  public static final String KEY_INVALID_TOKEN_REJECTED = "anonymous_pool_invalid_token_rejected";

  private static final int MAX_SLOTS = 512;
  private static final int MAX_TRACKS = 16;
  private static final int REQUIRED_FIELDS = 11;

  private static final int EPOCH_SHIFT = 16;
  private static final long SLOT_MASK = 0xFFFFL;
  private static final long BORROWED_BIT = 1L;
  private static final long EPOCH_MASK = (1L << 47) - 1L;

  private static final int DEQUEUE_CURSOR_INDEX = 0;
  private static final int ENQUEUE_CURSOR_INDEX = 16;
  private static final int CURSOR_ARRAY_SIZE = 32;

  private static volatile L098_ZeroAllocScrubbedEpochGuard telemetrySource;

  private final int capacity;
  private final int ringCapacity;
  private final int ringMask;
  private final int[][][] ownedSlots;
  private final int[] ringSlots;
  private final AtomicLongArray ringSeq;
  private final AtomicLongArray cursors;
  private final AtomicLongArray slotStates;

  private final AtomicLong borrows = new AtomicLong();
  private final AtomicLong misses = new AtomicLong();
  private final AtomicLong activeBorrowed = new AtomicLong();
  private final AtomicLong rejectedReleases = new AtomicLong();
  private final AtomicLong doubleFreeRejected = new AtomicLong();
  private final AtomicLong abaRejected = new AtomicLong();
  private final AtomicLong invalidTokenRejected = new AtomicLong();
  private final AtomicLong rejectedAccesses = new AtomicLong();

  public L098_ZeroAllocScrubbedEpochGuard(int slots, int tracks, int fields) {
    if (slots < 1 || slots > MAX_SLOTS || tracks < 1 || tracks > MAX_TRACKS || fields != REQUIRED_FIELDS) {
      throw new IllegalArgumentException("bounded replay layout required");
    }
    this.capacity = slots;
    this.ringCapacity = nextPowerOfTwo(slots);
    this.ringMask = this.ringCapacity - 1;
    this.ownedSlots = new int[slots][tracks][fields];
    this.ringSlots = new int[this.ringCapacity];
    this.ringSeq = new AtomicLongArray(this.ringCapacity);
    this.cursors = new AtomicLongArray(CURSOR_ARRAY_SIZE);
    this.slotStates = new AtomicLongArray(slots);
    for (int i = 0; i < this.ringCapacity; i++) {
      this.ringSeq.set(i, i);
    }
    for (int i = 0; i < slots; i++) {
      enqueueSlot(i);
    }
  }

  private static int nextPowerOfTwo(int value) {
    if (value == 1) {
      return 1;
    }
    return Integer.highestOneBit(value - 1) << 1;
  }

  public static int slotIndexOf(long token) {
    return (int) (token & SLOT_MASK);
  }

  public static long epochOf(long token) {
    return token >>> EPOCH_SHIFT;
  }

  public static void bindTelemetrySource(L098_ZeroAllocScrubbedEpochGuard guard) {
    telemetrySource = guard;
  }

  public static void appendFixedTelemetry(Map<String, Object> target) {
    if (target == null) {
      throw new IllegalArgumentException("telemetry target map must not be null");
    }
    L098_ZeroAllocScrubbedEpochGuard guard = telemetrySource;
    if (guard == null) {
      putZeroTelemetry(target);
      return;
    }
    Map<String, Long> snap = guard.snapshot();
    target.put(KEY_CAPACITY, snap.get(KEY_CAPACITY));
    target.put(KEY_AVAILABLE, snap.get(KEY_AVAILABLE));
    target.put(KEY_IN_USE, snap.get(KEY_IN_USE));
    target.put(KEY_BORROWS, snap.get(KEY_BORROWS));
    target.put(KEY_MISSES, snap.get(KEY_MISSES));
    target.put(KEY_ACTIVE_BORROWED, snap.get(KEY_ACTIVE_BORROWED));
    target.put(KEY_DOUBLE_RELEASE_REJECTED, snap.get(KEY_DOUBLE_RELEASE_REJECTED));
    target.put(KEY_DOUBLE_FREE_REJECTED, snap.get(KEY_DOUBLE_FREE_REJECTED));
    target.put(KEY_ABA_REJECTED, snap.get(KEY_ABA_REJECTED));
    target.put(KEY_INVALID_TOKEN_REJECTED, snap.get(KEY_INVALID_TOKEN_REJECTED));
  }

  private static void putZeroTelemetry(Map<String, Object> target) {
    target.put(KEY_CAPACITY, 0L);
    target.put(KEY_AVAILABLE, 0L);
    target.put(KEY_IN_USE, 0L);
    target.put(KEY_BORROWS, 0L);
    target.put(KEY_MISSES, 0L);
    target.put(KEY_ACTIVE_BORROWED, 0L);
    target.put(KEY_DOUBLE_RELEASE_REJECTED, 0L);
    target.put(KEY_DOUBLE_FREE_REJECTED, 0L);
    target.put(KEY_ABA_REJECTED, 0L);
    target.put(KEY_INVALID_TOKEN_REJECTED, 0L);
  }

  public long tryBorrowToken() {
    int slotIdx = dequeueSlot();
    if (slotIdx < 0) {
      misses.incrementAndGet();
      return INVALID_TOKEN;
    }
    long nextEpoch = markBorrowed(slotIdx);
    activeBorrowed.incrementAndGet();
    borrows.incrementAndGet();
    return (nextEpoch << EPOCH_SHIFT) | (slotIdx & SLOT_MASK);
  }

  public int[][] bufferOf(long token) {
    if (!isTokenWellFormed(token)) {
      rejectedAccesses.incrementAndGet();
      throw new IllegalStateException("invalid arena lease token");
    }
    int slotIdx = slotIndexOf(token);
    long expectedState = (epochOf(token) << 1) | BORROWED_BIT;
    if (slotStates.get(slotIdx) != expectedState) {
      rejectedAccesses.incrementAndGet();
      throw new IllegalStateException("stale or released arena lease token");
    }
    return ownedSlots[slotIdx];
  }

  public boolean releaseToken(long token) {
    if (!isTokenWellFormed(token)) {
      invalidTokenRejected.incrementAndGet();
      rejectedReleases.incrementAndGet();
      return false;
    }
    return releaseValidated(slotIndexOf(token), epochOf(token));
  }

  public void releaseTokenStrict(long token) {
    if (!releaseToken(token)) {
      throw new IllegalStateException("invalid, stale, or duplicate arena lease release rejected");
    }
  }

  private boolean releaseValidated(int slotIdx, long tokenEpoch) {
    while (true) {
      long state = slotStates.get(slotIdx);
      long currentEpoch = state >>> 1;
      if (currentEpoch != tokenEpoch) {
        abaRejected.incrementAndGet();
        rejectedReleases.incrementAndGet();
        return false;
      }
      if ((state & BORROWED_BIT) == 0L) {
        doubleFreeRejected.incrementAndGet();
        rejectedReleases.incrementAndGet();
        return false;
      }
      if (slotStates.compareAndSet(slotIdx, state, currentEpoch << 1)) {
        scrubZero(ownedSlots[slotIdx]);
        activeBorrowed.decrementAndGet();
        enqueueSlot(slotIdx);
        return true;
      }
    }
  }

  private long markBorrowed(int slotIdx) {
    long prevState = slotStates.get(slotIdx);
    if ((prevState & BORROWED_BIT) != 0L) {
      throw new IllegalStateException("slot already marked borrowed: idx=" + slotIdx);
    }
    long nextEpoch = ((prevState >>> 1) + 1L) & EPOCH_MASK;
    if (nextEpoch == 0L) {
      nextEpoch = 1L;
    }
    long nextState = (nextEpoch << 1) | BORROWED_BIT;
    if (!slotStates.compareAndSet(slotIdx, prevState, nextState)) {
      throw new IllegalStateException("concurrent ownership violation on slot: idx=" + slotIdx);
    }
    return nextEpoch;
  }

  private boolean isTokenWellFormed(long token) {
    if (token <= INVALID_TOKEN) {
      return false;
    }
    int slotIdx = slotIndexOf(token);
    long epoch = epochOf(token);
    return slotIdx >= 0 && slotIdx < capacity && epoch > 0L && epoch <= EPOCH_MASK;
  }

  private static void scrubZero(int[][] block) {
    for (int i = 0; i < block.length; i++) {
      int[] row = block[i];
      if (row != null) {
        Arrays.fill(row, 0);
      }
    }
  }

  private int dequeueSlot() {
    int spins = 0;
    while (true) {
      long pos = cursors.get(DEQUEUE_CURSOR_INDEX);
      int cellIdx = (int) (pos & ringMask);
      long dif = ringSeq.get(cellIdx) - (pos + 1L);
      if (dif == 0L) {
        if (cursors.compareAndSet(DEQUEUE_CURSOR_INDEX, pos, pos + 1L)) {
          int slotIdx = ringSlots[cellIdx];
          ringSeq.set(cellIdx, pos + ringCapacity);
          return slotIdx;
        }
      } else if (dif < 0L) {
        if (cursors.get(ENQUEUE_CURSOR_INDEX) <= pos) {
          return -1;
        }
        spins = spinBackoff(spins);
      } else {
        spins = spinBackoff(spins);
      }
    }
  }

  private void enqueueSlot(int slotIdx) {
    int spins = 0;
    while (true) {
      long pos = cursors.get(ENQUEUE_CURSOR_INDEX);
      int cellIdx = (int) (pos & ringMask);
      long dif = ringSeq.get(cellIdx) - pos;
      if (dif == 0L) {
        if (cursors.compareAndSet(ENQUEUE_CURSOR_INDEX, pos, pos + 1L)) {
          ringSlots[cellIdx] = slotIdx;
          ringSeq.set(cellIdx, pos + 1L);
          return;
        }
      } else {
        spins = spinBackoff(spins);
      }
    }
  }

  private static int spinBackoff(int spins) {
    if (spins < 64) {
      Thread.onSpinWait();
      return spins + 1;
    }
    Thread.yield();
    return 0;
  }

  public int capacity() {
    return capacity;
  }

  public long activeBorrowed() {
    return activeBorrowed.get();
  }

  public long available() {
    long inUse = Math.max(0L, Math.min(capacity, activeBorrowed.get()));
    return capacity - inUse;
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

  public long doubleFreeRejected() {
    return doubleFreeRejected.get();
  }

  public long abaRejected() {
    return abaRejected.get();
  }

  public long invalidTokenRejected() {
    return invalidTokenRejected.get();
  }

  public long rejectedAccesses() {
    return rejectedAccesses.get();
  }

  public Map<String, Long> snapshot() {
    long inUse = Math.max(0L, Math.min(capacity, activeBorrowed.get()));
    long avail = capacity - inUse;
    Map<String, Long> out = new LinkedHashMap<>(16);
    out.put(KEY_CAPACITY, (long) capacity);
    out.put(KEY_AVAILABLE, avail);
    out.put(KEY_IN_USE, inUse);
    out.put(KEY_BORROWS, borrows.get());
    out.put(KEY_MISSES, misses.get());
    out.put(KEY_ACTIVE_BORROWED, inUse);
    out.put(KEY_DOUBLE_RELEASE_REJECTED, rejectedReleases.get());
    out.put(KEY_DOUBLE_FREE_REJECTED, doubleFreeRejected.get());
    out.put(KEY_ABA_REJECTED, abaRejected.get());
    out.put(KEY_INVALID_TOKEN_REJECTED, invalidTokenRejected.get());
    return Collections.unmodifiableMap(out);
  }
}
