/* 【模块职责】提供按角色 ID 维度的进程内 ReentrantLock 串行化锁表与租约释放。
 * 【上游入口与下游输出】L003SkillMigrationEngine 在开启事务前获取租约，支持立即失败或短超时拒单。
 * 【线程模型与不变量】ConcurrentHashMap.compute 原子维护引用计数；同角色严格互斥，空闲条目自动回收零泄漏。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更锁表策略后必须运行 L003SkillRefundAndConcurrencyTest 核验 32 线程并发与零泄漏。
 */

package org.jfzr.expansion.l003;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

public final class L003CharacterLockTable {
  private final ConcurrentHashMap<Long, LockEntry> locks = new ConcurrentHashMap<>();

  public LockLease tryAcquire(long characterId) {
    return tryAcquire(characterId, 0L);
  }

  public LockLease tryAcquire(long characterId, long timeoutMs) {
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Invalid characterId: " + characterId);
    }
    if (timeoutMs < 0L) {
      throw new IllegalArgumentException("Negative lock timeout: " + timeoutMs);
    }
    LockEntry entry = retainEntry(characterId);
    boolean acquired = false;
    try {
      acquired = acquireLock(entry.lock, timeoutMs);
      if (!acquired) {
        releaseEntry(characterId, entry);
        return null;
      }
      return new LockLease(this, characterId, entry);
    } catch (RuntimeException | Error failure) {
      if (acquired) {
        entry.lock.unlock();
      }
      releaseEntry(characterId, entry);
      throw failure;
    }
  }

  public int activeLockCount() {
    return locks.size();
  }

  private LockEntry retainEntry(long characterId) {
    return locks.compute(
        characterId,
        (ignored, existing) -> {
          LockEntry entry = existing != null ? existing : new LockEntry();
          entry.refs++;
          return entry;
        });
  }

  private void releaseEntry(long characterId, LockEntry target) {
    locks.compute(
        characterId,
        (ignored, existing) -> {
          if (existing != target) {
            return existing;
          }
          existing.refs--;
          return existing.refs == 0 ? null : existing;
        });
  }

  private static boolean acquireLock(ReentrantLock lock, long timeoutMs) {
    if (timeoutMs == 0L) {
      return lock.tryLock();
    }
    try {
      return lock.tryLock(timeoutMs, TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private static final class LockEntry {
    final ReentrantLock lock = new ReentrantLock();
    int refs;
  }

  public static final class LockLease implements AutoCloseable {
    private final L003CharacterLockTable table;
    private final long characterId;
    private final LockEntry entry;
    private final AtomicBoolean released = new AtomicBoolean(false);

    private LockLease(L003CharacterLockTable table, long characterId, LockEntry entry) {
      this.table = table;
      this.characterId = characterId;
      this.entry = entry;
    }

    public long characterId() {
      return characterId;
    }

    @Override
    public void close() {
      if (released.compareAndSet(false, true)) {
        try {
          entry.lock.unlock();
        } finally {
          table.releaseEntry(characterId, entry);
        }
      }
    }
  }
}
