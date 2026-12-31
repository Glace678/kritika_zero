// 【模块职责】L057 长违规窗生命周期一致性守卫胶囊，补齐 60 分钟防滴水窗口的快照编解码、低危判定与原子重置。
// 【上游入口与下游输出】供 FairPlayEnforcementEngine 与 FairPlayRiskRegistry 接线调用；输出不可变扩展快照、向后兼容负载与低危布尔结论。
// 【线程模型与不变量】所有静态编解码与裁剪纯函数无状态线程安全；引擎桥接方法在 engine 监视器锁内原子读写长短双窗，不修改 Database.java。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 60 分钟长窗常量与旧版无长窗快照反序列化兼容；改后运行 build.py 与 L057_LongWindowLifecycleTest。

package org.jfzr.redteam.guards;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Policy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * L057 guard capsule for {@link FairPlayEnforcementEngine} 60-minute {@code longViolationWindow}
 * lifecycle consistency across snapshot/restore, low-risk eviction, and reset.
 */
public final class L057_RiskWindowLifecycleGuard {
  private static final Logger log = LoggerFactory.getLogger(L057_RiskWindowLifecycleGuard.class);

  public static final long SHORT_WINDOW_MS = FairPlayEnforcementEngine.DEFAULT_WINDOW_MS;
  public static final long LONG_WINDOW_MS = 60L * 60L * 1000L;
  public static final double LONG_WINDOW_QUARANTINE_WEIGHT = 480.0;
  public static final double LONG_WINDOW_SUSPEND_WEIGHT = 900.0;
  public static final int MIN_WINDOW_HISTORY_CAPACITY = 256;
  public static final int MIN_LONG_WINDOW_HISTORY_CAPACITY = 512;
  public static final double MAX_SCORE = 1000.0;
  public static final double ACTIVE_RISK_SCORE_THRESHOLD = 1.0;

  private static final String V2_PREFIX = "v2|";

  private static final Field ENGINE_AT_FIELD;
  private static final Field ENGINE_SCORE_FIELD;
  private static final Field ENGINE_SHORT_WINDOW_FIELD;
  private static final Field ENGINE_LONG_WINDOW_FIELD;
  private static final Field ENGINE_POLICY_FIELD;
  private static final Constructor<?> WEIGHTED_VIOLATION_CTOR;
  private static final Method WEIGHTED_VIOLATION_AT_MS;
  private static final Method WEIGHTED_VIOLATION_WEIGHT;

  static {
    try {
      Class<FairPlayEnforcementEngine> engineClass = FairPlayEnforcementEngine.class;
      ENGINE_AT_FIELD = accessibleField(engineClass, "at");
      ENGINE_SCORE_FIELD = accessibleField(engineClass, "score");
      ENGINE_SHORT_WINDOW_FIELD = accessibleField(engineClass, "violationWindow");
      ENGINE_LONG_WINDOW_FIELD = accessibleField(engineClass, "longViolationWindow");
      ENGINE_POLICY_FIELD = accessibleField(engineClass, "policy");

      Class<?> wvClass = Class.forName(engineClass.getName() + "$WeightedViolation");
      WEIGHTED_VIOLATION_CTOR = wvClass.getDeclaredConstructor(long.class, double.class);
      WEIGHTED_VIOLATION_CTOR.setAccessible(true);
      WEIGHTED_VIOLATION_AT_MS = wvClass.getDeclaredMethod("atMs");
      WEIGHTED_VIOLATION_AT_MS.setAccessible(true);
      WEIGHTED_VIOLATION_WEIGHT = wvClass.getDeclaredMethod("weight");
      WEIGHTED_VIOLATION_WEIGHT.setAccessible(true);
    } catch (ReflectiveOperationException failure) {
      throw new ExceptionInInitializerError(failure);
    }
  }

  private L057_RiskWindowLifecycleGuard() {}

  /** Timestamp + weight entry mirrored from {@code FairPlayEnforcementEngine.WeightedViolation}. */
  public record LongViolationEntry(long atMs, double weight) {
    public LongViolationEntry {
      if (atMs < 0L || !Double.isFinite(weight) || weight < 0.0) {
        throw new IllegalArgumentException("invalid long violation entry");
      }
    }
  }

