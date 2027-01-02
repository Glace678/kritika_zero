// 【模块职责】给本机操作界面提供真正独立于浏览器轮询的 20 Hz 单房间 Java 时钟。
// 【上下游】标准输入仅传已分类的道场命令，单所有者调度器返回可显示快照；不使用网络。
// 【线程模型与不变量】状态只在同一线程访问；迟唤醒跳过失去的时间槽，不突发补拍。
// 【修改指南】轮询不许推进虚拟拍；无人关注 2 秒后松开移动/格挡并暂停该练习时钟。
package org.jfzr.feature.dojo;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.admin.AdminSupport;

public final class ClockedSparring implements AutoCloseable {
  private static final Set<String> CONTROL = Set.of("walk", "guard", "dodge", "counter", "wall");
  private static final long IDLE = 2_000_000_000L;
  private final StockNpcDecisionBook book;
  private volatile Thread ownerThread;
  private final ScheduledThreadPoolExecutor owner =
      new ScheduledThreadPoolExecutor(
          1,
          task -> {
            var thread = new Thread(task, "p18-clocked-dojo-owner");
            thread.setDaemon(true);
            ownerThread = thread;
            return thread;
          });
  private SparringConsole studio;
  private final DojoTiming timing = new DojoTiming();
  private long next, lastRequest, missed;
  private boolean idle;

  ClockedSparring(StockNpcDecisionBook book) {
    this.book = book;
    owner.setRemoveOnCancelPolicy(true);
    owner.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    owner.execute(
        () -> {
          next = System.nanoTime() + SparringRoom.STEP_NANOS;
          owner.schedule(this::pulse, SparringRoom.STEP_NANOS, TimeUnit.NANOSECONDS);
        });
  }

  private void pulse() {
    long now = System.nanoTime();
    long delta = now - next;
    long skipped = delta > 0 ? delta / SparringRoom.STEP_NANOS : 0L;
    try {
      stepStudio(now, skipped);
    } catch (RuntimeException failure) {
      System.err.println(
          "clocked sparring pulse failed: " + SparringConsole.errorMessage(failure));
    } finally {
      advanceClock(now, skipped);
      scheduleNextPulse();
    }
  }

  private void stepStudio(long now, long skipped) {
    if (studio != null && now - lastRequest <= IDLE) {
      studio.current().advance();
      timing.record(next, now, System.nanoTime());
      missed += skipped;
    } else if (studio != null && !idle) {
      studio.current().walk(0, 0);
      studio.current().guard(false);
      idle = true;
    }
  }

  private void advanceClock(long now, long skipped) {
    long maxSteps = Long.MAX_VALUE / SparringRoom.STEP_NANOS - 1;
    if (skipped >= maxSteps) {
      next = now + SparringRoom.STEP_NANOS;
    } else {
      next += SparringRoom.STEP_NANOS * (skipped + 1);
    }
  }

