/* 【模块职责】为好友上下线与备注变更广播提供每角色滑动冷却消抖与尾部状态合并。
 * 【上游入口与下游输出】L020FriendMentorPushModule 调入；冷却窗内合并抖动，窗口末重检零信任并下发最终态。
 * 【线程模型与不变量】按 DebounceKey 在 ConcurrentHashMap.compute 内原子更新；支持注入 Clock 实现确定性测试。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整窗口或尾部合并规则后运行 L020FriendPrivacyAndStormTest。
 */

package org.jfzr.expansion.l020;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

public final class L020BroadcastDebouncer {
  public static final Duration DEFAULT_COOLDOWN = Duration.ofSeconds(10);

  public record DebounceKey(String actorKey, String targetScope, long targetId, String category) {}

  private record PendingDelivery(
      String stateSignature, BooleanSupplier recheckAllowed, Runnable deliverAction) {}

  private static final class WindowSlot {
    long cooldownUntilMillis;
    String lastEmittedSignature;
    PendingDelivery pending;
  }

  private final Clock clock;
  private final long cooldownMillis;
  private final Runnable onSuppressed;
  private final ConcurrentHashMap<DebounceKey, WindowSlot> slots = new ConcurrentHashMap<>();

  public L020BroadcastDebouncer(Clock clock, Duration cooldown, Runnable onSuppressed) {
    this.clock = clock == null ? Clock.systemUTC() : clock;
    Duration effective = cooldown == null ? DEFAULT_COOLDOWN : cooldown;
    if (effective.isNegative()) {
      throw new IllegalArgumentException("Cooldown must not be negative");
    }
    this.cooldownMillis = effective.toMillis();
    this.onSuppressed = onSuppressed == null ? () -> {} : onSuppressed;
  }

  public boolean submit(
      DebounceKey key,
      String stateSignature,
      BooleanSupplier recheckAllowed,
      Runnable deliverAction) {
    long now = clock.millis();
    boolean[] emitNow = {false};
    boolean[] suppressed = {false};
    slots.compute(key, (ignored, slot) -> {
      WindowSlot current = slot == null ? new WindowSlot() : slot;
      if (now >= current.cooldownUntilMillis) {
        current.cooldownUntilMillis = now + cooldownMillis;
        current.lastEmittedSignature = stateSignature;
        current.pending = null;
        emitNow[0] = true;
      } else {
        current.pending = new PendingDelivery(stateSignature, recheckAllowed, deliverAction);
        suppressed[0] = true;
      }
      return current;
    });
    if (suppressed[0]) {
      onSuppressed.run();
      return false;
    }
    if (emitNow[0]) {
      deliverAction.run();
      return true;
    }
    return false;
  }

  public int flushDue() {
    long now = clock.millis();
    List<PendingDelivery> due = new ArrayList<>();
    for (DebounceKey key : slots.keySet()) {
      collectDueSlot(key, now, due);
    }
    int emitted = 0;
    for (PendingDelivery delivery : due) {
      if (delivery.recheckAllowed().getAsBoolean()) {
        delivery.deliverAction().run();
        emitted++;
      }
    }
    return emitted;
  }

  public int pendingCount() {
    int count = 0;
    for (WindowSlot slot : slots.values()) {
      if (slot.pending != null) {
        count++;
      }
    }
    return count;
  }

  public void clear() {
    slots.clear();
  }

  public void removeTarget(String targetScope, long targetId) {
    if (targetScope == null || targetScope.isBlank() || targetId <= 0L) {
      return;
    }
    slots.keySet().removeIf(
        key -> targetScope.equals(key.targetScope()) && key.targetId() == targetId);
  }

  private void collectDueSlot(DebounceKey key, long now, List<PendingDelivery> due) {
    slots.computeIfPresent(key, (ignored, slot) -> {
      if (now < slot.cooldownUntilMillis) {
        return slot;
      }
      PendingDelivery pending = slot.pending;
      slot.pending = null;
      if (pending == null) {
        return now >= slot.cooldownUntilMillis + cooldownMillis ? null : slot;
      }
      if (!Objects.equals(slot.lastEmittedSignature, pending.stateSignature())) {
        slot.lastEmittedSignature = pending.stateSignature();
        slot.cooldownUntilMillis = now + cooldownMillis;
        due.add(pending);
      }
      return slot;
    });
  }
}
