// 【职责】按游戏启动顺序导入战斗、成长及角色默认数据；同一批复用连接，每步单独提交。
// 【入口】整服启动复用一个本地连接；单项迁移入口仍然只执行自己的步骤。
// 【不变量】每项都独立提交，失败的本项回滚，之前已提交的步骤不撤销。
// 【复核】用部分失败、已有数据和完整资源冷/热启动核对边界。
package org.jfzr.data;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;

enum GameCatalogStep {
  POWER("Import native combat power curve failed", StageCombatPowerMigration::restore),
  SETTLEMENT("Migrate stage settlement failed", StageSettlementMigration::populate),
  NPC_VITAL("Import NPC life definitions failed", NpcVitalMigration::importIfNeeded),
  MONSTER_LOOT("Migrate CN monster loot failed", MonsterLootMigration::importIfNeeded),
  LOOT_CATALOG("Import active CN loot catalogs failed", (connection, statement, root) ->
      MonsterLootCatalogMigration.importLootCatalog(connection, statement, root.resolve("Common/Database"))),
  CLASS_ACTOR("Import class-specific actor defaults failed", (connection, statement, root) ->
      ClassActorStatusMigration.restore(connection, root.resolve("Common/Database"))),
  MONSTER_EXP("Import monster experience rules failed", MonsterExperienceMigration::restoreTables),
  SKILL_ACTION("Migrate skill actions failed", (connection, statement, root) ->
      SkillActionsMigration.restore(connection)),
  ROLE_DEFAULTS("Login lifecycle migration failed", (connection, statement, root) ->
      LoginLifecycleMigration.restore(connection, statement)),
  GUILD("Guild migration failed", GuildMigration::restore),
  LAUNCHER("Launcher migration failed", (connection, statement, root) ->
      LauncherMigration.restore(connection, statement));

  @FunctionalInterface
  private interface Import {
    void run(Connection connection, Statement statement, Path root) throws Exception;
  }

  private final String failureContext;
  private final Import importer;

  GameCatalogStep(String failureContext, Import importer) {
    this.failureContext = failureContext;
    this.importer = importer;
  }

  static void combat(Database database, String resourceRoot) {
    run(database, resourceRoot, POWER, SETTLEMENT, NPC_VITAL, MONSTER_LOOT, LOOT_CATALOG);
  }

  static void characterGrowth(Database database, String resourceRoot) {
    run(database, resourceRoot, CLASS_ACTOR, MONSTER_EXP);
  }

  static void playerDefaults(Database database, String resourceRoot) {
    run(database, resourceRoot, SKILL_ACTION, ROLE_DEFAULTS, GUILD, LAUNCHER);
  }

  void apply(Database database, String resourceRoot) {
    run(database, resourceRoot, this);
  }

  private static void run(Database database, String configured, GameCatalogStep... steps) {
    Path root = configured == null || configured.isBlank()
        ? database.file().getParent().resolve("../../Resource") : Path.of(configured);
    Path source = root.toAbsolutePath().normalize();
    GameCatalogStep current = steps[0];
    try (Connection connection = database.open()) {
      for (GameCatalogStep step : steps) {
        current = step;
        try (Statement statement = connection.createStatement()) {
          MigrationTransaction.run(connection, () -> step.importer.run(connection, statement, source));
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException(current.failureContext, failure);
    }
  }
}
