// 【职责】按既定顺序导入副本战力、结算、NPC 生命和掉落，不改数值或授权。
// 【入口】整服启动复用一个本地连接；单项迁移入口仍然只执行自己的步骤。
// 【不变量】每项都独立提交，失败的本项回滚，之前已提交的步骤不撤销。
// 【复核】用部分失败、已有数据和完整资源冷/热启动核对边界。
package org.jfzr.data;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;

enum CombatCatalogStep {
  POWER("Import native combat power curve failed", StageCombatPowerMigration::restore),
  SETTLEMENT("Migrate stage settlement failed", StageSettlementMigration::populate),
  NPC_VITAL("Import NPC life definitions failed", NpcVitalMigration::importIfNeeded),
  MONSTER_LOOT("Migrate CN monster loot failed", MonsterLootMigration::importIfNeeded),
  LOOT_CATALOG("Import active CN loot catalogs failed", (connection, statement, root) ->
      MonsterLootCatalogMigration.importLootCatalog(connection, statement, root.resolve("Common/Database")));

  @FunctionalInterface
  private interface Import {
    void run(Connection connection, Statement statement, Path root) throws Exception;
  }

  private final String failureContext;
  private final Import importer;

  CombatCatalogStep(String failureContext, Import importer) {
    this.failureContext = failureContext;
    this.importer = importer;
  }

  static void applyAll(Database database, String resourceRoot) {
    run(database, resourceRoot, values());
  }

  void apply(Database database, String resourceRoot) {
    run(database, resourceRoot, this);
  }

  private static void run(Database database, String configured, CombatCatalogStep... steps) {
    Path root = configured == null || configured.isBlank()
        ? database.file().getParent().resolve("../../Resource") : Path.of(configured);
    Path source = root.toAbsolutePath().normalize();
    CombatCatalogStep current = steps[0];
    try (Connection connection = database.open()) {
      for (CombatCatalogStep step : steps) {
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
