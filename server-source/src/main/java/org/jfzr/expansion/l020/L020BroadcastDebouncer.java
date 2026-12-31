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
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

public final class L020BroadcastDebouncer {
  public static final Duration DEFAULT_COOLDOWN = Duration.ofSeconds(10);
  public static final int DEFAULT_MAX_SLOTS = 16384;

  public record DebounceKey(String actorKey, String targetScope, long targetId, String category) {}

  private record PendingDelivery(
      String stateSignature, BooleanSupplier recheckAllowed, Runnable deliverAction) {}

  private record DueItem(DebounceKey key, PendingDelivery delivery, long dueAtMillis) {}

  private static final class WindowSlot {
    long slotCooldownMillis;
    long cooldownUntilMillis;
    long lastTouchedMillis;
    String lastEmittedSignature;
    PendingDelivery pending;
  }

  private final Clock clock;
  private final long cooldownMillis;
  private final int maxSlots;
  private final Runnable onSuppressed;
  private final ConcurrentHashMap<DebounceKey, WindowSlot> slots = new ConcurrentHashMap<>();
  private final Object capacityLock = new Object();
  private final AtomicLong evictedCount = new AtomicLong();

  public L020BroadcastDebouncer(Clock clock, Duration cooldown, Runnable onSuppressed) {
    this(clock, cooldown, DEFAULT_MAX_SLOTS, onSuppressed);
  }

  public L020BroadcastDebouncer(
      Clock clock, Duration cooldown, int maxSlots, Runnable onSuppressed) {
    this.clock = clock == null ? Clock.systemUTC() : clock;
    Duration effective = cooldown == null ? DEFAULT_COOLDOWN : cooldown;
    if (effective.isNegative()) {
      throw new IllegalArgumentException("Cooldown must not be negative");
    }
    if (maxSlots <= 0) {
      throw new IllegalArgumentException("maxSlots must be positive: " + maxSlots);
    }
    this.cooldownMillis = effective.toMillis();
    this.maxSlots = maxSlots;
    this.onSuppressed = onSuppressed == null ? () -> {} : onSuppressed;
  }

  public boolean submit(
      DebounceKey key,
      String stateSignature,
      BooleanSupplier recheckAllowed,
      Runnable deliverAction) {
    return submitWithCooldown(key, null, stateSignature, recheckAllowed, deliverAction);
  }

