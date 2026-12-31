// 【模块职责】提供无溢出的 UTC 历法采样与天象年鉴导出包装器，拦截极端日期与超大跨度攻击。
// 【上游入口与下游输出】供扩展层/控制台/导出工具调用；校验通过后委派 TownWeatherClockService 采样或输出 TSV。
// 【线程模型与不变量】无状态纯工具类，线程安全；年份严格限制在 [-9999, 9999]，单次导出严格 <= 32 游戏日（3072 步）。
// 【安全修改指南】不得放宽年份/天数边界或向外泄漏 ArithmeticException/DateTimeException；改后运行 L022SecurityAndCalendarTest。
package org.jfzr.expansion.l022;

import java.io.PrintStream;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Locale;
import org.jfzr.feature.zenith.TownWeatherClockService;

/**
 * L022 无溢出安全历法包装器（封堵红队攻击面②）。
 *
 * <p>在不修改既有 {@code TownSkyAlmanac} 与 {@code TownWeatherClockService} 的前提下，对外部输入的
 * {@link LocalDate}、{@link Instant}、{@code epochMillis} 与导出天数执行前置区间与算术溢出校验，
 * 并将非法输入统一转换为结构化 {@link ValidationResult} 拒绝结果。
 */
public final class L022SafeAlmanacGuard {
  public static final int MIN_SAFE_YEAR = -9999;
  public static final int MAX_SAFE_YEAR = 9999;
  public static final int MAX_EXPORT_DAYS = 32;
  public static final int STEPS_PER_GAME_DAY = 96;
  public static final long STEP_MS = 45_000L;
  public static final String ALMANAC_HEADER = "P18_TOWN_ALMANAC_V1";

  public static final Instant MIN_SAFE_INSTANT =
      LocalDate.of(MIN_SAFE_YEAR, 1, 1).atStartOfDay().toInstant(ZoneOffset.UTC);
  public static final Instant MAX_SAFE_INSTANT =
      LocalDate.of(MAX_SAFE_YEAR, 12, 31).atTime(23, 59, 59, 999_000_000).toInstant(ZoneOffset.UTC);

  public static final long MIN_SAFE_EPOCH_MS = MIN_SAFE_INSTANT.toEpochMilli();
  public static final long MAX_SAFE_EPOCH_MS = MAX_SAFE_INSTANT.toEpochMilli();

  private L022SafeAlmanacGuard() {}

  /**
   * 结构化校验与执行结果，避免向外抛出 {@link ArithmeticException} 或 {@link java.time.DateTimeException}。
   */
  public record ValidationResult<T>(boolean accepted, T value, String rejectionReason) {
    public static <T> ValidationResult<T> accepted(T value) {
      return new ValidationResult<>(true, value, null);
    }

    public static <T> ValidationResult<T> rejected(String reason) {
      String safeReason = (reason == null || reason.isBlank()) ? "REJECTED" : reason;
      return new ValidationResult<>(false, null, safeReason);
    }

    public boolean isRejected() {
      return !accepted;
    }
  }

  /**
   * 安全按 UTC 日期与时分秒采样天象状态。
   */
  public static ValidationResult<TownWeatherClockService.TownAtmosphere> safeSampleUtcDateTime(
      TownWeatherClockService clock, LocalDate date, int hour, int minute, int second) {
    if (clock == null) {
      return ValidationResult.rejected("CLOCK_NULL");
    }
    String dateError = validateDate(date);
    if (dateError != null) {
      return ValidationResult.rejected(dateError);
    }
    String timeError = validateTimeParts(hour, minute, second);
    if (timeError != null) {
      return ValidationResult.rejected(timeError);
    }
    long epochMs = date.atTime(hour, minute, second).toInstant(ZoneOffset.UTC).toEpochMilli();
    return ValidationResult.accepted(clock.sampleAt(epochMs));
  }

  /**
   * 安全按 {@link Instant} 采样天象状态；通过安全边界预判避免 {@code Instant.MIN/MAX.toEpochMilli()} 溢出。
   */
  public static ValidationResult<TownWeatherClockService.TownAtmosphere> safeSampleInstant(
      TownWeatherClockService clock, Instant instant) {
    if (clock == null) {
      return ValidationResult.rejected("CLOCK_NULL");
    }
    if (instant == null) {
      return ValidationResult.rejected("INSTANT_NULL");
    }
    if (instant.isBefore(MIN_SAFE_INSTANT) || instant.isAfter(MAX_SAFE_INSTANT)) {
      return ValidationResult.rejected("INSTANT_OUT_OF_SAFE_RANGE");
    }
    return ValidationResult.accepted(clock.sampleAt(instant.toEpochMilli()));
  }

