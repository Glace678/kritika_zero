// 【模块职责】验证 ClockedSparring 只读命令不续期闲置、交互命令恢复推进、守护线程与录制清理。
// 【上下游】使用离线临时 SQLite 决策索引驱动 ClockedSparring，不依赖私有资产或网络。
// 【线程模型与不变量】通过反射校验单所有者调度器状态，验证结束前清理所有临时文件与线程。
// 【验证入口】编译后直接运行 org.jfzr.zenith.L032ClockedSparringLifecycleTest。
package org.jfzr.zenith;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.admin.AdminSupport;
import org.jfzr.feature.dojo.ClockedSparring;
import org.jfzr.feature.dojo.SparringConsole;
import org.jfzr.feature.dojo.SparringRoom;
import org.jfzr.feature.dojo.StockNpcDecisionBook;

public final class L032ClockedSparringLifecycleTest {
  private L032ClockedSparringLifecycleTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l032-clocked-dojo-");
    try {
      Path dbPath = tempDir.resolve("npc_index.db");
      createFixtureDb(dbPath);
      String sha256 = sha256(dbPath);
      Path compressor = createStubCompressor(tempDir);
      try (var book = new StockNpcDecisionBook(dbPath, sha256)) {
        verifyDaemonAndClose(book);
        verifyIdlePollingAndControlResume(book);
        verifyPulseOverflowProtection(book);
        verifyReplayAbortOnLessonSwitchAndClose(book, tempDir, compressor);
        verifyReadOnlyCommandArgumentValidation(book);
        verifyPulseExceptionReschedules(book);
        verifyNullMessageErrorSerialization();
        verifySparringConsoleInterruptPropagation(book);
      }
      System.out.println("PASS L032ClockedSparringLifecycleTest");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyDaemonAndClose(StockNpcDecisionBook book) throws Exception {
    var host = newClockedSparring(book);
    var owner = ownerOf(host);
    try {
      Thread worker = owner.submit(Thread::currentThread).get(3, TimeUnit.SECONDS);
      require(worker.isDaemon(), "调度线程必须是守护线程");
      require(
          "p18-clocked-dojo-owner".equals(worker.getName()),
          "调度线程名称不符合预期: " + worker.getName());
    } finally {
      host.close();
    }
    require(owner.isShutdown(), "close() 后调度器必须处于 shutdown 状态");
    require(owner.isTerminated(), "close() 后调度器必须已终止");
  }

  private static void verifyIdlePollingAndControlResume(StockNpcDecisionBook book)
      throws Exception {
    try (var host = newClockedSparring(book)) {
      var owner = ownerOf(host);
      dispatch(host, "lesson 10 authored-practice solo");
      dispatch(host, "walk 1 0");
      dispatch(host, "guard on");
      waitForTickAdvance(host, 0L);

      long expired = System.nanoTime() - 3_000_000_000L;
      owner.submit(() -> setLongField(host, "lastRequest", expired)).get(3, TimeUnit.SECONDS);
      waitUntilIdle(host, owner);

      long frozenLastRequest = getLongOnOwner(host, owner, "lastRequest");
      long frozenTick = currentTick(host);

      var info = asMap(dispatch(host, "info"));
      require("p18-clocked-dojo-v1".equals(info.get("host")), "info 缺少 host 字段");
      require(Boolean.TRUE.equals(info.get("armed")), "info.armed 应为 true");
      var perf = asMap(dispatch(host, "perf"));
      require(perf.containsKey("samples"), "perf 缺少 samples 字段");
      var view = asMap(dispatch(host, "view"));
      require(Boolean.TRUE.equals(view.get("enabled")), "view.enabled 应为 true");
      require(view.get("room") instanceof Map<?, ?>, "view.room 应为快照对象");
      var state = asMap(dispatch(host, "state"));
      require("independent_monotonic".equals(state.get("clock")), "state.clock 应保持兼容");

      Thread.sleep(160);
      boolean idleAfterPolling = getBooleanOnOwner(host, owner, "idle");
      long lastReqAfterPolling = getLongOnOwner(host, owner, "lastRequest");
      long tickAfterPolling = currentTick(host);

      require(idleAfterPolling, "只读轮询后 idle 必须保持 true");
      require(lastReqAfterPolling == frozenLastRequest, "只读轮询不得刷新 lastRequest");
      require(tickAfterPolling == frozenTick, "闲置期间只读轮询不得推进房间 tick");

      dispatch(host, "wall on");
      boolean idleAfterControl = getBooleanOnOwner(host, owner, "idle");
      long lastReqAfterControl = getLongOnOwner(host, owner, "lastRequest");
      require(!idleAfterControl, "交互命令 wall 后 idle 必须复位为 false");
      require(lastReqAfterControl > frozenLastRequest, "交互命令 wall 必须刷新 lastRequest");
      waitForTickAdvance(host, tickAfterPolling);
    }
  }

  private static void verifyPulseOverflowProtection(StockNpcDecisionBook book) throws Exception {
    try (var host = newClockedSparring(book)) {
      var owner = ownerOf(host);
      Method pulse = ClockedSparring.class.getDeclaredMethod("pulse");
      pulse.setAccessible(true);

      owner
          .submit(
              () -> {
                long before = System.nanoTime();
                setLongField(host, "next", before + 200_000_000L);
                invokeUnchecked(pulse, host);
                long afterEarly = getLongField(host, "next");
                require(afterEarly > before + 200_000_000L, "delta<=0 时 next 应正常前移一拍");

                long now = System.nanoTime();
                setLongField(host, "next", now - (Long.MAX_VALUE - 20_000_000L));
                invokeUnchecked(pulse, host);
                long reanchored = getLongField(host, "next");
                long diff = reanchored - now;
                require(
                    diff >= SparringRoom.STEP_NANOS && diff < 2_000_000_000L,
                    "极大时间跳跃后 next 应重锚至 now + STEP_NANOS 附近，实际差值=" + diff);
                return null;
              })
          .get(3, TimeUnit.SECONDS);
    }
  }

  private static void verifyReplayAbortOnLessonSwitchAndClose(
      StockNpcDecisionBook book, Path tempDir, Path compressor) throws Exception {
    var host = newClockedSparring(book);
    var owner = ownerOf(host);
    SparringRoom firstRoom;
    SparringRoom secondRoom;
    try {
      dispatch(host, "lesson 10 authored-practice solo");
      firstRoom = currentRoomOnOwner(host, owner);
      startReplayOnOwner(owner, firstRoom, tempDir.resolve("first.kd2"), compressor);
      require(isRecording(firstRoom), "切课前旧房间应处于录制中");

      dispatch(host, "lesson 40 authored-practice squad");
      require(!isRecording(firstRoom), "lesson() 切课后必须中止旧房间录制器");

      secondRoom = currentRoomOnOwner(host, owner);
      require(secondRoom != firstRoom, "切课后应切换为新房间实例");
      startReplayOnOwner(owner, secondRoom, tempDir.resolve("second.kd2"), compressor);
      require(isRecording(secondRoom), "关闭前当前房间应处于录制中");
    } finally {
      host.close();
    }
    require(!isRecording(secondRoom), "close() 必须中止当前房间录制器");
    require(owner.isTerminated(), "close() 后调度器应已终止");
  }

  private static void verifyReadOnlyCommandArgumentValidation(StockNpcDecisionBook book)
      throws Exception {
    try (var host = newClockedSparring(book)) {
      requireIllegalArgument(host, "info extra");
      requireIllegalArgument(host, "perf extra");
      requireIllegalArgument(host, "view extra");
      dispatch(host, "lesson 10 authored-practice solo");
      requireIllegalArgument(host, "info extra");
      requireIllegalArgument(host, "perf extra");
      requireIllegalArgument(host, "view extra");
      requireIllegalArgument(host, "state extra");
    }
  }

  private static void verifyPulseExceptionReschedules(StockNpcDecisionBook book) throws Exception {
    var host = newClockedSparring(book);
    var owner = ownerOf(host);
    Method pulse = ClockedSparring.class.getDeclaredMethod("pulse");
    pulse.setAccessible(true);
    Field studioField = ClockedSparring.class.getDeclaredField("studio");
    studioField.setAccessible(true);
    try {
      dispatch(host, "lesson 10 authored-practice solo");
      Object originalStudio =
          owner.submit(() -> studioField.get(host)).get(3, TimeUnit.SECONDS);
      SparringConsole brokenStudio = newSparringConsole(book);
      long tickBefore = currentTick(host);
      owner
          .submit(
              () -> {
                studioField.set(host, brokenStudio);
                long nextBefore = getLongField(host, "next");
                invokeUnchecked(pulse, host);
                require(getLongField(host, "next") > nextBefore, "异常脉冲后 next 仍需前移");
                require(!owner.getQueue().isEmpty(), "异常脉冲后调度队列仍需保留续调任务");
                studioField.set(host, originalStudio);
                return null;
              })
          .get(3, TimeUnit.SECONDS);
      waitForTickAdvance(host, tickBefore);
    } finally {
      host.close();
    }
    invokeUnchecked(pulse, host);
    require(owner.getQueue().isEmpty(), "close() 后 pulse() 不应再提交新任务");
  }

  private static void verifyNullMessageErrorSerialization() throws Exception {
    Method errorMessage =
        SparringConsole.class.getDeclaredMethod("errorMessage", Throwable.class);
    errorMessage.setAccessible(true);
    String nullIae = (String) errorMessage.invoke(null, new IllegalArgumentException());
    String nullTimeout = (String) errorMessage.invoke(null, new TimeoutException());
    String explicit = (String) errorMessage.invoke(null, new IllegalStateException("explicit"));
    require("IllegalArgumentException".equals(nullIae), "空消息异常应回退类名: " + nullIae);
    require("TimeoutException".equals(nullTimeout), "空消息超时应回退类名: " + nullTimeout);
    require("explicit".equals(explicit), "非空消息应原样保留: " + explicit);
    String json = AdminSupport.json(Map.of("ok", false, "error", nullIae));
    require(json.contains("IllegalArgumentException"), "空消息错误 JSON 序列化失败: " + json);
  }

  private static void verifySparringConsoleInterruptPropagation(StockNpcDecisionBook book)
      throws Exception {
    SparringConsole console = newSparringConsole(book);
    Method serve = SparringConsole.class.getDeclaredMethod("serve", BufferedReader.class);
    serve.setAccessible(true);
    var runStarted = new CountDownLatch(1);
    var interruptedAfterServe = new AtomicBoolean(false);
    var failure = new AtomicReference<Throwable>();
    var captured = new ByteArrayOutputStream();
    PrintStream originalOut = System.out;
    System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
    try {
      BufferedReader reader =
          new BufferedReader(new StringReader("open 10 authored-practice\nrun 60\nstate\n")) {
            @Override
            public String readLine() throws IOException {
              String line = super.readLine();
              if ("run 60".equals(line)) {
                runStarted.countDown();
              }
              return line;
            }
          };
      Thread worker =
          new Thread(
              () -> {
                try {
                  serve.invoke(console, reader);
                  interruptedAfterServe.set(Thread.currentThread().isInterrupted());
                } catch (Throwable t) {
                  failure.set(t);
                }
              },
              "l032-console-interrupt");
      worker.start();
      require(runStarted.await(3, TimeUnit.SECONDS), "SparringConsole 未进入 run 命令");
      Thread.sleep(60);
      worker.interrupt();
      worker.join(3000);
      require(!worker.isAlive(), "收到外部中断后 SparringConsole.serve 必须立即退出");
      require(failure.get() == null, "中断退出不应抛出未捕获异常: " + failure.get());
      require(interruptedAfterServe.get(), "退出 serve() 后必须保留线程中断标志");
    } finally {
      System.setOut(originalOut);
    }
    String output = captured.toString(StandardCharsets.UTF_8);
    require(output.contains("practice owner was interrupted"), "中断后应输出错误回执: " + output);
    require(!output.contains("\"player\""), "中断退出后不得继续执行后续 state 命令");
  }

  private static void requireIllegalArgument(ClockedSparring host, String line) throws Exception {
    try {
      dispatch(host, line);
      throw new AssertionError("命令带多余参数时应抛出 IllegalArgumentException: " + line);
    } catch (InvocationTargetException expected) {
      require(
          expected.getCause() instanceof IllegalArgumentException,
          "命令 " + line + " 应抛出 IllegalArgumentException，实际=" + expected.getCause());
    }
  }

  private static SparringConsole newSparringConsole(StockNpcDecisionBook book) throws Exception {
    Constructor<SparringConsole> ctor =
        SparringConsole.class.getDeclaredConstructor(StockNpcDecisionBook.class);
    ctor.setAccessible(true);
    return ctor.newInstance(book);
  }

  private static void waitUntilIdle(ClockedSparring host, ScheduledThreadPoolExecutor owner)
      throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (System.nanoTime() < deadline) {
      if (getBooleanOnOwner(host, owner, "idle")) {
        return;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("等待房间进入闲置暂停超时");
  }

  private static void waitForTickAdvance(ClockedSparring host, long baseline) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (System.nanoTime() < deadline) {
      if (currentTick(host) > baseline) {
        return;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("等待房间 tick 推进超时，baseline=" + baseline);
  }

  private static long currentTick(ClockedSparring host) throws Exception {
    var state = asMap(dispatch(host, "state"));
    return ((Number) state.get("tick")).longValue();
  }

  private static ClockedSparring newClockedSparring(StockNpcDecisionBook book) throws Exception {
    Constructor<ClockedSparring> ctor =
        ClockedSparring.class.getDeclaredConstructor(StockNpcDecisionBook.class);
    ctor.setAccessible(true);
    return ctor.newInstance(book);
  }

  private static ScheduledThreadPoolExecutor ownerOf(ClockedSparring host) throws Exception {
    Field f = ClockedSparring.class.getDeclaredField("owner");
    f.setAccessible(true);
    return (ScheduledThreadPoolExecutor) f.get(host);
  }

  private static Object dispatch(ClockedSparring host, String line) throws Exception {
    Method m = ClockedSparring.class.getDeclaredMethod("dispatch", String.class);
    m.setAccessible(true);
    return m.invoke(host, line);
  }

  private static SparringRoom currentRoomOnOwner(
      ClockedSparring host, ScheduledThreadPoolExecutor owner) throws Exception {
    return owner
        .submit(
            () -> {
              Field studioField = ClockedSparring.class.getDeclaredField("studio");
              studioField.setAccessible(true);
              Object studio = studioField.get(host);
              Method current = studio.getClass().getDeclaredMethod("current");
              current.setAccessible(true);
              return (SparringRoom) current.invoke(studio);
            })
        .get(3, TimeUnit.SECONDS);
  }

  private static void startReplayOnOwner(
      ScheduledThreadPoolExecutor owner, SparringRoom room, Path target, Path compressor)
      throws Exception {
    owner
        .submit(
            () -> {
              room.startReplay(target, compressor);
              return null;
            })
        .get(3, TimeUnit.SECONDS);
  }

  private static boolean isRecording(SparringRoom room) throws Exception {
    Method m = SparringRoom.class.getDeclaredMethod("isRecording");
    m.setAccessible(true);
    return (Boolean) m.invoke(room);
  }

  private static boolean getBooleanOnOwner(
      ClockedSparring host, ScheduledThreadPoolExecutor owner, String name) throws Exception {
    return owner
        .submit(
            () -> {
              Field f = ClockedSparring.class.getDeclaredField(name);
              f.setAccessible(true);
              return f.getBoolean(host);
            })
        .get(3, TimeUnit.SECONDS);
  }

  private static long getLongOnOwner(
      ClockedSparring host, ScheduledThreadPoolExecutor owner, String name) throws Exception {
    return owner.submit(() -> getLongField(host, name)).get(3, TimeUnit.SECONDS);
  }

  private static long getLongField(ClockedSparring host, String name) {
    try {
      Field f = ClockedSparring.class.getDeclaredField(name);
      f.setAccessible(true);
      return f.getLong(host);
    } catch (ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
  }

  private static void setLongField(ClockedSparring host, String name, long value) {
    try {
      Field f = ClockedSparring.class.getDeclaredField(name);
      f.setAccessible(true);
      f.setLong(host, value);
    } catch (ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
  }

  private static void invokeUnchecked(Method method, Object target) {
    try {
      method.invoke(target);
    } catch (ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
  }

  private static Map<?, ?> asMap(Object value) {
    require(value instanceof Map<?, ?>, "返回值应为 Map: " + value);
    return (Map<?, ?>) value;
  }

  private static void createFixtureDb(Path dbPath) throws SQLException {
    String url = "jdbc:sqlite:" + dbPath.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url);
        var stmt = conn.createStatement()) {
      stmt.execute("PRAGMA application_id = 1345402958");
      stmt.execute("PRAGMA user_version = 1");
      stmt.execute("CREATE TABLE source(path TEXT, match TEXT, parse TEXT)");
      stmt.execute(
          "CREATE TABLE npc(source TEXT, ord INT, id TEXT, kind TEXT, rank TEXT,"
              + " action_list TEXT, default_action TEXT, sight TEXT, radius TEXT, height TEXT)");
      stmt.execute("CREATE TABLE band(source TEXT, npc_ord INT, ord INT, distance TEXT)");
      stmt.execute(
          "CREATE TABLE choice(source TEXT, npc_ord INT, band_ord INT, ord INT,"
              + " action_id TEXT, probability TEXT)");
      stmt.execute(
          "CREATE TABLE registry(family TEXT, path TEXT, alias TEXT, stem TEXT,"
              + " loose_exact INT, ord INT)");
      stmt.execute("INSERT INTO source VALUES('fixture.xml', 'exact', 'parsed')");
      insertNpc(stmt, 1, "GoblinInfantry");
      insertNpc(stmt, 2, "GoblinThrower");
      insertNpc(stmt, 3, "Goblin");
    }
  }

  private static void insertNpc(java.sql.Statement stmt, int ord, String id) throws SQLException {
    stmt.execute(
        "INSERT INTO npc VALUES('fixture.xml',"
            + ord
            + ",'"
            + id
            + "','Apple::Sdb::Npc','NORMAL','','Idle','20','0.4','1')");
    stmt.execute("INSERT INTO band VALUES('fixture.xml'," + ord + ",0,'20')");
    stmt.execute("INSERT INTO choice VALUES('fixture.xml'," + ord + ",0,1,'Attack1','1')");
  }

  private static Path createStubCompressor(Path dir) throws IOException {
    Path script = dir.resolve("stub-zstd.sh");
    Files.writeString(script, "#!/bin/sh\nexit 0\n");
    script.toFile().setExecutable(true);
    return script;
  }

  private static String sha256(Path file) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    try (var stream = new DigestInputStream(Files.newInputStream(file), digest)) {
      stream.transferTo(OutputStream.nullOutputStream());
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream
          .sorted(java.util.Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  path.toFile().deleteOnExit();
                }
              });
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
