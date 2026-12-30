/* 【模块职责】证明普通虚构游戏契约、幸运活动及乘骑收据随完整 SQLite 状态提交。
 * 【上下游】ContractAndLuckyService 的现有公开入口和新建合成库，不读取真实玩家数据。
 * 【不变量】故障事务全量回滚，正常重试与独立对照完全一致，原抽取/榜单和时间不变。
 * 【修改指南】保留真实忽略与重写触发器，不以模拟对象或返回 true 代替落盘。
 */
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.sql.Statement;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;
import org.jfzr.data.Database;
import static org.jfzr.feature.ContractAndLuckyService.*;

public final class ContractLuckyReceiptRegression {
  private static final long OWNER = 101;
  private static final long OTHER = 207;
  private static final String ID = "owned-timed-fixture";
  private static final long NOW = 2000;

  private static void check(boolean valid, String message) {
    if (!valid) {
      throw new AssertionError(message);
    }
  }

  private static String receipt(ActionResult result) {
    check(result.accepted(), "ordinary fixture operation not accepted");
    return result.reason() + "/" + new TreeMap<>(result.fields());
  }

  private static void fixture(Database db, String mode) throws Exception {
    ensureSchema(db);
    createContract(db, OTHER, ID, "OTHER", 4000, 1000);
    handleLuckyOp(db, OTHER, OP_LUCKY_CHANGE_NUMBER, 87, 1000);
    handleServantOp(db, OTHER, OP_SERVANT_RIDE, 33, true, 1000);
    if (mode.startsWith("contract-") && !mode.startsWith("contract-create-")) {
      check(createContract(db, OWNER, ID, "EVENT", 3000, 1000), "initial contract");
    }
    if (mode.equals("contract-renew-ignore")) {
      receipt(handleContractOp(db, OWNER, OP_CONTRACT_REMOVE, ID, 1100));
    }
    if (mode.startsWith("lucky-") && !mode.equals("lucky-seed-ignore")) {
      receipt(handleLuckyOp(db, OWNER, OP_LUCKY_CHANGE_NUMBER, 7, 1000));
    }
    if (mode.equals("ride-rewrite")) {
      receipt(handleServantOp(db, OWNER, OP_SERVANT_RIDE, 22, true, 1000));
    }
  }

