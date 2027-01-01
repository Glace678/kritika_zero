// 【模块职责】提供组队活跃副本的边界内 2 秒轻量级后台生命周期观测器，自动驱动会话感知对账与超时回收。
// 【上游入口与下游输出】仅由 PartyRuntimeService 生产构造器启动，周期调用 tickMaintenance 并支持系统属性开关、显式关闭与弱引用自回收。
// 【线程模型与不变量】单线程 daemon 调度器（party-run-observer），仅弱引用宿主并在宿主被 GC 回收后通过 Cleaner 与 tick 双重自停；无工作时零开销快速返回，异常不中断调度。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 org.jfzr.party.PartyLifecycleObserverAndMazeRegression 校验启停、自回收与观测闭环。

package org.jfzr.party;

import java.lang.ref.Cleaner;
import java.lang.ref.WeakReference;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Self-contained periodic observer driving PartyRuntimeService maintenance in production. */
final class PartyRunLifecycleObserver implements AutoCloseable {
  static final String ENABLED_PROPERTY = "jfzr.party.runObserver.enabled";
  static final long DEFAULT_INTERVAL_MS = 2_000L;
  private static final Logger log = LoggerFactory.getLogger(PartyRunLifecycleObserver.class);
  private static final Cleaner CLEANER = Cleaner.create();

  private record CleanupAction(AtomicBoolean closed, ScheduledExecutorService scheduler)
      implements Runnable {
    @Override
    public void run() {
      if (closed.compareAndSet(false, true)) {
        scheduler.shutdownNow();
      }
    }
  }

  private final WeakReference<PartyRuntimeService> serviceRef;
  private final long intervalMs;
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private final ScheduledExecutorService scheduler;
  private final Cleaner.Cleanable cleanable;

  PartyRunLifecycleObserver(PartyRuntimeService service) {
    this(service, DEFAULT_INTERVAL_MS);
  }

  PartyRunLifecycleObserver(PartyRuntimeService service, long intervalMs) {
    PartyRuntimeService target = Objects.requireNonNull(service);
    this.serviceRef = new WeakReference<>(target);
    this.intervalMs = Math.max(50L, intervalMs);
    this.scheduler =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "party-run-observer");
              thread.setDaemon(true);
              return thread;
            });
    this.cleanable = CLEANER.register(target, new CleanupAction(this.closed, this.scheduler));
    this.scheduler.scheduleWithFixedDelay(
        this::runTickSafely, this.intervalMs, this.intervalMs, TimeUnit.MILLISECONDS);
  }

  static boolean isEnabledByProperty() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "true"));
  }

  boolean isRunning() {
    return !closed.get() && !scheduler.isShutdown();
  }

  private void runTickSafely() {
    if (closed.get()) {
      return;
    }
    PartyRuntimeService target = serviceRef.get();
    if (target == null) {
      close();
      return;
    }
    try {
      if (!target.hasWorkForObserver()) {
        return;
      }
      target.tickMaintenance();
    } catch (RuntimeException ex) {
      log.warn("[party-run-observer] maintenance tick failed: {}", ex.getMessage(), ex);
    }
  }

  @Override
  public void close() {
    cleanable.clean();
  }
}
