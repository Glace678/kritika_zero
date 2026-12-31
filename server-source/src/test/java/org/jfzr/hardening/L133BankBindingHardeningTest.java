// 【模块职责】验证银行全链路 is_bound 持久化、共享库实例绑定守卫、堆叠隔离与旧库惰性迁移。
// 【上游入口与下游输出】直接调用 BankService，在独立临时 SQLite 库中核对 A-E 五类安全回归场景。
// 【线程模型与不变量】每个场景使用独立临时库；拒绝操作零变更，个人库存取与交换严格守恒 is_bound。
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
import org.jfzr.economy.TradeModels;

public final class L133BankBindingHardeningTest {
  private static final long CHAR_A = 201L;
  private static final long CHAR_B = 202L;

  private L133BankBindingHardeningTest() {}

  public static void main(String[] args) throws Exception {
    scenarioASharedBankRejectsInstanceBound();
    scenarioBModifiedBoeGuard();
    scenarioCPersonalBankNoLaunderAndSwapFidelity(true);
    scenarioCPersonalBankNoLaunderAndSwapFidelity(false);
    scenarioDStackMergeIsolation();
    scenarioELegacyBankTableLazyMigration();
    System.out.println("L133_BANK_BINDING_HARDENING_TEST PASS");
  }

  private static void scenarioASharedBankRejectsInstanceBound() throws Exception {
    withTempDb("l133-bank-a-", true, (db, bank) -> {
      exec(
          db,
          """
          INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,
              stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time,is_bound) VALUES
            (3001,201,1,'Mat_Tradable',3,0,5,0,0,'COMMON',0,'',NULL,1),
            (3002,201,2,'Eq_Boe_Sword',0,1,1,0,0,'EPIC',100.0,'',NULL,1)
          """);
      bank.initialize(CHAR_A, 1);
      expectReject(() -> bank.putItem(CHAR_A, 3, 0, 1, 1, 0, 0), "NONE is_bound=1 entered shared bank");
      expectReject(() -> bank.putItem(CHAR_A, 0, 1, 1, 1, 0, 1), "BoE is_bound=1 entered shared bank");
      require(countRows(db, "p8_bank_item") == 0, "rejected shared deposits inserted bank rows");
      require(queryInt(db, "SELECT stack_count FROM character_inventory WHERE id=3001") == 5, "bag row 3001 changed");
      require(queryInt(db, "SELECT is_bound FROM character_inventory WHERE id=3001") == 1, "bag row 3001 bind changed");
      require(queryInt(db, "SELECT stack_count FROM character_inventory WHERE id=3002") == 1, "bag row 3002 changed");
      require(queryInt(db, "SELECT is_bound FROM character_inventory WHERE id=3002") == 1, "bag row 3002 bind changed");
    });
  }

