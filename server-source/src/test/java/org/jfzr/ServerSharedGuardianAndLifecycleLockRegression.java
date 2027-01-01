// 【模块职责】验证 Bootstrap 透传共享 SaveGuardianService 与 ServerListenerRun 启动资源加锁发布防泄漏契约。
// 【上游入口与下游输出】独立回归入口，验证控制面备份走 shared 通道以及 start()/close() 并发交错不泄漏端口与线程。
// 【线程模型与不变量】在临时目录与随机回环端口隔离运行，结束后恢复系统属性并清理临时文件。
// 【安全修改指南】修改 Bootstrap.startListeners 或 ServerListenerRun 资源发布/关闭锁后必须执行本回归并保持 0 退出码。
package org.jfzr;

import io.netty.channel.EventLoopGroup;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.game.GameContext;
import org.jfzr.handler.WorldStatusHandler;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.net.TcpService;
import org.jfzr.session.Stage;

public final class ServerSharedGuardianAndLifecycleLockRegression {
  private static final Pattern PORT_PATTERN = Pattern.compile("\"port\":(\\d+)");
  private static final Pattern TOKEN_PATTERN = Pattern.compile("\"token\":\"([^\"]+)\"");
  private static final Pattern CSRF_PATTERN = Pattern.compile("\"csrf\":\"([^\"]+)\"");
  private static final String TEST_ADMIN_PASS = "SharedGuardTest!2026";
  private static int assertions;

  public static void main(String[] args) throws Exception {
    if (args.length > 0 && "--child-bootstrap-shared-guardian".equals(args[0])) {
      runChildBootstrapSharedGuardian(args);
      return;
    }
    Path workDir = Files.createTempDirectory("jfzr-shared-guardian-lock-");
    try {
      testBootstrapPassesSharedGuardianToAdminBackup(workDir);
      testLatePublishRejectsAndClosesAllStartupResources(workDir);
      testConcurrentStartAndCloseDoesNotLeakLauncherOrSchedulers(workDir);
      System.out.println(
          "PASS ServerSharedGuardianAndLifecycleLockRegression (" + assertions + " assertions)");
    } finally {
      deleteTree(workDir);
    }
  }

  private static void runChildBootstrapSharedGuardian(String[] args) throws Exception {
    Path dbPath = Path.of(args[1]);
    int wsPort = Integer.parseInt(args[2]);
    int gwPort = Integer.parseInt(args[3]);
    int gamePort = Integer.parseInt(args[4]);
    ServerConfig config = testConfig(wsPort, gwPort, gamePort, dbPath);
    SaveGuardianService guard = new SaveGuardianService(dbPath, 3);
    try (AutoCloseable guardClose = Bootstrap.idempotentClose(guard)) {
      Bootstrap.run(
          config,
          List.of(),
          guard,
          guardClose,
          ServerSharedGuardianAndLifecycleLockRegression::openContextUnchecked);
    }
  }

  private static void testBootstrapPassesSharedGuardianToAdminBackup(Path workDir) throws Exception {
    int wsPort = freePort();
    int gwPort = freePort();
    int gamePort = freePort();
    int adminPort = freePort();
    Path dbPath = workDir.resolve("shared-guardian.db");
    Path controlFile = workDir.resolve("shared-guardian.control.json");

    Process child = startChildBootstrapProcess(dbPath, controlFile, wsPort, gwPort, gamePort, adminPort);
    try {
      waitUntil(() -> Files.exists(controlFile) && isPortAccepting(adminPort), 10_000L,
          "child admin control plane and control file ready");
      HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
      String[] session = loginAdmin(client, adminPort);
      String backupBody = triggerAdminBackup(client, adminPort, session[0], session[1]);
      check(backupBody.contains("\"ok\":true") && backupBody.contains("\"action\":\"backup\""),
          "admin backup endpoint must succeed, got: " + backupBody);

      String stopReply = sendStopCommand(controlFile);
      check(stopReply != null && stopReply.startsWith("OK "),
          "child STOP reply must be OK, got: " + stopReply);
      check(child.waitFor(10, TimeUnit.SECONDS), "child process must exit within 10s");
      check(child.exitValue() == 0, "child process must exit cleanly, got: " + child.exitValue());
    } finally {
      child.destroyForcibly();
    }
    verifySharedBackupAudit(dbPath);
  }

