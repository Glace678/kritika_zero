// 【模块职责】验证 ServerListenerRun 四阶段停机排序、start() 前置钩子注册与 Bootstrap 受控崩溃退避策略。
// 【上游入口与下游输出】独立回归入口，注入阶段观察钩子与可控时钟/休眠器验证停机次序、熔断与快速失败契约。
// 【线程模型与不变量】所有测试在临时目录与随机回环端口隔离运行，结束后释放端口并清理临时文件。
// 【安全修改指南】调整 ServerListenerRun 停机阶段或 Bootstrap 退避策略后必须执行本测试并保持 0 退出码。
package org.jfzr.zenith;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.Bootstrap;
import org.jfzr.ServerListenerRun;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.slf4j.Logger;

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
