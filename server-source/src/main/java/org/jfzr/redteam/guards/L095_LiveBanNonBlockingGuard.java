// 【模块职责】提供基于不可变内存快照与单飞异步刷新的非阻塞实时封禁检查胶囊，彻底消除 EventLoop 线程上的 SQLite 同步阻塞。
// 【上游入口与下游输出】GameHandler/FairPlayBanStore 在热路径调用 check/checkAsFairPlayMap，封禁变更时调用 onBanMutated(epoch) 触发后台只读刷新。
// 【线程模型与不变量】EventLoop 线程仅执行无锁 volatile 快照读（eventLoopDbLookups 恒为 0）；所有 DB 加载收敛至独立守护线程单飞执行，失败保留旧快照。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后需通过 javac -cp server-source/build/server.jar 编译及 org.jfzr.loadlab.L095_HotPathWiringBenchTest 验收。

package org.jfzr.redteam.guards;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;

/**
 * Non-blocking live session ban guard backed by an immutable in-memory {@link ActiveBanSnapshot}
 * and single-flight asynchronous refresh driven by {@code banEpoch} mutations plus periodic
 * fallback.
 */
public final class L095_LiveBanNonBlockingGuard implements AutoCloseable {
  public static final long DEFAULT_PERIODIC_REFRESH_MS = 30_000L;
  private static final Logger LOG = System.getLogger(L095_LiveBanNonBlockingGuard.class.getName());

  public enum TargetType {
    ACCOUNT,
    CHARACTER,
    IP
  }

  public record BanEntry(
      long banId,
      TargetType targetType,
      String targetKey,
      long expiresAtMs,
      String reason,
      String actor) {
    public BanEntry {
      Objects.requireNonNull(targetType, "targetType");
      targetKey = targetKey == null ? "" : targetKey.trim();
      reason = (reason == null || reason.isBlank()) ? "fairplay_ban" : reason.trim();
      actor = (actor == null || actor.isBlank()) ? "system" : actor.trim();
    }

    public boolean isPermanent() {
      return expiresAtMs <= 0L;
    }

    public boolean isActiveAt(long nowMs) {
      return expiresAtMs <= 0L || nowMs < expiresAtMs;
    }

    public Map<String, Object> toFairPlayMap() {
      long expiresSec = expiresAtMs <= 0L ? 0L : expiresAtMs / 1000L;
      return Map.of(
          "id", banId,
          "target_type", targetType.name(),
          "target_value", targetKey,
          "reason", reason,
          "expires_at", expiresSec,
          "actor", actor);
    }
  }

  public static final class ActiveBanSnapshot {
    private final long epoch;
    private final long loadedAtMs;
    private final Map<String, BanEntry> byAccount;
    private final Map<Long, BanEntry> byCharacterId;
    private final Map<String, BanEntry> byIp;

    private ActiveBanSnapshot(
        long epoch,
        long loadedAtMs,
        Map<String, BanEntry> byAccount,
        Map<Long, BanEntry> byCharacterId,
        Map<String, BanEntry> byIp) {
      this.epoch = epoch;
      this.loadedAtMs = loadedAtMs;
      this.byAccount = Map.copyOf(byAccount);
      this.byCharacterId = Map.copyOf(byCharacterId);
      this.byIp = Map.copyOf(byIp);
    }

    public static ActiveBanSnapshot empty(long epoch, long loadedAtMs) {
      return new ActiveBanSnapshot(epoch, loadedAtMs, Map.of(), Map.of(), Map.of());
    }

    public static ActiveBanSnapshot of(long epoch, long loadedAtMs, Collection<BanEntry> entries) {
      if (entries == null || entries.isEmpty()) {
        return empty(epoch, loadedAtMs);
      }
      Map<String, BanEntry> accounts = new HashMap<>();
      Map<Long, BanEntry> characters = new HashMap<>();
      Map<String, BanEntry> ips = new HashMap<>();
      for (BanEntry entry : entries) {
        if (entry != null && entry.isActiveAt(loadedAtMs)) {
          indexEntry(entry, accounts, characters, ips);
        }
      }
      return new ActiveBanSnapshot(epoch, loadedAtMs, accounts, characters, ips);
    }