  /** Extended risk snapshot carrying both short-window timestamps and 60-minute weighted entries. */
  public record ExtendedRiskSnapshot(
      long at,
      double score,
      List<Long> shortViolationTimestamps,
      List<LongViolationEntry> longViolationEntries) {
    public ExtendedRiskSnapshot {
      if (at < -1L) {
        throw new IllegalArgumentException("clock");
      }
      if (!Double.isFinite(score) || score < 0.0 || score > MAX_SCORE) {
        throw new IllegalArgumentException("score");
      }
      shortViolationTimestamps =
          shortViolationTimestamps == null ? List.of() : List.copyOf(shortViolationTimestamps);
      longViolationEntries =
          longViolationEntries == null ? List.of() : List.copyOf(longViolationEntries);
    }

    public double totalLongWeight() {
      double sum = 0.0;
      for (LongViolationEntry entry : longViolationEntries) {
        sum += entry.weight();
      }
      return sum;
    }

    public double activeLongWeight(long nowMs) {
      double sum = 0.0;
      for (LongViolationEntry entry : longViolationEntries) {
        if (entry.atMs() <= nowMs && nowMs - entry.atMs() <= LONG_WINDOW_MS) {
          sum += entry.weight();
        }
      }
      return sum;
    }

    public int activeShortCount(long nowMs, long shortWindowMs) {
      int count = 0;
      for (Long ts : shortViolationTimestamps) {
        if (ts != null && ts <= nowMs && nowMs - ts <= shortWindowMs) {
          count++;
        }
      }
      return count;
    }

    public boolean hasActiveShortViolations(long nowMs, long shortWindowMs) {
      return activeShortCount(nowMs, shortWindowMs) > 0;
    }

    public boolean hasActiveLongViolations(long nowMs) {
      for (LongViolationEntry entry : longViolationEntries) {
        if (entry.atMs() <= nowMs && nowMs - entry.atMs() <= LONG_WINDOW_MS) {
          return true;
        }
      }
      return false;
    }
  }

  /** Decoded payload for {@code p9_fairplay_risk_state.violation_window_csv}. */
  public record DecodedWindowPayload(
      List<Long> shortTimestamps, List<LongViolationEntry> longEntries) {
    public DecodedWindowPayload {
      shortTimestamps = shortTimestamps == null ? List.of() : List.copyOf(shortTimestamps);
      longEntries = longEntries == null ? List.of() : List.copyOf(longEntries);
    }
  }

  /**
   * Returns {@code true} only when score, short-window count, and long-window weight are all zero.
   * Non-finite inputs fail closed ({@code false}).
   */
  public static boolean isTrulyLowRisk(double score, int shortCount, double longWeight) {
    if (!Double.isFinite(score) || !Double.isFinite(longWeight)) {
      return false;
    }
    return score <= 0.0 && shortCount <= 0 && longWeight <= 0.0;
  }

  /** Returns {@code true} if either the short window or 60-minute long window has active entries. */
  public static boolean hasActiveViolations(
      ExtendedRiskSnapshot snapshot, long nowMs, long shortWindowMs) {
    Objects.requireNonNull(snapshot, "snapshot");
    return snapshot.hasActiveShortViolations(nowMs, shortWindowMs)
        || snapshot.hasActiveLongViolations(nowMs);
  }

  /** Returns {@code true} if score (decayed to {@code nowMs}) or either window still carries risk. */
  public static boolean hasActiveRisk(
      ExtendedRiskSnapshot snapshot, long nowMs, Policy policy) {
    Objects.requireNonNull(snapshot, "snapshot");
    Objects.requireNonNull(policy, "policy");
    if (hasActiveViolations(snapshot, nowMs, policy.windowMs())) {
      return true;
    }
    return decayedScore(snapshot.at(), snapshot.score(), nowMs, policy)
        >= ACTIVE_RISK_SCORE_THRESHOLD;
  }

  /** Snapshot-level low-risk check at {@code nowMs} accounting for both short and 60-min windows. */
  public static boolean isTrulyLowRisk(
      ExtendedRiskSnapshot snapshot, long nowMs, Policy policy) {
    Objects.requireNonNull(snapshot, "snapshot");
    Objects.requireNonNull(policy, "policy");
    double effectiveScore = decayedScore(snapshot.at(), snapshot.score(), nowMs, policy);
    double normalizedScore = effectiveScore < ACTIVE_RISK_SCORE_THRESHOLD ? 0.0 : effectiveScore;
    int activeShort = snapshot.activeShortCount(nowMs, policy.windowMs());
    double activeLong = snapshot.activeLongWeight(nowMs);
    return isTrulyLowRisk(normalizedScore, activeShort, activeLong);
  }

  /** Engine-level low-risk check under {@code engine} monitor lock. */
  public static boolean isTrulyLowRisk(FairPlayEnforcementEngine engine, long nowMs) {
    Objects.requireNonNull(engine, "engine");
    synchronized (engine) {
      return isTrulyLowRisk(
          captureExtendedSnapshot(engine), nowMs, (Policy) readField(engine, ENGINE_POLICY_FIELD));
    }
  }

