// 【职责】验证 L079_InventoryMoveSyncGuard 的快照回包计数隔离性与 pushInventory 异常快速失败契约。
// 【上下游】隔离临时 SQLite 夹具与纯快照输入 -> L079_InventoryMoveSyncGuard；不触碰真实存档或网络。
// 【不变量】双格非空交换固定产出 2、单格移动产出 0，不受事务外并发删改干扰；pushInventory 失败时触发失败回调且禁止发送成功 MOVE_RESULT。
// 【复核】运行 server-source/build.py 后编译并执行本测试。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.redteam.guards.L079_InventoryMoveSyncGuard;
import org.jfzr.redteam.guards.L079_InventoryMoveSyncGuard.MovePublishPlan;
import org.jfzr.util.SlotKey;

public final class L079_InventoryMoveSyncGuardTest {
  private static final long CHAR_ID = 7901L;
  private static final int TAB_ROLE = 2;

  private L079_InventoryMoveSyncGuardTest() {}

  public static void main(String[] args) throws Exception {
    verifyDualSwapAndSingleMovePlans();
    verifySnapshotIsolationAgainstConcurrentMutations();
    verifyPushInventorySqliteBusyFailsFast();
    verifyConfigFlagCombinations();
    System.out.println(
        "PASS L079_InventoryMoveSyncGuardTest (dualSwap=2, singleMove=0, snapshotIsolation, failFast)");
  }

  private static void verifyDualSwapAndSingleMovePlans() {
    FeatureDb.InvRow itemA = sampleRow(1L, 0, "ITEM_A");
    FeatureDb.InvRow itemB = sampleRow(2L, 1, "ITEM_B");

    FeatureDb.SlotMove dualSwap = new FeatureDb.SlotMove(itemA, itemB, itemB, itemA);
    MovePublishPlan dualPlan = L079_InventoryMoveSyncGuard.planFromCommittedSwap(dualSwap, true, true);
    assertTrue(dualPlan.shouldPushInventory(), "dual swap should push inventory");
    assertTrue(dualPlan.sendMoveResult(), "dual swap should send move result");
    assertEquals(2, dualPlan.swapResultCount(), "dual swap swapResultCount must be 2");

    List<String> events = new ArrayList<>();
    boolean published =
        L079_InventoryMoveSyncGuard.publishOrFailFast(
            () -> events.add("push"),
            () -> events.add("moveResult"),
            count -> events.add("swapResult:" + count),
            ex -> events.add("fail:" + ex.getMessage()),
            dualPlan);
    assertTrue(published, "dual swap publish must succeed");
    assertEquals(List.of("push", "moveResult", "swapResult:2"), events, "dual swap event order");

    FeatureDb.SlotMove singleMove = new FeatureDb.SlotMove(itemA, null, null, itemA);
    MovePublishPlan singlePlan =
        L079_InventoryMoveSyncGuard.planFromCommittedSwap(singleMove, true, true);
    assertEquals(0, singlePlan.swapResultCount(), "single move swapResultCount must be 0");

    events.clear();
    boolean singlePublished =
        L079_InventoryMoveSyncGuard.publishOrFailFast(
            () -> events.add("push"),
            () -> events.add("moveResult"),
            count -> events.add("swapResult:" + count),
            ex -> events.add("fail:" + ex.getMessage()),
            singlePlan);
    assertTrue(singlePublished, "single move publish must succeed");
    assertEquals(List.of("push", "moveResult"), events, "single move must not emit swap results");
  }

