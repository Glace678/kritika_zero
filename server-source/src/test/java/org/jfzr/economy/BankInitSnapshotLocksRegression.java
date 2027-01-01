// 【模块职责】验证 BankService.initializeSnapshot 在单写事务内原子返回第 0 页物品与未过期活跃锁。
// 【上游入口与下游输出】直接调用包内 BankService.initializeSnapshot 与 BankSync.initBankResult，核对临时 SQLite 库读回结果。
// 【线程模型与不变量】每个用例独占临时 SQLite 数据库并在 finally 中清理，确保缺表、过期锁、边界时间戳与共享仓归属均一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 BankService/BankSync 后先执行 python3 server-source/build.py，再编译并运行本类。
package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.Phase8EconomyCodec;

public final class BankInitSnapshotLocksRegression {
  private static final long ACCOUNT_ID = 10L;
  private static final long CHAR_A = 101L;
  private static final long CHAR_B = 102L;
  private static final int CATEGORY_PERSONAL = 0;
  private static final int CATEGORY_SHARED = 1;
  private static final long NOW_MS = 1_700_000_000_000L;

  private BankInitSnapshotLocksRegression() {}

  public static void main(String[] args) throws Exception {
    verifyMissingLockTableReturnsEmptyLocks();
    verifyActiveAndExpiredLocksInPersonalBank();
    verifySharedBankResolvesAccountOwnerLocks();
    System.out.println("BANK_INIT_SNAPSHOT_LOCKS_REGRESSION PASS");
  }

