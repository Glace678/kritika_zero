/*
 * 【模块职责】设置登录所需的库存组和 VIP 场景步骤。
 * 【上游入口与下游输出】GameplayMigration 向 role_protocol_inventory_group 和 vip_scene_step_enum 种入规则。
 * 【线程模型与不变量】单连接事务，INSERT OR IGNORE 保留已存在的键。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用空库与已导入库对照，不由当前包裹数量推组号。
 */
package org.jfzr.data;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;

public final class LoginLifecycleMigration {
  private LoginLifecycleMigration() {}

  public static void apply(Database database) {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement(); ) {
      connection.setAutoCommit(false);
      statement.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_inventory_group(tab_index INTEGER PRIMARY"
              + " KEY,slot_count INTEGER NOT NULL CHECK(slot_count>0),source TEXT NOT NULL)");

      try (PreparedStatement insertRoleProtocolInventoryGroup =
          connection.prepareStatement(
              "INSERT OR IGNORE INTO role_protocol_inventory_group VALUES(?,?,?)")) {
        int[] index = new int[] {64, 64, 64, 64, 320, 64, 128, 64, 64, 64, 64, 64, 64};

        for (int currentIndex = 0; currentIndex < index.length; currentIndex++) {
          insertRoleProtocolInventoryGroup.setInt(1, currentIndex);
          insertRoleProtocolInventoryGroup.setInt(2, index[currentIndex]);
          insertRoleProtocolInventoryGroup.setString(
              3,
              "04CE official create reply: 13 physical inventory containers; expansion remains"
                  + " DynamicInfo.InventoryExpandLevel");
          insertRoleProtocolInventoryGroup.addBatch();
        }

        insertRoleProtocolInventoryGroup.executeBatch();
      }

      statement.execute(
          "CREATE TABLE IF NOT EXISTS vip_scene_step_enum(tier TEXT PRIMARY KEY,wire_value INTEGER"
              + " NOT NULL UNIQUE,source TEXT NOT NULL)");

      try (PreparedStatement insertVipSceneStepEnum =
          connection.prepareStatement("INSERT OR IGNORE INTO vip_scene_step_enum VALUES(?,?,?)")) {
        String[] localIndex =
            new String[] {"BRONZE", "SILVER", "GOLD", "DIAMOND", "MASTER", "BARON"};

        for (int index2 = 0; index2 < localIndex.length; index2++) {
          insertVipSceneStepEnum.setString(1, localIndex[index2]);
          insertVipSceneStepEnum.setInt(2, index2);
          insertVipSceneStepEnum.setString(
              3,
              "native 0089D4B0 enum table 02D13D20; official memory snapshot confirms six enum"
                  + " entries 0..5");
          insertVipSceneStepEnum.addBatch();
        }

        insertVipSceneStepEnum.executeBatch();
      }

      connection.commit();
    } catch (Exception failure) {
      throw new IllegalStateException("Login lifecycle migration failed", failure);
    }
  }
}
