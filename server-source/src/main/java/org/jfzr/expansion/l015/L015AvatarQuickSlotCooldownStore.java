/* 【模块职责】维护角色级时装快捷栏一键换装（0x951F）冷却截止时刻，支持离线清理与容量上限驱逐。
 * 【上游入口与下游输出】由 L015AvatarQuickSlotGuard 在换装前置检查与成功后调用，与 RoleDynamicNativeCodec.AvatarQuickSlotCoolTime 语义对齐。
 * 【线程模型与不变量】基于 ConcurrentHashMap 实现线程安全；仅在换装成功（Result=0）后推进冷却，失败请求不消耗冷却。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更冷却默认时长或驱逐策略后运行 L015AvatarQuickSlotGuardTest 验证时钟推进与上限驱逐。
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
  public static final int DEFAULT_MAX_ENTRIES = 4_096;

  private final ConcurrentHashMap<Integer, Long> nextAllowedByCharacter = new ConcurrentHashMap<>();
  private final long cooldownMs;
  private final int maxEntries;
  private final LongSupplier clock;

  public L015AvatarQuickSlotCooldownStore() {
    this(resolveConfiguredCooldownMs(), DEFAULT_MAX_ENTRIES, System::currentTimeMillis);
  }

  public L015AvatarQuickSlotCooldownStore(long cooldownMs, LongSupplier clock) {
    this(cooldownMs, DEFAULT_MAX_ENTRIES, clock);
  }

  public L015AvatarQuickSlotCooldownStore(long cooldownMs, int maxEntries, LongSupplier clock) {
    if (cooldownMs < 0L) {
      throw new IllegalArgumentException("cooldownMs must be >= 0");
    }
    if (maxEntries < 1) {
      throw new IllegalArgumentException("maxEntries must be >= 1");
    }
    this.cooldownMs = cooldownMs;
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

  public long nowMs() {
    return clock.getAsLong();
  }

  /**
   * Atomically checks whether {@code characterId} may execute {@code 0x951F} using the injected
   * clock. Returns {@code 0L} when allowed, or remaining cooldown milliseconds when blocked.
   */
  public long tryAcquire(int characterId) {
    return tryAcquire(characterId, clock.getAsLong());
  }

  /**
   * Atomically checks whether {@code characterId} may execute {@code 0x951F} at {@code nowMs}.
   * Does not consume cooldown; expired entries are purged inline.
   */
  public long tryAcquire(int characterId, long nowMs) {
    if (characterId <= 0 || cooldownMs <= 0L) {
      return 0L;
    }
    long[] remaining = {0L};
    nextAllowedByCharacter.compute(
        characterId,
        (id, nextAllowed) -> {
          if (nextAllowed == null || nextAllowed <= nowMs) {
            return null;
          }
          remaining[0] = nextAllowed - nowMs;
          return nextAllowed;
        });
    return remaining[0];
  }

  /** Records a successful {@code 0x951F} equip using the injected clock and returns the deadline. */
  public long recordSuccess(int characterId) {
    return recordSuccess(characterId, clock.getAsLong());
  }

  /**
   * Records a successful {@code 0x951F} equip at {@code nowMs}, refreshing the character's
   * {@code nextAllowedEpochMs} and enforcing the store capacity bound.
   */
  public long recordSuccess(int characterId, long nowMs) {
    if (characterId <= 0) {
      return nowMs;
    }
    if (cooldownMs <= 0L) {
      nextAllowedByCharacter.remove(characterId);
      return nowMs;
    }
    if (nextAllowedByCharacter.size() >= maxEntries
        && !nextAllowedByCharacter.containsKey(characterId)) {
      evictForCapacity(nowMs);
    }
    long nextAllowed = nowMs + cooldownMs;
    nextAllowedByCharacter.put(characterId, nextAllowed);
    return nextAllowed;
  }

  /** Removes cooldown state for an offline or switched character. */
  public void clear(int characterId) {
    if (characterId > 0) {
      nextAllowedByCharacter.remove(characterId);
    }
  }

  /** Removes all tracked cooldown entries. */
  public void clearAll() {
    nextAllowedByCharacter.clear();
  }

  public int size() {
    return nextAllowedByCharacter.size();
  }

  public long nextAllowedEpochMs(int characterId) {
    Long deadline = nextAllowedByCharacter.get(characterId);
    return deadline == null ? 0L : deadline;
  }

  /**
   * Converts the stored deadline into the native {@code AvatarQuickSlotCoolTime} microsecond
   * timestamp format defined by {@link RoleProtocolDefaults#micros(LocalDateTime)}.
   */
  public long coolTimeMicros(int characterId) {
    long epochMs = nextAllowedEpochMs(characterId);
    long targetMs = epochMs > 0L ? epochMs : clock.getAsLong();
    LocalDateTime ldt = LocalDateTime.ofInstant(Instant.ofEpochMilli(targetMs), ZoneId.systemDefault());
    return RoleProtocolDefaults.micros(ldt);
  }

  private void evictForCapacity(long nowMs) {
    nextAllowedByCharacter.entrySet().removeIf(entry -> entry.getValue() <= nowMs);
    if (nextAllowedByCharacter.size() < maxEntries) {
      return;
    }
    Integer earliestKey = null;
    long earliestDeadline = Long.MAX_VALUE;
    for (Map.Entry<Integer, Long> entry : nextAllowedByCharacter.entrySet()) {
      if (entry.getValue() < earliestDeadline) {
        earliestDeadline = entry.getValue();
        earliestKey = entry.getKey();
      }
    }
    if (earliestKey != null) {
      nextAllowedByCharacter.remove(earliestKey);
    }
  }
}
