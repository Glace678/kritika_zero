/* 【模块职责】验证 L076DiscardCleanupGuard 全量丢弃附属表孤儿清零、并发 stack_count CAS 冲突拒绝与托管合并元数据清理。
 * 【上游入口与下游输出】创建隔离临时 SQLite 数据库直调 L076DiscardCleanupGuard，不触碰任何玩家存档或生产目录。
 * 【线程模型与不变量】包含串行边界断言与双线程并发竞态断言；CAS 冲突必拒绝回滚，全量丢弃后 6 张核心附属表孤儿残留必须为 0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L076DiscardCleanupGuard 或附属表结构后重跑本类验证全部断言。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L076DiscardCleanupGuard;

public final class TradeDoubleSpendRaceTest_PR1283 {
  private static final long CHAR_ID = 7601L;
  private static final int TAB_NORMAL = 1;
  private static final String TAB_CODE = "NORMAL_TAB";

  private TradeDoubleSpendRaceTest_PR1283() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l076-discard-cleanup-");
    Path fullDbPath = dir.resolve("full.db");
    Path minimalDbPath = dir.resolve("minimal.db");
    try (Database fullDb = new Database(fullDbPath.toString());
        Database minimalDb = new Database(minimalDbPath.toString())) {
      seedFullSchema(fullDb);
      seedMinimalSchema(minimalDb);

      verifyFullDiscardCleansAllAuxOrphans(fullDb);
      verifyPartialDiscardPreservesAuxRows(fullDb);
      verifyStaleStackCasRejectedWithoutDeletingAux(fullDb);
      verifyConcurrentDiscardStackCasRace(fullDb);
      verifyMinimalSchemaSkipsMissingTables(minimalDb);
      verifyMergedEscrowMetadataCleanup(fullDb);

      System.out.println("PASS TradeDoubleSpendRaceTest");
    } finally {
      cleanupTempDir(dir, fullDbPath, minimalDbPath);
    }
  }

  private static void verifyFullDiscardCleansAllAuxOrphans(Database db) throws Exception {
    long discardedRowId = 1001L;
    long siblingRowId = 1002L;
    seedInventoryRow(db, discardedRowId, CHAR_ID, TAB_NORMAL, 0, 1);
    seedInventoryRow(db, siblingRowId, CHAR_ID, TAB_NORMAL, 1, 1);
    seedAllAuxRows(db, CHAR_ID, discardedRowId);
    seedAllAuxRows(db, CHAR_ID, siblingRowId);

    int cleaned;
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      cleaned =
          L076DiscardCleanupGuard.discardWithCasAndAuxCleanup(
              conn, CHAR_ID, TAB_CODE, discardedRowId, 1, 0);
      tx.commit();
    }

    assertEquals(6, cleaned, "全量丢弃应清理 6 张附属表各 1 条记录");
    assertEquals(0, countRows(db, "character_inventory", "id", discardedRowId), "主表行应已删除");
    assertEquals(0, countRows(db, "equipment_instance_status", "instance_id", discardedRowId), "装备状态孤儿应清零");
    assertEquals(0, countRows(db, "p3_dye", "instance", discardedRowId), "染色孤儿应清零");
    assertEquals(0, countRows(db, "character_item_enchants", "inventory_id", discardedRowId), "附魔孤儿应清零");
    assertEquals(0, countRows(db, "economy_enhance_pity", "instance_id", discardedRowId), "账本保底孤儿应清零");
    assertEquals(0, countRows(db, "p12_item_jewel_sockets", "item_row_id", discardedRowId), "宝石孔位孤儿应清零");
    assertEquals(0, countRows(db, "solo_enhance_blessing", "instance_id", discardedRowId), "单人强化祝福孤儿应清零");

    assertEquals(1, countRows(db, "character_inventory", "id", siblingRowId), "相邻物品主行不应受影响");
    assertEquals(1, countRows(db, "equipment_instance_status", "instance_id", siblingRowId), "相邻物品状态不应误删");
    assertEquals(1, countRows(db, "p3_dye", "instance", siblingRowId), "相邻物品染色不应误删");
  }

  private static void verifyPartialDiscardPreservesAuxRows(Database db) throws Exception {
    long rowId = 2001L;
    seedInventoryRow(db, rowId, CHAR_ID, TAB_NORMAL, 2, 5);
    seedAllAuxRows(db, CHAR_ID, rowId);

    int cleaned;
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      cleaned =
          L076DiscardCleanupGuard.discardWithCasAndAuxCleanup(
              conn, CHAR_ID, String.valueOf(TAB_NORMAL), rowId, 5, 3);
      tx.commit();
    }

    assertEquals(0, cleaned, "部分丢弃不应清理附属表");
    assertEquals(3, readStackCount(db, rowId), "部分丢弃后 stack_count 应更新为 3");
    assertEquals(1, countRows(db, "equipment_instance_status", "instance_id", rowId), "部分丢弃应保留装备状态");
    assertEquals(1, countRows(db, "p3_dye", "instance", rowId), "部分丢弃应保留染色");
  }

  private static void verifyStaleStackCasRejectedWithoutDeletingAux(Database db) throws Exception {
    long rowId = 3001L;
    seedInventoryRow(db, rowId, CHAR_ID, TAB_NORMAL, 3, 4);
    seedAllAuxRows(db, CHAR_ID, rowId);

    boolean rejected = false;
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      L076DiscardCleanupGuard.discardWithCasAndAuxCleanup(conn, CHAR_ID, TAB_CODE, rowId, 5, 0);
      tx.commit();
    } catch (IllegalStateException expected) {
      rejected = expected.getMessage() != null && expected.getMessage().contains("CAS conflict");
    }

    assertTrue(rejected, "过期 expectedStack 必须因 stack_count CAS 冲突被拒绝");
    assertEquals(4, readStackCount(db, rowId), "CAS 拒绝后原堆叠数量应保持不变");
    assertEquals(1, countRows(db, "equipment_instance_status", "instance_id", rowId), "CAS 拒绝后附属表不应被删除");
    assertEquals(1, countRows(db, "p3_dye", "instance", rowId), "CAS 拒绝后染色表不应被删除");
  }

  private static void verifyConcurrentDiscardStackCasRace(Database db) throws Exception {
    long rowId = 4001L;
    seedInventoryRow(db, rowId, CHAR_ID, TAB_NORMAL, 4, 5);
    seedAllAuxRows(db, CHAR_ID, rowId);

    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger success = new AtomicInteger();
    AtomicInteger casRejected = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<?> first = pool.submit(() -> runConcurrentDiscard(db, rowId, ready, start, success, casRejected));
      Future<?> second = pool.submit(() -> runConcurrentDiscard(db, rowId, ready, start, success, casRejected));
      ready.await();
      start.countDown();
      first.get();
      second.get();
    } finally {
      pool.shutdownNow();
    }

    assertEquals(1, success.get(), "并发双路丢弃同一堆叠仅允许 1 路成功");
    assertEquals(1, casRejected.get(), "并发双路丢弃同一堆叠必须有 1 路触发 CAS 拒绝");
    assertEquals(0, countRows(db, "character_inventory", "id", rowId), "并发全量丢弃后主表行应清零");
    assertEquals(0, countRows(db, "equipment_instance_status", "instance_id", rowId), "并发全量丢弃后状态孤儿应清零");
    assertEquals(0, countRows(db, "p3_dye", "instance", rowId), "并发全量丢弃后染色孤儿应清零");
  }

  private static void runConcurrentDiscard(
      Database db,
      long rowId,
      CountDownLatch ready,
      CountDownLatch start,
      AtomicInteger success,
      AtomicInteger casRejected) {
    ready.countDown();
    try {
      start.await();
      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        L076DiscardCleanupGuard.discardWithCasAndAuxCleanup(conn, CHAR_ID, TAB_CODE, rowId, 5, 0);
        tx.commit();
        success.incrementAndGet();
      } catch (IllegalStateException conflict) {
        casRejected.incrementAndGet();
      }
    } catch (Exception failure) {
      throw new AssertionError("并发丢弃线程出现未预期异常", failure);
    }
  }

  private static void verifyMinimalSchemaSkipsMissingTables(Database minimalDb) throws Exception {
    long rowId = 5001L;
    seedInventoryRow(minimalDb, rowId, CHAR_ID, TAB_NORMAL, 0, 1);

    int auxCleaned;
    int escrowCleaned;
    try (Connection conn = minimalDb.open(); WriteTxn tx = new WriteTxn(conn)) {
      auxCleaned =
          L076DiscardCleanupGuard.discardWithCasAndAuxCleanup(
              conn, CHAR_ID, String.valueOf(TAB_NORMAL), rowId, 1, 0);
      escrowCleaned = L076DiscardCleanupGuard.discardMergedEscrowMetadata(conn, "trade-min-1", 9001L);
      tx.commit();
    }

    assertEquals(0, auxCleaned, "最小 Schema 缺附属表时应安全跳过且返回 0");
    assertEquals(0, escrowCleaned, "最小 Schema 缺托管元数据表时应安全跳过且返回 0");
    assertEquals(0, countRows(minimalDb, "character_inventory", "id", rowId), "最小 Schema 下主表行应正常删除");
  }

  private static void verifyMergedEscrowMetadataCleanup(Database db) throws Exception {
    String tradeId = "trade-merge-76";
    long mergedUid = 88001L;
    long otherUid = 88002L;
    seedEscrowMetadata(db, tradeId, mergedUid);
    seedEscrowMetadata(db, tradeId, otherUid);

    int cleaned;
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      cleaned = L076DiscardCleanupGuard.discardMergedEscrowMetadata(conn, tradeId, mergedUid);
      tx.commit();
    }

    assertEquals(4, cleaned, "合并堆叠后应清理目标 itemUid 的全部 4 条托管元数据记录");
    assertEquals(0, countRows(db, "economy_escrow_enchants", "item_uid", mergedUid), "托管附魔快照应清零");
    assertEquals(0, countRows(db, "economy_escrow_pity", "item_uid", mergedUid), "托管保底快照应清零");
    assertEquals(0, countRows(db, "economy_escrow_dye", "item_uid", mergedUid), "托管染色快照应清零");
    assertEquals(0, countRows(db, "escrow_item_metadata", "item_uid", mergedUid), "escrow_item_metadata 应清零");
    assertEquals(1, countRows(db, "escrow_item_metadata", "item_uid", otherUid), "其他 itemUid 元数据不应误删");
  }

  private static void seedFullSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      createInventoryBaseTables(st);
      st.execute(
          "CREATE TABLE equipment_instance_status("
              + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL,"
              + " value REAL NOT NULL, source TEXT NOT NULL)");
      st.execute("CREATE TABLE p3_dye(instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE character_item_enchants("
              + "inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, enchant_id TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE economy_enhance_pity("
              + "instance_id INTEGER PRIMARY KEY, level INTEGER NOT NULL, misses INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE p12_item_jewel_sockets("
              + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, socket_count INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE solo_enhance_blessing("
              + "instance_id INTEGER NOT NULL, character_id INTEGER NOT NULL, misses INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE economy_escrow_enchants("
              + "item_uid INTEGER NOT NULL, slot_index INTEGER NOT NULL, enchant_id TEXT NOT NULL)");
      st.execute("CREATE TABLE economy_escrow_pity(item_uid INTEGER PRIMARY KEY, old_misses INTEGER)");
      st.execute("CREATE TABLE economy_escrow_dye(item_uid INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE escrow_item_metadata("
              + "trade_id TEXT NOT NULL, item_uid INTEGER NOT NULL, payload TEXT NOT NULL)");
    }
  }

  private static void seedMinimalSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      createInventoryBaseTables(st);
    }
  }

  private static void createInventoryBaseTables(Statement st) throws SQLException {
    st.execute("CREATE TABLE inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
    st.execute("INSERT INTO inventory_tab_map(code, tab_value, scope) VALUES('NORMAL_TAB', 1, 'ROLE')");
    st.execute(
        "CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, tab INTEGER NOT NULL,"
            + " slot_index INTEGER NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0)");
  }

  private static void seedInventoryRow(
      Database db, long rowId, long characterId, int tab, int slotIndex, int stackCount)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt =
            conn.prepareStatement(
                "INSERT INTO character_inventory(id, character_id, tab, slot_index, stack_count, equipped)"
                    + " VALUES(?, ?, ?, ?, ?, 0)")) {
      stmt.setLong(1, rowId);
      stmt.setLong(2, characterId);
      stmt.setInt(3, tab);
      stmt.setInt(4, slotIndex);
      stmt.setInt(5, stackCount);
      stmt.executeUpdate();
    }
  }

  private static void seedAllAuxRows(Database db, long characterId, long rowId) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO equipment_instance_status VALUES(" + rowId + ", 'STATUS', 'ATK', 42.0, 'roll')");
      st.execute("INSERT INTO p3_dye VALUES(" + rowId + ", 0, 16711680)");
      st.execute("INSERT INTO character_item_enchants VALUES(" + rowId + ", 0, 'ENCH_ATK_1')");
      st.execute("INSERT INTO economy_enhance_pity VALUES(" + rowId + ", 10, 3)");
      st.execute("INSERT INTO p12_item_jewel_sockets VALUES(" + characterId + ", " + rowId + ", 2)");
      st.execute("INSERT INTO solo_enhance_blessing VALUES(" + rowId + ", " + characterId + ", 4)");
    }
  }

  private static void seedEscrowMetadata(Database db, String tradeId, long itemUid) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO economy_escrow_enchants VALUES(" + itemUid + ", 0, 'ENCH_STR')");
      st.execute("INSERT INTO economy_escrow_pity VALUES(" + itemUid + ", 2)");
      st.execute("INSERT INTO economy_escrow_dye VALUES(" + itemUid + ", 0, 255)");
      st.execute(
          "INSERT INTO escrow_item_metadata VALUES('" + tradeId + "', " + itemUid + ", '{\"k\":1}')");
    }
  }

  private static int readStackCount(Database db, long rowId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement q = conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id = ?")) {
      q.setLong(1, rowId);
      try (ResultSet rs = q.executeQuery()) {
        assertTrue(rs.next(), "期望存在的库存行缺失: " + rowId);
        return rs.getInt(1);
      }
    }
  }

  private static int countRows(Database db, String table, String column, long key) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement q = conn.prepareStatement("SELECT count(*) FROM " + table + " WHERE " + column + " = ?")) {
      q.setLong(1, key);
      try (ResultSet rs = q.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void cleanupTempDir(Path dir, Path fullDbPath, Path minimalDbPath) throws Exception {
    for (Path base : new Path[] {fullDbPath, minimalDbPath}) {
      Files.deleteIfExists(base);
      Files.deleteIfExists(Path.of(base + "-wal"));
      Files.deleteIfExists(Path.of(base + "-shm"));
    }
    Files.deleteIfExists(dir);
  }

  private static void assertEquals(int expected, int actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
