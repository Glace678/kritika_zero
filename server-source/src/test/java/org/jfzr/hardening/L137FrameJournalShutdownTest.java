// 【模块职责】验证 GameFrameJournal 关闭终态防重开与 GameContext.close() 顺序及异常隔离。
// 【上游入口与下游输出】独立回归入口，构造临时 SQLite 与并发线程验证停机资源释放契约。
// 【线程模型与不变量】所有测试在临时目录运行，结束后恢复系统属性并清理临时文件。
// 【安全修改指南】修改 GameFrameJournal 或 GameContext.close() 后必须执行本回归并保持 0 退出码。
package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class L137FrameJournalShutdownTest {
  private static final int TEST_OPCODE = 0x1234;
  private static final byte[] TEST_FRAME = new byte[] {0x01, 0x02, 0x03, 0x04};
  private static int assertions;

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("jfzr-l137-journal-shutdown-");
    try {
      testJournalClosePreventsReopenUnderConcurrency();
      testJournalCloseBeforeFirstWritePreventsOpen();
      testContextCloseOrderAndIdempotency(workDir);
      testContextCloseFaultIsolationClosesJournalAndDatabase(workDir);
      System.out.println("PASS L137FrameJournalShutdownTest (" + assertions + " assertions)");
    } finally {
      deleteTree(workDir);
    }
  }

  private static void testJournalClosePreventsReopenUnderConcurrency() throws Exception {
    String prevDiag = System.getProperty("jfzr.diagnostics.frames");
    String prevTrace = System.getProperty("jfzr.trace.frames");
    Path logFile = Path.of("logs/frames_sent.hex");
    boolean logExistedBefore = Files.exists(logFile);
    boolean logsDirExistedBefore = Files.exists(Path.of("logs"));
    System.setProperty("jfzr.diagnostics.frames", "true");
    System.setProperty("jfzr.trace.frames", "true");
    try {
      Object journal = newJournal();
      Method append = journalAppendMethod(journal);
      Method close = journalCloseMethod(journal);

      append.invoke(journal, null, TEST_OPCODE, TEST_FRAME);
      check(readField(journal, "frameLog") != null, "case1 frameLog must open before close()");
      check(!((Boolean) readField(journal, "closed")), "case1 closed must be false before close()");

      close.invoke(journal);
      close.invoke(journal); // Idempotent second close.
      check((Boolean) readField(journal, "closed"), "case1 closed must be true after close()");
      check(readField(journal, "frameLog") == null, "case1 frameLog must be null after close()");
      long sizeAfterClose = Files.exists(logFile) ? Files.size(logFile) : 0L;

      int threads = 8;
      int iterationsPerThread = 200;
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      CountDownLatch startGate = new CountDownLatch(1);
      List<Future<?>> futures = new ArrayList<>();
      try {
        for (int t = 0; t < threads; t++) {
          futures.add(pool.submit(() -> {
            startGate.await();
            for (int i = 0; i < iterationsPerThread; i++) {
              append.invoke(journal, null, TEST_OPCODE, TEST_FRAME);
            }
            return null;
          }));
        }
        startGate.countDown();
        for (Future<?> future : futures) {
          future.get(10, TimeUnit.SECONDS);
        }
      } finally {
        pool.shutdownNow();
      }

      check(readField(journal, "frameLog") == null,
          "case1 frameLog must remain null after concurrent appendFrameHex post-close");
      check((Boolean) readField(journal, "closed"), "case1 closed must remain true");
      long sizeAfterConcurrentWrites = Files.exists(logFile) ? Files.size(logFile) : 0L;
      check(sizeAfterConcurrentWrites == sizeAfterClose,
          "case1 frames_sent.hex must not grow after close()");
    } finally {
      restoreProp("jfzr.diagnostics.frames", prevDiag);
      restoreProp("jfzr.trace.frames", prevTrace);
      if (!logExistedBefore) {
        Files.deleteIfExists(logFile);
      }
      if (!logsDirExistedBefore) {
        deleteDirIfEmpty(Path.of("logs"));
      }
    }
  }

  private static void testJournalCloseBeforeFirstWritePreventsOpen() throws Exception {
    String prevDiag = System.getProperty("jfzr.diagnostics.frames");
    String prevTrace = System.getProperty("jfzr.trace.frames");
    Path logFile = Path.of("logs/frames_sent.hex");
    boolean logExistedBefore = Files.exists(logFile);
    boolean logsDirExistedBefore = Files.exists(Path.of("logs"));
    System.setProperty("jfzr.diagnostics.frames", "true");
    System.setProperty("jfzr.trace.frames", "true");
    try {
      Object journal = newJournal();
      Method append = journalAppendMethod(journal);
      Method close = journalCloseMethod(journal);

      close.invoke(journal);
      append.invoke(journal, null, TEST_OPCODE, TEST_FRAME);
      check((Boolean) readField(journal, "closed"), "case2 closed must be true");
      check(readField(journal, "frameLog") == null,
          "case2 frameLog must never open when closed before first write");
    } finally {
      restoreProp("jfzr.diagnostics.frames", prevDiag);
      restoreProp("jfzr.trace.frames", prevTrace);
      if (!logExistedBefore) {
        Files.deleteIfExists(logFile);
      }
      if (!logsDirExistedBefore) {
        deleteDirIfEmpty(Path.of("logs"));
      }
    }
  }

  private static void testContextCloseOrderAndIdempotency(Path workDir) throws Exception {
    Path dbPath = workDir.resolve("case3.db");
    ServerConfig config = testConfig(dbPath);
    GameContext context = openContext(config);
    try {
      Object journal = readField(context, "journal");
      Object features = readField(context, "features");
      Runnable origStopDaily = (Runnable) readField(features, "stopDaily");

      AtomicBoolean journalOpenDuringFeaturesClose = new AtomicBoolean(false);
      AtomicBoolean dbOpenDuringFeaturesClose = new AtomicBoolean(false);
      AtomicReference<Throwable> probeError = new AtomicReference<>();
      writeField(features, "stopDaily", (Runnable) () -> {
        try {
          journalOpenDuringFeaturesClose.set(!((Boolean) readField(journal, "closed")));
          dbOpenDuringFeaturesClose.set(!((Boolean) readField(context.database(), "closed")));
        } catch (Throwable failure) {
          probeError.set(failure);
        } finally {
          origStopDaily.run();
        }
      });

      context.close();
      check(probeError.get() == null, "case3 order probe failed: " + probeError.get());
      check(journalOpenDuringFeaturesClose.get(),
          "case3 features.close() must run before journal.close()");
      check(dbOpenDuringFeaturesClose.get(),
          "case3 features.close() must run before database.close()");
      check((Boolean) readField(journal, "closed"),
          "case3 journal must be closed after GameContext.close()");
      check((Boolean) readField(context.database(), "closed"),
          "case3 database must be closed after GameContext.close()");

      // Second close must be idempotent and safe.
      context.close();
      check((Boolean) readField(journal, "closed"), "case3 journal must remain closed on 2nd close");
      check((Boolean) readField(context.database(), "closed"),
          "case3 database must remain closed on 2nd close");
    } finally {
      context.close();
    }
  }

  private static void testContextCloseFaultIsolationClosesJournalAndDatabase(Path workDir)
      throws Exception {
    // Subcase A: RuntimeException in features.close() must not block journal.close() or database.close().
    verifyFaultIsolation(workDir.resolve("case4a.db"), () -> {
      throw new IllegalStateException("injected features.close RuntimeException");
    }, "case4a");

    // Subcase B: Error in features.close() must not block journal.close() or database.close().
    verifyFaultIsolation(workDir.resolve("case4b.db"), () -> {
      throw new AssertionError("injected features.close Error");
    }, "case4b");
  }

  private static void verifyFaultIsolation(Path dbPath, Runnable failingStep, String label)
      throws Exception {
    ServerConfig config = testConfig(dbPath);
    GameContext context = openContext(config);
    try {
      Object journal = readField(context, "journal");
      Object features = readField(context, "features");
      Runnable origStopDaily = (Runnable) readField(features, "stopDaily");
      AtomicBoolean injectedRan = new AtomicBoolean(false);
      writeField(features, "stopDaily", (Runnable) () -> {
        injectedRan.set(true);
        origStopDaily.run();
        failingStep.run();
      });

      context.close();
      check(injectedRan.get(), label + " failing step must have been invoked");
      check((Boolean) readField(journal, "closed"),
          label + " journal.close() must still execute after earlier step failure");
      check((Boolean) readField(context.database(), "closed"),
          label + " database.close() must still execute after earlier step failure");
    } finally {
      context.database().close();
    }
  }

  private static Object newJournal() throws Exception {
    Class<?> cls = Class.forName("org.jfzr.game.GameFrameJournal");
    Constructor<?> ctor = cls.getDeclaredConstructor();
    ctor.setAccessible(true);
    return ctor.newInstance();
  }

  private static Method journalAppendMethod(Object journal) throws Exception {
    Method method =
        journal.getClass().getDeclaredMethod("appendFrameHex", Session.class, int.class, byte[].class);
    method.setAccessible(true);
    return method;
  }

  private static Method journalCloseMethod(Object journal) throws Exception {
    Method method = journal.getClass().getDeclaredMethod("close");
    method.setAccessible(true);
    return method;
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

  private static ServerConfig testConfig(Path dbPath) throws Exception {
    Path resourceRoot = dbPath.getParent().resolve("test-resources");
    Path fontConfig =
        resourceRoot.resolve("Common").resolve("Database").resolve("FontConfig_zh-Hans.txt");
    if (!Files.exists(fontConfig)) {
      Files.createDirectories(fontConfig.getParent());
      Files.writeString(fontConfig, "tr \"TEST_LOCALE_KEY\" = \"测试\"\n", StandardCharsets.UTF_8);
    }
    Path formula =
        resourceRoot.resolve("Common").resolve("Script").resolve("Formula").resolve("ScoreFomula.lua");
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
        18001,
        18002,
        18003,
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

  private static void deleteDirIfEmpty(Path dir) {
    if (dir == null || !Files.isDirectory(dir)) {
      return;
    }
    try (var entries = Files.list(dir)) {
      if (entries.findAny().isEmpty()) {
        Files.deleteIfExists(dir);
      }
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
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
