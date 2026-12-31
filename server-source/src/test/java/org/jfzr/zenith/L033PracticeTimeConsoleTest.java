package org.jfzr.zenith;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.feature.dojo.PracticeTimeConsole;

// L033 回归测试：验证 PracticeTimeConsole 超时不中断已运行所有者任务、超长行拦截与空行跳过。
public final class L033PracticeTimeConsoleTest {
  private static PracticeTimeConsole openConsole(Path dir) throws Exception {
    Constructor<PracticeTimeConsole> ctor =
        PracticeTimeConsole.class.getDeclaredConstructor(Path.class);
    ctor.setAccessible(true);
    return ctor.newInstance(dir);
  }

  private static ScheduledThreadPoolExecutor clockOf(PracticeTimeConsole svc) throws Exception {
    Field field = PracticeTimeConsole.class.getDeclaredField("clock");
    field.setAccessible(true);
    return (ScheduledThreadPoolExecutor) field.get(svc);
  }

  private static Object invokeCall(PracticeTimeConsole svc, String line) throws Exception {
    Method method = PracticeTimeConsole.class.getDeclaredMethod("call", String.class);
    method.setAccessible(true);
    try {
      return method.invoke(svc, line);
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw e;
    }
  }

  @SuppressWarnings("unchecked")
  private static long tickOf(Object viewResult) {
    Map<String, Object> map = (Map<String, Object>) viewResult;
    return ((Number) map.get("tick")).longValue();
  }

  private static void verifyTimeoutDoesNotInterruptRunningOwner(Path root) throws Exception {
    Path dir = Files.createDirectory(root.resolve("running-owner"));
    try (var svc = openConsole(dir)) {
      ScheduledThreadPoolExecutor clock = clockOf(svc);
      Thread ownerThread = clock.submit(Thread::currentThread).get(2, TimeUnit.SECONDS);

      // 等待若干帧以便 ghost save 拥有可保存的录制帧
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while (tickOf(invokeCall(svc, "view")) < 5 && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }

      Path dbFile = dir.resolve("p18_practice_ghosts.sqlite");
      String uri = dbFile.toAbsolutePath().toUri().toASCIIString();
      boolean timedOut = false;
      boolean interruptedWhileRunning;
      try (Connection locker = DriverManager.getConnection("jdbc:sqlite:" + uri);
          Statement stmt = locker.createStatement()) {
        stmt.execute("BEGIN EXCLUSIVE");
        try {
          invokeCall(svc, "ghost save locktest");
        } catch (TimeoutException expected) {
          timedOut = true;
        }
        // 在释放锁前立刻检查正在执行 SQLite 写入的所有者线程是否被中断
        interruptedWhileRunning = ownerThread.isInterrupted();
        stmt.execute("ROLLBACK");
      }

      if (!timedOut) {
        throw new AssertionError("SQLite 排他锁阻塞期间 call(\"ghost save\") 应触发 TimeoutException");
      }
      if (interruptedWhileRunning) {
        throw new AssertionError("call() 超时不得中断已进入临界区的 clock 所有者线程");
      }

      boolean interruptedAfter =
          clock.submit(() -> Thread.currentThread().isInterrupted()).get(5, TimeUnit.SECONDS);
      if (interruptedAfter) {
        throw new AssertionError("释放锁后 clock 所有者线程仍不应带有中断标志");
      }
      if (invokeCall(svc, "view") == null) {
        throw new AssertionError("超时恢复后 view 命令应继续正常返回");
      }
    }
  }

