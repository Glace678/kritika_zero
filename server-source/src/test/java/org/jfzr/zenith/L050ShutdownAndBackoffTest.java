// 【模块职责】验证 ServerListenerRun 四阶段停机排序、start() 前置钩子注册与 Bootstrap 受控崩溃退避策略。
// 【上游入口与下游输出】独立回归入口，注入阶段观察钩子与可控时钟/休眠器验证停机次序、熔断与快速失败契约。
// 【线程模型与不变量】所有测试在临时目录与随机回环端口隔离运行，结束后释放端口并清理临时文件。
// 【安全修改指南】调整 ServerListenerRun 停机阶段或 Bootstrap 退避策略后必须执行本测试并保持 0 退出码。
package org.jfzr.zenith;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.Bootstrap;
import org.jfzr.ServerListenerRun;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.game.GameContext;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.runtime.p18.RuntimeTelemetry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L050ShutdownAndBackoffTest {
  private static int assertions;

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("jfzr-l050-shutdown-backoff-");
    try {
      testShutdownPhaseOrderingAndLoggerName(workDir);
      testPreRegisteredShutdownHookInStartAndAutoUnregister(workDir);
      testExponentialBackoffAndCircuitBreaker();
      testFailFastOnNonRetryableExceptions();
      testResetWindowResetsBackoffCounter();
      testZombiePortEnvCheckAbortsRetry(workDir);
      testDefaultZeroMaxRestartsDoesNotRetry();
      testBootstrapInjectsSharedGuardianAndClosesContextOnce(workDir);
      testRuntimeTelemetryPairedStopAndDeadFieldRemoved(workDir);
      testConcurrentCloseDuringStartPreventsLeaks(workDir);
      System.out.println("PASS L050ShutdownAndBackoffTest (" + assertions + " assertions)");
    } finally {
      deleteTree(workDir);
    }
  }

  private static void testShutdownPhaseOrderingAndLoggerName(Path workDir) throws Exception {
    Logger logger = (Logger) readStaticField(ServerListenerRun.class, "log");
    check(
        ServerListenerRun.class.getName().equals(logger.getName()),
        "ServerListenerRun logger must use ServerListenerRun.class, got: " + logger.getName());

    int wsPort = freePort();
    int gwPort = freePort();
    int gamePort = freePort();
    Path dbPath = workDir.resolve("order.db");
    ServerConfig config = testConfig(wsPort, gwPort, gamePort, dbPath);

    CopyOnWriteArrayList<String> steps = new CopyOnWriteArrayList<>();
    try (GameContext context = openContext(config)) {
      ServerListenerRun runtime = newServerListenerRun(config, context, () -> {});
      runtime.setCloseStepListener(steps::add);
      invokeStart(runtime, true, true, true, true, 30L);
      runtime.close();
    }

    int tcp0 = indexOfRequired(steps, "tcp-listener-0");
    int tcp1 = indexOfRequired(steps, "tcp-listener-1");
    int tcp2 = indexOfRequired(steps, "tcp-listener-2");
    int nettyBoss = indexOfRequired(steps, "netty-boss");
    int nettyWorker = indexOfRequired(steps, "netty-worker");
    int combatReport = indexOfRequired(steps, "combat-report-listener");
    int gmNotice = indexOfRequired(steps, "gm-notice-broadcaster");
    int auctionScheduler = indexOfRequired(steps, "auction-expiry-scheduler");
    int aiScheduler = indexOfRequired(steps, "monster-ai-scheduler");
    int buffScheduler = indexOfRequired(steps, "buff-scheduler");
    int tradeScheduler = indexOfRequired(steps, "trade-expiry-scheduler");
    int returnee = indexOfRequired(steps, "returnee-observations");
    int writeLane = indexOfRequired(steps, "sqlite-write-lane");
    int guardian = indexOfRequired(steps, "save-guardian");
    int gameContext = indexOfRequired(steps, "game-context");

    int lastIngress = Math.max(Math.max(tcp0, Math.max(tcp1, tcp2)), Math.max(nettyBoss, nettyWorker));
    int firstScheduler = Math.min(
        Math.min(combatReport, gmNotice),
        Math.min(Math.min(auctionScheduler, aiScheduler), Math.min(buffScheduler, tradeScheduler)));
    int lastScheduler = Math.max(
        Math.max(combatReport, gmNotice),
        Math.max(Math.max(auctionScheduler, aiScheduler), Math.max(buffScheduler, Math.max(tradeScheduler, returnee))));

    check(lastIngress < firstScheduler,
        "TCP listeners and Netty worker must close before schedulers/callbacks: " + steps);
    check(lastScheduler < writeLane,
        "Schedulers and returnee observations must stop before sqlite-write-lane: " + steps);
    check(writeLane < guardian && guardian < gameContext,
        "Persistence resources must close in order lane -> guardian -> context: " + steps);
  }

  private static void testPreRegisteredShutdownHookInStartAndAutoUnregister(Path workDir)
      throws Exception {
    int wsPort = freePort();
    int gwPort = freePort();
    int gamePort = freePort();
    Path dbPath = workDir.resolve("hook.db");
    ServerConfig config = testConfig(wsPort, gwPort, gamePort, dbPath);

    try (GameContext context = openContext(config)) {
      ServerListenerRun runtime = newServerListenerRun(config, context, null);
      // Only call start(), never awaitShutdown().
      invokeStart(runtime, false, false, false, false, 30L);
      Thread hook = (Thread) readField(runtime, "shutdownHook");
      check(hook != null, "start() must register server-shutdown hook before awaitShutdown()");
      check("server-shutdown".equals(hook.getName()), "hook name must be server-shutdown");

      boolean alreadyRegistered = false;
      try {
        Runtime.getRuntime().addShutdownHook(hook);
      } catch (IllegalArgumentException expected) {
        alreadyRegistered = true;
      }
      check(alreadyRegistered, "server-shutdown hook must already be registered in JVM after start()");

      runtime.close();
      check(!Runtime.getRuntime().removeShutdownHook(hook),
          "close() must automatically unregister server-shutdown hook");
    }
  }

  private static void testExponentialBackoffAndCircuitBreaker() {
    List<Long> sleeps = new ArrayList<>();
    AtomicInteger attempts = new AtomicInteger();
    AtomicInteger envChecks = new AtomicInteger();
    AtomicLong clock = new AtomicLong(1000L);

    boolean threw = false;
    try {
      Bootstrap.runWithRestartBackoff(
          4,
          1000L,
          4000L,
          60000L,
          envChecks::incrementAndGet,
          () -> {
            attempts.incrementAndGet();
            clock.addAndGet(50L);
            throw new IllegalStateException("simulated crash #" + attempts.get());
          },
          clock::get,
          delay -> {
            sleeps.add(delay);
            clock.addAndGet(delay);
          });
    } catch (IllegalStateException expected) {
      threw = true;
    } catch (Exception unexpected) {
      throw new AssertionError("Expected IllegalStateException, got: " + unexpected, unexpected);
    }

    check(threw, "must rethrow final crash after hitting maxRestarts");
    check(attempts.get() == 5, "1 initial + 4 restarts = 5 attempts, got: " + attempts.get());
    check(envChecks.get() == 4, "envCheck must run before each retry (4 times), got: " + envChecks.get());
    check(List.of(1000L, 2000L, 4000L, 4000L).equals(sleeps),
        "exponential backoff capped at 4000ms mismatch: " + sleeps);
  }

  private static void testFailFastOnNonRetryableExceptions() {
    List<Exception> nonRetryables = List.of(
        new IllegalArgumentException("bad config"),
        new FileAlreadyExistsException("existing.db"),
        new InterruptedException("shutdown signal"),
        new RuntimeException("wrapped config error", new IllegalArgumentException("inner")));

    for (Exception sample : nonRetryables) {
      List<Long> sleeps = new ArrayList<>();
      AtomicInteger attempts = new AtomicInteger();
      AtomicInteger envChecks = new AtomicInteger();
      boolean threw = false;
      try {
        Bootstrap.runWithRestartBackoff(
            5,
            1000L,
            30000L,
            60000L,
            envChecks::incrementAndGet,
            () -> {
              attempts.incrementAndGet();
              throw sample;
            },
            () -> 1000L,
            sleeps::add);
      } catch (Exception caught) {
        threw = (caught == sample);
      } finally {
        Thread.interrupted();
      }
      check(threw, "non-retryable exception must propagate directly: " + sample.getClass().getSimpleName());
      check(attempts.get() == 1, "non-retryable exception must not retry, attempts=" + attempts.get());
      check(sleeps.isEmpty(), "non-retryable exception must not sleep: " + sleeps);
      check(envChecks.get() == 0, "non-retryable exception must not trigger envCheck");
    }
  }

  private static void testResetWindowResetsBackoffCounter() throws Exception {
    List<Long> sleeps = new ArrayList<>();
    AtomicInteger attempts = new AtomicInteger();
    AtomicLong clock = new AtomicLong(0L);

    Bootstrap.runWithRestartBackoff(
        2,
        1000L,
        30000L,
        60000L,
        () -> {},
        () -> {
          int runIndex = attempts.incrementAndGet();
          if (runIndex == 1 || runIndex == 2) {
            clock.addAndGet(100L);
            throw new IllegalStateException("quick crash " + runIndex);
          }
          if (runIndex == 3) {
            // Stable run longer than resetWindowMs (60000ms) resets backoff counter.
            clock.addAndGet(65000L);
            throw new IllegalStateException("late crash after stable window");
          }
        },
        clock::get,
        delay -> {
          sleeps.add(delay);
          clock.addAndGet(delay);
        });

    check(attempts.get() == 4, "must succeed on 4th attempt after reset window, got: " + attempts.get());
    check(List.of(1000L, 2000L, 1000L).equals(sleeps),
        "backoff must reset to baseBackoffMs after resetWindowMs: " + sleeps);
  }

  private static void testZombiePortEnvCheckAbortsRetry(Path workDir) throws Exception {
    int wsPort = freePort();
    int gwPort = freePort();
    Path dbPath = workDir.resolve("zombie.db");

    try (ServerSocket zombiePort = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
      ServerConfig config = testConfig(wsPort, gwPort, zombiePort.getLocalPort(), dbPath);
      List<Long> sleeps = new ArrayList<>();
      AtomicInteger attempts = new AtomicInteger();
      boolean envFailed = false;

      try {
        Bootstrap.runWithRestartBackoff(
            5,
            1000L,
            30000L,
            60000L,
            config::checkLocalEnvironment,
            () -> {
              attempts.incrementAndGet();
              throw new IllegalStateException("initial crash");
            },
            () -> 1000L,
            sleeps::add);
      } catch (IOException expected) {
        envFailed = expected.getMessage() != null && expected.getMessage().contains("Cannot listen on");
      }

      check(envFailed, "checkLocalEnvironment must abort retry on zombie occupied port");
      check(attempts.get() == 1, "must not launch 2nd attempt when zombie port is detected");
      check(List.of(1000L).equals(sleeps), "should sleep once before envCheck aborts: " + sleeps);
    }
  }

  private static void testDefaultZeroMaxRestartsDoesNotRetry() {
    List<Long> sleeps = new ArrayList<>();
    AtomicInteger attempts = new AtomicInteger();
    boolean threw = false;
    try {
      Bootstrap.runWithRestartBackoff(
          0,
          1000L,
          30000L,
          60000L,
          () -> {},
          () -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("single exit");
          },
          () -> 1000L,
          sleeps::add);
    } catch (IllegalStateException expected) {
      threw = true;
    } catch (Exception unexpected) {
      throw new AssertionError(unexpected);
    }
    check(threw, "maxRestarts=0 must rethrow immediately");
    check(attempts.get() == 1, "maxRestarts=0 must execute exactly once");
    check(sleeps.isEmpty(), "maxRestarts=0 must not sleep");
  }

  private static void testBootstrapInjectsSharedGuardianAndClosesContextOnce(Path workDir)
      throws Exception {
    Method startListeners = Bootstrap.class.getDeclaredMethod(
        "startListeners",
        ServerConfig.class,
        GameContext.class,
        SaveGuardianService.class,
        AutoCloseable.class,
        AtomicBoolean.class);
    check(startListeners != null, "Bootstrap.startListeners must accept SaveGuardianService");

    int wsPort = freePort();
    int gwPort = freePort();
    int gamePort = freePort();
    Path dbPath = workDir.resolve("bootstrap-single-close.db");
    Path controlFile = workDir.resolve("bootstrap-single-close.control.json");
    ServerConfig config = testConfig(wsPort, gwPort, gamePort, dbPath);

    String prevAdminPort = System.getProperty("jfzr.p9.adminPort");
    String prevControlFile = System.getProperty("jfzr.control.file");
    String prevLauncher = System.getProperty("jfzr.launcher.enabled");
    System.setProperty("jfzr.p9.adminPort", "0");
    System.setProperty("jfzr.control.file", controlFile.toString());
    System.setProperty("jfzr.launcher.enabled", "false");

    ch.qos.logback.classic.Logger ctxLogger =
        (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(GameContext.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    ctxLogger.addAppender(appender);
    try {
      SaveGuardianService rawGuard = new SaveGuardianService(dbPath, 2);
      AtomicInteger guardianCloses = new AtomicInteger();
      Method idempotentClose = Bootstrap.class.getDeclaredMethod("idempotentClose", AutoCloseable.class);
      idempotentClose.setAccessible(true);
      AutoCloseable guardClose = (AutoCloseable) idempotentClose.invoke(
          null,
          (AutoCloseable) () -> {
            guardianCloses.incrementAndGet();
            rawGuard.close();
          });
      Method bootstrapRun = Bootstrap.class.getDeclaredMethod(
          "run",
          ServerConfig.class,
          List.class,
          SaveGuardianService.class,
          AutoCloseable.class,
          Function.class);
      bootstrapRun.setAccessible(true);

      AtomicReference<Throwable> workerError = new AtomicReference<>();
      Thread serverThread = new Thread(() -> {
        try {
          bootstrapRun.invoke(
              null,
              config,
              List.of(),
              rawGuard,
              guardClose,
              (Function<ServerConfig, GameContext>) cfg -> {
                try {
                  return openContext(cfg);
                } catch (Exception ex) {
                  throw new RuntimeException(ex);
                }
              });
        } catch (Throwable failure) {
          workerError.set(failure);
        }
      }, "l050-bootstrap-serve");
      serverThread.start();

      waitForFile(controlFile, workerError, 5000L);
      String reply = sendStopCommand(controlFile);
      check(reply != null && reply.startsWith("OK "), "STOP reply must be OK, got: " + reply);

      serverThread.join(5000L);
      check(!serverThread.isAlive(), "Bootstrap serve thread must exit promptly after STOP");
      check(workerError.get() == null, "Bootstrap serve error: " + workerError.get());

      guardClose.close();
      check(guardianCloses.get() == 1, "SaveGuardianService must close exactly once, got: " + guardianCloses.get());
      long contextCloseLogs = appender.list.stream()
          .filter(e -> "\u5173\u95ed\u4e0a\u4e0b\u6587".equals(e.getFormattedMessage()))
          .count();
      check(contextCloseLogs == 1L,
          "GameContext.close() must run exactly once on Bootstrap SERVE exit, got: " + contextCloseLogs);
      checkPortFree(wsPort, "wsPort after Bootstrap SERVE exit");
      checkPortFree(gwPort, "gwPort after Bootstrap SERVE exit");
      checkPortFree(gamePort, "gamePort after Bootstrap SERVE exit");
    } finally {
      ctxLogger.detachAppender(appender);
      appender.stop();
      restoreProp("jfzr.p9.adminPort", prevAdminPort);
      restoreProp("jfzr.control.file", prevControlFile);
      restoreProp("jfzr.launcher.enabled", prevLauncher);
    }
  }

  private static void testRuntimeTelemetryPairedStopAndDeadFieldRemoved(Path workDir)
      throws Exception {
    boolean deadFieldRemoved = false;
    try {
      ServerListenerRun.class.getDeclaredField("shutdownHookRegistered");
    } catch (NoSuchFieldException expected) {
      deadFieldRemoved = true;
    }
    check(deadFieldRemoved, "unused shutdownHookRegistered field must be removed");

    String prevTelemetry = System.getProperty("p18.telemetry.gcPhases");
    String prevLauncher = System.getProperty("jfzr.launcher.enabled");
    System.setProperty("p18.telemetry.gcPhases", "true");
    System.setProperty("jfzr.launcher.enabled", "false");
    RuntimeTelemetry.stop();
    try {
      int wsPort = freePort();
      int gwPort = freePort();
      int gamePort = freePort();
      Path dbPath = workDir.resolve("telemetry.db");
      ServerConfig config = testConfig(wsPort, gwPort, gamePort, dbPath);
      CopyOnWriteArrayList<String> steps = new CopyOnWriteArrayList<>();

      GameContext context = openContext(config);
      ServerListenerRun runtime = newServerListenerRun(config, context, null);
      runtime.setCloseStepListener(steps::add);
      invokeStart(runtime, true, false, false, false, 30L);
      check(Boolean.TRUE.equals(RuntimeTelemetry.snapshot().get("gc_stream_started")),
          "start() must start RuntimeTelemetry when p18.telemetry.gcPhases=true");

      runtime.close();
      check(Boolean.FALSE.equals(RuntimeTelemetry.snapshot().get("gc_stream_started")),
          "close() must stop RuntimeTelemetry");
      int nettyWorker = indexOfRequired(steps, "netty-worker");
      int telemetryStep = indexOfRequired(steps, "runtime-telemetry");
      int writeLane = indexOfRequired(steps, "sqlite-write-lane");
      check(nettyWorker < telemetryStep && telemetryStep < writeLane,
          "runtime-telemetry must stop in phase 2 after netty-worker and before sqlite-write-lane: " + steps);
    } finally {
      RuntimeTelemetry.stop();
      restoreProp("p18.telemetry.gcPhases", prevTelemetry);
      restoreProp("jfzr.launcher.enabled", prevLauncher);
    }
  }

  private static void testConcurrentCloseDuringStartPreventsLeaks(Path workDir) throws Exception {
    Path launcherKey = workDir.resolve("launcher.key");
    Files.writeString(
        launcherKey,
        "0123456789abcdef0123456789abcdef0123456789abcdef",
        StandardCharsets.UTF_8);

    String prevTelemetry = System.getProperty("p18.telemetry.gcPhases");
    String prevLauncherEnabled = System.getProperty("jfzr.launcher.enabled");
    String prevLauncherKey = System.getProperty("jfzr.launcher.key");
    String prevLauncherPort = System.getProperty("jfzr.launcher.port");
    System.setProperty("p18.telemetry.gcPhases", "true");
    System.setProperty("jfzr.launcher.enabled", "true");
    System.setProperty("jfzr.launcher.key", launcherKey.toAbsolutePath().toString());
    try {
      verifyLatePublishRejectedAfterClose(workDir);

      long[] jitterMs = {0L, 5L, 15L, 30L, 50L};
      for (int i = 0; i < jitterMs.length; i++) {
        int wsPort = freePort();
        int gwPort = freePort();
        int gamePort = freePort();
        int launcherPort = freePort();
        System.setProperty("jfzr.launcher.port", String.valueOf(launcherPort));
        Path dbPath = workDir.resolve("race-" + i + ".db");
        ServerConfig config = testConfig(wsPort, gwPort, gamePort, dbPath);
        RuntimeTelemetry.stop();

        ch.qos.logback.classic.Logger ctxLogger =
            (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(GameContext.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        ctxLogger.addAppender(appender);
        try {
          GameContext context = openContext(config);
          ServerListenerRun runtime = newServerListenerRun(config, context, null);
          CountDownLatch ready = new CountDownLatch(2);
          CountDownLatch go = new CountDownLatch(1);
          AtomicReference<Throwable> startError = new AtomicReference<>();
          AtomicReference<Throwable> closeError = new AtomicReference<>();
          long delay = jitterMs[i];

          Thread starter = new Thread(() -> {
            ready.countDown();
            try {
              go.await(5L, TimeUnit.SECONDS);
              invokeStart(runtime, true, true, true, true, 30L);
            } catch (Throwable failure) {
              startError.set(failure);
            }
          }, "l050-race-start-" + i);

          Thread closer = new Thread(() -> {
            ready.countDown();
            try {
              go.await(5L, TimeUnit.SECONDS);
              if (delay > 0L) {
                Thread.sleep(delay);
              }
              runtime.close();
            } catch (Throwable failure) {
              closeError.set(failure);
            }
          }, "l050-race-close-" + i);

          starter.start();
          closer.start();
          check(ready.await(5L, TimeUnit.SECONDS), "race threads ready iter=" + i);
          go.countDown();

          starter.join(5000L);
          closer.join(5000L);
          check(!starter.isAlive(), "starter thread must not deadlock iter=" + i);
          check(!closer.isAlive(), "closer thread must not deadlock iter=" + i);
          check(startError.get() == null, "unexpected start error iter=" + i + ": " + startError.get());
          check(closeError.get() == null, "unexpected close error iter=" + i + ": " + closeError.get());

          // Idempotent second close must be a no-op.
          runtime.close();

          checkPortFree(wsPort, "wsPort leaked iter=" + i);
          checkPortFree(gwPort, "gwPort leaked iter=" + i);
          checkPortFree(gamePort, "gamePort leaked iter=" + i);
          checkPortFree(launcherPort, "launcherPort leaked iter=" + i);
          check(Boolean.FALSE.equals(RuntimeTelemetry.snapshot().get("gc_stream_started")),
              "RuntimeTelemetry leaked iter=" + i);
          check(readField(runtime, "boss") == null, "boss must be cleared iter=" + i);
          check(readField(runtime, "worker") == null, "worker must be cleared iter=" + i);
          check(readField(runtime, "lane") == null, "lane must be cleared iter=" + i);
          check(readField(runtime, "buffScheduler") == null, "buffScheduler must be cleared iter=" + i);
          check(readField(runtime, "aiScheduler") == null, "aiScheduler must be cleared iter=" + i);
          check(readField(runtime, "auctionExpiryScheduler") == null,
              "auctionExpiryScheduler must be cleared iter=" + i);
          check(readField(runtime, "tradeExpiryScheduler") == null,
              "tradeExpiryScheduler must be cleared iter=" + i);
          check(readField(runtime, "launcher") == null, "launcher must be cleared iter=" + i);

          Thread hook = (Thread) readField(runtime, "shutdownHook");
          if (hook != null) {
            check(!Runtime.getRuntime().removeShutdownHook(hook),
                "shutdownHook must be unregistered iter=" + i);
          }
          long contextCloseLogs = appender.list.stream()
              .filter(e -> "\u5173\u95ed\u4e0a\u4e0b\u6587".equals(e.getFormattedMessage()))
              .count();
          check(contextCloseLogs == 1L,
              "GameContext.close() must execute exactly once iter=" + i + ", got: " + contextCloseLogs);
        } finally {
          ctxLogger.detachAppender(appender);
          appender.stop();
        }
      }
    } finally {
      RuntimeTelemetry.stop();
      restoreProp("p18.telemetry.gcPhases", prevTelemetry);
      restoreProp("jfzr.launcher.enabled", prevLauncherEnabled);
      restoreProp("jfzr.launcher.key", prevLauncherKey);
      restoreProp("jfzr.launcher.port", prevLauncherPort);
    }
  }

  private static void verifyLatePublishRejectedAfterClose(Path workDir) throws Exception {
    int wsPort = freePort();
    int gwPort = freePort();
    int gamePort = freePort();
    int launcherPort = freePort();
    System.setProperty("jfzr.launcher.port", String.valueOf(launcherPort));
    Path dbPath = workDir.resolve("late-publish.db");
    ServerConfig config = testConfig(wsPort, gwPort, gamePort, dbPath);
    RuntimeTelemetry.stop();

    GameContext context = openContext(config);
    ServerListenerRun runtime = newServerListenerRun(config, context, null);
    runtime.close();

    LauncherApi lateLauncher = new LauncherApi(context);
    Method publishLauncher = ServerListenerRun.class.getDeclaredMethod("publishLauncher", LauncherApi.class);
    publishLauncher.setAccessible(true);
    boolean launcherAccepted = (Boolean) publishLauncher.invoke(runtime, lateLauncher);
    check(!launcherAccepted, "publishLauncher must reject late LauncherApi after close()");
    check(readField(runtime, "launcher") == null, "launcher field must remain null after late reject");
    checkPortFree(launcherPort, "late LauncherApi port must be released immediately");

    check(RuntimeTelemetry.startIfRequested(), "telemetry must start before late reject check");
    Method publishTelemetry = ServerListenerRun.class.getDeclaredMethod("publishTelemetry", boolean.class);
    publishTelemetry.setAccessible(true);
    boolean telemetryAccepted = (Boolean) publishTelemetry.invoke(runtime, true);
    check(!telemetryAccepted, "publishTelemetry must reject after close()");
    check(Boolean.FALSE.equals(RuntimeTelemetry.snapshot().get("gc_stream_started")),
        "late RuntimeTelemetry must be stopped immediately");

    Method startTrade = ServerListenerRun.class.getDeclaredMethod("startAndPublishTradeScheduler");
    startTrade.setAccessible(true);
    boolean tradeAccepted = (Boolean) startTrade.invoke(runtime);
    check(!tradeAccepted, "startAndPublishTradeScheduler must reject after close()");
    check(readField(runtime, "tradeExpiryScheduler") == null,
        "tradeExpiryScheduler must remain null after late reject");
  }

  private static void waitForFile(Path file, AtomicReference<Throwable> workerError, long timeoutMs)
      throws Exception {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
      if (workerError.get() != null) {
        throw new AssertionError("Worker failed while waiting for " + file, workerError.get());
      }
      if (Files.exists(file)) {
        return;
      }
      Thread.sleep(25L);
    }
    throw new AssertionError("Timed out waiting for " + file);
  }

  private static String sendStopCommand(Path controlFile) throws Exception {
    String json = Files.readString(controlFile, StandardCharsets.UTF_8);
    Matcher portMatcher = Pattern.compile("\"port\":(\\d+)").matcher(json);
    Matcher tokenMatcher = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(json);
    check(portMatcher.find() && tokenMatcher.find(), "valid control json: " + json);
    int port = Integer.parseInt(portMatcher.group(1));
    String token = tokenMatcher.group(1);
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 2000);
      socket.setSoTimeout(2000);
      OutputStream out = socket.getOutputStream();
      out.write(("STOP " + token + "\n").getBytes(StandardCharsets.US_ASCII));
      out.flush();
      BufferedReader reader =
          new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
      return reader.readLine();
    }
  }

  private static void checkPortFree(int port, String label) {
    try (ServerSocket socket = new ServerSocket()) {
      socket.setReuseAddress(false);
      socket.bind(new InetSocketAddress("127.0.0.1", port));
      assertions++;
    } catch (IOException occupied) {
      throw new AssertionError(label + " (port " + port + " still occupied)", occupied);
    }
  }

  private static void restoreProp(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static int indexOfRequired(List<String> steps, String name) {
    int idx = steps.indexOf(name);
    check(idx >= 0, "expected shutdown step '" + name + "' in " + steps);
    return idx;
  }

  private static ServerListenerRun newServerListenerRun(
      ServerConfig config, GameContext context, AutoCloseable guardian) throws Exception {
    Constructor<ServerListenerRun> ctor =
        ServerListenerRun.class.getDeclaredConstructor(
            ServerConfig.class, GameContext.class, AutoCloseable.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, context, guardian);
  }

  private static void invokeStart(
      ServerListenerRun runtime,
      boolean endgame,
      boolean buff,
      boolean ai,
      boolean auctionExpiry,
      long auctionIntervalSec)
      throws Exception {
    Method start =
        ServerListenerRun.class.getDeclaredMethod(
            "start", boolean.class, boolean.class, boolean.class, boolean.class, long.class);
    start.setAccessible(true);
    start.invoke(runtime, endgame, buff, ai, auctionExpiry, auctionIntervalSec);
  }

  private static GameContext openContext(ServerConfig config) throws Exception {
    Database db = new Database(config.databasePath(), config.soloBalance());
    try {
      db.applySchema();
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } catch (Exception failure) {
      db.close();
      throw failure;
    }
  }

  private static ServerConfig testConfig(int wsPort, int gwPort, int gamePort, Path dbPath)
      throws Exception {
    Path resourceRoot = dbPath.getParent().resolve("test-resources");
    Path dbList = resourceRoot.resolve("Common").resolve("Database").resolve("DBList.xml");
    if (!Files.exists(dbList)) {
      Files.createDirectories(dbList.getParent());
      Files.writeString(dbList, "<DBList/>\n", StandardCharsets.UTF_8);
    }
    Path fontConfig = resourceRoot.resolve("Common").resolve("Database").resolve("FontConfig_zh-Hans.txt");
    if (!Files.exists(fontConfig)) {
      Files.createDirectories(fontConfig.getParent());
      Files.writeString(fontConfig, "tr \"TEST_LOCALE_KEY\" = \"测试\"\n", StandardCharsets.UTF_8);
    }
    Path formula = resourceRoot.resolve("Common").resolve("Script").resolve("Formula").resolve("ScoreFomula.lua");
    if (!Files.exists(formula)) {
      Files.createDirectories(formula.getParent());
      Files.writeString(
          formula,
          "function CalculateScore(avgChainkill, avgMultikill)\n"
              + "  return avgChainkill * 1.0 + avgMultikill * 1.0\n"
              + "end\n",
          StandardCharsets.ISO_8859_1);
    }
    Properties soloProps = new Properties();
    soloProps.setProperty("solo.enabled", "true");
    return new ServerConfig(
        "127.0.0.1",
        wsPort,
        gwPort,
        gamePort,
        dbPath.toAbsolutePath().toString(),
        resourceRoot.toString(),
        ServerConfig.FrameMode.FRAMED,
        4096,
        "测试区",
        "COMFORTABLE",
        "127.0.0.1",
        "INFO",
        false,
        65389,
        false,
        false,
        "13",
        false,
        6,
        8,
        30,
        15,
        false,
        "",
        SoloBalance.from(soloProps));
  }

  private static int freePort() throws Exception {
    try (ServerSocket socket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
      return socket.getLocalPort();
    }
  }

  private static Object readField(Object target, String name) throws Exception {
    Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.get(target);
  }

  private static Object readStaticField(Class<?> owner, String name) throws Exception {
    Field field = owner.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(null);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions++;
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException failure) {
          // Best-effort temp cleanup.
        }
      });
    } catch (IOException failure) {
      // Best-effort temp cleanup.
    }
  }
}
