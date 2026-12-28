// 【职责】保管玩家举报和兑换输入的真实数据库记录，不在登记时擅自发放商品。
// 【入口】原 ContractAndLuckyService API 保留；使用同一连接和写事务完成对应的业务操作。
// 【不变量】同角色/账号原有唯一键继续去重；举报的 512 个 UTF-16 单元上限不能截坏汉字或表情。
// 【复核】核对真实 SQLite 字符、回执、重复提交、原有玩家记录及只读列表。
package org.jfzr.feature;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.ContractAndLuckyService.ActionResult;
import org.jfzr.feature.ContractAndLuckyService.CashInputRow;
import org.jfzr.feature.ContractAndLuckyService.UserReportRow;

final class PlayerSubmissionStore {
  private static final int REPORT_TEXT_LIMIT = 512;
  private PlayerSubmissionStore() {}

  static ActionResult report(Database db, long reporter, String target, int category,
      String reason, long now) throws SQLException {
    if (reporter <= 0 || target == null || target.isBlank() || reason == null || reason.isBlank()) {
      return new ActionResult(false, "invalid_report", Map.of());
    }
    String name = target.trim();
    String sql = "INSERT OR IGNORE INTO e2_user_reports"
        + "(reporter_id,target_name,category,reason,status,created_at) VALUES(?,?,?,?,'OPEN',?)";
    try (var conn = db.open(); var tx = new WriteTxn(conn)) {
      ContractAndLuckySchema.ensure(conn);
      int inserted = ContractAndLuckyService.exec(conn, sql, reporter, name, category, boundedReason(reason), now);
      tx.commit();
      if (inserted == 0) {
        return new ActionResult(false, "duplicate_report", Map.of());
      }
      return new ActionResult(true, "submitted", Map.of("TargetName", name, "Category", category));
    }
  }

  private static String boundedReason(String reason) {
    if (reason.length() <= REPORT_TEXT_LIMIT) {
      return reason;
    }
    int end = REPORT_TEXT_LIMIT;
    if (Character.isSurrogatePair(reason.charAt(end - 1), reason.charAt(end))) {
      end--;
    }
    return reason.substring(0, end);
  }

  static ActionResult cashInput(Database db, long character, String product, String code,
      int quantity, long now) throws SQLException {
    if (character <= 0 || product == null || product.isBlank() || code == null
        || code.isBlank() || quantity <= 0 || quantity > 999) {
      return new ActionResult(false, "invalid_input", Map.of());
    }
    String key = product.trim();
    String sql = "INSERT OR IGNORE INTO e2_cash_item_inputs"
        + "(character_id,product_key,input_code,quantity,status,created_at) VALUES(?,?,?,?,'RECORDED',?)";
    try (var conn = db.open(); var tx = new WriteTxn(conn)) {
      ContractAndLuckySchema.ensure(conn);
      int inserted = ContractAndLuckyService.exec(conn, sql, character, key, code.trim(), quantity, now);
      tx.commit();
      if (inserted == 0) {
        return new ActionResult(false, "duplicate_code", Map.of());
      }
      return new ActionResult(true, "recorded", Map.of("ProductKey", key, "Quantity", quantity));
    }
  }

  static List<UserReportRow> reports(Database db, long reporter) throws SQLException {
    String sql = "SELECT report_id,reporter_id,target_name,category,status"
        + " FROM e2_user_reports WHERE reporter_id=? ORDER BY report_id";
    try (var conn = db.open()) {
      if (!TradeModels.tableExists(conn, "e2_user_reports")) {
        return List.of();
      }
      var rows = new ArrayList<UserReportRow>();
      try (PreparedStatement query = conn.prepareStatement(sql)) {
        query.setLong(1, reporter);
        try (ResultSet data = query.executeQuery()) {
          while (data.next()) {
            rows.add(new UserReportRow(data.getLong(1), data.getLong(2),
                data.getString(3), data.getInt(4), data.getString(5)));
          }
        }
      }
      return List.copyOf(rows);
    }
  }

  static List<CashInputRow> cashInputs(Database db, long character) throws SQLException {
    String sql = "SELECT input_id,character_id,product_key,input_code,quantity,status"
        + " FROM e2_cash_item_inputs WHERE character_id=? ORDER BY input_id";
    try (var conn = db.open()) {
      if (!TradeModels.tableExists(conn, "e2_cash_item_inputs")) {
        return List.of();
      }
      var rows = new ArrayList<CashInputRow>();
      try (PreparedStatement query = conn.prepareStatement(sql)) {
        query.setLong(1, character);
        try (ResultSet data = query.executeQuery()) {
          while (data.next()) {
            rows.add(new CashInputRow(data.getLong(1), data.getLong(2), data.getString(3),
                data.getString(4), data.getInt(5), data.getString(6)));
          }
        }
      }
      return List.copyOf(rows);
    }
  }
}