  private static void verifyQueuedTimeoutSkipsExecutionWithoutInterrupt(Path root)
      throws Exception {
    Path dir = Files.createDirectory(root.resolve("queued-timeout"));
    try (var svc = openConsole(dir)) {
      ScheduledThreadPoolExecutor clock = clockOf(svc);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while (tickOf(invokeCall(svc, "view")) < 5 && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      long tickBefore = tickOf(invokeCall(svc, "view"));

      var entered = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var blockerInterrupted = new AtomicBoolean(false);
      clock.submit(
          () -> {
            entered.countDown();
            try {
              release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              blockerInterrupted.set(true);
            }
          });
      if (!entered.await(2, TimeUnit.SECONDS)) {
        throw new AssertionError("clock 阻塞任务未能按时启动");
      }

      boolean timedOut = false;
      try {
        invokeCall(svc, "dojo");
      } catch (TimeoutException expected) {
        timedOut = true;
      } finally {
        release.countDown();
      }

      if (!timedOut) {
        throw new AssertionError("排队中的 dojo 命令应触发 TimeoutException");
      }
      if (blockerInterrupted.get()) {
        throw new AssertionError("排队命令超时不得中断正在运行的先行所有者任务");
      }

      long tickAfter = tickOf(invokeCall(svc, "view"));
      if (tickAfter < tickBefore) {
        throw new AssertionError(
            "已超时的排队 dojo 命令不应在阻塞解除后继续执行: before="
                + tickBefore
                + ", after="
                + tickAfter);
      }
    }
  }

  private static void verifyCallInputValidation(Path root) throws Exception {
    Path dir = Files.createDirectory(root.resolve("call-validation"));
    try (var svc = openConsole(dir)) {
      boolean nullRejected = false;
      try {
        invokeCall(svc, null);
      } catch (IllegalArgumentException expected) {
        nullRejected = true;
      }
      if (!nullRejected) {
        throw new AssertionError("call(null) 必须抛出 IllegalArgumentException");
      }

      String overlong = "a".repeat(PracticeTimeConsole.MAX_LINE_CHARS + 1);
      String overlongError = null;
      try {
        invokeCall(svc, overlong);
      } catch (IllegalArgumentException expected) {
        overlongError = expected.getMessage();
      }
      if (!"local dojo command too long".equals(overlongError)) {
        throw new AssertionError("超长行应返回 local dojo command too long，实际: " + overlongError);
      }

      String exactBoundary = "view" + " ".repeat(PracticeTimeConsole.MAX_LINE_CHARS - 4);
      if (invokeCall(svc, exactBoundary) == null) {
        throw new AssertionError("恰好等于 MAX_LINE_CHARS 的合法命令应正常执行");
      }
    }
  }

  private static void verifyMainBoundedReadAndBlankSkip(Path root) throws Exception {
    Path dir = Files.createDirectory(root.resolve("main-bounded-stdin"));
    String overlongLf = "x".repeat(4096);
    String overlongCrlf = "y".repeat(512);
    String script =
        "\n   \n\t\r\n"
            + overlongLf
            + "\n"
            + "view\n"
            + "   \t  \n"
            + overlongCrlf
            + "\r\n"
            + "view\r\n"
            + "   ";

    InputStream prevIn = System.in;
    PrintStream prevOut = System.out;
    var captured = new ByteArrayOutputStream();
    System.setIn(new ByteArrayInputStream(script.getBytes(StandardCharsets.UTF_8)));
    System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
    try {
      PracticeTimeConsole.main(new String[] {dir.toString()});
    } finally {
      System.setIn(prevIn);
      System.setOut(prevOut);
    }

    String raw = captured.toString(StandardCharsets.UTF_8).trim();
    String[] lines = raw.split("\\R");
    String expectedTooLong = "{\"ok\":false,\"error\":\"local dojo command too long\"}";
    if (lines.length != 4
        || !expectedTooLong.equals(lines[0])
        || !lines[1].contains("\"ok\":true")
        || !expectedTooLong.equals(lines[2])
        || !lines[3].contains("\"ok\":true")) {
      throw new AssertionError(
          "main() 有界读取与空行跳过输出不符合预期: " + Arrays.toString(lines));
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l033-practice-time-console-");
    try {
      verifyTimeoutDoesNotInterruptRunningOwner(root);
      verifyQueuedTimeoutSkipsExecutionWithoutInterrupt(root);
      verifyCallInputValidation(root);
      verifyMainBoundedReadAndBlankSkip(root);
      System.out.println("L033PracticeTimeConsoleTest PASS");
    } finally {
      deleteTree(root);
    }
  }
}
