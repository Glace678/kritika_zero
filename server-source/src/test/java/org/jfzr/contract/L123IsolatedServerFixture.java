// 【模块职责】提供 L123 冷重启隔离测试夹具，支持同进程构造与子进程 LocalControl 优雅停服模式。
// 【上游入口与下游输出】L123ColdRestartIsolationContractTest 与阶段⑨冷重启回归调用本夹具管理独立库、端口与子进程。
// 【线程模型与不变量】每次仅允许一个活跃子进程；停服配显式超时兜底与强杀防孤儿，close 清理全部临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅测试层使用，严禁修改生产代码；改后复跑 L123ColdRestartIsolationContractTest 三次。

package org.jfzr.contract;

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
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.game.GameContext;

public final class L123IsolatedServerFixture implements AutoCloseable {
  private static final Pattern PORT_PATTERN = Pattern.compile("\"port\":(\\d+)");
  private static final Pattern TOKEN_PATTERN = Pattern.compile("\"token\":\"([^\"]+)\"");
  private static final long DEFAULT_START_TIMEOUT_MS = 10_000L;
  private static final long DEFAULT_STOP_TIMEOUT_MS = 5_000L;

  public record Ports(int wsPort, int gwPort, int gamePort) {}

  public record SubprocessRun(long pid, Ports ports, int cycleIndex, Path logFile) {}

  public record StopResult(long pid, String stopReply, int exitCode, long walBytes) {}

  private final Path workDir;
  private final Path dbPath;
  private final Path controlFile;
  private final Path resourceRoot;
  private final long startTimeoutMs;
  private final long stopTimeoutMs;
  private final Thread cleanupHook;
  private Process activeProcess;
  private SubprocessRun activeRun;
  private int cycleCounter;
  private boolean closed;

  public L123IsolatedServerFixture() throws IOException {
    this(DEFAULT_START_TIMEOUT_MS, DEFAULT_STOP_TIMEOUT_MS);
  }

  public L123IsolatedServerFixture(long startTimeoutMs, long stopTimeoutMs) throws IOException {
    this.workDir = Files.createTempDirectory("jfzr-l123-isolated-");
    this.dbPath = workDir.resolve("l123-cold-restart.db");
    this.controlFile = workDir.resolve("l123-local-control.json");
    this.resourceRoot = prepareMinimalResources(workDir.resolve("test-resources"));
    this.startTimeoutMs = Math.max(1000L, startTimeoutMs);
    this.stopTimeoutMs = Math.max(1000L, stopTimeoutMs);
    this.cleanupHook = new Thread(this::emergencyCleanup, "l123-fixture-cleanup");
    Runtime.getRuntime().addShutdownHook(cleanupHook);
  }

  public Path workDir() { return workDir; }
  public Path dbPath() { return dbPath; }
  public Path controlFile() { return controlFile; }
  public Path resourceRoot() { return resourceRoot; }

  public SubprocessRun startSubprocess() throws Exception {
    if (closed) {
      throw new IllegalStateException("夹具已关闭，禁止重复启动子进程");
    }
    if (activeProcess != null && activeProcess.isAlive()) {
      throw new IllegalStateException("已有活跃子进程，必须先完成串行停服");
    }
    Ports ports = allocateDistinctPorts();
    int cycle = ++cycleCounter;
    Path logFile = workDir.resolve("subprocess-cycle-" + cycle + ".log");
    Process process = launchSubprocess(ports, logFile);
    activeProcess = process;
    try {
      waitForControlReady(process, logFile);
      String pingReply = sendControlCommand(controlFile, "PING");
      if (pingReply == null || !pingReply.startsWith("OK ")) {
        throw new AssertionError("子进程 LocalControl PING 响应异常: " + pingReply);
      }
      activeRun = new SubprocessRun(process.pid(), ports, cycle, logFile);
      return activeRun;
    } catch (Throwable failure) {
      forceTerminateActive();
      throw failure;
    }
  }

  public StopResult stopSubprocess() throws Exception {
    if (activeProcess == null || activeRun == null) {
      throw new IllegalStateException("当前没有正在运行的子进程");
    }
    Process process = activeProcess;
    SubprocessRun run = activeRun;
    String reply = sendControlCommand(controlFile, "STOP");
    if (reply == null || !reply.startsWith("OK ")) {
      forceTerminateActive();
      throw new AssertionError("LocalControl STOP 响应异常: " + reply + tailLog(run.logFile()));
    }
    if (!process.waitFor(stopTimeoutMs, TimeUnit.MILLISECONDS)) {
      forceTerminateActive();
      throw new AssertionError("子进程优雅停服超时 (" + stopTimeoutMs + "ms)" + tailLog(run.logFile()));
    }
    int exitCode = process.exitValue();
    activeProcess = null;
    activeRun = null;
    if (exitCode != 0) {
      throw new AssertionError("子进程非零退出码: " + exitCode + tailLog(run.logFile()));
    }
    verifyPostStopCleanState(run.ports());
    return new StopResult(run.pid(), reply, exitCode, walBytes(dbPath));
  }

