/* 【模块职责】验证 InventoryActionDao.consumeInventoryStackInTx 的页签白名单、容量上界与过期时间守卫。
 * 【上游入口与下游输出】独立创建完整 Schema 与最小夹具临时 SQLite 库，直接调用 consumeInventoryStackInTx 并核验库存表。
 * 【线程模型与不变量】单线程隔离临时库运行；每次拒单后目标行数量与存在性零变化，合法未过期/永久物品精确扣减。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 InventoryActionDao 或 InventoryCapacityDao 后运行本回归验证边界守恒。
 */

package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.WriteTxn;

public final class InventoryConsumeStackGuardsRegression {
  private static int checks;

  private InventoryConsumeStackGuardsRegression() {}

  public static void main(String[] args) throws Exception {
    verifyFullSchemaGuards();
    verifyMinimalFixtureFallback();
    System.out.println("PASS InventoryConsumeStackGuardsRegression checks=" + checks);
  }

  private static void verifyFullSchemaGuards() throws Exception {
    Path dir = Files.createTempDirectory("inv-consume-guards-full-");
    Path dbPath = dir.resolve("full.db");
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db);
      verifyPendingAndUnknownTabsRejected(db);
      verifyOutOfCapacitySlotRejected(db);
      verifyExpiredItemRejected(db);
      verifyValidItemsConsumed(db);
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyPendingAndUnknownTabsRejected(Database db) throws Exception {
    expectRejected(db, 1, 99, 0, 1, "PENDING tab rejected");
    check(readStackCount(db, 101L) == 5, "PENDING tab row untouched");
    expectRejected(db, 1, 77, 0, 1, "unknown tab rejected");
    check(readStackCount(db, 102L) == 4, "unknown tab row untouched");
  }

  private static void verifyOutOfCapacitySlotRejected(Database db) throws Exception {
    // Character 1 is level 1 with no paid expansion -> capacity is 24 (slots 0..23).
    expectRejected(db, 1, 1, 24, 1, "slot == capacity rejected");
    check(readStackCount(db, 103L) == 3, "out-of-capacity slot 24 untouched");
    expectRejected(db, 1, 1, 30, 1, "slot > capacity rejected");
    check(readStackCount(db, 104L) == 2, "out-of-capacity slot 30 untouched");
  }

  private static void verifyExpiredItemRejected(Database db) throws Exception {
    expectRejected(db, 1, 1, 2, 1, "expired item rejected");
    check(readStackCount(db, 105L) == 3, "expired item stack untouched");
  }

  private static void verifyValidItemsConsumed(Database db) throws Exception {
    // 1. Future expire_time item: partial consume 3 -> 2
    InventoryActionDao.ConsumedItem futureConsumed = consumeInTx(db, 1, 1, 0, 1);
    check(futureConsumed.rowId() == 106L, "future item rowId matches");
    check(futureConsumed.remaining() == 2, "future item remaining == 2");
    check(readStackCount(db, 106L) == 2, "future item DB stack == 2");

    // 2. NULL expire_time permanent item: full consume 1 -> deleted
    InventoryActionDao.ConsumedItem nullConsumed = consumeInTx(db, 1, 1, 1, 1);
    check(nullConsumed.rowId() == 107L, "permanent NULL item rowId matches");
    check(nullConsumed.remaining() == 0, "permanent NULL item remaining == 0");
    check(readStackCount(db, 107L) == -1, "permanent NULL item row deleted");

    // 3. Empty-string expire_time permanent item at max valid slot (23 < 24): partial consume 2 -> 1
    InventoryActionDao.ConsumedItem emptyConsumed = consumeInTx(db, 1, 1, 23, 1);
    check(emptyConsumed.rowId() == 108L, "permanent empty-string item rowId matches");
    check(emptyConsumed.remaining() == 1, "permanent empty-string item remaining == 1");
    check(readStackCount(db, 108L) == 1, "permanent empty-string item DB stack == 1");
  }

