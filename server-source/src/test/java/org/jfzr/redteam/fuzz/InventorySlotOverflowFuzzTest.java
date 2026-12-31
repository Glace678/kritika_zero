/* 【模块职责】复现跨容器幽灵 UID 撞号漏洞并回归验证 L062_SerialMonotonicGuard 单调分配与 32 位上界保护。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中构造 7 张库存/托管/回收表，验证绕过路径撞号与守卫胶囊零冲突。
 * 【线程模型与不变量】单进程独占 /tmp 临时库并在 WriteTxn（BEGIN IMMEDIATE）内复用同连接，不触碰真实存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L062_SerialMonotonicGuard 或 InventorySerialAllocator 后须用 javac+java 运行本测试。
 */

package org.jfzr.redteam.fuzz;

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
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L062_SerialMonotonicGuard;

public final class InventorySlotOverflowFuzzTest {
  private static final long MAX_LOW = L062_SerialMonotonicGuard.MAX_LOW_SERIAL;

  private InventorySlotOverflowFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l062-serial-guard-");
    try {
      int checks = 0;
      checks += verifyGhostUidCollisionAndMailFloor(tempDir.resolve("mail-floor.db"));
      checks += verifyCrossContainerSevenTableMonotonicity(tempDir.resolve("seven-tables.db"));
      checks += verifyUpperBoundFailClosedNoWrap(tempDir.resolve("upper-bound.db"));
      checks += verifySecondaryAssertionAndTxRollback(tempDir.resolve("rollback-guard.db"));
      System.out.printf("PASS InventorySlotOverflowFuzzTest checks=%d%n", checks);
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static int verifyGhostUidCollisionAndMailFloor(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()));
        Connection conn = db.open()) {
      createSevenTables(conn);
      exec(conn, "INSERT INTO character_inventory(item_serial, item_serial_hi) VALUES(10, 0)");
      exec(conn, "INSERT INTO mail_attachments(item_uid, state) VALUES(500, 'HELD')");

      long bypassSerial = queryScalar(conn, "SELECT COALESCE(MAX(item_serial), 0) + 1 FROM character_inventory");
      require(bypassSerial == 11L, "bypass SQL should reproduce stale serial 11, got " + bypassSerial);

      long first;
      long second;
      try (var tx = new WriteTxn(conn)) {
        first = L062_SerialMonotonicGuard.allocateSafeLowSerialInTx(conn);
        second = L062_SerialMonotonicGuard.allocateSafeLowSerialInTx(conn);
        exec(conn, "INSERT INTO character_inventory(item_serial, item_serial_hi) VALUES(?, 0)", first);
        exec(conn, "INSERT INTO character_inventory(item_serial, item_serial_hi) VALUES(?, 0)", second);
        tx.commit();
      }
      require(first == 501L, "guard must honor mail_attachments UID 500 and return 501, got " + first);
      require(second == 502L, "guard must allocate monotonic 502, got " + second);
      long persistedNext = queryScalar(conn, "SELECT next_serial FROM item_serial_seq WHERE id=1");
      require(persistedNext == 503L, "item_serial_seq must persist 503, got " + persistedNext);
      return 4;
    }
  }

  private static int verifyCrossContainerSevenTableMonotonicity(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()));
        Connection conn = db.open()) {
      createSevenTables(conn);
      exec(conn, "INSERT INTO character_inventory(item_serial, item_serial_hi) VALUES(10, 0), (?, 1)", MAX_LOW);

      exec(conn, "INSERT INTO mail_attachments(item_uid, state) VALUES(500, 'HELD'), (?, 'HELD')",
          (1L << 32) | MAX_LOW);
      require(allocateInTx(conn) == 501L, "mail_attachments high-water mark must produce 501");

      exec(conn, "INSERT INTO trade_escrow_items(item_uid, state) VALUES(600, 'HELD')");
      require(allocateInTx(conn) == 601L, "trade_escrow_items high-water mark must produce 601");

      exec(conn, "INSERT INTO auction_listings(item_uid, status) VALUES(700, 'ACTIVE')");
      require(allocateInTx(conn) == 701L, "auction_listings high-water mark must produce 701");

      exec(conn, "INSERT INTO p14_salvage_recovery(item_serial, item_serial_hi) VALUES(800, 0), (?, 2)", MAX_LOW);
      require(allocateInTx(conn) == 801L, "p14_salvage_recovery high-water mark must produce 801");

      exec(conn, "INSERT INTO track2_merchant_sale(was_full, serial_lo, serial_hi) VALUES(1, 900, 0), (0, 999, 0)");
      require(allocateInTx(conn) == 901L, "track2_merchant_sale was_full=1 must produce 901");

      exec(conn, "INSERT INTO economy_auction_escrow(oid, item_uid) VALUES(1, 1000)");
      require(allocateInTx(conn) == 1001L, "economy_auction_escrow high-water mark must produce 1001");
      return 6;
    }
  }

  private static int verifyUpperBoundFailClosedNoWrap(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()));
        Connection conn = db.open()) {
      createSevenTables(conn);
      exec(conn, "INSERT INTO character_inventory(item_serial, item_serial_hi) VALUES(10, 0)");
      require(allocateInTx(conn) == 11L, "initial allocation must return 11");

      exec(conn, "UPDATE item_serial_seq SET next_serial=? WHERE id=1", MAX_LOW);
      long boundary = allocateInTx(conn);
      require(boundary == MAX_LOW, "expected exact 0xFFFFFFFFL boundary allocation, got " + boundary);

      assertThrowsIllegalArgument(() -> allocateInTx(conn), "Inventory serial limit");
      long afterLimit = queryScalar(conn, "SELECT next_serial FROM item_serial_seq WHERE id=1");
      require(afterLimit == MAX_LOW + 1L, "sequence must stay at 0x100000000L without wrap, got " + afterLimit);

      exec(conn, "UPDATE item_serial_seq SET next_serial=100 WHERE id=1");
      exec(conn, "INSERT INTO mail_attachments(item_uid, state) VALUES(?, 'HELD')", MAX_LOW);
      assertThrowsIllegalArgument(() -> allocateInTx(conn), "Inventory serial limit");
      return 5;
    }
  }

  private static int verifySecondaryAssertionAndTxRollback(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()));
        Connection conn = db.open()) {
      createSevenTables(conn);
      exec(conn, "INSERT INTO character_inventory(item_serial, item_serial_hi) VALUES(10, 0)");
      exec(conn, "INSERT INTO trade_escrow_items(item_uid, state) VALUES(500, 'HELD')");

      assertThrowsIllegalArgument(() -> L062_SerialMonotonicGuard.allocateSafeLowSerialInTx(null), "must not be null");
      assertThrowsIllegalState(() -> L062_SerialMonotonicGuard.verifySafeLowSerial(conn, 0L), "out of 32-bit bounds");
      assertThrowsIllegalState(
          () -> L062_SerialMonotonicGuard.verifySafeLowSerial(conn, MAX_LOW + 1L), "out of 32-bit bounds");
      assertThrowsIllegalState(
          () -> L062_SerialMonotonicGuard.verifySafeLowSerial(conn, 500L), "Cross-container UID collision");
      L062_SerialMonotonicGuard.verifySafeLowSerial(conn, 501L);

      long beforeRollback = allocateInTx(conn);
      require(beforeRollback == 501L, "committed allocation must be 501, got " + beforeRollback);
      try (var tx = new WriteTxn(conn)) {
        long rolledBack = L062_SerialMonotonicGuard.allocateSafeLowSerialInTx(conn);
        require(rolledBack == 502L, "in-tx allocation before rollback must be 502, got " + rolledBack);
        tx.rollback();
      }
      long afterRollback = allocateInTx(conn);
      require(afterRollback == 502L, "rolled-back serial must not leak gaps, got " + afterRollback);
      return 7;
    }
  }

  private static long allocateInTx(Connection conn) throws SQLException {
    try (var tx = new WriteTxn(conn)) {
      long serial = L062_SerialMonotonicGuard.allocateSafeLowSerialInTx(conn);
      tx.commit();
      return serial;
    }
  }

  private static void createSevenTables(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute("""
          CREATE TABLE character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER DEFAULT 0
          )
          """);
      stmt.execute("""
          CREATE TABLE p14_salvage_recovery(
            ticket INTEGER PRIMARY KEY AUTOINCREMENT,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER DEFAULT 0
          )
          """);
      stmt.execute("""
          CREATE TABLE economy_auction_escrow(
            oid INTEGER PRIMARY KEY,
            item_uid INTEGER NOT NULL UNIQUE
          )
          """);
      stmt.execute("""
          CREATE TABLE mail_attachments(
            attach_id INTEGER PRIMARY KEY AUTOINCREMENT,
            item_uid INTEGER NOT NULL,
            state TEXT NOT NULL
          )
          """);
      stmt.execute("""
          CREATE TABLE trade_escrow_items(
            escrow_id INTEGER PRIMARY KEY AUTOINCREMENT,
            item_uid INTEGER NOT NULL,
            state TEXT NOT NULL
          )
          """);
      stmt.execute("""
          CREATE TABLE auction_listings(
            listing_id INTEGER PRIMARY KEY AUTOINCREMENT,
            item_uid INTEGER NOT NULL,
            status TEXT NOT NULL
          )
          """);
      stmt.execute("""
          CREATE TABLE track2_merchant_sale(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            was_full INTEGER NOT NULL,
            serial_lo INTEGER NOT NULL,
            serial_hi INTEGER DEFAULT 0
          )
          """);
    }
  }

  private static void exec(Connection conn, String sql, Object... params) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        stmt.setObject(i + 1, params[i]);
      }
      stmt.executeUpdate();
    }
  }

  private static long queryScalar(Connection conn, String sql) throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rows = stmt.executeQuery(sql)) {
      require(rows.next(), "scalar query returned no rows: " + sql);
      return rows.getLong(1);
    }
  }

  private static void assertThrowsIllegalArgument(SqlAction action, String expectedPart) throws Exception {
    try {
      action.run();
      throw new AssertionError("Expected IllegalArgumentException containing: " + expectedPart);
    } catch (IllegalArgumentException expected) {
      String message = expected.getMessage();
      require(message != null && message.contains(expectedPart), "unexpected message: " + message);
    }
  }

  private static void assertThrowsIllegalState(SqlAction action, String expectedPart) throws Exception {
    try {
      action.run();
      throw new AssertionError("Expected IllegalStateException containing: " + expectedPart);
    } catch (IllegalStateException expected) {
      String message = expected.getMessage();
      require(message != null && message.contains(expectedPart), "unexpected message: " + message);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws Exception;
  }
}
