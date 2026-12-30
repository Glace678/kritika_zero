/* 【模块职责】L123 全表资产守恒与跨容器 ItemSerial 唯一性契约回归（9 阶段正向全链路 + 13 项负向自检）。
 * 【上游入口与下游输出】独立 main 入口驱动真实 SQLite、InventorySerialAllocator/AuctionEscrow 与 L123InvariantSentinel.assertAll(db)。
 * 【线程模型与不变量】每次用例使用隔离临时 SQLite 库，零修改生产代码与真实存档；正向 0 违规且每步 < 50ms，负向 100% 拦截。
 * 【安全修改指南（供人类与轻量 AI 阅读）】经 build.py 编译主类后使用 JDK 21 javac+java 独立运行本测试；新增托管表时同步扩展正负用例。
 */

package org.jfzr.contract;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.contract.L123InvariantSentinel.Report;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.feature.WriteTxn;
import org.jfzr.util.SlotKey;

public final class L123AssetInvariantContractTest {
  private static final double MAX_SENTINEL_MS = 50.0;
  private static final long ACCOUNT_A = 1L;
  private static final long ACCOUNT_B = 2L;
  private static final long CHAR_A = 1001L;
  private static final long CHAR_B = 1002L;

  private record LifecycleSerials(
      long sword, long armor, long mat, long ring, long helm, long boots) {}

  @FunctionalInterface
  private interface FaultInjector {
    void inject(Database db) throws Exception;
  }