  public SubprocessRun coldRestartSubprocess() throws Exception {
    if (activeProcess != null) {
      stopSubprocess();
    }
    return startSubprocess();
  }

  public boolean hasActiveSubprocess() {
    return activeProcess != null && activeProcess.isAlive();
  }

  public static long walBytes(Path databasePath) throws IOException {
    Path walPath = Path.of(databasePath.toAbsolutePath() + "-wal");
    return Files.exists(walPath) ? Files.size(walPath) : 0L;
  }

  public static boolean isPortAccepting(int port) {
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 200);
      return true;
    } catch (IOException unreachable) {
      return false;
    }
  }

  public static boolean canAcquireLock(Path lockPath) {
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

  public static ServerConfig buildConfig(Ports ports, Path dbPath, Path resourceRoot) {
    return new ServerConfig(
        "127.0.0.1", ports.wsPort(), ports.gwPort(), ports.gamePort(),
        dbPath.toAbsolutePath().toString(), resourceRoot.toAbsolutePath().toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "L123隔离区", "COMFORTABLE",
        "127.0.0.1", "WARN", false, 65389, false, false, "13", false,
        6, 8, 30, 15, false, "", SoloBalance.from(new Properties()));
  }

  public static GameContext openContext(ServerConfig config, boolean applySchema) throws Exception {
    Database db = new Database(config.databasePath(), config.soloBalance());
    try {
      if (applySchema) {
        db.applySchema();
      }
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } catch (Exception failure) {
      db.close();
      throw failure;
    }
  }

  public static Ports allocateDistinctPorts() throws IOException {
    try (ServerSocket ws = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        ServerSocket gw = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        ServerSocket game = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
      return new Ports(ws.getLocalPort(), gw.getLocalPort(), game.getLocalPort());
    }
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    try {
      if (activeProcess != null && activeProcess.isAlive()) {
        try {
          stopSubprocess();
        } catch (Exception fallback) {
          forceTerminateActive();
        }
      }
    } finally {
      deleteTree(workDir);
      unregisterCleanupHook();
    }
  }

  private void emergencyCleanup() {
    forceTerminateActive();
    deleteTree(workDir);
  }

  private void unregisterCleanupHook() {
    try {
      Runtime.getRuntime().removeShutdownHook(cleanupHook);
    } catch (IllegalStateException shuttingDown) {
      // JVM 已在关闭流程中，无需注销钩子。
    }
  }

  private void forceTerminateActive() {
    Process process = activeProcess;
    activeProcess = null;
    activeRun = null;
    if (process == null) {
      return;
    }
    process.destroyForcibly();
    try {
      process.waitFor(2000L, TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private Process launchSubprocess(Ports ports, Path logFile) throws IOException {
    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    List<String> cmd = new ArrayList<>();
    cmd.add(javaBin);
    cmd.add("-XX:TieredStopAtLevel=1");
    cmd.add("-XX:+UseSerialGC");
    cmd.add("-Xshare:auto");
    cmd.add("-Xmx128m");
    cmd.add("-Djava.security.egd=file:/dev/urandom");
    cmd.add("-Djfzr.p9.eco=true");
    cmd.add("-Djfzr.p9.adminPort=0");
    cmd.add("-Djfzr.launcher.enabled=false");
    cmd.add("-Djfzr.control.file=" + controlFile.toAbsolutePath());
    cmd.add("-cp");
    cmd.add(System.getProperty("java.class.path"));
    cmd.add(SubprocessHost.class.getName());
    cmd.add(String.valueOf(ports.wsPort()));
    cmd.add(String.valueOf(ports.gwPort()));
    cmd.add(String.valueOf(ports.gamePort()));
    cmd.add(dbPath.toAbsolutePath().toString());
    cmd.add(resourceRoot.toAbsolutePath().toString());
    ProcessBuilder pb = new ProcessBuilder(cmd);
    pb.redirectErrorStream(true);
    pb.redirectOutput(logFile.toFile());
    return pb.start();
  }

  private void waitForControlReady(Process process, Path logFile) throws Exception {
    long deadline = System.currentTimeMillis() + startTimeoutMs;
    while (System.currentTimeMillis() < deadline) {
      if (!process.isAlive()) {
        throw new AssertionError(
            "子进程启动期间提前退出，exitCode=" + process.exitValue() + tailLog(logFile));
      }
      if (Files.isRegularFile(controlFile)) {
        return;
      }
      Thread.sleep(10L);
    }
    throw new AssertionError("等待子进程就绪超时 (" + startTimeoutMs + "ms)" + tailLog(logFile));
  }

  private void verifyPostStopCleanState(Ports ports) throws IOException {
    if (Files.exists(controlFile)) {
      throw new AssertionError("停服后 control.json 未清理: " + controlFile);
    }
    Path lockPath = controlFile.resolveSibling(controlFile.getFileName() + ".lock");
    if (!canAcquireLock(lockPath)) {
      throw new AssertionError("停服后 LocalControl 文件锁未释放: " + lockPath);
    }
    if (isPortAccepting(ports.wsPort())
        || isPortAccepting(ports.gwPort())
        || isPortAccepting(ports.gamePort())) {
      throw new AssertionError("停服后存在未释放监听端口: " + ports);
    }
    long remainingWal = walBytes(dbPath);
    if (remainingWal != 0L) {
      throw new AssertionError("停服后 WAL 未截断为 0 字节: walBytes=" + remainingWal);
    }
  }

  private static String sendControlCommand(Path controlFile, String command) throws IOException {
    String json = Files.readString(controlFile, StandardCharsets.UTF_8);
    Matcher portMatcher = PORT_PATTERN.matcher(json);
    Matcher tokenMatcher = TOKEN_PATTERN.matcher(json);
    if (!portMatcher.find() || !tokenMatcher.find()) {
      throw new IllegalStateException("无效的 control.json 内容: " + json);
    }
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", Integer.parseInt(portMatcher.group(1))), 2000);
      socket.setSoTimeout(2000);
      OutputStream out = socket.getOutputStream();
      out.write((command + " " + tokenMatcher.group(1) + "\n").getBytes(StandardCharsets.US_ASCII));
      out.flush();
      BufferedReader reader =
          new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
      return reader.readLine();
    }
  }

  private static Path prepareMinimalResources(Path root) throws IOException {
    Path fontConfig = root.resolve("Common").resolve("Database").resolve("FontConfig_zh-Hans.txt");
    if (!Files.exists(fontConfig)) {
      Files.createDirectories(fontConfig.getParent());
      Files.writeString(fontConfig, "tr \"TEST_LOCALE_KEY\" = \"测试\"\n", StandardCharsets.UTF_8);
    }
    Path formula =
        root.resolve("Common").resolve("Script").resolve("Formula").resolve("ScoreFomula.lua");
    if (!Files.exists(formula)) {
      Files.createDirectories(formula.getParent());
      Files.writeString(
          formula,
          "function CalculateScore(avgChainkill, avgMultikill)\n"
              + "  return avgChainkill * 1.0 + avgMultikill * 1.0\n"
              + "end\n",
          StandardCharsets.ISO_8859_1);
    }
    return root;
  }

  private static String tailLog(Path logFile) {
    if (logFile == null || !Files.exists(logFile)) {
      return "";
    }
    try {
      String content = Files.readString(logFile, StandardCharsets.UTF_8);
      int start = Math.max(0, content.length() - 1200);
      return "\n--- subprocess log ---\n" + content.substring(start);
    } catch (IOException readFailure) {
      return "\n(无法读取子进程日志: " + readFailure.getMessage() + ")";
    }
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(L123IsolatedServerFixture::deleteQuietly);
    } catch (IOException failure) {
      System.err.println("[L123Fixture] 清理临时目录失败: " + failure.getMessage());
    }
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException failure) {
      System.err.println("[L123Fixture] 删除临时文件失败 " + path + ": " + failure.getMessage());
    }
  }

  /** 子进程宿主入口：在干净 JVM 中启动 ServerListenerRun，通过 LocalControl STOP 优雅退出。 */
  public static final class SubprocessHost {
    private SubprocessHost() {}

    public static void main(String[] args) throws Exception {
      if (args.length != 5) {
        throw new IllegalArgumentException("需要 5 个参数: wsPort gwPort gamePort dbPath resRoot");
      }
      verifyCleanStaticStateBeforeStart();
      Ports ports =
          new Ports(Integer.parseInt(args[0]), Integer.parseInt(args[1]), Integer.parseInt(args[2]));
      Path dbFile = Path.of(args[3]);
      boolean needSchema = !Files.isRegularFile(dbFile) || Files.size(dbFile) == 0L;
      ServerConfig config = buildConfig(ports, dbFile, Path.of(args[4]));
      Class<?> runClass = Class.forName("org.jfzr.ServerListenerRun");
      Constructor<?> ctor =
          runClass.getDeclaredConstructor(ServerConfig.class, GameContext.class, AutoCloseable.class);
      ctor.setAccessible(true);
      Method startMethod =
          runClass.getDeclaredMethod(
              "start", boolean.class, boolean.class, boolean.class, boolean.class, long.class);
      startMethod.setAccessible(true);
      Method awaitMethod = runClass.getDeclaredMethod("awaitShutdown");
      awaitMethod.setAccessible(true);

      try (GameContext context = openContext(config, needSchema);
          AutoCloseable runtime = (AutoCloseable) ctor.newInstance(config, context, null)) {
        startMethod.invoke(runtime, false, false, false, false, 30L);
        awaitMethod.invoke(runtime);
      }
      System.exit(0);
    }

    private static void verifyCleanStaticStateBeforeStart() throws Exception {
      Field field = FairPlayReportBridge.class.getDeclaredField("CAPTCHA_ISSUERS");
      field.setAccessible(true);
      Map<?, ?> issuers = (Map<?, ?>) field.get(null);
      if (!issuers.isEmpty()) {
        throw new IllegalStateException("子进程启动前 CAPTCHA_ISSUERS 应为空，实际=" + issuers.size());
      }
    }
  }
}
