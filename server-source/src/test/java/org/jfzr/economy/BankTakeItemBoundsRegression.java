// 【模块职责】隔离验证 BankService.takeItem 的物品归属页签与背包容量上限校验。
// 【上游入口与下游输出】独立临时 SQLite 库调用 BankService.takeItem，核对合法取出与越界拒绝回滚。
// 【线程模型与不变量】每次运行使用独立临时库；拒绝时 p8_bank_item 与 character_inventory 保持零变更。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更银行取出校验时，同时核对非法页签、错配页签、满容越界及扩容解锁槽位。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.feature.FeatureConfig;

public final class BankTakeItemBoundsRegression {
  private BankTakeItemBoundsRegression() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-take-item-bounds-");
    Path dbFile = tmpDir.resolve("bank-bounds.sqlite");
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(props))) {
      seed(db);
      var bank = new BankService(db);
      verifyTabValidation(db, bank);
      verifyRoleCapacityAndExpansion(db, bank);
      verifyNonRoleScopeCapacity(db, bank);
      verifyZeroRowIdRescueAndConcurrency(tmpDir);
      System.out.println("PASS BankService.takeItem tab ownership and capacity bounds regression");
    } finally {
      Files.deleteIfExists(tmpDir.resolve("bank-zero-rowid.sqlite"));
      Files.deleteIfExists(tmpDir.resolve("bank-zero-rowid.sqlite-wal"));
      Files.deleteIfExists(tmpDir.resolve("bank-zero-rowid.sqlite-shm"));
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(tmpDir);
    }
  }

  private static void seed(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS character_inventory(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              character_id INTEGER NOT NULL,
              item_row_id INTEGER NOT NULL,
              item_id TEXT NOT NULL,
              tab INTEGER NOT NULL DEFAULT 0,
              slot_index INTEGER NOT NULL DEFAULT 0,
              stack_count INTEGER NOT NULL DEFAULT 1,
              equipped INTEGER NOT NULL DEFAULT 0,
              enhance_level INTEGER NOT NULL DEFAULT 0,
              grade TEXT NOT NULL DEFAULT '',
              durability REAL NOT NULL DEFAULT 0,
              option_choice TEXT NOT NULL DEFAULT ''
          )
          """);
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,InventoryTab TEXT)");
      st.execute(
          "CREATE TABLE inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)");

      st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'bounds_tester','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(101,1,0,'Hero',1,5,10000)");
      st.execute(
          "INSERT INTO inventory_tab_map(tab_value,scope,code) VALUES"
              + "(1,'ROLE','EQUIP_TAB'),"
              + "(3,'ROLE','MATERIAL_TAB'),"
              + "(4,'ACCOUNT','CASH_TAB'),"
              + "(9,'ROLE','PENDING')");
      st.execute(
          "INSERT INTO ItemInfo(row_id,InventoryTab) VALUES"
              + "(100,'MATERIAL_TAB'),"
              + "(101,'PENDING'),"
              + "(102,'CASH_TAB')");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file) VALUES"
              + "(1,24,0,'GeneralInfo_CN.xml'),"
              + "(1001,56,1,'GeneralInfo_CN.xml'),"
              + "(1002,64,2,'GeneralInfo_CN.xml')");
    }

    var bank = new BankService(db);
    bank.initialize(101, 0);
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,"
              + "stack_count,enhance_level,grade,durability,option_choice) VALUES"
              + "(101,0,0,0,100,'Mat_Stone',10,0,'RARE',0,''),"
              + "(101,0,0,1,101,'Pending_Item',2,0,'NORMAL',0,''),"
              + "(101,0,0,2,999,'Unmapped_Item',2,0,'NORMAL',0,''),"
              + "(101,0,0,3,102,'Cash_Box',5,0,'EPIC',0,'')");
    }
  }

  private static void verifyTabValidation(Database db, BankService bank) throws Exception {
    List<String> before = snapshot(db);

    expectIllegalArgument(
        () -> bank.takeItem(101, 0, 0, 0, 1, 999, 0),
        "Invalid destination inventory tab",
        "unknown toTab=999 must be rejected");
    expectIllegalArgument(
        () -> bank.takeItem(101, 0, 0, 0, 1, 1, 0),
        "Invalid destination inventory tab",
        "mismatched valid toTab=1 for MATERIAL_TAB(3) item must be rejected");
    expectIllegalArgument(
        () -> bank.takeItem(101, 0, 0, 1, 1, 9, 0),
        "Invalid destination inventory tab",
        "PENDING tab mapping must be rejected");
    expectIllegalArgument(
        () -> bank.takeItem(101, 0, 0, 2, 1, 3, 0),
        "Invalid destination inventory tab",
        "item missing from ItemInfo must be rejected");

    require(snapshot(db).equals(before), "rejected tab withdrawals must not mutate bank or bag");
  }

  private static void verifyRoleCapacityAndExpansion(Database db, BankService bank) throws Exception {
    int baseCapacity = new InventoryCapacityDao(db).capacity(101, 3);
    require(baseCapacity == 24, "expected base capacity 24, got " + baseCapacity);

    List<String> before = snapshot(db);
    expectIllegalArgument(
        () -> bank.takeItem(101, 0, 0, 0, 1, 3, baseCapacity),
        "Destination inventory slot exceeds capacity",
        "toSlot == capacity must be rejected");
    expectIllegalArgument(
        () -> bank.takeItem(101, 0, 0, 0, 1, 3, 500),
        "Destination inventory slot exceeds capacity",
        "toSlot == 500 must be rejected");
    require(snapshot(db).equals(before), "rejected capacity withdrawals must not mutate bank or bag");

    // Legal withdrawal into the highest currently unlocked slot (capacity - 1).
    var baseOk = bank.takeItem(101, 0, 0, 0, 1, 3, baseCapacity - 1);
    require(
        baseOk.bagTab() == 3
            && baseOk.bagSlot() == baseCapacity - 1
            && baseOk.bagAfter().count() == 1
            && baseOk.bankAfter().stackCount() == 9,
        "withdrawal into baseCapacity - 1 must succeed");

    // Expand character inventory to paid_expand_level=1001 (56 slots).
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          "INSERT INTO character_inventory_expansion(character_id,paid_expand_level) VALUES(101,1001)");
    }
    int expandedCapacity = new InventoryCapacityDao(db).capacity(101, 3);
    require(expandedCapacity == 56, "expected expanded capacity 56, got " + expandedCapacity);

    List<String> beforeExpandedReject = snapshot(db);
    expectIllegalArgument(
        () -> bank.takeItem(101, 0, 0, 0, 1, 3, expandedCapacity),
        "Destination inventory slot exceeds capacity",
        "toSlot == expandedCapacity must be rejected");
    require(
        snapshot(db).equals(beforeExpandedReject),
        "rejected post-expansion withdrawal must not mutate bank or bag");

    var expandedOk = bank.takeItem(101, 0, 0, 0, 2, 3, expandedCapacity - 1);
    require(
        expandedOk.bagTab() == 3
            && expandedOk.bagSlot() == expandedCapacity - 1
            && expandedOk.bagAfter().count() == 2
            && expandedOk.bankAfter().stackCount() == 7,
        "withdrawal into newly unlocked slot expandedCapacity - 1 must succeed");
  }

  private static void verifyNonRoleScopeCapacity(Database db, BankService bank) throws Exception {
    int cap = FeatureConfig.INVENTORY_CAP;
    List<String> before = snapshot(db);
    expectIllegalArgument(
        () -> bank.takeItem(101, 0, 0, 3, 1, 4, cap),
        "Destination inventory slot exceeds capacity",
        "non-ROLE tab slot == FeatureConfig.INVENTORY_CAP must be rejected");
    require(
        snapshot(db).equals(before),
        "rejected non-ROLE capacity withdrawal must not mutate bank or bag");

    var ok = bank.takeItem(101, 0, 0, 3, 1, 4, cap - 1);
    require(
        ok.bagTab() == 4
            && ok.bagSlot() == cap - 1
            && ok.bagAfter().count() == 1
            && ok.bankAfter().stackCount() == 4,
        "non-ROLE tab withdrawal into INVENTORY_CAP - 1 must succeed");
  }

  private static void verifyZeroRowIdRescueAndConcurrency(Path tmpDir) throws Exception {
    Path dbFile = tmpDir.resolve("bank-zero-rowid.sqlite");
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(props))) {
      seedZeroRowIdDb(db);
      var bank = new BankService(db);
      verifyZeroRowIdRescueAndReplay(db, bank);
      verifyZeroRowIdConcurrentTake(db, bank);
    }
  }

  private static void seedZeroRowIdDb(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS character_inventory(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              character_id INTEGER NOT NULL,
              item_row_id INTEGER NOT NULL,
              item_id TEXT NOT NULL,
              tab INTEGER NOT NULL DEFAULT 0,
              slot_index INTEGER NOT NULL DEFAULT 0,
              stack_count INTEGER NOT NULL DEFAULT 1,
              equipped INTEGER NOT NULL DEFAULT 0,
              enhance_level INTEGER NOT NULL DEFAULT 0,
              grade TEXT NOT NULL DEFAULT '',
              durability REAL NOT NULL DEFAULT 0,
              option_choice TEXT NOT NULL DEFAULT ''
          )
          """);
      st.execute(
          "CREATE TABLE ItemInfo("
              + "row_id INTEGER PRIMARY KEY,Id TEXT NOT NULL,InventoryTab TEXT,BindType TEXT)");
      st.execute(
          "CREATE TABLE inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)");
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'zero_tester','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(101,1,0,'Hero',1,5,10000)");
      st.execute(
          "INSERT INTO inventory_tab_map(tab_value,scope,code) VALUES"
              + "(1,'ROLE','EQUIP_TAB'),"
              + "(2,'ROLE','QUEST_TAB'),"
              + "(3,'ROLE','MATERIAL_TAB'),"
              + "(9,'ROLE','PENDING')");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,InventoryTab,BindType) VALUES"
              + "(5001,'Gem_Reward_01','MATERIAL_TAB','NONE'),"
              + "(5002,'Quest_Reward_01','QUEST_TAB','NONE'),"
              + "(5003,'Pending_Reward_01','PENDING','NONE')");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file) VALUES"
              + "(1,24,0,'GeneralInfo_CN.xml')");
    }
    var bank = new BankService(db);
    bank.initialize(101, 0);
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,"
              + "stack_count,enhance_level,grade,durability,option_choice) VALUES"
              + "(101,0,0,0,0,'Gem_Reward_01',3,0,'EPIC',0,''),"
              + "(101,0,0,1,0,'Quest_Reward_01',1,0,'NORMAL',0,''),"
              + "(101,0,0,2,0,'Pending_Reward_01',1,0,'NORMAL',0,''),"
              + "(101,0,0,3,0,'Unknown_Gem_999',1,0,'NORMAL',0,''),"
              + "(101,0,0,4,0,'Gem_Reward_01',5,0,'EPIC',0,'')");
    }
  }

  private static void verifyZeroRowIdRescueAndReplay(Database db, BankService bank)
      throws Exception {
    List<String> before = snapshot(db);
    expectIllegalArgument(
        () -> bank.takeItem(101, 0, 0, 0, 3, 1, 0),
        "Invalid destination inventory tab",
        "zero-row-id item withdrawn to wrong tab EQUIP_TAB(1) must be rejected");
    expectIllegalArgument(
        () -> bank.takeItem(101, 0, 0, 0, 3, 3, 24),
        "Destination inventory slot exceeds capacity",
        "zero-row-id item withdrawn to out-of-bounds slot must be rejected");
    expectIllegalArgument(
        () -> bank.takeItem(101, 0, 0, 1, 1, 2, 0),
        "Invalid destination inventory tab",
        "zero-row-id QUEST_TAB item must be rejected on withdraw");
    expectIllegalArgument(
        () -> bank.takeItem(101, 0, 0, 2, 1, 9, 0),
        "Invalid destination inventory tab",
        "zero-row-id PENDING item must be rejected on withdraw");
    expectIllegalArgument(
        () -> bank.takeItem(101, 0, 0, 3, 1, 3, 0),
        "Invalid destination inventory tab",
        "zero-row-id unknown item must be rejected on withdraw");
    require(snapshot(db).equals(before), "rejected zero-row-id withdrawals must not mutate DB");

    // Rescue historical locked item_row_id=0 into MATERIAL_TAB(3) slot 0.
    var rescued = bank.takeItem(101, 0, 0, 0, 3, 3, 0);
    require(
        rescued.bankAfter() == null
            && rescued.bagAfter().itemRowId() == 5001L
            && rescued.bagAfter().count() == 3,
        "rescued zero-row-id item must backfill canonical row_id=5001 and clear bank slot");

    // Replay request on the same now-empty slot must be rejected with zero mutation.
    List<String> afterRescue = snapshot(db);
    expectIllegalArgument(
        () -> bank.takeItem(101, 0, 0, 0, 3, 3, 1),
        "Bank item unavailable",
        "replayed withdraw on rescued slot must be rejected");
    require(snapshot(db).equals(afterRescue), "replayed withdraw must not create duplicate bag row");
  }

  private static void verifyZeroRowIdConcurrentTake(Database db, BankService bank) throws Exception {
    long goldBefore = readGold(db, 101);
    int totalBefore = totalGemCount(db, "Gem_Reward_01");
    var ready = new CountDownLatch(2);
    var go = new CountDownLatch(1);
    var successes = new AtomicInteger();
    var failures = new AtomicInteger();
    var pool = Executors.newFixedThreadPool(2);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        int targetSlot = 5 + i;
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  try {
                    go.await();
                    bank.takeItem(101, 0, 0, 4, 5, 3, targetSlot);
                    successes.incrementAndGet();
                  } catch (Exception ex) {
                    failures.incrementAndGet();
                  }
                }));
      }
      ready.await();
      go.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
    require(
        successes.get() == 1 && failures.get() == 1,
        "concurrent takeItem must have exactly 1 success and 1 failure, got "
            + successes.get()
            + "/"
            + failures.get());
    require(
        totalGemCount(db, "Gem_Reward_01") == totalBefore,
        "concurrent takeItem must conserve total item count");
    require(
        readGold(db, 101) == goldBefore,
        "concurrent takeItem must conserve character gold balance");
  }

  private static long readGold(Database db, long characterId) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "character gold row missing");
        return rs.getLong(1);
      }
    }
  }

  private static int totalGemCount(Database db, String itemId) throws Exception {
    int total = 0;
    try (Connection conn = db.open()) {
      try (var ps =
          conn.prepareStatement(
              "SELECT COALESCE(SUM(stack_count),0) FROM p8_bank_item WHERE item_id=?")) {
        ps.setString(1, itemId);
        try (var rs = ps.executeQuery()) {
          if (rs.next()) {
            total += rs.getInt(1);
          }
        }
      }
      try (var ps =
          conn.prepareStatement(
              "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE item_id=?")) {
        ps.setString(1, itemId);
        try (var rs = ps.executeQuery()) {
          if (rs.next()) {
            total += rs.getInt(1);
          }
        }
      }
    }
    return total;
  }

  @FunctionalInterface
  private interface ThrowingCall {
    void run() throws Exception;
  }

  private static void expectIllegalArgument(ThrowingCall call, String expectedMsg, String reason)
      throws Exception {
    try {
      call.run();
      throw new AssertionError("Expected IllegalArgumentException: " + reason);
    } catch (IllegalArgumentException ex) {
      require(
          expectedMsg.equals(ex.getMessage()),
          reason + " (unexpected message: " + ex.getMessage() + ")");
    }
  }

  private static List<String> snapshot(Database db) throws Exception {
    var rowsOut = new ArrayList<String>();
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      for (String table : List.of("p8_bank_item", "character_inventory")) {
        try (var rs = st.executeQuery("SELECT * FROM " + table + " ORDER BY rowid")) {
          int cols = rs.getMetaData().getColumnCount();
          while (rs.next()) {
            var line = new StringBuilder(table).append(':');
            for (int i = 1; i <= cols; i++) {
              line.append(rs.getString(i)).append('|');
            }
            rowsOut.add(line.toString());
          }
        }
      }
    }
    return rowsOut;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
