// 【模块职责】验证 CombatFeedbackSync 的 4 参单次异常即停、5 参瞬时故障恢复与连续 5 次熔断，以及 VirtualMachineError 透传契约。
// 【上游入口与下游输出】通过 EmbeddedChannel 与反射驱动 CombatFeedbackSync.schedule 及 runScheduledPublish，不依赖外部网络或数据库。
// 【线程模型与不变量】单线程确定性推进 EmbeddedChannel 时钟，断言不同重载的失败上限与计数清零语义严格隔离且不吞致命错误。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 CombatFeedbackSync 调度重试策略时须同步验证本测试、RecoveryRegression 与 P12CombatReportRegression。

package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.ScheduledFuture;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.jfzr.combat.CombatFeedbackSync;

public final class L129CombatFeedbackSyncContractTest {
  private L129CombatFeedbackSyncContractTest() {}

  private static final class SyntheticVmError extends VirtualMachineError {
    private static final long serialVersionUID = 1L;

    SyntheticVmError(String message) {
      super(message);
    }
  }

  public static void main(String[] args) throws Exception {
    verifyFourArgStopsOnSingleRuntimeException();
    verifyFiveArgRecoversAndResetsConsecutiveFailures();
    verifyFiveArgCircuitBreaksAtFiveConsecutiveFailures();
    verifyVirtualMachineErrorRethrownByRunScheduledPublish();
    verifyVirtualMachineErrorTerminatesFiveArgSchedule();
    verifyNonPositiveFailureLimitClampsToOne();
    System.out.println("PASS: L129CombatFeedbackSyncContractTest");
  }

