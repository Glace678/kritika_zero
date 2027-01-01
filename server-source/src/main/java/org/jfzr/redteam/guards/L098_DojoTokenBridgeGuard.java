// 【职责】提供零分配原始 long 令牌有界环形队列与模式位隔离校验，防道场录制跨代 ABA 与跨模式劫持。
// 【上下游】上游供 DojoReplayCapture 与 L098 回归测试调用；下游封装 ArenaPacketPool 代际令牌与租约接口。
// 【线程/不变量】热路径稳态 0 字节堆分配；满池与满队立即非阻塞失败，不阻塞道场权威 tick 线程；支持 END_TOKEN 哨兵。
// 【验证入口】python3 server-source/build.py 后运行 org.jfzr.loadlab.L098_DojoTokenIsolationRegressionTest。
package org.jfzr.redteam.guards;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.jfzr.runtime.p18.ArenaPacketPool;

public final class L098_DojoTokenBridgeGuard {
  public static final long END_TOKEN = Long.MIN_VALUE;
  public static final long INVALID_TOKEN = -1L;
  public static final long GUARDED_MASK = 1L << 62;

  private static final int MAX_QUEUE_CAPACITY = 4096;
  private static final int SLOT_BITS = 16;
  private static final long SLOT_MASK = (1L << SLOT_BITS) - 1L;
  private static final long MODE_IDLE = 0L;
  private static final long MODE_RAW = 1L;
  private static final long MODE_TOKEN_TAG = 2L;

  private final ArenaPacketPool pool;
  private final long[] ring;
  private final ReentrantLock queueLock = new ReentrantLock();
  private final Condition notEmpty = queueLock.newCondition();
  private final Condition notFull = queueLock.newCondition();
  private int head;
  private int tail;
  private int count;

  private final AtomicLongArray slotModes;
  private final AtomicReferenceArray<int[][]> slotRefs;
  private final AtomicReferenceArray<int[][]> activeLeaseBuffers;
  private final AtomicLong crossModeHijackRejected = new AtomicLong();
  private final AtomicLong staleTokenRejected = new AtomicLong();
  private final AtomicLong queueFullDrops = new AtomicLong();

  public L098_DojoTokenBridgeGuard(ArenaPacketPool pool) {
    this(pool, pool == null ? 0 : pool.capacity());
  }

  public L098_DojoTokenBridgeGuard(ArenaPacketPool pool, int queueCapacity) {
    if (pool == null) {
      throw new IllegalArgumentException("arena packet pool must not be null");
    }
    if (queueCapacity < 1 || queueCapacity > MAX_QUEUE_CAPACITY) {
      throw new IllegalArgumentException("bounded queue capacity required: " + queueCapacity);
    }
    int slots = pool.capacity();
    this.pool = pool;
    this.ring = new long[queueCapacity];
    this.slotModes = new AtomicLongArray(slots);
    this.slotRefs = new AtomicReferenceArray<>(slots);
    this.activeLeaseBuffers = new AtomicReferenceArray<>(slots);
  }

  public long borrowGuardedToken() {
    long token = pool.tryBorrowToken();
    if (token < 0L) {
      return INVALID_TOKEN;
    }
    int idx = slotIndexOf(token);
    if (slotRefs.get(idx) == null) {
      slotRefs.set(idx, pool.bufferOf(token));
    }
    slotModes.set(idx, packGuardedTokenMode(generationOf(token)));
    return token;
  }

  public int[][] borrowRaw() {
    long token = pool.tryBorrowToken();
    if (token < 0L) {
      return null;
    }
    int idx = slotIndexOf(token);
    int[][] buf = pool.bufferOf(token);
    if (slotRefs.get(idx) == null) {
      slotRefs.set(idx, buf);
    }
    slotModes.set(idx, MODE_RAW);
    return buf;
  }

  public ArenaPacketPool.Lease borrowGuardedLease() {
    ArenaPacketPool.Lease lease = pool.tryBorrowLease();
    if (lease == null) {
      return null;
    }
    registerActiveLeaseBuffer(lease.buffer());
    return lease;
  }

  public int[][] bufferOf(long token) {
    return pool.bufferOf(token);
  }

  public boolean releaseToken(long token) {
    if (token < 0L) {
      staleTokenRejected.incrementAndGet();
      pool.releaseToken(token);
      return false;
    }
    int idx = slotIndexOf(token);
    if (idx < 0 || idx >= slotModes.length()) {
      staleTokenRejected.incrementAndGet();
      pool.releaseToken(token);
      return false;
    }
    long expected = packGuardedTokenMode(generationOf(token));
    if (!slotModes.compareAndSet(idx, expected, MODE_IDLE)) {
      staleTokenRejected.incrementAndGet();
      pool.releaseToken(token);
      return false;
    }
    return pool.releaseToken(token);
  }

  public void releaseGuardedLease(ArenaPacketPool.Lease lease) {
    if (lease == null) {
      throw new IllegalArgumentException("anonymous replay lease must not be null");
    }
    unregisterActiveLeaseBuffer(lease.buffer());
    pool.release(lease);
  }

