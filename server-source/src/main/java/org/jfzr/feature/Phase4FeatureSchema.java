// 【模块职责】补齐第四期特色功能的持久表及状态修订触发器。
// 【上游入口与下游输出】FeatureSchema 启动时在指定连接上安装装备可见和账户类表。
// 【线程模型与不变量】重复初始化不得重发业务数据；触发器仅处理相应持久变化。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改表结构需要空库与旧库升级对照，不直接以真实角色验证。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;

/** Invoked by FeatureSchema's existing immediate migration transaction. */
final class Phase4FeatureSchema {
  private Phase4FeatureSchema() {}

  static void apply(Connection connection) throws SQLException {
    WearPreferences.schema(connection);
    try (var statement = connection.createStatement()) {
      statement.execute(
          """
                CREATE TABLE IF NOT EXISTS p4_selected_title(
                    character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
                    slot INTEGER NOT NULL CHECK(slot BETWEEN 0 AND 4),
                    oid INTEGER NOT NULL REFERENCES character_quest_title(oid) ON DELETE CASCADE,
                    PRIMARY KEY(character_id,slot),UNIQUE(character_id,oid))
                """);
      for (String operation : java.util.List.of("INSERT", "UPDATE", "DELETE")) {
        String subject = operation.equals("DELETE") ? "old" : "new";
        statement.execute(
            "CREATE TRIGGER IF NOT EXISTS p4_rev_title_"
                + operation
                + " AFTER "
                + operation
                + " ON p4_selected_title BEGIN "
                + "INSERT INTO p3_status_revision SELECT "
                + subject
                + ".character_id,1 "
                + "WHERE EXISTS(SELECT 1 FROM game_character WHERE id="
                + subject
                + ".character_id) "
                + "ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END");
      }
      statement.execute(
          """
                CREATE TABLE IF NOT EXISTS p4_daily_mission(
                    owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
                    mission TEXT NOT NULL,period TEXT NOT NULL,accepted_at INTEGER NOT NULL,
                    claimed_at INTEGER,points INTEGER NOT NULL DEFAULT 0 CHECK(points>=0),
                    PRIMARY KEY(owner,mission,period))
                """);
      statement.execute(
          """
                CREATE TABLE IF NOT EXISTS p4_daily_counter(
                    owner INTEGER NOT NULL,mission TEXT NOT NULL,period TEXT NOT NULL,
                    target TEXT NOT NULL,count INTEGER NOT NULL CHECK(count>=1),
                    PRIMARY KEY(owner,mission,period,target),
                    FOREIGN KEY(owner,mission,period) REFERENCES p4_daily_mission(owner,mission,period) ON DELETE CASCADE)
                """);
      statement.execute(
          """
                CREATE TABLE IF NOT EXISTS p4_daily_evidence(
                    owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
                    event_id TEXT NOT NULL,PRIMARY KEY(owner,event_id))
                """);
      statement.execute(
          """
                CREATE TABLE IF NOT EXISTS p4_account_collection(
                    account_id INTEGER NOT NULL REFERENCES account(id) ON DELETE CASCADE,
                    category TEXT NOT NULL CHECK(category IN ('PET','CREST','NPC_SUMMON','TRANSFORM')),
                    collection_id TEXT NOT NULL,
                    unlocked_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY(account_id,category,collection_id))
                """);
      for (String operation : java.util.List.of("INSERT", "DELETE")) {
        String subject = operation.equals("DELETE") ? "old" : "new";
        statement.execute(
            "CREATE TRIGGER IF NOT EXISTS p4_rev_collection_"
                + operation
                + " AFTER "
                + operation
                + " ON p4_account_collection BEGIN "
                + "INSERT INTO p3_status_revision SELECT ch.id,1 FROM game_character ch "
                + "WHERE ch.account_id="
                + subject
                + ".account_id "
                + "ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END");
      }
      statement.execute(
          """
                CREATE TABLE IF NOT EXISTS p4_solo_endgame_progress(
                    character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
                    mode TEXT NOT NULL CHECK(mode IN ('RAID','PARALLEL_MAZE','WORLD_BOSS','PET_EXPLORATION')),
                    content_id TEXT NOT NULL,
                    period TEXT NOT NULL,
                    clear_count INTEGER NOT NULL DEFAULT 0 CHECK(clear_count>=0),
                    updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY(character_id,mode,content_id,period))
                """);
    }
  }
}
