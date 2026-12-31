// 【模块职责】对抗验证 p8_bank_item.is_bound 持久化、已绑定装备共享仓阻断、个人仓防洗白、合堆隔离与旧库兼容。
// 【上游入口与下游输出】直接驱动 BankService 在隔离临时 SQLite 库中验证 5 组对抗与兼容场景。
// 【线程模型与不变量】每组场景使用独立临时库；拒绝操作零变更，个人仓存取保留 is_bound 与 item_serial/given_name。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译并执行本类。
package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class BankIsBoundPersistenceRegression {
  private static final long CHAR_A = 301L;
  private static final long CHAR_B = 302L;

  private BankIsBoundPersistenceRegression() {}

  public static void main(String[] args) throws Exception {
    verifyDirectSharedDepositRejected();
    verifyPersonalToSharedMoveRejected();
    verifyPersonalRoundTripPreservesBoundAndGivenName();
    verifyStackMergeIsolationByBoundFlag();
    verifyLegacyDbMissingBoundColumns();
    System.out.println("BANK_IS_BOUND_PERSISTENCE_REGRESSION PASS (5/5)");
  }

  private static void verifyDirectSharedDepositRejected() throws Exception {
    withTempDb("bank-bound-1-", true, true, (db, bank) -> {
      exec(
          db,
          """
          INSERT INTO character_inventory(id,character_id,item_serial,item_row_id,item_id,tab,slot_index,
              stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time,is_bound)
          VALUES(4001,301,8101,2,'Eq_Boe_Blade',0,0,1,0,0,'EPIC',100.0,'',NULL,1)
          """);
      bank.initialize(CHAR_A, 1);
      expectReject(
          () -> bank.putItem(CHAR_A, 0, 0, 1, 1, 0, 0),
          "is_bound=1 BoE equipment directly entered shared bank");
      require(countRows(db, "p8_bank_item") == 0, "rejected shared deposit inserted bank row");
      require(
          queryInt(db, "SELECT is_bound FROM character_inventory WHERE id=4001") == 1,
          "bag item is_bound mutated after rejected shared deposit");
    });
  }

  private static void verifyPersonalToSharedMoveRejected() throws Exception {
    withTempDb("bank-bound-2-", true, true, (db, bank) -> {
      exec(
          db,
          """
          INSERT INTO character_inventory(id,character_id,item_serial,item_row_id,item_id,tab,slot_index,
              stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time,is_bound) VALUES
            (4011,301,8111,2,'Eq_Boe_Blade',0,0,1,0,0,'EPIC',100.0,'',NULL,1),
            (4012,301,8112,1,'Mat_Tradable',3,1,2,0,0,'COMMON',0.0,'',NULL,0)
          """);
      var dep = bank.putItem(CHAR_A, 0, 0, 1, 0, 0, 0);
      require(dep.bankAfter().isBound() == 1, "personal deposit did not persist is_bound=1");

      // Empty shared slot move must be rejected.
      expectReject(
          () -> bank.moveItem(CHAR_A, 0, 0, 0, 1, 1, 0, 0),
          "is_bound=1 BoE moved personal->shared empty slot");

      // Swap in both directions (0->1 and 1->0) must be rejected.
      bank.putItem(CHAR_A, 3, 1, 2, 1, 0, 0);
      expectReject(
          () -> bank.moveItem(CHAR_A, 0, 0, 0, 1, 1, 0, 0),
          "is_bound=1 BoE swapped 0->1 into shared bank");
      expectReject(
          () -> bank.moveItem(CHAR_A, 1, 0, 0, 2, 0, 0, 0),
          "shared item swapped 1->0 with personal is_bound=1 BoE");

      // Personal slot still holds bound BoE with is_bound=1; shared slot untouched.
      require(
          queryInt(db, "SELECT is_bound FROM p8_bank_item WHERE owner_id=301 AND category=0 AND slot=0")
              == 1,
          "personal bound BoE lost is_bound after rejected moves");
      require(
          queryInt(db, "SELECT COUNT(*) FROM p8_bank_item WHERE category=1 AND item_id='Eq_Boe_Blade'")
              == 0,
          "bound BoE leaked into shared bank");
    });
  }

  private static void verifyPersonalRoundTripPreservesBoundAndGivenName() throws Exception {
    withTempDb("bank-bound-3-", true, true, (db, bank) -> {
      exec(
          db,
          """
          CREATE TABLE IF NOT EXISTS p12_equipment_given_name (
              character_id INTEGER NOT NULL,
              item_serial INTEGER NOT NULL,
              given_name TEXT NOT NULL,
              updated_at INTEGER NOT NULL,
              PRIMARY KEY (character_id, item_serial)
          )
          """);
      exec(
          db,
          """
          INSERT INTO character_inventory(id,character_id,item_serial,item_row_id,item_id,tab,slot_index,
              stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time,is_bound) VALUES
            (4021,301,9527,2,'Eq_Boe_Blade',0,0,1,0,4,'EPIC',92.5,'optA',NULL,1),
            (4022,301,9528,1,'Mat_Tradable',3,1,3,0,0,'COMMON',0.0,'',NULL,0)
          """);
      exec(
          db,
          "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
              + "VALUES(301,9527,'BoundSoulBlade',1700000100)");

      var dep = bank.putItem(CHAR_A, 0, 0, 1, 0, 0, 0);
      require(dep.bankAfter().isBound() == 1, "bank row is_bound != 1");
      require(countRows(db, "p8_bank_item_ext_attr") == 1, "given_name ext attr not captured");

      // Swap inside personal bank with an unbound stack, then withdraw back to bag.
      bank.putItem(CHAR_A, 3, 1, 3, 0, 0, 1);
      var swapped = bank.moveItem(CHAR_A, 0, 0, 0, 1, 0, 0, 1);
      require(swapped.toAfter().isBound() == 1, "swapped bound item lost is_bound");
      require(swapped.fromAfter().isBound() == 0, "swapped unbound item gained is_bound");

      var wd = bank.takeItem(CHAR_A, 0, 0, 1, 1, 0, 5);
      long restoredId = wd.bagAfter().id();
      require(
          queryInt(db, "SELECT is_bound FROM character_inventory WHERE id=" + restoredId) == 1,
          "withdrawn BoE equipment was laundered to is_bound=0");
      long restoredSerial =
          queryLong(db, "SELECT item_serial FROM character_inventory WHERE id=" + restoredId);
      require(
          queryString(
                  db,
                  "SELECT given_name FROM p12_equipment_given_name WHERE character_id=301 AND item_serial="
                      + restoredSerial)
              .equals("BoundSoulBlade"),
          "given_name lost during bound item round-trip (item_serial column mismatch)");
    });
  }

  private static void verifyStackMergeIsolationByBoundFlag() throws Exception {
    withTempDb("bank-bound-4-", true, true, (db, bank) -> {
      exec(
          db,
          """
          INSERT INTO character_inventory(id,character_id,item_serial,item_row_id,item_id,tab,slot_index,
              stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time,is_bound) VALUES
            (4031,301,8201,1,'Mat_Tradable',3,0,4,0,0,'COMMON',0.0,'',NULL,1),
            (4032,301,8202,1,'Mat_Tradable',3,1,4,0,0,'COMMON',0.0,'',NULL,0),
            (4033,301,8203,1,'Mat_Tradable',3,2,2,0,0,'COMMON',0.0,'',NULL,1),
            (4034,301,8204,1,'Mat_Tradable',3,3,2,0,0,'COMMON',0.0,'',NULL,0)
          """);
      bank.putItem(CHAR_A, 3, 0, 4, 0, 0, 0);
      bank.putItem(CHAR_A, 3, 1, 4, 0, 0, 1);

      // Cross-bound merges must fail in personal bank and bag in both directions.
      expectReject(() -> bank.putItem(CHAR_A, 3, 3, 1, 0, 0, 0), "unbound merged onto bound bank");
      expectReject(() -> bank.putItem(CHAR_A, 3, 2, 1, 0, 0, 1), "bound merged onto unbound bank");
      expectReject(() -> bank.takeItem(CHAR_A, 0, 0, 0, 1, 3, 3), "bound bank merged onto unbound bag");
      expectReject(() -> bank.takeItem(CHAR_A, 0, 0, 1, 1, 3, 2), "unbound bank merged onto bound bag");

      // Same-bound merges succeed and preserve is_bound.
      var depBound = bank.putItem(CHAR_A, 3, 2, 1, 0, 0, 0);
      require(depBound.bankAfter().stackCount() == 5 && depBound.bankAfter().isBound() == 1,
          "bound+bound bank merge failed");
      var wdBound = bank.takeItem(CHAR_A, 0, 0, 0, 2, 3, 2);
      require(wdBound.bagAfter().count() == 3, "bound+bound bag merge failed");
      require(
          queryInt(db, "SELECT is_bound FROM character_inventory WHERE id=4033") == 1,
          "bound+bound bag merge altered is_bound");
    });
  }

  private static void verifyLegacyDbMissingBoundColumns() throws Exception {
    // Case 5a: Legacy p8_bank_item without is_bound AND legacy character_inventory without is_bound (with serial cols).
    runLegacyWithoutInventoryBound(true);
    // Case 5b: Legacy p8_bank_item without is_bound AND legacy character_inventory without is_bound or serial cols.
    runLegacyWithoutInventoryBound(false);
  }

  private static void runLegacyWithoutInventoryBound(boolean withSerialCols) throws Exception {
    withTempDb("bank-bound-5-" + withSerialCols + "-", withSerialCols, false, (db, bank) -> {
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
          VALUES(301,0,0,0,1,'Mat_Tradable',3,0,'COMMON',0.0,'')
          """);
      exec(
          db,
          """
          INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,
              stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time)
          VALUES(4041,301,2,'Eq_Boe_Blade',0,0,1,0,0,'EPIC',100.0,'',NULL)
          """);

      // ensureSchema auto-adds p8_bank_item.is_bound and reads legacy row as 0.
      var items = bank.pageItems(CHAR_A, 0, 0);
      require(items.size() == 1 && items.get(0).isBound() == 0, "legacy bank row did not default to 0");

      // Deposit from legacy character_inventory (missing is_bound) defaults to 0 and succeeds.
      var dep = bank.putItem(CHAR_A, 0, 0, 1, 1, 0, 0);
      require(dep.bankAfter().isBound() == 0, "legacy bag deposit should default is_bound=0");

      // Withdraw to CHAR_B into legacy character_inventory (missing is_bound) succeeds without crash.
      var wd = bank.takeItem(CHAR_B, 1, 0, 0, 1, 0, 2);
      require(wd.bankAfter() == null && wd.bagAfter().count() == 1, "legacy withdraw failed");
    });
  }

  @FunctionalInterface
  private interface DbScenario {
    void run(Database db, BankService bank) throws Exception;
  }

  private static void withTempDb(
      String prefix, boolean withSerialCols, boolean withInventoryBoundCol, DbScenario scenario)
      throws Exception {
    Path tmpDir = Files.createTempDirectory(prefix);
    Path dbPath = tmpDir.resolve("test.db");
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
      db.applySchema();
      setupSchema(db, withSerialCols, withInventoryBoundCol);
      seedFixtures(db);
      scenario.run(db, new BankService(db));
    } finally {
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tmpDir);
    }
  }

  private static void setupSchema(
      Database db, boolean withSerialCols, boolean withInventoryBoundCol) throws Exception {
    String serialCols =
        withSerialCols
            ? "slot_key INTEGER NOT NULL DEFAULT 0, item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER DEFAULT 0,"
            : "";
    String boundCol = withInventoryBoundCol ? ", is_bound INTEGER NOT NULL DEFAULT 0" : "";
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
            + "tab INTEGER NOT NULL DEFAULT 0"
            + boundCol
            + ")");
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

  private static void seedFixtures(Database db) throws Exception {
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(30,'bound_test','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(301,30,0,'MainChar',1,70,50000),(302,30,1,'AltChar',2,70,50000)");
    exec(
        db,
        """
        INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount) VALUES
          (1,'Mat_Tradable','NONE','MATERIAL_TAB',99),
          (2,'Eq_Boe_Blade','BIND_ON_EQUIP','EQUIPMENT_TAB',1)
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

  private static long queryLong(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static String queryString(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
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
