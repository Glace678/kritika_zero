// 【模块职责】提供面向顶号驱逐、异常断连与无 Database 引用快照路径的统一 WAL 刷盘接线适配胶囊。
// 【上游入口与下游输出】供 GameHandler.cleanEvictedSharedState/onDisconnect 与 SaveGuardianService.snapshot 1 行接线，内部委托 L090_SaveFlushBarrierGuard。
// 【线程模型与不变量】Path->Database 注册表基于 ConcurrentHashMap 与 WeakReference+ReferenceQueue，无内存泄漏；所有路径共享按 Database 粒度的单飞行合并栅栏。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改路径归一化、弱引用回收或刷盘委托后，运行 org.jfzr.redteam.race.L090_WalFlushThreePathRaceTest 验证三路径零陈旧读。
package org.jfzr.redteam.guards;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-conflict wiring adapter over {@link L090_SaveFlushBarrierGuard} for the three missing WAL
 * flush boundaries: eviction cleanup, abnormal disconnect, and path-only online hot snapshots.
 *
 * <p>Preserves {@code -Djfzr.l090.flushBarrier=false} instant degradation and bounded non-blocking
 * timeout semantics via direct delegation to {@link L090_SaveFlushBarrierGuard}.
 */
public final class L090_WalFlushWiringAdapterGuard {
  public static final String REASON_EVICTION = "eviction";
  public static final String REASON_DISCONNECT = "disconnect";
  public static final String REASON_SNAPSHOT = "snapshot";
  public static final String REASON_SNAPSHOT_UNREGISTERED = "snapshot_unregistered";

  private static final Logger log = LoggerFactory.getLogger(L090_WalFlushWiringAdapterGuard.class);
  private static final ReferenceQueue<Database> REF_QUEUE = new ReferenceQueue<>();
  private static final ConcurrentHashMap<Path, WeakDbEntry> PATH_REGISTRY =
      new ConcurrentHashMap<>();
  private static final LongAdder UNREGISTERED_SNAPSHOT_MISSES = new LongAdder();

  private L090_WalFlushWiringAdapterGuard() {}

  private static final class WeakDbEntry extends WeakReference<Database> {
    final Path key;

    WeakDbEntry(Path key, Database referent, ReferenceQueue<Database> queue) {
      super(referent, queue);
      this.key = key;
    }
  }

  /** Registers a live {@link Database} under its canonical normalized {@link Path}. */
  public static void registerDatabase(Path dbPath, Database db) {
    purgeClearedEntries();
    if (dbPath == null || db == null) {
      return;
    }
    Path normalized = normalizePath(dbPath);
    PATH_REGISTRY.put(normalized, new WeakDbEntry(normalized, db, REF_QUEUE));
  }

  /** Convenience overload registering {@code db} under {@link Database#file()}. */
  public static void registerDatabase(Database db) {
    if (db == null) {
      return;
    }
    registerDatabase(db.file(), db);
  }

  /** Explicitly removes the mapping for {@code dbPath} (e.g. during shutdown or reload). */
  public static void unregisterDatabase(Path dbPath) {
    purgeClearedEntries();
    if (dbPath == null) {
      return;
    }
    PATH_REGISTRY.remove(normalizePath(dbPath));
  }

  /** Resolves the live {@link Database} registered for {@code dbPath}, or {@code null}. */
  public static Database lookupDatabase(Path dbPath) {
    purgeClearedEntries();
    if (dbPath == null) {
      return null;
    }
    Path normalized = normalizePath(dbPath);
    WeakDbEntry entry = PATH_REGISTRY.get(normalized);
    if (entry == null) {
      return null;
    }
    Database db = entry.get();
    if (db == null) {
      PATH_REGISTRY.remove(normalized, entry);
      return null;
    }
    return db;
  }

  /** Flushes the shared WAL batch engine on takeover eviction cleanup. */
  public static L090_SaveFlushBarrierGuard.FlushResult flushForEviction(Database db) {
    return L090_SaveFlushBarrierGuard.flushBeforeHandoff(
        db, REASON_EVICTION, L090_SaveFlushBarrierGuard.DEFAULT_HANDOFF_TIMEOUT_MS);
  }