  /** Atomically clears both short and long window collections (null-safe). */
  public static void resetAllWindows(Collection<?> shortWindow, Collection<?> longWindow) {
    if (shortWindow != null) {
      shortWindow.clear();
    }
    if (longWindow != null) {
      longWindow.clear();
    }
  }

  /** Atomically resets {@code engine} state and clears both short and 60-minute long windows. */
  public static void resetAllWindows(FairPlayEnforcementEngine engine) {
    Objects.requireNonNull(engine, "engine");
    synchronized (engine) {
      engine.reset();
      ArrayDeque<?> shortWindow = readShortWindow(engine);
      ArrayDeque<?> longWindow = readLongWindow(engine);
      resetAllWindows(shortWindow, longWindow);
    }
  }

  /** Captures an {@link ExtendedRiskSnapshot} including both short and 60-minute long windows. */
  public static ExtendedRiskSnapshot captureExtendedSnapshot(FairPlayEnforcementEngine engine) {
    Objects.requireNonNull(engine, "engine");
    synchronized (engine) {
      long at = (Long) readField(engine, ENGINE_AT_FIELD);
      double score = (Double) readField(engine, ENGINE_SCORE_FIELD);
      List<Long> shortList = List.copyOf(readShortWindow(engine));
      return new ExtendedRiskSnapshot(at, score, shortList, readLongEntries(engine));
    }
  }

  /**
   * Restores an {@link ExtendedRiskSnapshot} into {@code engine}, enforcing monotonic clock, score
   * bounds, and automatic pruning for both short and 60-minute long windows.
   */
  public static void restoreExtendedSnapshot(
      FairPlayEnforcementEngine engine, ExtendedRiskSnapshot snapshot) {
    Objects.requireNonNull(engine, "engine");
    Objects.requireNonNull(snapshot, "snapshot");
    synchronized (engine) {
      long currentAt = (Long) readField(engine, ENGINE_AT_FIELD);
      if (snapshot.at() < -1L || (currentAt >= 0L && snapshot.at() < currentAt)) {
        throw new IllegalArgumentException("clock");
      }
      Policy policy = (Policy) readField(engine, ENGINE_POLICY_FIELD);
      int maxShort = Math.max(policy.suspendViolationCap(), MIN_WINDOW_HISTORY_CAPACITY);
      int maxLong = Math.max(MIN_LONG_WINDOW_HISTORY_CAPACITY, policy.suspendViolationCap() * 4);
      List<Long> cleanedShort =
          sanitizeShortTimestamps(
              snapshot.at(), snapshot.shortViolationTimestamps(), policy.windowMs(), maxShort);
      List<LongViolationEntry> cleanedLong =
          sanitizeLongEntries(
              snapshot.at(), snapshot.longViolationEntries(), LONG_WINDOW_MS, maxLong);
      writeEngineState(engine, snapshot.at(), snapshot.score(), cleanedShort, cleanedLong);
    }
  }

  /** Sanitizes short-window timestamps relative to {@code restoredAt} and {@code shortWindowMs}. */
  public static List<Long> sanitizeShortTimestamps(
      long restoredAt, List<Long> rawTimestamps, long shortWindowMs, int maxHistory) {
    if (restoredAt < 0L || rawTimestamps == null || rawTimestamps.isEmpty() || maxHistory <= 0) {
      return List.of();
    }
    List<Long> filtered = new ArrayList<>(rawTimestamps.size());
    for (Long ts : rawTimestamps) {
      if (ts != null && ts >= 0L && ts <= restoredAt && restoredAt - ts <= shortWindowMs) {
        filtered.add(ts);
      }
    }
    if (filtered.isEmpty()) {
      return List.of();
    }
    filtered.sort(Long::compareTo);
    int fromIndex = Math.max(0, filtered.size() - maxHistory);
    return List.copyOf(filtered.subList(fromIndex, filtered.size()));
  }

  /** Sanitizes 60-minute long-window entries, pruning expired/future/invalid items and capping. */
  public static List<LongViolationEntry> sanitizeLongEntries(
      long restoredAt,
      List<LongViolationEntry> rawEntries,
      long longWindowMs,
      int maxLongHistory) {
    if (restoredAt < 0L || rawEntries == null || rawEntries.isEmpty() || maxLongHistory <= 0) {
      return List.of();
    }
    List<LongViolationEntry> filtered = new ArrayList<>(rawEntries.size());
    for (LongViolationEntry entry : rawEntries) {
      if (isValidWithinWindow(entry, restoredAt, longWindowMs)) {
        filtered.add(entry);
      }
    }
    if (filtered.isEmpty()) {
      return List.of();
    }
    filtered.sort(Comparator.comparingLong(LongViolationEntry::atMs));
    int fromIndex = Math.max(0, filtered.size() - maxLongHistory);
    return List.copyOf(filtered.subList(fromIndex, filtered.size()));
  }