  private void scheduleNextPulse() {
    if (owner.isShutdown()) {
      return;
    }
    try {
      owner.schedule(this::pulse, Math.max(1L, next - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (RejectedExecutionException closed) {
      if (!owner.isShutdown()) {
        throw closed;
      }
    }
  }

  private void touchActivity() {
    lastRequest = System.nanoTime();
    idle = false;
  }

  private void abortStudio() {
    if (studio != null) {
      studio.abortRecording();
      studio = null;
    }
  }

  Object onOwner(String[] words) throws SQLException {
    if (words[0].equals("info")) {
      requireSingleWord(words);
      return Map.of(
          "host",
          "p18-clocked-dojo-v1",
          "armed",
          studio != null,
          "step_ns",
          SparringRoom.STEP_NANOS);
    }
    if (words[0].equals("perf")) {
      requireSingleWord(words);
      return timing.report();
    }
    if (words[0].equals("view")) {
      requireSingleWord(words);
      var result = new HashMap<String, Object>();
      result.put("enabled", true);
      result.put("armed", studio != null);
      if (studio != null) {
        result.put("room", snapshot());
      }
      return result;
    }
    if (words[0].equals("lesson")) {
      Object snap = lesson(words);
      touchActivity();
      return snap;
    }
    if (studio == null) {
      throw new IllegalStateException("choose a lesson before sending controls");
    }
    if (words[0].equals("state")) {
      requireSingleWord(words);
      return snapshot();
    }
    if (CONTROL.contains(words[0])) {
      Object result = studio.command(words);
      touchActivity();
      return result;
    }
    throw new IllegalArgumentException("unsupported real-clock practice event");
  }

  private static void requireSingleWord(String[] words) {
    if (words.length != 1) {
      throw new IllegalArgumentException("wrong number of real-clock command arguments");
    }
  }

  private Object snapshot() {
    var value = new HashMap<>(studio.current().snapshot());
    value.put("clock", "independent_monotonic");
    value.put("missed_wall_slots", missed);
    value.put("perf_owner", timing.latest());
    return value;
  }

  private Object lesson(String[] w) throws SQLException {
    if (w.length != 4
        || !Set.of("10", "40", "70").contains(w[1])
        || !Set.of("solo", "squad").contains(w[3])) {
      throw new IllegalArgumentException("lesson 10|40|70 mode solo|squad");
    }
    var fresh = new SparringConsole(book);
    fresh.command(new String[] {"open", w[1], w[2]});
    if (w[1].equals("40")) {
      fresh.command(new String[] {"spawn", "GoblinThrower", "rear", "3.6", "0", "0"});
    } else {
      fresh.command(new String[] {"spawn", "GoblinInfantry", "front", "1.35", "0", "0"});
    }
    if (w[3].equals("squad")) {
      fresh.command(new String[] {"spawn", "Goblin", "front", "-.95", "0", ".95"});
      fresh.command(new String[] {"spawn", "GoblinThrower", "rear", "-3.8", "0", "-1"});
    }
    abortStudio();
    studio = fresh;
    timing.reset();
    missed = 0;
    return studio.current().snapshot();
  }

  private Object dispatch(String line) throws Exception {
    var queued = new AtomicBoolean(true);
    var words = line.trim().split("\\s+");
    var future = owner.submit(() -> {
      if (!queued.getAndSet(false)) {
        throw new TimeoutException("practice command expired before it started");
      }
      return onOwner(words);
    });
    try {
      return future.get(3, TimeUnit.SECONDS);
    } catch (TimeoutException elapsed) {
      if (queued.getAndSet(false)) {
        future.cancel(false);
        throw new TimeoutException("practice command expired before it started");
      }
      throw new TimeoutException("practice command already started; check its state before retrying");
    } catch (InterruptedException stopped) {
      if (queued.getAndSet(false)) {
        future.cancel(false);
      }
      throw stopped;
    } catch (ExecutionException failure) {
      if (failure.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw failure;
    }
  }

  private void serve(BufferedReader input) throws Exception {
    for (String line; (line = input.readLine()) != null; ) {
      if (line.equals("quit")) {
        return;
      }
      if (line.isBlank()) {
        continue;
      }
      try {
        Object response = dispatch(line);
        System.out.println(AdminSupport.json(Map.of("ok", true, "value", response)));
      } catch (TimeoutException busy) {
        System.out.println(
            AdminSupport.json(
                Map.of(
                    "ok",
                    false,
                    "retryable",
                    true,
                    "error",
                    SparringConsole.errorMessage(busy))));
      } catch (IllegalArgumentException | IllegalStateException | SQLException problem) {
        System.out.println(
            AdminSupport.json(
                Map.of("ok", false, "error", SparringConsole.errorMessage(problem))));
      }
    }
  }

  @Override
  public void close() {
    Future<?> cleanup = null;
    try {
      if (Thread.currentThread() == ownerThread) {
        abortStudio();
      } else if (!owner.isShutdown()) {
        cleanup = owner.submit(this::abortStudio);
        cleanup.get(2, TimeUnit.SECONDS);
      }
    } catch (InterruptedException e) {
      if (cleanup != null) {
        cleanup.cancel(true);
      }
      Thread.currentThread().interrupt();
    } catch (TimeoutException | ExecutionException | RejectedExecutionException e) {
      if (cleanup != null) {
        cleanup.cancel(true);
      }
    } finally {
      owner.shutdownNow();
      if (Thread.currentThread() != ownerThread) {
        try {
          owner.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 2) {
      throw new IllegalArgumentException("ClockedSparring INDEX SHA256");
    }
    try (var book = new StockNpcDecisionBook(Path.of(args[0]), args[1]);
        var host = new ClockedSparring(book);
        var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
      host.serve(in);
    }
  }
}
