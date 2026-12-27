// 【职责】从现役 FeatureDb 入口验证叠加上限随写事务读取、仓库转移与失败回滚。
// 【输入输出】全新隔离目录 → 带并发目录更新的 SQLite 夹具；不需要玩家存档或服务器。
// 【不变量】两端合计数量、已有槽位和普通规则不变，不靠延长时间碰运气对齐写者。
// 【修改指南】修改物品、槽位或事务时，同时核对已提交目录、堆叠、无空间及提交失败。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.protocol.InventoryActionCodec;

public final class InventoryCreditRegression {
  private InventoryCreditRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createDirectory(Path.of(args[0]));
    try (Database db = new Database(root.resolve("inventory.sqlite").toString())) {
      seed(db);
      FeatureDb inventory = new FeatureDb(db);
      if (args.length > 1 && args[1].startsWith("consume-")) {
        checkConsumptionWrite(db, inventory, args[1].endsWith("delete"));
        return;
      }
      if (args.length > 1) {
        checkInventoryActions(db, inventory, args[1]);
        return;
      }
      checkInventoryActions(db, inventory, "both");
      checkConsumptionWrite(db, inventory, false);
      checkConsumptionWrite(db, inventory, true);
      checkCapChangedBeforeCredit(db, inventory);
      checkNormalCredit(db, inventory);
      checkStorageTransfer(db, inventory);
      checkHistoricalStorageTabs(db, inventory);
      checkRolledBackCredit(db, inventory);
      checkFreshViewsAndNewlyAvailableSlot(db, inventory);
    }
    System.out.println("PASS actual inventory credit snapshot, stable slots, storage transfer and rollback");
  }

  private static void seed(Database db) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("PRAGMA journal_mode=WAL");
      sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INT,"
          + "InventoryTab TEXT,Grade TEXT,EquipInfo_MaxDurability TEXT)");
      sql.execute("CREATE TABLE inventory_tab_map(code TEXT,tab_value INT,scope TEXT)");
      sql.execute("INSERT INTO ItemInfo VALUES(1,'Ore',10,'BAG','LOW','100')");
      sql.execute("INSERT INTO inventory_tab_map VALUES('BAG',1,'ACCOUNT')");
      sql.execute("""
          CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INT,slot_key INT,
            slot_index INT,item_serial INT,item_serial_hi INT,item_id TEXT,item_row_id INT,grade TEXT,
            durability REAL,stack_count INT,equipped INT,tab INT,option_choice TEXT,
            UNIQUE(character_id,tab,slot_index))
          """);
    }
  }

  private static void checkInventoryActions(Database db, FeatureDb inventory, String mode) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("ALTER TABLE ItemInfo ADD COLUMN Discardable TEXT");
    }
    if (!mode.equals("discard")) {
      checkSortedItem(db, inventory);
    }
    if (!mode.equals("sort")) {
      checkDiscardedItem(db, inventory);
    }
  }

  private static void checkSortedItem(Database db, FeatureDb inventory) throws Exception {
    var actions = new InventoryActionDao(db);
    var move = List.of(new InventoryActionCodec.Swap(0, 6));
    require(inventory.addInventory(98, 1, "Ore", 2, 1) == 0, "sort fixture");
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("""
          CREATE TRIGGER reject_sort BEFORE UPDATE OF slot_index ON character_inventory
          WHEN NEW.character_id=98 BEGIN SELECT RAISE(ROLLBACK,'original slot write'); END
          """);
      checkOriginalFailure("original slot write", () -> actions.rearrange(98, 1, move));
      require(inventory.inventory(98).get(0).slot() == 0, "failed sort moved item");
      sql.execute("DROP TRIGGER reject_sort");
    }
    actions.rearrange(98, 1, move);
    actions.rearrange(98, 1, List.of(new InventoryActionCodec.Swap(6, 6)));
    require(inventory.inventory(98).get(0).slot() == 6 && stacks(db, 98).equals(List.of(2)), "sort retry");
  }

  private static void checkDiscardedItem(Database db, FeatureDb inventory) throws Exception {
    var actions = new InventoryActionDao(db);
    require(inventory.addInventory(99, 1, "Ore", 2, 1) == 0, "discard fixture");
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("""
          CREATE TRIGGER reject_discard BEFORE UPDATE OF stack_count ON character_inventory
          WHEN NEW.character_id=99 BEGIN SELECT RAISE(ROLLBACK,'original discard write'); END
          """);
      checkOriginalFailure("original discard write", () -> actions.remove(99, "BAG", 0, 1));
      require(stacks(db, 99).equals(List.of(2)), "failed discard changed quantity");
      sql.execute("DROP TRIGGER reject_discard");
    }
    require(actions.remove(99, "BAG", 0, 3).code().equals("INVALID_QUANTITY"), "excess discard");
    require(actions.remove(99, "BAG", 0, 1).remaining() == 1, "partial discard");
    require(actions.remove(99, "BAG", 0, 1).ok() && stacks(db, 99).isEmpty(), "final discard");
    require(actions.remove(99, "BAG", 0, 1).code().equals("NO_ITEM"), "empty slot retry");
  }

  private static void checkConsumptionWrite(Database db, FeatureDb inventory, boolean exhaust) throws Exception {
    int owner = exhaust ? 95 : 96;
    require(inventory.addInventory(owner, 1, "Ore", 3, 1) == 0, "seed owned stack");
    long id = inventory.inventory(owner).getFirst().id();
    int quantity = exhaust ? 3 : 1;
    String action = exhaust ? "DELETE" : "UPDATE OF stack_count";
    try (var connection = db.open(); var setup = connection.createStatement()) {
      setup.execute("CREATE TRIGGER hold_consumption BEFORE " + action + " ON character_inventory "
          + "WHEN OLD.character_id=" + owner + " BEGIN SELECT RAISE(IGNORE); END");
      int reported = inventory.consumeInventory(id, quantity);
      require(reported == -1 && stacks(db, owner).equals(List.of(3)), "ignored " + action + " reported " + reported);
      setup.execute("DROP TRIGGER hold_consumption");
    }
    int expected = 3 - quantity;
    require(inventory.consumeInventory(id, quantity) == expected, "ordinary consume retry");
    require(stacks(db, owner).equals(exhaust ? List.of() : List.of(2)), "retry applied the wrong count");
    System.out.println("PASS ignored " + action + " keeps three; normal retry " + expected);
  }

  private static void checkOriginalFailure(String expected, Runnable operation) {
    try {
      operation.run();
      throw new AssertionError("expected SQLite failure: " + expected);
    } catch (IllegalStateException failure) {
      var cause = failure.getCause();
      require(cause instanceof SQLException && cause.getMessage().contains(expected),
          "SQLite rejection was masked: " + cause);
      require(Arrays.stream(cause.getSuppressed()).anyMatch(error -> error instanceof SQLException
          && error.getMessage().contains("no transaction")), "secondary cleanup failure not retained");
    }
  }

  private static void checkCapChangedBeforeCredit(Database db, FeatureDb inventory) throws Exception {
    var claimant = new AtomicReference<Thread>();
    var launched = new CountDownLatch(1);
    try (var pool = Executors.newSingleThreadExecutor();
        var owner = db.open();
        var revision = new WriteTxn(owner);
        var sql = owner.createStatement()) {
      sql.executeUpdate("UPDATE ItemInfo SET MaxStackCount=2 WHERE row_id=1");
      var credit = pool.submit(() -> {
        claimant.set(Thread.currentThread());
        launched.countDown();
        return inventory.addInventory(7, 1, "Ore", 6, 1);
      });
      require(launched.await(2, TimeUnit.SECONDS), "credit did not start");
      awaitWriteReservation(claimant.get());
      revision.commit();
      require(credit.get(4, TimeUnit.SECONDS) == 0, "first new slot changed");
    }
    var sizes = stacks(db, 7);
    require(sizes.equals(List.of(2, 2, 2)), "credit used a stale pre-transaction stack cap: " + sizes);
  }

  private static void awaitWriteReservation(Thread worker) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    while (System.nanoTime() < deadline) {
      if (holdingWriteReservation(worker)) {
        return;
      }
      Thread.sleep(5);
    }
    throw new AssertionError("the real credit did not reach the held SQLite writer reservation");
  }

  private static void checkNormalCredit(Database db, FeatureDb inventory) throws Exception {
    require(inventory.addInventory(7, 1, "Ore", 1, 1) == 3, "next free bag slot changed");
    require(inventory.addInventory(7, 1, "Ore", 1, 1) == -1, "legacy stack-only return changed");
    require(stacks(db, 7).equals(List.of(2, 2, 2, 2)), "committed stack-only credit missing");
  }

  private static void checkStorageTransfer(Database db, FeatureDb inventory) throws Exception {
    require(inventory.addInventory(9, 1, "Ore", 1, 1) == 0, "seed claimant");
    try (var connection = db.open(); var claim = new WriteTxn(connection)) {
      var changes = CashStorageStacks.transferStorageStacks(inventory, connection, 9, 1, "Ore", 4);
      require(changes != null && changes.size() == 3, "unexpected storage claim changes");
      claim.commit();
    }
    require(stacks(db, 9).equals(List.of(2, 2, 1)), "storage credit did not use the current cap");
  }

  private static void checkHistoricalStorageTabs(Database db, FeatureDb inventory) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("""
          CREATE TABLE character_cash_storage(
            id INTEGER PRIMARY KEY,character_id INT,item_row_id INT,item_id TEXT,product_id TEXT,
            status TEXT,purchased_at TEXT,claimed_at TEXT,tab TEXT,slot_index INT,stack_count INT)
          """);
      sql.execute("""
          INSERT INTO character_cash_storage VALUES
            (801,81,1,'Ore','', 'STORED','',NULL,'purchase',0,1),
            (802,81,1,'Ore','', 'STORED','',NULL,'pLaYeR',1,1),
            (803,81,1,'Ore','', 'STORED','',NULL,'eVeNt',2,1),
            (804,81,1,'Ore','', 'STORED','',NULL,'other',3,1),
            (805,81,1,'Ore','', 'STORED','',NULL,'  ',4,1)
          """);
    }
    require(inventory.claimToInventory(82, 801, 1).code().equals("NO_ITEM"), "other role received storage");
    require(inventory.claimToInventory(81, 801, 2).code().equals("NO_ITEM"), "wrong tab received storage");
    for (int index = 0; index < 3; index++) {
      long order = 801 + index;
      var accepted = inventory.claimToInventory(81, order, index + 1);
      require(accepted.code().equals("OK"), "visible historical tab cannot be claimed: " + order);
      require(inventory.claimToInventory(81, order, index + 1).code().equals("ALREADY_RECEIVE"),
          "repeat credited");
    }
    require(inventory.claimToInventory(81, 804, 9).code().equals("NO_ITEM"), "unknown tab claimed");
    require(inventory.claimToInventory(81, 805, 1).code().equals("OK"), "blank legacy purchase not claimed");
    require(stacks(db, 81).equals(List.of(2, 2)), "storage credit not exactly once for four orders");
    require(inventory.storage(81, true).size() == 1, "remaining storage changed");
  }

  private static void checkRolledBackCredit(Database db, FeatureDb inventory) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("""
          CREATE TRIGGER fail_second BEFORE INSERT ON character_inventory
          WHEN NEW.character_id=10 AND NEW.slot_index=1
          BEGIN SELECT RAISE(ABORT,'fixture interrupted second slot'); END
          """);
    }
    try {
      inventory.addInventory(10, 1, "Ore", 5, 1);
      throw new AssertionError("second-slot failure was ignored");
    } catch (IllegalStateException expected) {
      require(expected.getCause() instanceof SQLException, "unexpected inventory rejection");
    }
    require(stacks(db, 10).isEmpty(), "a failed multi-stack credit left a partial item");
  }

  private static List<Integer> stacks(Database db, long owner) throws Exception {
    try (var conn = db.open(); var query = conn.prepareStatement(
        "SELECT stack_count FROM character_inventory WHERE character_id=? ORDER BY slot_index")) {
      query.setLong(1, owner);
      try (var rows = query.executeQuery()) {
        List<Integer> sizes = new ArrayList<>();
        while (rows.next()) {
          sizes.add(rows.getInt(1));
        }
        return sizes;
      }
    }
  }

  private static void checkFreshViewsAndNewlyAvailableSlot(Database db, FeatureDb inventory) throws Exception {
    require("BAG".equals(inventory.itemTab(1)), "missing initial catalog tab");
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("UPDATE ItemInfo SET InventoryTab='REFRESHED' WHERE row_id=1");
      sql.execute("INSERT INTO inventory_tab_map VALUES('REFRESHED',2,'ROLE')");
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INT)");
      sql.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INT)");
      sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file)");
      sql.execute("INSERT INTO game_character VALUES(25,1)");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,'2',0,'GeneralInfo_CN.xml'),(2,'8',0,'GeneralInfo_CN.xml')");
      sql.execute("INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,tab,equipped,stack_count)"
          + " VALUES(25,0,0,5000,'Ore',2,0,1)");
    }
    String refreshed = inventory.itemTab(1);
    boolean moved = moveAfterLevelUp(db, inventory);
    System.out.printf("committed catalog tab=%s; ordinary newly earned slot moved=%s%n", refreshed, moved);
    require("REFRESHED".equals(refreshed) && moved, "stale tab or rejected newly earned slot");
    var items = inventory.inventory(25);
    require(items.size() == 1 && items.get(0).slot() == 5, "item was lost, duplicated, or misplaced");
    var noop = inventory.swapSlots(25, 2, 5, 5);
    require(noop.beforeSource().equals(noop.source()), "same-slot move changed a real item");
  }

  private static boolean moveAfterLevelUp(Database db, FeatureDb inventory) throws Exception {
    var started = new CountDownLatch(1);
    var worker = new AtomicReference<Thread>();
    try (var pool = Executors.newSingleThreadExecutor();
        var writer = db.open();
        var revision = new WriteTxn(writer);
        var sql = writer.createStatement()) {
      sql.executeUpdate("UPDATE game_character SET level=2 WHERE id=25");
      var move = pool.submit(() -> {
        worker.set(Thread.currentThread());
        started.countDown();
        try {
          return inventory.swapSlots(25, 2, 0, 5) != null;
        } catch (IllegalArgumentException obsoleteCapacity) {
          return false;
        }
      });
      require(started.await(2, TimeUnit.SECONDS), "move did not start");
      long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
      while (!move.isDone() && !holdingWriteReservation(worker.get()) && System.nanoTime() < end) {
        Thread.sleep(5);
      }
      require(move.isDone() || holdingWriteReservation(worker.get()), "move did not reach the held writer");
      revision.commit();
      return move.get(4, TimeUnit.SECONDS);
    }
  }

  private static boolean holdingWriteReservation(Thread worker) {
    return Arrays.stream(worker.getStackTrace()).anyMatch(frame ->
        frame.getClassName().equals(WriteTxn.class.getName()) && frame.getMethodName().equals("<init>"));
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
