/* 【模块职责】维护角色级时装快捷栏一键换装（0x951F）的在途预占租约与正式冷却截止时刻，支持离线清理与容量上限驱逐。
 * 【上游入口与下游输出】由 L015AvatarQuickSlotGuard 在换装前置预占与结果回调中调用，与 RoleDynamicNativeCodec.AvatarQuickSlotCoolTime 语义对齐。
 * 【线程模型与不变量】基于 ConcurrentHashMap.compute 实现原子状态转换；在途租约防并发穿透且带超时上限，仅在成功（Result=0）后转为正式冷却，失败时释放租约且不破坏已提交冷却。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更冷却/租约时长或驱逐策略后运行 L015AvatarQuickSlotGuardTest 验证并发预占、时钟推进与上限驱逐。
 */

package org.jfzr.expansion.l015;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.jfzr.protocol.RoleProtocolDefaults;

/**
 * Per-character cooldown tracker for Avatar QuickSlot equip ({@code 0x951F}) aligned with the
 * native {@code AvatarQuickSlotCoolTime} date_time field semantics.
 */
public final class L015AvatarQuickSlotCooldownStore {
  public static final String COOLDOWN_MS_PROPERTY = "jfzr.l015.avatarQuickSlotCoolTimeMs";
  public static final long DEFAULT_COOLDOWN_MS = 3_000L;
  public static final long DEFAULT_IN_FLIGHT_LEASE_MS = 5_000L;
  public static final int DEFAULT_MAX_ENTRIES = 4_096;

  private record CooldownEntry(long deadlineEpochMs, boolean inFlight) {}

  private final ConcurrentHashMap<Integer, CooldownEntry> statesByCharacter =
      new ConcurrentHashMap<>();
  private final long cooldownMs;
  private final long inFlightLeaseMs;
  private final int maxEntries;
  private final LongSupplier clock;

  public L015AvatarQuickSlotCooldownStore() {
    this(
        resolveConfiguredCooldownMs(),
        DEFAULT_IN_FLIGHT_LEASE_MS,
        DEFAULT_MAX_ENTRIES,
        System::currentTimeMillis);
  }

  public L015AvatarQuickSlotCooldownStore(long cooldownMs, LongSupplier clock) {
    this(cooldownMs, DEFAULT_IN_FLIGHT_LEASE_MS, DEFAULT_MAX_ENTRIES, clock);
  }

  public L015AvatarQuickSlotCooldownStore(long cooldownMs, int maxEntries, LongSupplier clock) {
    this(cooldownMs, DEFAULT_IN_FLIGHT_LEASE_MS, maxEntries, clock);
  }

  public L015AvatarQuickSlotCooldownStore(
      long cooldownMs, long inFlightLeaseMs, int maxEntries, LongSupplier clock) {
    if (cooldownMs < 0L) {
      throw new IllegalArgumentException("cooldownMs must be >= 0");
    }
    if (inFlightLeaseMs < 1L) {
      throw new IllegalArgumentException("inFlightLeaseMs must be >= 1");
    }
    if (maxEntries < 1) {
      throw new IllegalArgumentException("maxEntries must be >= 1");
    }
    this.cooldownMs = cooldownMs;
    this.inFlightLeaseMs = inFlightLeaseMs;
    this.maxEntries = maxEntries;
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /**
   * Resolves the configured cooldown duration in milliseconds from system property
   * {@value #COOLDOWN_MS_PROPERTY}, falling back to {@value #DEFAULT_COOLDOWN_MS}.
   */
  public static long resolveConfiguredCooldownMs() {
    String raw = System.getProperty(COOLDOWN_MS_PROPERTY);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_COOLDOWN_MS;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed >= 0L ? parsed : DEFAULT_COOLDOWN_MS;
    } catch (NumberFormatException invalid) {
      return DEFAULT_COOLDOWN_MS;
    }
  }

  public long cooldownMs() {
    return cooldownMs;
  }

  public long inFlightLeaseMs() {
    return inFlightLeaseMs;
  }

  public long nowMs() {
    return clock.getAsLong();
  }

  /**
   * Atomically checks cooldown/lease state and reserves a short in-flight lease for {@code
   * characterId} using the injected clock. Returns {@code 0L} when reserved, or remaining blocked
   * milliseconds when another request is in flight or cooldown is active.
   */
  public long tryReserve(int characterId) {
    return tryReserve(characterId, clock.getAsLong());
  }

  /**
   * Atomically checks cooldown/lease state and reserves a short in-flight lease at {@code nowMs}.
   * Returns {@code 0L} on reservation success, or positive remaining milliseconds when blocked.
   */
  public long tryReserve(int characterId, long nowMs) {
    if (characterId <= 0) {
      return 0L;
    }
    ensureCapacityForKey(characterId, nowMs);
    long[] remaining = {0L};
    statesByCharacter.compute(
        characterId,
        (id, current) -> {
          if (current != null && current.deadlineEpochMs() > nowMs) {
            remaining[0] = current.deadlineEpochMs() - nowMs;
            return current;
          }
          return new CooldownEntry(nowMs + inFlightLeaseMs, true);
        });
    return remaining[0];
  }

