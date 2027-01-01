/* 【模块职责】封装世界领主单守护线程调度门面，按目录排期与刷新间隔幂等驱动开窗与超时过期收口。
 * 【上游入口与下游输出】供 FeatureHandler 启动阶段单行接入（紧邻 DailyTimer.start）；下游仅调用 WorldBossCatalog 与 WorldBossService。
 * 【线程模型与不变量】单守护调度线程自重排执行，异常隔离不终止周期；目录缺失或禁用时绝不向空库建表；close() 幂等关闭。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改调度周期或收口逻辑后运行 WorldBossProductionFacadeRegression，禁止绕过 WorldBossService.ensureWindowAt。
 */

package org.jfzr.world.zenithboss;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Production runtime scheduler facade for World Boss (ZenithBoss) window opening and expiration.
 *
 * <p>Single-line upstream integration contract (cross-boundary PR):
 * <ul>
 *   <li>Startup in {@code FeatureHandler} constructor (next to {@code DailyTimer.start}):
 *       {@code this.stopWorldBoss = WorldBossRuntimeScheduler.start(inputCtx).stopHandle();}
 *       or {@code WorldBossRuntimeScheduler.start(database, resourceRoot)}.</li>
 *   <li>Shutdown in {@code FeatureHandler.close()}: invoke {@code stopWorldBoss.run()} or
 *       {@code scheduler.close()}.</li>
 * </ul>
 */
public final class WorldBossRuntimeScheduler implements AutoCloseable {
  public static final long MIN_INTERVAL_SECONDS = 1L;
  public static final long DEFAULT_INTERVAL_SECONDS = 30L;

  private static final Logger log = LoggerFactory.getLogger(WorldBossRuntimeScheduler.class);

  private final Database db;
  private final Supplier<Optional<WorldBossCatalog>> catalogSupplier;
  private final Supplier<Instant> clock;
  private final ScheduledExecutorService executor;
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private volatile long currentIntervalSeconds = DEFAULT_INTERVAL_SECONDS;

  private WorldBossRuntimeScheduler(
      Database db,
      Supplier<Optional<WorldBossCatalog>> catalogSupplier,
      Supplier<Instant> clock,
      ScheduledExecutorService executor) {
    this.db = db;
    this.catalogSupplier = catalogSupplier == null ? Optional::empty : catalogSupplier;
    this.clock = clock == null ? Instant::now : clock;
    this.executor = executor;
    if (executor == null && db == null) {
      this.closed.set(true);
    }
  }

  /**
   * Single-line production entrypoint for {@code FeatureHandler} using {@link GameContext}.
   */
  public static WorldBossRuntimeScheduler start(GameContext context) {
    if (context == null || context.database() == null) {
      return createNoOp();
    }
    Path resourceRoot = Path.of(context.config().effectiveResourceRoot());
    return start(context.database(), resourceRoot);
  }

  /**
   * Single-line production entrypoint accepting a {@link Database} and resource root path.
   */
  public static WorldBossRuntimeScheduler start(Database db, Path resourceRoot) {
    return start(db, catalogSupplierFor(resourceRoot));
  }

  /**
   * Starts a single-daemon-thread scheduler using a custom {@link WorldBossCatalog} supplier.
   */
  public static WorldBossRuntimeScheduler start(
      Database db, Supplier<Optional<WorldBossCatalog>> catalogSupplier) {
    return start(db, catalogSupplier, Instant::now);
  }

  static WorldBossRuntimeScheduler start(
      Database db,
      Supplier<Optional<WorldBossCatalog>> catalogSupplier,
      Supplier<Instant> clock) {
    if (db == null) {
      return createNoOp();
    }
    ScheduledExecutorService timer = createDaemonExecutor();
    WorldBossRuntimeScheduler scheduler =
        new WorldBossRuntimeScheduler(db, catalogSupplier, clock, timer);
    try {
      timer.schedule(scheduler::runScheduledCycle, 0L, TimeUnit.SECONDS);
      return scheduler;
    } catch (RuntimeException ex) {
      scheduler.close();
      throw ex;
    }
  }

  /**
   * Creates a manual (non-threaded) scheduler facade for deterministic {@link #tick(Instant)} calls.
   */
  public static WorldBossRuntimeScheduler createManual(Database db, Path resourceRoot) {
    return createManual(db, catalogSupplierFor(resourceRoot));
  }

