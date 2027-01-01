/* 【模块职责】提供日常奖励 64 位金币安全加账（含 gain==0 零阻塞快速路径）与 06:00 CST 单调高水位周期防回拨守卫。
 * 【上游入口与下游输出】供 DailyGrants.wallet 与 DailyMissionService 周期领奖路径单行委派，读写 game_character.gold 并派生一致营业日/周键。
 * 【线程模型与不变量】钱包加账仅复用调用方活动写事务 Connection；单调高水位基于无锁 AtomicReference 与 ConcurrentHashMap 维护，绝不回退已越过的 06:00 CST 营业日。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 64 位上界校验或单调时钟逻辑后，编译并运行 L086_DailyWalletClockRaceTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.feature.DailyGrants;

/**
 * Guard capsule for 64-bit safe daily wallet crediting and monotonic 06:00 CST period derivation.
 */
public final class L086_DailyWalletAndClockGuard {
  /** Default 64-bit signed SQLite INTEGER upper bound for {@code game_character.gold}. */
  public static final long DEFAULT_MAX_GOLD_64 = Long.MAX_VALUE;

  /** Canonical CST business timezone matching {@link DailyGrants}. */
  public static final ZoneId CST = ZoneId.of("Asia/Shanghai");

  /** Canonical daily reset cutoff (06:00 CST) matching {@link DailyGrants}. */
  public static final LocalTime BUSINESS_DAY_CUT = LocalTime.of(6, 0);

  private static final String SQL_READ_ACTIVE_WALLET =
      "SELECT gold FROM game_character"
          + " WHERE id = ? AND delete_at IS NULL AND typeof(gold) = 'integer' AND gold >= 0";

  private static final String SQL_CREDIT_WALLET_64 =
      "UPDATE game_character SET gold = gold + ?"
          + " WHERE id = ? AND delete_at IS NULL AND typeof(gold) = 'integer'"
          + " AND gold BETWEEN 0 AND ? RETURNING gold";

  private static final MonotonicTracker GLOBAL_TRACKER = new MonotonicTracker();

  /** Immutable monotonic period snapshot captured once per transaction. */
  public record PeriodSnapshot(Instant instant, LocalDate businessDay, LocalDate businessWeek) {
    public PeriodSnapshot {
      Objects.requireNonNull(instant, "instant");
      Objects.requireNonNull(businessDay, "businessDay");
      Objects.requireNonNull(businessWeek, "businessWeek");
    }

    /** Returns ISO-8601 daily period key ({@code yyyy-MM-dd}). */
    public String dayPeriodKey() {
      return businessDay.toString();
    }

    /** Returns weekly period key ({@code W:yyyy-MM-dd}) anchored at Thursday 06:00 CST. */
    public String weekPeriodKey() {
      return "W:" + businessWeek;
    }

    /** Returns epoch seconds derived from the monotonic instant. */
    public long epochSecond() {
      return instant.getEpochSecond();
    }
  }

  /**
   * Thread-safe monotonic high-water clock tracker supporting both global and per-owner watermarks.
   */
  public static final class MonotonicTracker {
    private final AtomicReference<Instant> globalHighWater = new AtomicReference<>();
    private final ConcurrentHashMap<Long, AtomicReference<Instant>> ownerHighWaters =
        new ConcurrentHashMap<>();

    /** Returns a monotonically non-decreasing instant against this tracker's global watermark. */
    public Instant monotonicInstant(Clock clock) {
      Instant raw = readRawInstant(clock);
      return advance(globalHighWater, raw);
    }

    /**
     * Returns a monotonically non-decreasing instant for {@code ownerId}, preventing clock rollback
     * from reverting that owner across a 06:00 CST business day or weekly boundary.
     */
    public Instant monotonicInstant(Clock clock, long ownerId) {
      requirePositiveOwner(ownerId);
      Instant raw = readRawInstant(clock);
      AtomicReference<Instant> slot =
          ownerHighWaters.computeIfAbsent(ownerId, ignored -> new AtomicReference<>());
      return advance(slot, raw);
    }

    /** Captures a monotonic 06:00 CST period snapshot using this tracker's global watermark. */
    public PeriodSnapshot capturePeriod(Clock clock) {
      return snapshotOf(monotonicInstant(clock));
    }

    /** Captures a monotonic 06:00 CST period snapshot scoped to {@code ownerId}. */
    public PeriodSnapshot capturePeriod(Clock clock, long ownerId) {
      return snapshotOf(monotonicInstant(clock, ownerId));
    }

    /** Returns the current global high-water mark, or {@code null} if never observed. */
    public Instant currentGlobalHighWater() {
      return globalHighWater.get();
    }

    /** Returns the current owner high-water mark, or {@code null} if never observed. */
    public Instant currentOwnerHighWater(long ownerId) {
      requirePositiveOwner(ownerId);
      AtomicReference<Instant> slot = ownerHighWaters.get(ownerId);
      return slot == null ? null : slot.get();
    }
  }

  private L086_DailyWalletAndClockGuard() {}

  /** Creates an isolated {@link MonotonicTracker} for a service instance or deterministic tests. */
  public static MonotonicTracker newTracker() {
    return new MonotonicTracker();
  }