    private static void indexEntry(
        BanEntry entry,
        Map<String, BanEntry> accounts,
        Map<Long, BanEntry> characters,
        Map<String, BanEntry> ips) {
      if (entry.targetType() == TargetType.ACCOUNT) {
        String key = normalizeAccount(entry.targetKey());
        if (!key.isEmpty()) {
          accounts.merge(key, entry, ActiveBanSnapshot::preferStricter);
        }
      } else if (entry.targetType() == TargetType.CHARACTER) {
        long charId = parseCharacterId(entry.targetKey());
        if (charId > 0L) {
          characters.merge(charId, entry, ActiveBanSnapshot::preferStricter);
        }
      } else {
        String ipKey = normalizeIp(entry.targetKey());
        if (!ipKey.isEmpty()) {
          ips.merge(ipKey, entry, ActiveBanSnapshot::preferStricter);
        }
      }
    }

    private static BanEntry preferStricter(BanEntry existing, BanEntry candidate) {
      if (existing.isPermanent()) {
        return existing.banId() >= candidate.banId() ? existing : candidate;
      }
      if (candidate.isPermanent()) {
        return candidate;
      }
      return candidate.expiresAtMs() >= existing.expiresAtMs() ? candidate : existing;
    }

    public BanEntry findActive(String accountId, long characterId, String remoteIp, long nowMs) {
      if (accountId != null && !accountId.isEmpty() && !byAccount.isEmpty()) {
        BanEntry accountHit = byAccount.get(normalizeAccount(accountId));
        if (accountHit != null && accountHit.isActiveAt(nowMs)) {
          return accountHit;
        }
      }
      if (characterId > 0L && !byCharacterId.isEmpty()) {
        BanEntry charHit = byCharacterId.get(characterId);
        if (charHit != null && charHit.isActiveAt(nowMs)) {
          return charHit;
        }
      }
      if (remoteIp != null && !remoteIp.isEmpty() && !byIp.isEmpty()) {
        BanEntry ipHit = byIp.get(normalizeIp(remoteIp));
        if (ipHit != null && ipHit.isActiveAt(nowMs)) {
          return ipHit;
        }
      }
      return null;
    }

    public long epoch() { return epoch; }
    public long loadedAtMs() { return loadedAtMs; }
    public int size() { return byAccount.size() + byCharacterId.size() + byIp.size(); }
  }

  public record TelemetrySnapshot(
      long eventLoopChecks,
      long eventLoopDbLookups,
      long snapshotRefreshes,
      long refreshFailures,
      long hits,
      long lastRefreshMs,
      long currentEpoch,
      int activeEntries) {}

  private final Supplier<Collection<BanEntry>> snapshotLoader;
  private final LongSupplier clockMs;
  private final ScheduledExecutorService ioExecutor;
  private final AtomicLong targetEpoch = new AtomicLong(0L);
  private final AtomicLong appliedEpoch = new AtomicLong(-1L);
  private final AtomicBoolean refreshInFlight = new AtomicBoolean(false);
  private final AtomicBoolean refreshPending = new AtomicBoolean(false);
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private final AtomicLong eventLoopChecks = new AtomicLong(0L);
  private final AtomicLong eventLoopDbLookups = new AtomicLong(0L);
  private final AtomicLong snapshotRefreshes = new AtomicLong(0L);
  private final AtomicLong refreshFailures = new AtomicLong(0L);
  private final AtomicLong hits = new AtomicLong(0L);
  private final AtomicLong lastRefreshMs = new AtomicLong(0L);
  private volatile ActiveBanSnapshot snapshot;

  public L095_LiveBanNonBlockingGuard(Supplier<Collection<BanEntry>> snapshotLoader) {
    this(snapshotLoader, DEFAULT_PERIODIC_REFRESH_MS, System::currentTimeMillis);
  }

