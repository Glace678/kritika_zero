/* 【模块职责】验证 StockInventoryTransactions 收拢至 InventorySerialAllocator 后的拆分号段隔离、重启防复分配与耗尽拒绝契约。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中联合驱动 TradeModels.allocateSplitUid 与 StockInventoryTransactions.grantInventoryItemInTx。
 * 【线程模型与不变量】单进程独占临时数据库并在退出时清理；所有写入均在 WriteTxn 写事务内完成。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 StockInventoryTransactions 或 InventorySerialAllocator 后须用 javac+java 重跑本回归。
 */

package org.jfzr.feature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

public final class StockInventorySerialAllocatorRegression {
  private static final long EXPECTED_SPLIT_FIRST = 0x5000000000000001L;
  private static final long EXPECTED_SPLIT_SECOND = 0x5000000000000002L;

  private StockInventorySerialAllocatorRegression() {}

  public static void main(String[] args) throws Exception {
    int checks = 0;
    checks += verifySplitThenGrantThenSplitNoCollision();
    checks += verifyRestartGrantRespectsSalvageAndMerchantSale();
    checks += verifyExhaustedUidSpaceThrowsBusinessRejection();
    System.out.printf("PASS StockInventorySerialAllocatorRegression checks=%d%n", checks);
  }

  private static int verifySplitThenGrantThenSplitNoCollision() throws Exception {
    Path dir = Files.createTempDirectory("stock-uid-split-");
    try (Database db = openDb(dir); Connection conn = db.open()) {
      createInventorySchema(conn);
      long splitFirst;
      long grantedUid;
      long splitSecond;
      try (var tx = new WriteTxn(conn)) {
        splitFirst = TradeModels.allocateSplitUid(conn);
        require(splitFirst == EXPECTED_SPLIT_FIRST, "首次拆分 UID 错误: " + splitFirst);
        insertRawInventoryRow(conn, 1, 0, splitFirst, "Potion_Stack");
        grantedUid = StockInventoryTransactions.grantInventoryItemInTx(
            conn, 1, "Jewel_Tier_1", 101L, "RARE", 1);
        splitSecond = TradeModels.allocateSplitUid(conn);
        tx.commit();
      }
      require(grantedUid > 0L && grantedUid <= InventorySerialAllocator.MAX_LOW_SERIAL,
          "发奖 UID 必须位于低 32 位区间，实际=" + grantedUid);
      require(grantedUid < InventorySerialAllocator.SPLIT_UID_FLOOR_GUARD,
          "发奖 UID 不得越界进入拆分号段，实际=" + grantedUid);
      require(splitSecond == EXPECTED_SPLIT_SECOND, "二次拆分 UID 错误: " + splitSecond);
      require(splitFirst != grantedUid && splitSecond != grantedUid && splitFirst != splitSecond,
          "三次分配结果必须互不冲突");
      long storedHi = queryLong(conn,
          "SELECT item_serial_hi FROM character_inventory WHERE item_id='Jewel_Tier_1'");
      require(storedHi == 0L, "发奖写入 character_inventory 的 item_serial_hi 必须为 0");
      return 6;
    } finally {
      deleteTree(dir);
    }
  }

