// 【模块职责】验证 ServerListenerRun 与 Bootstrap 的资源托管、逆序隔离关闭、端口冲突防泄漏与钩子注销。
// 【上游入口与下游输出】独立回归入口，构造临时 SQLite 与随机回环端口验证五项启停生命周期契约。
// 【线程模型与不变量】所有测试在临时目录与随机回环端口隔离运行，结束后恢复系统属性并清理文件。
// 【安全修改指南】改 ServerListenerRun 或 Bootstrap 启停编排后必须执行本回归并保持 0 退出码。
package org.jfzr;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.game.GameContext;
import org.jfzr.handler.CombatActionRouter;

public final class ServerShutdownLifecycleRegression {
  private static final Pattern PORT_PATTERN = Pattern.compile("\"port\":(\\d+)");
  private static final Pattern TOKEN_PATTERN = Pattern.compile("\"token\":\"([^\"]+)\"");
  private static int assertions;

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("jfzr-shutdown-lifecycle-");
    try {
      testHookTriggeredReverseOrderShutdown(workDir);
      testFaultIsolationContinuesToContextClose(workDir);
      testPortConflictDoesNotStartSchedulers(workDir);
      testBootstrapRunExceptionCleansContextAndStaticCallbacks(workDir);
      testNormalLocalControlStopUnregistersHookAndNoDoubleClose(workDir);
      System.out.println("PASS ServerShutdownLifecycleRegression (" + assertions + " assertions)");
    } finally {
      deleteTree(workDir);
    }
  }

  private static void testHookTriggeredReverseOrderShutdown(Path workDir) throws Exception {
    int wsPort = freePort();
    int gwPort = freePort();
    int gamePort = freePort();
    int adminPort = freePort();
    Path dbPath = workDir.resolve("case1.db");
    Path controlFile = workDir.resolve("case1.control.json");
    ServerConfig config = testConfig(wsPort, gwPort, gamePort, dbPath);

    String prevAdminPort = System.getProperty("jfzr.p9.adminPort");
    String prevControlFile = System.getProperty("jfzr.control.file");
    String prevLauncher = System.getProperty("jfzr.launcher.enabled");
    System.setProperty("jfzr.p9.adminPort", "0");
    System.setProperty("jfzr.control.file", controlFile.toString());
    System.setProperty("jfzr.launcher.enabled", "false");

    CopyOnWriteArrayList<String> events = new CopyOnWriteArrayList<>();
    try (GameContext context = openContext(config)) {
      SaveGuardianService rawGuard = new SaveGuardianService(dbPath, 2);
      rawGuard.start();
      AutoCloseable recordingGuardian = Bootstrap.idempotentClose(() -> {
        if (!Files.exists(controlFile)) {
          events.add("control-file-deleted");
        }
        if (canAcquireLock(controlFile.resolveSibling(controlFile.getFileName() + ".lock"))) {
          events.add("control-lock-released");
        }
        if (!isPortAccepting(adminPort)) {
          events.add("admin-port-closed");
        }
        if (!isDatabaseClosed(context.database()) && canQueryDatabase(context.database())) {
          events.add("db-open-before-guardian");
        }
        rawGuard.close();
        events.add("guardian-closed");
      });

      try (ServerListenerRun runtime = new ServerListenerRun(config, context, recordingGuardian)) {
        AtomicReference<Throwable> workerError = new AtomicReference<>();
        runtime.start(false, false, false, true, 30L);
        Thread serverThread = startAwaitThread(runtime, workerError, "test-case1-main");

        waitUntil(() -> Files.exists(controlFile), workerError, 5000L, "case1 control file ready");

        AdminControlPlane console =
            new AdminControlPlane(
                context.database(),
                context.sessions(),
                adminPort,
                Map.of("admin", "ShutdownTestSecret!2026".toCharArray()));
        writeField(runtime, "console", console);
        check(isPortAccepting(adminPort), "case1 admin port must accept connections before close");

        Thread simulatedHook = new Thread(runtime::close, "simulated-server-shutdown");
        simulatedHook.start();
        simulatedHook.join(5000L);
        check(!simulatedHook.isAlive(), "case1 hook close must finish promptly");
        serverThread.join(5000L);
        check(!serverThread.isAlive(), "case1 server thread must exit after close");
        check(workerError.get() == null, "case1 unexpected worker error: " + workerError.get());
      }

      check(
          List.of(
              "control-file-deleted",
              "control-lock-released",
              "admin-port-closed",
              "db-open-before-guardian",
              "guardian-closed").equals(events),
          "case1 shutdown order mismatch: " + events);
      check(isDatabaseClosed(context.database()), "case1 database must be closed after close()");
      check(!Files.exists(controlFile), "case1 control.json must be deleted");
      check(canAcquireLock(dbPath.getParent().resolve("single.lock")),
          "case1 SaveGuardianService single.lock must be released");
    } finally {
      restoreProp("jfzr.p9.adminPort", prevAdminPort);
      restoreProp("jfzr.control.file", prevControlFile);
      restoreProp("jfzr.launcher.enabled", prevLauncher);
    }
  }

  private static void testFaultIsolationContinuesToContextClose(Path workDir) throws Exception {
    int wsPort = freePort();
    int gwPort = freePort();
    int gamePort = freePort();
    Path dbPath = workDir.resolve("case2.db");
    Path controlFile = workDir.resolve("case2.control.json");
    ServerConfig config = testConfig(wsPort, gwPort, gamePort, dbPath);

    String prevAdminPort = System.getProperty("jfzr.p9.adminPort");
    String prevControlFile = System.getProperty("jfzr.control.file");
    String prevLauncher = System.getProperty("jfzr.launcher.enabled");
    System.setProperty("jfzr.p9.adminPort", "0");
    System.setProperty("jfzr.control.file", controlFile.toString());
    System.setProperty("jfzr.launcher.enabled", "false");

    CopyOnWriteArrayList<String> events = new CopyOnWriteArrayList<>();
    try (GameContext context = openContext(config)) {
      AutoCloseable failingGuardian = () -> {
        events.add("guardian-threw");
        throw new IllegalStateException("injected guardian close failure");
      };
      try (ServerListenerRun runtime = new ServerListenerRun(config, context, failingGuardian)) {
        AtomicReference<Throwable> workerError = new AtomicReference<>();
        runtime.start(false, false, false, true, 30L);
        Thread serverThread = startAwaitThread(runtime, workerError, "test-case2-main");

        waitUntil(() -> Files.exists(controlFile), workerError, 5000L, "case2 control file ready");

        runtime.close();
        serverThread.join(5000L);
        check(!serverThread.isAlive(), "case2 server thread must exit even after guardian throws");
        check(workerError.get() == null, "case2 unexpected worker error: " + workerError.get());
        check(events.contains("guardian-threw"), "case2 failing guardian must have been invoked");
        check(!Files.exists(controlFile), "case2 control.json must be deleted");
        check(isDatabaseClosed(context.database()),
            "case2 context.close() must still execute after guardian throws");
        check(readField(runtime, "tradeExpiryScheduler") == null,
            "case2 tradeExpiryScheduler must be cleared");
      }
    } finally {
      restoreProp("jfzr.p9.adminPort", prevAdminPort);
      restoreProp("jfzr.control.file", prevControlFile);
      restoreProp("jfzr.launcher.enabled", prevLauncher);
    }
  }

  private static void testPortConflictDoesNotStartSchedulers(Path workDir) throws Exception {
    int wsPort = freePort();
    int gwPort = freePort();
    Path dbPath = workDir.resolve("case3.db");

    try (ServerSocket blocker = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
      int occupiedGamePort = blocker.getLocalPort();
      ServerConfig config = testConfig(wsPort, gwPort, occupiedGamePort, dbPath);
      try (GameContext context = openContext(config);
          ServerListenerRun runtime = new ServerListenerRun(config, context, null)) {
        boolean failed = false;
        try {
          runtime.start(false, false, false, true, 30L);
        } catch (Exception expected) {
          failed = true;
        }
        check(failed, "case3 start() must fail on occupied game port");
        check(readField(runtime, "auctionExpiryScheduler") == null,
            "case3 auctionExpiryScheduler must not start before port bind succeeds");
        check(readField(runtime, "tradeExpiryScheduler") == null,
            "case3 tradeExpiryScheduler must not start before port bind succeeds");
      }
    }
  }

  private static void testBootstrapRunExceptionCleansContextAndStaticCallbacks(Path workDir)
      throws Exception {
    int wsPort = freePort();
    int gwPort = freePort();
    int gamePort = freePort();
    Path dbPath = workDir.resolve("case4.db");
    ServerConfig config = testConfig(wsPort, gwPort, gamePort, dbPath);

    String prevSeedAccount = System.getProperty("jfzr.seed.account");
    System.clearProperty("jfzr.seed.account");
    AtomicReference<GameContext> createdContext = new AtomicReference<>();
    try {
      boolean threw = false;
      try {
        Bootstrap.run(config, List.of("--seed-characters"), null, null, cfg -> {
          GameContext ctx = openContextUnchecked(cfg);
          createdContext.set(ctx);
          return ctx;
        });
      } catch (IllegalArgumentException expected) {
        threw = true;
      }
      check(threw, "case4 Bootstrap.run(--seed-characters) must throw without seed account");
      check(createdContext.get() != null, "case4 GameContext must have been created");
      check(isDatabaseClosed(createdContext.get().database()),
          "case4 GameContext database must be closed automatically on exception");
      check(readStaticField(LiveGmOperator.class, "globalNoticeBroadcaster") == null,
          "case4 LiveGmOperator.globalNoticeBroadcaster must be cleared on exception");
      check(readStaticField(CombatActionRouter.class, "combatReportListener") == null,
          "case4 CombatActionRouter.combatReportListener must be cleared on exception");

      // Verify SQLite file is cleanly released and can be opened exclusively without contention.
      try (Database reopen = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
          Connection conn = reopen.open();
          Statement stmt = conn.createStatement();
          ResultSet rs = stmt.executeQuery("SELECT 1")) {
        check(rs.next() && rs.getInt(1) == 1, "case4 database must be cleanly accessible");
      }
    } finally {
      restoreProp("jfzr.seed.account", prevSeedAccount);
    }
  }

  private static void testNormalLocalControlStopUnregistersHookAndNoDoubleClose(Path workDir)
      throws Exception {
    int wsPort = freePort();
    int gwPort = freePort();
    int gamePort = freePort();
    Path dbPath = workDir.resolve("case5.db");
    Path controlFile = workDir.resolve("case5.control.json");
    ServerConfig config = testConfig(wsPort, gwPort, gamePort, dbPath);

    String prevAdminPort = System.getProperty("jfzr.p9.adminPort");
    String prevControlFile = System.getProperty("jfzr.control.file");
    String prevLauncher = System.getProperty("jfzr.launcher.enabled");
    System.setProperty("jfzr.p9.adminPort", "0");
    System.setProperty("jfzr.control.file", controlFile.toString());
    System.setProperty("jfzr.launcher.enabled", "false");

    AtomicInteger guardianCloses = new AtomicInteger();
    try (GameContext context = openContext(config)) {
      SaveGuardianService rawGuard = new SaveGuardianService(dbPath, 2);
      rawGuard.start();
      AutoCloseable guardClose = Bootstrap.idempotentClose(() -> {
        guardianCloses.incrementAndGet();
        rawGuard.close();
      });

      ServerListenerRun runtime = new ServerListenerRun(config, context, guardClose);
      AtomicReference<Throwable> workerError = new AtomicReference<>();
      Thread serverThread = new Thread(() -> {
        try (ServerListenerRun managed = runtime) {
          managed.start(false, false, false, true, 30L);
          managed.awaitShutdown();
        } catch (Throwable failure) {
          workerError.set(failure);
        }
      }, "test-case5-main");
      serverThread.start();

      waitUntil(() -> Files.exists(controlFile), workerError, 5000L, "case5 control file ready");
      String reply = sendStopCommand(controlFile);
      check(reply != null && reply.startsWith("OK "), "case5 STOP reply must be OK, got: " + reply);

      serverThread.join(5000L);
      check(!serverThread.isAlive(), "case5 server thread must exit after STOP");
      check(workerError.get() == null, "case5 unexpected worker error: " + workerError.get());

      // Simulate outer Bootstrap.main try-with-resources closing the idempotent wrapper again.
      guardClose.close();
      check(guardianCloses.get() == 1, "case5 guardian must be closed exactly once");

      Thread hook = (Thread) readField(runtime, "shutdownHook");
      check(hook != null, "case5 shutdownHook field must be recorded");
      check(!Runtime.getRuntime().removeShutdownHook(hook),
          "case5 server-shutdown hook must already be unregistered on normal exit");
      check(!Files.exists(controlFile), "case5 control.json must be deleted");
      check(canAcquireLock(controlFile.resolveSibling(controlFile.getFileName() + ".lock")),
          "case5 control .lock must be released");
      check(isDatabaseClosed(context.database()), "case5 database must be closed");
    } finally {
      restoreProp("jfzr.p9.adminPort", prevAdminPort);
      restoreProp("jfzr.control.file", prevControlFile);
      restoreProp("jfzr.launcher.enabled", prevLauncher);
    }
  }

  private static Thread startAwaitThread(
      ServerListenerRun runtime, AtomicReference<Throwable> errorOut, String name) {
    Thread thread = new Thread(() -> {
      try {
        runtime.awaitShutdown();
      } catch (Throwable failure) {
        errorOut.set(failure);
      }
    }, name);
    thread.start();
    return thread;
  }

  private static String sendStopCommand(Path controlFile) throws Exception {
    String json = Files.readString(controlFile, StandardCharsets.UTF_8);
    Matcher portMatcher = PORT_PATTERN.matcher(json);
    Matcher tokenMatcher = TOKEN_PATTERN.matcher(json);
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

  private static GameContext openContextUnchecked(ServerConfig config) {
    try {
      return openContext(config);
    } catch (Exception failure) {
      throw new RuntimeException(failure);
    }
  }

  private static ServerConfig testConfig(int wsPort, int gwPort, int gamePort, Path dbPath)
      throws Exception {
    Path resourceRoot = dbPath.getParent().resolve("test-resources");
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
        SoloBalance.from(new Properties()));
  }

  private static int freePort() throws Exception {
    try (ServerSocket socket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
      return socket.getLocalPort();
    }
  }

  private static boolean isPortAccepting(int port) {
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 300);
      return true;
    } catch (Exception unreachable) {
      return false;
    }
  }

  private static boolean canAcquireLock(Path lockPath) {
    try (FileChannel channel =
        FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
      FileLock lock = channel.tryLock();
      if (lock == null) {
        return false;
      }
      lock.release();
      return true;
    } catch (Exception busy) {
      return false;
    }
  }

  private static boolean isDatabaseClosed(Database db) throws Exception {
    return (Boolean) readField(db, "closed");
  }

  private static boolean canQueryDatabase(Database db) {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT 1")) {
      return rs.next() && rs.getInt(1) == 1;
    } catch (Exception failure) {
      return false;
    }
  }

  private static Object readField(Object target, String name) throws Exception {
    Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.get(target);
  }

  private static void writeField(Object target, String name, Object value) throws Exception {
    Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    field.set(target, value);
  }

  private static Object readStaticField(Class<?> owner, String name) throws Exception {
    Field field = owner.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(null);
  }

  private static void waitUntil(
      CheckCondition condition, AtomicReference<Throwable> workerError, long timeoutMs, String desc)
      throws Exception {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
      Throwable failure = workerError.get();
      if (failure != null) {
        throw new AssertionError("Worker failed while waiting for: " + desc, failure);
      }
      if (condition.ok()) {
        return;
      }
      Thread.sleep(25L);
    }
    throw new AssertionError("Timed out waiting for: " + desc);
  }

  @FunctionalInterface
  private interface CheckCondition {
    boolean ok() throws Exception;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions++;
  }

  private static void restoreProp(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }
}
