// 【模块职责】L067 实弹靶场测试：复现交易取消退回误绑漏洞，并验证 L067_TradeRefundBindGuard 防误绑守卫与旧库兼容降级。
// 【上游入口与下游输出】独立运行于隔离临时 SQLite 库，直接驱动 TradeTransactionService、TradeModels 与 L067_TradeRefundBindGuard。
// 【线程模型与不变量】所有测试数据均落盘至临时目录并在 finally 清理，不触碰真实存档与存量业务代码。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后使用 javac --release 21 编译并以 java 运行本类 main 入口。

package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.redteam.guards.L067_TradeRefundBindGuard;

public final class L067_TradeRefundBindFuzzTest {
  private static final String ITEM_ID = "Mat_EnhancementStone_01";
  private static final long ITEM_ROW_ID = 1001L;
  private static final int TAB_CONSUME = 1;
  private static final int MAX_STACK = 99;
  private static int checks;

  private L067_TradeRefundBindFuzzTest() {}

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  public static void main(String[] args) throws Exception {
    verifyBaselineCancelTradeBindPollution();
    verifyGuardExcludesBoundAndFallsBackToInsert();
    verifyGuardMergesOnlyIntoUnboundSlot();
    verifyLegacySchemaWithoutIsBoundColumn();
    verifyInvalidArgumentsRejected();
    System.out.println("PASS L067_TradeRefundBindFuzzTest checks=" + checks);
  }

  private static void verifyBaselineCancelTradeBindPollution() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-bind-baseline-");
    try (Database db = new Database(dir.resolve("baseline.db").toString(), SoloBalance.VANILLA)) {
      seedBaseSchema(db, true);
      insertStackRow(db, 1L, 0, 5001L, 5, 1);
      insertStackRow(db, 1L, 1, 5002L, 10, 0);

      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, session.tradeId(), TAB_CONSUME, 1, 10, 5002L);
      trade.cancelTrade(1L, session.tradeId());