  private static String trigger(String mode) {
    return switch (mode) {
      case "contract-create-ignore" -> "BEFORE INSERT ON e2_contracts BEGIN SELECT RAISE(IGNORE); END";
      case "contract-create-rewrite" -> "AFTER INSERT ON e2_contracts"
          + " BEGIN UPDATE e2_contracts SET expires_at=999 WHERE character_id=NEW.character_id; END";
      case "contract-renew-ignore" -> "BEFORE UPDATE ON e2_contracts BEGIN SELECT RAISE(IGNORE); END";
      case "contract-transition-ignore" -> "BEFORE UPDATE OF status ON e2_contracts BEGIN SELECT RAISE(IGNORE); END";
      case "contract-transition-rewrite" -> "AFTER UPDATE OF status ON e2_contracts"
          + " BEGIN UPDATE e2_contracts SET status='ACTIVE' WHERE character_id=NEW.character_id; END";
      case "lucky-seed-ignore" -> "BEFORE INSERT ON e2_lucky_state BEGIN SELECT RAISE(IGNORE); END";
      case "lucky-number-ignore" -> "BEFORE UPDATE OF lucky_number ON e2_lucky_state BEGIN SELECT RAISE(IGNORE); END";
      case "lucky-draw-ignore" -> "BEFORE UPDATE OF draw_count ON e2_lucky_state BEGIN SELECT RAISE(IGNORE); END";
      case "lucky-lantern-rewrite" -> "AFTER UPDATE OF lantern_draws ON e2_lucky_state"
          + " BEGIN UPDATE e2_lucky_state SET lantern_score=lantern_score+7 WHERE character_id=NEW.character_id; END";
      case "lucky-affix-rewrite" -> "AFTER UPDATE OF affix_seed ON e2_lucky_state"
          + " BEGIN UPDATE e2_lucky_state SET affix_seed=999 WHERE character_id=NEW.character_id; END";
      case "lucky-event-ignore" -> "BEFORE UPDATE OF event_active ON e2_lucky_state BEGIN SELECT RAISE(IGNORE); END";
      case "ride-ignore" -> "BEFORE INSERT ON e2_servant_state BEGIN SELECT RAISE(IGNORE); END";
      case "ride-rewrite" -> "AFTER UPDATE OF mounted ON e2_servant_state"
          + " BEGIN UPDATE e2_servant_state SET vehicle_hash=999 WHERE character_id=NEW.character_id; END";
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static String perform(Database db, String mode) throws Exception {
    return switch (mode) {
      case "contract-create-ignore", "contract-create-rewrite", "contract-renew-ignore" ->
          Boolean.toString(createContract(db, OWNER, ID, "EVENT", 3200, NOW));
      case "contract-transition-ignore", "contract-transition-rewrite" ->
          receipt(handleContractOp(db, OWNER, OP_CONTRACT_EXPIRED, ID, NOW));
      case "lucky-seed-ignore", "lucky-number-ignore" ->
          receipt(handleLuckyOp(db, OWNER, OP_LUCKY_CHANGE_NUMBER, 42, NOW));
      case "lucky-draw-ignore" -> receipt(handleLuckyOp(db, OWNER, OP_LUCKY_DRAW, 0, NOW));
      case "lucky-lantern-rewrite" -> receipt(handleLuckyOp(db, OWNER, OP_LUCKY_DRAW_LANTERN, 0, NOW));
      case "lucky-affix-rewrite" -> receipt(handleLuckyOp(db, OWNER, OP_LUCKY_REROLL_AFFIX, 7, NOW));
      case "lucky-event-ignore" -> receipt(handleLuckyOp(db, OWNER, OP_LUCKY_EVENT_EXPIRED, 0, NOW));
      case "ride-ignore", "ride-rewrite" -> receipt(handleServantOp(db, OWNER, OP_SERVANT_RIDE, 44, true, NOW));
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static String snapshot(Database db) throws Exception {
    try (var connection = db.open();
        var sql = connection.createStatement()) {
      var result = new StringBuilder();
      for (String query : List.of(
          "SELECT * FROM e2_contracts ORDER BY character_id,contract_id",
          "SELECT * FROM e2_lucky_state ORDER BY character_id",
          "SELECT * FROM e2_servant_state ORDER BY character_id")) {
        appendRows(sql, query, result);
      }
      return result.toString();
    }
  }

  private static void appendRows(Statement sql, String query, StringBuilder result) throws SQLException {
    result.append(query).append(':');
    try (var rows = sql.executeQuery(query)) {
      int columns = rows.getMetaData().getColumnCount();
      while (rows.next()) {
        for (int column = 1; column <= columns; column++) {
          result.append(rows.getString(column)).append('|');
        }
        result.append(';');
      }
    }
  }

  private static void sql(Database db, String query) throws SQLException {
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      statement.execute(query);
    }
  }

  private static void rejected(Database db, String mode, String initial) throws Exception {
    sql(db, "CREATE TRIGGER owned_fixture_fault " + trigger(mode));
    try {
      perform(db, mode);
      throw new AssertionError("unwritten gameplay state returned success: " + mode);
    } catch (SQLException expected) {
      System.out.println("Primary persistence failure: " + expected.getMessage());
    }
    check(initial.equals(snapshot(db)), "partial ordinary state committed: " + mode);
    sql(db, "DROP TRIGGER owned_fixture_fault");
  }

  private static void fault(Path folder, String mode) throws Exception {
    Path tested = folder.resolve("tested.db");
    Path control = folder.resolve("control.db");
    String expectedSnapshot;
    String expectedReceipt;
    try (var db = new Database(control.toString())) {
      fixture(db, mode);
      expectedReceipt = perform(db, mode);
      expectedSnapshot = snapshot(db);
    }
    try (var db = new Database(tested.toString())) {
      fixture(db, mode);
      String initial = snapshot(db);
      rejected(db, mode, initial);
      check(expectedReceipt.equals(perform(db, mode)), "retry receipt differs from ordinary control");
      check(expectedSnapshot.equals(snapshot(db)), "retry state differs from ordinary control");
    }
    try (var db = new Database(tested.toString())) {
      check(expectedSnapshot.equals(snapshot(db)), "closed/reopened ordinary state differs");
    }
    System.out.println("PASS ordinary receipt " + mode);
  }

  private static void normal(Path folder) throws Exception {
    try (var db = new Database(folder.resolve("normal.db").toString())) {
      fixture(db, "normal");
      var output = new StringBuilder();
      output.append(createContract(db, OWNER, ID, "EVENT", 3000, 1000));
      output.append(receipt(handleContractOp(db, OWNER, OP_CONTRACT_EXPIRED, ID, 3000)));
      output.append(receipt(handleContractOp(db, OWNER, OP_CONTRACT_REMOVE, ID, 3001)));
      for (long owner : new long[] {OWNER, OTHER}) {
        ordinaryLucky(db, owner, output);
      }
      output.append(luckyLeaderboard(db, false, 20));
      output.append(luckyLeaderboard(db, true, 20));
      output.append(receipt(handleServantOp(db, OWNER, OP_SERVANT_RIDE, 44, true, 2000)));
      output.append(receipt(handleServantOp(db, OWNER, OP_SERVANT_RIDE, 44, false, 2001)));
      output.append(snapshot(db));
      byte[] digest = MessageDigest.getInstance("SHA-256")
          .digest(output.toString().getBytes(StandardCharsets.UTF_8));
      System.out.println("NORMAL GAMEPLAY SHA " + HexFormat.of().formatHex(digest));
    }
  }

  private static void ordinaryLucky(Database db, long owner, StringBuilder output) throws Exception {
    output.append(receipt(handleLuckyOp(db, owner, OP_LUCKY_CHANGE_NUMBER, 17, 1100)));
    for (int index = 0; index < 4; index++) {
      output.append(receipt(handleLuckyOp(db, owner, OP_LUCKY_DRAW, 0, 1200 + index)));
      output.append(receipt(handleLuckyOp(db, owner, OP_LUCKY_DRAW_LANTERN, 0, 1300 + index)));
    }
    output.append(receipt(handleLuckyOp(db, owner, OP_LUCKY_FIX_AFFIX, 7, 1400)));
    output.append(receipt(handleLuckyOp(db, owner, OP_LUCKY_REROLL_AFFIX, 8, 1401)));
    output.append(receipt(handleLuckyOp(db, owner, OP_LUCKY_EVENT_EXPIRED, 0, 1500)));
  }

  public static void main(String[] args) throws Exception {
    Path folder = Files.createDirectory(Path.of(args[0]));
    if (args[1].equals("normal")) {
      normal(folder);
    } else {
      fault(folder, args[1]);
    }
  }
}