  private static Process startChildBootstrapProcess(
      Path dbPath, Path controlFile, int wsPort, int gwPort, int gamePort, int adminPort)
      throws Exception {
    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    String classpath = System.getProperty("java.class.path");
    ProcessBuilder pb = new ProcessBuilder(
        javaBin,
        "-ea",
        "-Xmx256m",
        "-Djfzr.p9.adminPort=" + adminPort,
        "-Djfzr.p9.adminWrite=true",
        "-Djfzr.control.file=" + controlFile,
        "-Djfzr.launcher.enabled=false",
        "-Djfzr.combat.buffScheduler=false",
        "-Djfzr.combat.aiScheduler=false",
        "-Djfzr.p9.auction.expiryScheduler=false",
        "-cp",
        classpath,
        ServerSharedGuardianAndLifecycleLockRegression.class.getName(),
        "--child-bootstrap-shared-guardian",
        dbPath.toString(),
        String.valueOf(wsPort),
        String.valueOf(gwPort),
        String.valueOf(gamePort));
    pb.environment().put("P9_ADMIN_PASSWORD", TEST_ADMIN_PASS);
    pb.redirectErrorStream(true);
    Process process = pb.start();
    Thread drain = new Thread(() -> drainStream(process), "child-log-drain");
    drain.setDaemon(true);
    drain.start();
    return process;
  }

