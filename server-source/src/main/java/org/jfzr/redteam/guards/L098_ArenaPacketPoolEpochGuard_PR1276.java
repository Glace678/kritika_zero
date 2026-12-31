// 【职责】提供基于无锁有界环与 64 位纪元租约令牌的 O(1) 帧缓冲池及固定键容量遥测胶囊。
// 【上下游】独立于 ArenaPacketPool 与 RuntimeTelemetry，供压测与次日固定键遥测接线复用。
// 【线程/不变量】无锁 MPMC 环零堆分配；满池即刻返回无效哨兵；available + in_use == capacity 恒成立。
// 【验证入口】编译 server-source/build.py 后运行 org.jfzr.loadlab.L098_ArenaPacketPoolChurnStressTest_PR1276。
package org.jfzr.redteam.guards;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

public final class L098_ArenaPacketPoolEpochGuard_PR1276 {
  public static final long INVALID_TOKEN = 0L;
  public static final String KEY_CAPACITY = "capacity";
  public static final String KEY_AVAILABLE = "available";
  public static final String KEY_IN_USE = "in_use";
  public static final String KEY_BORROWS = "borrows";
  public static final String KEY_MISSES = "misses";
  public static final String KEY_DOUBLE_FREE_REJECTED = "double_free_rejected";
  public static final String KEY_ABA_REJECTED = "aba_rejected";

  private static final int MAX_SLOTS = 512;
  private static final int MAX_TRACKS = 16;
  private static final int REQUIRED_FIELDS = 11;
  private static final long SLOT_MASK = 0xFFFFL;
  private static final long EPOCH_MASK = 0x7FFF_FFFF_FFFFL;
  private static final int DEQUEUE_CURSOR_INDEX = 0;
  private static final int ENQUEUE_CURSOR_INDEX = 16;
  private static final int CURSOR_ARRAY_SIZE = 32;

  private static volatile L098_ArenaPacketPoolEpochGuard_PR1276 telemetrySource;

  private final int capacity;
  private final int ringCapacity;
  private final int ringMask;
  private final int[][][] ownedSlots;
  private final int[] ringSlots;
  private final AtomicLongArray ringSeq;
  private final AtomicLongArray cursors;
  private final AtomicLongArray slotStates;
  private final LongAdder borrows = new LongAdder();
  private final LongAdder releases = new LongAdder();
  private final LongAdder misses = new LongAdder();
  private final LongAdder doubleFreeRejected = new LongAdder();
  private final LongAdder abaRejected = new LongAdder();

  public L098_ArenaPacketPoolEpochGuard_PR1276(int slots, int tracks, int fields) {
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
    int highest = Integer.highestOneBit(value - 1);
    return value == 1 ? 1 : highest << 1;
  }

  public static int slotIndexOf(long token) {
    return (int) (token & SLOT_MASK);
  }

  public static long epochOf(long token) {
    return token >>> 16;
  }

  public static void bindTelemetrySource(L098_ArenaPacketPoolEpochGuard_PR1276 guard) {
    telemetrySource = guard;
  }

  public static void appendFixedTelemetry(Map<String, Object> target) {
    L098_ArenaPacketPoolEpochGuard_PR1276 guard = telemetrySource;
    if (guard == null) {
      putZeroTelemetry(target);
      return;
    }
    Map<String, Long> snap = guard.snapshot();
    target.put("anonymous_pool_capacity", snap.get(KEY_CAPACITY));
    target.put("anonymous_pool_available", snap.get(KEY_AVAILABLE));
    target.put("anonymous_pool_in_use", snap.get(KEY_IN_USE));
    target.put("anonymous_pool_borrows", snap.get(KEY_BORROWS));
    target.put("anonymous_pool_misses", snap.get(KEY_MISSES));
    target.put("anonymous_pool_double_free_rejected", snap.get(KEY_DOUBLE_FREE_REJECTED));
    target.put("anonymous_pool_aba_rejected", snap.get(KEY_ABA_REJECTED));
  }