  /**
   * Creates a manual (non-threaded) scheduler facade with a custom catalog supplier.
   */
  public static WorldBossRuntimeScheduler createManual(
      Database db, Supplier<Optional<WorldBossCatalog>> catalogSupplier) {
    return new WorldBossRuntimeScheduler(db, catalogSupplier, Instant::now, null);
  }

  public static Supplier<Optional<WorldBossCatalog>> catalogSupplierFor(Path resourceRoot) {
    if (resourceRoot == null) {
      return Optional::empty;
    }
    Path normalized = resourceRoot.toAbsolutePath().normalize();
    return () -> WorldBossCatalog.load(normalized);
  }

  public static long clampIntervalSeconds(WorldBossCatalog catalog) {
    if (catalog == null || !catalog.enabled()) {
      return DEFAULT_INTERVAL_SECONDS;
    }
    return Math.max(MIN_INTERVAL_SECONDS, catalog.updateInterval());
  }

  public Optional<WorldBossService.BossInstance> tick() {
    return tick(clock.get());
  }

  public Optional<WorldBossService.BossInstance> tick(Instant now) {
    if (db == null) {
      return Optional.empty();
    }
    Instant effectiveNow = now == null ? Instant.now() : now;
    Optional<WorldBossCatalog> catalogOpt = loadCatalogSafely();
    if (catalogOpt.isPresent() && catalogOpt.get().enabled()) {
      WorldBossCatalog catalog = catalogOpt.get();
      currentIntervalSeconds = clampIntervalSeconds(catalog);
      return ensureWindowSafely(catalog, effectiveNow);
    }
    currentIntervalSeconds = DEFAULT_INTERVAL_SECONDS;
    expireOverdueSafely(effectiveNow);
    return Optional.empty();
  }

  public long intervalSeconds() {
    return currentIntervalSeconds;
  }

  public Runnable stopHandle() {
    return this::close;
  }

  public boolean isClosed() {
    return closed.get();
  }

  @Override
  public void close() {
    if (closed.compareAndSet(false, true) && executor != null) {
      executor.shutdownNow();
    }
  }

  private void runScheduledCycle() {
    if (closed.get()) {
      return;
    }
    try {
      tick(clock.get());
    } catch (RuntimeException ex) {
      log.warn("[world-boss] scheduled tick failed unexpectedly: {}", ex.toString());
    }
    scheduleNextCycle();
  }

  private void scheduleNextCycle() {
    if (closed.get() || executor == null || executor.isShutdown()) {
      return;
    }
    long delay = Math.max(MIN_INTERVAL_SECONDS, currentIntervalSeconds);
    try {
      executor.schedule(this::runScheduledCycle, delay, TimeUnit.SECONDS);
    } catch (RejectedExecutionException ex) {
      if (!closed.get()) {
        log.warn("[world-boss] failed to reschedule next tick: {}", ex.toString());
      }
    }
  }

  private Optional<WorldBossCatalog> loadCatalogSafely() {
    try {
      Optional<WorldBossCatalog> loaded = catalogSupplier.get();
      return loaded == null ? Optional.empty() : loaded;
    } catch (RuntimeException ex) {
      log.warn("[world-boss] catalog load failed; degrading to fail-closed: {}", ex.getMessage());
      return Optional.empty();
    }
  }

  private Optional<WorldBossService.BossInstance> ensureWindowSafely(
      WorldBossCatalog catalog, Instant now) {
    try {
      return WorldBossService.ensureWindowAt(db, catalog, now);
    } catch (SQLException | RuntimeException ex) {
      log.warn("[world-boss] ensureWindowAt failed at {}: {}", now, ex.toString());
      return Optional.empty();
    }
  }

  private void expireOverdueSafely(Instant now) {
    try {
      WorldBossService.expireOverdue(db, now);
    } catch (SQLException | RuntimeException ex) {
      log.warn("[world-boss] expireOverdue failed at {}: {}", now, ex.toString());
    }
  }

  private static ScheduledExecutorService createDaemonExecutor() {
    return Executors.newSingleThreadScheduledExecutor(
        task -> {
          Thread thread = new Thread(task, "world-boss-scheduler");
          thread.setDaemon(true);
          return thread;
        });
  }

  private static WorldBossRuntimeScheduler createNoOp() {
    WorldBossRuntimeScheduler noOp =
        new WorldBossRuntimeScheduler(null, Optional::empty, Instant::now, null);
    noOp.closed.set(true);
    return noOp;
  }
}