  private static void scenarioBModifiedBoeGuard() throws Exception {
    String prev = System.getProperty(TradeModels.REJECT_MODIFIED_BOE_PROP);
    try {
      System.setProperty(TradeModels.REJECT_MODIFIED_BOE_PROP, "true");
      withTempDb("l133-bank-b-on-", true, (db, bank) -> {
        exec(
            db,
            """
            INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,
                stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time,is_bound) VALUES
              (3101,201,2,'Eq_Boe_Sword',0,0,1,0,5,'EPIC',95.0,'',NULL,0),
              (3102,201,1,'Mat_Tradable',3,1,1,0,0,'COMMON',0,'',NULL,0)
            """);
        bank.initialize(CHAR_A, 1);
        expectReject(() -> bank.putItem(CHAR_A, 0, 0, 1, 1, 0, 0), "enhanced BoE entered shared bank");
        require(countRows(db, "p8_bank_item") == 0, "rejected enhanced BoE modified bank");

        var personal = bank.putItem(CHAR_A, 0, 0, 1, 0, 0, 0);
        require(personal.bankAfter().enhanceLevel() == 5 && personal.bankAfter().isBound() == 0, "personal deposit mismatch");
        expectReject(() -> bank.moveItem(CHAR_A, 0, 0, 0, 1, 1, 0, 0), "enhanced BoE moved 0->1");

        bank.putItem(CHAR_A, 3, 1, 1, 1, 0, 0);
        expectReject(() -> bank.moveItem(CHAR_A, 0, 0, 0, 1, 1, 0, 0), "enhanced BoE swapped 0->1");
        expectReject(() -> bank.moveItem(CHAR_A, 1, 0, 0, 1, 0, 0, 0), "enhanced BoE swapped 1->0");
      });

      System.setProperty(TradeModels.REJECT_MODIFIED_BOE_PROP, "false");
      withTempDb("l133-bank-b-off-", true, (db, bank) -> {
        exec(
            db,
            """
            INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,
                stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time,is_bound) VALUES
              (3111,201,2,'Eq_Boe_Sword',0,0,1,0,5,'EPIC',95.0,'',NULL,0),
              (3112,201,2,'Eq_Boe_Sword',0,1,1,0,5,'EPIC',90.0,'',NULL,0)
            """);
        var direct = bank.putItem(CHAR_A, 0, 0, 1, 1, 0, 0);
        require(direct.bankAfter() != null && direct.bankAfter().enhanceLevel() == 5, "direct shared deposit blocked when prop=false");
        bank.putItem(CHAR_A, 0, 1, 1, 0, 0, 0);
        var moved = bank.moveItem(CHAR_A, 0, 0, 0, 1, 1, 0, 1);
        require(moved.toAfter() != null && moved.toAfter().enhanceLevel() == 5, "personal->shared move blocked when prop=false");
        var wdAlt = bank.takeItem(CHAR_B, 1, 0, 1, 1, 0, 0);
        require(wdAlt.bagAfter() != null && wdAlt.bankAfter() == null, "alt withdraw from shared bank failed when prop=false");
      });
    } finally {
      restoreProperty(TradeModels.REJECT_MODIFIED_BOE_PROP, prev);
    }
  }

  private static void scenarioCPersonalBankNoLaunderAndSwapFidelity(boolean withSerialCols)
      throws Exception {
    withTempDb("l133-bank-c-" + withSerialCols + "-", withSerialCols, (db, bank) -> {
      exec(
          db,
          """
          INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,
              stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time,is_bound) VALUES
            (3201,201,2,'Eq_Boe_Sword',0,0,1,0,3,'EPIC',88.0,'opt1',NULL,1),
            (3202,201,1,'Mat_Tradable',3,1,10,0,0,'COMMON',0,'',NULL,1),
            (3203,201,1,'Mat_Tradable',3,2,2,0,0,'COMMON',0,'',NULL,0)
          """);
      var depSword = bank.putItem(CHAR_A, 0, 0, 1, 0, 0, 0);
      var depMat = bank.putItem(CHAR_A, 3, 1, 10, 0, 0, 1);
      require(depSword.bankAfter().isBound() == 1, "personal sword is_bound not 1");
      require(depMat.bankAfter().isBound() == 1, "personal mat is_bound not 1");
      require(queryInt(db, "SELECT is_bound FROM p8_bank_item WHERE id=" + depSword.bankAfter().id()) == 1, "db sword is_bound not 1");

      // Move to empty slot and partial split inside personal bank preserve is_bound=1.
      var moved = bank.moveItem(CHAR_A, 0, 0, 0, 1, 0, 0, 5);
      require(moved.toAfter().isBound() == 1, "moved sword lost is_bound");
      var split = bank.moveItem(CHAR_A, 0, 0, 1, 4, 0, 0, 6);
      require(split.fromAfter().isBound() == 1 && split.toAfter().isBound() == 1, "partial split lost is_bound");

      // Swap inside personal bank preserves is_bound=1 on both items.
      var swapped = bank.moveItem(CHAR_A, 0, 0, 5, 1, 0, 0, 6);
      require(swapped.fromAfter().isBound() == 1 && swapped.toAfter().isBound() == 1, "personal swap lost is_bound");

      // Moving or swapping personal bound item into shared bank must be rejected.
      expectReject(() -> bank.moveItem(CHAR_A, 0, 0, 6, 1, 1, 0, 0), "personal bound sword moved 0->1");
      bank.putItem(CHAR_A, 3, 2, 2, 1, 0, 0);
      expectReject(() -> bank.moveItem(CHAR_A, 0, 0, 6, 1, 1, 0, 0), "personal bound sword swapped 0->1");
      expectReject(() -> bank.moveItem(CHAR_A, 1, 0, 0, 2, 0, 0, 6), "shared item swapped 1->0 with bound sword");

      // Withdraw back to character_inventory must strictly restore is_bound=1.
      var wdSword = bank.takeItem(CHAR_A, 0, 0, 6, 1, 0, 10);
      var wdMat = bank.takeItem(CHAR_A, 0, 0, 5, 4, 3, 11);
      require(queryInt(db, "SELECT is_bound FROM character_inventory WHERE id=" + wdSword.bagAfter().id()) == 1,
          "withdrawn sword is_bound laundered");
      require(queryInt(db, "SELECT is_bound FROM character_inventory WHERE id=" + wdMat.bagAfter().id()) == 1,
          "withdrawn mat is_bound laundered");
    });
  }

