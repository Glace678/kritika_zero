// 【模块职责】保管 P12 表结构和每个 Database 的首次成功提交。
// 【上游入口与下游输出】批写或独立数据库先提交完整结构，再运行可失败的玩家业务。
// 【线程模型与不变量】同一库的多个门面共用一次初始化；成功标记只在 COMMIT 返回后发布。
// 【安全修改指南】用新库先拒绝一次业务写，再从独立读连接检验下一次正常写。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.WeakHashMap;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.WriteTxn;

final class WaveStateSchema {
  private static final WeakHashMap<Database, WaveStateSchema> DATABASES = new WeakHashMap<>();
  private volatile boolean committed;

  static synchronized WaveStateSchema forDatabase(Database database) {
    return DATABASES.computeIfAbsent(database, ignored -> new WaveStateSchema());
  }

  void ensure(Database database, SqliteWriteBatchEngine batch) {
    if (!committed) {
      createOnce(database, batch);
    }
  }

  private synchronized void createOnce(Database database, SqliteWriteBatchEngine batch) {
    if (committed) {
      return;
    }
    try {
      if (batch == null) {
        try (Connection connection = database.open(); WriteTxn transaction = new WriteTxn(connection)) {
          create(connection);
          transaction.commit();
        }
      } else {
        batch.write(true, connection -> {
          create(connection);
          return null;
        });
      }
      committed = true;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("P12 schema commit interrupted", interrupted);
    } catch (Exception failure) {
      throw new IllegalStateException("P12 schema commit failed", failure);
    }
  }