  public L095_LiveBanNonBlockingGuard(
      Supplier<Collection<BanEntry>> snapshotLoader,
      long periodicRefreshIntervalMs,
      LongSupplier clockMs) {
    this.snapshotLoader = Objects.requireNonNull(snapshotLoader, "snapshotLoader");
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    this.snapshot = ActiveBanSnapshot.empty(0L, clockMs.getAsLong());
    this.ioExecutor =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "l095-live-ban-io");
              thread.setDaemon(true);
              return thread;
            });
    if (periodicRefreshIntervalMs > 0L) {
      this.ioExecutor.scheduleWithFixedDelay(
          this::triggerAsyncRefresh,
          periodicRefreshIntervalMs,
          periodicRefreshIntervalMs,
          TimeUnit.MILLISECONDS);
    }
  }

  public static L095_LiveBanNonBlockingGuard forDatabase(Database db) {
    return forDatabase(db, DEFAULT_PERIODIC_REFRESH_MS);
  }

  public static L095_LiveBanNonBlockingGuard forDatabase(Database db, long periodicRefreshMs) {
    Objects.requireNonNull(db, "db");
    L095_LiveBanNonBlockingGuard guard =
        new L095_LiveBanNonBlockingGuard(
            () -> loadActiveBansFromStore(db), periodicRefreshMs, System::currentTimeMillis);
    guard.onBanMutated(FairPlayBanStore.banEpoch(db));
    return guard;
  }

  /** Lock-free O(1) EventLoop check. Strictly performs zero SQLite I/O. */
  public BanEntry check(String accountId, long characterId) {
    return check(accountId, characterId, null);
  }

  /** Lock-free O(1) EventLoop check by account, characterId, and optional remote IP. */
  public BanEntry check(String accountId, long characterId, String remoteIp) {
    eventLoopChecks.incrementAndGet();
    ActiveBanSnapshot current = this.snapshot;
    BanEntry hit = current.findActive(accountId, characterId, remoteIp, clockMs.getAsLong());
    if (hit != null) {
      hits.incrementAndGet();
    }
    return hit;
  }

  /** Drop-in adapter returning the same Map layout as {@link FairPlayBanStore#activeBan}. */
  public Map<String, Object> checkAsFairPlayMap(
      String accountId, long characterId, String remoteIp) {
    BanEntry hit = check(accountId, characterId, remoteIp);
    return hit == null ? null : hit.toFairPlayMap();
  }

  /**
   * Checks the in-memory snapshot and schedules a background single-flight refresh if the caller
   * observed a newer {@code banEpoch}. Never performs SQLite I/O on the calling thread.
   */
  public BanEntry checkWithObservedEpoch(
      String accountId, long characterId, String remoteIp, long observedEpoch) {
    if (observedEpoch > targetEpoch.get()) {
      onBanMutated(observedEpoch);
    }
    return check(accountId, characterId, remoteIp);
  }

  /** Signals a ban/unban mutation at {@code newEpoch} and schedules single-flight IO refresh. */
  public boolean onBanMutated(long newEpoch) {
    targetEpoch.accumulateAndGet(newEpoch, Math::max);
    return triggerAsyncRefresh();
  }

  /** Requests a coalesced background snapshot refresh on the dedicated IO thread. */
  public boolean triggerAsyncRefresh() {
    if (closed.get()) {
      return false;
    }
    refreshPending.set(true);
    if (!refreshInFlight.compareAndSet(false, true)) {
      return true;
    }
    return submitSingleFlightTask();
  }

  private boolean submitSingleFlightTask() {
    try {
      ioExecutor.execute(this::runSingleFlightLoop);
      return true;
    } catch (RejectedExecutionException rejected) {
      refreshInFlight.set(false);
      return false;
    }
  }

  private void runSingleFlightLoop() {
    try {
      while (!closed.get() && refreshPending.getAndSet(false)) {
        executeSingleRefresh();
      }
    } finally {
      refreshInFlight.set(false);
      if (!closed.get() && refreshPending.get() && refreshInFlight.compareAndSet(false, true)) {
        submitSingleFlightTask();
      }
    }
  }

  private void executeSingleRefresh() {
    long epochToLoad = targetEpoch.get();
    try {
      Collection<BanEntry> loaded = snapshotLoader.get();
      long nowMs = clockMs.getAsLong();
      ActiveBanSnapshot next = ActiveBanSnapshot.of(epochToLoad, nowMs, loaded);
      this.snapshot = next;
      appliedEpoch.accumulateAndGet(epochToLoad, Math::max);
      snapshotRefreshes.incrementAndGet();
      lastRefreshMs.set(nowMs);
    } catch (RuntimeException failure) {
      refreshFailures.incrementAndGet();
      LOG.log(
          Level.WARNING,
          "[L095] async ban snapshot refresh failed; retaining previous snapshot epoch="
              + this.snapshot.epoch(),
          failure);
    }
  }

  private static List<BanEntry> loadActiveBansFromStore(Database db) {
    try (Connection connection = db.open()) {
      List<Map<String, Object>> rows = FairPlayBanStore.list(connection, true);
      List<BanEntry> entries = new ArrayList<>(rows.size());
      for (Map<String, Object> row : rows) {
        BanEntry converted = convertRow(row);
        if (converted != null) {
          entries.add(converted);
        }
      }
      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException("failed to load active bans via FairPlayBanStore.list", failure);
    }
  }

  private static BanEntry convertRow(Map<String, Object> row) {
    if (row == null) {
      return null;
    }
    String rawType = Objects.toString(row.get("target_type"), "").trim().toUpperCase(Locale.ROOT);
    TargetType targetType = parseTargetType(rawType);
    if (targetType == null) {
      return null;
    }
    long banId = toLong(row.get("id"));
    long expiresAtSec = toLong(row.get("expires_at"));
    long expiresAtMs = expiresAtSec <= 0L ? 0L : expiresAtSec * 1000L;
    String targetValue = Objects.toString(row.get("target_value"), "");
    String reason = Objects.toString(row.get("reason"), "fairplay_ban");
    String actor = Objects.toString(row.get("actor"), "system");
    return new BanEntry(banId, targetType, targetValue, expiresAtMs, reason, actor);
  }

  private static TargetType parseTargetType(String rawType) {
    return switch (rawType) {
      case "ACCOUNT" -> TargetType.ACCOUNT;
      case "CHARACTER" -> TargetType.CHARACTER;
      case "IP" -> TargetType.IP;
      default -> null;
    };
  }

  private static long toLong(Object value) {
    if (value instanceof Number number) {
      return number.longValue();
    }
    if (value == null) {
      return 0L;
    }
    try {
      return Long.parseLong(value.toString().trim());
    } catch (NumberFormatException ignored) {
      return 0L;
    }
  }

  private static long parseCharacterId(String raw) {
    if (raw == null || raw.isEmpty()) {
      return -1L;
    }
    try {
      return Long.parseLong(raw.trim());
    } catch (NumberFormatException ignored) {
      return -1L;
    }
  }

  private static String normalizeAccount(String raw) {
    return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
  }

  private static String normalizeIp(String raw) {
    if (raw == null) {
      return "";
    }
    String text = raw.trim();
    if (text.startsWith("[") && text.endsWith("]") && text.length() >= 2) {
      text = text.substring(1, text.length() - 1).trim();
    }
    int zoneIndex = text.indexOf('%');
    if (zoneIndex >= 0) {
      text = text.substring(0, zoneIndex).trim();
    }
    String lower = text.toLowerCase(Locale.ROOT);
    if (lower.startsWith("::ffff:")) {
      return lower.substring(7);
    }
    return lower;
  }

  public ActiveBanSnapshot currentSnapshot() { return this.snapshot; }
  public long eventLoopChecks() { return eventLoopChecks.get(); }
  public long eventLoopDbLookups() { return eventLoopDbLookups.get(); }
  public long snapshotRefreshes() { return snapshotRefreshes.get(); }
  public long refreshFailures() { return refreshFailures.get(); }
  public long hits() { return hits.get(); }
  public long lastRefreshMs() { return lastRefreshMs.get(); }
  public long appliedEpoch() { return appliedEpoch.get(); }

  public TelemetrySnapshot telemetry() {
    ActiveBanSnapshot current = this.snapshot;
    return new TelemetrySnapshot(
        eventLoopChecks.get(),
        eventLoopDbLookups.get(),
        snapshotRefreshes.get(),
        refreshFailures.get(),
        hits.get(),
        lastRefreshMs.get(),
        current.epoch(),
        current.size());
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    ioExecutor.shutdownNow();
  }
}