  private static void verifySnapshotIsolationAgainstConcurrentMutations() throws Exception {
    Path tempDir = Files.createTempDirectory("l079-guard-test-");
    Path dbPath = tempDir.resolve("inventory.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      seedBagSchema(db);
      FeatureDb featureDb = new FeatureDb(db);

      // 1. Commit a dual-slot swap, then delete both rows out-of-transaction (simulating concurrent drop/transfer).
      FeatureDb.SlotMove dualSwap = featureDb.swapSlots(CHAR_ID, TAB_ROLE, 0, 1);
      deleteCharacterInventory(db, CHAR_ID);
      assertEquals(0, featureDb.inventory(CHAR_ID).size(), "inventory emptied by concurrent transfer");

      MovePublishPlan dualPlan =
          L079_InventoryMoveSyncGuard.planFromCommittedSwap(dualSwap, true, true);
      assertEquals(
          2,
          dualPlan.swapResultCount(),
          "dual swap count must stay 2 even after concurrent deletion");

      // 2. Seed one item, commit single-slot move, then inject another item into source slot out-of-transaction.
      insertItem(db, CHAR_ID, TAB_ROLE, 2, 1003L, "ITEM_C");
      FeatureDb.SlotMove singleMove = featureDb.swapSlots(CHAR_ID, TAB_ROLE, 2, 3);
      insertItem(db, CHAR_ID, TAB_ROLE, 2, 1004L, "ITEM_D");

      MovePublishPlan singlePlan =
          L079_InventoryMoveSyncGuard.planFromCommittedSwap(singleMove, true, true);
      assertEquals(
          0,
          singlePlan.swapResultCount(),
          "single move count must stay 0 even if concurrent write fills source slot");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyPushInventorySqliteBusyFailsFast() {
    FeatureDb.InvRow itemA = sampleRow(1L, 0, "ITEM_A");
    FeatureDb.InvRow itemB = sampleRow(2L, 1, "ITEM_B");
    MovePublishPlan plan =
        L079_InventoryMoveSyncGuard.planFromCommittedSwap(
            new FeatureDb.SlotMove(itemA, itemB, itemB, itemA), true, true);

    RuntimeException sqliteBusyWrapped =
        new IllegalStateException(
            "读取背包失败", new SQLException("[SQLITE_BUSY] The database file is locked"));
    AtomicInteger moveResultCalls = new AtomicInteger();
    AtomicInteger swapResultCalls = new AtomicInteger();
    AtomicReference<RuntimeException> capturedFailure = new AtomicReference<>();

    boolean published =
        L079_InventoryMoveSyncGuard.publishOrFailFast(
            () -> {
              throw sqliteBusyWrapped;
            },
            moveResultCalls::incrementAndGet,
            count -> swapResultCalls.addAndGet(count),
            capturedFailure::set,
            plan);

    assertTrue(!published, "publish must return false when pushInventory throws SQLITE_BUSY");
    assertTrue(
        capturedFailure.get() == sqliteBusyWrapped,
        "onPushFailure must receive the exact RuntimeException");
    assertEquals(0, moveResultCalls.get(), "MOVE_RESULT must not be sent after pushInventory failure");
    assertEquals(0, swapResultCalls.get(), "swap results must not be sent after pushInventory failure");
  }

  private static void verifyConfigFlagCombinations() {
    FeatureDb.InvRow itemA = sampleRow(1L, 0, "ITEM_A");
    FeatureDb.InvRow itemB = sampleRow(2L, 1, "ITEM_B");
    FeatureDb.SlotMove dualSwap = new FeatureDb.SlotMove(itemA, itemB, itemB, itemA);

    MovePublishPlan noResultPlan =
        L079_InventoryMoveSyncGuard.planFromCommittedSwap(dualSwap, true, false);
    assertTrue(noResultPlan.shouldPushInventory(), "push enabled");
    assertTrue(!noResultPlan.sendMoveResult(), "sendMoveResult disabled");
    assertEquals(0, noResultPlan.swapResultCount(), "swapResultCount must be 0 when sendResult disabled");

    MovePublishPlan noPushPlan =
        L079_InventoryMoveSyncGuard.planFromCommittedSwap(dualSwap, false, true);
    assertTrue(!noPushPlan.shouldPushInventory(), "push disabled");
    assertEquals(2, noPushPlan.swapResultCount(), "swapResultCount remains 2 when push disabled");

    List<String> events = new ArrayList<>();
    boolean published =
        L079_InventoryMoveSyncGuard.publishOrFailFast(
            () -> {
              throw new AssertionError("pushInventoryAction must not run when disabled");
            },
            () -> events.add("moveResult"),
            count -> events.add("swapResult:" + count),
            ex -> events.add("fail"),
            noPushPlan);
    assertTrue(published, "publish succeeds when push disabled");
    assertEquals(List.of("moveResult", "swapResult:2"), events, "events when push disabled");
  }

  private static FeatureDb.InvRow sampleRow(long id, int slot, String itemId) {
    return new FeatureDb.InvRow(id, slot, TAB_ROLE, 1000L + id, itemId, 1, false, "");
  }

  private static void seedBagSchema(Database db) throws SQLException {
    try (Connection conn = db.open();
        var stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      stmt.execute("INSERT INTO inventory_tab_map VALUES('BAG', 2, 'ROLE')");
      stmt.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INT)");
      stmt.execute("INSERT INTO game_character VALUES(" + CHAR_ID + ", 10)");
      stmt.execute(
          "CREATE TABLE character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INT)");
      stmt.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "ExpandLevel, SlotSize, CashInventoryNumber, src_file)");
      stmt.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, '8', 0, 'GeneralInfo_CN.xml')");
      stmt.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "slot_index INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,"
              + "tab INTEGER NOT NULL,"
              + "item_row_id INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL,"
              + "stack_count INTEGER NOT NULL,"
              + "equipped INTEGER NOT NULL DEFAULT 0,"
              + "option_choice TEXT NOT NULL DEFAULT '')");
    }
    insertItem(db, CHAR_ID, TAB_ROLE, 0, 1001L, "ITEM_A");
    insertItem(db, CHAR_ID, TAB_ROLE, 1, 1002L, "ITEM_B");
  }

  private static void insertItem(
      Database db, long characterId, int tab, int slot, long itemRowId, String itemId)
      throws SQLException {
    String sql =
        "INSERT INTO character_inventory"
            + "(character_id, slot_index, slot_key, tab, item_row_id, item_id, stack_count, equipped, option_choice)"
            + " VALUES (?, ?, ?, ?, ?, ?, 1, 0, '')";
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, slot);
      ps.setInt(3, SlotKey.of(slot));
      ps.setInt(4, tab);
      ps.setLong(5, itemRowId);
      ps.setString(6, itemId);
      ps.executeUpdate();
    }
  }

  private static void deleteCharacterInventory(Database db, long characterId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("DELETE FROM character_inventory WHERE character_id=?")) {
      ps.setLong(1, characterId);
      ps.executeUpdate();
    }
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    if (!expected.equals(actual)) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}