  private static void verifyMinimalFixtureFallback() throws Exception {
    Path dir = Files.createTempDirectory("inv-consume-guards-min-");
    Path dbPath = dir.resolve("minimal.db");
    try (Database db = new Database(dbPath.toString())) {
      exec(
          db,
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
              + "tab INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, "
              + "equipped INTEGER NOT NULL DEFAULT 0)");
      int outSlot = FeatureConfig.INVENTORY_CAP;
      exec(
          db,
          "INSERT INTO character_inventory(id, character_id, tab, slot_index, item_id, stack_count, equipped) "
              + "VALUES (201, 1, 1, 9, 'Scroll_Ok', 2, 0), "
              + "(202, 1, 1, " + outSlot + ", 'Scroll_Out', 2, 0)");

      expectRejected(db, 1, 1, outSlot, 1, "minimal fixture slot >= INVENTORY_CAP rejected");
      check(readStackCount(db, 202L) == 2, "minimal fixture out-of-cap row untouched");

      InventoryActionDao.ConsumedItem ok = consumeInTx(db, 1, 1, 9, 1);
      check(ok.rowId() == 201L && ok.remaining() == 1, "minimal fixture valid slot consumed");
      check(readStackCount(db, 201L) == 1, "minimal fixture DB stack == 1");
    } finally {
      deleteTree(dir);
    }
  }

  private static void seedFullSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 1)");
    exec(
        db,
        "CREATE TABLE character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE inventory_tab_map("
            + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL)");
    exec(
        db,
        "CREATE TABLE InventoryExtendLevelInfo("
            + "ExpandLevel INTEGER NOT NULL, SlotSize INTEGER NOT NULL, "
            + "CashInventoryNumber INTEGER NOT NULL, src_file TEXT NOT NULL)");
    exec(
        db,
        "CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
            + "tab INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
            + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, "
            + "equipped INTEGER NOT NULL DEFAULT 0, expire_time TEXT)");

    exec(db, "INSERT INTO game_character(id, level) VALUES (1, 1)");
    exec(
        db,
        "INSERT INTO inventory_tab_map(tab_value, scope, code) VALUES "
            + "(1, 'ROLE', 'CONSUME_TAB'), "
            + "(99, 'ROLE', 'PENDING')");
    exec(
        db,
        "INSERT INTO InventoryExtendLevelInfo(ExpandLevel, SlotSize, CashInventoryNumber, src_file) VALUES "
            + "(1, 24, 0, 'GeneralInfo_CN.xml'), "
            + "(20, 32, 0, 'GeneralInfo_CN.xml')");

    exec(
        db,
        "INSERT INTO character_inventory(id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
            + "(101, 1, 99, 0, 'Pending_Item', 5, 0, NULL), "
            + "(102, 1, 77, 0, 'UnknownTab_Item', 4, 0, NULL), "
            + "(103, 1, 1, 24, 'OverCap_24', 3, 0, NULL), "
            + "(104, 1, 1, 30, 'OverCap_30', 2, 0, NULL), "
            + "(105, 1, 1, 2, 'Expired_Item', 3, 0, '2020-01-01 00:00:00'), "
            + "(106, 1, 1, 0, 'Future_Item', 3, 0, '2099-12-31 23:59:59'), "
            + "(107, 1, 1, 1, 'Permanent_Null', 1, 0, NULL), "
            + "(108, 1, 1, 23, 'Permanent_Empty', 2, 0, '')");
  }

  private static InventoryActionDao.ConsumedItem consumeInTx(
      Database db, int characterId, int tab, int slot, int quantity) throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      InventoryActionDao.ConsumedItem consumed =
          InventoryActionDao.consumeInventoryStackInTx(conn, characterId, tab, slot, quantity);
      tx.commit();
      return consumed;
    }
  }

  private static void expectRejected(
      Database db, int characterId, int tab, int slot, int quantity, String label) throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      InventoryActionDao.consumeInventoryStackInTx(conn, characterId, tab, slot, quantity);
      tx.commit();
      throw new AssertionError("Expected BusinessRejectionException: " + label);
    } catch (BusinessRejectionException expected) {
      check(expected.getMessage() != null && !expected.getMessage().isBlank(), label);
    }
  }

  private static int readStackCount(Database db, long rowId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id = ?")) {
      ps.setLong(1, rowId);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? rows.getInt(1) : -1;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean condition, String label) {
    checks++;
    if (!condition) {
      throw new AssertionError("InventoryConsumeStackGuardsRegression failed: " + label);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
