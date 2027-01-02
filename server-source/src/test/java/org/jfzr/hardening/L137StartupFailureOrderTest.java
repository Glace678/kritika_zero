// 【模块职责】验证 GameStartupData 与 GameContext 共享数据库关闭所有权及并发失败根因保留契约。
// 【上游入口与下游输出】独立回归入口，覆盖 Probe 4 并发查询不被提前关库打断、双失败 suppressed 聚合与阻塞超时兜底。
// 【线程模型与不变量】所有测试在临时目录隔离运行，结束后恢复静态状态并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 GameStartupData 并发收敛或 GameContext 构造回滚后必须执行本回归并保持 0 退出码。

package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.feature.zenith.ZenithPillarHub;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.CreateReplyBuilder;

public final class L137StartupFailureOrderTest {
  private static int assertions;

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("jfzr-l137-startup-failure-order-");
    GameContext prevBound = (GameContext) readStaticField(CreateReplyBuilder.class, "context");
    CreateReplyBuilder.bind(null);
    try {
      testProbe4CorruptGuildPreservesRootCauseAndDoesNotInterruptQuests(workDir);
      testDualFailurePreservesFirstRootCauseAndAttachesSuppressed(workDir);
      testBlockedQuestLoaderRespectsSettleTimeoutAndCleansUp(workDir);
      System.out.println("PASS L137StartupFailureOrderTest (" + assertions + " assertions)");
    } finally {
      CreateReplyBuilder.bind(prevBound);
      deleteTree(workDir);
    }
  }

  private static void testProbe4CorruptGuildPreservesRootCauseAndDoesNotInterruptQuests(
      Path workDir) throws Exception {
    Path resourceRoot = prepareCorruptGuildResources(workDir.resolve("probe4-res"));
    Path dbPath = workDir.resolve("probe4.db");
    seedMinimalStaticTables(dbPath);
    ServerConfig config = testConfig(dbPath, resourceRoot);
    int baselineDailyThreads = countThreadsNamed("daily-timer");

    AtomicReference<Database> capturedDb = new AtomicReference<>();
    AtomicReference<Throwable> questError = new AtomicReference<>();
    AtomicBoolean questCompleted = new AtomicBoolean(false);
    AtomicBoolean dbClosedMidQuery = new AtomicBoolean(false);

    Function<Database, QuestRuntimeDao> slowReader = db -> {
      capturedDb.set(db);
      try (Connection conn = db.open();
          Statement stmt = conn.createStatement()) {
        try (ResultSet rs = stmt.executeQuery("SELECT 1")) {
          check(rs.next() && rs.getInt(1) == 1, "probe4: 首次 SQLite 查询必须成功");
        }
        Thread.sleep(250L);
        dbClosedMidQuery.set(isDatabaseClosedUnchecked(db));
        try (ResultSet rs = stmt.executeQuery("SELECT 1")) {
          check(rs.next() && rs.getInt(1) == 1, "probe4: GameContext 失败期间二次查询不得被关库打断");
        }
        QuestRuntimeDao dao = new QuestRuntimeDao(db, true);
        questCompleted.set(true);
        return dao;
      } catch (Throwable failure) {
        questError.set(failure);
        throw new IllegalStateException("quest query interrupted", failure);
      }
    };

    Throwable thrown = invokeOpenGameDataExpectFailure(config, slowReader, null);
    check(thrown != null, "probe4: 损坏 GuildInfo.xml 必须抛出启动异常");
    check(hasMessageInChain(thrown, "Load avatar and guild rules"),
        "probe4: 必须保留真实根因 Load avatar and guild rules，实际为: " + describeThrowable(thrown));
    check(!dbClosedMidQuery.get(), "probe4: quests 查询期间共享 Database 不得被提前关闭");
    check(questError.get() == null,
        "probe4: quests 查询不得因提前关库抛出异常，实际为: " + describeThrowable(questError.get()));
    check(questCompleted.get(), "probe4: quests 应在关库前自然完成");
    check(capturedDb.get() != null && isDatabaseClosed(capturedDb.get()),
        "probe4: 并发任务收敛后共享 Database 必须已统一关闭");
    check(waitForThreadCount("daily-timer", baselineDailyThreads, 3000L),
        "probe4: 失败回滚后 daily-timer 线程数净增必须为 0");
    check(ZenithPillarHub.activeStatusRows().isEmpty(),
        "probe4: 失败回滚后 ZenithPillarHub 必须已摘除");
    verifyDatabaseReopenable(dbPath, "probe4");
  }

  private static void testDualFailurePreservesFirstRootCauseAndAttachesSuppressed(Path workDir)
      throws Exception {
    Path resourceRoot = prepareCorruptGuildResources(workDir.resolve("dual-fail-res"));
    Path dbPath = workDir.resolve("dual-fail.db");
    seedMinimalStaticTables(dbPath);
    ServerConfig config = testConfig(dbPath, resourceRoot);
    int baselineDailyThreads = countThreadsNamed("daily-timer");
    AtomicReference<Database> capturedDb = new AtomicReference<>();

    Function<Database, QuestRuntimeDao> delayedFailingQuests = db -> {
      capturedDb.set(db);
      try {
        Thread.sleep(250L);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
      try (Connection conn = db.open();
          Statement stmt = conn.createStatement();
          ResultSet rs = stmt.executeQuery("SELECT 1")) {
        check(rs.next() && rs.getInt(1) == 1, "dual-fail: 次生失败前共享 Database 仍应可读");
      } catch (Exception sqlFailure) {
        throw new IllegalStateException("unexpected premature db close", sqlFailure);
      }
      throw new IllegalStateException("injected secondary quest failure");
    };

    Throwable thrown = invokeOpenGameDataExpectFailure(config, delayedFailingQuests, null);
    check(thrown != null, "dual-fail: 双失败必须抛出异常");
    check(hasMessageInChain(thrown, "Load avatar and guild rules"),
        "dual-fail: 主异常必须保留先发生的根因 Load avatar and guild rules，实际为: "
            + describeThrowable(thrown));
    check(hasSuppressedMessage(thrown, "injected secondary quest failure"),
        "dual-fail: 后发生的次生异常必须通过 addSuppressed 附加，实际 suppressed="
            + thrown.getSuppressed().length);
    check(capturedDb.get() != null && isDatabaseClosed(capturedDb.get()),
        "dual-fail: 回滚后共享 Database 必须已关闭");
    check(waitForThreadCount("daily-timer", baselineDailyThreads, 3000L),
        "dual-fail: 回滚后 daily-timer 线程数净增必须为 0");
    check(ZenithPillarHub.activeStatusRows().isEmpty(),
        "dual-fail: 回滚后 ZenithPillarHub 必须已摘除");
  }

  private static void testBlockedQuestLoaderRespectsSettleTimeoutAndCleansUp(Path workDir)
      throws Exception {
    Path resourceRoot = prepareCorruptGuildResources(workDir.resolve("blocked-res"));
    Path dbPath = workDir.resolve("blocked.db");
    seedMinimalStaticTables(dbPath);
    ServerConfig config = testConfig(dbPath, resourceRoot);
    int baselineDailyThreads = countThreadsNamed("daily-timer");
    AtomicReference<Database> capturedDb = new AtomicReference<>();
    CountDownLatch neverReleased = new CountDownLatch(1);
    AtomicBoolean loaderInterrupted = new AtomicBoolean(false);

    Function<Database, QuestRuntimeDao> blockedQuests = db -> {
      capturedDb.set(db);
      try {
        neverReleased.await();
      } catch (InterruptedException interrupted) {
        loaderInterrupted.set(true);
        Thread.currentThread().interrupt();
      }
      throw new IllegalStateException("blocked quest cancelled");
    };

    long startMs = System.currentTimeMillis();
    Throwable thrown = invokeOpenGameDataExpectFailure(config, blockedQuests, 200L);
    long elapsedMs = System.currentTimeMillis() - startMs;

    check(thrown != null, "blocked: 损坏配置必须抛出异常");
    check(hasMessageInChain(thrown, "Load avatar and guild rules"),
        "blocked: 必须保留根因 Load avatar and guild rules，实际为: " + describeThrowable(thrown));
    check(elapsedMs < 3000L, "blocked: 阻塞 quests 超过等待上限后必须及时返回，实际耗时=" + elapsedMs + "ms");
    check(loaderInterrupted.get(), "blocked: 回滚后应中断仍阻塞的 quests 虚拟线程");
    check(capturedDb.get() != null && isDatabaseClosed(capturedDb.get()),
        "blocked: 超时回滚后共享 Database 必须已关闭");
    check(waitForThreadCount("daily-timer", baselineDailyThreads, 3000L),
        "blocked: 超时回滚后 daily-timer 线程数净增必须为 0");
    check(ZenithPillarHub.activeStatusRows().isEmpty(),
        "blocked: 超时回滚后 ZenithPillarHub 必须已摘除");
  }

  private static Throwable invokeOpenGameDataExpectFailure(
      ServerConfig config,
      Function<Database, QuestRuntimeDao> questLoader,
      Long settleTimeoutMs) throws Exception {
    Class<?> startupDataClass = Class.forName("org.jfzr.game.GameStartupData");
    Consumer<Database> preparer = Database::applySchema;
    long timeout = settleTimeoutMs != null ? settleTimeoutMs.longValue() : 2_000L;
    try {
      Method method = startupDataClass.getDeclaredMethod(
          "openGameData", ServerConfig.class, Consumer.class, Function.class, long.class);
      method.setAccessible(true);
      method.invoke(null, config, preparer, questLoader, timeout);
      return null;
    } catch (InvocationTargetException wrapped) {
      return wrapped.getCause();
    }
  }

  private static Path prepareCorruptGuildResources(Path targetRoot) throws Exception {
    Path repoMinimal = resolveResourceMinimal();
    copyTree(repoMinimal, targetRoot);

    Path fontConfig =
        targetRoot.resolve("Common").resolve("Database").resolve("FontConfig_zh-Hans.txt");
    Files.createDirectories(fontConfig.getParent());
    if (!Files.exists(fontConfig)) {
      Files.writeString(fontConfig, "tr \"TEST_LOCALE_KEY\" = \"测试\"\n", StandardCharsets.UTF_8);
    }

    Path guildXml = targetRoot.resolve("Common").resolve("Database").resolve("GuildInfo.xml");
    Files.writeString(guildXml, "<corrupt", StandardCharsets.UTF_8);
    return targetRoot;
  }

  private static Path resolveResourceMinimal() {
    Path direct = Path.of("resource-minimal").toAbsolutePath().normalize();
    if (Files.isDirectory(direct)) {
      return direct;
    }
    Path parent = Path.of("../resource-minimal").toAbsolutePath().normalize();
    if (Files.isDirectory(parent)) {
      return parent;
    }
    throw new AssertionError("找不到 resource-minimal 目录: " + direct);
  }

  private static void copyTree(Path source, Path target) throws Exception {
    try (var stream = Files.walk(source)) {
      stream.forEach(srcPath -> {
        try {
          Path dstPath = target.resolve(source.relativize(srcPath));
          if (Files.isDirectory(srcPath)) {
            Files.createDirectories(dstPath);
          } else {
            Files.createDirectories(dstPath.getParent());
            Files.copy(srcPath, dstPath);
          }
        } catch (Exception copyFailure) {
          throw new IllegalStateException("复制资源失败: " + srcPath, copyFailure);
        }
      });
    }
  }

  private static void seedMinimalStaticTables(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
        Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT,"
              + " AcceptNpc TEXT, CompleteNpc TEXT, src_file TEXT)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS locale_text(key TEXT PRIMARY KEY, zh TEXT)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS CashOptionTable(row_id INTEGER PRIMARY KEY,"
              + " Id TEXT, CashOptionId TEXT, Item_row_id INTEGER)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,"
              + " Id TEXT, Name_cn TEXT, Grade TEXT, EquipInfo_EquipPart TEXT, src_file TEXT)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS ItemPackageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
    }
  }

  private static void verifyDatabaseReopenable(Path dbPath, String label) throws Exception {
    try (Database reopen = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
        Connection conn = reopen.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT 1")) {
      check(rs.next() && rs.getInt(1) == 1, label + ": 回滚后 SQLite 必须可正常重开查询");
    }
  }

  private static boolean hasMessageInChain(Throwable failure, String expectedSubstring) {
    Throwable current = failure;
    while (current != null) {
      if (current.getMessage() != null && current.getMessage().contains(expectedSubstring)) {
        return true;
      }
      current = current.getCause();
    }
    return false;
  }

  private static boolean hasSuppressedMessage(Throwable failure, String expectedSubstring) {
    for (Throwable suppressed : failure.getSuppressed()) {
      if (hasMessageInChain(suppressed, expectedSubstring)) {
        return true;
      }
    }
    return false;
  }

  private static String describeThrowable(Throwable failure) {
    if (failure == null) {
      return "null";
    }
    StringBuilder out = new StringBuilder();
    Throwable current = failure;
    while (current != null) {
      if (out.length() > 0) {
        out.append(" <- ");
      }
      out.append(current.getClass().getName()).append(": ").append(current.getMessage());
      current = current.getCause();
    }
    return out.toString();
  }

  private static ServerConfig testConfig(Path dbPath, Path resourceRoot) {
    return new ServerConfig(
        "127.0.0.1",
        18011,
        18012,
        18013,
        dbPath.toAbsolutePath().toString(),
        resourceRoot.toAbsolutePath().toString(),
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

  private static int countThreadsNamed(String name) {
    int count = 0;
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (thread.isAlive() && name.equals(thread.getName())) {
        count++;
      }
    }
    return count;
  }

  private static boolean waitForThreadCount(String name, int expected, long timeoutMs)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
      if (countThreadsNamed(name) == expected) {
        return true;
      }
      Thread.sleep(25L);
    }
    return countThreadsNamed(name) == expected;
  }

  private static boolean isDatabaseClosed(Database db) throws Exception {
    return (Boolean) readField(db, "closed");
  }

  private static boolean isDatabaseClosedUnchecked(Database db) {
    try {
      return isDatabaseClosed(db);
    } catch (Exception failure) {
      throw new AssertionError("无法读取 Database.closed 字段", failure);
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
        } catch (Exception cleanupFailure) {
          System.err.println("cleanup skip " + path + ": " + cleanupFailure.getMessage());
        }
      });
    } catch (Exception cleanupFailure) {
      System.err.println("cleanup walk skip " + root + ": " + cleanupFailure.getMessage());
    }
  }
}