  /** Flushes an explicit {@link P12WaveStateDao} on takeover eviction cleanup. */
  public static L090_SaveFlushBarrierGuard.FlushResult flushForEviction(
      Database db, P12WaveStateDao dao) {
    return L090_SaveFlushBarrierGuard.flushBeforeHandoff(
        db, dao, REASON_EVICTION, L090_SaveFlushBarrierGuard.DEFAULT_HANDOFF_TIMEOUT_MS);
  }

  /** Flushes the shared WAL batch engine on abnormal session disconnect. */
  public static L090_SaveFlushBarrierGuard.FlushResult flushForDisconnect(Database db) {
    return L090_SaveFlushBarrierGuard.flushBeforeHandoff(
        db, REASON_DISCONNECT, L090_SaveFlushBarrierGuard.DEFAULT_HANDOFF_TIMEOUT_MS);
  }

  /** Flushes an explicit {@link P12WaveStateDao} on abnormal session disconnect. */
  public static L090_SaveFlushBarrierGuard.FlushResult flushForDisconnect(
      Database db, P12WaveStateDao dao) {
    return L090_SaveFlushBarrierGuard.flushBeforeHandoff(
        db, dao, REASON_DISCONNECT, L090_SaveFlushBarrierGuard.DEFAULT_HANDOFF_TIMEOUT_MS);
  }

  /**
   * Resolves {@code dbPath} to its registered {@link Database} and drains the shared WAL batch
   * queue before {@code SaveGuardianService.snapshot()} begins online SQLite backup.
   */
  public static L090_SaveFlushBarrierGuard.FlushResult flushBeforeSnapshotByPath(Path dbPath) {
    if (!L090_SaveFlushBarrierGuard.isEnabled()) {
      return L090_SaveFlushBarrierGuard.FlushResult.skipped(REASON_SNAPSHOT);
    }
    Database db = lookupDatabase(dbPath);
    if (db == null) {
      UNREGISTERED_SNAPSHOT_MISSES.increment();
      log.debug("[l090] snapshot flush skipped: no registered Database for path={}", dbPath);
      return L090_SaveFlushBarrierGuard.FlushResult.skipped(REASON_SNAPSHOT_UNREGISTERED);
    }
    return L090_SaveFlushBarrierGuard.flushBeforeSnapshot(db);
  }

  /**
   * Resolves {@code dbPath} to its registered {@link Database} and drains an explicit {@link
   * P12WaveStateDao} before online SQLite backup.
   */
  public static L090_SaveFlushBarrierGuard.FlushResult flushBeforeSnapshotByPath(
      Path dbPath, P12WaveStateDao dao) {
    if (!L090_SaveFlushBarrierGuard.isEnabled()) {
      return L090_SaveFlushBarrierGuard.FlushResult.skipped(REASON_SNAPSHOT);
    }
    Database db = lookupDatabase(dbPath);
    if (db == null) {
      UNREGISTERED_SNAPSHOT_MISSES.increment();
      log.debug("[l090] snapshot flush skipped: no registered Database for path={}", dbPath);
      return L090_SaveFlushBarrierGuard.FlushResult.skipped(REASON_SNAPSHOT_UNREGISTERED);
    }
    return L090_SaveFlushBarrierGuard.flushBeforeHandoff(
        db, dao, REASON_SNAPSHOT, L090_SaveFlushBarrierGuard.DEFAULT_SNAPSHOT_TIMEOUT_MS);
  }

  public static int registeredCount() {
    purgeClearedEntries();
    return PATH_REGISTRY.size();
  }

  public static long unregisteredSnapshotMisses() {
    return UNREGISTERED_SNAPSHOT_MISSES.sum();
  }

  public static void resetForTest() {
    PATH_REGISTRY.clear();
    UNREGISTERED_SNAPSHOT_MISSES.reset();
    purgeClearedEntries();
  }

  private static Path normalizePath(Path path) {
    return path.toAbsolutePath().normalize();
  }

  private static void purgeClearedEntries() {
    WeakDbEntry stale;
    while ((stale = (WeakDbEntry) REF_QUEUE.poll()) != null) {
      PATH_REGISTRY.remove(stale.key, stale);
    }
  }
}
