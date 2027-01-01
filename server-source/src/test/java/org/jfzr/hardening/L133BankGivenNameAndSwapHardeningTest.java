// 【模块职责】验证银行跨仓反向换位（0->1）时的 MaxPossessionLimit 校验、部分换位拒绝与事务回滚。
// 【上游入口与下游输出】直接调用 BankService.moveItem，在独立临时 SQLite 库中核对反向换位与等价互换场景。
// 【线程模型与不变量】每个场景使用独立临时库；超限或非法换位必须抛异常并完整回滚，同物品净增量<=0允许互换。
// 【安全修改指南】运行 python3 server-source/build.py 后编译并执行本类，确保全部场景断言通过。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.BankService;

public final class L133BankGivenNameAndSwapHardeningTest {
  private static final long CHAR_A = 301L;
  private static final long CHAR_B = 302L;

  private L133BankGivenNameAndSwapHardeningTest() {}

  public static void main(String[] args) throws Exception {
    scenarioAReverseSwapExceedingPossessionLimitRejectedAndRolledBack();
    scenarioBReversePartialSwapRejectedAndRolledBack();
    scenarioCSameItemIdReverseSwapNetDeltaChecks();
    scenarioDReverseSwapUnderLimitAndEmptySlotMoveAllowed();
    System.out.println("L133_BANK_GIVEN_NAME_AND_SWAP_HARDENING_TEST PASS");
  }

  private static void scenarioAReverseSwapExceedingPossessionLimitRejectedAndRolledBack()
      throws Exception {
    withTempDb("l133-swap-a-", (db, bank) -> {
      // CharA already holds 1 Limited_Relic (MaxPossessionLimit=1) in bag and 1 Mat_Tradable in bag.
      // CharB holds 1 Limited_Relic in bag to deposit into shared bank.
      exec(
          db,
          """
          INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,
              stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time,is_bound) VALUES
            (4001,301,10,'Limited_Relic',3,0,1,0,0,'EPIC',0,'',NULL,0),
            (4002,301,1,'Mat_Tradable',3,1,1,0,0,'COMMON',0,'',NULL,0),
            (4003,302,10,'Limited_Relic',3,0,1,0,0,'EPIC',0,'',NULL,0)
          """);
      bank.putItem(CHAR_A, 3, 1, 1, 0, 0, 0);
      bank.putItem(CHAR_B, 3, 0, 1, 1, 0, 0);

      // Forward swap (1->0) and reverse swap (0->1) must both be rejected.
      expectReject(
          () -> bank.moveItem(CHAR_A, 1, 0, 0, 1, 0, 0, 0),
          "max possession limit",
          "forward swap 1->0 exceeded MaxPossessionLimit");
      expectReject(
          () -> bank.moveItem(CHAR_A, 0, 0, 0, 1, 1, 0, 0),
          "max possession limit",
          "reverse swap 0->1 exceeded MaxPossessionLimit");

      // Verify full rollback: personal slot still has Mat_Tradable, shared slot still has Limited_Relic.
      var personal = bank.pageItems(CHAR_A, 0, 0);
      var shared = bank.pageItems(CHAR_A, 1, 0);
      require(personal.size() == 1 && "Mat_Tradable".equals(personal.get(0).itemId()),
          "personal slot mutated after rejected reverse swap");
      require(shared.size() == 1 && "Limited_Relic".equals(shared.get(0).itemId()),
          "shared slot mutated after rejected reverse swap");
      require(
          queryInt(db, "SELECT stack_count FROM character_inventory WHERE id=4001") == 1,
          "bag limited item mutated after rejected reverse swap");
    });
  }

  private static void scenarioBReversePartialSwapRejectedAndRolledBack() throws Exception {
    withTempDb("l133-swap-b-", (db, bank) -> {
      exec(
          db,
          """
          INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,
              stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time,is_bound) VALUES
            (4101,301,1,'Mat_Tradable',3,0,5,0,0,'COMMON',0,'',NULL,0),
            (4102,302,10,'Limited_Relic',3,0,1,0,0,'EPIC',0,'',NULL,0)
          """);
      bank.putItem(CHAR_A, 3, 0, 5, 0, 0, 0);
      bank.putItem(CHAR_B, 3, 0, 1, 1, 0, 0);

      expectReject(
          () -> bank.moveItem(CHAR_A, 0, 0, 0, 2, 1, 0, 0),
          "Partial swap unsupported",
          "partial reverse swap 0->1 should be rejected");

      var personal = bank.pageItems(CHAR_A, 0, 0);
      var shared = bank.pageItems(CHAR_A, 1, 0);
      require(personal.size() == 1 && personal.get(0).stackCount() == 5,
          "personal stack mutated after partial swap reject");
      require(shared.size() == 1 && "Limited_Relic".equals(shared.get(0).itemId()),
          "shared item mutated after partial swap reject");
    });
  }