  private static void scenarioDStackMergeIsolation() throws Exception {
    withTempDb("l133-bank-d-", true, (db, bank) -> {
      exec(
          db,
          """
          INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,
              stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time,is_bound) VALUES
            (3301,201,1,'Mat_Tradable',3,0,5,0,0,'COMMON',0,'',NULL,1),
            (3302,201,1,'Mat_Tradable',3,1,5,0,0,'COMMON',0,'',NULL,0),
            (3303,201,1,'Mat_Tradable',3,2,3,0,0,'COMMON',0,'',NULL,1),
            (3304,201,1,'Mat_Tradable',3,3,3,0,0,'COMMON',0,'',NULL,0)
          """);
      bank.putItem(CHAR_A, 3, 0, 5, 0, 0, 0);
      bank.putItem(CHAR_A, 3, 1, 5, 0, 0, 1);

      // Deposit merge across different is_bound states must fail both ways.
      expectReject(() -> bank.putItem(CHAR_A, 3, 3, 1, 0, 0, 0), "unbound merged onto bound bank slot");
      expectReject(() -> bank.putItem(CHAR_A, 3, 2, 1, 0, 0, 1), "bound merged onto unbound bank slot");

      // Withdraw merge across different is_bound states must fail both ways.
      expectReject(() -> bank.takeItem(CHAR_A, 0, 0, 0, 1, 3, 3), "bound bank merged onto unbound bag slot");
      expectReject(() -> bank.takeItem(CHAR_A, 0, 0, 1, 1, 3, 2), "unbound bank merged onto bound bag slot");

      // Same-bound-state merge succeeds and preserves is_bound.
      var mergedBound = bank.putItem(CHAR_A, 3, 2, 2, 0, 0, 0);
      require(mergedBound.bankAfter().stackCount() == 7 && mergedBound.bankAfter().isBound() == 1,
          "same bound deposit merge failed");
      var mergedUnbound = bank.putItem(CHAR_A, 3, 3, 2, 0, 0, 1);
      require(mergedUnbound.bankAfter().stackCount() == 7 && mergedUnbound.bankAfter().isBound() == 0,
          "same unbound deposit merge failed");
      var wdMergedBound = bank.takeItem(CHAR_A, 0, 0, 0, 2, 3, 2);
      require(wdMergedBound.bagAfter().count() == 3, "same bound withdraw merge failed");
      require(queryInt(db, "SELECT is_bound FROM character_inventory WHERE id=3303") == 1,
          "bag bound flag changed after same-bound merge");
    });
  }

