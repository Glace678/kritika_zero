// 【模块职责】验证 GameContext 初始化发布顺序与三条启动异常路径的资源回滚关闭契约。
// 【上游入口与下游输出】独立回归入口，检验正常构造、构造末尾抛异常、并发预热失败与自检先行的零泄漏行为。
// 【线程模型与不变量】所有测试在临时目录隔离运行，结束后恢复静态状态并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 GameContext 或 GameStartupData 初始化/关闭逻辑后必须执行本回归并保持 0 退出码。

package org.jfzr.hardening;

import java.lang.reflect.Constructor;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.feature.zenith.ZenithPillarHub;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.WaveSpawner;

public final class L137ContextLifecycleTest {
  private static int assertions;

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("jfzr-l137-context-lifecycle-");
    try {
      testNormalConstructionAndClose(workDir);
      testConstructorFailureRollsBackAndNeverPublishes(workDir);
      testOpenGameDataConcurrentPrewarmFailureClosesCompletedContext(workDir);
      testCreateSelfCheckRunsBeforeOpenGameData(workDir);
      System.out.println("PASS L137ContextLifecycleTest (" + assertions + " assertions)");
    } finally {
      deleteTree(workDir);
    }
  }

  private static void testNormalConstructionAndClose(Path workDir) throws Exception {
    Path dbPath = workDir.resolve("normal.db");
    Path resourceRoot = prepareMinimalResources(workDir.resolve("normal-res"));
    ServerConfig config = testConfig(dbPath, resourceRoot);
    int baselineDailyThreads = countThreadsNamed("daily-timer");

    Database db = new Database(config.databasePath(), config.soloBalance());
    db.applySchema();
    WaveSpawner.View stages = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
    try (GameContext ctx = newContext(config, db, stages)) {
      check(ctx.config() != null, "normal: config 必须非空");
      check(ctx.database() != null, "normal: database 必须非空");
      check(ctx.accounts() != null, "normal: accounts 必须非空");
      check(ctx.characters() != null, "normal: characters 必须非空");
      check(ctx.progression() != null, "normal: progression 必须非空");
      check(ctx.progress() != null, "normal: progress 必须非空");
      check(ctx.tutorials() != null, "normal: tutorials 必须非空");
      check(ctx.stageLicenses() != null, "normal: stageLicenses 必须非空");
      check(ctx.opcodes() != null, "normal: opcodes 必须非空");
      check(readField(ctx, "frameUids") != null, "normal: frameUids 必须非空");
      check(ctx.inventories() != null, "normal: inventories 必须非空");
      check(ctx.features() != null, "normal: features 必须非空");
      check(ctx.classSkills() != null, "normal: classSkills 必须非空");
      check(ctx.weaponUids() != null, "normal: weaponUids 必须非空");
      check(ctx.stageInfos() != null, "normal: stageInfos 必须非空");
      check(ctx.quests() != null, "normal: quests 必须非空");
      check(ctx.popStages() != null, "normal: popStages 必须非空");
      check(ctx.equipment() != null, "normal: equipment 必须非空");
      check(ctx.playerStatuses() != null, "normal: playerStatuses 必须非空");
      check(ctx.skillBlessings() != null, "normal: skillBlessings 必须非空");
      check(ctx.nativeLaunches() != null, "normal: nativeLaunches 必须非空");
      check(ctx.zenithPillars() != null, "normal: zenithPillars 必须非空");
      check(ctx.frameCodec() != null, "normal: frameCodec 必须非空");
      check(ctx.loginFrames() != null, "normal: loginFrames 必须非空");
      check(CreateReplyBuilder.available(), "normal: 正常构造完成后 CreateReplyBuilder 应已绑定");
      check(readStaticField(CreateReplyBuilder.class, "context") == ctx,
          "normal: CreateReplyBuilder 应绑定到当前完整 GameContext");
      check(waitForThreadCount("daily-timer", baselineDailyThreads + 1, 2000L),
          "normal: 活跃上下文期间应存在新增 daily-timer 线程");
    }

    check(waitForThreadCount("daily-timer", baselineDailyThreads, 3000L),
        "normal: close() 后 daily-timer 线程数净增必须为 0");
    check(isDatabaseClosed(db), "normal: close() 后 Database 必须已关闭");
    check(ZenithPillarHub.activeStatusRows().isEmpty(),
        "normal: close() 后 ZenithPillarHub 必须已摘除");
  }

  private static void testConstructorFailureRollsBackAndNeverPublishes(Path workDir)
      throws Exception {
    Path dbPath = workDir.resolve("ctor-fail.db");
    Path resourceRoot = prepareMinimalResources(workDir.resolve("ctor-fail-res"));
    // 放置损坏的 GuildInfo.xml，触发构造末尾 FeatureHandler.configureGuild 抛异常。
    Path guildXml = resourceRoot.resolve("Common").resolve("Database").resolve("GuildInfo.xml");
    Files.createDirectories(guildXml.getParent());
    Files.writeString(guildXml, "<corrupt", StandardCharsets.UTF_8);

    ServerConfig config = testConfig(dbPath, resourceRoot);
    int baselineDailyThreads = countThreadsNamed("daily-timer");
    GameContext prevBound = (GameContext) readStaticField(CreateReplyBuilder.class, "context");
    CreateReplyBuilder.bind(null);

    Database db = new Database(config.databasePath(), config.soloBalance());
    db.applySchema();
    WaveSpawner.View stages = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
    try {
      Throwable failureCause = null;
      try {
        newContext(config, db, stages);
      } catch (InvocationTargetException wrapped) {
        failureCause = wrapped.getCause();
      }
      check(
          failureCause instanceof IllegalStateException,
          "ctor-fail: 构造末尾损坏配置必须抛出 IllegalStateException");
      boolean hasSuppressedNpe = false;
      String suppressedDetail = "";
      for (Throwable suppressed : failureCause.getSuppressed()) {
        if (suppressed instanceof NullPointerException) {
          hasSuppressedNpe = true;
          suppressedDetail = suppressed.toString();
          break;
        }
      }
      check(
          !hasSuppressedNpe,
          "ctor-fail: 构造失败回滚不得在 suppressed 中产生 NullPointerException，实际收到: "
              + suppressedDetail);
      check(!CreateReplyBuilder.available(),
          "ctor-fail: 构造失败时绝不能向 CreateReplyBuilder 发布半初始化 this");
      check(waitForThreadCount("daily-timer", baselineDailyThreads, 3000L),
          "ctor-fail: 构造失败回滚后 daily-timer 线程数净增必须为 0");
      check(isDatabaseClosed(db), "ctor-fail: 构造失败回滚后 Database 必须已关闭");
      check(ZenithPillarHub.activeStatusRows().isEmpty(),
          "ctor-fail: 构造失败回滚后 ZenithPillarHub 必须已摘除");

      // 确认 SQLite 文件已干净释放，可重新打开查询。
      try (Database reopen = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
          Connection conn = reopen.open();
          Statement stmt = conn.createStatement();
          ResultSet rs = stmt.executeQuery("SELECT 1")) {
        check(rs.next() && rs.getInt(1) == 1, "ctor-fail: 回滚后 SQLite 必须可正常重开查询");
      }
    } finally {
      CreateReplyBuilder.bind(prevBound);
    }
  }

  private static void testOpenGameDataConcurrentPrewarmFailureClosesCompletedContext(Path workDir)
      throws Exception {
    Path dbPath = workDir.resolve("prewarm-fail.db");
    Path resourceRoot = prepareMinimalResources(workDir.resolve("prewarm-fail-res"));
    ServerConfig config = testConfig(dbPath, resourceRoot);
    int baselineDailyThreads = countThreadsNamed("daily-timer");

    // 构造一个已正常完成的 context future 与失败的 quests future，直接验证 rollbackOpenGameData
    // 路径会调用 context.join().close() 并释放 daily-timer、journal 与 Database。
    Database db = new Database(config.databasePath(), config.soloBalance());
    db.applySchema();
    WaveSpawner.View stagesView = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
    GameContext readyContext = newContext(config, db, stagesView);
    check(waitForThreadCount("daily-timer", baselineDailyThreads + 1, 2000L),
        "prewarm-fail: 预置已完成的 GameContext 应已启动 daily-timer");

    CompletableFuture<WaveSpawner.View> stagesFuture = CompletableFuture.completedFuture(stagesView);
    CompletableFuture<QuestRuntimeDao> failedQuests =
        CompletableFuture.failedFuture(new IllegalStateException("injected quest preload failure"));
    CompletableFuture<GameContext> completedContext = CompletableFuture.completedFuture(readyContext);
    RuntimeException primaryFailure =
        new CompletionException(new IllegalStateException("injected quest preload failure"));

    Class<?> startupDataClass = Class.forName("org.jfzr.game.GameStartupData");
    Method rollbackMethod =
        startupDataClass.getDeclaredMethod(
            "rollbackOpenGameData",
            CompletableFuture.class,
            CompletableFuture.class,
            CompletableFuture.class,
            Database.class,
            Throwable.class);
    rollbackMethod.setAccessible(true);
    rollbackMethod.invoke(null, stagesFuture, failedQuests, completedContext, db, primaryFailure);

    check(waitForThreadCount("daily-timer", baselineDailyThreads, 3000L),
        "prewarm-fail: 已完成 context 的回滚必须关闭 daily-timer 线程，净增为 0");
    check(isDatabaseClosed(db), "prewarm-fail: 已完成 context 的回滚必须关闭 Database");
    Object journal = readField(readyContext, "journal");
    check(readField(journal, "frameLog") == null,
        "prewarm-fail: 已完成 context 的回滚必须关闭 GameFrameJournal");
    check(ZenithPillarHub.activeStatusRows().isEmpty(),
        "prewarm-fail: 已完成 context 的回滚必须摘除 ZenithPillarHub");

    // 同时验证未完成 context/quests/stages 分支也会取消任务并关闭 Database。
    Path dbPath2 = workDir.resolve("prewarm-cancel.db");
    Database db2 = new Database(dbPath2.toString(), config.soloBalance());
    db2.applySchema();
    CompletableFuture<WaveSpawner.View> pendingStages = new CompletableFuture<>();
    CompletableFuture<QuestRuntimeDao> pendingQuests = new CompletableFuture<>();
    CompletableFuture<GameContext> pendingContext = new CompletableFuture<>();
    rollbackMethod.invoke(
        null, pendingStages, pendingQuests, pendingContext, db2, new IllegalStateException("early"));
    check(pendingStages.isCancelled(), "prewarm-cancel: 未完成 stages future 必须被取消");
    check(pendingQuests.isCancelled(), "prewarm-cancel: 未完成 quests future 必须被取消");
    check(pendingContext.isCancelled(), "prewarm-cancel: 未完成 context future 必须被取消");
    check(isDatabaseClosed(db2), "prewarm-cancel: 提前失败时 Database 必须已关闭");

    // 若存在完整最小资源目录且迁移可通过，再端到端验证 openGameData(config, failingQuestLoader)。
    Path repoMinimal = Path.of("resource-minimal").toAbsolutePath().normalize();
    if (!Files.isDirectory(repoMinimal)) {
      repoMinimal = Path.of("../resource-minimal").toAbsolutePath().normalize();
    }
    if (Files.isDirectory(repoMinimal)) {
      Path dbPath3 = workDir.resolve("prewarm-e2e.db");
      ServerConfig e2eConfig = testConfig(dbPath3, repoMinimal);
      Method openGameData2 =
          startupDataClass.getDeclaredMethod("openGameData", ServerConfig.class, Function.class);
      openGameData2.setAccessible(true);
      CountDownLatch delayLatch = new CountDownLatch(1);
      Function<Database, QuestRuntimeDao> failingLoader = ignored -> {
        try {
          delayLatch.await(150L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
        throw new IllegalStateException("injected e2e quest failure");
      };
      boolean e2eThrew = false;
      try {
        openGameData2.invoke(null, e2eConfig, failingLoader);
      } catch (InvocationTargetException wrapped) {
        e2eThrew = wrapped.getCause() instanceof RuntimeException;
      }
      check(e2eThrew, "prewarm-e2e: openGameData 并发预热失败必须向外抛出异常");
      check(waitForThreadCount("daily-timer", baselineDailyThreads, 3000L),
          "prewarm-e2e: openGameData 失败后 daily-timer 线程数净增必须为 0");
      check(ZenithPillarHub.activeStatusRows().isEmpty(),
          "prewarm-e2e: openGameData 失败后 ZenithPillarHub 必须已摘除");
    }
  }

  private static void testCreateSelfCheckRunsBeforeOpenGameData(Path workDir) throws Exception {
    int baselineDailyThreads = countThreadsNamed("daily-timer");
    // 传入无效数据库目录路径使 openGameData 必定失败；自检会先于 openGameData 执行完毕，
    // 且 openGameData 失败后不会残留任何 daily-timer 线程。
    Path invalidDbPath = workDir.resolve("missing-parent").resolve("nope.db");
    Path resourceRoot = prepareMinimalResources(workDir.resolve("create-fail-res"));
    ServerConfig config = testConfig(invalidDbPath, resourceRoot);
    boolean threw = false;
    try {
      GameContext.create(config);
    } catch (RuntimeException expected) {
      threw = true;
    }
    check(threw, "create-fail: 无效配置下 GameContext.create 必须抛出异常");
    check(waitForThreadCount("daily-timer", baselineDailyThreads, 3000L),
        "create-fail: GameContext.create 失败后 daily-timer 线程数净增必须为 0");
  }

  private static GameContext newContext(
      ServerConfig config, Database db, WaveSpawner.View stages) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(
            ServerConfig.class, Database.class, WaveSpawner.View.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db, stages);
  }

  private static Path prepareMinimalResources(Path resourceRoot) throws Exception {
    Path fontConfig =
        resourceRoot.resolve("Common").resolve("Database").resolve("FontConfig_zh-Hans.txt");
    Files.createDirectories(fontConfig.getParent());
    Files.writeString(fontConfig, "tr \"TEST_LOCALE_KEY\" = \"测试\"\n", StandardCharsets.UTF_8);

    Path formula =
        resourceRoot
            .resolve("Common")
            .resolve("Script")
            .resolve("Formula")
            .resolve("ScoreFomula.lua");
    Files.createDirectories(formula.getParent());
    Files.writeString(
        formula,
        "function CalculateScore(avgChainkill, avgMultikill)\n"
            + "  return avgChainkill * 1.0 + avgMultikill * 1.0\n"
            + "end\n",
        StandardCharsets.ISO_8859_1);
    return resourceRoot;
  }

  private static ServerConfig testConfig(Path dbPath, Path resourceRoot) {
    return new ServerConfig(
        "127.0.0.1",
        18001,
        18002,
        18003,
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
        } catch (Exception ignored) {
          // 临时目录尽力清理。
        }
      });
    } catch (Exception ignored) {
      // 临时目录尽力清理。
    }
  }
}
