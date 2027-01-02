// 【模块职责】回归验证个人仓到共享仓（0→1）换位时的 MaxPossessionLimit 与整堆换位校验。
// 【上游入口与下游输出】独立临时 SQLite 库调用 BankService.moveItem 与 RewardInventory，核对拒绝回滚与总量守恒。
// 【线程模型与不变量】每组用例独立建库；拒绝换位时仓库、背包与金币零变更，角色总持有量不突破上限。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 BankService.moveItemWithSnapshot 跨仓换位逻辑后运行本回归类验证。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.WriteTxn;

public final class BankSwapPossessionLimitRegression {
  private BankSwapPossessionLimitRegression() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-swap-possession-limit-");
    try {
      verifyZeroToOneSwapRejectsExceedingLimit(tmpDir.resolve("case1_exceed.sqlite"));
      verifyZeroToOneSameItemEqualAndIncreasingSwap(tmpDir.resolve("case2_same_item.sqlite"));
      verifyZeroToOnePartialSwapAndEmptySlotMove(tmpDir.resolve("case3_partial_and_empty.sqlite"));
      verifyZeroToOneFallbackItemIdLookup(tmpDir.resolve("case4_fallback_id.sqlite"));
      System.out.println("PASS BankSwapPossessionLimitRegression all checks passed");
    } finally {
      deleteRecursively(tmpDir);
    }
  }

  private static void verifyZeroToOneSwapRejectsExceedingLimit(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      var bank = initBanks(db);
      giveInTxn(db, 101, "UniqueCrest", 1);
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES(101,0,0,0,203,'UnlimitedGem',1),(1,1,0,0,201,'UniqueCrest',1)");

      List<String> before = snapshot(db);
      expectIllegalArgument(
          () -> bank.moveItem(101, 0, 0, 0, 1, 1, 0, 0),
          "Bank move exceeds max possession limit",
          "0->1 swap pulling UniqueCrest when bag already holds 1 must reject");
      require(snapshot(db).equals(before), "rejected 0->1 swap must not mutate DB");
      require(totalHeld(db, 101, "UniqueCrest") == 1L, "character 101 totalHeld must stay 1");
      System.out.println("  [OK] Case 1: 0->1 swap exceeding MaxPossessionLimit=1 rejected & conserved");
    }
  }

  private static void verifyZeroToOneSameItemEqualAndIncreasingSwap(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      var bank = initBanks(db);
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
              + "enhance_level,grade,durability,option_choice) VALUES"
              + "(102,0,0,0,201,'UniqueCrest',1,3,'LEGEND',80,'OPT_P'),"
              + "(1,1,0,0,201,'UniqueCrest',1,5,'MYTHIC',95,'OPT_S'),"
              + "(1,1,0,1,201,'UniqueCrest',2,0,'EPIC',100,'')");

      // 1:1 same-item swap (1 - 1 + 1 <= 1) must succeed and preserve attributes.
      var equalSwap = bank.moveItem(102, 0, 0, 0, 1, 1, 0, 0);
      require(
          equalSwap.fromAfter().enhanceLevel() == 5
              && "MYTHIC".equals(equalSwap.fromAfter().grade())
              && "OPT_S".equals(equalSwap.fromAfter().optionChoice()),
          "0->1 equal swap must preserve incoming shared attributes in personal bank");
      require(
          equalSwap.toAfter().enhanceLevel() == 3
              && "LEGEND".equals(equalSwap.toAfter().grade())
              && "OPT_P".equals(equalSwap.toAfter().optionChoice()),
          "0->1 equal swap must preserve outgoing personal attributes in shared bank");
      require(totalHeld(db, 102, "UniqueCrest") == 1L, "character 102 totalHeld must remain 1");

      // Net-increasing same-item swap (1 - 1 + 2 = 2 > 1) must reject.
      List<String> beforeIncrease = snapshot(db);
      expectIllegalArgument(
          () -> bank.moveItem(102, 0, 0, 0, 1, 1, 0, 1),
          "Bank move exceeds max possession limit",
          "0->1 net-increasing same-item swap exceeding limit=1 must reject");
      require(snapshot(db).equals(beforeIncrease), "rejected increasing 0->1 swap must not mutate");
      System.out.println("  [OK] Case 2: 0->1 same-item 1:1 swap allowed & net-increasing swap rejected");
    }
  }

  private static void verifyZeroToOnePartialSwapAndEmptySlotMove(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      var bank = initBanks(db);
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES(101,0,0,0,203,'UnlimitedGem',2),(1,1,0,0,201,'UniqueCrest',1)");

      List<String> beforePartial = snapshot(db);
      expectIllegalArgument(
          () -> bank.moveItem(101, 0, 0, 0, 1, 1, 0, 0),
          "Partial swap unsupported",
          "0->1 partial swap must reject");
      require(snapshot(db).equals(beforePartial), "rejected 0->1 partial swap must not mutate");

      // Partial move into an empty shared slot remains allowed.
      var emptyMove = bank.moveItem(101, 0, 0, 0, 1, 1, 0, 1);
      require(
          emptyMove.fromAfter().stackCount() == 1 && emptyMove.toAfter().stackCount() == 1,
          "0->1 partial move to empty shared slot must succeed");
      System.out.println("  [OK] Case 3: 0->1 partial swap rejected & empty-slot partial move allowed");
    }
  }

  private static void verifyZeroToOneFallbackItemIdLookup(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      var bank = initBanks(db);
      giveInTxn(db, 101, "FallbackUnique", 1);
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES(101,0,0,0,203,'UnlimitedGem',1),(1,1,0,0,0,'FallbackUnique',1)");

      List<String> before = snapshot(db);
      expectIllegalArgument(
          () -> bank.moveItem(101, 0, 0, 0, 1, 1, 0, 0),
          "Bank move exceeds max possession limit",
          "0->1 swap with itemRowId<=0 fallback lookup must enforce MaxPossessionLimit");
      require(snapshot(db).equals(before), "rejected fallback 0->1 swap must not mutate");
      System.out.println("  [OK] Case 4: 0->1 swap itemRowId<=0 fallback limit lookup enforced");
    }
  }

  private static BankService initBanks(Database db) throws Exception {
    seedBase(db);
    var bank = new BankService(db);
    bank.initialize(101, 0);
    bank.initialize(101, 1);
    bank.initialize(102, 0);
    return bank;
  }

  private static void giveInTxn(Database db, long charId, String itemId, int quantity)
      throws Exception {
    try (Connection conn = db.open();
        var tx = WriteTxn.withFiveSecondWait(conn)) {
      RewardInventory.give(conn, charId, itemId, quantity);
      tx.commit();
    }
  }

  private static Database openDb(Path dbFile) {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    return new Database(dbFile.toString(), SoloBalance.from(props));
  }

  private static void seedBase(Database db) throws Exception {
    db.applySchema();
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL DEFAULT 0,
            slot_index INTEGER NOT NULL DEFAULT 0,
            item_serial INTEGER NOT NULL DEFAULT 0,
            item_serial_hi INTEGER NOT NULL DEFAULT 0,
            item_row_id INTEGER NOT NULL,
            item_id TEXT NOT NULL,
            tab INTEGER NOT NULL DEFAULT 0,
            stack_count INTEGER NOT NULL DEFAULT 1,
            equipped INTEGER NOT NULL DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            grade TEXT NOT NULL DEFAULT '',
            durability REAL NOT NULL DEFAULT 0,
            option_choice TEXT NOT NULL DEFAULT ''
        )
        """,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INTEGER,"
            + "MaxPossessionLimit INTEGER,Grade TEXT,InventoryTab TEXT,BindType TEXT,"
            + "EquipInfo_MaxDurability REAL)",
        "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL)",
        "CREATE TABLE character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE InventoryExtendLevelInfo("
            + "ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)",
        "INSERT INTO InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file)"
            + " VALUES(1,24,0,'GeneralInfo_CN.xml')",
        "INSERT INTO account(id,login,password_hash) VALUES(1,'swap_limit_tester','')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
            + "(101,1,0,'HeroA',1,10,12345),(102,1,1,'HeroB',1,10,5000)",
        "INSERT INTO inventory_tab_map(tab_value,scope,code) VALUES(3,'ROLE','MATERIAL_TAB')",
        "INSERT INTO ItemInfo(row_id,Id,MaxStackCount,MaxPossessionLimit,Grade,InventoryTab,BindType,EquipInfo_MaxDurability) VALUES"
            + "(201,'UniqueCrest',5,1,'EPIC','MATERIAL_TAB','NONE',100),"
            + "(202,'FallbackUnique',5,1,'EPIC','MATERIAL_TAB','NONE',100),"
            + "(203,'UnlimitedGem',99,0,'RARE','MATERIAL_TAB','NONE',100)");
  }

  private static long totalHeld(Database db, long charId, String itemId) throws Exception {
    long bag =
        scalar(
            db,
            "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id="
                + charId
                + " AND item_id='"
                + itemId
                + "'");
    long bank =
        scalar(
            db,
            "SELECT COALESCE(SUM(stack_count),0) FROM p8_bank_item WHERE owner_id="
                + charId
                + " AND category=0 AND item_id='"
                + itemId
                + "'");
    return Math.addExact(bag, bank);
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      require(rs.next(), "missing scalar row for: " + sql);
      return rs.getLong(1);
    }
  }

  private static List<String> snapshot(Database db) throws Exception {
    var rowsOut = new ArrayList<String>();
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      for (String table : List.of("p8_bank_item", "character_inventory", "game_character")) {
        appendTableRows(st, table, rowsOut);
      }
    }
    return rowsOut;
  }

  private static void appendTableRows(
      java.sql.Statement st, String table, List<String> rowsOut) throws Exception {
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

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
