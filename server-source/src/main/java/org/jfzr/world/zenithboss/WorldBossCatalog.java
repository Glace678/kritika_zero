/*
 * 【模块职责】将世界领主 CN 赛程、首领标识、长整型血量和奖励表编译为不可变目录。
 * 【上游入口与下游输出】仅读资源根下 WorldBossInfo_CN.xml；向已有查询提供静态赛程和独立候选目录。
 * 【线程模型与不变量】只在加载时构建；时间窗半开，等级覆盖不重叠，完全相同重复行不增加奖励。
 * 【安全修改指南（供人类与轻量 AI 阅读）】目录不是参赛许可、具名资源不是掉落授权；禁止由请求选择周期或楼层。
 */
package org.jfzr.world.zenithboss;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class WorldBossCatalog {
  private static final String FILE = "Common/Database/WorldBossInfo_CN.xml";
  static final int MAX_SOURCE_BYTES = 512 * 1024;
  static final int DAY_SECONDS = 86_400;

  public record Slot(DayOfWeek day, LocalTime start, int seconds, int minimumMembers) {}

  public record Encounter(int index, String stage, String npc) {}

  public record Item(String id, int quantity) {}

  public record Range(int first, int last) {
    public Range {
      if (first < 0 || last < first) {
        throw new IllegalArgumentException("Invalid world boss range");
      }
    }
  }

  public record RankBand(Range range, String reward) {}

  public record Rewards(
      Range level,
      String finish,
      Map<Integer, String> damage,
      Map<Integer, String> guild,
      List<RankBand> rank,
      List<RankBand> percentile) {
    public Rewards {
      damage = Map.copyOf(damage);
      guild = Map.copyOf(guild);
      rank = List.copyOf(rank);
      percentile = List.copyOf(percentile);
    }
  }

  public record Window(Instant starts, Instant ends, int minimumMembers) {
    public boolean contains(Instant now) {
      return !now.isBefore(starts) && now.isBefore(ends);
    }
  }

  private final String digest;
  private final boolean enabled;
  private final List<Slot> slots;
  private final Map<Integer, Encounter> encounters;
  private final Map<Integer, Long> health;
  private final Map<String, Item> items;
  private final Map<Integer, Rewards> tiers;
  private final int duplicateTiers;
  private final int divideFactor;
  private final double elemental;
  private final double physical;
  private final int updateInterval;

  WorldBossCatalog(WorldBossXml.Tables tables, String digest) {
    this.digest = digest;
    enabled = tables.enabled();
    slots = List.copyOf(tables.slots());
    encounters = Map.copyOf(tables.encounters());
    health = Map.copyOf(tables.health());
    items = Map.copyOf(tables.items());
    tiers = Map.copyOf(tables.tiers());
    duplicateTiers = tables.duplicates();
    divideFactor = tables.factor();
    elemental = tables.elemental();
    physical = tables.physical();
    updateInterval = tables.interval();
  }

  public static Optional<WorldBossCatalog> load(Path resources) {
    Path source = resources.resolve(FILE);
    if (Files.notExists(source, LinkOption.NOFOLLOW_LINKS)) {
      return Optional.empty();
    }
    try {
      Path root = resources.toRealPath();
      if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || !source.toRealPath().startsWith(root)) {
        throw new IOException("Invalid world boss source");
      }
      try (var stream = Files.newInputStream(source)) {
        return Optional.of(WorldBossXml.read(stream.readNBytes(MAX_SOURCE_BYTES + 1)));
      }
    } catch (IOException failure) {
      throw new IllegalArgumentException("Could not read world boss CN catalog", failure);
    }
  }

  /** The next or currently scheduled metadata window, not an authorization to enter. */
  public Optional<Window> scheduledWindow(Instant now, ZoneId zone) {
    if (!enabled) {
      return Optional.empty();
    }
    var monday = now.atZone(zone).toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    Window best = null;
    for (var slot : slots) {
      var day = monday.plusDays(slot.day().getValue() - 1L);
      for (int week = -1; week <= 1; week++) {
        var start = day.plusWeeks(week).atTime(slot.start()).atZone(zone).toInstant();
        var window = new Window(start, start.plusSeconds(slot.seconds()), slot.minimumMembers());
        if (!window.ends().isAfter(now)) {
          continue;
        }
        if (best == null || Comparator.comparing(Window::starts).compare(window, best) < 0) {
          best = window;
        }
      }
    }
    return Optional.ofNullable(best);
  }

  public String sourceSha256() { return digest; }

  public boolean enabled() { return enabled; }

  public List<Slot> slots() { return slots; }

  public Map<Integer, Encounter> encounters() { return encounters; }

  public Map<Integer, Long> health() { return health; }

  public Map<String, Item> items() { return items; }

  public Map<Integer, Rewards> tiers() { return tiers; }

  public int duplicateTiers() { return duplicateTiers; }

  public int divideFactor() { return divideFactor; }

  public double elemental() { return elemental; }

  public double physical() { return physical; }

  public int updateInterval() { return updateInterval; }
}
