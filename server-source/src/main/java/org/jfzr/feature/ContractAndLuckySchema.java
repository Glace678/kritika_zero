// 【职责】集中定义契约、幸运活动、动作状态、举报与输入记录的持久表。
// 【入口】正式服务在原有 WriteTxn 中调用，不产生额外连接或嵌套事务。
// 【不变量】保持既有 SQLite 表、主键与默认值原样，升级不覆写玩家数据。
// 【复核】新库和已有库均运行正式 Phase E 业务回归。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

final class ContractAndLuckySchema {
  private ContractAndLuckySchema() {}

  static void ensure(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS e2_contracts (character_id INTEGER NOT NULL,"
          + "contract_id TEXT NOT NULL, kind TEXT NOT NULL,"
          + "status TEXT NOT NULL CHECK(status IN ('ACTIVE','EXPIRED','REMOVED')),"
          + "expires_at INTEGER NOT NULL CHECK(expires_at > 0), updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY(character_id, contract_id))");
      st.execute("CREATE TABLE IF NOT EXISTS e2_lucky_state (character_id INTEGER PRIMARY KEY,"
          + "lucky_number INTEGER NOT NULL DEFAULT 7 CHECK(lucky_number BETWEEN 1 AND 99),"
          + "score INTEGER NOT NULL DEFAULT 0 CHECK(score >= 0),"
          + "draw_count INTEGER NOT NULL DEFAULT 0 CHECK(draw_count >= 0),"
          + "lantern_score INTEGER NOT NULL DEFAULT 0 CHECK(lantern_score >= 0),"
          + "lantern_draws INTEGER NOT NULL DEFAULT 0 CHECK(lantern_draws >= 0),"
          + "affix_fixed INTEGER NOT NULL DEFAULT 0 CHECK(affix_fixed IN (0, 1)),"
          + "affix_seed INTEGER NOT NULL DEFAULT 0,"
          + "event_active INTEGER NOT NULL DEFAULT 1 CHECK(event_active IN (0, 1)),"
          + "updated_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS e2_lucky_affix_state (character_id INTEGER PRIMARY KEY,"
          + "round_id INTEGER NOT NULL DEFAULT 0, is_fixed INTEGER NOT NULL DEFAULT 0,"
          + "affix_seed INTEGER NOT NULL DEFAULT 0, reroll_count INTEGER NOT NULL DEFAULT 0,"
          + "reward_reroll_count INTEGER NOT NULL DEFAULT 0,"
          + "receive_both_jackpot INTEGER NOT NULL DEFAULT 0,"
          + "receive_stage_jackpot INTEGER NOT NULL DEFAULT 0,"
          + "receive_level_jackpot INTEGER NOT NULL DEFAULT 0,"
          + "expired_round_id INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS e2_lucky_reward_ledger ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + "round_id INTEGER NOT NULL, opcode INTEGER NOT NULL, drawn_number INTEGER NOT NULL,"
          + "item_id TEXT NOT NULL, quantity INTEGER NOT NULL, grant_mode TEXT NOT NULL,"
          + "created_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS p12_lucky_numbers ("
          + "ticket_id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + "round_id INTEGER NOT NULL, numbers_csv TEXT NOT NULL,"
          + "status TEXT NOT NULL, updated_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS p12_progression_state ("
          + "character_id INTEGER NOT NULL, state_key TEXT NOT NULL,"
          + "state_value TEXT NOT NULL DEFAULT '', level_value INTEGER NOT NULL DEFAULT 0,"
          + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, state_key))");
      st.execute("CREATE TABLE IF NOT EXISTS e2_deadly_skill_state (character_id INTEGER PRIMARY KEY,"
          + "gauge_point INTEGER NOT NULL DEFAULT 0, max_point INTEGER NOT NULL DEFAULT 100,"
          + "mode_active INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS e2_servant_state (character_id INTEGER PRIMARY KEY,"
          + "mounted INTEGER NOT NULL DEFAULT 0 CHECK(mounted IN (0, 1)),"
          + "vehicle_hash INTEGER NOT NULL DEFAULT 0 CHECK(vehicle_hash >= 0),"
          + "updated_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS e2_special_attack_state (character_id INTEGER PRIMARY KEY,"
          + "active INTEGER NOT NULL DEFAULT 0 CHECK(active IN (0, 1)),"
          + "target_serial INTEGER NOT NULL DEFAULT 0 CHECK(target_serial >= 0),"
          + "trigger_count INTEGER NOT NULL DEFAULT 0 CHECK(trigger_count >= 0),"
          + "updated_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS e2_user_reports (report_id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "reporter_id INTEGER NOT NULL, target_name TEXT NOT NULL, category INTEGER NOT NULL,"
          + "reason TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL,"
          + "UNIQUE(reporter_id, target_name, category))");
      st.execute("CREATE TABLE IF NOT EXISTS e2_cash_item_inputs (input_id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "character_id INTEGER NOT NULL, product_key TEXT NOT NULL, input_code TEXT NOT NULL,"
          + "quantity INTEGER NOT NULL CHECK(quantity > 0), status TEXT NOT NULL, created_at INTEGER NOT NULL,"
          + "UNIQUE(character_id, input_code))");
    }
  }
}