  private L123AssetInvariantContractTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l123-asset-invariant-");
    try {
      int positiveStages = runNineStageLifecycle(workDir.resolve("lifecycle.db"));
      int negativeCases = runNegativeSelfChecks(workDir);
      System.out.printf(
          "PASS L123AssetInvariantContractTest positiveStages=%d negativeCases=%d%n",
          positiveStages, negativeCases);
    } finally {
      cleanupDirectory(workDir);
    }
  }

  private static int runNineStageLifecycle(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      L123InvariantSentinel.assertAll(db);
      LifecycleSerials s = stage1LootGrant(db);
      stage2Enhance(db, s);
      stage3SalvageEscrow(db, s);
      stage4MerchantSaleEscrow(db, s);
      stage5TradeEscrowAndSettle(db, s);
      stage6AuctionListEscrow(db, s);
      stage7AuctionSettle(db, s);
      stage8MailHoldAndClaim(db, s);
    }
    try (Database reopened = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      assertStepOk(reopened, "Stage9-ColdRestart");
    }
    return 9;
  }

  private static LifecycleSerials stage1LootGrant(Database db) throws Exception {
    LifecycleSerials s;
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      s = new LifecycleSerials(
          InventorySerialAllocator.nextLowSerial(conn),
          InventorySerialAllocator.nextLowSerial(conn),
          InventorySerialAllocator.nextLowSerial(conn),
          InventorySerialAllocator.nextLowSerial(conn),
          InventorySerialAllocator.nextLowSerial(conn),
          InventorySerialAllocator.nextLowSerial(conn));
      insertInv(conn, CHAR_A, 0, 0, s.sword(), 0L, "EQ_Sword_01", 101, 1);
      insertInv(conn, CHAR_A, 0, 1, s.armor(), 0L, "EQ_Armor_01", 102, 1);
      insertInv(conn, CHAR_A, 3, 0, s.mat(), 0L, "Material_Crystal_01", 201, 10);
      insertInv(conn, CHAR_A, 0, 2, s.ring(), 0L, "EQ_Ring_01", 103, 1);
      insertInv(conn, CHAR_A, 0, 3, s.helm(), 0L, "EQ_Helm_01", 104, 1);
      insertInv(conn, CHAR_A, 0, 4, s.boots(), 0L, "EQ_Boots_01", 105, 1);
      tx.commit();
    }
    assertStepOk(db, "Stage1-LootGrant");
    return s;
  }

  private static void stage2Enhance(Database db, LifecycleSerials s) throws Exception {
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      exec(conn, "UPDATE game_character SET gold = gold - 5000 WHERE id = ?", CHAR_A);
      exec(conn, "UPDATE character_inventory SET stack_count = stack_count - 2 WHERE character_id=? AND item_serial=?", CHAR_A, s.mat());
      exec(conn, "UPDATE character_inventory SET enhance_level = enhance_level + 1 WHERE character_id=? AND item_serial=?", CHAR_A, s.sword());
      tx.commit();
    }
    assertStepOk(db, "Stage2-Enhance");
  }

  private static void stage3SalvageEscrow(Database db, LifecycleSerials s) throws Exception {
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      exec(conn, "DELETE FROM character_inventory WHERE character_id=? AND item_serial=?", CHAR_A, s.armor());
      exec(conn,
          "INSERT INTO p14_salvage_recovery(uid,fee,native_bytes,id,character_id,slot_key,slot_index,"
              + "item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab) "
              + "VALUES(?,1000,X'0102',50001,?,?,1,?,0,'EQ_Armor_01',102,'RARE',100.0,1,0,0,0)",
          s.armor(), CHAR_A, SlotKey.of(1), s.armor());
      long shardSerial = InventorySerialAllocator.nextLowSerial(conn);
      insertInv(conn, CHAR_A, 3, 1, shardSerial, 0L, "Material_Shard_01", 202, 5);
      tx.commit();
    }
    assertStepOk(db, "Stage3-SalvageEscrow");
  }

  private static void stage4MerchantSaleEscrow(Database db, LifecycleSerials s) throws Exception {
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      exec(conn, "DELETE FROM character_inventory WHERE character_id=? AND item_serial=?", CHAR_A, s.sword());
      exec(conn,
          "INSERT INTO track2_merchant_sale(owner,vendor,sold_for,original_instance,was_full,original_tab,"
              + "original_slot,item_id,item_row_id,serial_lo,serial_hi,grade,durability,enhance_level,amount) "
              + "VALUES(?,'VendorTown',2500,1,1,0,0,'EQ_Sword_01',101,?,0,'RARE',100.0,1,1)",
          CHAR_A, s.sword());
      exec(conn, "UPDATE game_character SET gold = gold + 2500 WHERE id = ?", CHAR_A);
      tx.commit();
    }
    assertStepOk(db, "Stage4-MerchantSaleEscrow");
  }

  private static void stage5TradeEscrowAndSettle(Database db, LifecycleSerials s) throws Exception {
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      exec(conn, "DELETE FROM character_inventory WHERE character_id=? AND item_serial=?", CHAR_A, s.ring());
      exec(conn, "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,created_at,updated_at) VALUES('tr-l123-1',?,?,'HeroB','OPEN',1700000000,1700000000)", CHAR_A, CHAR_B);
      exec(conn,
          "INSERT INTO trade_escrow_items(trade_id,owner_id,item_uid,origin_uid,item_id,item_row_id,grade,"
              + "durability,stack_count,enhance_level,tab,origin_slot,state) "
              + "VALUES('tr-l123-1',?,?,?,'EQ_Ring_01',103,'RARE',100.0,1,0,0,2,'HELD')",
          CHAR_A, s.ring(), s.ring());
      tx.commit();
    }
    assertStepOk(db, "Stage5a-TradeEscrowHeld");
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      exec(conn, "UPDATE trade_escrow_items SET state='SETTLED' WHERE trade_id='tr-l123-1'");
      exec(conn, "UPDATE trade_sessions SET status='COMMITTED' WHERE trade_id='tr-l123-1'");
      insertInv(conn, CHAR_B, 0, 0, s.ring(), 0L, "EQ_Ring_01", 103, 1);
      tx.commit();
    }
    assertStepOk(db, "Stage5b-TradeSettled");
  }

  private static void stage6AuctionListEscrow(Database db, LifecycleSerials s) throws Exception {
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      exec(conn, "DELETE FROM character_inventory WHERE character_id=? AND item_serial=?", CHAR_A, s.helm());
      exec(conn,
          "INSERT INTO auction_listings(seller_id,item_uid,origin_uid,item_id,item_row_id,category,grade,"
              + "durability,item_level,stack_count,enhance_level,tab,origin_slot,buyout_price,start_bid,"
              + "current_bid,current_bidder_id,fee_bps,created_at,expires_at,status) "
              + "VALUES(?,?,?,'EQ_Helm_01',104,'EQUIP','RARE',100.0,50,1,0,0,3,20000,10000,0,0,500,1700000000,1700086400,'ACTIVE')",
          CHAR_A, s.helm(), s.helm());
      long matRowId = queryLong(conn, "SELECT id FROM character_inventory WHERE character_id=? AND item_serial=?", CHAR_A, s.mat());
      AuctionEscrow.register(conn, CHAR_A, matRowId, 8, 500L, 1_900_000_000L);
      tx.commit();
    }
    assertStepOk(db, "Stage6-AuctionListEscrow");
  }

  private static void stage7AuctionSettle(Database db, LifecycleSerials s) throws Exception {
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      exec(conn, "UPDATE auction_listings SET status='SOLD' WHERE item_uid=?", s.helm());
      exec(conn, "UPDATE game_character SET gold = gold - 20000 WHERE id=?", CHAR_B);
      exec(conn, "UPDATE game_character SET gold = gold + 19000 WHERE id=?", CHAR_A);
      insertInv(conn, CHAR_B, 0, 1, s.helm(), 0L, "EQ_Helm_01", 104, 1);
      long escrowOid = queryLong(conn, "SELECT oid FROM economy_auction_escrow WHERE item_uid=?", s.mat());
      AuctionEscrow.settle(conn, CHAR_B, escrowOid, 8, 1_800_000_000L, false);
      tx.commit();
    }
    assertStepOk(db, "Stage7-AuctionSettle");
  }

  private static void stage8MailHoldAndClaim(Database db, LifecycleSerials s) throws Exception {
    long mailId;
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      exec(conn, "DELETE FROM character_inventory WHERE character_id=? AND item_serial=?", CHAR_A, s.boots());
      exec(conn, "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity) VALUES(?,1,'L123','Delivery',1700000100,1500,'EQ_Boots_01',1)", CHAR_B);
      mailId = queryLong(conn, "SELECT id FROM track2_mail WHERE owner=? AND milestone=1", CHAR_B);
      exec(conn,
          "INSERT INTO mail_attachments(mail_id,item_uid,origin_uid,item_id,item_row_id,grade,durability,"
              + "stack_count,enhance_level,tab,origin_slot,state) VALUES(?,?,?,'EQ_Boots_01',105,'RARE',100.0,1,0,0,4,'HELD')",
          mailId, s.boots(), s.boots());
      tx.commit();
    }
    assertStepOk(db, "Stage8a-MailHeld");
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      exec(conn, "UPDATE mail_attachments SET state='CLAIMED' WHERE mail_id=?", mailId);
      exec(conn, "UPDATE track2_mail SET claimed=1 WHERE id=?", mailId);
      exec(conn, "UPDATE game_character SET gold = gold + 1500 WHERE id=?", CHAR_B);
      insertInv(conn, CHAR_B, 0, 2, s.boots(), 0L, "EQ_Boots_01", 105, 1);
      tx.commit();
    }
    assertStepOk(db, "Stage8b-MailClaimed");
  }

  private static int runNegativeSelfChecks(Path workDir) throws Exception {
    int checks = 0;
    checks += runCurrencyAndStackNegatives(workDir);
    checks += runBagAndEscrowCollisionNegatives(workDir);
    checks += runMarketAndHighWordCollisionNegatives(workDir);
    checks += verifyLeakedLockNegative(workDir.resolve("neg-lock.db"));
    return checks;
  }

  private static int runCurrencyAndStackNegatives(Path workDir) throws Exception {
    int c = 0;
    c += verifyNegative(workDir.resolve("neg-cash.db"), "Neg1-NegativeCashPoint",
        db -> execSql(db, "UPDATE account SET cash_point=-1 WHERE id=?", ACCOUNT_A),
        "account", "owner=" + ACCOUNT_A, "cash_point=-1");
    c += verifyNegative(workDir.resolve("neg-gold.db"), "Neg2-NegativeGold",
        db -> execSql(db, "UPDATE game_character SET gold=-50 WHERE id=?", CHAR_A),
        "game_character", "owner=" + CHAR_A, "gold=-50");
    c += verifyNegative(workDir.resolve("neg-dia.db"), "Neg3-NegativeDia",
        db -> execSql(db, "UPDATE game_character SET dia=-10 WHERE id=?", CHAR_B),
        "game_character", "owner=" + CHAR_B, "dia=-10");
    c += verifyNegative(workDir.resolve("neg-stack.db"), "Neg4-ZeroAndNegativeStack",
        db -> execSql(db,
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,stack_count,tab) "
                + "VALUES(?,1,0,9001,0,'Potion',0,3),(?,2,1,9002,0,'Potion',-3,3)",
            CHAR_A, CHAR_A),
        "character_inventory", "owner=" + CHAR_A, "stack_count=0", "stack_count=-3");
    return c;
  }

  private static int runBagAndEscrowCollisionNegatives(Path workDir) throws Exception {
    int c = 0;
    c += verifyNegative(workDir.resolve("neg-dup-bag.db"), "Neg5-DuplicateSerialInBag",
        db -> execSql(db,
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,stack_count,tab) "
                + "VALUES(?,1,0,101,0,'EQ_Sword_01',1,0),(?,2,1,101,0,'EQ_Sword_01',1,0)",
            CHAR_A, CHAR_B),
        "character_inventory <-> character_inventory", "char=" + CHAR_B, "(hi=0,lo=101)");
    c += verifyNegative(workDir.resolve("neg-escrow-101.db"), "Neg6-BagVsAuctionEscrow101",
        db -> {
          seedBagRow(db, CHAR_A, 101L, 0L);
          execSql(db, "INSERT INTO economy_auction_escrow(oid,seller,item_uid,item_id,qty,price,expires,item_row_id,grade,durability,origin_uid,tab,origin_slot) VALUES(1,?,101,'Material_Crystal_01',5,100,1900000000,201,'LOW',100.0,101,3,0)", CHAR_B);
        },
        "character_inventory <-> economy_auction_escrow", "char=" + CHAR_B, "(hi=0,lo=101)");
    c += verifyNegative(workDir.resolve("neg-salvage.db"), "Neg7-BagVsSalvageRecovery",
        db -> {
          seedBagRow(db, CHAR_A, 202L, 0L);
          execSql(db, "INSERT INTO p14_salvage_recovery(uid,fee,native_bytes,id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab) VALUES(202,500,X'01',7001,?,1,0,202,0,'EQ_Armor_01',102,'RARE',100.0,1,0,0,0)", CHAR_A);
        },
        "character_inventory <-> p14_salvage_recovery", "(hi=0,lo=202)");
    c += verifyNegative(workDir.resolve("neg-mail.db"), "Neg8-BagVsMailAttachmentHeld",
        db -> {
          seedBagRow(db, CHAR_A, 303L, 0L);
          execSql(db, "INSERT INTO track2_mail(id,owner,milestone,title,message,sent_at,gold,item,quantity) VALUES(10,?,1,'T','M',1700000000,0,'EQ_Boots_01',1)", CHAR_B);
          execSql(db, "INSERT INTO mail_attachments(mail_id,item_uid,origin_uid,item_id,item_row_id,grade,durability,stack_count,enhance_level,tab,origin_slot,state) VALUES(10,303,303,'EQ_Boots_01',105,'RARE',100.0,1,0,0,0,'HELD')");
        },
        "character_inventory <-> mail_attachments", "char=" + CHAR_B, "(hi=0,lo=303)");
    return c;
  }

  private static int runMarketAndHighWordCollisionNegatives(Path workDir) throws Exception {
    int c = 0;
    c += verifyNegative(workDir.resolve("neg-trade.db"), "Neg9-BagVsTradeEscrowHeld",
        db -> {
          seedBagRow(db, CHAR_A, 404L, 0L);
          execSql(db, "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,created_at,updated_at) VALUES('tr-neg-1',?,?,'HeroB','OPEN',1700000000,1700000000)", CHAR_A, CHAR_B);
          execSql(db, "INSERT INTO trade_escrow_items(trade_id,owner_id,item_uid,origin_uid,item_id,item_row_id,grade,durability,stack_count,enhance_level,tab,origin_slot,state) VALUES('tr-neg-1',?,404,404,'EQ_Ring_01',103,'RARE',100.0,1,0,0,0,'HELD')", CHAR_B);
        },
        "character_inventory <-> trade_escrow_items", "char=" + CHAR_B, "(hi=0,lo=404)");
    c += verifyNegative(workDir.resolve("neg-listing.db"), "Neg10-BagVsAuctionListingActive",
        db -> {
          seedBagRow(db, CHAR_A, 505L, 0L);
          execSql(db, "INSERT INTO auction_listings(seller_id,item_uid,origin_uid,item_id,item_row_id,category,grade,durability,item_level,stack_count,enhance_level,tab,origin_slot,buyout_price,start_bid,current_bid,current_bidder_id,fee_bps,created_at,expires_at,status) VALUES(?,505,505,'EQ_Helm_01',104,'EQUIP','RARE',100.0,50,1,0,0,0,1000,500,0,0,500,1700000000,1700086400,'ACTIVE')", CHAR_B);
        },
        "character_inventory <-> auction_listings", "char=" + CHAR_B, "(hi=0,lo=505)");
    c += verifyNegative(workDir.resolve("neg-merchant.db"), "Neg11-BagVsMerchantSaleFull",
        db -> {
          seedBagRow(db, CHAR_A, 606L, 0L);
          execSql(db, "INSERT INTO track2_merchant_sale(owner,vendor,sold_for,original_instance,was_full,original_tab,original_slot,item_id,item_row_id,serial_lo,serial_hi,grade,durability,enhance_level,amount) VALUES(?,'VendorTown',100,1,1,0,0,'EQ_Sword_01',101,606,0,'RARE',100.0,0,1)", CHAR_B);
        },
        "character_inventory <-> track2_merchant_sale", "char=" + CHAR_B, "(hi=0,lo=606)");
    c += verifyNegative(workDir.resolve("neg-hiword.db"), "Neg12-HighWordSerialCollision",
        db -> {
          long hiUid = (2L << 32) | 777L;
          seedBagRow(db, CHAR_A, 777L, 2L);
          execSql(db, "INSERT INTO economy_auction_escrow(oid,seller,item_uid,item_id,qty,price,expires,item_row_id,grade,durability,origin_uid,tab,origin_slot) VALUES(2,?,?,'Material_Crystal_01',3,100,1900000000,201,'LOW',100.0,?,3,0)", CHAR_B, hiUid, hiUid);
        },
        "character_inventory <-> economy_auction_escrow", "(hi=2,lo=777)");
    return c;
  }

  private static int verifyNegative(
      Path dbPath, String label, FaultInjector injector, String... expectedTokens)
      throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      injector.inject(db);
      try {
        L123InvariantSentinel.assertAll(db);
        throw new AssertionError(label + ": expected sentinel to reject injected violation");
      } catch (AssertionError expected) {
        String msg = expected.getMessage();
        for (String token : expectedTokens) {
          require(msg != null && msg.contains(token), label + " missing [" + token + "] in: " + msg);
        }
        System.out.printf("PASS [%s] intercepted expected violation%n", label);
        return 1;
      }
    }
  }

  private static int verifyLeakedLockNegative(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath);
        Connection leaked = db.open();
        Statement st = leaked.createStatement()) {
      st.execute("BEGIN IMMEDIATE");
      try {
        L123InvariantSentinel.assertAll(db);
        throw new AssertionError("Neg13-LeakedWriteLock: expected sentinel to detect leaked lock");
      } catch (AssertionError expected) {
        String msg = expected.getMessage();
        require(msg != null && msg.contains("LEAKED_DB_LEASE") && msg.contains("LEAKED_WRITE_LOCK"),
            "Neg13 missing lock diagnostics: " + msg);
        System.out.println("PASS [Neg13-LeakedWriteLock] intercepted leaked lease and write lock");
        return 1;
      } finally {
        st.execute("ROLLBACK");
      }
    }
  }

  private static void assertStepOk(Database db, String stage) throws SQLException {
    Report report = L123InvariantSentinel.assertAll(db);
    require(report.ok(), stage + " expected 0 violations");
    require(report.elapsedMs() < MAX_SENTINEL_MS,
        String.format("%s exceeded %.1fms: %.2fms", stage, MAX_SENTINEL_MS, report.elapsedMs()));
    System.out.printf("PASS [%s] tables=%d serials=%d elapsed=%.2fms%n",
        stage, report.scannedTables(), report.activeSerialCount(), report.elapsedMs());
  }

  private static Database openInitializedDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      initCoreTables(st);
      initEscrowTables(st);
      InventorySerialAllocator.ensureSchema(conn);
      seedBaseFixtures(conn);
    }
    return db;
  }

  private static void initCoreTables(Statement st) throws SQLException {
    st.execute("CREATE TABLE IF NOT EXISTS account(id INTEGER PRIMARY KEY AUTOINCREMENT,login TEXT NOT NULL UNIQUE,password_hash TEXT NOT NULL DEFAULT '',cash_point INTEGER NOT NULL DEFAULT 0,bound_cash_point INTEGER NOT NULL DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS game_character(id INTEGER PRIMARY KEY AUTOINCREMENT,account_id INTEGER NOT NULL REFERENCES account(id) ON DELETE CASCADE,slot_index INTEGER NOT NULL,name TEXT NOT NULL,gold INTEGER NOT NULL DEFAULT 0,dia INTEGER NOT NULL DEFAULT 0,UNIQUE(account_id,slot_index))");
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT NOT NULL,MaxStackCount INTEGER NOT NULL,MaxPossessionLimit INTEGER NOT NULL DEFAULT 0,InventoryTab TEXT NOT NULL,BindType TEXT NOT NULL,MarketCategory TEXT NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS p9_trades(oid INTEGER PRIMARY KEY AUTOINCREMENT,owner INTEGER NOT NULL,item TEXT NOT NULL,qty INTEGER NOT NULL,price INTEGER NOT NULL,expires INTEGER NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS p8_bank_account(owner_id INTEGER NOT NULL,category INTEGER NOT NULL,gold INTEGER NOT NULL DEFAULT 0,capacity INTEGER NOT NULL DEFAULT 48,PRIMARY KEY(owner_id,category))");
    st.execute("CREATE TABLE IF NOT EXISTS p8_bank_item(id INTEGER PRIMARY KEY AUTOINCREMENT,owner_id INTEGER NOT NULL,category INTEGER NOT NULL,page INTEGER NOT NULL,slot INTEGER NOT NULL,item_row_id INTEGER NOT NULL,item_id TEXT NOT NULL,stack_count INTEGER NOT NULL)");
  }

  private static void initEscrowTables(Statement st) throws SQLException {
    st.execute("CREATE TABLE IF NOT EXISTS p14_salvage_recovery(ticket INTEGER PRIMARY KEY AUTOINCREMENT,uid INTEGER NOT NULL UNIQUE,fee INTEGER NOT NULL,native_bytes BLOB NOT NULL,id INTEGER NOT NULL UNIQUE,character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,item_serial_hi INTEGER,item_id TEXT NOT NULL,item_row_id INTEGER NOT NULL,grade TEXT,durability REAL,stack_count INTEGER NOT NULL,equipped INTEGER NOT NULL,enhance_level INTEGER NOT NULL,created_at TEXT,option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS economy_auction_escrow(oid INTEGER PRIMARY KEY,seller INTEGER NOT NULL,item_uid INTEGER NOT NULL UNIQUE,item_id TEXT NOT NULL,qty INTEGER NOT NULL,price INTEGER NOT NULL,expires INTEGER NOT NULL,item_row_id INTEGER NOT NULL,grade TEXT NOT NULL,durability REAL NOT NULL,origin_uid INTEGER NOT NULL,tab INTEGER NOT NULL,origin_slot INTEGER NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS track2_mail(id INTEGER PRIMARY KEY AUTOINCREMENT,owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,milestone INTEGER NOT NULL,title TEXT NOT NULL,message TEXT NOT NULL,sent_at INTEGER NOT NULL,gold INTEGER NOT NULL,item TEXT NOT NULL,quantity INTEGER NOT NULL,is_read INTEGER NOT NULL DEFAULT 0,claimed INTEGER NOT NULL DEFAULT 0,deleted INTEGER NOT NULL DEFAULT 0,UNIQUE(owner,milestone))");
    st.execute("CREATE TABLE IF NOT EXISTS mail_attachments(attach_id INTEGER PRIMARY KEY AUTOINCREMENT,mail_id INTEGER NOT NULL REFERENCES track2_mail(id) ON DELETE CASCADE,item_uid INTEGER NOT NULL,origin_uid INTEGER NOT NULL,item_id TEXT NOT NULL,item_row_id INTEGER NOT NULL,grade TEXT NOT NULL,durability REAL NOT NULL,stack_count INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,option_choice TEXT,tab INTEGER NOT NULL,origin_slot INTEGER NOT NULL,state TEXT NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS trade_sessions(trade_id TEXT PRIMARY KEY,initiator_id INTEGER NOT NULL,partner_id INTEGER NOT NULL DEFAULT 0,target_name TEXT NOT NULL,status TEXT NOT NULL,first_confirmer_id INTEGER NOT NULL DEFAULT 0,version INTEGER NOT NULL DEFAULT 0,created_at INTEGER NOT NULL,updated_at INTEGER NOT NULL,offer_updated_ms INTEGER NOT NULL DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS trade_escrow_items(escrow_id INTEGER PRIMARY KEY AUTOINCREMENT,trade_id TEXT NOT NULL REFERENCES trade_sessions(trade_id),owner_id INTEGER NOT NULL,item_uid INTEGER NOT NULL,origin_uid INTEGER NOT NULL,item_id TEXT NOT NULL,item_row_id INTEGER NOT NULL,grade TEXT NOT NULL,durability REAL NOT NULL,stack_count INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,option_choice TEXT,tab INTEGER NOT NULL,origin_slot INTEGER NOT NULL,state TEXT NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS auction_listings(listing_id INTEGER PRIMARY KEY AUTOINCREMENT,seller_id INTEGER NOT NULL,item_uid INTEGER NOT NULL,origin_uid INTEGER NOT NULL,item_id TEXT NOT NULL,item_row_id INTEGER NOT NULL,category TEXT NOT NULL,grade TEXT NOT NULL,durability REAL NOT NULL,item_level INTEGER NOT NULL DEFAULT 0,stack_count INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,option_choice TEXT,tab INTEGER NOT NULL,origin_slot INTEGER NOT NULL,buyout_price INTEGER NOT NULL,start_bid INTEGER NOT NULL DEFAULT 0,current_bid INTEGER NOT NULL DEFAULT 0,current_bidder_id INTEGER NOT NULL DEFAULT 0,fee_bps INTEGER NOT NULL DEFAULT 500,created_at INTEGER NOT NULL,expires_at INTEGER NOT NULL,status TEXT NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS track2_merchant_sale(id INTEGER PRIMARY KEY AUTOINCREMENT,owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,vendor TEXT NOT NULL,sold_for INTEGER NOT NULL,original_instance INTEGER NOT NULL,was_full INTEGER NOT NULL,original_tab INTEGER NOT NULL,original_slot INTEGER NOT NULL,item_id TEXT NOT NULL,item_row_id INTEGER NOT NULL,serial_lo INTEGER NOT NULL,serial_hi INTEGER NOT NULL,grade TEXT,durability REAL,enhance_level INTEGER NOT NULL,amount INTEGER NOT NULL,option_choice TEXT,expire_time TEXT,created_at TEXT,misses INTEGER NOT NULL DEFAULT 0)");
  }

  private static void seedBaseFixtures(Connection conn) throws SQLException {
    exec(conn, "INSERT INTO account(id,login,cash_point,bound_cash_point) VALUES(?,'heroA',5000,100),(?,'heroB',5000,0)", ACCOUNT_A, ACCOUNT_B);
    exec(conn, "INSERT INTO game_character(id,account_id,slot_index,name,gold,dia) VALUES(?,?,0,'HeroA',100000,500),(?,?,0,'HeroB',100000,500)", CHAR_A, ACCOUNT_A, CHAR_B, ACCOUNT_B);
    exec(conn, "INSERT INTO ItemInfo(row_id,Id,MaxStackCount,InventoryTab,BindType,MarketCategory) VALUES(201,'Material_Crystal_01',99,'MATERIAL_TAB','NONE','MATERIAL')");
  }

  private static void seedBagRow(Database db, long charId, long serialLo, long serialHi) throws SQLException {
    execSql(db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,stack_count,tab) "
            + "VALUES(?,1,0,?,?,'Material_Crystal_01',1,3)",
        charId, serialLo, serialHi);
  }

  private static void insertInv(
      Connection conn, long charId, int tab, int slot, long serialLo, long serialHi,
      String itemId, int itemRowId, int stackCount) throws SQLException {
    exec(conn,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,enhance_level,tab) "
            + "VALUES(?,?,?,?,?,?,?,'RARE',100.0,?,0,?)",
        charId, SlotKey.of(slot), slot, serialLo, serialHi, itemId, itemRowId, stackCount, tab);
  }

  private static void execSql(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open()) {
      exec(conn, sql, args);
    }
  }

  private static void exec(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static long queryLong(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "query returned no row: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void cleanupDirectory(Path dir) {
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(L123AssetInvariantContractTest::deleteQuietly);
    } catch (Exception ex) {
      System.err.println("cleanup warning: " + ex.getMessage());
    }
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (Exception ex) {
      System.err.println("delete warning: " + path + ": " + ex.getMessage());
    }
  }
}
