/* 【模块职责】建立宠物道具的库存映射。
 * 【上游入口与下游输出】GameplayMigration 执行 pet_inventory_defaults.sql，并检查期望映射存在且不冲突。
 * 【线程模型与不变量】种子和映射检查在一事务，冲突回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】合成库覆盖空库和冲突映射；不移动角色已有宠物。
 */

package org.jfzr.data;

import java.sql.Connection;

public final class PetInventoryMigration {
  private PetInventoryMigration() {}

  public static void apply(Database database) {
    InventoryStartupStep.PETS.apply(database);
  }

  static void populate(Database database, Connection connection) throws Exception {
    try (var statement = connection.createStatement()) {
      InventoryStartupStep.executeResource(
          statement, "/pet_inventory_defaults.sql", "Missing pet inventory mapping");
      try (var rows = statement.executeQuery(
          "SELECT COUNT(*) FROM inventory_tab_map WHERE code='PET_TAB' AND scope='PET'")) {
        if (!rows.next() || rows.getInt(1) != 1) {
          throw new IllegalStateException("Missing or conflicting pet inventory mapping");
        }
      }
      if (database.solo().enabled() && Boolean.getBoolean("jfzr.p14.nativePetDisassembly")) {
        statement.execute("""
            INSERT INTO inventory_tab_map(tab_value,scope,code,name_cn,evidence)
            SELECT 8,'PET','PET_MATERIAL_TAB','宠物材料','同版原生双向页签表'
            WHERE NOT EXISTS(SELECT 1 FROM inventory_tab_map
              WHERE tab_value=8 OR code='PET_MATERIAL_TAB')
            """);
      }
    }
  }
}
