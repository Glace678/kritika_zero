// 【职责】创建及补齐宠物实例、变形、坐骑和库存关联四张表、两条索引。
// 【上下游】生命周期服务在原有写事务中调用；这里不打开连接、不提交事务。
// 【不变量】空库和不完整旧库按原顺序建表，已有存档字段与玩法参数不变。
// 【修改入口】变更结构时同时核对首次创建、旧表缺项、重复调用和回滚。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

final class PetLifecycleSchema {
  private PetLifecycleSchema() {}

  static void ensure(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p19_pet_instance (
            pet_serial INTEGER PRIMARY KEY,
            character_id INTEGER NOT NULL,
            pet_id TEXT NOT NULL,
            level INTEGER NOT NULL,
            exp INTEGER NOT NULL,
            satiety INTEGER NOT NULL,
            max_satiety INTEGER NOT NULL,
            evolve_stage INTEGER NOT NULL,
            summoned INTEGER NOT NULL DEFAULT 0,
            shape_id TEXT NOT NULL DEFAULT '',
            updated_at INTEGER NOT NULL
          )
          """);
      st.execute(
          """
          CREATE INDEX IF NOT EXISTS idx_p19_pet_character_summoned
            ON p19_pet_instance(character_id, summoned)
          """);
      st.execute(
          """
          CREATE UNIQUE INDEX IF NOT EXISTS uq_p19_pet_single_summoned
            ON p19_pet_instance(character_id) WHERE summoned = 1
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p19_pet_transform_state (
            pet_serial INTEGER PRIMARY KEY,
            base_shape_id TEXT NOT NULL DEFAULT '',
            talent_data TEXT NOT NULL DEFAULT '',
            status_percentage INTEGER NOT NULL DEFAULT 100,
            updated_at INTEGER NOT NULL
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p19_servant_ride_state (
            character_id INTEGER PRIMARY KEY,
            servant_id TEXT NOT NULL,
            servant_serial INTEGER NOT NULL,
            riding INTEGER NOT NULL,
            updated_at INTEGER NOT NULL
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p19_pet_inventory_link (
            pet_serial INTEGER PRIMARY KEY,
            character_id INTEGER NOT NULL,
            created_at INTEGER NOT NULL
          )
          """);
    }
  }
}