  public boolean tryReleaseRaw(int[][] block) {
    if (block == null) {
      throw new IllegalArgumentException("anonymous replay buffer must not be null");
    }
    if (isActiveLeaseBuffer(block)) {
      crossModeHijackRejected.incrementAndGet();
      return false;
    }
    int idx = indexOfKnownSlot(block);
    if (idx < 0) {
      crossModeHijackRejected.incrementAndGet();
      return false;
    }
    long mode = slotModes.get(idx);
    if ((mode & GUARDED_MASK) != 0L) {
      crossModeHijackRejected.incrementAndGet();
      return false;
    }
    if (mode != MODE_RAW || !slotModes.compareAndSet(idx, MODE_RAW, MODE_IDLE)) {
      return false;
    }
    pool.release(block);
    return true;
  }

  public void releaseRaw(int[][] block) {
    if (!tryReleaseRaw(block)) {
      throw new IllegalStateException("cross-mode or invalid raw release rejected");
    }
  }

  public boolean offerToken(long token) {
    validateQueueToken(token);
    queueLock.lock();
    try {
      if (count == ring.length) {
        queueFullDrops.incrementAndGet();
        return false;
      }
      enqueueLocked(token);
      return true;
    } finally {
      queueLock.unlock();
    }
  }

  public boolean offerToken(long token, long timeout, TimeUnit unit) throws InterruptedException {
    validateQueueToken(token);
    if (unit == null) {
      throw new IllegalArgumentException("time unit must not be null");
    }
    long nanos = unit.toNanos(Math.max(0L, timeout));
    queueLock.lockInterruptibly();
    try {
      while (count == ring.length) {
        if (nanos <= 0L) {
          queueFullDrops.incrementAndGet();
          return false;
        }
        nanos = notFull.awaitNanos(nanos);
      }
      enqueueLocked(token);
      return true;
    } finally {
      queueLock.unlock();
    }
  }

  public long pollToken() {
    queueLock.lock();
    try {
      if (count == 0) {
        return INVALID_TOKEN;
      }
      return dequeueLocked();
    } finally {
      queueLock.unlock();
    }
  }

  public long takeToken() throws InterruptedException {
    queueLock.lockInterruptibly();
    try {
      while (count == 0) {
        notEmpty.await();
      }
      return dequeueLocked();
    } finally {
      queueLock.unlock();
    }
  }

  public int drainQueuedTokens() {
    int released = 0;
    for (long token = pollToken(); token != INVALID_TOKEN; token = pollToken()) {
      if (token != END_TOKEN && releaseToken(token)) {
        released++;
      }
    }
    return released;
  }

  public boolean isSlotGuarded(int slotIndex) {
    if (slotIndex < 0 || slotIndex >= slotModes.length()) {
      return false;
    }
    return (slotModes.get(slotIndex) & GUARDED_MASK) != 0L;
  }

  public int queuedCount() {
    queueLock.lock();
    try {
      return count;
    } finally {
      queueLock.unlock();
    }
  }

  public int queueCapacity() {
    return ring.length;
  }

  public ArenaPacketPool pool() {
    return pool;
  }

  public long crossModeHijackRejected() {
    return crossModeHijackRejected.get();
  }

  public long staleTokenRejected() {
    return staleTokenRejected.get();
  }

  public long queueFullDrops() {
    return queueFullDrops.get();
  }

  public static int slotIndexOf(long token) {
    return (int) (token & SLOT_MASK);
  }

  public static long generationOf(long token) {
    return token >>> SLOT_BITS;
  }

  private static long packGuardedTokenMode(long generation) {
    return GUARDED_MASK | (generation << 2) | MODE_TOKEN_TAG;
  }

  private static void validateQueueToken(long token) {
    if (token != END_TOKEN && token < 0L) {
      throw new IllegalArgumentException("queue token must be non-negative or END_TOKEN");
    }
  }

  private void enqueueLocked(long token) {
    ring[tail] = token;
    tail++;
    if (tail == ring.length) {
      tail = 0;
    }
    count++;
    notEmpty.signal();
  }

  private long dequeueLocked() {
    long token = ring[head];
    head++;
    if (head == ring.length) {
      head = 0;
    }
    count--;
    notFull.signal();
    return token;
  }

  private void registerActiveLeaseBuffer(int[][] buf) {
    for (int i = 0; i < activeLeaseBuffers.length(); i++) {
      if (activeLeaseBuffers.compareAndSet(i, null, buf)) {
        return;
      }
    }
    throw new IllegalStateException("active lease tracker table full");
  }

  private void unregisterActiveLeaseBuffer(int[][] buf) {
    for (int i = 0; i < activeLeaseBuffers.length(); i++) {
      if (activeLeaseBuffers.get(i) == buf) {
        activeLeaseBuffers.compareAndSet(i, buf, null);
        return;
      }
    }
  }

  private boolean isActiveLeaseBuffer(int[][] buf) {
    for (int i = 0; i < activeLeaseBuffers.length(); i++) {
      if (activeLeaseBuffers.get(i) == buf) {
        return true;
      }
    }
    return false;
  }

  private int indexOfKnownSlot(int[][] buf) {
    for (int i = 0; i < slotRefs.length(); i++) {
      if (slotRefs.get(i) == buf) {
        return i;
      }
    }
    return -1;
  }
}