  private static void verifyFourArgStopsOnSingleRuntimeException() throws Exception {
    Method schedule4 =
        CombatFeedbackSync.class.getDeclaredMethod(
            "schedule", EventExecutor.class, BooleanSupplier.class, Runnable.class, Runnable.class);
    schedule4.setAccessible(true);

    var channel = new EmbeddedChannel();
    try {
      channel.freezeTime();
      var attempts = new AtomicInteger();
      var stopped = new AtomicInteger();
      schedule4.invoke(
          null,
          channel.eventLoop(),
          (BooleanSupplier) () -> true,
          (Runnable)
              () -> {
                attempts.incrementAndGet();
                throw new IllegalStateException("single-shot failure");
              },
          (Runnable) stopped::incrementAndGet);

      channel.runScheduledPendingTasks();
      channel.runPendingTasks();
      check(attempts.get() == 1, "4-arg schedule should invoke publish once before stopping");
      check(stopped.get() == 1, "4-arg schedule should trigger stopped callback immediately");

      channel.advanceTimeBy(300, TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();
      channel.runPendingTasks();
      check(attempts.get() == 1, "4-arg schedule must not run again after cancellation");
      check(stopped.get() == 1, "4-arg stopped callback must only run once");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyFiveArgRecoversAndResetsConsecutiveFailures() throws Exception {
    Method schedule5 =
        CombatFeedbackSync.class.getDeclaredMethod(
            "schedule",
            EventExecutor.class,
            BooleanSupplier.class,
            Runnable.class,
            Runnable.class,
            int.class);
    schedule5.setAccessible(true);

    var channel = new EmbeddedChannel();
    try {
      channel.freezeTime();
      var active = new AtomicBoolean(true);
      var attempts = new AtomicInteger();
      var successes = new AtomicInteger();
      var stopped = new AtomicInteger();

      Runnable flaky =
          () -> {
            int n = attempts.incrementAndGet();
            if (n <= 2 || (n >= 4 && n <= 7)) {
              throw new IllegalStateException("transient failure #" + n);
            }
            successes.incrementAndGet();
            if (n >= 8) {
              active.set(false);
            }
          };

      schedule5.invoke(
          null,
          channel.eventLoop(),
          (BooleanSupplier) active::get,
          flaky,
          (Runnable) stopped::incrementAndGet,
          50);

      channel.runPendingTasks();
      channel.runScheduledPendingTasks();
      for (int tick = 2; tick <= 8; tick++) {
        check(stopped.get() == 0, "5-arg schedule must survive transient failures at tick " + tick);
        channel.advanceTimeBy(50, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();
      }
      check(attempts.get() == 8 && successes.get() == 2, "success must reset consecutive counter");
      check(stopped.get() == 0, "schedule should still be active before inactive tick");

      channel.advanceTimeBy(50, TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();
      channel.runPendingTasks();
      check(stopped.get() == 1, "5-arg schedule should stop cleanly once active is false");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyFiveArgCircuitBreaksAtFiveConsecutiveFailures() throws Exception {
    Method schedule5 =
        CombatFeedbackSync.class.getDeclaredMethod(
            "schedule",
            EventExecutor.class,
            BooleanSupplier.class,
            Runnable.class,
            Runnable.class,
            int.class);
    schedule5.setAccessible(true);

    var channel = new EmbeddedChannel();
    try {
      channel.freezeTime();
      var attempts = new AtomicInteger();
      var stopped = new AtomicInteger();
      schedule5.invoke(
          null,
          channel.eventLoop(),
          (BooleanSupplier) () -> true,
          (Runnable)
              () -> {
                attempts.incrementAndGet();
                throw new IllegalStateException("persistent failure");
              },
          (Runnable) stopped::incrementAndGet,
          50);

      channel.runPendingTasks();
      channel.runScheduledPendingTasks();
      for (int i = 0; i < 7; i++) {
        channel.advanceTimeBy(50, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();
      }
      channel.runPendingTasks();
      check(attempts.get() == 5, "5-arg schedule should stop after exactly 5 consecutive failures");
      check(stopped.get() == 1, "5-arg circuit breaker should invoke stopped callback once");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyVirtualMachineErrorRethrownByRunScheduledPublish() throws Exception {
    Method runPublish =
        CombatFeedbackSync.class.getDeclaredMethod(
            "runScheduledPublish",
            BooleanSupplier.class,
            Runnable.class,
            AtomicReference.class,
            AtomicBoolean.class,
            AtomicInteger.class,
            int.class);
    runPublish.setAccessible(true);

    var holder = new AtomicReference<ScheduledFuture<?>>();
    var cancelled = new AtomicBoolean();
    var consecutive = new AtomicInteger();
    boolean rethrown = false;
    try {
      runPublish.invoke(
          null,
          (BooleanSupplier) () -> true,
          (Runnable)
              () -> {
                throw new SyntheticVmError("fatal vm error");
              },
          holder,
          cancelled,
          consecutive,
          5);
    } catch (InvocationTargetException ex) {
      rethrown = ex.getCause() instanceof SyntheticVmError;
    }
    check(rethrown, "runScheduledPublish must rethrow VirtualMachineError without swallowing");
    check(consecutive.get() == 0, "VirtualMachineError must not be counted as RuntimeException");
  }

  private static void verifyVirtualMachineErrorTerminatesFiveArgSchedule() throws Exception {
    Method schedule5 =
        CombatFeedbackSync.class.getDeclaredMethod(
            "schedule",
            EventExecutor.class,
            BooleanSupplier.class,
            Runnable.class,
            Runnable.class,
            int.class);
    schedule5.setAccessible(true);

    var channel = new EmbeddedChannel();
    try {
      channel.freezeTime();
      var attempts = new AtomicInteger();
      var stopped = new AtomicInteger();
      schedule5.invoke(
          null,
          channel.eventLoop(),
          (BooleanSupplier) () -> true,
          (Runnable)
              () -> {
                attempts.incrementAndGet();
                throw new SyntheticVmError("fatal scheduled vm error");
              },
          (Runnable) stopped::incrementAndGet,
          50);

      channel.runPendingTasks();
      channel.runScheduledPendingTasks();
      channel.advanceTimeBy(200, TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();
      channel.runPendingTasks();
      check(attempts.get() == 1, "VirtualMachineError must terminate 5-arg schedule immediately");
      check(stopped.get() == 1, "VirtualMachineError termination must still invoke stopped");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyNonPositiveFailureLimitClampsToOne() throws Exception {
    Method schedule6 =
        CombatFeedbackSync.class.getDeclaredMethod(
            "schedule",
            EventExecutor.class,
            BooleanSupplier.class,
            Runnable.class,
            Runnable.class,
            int.class,
            int.class);
    schedule6.setAccessible(true);

    var channel = new EmbeddedChannel();
    try {
      channel.freezeTime();
      var attempts = new AtomicInteger();
      var stopped = new AtomicInteger();
      schedule6.invoke(
          null,
          channel.eventLoop(),
          (BooleanSupplier) () -> true,
          (Runnable)
              () -> {
                attempts.incrementAndGet();
                throw new IllegalStateException("clamped limit failure");
              },
          (Runnable) stopped::incrementAndGet,
          50,
          0);

      channel.runScheduledPendingTasks();
      channel.runPendingTasks();
      check(attempts.get() == 1 && stopped.get() == 1, "failureLimit <= 0 must clamp to 1");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
