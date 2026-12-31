// 【模块职责】在开放监听前准备数据库、资源与任务索引。
// 【上游入口与下游输出】Bootstrap 构造 GameContext 时调用，返回可用目录状态。
// 【线程模型与不变量】必要初始化完成才向现有上下文发布，不跨启动复用半成品。
// 【安全修改指南（供人类与轻量 AI 阅读）】用真实服务入口测准备时间并核对三监听就绪顺序。
package org.jfzr.game;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.function.Function;
import org.jfzr.combat.NativeLaunchBook;
import org.jfzr.combat.SkillBlessingBook;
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

  record CombatCatalog(SkillBlessingBook blessings, NativeLaunchBook launches) {}

  static CombatCatalog loadCombat(Database database, Path resources) {
    return new CombatCatalog(SkillBlessingBook.load(database, resources),
        NativeLaunchBook.load(database, resources));
  }

  static GameContext openGameData(ServerConfig config) {
    return openGameData(config, database -> new QuestRuntimeDao(database, true));
  }

  static GameContext openGameData(
      ServerConfig config, Function<Database, QuestRuntimeDao> questLoader) {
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
        initializeDatabase(database, config);
        // The quest index reads only committed migrated catalog rows. No session or listener exists yet.
        quests = CompletableFuture.supplyAsync(() -> questLoader.apply(database), reader);
        // Immutable combat books read only committed static catalogs. They do not depend on
        // session services or the stage view; overlap their loading with the remaining stages.
        Path resources = Path.of(config.effectiveResourceRoot());
        var combat = CompletableFuture.supplyAsync(() -> loadCombat(database, resources), reader);
        context = stages.thenApply(view -> new GameContext(config, database, view, combat::join));
        CompletableFuture.allOf(quests, combat, context).join();
        var ready = context.join();
        ready.usePreloadedQuests(quests.join());
        return ready;
      } catch (RuntimeException | Error failure) {
        rollbackOpenGameData(stages, quests, context, database, failure);
        throw failure;
      }
    }
  }

  private static void initializeDatabase(Database database, ServerConfig config) {
    long start = System.nanoTime();
    database.applySchema();
    long schema = System.nanoTime();
    org.jfzr.balance.SoloQuality.activate(database);
    EquipmentMigration.apply(database, config.resourceRoot());
    long equipment = System.nanoTime();
    GameplayMigration.apply(database, config.resourceRoot());
    long gameplay = System.nanoTime();
    FeatureSchema.apply(database, config.effectiveResourceRoot());
    long features = System.nanoTime();
    MonsterLootSync.purgeExpiredCharactersSafely(database);
    long done = System.nanoTime();
    log.info("[startup/sqlite] schema_ms={} equipment_ms={} gameplay_ms={} features_ms={} cleanup_ms={}",
        milliseconds(start, schema), milliseconds(schema, equipment), milliseconds(equipment, gameplay),
        milliseconds(gameplay, features), milliseconds(features, done));
  }

  private static long milliseconds(long start, long end) {
    return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(end - start);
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