  private static void verifyMissingLockTableReturnsEmptyLocks() throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-init-snap-missing-lock-table-");
    Path dbPath = tmpDir.resolve("bank.db");
    try (var db = new Database(dbPath.toString())) {
      seedCharacters(db);
      var bank = new BankService(db);
      bank.initialize(CHAR_A, CATEGORY_PERSONAL);
      exec(
          db,
          "INSERT INTO p8_bank_item(id,owner_id,category,page,slot,item_row_id,item_id,stack_count,"
              + "enhance_level,grade,durability,option_choice) "
              + "VALUES(501,101,0,0,0,20,'Weapon_01',1,0,'MIDDLE',100.0,'')");

      var snap = bank.initializeSnapshot(CHAR_A, CATEGORY_PERSONAL, NOW_MS);
      require(snap.pageItems().size() == 1, "expected 1 page-0 item when lock table absent");
      require(snap.pageItems().getFirst().id() == 501L, "expected item 501 on page 0");
      require(snap.locks().isEmpty(), "expected empty locks when p12_bank_item_lock absent");

      var defaultTimeSnap = bank.initializeSnapshot(CHAR_A, CATEGORY_PERSONAL);
      require(defaultTimeSnap.locks().isEmpty(), "2-arg overload should also return empty locks");
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void verifyActiveAndExpiredLocksInPersonalBank() throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-init-snap-active-locks-");
    Path dbPath = tmpDir.resolve("bank.db");
    try (var db = new Database(dbPath.toString())) {
      seedCharacters(db);
      var bank = new BankService(db);
      bank.initialize(CHAR_A, CATEGORY_PERSONAL);
      bank.initialize(CHAR_B, CATEGORY_PERSONAL);
      try (Connection c = db.open()) {
        InventoryActionDao.ensureBankItemLockSchema(c);
      }
      exec(
          db,
          "INSERT INTO p8_bank_item(id,owner_id,category,page,slot,item_row_id,item_id,stack_count,"
              + "enhance_level,grade,durability,option_choice) VALUES"
              + "(601,101,0,0,0,20,'Weapon_01',1,0,'MIDDLE',100.0,''),"
              + "(602,101,0,0,2,20,'Weapon_02',1,0,'MIDDLE',100.0,''),"
              + "(603,101,0,0,1,20,'Weapon_03',1,0,'MIDDLE',100.0,''),"
              + "(604,101,0,0,3,20,'Weapon_04',1,0,'MIDDLE',100.0,''),"
              + "(605,102,0,0,0,20,'Weapon_05',1,0,'MIDDLE',100.0,'')");
      // 601 expired (< NOW_MS), 604 boundary (== NOW_MS, expired), 602 & 603 active, 605 other owner
      exec(db, "INSERT INTO p12_bank_item_lock VALUES(601,101,0," + (NOW_MS - 1L) + ")");
      exec(db, "INSERT INTO p12_bank_item_lock VALUES(602,101,0," + (NOW_MS + 60_000L) + ")");
      exec(db, "INSERT INTO p12_bank_item_lock VALUES(603,101,0," + (NOW_MS + 30_000L) + ")");
      exec(db, "INSERT INTO p12_bank_item_lock VALUES(604,101,0," + NOW_MS + ")");
      exec(db, "INSERT INTO p12_bank_item_lock VALUES(605,102,0," + (NOW_MS + 90_000L) + ")");

      var snap = bank.initializeSnapshot(CHAR_A, CATEGORY_PERSONAL, NOW_MS);
      require(snap.pageItems().size() == 4, "expected 4 page-0 items for CHAR_A");
      require(snap.locks().size() == 2, "expected exactly 2 active unexpired locks");
      require(snap.locks().get(0).bankItemId() == 603L, "locks ordered by slot: slot 1 first");
      require(snap.locks().get(0).slot() == 1, "first lock slot should be 1");
      require(snap.locks().get(1).bankItemId() == 602L, "locks ordered by slot: slot 2 second");
      require(snap.locks().get(1).slot() == 2, "second lock slot should be 2");

      Packet pkt = BankSync.initBankResult(0, CATEGORY_PERSONAL, snap.locks());
      PacketReader reader = new PacketReader(pkt.body());
      require(reader.u32() == 0L, "initBankResult result=0");
      require(reader.u32() == 0L, "initBankResult category=0");
      require(reader.u16() == OpcodeHash.hash16("BankItemLockInfo"), "BankItemLockInfo tag");
      require(reader.u16() == Phase8EconomyCodec.MAP_TAG, "MAP_TAG");
      require(reader.u32() == 2L, "encoded lock count=2");
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void verifySharedBankResolvesAccountOwnerLocks() throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-init-snap-shared-locks-");
    Path dbPath = tmpDir.resolve("bank.db");
    try (var db = new Database(dbPath.toString())) {
      seedCharacters(db);
      var bank = new BankService(db);
      bank.initialize(CHAR_A, CATEGORY_SHARED);
      try (Connection c = db.open()) {
        InventoryActionDao.ensureBankItemLockSchema(c);
      }
      exec(
          db,
          "INSERT INTO p8_bank_item(id,owner_id,category,page,slot,item_row_id,item_id,stack_count,"
              + "enhance_level,grade,durability,option_choice) VALUES"
              + "(701," + ACCOUNT_ID + ",1,0,4,20,'Shared_01',1,0,'EPIC',100.0,''),"
              + "(702," + ACCOUNT_ID + ",1,0,5,20,'Shared_02',1,0,'EPIC',100.0,'')");
      exec(db, "INSERT INTO p12_bank_item_lock VALUES(701," + ACCOUNT_ID + ",1," + (NOW_MS + 5_000L) + ")");
      exec(db, "INSERT INTO p12_bank_item_lock VALUES(702," + ACCOUNT_ID + ",1," + (NOW_MS - 5_000L) + ")");

      // Both CHAR_A and CHAR_B share ACCOUNT_ID for CATEGORY_SHARED.
      var snapB = bank.initializeSnapshot(CHAR_B, CATEGORY_SHARED, NOW_MS);
      require(snapB.pageItems().size() == 2, "CHAR_B should see 2 shared bank page-0 items");
      require(snapB.locks().size() == 1, "CHAR_B should see 1 active shared bank lock");
      require(snapB.locks().getFirst().bankItemId() == 701L, "expected shared lock for item 701");
      require(snapB.locks().getFirst().slot() == 4, "expected shared lock at slot 4");
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void seedCharacters(Database db) throws Exception {
    db.applySchema();
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(" + ACCOUNT_ID + ",'snap_test','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
            + "(" + CHAR_A + "," + ACCOUNT_ID + ",0,'Alpha',1,70,50000),"
            + "(" + CHAR_B + "," + ACCOUNT_ID + ",1,'Beta',2,70,60000)");
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void deleteTempDb(Path tmpDir, Path dbPath) throws Exception {
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(tmpDir);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("BankInitSnapshotLocksRegression failed: " + message);
    }
  }
}
