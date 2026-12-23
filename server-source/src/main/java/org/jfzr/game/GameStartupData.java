// Prepare database, stage resources and quest index before startup completes.
package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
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
  private final GameContext context;
  GameStartupData(GameContext context) { this.context = context; }

  static void registerQuestNpcs(Database inputDatabase) {
    try {
      LinkedHashSet members = new LinkedHashSet();

      try (Connection connection = inputDatabase.open();
          PreparedStatement findQuest =
              connection.prepareStatement(
                  "SELECT DISTINCT AcceptNpc FROM Quest WHERE AcceptNpc IS NOT NULL AND AcceptNpc"
                      + " <> '' UNION SELECT DISTINCT CompleteNpc FROM Quest WHERE CompleteNpc IS"
                      + " NOT NULL AND CompleteNpc <> ''");
          ResultSet rows = findQuest.executeQuery(); ) {
        while (rows.next()) {
          members.add(rows.getString(1));
        }
      }

      NpcClassifier.markQuestNpcs(members);
    } catch (SQLException | RuntimeException failure) {
      log.warn(
          "[ctx] \u6ce8\u5165\u4efb\u52a1 NPC \u540d\u5355\u5931\u8d25: {}", failure.getMessage());
    }
  }

  static GameContext openGameData(ServerConfig config) {
    // Static stage/NPC XML and a migrated SQLite file share no mutable data.
    // Both must finish before publishing the view, creating handlers, or listening.
    var thread = Thread.ofVirtual().name("jfzr-stage-catalog").factory();
    try (var reader = Executors.newThreadPerTaskExecutor(thread)) {
      var stages = CompletableFuture.supplyAsync(
          () -> WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot()), reader);
      var database = new Database(config.databasePath(), config.soloBalance());
      try {
        database.applySchema();
        org.jfzr.balance.SoloQuality.activate(database);
        EquipmentMigration.apply(database, config.resourceRoot());
        GameplayMigration.apply(database, config.resourceRoot());
        FeatureSchema.apply(database, config.effectiveResourceRoot());
        // The quest index reads only committed migrated catalog rows. No session or listener exists yet.
        var quests = CompletableFuture.supplyAsync(() -> new QuestRuntimeDao(database, true), reader);
        var context = stages.thenApply(view -> new GameContext(config, database, view));
        CompletableFuture.allOf(quests, context).join();
        var ready = context.join();
        ready.usePreloadedQuests(quests.join());
        return ready;
      } catch (RuntimeException | Error failure) {
        database.close();
        throw failure;
      }
    }
  }
}
