// 【模块职责】单元测试 L080SellAuxCleanupGuard 的 6 表原子清理、角色隔离、缺表兼容、参数校验与事务回滚。
// 【上游入口与下游输出】独立创建临时 SQLite 库并直接调用 L080SellAuxCleanupGuard 静态方法，无外部资产依赖。
// 【线程模型与不变量】每个用例使用独立临时目录，结束时清理文件；验证删空目标实例且不波及相邻物品或他人数据。
// 【安全修改指南】扩展附属表清单变更时同步补齐本单测的 6 表夹具与断言。

package org.jfzr.redteam.guards;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class L080SellAuxCleanupGuardTest {
  private L080SellAuxCleanupGuardTest() {}

  public static void main(String[] args) throws Exception {
    int checks = 0;
    checks += testFullSixTableCleanupAndIsolation();
    checks += testMinimalAndPartialSchemaCompatibility();
    checks += testInvalidArgumentsRejected();
    checks += testRollbackAtomicity();
    System.out.println("PASS L080SellAuxCleanupGuardTest checks=" + checks);
  }

  private static int testFullSixTableCleanupAndIsolation() throws Exception {
    Path dir = Files.createTempDirectory("l080-guard-full-");
    try (Database db = openTempDb(dir); Connection conn = db.open()) {
      createAllSixExtendedTables(conn);
      seedExtendedRows(conn, 1L, 100L);
      seedExtendedRows(conn, 1L, 101L);
      seedExtendedRows(conn, 2L, 200L);

      require(L080SellAuxCleanupGuard.countOrphanAuxRows(conn, 100L) == 6L, "seed target=6");
      require(L080SellAuxCleanupGuard.countOrphanAuxRows(conn, 101L) == 6L, "seed neighbor=6");
      require(L080SellAuxCleanupGuard.countOrphanAuxRows(conn, 200L) == 6L, "seed other=6");

      int deleted;
      try (Statement tx = conn.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");
        deleted = L080SellAuxCleanupGuard.cleanupExtendedAuxRowsInTx(conn, 1L, 100L);
        tx.execute("COMMIT");
      }
      require(deleted == 6, "expected 6 rows deleted, got " + deleted);
      require(L080SellAuxCleanupGuard.countOrphanAuxRows(conn, 100L) == 0L, "target cleaned");
      require(L080SellAuxCleanupGuard.countOrphanAuxRows(conn, 101L) == 6L, "neighbor intact");
      require(L080SellAuxCleanupGuard.countOrphanAuxRows(conn, 200L) == 6L, "other char intact");

      int secondDeleted;
      try (Statement tx = conn.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");
        secondDeleted = L080SellAuxCleanupGuard.cleanupExtendedAuxRowsInTx(conn, 1L, 100L);
        tx.execute("COMMIT");
      }
      require(secondDeleted == 0, "idempotent second cleanup returns 0");
      return 8;
    } finally {
      cleanupDir(dir);
    }
  }

  private static int testMinimalAndPartialSchemaCompatibility() throws Exception {
    Path dir = Files.createTempDirectory("l080-guard-minimal-");
    try (Database db = openTempDb(dir); Connection conn = db.open()) {
      require(L080SellAuxCleanupGuard.countOrphanAuxRows(conn, 50L) == 0L, "empty db count=0");
      int zeroDeleted = L080SellAuxCleanupGuard.cleanupExtendedAuxRowsInTx(conn, 1L, 50L);
      require(zeroDeleted == 0, "empty db cleanup=0");

      try (Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE character_item_enchants ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
                + "inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
                + "enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, "
                + "applied_at INTEGER NOT NULL, UNIQUE(inventory_id, slot_index))");
        st.execute(
            "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,"
                + "enchant_id,scroll_item_id,applied_at) VALUES (1,50,0,'ENC_1','SCR_1',1000)");
      }
      require(L080SellAuxCleanupGuard.countOrphanAuxRows(conn, 50L) == 1L, "partial db count=1");
      int partialDeleted = L080SellAuxCleanupGuard.cleanupExtendedAuxRowsInTx(conn, 1L, 50L);
      require(partialDeleted == 1, "partial db cleanup=1");
      require(L080SellAuxCleanupGuard.countOrphanAuxRows(conn, 50L) == 0L, "partial db cleared");
      return 5;
    } finally {
      cleanupDir(dir);
    }
  }

  private static int testInvalidArgumentsRejected() throws Exception {
    Path dir = Files.createTempDirectory("l080-guard-args-");
    try (Database db = openTempDb(dir); Connection conn = db.open()) {
      expectIllegalArgument(() -> L080SellAuxCleanupGuard.cleanupExtendedAuxRowsInTx(null, 1L, 1L));
      expectIllegalArgument(() -> L080SellAuxCleanupGuard.cleanupExtendedAuxRowsInTx(conn, 0L, 1L));
      expectIllegalArgument(() -> L080SellAuxCleanupGuard.cleanupExtendedAuxRowsInTx(conn, 1L, 0L));
      expectIllegalArgument(() -> L080SellAuxCleanupGuard.countOrphanAuxRows(null, 1L));
      expectIllegalArgument(() -> L080SellAuxCleanupGuard.countOrphanAuxRows(conn, -5L));
      return 5;
    } finally {
      cleanupDir(dir);
    }
  }

  private static int testRollbackAtomicity() throws Exception {
    Path dir = Files.createTempDirectory("l080-guard-rollback-");
    try (Database db = openTempDb(dir); Connection conn = db.open()) {
      createAllSixExtendedTables(conn);
      seedExtendedRows(conn, 7L, 700L);
      try (Statement tx = conn.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");
        int deleted = L080SellAuxCleanupGuard.cleanupExtendedAuxRowsInTx(conn, 7L, 700L);
        require(deleted == 6, "deleted 6 inside tx");
        tx.execute("ROLLBACK");
      }
      require(L080SellAuxCleanupGuard.countOrphanAuxRows(conn, 700L) == 6L, "rollback restored 6");
      return 2;
    } finally {
      cleanupDir(dir);
    }
  }

  private static void createAllSixExtendedTables(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE character_item_enchants ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, "
              + "grade TEXT NOT NULL DEFAULT '', stat_key TEXT NOT NULL DEFAULT '', "
              + "increase_type TEXT NOT NULL DEFAULT 'PLUS', stat_value REAL NOT NULL DEFAULT 0.0, "
              + "relative_rate REAL NOT NULL DEFAULT 0.0, market_product_id INTEGER NOT NULL DEFAULT 0, "
              + "applied_at INTEGER NOT NULL, UNIQUE(inventory_id, slot_index))");
      st.execute(
          "CREATE TABLE p12_item_jewel_sockets ("
              + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "socket_count INTEGER NOT NULL DEFAULT 0, primary_socket_shape_id TEXT NOT NULL DEFAULT '', "
              + "secondary_socket_shape_id TEXT NOT NULL DEFAULT '', primary_jewel_id TEXT NOT NULL DEFAULT '', "
              + "secondary_jewel_id TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY (character_id, item_row_id))");
      st.execute(
          "CREATE TABLE p12_item_star_engrave ("
              + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "star_level INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY (character_id, item_row_id))");
      st.execute(
          "CREATE TABLE p12_item_star_engrave_pieces ("
              + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "piece_slot INTEGER NOT NULL, active INTEGER NOT NULL DEFAULT 0, "
              + "attempt_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY (character_id, item_row_id, piece_slot))");
      st.execute(
          "CREATE TABLE p12_base_status_state ("
              + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
              + "base_status_id TEXT NOT NULL, current_value REAL NOT NULL DEFAULT 0, "
              + "increase_steps INTEGER NOT NULL DEFAULT 0, override_count INTEGER NOT NULL DEFAULT 0, "
              + "block_expiration_ms INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY (character_id, instance_id))");
      st.execute(
          "CREATE TABLE p12_dice_reforge_state ("
              + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
              + "option_slot INTEGER NOT NULL, event_option_id TEXT NOT NULL, "
              + "reforge_count INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY (character_id, instance_id, option_slot))");
    }
  }

  private static void seedExtendedRows(Connection conn, long charId, long instanceId)
      throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
              + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at)"
              + " VALUES (" + charId + "," + instanceId + ",0,'ENC_ATK','SCROLL_ATK','RARE','ATK','PLUS',42.0,0.0,0,1700000)");
      st.execute(
          "INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,"
              + "primary_socket_shape_id,secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at)"
              + " VALUES (" + charId + "," + instanceId + ",1,'CIRCLE','','JEWEL_RED_1','',1700000)");
      st.execute(
          "INSERT INTO p12_item_star_engrave(character_id,item_row_id,star_level,updated_at)"
              + " VALUES (" + charId + "," + instanceId + ",3,1700000)");
      st.execute(
          "INSERT INTO p12_item_star_engrave_pieces(character_id,item_row_id,piece_slot,active,attempt_count,updated_at)"
              + " VALUES (" + charId + "," + instanceId + ",0,1,2,1700000)");
      st.execute(
          "INSERT INTO p12_base_status_state(character_id,instance_id,base_status_id,current_value,updated_at)"
              + " VALUES (" + charId + "," + instanceId + ",'BS_ATK',120.5,1700000)");
      st.execute(
          "INSERT INTO p12_dice_reforge_state(character_id,instance_id,option_slot,event_option_id,reforge_count,updated_at)"
              + " VALUES (" + charId + "," + instanceId + ",0,'DICE_CRIT',2,1700000)");
    }
  }

  private static Database openTempDb(Path dir) {
    return new Database(dir.resolve("guard-test.db").toString(), SoloBalance.from(new Properties()));
  }

  private static void cleanupDir(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.list(dir)) {
      for (Path p : stream.toList()) {
        Files.deleteIfExists(p);
      }
    }
    Files.deleteIfExists(dir);
  }

  @FunctionalInterface
  private interface SqlCall {
    void run() throws Exception;
  }

  private static void expectIllegalArgument(SqlCall call) throws Exception {
    try {
      call.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