  /**
   * Promotes an in-flight reservation (or idle state) into a formal cooldown using the injected
   * clock and returns the cooldown deadline.
   */
  public long commitSuccess(int characterId) {
    return commitSuccess(characterId, clock.getAsLong());
  }

  /**
   * Promotes an in-flight reservation (or idle state) into a formal cooldown at {@code nowMs},
   * enforcing the store capacity bound.
   */
  public long commitSuccess(int characterId, long nowMs) {
    if (characterId <= 0) {
      return nowMs;
    }
    if (cooldownMs <= 0L) {
      statesByCharacter.remove(characterId);
      return nowMs;
    }
    ensureCapacityForKey(characterId, nowMs);
    long nextAllowed = nowMs + cooldownMs;
    statesByCharacter.put(characterId, new CooldownEntry(nextAllowed, false));
    return nextAllowed;
  }

  /**
   * Releases an active in-flight reservation on equip failure or exception. Does not disturb a
   * formal cooldown that has already been committed.
   */
  public void releaseReservation(int characterId) {
    if (characterId <= 0) {
      return;
    }
    statesByCharacter.computeIfPresent(
        characterId, (id, current) -> current.inFlight() ? null : current);
  }

  /**
   * Atomically checks whether {@code characterId} may execute {@code 0x951F} using the injected
   * clock. Returns {@code 0L} when allowed, or remaining cooldown/lease milliseconds when blocked.
   */
  public long tryAcquire(int characterId) {
    return tryAcquire(characterId, clock.getAsLong());
  }

  /**
   * Atomically checks whether {@code characterId} may execute {@code 0x951F} at {@code nowMs}.
   * Does not create a reservation; expired entries are purged inline.
   */
  public long tryAcquire(int characterId, long nowMs) {
    if (characterId <= 0) {
      return 0L;
    }
    long[] remaining = {0L};
    statesByCharacter.compute(
        characterId,
        (id, current) -> {
          if (current == null || current.deadlineEpochMs() <= nowMs) {
            return null;
          }
          if (cooldownMs <= 0L && !current.inFlight()) {
            return null;
          }
          remaining[0] = current.deadlineEpochMs() - nowMs;
          return current;
        });
    return remaining[0];
  }

  /** Delegates to {@link #commitSuccess(int)} for backward compatibility. */
  public long recordSuccess(int characterId) {
    return commitSuccess(characterId);
  }

  /** Delegates to {@link #commitSuccess(int, long)} for backward compatibility. */
  public long recordSuccess(int characterId, long nowMs) {
    return commitSuccess(characterId, nowMs);
  }

  /** Removes cooldown or reservation state for an offline or switched character. */
  public void clear(int characterId) {
    if (characterId > 0) {
      statesByCharacter.remove(characterId);
    }
  }

  /** Removes all tracked cooldown and reservation entries. */
  public void clearAll() {
    statesByCharacter.clear();
  }

  public int size() {
    return statesByCharacter.size();
  }

  public long nextAllowedEpochMs(int characterId) {
    CooldownEntry entry = statesByCharacter.get(characterId);
    return entry == null ? 0L : entry.deadlineEpochMs();
  }

  /**
   * Converts the stored deadline into the native {@code AvatarQuickSlotCoolTime} microsecond
   * timestamp format defined by {@link RoleProtocolDefaults#micros(LocalDateTime)}.
   */
  public long coolTimeMicros(int characterId) {
    long epochMs = nextAllowedEpochMs(characterId);
    long targetMs = epochMs > 0L ? epochMs : clock.getAsLong();
    LocalDateTime ldt =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(targetMs), ZoneId.systemDefault());
    return RoleProtocolDefaults.micros(ldt);
  }

  private void ensureCapacityForKey(int characterId, long nowMs) {
    if (statesByCharacter.size() >= maxEntries && !statesByCharacter.containsKey(characterId)) {
      evictForCapacity(nowMs);
    }
  }

  private void evictForCapacity(long nowMs) {
    statesByCharacter.entrySet().removeIf(entry -> entry.getValue().deadlineEpochMs() <= nowMs);
    if (statesByCharacter.size() < maxEntries) {
      return;
    }
    Integer earliestKey = null;
    long earliestDeadline = Long.MAX_VALUE;
    for (Map.Entry<Integer, CooldownEntry> entry : statesByCharacter.entrySet()) {
      if (entry.getValue().deadlineEpochMs() < earliestDeadline) {
        earliestDeadline = entry.getValue().deadlineEpochMs();
        earliestKey = entry.getKey();
      }
    }
    if (earliestKey != null) {
      statesByCharacter.remove(earliestKey);
    }
  }
}