  /**
   * Encodes short and long windows into a backward-compatible string suitable for the existing
   * {@code p9_fairplay_risk_state.violation_window_csv} column (no schema change required).
   */
  public static String encodeWindowPayload(
      List<Long> shortTimestamps, List<LongViolationEntry> longEntries) {
    String shortCsv = encodeShortCsv(shortTimestamps);
    String longCsv = encodeLongCsv(longEntries);
    return V2_PREFIX + shortCsv + "|" + longCsv;
  }

  /**
   * Decodes either a legacy v1 CSV ({@code "ts1,ts2"}) or a v2 payload
   * ({@code "v2|ts1,ts2|ts1:60.0,ts2:60.0"}). Legacy inputs default long entries to empty list.
   */
  public static DecodedWindowPayload decodeWindowPayload(String raw) {
    if (raw == null || raw.isBlank()) {
      return new DecodedWindowPayload(List.of(), List.of());
    }
    String trimmed = raw.trim();
    if (!trimmed.startsWith(V2_PREFIX)) {
      return new DecodedWindowPayload(decodeShortCsv(trimmed), List.of());
    }
    String[] parts = trimmed.split("\\|", -1);
    String shortCsv = parts.length > 1 ? parts[1] : "";
    String longCsv = parts.length > 2 ? parts[2] : "";
    return new DecodedWindowPayload(decodeShortCsv(shortCsv), decodeLongCsv(longCsv));
  }

  /** Encodes a full {@link ExtendedRiskSnapshot} into a portable v2 text record. */
  public static String encodeExtendedSnapshot(ExtendedRiskSnapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    return V2_PREFIX
        + snapshot.at()
        + "|"
        + snapshot.score()
        + "|"
        + encodeShortCsv(snapshot.shortViolationTimestamps())
        + "|"
        + encodeLongCsv(snapshot.longViolationEntries());
  }

  /**
   * Decodes either a v2 snapshot ({@code "v2|at|score|shortCsv|longCsv"}) or a legacy v1 snapshot
   * ({@code "at|score|shortCsv"}) without throwing when long-window data is absent.
   */
  public static ExtendedRiskSnapshot decodeExtendedSnapshot(String encoded) {
    if (encoded == null || encoded.isBlank()) {
      return new ExtendedRiskSnapshot(-1L, 0.0, List.of(), List.of());
    }
    String[] parts = encoded.trim().split("\\|", -1);
    if (encoded.trim().startsWith(V2_PREFIX)) {
      if (parts.length < 4) {
        throw new IllegalArgumentException("malformed v2 snapshot");
      }
      long at = Long.parseLong(parts[1].trim());
      double score = Double.parseDouble(parts[2].trim());
      List<Long> shortList = decodeShortCsv(parts[3]);
      List<LongViolationEntry> longList = parts.length > 4 ? decodeLongCsv(parts[4]) : List.of();
      return new ExtendedRiskSnapshot(at, score, shortList, longList);
    }
    if (parts.length < 2) {
      throw new IllegalArgumentException("malformed legacy snapshot");
    }
    long at = Long.parseLong(parts[0].trim());
    double score = Double.parseDouble(parts[1].trim());
    List<Long> shortList = parts.length > 2 ? decodeShortCsv(parts[2]) : List.of();
    return new ExtendedRiskSnapshot(at, score, shortList, List.of());
  }

  private static boolean isValidWithinWindow(
      LongViolationEntry entry, long restoredAt, long windowMs) {
    return entry != null
        && entry.atMs() >= 0L
        && entry.atMs() <= restoredAt
        && restoredAt - entry.atMs() <= windowMs
        && Double.isFinite(entry.weight())
        && entry.weight() >= 0.0;
  }

  private static double decayedScore(long at, double score, long nowMs, Policy policy) {
    if (at < 0L || score <= 0.0) {
      return 0.0;
    }
    if (nowMs <= at) {
      return score;
    }
    double decayed = score * Math.pow(0.5, (nowMs - at) / policy.halfLifeMs());
    return Double.isFinite(decayed) && decayed > 0.0 ? decayed : 0.0;
  }

  private static String encodeShortCsv(List<Long> timestamps) {
    if (timestamps == null || timestamps.isEmpty()) {
      return "";
    }
    return timestamps.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
  }

