// 【职责】在录制开始时一次分配有限的匿名帧缓冲。归还后可由另一帧重用。
// 【上下游】权威道场所有者以 tryBorrow 取空块；单独的编码线程写完后归还。
// 【不变量】不等待队列可用，不临时分配替代块；池满不拖慢/重放战斗。
// 【修改指南】不要把密码、原始网络消息或角色身份放入用于匿名回放的缓冲。
package org.jfzr.runtime.p18;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class ArenaPacketPool {
  private final ArrayBlockingQueue<int[][]> free;
  private final int[][][] ownedSlots;
  private final AtomicBoolean[] borrowed;
  private static final AtomicLong borrows = new AtomicLong(), misses = new AtomicLong();

  public ArenaPacketPool(int slots, int tracks, int fields) {
    if (slots < 1 || slots > 512 || tracks < 1 || tracks > 16 || fields != 11) {
      throw new IllegalArgumentException("bounded replay layout required");
    }
    free = new ArrayBlockingQueue<>(slots);
    ownedSlots = new int[slots][][];
    borrowed = new AtomicBoolean[slots];
    for (int j = 0; j < slots; j++) {
      int[][] slot = new int[tracks][fields];
      ownedSlots[j] = slot;
      borrowed[j] = new AtomicBoolean(false);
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

  public int[][] tryBorrow() {
    var block = free.poll();
    if (block == null) {
      misses.incrementAndGet();
      return null;
    }
    int idx = indexOf(block);
    if (idx < 0 || !borrowed[idx].compareAndSet(false, true)) {
      throw new IllegalStateException("anonymous replay buffer already borrowed");
    }
    borrows.incrementAndGet();
    return block;
  }

  public void release(int[][] block) {
    if (block == null) {
      throw new IllegalArgumentException("anonymous replay buffer must not be null");
    }
    int idx = indexOf(block);
    if (idx < 0) {
      throw new IllegalArgumentException("anonymous replay buffer not owned by pool");
    }
    if (!borrowed[idx].compareAndSet(true, false)) {
      throw new IllegalStateException("anonymous replay buffer returned twice");
    }
    if (!free.offer(block)) {
      borrowed[idx].set(true);
      throw new IllegalStateException("anonymous replay buffer returned twice");
    }
  }

  public static long borrows() {
    return borrows.get();
  }

  public static long misses() {
    return misses.get();
  }
}