  private static void scenarioELegacyBankTableLazyMigration() throws Exception {
    withTempDb("l133-bank-e-", true, (db, bank) -> {
      // Pre-create legacy p8_bank_item without is_bound column and insert a legacy row.
      exec(
          db,
          """
          CREATE TABLE p8_bank_item (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              owner_id INTEGER NOT NULL,
              category INTEGER NOT NULL,
              page INTEGER NOT NULL CHECK(page >= 0 AND page < 6),
              slot INTEGER NOT NULL CHECK(slot >= 0 AND slot < 48),
              item_row_id INTEGER NOT NULL,
              item_id TEXT NOT NULL,
              stack_count INTEGER NOT NULL CHECK(stack_count > 0),
              enhance_level INTEGER NOT NULL DEFAULT 0,
              grade TEXT NOT NULL DEFAULT '',
              durability REAL NOT NULL DEFAULT 0,
              option_choice TEXT NOT NULL DEFAULT '',
              UNIQUE (owner_id, category, page, slot)
          )
          """);
      exec(
          db,
          """
          INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,
              stack_count,enhance_level,grade,durability,option_choice)
          VALUES(201,0,0,0,1,'Mat_Tradable',4,0,'COMMON',0,'')
          """);
      exec(
          db,
          """
          INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,
              stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time,is_bound)
          VALUES(3401,201,2,'Eq_Boe_Sword',0,0,1,0,0,'EPIC',100.0,'',NULL,1)
          """);

      var legacyPage = bank.pageItems(CHAR_A, 0, 0);
      require(legacyPage.size() == 1 && legacyPage.get(0).isBound() == 0, "legacy row did not default to is_bound=0");

      var dep = bank.putItem(CHAR_A, 0, 0, 1, 0, 0, 1);
      require(dep.bankAfter().isBound() == 1, "new row after lazy migration lost is_bound=1");

      var wdLegacy = bank.takeItem(CHAR_A, 0, 0, 0, 4, 3, 5);
      require(queryInt(db, "SELECT is_bound FROM character_inventory WHERE id=" + wdLegacy.bagAfter().id()) == 0,
          "legacy row withdraw bind wrong");
      var wdBound = bank.takeItem(CHAR_A, 0, 0, 1, 1, 0, 6);
      require(queryInt(db, "SELECT is_bound FROM character_inventory WHERE id=" + wdBound.bagAfter().id()) == 1,
          "migrated bound row withdraw bind wrong");
    });
  }

  @FunctionalInterface
  private interface DbScenario {
    void run(Database db, BankService bank) throws Exception;
  }

  private static void withTempDb(String prefix, boolean withSerialCols, DbScenario scenario)
      throws Exception {
    Path tmpDir = Files.createTempDirectory(prefix);
    Path dbPath = tmpDir.resolve("test.db");
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
      db.applySchema();
      setupSchema(db, withSerialCols);
      seedBaseFixtures(db);
      scenario.run(db, new BankService(db));
    } finally {
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tmpDir);
    }
  }

  private static void setupSchema(Database db, boolean withSerialCols) throws Exception {
    String serialCols =
        withSerialCols
            ? "slot_key INTEGER NOT NULL DEFAULT 0, item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER DEFAULT 0,"
            : "";
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,"
            + serialCols
            + "slot_index INTEGER NOT NULL,"
            + "item_id TEXT NOT NULL,"
            + "item_row_id INTEGER NOT NULL,"
            + "grade TEXT DEFAULT 'LOW',"
            + "durability REAL DEFAULT 100,"
            + "stack_count INTEGER NOT NULL DEFAULT 1,"
            + "equipped INTEGER NOT NULL DEFAULT 0,"
            + "enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "option_choice TEXT DEFAULT '',"
            + "expire_time TEXT,"
            + "tab INTEGER NOT NULL DEFAULT 0,"
            + "is_bound INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS ItemInfo (
            row_id INTEGER NOT NULL,
            Id TEXT NOT NULL,
            BindType TEXT NOT NULL,
            InventoryTab TEXT NOT NULL,
            MaxStackCount INTEGER NOT NULL DEFAULT 1,
            PRIMARY KEY (row_id, Id)
        )
        """);
  }

  private static void seedBaseFixtures(Database db) throws Exception {
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(20,'l133_bank','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(201,20,0,'CharA',1,70,50000),(202,20,1,'CharB',2,70,50000)");
    exec(
        db,
        """
        INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount) VALUES
          (1,'Mat_Tradable','NONE','MATERIAL_TAB',99),
          (2,'Eq_Boe_Sword','BIND_ON_EQUIP','EQUIPMENT_TAB',1),
          (3,'Eq_Bop_Helm','BIND_ON_PICKUP','EQUIPMENT_TAB',1)
        """);
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static int countRows(Database db, String table) throws SQLException {
    return queryInt(db, "SELECT COUNT(*) FROM " + table);
  }

  private static int queryInt(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectReject(ThrowingAction action, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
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
