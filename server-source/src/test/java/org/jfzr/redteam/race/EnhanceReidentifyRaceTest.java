/* 【模块职责】复现 L081 靶场 5B（丢弃附属表孤儿）与 5C（InventoryDao.put 跨页签误删）并验证防御胶囊。
 * 【上游入口与下游输出】独立运行于临时 SQLite 库，驱动 InventoryActionDao、InventoryDao 与 L081_InventoryCleanupGuard。
 * 【线程模型与不变量】每次用例使用隔离临时库并在结束清理；压测验证多线程 WriteTxn 并发写入下零跨页签丢失与零孤儿行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更清理表清单或槽位隔离 SQL 后，编译并运行本类 main 方法复验 5B/5C。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L081_InventoryCleanupGuard;

public final class EnhanceReidentifyRaceTest {
  private static final long CHAR_ID = 1001L;
  private static final long OTHER_CHAR_ID = 2002L;

  public static void main(String[] args) throws Exception {
    runScenario5B_BaselineAndGuard();
    runScenario5B_MinimalSchemaSafety();
    runScenario5C_BaselineAndGuard();
    runScenario5C_ConcurrentStress();
    System.out.println(
        "PASS EnhanceReidentifyRaceTest: 5B(orphanEnchantsAfterDiscard=0, minimalSchema=OK)"
            + " 5C(crossTabMaterialPreserved=100%, equippedPreserved=100%, concurrentStress=OK)");
  }

  private static void runScenario5B_BaselineAndGuard() throws Exception {
    Path dbPath = Files.createTempFile("l081-5b-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db);
      seedItemWithAuxRows(db, CHAR_ID, 100L, 0, 0, "Sword_L081", 1L);
      seedItemWithAuxRows(db, OTHER_CHAR_ID, 200L, 0, 0, "Sword_L081", 1L);

      // 1. Reproduce baseline 5B: InventoryActionDao.remove leaves orphan enchant & pending rows.
      InventoryActionDao actionDao = new InventoryActionDao(db);
      InventoryActionDao.Removal removed = actionDao.remove(CHAR_ID, "EQUIPMENT_TAB", 0, 1);
      check(removed.ok() && removed.remaining() == 0, "5B baseline remove should succeed");
      check(countRows(db, "character_inventory", "id = 100") == 0, "5B item row deleted");
      long baselineOrphanEnchants =
          countRows(db, "character_item_enchants", "inventory_id = 100");
      long baselineOrphanPending =
          countRows(db, "pending_reidentify_options", "character_id = 1001 AND instance_id = 100");
      check(baselineOrphanEnchants == 1, "5B baseline must reproduce 1 orphan enchant row");
      check(baselineOrphanPending == 1, "5B baseline must reproduce 1 orphan pending row");

      // 2. Apply L081_InventoryCleanupGuard inside WriteTxn and verify 0 orphans + idempotency.
      int firstDeleted;
      int secondDeleted;
      try (Connection conn = db.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        firstDeleted = L081_InventoryCleanupGuard.cleanupAllAuxTablesInTx(conn, CHAR_ID, 100L);
        secondDeleted = L081_InventoryCleanupGuard.cleanupAllAuxTablesInTx(conn, CHAR_ID, 100L);
        tx.commit();
      }
      check(firstDeleted == 3, "5B guard should delete enchant + pending + status rows");
      check(secondDeleted == 0, "5B guard cleanup must be idempotent");
      long orphanEnchantsAfterDiscard =
          countRows(db, "character_item_enchants", "inventory_id = 100");
      long orphanPendingAfterDiscard =
          countRows(db, "pending_reidentify_options", "character_id = 1001 AND instance_id = 100");
      long orphanStatusAfterDiscard =
          countRows(db, "equipment_instance_status", "instance_id = 100");
      check(orphanEnchantsAfterDiscard == 0, "orphanEnchantsAfterDiscard must be 0");
      check(orphanPendingAfterDiscard == 0, "orphanPendingAfterDiscard must be 0");
      check(orphanStatusAfterDiscard == 0, "orphanStatusAfterDiscard must be 0");

      // Unrelated character's auxiliary rows must remain untouched.
      check(
          countRows(db, "character_item_enchants", "inventory_id = 200") == 1,
          "5B guard must not touch other character's enchant row");
      check(
          countRows(db, "pending_reidentify_options", "character_id = 2002 AND instance_id = 200")
              == 1,
          "5B guard must not touch other character's pending row");
    } finally {
      cleanupTempDb(dbPath);
    }
  }

  private static void runScenario5B_MinimalSchemaSafety() throws Exception {
    Path dbPath = Files.createTempFile("l081-5b-min-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      exec(
          db,
          "CREATE TABLE character_item_enchants("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, applied_at INTEGER NOT NULL)");
      exec(
          db,
          "INSERT INTO character_item_enchants("
              + "character_id, inventory_id, slot_index, enchant_id, scroll_item_id, applied_at) "
              + "VALUES(1001, 555, 0, 'ENCH_ATK', 'SCROLL_1', 1000)");
      int deleted;
      try (Connection conn = db.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        deleted = L081_InventoryCleanupGuard.cleanupAllAuxTablesInTx(conn, CHAR_ID, 555L);
        tx.commit();
      }
      check(deleted == 1, "Minimal schema cleanup should delete the present enchant row");
      check(
          countRows(db, "character_item_enchants", "inventory_id = 555") == 0,
          "Minimal schema enchant row must be cleaned without no-such-table error");
    } finally {
      cleanupTempDb(dbPath);
    }
  }

  private static void runScenario5C_BaselineAndGuard() throws Exception {
    Path dbPath = Files.createTempFile("l081-5c-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db);
      seedCrossTabFixture(db);

      // 1. Reproduce baseline 5C: legacy InventoryDao.put wipes tab=1,slot=0 and equipped=1,slot=0.
      InventoryDao legacyDao = new InventoryDao(db);
      legacyDao.put(CHAR_ID, 0, 9001L, 0L, "Sword_Replaced", 1L, "RARE", 100.0, 1);
      long baselineMaterialSurviving =
          countRows(db, "character_inventory", "character_id = 1001 AND tab = 1 AND slot_index = 0");
      long baselineEquippedSurviving =
          countRows(db, "character_inventory", "character_id = 1001 AND equipped = 1");
      check(baselineMaterialSurviving == 0, "5C baseline must reproduce cross-tab material wipe");
      check(baselineEquippedSurviving == 0, "5C baseline must reproduce equipped item wipe");

      // 2. Re-seed fixture and verify L081_InventoryCleanupGuard.putScopedSlot preserves tab=1 & equipped=1.
      exec(db, "DELETE FROM character_inventory");
      exec(db, "DELETE FROM character_item_enchants");
      seedCrossTabFixture(db);
      long newId =
          L081_InventoryCleanupGuard.putScopedSlot(
              db, CHAR_ID, 0, 0, 9002L, 0L, "Sword_Scoped", 1L, "EPIC", 100.0, 1);
      check(newId > 0L, "5C guard must return positive inserted row id");
      check(
          countRows(
                  db,
                  "character_inventory",
                  "character_id = 1001 AND tab = 0 AND slot_index = 0 AND equipped = 0"
                      + " AND item_id = 'Sword_Scoped'")
              == 1,
          "5C guard must replace target tab=0,slot=0,equipped=0");
      check(
          countRows(
                  db,
                  "character_inventory",
                  "character_id = 1001 AND tab = 1 AND slot_index = 0 AND equipped = 0"
                      + " AND item_id = 'Mat_Crystal' AND stack_count = 50")
              == 1,
          "5C guard must preserve 100% of tab=1,slot=0 material");
      check(
          countRows(
                  db,
                  "character_inventory",
                  "character_id = 1001 AND tab = 0 AND slot_index = 0 AND equipped = 1"
                      + " AND item_id = 'Sword_Equipped'")
              == 1,
          "5C guard must preserve 100% of equipped item at slot_index=0");
      check(
          countRows(db, "character_item_enchants", "inventory_id = 301") == 0,
          "5C guard must clean aux rows of overwritten tab=0,slot=0 item");
    } finally {
      cleanupTempDb(dbPath);
    }
  }

  private static void runScenario5C_ConcurrentStress() throws Exception {
    Path dbPath = Files.createTempFile("l081-5c-race-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db);
      seedCrossTabFixture(db);

      int workers = 8;
      int iterations = 15;
      ExecutorService pool = Executors.newFixedThreadPool(workers);
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> futures = new ArrayList<>();
      for (int w = 0; w < workers; w++) {
        final int workerId = w;
        futures.add(
            pool.submit(
                () -> {
                  awaitLatch(start);
                  for (int i = 0; i < iterations; i++) {
                    long serial = 50_000L + workerId * 100L + i;
                    L081_InventoryCleanupGuard.putScopedSlot(
                        db, CHAR_ID, 0, 0, serial, 0L, "Sword_Race_" + workerId, 1L, "RARE", 100.0, 1);
                  }
                }));
      }
      start.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
      pool.shutdown();

      check(
          countRows(
                  db,
                  "character_inventory",
                  "character_id = 1001 AND tab = 0 AND slot_index = 0 AND equipped = 0")
              == 1,
          "Concurrent putScopedSlot must leave exactly 1 row in tab=0,slot=0");
      check(
          countRows(
                  db,
                  "character_inventory",
                  "character_id = 1001 AND tab = 1 AND slot_index = 0 AND equipped = 0"
                      + " AND item_id = 'Mat_Crystal' AND stack_count = 50")
              == 1,
          "Concurrent putScopedSlot must preserve tab=1,slot=0 material 100%");
      check(
          countRows(
                  db,
                  "character_inventory",
                  "character_id = 1001 AND equipped = 1 AND item_id = 'Sword_Equipped'")
              == 1,
          "Concurrent putScopedSlot must preserve equipped item 100%");
    } finally {
      cleanupTempDb(dbPath);
    }
  }

  private static void seedFullSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(
        db,
        "INSERT INTO inventory_tab_map VALUES"
            + "('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INTEGER NOT NULL)");
    exec(db, "INSERT INTO game_character VALUES(1001, 70),(2002, 70)");
    exec(
        db,
        "CREATE TABLE character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE InventoryExtendLevelInfo("
            + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
    exec(
        db,
        "INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
    exec(
        db,
        "CREATE TABLE ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, Discardable TEXT)");
    exec(
        db,
        "INSERT INTO ItemInfo VALUES"
            + "(1, 'Sword_L081', 'EQUIPMENT_TAB', 'true'),"
            + "(2, 'Mat_Crystal', 'CONSUME_TAB', 'true')");
    exec(
        db,
        "CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
            + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
            + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW', "
            + "durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, "
            + "equipped INTEGER DEFAULT 0, option_choice TEXT, tab INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE character_item_enchants("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
            + "enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, applied_at INTEGER NOT NULL)");
    exec(
        db,
        "CREATE TABLE pending_reidentify_options("
            + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
            + "candidate_options_json TEXT NOT NULL, locked_indices_json TEXT NOT NULL, "
            + "created_at_ms INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id))");
    exec(
        db,
        "CREATE TABLE equipment_instance_status("
            + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
            + "value REAL NOT NULL, source TEXT NOT NULL)");
  }

  private static void seedItemWithAuxRows(
      Database db, long charId, long invId, int tab, int slot, String itemId, long rowId)
      throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory("
            + "id, character_id, slot_key, slot_index, item_serial, item_serial_hi, "
            + "item_id, item_row_id, grade, durability, stack_count, equipped, tab) VALUES("
            + invId
            + ","
            + charId
            + ","
            + (InventoryDao.SLOT_KEY_BASE + slot)
            + ","
            + slot
            + ","
            + (1000L + invId)
            + ",0,'"
            + itemId
            + "',"
            + rowId
            + ",'RARE',100.0,1,0,"
            + tab
            + ")");
    exec(
        db,
        "INSERT INTO character_item_enchants("
            + "character_id, inventory_id, slot_index, enchant_id, scroll_item_id, applied_at) "
            + "VALUES("
            + charId
            + ","
            + invId
            + ",0,'ENCH_ATK','SCROLL_ATK',1000)");
    exec(
        db,
        "INSERT INTO pending_reidentify_options("
            + "character_id, instance_id, candidate_options_json, locked_indices_json, created_at_ms) "
            + "VALUES("
            + charId
            + ","
            + invId
            + ",'{\"Crit\":5.0}','[]',1000)");
    exec(
        db,
        "INSERT INTO equipment_instance_status("
            + "instance_id, kind, status_key, value, source) "
            + "VALUES("
            + invId
            + ",'STATUS','AttackPower',50.0,'test')");
  }

  private static void seedCrossTabFixture(Database db) throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory("
            + "id, character_id, slot_key, slot_index, item_serial, item_serial_hi, "
            + "item_id, item_row_id, grade, durability, stack_count, equipped, tab) VALUES"
            + "(301,1001,21346,0,7001,0,'Sword_Old',1,'RARE',100.0,1,0,0),"
            + "(302,1001,21346,0,7002,0,'Mat_Crystal',2,'HIGH',0.0,50,0,1),"
            + "(303,1001,21346,0,7003,0,'Sword_Equipped',1,'EPIC',100.0,1,1,0)");
    exec(
        db,
        "INSERT INTO character_item_enchants("
            + "character_id, inventory_id, slot_index, enchant_id, scroll_item_id, applied_at) "
            + "VALUES(1001, 301, 0, 'ENCH_OLD', 'SCROLL_OLD', 1000)");
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted waiting for start latch", interrupted);
    }
  }

  private static long countRows(Database db, String table, String whereClause) throws Exception {
    String sql = "SELECT COUNT(*) FROM " + table + " WHERE " + whereClause;
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(sql);
        ResultSet rs = stmt.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void cleanupTempDb(Path dbPath) {
    for (String suffix : List.of("", "-wal", "-shm")) {
      try {
        Files.deleteIfExists(Path.of(dbPath.toString() + suffix));
      } catch (Exception ignored) {
        // Best-effort cleanup of temp SQLite sidecar files.
      }
    }
  }
}
