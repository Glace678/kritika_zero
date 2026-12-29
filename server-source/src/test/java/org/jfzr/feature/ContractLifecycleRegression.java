/* 【模块职责】核对已移除契约的迟到到期通知、重复通知、重新授权与人物隔离。
 * 【上游入口与下游输出】运行正式契约接口，并从同一隔离 SQLite 读取状态和最后变更时间。
 * 【线程模型与不变量】通知按测试指定顺序到达；重放不可改变已生效的决定。
 * 【安全修改指南】两种移除与两种到期消息均须覆盖，勿用内存替代数据库断言。 */
package org.jfzr.feature;

import java.nio.file.Files;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import static org.jfzr.feature.ContractAndLuckyService.OP_CONTRACT_EXPIRED;
import static org.jfzr.feature.ContractAndLuckyService.OP_CONTRACT_REMOVE;
import static org.jfzr.feature.ContractAndLuckyService.OP_ITEM_PERIOD_EXPIRED;
import static org.jfzr.feature.ContractAndLuckyService.OP_ITEM_PERIOD_REMOVE;

public final class ContractLifecycleRegression {
  private static final long OWNER = 101L;
  private static final String ID = "timed-public-event";
  private ContractLifecycleRegression() {}

  public static void main(String[] args) throws Exception {
    var file = Files.createTempFile("phase22-contract-lifecycle-", ".db");
    try (var db = new Database(file.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      if (args.length == 1) {
        submissionFault(db, args[0]);
      } else {
        run(db);
      }
    } finally {
      Files.delete(file);
    }
  }

  public static void run(Database db) throws Exception {
    long now = 1000L;
    require(ContractAndLuckyService.createContract(db, OWNER, ID, "EVENT", now + 100, now), "create");
    assertChange(db, OP_CONTRACT_REMOVE, now + 1, "REMOVED", now + 1);
    assertChange(db, OP_ITEM_PERIOD_EXPIRED, now + 101, "REMOVED", now + 1);
    assertChange(db, OP_ITEM_PERIOD_REMOVE, now + 102, "REMOVED", now + 1);
    require(ContractAndLuckyService.createContract(db, OWNER, ID, "EVENT", now + 500, now + 200), "renew");
    assertChange(db, OP_CONTRACT_EXPIRED, now + 500, "EXPIRED", now + 500);
    assertChange(db, OP_ITEM_PERIOD_EXPIRED, now + 501, "EXPIRED", now + 500);
    assertChange(db, OP_ITEM_PERIOD_REMOVE, now + 502, "REMOVED", now + 502);
    var absent = ContractAndLuckyService.handleContractOp(db, OWNER + 1, OP_CONTRACT_REMOVE, ID, now);
    require(!absent.accepted() && absent.reason().equals("not_found"), "separate owner");
    var omitted = ContractAndLuckyService.handleContractOp(db, OWNER, 0, ID, now + 503);
    require(!omitted.accepted() && omitted.reason().equals("unsupported"), "non-contract opcode");
    assertChange(db, OP_CONTRACT_REMOVE, now + 504, "REMOVED", now + 502);
    System.out.println("Contract lifecycle: remove, late expiry, replay, renewal and owner isolation PASS");
  }

  private static void submissionFault(Database db, String mode) throws Exception {
    boolean report = mode.startsWith("report-");
    String table = report ? "e2_user_reports" : "e2_cash_item_inputs";
    try (var conn = db.open(); var sql = conn.createStatement()) {
      ContractAndLuckySchema.ensure(conn);
      sql.execute("CREATE TRIGGER owned_submission_fault " + submissionTrigger(mode, table));
    }
    try {
      submit(db, report, 2000, false);
      throw new AssertionError("submission returned instead of reporting failed write " + mode);
    } catch (java.sql.SQLException expected) {
      require(expected.getMessage().contains("not recorded exactly"), "ordinary receipt failure lost");
    }
    try (var conn = db.open();
        var sql = conn.createStatement();
        var rows = sql.executeQuery("SELECT count(*) FROM " + table)) {
      require(rows.next() && rows.getInt(1) == 0, "partial submission survived");
    }
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("DROP TRIGGER owned_submission_fault");
    }
    require(submit(db, report, 2000, false).accepted(), "real retry");
    var repeat = submit(db, report, 3000, true);
    require(!repeat.accepted() && repeat.reason().equals(report ? "duplicate_report" : "duplicate_code"),
        "ordinary duplicate key");
    verifySubmission(db, report, table);
    System.out.println("PASS ordinary submission " + mode
        + " rollback, retry, duplicate and exact original fields");
  }

  private static String submissionTrigger(String mode, String table) {
    return switch (mode) {
      case "report-ignore", "cash-ignore" -> "BEFORE INSERT ON " + table + " BEGIN SELECT RAISE(IGNORE); END";
      case "report-reason" -> "AFTER INSERT ON " + table + " BEGIN UPDATE " + table + " SET reason='wrong'; END";
      case "report-status", "cash-status" ->
          "AFTER INSERT ON " + table + " BEGIN UPDATE " + table + " SET status='wrong'; END";
      case "cash-quantity" -> "AFTER INSERT ON " + table + " BEGIN UPDATE " + table + " SET quantity=999; END";
      case "cash-product" -> "AFTER INSERT ON " + table + " BEGIN UPDATE " + table + " SET product_key='wrong'; END";
      case "report-delete", "cash-delete" -> "AFTER INSERT ON " + table + " BEGIN DELETE FROM " + table + "; END";
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static ContractAndLuckyService.ActionResult submit(Database db, boolean report,
      long now, boolean alternate) throws java.sql.SQLException {
    if (report) {
      return ContractAndLuckyService.submitUserReport(db, 909L, "OwnedFixture", 2,
          alternate ? "different" : "普通𠀋文字", now);
    }
    return ContractAndLuckyService.submitCashItemInput(db, 909L, alternate ? "other" : "fixture-product",
        "owned synthetic input", alternate ? 9 : 2, now);
  }

  private static void verifySubmission(Database db, boolean report, String table) throws java.sql.SQLException {
    String fields = report ? "target_name,category,reason,status,created_at"
        : "product_key,quantity,input_code,status,created_at";
    try (var conn = db.open();
        var sql = conn.createStatement();
        var row = sql.executeQuery("SELECT " + fields + " FROM " + table)) {
      require(row.next(), "missing ordinary submission");
      require(row.getString(1).equals(report ? "OwnedFixture" : "fixture-product")
          && row.getInt(2) == 2
          && row.getString(3).equals(report ? "普通𠀋文字" : "owned synthetic input")
          && row.getString(4).equals(report ? "OPEN" : "RECORDED")
          && row.getLong(5) == 2000 && !row.next(), "ordinary submission mutated or duplicated");
    }
  }

  private static void assertChange(Database db, int op, long eventTime, String status, long changedAt)
      throws Exception {
    var result = ContractAndLuckyService.handleContractOp(db, OWNER, op, ID, eventTime);
    require(result.accepted() && status.equals(result.fields().get("Status")), "receipt " + status);
    try (var conn = db.open();
         var query = conn.prepareStatement("SELECT status,updated_at FROM e2_contracts WHERE character_id=? AND contract_id=?")) {
      query.setLong(1, OWNER);
      query.setString(2, ID);
      try (var rows = query.executeQuery()) {
        require(rows.next() && rows.getString(1).equals(status) && rows.getLong(2) == changedAt,
            "stored " + status);
      }
    }
  }

  private static void require(boolean condition, String fact) {
    if (!condition) {
      throw new AssertionError(fact);
    }
  }
}