  private static void scenarioCSameItemIdReverseSwapNetDeltaChecks() throws Exception {
    withTempDb("l133-swap-c-", (db, bank) -> {
      // Limited_Stack has MaxPossessionLimit=3.
      // CharA: bag has 1, personal bank slot 0 has 2 (total=3, at limit).
      // CharB deposits 2 into shared slot 0 and 3 into shared slot 1.
      exec(
          db,
          """
          INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,
              stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time,is_bound) VALUES
            (4201,301,11,'Limited_Stack',3,0,1,0,0,'RARE',0,'',NULL,0),
            (4202,301,11,'Limited_Stack',3,1,2,0,0,'RARE',0,'',NULL,0),
            (4203,302,11,'Limited_Stack',3,0,2,0,0,'RARE',0,'',NULL,0),
            (4204,302,11,'Limited_Stack',3,1,3,0,0,'RARE',0,'',NULL,0)
          """);
      bank.putItem(CHAR_A, 3, 1, 2, 0, 0, 0);
      bank.putItem(CHAR_B, 3, 0, 2, 1, 0, 0);
      bank.putItem(CHAR_B, 3, 1, 3, 1, 0, 1);

      // Equal-stack same-itemId reverse swap (net delta = 0: 3 - 2 + 2 = 3 <= 3) must succeed.
      var equalSwap = bank.moveItem(CHAR_A, 0, 0, 0, 2, 1, 0, 0);
      require(
          equalSwap.fromAfter() != null
              && equalSwap.fromAfter().stackCount() == 2
              && equalSwap.toAfter() != null
              && equalSwap.toAfter().stackCount() == 2,
          "equal-stack same-itemId reverse swap failed");

      // Larger-stack same-itemId reverse swap (net delta = +1: 3 - 2 + 3 = 4 > 3) must be rejected.
      expectReject(
          () -> bank.moveItem(CHAR_A, 0, 0, 0, 2, 1, 0, 1),
          "max possession limit",
          "same-itemId reverse swap increasing total above MaxPossessionLimit should be rejected");

      var personalAfter = bank.pageItems(CHAR_A, 0, 0);
      require(personalAfter.size() == 1 && personalAfter.get(0).stackCount() == 2,
          "personal slot mutated after rejected same-itemId swap");
    });
  }

  private static void scenarioDReverseSwapUnderLimitAndEmptySlotMoveAllowed() throws Exception {
    withTempDb("l133-swap-d-", (db, bank) -> {
      // CharA has 0 Limited_Relic, 1 Mat_Tradable in personal bank.
      // CharB puts 1 Limited_Relic in shared bank slot 0.
      exec(
          db,
          """
          INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,
              stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time,is_bound) VALUES
            (4301,301,1,'Mat_Tradable',3,0,1,0,0,'COMMON',0,'',NULL,0),
            (4302,302,10,'Limited_Relic',3,0,1,0,0,'EPIC',0,'',NULL,0)
          """);
      bank.putItem(CHAR_A, 3, 0, 1, 0, 0, 0);
      bank.putItem(CHAR_B, 3, 0, 1, 1, 0, 0);

      // Reverse swap under limit (0 + 1 <= 1) must succeed.
      var swapped = bank.moveItem(CHAR_A, 0, 0, 0, 1, 1, 0, 0);
      require(
          swapped.fromAfter() != null && "Limited_Relic".equals(swapped.fromAfter().itemId()),
          "reverse swap under limit did not place Limited_Relic in personal bank");
      require(
          swapped.toAfter() != null && "Mat_Tradable".equals(swapped.toAfter().itemId()),
          "reverse swap under limit did not place Mat_Tradable in shared bank");

      // Moving personal item to an empty shared slot (target == null) remains unaffected.
      var movedEmpty = bank.moveItem(CHAR_A, 0, 0, 0, 1, 1, 0, 1);
      require(
          movedEmpty.fromAfter() == null
              && movedEmpty.toAfter() != null
              && "Limited_Relic".equals(movedEmpty.toAfter().itemId()),
          "move to empty shared slot failed");
    });
  }

  @FunctionalInterface
  private interface DbScenario {
    void run(Database db, BankService bank) throws Exception;
  }

  private static void withTempDb(String prefix, DbScenario scenario) throws Exception {
    Path tmpDir = Files.createTempDirectory(prefix);
    Path dbPath = tmpDir.resolve("test.db");
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
      db.applySchema();
      setupSchema(db);
      seedBaseFixtures(db);
      scenario.run(db, new BankService(db));
    } finally {
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tmpDir);
    }
  }

  private static void setupSchema(Database db) throws Exception {
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS character_inventory (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL DEFAULT 0,
            item_serial INTEGER NOT NULL DEFAULT 0,
            item_serial_hi INTEGER DEFAULT 0,
            slot_index INTEGER NOT NULL,
            item_id TEXT NOT NULL,
            item_row_id INTEGER NOT NULL,
            grade TEXT DEFAULT 'LOW',
            durability REAL DEFAULT 100,
            stack_count INTEGER NOT NULL DEFAULT 1,
            equipped INTEGER NOT NULL DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            option_choice TEXT DEFAULT '',
            expire_time TEXT,
            tab INTEGER NOT NULL DEFAULT 0,
            is_bound INTEGER NOT NULL DEFAULT 0
        )
        """);
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS ItemInfo (
            row_id INTEGER NOT NULL,
            Id TEXT NOT NULL,
            BindType TEXT NOT NULL,
            InventoryTab TEXT NOT NULL,
            MaxStackCount INTEGER NOT NULL DEFAULT 1,
            MaxPossessionLimit INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (row_id, Id)
        )
        """);
  }

  private static void seedBaseFixtures(Database db) throws Exception {
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(30,'l133_swap','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(301,30,0,'CharA',1,70,50000),(302,30,1,'CharB',2,70,50000)");
    exec(
        db,
        """
        INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount,MaxPossessionLimit) VALUES
          (1,'Mat_Tradable','NONE','MATERIAL_TAB',99,0),
          (10,'Limited_Relic','NONE','MATERIAL_TAB',1,1),
          (11,'Limited_Stack','NONE','MATERIAL_TAB',10,3)
        """);
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static int queryInt(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectReject(
      ThrowingAction action, String expectedSubstring, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      if (expectedSubstring != null
          && (expected.getMessage() == null
              || !expected.getMessage().toLowerCase().contains(expectedSubstring.toLowerCase()))) {
        throw new AssertionError(
            "Unexpected IllegalArgumentException message: "
                + expected.getMessage()
                + " (expected substring: "
                + expectedSubstring
                + ")");
      }
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
