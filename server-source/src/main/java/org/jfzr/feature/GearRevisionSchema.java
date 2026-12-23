// 【模块职责】创建衣装、染色表与按角色递增的状态版本触发器。
// 【上游入口与下游输出】Phase3Gear 在原有迁移阶段调用，使用已有连接和事务。
// 【线程模型与不变量】沿用原 SQL 触发器名称与写入表，重复迁移仍幂等。
// 【安全修改指南（供人类与轻量 AI 阅读）】改后核对穿脱、背包属性变化和其他角色的版本隔离。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

final class GearRevisionSchema {
  private GearRevisionSchema() {}

  static void schema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER NOT NULL REFERENCES"
              + " game_character(id) ON DELETE CASCADE,tab INTEGER NOT NULL,slot INTEGER NOT"
              + " NULL,instance INTEGER NOT NULL UNIQUE REFERENCES character_inventory(id) ON"
              + " DELETE CASCADE,visible INTEGER NOT NULL DEFAULT 1 CHECK(visible IN(0,1)),PRIMARY"
              + " KEY(character_id,tab,slot))");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER NOT NULL REFERENCES"
              + " character_inventory(id) ON DELETE CASCADE,channel INTEGER NOT NULL CHECK(channel"
              + " BETWEEN 0 AND 3),color INTEGER NOT NULL,PRIMARY KEY(instance,channel))");
    }
  }

  private static void installInventoryRevisionTriggers(java.sql.Statement statement)
      throws SQLException {
    for (String op : List.of("INSERT", "UPDATE", "DELETE")) {
      String ref = op.equals("DELETE") ? "OLD" : "NEW";
      String worn = op.equals("UPDATE") ? "OLD.equipped=1 OR NEW.equipped=1" : ref + ".equipped=1";
      statement.execute(
          "CREATE TRIGGER IF NOT EXISTS p3_rev_inv_"
              + op
              + " AFTER "
              + op
              + " ON character_inventory WHEN "
              + worn
              + " BEGIN INSERT INTO p3_status_revision SELECT "
              + ref
              + ".character_id,1 WHERE EXISTS(SELECT 1 FROM game_character WHERE id="
              + ref
              + ".character_id) ON CONFLICT(character_id) DO UPDATE SET revision=revision+1;"
              + " END");
      statement.execute(
          "CREATE TRIGGER IF NOT EXISTS p3_rev_inst_"
              + op
              + " AFTER "
              + op
              + " ON equipment_instance_status BEGIN INSERT INTO p3_status_revision SELECT"
              + " character_id,1 FROM character_inventory WHERE id="
              + ref
              + ".instance_id AND equipped=1 ON CONFLICT(character_id) DO UPDATE SET"
              + " revision=revision+1; END");
    }
  }

  static void revisions(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY"
              + " REFERENCES game_character(id) ON DELETE CASCADE,revision INTEGER NOT NULL)");
      // All SQL identifiers are constants; also covers durable updates from other tracks.
      for (String table :
          List.of(
              "p3_worn",
              "character_skill",
              "character_quest_permanent_stat",
              "guild_member",
              "character_equipment")) {
        for (String op : List.of("INSERT", "UPDATE", "DELETE")) {
          String ref = op.equals("DELETE") ? "OLD" : "NEW";
          statement.execute(
              "CREATE TRIGGER IF NOT EXISTS p3_rev_"
                  + table
                  + "_"
                  + op
                  + " AFTER "
                  + op
                  + " ON "
                  + table
                  + " BEGIN INSERT INTO p3_status_revision SELECT "
                  + ref
                  + ".character_id,1 WHERE EXISTS(SELECT 1 FROM game_character WHERE id="
                  + ref
                  + ".character_id) ON CONFLICT(character_id) DO UPDATE SET revision=revision+1;"
                  + " END");
        }
      }
      installInventoryRevisionTriggers(statement);
      statement.execute(
          "CREATE TRIGGER IF NOT EXISTS p3_rev_guild_level AFTER UPDATE OF level ON game_guild WHEN"
              + " OLD.level<>NEW.level BEGIN INSERT INTO p3_status_revision SELECT character_id,1"
              + " FROM guild_member WHERE guild_id=NEW.id ON CONFLICT(character_id) DO UPDATE SET"
              + " revision=revision+1; END");
    }
  }
}
