package org.jfzr.data;

import java.sql.Connection;
import java.sql.Statement;

// 玩家配置按启动顺序导入。复用连接，但每个步骤各自提交；后续失败不撤销前一步。
enum PlayerSetupStep {
  WORLD("Login business schema migration failed",
      (db, connection, statement, root) -> LoginProtocolMigration.restoreWorld(connection)),
  INPUT("Input command business migration failed",
      (db, connection, statement, root) -> InputCommandMigration.restoreBindings(connection, statement, root)),
  SESSION("Migrate session business values failed",
      (db, connection, statement, root) -> SessionValuesMigration.restoreValues(
          connection, statement, SessionValuesMigration.resourceRoot(db, root))),
  DUNGEON_RETURN("Migrate dungeon return coordinates failed",
      (db, connection, statement, root) -> DungeonReturnMigration.restoreColumns(statement)),
  SETTINGS("Current China login configuration import failed",
      (db, connection, statement, root) -> LoginConfigurationMigration.restoreDefinitions(connection, statement, root)),
  ROLE("Role protocol migration failed",
      (db, connection, statement, root) -> RoleProtocolMigration.restoreRole(connection, statement, root));

  @FunctionalInterface
  private interface Restore {
    void run(Database database, Connection connection, Statement statement, String root) throws Exception;
  }

  private final String failureContext;
  private final Restore restore;

  PlayerSetupStep(String failureContext, Restore restore) {
    this.failureContext = failureContext;
    this.restore = restore;
  }

  static void applyAll(Database database, String root) {
    run(database, root, values());
  }

  void apply(Database database, String root) {
    run(database, root, this);
  }

  private static void run(Database database, String root, PlayerSetupStep... steps) {
    PlayerSetupStep current = steps[0];
    try (Connection connection = database.open()) {
      for (PlayerSetupStep step : steps) {
        current = step;
        try (Statement statement = connection.createStatement()) {
          MigrationTransaction.run(connection, () -> step.restore.run(database, connection, statement, root));
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException(current.failureContext, failure);
    }
  }
}