  public boolean submitWithCooldown(
      DebounceKey key,
      Duration customCooldown,
      String stateSignature,
      BooleanSupplier recheckAllowed,
      Runnable deliverAction) {
    if (key == null || deliverAction == null) {
      throw new IllegalArgumentException("DebounceKey and deliverAction must not be null");
    }
    long effectiveCooldownMillis = cooldownMillis;
    if (customCooldown != null) {
      if (customCooldown.isNegative()) {
        throw new IllegalArgumentException("Custom cooldown must not be negative");
      }
      effectiveCooldownMillis = customCooldown.toMillis();
    }
    BooleanSupplier effectiveRecheck = recheckAllowed == null ? () -> true : recheckAllowed;
    long now = clock.millis();
    boolean[] emitNow = {false};
    boolean[] suppressed = {false};
    long finalCooldownMillis = effectiveCooldownMillis;

    if (!slots.containsKey(key) && slots.size() >= maxSlots) {
      synchronized (capacityLock) {
        if (!slots.containsKey(key)) {
          ensureCapacityForInsert(now);
          updateSlot(
              key,
              now,
              finalCooldownMillis,
              stateSignature,
              effectiveRecheck,
              deliverAction,
              emitNow,
              suppressed);
        } else {
          updateSlot(
              key,
              now,
              finalCooldownMillis,
              stateSignature,
              effectiveRecheck,
              deliverAction,
              emitNow,
              suppressed);
        }
      }
    } else {
      updateSlot(
          key,
          now,
          finalCooldownMillis,
          stateSignature,
          effectiveRecheck,
          deliverAction,
          emitNow,
          suppressed);
    }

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
    List<DueItem> due = new ArrayList<>();
    for (DebounceKey key : slots.keySet()) {
      collectDueSlot(key, now, due);
    }
    int emitted = 0;
    for (DueItem item : due) {
      if (item.delivery().recheckAllowed().getAsBoolean()) {
        item.delivery().deliverAction().run();
        slots.computeIfPresent(item.key(), (ignored, slot) -> {
          slot.lastEmittedSignature = item.delivery().stateSignature();
          slot.cooldownUntilMillis = item.dueAtMillis() + slot.slotCooldownMillis;
          slot.lastTouchedMillis = item.dueAtMillis();
          return slot;
        });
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

  public int slotCount() {
    return slots.size();
  }

  public int maxSlots() {
    return maxSlots;
  }

  public long evictedCount() {
    return evictedCount.get();
  }

  public void clear() {
    slots.clear();
  }

  private void updateSlot(
      DebounceKey key,
      long now,
      long effectiveCooldownMillis,
      String stateSignature,
      BooleanSupplier recheckAllowed,
      Runnable deliverAction,
      boolean[] emitNow,
      boolean[] suppressed) {
    slots.compute(key, (ignored, slot) -> {
      WindowSlot current = slot == null ? new WindowSlot() : slot;
      current.slotCooldownMillis = effectiveCooldownMillis;
      current.lastTouchedMillis = now;
      if (now >= current.cooldownUntilMillis) {
        current.cooldownUntilMillis = now + effectiveCooldownMillis;
        current.lastEmittedSignature = stateSignature;
        current.pending = null;
        emitNow[0] = true;
      } else {
        current.pending = new PendingDelivery(stateSignature, recheckAllowed, deliverAction);
        suppressed[0] = true;
      }
      return current;
    });
  }

  private void ensureCapacityForInsert(long now) {
    if (slots.size() < maxSlots) {
      return;
    }
    for (Map.Entry<DebounceKey, WindowSlot> entry : slots.entrySet()) {
      WindowSlot slot = entry.getValue();
      if (slot.pending == null && now >= slot.cooldownUntilMillis + slot.slotCooldownMillis) {
        if (slots.remove(entry.getKey(), slot)) {
          evictedCount.incrementAndGet();
        }
      }
    }
    while (slots.size() >= maxSlots) {
      DebounceKey victimKey = null;
      WindowSlot victimSlot = null;
      for (Map.Entry<DebounceKey, WindowSlot> entry : slots.entrySet()) {
        WindowSlot candidate = entry.getValue();
        if (victimSlot == null || isBetterEvictionCandidate(candidate, victimSlot)) {
          victimKey = entry.getKey();
          victimSlot = candidate;
        }
      }
      if (victimKey == null) {
        break;
      }
      if (slots.remove(victimKey, victimSlot)) {
        evictedCount.incrementAndGet();
      }
    }
  }

  private static boolean isBetterEvictionCandidate(WindowSlot candidate, WindowSlot current) {
    boolean candidateIdle = candidate.pending == null;
    boolean currentIdle = current.pending == null;
    if (candidateIdle != currentIdle) {
      return candidateIdle;
    }
    if (candidate.cooldownUntilMillis != current.cooldownUntilMillis) {
      return candidate.cooldownUntilMillis < current.cooldownUntilMillis;
    }
    return candidate.lastTouchedMillis < current.lastTouchedMillis;
  }

  private void collectDueSlot(DebounceKey key, long now, List<DueItem> due) {
    slots.computeIfPresent(key, (ignored, slot) -> {
      if (now < slot.cooldownUntilMillis) {
        return slot;
      }
      PendingDelivery pending = slot.pending;
      slot.pending = null;
      if (pending == null) {
        return now >= slot.cooldownUntilMillis + slot.slotCooldownMillis ? null : slot;
      }
      if (!Objects.equals(slot.lastEmittedSignature, pending.stateSignature())) {
        due.add(new DueItem(key, pending, now));
      }
      return slot;
    });
  }
}
