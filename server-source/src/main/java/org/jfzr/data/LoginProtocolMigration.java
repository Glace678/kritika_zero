/*
 * 【模块职责】填充登录与区服基础协议配置。
 * 【上游入口与下游输出】GameplayMigration 写 login_protocol_config，限定修正 local-game 的旧默认标题。
 * 【线程模型与不变量】建表、种子和标题更新同事务，自定义标题不覆盖。
 * 【安全修改指南（供人类与轻量 AI 阅读）】合成库测两次运行或回滚，不读登录存档。
 */
package org.jfzr.data;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import org.jfzr.config.ServerConfig;

public final class LoginProtocolMigration {
  private LoginProtocolMigration() {}

  public static void apply(Database database, String applyKey) {
    try (Connection connection = database.open()) {
      connection.setAutoCommit(false);

      seedLoginProtocolTables(connection);

      config(
          connection,
          "world.id",
          "local-world",
          "Service-owned world identity; operator configurable");
      config(connection, "payments.url", "", "No configured payment provider");
      config(
          connection,
          "portal.id",
          "",
          "No external portal integration configured; account publisher is a separate field");
      config(
          connection,
          "default.channel.id",
          "local-game",
          "Existing accepted local game channel identity; operator configurable");
      config(
          connection,
          "gateway.channel.id",
          "local-login",
          "Existing accepted gateway channel identity; operator configurable");
      config(
          connection,
          "period.event.elapsed.day",
          "0",
          "Server-owned current event-cycle cursor; scheduling policy is configurable");
      String worldName = ServerConfig.load().worldName();

      try (PreparedStatement insertLoginChannel =
          connection.prepareStatement(
              "INSERT OR IGNORE INTO"
                  + " login_channel(id,number,title,capacity,property_id,crowded_low,crowded_high)"
                  + " VALUES('local-game',1,?,1000,'Type1',500,900)")) {
        insertLoginChannel.setString(1, worldName);
        insertLoginChannel.executeUpdate();
      }

      try (PreparedStatement updateLoginChannel =
          connection.prepareStatement(
              "UPDATE login_channel SET title=? WHERE id='local-game' AND title='Local Channel'")) {
        updateLoginChannel.setString(1, worldName);
        updateLoginChannel.executeUpdate();
      }

      connection.commit();
    } catch (Exception failure) {
      throw new IllegalStateException("Login business schema migration failed", failure);
    }
  }

  private static void config(
      Connection connection, String configKey, String inputConfigKey, String localConfigKey)
      throws Exception {
    try (PreparedStatement insertLoginProtocolConfig =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO login_protocol_config(key,value,evidence) VALUES(?,?,?)")) {
      insertLoginProtocolConfig.setString(1, configKey);
      insertLoginProtocolConfig.setString(2, inputConfigKey);
      insertLoginProtocolConfig.setString(3, localConfigKey);
      insertLoginProtocolConfig.executeUpdate();
    }
  }

  private static void seedLoginProtocolTables(Connection connection) throws Exception {
    try (Statement statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE IF NOT EXISTS login_protocol_config (key TEXT PRIMARY KEY, value TEXT NOT"
              + " NULL, evidence TEXT NOT NULL)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS login_channel (id TEXT PRIMARY KEY, number INTEGER NOT NULL"
              + " UNIQUE, title TEXT NOT NULL, enabled INTEGER NOT NULL DEFAULT 1, capacity"
              + " INTEGER NOT NULL, min_pvp_point INTEGER NOT NULL DEFAULT 0, max_pvp_point"
              + " INTEGER NOT NULL DEFAULT 0, property_id TEXT NOT NULL, crowded_low INTEGER NOT"
              + " NULL, crowded_high INTEGER NOT NULL)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS account_login_profile (account_id INTEGER PRIMARY KEY"
              + " REFERENCES account(id), age INTEGER NOT NULL DEFAULT 0, is_gm INTEGER NOT NULL"
              + " DEFAULT 0, is_bm INTEGER NOT NULL DEFAULT 0, is_specific INTEGER NOT NULL"
              + " DEFAULT 0, premium_slots INTEGER NOT NULL DEFAULT 0, kirenos_spent_fatigue"
              + " INTEGER NOT NULL DEFAULT 0, is_returnee INTEGER NOT NULL DEFAULT 0,"
              + " return_expiration TEXT, returnee_grade INTEGER NOT NULL DEFAULT 0,"
              + " yesterday_fatigue_used INTEGER NOT NULL DEFAULT 0, return_attend_count INTEGER"
              + " NOT NULL DEFAULT 0, returnee_fatigue_seed_grade INTEGER NOT NULL DEFAULT 0,"
              + " leave_days INTEGER NOT NULL DEFAULT 0, block_expiration TEXT, block_type"
              + " INTEGER NOT NULL DEFAULT 0, block_reason TEXT NOT NULL DEFAULT '', block_grade"
              + " INTEGER NOT NULL DEFAULT 0, block_grade_expiration TEXT, second_password_reset"
              + " TEXT, card_collection_point INTEGER NOT NULL DEFAULT 0,"
              + " card_collection_gold_point INTEGER NOT NULL DEFAULT 0,"
              + " card_collection_myth_point INTEGER NOT NULL DEFAULT 0, channel_type INTEGER NOT"
              + " NULL DEFAULT 0, is_anonymity INTEGER NOT NULL DEFAULT 0, vip_old_point INTEGER"
              + " NOT NULL DEFAULT 0, vip_received INTEGER NOT NULL DEFAULT 0)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS account_login_attendance (account_id INTEGER NOT NULL"
              + " REFERENCES account(id), kind TEXT NOT NULL, category INTEGER NOT NULL DEFAULT"
              + " 0, attend_time TEXT, attend_count INTEGER NOT NULL DEFAULT 0,"
              + " continue_attend_count INTEGER NOT NULL DEFAULT 0, PRIMARY"
              + " KEY(account_id,kind,category))");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS account_item_package_fever (account_id INTEGER NOT NULL"
              + " REFERENCES account(id), package_id INTEGER NOT NULL, point INTEGER NOT NULL"
              + " DEFAULT 0, PRIMARY KEY(account_id,package_id))");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS account_event_nominee (account_id INTEGER NOT NULL"
              + " REFERENCES account(id), event_id TEXT NOT NULL, PRIMARY"
              + " KEY(account_id,event_id))");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS account_login_card (account_id INTEGER NOT NULL REFERENCES"
              + " account(id), card_id TEXT NOT NULL, count INTEGER NOT NULL DEFAULT 0, level"
              + " INTEGER NOT NULL DEFAULT 0, win_count INTEGER NOT NULL DEFAULT 0, draw_count"
              + " INTEGER NOT NULL DEFAULT 0, lose_count INTEGER NOT NULL DEFAULT 0, PRIMARY"
              + " KEY(account_id,card_id))");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS account_login_redraw_card (account_id INTEGER NOT NULL"
              + " REFERENCES account(id), oid_card INTEGER NOT NULL, card_hash INTEGER NOT NULL,"
              + " expiration_time TEXT, redraw_count INTEGER NOT NULL DEFAULT 0, PRIMARY"
              + " KEY(account_id,oid_card))");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS account_protocol_option (account_id INTEGER PRIMARY KEY"
              + " REFERENCES account(id), json_value TEXT NOT NULL, input_command_reset INTEGER"
              + " NOT NULL DEFAULT 0, source TEXT NOT NULL, updated_at TEXT NOT NULL DEFAULT"
              + " (datetime('now')))");
    }
  }
}