  /**
   * 安全按毫秒时间戳采样天象状态，拦截 {@code Long.MIN_VALUE} / {@code Long.MAX_VALUE} 等越界值。
   */
  public static ValidationResult<TownWeatherClockService.TownAtmosphere> safeSampleEpochMillis(
      TownWeatherClockService clock, long epochMillis) {
    if (clock == null) {
      return ValidationResult.rejected("CLOCK_NULL");
    }
    if (epochMillis < MIN_SAFE_EPOCH_MS || epochMillis > MAX_SAFE_EPOCH_MS) {
      return ValidationResult.rejected("EPOCH_OUT_OF_SAFE_RANGE");
    }
    return ValidationResult.accepted(clock.sampleAt(epochMillis));
  }

  /**
   * 安全导出指定 UTC 日起的天象年鉴（支持 {@code [-9999, 9999]} 内的 1970 前与公元前合法历史日期）。
   *
   * <p>总步数严格受限于 {@code days * 96 <= 3072}，并经 {@link Math#multiplyExact} 与 {@link Math#addExact}
   * 检查无溢出后逐行采样。
   */
  public static ValidationResult<Integer> safeExportUtcDate(
      LocalDate date, int days, PrintStream out) {
    if (out == null) {
      return ValidationResult.rejected("OUTPUT_STREAM_NULL");
    }
    String dateError = validateDate(date);
    if (dateError != null) {
      return ValidationResult.rejected(dateError);
    }
    if (days < 1 || days > MAX_EXPORT_DAYS) {
      return ValidationResult.rejected("EXPORT_DAYS_OUT_OF_RANGE");
    }
    long startEpochMs = date.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
    return exportRangeChecked(startEpochMs, days, out);
  }

  /**
   * 安全导出指定 UTC 毫秒起点的天象年鉴，拦截 {@code Long.MAX_VALUE - 1000} 等算术溢出边界。
   */
  public static ValidationResult<Integer> safeExportEpochMillis(
      long startEpochMs, int days, PrintStream out) {
    if (out == null) {
      return ValidationResult.rejected("OUTPUT_STREAM_NULL");
    }
    if (days < 1 || days > MAX_EXPORT_DAYS) {
      return ValidationResult.rejected("EXPORT_DAYS_OUT_OF_RANGE");
    }
    if (startEpochMs < MIN_SAFE_EPOCH_MS || startEpochMs > MAX_SAFE_EPOCH_MS) {
      return ValidationResult.rejected("EPOCH_OUT_OF_SAFE_RANGE");
    }
    return exportRangeChecked(startEpochMs, days, out);
  }

  private static ValidationResult<Integer> exportRangeChecked(
      long startEpochMs, int days, PrintStream out) {
    final long totalStepsLong;
    final long totalSpanMs;
    try {
      totalStepsLong = Math.multiplyExact((long) days, (long) STEPS_PER_GAME_DAY);
      totalSpanMs = Math.multiplyExact(totalStepsLong, STEP_MS);
      Math.addExact(startEpochMs, totalSpanMs);
    } catch (ArithmeticException overflow) {
      return ValidationResult.rejected("EPOCH_ARITHMETIC_OVERFLOW");
    }
    int totalSteps = (int) totalStepsLong;
    var clock = new TownWeatherClockService();
    out.println(ALMANAC_HEADER);
    for (int i = 0; i < totalSteps; i++) {
      long epoch = startEpochMs + (long) i * STEP_MS;
      var row = clock.sampleAt(epoch);
      out.printf(
          Locale.ROOT,
          "%d\t%.4f\t%.6f\t%s\t%.4f\t%.6f\t%.6f\t%.6f%n",
          epoch,
          row.gameHour(),
          row.solarElevationDeg(),
          row.weather().name(),
          row.surfaceWetness(),
          row.ambientR(),
          row.ambientG(),
          row.ambientB());
    }
    return ValidationResult.accepted(totalSteps);
  }

  private static String validateDate(LocalDate date) {
    if (date == null) {
      return "DATE_NULL";
    }
    int year = date.getYear();
    if (year < MIN_SAFE_YEAR || year > MAX_SAFE_YEAR) {
      return "YEAR_OUT_OF_SAFE_RANGE";
    }
    return null;
  }

  private static String validateTimeParts(int hour, int minute, int second) {
    if (hour < 0 || hour > 23) {
      return "HOUR_OUT_OF_RANGE";
    }
    if (minute < 0 || minute > 59) {
      return "MINUTE_OUT_OF_RANGE";
    }
    if (second < 0 || second > 59) {
      return "SECOND_OUT_OF_RANGE";
    }
    return null;
  }
}