  static void create(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        statement.execute(ddl);
      }
      ensureEscrowDiaColumns(connection, statement);
      ensureGuildCompetitionColumns(connection, statement);
      ensureFriendRelationCompositePk(connection, statement);
    }
  }

  private static void ensureFriendRelationCompositePk(Connection connection, Statement statement)
      throws SQLException {
    if (!needsFriendRelationPkMigration(connection)) {
      return;
    }
    statement.execute("SAVEPOINT p12_friend_relation_pk_migrate");
    try {
      rebuildFriendRelationTable(statement);
      statement.execute("RELEASE SAVEPOINT p12_friend_relation_pk_migrate");
    } catch (SQLException failure) {
      try {
        statement.execute("ROLLBACK TO SAVEPOINT p12_friend_relation_pk_migrate");
        statement.execute("RELEASE SAVEPOINT p12_friend_relation_pk_migrate");
      } catch (SQLException rollbackFailure) {
        failure.addSuppressed(rollbackFailure);
      }
      throw failure;
    }
  }

  private static boolean needsFriendRelationPkMigration(Connection connection) throws SQLException {
    boolean hasCharId = false;
    boolean hasTargetName = false;
    boolean hasRelationType = false;
    boolean hasMemo = false;
    boolean hasUpdatedAt = false;
    int pkCount = 0;
    int charPk = 0;
    int relPk = 0;
    int targetPk = 0;
    try (Statement pragma = connection.createStatement();
        ResultSet rows = pragma.executeQuery("PRAGMA table_info(p12_friend_relation)")) {
      while (rows.next()) {
        String name = rows.getString("name");
        int pk = rows.getInt("pk");
        if (pk > 0) {
          pkCount++;
        }
        switch (name) {
          case "character_id" -> {
            hasCharId = true;
            charPk = pk;
          }
          case "target_name" -> {
            hasTargetName = true;
            targetPk = pk;
          }
          case "relation_type" -> {
            hasRelationType = true;
            relPk = pk;
          }
          case "memo" -> hasMemo = true;
          case "updated_at" -> hasUpdatedAt = true;
          default -> {}
        }
      }
    }
    boolean expectedColumns =
        hasCharId && hasTargetName && hasRelationType && hasMemo && hasUpdatedAt;
    boolean hasCompositePk = pkCount == 3 && charPk == 1 && relPk == 2 && targetPk == 3;
    return expectedColumns && !hasCompositePk;
  }

  private static void rebuildFriendRelationTable(Statement statement) throws SQLException {
    statement.execute("DROP TABLE IF EXISTS p12_friend_relation_v2");
    statement.execute(
        "CREATE TABLE p12_friend_relation_v2 ("
            + "character_id INTEGER NOT NULL,"
            + "target_name TEXT NOT NULL,"
            + "relation_type TEXT NOT NULL,"
            + "memo TEXT NOT NULL DEFAULT '',"
            + "updated_at INTEGER NOT NULL,"
            + "PRIMARY KEY (character_id, relation_type, target_name))");
    statement.execute(
        "INSERT INTO p12_friend_relation_v2 "
            + "(character_id, target_name, relation_type, memo, updated_at) "
            + "SELECT character_id, target_name, relation_type, memo, updated_at "
            + "FROM p12_friend_relation");
    statement.execute("DROP TABLE p12_friend_relation");
    statement.execute("ALTER TABLE p12_friend_relation_v2 RENAME TO p12_friend_relation");
  }

  private static void ensureGuildCompetitionColumns(Connection connection, Statement statement)
      throws SQLException {
    if (!TradeModels.columnExists(connection, "p12_guild_competition", "season_key")) {
      statement.execute(
          "ALTER TABLE p12_guild_competition ADD COLUMN season_key TEXT NOT NULL DEFAULT 'CURRENT'");
      statement.execute(
          "CREATE UNIQUE INDEX IF NOT EXISTS idx_p12_guild_comp_season "
              + "ON p12_guild_competition (character_id, mode, season_key)");
    }
  }

  private static void ensureEscrowDiaColumns(Connection connection, Statement statement)
      throws SQLException {
    if (!TradeModels.columnExists(connection, "p12_trade_escrow", "dia_a")) {
      statement.execute(
          "ALTER TABLE p12_trade_escrow ADD COLUMN dia_a INTEGER NOT NULL DEFAULT 0 CHECK(dia_a >= 0)");
    }
    if (!TradeModels.columnExists(connection, "p12_trade_escrow", "dia_b")) {
      statement.execute(
          "ALTER TABLE p12_trade_escrow ADD COLUMN dia_b INTEGER NOT NULL DEFAULT 0 CHECK(dia_b >= 0)");
    }
  }

  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS p12_wave_audit_log ("
        + "character_id INTEGER NOT NULL,"
        + "wave INTEGER NOT NULL,"
        + "system_name TEXT NOT NULL,"
        + "c2s_opcode INTEGER NOT NULL,"
        + "s2c_opcode INTEGER NOT NULL,"
        + "hit_count INTEGER NOT NULL DEFAULT 1,"
        + "last_body_bytes INTEGER NOT NULL DEFAULT 0,"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, c2s_opcode))",
    "CREATE TABLE IF NOT EXISTS p12_player_preferences ("
        + "character_id INTEGER NOT NULL,"
        + "pref_key TEXT NOT NULL,"
        + "pref_value TEXT NOT NULL,"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, pref_key))",
    "CREATE TABLE IF NOT EXISTS p12_friend_relation ("
        + "character_id INTEGER NOT NULL,"
        + "target_name TEXT NOT NULL,"
        + "relation_type TEXT NOT NULL,"
        + "memo TEXT NOT NULL DEFAULT '',"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, relation_type, target_name))",
    "CREATE TABLE IF NOT EXISTS p12_cash_exchange_order ("
        + "order_id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "character_id INTEGER NOT NULL,"
        + "gold_amount INTEGER NOT NULL CHECK(gold_amount >= 0),"
        + "exchange_rate REAL NOT NULL DEFAULT 1.0,"
        + "status TEXT NOT NULL,"
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS p12_idempotency_ledger ("
        + "character_id INTEGER NOT NULL,"
        + "idem_key TEXT NOT NULL,"
        + "operation TEXT NOT NULL,"
        + "result_code INTEGER NOT NULL DEFAULT 0,"
        + "created_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, idem_key))",
    "CREATE TABLE IF NOT EXISTS p12_betting_ticket ("
        + "ticket_id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "character_id INTEGER NOT NULL,"
        + "round_id INTEGER NOT NULL,"
        + "option_id INTEGER NOT NULL,"
        + "stake INTEGER NOT NULL CHECK(stake > 0),"
        + "status TEXT NOT NULL,"
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS p12_lucky_numbers ("
        + "ticket_id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "character_id INTEGER NOT NULL,"
        + "round_id INTEGER NOT NULL,"
        + "numbers_csv TEXT NOT NULL,"
        + "status TEXT NOT NULL,"
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS p12_trade_escrow ("
        + "trade_id TEXT PRIMARY KEY,"
        + "initiator_id INTEGER NOT NULL,"
        + "partner_id INTEGER NOT NULL,"
        + "gold_a INTEGER NOT NULL CHECK(gold_a >= 0),"
        + "gold_b INTEGER NOT NULL CHECK(gold_b >= 0),"
        + "dia_a INTEGER NOT NULL DEFAULT 0 CHECK(dia_a >= 0),"
        + "dia_b INTEGER NOT NULL DEFAULT 0 CHECK(dia_b >= 0),"
        + "items_a TEXT NOT NULL DEFAULT '',"
        + "items_b TEXT NOT NULL DEFAULT '',"
        + "state TEXT NOT NULL,"
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS p12_guild_competition ("
        + "character_id INTEGER NOT NULL,"
        + "mode TEXT NOT NULL,"
        + "score INTEGER NOT NULL DEFAULT 0 CHECK(score >= 0),"
        + "stage_cleared INTEGER NOT NULL DEFAULT 0 CHECK(stage_cleared >= 0),"
        + "season_key TEXT NOT NULL DEFAULT 'CURRENT',"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, mode, season_key))",
    "CREATE TABLE IF NOT EXISTS p12_pvp_match ("
        + "character_id INTEGER PRIMARY KEY,"
        + "mode TEXT NOT NULL,"
        + "rating INTEGER NOT NULL DEFAULT 1000,"
        + "wins INTEGER NOT NULL DEFAULT 0,"
        + "losses INTEGER NOT NULL DEFAULT 0,"
        + "room_state TEXT NOT NULL,"
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS p12_autobattle_session ("
        + "character_id INTEGER PRIMARY KEY,"
        + "stage_id TEXT NOT NULL,"
        + "status TEXT NOT NULL,"
        + "clear_count INTEGER NOT NULL DEFAULT 0,"
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS p12_event_progress ("
        + "character_id INTEGER NOT NULL,"
        + "event_key TEXT NOT NULL,"
        + "progress_value INTEGER NOT NULL DEFAULT 0,"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, event_key))",
    "CREATE TABLE IF NOT EXISTS p12_cashshop_entitlement ("
        + "character_id INTEGER NOT NULL,"
        + "product_key TEXT NOT NULL,"
        + "quantity INTEGER NOT NULL DEFAULT 1,"
        + "expires_at INTEGER NOT NULL DEFAULT 0,"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, product_key))",
    "CREATE TABLE IF NOT EXISTS p12_party_roster ("
        + "party_id TEXT PRIMARY KEY,"
        + "leader_id INTEGER NOT NULL,"
        + "members_csv TEXT NOT NULL DEFAULT '',"
        + "mode TEXT NOT NULL DEFAULT 'PARTY',"
        + "minigame_score INTEGER NOT NULL DEFAULT 0,"
        + "state TEXT NOT NULL DEFAULT 'OPEN',"
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS p12_progression_state ("
        + "character_id INTEGER NOT NULL,"
        + "state_key TEXT NOT NULL,"
        + "state_value TEXT NOT NULL DEFAULT '',"
        + "level_value INTEGER NOT NULL DEFAULT 0,"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, state_key))",
    "CREATE TABLE IF NOT EXISTS battle_pass_season ("
        + "season_id TEXT PRIMARY KEY,"
        + "active INTEGER NOT NULL DEFAULT 1 CHECK(active IN (0, 1)),"
        + "max_step INTEGER NOT NULL DEFAULT 1000 CHECK(max_step >= 1),"
        + "max_grade INTEGER NOT NULL DEFAULT 10 CHECK(max_grade >= 1),"
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS battle_pass_progress ("
        + "character_id INTEGER NOT NULL,"
        + "season_id TEXT NOT NULL,"
        + "unlocked_step INTEGER NOT NULL DEFAULT 0 CHECK(unlocked_step >= 0),"
        + "max_unlocked_grade INTEGER NOT NULL DEFAULT 1 CHECK(max_unlocked_grade >= 1),"
        + "royal_unlocked INTEGER NOT NULL DEFAULT 0 CHECK(royal_unlocked IN (0, 1)),"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, season_id))",
    "CREATE TABLE IF NOT EXISTS progression_reward_claim ("
        + "character_id INTEGER NOT NULL,"
        + "reward_scope TEXT NOT NULL,"
        + "reward_key TEXT NOT NULL,"
        + "items_summary TEXT NOT NULL DEFAULT '',"
        + "gold_granted INTEGER NOT NULL DEFAULT 0,"
        + "claimed_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, reward_scope, reward_key))"
  };
}
