/* 【模块职责】封装世界领主生产定时调度门面，按目录排期与刷新间隔幂等驱动开窗与过期收口。
 * 【上游入口与下游输出】供 FeatureHandler 启动与停服关闭；读取 WorldBossCatalog 并委派 WorldBossService 开窗/收口。
 * 【线程模型与不变量】单守护线程周期调度且支持显式关闭；目录缺失或异常安全降级，绝不向空库建表。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改调度周期、降级或关停逻辑后运行 WorldBossProductionFacadeRegression。
 */

package org.jfzr.world.zenithboss;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.sql.Connection;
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
 * Production scheduler facade for World Boss (ZenithBoss) window lifecycle management.
 *
 * <p>Cross-boundary 1-line integration contract for {@code FeatureHandler}:
 * <ul>
 *   <li>Startup (adjacent to {@code DailyTimer.start(inputCtx, this)}):
 *       {@code this.stopWorldBoss = WorldBossRuntimeScheduler.start(inputCtx.database(), inputCtx.config().effectiveResourceRoot());}</li>
 *   <li>Shutdown (inside {@code FeatureHandler.close()}):
 *       {@code stopWorldBoss.run();}</li>
 * </ul>
 */
public final class WorldBossRuntimeScheduler implements AutoCloseable, Runnable {
  public static final long MIN_INTERVAL_SECONDS = 1L;
  public static final long DEFAULT_INTERVAL_SECONDS = 30L;

  private static final Logger log = LoggerFactory.getLogger(WorldBossRuntimeScheduler.class);

  private final Database db;
  private final Supplier<Optional<WorldBossCatalog>> catalogSupplier;
  private final ScheduledExecutorService executor;
  private final AtomicBoolean closed = new AtomicBoolean(false);

  private WorldBossRuntimeScheduler(
      Database db,
      Supplier<Optional<WorldBossCatalog>> catalogSupplier,
      ScheduledExecutorService executor) {
    this.db = db;
    this.catalogSupplier = catalogSupplier;
    this.executor = executor;
    if (executor == null) {
      closed.set(true);
    }
  }

  public static WorldBossRuntimeScheduler start(GameContext context) {
    if (context == null || context.database() == null) {
      return noOp();
    }
    String root = context.config() == null ? null : context.config().effectiveResourceRoot();
    return start(context.database(), root);
  }

  public static WorldBossRuntimeScheduler start(Database db, String resourceRoot) {
    return start(db, supplierFromPathString(resourceRoot));
  }

  public static WorldBossRuntimeScheduler start(Database db, Path resourceRoot) {
    return start(db, supplierFromPath(resourceRoot));
  }

  public static WorldBossRuntimeScheduler start(
      Database db, Supplier<Optional<WorldBossCatalog>> catalogSupplier) {
    if (db == null) {
      return noOp();
    }
    Supplier<Optional<WorldBossCatalog>> safeSupplier =
        catalogSupplier == null ? Optional::empty : catalogSupplier;
    ScheduledExecutorService timer = createDaemonExecutor();
    WorldBossRuntimeScheduler scheduler =
        new WorldBossRuntimeScheduler(db, safeSupplier, timer);
    try {
      timer.schedule(scheduler::runScheduledTick, 0L, TimeUnit.SECONDS);
      return scheduler;
    } catch (RuntimeException failure) {
      scheduler.close();
      throw failure;
    }
  }

  public static WorldBossRuntimeScheduler forManualTick(Database db, Path resourceRoot) {
    return forManualTick(db, supplierFromPath(resourceRoot));
  }

  public static WorldBossRuntimeScheduler forManualTick(
      Database db, Supplier<Optional<WorldBossCatalog>> catalogSupplier) {
    Supplier<Optional<WorldBossCatalog>> safeSupplier =
        catalogSupplier == null ? Optional::empty : catalogSupplier;
    return new WorldBossRuntimeScheduler(db, safeSupplier, null);
  }

  public static long resolveIntervalSeconds(Optional<WorldBossCatalog> catalog) {
    if (catalog == null || catalog.isEmpty() || !catalog.get().enabled()) {
      return DEFAULT_INTERVAL_SECONDS;
    }
    return Math.max(MIN_INTERVAL_SECONDS, catalog.get().updateInterval());
  }

