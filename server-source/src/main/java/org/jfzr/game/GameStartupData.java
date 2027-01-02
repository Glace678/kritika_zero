// 【模块职责】在开放监听前准备数据库、资源与任务索引。
// 【上游入口与下游输出】Bootstrap 构造 GameContext 时调用，返回可用目录状态。
// 【线程模型与不变量】必要初始化完成才向现有上下文发布，不跨启动复用半成品。
// 【安全修改指南（供人类与轻量 AI 阅读）】用真实服务入口测准备时间并核对三监听就绪顺序。
package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.GameplayMigration;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.feature.FeatureSchema;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.WaveSpawner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class GameStartupData {
  private static final Logger log = LoggerFactory.getLogger(GameContext.class);
  private static final long FAILURE_SETTLE_TIMEOUT_MS = 2_000L;
  private GameStartupData() {}

  static void registerQuestNpcs(Database inputDatabase) {
    try {
      var members = new LinkedHashSet<String>();

      try (Connection connection = inputDatabase.open();
          PreparedStatement findQuest =
              connection.prepareStatement(
                  "SELECT AcceptNpc FROM Quest WHERE AcceptNpc IS NOT NULL AND AcceptNpc"
                      + " <> '' UNION SELECT CompleteNpc FROM Quest WHERE CompleteNpc IS"
                      + " NOT NULL AND CompleteNpc <> ''");
          ResultSet rows = findQuest.executeQuery()) {
        while (rows.next()) {
          members.add(rows.getString(1));
        }
      }

      NpcClassifier.markQuestNpcs(inputDatabase, members);
    } catch (SQLException | RuntimeException failure) {
      log.warn(
          "[ctx] \u6ce8\u5165\u4efb\u52a1 NPC \u540d\u5355\u5931\u8d25: {}", failure.getMessage());
    }
  }

  static GameContext openGameData(ServerConfig config) {
    return openGameData(config, database -> new QuestRuntimeDao(database, true));
  }

  static GameContext openGameData(
      ServerConfig config, Function<Database, QuestRuntimeDao> questLoader) {
    return openGameData(
        config, database -> prepareDatabase(database, config), questLoader, FAILURE_SETTLE_TIMEOUT_MS);
  }

  static GameContext openGameData(
      ServerConfig config,
      Consumer<Database> databasePreparer,
      Function<Database, QuestRuntimeDao> questLoader,
      long failureSettleTimeoutMs) {
    // Static stage/NPC XML and a migrated SQLite file share no mutable data.
    // Both must finish before publishing the view, creating handlers, or listening.
    var thread = Thread.ofVirtual().name("jfzr-stage-catalog").factory();
    try (var reader = Executors.newThreadPerTaskExecutor(thread)) {
      var stages = CompletableFuture.supplyAsync(
          () -> WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot()), reader);
      var database = new Database(config.databasePath(), config.soloBalance());
      CompletableFuture<QuestRuntimeDao> quests = null;
      CompletableFuture<GameContext> context = null;
      try {
        databasePreparer.accept(database);
        var firstFailure = new AtomicReference<Throwable>();
        // The quest index reads only committed migrated catalog rows. No session or listener exists yet.
        quests = CompletableFuture.supplyAsync(() -> questLoader.apply(database), reader)
            .whenComplete((ignored, error) -> recordFirstFailure(firstFailure, error));
        context = stages.thenApply(view -> new GameContext(config, database, view, false))
            .whenComplete((ignored, error) -> recordFirstFailure(firstFailure, error));
        return awaitStartupResults(quests, context, firstFailure, failureSettleTimeoutMs);
      } catch (RuntimeException | Error failure) {
        rollbackOpenGameData(stages, quests, context, database, failure);
        reader.shutdownNow();
        throw failure;
      }
    }
  }

  private static void prepareDatabase(Database database, ServerConfig config) {
    database.applySchema();
    org.jfzr.balance.SoloQuality.activate(database);
    EquipmentMigration.apply(database, config.resourceRoot());
    GameplayMigration.apply(database, config.resourceRoot());
    FeatureSchema.apply(database, config.effectiveResourceRoot());
    MonsterLootSync.purgeExpiredCharactersSafely(database);
  }

  private static GameContext awaitStartupResults(
      CompletableFuture<QuestRuntimeDao> quests,
      CompletableFuture<GameContext> context,
      AtomicReference<Throwable> firstFailure,
      long failureSettleTimeoutMs) {
    CompletableFuture.anyOf(quests, context).handle((ignored, error) -> null).join();
    awaitRemainingTask(quests, context, failureSettleTimeoutMs);
    Throwable contextError = extractFailure(context);
    Throwable questsError = extractFailure(quests);
    if (contextError != null || questsError != null) {
      throw combineFailures(firstFailure.get(), contextError, questsError);
    }
    var ready = context.join();
    ready.usePreloadedQuests(quests.join());
    return ready;
  }

  private static void awaitRemainingTask(
      CompletableFuture<QuestRuntimeDao> quests,
      CompletableFuture<GameContext> context,
      long failureSettleTimeoutMs) {
    boolean anyFailed = quests.isCompletedExceptionally() || context.isCompletedExceptionally();
    if (!quests.isDone()) {
      awaitFuture(quests, anyFailed, failureSettleTimeoutMs);
    }
    if (!context.isDone()) {
      boolean failedNow = anyFailed || quests.isCompletedExceptionally();
      awaitFuture(context, failedNow, failureSettleTimeoutMs);
    }
  }

  private static void awaitFuture(
      CompletableFuture<?> future, boolean bounded, long timeoutMs) {
    try {
      if (bounded) {
        future.get(Math.max(0L, timeoutMs), TimeUnit.MILLISECONDS);
      } else {
        future.get();
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | TimeoutException | RuntimeException settleFailure) {
      log.debug("[ctx] 等待并发启动任务收敛结束: {}", settleFailure.getMessage());
    }
  }

  private static void recordFirstFailure(AtomicReference<Throwable> firstFailure, Throwable error) {
    if (error != null) {
      firstFailure.compareAndSet(null, unwrapFailure(error));
    }
  }

  private static Throwable extractFailure(CompletableFuture<?> future) {
    if (!future.isDone() || !future.isCompletedExceptionally()) {
      return null;
    }
    try {
      future.join();
      return null;
    } catch (Throwable failure) {
      return unwrapFailure(failure);
    }
  }

  private static Throwable unwrapFailure(Throwable error) {
    Throwable current = error;
    while ((current instanceof CompletionException || current instanceof ExecutionException)
        && current.getCause() != null) {
      current = current.getCause();
    }
    return current;
  }

  private static RuntimeException combineFailures(
      Throwable firstFailure, Throwable contextError, Throwable questsError) {
    Throwable primary = selectPrimaryFailure(firstFailure, contextError, questsError);
    attachSecondary(primary, contextError);
    attachSecondary(primary, questsError);
    if (primary instanceof Error error) {
      throw error;
    }
    if (primary instanceof RuntimeException runtime) {
      return runtime;
    }
    return new CompletionException(primary);
  }

  private static Throwable selectPrimaryFailure(
      Throwable firstFailure, Throwable contextError, Throwable questsError) {
    if (firstFailure != null) {
      return firstFailure;
    }
    if (contextError != null) {
      return contextError;
    }
    return questsError;
  }

  private static void attachSecondary(Throwable primary, Throwable secondary) {
    if (secondary != null && secondary != primary) {
      primary.addSuppressed(secondary);
    }
  }

  private static void rollbackOpenGameData(
      CompletableFuture<WaveSpawner.View> stages,
      CompletableFuture<QuestRuntimeDao> quests,
      CompletableFuture<GameContext> context,
      Database database,
      Throwable failure) {
    if (quests != null && !quests.isDone()) {
      quests.cancel(true);
    }
    if (context != null && context.isDone() && !context.isCompletedExceptionally()) {
      try {
        context.join().close();
        return;
      } catch (RuntimeException | Error closeFailure) {
        failure.addSuppressed(closeFailure);
      }
    }
    if (context != null && !context.isDone()) {
      context.cancel(true);
    }
    if (!stages.isDone()) {
      stages.cancel(true);
    }
    try {
      database.close();
    } catch (RuntimeException | Error closeFailure) {
      failure.addSuppressed(closeFailure);
    }
  }
}