  private static String encodeLongCsv(List<LongViolationEntry> entries) {
    if (entries == null || entries.isEmpty()) {
      return "";
    }
    return entries.stream()
        .map(e -> e.atMs() + ":" + e.weight())
        .collect(java.util.stream.Collectors.joining(","));
  }

  private static List<Long> decodeShortCsv(String csv) {
    if (csv == null || csv.isBlank()) {
      return List.of();
    }
    String[] parts = csv.split(",");
    List<Long> parsed = new ArrayList<>(parts.length);
    for (String part : parts) {
      String trimmed = part.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      try {
        long ts = Long.parseLong(trimmed);
        if (ts >= 0L) {
          parsed.add(ts);
        }
      } catch (NumberFormatException failure) {
        log.debug("[L057] 跳过非法短窗时间戳片段: {}", trimmed);
      }
    }
    return List.copyOf(parsed);
  }

  private static List<LongViolationEntry> decodeLongCsv(String csv) {
    if (csv == null || csv.isBlank()) {
      return List.of();
    }
    String[] parts = csv.split(",");
    List<LongViolationEntry> parsed = new ArrayList<>(parts.length);
    for (String part : parts) {
      LongViolationEntry entry = parseLongEntryToken(part);
      if (entry != null) {
        parsed.add(entry);
      }
    }
    return List.copyOf(parsed);
  }

  private static LongViolationEntry parseLongEntryToken(String rawToken) {
    String trimmed = rawToken == null ? "" : rawToken.trim();
    int sep = trimmed.indexOf(':');
    if (sep <= 0 || sep >= trimmed.length() - 1) {
      if (!trimmed.isEmpty()) {
        log.debug("[L057] 跳过非法长窗条目片段: {}", trimmed);
      }
      return null;
    }
    try {
      long atMs = Long.parseLong(trimmed.substring(0, sep).trim());
      double weight = Double.parseDouble(trimmed.substring(sep + 1).trim());
      if (atMs < 0L || !Double.isFinite(weight) || weight < 0.0) {
        return null;
      }
      return new LongViolationEntry(atMs, weight);
    } catch (NumberFormatException failure) {
      log.debug("[L057] 跳过无法解析的长窗条目: {}", trimmed);
      return null;
    }
  }

  private static Field accessibleField(Class<?> owner, String name) throws NoSuchFieldException {
    Field field = owner.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  private static Object readField(FairPlayEnforcementEngine engine, Field field) {
    try {
      return field.get(engine);
    } catch (IllegalAccessException failure) {
      throw new IllegalStateException("read " + field.getName(), failure);
    }
  }

  @SuppressWarnings("unchecked")
  private static ArrayDeque<Long> readShortWindow(FairPlayEnforcementEngine engine) {
    return (ArrayDeque<Long>) readField(engine, ENGINE_SHORT_WINDOW_FIELD);
  }

  @SuppressWarnings("unchecked")
  private static ArrayDeque<Object> readLongWindow(FairPlayEnforcementEngine engine) {
    return (ArrayDeque<Object>) readField(engine, ENGINE_LONG_WINDOW_FIELD);
  }

  private static List<LongViolationEntry> readLongEntries(FairPlayEnforcementEngine engine) {
    ArrayDeque<Object> rawWindow = readLongWindow(engine);
    if (rawWindow.isEmpty()) {
      return List.of();
    }
    List<LongViolationEntry> result = new ArrayList<>(rawWindow.size());
    try {
      for (Object item : rawWindow) {
        long atMs = (Long) WEIGHTED_VIOLATION_AT_MS.invoke(item);
        double weight = (Double) WEIGHTED_VIOLATION_WEIGHT.invoke(item);
        result.add(new LongViolationEntry(atMs, weight));
      }
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException("read WeightedViolation", failure);
    }
    return List.copyOf(result);
  }

  private static void writeEngineState(
      FairPlayEnforcementEngine engine,
      long at,
      double score,
      List<Long> shortList,
      List<LongViolationEntry> longList) {
    try {
      ENGINE_AT_FIELD.setLong(engine, at);
      ENGINE_SCORE_FIELD.setDouble(engine, score);
      ArrayDeque<Long> shortWindow = readShortWindow(engine);
      shortWindow.clear();
      shortWindow.addAll(shortList);
      ArrayDeque<Object> longWindow = readLongWindow(engine);
      longWindow.clear();
      for (LongViolationEntry entry : longList) {
        longWindow.addLast(WEIGHTED_VIOLATION_CTOR.newInstance(entry.atMs(), entry.weight()));
      }
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException("write engine state", failure);
    }
  }
}
