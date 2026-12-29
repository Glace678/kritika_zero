// 【职责】保管玩家举报和兑换输入的真实数据库记录，不在登记时擅自发放商品。
// 【入口】原 ContractAndLuckyService API 保留；使用同一连接和写事务完成对应的业务操作。
// 【不变量】同角色/账号原有唯一键继续去重；举报的 512 个 UTF-16 单元上限不能截坏汉字或表情。
// 【复核】核对真实 SQLite 字符、回执、重复提交、原有玩家记录及只读列表。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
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
    ReportReceipt expected = new ReportReceipt(boundedReason(reason), "OPEN", now);
    String sql = "INSERT INTO e2_user_reports"
        + "(reporter_id,target_name,category,reason,status,created_at) VALUES(?,?,?,?,'OPEN',?)";
    try (var conn = db.open(); var tx = new WriteTxn(conn)) {
      ContractAndLuckySchema.ensure(conn);
      if (reportReceipt(conn, reporter, name, category) != null) {
        tx.commit();
        return new ActionResult(false, "duplicate_report", Map.of());
      }
      int inserted = ContractAndLuckyService.exec(conn, sql, reporter, name, category, expected.reason(), now);
      if (inserted != 1 || !expected.equals(reportReceipt(conn, reporter, name, category))) {
        throw new SQLException("User report was not recorded exactly");
      }
      tx.commit();
      return new ActionResult(true, "submitted", Map.of("TargetName", name, "Category", category));
    }
  }

  private record ReportReceipt(String reason, String status, long createdAt) {}

  private static ReportReceipt reportReceipt(Connection conn, long reporter, String target, int category)
      throws SQLException {
    String sql = "SELECT reason,status,created_at FROM e2_user_reports "
        + "WHERE reporter_id=? AND target_name=? AND category=?";
    try (var query = conn.prepareStatement(sql)) {
      query.setLong(1, reporter);
      query.setString(2, target);
      query.setInt(3, category);
      try (var row = query.executeQuery()) {
        return row.next() ? new ReportReceipt(row.getString(1), row.getString(2), row.getLong(3)) : null;
      }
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
    String inputCode = code.trim();
    CashReceipt expected = new CashReceipt(key, quantity, "RECORDED", now);
    String sql = "INSERT INTO e2_cash_item_inputs"
        + "(character_id,product_key,input_code,quantity,status,created_at) VALUES(?,?,?,?,'RECORDED',?)";
    try (var conn = db.open(); var tx = new WriteTxn(conn)) {
      ContractAndLuckySchema.ensure(conn);
      if (cashReceipt(conn, character, inputCode) != null) {
        tx.commit();
        return new ActionResult(false, "duplicate_code", Map.of());
      }
      int inserted = ContractAndLuckyService.exec(conn, sql, character, key, inputCode, quantity, now);
      if (inserted != 1 || !expected.equals(cashReceipt(conn, character, inputCode))) {
        throw new SQLException("Cash item input was not recorded exactly");
      }
      tx.commit();
      return new ActionResult(true, "recorded", Map.of("ProductKey", key, "Quantity", quantity));
    }
  }

  private record CashReceipt(String product, int quantity, String status, long createdAt) {}

  private static CashReceipt cashReceipt(Connection conn, long character, String code) throws SQLException {
    String sql = "SELECT product_key,quantity,status,created_at FROM e2_cash_item_inputs "
        + "WHERE character_id=? AND input_code=?";
    try (var query = conn.prepareStatement(sql)) {
      query.setLong(1, character);
      query.setString(2, code);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          return null;
        }
        return new CashReceipt(row.getString(1), row.getInt(2), row.getString(3), row.getLong(4));
      }
    }
  }

  static List<UserReportRow> reports(Database db, long reporter) throws SQLException {
    try (var conn = db.open()) {
      return ContractAndLuckyService.tableExists(conn, "e2_user_reports")
          ? reportRows(conn, reporter) : List.of();
    }
  }

  private static List<UserReportRow> reportRows(Connection conn, long reporter) throws SQLException {
    String sql = "SELECT report_id,reporter_id,target_name,category,status"
        + " FROM e2_user_reports WHERE reporter_id=? ORDER BY report_id";
    var rows = new ArrayList<UserReportRow>();
    try (var query = conn.prepareStatement(sql)) {
      query.setLong(1, reporter);
      try (var data = query.executeQuery()) {
        while (data.next()) {
          rows.add(new UserReportRow(data.getLong(1), data.getLong(2),
              data.getString(3), data.getInt(4), data.getString(5)));
        }
      }
    }
    return List.copyOf(rows);
  }

  static List<CashInputRow> cashInputs(Database db, long character) throws SQLException {
    try (var conn = db.open()) {
      return ContractAndLuckyService.tableExists(conn, "e2_cash_item_inputs")
          ? cashRows(conn, character) : List.of();
    }
  }

  private static List<CashInputRow> cashRows(Connection conn, long character) throws SQLException {
    String sql = "SELECT input_id,character_id,product_key,input_code,quantity,status"
        + " FROM e2_cash_item_inputs WHERE character_id=? ORDER BY input_id";
    var rows = new ArrayList<CashInputRow>();
    try (var query = conn.prepareStatement(sql)) {
      query.setLong(1, character);
      try (var data = query.executeQuery()) {
        while (data.next()) {
          rows.add(new CashInputRow(data.getLong(1), data.getLong(2),
              data.getString(3), data.getString(4), data.getInt(5), data.getString(6)));
        }
      }
    }
    return List.copyOf(rows);
  }
}
