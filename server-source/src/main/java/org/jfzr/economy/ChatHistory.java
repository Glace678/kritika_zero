/* 【模块职责】保存非私有命令的聊天审计和按频道的近期历史。
 * 【上游入口与下游输出】ChatSync 的公开兼容入口调用；这里只操作聊天表，不参与发包。
 * 【线程模型与不变量】表准备缓存只在 SQLite 建表成功后更新，私有攻略操作不写公共历史。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持每条审计的频道、发送者、接收数与旧查询顺序一致。
 */
package org.jfzr.economy;

import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import static org.jfzr.economy.ChatSync.*;
import org.slf4j.LoggerFactory;

final class ChatHistory {
  private static final org.slf4j.Logger log = LoggerFactory.getLogger(ChatHistory.class);
  private static final Set<Database> INITIALIZED_DBS =
      java.util.Collections.newSetFromMap(new WeakHashMap<>());

  static void ensureSchema(Database db) {
    try {
      ensureSchemaChecked(db);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to ensure chat_audit_log schema", ex);
    }
  }

  private static void ensureSchemaChecked(Database db) throws SQLException {
    if (db == null || db.isReadOnlySnapshot()) {
      return;
    }
    synchronized (INITIALIZED_DBS) {
      if (INITIALIZED_DBS.contains(db)) {
        return;
      }
      String ddl =
          "CREATE TABLE IF NOT EXISTS chat_audit_log ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "channel TEXT NOT NULL,"
              + "sender_char_id INTEGER NOT NULL,"
              + "sender_name TEXT NOT NULL,"
              + "target_name TEXT NOT NULL DEFAULT '',"
              + "message TEXT NOT NULL,"
              + "design_type TEXT NOT NULL DEFAULT '',"
              + "delivered_count INTEGER NOT NULL,"
              + "created_at_ms INTEGER NOT NULL)";
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(ddl);
        INITIALIZED_DBS.add(db);
      }
    }
  }

  static void recordAudit(
      Database db,
      Channel channel,
      int senderId,
      String senderName,
      String targetName,
      String message,
      String designType,
      int delivered) {
    if (db == null || db.isReadOnlySnapshot()) {
      return;
    }
    String sql =
        "INSERT INTO chat_audit_log(channel,sender_char_id,sender_name,target_name,"
            + "message,design_type,delivered_count,created_at_ms) VALUES(?,?,?,?,?,?,?,?)";
    try {
      ensureSchemaChecked(db);
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, channel.name());
        ps.setInt(2, senderId);
        ps.setString(3, senderName);
        ps.setString(4, targetName == null ? "" : targetName);
        ps.setString(5, message);
        ps.setString(6, designType == null ? "" : designType);
        ps.setInt(7, delivered);
        ps.setLong(8, System.currentTimeMillis());
        ps.executeUpdate();
      }
    } catch (SQLException ex) {
      log.warn("[Chat] Failed to persist chat audit entry: {}", ex.getMessage());
    }
  }

  static List<AuditEntry> recentHistory(Database db, Channel channel, int limit) {
    if (db == null || limit <= 0) {
      return List.of();
    }
    ensureSchema(db);
    int capped = Math.min(limit, 200);
    String sql =
        channel == null
            ? "SELECT id,channel,sender_char_id,sender_name,target_name,message,design_type,delivered_count,created_at_ms FROM chat_audit_log ORDER BY id DESC LIMIT ?"
            : "SELECT id,channel,sender_char_id,sender_name,target_name,message,design_type,delivered_count,created_at_ms FROM chat_audit_log WHERE channel=? ORDER BY id DESC LIMIT ?";
    List<AuditEntry> out = new ArrayList<>();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      if (channel == null) {
        ps.setInt(1, capped);
      } else {
        ps.setString(1, channel.name());
        ps.setInt(2, capped);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new AuditEntry(
              rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getString(4),
              rs.getString(5), rs.getString(6), rs.getString(7), rs.getInt(8), rs.getLong(9)));
        }
      }
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to query chat audit history", ex);
    }
    return out;
  }

  private ChatHistory() {}
}