  private static String[] loginAdmin(HttpClient client, int adminPort) throws Exception {
    String form = "user=admin&password=" + URLEncoder.encode(TEST_ADMIN_PASS, StandardCharsets.UTF_8);
    HttpRequest req = HttpRequest.newBuilder()
        .uri(URI.create("http://127.0.0.1:" + adminPort + "/api/login"))
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(form))
        .build();
    HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
    check(resp.statusCode() == 200, "admin login must return 200, got: " + resp.statusCode());
    String rawCookie = resp.headers().firstValue("Set-Cookie").orElse("");
    String cookie = rawCookie.contains(";") ? rawCookie.substring(0, rawCookie.indexOf(';')) : rawCookie;
    Matcher csrfMatcher = CSRF_PATTERN.matcher(resp.body());
    check(!cookie.isBlank() && csrfMatcher.find(),
        "admin login must return session cookie and csrf token, body=" + resp.body());
    return new String[] {cookie, csrfMatcher.group(1)};
  }

  private static String triggerAdminBackup(
      HttpClient client, int adminPort, String cookie, String csrf) throws Exception {
    HttpRequest req = HttpRequest.newBuilder()
        .uri(URI.create("http://127.0.0.1:" + adminPort + "/api/gm"))
        .header("Content-Type", "application/x-www-form-urlencoded")
        .header("Cookie", cookie)
        .header("X-P9-CSRF", csrf)
        .POST(HttpRequest.BodyPublishers.ofString("action=backup"))
        .build();
    HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
    check(resp.statusCode() == 200,
        "admin backup must return 200, got: " + resp.statusCode() + " body=" + resp.body());
    return resp.body();
  }

  private static void verifySharedBackupAudit(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
        Connection conn = db.open()) {
      String requestedTarget = queryAuditColumn(conn, "backup_requested", "target");
      String backupAfter = queryAuditColumn(conn, "backup", "after_json");
      check("guardian:shared".equals(requestedTarget),
          "backup_requested audit must record guardian:shared, got: " + requestedTarget);
      check(backupAfter != null && backupAfter.contains("\"channel\":\"shared\""),
          "backup audit must record channel=shared, got: " + backupAfter);
    }
  }

  private static String queryAuditColumn(Connection conn, String action, String column)
      throws Exception {
    String sql = "SELECT " + column + " FROM p9_admin_audit_log WHERE action=? ORDER BY id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, action);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void testLatePublishRejectsAndClosesAllStartupResources(Path workDir)
      throws Exception {
    int wsPort = freePort();
    int gwPort = freePort();
    int gamePort = freePort();
    int lateListenerPort = freePort();
    int launcherPort = freePort();
    Path dbPath = workDir.resolve("late-publish.db");
    Path keyFile = writeLauncherKey(workDir.resolve("late-launcher.key"));
    ServerConfig config = testConfig(wsPort, gwPort, gamePort, dbPath);

    String prevKey = System.getProperty("jfzr.launcher.key");
    String prevPort = System.getProperty("jfzr.launcher.port");
    System.setProperty("jfzr.launcher.key", keyFile.toString());
    System.setProperty("jfzr.launcher.port", String.valueOf(launcherPort));
    try (GameContext context = openContext(config)) {
      ServerListenerRun runtime = new ServerListenerRun(config, context, null, null);
      EventLoopGroup lateBoss = TcpService.createSharedBoss();
      EventLoopGroup lateWorker = TcpService.createSharedWorker();
      TcpService lateListener = new TcpService(
          "127.0.0.1", lateListenerPort, Stage.WORLD_STATUS,
          new WorldStatusHandler(context), context, lateBoss, lateWorker);
      SqliteWriteBatchEngine lateLane = null;
      BuffTickScheduler lateBuff = null;
      MonsterAiScheduler lateAi = null;
      ServerListenerRun.AuctionExpiryScheduler lateAuction = null;
      ScheduledExecutorService lateTrade = null;
      LauncherApi lateLauncher = null;
      try {
        lateListener.start();
        check(isPortAccepting(lateListenerPort), "late listener must bind before reject");
        lateLane = new SqliteWriteBatchEngine(context.database(), 5, 2);
        lateBuff = new BuffTickScheduler(pkt -> {}, null);
        lateBuff.start();
        lateAi = new MonsterAiScheduler(() -> MonsterAiScheduler.TargetSnapshot.NONE, null, pkt -> {});
        lateAi.start();
        lateAuction = new ServerListenerRun.AuctionExpiryScheduler(context.database(), 30L);
        lateAuction.start();
        lateTrade = Executors.newSingleThreadScheduledExecutor();
        lateLauncher = new LauncherApi(context);
        check(isPortAccepting(launcherPort), "late LauncherApi must bind before reject");

        runtime.close();

        check(!(Boolean) invokePrivate(runtime, "publishListener", TcpService.class, lateListener),
            "publishListener must reject after closing");
        waitUntil(() -> !isPortAccepting(lateListenerPort), 2000L,
            "rejected listener port must close immediately");

        check(!(Boolean) invokePrivate(runtime, "publishBoss", EventLoopGroup.class, lateBoss),
            "publishBoss must reject after closing");
        check(lateBoss.isShuttingDown(), "rejected boss group must shut down immediately");

        check(!(Boolean) invokePrivate(runtime, "publishWorker", EventLoopGroup.class, lateWorker),
            "publishWorker must reject after closing");
        check(lateWorker.isShuttingDown(), "rejected worker group must shut down immediately");

        verifyLateSchedulersAndLauncherRejected(
            runtime, lateLane, lateBuff, lateAi, lateAuction, lateTrade, lateLauncher, launcherPort);
      } finally {
        lateListener.close();
        TcpService.shutdownGroup(lateBoss);
        TcpService.shutdownGroup(lateWorker);
        if (lateLauncher != null) {
          lateLauncher.close();
        }
        if (lateTrade != null) {
          lateTrade.shutdownNow();
        }
        if (lateAuction != null) {
          lateAuction.close();
        }
        if (lateAi != null) {
          lateAi.close();
        }
        if (lateBuff != null) {
          lateBuff.close();
        }
        if (lateLane != null) {
          lateLane.close();
        }
      }
    } finally {
      restoreProp("jfzr.launcher.key", prevKey);
      restoreProp("jfzr.launcher.port", prevPort);
    }
  }

  private static void verifyLateSchedulersAndLauncherRejected(
      ServerListenerRun runtime,
      SqliteWriteBatchEngine lateLane,
      BuffTickScheduler lateBuff,
      MonsterAiScheduler lateAi,
      ServerListenerRun.AuctionExpiryScheduler lateAuction,
      ScheduledExecutorService lateTrade,
      LauncherApi lateLauncher,
      int launcherPort)
      throws Exception {
    check(!(Boolean) invokePrivate(runtime, "publishLane", SqliteWriteBatchEngine.class, lateLane),
        "publishLane must reject after closing");
    check(readField(runtime, "lane") == null, "lane field must remain null");

    check(!(Boolean) invokePrivate(runtime, "publishBuffScheduler", BuffTickScheduler.class, lateBuff),
        "publishBuffScheduler must reject after closing");
    check(!lateBuff.isRunning() && readField(runtime, "buffScheduler") == null,
        "rejected buffScheduler must stop and remain null");

    check(!(Boolean) invokePrivate(runtime, "publishAiScheduler", MonsterAiScheduler.class, lateAi),
        "publishAiScheduler must reject after closing");
    check(!lateAi.isRunning() && readField(runtime, "aiScheduler") == null,
        "rejected aiScheduler must stop and remain null");

    check(!(Boolean) invokePrivate(
        runtime, "publishAuctionExpiryScheduler", ServerListenerRun.AuctionExpiryScheduler.class, lateAuction),
        "publishAuctionExpiryScheduler must reject after closing");
    check(!lateAuction.isRunning() && readField(runtime, "auctionExpiryScheduler") == null,
        "rejected auctionExpiryScheduler must stop and remain null");

    check(!(Boolean) invokePrivate(
        runtime, "publishTradeExpiryScheduler", ScheduledExecutorService.class, lateTrade),
        "publishTradeExpiryScheduler must reject after closing");
    check(lateTrade.isShutdown() && readField(runtime, "tradeExpiryScheduler") == null,
        "rejected tradeExpiryScheduler must shut down and remain null");

    check(!(Boolean) invokePrivate(runtime, "publishLauncher", LauncherApi.class, lateLauncher),
        "publishLauncher must reject after closing");
    check(!isPortAccepting(launcherPort) && readField(runtime, "launcher") == null,
        "rejected LauncherApi port must close immediately and field must remain null");
    ExecutorService launcherExecutor = (ExecutorService) readField(lateLauncher, "executor");
    check(launcherExecutor.isShutdown(), "rejected LauncherApi non-daemon executor must shut down");
  }

  private static void testConcurrentStartAndCloseDoesNotLeakLauncherOrSchedulers(Path workDir)
      throws Exception {
    Path keyFile = writeLauncherKey(workDir.resolve("race-launcher.key"));
    String prevEnabled = System.getProperty("jfzr.launcher.enabled");
    String prevKey = System.getProperty("jfzr.launcher.key");
    String prevPort = System.getProperty("jfzr.launcher.port");
    System.setProperty("jfzr.launcher.enabled", "true");
    System.setProperty("jfzr.launcher.key", keyFile.toString());
    try {
      long[] closeDelaysMs = {0L, 0L, 1L, 3L, 8L, 15L, 25L, 40L};
      for (int i = 0; i < closeDelaysMs.length; i++) {
        runSingleConcurrentStartCloseRound(workDir, i, closeDelaysMs[i]);
      }
      waitUntil(() -> countAliveThreadsByPrefix("trade-expiry-sweep") == 0
          && countAliveThreadsByPrefix("jfzr-auction-expiry-") == 0
          && countAliveThreadsByPrefix("launcher-read-timeout") == 0,
          5000L, "all scheduler and launcher watchdog threads terminated");
    } finally {
      restoreProp("jfzr.launcher.enabled", prevEnabled);
      restoreProp("jfzr.launcher.key", prevKey);
      restoreProp("jfzr.launcher.port", prevPort);
    }
  }

  private static void runSingleConcurrentStartCloseRound(
      Path workDir, int round, long closeDelayMs) throws Exception {
    int wsPort = freePort();
    int gwPort = freePort();
    int gamePort = freePort();
    int launcherPort = freePort();
    System.setProperty("jfzr.launcher.port", String.valueOf(launcherPort));
    Path dbPath = workDir.resolve("race-" + round + ".db");
    ServerConfig config = testConfig(wsPort, gwPort, gamePort, dbPath);

    try (GameContext context = openContext(config)) {
      ServerListenerRun runtime = new ServerListenerRun(config, context, null, null);
      CountDownLatch go = new CountDownLatch(1);
      AtomicReference<Throwable> startError = new AtomicReference<>();
      AtomicReference<Throwable> closeError = new AtomicReference<>();
      Thread starter = new Thread(() -> {
        try {
          go.await();
          runtime.start(true, true, true, true, 30L);
        } catch (Throwable err) {
          startError.set(err);
        }
      }, "race-start-" + round);
      Thread closer = new Thread(() -> {
        try {
          go.await();
          if (closeDelayMs > 0L) {
            Thread.sleep(closeDelayMs);
          }
          runtime.close();
        } catch (Throwable err) {
          closeError.set(err);
        }
      }, "race-close-" + round);
      starter.start();
      closer.start();
      go.countDown();
      starter.join(10_000L);
      closer.join(10_000L);
      runtime.close();

      check(!starter.isAlive() && !closer.isAlive(), "round " + round + " threads must finish");
      check(startError.get() == null, "round " + round + " start error: " + startError.get());
      check(closeError.get() == null, "round " + round + " close error: " + closeError.get());
      check(!isPortAccepting(wsPort) && !isPortAccepting(gwPort) && !isPortAccepting(gamePort),
          "round " + round + " TCP ports must be closed");
      check(!isPortAccepting(launcherPort), "round " + round + " LauncherApi port must be closed");
      assertAllRuntimeRefsCleared(runtime, round);
    }
  }

  private static void assertAllRuntimeRefsCleared(ServerListenerRun runtime, int round)
      throws Exception {
    for (String field : List.of(
        "boss", "worker", "lane", "buffScheduler", "aiScheduler",
        "auctionExpiryScheduler", "tradeExpiryScheduler", "launcher")) {
      check(readField(runtime, field) == null,
          "round " + round + " field must be null after close: " + field);
    }
    List<?> listeners = (List<?>) readField(runtime, "listeners");
    check(listeners.isEmpty(), "round " + round + " listeners list must be empty");
  }

  private static int countAliveThreadsByPrefix(String prefix) {
    int count = 0;
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (thread.isAlive() && thread.getName().startsWith(prefix)) {
        count++;
      }
    }
    return count;
  }

  private static Path writeLauncherKey(Path keyFile) throws Exception {
    Files.writeString(
        keyFile, "0123456789abcdef0123456789abcdef0123456789abcdef", StandardCharsets.UTF_8);
    return keyFile;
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

  private static void drainStream(Process process) {
    try (BufferedReader reader = new BufferedReader(
        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
      while (reader.readLine() != null) {
        // Drain child stdout/stderr to prevent pipe blocking.
      }
    } catch (Exception ignored) {
      // Child process terminated.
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
        "127.0.0.1", wsPort, gwPort, gamePort, dbPath.toAbsolutePath().toString(),
        resourceRoot.toString(), ServerConfig.FrameMode.FRAMED, 4096, "测试区", "COMFORTABLE",
        "127.0.0.1", "INFO", false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.from(new Properties()));
  }

  private static int freePort() throws Exception {
    try (ServerSocket socket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
      return socket.getLocalPort();
    }
  }

  private static boolean isPortAccepting(int port) {
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 250);
      return true;
    } catch (Exception unreachable) {
      return false;
    }
  }

  private static Object invokePrivate(Object target, String name, Class<?> paramType, Object arg)
      throws Exception {
    Method method = target.getClass().getDeclaredMethod(name, paramType);
    method.setAccessible(true);
    return method.invoke(target, arg);
  }

  private static Object readField(Object target, String name) throws Exception {
    Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.get(target);
  }

  private static void waitUntil(CheckCondition condition, long timeoutMs, String desc)
      throws Exception {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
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