  /**
   * Credits {@code gain} gold to an active character using the full 64-bit SQLite INTEGER bound
   * ({@link #DEFAULT_MAX_GOLD_64}). When {@code gain == 0}, executes a zero-block read-only fast
   * path that validates active non-negative integer gold without hitting any 32-bit cap.
   */
  public static long creditWallet64(Connection connection, long owner, long gain)
      throws SQLException {
    return creditWallet64(connection, owner, gain, DEFAULT_MAX_GOLD_64);
  }

  /**
   * Credits {@code gain} gold to an active character with an explicit 64-bit upper bound {@code
   * maxGoldCap}.
   *
   * <ul>
   *   <li>Rejects {@code owner <= 0}, {@code gain < 0}, {@code maxGoldCap < 0}.
   *   <li>When {@code gain == 0}, returns current gold via read-only SELECT after verifying the
   *       character is active and holds non-negative integer gold (never blocked by int32 cap).
   *   <li>When {@code gain > 0}, atomically checks {@code gold BETWEEN 0 AND (maxGoldCap - gain)}
   *       and updates {@code gold = gold + gain RETURNING gold} without signed 64-bit overflow.
   * </ul>
   */
  public static long creditWallet64(Connection connection, long owner, long gain, long maxGoldCap)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositiveOwner(owner);
    if (gain < 0L) {
      throw new IllegalArgumentException("Daily reward gold gain must be non-negative: " + gain);
    }
    if (maxGoldCap < 0L) {
      throw new IllegalArgumentException("Max gold cap must be non-negative: " + maxGoldCap);
    }
    if (gain == 0L) {
      return readActiveNonNegativeGold(connection, owner);
    }
    if (gain > maxGoldCap) {
      throw new IllegalArgumentException("Wallet cannot accept daily reward");
    }
    long maxAllowedBefore = maxGoldCap - gain;
    return applyAtomicCredit64(connection, owner, gain, maxAllowedBefore);
  }

  /** Returns a JVM-global monotonic instant from {@code clock}. */
  public static Instant monotonicInstant(Clock clock) {
    return GLOBAL_TRACKER.monotonicInstant(clock);
  }

  /** Returns an owner-scoped monotonic instant from {@code clock}. */
  public static Instant monotonicInstant(Clock clock, long ownerId) {
    return GLOBAL_TRACKER.monotonicInstant(clock, ownerId);
  }

  /** Returns the 06:00 CST business day derived from the JVM-global monotonic instant. */
  public static LocalDate monotonicBusinessDay(Clock clock) {
    return DailyGrants.businessDay(monotonicInstant(clock));
  }

  /** Returns the 06:00 CST business day derived from the owner-scoped monotonic instant. */
  public static LocalDate monotonicBusinessDay(Clock clock, long ownerId) {
    return DailyGrants.businessDay(monotonicInstant(clock, ownerId));
  }

  /** Captures a JVM-global monotonic 06:00 CST period snapshot. */
  public static PeriodSnapshot capturePeriod(Clock clock) {
    return GLOBAL_TRACKER.capturePeriod(clock);
  }

  /** Captures an owner-scoped monotonic 06:00 CST period snapshot. */
  public static PeriodSnapshot capturePeriod(Clock clock, long ownerId) {
    return GLOBAL_TRACKER.capturePeriod(clock, ownerId);
  }

  private static long readActiveNonNegativeGold(Connection connection, long owner)
      throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(SQL_READ_ACTIVE_WALLET)) {
      query.setLong(1, owner);
      try (ResultSet row = query.executeQuery()) {
        if (!row.next()) {
          throw new IllegalArgumentException("Wallet cannot accept daily reward");
        }
        return row.getLong(1);
      }
    }
  }

  private static long applyAtomicCredit64(
      Connection connection, long owner, long gain, long maxAllowedBefore) throws SQLException {
    try (PreparedStatement update = connection.prepareStatement(SQL_CREDIT_WALLET_64)) {
      update.setLong(1, gain);
      update.setLong(2, owner);
      update.setLong(3, maxAllowedBefore);
      try (ResultSet row = update.executeQuery()) {
        if (!row.next()) {
          throw new IllegalArgumentException("Wallet cannot accept daily reward");
        }
        return row.getLong(1);
      }
    }
  }

  private static Instant readRawInstant(Clock clock) {
    Instant raw = Objects.requireNonNull(clock, "clock").instant();
    return Objects.requireNonNull(raw, "clock.instant()");
  }

  private static Instant advance(AtomicReference<Instant> ref, Instant candidate) {
    return ref.accumulateAndGet(candidate, L086_DailyWalletAndClockGuard::maxInstant);
  }

  private static Instant maxInstant(Instant previous, Instant candidate) {
    if (previous == null || candidate.isAfter(previous)) {
      return candidate;
    }
    return previous;
  }

  private static PeriodSnapshot snapshotOf(Instant instant) {
    LocalDate day = DailyGrants.businessDay(instant);
    LocalDate week = DailyGrants.businessWeek(day);
    return new PeriodSnapshot(instant, day, week);
  }

  private static void requirePositiveOwner(long ownerId) {
    if (ownerId <= 0L) {
      throw new IllegalArgumentException("Invalid character owner id: " + ownerId);
    }
  }
}
