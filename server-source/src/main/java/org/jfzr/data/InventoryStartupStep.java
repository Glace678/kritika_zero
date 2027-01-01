/* 【职责】统一五项技能与物品迁移的提交和回滚；逐项提交；整服启动只开一次连接。
 * 【上下游】既有 GameplayMigration 顺序和各公开 apply 入口不变，均执行原来的业务更新。
 * 【不变量】任一步失败只回滚本步，前面已提交的结果不撤销，后面的步骤不启动。
 * 【修改指南】新增或调序要核验空库、二次启动、管理员值及中途失败的数据库内容。
 */
package org.jfzr.data;

import org.jfzr.data.dao.TransactionRollback;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

enum InventoryStartupStep {
  SKILLS("Migrate automatic skill growth failed",
      (db, connection) -> SkillGrowthMigration.populate(connection)),
  SHOP("Direct-purchase business migration failed",
      (db, connection) -> DirectPurchaseMigration.populate(connection)),
  CAPACITY("Migrate inventory capacity failed",
      (db, connection) -> InventoryCapacityMigration.populate(connection)),
  PETS("Migrate pet inventory mapping failed", PetInventoryMigration::populate),
  EQUIPMENT("Equipment slot migration failed",
      (db, connection) -> EquipmentActionMigration.populate(connection));

  @FunctionalInterface
  private interface Populate {
    void run(Database database, Connection connection) throws Exception;
  }

  private final String context;
  private final Populate populate;

  InventoryStartupStep(String context, Populate populate) {
    this.context = context;
    this.populate = populate;
  }

  /** 同一启动线程依次迁移；每项仍在自己的事务内提交或回滚。 */
  static void applyAll(Database database) {
    InventoryStartupStep current = SKILLS;
    try (Connection connection = database.open()) {
      for (InventoryStartupStep step : values()) {
        current = step;
        step.commit(database, connection);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException(current.context, failure);
    }
  }

  void apply(Database database) {
    try (Connection connection = database.open()) {
      commit(database, connection);
    } catch (SQLException failure) {
      throw new IllegalStateException(context, failure);
    }
  }

  private void commit(Database database, Connection connection) {
    try {
      connection.setAutoCommit(false);
      populate.run(database, connection);
      connection.commit();
    } catch (Exception failure) {
      TransactionRollback.connection(connection, failure);
      throw new IllegalStateException(context, failure);
    }
  }

  static void executeResource(Statement statement, String path, String missing) throws Exception {
    try (var source = InventoryStartupStep.class.getResourceAsStream(path)) {
      if (source == null) {
        throw new IllegalStateException(missing);
      }
      String sql = new String(source.readAllBytes(), StandardCharsets.UTF_8);
      for (String text : Database.splitStatements(sql)) {
        statement.execute(text);
      }
    }
  }
}