      try (Connection conn = db.open()) {
        int[] stats = queryBindStats(conn, 1L, ITEM_ID);
        check(stats[0] == 1, "基线复现：取消交易后应被合并为 1 行，actual rows=" + stats[0]);
        check(stats[1] == 15, "基线复现：已绑定槽位数量被污染为 15，actual bound=" + stats[1]);
        check(stats[2] == 0, "基线复现：未绑定数量归零，actual unbound=" + stats[2]);
        expectIllegalState(
            () -> L067_TradeRefundBindGuard.assertNoBindPollution(conn, 1L, ITEM_ID, 5, 10),
            "守卫断言必须捕获基线误绑污染（bound=15, unbound=0 != expected 5/10）");
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void verifyGuardExcludesBoundAndFallsBackToInsert() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-bind-fallback-");
    try (Database db = new Database(dir.resolve("fallback.db").toString(), SoloBalance.VANILLA)) {
      seedBaseSchema(db, true);
      insertStackRow(db, 1L, 0, 6001L, 5, 1);

      EscrowedItemSpec restored =
          new EscrowedItemSpec(
              6002L, 6002L, ITEM_ID, ITEM_ROW_ID, "LOW", 0.0, 10, 0, "", TAB_CONSUME, 1);
      try (Connection conn = db.open()) {
        List<long[]> targets =
            L067_TradeRefundBindGuard.findUnboundMergeTargets(
                conn,
                1L,
                restored.tab(),
                restored.itemId(),
                restored.itemRowId(),
                restored.grade(),
                restored.optionChoice(),
                MAX_STACK,
                restored.originUid(),
                restored.originSlot());
        check(targets.isEmpty(), "守卫必须严格排除 is_bound=1 槽位，actual targets=" + targets.size());

        TradeModels.insertRestoredItem(conn, 1L, restored);
        int[] stats = queryBindStats(conn, 1L, ITEM_ID);
        check(stats[0] == 2, "无可用未绑定合并目标时必须独立插入新槽，actual rows=" + stats[0]);
        check(stats[1] == 5, "原绑定槽位数量保持 5，actual bound=" + stats[1]);
        check(stats[2] == 10, "退回未绑定堆叠保持 10 且未误绑，actual unbound=" + stats[2]);
        L067_TradeRefundBindGuard.assertNoBindPollution(conn, 1L, ITEM_ID, 5, 10);
        checks++;
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void verifyGuardMergesOnlyIntoUnboundSlot() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-bind-unbound-");
    try (Database db = new Database(dir.resolve("unbound.db").toString(), SoloBalance.VANILLA)) {
      seedBaseSchema(db, true);
      insertStackRow(db, 1L, 0, 7001L, 5, 1);
      insertStackRow(db, 1L, 2, 7002L, 7, 0);

      try (Connection conn = db.open()) {
        long unboundRowId = queryRowIdBySlot(conn, 1L, 2);
        List<long[]> targets =
            L067_TradeRefundBindGuard.findUnboundMergeTargets(
                conn, 1L, TAB_CONSUME, ITEM_ID, ITEM_ROW_ID, "LOW", "", MAX_STACK, 7003L, 1);
        check(targets.size() == 1, "仅应返回 1 个未绑定目标槽，actual=" + targets.size());
        check(
            targets.get(0)[0] == unboundRowId,
            "唯一目标槽必须为未绑定槽位 rowId=" + unboundRowId + ", actual=" + targets.get(0)[0]);
        check(targets.get(0)[1] == 7L, "未绑定目标槽当前堆叠应为 7，actual=" + targets.get(0)[1]);

        try (PreparedStatement update =
            conn.prepareStatement(
                "UPDATE character_inventory SET stack_count=stack_count+? WHERE id=?")) {
          update.setInt(1, 10);
          update.setLong(2, targets.get(0)[0]);
          check(update.executeUpdate() == 1, "向未绑定目标槽合并 10 个堆叠成功");
        }
        L067_TradeRefundBindGuard.assertNoBindPollution(conn, 1L, ITEM_ID, 5, 17);
        checks++;
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void verifyLegacySchemaWithoutIsBoundColumn() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-bind-legacy-");
    try (Database db = new Database(dir.resolve("legacy.db").toString(), SoloBalance.VANILLA)) {
      seedBaseSchema(db, false);
      insertLegacyStackRow(db, 1L, 0, 8001L, 5);

      try (Connection conn = db.open()) {
        boolean hasCol = TradeModels.columnExists(conn, "character_inventory", "is_bound");
        check(!hasCol, "旧库表应确实缺少 is_bound 列");
        List<long[]> targets =
            L067_TradeRefundBindGuard.findUnboundMergeTargets(
                conn, 1L, TAB_CONSUME, ITEM_ID, ITEM_ROW_ID, "LOW", "", MAX_STACK, 8002L, 1);
        check(targets.size() == 1, "缺少 is_bound 列时应平滑降级返回原过滤目标，actual=" + targets.size());
        check(targets.get(0)[1] == 5L, "降级返回目标堆叠应为 5，actual=" + targets.get(0)[1]);
        L067_TradeRefundBindGuard.assertNoBindPollution(conn, 1L, ITEM_ID, 0, 5);
        checks++;
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void verifyInvalidArgumentsRejected() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-bind-invalid-");
    try (Database db = new Database(dir.resolve("invalid.db").toString(), SoloBalance.VANILLA)) {
      seedBaseSchema(db, true);
      try (Connection conn = db.open()) {
        expectIllegalArgument(
            () ->
                L067_TradeRefundBindGuard.findUnboundMergeTargets(
                    null, 1L, TAB_CONSUME, ITEM_ID, ITEM_ROW_ID, "LOW", "", MAX_STACK, 1L, 0),
            "空连接必须拒绝");
        expectIllegalArgument(
            () ->
                L067_TradeRefundBindGuard.findUnboundMergeTargets(
                    conn, 0L, TAB_CONSUME, ITEM_ID, ITEM_ROW_ID, "LOW", "", MAX_STACK, 1L, 0),
            "非正 ownerId 必须拒绝");
        expectIllegalArgument(
            () ->
                L067_TradeRefundBindGuard.findUnboundMergeTargets(
                    conn, 1L, -1, ITEM_ID, ITEM_ROW_ID, "LOW", "", MAX_STACK, 1L, 0),
            "负数 tab 必须拒绝");
        expectIllegalArgument(
            () ->
                L067_TradeRefundBindGuard.findUnboundMergeTargets(
                    conn, 1L, TAB_CONSUME, " ", ITEM_ROW_ID, "LOW", "", MAX_STACK, 1L, 0),
            "空白 itemId 必须拒绝");
        List<long[]> nonStackable =
            L067_TradeRefundBindGuard.findUnboundMergeTargets(
                conn, 1L, TAB_CONSUME, ITEM_ID, ITEM_ROW_ID, "LOW", "", 1, 1L, 0);
        check(nonStackable.isEmpty(), "maxStack<=1 应直接返回空列表");
        expectIllegalArgument(
            () -> L067_TradeRefundBindGuard.assertNoBindPollution(conn, 1L, ITEM_ID, -1, 0),
            "负数预期绑定数量必须拒绝");
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void seedBaseSchema(Database db, boolean withIsBound) throws Exception {
    String isBoundCol = withIsBound ? ", is_bound INTEGER DEFAULT 0" : "";
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, "
              + "gold INTEGER, dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, gold, dia, level, delete_at) VALUES "
              + "(1, 1001, 'Alice', 5000, 1000, 60, NULL),"
              + "(2, 2002, 'Bob', 5000, 1000, 60, NULL)");
      st.execute(
          "CREATE TABLE ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, "
              + "MarketCategory TEXT, ItemLevel INTEGER DEFAULT 60, Grade TEXT DEFAULT 'LOW', "
              + "MaxStackCount INTEGER DEFAULT 99)");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, BindType, InventoryTab, MarketCategory, ItemLevel, Grade, MaxStackCount) "
              + "VALUES (1001, '"
              + ITEM_ID
              + "', 'NONE', 'CONSUME_TAB', '030101', 60, 'LOW', 99)");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, "
              + "slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, "
              + "item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, "
              + "stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, "
              + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT"
              + isBoundCol
              + ")");
    }
  }

  private static void insertStackRow(
      Database db, long ownerId, int slotIndex, long serial, int stackCount, int isBound)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory("
                    + "character_id, slot_key, slot_index, item_serial, item_serial_hi, "
                    + "item_id, item_row_id, grade, durability, stack_count, equipped, tab, "
                    + "enhance_level, option_choice, is_bound) "
                    + "VALUES(?,?,?,?,0,?,?, 'LOW', 0.0, ?, 0, ?, 0, '', ?)")) {
      ps.setLong(1, ownerId);
      ps.setInt(2, slotIndex + 1);
      ps.setInt(3, slotIndex);
      ps.setLong(4, serial);
      ps.setString(5, ITEM_ID);
      ps.setLong(6, ITEM_ROW_ID);
      ps.setInt(7, stackCount);
      ps.setInt(8, TAB_CONSUME);
      ps.setInt(9, isBound);
      ps.executeUpdate();
    }
  }

  private static void insertLegacyStackRow(
      Database db, long ownerId, int slotIndex, long serial, int stackCount) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory("
                    + "character_id, slot_key, slot_index, item_serial, item_serial_hi, "
                    + "item_id, item_row_id, grade, durability, stack_count, equipped, tab, "
                    + "enhance_level, option_choice) "
                    + "VALUES(?,?,?,?,0,?,?, 'LOW', 0.0, ?, 0, ?, 0, '')")) {
      ps.setLong(1, ownerId);
      ps.setInt(2, slotIndex + 1);
      ps.setInt(3, slotIndex);
      ps.setLong(4, serial);
      ps.setString(5, ITEM_ID);
      ps.setLong(6, ITEM_ROW_ID);
      ps.setInt(7, stackCount);
      ps.setInt(8, TAB_CONSUME);
      ps.executeUpdate();
    }
  }

