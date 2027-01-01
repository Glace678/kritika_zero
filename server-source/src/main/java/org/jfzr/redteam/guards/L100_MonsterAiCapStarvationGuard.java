// 【模块职责】提供零冲突怪物 AI 容量上限防饥饿胶囊，在满载前驱逐死亡实体并输出只读槽位诊断快照。
// 【上游入口与下游输出】供怪物注册前与房间休眠清理调用；下游仅调用 MonsterAiScheduler 公开查询、注册与注销接口。
// 【线程模型与不变量】先在单怪锁内读取 isDead() 再释放锁调用 unregister，绝不误删存活实体，且与调度器锁顺序无死锁风险。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后须运行 L100_MonsterAiCapStarvationTest 验证满载保护、万轮刷新零拒收与并发幂等。
package org.jfzr.redteam.guards;

import java.util.Collection;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-conflict dead-entity eviction and capacity self-healing guard for
 * {@link MonsterAiScheduler}. Reclaims dead {@link MonsterAiBrain} slots before
 * {@code maxActors} rejection triggers while preserving overload protection when
 * all slots hold living actors.
 */
public final class L100_MonsterAiCapStarvationGuard {
  private static final Logger log =
      LoggerFactory.getLogger(L100_MonsterAiCapStarvationGuard.class);

  private L100_MonsterAiCapStarvationGuard() {}

  /**
   * Read-only diagnostic snapshot of {@link MonsterAiScheduler} slot usage.
   */
  public record SlotBudgetSnapshot(
      int maxActors,
      int totalBrains,
      int livingBrains,
      int deadBrains,
      int availableSlots) {

    public static final SlotBudgetSnapshot EMPTY = new SlotBudgetSnapshot(0, 0, 0, 0, 0);

    public int reclaimableSlots() {
      return Math.max(0, maxActors - livingBrains);
    }
  }

  /**
   * Registers {@code brain} into {@code scheduler}, first evicting dead zombie
   * brains whenever the scheduler has reached its {@code maxActors} threshold.
   * Living brains are never evicted; if all slots are occupied by living actors,
   * registration still returns {@code false}.
   *
   * @param scheduler target AI scheduler (null-safe)
   * @param brain monster AI brain to register (null-safe)
   * @return {@code true} if registered, {@code false} if rejected or invalid input
   */
  public static boolean registerWithDeadEviction(
      MonsterAiScheduler scheduler, MonsterAiBrain brain) {
    if (scheduler == null || brain == null) {
      return false;
    }
    int serial = brain.serial();
    if (scheduler.brain(serial) != null) {
      return scheduler.register(brain);
    }
    if (scheduler.allBrains().size() >= scheduler.maxActors()) {
      evictDeadBrains(scheduler);
    }
    if (scheduler.register(brain)) {
      return true;
    }
    if (evictDeadBrains(scheduler) > 0) {
      return scheduler.register(brain);
    }
    return false;
  }

  /**
   * Batch-unregisters all dead brains for a room scheduler during room sleep or
   * retirement. Living monsters remain untouched; repeated calls are idempotent.
   *
   * @param scheduler target room AI scheduler (null-safe)
   * @param roomId room identifier for diagnostic logging
   * @return number of dead brains unregistered
   */
  public static int pruneDeadAndRetireRoom(MonsterAiScheduler scheduler, int roomId) {
    if (scheduler == null) {
      return 0;
    }
    int evicted = evictDeadBrains(scheduler);
    if (evicted > 0 && log.isDebugEnabled()) {
      log.debug(
          "[ai][L100] Pruned {} dead MonsterAiBrain entries on room {} retire",
          evicted,
          roomId);
    }
    return evicted;
  }

  /**
   * Scans {@code scheduler.allBrains()} and unregisters every dead brain whose
   * identity still matches the current map entry.
   *
   * @param scheduler target AI scheduler (null-safe)
   * @return number of dead brains unregistered in this pass
   */
  public static int evictDeadBrains(MonsterAiScheduler scheduler) {
    if (scheduler == null) {
      return 0;
    }
    int evicted = 0;
    for (MonsterAiBrain candidate : scheduler.allBrains()) {
      if (tryEvictDeadCandidate(scheduler, candidate)) {
        evicted++;
      }
    }
    return evicted;
  }

  /**
   * Captures a read-only slot budget snapshot of {@code scheduler} for
   * operations monitoring and load-test gate assertions.
   *
   * @param scheduler target AI scheduler (null-safe)
   * @return slot usage breakdown
   */
  public static SlotBudgetSnapshot inspectSlotBudget(MonsterAiScheduler scheduler) {
    if (scheduler == null) {
      return SlotBudgetSnapshot.EMPTY;
    }
    Collection<MonsterAiBrain> snapshot = scheduler.allBrains();
    int living = 0;
    int dead = 0;
    for (MonsterAiBrain brain : snapshot) {
      if (brain == null) {
        continue;
      }
      if (isBrainDead(brain)) {
        dead++;
      } else {
        living++;
      }
    }
    int total = living + dead;
    int maxActors = scheduler.maxActors();
    int available = Math.max(0, maxActors - total);
    return new SlotBudgetSnapshot(maxActors, total, living, dead, available);
  }

  private static boolean tryEvictDeadCandidate(
      MonsterAiScheduler scheduler, MonsterAiBrain candidate) {
    if (candidate == null || !isBrainDead(candidate)) {
      return false;
    }
    int serial = candidate.serial();
    if (scheduler.brain(serial) != candidate) {
      return false;
    }
    return scheduler.unregister(serial) != null;
  }

  private static boolean isBrainDead(MonsterAiBrain brain) {
    synchronized (brain) {
      return brain.isDead();
    }
  }
}
