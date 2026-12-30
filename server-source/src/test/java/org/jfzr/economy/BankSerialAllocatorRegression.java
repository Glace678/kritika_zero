// 【模块职责】隔离验证仓库取物复用 InventorySerialAllocator.nextLowSerial 的跨表防撞与回滚契约。
// 【上游入口与下游输出】驱动 BankService.takeItem 与 StockIdentity.verify，校验 character_inventory/p14_salvage_recovery/economy_auction_escrow/item_serial_seq。
// 【线程模型与不变量】每次运行使用独立临时 SQLite 库；空槽取物单调递增且永不与恢复库/拍卖托管撞号，失败完整回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 BankItemTransfers 或 InventorySerialAllocator 后运行本回归验证跨表取号、堆叠合并、上界与回滚。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.util.SlotKey;

public final class BankSerialAllocatorRegression {
  private static final int CHAR_ID = 101;
  private static final int TAB = 3;
  private static final int CAT = 0;
  private static final long MAX_LOW = 0xFFFFFFFFL;

  private BankSerialAllocatorRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("bank-serial-allocator-regression-");
    try {
      verifyCrossTableCollisionAvoidance(work.resolve("cross-table.db"));
      verifyMergeKeepsExistingSerial(work.resolve("merge-serial.db"));
      verifyUpperBoundRejectionAndRollback(work.resolve("upper-bound.db"));
      verifyInsertFailureRollsBackSequence(work.resolve("seq-rollback.db"));
      verifyLegacyWithoutSalvageOrEscrowTables(work.resolve("legacy-db.db"));
      System.out.println("PASS: BankSerialAllocatorRegression (5/5 scenarios)");
    } finally {
      for (String name :
          new String[] {
            "cross-table.db", "merge-serial.db", "upper-bound.db", "seq-rollback.db", "legacy-db.db"
          }) {
        Files.deleteIfExists(work.resolve(name));
      }
      Files.deleteIfExists(work);
    }
  }

  private static void verifyCrossTableCollisionAvoidance(Path dbPath) throws Exception {
    try (var db = openDb(dbPath, true)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CAT);
      seedInventoryRow(db, 1, 100004L, 10);
      exec(db, "INSERT INTO p14_salvage_recovery(item_serial,item_serial_hi) VALUES(100005,0)");
      exec(db, "INSERT INTO economy_auction_escrow(oid,item_uid) VALUES(1,100006)");
      seedBankRow(db, 0, 5);

      var result = bank.takeItem(CHAR_ID, CAT, 0, 0, 2, TAB, 4);
      long withdrawnId = result.bagAfter().id();
      long withdrawnSerial = queryLong(db, "SELECT item_serial FROM character_inventory WHERE id=?", withdrawnId);
      long withdrawnHi = queryLong(db, "SELECT item_serial_hi FROM character_inventory WHERE id=?", withdrawnId);
      long nextSeq = queryLong(db, "SELECT next_serial FROM item_serial_seq WHERE id=1");

      require(withdrawnSerial > 100006L, "withdrawn serial must exceed 100006, got " + withdrawnSerial);
      require(withdrawnSerial == 100007L && withdrawnHi == 0L, "expected serial=100007 hi=0");
      require(nextSeq == 100008L, "item_serial_seq must advance to 100008, got " + nextSeq);
      try (Connection conn = db.open()) {
        StockIdentity.verify(conn, 100006L, 1);
        StockIdentity.verify(conn, withdrawnSerial, 1);
        require(StockIdentity.owned(conn, CHAR_ID, withdrawnId) == withdrawnSerial, "owned UID mismatch");
      }
      System.out.printf("PASS [1/5]: cross-table withdraw serial=%d nextSeq=%d%n", withdrawnSerial, nextSeq);
    }
  }

  private static void verifyMergeKeepsExistingSerial(Path dbPath) throws Exception {
    try (var db = openDb(dbPath, true)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CAT);
      seedItemInfo(db);
      seedInventoryRow(db, 1, 100004L, 10);
      exec(db, "INSERT INTO p14_salvage_recovery(item_serial,item_serial_hi) VALUES(100005,0)");
      exec(db, "INSERT INTO economy_auction_escrow(oid,item_uid) VALUES(1,100006)");
      seedBankRow(db, 0, 5);

      var merged = bank.takeItem(CHAR_ID, CAT, 0, 0, 3, TAB, 1);
      require(merged.bagAfter().count() == 13, "expected merged stack count 13");
      long serial = queryLong(db, "SELECT item_serial FROM character_inventory WHERE id=?", merged.bagAfter().id());
      require(serial == 100004L, "merge must preserve existing item_serial 100004, got " + serial);
      try (Connection conn = db.open()) {
        require(!StockIdentity.table(conn, "item_serial_seq"), "merge must not allocate from item_serial_seq");
      }
      System.out.println("PASS [2/5]: merge into existing stack preserves serial without allocating");
    }
  }

  private static void verifyUpperBoundRejectionAndRollback(Path dbPath) throws Exception {
    try (var db = openDb(dbPath, true)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CAT);
      exec(db, "INSERT INTO economy_auction_escrow(oid,item_uid) VALUES(1," + MAX_LOW + ")");
      seedBankRow(db, 0, 4);

      boolean rejected = false;
      try {
        bank.takeItem(CHAR_ID, CAT, 0, 0, 2, TAB, 4);
      } catch (IllegalArgumentException expected) {
        require("Inventory serial limit".equals(expected.getMessage()), "unexpected message: " + expected.getMessage());
        rejected = true;
      }
      require(rejected, "expected IllegalArgumentException at 0xFFFFFFFFL serial bound");
      require(queryLong(db, "SELECT count(*) FROM character_inventory") == 0L, "inventory must stay empty");
      require(queryLong(db, "SELECT stack_count FROM p8_bank_item WHERE owner_id=?", CHAR_ID) == 4L,
          "bank stack must remain 4 after rollback");
      System.out.println("PASS [3/5]: 0xFFFFFFFFL serial bound rejected and rolled back");
    }
  }

  private static void verifyInsertFailureRollsBackSequence(Path dbPath) throws Exception {
    try (var db = openDb(dbPath, true)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CAT);
      seedInventoryRow(db, 1, 100004L, 10);
      exec(db, "INSERT INTO economy_auction_escrow(oid,item_uid) VALUES(1,100006)");
      seedBankRow(db, 0, 4);

      var first = bank.takeItem(CHAR_ID, CAT, 0, 0, 1, TAB, 2);
      require(queryLong(db, "SELECT item_serial FROM character_inventory WHERE id=?", first.bagAfter().id()) == 100007L,
          "seed withdraw should allocate 100007");
      long seqBefore = queryLong(db, "SELECT next_serial FROM item_serial_seq WHERE id=1");
      exec(db, "CREATE TRIGGER fail_bag_insert BEFORE INSERT ON character_inventory BEGIN SELECT RAISE(IGNORE); END");

      boolean failed = false;
      try {
        bank.takeItem(CHAR_ID, CAT, 0, 0, 1, TAB, 3);
      } catch (SQLException expected) {
        failed = true;
      } finally {
        exec(db, "DROP TRIGGER IF EXISTS fail_bag_insert");
      }
      require(failed, "expected SQLException on blocked inventory insert");
      require(queryLong(db, "SELECT next_serial FROM item_serial_seq WHERE id=1") == seqBefore,
          "item_serial_seq must roll back on insert failure");
      require(queryLong(db, "SELECT stack_count FROM p8_bank_item WHERE owner_id=?", CHAR_ID) == 3L,
          "bank stack must remain 3 after rollback");
      System.out.println("PASS [4/5]: insert failure rolls back item_serial_seq and bank row");
    }
  }

  private static void verifyLegacyWithoutSalvageOrEscrowTables(Path dbPath) throws Exception {
    try (var db = openDb(dbPath, false)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CAT);
      try (Connection conn = db.open()) {
        require(!StockIdentity.table(conn, "p14_salvage_recovery"), "legacy db must lack salvage table");
        require(!StockIdentity.table(conn, "economy_auction_escrow"), "legacy db must lack escrow table");
      }
      seedBankRow(db, 0, 3);
      var first = bank.takeItem(CHAR_ID, CAT, 0, 0, 1, TAB, 2);
      var second = bank.takeItem(CHAR_ID, CAT, 0, 0, 2, TAB, 3);
      long s1 = queryLong(db, "SELECT item_serial FROM character_inventory WHERE id=?", first.bagAfter().id());
      long s2 = queryLong(db, "SELECT item_serial FROM character_inventory WHERE id=?", second.bagAfter().id());
      require(s1 == 1L && s2 == 2L, "expected legacy serials 1 and 2, got " + s1 + "," + s2);
      System.out.println("PASS [5/5]: legacy schema without salvage/escrow tables allocates safely");
    }
  }

  private static Database openDb(Path dbPath, boolean withExternalTables) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    var db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL,
            slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER DEFAULT 0,
            item_id TEXT NOT NULL,
            item_row_id INTEGER DEFAULT 0,
            grade TEXT DEFAULT 'LOW',
            durability REAL DEFAULT 100,
            stack_count INTEGER DEFAULT 1,
            equipped INTEGER DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            option_choice TEXT,
            expire_time TEXT,
            tab INTEGER NOT NULL DEFAULT 0
        )
        """);
    if (withExternalTables) {
      exec(
          db,
          """
          CREATE TABLE IF NOT EXISTS p14_salvage_recovery(
              ticket INTEGER PRIMARY KEY AUTOINCREMENT,
              item_serial INTEGER NOT NULL,
              item_serial_hi INTEGER DEFAULT 0
          )
          """);
      exec(
          db,
          """
          CREATE TABLE IF NOT EXISTS economy_auction_escrow(
              oid INTEGER PRIMARY KEY,
              item_uid INTEGER NOT NULL UNIQUE
          )
          """);
    }
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(10,'bank_serial_tester','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(101,10,0,'BankSerialTester',1,60,50000)");
    return db;
  }

  private static void seedItemInfo(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT DEFAULT 'NONE', "
            + "InventoryTab TEXT DEFAULT 'MATERIAL_TAB', MaxStackCount INTEGER DEFAULT 999)");
    exec(
        db,
        "INSERT OR IGNORE INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount) "
            + "VALUES(99,'Event_Bind_EnhanceStone','NONE','MATERIAL_TAB',999)");
  }

  private static void seedInventoryRow(Database db, int slot, long serial, int count) throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
            + "VALUES(101,"
            + SlotKey.of(slot)
            + ","
            + slot
            + ","
            + serial
            + ",0,99,'Event_Bind_EnhanceStone',3,"
            + count
            + ",0,0,'RARE',100,'')");
  }

  private static void seedBankRow(Database db, int slot, int count) throws Exception {
    exec(
        db,
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice) "
            + "VALUES(101,0,0,"
            + slot
            + ",99,'Event_Bind_EnhanceStone',"
            + count
            + ",0,'RARE',100,'')");
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (var conn = db.open(); var ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "query returned no rows: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