  private static int[] queryBindStats(Connection conn, long ownerId, String itemId)
      throws Exception {
    String sql =
        "SELECT COUNT(*), "
            + "COALESCE(SUM(CASE WHEN COALESCE(is_bound, 0) != 0 THEN stack_count ELSE 0 END), 0), "
            + "COALESCE(SUM(CASE WHEN COALESCE(is_bound, 0) = 0 THEN stack_count ELSE 0 END), 0) "
            + "FROM character_inventory WHERE character_id=? AND item_id=? AND equipped=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return new int[] {rs.getInt(1), rs.getInt(2), rs.getInt(3)};
      }
    }
  }

  private static long queryRowIdBySlot(Connection conn, long ownerId, int slotIndex)
      throws Exception {
    String sql =
        "SELECT id FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, TAB_CONSUME);
      ps.setInt(3, slotIndex);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "应查到槽位 " + slotIndex + " 的记录");
        return rs.getLong(1);
      }
    }
  }

  private static void expectIllegalState(ThrowingAction action, String reason) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      checks++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError(reason + " (unexpected " + unexpected + ")", unexpected);
    }
    throw new AssertionError("Expected IllegalStateException: " + reason);
  }

  private static void expectIllegalArgument(ThrowingAction action, String reason) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      checks++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError(reason + " (unexpected " + unexpected + ")", unexpected);
    }
    throw new AssertionError("Expected IllegalArgumentException: " + reason);
  }

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + reason);
    }
    checks++;
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