  private static int verifyRestartGrantRespectsSalvageAndMerchantSale() throws Exception {
    Path dir = Files.createTempDirectory("stock-uid-restart-");
    try {
      try (Database db = openDb(dir); Connection conn = db.open()) {
        createInventorySchema(conn);
        createSalvageAndMerchantTables(conn);
        exec(conn, "INSERT INTO p14_salvage_recovery(item_serial, item_serial_hi) VALUES(70000, 0)");
        exec(conn,
            "INSERT INTO track2_merchant_sale(was_full, serial_hi, serial_lo) VALUES(1, 0, 85000)");
      }
      // 模拟服务端重启：重新打开数据库连接，不依赖任何进程内序列状态
      long grantedAfterRestart;
      try (Database db = openDb(dir); Connection conn = db.open()) {
        try (var tx = new WriteTxn(conn)) {
          grantedAfterRestart = StockInventoryTransactions.grantInventoryItemInTx(
              conn, 1, "P12_Pet_Fox", 201L, "EPIC", 1);
          tx.commit();
        }
        require(grantedAfterRestart == 85_001L,
            "重启发奖 UID 应严格高于回收仓与回购表最大值 85000，实际=" + grantedAfterRestart);
        require(queryLong(conn, "SELECT next_serial FROM item_serial_seq WHERE id=1") == 85_002L,
            "item_serial_seq 必须持久化推进至 85002");
        exec(conn, "DELETE FROM character_inventory");
      }
      // 再次重启且背包已空，验证 item_serial_seq 阻止复用 85001
      try (Database db = openDb(dir); Connection conn = db.open()) {
        long grantedSecondRestart;
        try (var tx = new WriteTxn(conn)) {
          grantedSecondRestart = StockInventoryTransactions.grantInventoryItemInTx(
              conn, 1, "P12_Pet_Cat", 202L, "EPIC", 1);
          tx.commit();
        }
        require(grantedSecondRestart == 85_002L,
            "二次重启发奖应基于持久化 item_serial_seq 分配 85002，实际=" + grantedSecondRestart);
      }
      return 3;
    } finally {
      deleteTree(dir);
    }
  }

  private static int verifyExhaustedUidSpaceThrowsBusinessRejection() throws Exception {
    Path dir = Files.createTempDirectory("stock-uid-exhausted-");
    try (Database db = openDb(dir); Connection conn = db.open()) {
      createInventorySchema(conn);
      try (var tx = new WriteTxn(conn)) {
        InventorySerialAllocator.ensureSchema(conn);
        exec(conn, "UPDATE item_serial_seq SET next_serial=? WHERE id=1",
            InventorySerialAllocator.MAX_LOW_SERIAL + 1L);
        tx.commit();
      }
      boolean rejected = false;
      try (var tx = new WriteTxn(conn)) {
        StockInventoryTransactions.grantInventoryItemInTx(conn, 1, "Jewel_Tier_2", 102L, "RARE", 1);
        tx.commit();
      } catch (BusinessRejectionException expected) {
        require("Inventory UID space exhausted".equals(expected.getMessage()),
            "耗尽异常消息不匹配: " + expected.getMessage());
        rejected = true;
      }
      require(rejected, "低位序列耗尽时必须抛出 BusinessRejectionException");
      return 2;
    } finally {
      deleteTree(dir);
    }
  }

  private static Database openDb(Path dir) {
    return new Database(dir.resolve("stock.db").toString(), SoloBalance.from(new Properties()));
  }

  private static void createInventorySchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("""
          CREATE TABLE character_inventory (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL,
            slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER NOT NULL DEFAULT 0,
            item_id TEXT NOT NULL,
            item_row_id INTEGER NOT NULL,
            grade TEXT NOT NULL,
            durability REAL NOT NULL,
            stack_count INTEGER NOT NULL,
            equipped INTEGER NOT NULL DEFAULT 0,
            tab INTEGER NOT NULL DEFAULT 0
          )
          """);
    }
  }

  private static void createSalvageAndMerchantTables(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("""
          CREATE TABLE p14_salvage_recovery (
            ticket INTEGER PRIMARY KEY AUTOINCREMENT,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER NOT NULL DEFAULT 0
          )
          """);
      st.execute("""
          CREATE TABLE track2_merchant_sale (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            was_full INTEGER NOT NULL,
            serial_hi INTEGER NOT NULL DEFAULT 0,
            serial_lo INTEGER NOT NULL
          )
          """);
    }
  }

  private static void insertRawInventoryRow(
      Connection conn, int characterId, int slot, long uid, String itemId) throws SQLException {
    long lo = uid & 0xFFFFFFFFL;
    long hi = (uid >>> 32) & 0xFFFFFFFFL;
    exec(conn,
        "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, "
            + "item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped, tab) "
            + "VALUES(?, ?, ?, ?, ?, ?, 1, 'NORMAL', 100.0, 5, 0, 0)",
        characterId, 1000 + slot, slot, lo, hi, itemId);
  }

  private static void exec(Connection conn, String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      ps.executeUpdate();
    }
  }

  private static long queryLong(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      require(rs.next(), "查询无结果: " + sql);
      return rs.getLong(1);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
