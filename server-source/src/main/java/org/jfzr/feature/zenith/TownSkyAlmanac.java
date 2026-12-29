// 【模块职责】导出既有项目主城时钟观测。
// 【上游入口与下游输出】输入起始毫秒、游戏日数，输出数值 TSV。
// 【线程模型与不变量】固定步长、只读无状态，不建玩家或怪物。
// 【安全修改指南】改变展示不得改变天气模型或原版表。
/* 只读导出本项目 P14 主城时钟样本；不改天气/刷怪/角色。固定 15 游戏分钟一步。 */
package org.jfzr.feature.zenith;

import java.io.PrintStream;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Objects;

public final class TownSkyAlmanac {
  private static final long STEP_MS = 45_000L;

  private TownSkyAlmanac() {}

  /**
   * Exports almanac samples starting at 00:00:00 UTC of {@code utcDate}.
   *
   * @param utcDate UTC start date (must be non-null and on or after 1970-01-01)
   * @param days number of 72-minute in-game days to export (1..32); each in-game day emits 96 rows
   *     at 45-second steps ({@code 4_320_000 ms}), not UTC calendar days
   * @param out destination stream (must be non-null)
   */
  public static void writeUtcDate(LocalDate utcDate, int days, PrintStream out) {
    Objects.requireNonNull(utcDate, "utcDate required");
    long start = utcDate.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
    write(start, days, out);
  }

  /**
   * Exports almanac samples starting at {@code start} epoch milliseconds.
   *
   * @param start non-negative starting timestamp in UTC epoch milliseconds
   * @param days number of 72-minute in-game days to export (1..32); each in-game day emits 96 rows
   *     at 45-second steps ({@code 4_320_000 ms}), not UTC calendar days
   * @param out destination stream (must be non-null)
   */
  static void write(long start, int days, PrintStream out) {
    Objects.requireNonNull(out, "out required");
    if (days < 1 || days > 32 || start < 0) {
      throw new IllegalArgumentException("days must be 1..32; start must be non-negative");
    }
    Math.addExact(start, Math.multiplyExact((long) days * 96, STEP_MS));
    var clock = new TownWeatherClockService();
    out.println("P18_TOWN_ALMANAC_V1");
    for (int i = 0; i < days * 96; i++) {
      long epoch = start + i * STEP_MS;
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
  }

  public static void main(String[] args) {
    if (args.length != 2) {
      throw new IllegalArgumentException("usage: TownSkyAlmanac EPOCH_MS DAYS");
    }
    write(Long.parseLong(args[0]), Integer.parseInt(args[1]), System.out);
  }
}
