// 【职责】在录制开始时一次分配有限的匿名帧缓冲。归还后可由另一帧重用。
// 【上下游】权威道场所有者以 tryBorrow 取空块；单独的编码线程写完后归还。
// 【不变量】不等待队列可用，不临时分配替代块；池满不拖慢/重放战斗。
// 【修改指南】不要把密码、原始网络消息或角色身份放入用于匿名回放的缓冲。
package org.jfzr.runtime.p18;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class ArenaPacketPool {
  private static final long BORROWED_MASK = 1L;
  private static final long GENERATION_MASK = 0x7FFF_FFFF_FFFF_FFFFL;

  private final ArrayBlockingQueue<int[][]> free;
  private final int[][][] ownedSlots;
  private final AtomicLong[] slotStates;
  private static final AtomicLong borrows = new AtomicLong(), misses = new AtomicLong();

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
    if (slots < 1 || slots > 512 || tracks < 1 || tracks > 16 || fields != 11) {
      throw new IllegalArgumentException("bounded replay layout required");
    }
    free = new ArrayBlockingQueue<>(slots);
    ownedSlots = new int[slots][][];
    slotStates = new AtomicLong[slots];
    for (int j = 0; j < slots; j++) {
      int[][] slot = new int[tracks][fields];
      ownedSlots[j] = slot;
      slotStates[j] = new AtomicLong(0L);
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
    if (block == null) {
      misses.incrementAndGet();
      return -1;
    }
    int idx = indexOf(block);
    if (idx < 0) {
      throw new IllegalStateException("anonymous replay buffer not owned by pool");
    }
    return idx;
  }

  private long markSlotBorrowed(int idx) {
    long prev = slotStates[idx].get();
    if ((prev & BORROWED_MASK) != 0L) {
      throw new IllegalStateException("anonymous replay buffer already borrowed");
    }
    long nextGen = ((prev >>> 1) + 1L) & GENERATION_MASK;
    long nextState = (nextGen << 1) | BORROWED_MASK;
    if (!slotStates[idx].compareAndSet(prev, nextState)) {
      throw new IllegalStateException("anonymous replay buffer already borrowed");
    }
    borrows.incrementAndGet();
    return nextGen;
  }

  private void releaseSlotByGeneration(int idx, long generation, boolean throwOnMismatch) {
    long expectedBorrowed = (generation << 1) | BORROWED_MASK;
    long expectedFree = generation << 1;
    if (!slotStates[idx].compareAndSet(expectedBorrowed, expectedFree)) {
      if (throwOnMismatch) {
        throw new IllegalStateException("anonymous replay lease generation mismatch");
      }
      return;
    }
    if (!free.offer(ownedSlots[idx])) {
      slotStates[idx].compareAndSet(expectedFree, expectedBorrowed);
      throw new IllegalStateException("anonymous replay buffer returned twice");
    }
  }

  public int[][] tryBorrow() {
    int idx = pollSlotIndex();
    if (idx < 0) {
      return null;
    }
    markSlotBorrowed(idx);
    return ownedSlots[idx];
  }

  public Lease tryBorrowLease() {
    int idx = pollSlotIndex();
    if (idx < 0) {
      return null;
    }
    long generation = markSlotBorrowed(idx);
    return new Lease(this, ownedSlots[idx], idx, generation);
  }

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
      throw new IllegalStateException("anonymous replay buffer returned twice");
    }
    long releasedState = state & ~BORROWED_MASK;
    if (!slotStates[idx].compareAndSet(state, releasedState)) {
      throw new IllegalStateException("anonymous replay buffer returned twice");
    }
    if (!free.offer(block)) {
      slotStates[idx].compareAndSet(releasedState, state);
      throw new IllegalStateException("anonymous replay buffer returned twice");
    }
  }

  public void release(Lease lease) {
    if (lease == null) {
      throw new IllegalArgumentException("anonymous replay lease must not be null");
    }
    if (lease.owner != this) {
      throw new IllegalArgumentException("anonymous replay lease not owned by pool");
    }
    if (!lease.released.compareAndSet(false, true)) {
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
}
