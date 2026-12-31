// 【模块职责】创建师徒注册、关系、公告、里程碑及冷却表，并原位升级旧列。
// 【上游入口与下游输出】显式迁移与师徒入口共用同一份 DDL，不改变原数值和既有记录。
// 【线程模型与不变量】在调用方的同一连接执行；失败必须交给事务处理。
// 【安全修改指南】新库与旧库都要核对，不能把未提交的结构当成已存在。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;

final class MentorSchema {
  private MentorSchema() {}

  private static final String[] TABLES_AND_INDEXES = {
      """
      CREATE TABLE IF NOT EXISTS p12_mentor_registration (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        character_id INTEGER NOT NULL,
        actor_name TEXT NOT NULL,
        time_type INTEGER NOT NULL DEFAULT 0,
        title TEXT NOT NULL DEFAULT '',
        message TEXT NOT NULL DEFAULT '',
        active INTEGER NOT NULL DEFAULT 1,
        updated_at INTEGER NOT NULL
      )
      """,
      """
      CREATE TABLE IF NOT EXISTS p12_mentor_binding (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        regist_id INTEGER NOT NULL DEFAULT 0,
        mentor_id INTEGER NOT NULL,
        apprentice_id INTEGER NOT NULL,
        status TEXT NOT NULL DEFAULT 'PENDING' CHECK(status IN ('PENDING','ACTIVE','BROKEN','GRADUATED')),
        milestone_points INTEGER NOT NULL DEFAULT 0,
        graduation_claimed INTEGER NOT NULL DEFAULT 0,
        break_requester_id INTEGER NOT NULL DEFAULT 0,
        break_requested_at INTEGER NOT NULL DEFAULT 0,
        break_expires_at INTEGER NOT NULL DEFAULT 0,
        title TEXT NOT NULL DEFAULT '',
        message TEXT NOT NULL DEFAULT '',
        time_type INTEGER NOT NULL DEFAULT 0,
        updated_at INTEGER NOT NULL
      )
      """,
      """
      CREATE UNIQUE INDEX IF NOT EXISTS idx_p12_mentor_pair_unique
      ON p12_mentor_binding(mentor_id, apprentice_id)
      WHERE status IN ('PENDING','ACTIVE','GRADUATED')
      """,
      """
      CREATE TABLE IF NOT EXISTS p12_mentor_board (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        author_id INTEGER NOT NULL,
        parent_id INTEGER NOT NULL DEFAULT 0,
        title TEXT NOT NULL DEFAULT '',
        content TEXT NOT NULL DEFAULT '',
        created_at INTEGER NOT NULL
      )
      """,
      """
      CREATE TABLE IF NOT EXISTS p12_mentor_milestone_log (
        binding_id INTEGER NOT NULL,
        clear_key TEXT NOT NULL,
        points_delta INTEGER NOT NULL,
        created_at INTEGER NOT NULL,
        PRIMARY KEY (binding_id, clear_key)
      )
      """,
      """
      CREATE TABLE IF NOT EXISTS p12_mentor_penalty (
        character_id INTEGER PRIMARY KEY,
        penalty_expire_at INTEGER NOT NULL DEFAULT 0,
        reason TEXT NOT NULL DEFAULT '',
        updated_at INTEGER NOT NULL
      )
      """,
      """
      CREATE TABLE IF NOT EXISTS p12_mentor_cooldown (
        character_id INTEGER PRIMARY KEY,
        cooldown_until INTEGER NOT NULL
      )
      """
  };

  static void ensureMentorSchema(Connection conn) throws SQLException {
    try (Statement statement = conn.createStatement()) {
      for (String definition : TABLES_AND_INDEXES) {
        statement.execute(definition);
      }
    }
    ensureBindingColumns(conn);
    ensurePenaltyColumns(conn);
  }

  private static void ensureBindingColumns(Connection conn) throws SQLException {
    Set<String> cols = tableColumns(conn, "p12_mentor_binding");
    try (Statement st = conn.createStatement()) {
      if (!cols.contains("break_requester_id")) {
        st.execute(
            "ALTER TABLE p12_mentor_binding ADD COLUMN break_requester_id INTEGER NOT NULL DEFAULT 0");
      }
      if (!cols.contains("break_requested_at")) {
        st.execute(
            "ALTER TABLE p12_mentor_binding ADD COLUMN break_requested_at INTEGER NOT NULL DEFAULT 0");
      }
      if (!cols.contains("break_expires_at")) {
        st.execute(
            "ALTER TABLE p12_mentor_binding ADD COLUMN break_expires_at INTEGER NOT NULL DEFAULT 0");
      }
      if (!cols.contains("title")) {
        st.execute("ALTER TABLE p12_mentor_binding ADD COLUMN title TEXT NOT NULL DEFAULT ''");
      }
      if (!cols.contains("message")) {
        st.execute("ALTER TABLE p12_mentor_binding ADD COLUMN message TEXT NOT NULL DEFAULT ''");
      }
      if (!cols.contains("time_type")) {
        st.execute(
            "ALTER TABLE p12_mentor_binding ADD COLUMN time_type INTEGER NOT NULL DEFAULT 0");
      }
    }
  }

  private static void ensurePenaltyColumns(Connection conn) throws SQLException {
    Set<String> cols = tableColumns(conn, "p12_mentor_penalty");
    if (!cols.contains("reason")) {
      try (Statement st = conn.createStatement()) {
        st.execute("ALTER TABLE p12_mentor_penalty ADD COLUMN reason TEXT NOT NULL DEFAULT ''");
      }
    }
  }

  private static Set<String> tableColumns(Connection conn, String tableName) throws SQLException {
    Set<String> columns = new HashSet<>();
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        columns.add(rs.getString("name"));
      }
    }
    return columns;
  }
}