  private static void putZeroTelemetry(Map<String, Object> target) {
    target.put("anonymous_pool_capacity", 0L);
    target.put("anonymous_pool_available", 0L);
    target.put("anonymous_pool_in_use", 0L);
    target.put("anonymous_pool_borrows", 0L);
    target.put("anonymous_pool_misses", 0L);
    target.put("anonymous_pool_double_free_rejected", 0L);
    target.put("anonymous_pool_aba_rejected", 0L);
  }

  public int capacity() {
    return capacity;
  }

  public int ringCapacity() {
    return ringCapacity;
  }

  public long tryBorrow() {
    int slotIdx = dequeueSlot();
    if (slotIdx < 0) {
      misses.increment();
      return INVALID_TOKEN;
    }
    long nextEpoch = markBorrowed(slotIdx);
    borrows.increment();
    return (nextEpoch << 16) | (slotIdx & SLOT_MASK);
  }

  public int[][] bufferFor(long token) {
    if (token <= INVALID_TOKEN) {
      throw new IllegalStateException("invalid replay lease token");
    }
    int slotIdx = slotIndexOf(token);
    if (slotIdx < 0 || slotIdx >= capacity) {
      throw new IllegalStateException("replay lease slot out of bounds");
    }
    long expectedState = (epochOf(token) << 1) | 1L;
    if (slotStates.get(slotIdx) != expectedState) {
      throw new IllegalStateException("replay lease token expired or already released");
    }
    return ownedSlots[slotIdx];
  }

  public boolean release(long token) {
    if (token <= INVALID_TOKEN) {
      abaRejected.increment();
      return false;
    }
    int slotIdx = slotIndexOf(token);
    long tokenEpoch = epochOf(token);
    if (slotIdx < 0 || slotIdx >= capacity || tokenEpoch <= 0L) {
      abaRejected.increment();
      return false;
    }
    return releaseValidated(slotIdx, tokenEpoch);
  }

  private boolean releaseValidated(int slotIdx, long tokenEpoch) {
    while (true) {
      long state = slotStates.get(slotIdx);
      boolean isBorrowed = (state & 1L) != 0L;
      long currentEpoch = state >>> 1;
      if (currentEpoch != tokenEpoch) {
        abaRejected.increment();
        return false;
      }
      if (!isBorrowed) {
        doubleFreeRejected.increment();
        return false;
      }
      if (slotStates.compareAndSet(slotIdx, state, currentEpoch << 1)) {
        enqueueSlot(slotIdx);
        releases.increment();
        return true;
      }
    }
  }

  private long markBorrowed(int slotIdx) {
    long prevState = slotStates.get(slotIdx);
    if ((prevState & 1L) != 0L) {
      throw new IllegalStateException("slot already marked borrowed");
    }
    long nextEpoch = ((prevState >>> 1) + 1L) & EPOCH_MASK;
    if (nextEpoch == 0L) {
      nextEpoch = 1L;
    }
    long nextState = (nextEpoch << 1) | 1L;
    if (!slotStates.compareAndSet(slotIdx, prevState, nextState)) {
      throw new IllegalStateException("concurrent ownership violation on free slot");
    }
    return nextEpoch;
  }

  private int dequeueSlot() {
    int spins = 0;
    while (true) {
      long pos = cursors.get(DEQUEUE_CURSOR_INDEX);
      int cellIdx = (int) (pos & ringMask);
      long seq = ringSeq.get(cellIdx);
      long dif = seq - (pos + 1L);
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
      long seq = ringSeq.get(cellIdx);
      long dif = seq - pos;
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

  public Map<String, Long> snapshot() {
    long totalBorrows = borrows.sum();
    long totalReleases = releases.sum();
    long inUseCount = Math.max(0L, Math.min(capacity, totalBorrows - totalReleases));
    long availableCount = capacity - inUseCount;
    Map<String, Long> out = new LinkedHashMap<>(16);
    out.put(KEY_CAPACITY, (long) capacity);
    out.put(KEY_AVAILABLE, availableCount);
    out.put(KEY_IN_USE, inUseCount);
    out.put(KEY_BORROWS, totalBorrows);
    out.put(KEY_MISSES, misses.sum());
    out.put(KEY_DOUBLE_FREE_REJECTED, doubleFreeRejected.sum());
    out.put(KEY_ABA_REJECTED, abaRejected.sum());
    return Collections.unmodifiableMap(out);
  }
}