  public Optional<WorldBossService.BossInstance> tick(Instant now) {
    if (db == null) {
      return Optional.empty();
    }
    Instant clock = now == null ? Instant.now() : now;
    Optional<WorldBossCatalog> catalogOpt = loadCatalogSafe();
    if (catalogOpt.isEmpty() || !catalogOpt.get().enabled()) {
      expireOverdueIfSchemaExists(clock);
      return Optional.empty();
    }
    return ensureWindowSafe(catalogOpt.get(), clock);
  }

  public boolean isClosed() {
    return closed.get();
  }

  @Override
  public void run() {
    close();
  }

  @Override
  public void close() {
    if (closed.compareAndSet(false, true) && executor != null) {
      executor.shutdownNow();
    }
  }

  private void runScheduledTick() {
    if (closed.get()) {
      return;
    }
    long delaySeconds = DEFAULT_INTERVAL_SECONDS;
    try {
      Optional<WorldBossCatalog> catalogOpt = loadCatalogSafe();
      delaySeconds = resolveIntervalSeconds(catalogOpt);
      Instant now = Instant.now();
      if (catalogOpt.isEmpty() || !catalogOpt.get().enabled()) {
        expireOverdueIfSchemaExists(now);
      } else {
        ensureWindowSafe(catalogOpt.get(), now);
      }
    } catch (RuntimeException failure) {
      log.warn("[worldboss] scheduled tick failed: {}", failure.toString());
    } finally {
      scheduleNext(delaySeconds);
    }
  }

  private void scheduleNext(long delaySeconds) {
    if (closed.get() || executor == null || executor.isShutdown()) {
      return;
    }
    long safeDelay = Math.max(MIN_INTERVAL_SECONDS, delaySeconds);
    try {
      executor.schedule(this::runScheduledTick, safeDelay, TimeUnit.SECONDS);
    } catch (RejectedExecutionException ignored) {
      log.debug("[worldboss] scheduler stopped before next tick");
    }
  }

  private Optional<WorldBossService.BossInstance> ensureWindowSafe(
      WorldBossCatalog catalog, Instant clock) {
    try {
      return WorldBossService.ensureWindowAt(db, catalog, clock);
    } catch (SQLException | RuntimeException failure) {
      log.warn("[worldboss] ensureWindowAt failed: {}", failure.toString());
      return Optional.empty();
    }
  }

  private void expireOverdueIfSchemaExists(Instant clock) {
    try {
      boolean needsExpire;
      try (Connection conn = db.open()) {
        if (!WorldBossService.hasSchema(conn)) {
          return;
        }
        needsExpire = WorldBossService.hasOverdueActive(conn, clock.getEpochSecond());
      }
      if (needsExpire) {
        WorldBossService.expireOverdue(db, clock);
      }
    } catch (SQLException | RuntimeException failure) {
      log.warn("[worldboss] overdue expiration failed: {}", failure.toString());
    }
  }

  private Optional<WorldBossCatalog> loadCatalogSafe() {
    try {
      Optional<WorldBossCatalog> loaded = catalogSupplier.get();
      return loaded == null ? Optional.empty() : loaded;
    } catch (RuntimeException failure) {
      log.warn("[worldboss] catalog load failed; degrading to no-op: {}", failure.getMessage());
      return Optional.empty();
    }
  }

  private static Supplier<Optional<WorldBossCatalog>> supplierFromPathString(String resourceRoot) {
    if (resourceRoot == null || resourceRoot.isBlank()) {
      return Optional::empty;
    }
    try {
      return supplierFromPath(Path.of(resourceRoot).toAbsolutePath().normalize());
    } catch (InvalidPathException failure) {
      log.warn("[worldboss] invalid resource root '{}': {}", resourceRoot, failure.getMessage());
      return Optional::empty;
    }
  }

  private static Supplier<Optional<WorldBossCatalog>> supplierFromPath(Path resourceRoot) {
    if (resourceRoot == null) {
      return Optional::empty;
    }
    Path normalized = resourceRoot.toAbsolutePath().normalize();
    return () -> WorldBossCatalog.load(normalized);
  }

  private static ScheduledExecutorService createDaemonExecutor() {
    return Executors.newSingleThreadScheduledExecutor(
        task -> {
          Thread thread = new Thread(task, "world-boss-scheduler");
          thread.setDaemon(true);
          return thread;
        });
  }

  private static WorldBossRuntimeScheduler noOp() {
    return new WorldBossRuntimeScheduler(null, Optional::empty, null);
  }
}
