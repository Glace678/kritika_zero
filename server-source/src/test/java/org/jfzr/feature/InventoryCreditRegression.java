// 【职责】从现役 FeatureDb 入口验证叠加上限随写事务读取、仓库转移与失败回滚。
// 【输入输出】全新隔离目录 → 带并发目录更新的 SQLite 夹具；不需要玩家存档或服务器。
// 【不变量】两端合计数量、已有槽位和普通规则不变，不靠延长时间碰运气对齐写者。
// 【修改指南】修改物品、槽位或事务时，同时核对已提交目录、堆叠、无空间及提交失败。
package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.game.GameContext;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.InventoryActionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class InventoryCreditRegression {
  private InventoryCreditRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createDirectory(Path.of(args[0]));
    try (Database db = new Database(root.resolve("inventory.sqlite").toString())) {
      if (args.length == 2 && args[1].equals("expansion-policy")) {
        checkDirectPurchaseHardening(root);
        return;
      }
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
      checkDiscardAuxTablesCleanupAndRollback(db);
      checkCapChangedBeforeCredit(db);
      checkNormalCredit(db);
      checkStorageTransfer(db, inventory);
      checkHistoricalStorageTabs(db, inventory);
      checkRolledBackCredit(db);
      checkFreshViewsAndNewlyAvailableSlot(db, inventory);
    }
    checkDirectPurchaseHardening(root);
    checkMembershipSameDayPrecision(root.resolve("membership-precision.sqlite"));
    checkSoloMembershipPurchasePush(root.resolve("solo-membership-push.sqlite"));
    checkShopPurchaseRuntimeExceptionReceipt(root.resolve("shop-purchase-exc"));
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

  private static void checkDiscardAuxTablesCleanupAndRollback(Database db) throws Exception {
    long owner = 94L;
    long targetId = 9401L;
    long siblingId = 9402L;
    try (var conn = db.open(); var sql = conn.createStatement()) {
      createAllAuxTables(sql);
      sql.execute(
          "INSERT INTO character_inventory VALUES(" + targetId + "," + owner
              + ",0,0,9401,0,'Ore',1,'LOW',100,3,0,1,NULL)");
      sql.execute(
          "INSERT INTO character_inventory VALUES(" + siblingId + "," + owner
              + ",1,1,9402,0,'Ore',1,'LOW',100,2,0,1,NULL)");
      seedAllAuxRows(sql, owner, targetId, 9401L);
      seedAllAuxRows(sql, owner, siblingId, 9402L);
    }

    var actions = new InventoryActionDao(db);
    // 部分丢弃（remaining > 0）必须保留全部 10 张附属表记录。
    var partial = actions.remove(owner, "BAG", 0, 1);
    require(partial.ok() && partial.remaining() == 2, "partial discard failed for 10-aux case");
    try (var conn = db.open()) {
      assertAllAuxCounts(conn, owner, targetId, 1, "partial discard deleted target aux row");
      assertAllAuxCounts(conn, owner, siblingId, 1, "partial discard touched sibling aux row");
    }

    // 全栈丢弃被 BEFORE DELETE RAISE(IGNORE) 拦截时，父表与 10 张附属表一并原子回滚。
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute(
          "CREATE TRIGGER block_full_discard BEFORE DELETE ON character_inventory "
              + "WHEN OLD.id=" + targetId + " BEGIN SELECT RAISE(IGNORE); END");
      try {
        actions.remove(owner, "BAG", 0, 2);
        throw new AssertionError("blocked full discard returned normally");
      } catch (IllegalStateException expected) {
        require(expected.getCause() instanceof IllegalStateException
            && expected.getCause().getMessage().contains("Removal row changed"),
            "unexpected full discard rollback failure: " + expected.getCause());
      }
      require(stacks(db, owner).equals(List.of(2, 2)), "rollback changed character_inventory stacks");
      assertAllAuxCounts(conn, owner, targetId, 1, "rollback did not restore target aux row");
      assertAllAuxCounts(conn, owner, siblingId, 1, "rollback touched sibling aux row");
      sql.execute("DROP TRIGGER block_full_discard");
    }

    // 正常全栈丢弃后，目标实例 10 张附属表全部清零，同角色其他实例记录不受影响。
    var full = actions.remove(owner, "BAG", 0, 2);
    require(full.ok() && full.remaining() == 0, "full discard failed for 10-aux case");
    require(stacks(db, owner).equals(List.of(2)), "sibling stack missing after target full discard");
    try (var conn = db.open()) {
      assertAllAuxCounts(conn, owner, targetId, 0, "full discard left orphan aux row");
      assertAllAuxCounts(conn, owner, siblingId, 1, "full discard deleted sibling aux row");
    }
    System.out.println("PASS discard 10-table aux cleanup, trigger rollback and sibling isolation");
  }

  private static void createAllAuxTables(java.sql.Statement sql) throws SQLException {
    sql.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status("
        + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS economy_enhance_pity("
        + "instance_id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL, level INTEGER NOT NULL, misses INTEGER NOT NULL)");
    sql.execute("CREATE TABLE IF NOT EXISTS p3_dye("
        + "instance INTEGER NOT NULL REFERENCES character_inventory(id) ON DELETE CASCADE, "
        + "channel INTEGER NOT NULL, color INTEGER NOT NULL, PRIMARY KEY(instance, channel))");
    sql.execute("CREATE TABLE IF NOT EXISTS character_item_enchants("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, inventory_id INTEGER NOT NULL, "
        + "slot_index INTEGER NOT NULL, enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, "
        + "grade TEXT NOT NULL DEFAULT '', stat_key TEXT NOT NULL DEFAULT '', "
        + "increase_type TEXT NOT NULL DEFAULT 'PLUS', stat_value REAL NOT NULL DEFAULT 0.0, "
        + "relative_rate REAL NOT NULL DEFAULT 0.0, market_product_id INTEGER NOT NULL DEFAULT 0, "
        + "applied_at INTEGER NOT NULL, UNIQUE(inventory_id, slot_index))");
    sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing("
        + "instance_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, misses INTEGER NOT NULL)");
    sql.execute("CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets("
        + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, socket_count INTEGER NOT NULL DEFAULT 0, "
        + "primary_socket_shape_id TEXT NOT NULL DEFAULT '', secondary_socket_shape_id TEXT NOT NULL DEFAULT '', "
        + "primary_jewel_id TEXT NOT NULL DEFAULT '', secondary_jewel_id TEXT NOT NULL DEFAULT '', "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id))");
    sql.execute("CREATE TABLE IF NOT EXISTS p12_item_star_engrave("
        + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, star_level INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id))");
    sql.execute("CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces("
        + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, piece_slot INTEGER NOT NULL, "
        + "active INTEGER NOT NULL DEFAULT 0, attempt_count INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id, piece_slot))");
    sql.execute("CREATE TABLE IF NOT EXISTS p12_base_status_state("
        + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, base_status_id TEXT NOT NULL, "
        + "current_value REAL NOT NULL DEFAULT 0, increase_steps INTEGER NOT NULL DEFAULT 0, "
        + "override_count INTEGER NOT NULL DEFAULT 0, block_expiration_ms INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id))");
    sql.execute("CREATE TABLE IF NOT EXISTS p12_dice_reforge_state("
        + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, option_slot INTEGER NOT NULL, "
        + "event_option_id TEXT NOT NULL, reforge_count INTEGER NOT NULL DEFAULT 1, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id, option_slot))");
  }

  private static void seedAllAuxRows(java.sql.Statement sql, long owner, long rowId, long itemUid)
      throws SQLException {
    sql.execute("INSERT INTO equipment_instance_status VALUES(" + rowId + ",'OPTION','ATK',25.0,'ROLL')");
    sql.execute("INSERT INTO economy_enhance_pity VALUES(" + rowId + "," + itemUid + ",5,2)");
    sql.execute("INSERT INTO p3_dye VALUES(" + rowId + ",0,1122867)");
    sql.execute("INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
        + "scroll_item_id,stat_key,stat_value,applied_at) VALUES(" + owner + "," + rowId
        + ",0,'ENC_ATK','SCROLL_1','ATK',15.0,1000)");
    sql.execute("INSERT INTO solo_enhance_blessing VALUES(" + rowId + "," + owner + ",3)");
    sql.execute("INSERT INTO p12_item_jewel_sockets VALUES(" + owner + "," + rowId
        + ",2,'ROUND','SQUARE','JEWEL_A','JEWEL_B',1000)");
    sql.execute("INSERT INTO p12_item_star_engrave VALUES(" + owner + "," + rowId + ",4,1000)");
    sql.execute("INSERT INTO p12_item_star_engrave_pieces VALUES(" + owner + "," + rowId + ",0,1,2,1000)");
    sql.execute("INSERT INTO p12_base_status_state VALUES(" + owner + "," + rowId
        + ",'BASE_ATK',120.0,3,1,0,1000)");
    sql.execute("INSERT INTO p12_dice_reforge_state VALUES(" + owner + "," + rowId
        + ",0,'OPT_CRIT',2,1000)");
  }

  private static void assertAllAuxCounts(
      Connection conn, long owner, long rowId, int expected, String context) throws SQLException {
    String[][] checks = {
      {"equipment_instance_status", "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id=" + rowId},
      {"economy_enhance_pity", "SELECT COUNT(*) FROM economy_enhance_pity WHERE instance_id=" + rowId},
      {"p3_dye", "SELECT COUNT(*) FROM p3_dye WHERE instance=" + rowId},
      {"character_item_enchants", "SELECT COUNT(*) FROM character_item_enchants WHERE inventory_id=" + rowId},
      {"solo_enhance_blessing", "SELECT COUNT(*) FROM solo_enhance_blessing WHERE character_id=" + owner + " AND instance_id=" + rowId},
      {"p12_item_jewel_sockets", "SELECT COUNT(*) FROM p12_item_jewel_sockets WHERE character_id=" + owner + " AND item_row_id=" + rowId},
      {"p12_item_star_engrave", "SELECT COUNT(*) FROM p12_item_star_engrave WHERE character_id=" + owner + " AND item_row_id=" + rowId},
      {"p12_item_star_engrave_pieces", "SELECT COUNT(*) FROM p12_item_star_engrave_pieces WHERE character_id=" + owner + " AND item_row_id=" + rowId},
      {"p12_base_status_state", "SELECT COUNT(*) FROM p12_base_status_state WHERE character_id=" + owner + " AND instance_id=" + rowId},
      {"p12_dice_reforge_state", "SELECT COUNT(*) FROM p12_dice_reforge_state WHERE character_id=" + owner + " AND instance_id=" + rowId}
    };
    for (String[] check : checks) {
      int actual = scalarInt(conn, check[1]);
      require(actual == expected, context + " [" + check[0] + "] expected=" + expected + " actual=" + actual);
    }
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

  private static void checkDirectPurchaseHardening(Path root) throws Exception {
    checkExpandHandlerReplayAndConcurrency(root.resolve("expand-replay.sqlite"));
    checkExpansionPricingAndPolicyGates(root.resolve("expand-policy.sqlite"));
    checkDyePricingPolicyAndOverflow(root.resolve("dye-policy.sqlite"));
    System.out.println("PASS direct-purchase deterministic idempotency, pricing, policy gates and rollback");
  }

  private static void checkExpandHandlerReplayAndConcurrency(Path dbPath) throws Exception {
    Path cfgPath = dbPath.resolveSibling(dbPath.getFileName() + ".properties");
    Properties props = new Properties();
    props.setProperty("db.path", dbPath.toString());
    props.setProperty("singleplayer.rebalance.enabled", "false");
    try (var out = Files.newOutputStream(cfgPath)) {
      props.store(out, "expand replay regression");
    }
    String previous = System.getProperty("jfzr.config");
    ServerConfig config;
    try {
      System.setProperty("jfzr.config", cfgPath.toString());
      config = ServerConfig.load();
    } finally {
      if (previous == null) {
        System.clearProperty("jfzr.config");
      } else {
        System.setProperty("jfzr.config", previous);
      }
    }
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      db.applySchema();
      seedFullDirectPurchaseDb(db);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      GameContext ctx = ctor.newInstance(config, db);
      FeatureHandler handler = ctx.features();
      FeatureDb featureDb = handler.db();
      FeatureService service = new FeatureService(featureDb);
      FeatureCatalogRequests catalog = new FeatureCatalogRequests(ctx, featureDb, handler);
      AtomicLong clockMs = new AtomicLong(2_500L);
      FeatureShopPurchases purchases =
          new FeatureShopPurchases(ctx, featureDb, service, handler, catalog, clockMs::get);
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = new Session("expand-sess-1", channel, Stage.GAME);
        session.account("buyer");
        session.accountId(7L);
        session.characterId(1);
        Packet req = new Packet(25353, new byte[] {1, 2, 3});
        var ready = new CountDownLatch(2);
        var go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
          var f1 = pool.submit(() -> {
            ready.countDown();
            go.await(2, TimeUnit.SECONDS);
            purchases.onExpandInventory(session, req);
            return null;
          });
          var f2 = pool.submit(() -> {
            ready.countDown();
            go.await(2, TimeUnit.SECONDS);
            purchases.onExpandInventory(session, req);
            return null;
          });
          require(ready.await(2, TimeUnit.SECONDS), "concurrent expand workers did not start");
          go.countDown();
          f1.get(4, TimeUnit.SECONDS);
          f2.get(4, TimeUnit.SECONDS);
        }
        require(purchaseFrame(db).equals("400/1001/1/1"),
            "concurrent double-click charged or expanded twice: " + purchaseFrame(db));
        clockMs.set(3_500L);
        purchases.onExpandInventory(session, req);
        require(purchaseFrame(db).equals("400/1001/1/1"),
            "in-window boundary-crossing replay charged twice: " + purchaseFrame(db));
        clockMs.set(5_500L);
        purchases.onExpandInventory(session, req);
        require(purchaseFrame(db).equals("250/1002/2/2"),
            "post-window click failed to advance to next tier: " + purchaseFrame(db));
        clockMs.set(9_000L);
        purchases.onExpandInventory(session, req);
        require(purchaseFrame(db).equals("250/1002/2/2"),
            "maximum tier replay modified state: " + purchaseFrame(db));
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void seedFullDirectPurchaseDb(Database db) throws SQLException {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("PRAGMA journal_mode=WAL");
      sql.execute("CREATE TABLE IF NOT EXISTS account(id INTEGER PRIMARY KEY,login TEXT,password_hash TEXT DEFAULT '',cash_point INT,bound_cash_point INT DEFAULT 0)");
      sql.execute("CREATE TABLE IF NOT EXISTS game_character(id INTEGER PRIMARY KEY,account_id INT,slot_index INT DEFAULT 0,name TEXT DEFAULT 'Hero',class_id INT DEFAULT 1,level INT DEFAULT 5)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,"
          + "paid_expand_level INT,updated_at TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_expansion_product(expand_level INTEGER PRIMARY KEY,oid_product INT)");
      sql.execute("CREATE TABLE IF NOT EXISTS direct_purchase_product(oid_product INTEGER PRIMARY KEY,price INT,discount_price INT,"
          + "product_type INT,enabled INT,is_cash_usable INT,usable_class INT DEFAULT 0,"
          + "sale_period_micros INTEGER DEFAULT 0,limit_week TEXT DEFAULT '',limit_time TEXT DEFAULT '',"
          + "is_buyable_vip INT DEFAULT 0,account_max_quantity INT DEFAULT 0,purchase_interval INT DEFAULT 0,"
          + "limit_product_count INT DEFAULT 0,sold_count INT DEFAULT 0)");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_expansion_purchase(character_id INT,expand_level INT,oid_product INT,cash_price INT)");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_expansion_request(character_id INT,request_key TEXT,expand_level INT,"
          + "PRIMARY KEY(character_id,request_key))");
      sql.execute("CREATE TABLE IF NOT EXISTS account_dye_point(account_id INTEGER PRIMARY KEY,points INT)");
      sql.execute("CREATE TABLE IF NOT EXISTS dye_point_product(oid_product INTEGER PRIMARY KEY,points INT)");
      sql.execute("CREATE TABLE IF NOT EXISTS dye_point_purchase(account_id INT,oid_product INT,cash_cost INT,"
          + "points_added INT,old_points INT,new_points INT)");
      sql.execute("INSERT OR REPLACE INTO account(id,login,cash_point) VALUES(7,'buyer',500),(8,'other',500)");
      sql.execute("INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level)"
          + " VALUES(1,7,0,'Hero1',1,5),(2,7,1,'Hero2',3,5),(3,8,0,'Hero3',3,5)");
      sql.execute("DELETE FROM InventoryExtendLevelInfo");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml'),"
          + "(1001,56,1,'GeneralInfo_CN.xml'),(1002,64,2,'GeneralInfo_CN.xml')");
      sql.execute("INSERT OR REPLACE INTO inventory_expansion_product(expand_level,oid_product) VALUES(1001,101),(1002,102)");
      sql.execute("INSERT OR REPLACE INTO direct_purchase_product(oid_product,price,discount_price,product_type,enabled,is_cash_usable)"
          + " VALUES(101,120,100,5,1,1),(102,150,0,6,1,1),(201,100,60,1,1,1)");
      sql.execute("INSERT OR REPLACE INTO dye_point_product(oid_product,points) VALUES(201,10)");
    }
  }

  private static void checkExpansionPricingAndPolicyGates(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullDirectPurchaseDb(db);
      var capacity = new InventoryCapacityDao(db);
      try (var conn = db.open(); var sql = conn.createStatement()) {
        // Zero price, negative price, and discount_price > price must be rejected.
        sql.execute("UPDATE direct_purchase_product SET price=0,discount_price=0 WHERE oid_product=101");
        require(capacity.purchase(1, 7, "zero").code().equals("UNAVAILABLE"), "zero price accepted");
        sql.execute("UPDATE direct_purchase_product SET price=-10,discount_price=0 WHERE oid_product=101");
        require(capacity.purchase(1, 7, "neg").code().equals("UNAVAILABLE"), "negative price accepted");
        sql.execute("UPDATE direct_purchase_product SET price=100,discount_price=120 WHERE oid_product=101");
        require(capacity.purchase(1, 7, "inv-disc").code().equals("UNAVAILABLE"), "inverted discount accepted");
        sql.execute("UPDATE direct_purchase_product SET price=120,discount_price=100 WHERE oid_product=101");

        // Sale period, limit_week, limit_time, purchase_interval.
        LocalDateTime now = LocalDateTime.now();
        long expired = RoleProtocolDefaults.micros(now.minusMinutes(5));
        sql.execute("UPDATE direct_purchase_product SET sale_period_micros=" + expired + " WHERE oid_product=101");
        require(capacity.purchase(1, 7, "exp-sale").code().equals("UNAVAILABLE"), "expired sale accepted");
        sql.execute("UPDATE direct_purchase_product SET sale_period_micros=-1 WHERE oid_product=101");
        require(capacity.purchase(1, 7, "neg-sale").code().equals("UNAVAILABLE"), "negative sale accepted");
        long future = RoleProtocolDefaults.micros(now.plusHours(1));
        sql.execute("UPDATE direct_purchase_product SET sale_period_micros=" + future + " WHERE oid_product=101");

        sql.execute("UPDATE direct_purchase_product SET limit_week='BAD_TOKEN' WHERE oid_product=101");
        require(capacity.purchase(1, 7, "bad-week").code().equals("UNAVAILABLE"), "invalid limit_week accepted");
        String wrongDay = now.getDayOfWeek().plus(1).name();
        sql.execute("UPDATE direct_purchase_product SET limit_week='" + wrongDay + "' WHERE oid_product=101");
        require(capacity.purchase(1, 7, "wrong-week").code().equals("UNAVAILABLE"), "wrong day accepted");
        sql.execute("UPDATE direct_purchase_product SET limit_week='" + now.getDayOfWeek().name() + "' WHERE oid_product=101");

        sql.execute("UPDATE direct_purchase_product SET limit_time='99:99-25:00' WHERE oid_product=101");
        require(capacity.purchase(1, 7, "bad-time").code().equals("UNAVAILABLE"), "invalid limit_time accepted");
        String outsideWindow = formatOutsideWindow(now.toLocalTime());
        sql.execute("UPDATE direct_purchase_product SET limit_time='" + outsideWindow + "' WHERE oid_product=101");
        require(capacity.purchase(1, 7, "out-time").code().equals("UNAVAILABLE"), "outside limit_time accepted");
        sql.execute("UPDATE direct_purchase_product SET limit_time='00:00-24:00' WHERE oid_product=101");

        sql.execute("UPDATE direct_purchase_product SET purchase_interval=30 WHERE oid_product=101");
        require(capacity.purchase(1, 7, "interval").code().equals("UNAVAILABLE"), "purchase_interval accepted");
        sql.execute("UPDATE direct_purchase_product SET purchase_interval=0 WHERE oid_product=101");

        // VIP fail-closed when account_vip table is absent, then expired, then active.
        sql.execute("UPDATE direct_purchase_product SET is_buyable_vip=1 WHERE oid_product=101");
        require(capacity.purchase(1, 7, "no-vip-table").code().equals("UNAVAILABLE"), "missing account_vip accepted");
        sql.execute("CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,vip_step INT,membership_expire TEXT,noble_ticket_expire TEXT)");
        String pastTs = now.minusDays(1).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        String futureTs = now.plusDays(1).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        sql.execute("INSERT INTO account_vip VALUES(7,1,'" + pastTs + "','')");
        require(capacity.purchase(1, 7, "expired-vip").code().equals("UNAVAILABLE"), "expired VIP accepted");
        sql.execute("UPDATE account_vip SET membership_expire='" + futureTs + "' WHERE account_id=7");

        // Usable class mismatch vs match.
        sql.execute("UPDATE direct_purchase_product SET usable_class=3 WHERE oid_product=101");
        require(capacity.purchase(1, 7, "wrong-class").code().equals("UNAVAILABLE"), "wrong usable_class accepted");

        // Trigger rollback must restore sold_count as well as cash_point.
        sql.execute("UPDATE direct_purchase_product SET limit_product_count=1,sold_count=0,account_max_quantity=1 WHERE oid_product=101");
        sql.execute("CREATE TRIGGER abort_exp_req BEFORE INSERT ON inventory_expansion_request BEGIN SELECT RAISE(IGNORE); END");
        boolean rolledBack = false;
        try {
          capacity.purchase(2, 7, "trig-fail");
        } catch (IllegalStateException expected) {
          rolledBack = true;
        }
        require(rolledBack, "trigger failure did not throw");
        require(scalarInt(conn, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=101") == 0,
            "sold_count drifted after rollback");
        require(scalarInt(conn, "SELECT cash_point FROM account WHERE id=7") == 500,
            "cash_point drifted after rollback");
        sql.execute("DROP TRIGGER abort_exp_req");

        // Succeeds for character 2 (class_id=3, active VIP, within all windows).
        var ok = capacity.purchase(2, 7, "valid-exp");
        require(ok.ok() && ok.changed() && ok.cash() == 400, "valid policy expansion rejected");
        require(scalarInt(conn, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=101") == 1,
            "sold_count did not increment");

        // Global limit exhausted blocks another account (character 3, account 8, class 3, active VIP).
        sql.execute("INSERT INTO account_vip VALUES(8,1,'" + futureTs + "','')");
        require(capacity.purchase(3, 8, "sold-out").code().equals("UNAVAILABLE"),
            "global limit_product_count exceeded");

        // Account max quantity blocks another character on same account even when global stock is raised.
        sql.execute("UPDATE direct_purchase_product SET limit_product_count=5,usable_class=0 WHERE oid_product=101");
        require(capacity.purchase(1, 7, "acct-max").code().equals("UNAVAILABLE"),
            "account_max_quantity exceeded");
      }
    }
  }

  private static void checkDyePricingPolicyAndOverflow(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullDirectPurchaseDb(db);
      var store = new SessionValuesDao(db);
      try (var conn = db.open(); var sql = conn.createStatement()) {
        // Zero, negative, and inverted discount rejected.
        sql.execute("UPDATE direct_purchase_product SET price=0,discount_price=0 WHERE oid_product=201");
        require(!store.buyDye(7, 2, 201).success(), "zero-price dye accepted");
        sql.execute("UPDATE direct_purchase_product SET price=-5,discount_price=0 WHERE oid_product=201");
        require(!store.buyDye(7, 2, 201).success(), "negative-price dye accepted");
        sql.execute("UPDATE direct_purchase_product SET price=50,discount_price=80 WHERE oid_product=201");
        require(!store.buyDye(7, 2, 201).success(), "inverted-discount dye accepted");
        sql.execute("UPDATE direct_purchase_product SET price=100,discount_price=60 WHERE oid_product=201");

        // Policy checks: expired sale, invalid week/time, purchase_interval, missing VIP table, usable_class.
        LocalDateTime now = LocalDateTime.now();
        sql.execute("UPDATE direct_purchase_product SET sale_period_micros="
            + RoleProtocolDefaults.micros(now.minusMinutes(1)) + " WHERE oid_product=201");
        require(!store.buyDye(7, 2, 201).success(), "expired dye accepted");
        sql.execute("UPDATE direct_purchase_product SET sale_period_micros="
            + RoleProtocolDefaults.micros(now.plusHours(1)) + ",limit_week='NOPE' WHERE oid_product=201");
        require(!store.buyDye(7, 2, 201).success(), "invalid dye limit_week accepted");
        sql.execute("UPDATE direct_purchase_product SET limit_week='" + now.getDayOfWeek().name()
            + "',limit_time='" + formatOutsideWindow(now.toLocalTime()) + "' WHERE oid_product=201");
        require(!store.buyDye(7, 2, 201).success(), "outside dye limit_time accepted");
        sql.execute("UPDATE direct_purchase_product SET limit_time='00:00-24:00',purchase_interval=10 WHERE oid_product=201");
        require(!store.buyDye(7, 2, 201).success(), "dye purchase_interval accepted");
        sql.execute("UPDATE direct_purchase_product SET purchase_interval=0,is_buyable_vip=1 WHERE oid_product=201");
        require(!store.buyDye(7, 2, 201).success(), "dye missing account_vip accepted");

        sql.execute("CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,vip_step INT,membership_expire TEXT,noble_ticket_expire TEXT)");
        String futureTs = now.plusDays(1).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        sql.execute("INSERT INTO account_vip VALUES(7,2,'',''),(8,2,'','')");
        require(!store.buyDye(7, 2, 201).success(), "dye vip_step=2 without expiry accepted");
        sql.execute("UPDATE account_vip SET vip_step=1,membership_expire='" + futureTs + "'");
        sql.execute("UPDATE direct_purchase_product SET usable_class=3 WHERE oid_product=201");
        require(!store.buyDye(7, 201).success(), "legacy 2-arg buyDye must fail-closed when usable_class!=0");
        require(!store.buyDye(7, 1, 201).success(), "wrong class dye accepted");

        // Integer.MAX_VALUE overflow protection (must not debit cash or sold_count).
        sql.execute("UPDATE direct_purchase_product SET limit_product_count=1,sold_count=0,account_max_quantity=1 WHERE oid_product=201");
        sql.execute("INSERT INTO account_dye_point VALUES(7," + (Integer.MAX_VALUE - 5) + ")");
        require(!store.buyDye(7, 2, 201).success(), "dye Integer.MAX_VALUE overflow accepted");
        require(scalarInt(conn, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=201") == 0,
            "sold_count changed on dye overflow");
        sql.execute("UPDATE account_dye_point SET points=0 WHERE account_id=7");

        // Trigger failure on dye_point_purchase rolls back sold_count, cash_point, and account_dye_point.
        sql.execute("CREATE TRIGGER ignore_dye_receipt BEFORE INSERT ON dye_point_purchase BEGIN SELECT RAISE(IGNORE); END");
        boolean receiptFailed = false;
        try {
          store.buyDye(7, 2, 201);
        } catch (IllegalStateException expected) {
          receiptFailed = true;
        }
        require(receiptFailed, "ignored dye receipt did not throw");
        require(scalarInt(conn, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=201") == 0,
            "dye sold_count drifted after rollback");
        require(scalarInt(conn, "SELECT cash_point FROM account WHERE id=7") == 500,
            "dye cash_point drifted after rollback");
        require(store.dyePoints(7) == 0, "dye points drifted after rollback");
        sql.execute("DROP TRIGGER ignore_dye_receipt");

        // Valid purchase succeeds, increments sold_count, and enforces global & account limits.
        var ok = store.buyDye(7, 2, 201);
        require(ok.success() && ok.after() == 10 && ok.price() == 60 && ok.cash() == 440,
            "valid dye purchase failed");
        require(scalarInt(conn, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=201") == 1,
            "dye sold_count did not increment");
        require(!store.buyDye(8, 3, 201).success(), "dye global limit exceeded");
        sql.execute("UPDATE direct_purchase_product SET limit_product_count=5 WHERE oid_product=201");
        require(!store.buyDye(7, 2, 201).success(), "dye account_max_quantity exceeded");
      }
    }
  }

  private static String formatOutsideWindow(LocalTime now) {
    LocalTime start = now.plusHours(2);
    LocalTime end = now.plusHours(3);
    DateTimeFormatter hm = DateTimeFormatter.ofPattern("HH:mm");
    return start.format(hm) + "-" + end.format(hm);
  }

  private static ServerConfig loadIsolatedConfig(Path dbPath, boolean soloEnabled) throws Exception {
    Path cfgPath = dbPath.resolveSibling(dbPath.getFileName() + ".properties");
    Properties props = new Properties();
    props.setProperty("db.path", dbPath.toString());
    props.setProperty("singleplayer.rebalance.enabled", Boolean.toString(soloEnabled));
    try (var out = Files.newOutputStream(cfgPath)) {
      props.store(out, "membership regression");
    }
    String previous = System.getProperty("jfzr.config");
    try {
      System.setProperty("jfzr.config", cfgPath.toString());
      return ServerConfig.load();
    } finally {
      if (previous == null) {
        System.clearProperty("jfzr.config");
      } else {
        System.setProperty("jfzr.config", previous);
      }
    }
  }

  private static List<Packet> drainOutboundPackets(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    channel.runPendingTasks();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        require(data.readUnsignedShortLE() == FrameCodec.HASH_NETSTREAM, "native frame signature");
        int opcode = data.readUnsignedShortLE();
        require(length == data.readableBytes() + FrameCodec.HEADER_LEN, "native frame length");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        packets.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return packets;
  }

  private static void initMembershipSchema(Connection conn) throws Exception {
    try (var sql = conn.createStatement()) {
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY)");
      sql.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Name_cn TEXT,"
          + "InventoryTab TEXT,EquipInfo_EquipPart TEXT,IconPath TEXT,IconPathByGrade_value TEXT)");
    }
    FeatureStorageLayout.createTables(conn);
    FeatureStorageLayout.addColumns(conn);
  }

  private static void checkMembershipSameDayPrecision(Path dbPath) throws Exception {
    ServerConfig config = loadIsolatedConfig(dbPath, false);
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      db.applySchema();
      LocalDateTime now = LocalDateTime.now().withNano(0);
      LocalDateTime expire = now.getHour() >= 22 ? now.plusMinutes(10) : now.plusHours(2);
      if (!expire.toLocalDate().equals(now.toLocalDate())) {
        expire = now.toLocalDate().atTime(23, 59, 59);
      }
      String expireText = expire.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
      try (var conn = db.open(); var sql = conn.createStatement()) {
        initMembershipSchema(conn);
        sql.execute("INSERT OR REPLACE INTO account(id,login,password_hash,cash_point) VALUES(7,'buyer','',500)");
        sql.execute("INSERT OR REPLACE INTO account_vip(account_id,vip_point,vip_step,membership_expire)"
            + " VALUES(7,0,1,'" + expireText + "')");
      }
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      GameContext ctx = ctor.newInstance(config, db);
      FeatureHandler handler = ctx.features();
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = new Session("vip-precision-1", channel, Stage.GAME);
        session.account("buyer");
        session.accountId(7L);
        session.characterId(1);
        session.playerSerial(12345);
        handler.pushMembership(session);
        List<Packet> sent = drainOutboundPackets(channel);
        Packet vipPacket = sent.stream()
            .filter(p -> p.opcode() == FeaturePackets.OP_MEMBERSHIP)
            .findFirst()
            .orElse(null);
        require(vipPacket != null, "pushMembership did not emit 0x4637");
        PacketReader rd = new PacketReader(vipPacket.body());
        require(rd.u32() == 12345L, "unexpected playerSerial in 0x4637");
        require(rd.u8() == 1, "same-day future membership was reported inactive");
        require(rd.u16() == 20336 && rd.u16() == 8, "unexpected timestamp tag/length in 0x4637");
        long actualMicros = rd.u64();
        long expectedMicros = ChronoUnit.MICROS.between(FeatureConfig.MEMBERSHIP_EPOCH, expire);
        long startOfDayMicros =
            ChronoUnit.MICROS.between(FeatureConfig.MEMBERSHIP_EPOCH, expire.toLocalDate().atStartOfDay());
        require(actualMicros == expectedMicros, "0x4637 timestamp lost HH:mm:ss precision");
        require(actualMicros != startOfDayMicros, "0x4637 timestamp collapsed to 00:00:00");
      } finally {
        channel.finishAndReleaseAll();
        ctx.close();
      }
    }
    System.out.println("PASS membership same-day HH:mm:ss precision in pushMembership");
  }

  private static void checkSoloMembershipPurchasePush(Path dbPath) throws Exception {
    ServerConfig config = loadIsolatedConfig(dbPath, true);
    SoloBalance solo = new SoloBalance(true, 12, 8, 12, 2, 12, 300);
    try (Database db = new Database(dbPath.toString(), solo)) {
      db.applySchema();
      try (var conn = db.open(); var sql = conn.createStatement()) {
        initMembershipSchema(conn);
        sql.execute("INSERT OR REPLACE INTO account(id,login,password_hash,cash_point) VALUES(7,'buyer','',500)");
        sql.execute("INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level)"
            + " VALUES(1,7,0,'Hero1',1,5)");
        sql.execute("INSERT OR REPLACE INTO cash_product(id,product_id,item_row_id,item_id,category,"
            + "price_point,on_shelf,memo,oid_product,product_name,item_count,discount_price,product_type,"
            + "is_cash_usable) VALUES(901,'JFZR_Membership_30D',0,'','MEMBERSHIP',100,1,'30',9001,"
            + "'30D Membership',1,0,1,1)");
      }
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      GameContext ctx = ctor.newInstance(config, db);
      FeatureHandler handler = ctx.features();
      FeatureDb featureDb = handler.db();
      FeatureService service = new FeatureService(featureDb);
      FeatureCatalogRequests catalog = new FeatureCatalogRequests(ctx, featureDb, handler);
      FeatureShopPurchases purchases = new FeatureShopPurchases(ctx, featureDb, service, handler, catalog);
      byte[] buyBody =
          new PacketWriter()
              .u32(9001L)
              .bytes(RoleListBuilder.wstr(""))
              .u32(1L)
              .u64(0L)
              .u32(100L)
              .toByteArray();
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        // In-world character (playerSerial != 0): must emit 0x0591, 0xEF48, and character-scoped 0x4637.
        Session session = new Session("solo-vip-1", channel, Stage.GAME);
        session.account("buyer");
        session.accountId(7L);
        session.characterId(1);
        session.playerSerial(54321);
        purchases.onPurchase(session, new Packet(FeatureHandler.OP_PURCHASE_PRODUCT, buyBody));
        List<Packet> sent = drainOutboundPackets(channel);
        Packet resultPkt = sent.stream()
            .filter(p -> p.opcode() == FeaturePackets.OP_PURCHASE_RESULT)
            .findFirst()
            .orElse(null);
        Packet cashPkt = sent.stream()
            .filter(p -> p.opcode() == FeaturePackets.OP_CASH_INFO)
            .findFirst()
            .orElse(null);
        Packet vipPkt = sent.stream()
            .filter(p -> p.opcode() == FeaturePackets.OP_MEMBERSHIP)
            .findFirst()
            .orElse(null);
        require(resultPkt != null && new PacketReader(resultPkt.body()).u32() == 0L,
            "solo membership purchase missing successful 0x0591");
        require(cashPkt != null, "solo membership purchase missing 0xEF48 cash refresh");
        require(vipPkt != null, "solo membership purchase missing 0x4637 push");
        PacketReader vipRd = new PacketReader(vipPkt.body());
        require(vipRd.u32() == 54321L && vipRd.u8() == 1,
            "solo membership 0x4637 serial/active mismatch");

        // Lobby state (playerSerial == 0): must fall back to account-scoped 0x4637 (serial == 0, active == 1).
        Session lobby = new Session("solo-vip-lobby", channel, Stage.GAME);
        lobby.account("buyer");
        lobby.accountId(7L);
        lobby.characterId(1);
        lobby.playerSerial(0);
        purchases.onPurchase(lobby, new Packet(FeatureHandler.OP_PURCHASE_PRODUCT, buyBody));
        List<Packet> lobbySent = drainOutboundPackets(channel);
        Packet lobbyVip = lobbySent.stream()
            .filter(p -> p.opcode() == FeaturePackets.OP_MEMBERSHIP)
            .findFirst()
            .orElse(null);
        require(lobbyVip != null, "solo lobby membership purchase missing 0x4637 push");
        PacketReader lobbyRd = new PacketReader(lobbyVip.body());
        require(lobbyRd.u32() == 0L && lobbyRd.u8() == 1,
            "solo lobby membership 0x4637 serial/active mismatch");
      } finally {
        channel.finishAndReleaseAll();
        ctx.close();
      }
    }
    System.out.println("PASS solo-mode 0xC30D membership purchase pushes 0x0591, 0xEF48, and 0x4637");
  }

  private static void checkShopPurchaseRuntimeExceptionReceipt(Path dir) throws Exception {
    Files.createDirectories(dir);
    checkStandardPurchaseExceptionReceipt(dir.resolve("standard.sqlite"));
    checkSoloPurchaseExceptionReceipt(dir.resolve("solo.sqlite"));
    System.out.println("PASS 0xC30D and 0x16C3 send 0x0591 Result=1 receipt on purchase RuntimeException");
  }

  private static void checkStandardPurchaseExceptionReceipt(Path dbPath) throws Exception {
    ServerConfig config = loadIsolatedConfig(dbPath, false);
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      db.applySchema();
      try (var conn = db.open(); var sql = conn.createStatement()) {
        initMembershipSchema(conn);
        sql.execute("INSERT OR REPLACE INTO account(id,login,password_hash,cash_point) VALUES(7,'buyer','',500)");
        sql.execute("INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level)"
            + " VALUES(1,7,0,'Hero1',1,5)");
        sql.execute("INSERT OR REPLACE INTO cash_product(id,product_id,item_row_id,item_id,category,"
            + "price_point,on_shelf,memo,oid_product,product_name,item_count,discount_price,product_type,"
            + "is_cash_usable) VALUES(901,'JFZR_Membership_30D',0,'','MEMBERSHIP',100,1,'30',9001,"
            + "'30D Membership',1,0,2,1)");
        sql.execute("CREATE TRIGGER abort_purchase_log BEFORE INSERT ON cash_purchase_log "
            + "BEGIN SELECT RAISE(ABORT, 'simulated purchase ledger failure'); END");
      }
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      GameContext ctx = ctor.newInstance(config, db);
      FeatureHandler handler = ctx.features();
      FeatureDb featureDb = handler.db();
      FeatureService service = new FeatureService(featureDb);
      FeatureCatalogRequests catalog = new FeatureCatalogRequests(ctx, featureDb, handler);
      FeatureShopPurchases purchases = new FeatureShopPurchases(ctx, featureDb, service, handler, catalog);
      byte[] buyBody =
          new PacketWriter()
              .u32(9001L)
              .bytes(RoleListBuilder.wstr(""))
              .u32(2L)
              .u64(0L)
              .u32(100L)
              .toByteArray();
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = new Session("std-exc-1", channel, Stage.GAME);
        session.account("buyer");
        session.accountId(7L);
        session.characterId(1);
        session.playerSerial(54321);

        // 0xC30D standard path: FeatureLedger.purchase throws IllegalStateException -> 0x0591 Result=1, ProductType=2.
        purchases.onPurchase(session, new Packet(FeatureHandler.OP_PURCHASE_PRODUCT, buyBody));
        List<Packet> sentBuy = drainOutboundPackets(channel);
        assertFailureReceipt(sentBuy, 2L, "0xC30D standard purchase exception");
        require(sentBuy.stream().noneMatch(p -> p.opcode() == FeaturePackets.OP_CASH_INFO
            || p.opcode() == FeaturePackets.OP_MEMBERSHIP),
            "0xC30D exception must not emit cash or membership refresh");

        // 0x16C3 membership path: FeatureLedger.purchase throws IllegalStateException -> 0x0591 Result=1, ProductType=0.
        purchases.onMembershipPurchase(session, new Packet(0x16C3, new byte[] {87}));
        List<Packet> sentVip = drainOutboundPackets(channel);
        assertFailureReceipt(sentVip, 0L, "0x16C3 membership purchase exception");
        require(sentVip.stream().noneMatch(p -> p.opcode() == FeaturePackets.OP_CASH_INFO
            || p.opcode() == FeaturePackets.OP_MEMBERSHIP),
            "0x16C3 exception must not emit cash or membership refresh");

        try (var conn = db.open()) {
          require(scalarInt(conn, "SELECT cash_point FROM account WHERE id=7") == 500,
              "cash_point mutated despite rolled back purchase");
        }
      } finally {
        channel.finishAndReleaseAll();
        ctx.close();
      }
    }
  }

  private static void checkSoloPurchaseExceptionReceipt(Path dbPath) throws Exception {
    ServerConfig config = loadIsolatedConfig(dbPath, true);
    SoloBalance solo = new SoloBalance(true, 12, 8, 12, 2, 12, 300);
    try (Database db = new Database(dbPath.toString(), solo)) {
      db.applySchema();
      try (var conn = db.open(); var sql = conn.createStatement()) {
        initMembershipSchema(conn);
        sql.execute("INSERT OR REPLACE INTO account(id,login,password_hash,cash_point) VALUES(7,'buyer','',500)");
        sql.execute("INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level)"
            + " VALUES(1,7,0,'Hero1',1,5)");
        sql.execute("INSERT OR REPLACE INTO cash_product(id,product_id,item_row_id,item_id,category,"
            + "price_point,on_shelf,memo,oid_product,product_name,item_count,discount_price,product_type,"
            + "is_cash_usable) VALUES(902,'Solo_Item_Test',1,'Ore','CONSUMABLE',100,1,'',9002,"
            + "'Solo Item',1,0,3,1)");
        sql.execute("CREATE TRIGGER abort_solo_purchase_log BEFORE INSERT ON cash_purchase_log "
            + "BEGIN SELECT RAISE(ABORT, 'simulated solo checkout failure'); END");
      }
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      GameContext ctx = ctor.newInstance(config, db);
      FeatureHandler handler = ctx.features();
      FeatureDb featureDb = handler.db();
      FeatureService service = new FeatureService(featureDb);
      FeatureCatalogRequests catalog = new FeatureCatalogRequests(ctx, featureDb, handler);
      FeatureShopPurchases purchases = new FeatureShopPurchases(ctx, featureDb, service, handler, catalog);
      byte[] buyBody =
          new PacketWriter()
              .u32(9002L)
              .bytes(RoleListBuilder.wstr(""))
              .u32(3L)
              .u64(0L)
              .u32(100L)
              .toByteArray();
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = new Session("solo-exc-1", channel, Stage.GAME);
        session.account("missing-owner");
        session.accountId(999L);
        session.characterId(1);
        session.playerSerial(54321);

        // 0xC30D solo path: CashShopStore.soloPurchase throws IllegalStateException -> 0x0591 Result=1, ProductType=3.
        purchases.onPurchase(session, new Packet(FeatureHandler.OP_PURCHASE_PRODUCT, buyBody));
        List<Packet> sentSolo = drainOutboundPackets(channel);
        assertFailureReceipt(sentSolo, 3L, "0xC30D solo purchase exception");
        require(sentSolo.stream().noneMatch(p -> p.opcode() == FeaturePackets.OP_CASH_INFO),
            "0xC30D solo exception must not emit cash refresh");
        try (var conn = db.open()) {
          require(scalarInt(conn, "SELECT cash_point FROM account WHERE id=7") == 500,
              "solo cash_point mutated despite rolled back purchase");
        }
      } finally {
        channel.finishAndReleaseAll();
        ctx.close();
      }
    }
  }

  private static void assertFailureReceipt(List<Packet> sent, long expectedProductType, String label) {
    Packet resultPkt = sent.stream()
        .filter(p -> p.opcode() == FeaturePackets.OP_PURCHASE_RESULT)
        .findFirst()
        .orElse(null);
    require(resultPkt != null, label + " did not emit 0x0591");
    PacketReader rd = new PacketReader(resultPkt.body());
    require(rd.u32() == 1L, label + " 0x0591 Result != 1");
    require(rd.u32() == expectedProductType, label + " 0x0591 ProductType mismatch");
    require(rd.u8() == 0, label + " 0x0591 IsPresent != false");
  }

  private static int scalarInt(Connection conn, String sql) throws SQLException {
    try (var st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      require(rs.next(), "missing scalar row: " + sql);
      return rs.getInt(1);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
