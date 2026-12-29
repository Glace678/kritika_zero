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
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.protocol.InventoryActionCodec;

public final class InventoryCreditRegression {
  private InventoryCreditRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createDirectory(Path.of(args[0]));
    try (Database db = new Database(root.resolve("inventory.sqlite").toString())) {
      if (args.length == 2 && args[1].startsWith("expansion-")) {
        checkExpansion(db, args[1].substring("expansion-".length()));
        return;
      }
      seed(db);
      if (args.length == 2 && args[1].startsWith("reward-remove-")) {
        rewardRemoval(db, args[1].endsWith("delete"));
        return;
      }
      if (args.length == 2 && args[1].equals("reward-max-possession")) {
        checkRewardMaxPossession(db);
        return;
      }
      FeatureDb inventory = new FeatureDb(db);
      if (args.length > 1 && args[1].startsWith("consume-")) {
        checkConsumptionWrite(db, args[1].endsWith("delete"));
        return;
      }
      if (args.length > 1) {
        checkInventoryActions(db, inventory, args[1]);
        return;
      }
      checkInventoryActions(db, inventory, "both");
      checkConsumptionWrite(db, false);
      checkConsumptionWrite(db, true);
      checkCapChangedBeforeCredit(db);
      checkNormalCredit(db);
      checkStorageTransfer(db, inventory);
      checkHistoricalStorageTabs(db, inventory);
      checkRolledBackCredit(db);
      checkFreshViewsAndNewlyAvailableSlot(db, inventory);
    }
    System.out.println("PASS actual inventory credit snapshot, stable slots, storage transfer and rollback");
  }

  private static void rewardRemoval(Database db, boolean all) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("INSERT INTO character_inventory VALUES(5,1,0,0,5,0,'Ore',1,'LOW',100,3,0,1,NULL)");
      sql.execute("CREATE TRIGGER refused_reward BEFORE " + (all ? "DELETE" : "UPDATE OF stack_count")
          + " ON character_inventory BEGIN SELECT RAISE(IGNORE); END");
      try (var tx = new WriteTxn(connection)) {
        org.jfzr.data.dao.RewardInventory.remove(connection, 1, "Ore", all ? 3 : 1);
        tx.commit();
        throw new AssertionError("ignored reward removal returned normally");
      } catch (SQLException failure) {
        require(failure.getMessage().contains("removal was not persisted"), "wrong removal failure");
      }
      require(org.jfzr.data.dao.RewardInventory.count(connection, 1, "Ore") == 3, "partial removal");
      sql.execute("DROP TRIGGER refused_reward");
      try (var tx = new WriteTxn(connection)) {
        org.jfzr.data.dao.RewardInventory.remove(connection, 1, "Ore", all ? 3 : 1);
        tx.commit();
      }
      require(org.jfzr.data.dao.RewardInventory.count(connection, 1, "Ore") == (all ? 0 : 2), "retry removal");
    }
  }

  private static void checkRewardMaxPossession(Database db) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("INSERT INTO ItemInfo(row_id,Id,MaxStackCount,InventoryTab,Grade,EquipInfo_MaxDurability,MaxPossessionLimit)"
          + " VALUES(2,'UniqueHelm',1,'BAG','RARE','100',1)");
      sql.execute("INSERT INTO ItemInfo(row_id,Id,MaxStackCount,InventoryTab,Grade,EquipInfo_MaxDurability,MaxPossessionLimit)"
          + " VALUES(3,'TwinRing',1,'BAG','RARE','100',2)");
      sql.execute("INSERT INTO character_inventory VALUES(10,1,0,-1,10,0,'UniqueHelm',2,'RARE',100,1,1,1,NULL)");
      sql.execute("INSERT INTO character_inventory VALUES(11,2,0,-1,11,0,'TwinRing',3,'RARE',100,1,1,1,NULL)");
      sql.execute("INSERT INTO character_inventory VALUES(12,3,0,-1,12,0,'Ore',1,'LOW',100,1,1,1,NULL)");

      require(org.jfzr.data.dao.RewardInventory.count(connection, 1, "UniqueHelm") == 0, "equipped unique counted as bag");
      require(org.jfzr.data.dao.RewardInventory.totalCount(connection, 1, "UniqueHelm") == 1, "equipped unique total missing");
      expectRewardFull(connection, 1, "UniqueHelm", 1);
      require(org.jfzr.data.dao.RewardInventory.totalCount(connection, 1, "UniqueHelm") == 1, "rejected unique added row");
      require(org.jfzr.data.dao.RewardInventory.count(connection, 1, "UniqueHelm") == 0, "rejected unique added bag row");

      require(org.jfzr.data.dao.RewardInventory.count(connection, 2, "TwinRing") == 0, "equipped twin counted as bag");
      require(org.jfzr.data.dao.RewardInventory.totalCount(connection, 2, "TwinRing") == 1, "equipped twin total missing");
      try (var tx = new WriteTxn(connection)) {
        require(org.jfzr.data.dao.RewardInventory.give(connection, 2, "TwinRing", 1).size() == 1, "second twin rejected");
        tx.commit();
      }
      require(org.jfzr.data.dao.RewardInventory.count(connection, 2, "TwinRing") == 1, "second twin bag count");
      require(org.jfzr.data.dao.RewardInventory.totalCount(connection, 2, "TwinRing") == 2, "second twin total count");
      expectRewardFull(connection, 2, "TwinRing", 1);
      require(org.jfzr.data.dao.RewardInventory.totalCount(connection, 2, "TwinRing") == 2, "third twin added row");

      try (var tx = new WriteTxn(connection)) {
        require(org.jfzr.data.dao.RewardInventory.remove(connection, 2, "TwinRing", 1).size() == 1, "remove unequipped twin");
        tx.commit();
      }
      require(org.jfzr.data.dao.RewardInventory.count(connection, 2, "TwinRing") == 0, "removed bag twin remains");
      require(org.jfzr.data.dao.RewardInventory.totalCount(connection, 2, "TwinRing") == 1, "remove touched equipped twin");
      expectRewardRemoveMissing(connection, 2, "TwinRing", 1);
      require(org.jfzr.data.dao.RewardInventory.totalCount(connection, 2, "TwinRing") == 1, "missing remove touched equipped twin");

      try (var tx = new WriteTxn(connection)) {
        require(org.jfzr.data.dao.RewardInventory.give(connection, 3, "Ore", 2).size() == 1, "unlimited item rejected");
        tx.commit();
      }
      require(org.jfzr.data.dao.RewardInventory.count(connection, 3, "Ore") == 2, "unlimited bag count");
      require(org.jfzr.data.dao.RewardInventory.totalCount(connection, 3, "Ore") == 3, "unlimited total count");
    }
    System.out.println("PASS reward max possession counts equipped rows while remove stays unequipped-only");
  }

  private static void expectRewardFull(Connection connection, long owner, String item, int quantity) throws Exception {
    try (var tx = new WriteTxn(connection)) {
      org.jfzr.data.dao.RewardInventory.give(connection, owner, item, quantity);
      tx.commit();
      throw new AssertionError("expected RewardInventory.Full for " + item);
    } catch (org.jfzr.data.dao.RewardInventory.Full expected) {
      // Expected rejection; WriteTxn rolls back automatically on close.
    }
  }

  private static void expectRewardRemoveMissing(Connection connection, long owner, String item, int quantity)
      throws Exception {
    try (var tx = new WriteTxn(connection)) {
      org.jfzr.data.dao.RewardInventory.remove(connection, owner, item, quantity);
      tx.commit();
      throw new AssertionError("expected missing unequipped item for " + item);
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage().contains("missing"), "unexpected remove error: " + expected.getMessage());
    }
  }

  private static void seedExpansion(Database db) throws SQLException {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY,cash_point INT)");
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INT,level INT)");
      sql.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY,"
          + "paid_expand_level INT,updated_at TEXT)");
      sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
      sql.execute("CREATE TABLE inventory_expansion_product(expand_level INTEGER PRIMARY KEY,oid_product INT)");
      sql.execute("CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,discount_price INT,"
          + "price INT,product_type INT,enabled INT,is_cash_usable INT)");
      sql.execute("CREATE TABLE inventory_expansion_purchase(character_id INT,expand_level INT,oid_product INT,cash_price INT)");
      sql.execute("CREATE TABLE inventory_expansion_request(character_id INT,request_key TEXT,expand_level INT,"
          + "PRIMARY KEY(character_id,request_key))");
      sql.execute("INSERT INTO account VALUES(7,500),(8,999)");
      sql.execute("INSERT INTO game_character VALUES(1,7,5)");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml'),"
          + "(1001,56,1,'GeneralInfo_CN.xml'),(1002,64,2,'GeneralInfo_CN.xml')");
      sql.execute("INSERT INTO inventory_expansion_product VALUES(1001,101),(1002,102)");
      sql.execute("INSERT INTO direct_purchase_product VALUES(101,100,120,5,1,1),(102,0,150,6,1,1)");
    }
  }

  private static String purchaseFrame(Database db) throws SQLException {
    String snapshot = "SELECT cash_point,COALESCE((SELECT paid_expand_level FROM character_inventory_expansion"
        + " WHERE character_id=1),0),(SELECT COUNT(*) FROM inventory_expansion_purchase),"
        + "(SELECT COUNT(*) FROM inventory_expansion_request) FROM account WHERE id=7";
    try (var connection = db.open();
        var sql = connection.createStatement();
        var row = sql.executeQuery(snapshot)) {
      require(row.next(), "fixture account missing");
      return "%d/%d/%d/%d".formatted(row.getInt(1), row.getInt(2), row.getInt(3), row.getInt(4));
    }
  }

  private static void checkExpansion(Database db, String mode) throws Exception {
    seedExpansion(db);
    var capacity = new InventoryCapacityDao(db);
    if (mode.equals("ordinary")) {
      checkOfferRules(db, capacity);
    } else {
      checkIgnoredExpansion(db, capacity, mode);
    }
    var accepted = capacity.purchase(1, 7, "first");
    var repeated = capacity.purchase(1, 7, "first");
    require(accepted.changed() && accepted.cash() == 400 && accepted.state().slots() == 56
        && accepted.productType() == 5 && repeated.ok() && !repeated.changed()
        && repeated.state().equals(accepted.state()) && repeated.cash() == 400, "discount or replay changed");
    require(purchaseFrame(db).equals("400/1001/1/1"), "retry is not exact-once");
    var second = capacity.purchase(1, 7, "second");
    require(second.changed() && second.cash() == 250 && second.state().slots() == 64 && second.productType() == 6,
        "undiscounted offer");
    require(capacity.purchase(1, 7, "third").code().equals("MAXIMUM")
        && purchaseFrame(db).equals("250/1002/2/2"), "maximum or duplicate charge");
    System.out.println("PASS expansion " + mode + " first=400/1001/1/1 final=" + purchaseFrame(db));
  }

  private static void checkIgnoredExpansion(Database db, InventoryCapacityDao capacity, String mode)
      throws Exception {
    String table = switch (mode) {
      case "level" -> "character_inventory_expansion";
      case "sale" -> "inventory_expansion_purchase";
      case "request" -> "inventory_expansion_request";
      default -> throw new IllegalArgumentException(mode);
    };
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TRIGGER skipped BEFORE INSERT ON " + table + " BEGIN SELECT RAISE(IGNORE); END");
      boolean rejected = false;
      try {
        capacity.purchase(1, 7, "first");
      } catch (IllegalStateException failure) {
        rejected = failure.getCause() != null && failure.getCause().getMessage().contains("not ");
      }
      String frame = purchaseFrame(db);
      System.out.printf("observation %s rejected=%s wallet/level/sales/requests=%s%n", mode, rejected, frame);
      require(rejected && frame.equals("500/0/0/0") && capacity.state(1).slots() == 24,
          "a charge or receipt outlived a missing " + mode);
      sql.execute("DROP TRIGGER skipped");
    }
  }

  private static void checkOfferRules(Database db, InventoryCapacityDao capacity) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      try {
        capacity.purchase(1, 8, "wrong-owner");
        throw new AssertionError("wrong owner accepted");
      } catch (IllegalStateException failure) {
        require(failure.getCause() instanceof IllegalArgumentException, "wrong owner failure lost");
      }
      sql.execute("UPDATE account SET cash_point=50 WHERE id=7");
      require(capacity.purchase(1, 7, "first").code().equals("NO_CASH"), "insufficient funds");
      sql.execute("UPDATE account SET cash_point=500 WHERE id=7");
      sql.execute("UPDATE direct_purchase_product SET enabled=0 WHERE oid_product=101");
      require(capacity.purchase(1, 7, "first").code().equals("UNAVAILABLE"), "disabled offer");
      sql.execute("UPDATE direct_purchase_product SET enabled=1 WHERE oid_product=101");
      require(purchaseFrame(db).equals("500/0/0/0"), "a refusal changed the balance or receipts");
    }
  }

  private static void seed(Database db) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("PRAGMA journal_mode=WAL");
      sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INT,"
          + "InventoryTab TEXT,Grade TEXT,EquipInfo_MaxDurability TEXT,MaxPossessionLimit INT DEFAULT 0,"
          + "Discardable TEXT)");
      sql.execute("CREATE TABLE inventory_tab_map(code TEXT,tab_value INT,scope TEXT)");
      sql.execute("INSERT INTO ItemInfo VALUES(1,'Ore',10,'BAG','LOW','100',0,NULL)");
      sql.execute("INSERT INTO inventory_tab_map VALUES('BAG',1,'ACCOUNT')");
      sql.execute("""
          CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INT,slot_key INT,
            slot_index INT,item_serial INT,item_serial_hi INT,item_id TEXT,item_row_id INT,grade TEXT,
            durability REAL,stack_count INT,equipped INT,tab INT,option_choice TEXT,
            UNIQUE(character_id,tab,slot_index))
          """);
    }
  }

  private static List<FeatureDb.InventoryChange> giveViaReward(
      Database db, long owner, String item, int quantity) throws Exception {
    try (var connection = db.open(); var tx = new WriteTxn(connection)) {
      var changes = RewardInventory.give(connection, owner, item, quantity);
      tx.commit();
      return changes;
    }
  }

  private static void checkInventoryActions(Database db, FeatureDb inventory, String mode) throws Exception {
    if (!mode.equals("discard")) {
      checkSortedItem(db, inventory);
    }
    if (!mode.equals("sort")) {
      checkDiscardedItem(db);
    }
  }

  private static void checkSortedItem(Database db, FeatureDb inventory) throws Exception {
    var actions = new InventoryActionDao(db);
    var move = List.of(new InventoryActionCodec.Swap(0, 6));
    var seeded = giveViaReward(db, 98, "Ore", 2);
    require(seeded.size() == 1 && seeded.getFirst().item().slot() == 0, "sort fixture");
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

  private static void checkDiscardedItem(Database db) throws Exception {
    var actions = new InventoryActionDao(db);
    var seeded = giveViaReward(db, 99, "Ore", 2);
    require(seeded.size() == 1 && seeded.getFirst().item().slot() == 0, "discard fixture");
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

  private static void checkConsumptionWrite(Database db, boolean exhaust) throws Exception {
    int owner = exhaust ? 95 : 96;
    var seeded = giveViaReward(db, owner, "Ore", 3);
    require(seeded.size() == 1 && seeded.getFirst().item().slot() == 0, "seed owned stack");
    var actions = new InventoryActionDao(db);
    int quantity = exhaust ? 3 : 1;
    String action = exhaust ? "DELETE" : "UPDATE OF stack_count";
    try (var connection = db.open(); var setup = connection.createStatement()) {
      setup.execute("CREATE TRIGGER hold_consumption BEFORE " + action + " ON character_inventory "
          + "WHEN OLD.character_id=" + owner + " BEGIN SELECT RAISE(IGNORE); END");
      try {
        actions.remove(owner, "BAG", 0, quantity);
        throw new AssertionError("ignored " + action + " returned normally");
      } catch (IllegalStateException expected) {
        require(expected.getCause() instanceof IllegalStateException
            && expected.getCause().getMessage().contains("Removal row changed"),
            "unexpected ignored removal failure: " + expected.getCause());
      }
      require(stacks(db, owner).equals(List.of(3)), "ignored " + action + " changed stack");
      setup.execute("DROP TRIGGER hold_consumption");
    }
    int expected = 3 - quantity;
    var retried = actions.remove(owner, "BAG", 0, quantity);
    require(retried.ok() && retried.remaining() == expected, "ordinary remove retry");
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

  private static void checkCapChangedBeforeCredit(Database db) throws Exception {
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
        return giveViaReward(db, 7, "Ore", 6);
      });
      require(launched.await(2, TimeUnit.SECONDS), "credit did not start");
      awaitWriteReservation(claimant.get());
      revision.commit();
      var changes = credit.get(4, TimeUnit.SECONDS);
      require(changes.size() == 3 && changes.getFirst().item().slot() == 0, "first new slot changed");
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

  private static void checkNormalCredit(Database db) throws Exception {
    var first = giveViaReward(db, 7, "Ore", 1);
    require(first.size() == 1 && first.getFirst().item().slot() == 3 && first.getFirst().item().count() == 1,
        "next free bag slot changed");
    var merged = giveViaReward(db, 7, "Ore", 1);
    require(merged.size() == 1 && merged.getFirst().item().slot() == 3 && merged.getFirst().item().count() == 2,
        "partial stack merge changed");
    require(stacks(db, 7).equals(List.of(2, 2, 2, 2)), "committed stack-only credit missing");
  }

  private static void checkStorageTransfer(Database db, FeatureDb inventory) throws Exception {
    var seeded = giveViaReward(db, 9, "Ore", 1);
    require(seeded.size() == 1 && seeded.getFirst().item().slot() == 0, "seed claimant");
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

  private static void checkRolledBackCredit(Database db) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("""
          CREATE TRIGGER fail_second BEFORE INSERT ON character_inventory
          WHEN NEW.character_id=10 AND NEW.slot_index=1
          BEGIN SELECT RAISE(ABORT,'fixture interrupted second slot'); END
          """);
    }
    try {
      giveViaReward(db, 10, "Ore", 5);
      throw new AssertionError("second-slot failure was ignored");
    } catch (SQLException expected) {
      require(expected.getMessage().contains("fixture interrupted second slot"),
          "unexpected inventory rejection: " + expected.getMessage());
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
