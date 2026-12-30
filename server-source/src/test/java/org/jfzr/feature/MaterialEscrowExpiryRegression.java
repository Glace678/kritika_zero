// 【职责】验证材料托管挂单到期退件、硬删除卖家孤儿没收、单条故障隔离、批量上限与跨表配额过滤。
// 【输入输出】构造隔离 SQLite 夹具调用 AuctionEscrow 与 Phase9Auction，核对邮件、库存、账本与配额。
// 【不变量】过期材料单必清零且幂等；硬删除卖家转 system:orphan_escrow；复式账每笔借贷守恒。
// 【验证】编译后运行 org.jfzr.feature.MaterialEscrowExpiryRegression，全部断言通过即 PASS。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.economy.zenith.StockIdentity;

public final class MaterialEscrowExpiryRegression {
  private static final long BASE_SEC = 1_800_000_000L;

  public static void main(String[] args) throws Exception {
    scenarioMaterialExpiryReturnAndClaim();
    scenarioExpiredMaterialQuotaReleaseBeforeSweep();
    scenarioHardDeletedSellerForfeitAndFailureIsolation();
    scenarioBatchLimit();
    System.out.println("PASS MaterialEscrowExpiryRegression");
  }

  private static void scenarioMaterialExpiryReturnAndClaim() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-mat-expire-return-");
    try (Database db = openFixture(dir)) {
      long rowFull = insertMaterial(db, 1L, 0, 5001L, 5);
      long rowPartial = insertMaterial(db, 1L, 1, 5002L, 8);
      long rowFuture = insertMaterial(db, 1L, 2, 5003L, 4);
      registerMaterial(db, 1L, rowFull, 5, 100L, BASE_SEC + 3600L);
      registerMaterial(db, 1L, rowPartial, 3, 200L, BASE_SEC + 3600L);
      registerMaterial(db, 1L, rowFuture, 4, 300L, BASE_SEC + 86_400L);

      long expiredNow = BASE_SEC + 3600L;
      var report = Phase9Auction.settleExpiredListings(db, expiredNow);
      require(report.expiredReturned() == 2 && report.wonSettled() == 0 && report.totalFees() == 0L,
          "expected 2 returned material listings: " + report);
      require(scalar(db, "SELECT count(*) FROM p9_trades WHERE expires<=" + expiredNow) == 0L,
          "expired p9_trades rows must be cleared");
      require(scalar(db, "SELECT count(*) FROM economy_auction_escrow WHERE expires<=" + expiredNow) == 0L,
          "expired economy_auction_escrow rows must be cleared");
      require(scalar(db, "SELECT count(*) FROM p9_trades") == 1L, "future listing must remain");
      require(activeQuota(db, 1L, expiredNow) == 1L, "quota must drop to 1 active listing");
      assertLedgerBalanced(db);

      var replay = Phase9Auction.settleExpiredListings(db, expiredNow);
      require(replay.equals(new Phase9Auction.ExpiryReport(0, 0, 0L)), "expiry settlement must be idempotent");

      require(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1") == 2L,
          "seller must have exactly 2 return mails in track2_mail");
      var mail = new MailService(db);
      var inbox = mail.listDetailed(1L);
      require(inbox.size() == 2, "seller must receive 2 return mails, got " + inbox.size());
      for (var detail : inbox) {
        require("拍卖行".equals(detail.senderName()) && "AUCTION".equals(detail.mailKind()),
            "unexpected return mail metadata");
        mail.claimDetailed(1L, detail.message().id());
      }
      require(scalar(db, "SELECT sum(stack_count) FROM character_inventory WHERE character_id=1 AND tab=3") == 13L,
          "seller must recover 5 + 3 returned materials plus 5 kept remainder");
      try (Connection conn = db.open()) {
        StockIdentity.verify(conn, 5001L, 1);
      }
    }
  }

  private static void scenarioExpiredMaterialQuotaReleaseBeforeSweep() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-mat-quota-");
    try (Database db = openFixture(dir)) {
      long matRow = insertMaterial(db, 1L, 0, 6001L, 40);
      insertEquip(db, 1L, 0, 6101L);
      for (int i = 0; i < 32; i++) {
        registerMaterial(db, 1L, matRow, 1, 50L, BASE_SEC + 3600L);
      }
      require(activeQuota(db, 1L, BASE_SEC + 100L) == 32L, "expected 32 active listings before expiry");
      try {
        Phase9Auction.listItem(db, 1L, 0, 0, 1, 500L, 0L, 1, BASE_SEC + 100L);
        throw new AssertionError("33rd listing must be rejected before expiry");
      } catch (IllegalArgumentException expected) {
        require(scalar(db, "SELECT count(*) FROM auction_listings") == 0L, "refused listing must not insert");
      }
      long afterExpiry = BASE_SEC + 3600L;
      require(activeQuota(db, 1L, afterExpiry) == 0L, "expired material rows must not occupy quota");
      var listed = Phase9Auction.listItem(db, 1L, 0, 0, 1, 500L, 0L, 1, afterExpiry);
      require("ACTIVE".equals(listed.status()), "seller must be able to list immediately after expiry");
      require(activeQuota(db, 1L, afterExpiry) == 1L, "only new active listing should count");
    }
  }

  private static void scenarioHardDeletedSellerForfeitAndFailureIsolation() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-mat-orphan-");
    try (Database db = openFixture(dir)) {
      long rowHealthy = insertMaterial(db, 1L, 0, 7001L, 4);
      long rowOrphan = insertMaterial(db, 2L, 0, 7002L, 6);
      long rowFailing = insertMaterial(db, 3L, 0, 7003L, 5);
      registerMaterial(db, 1L, rowHealthy, 4, 100L, BASE_SEC + 1000L);
      registerMaterial(db, 2L, rowOrphan, 6, 100L, BASE_SEC + 1000L);
      registerMaterial(db, 3L, rowFailing, 5, 100L, BASE_SEC + 1000L);

      long failOid = scalar(db, "SELECT oid FROM p9_trades WHERE owner=3");
      exec(db, "DELETE FROM game_character WHERE id=2");
      exec(db, "CREATE TRIGGER tr_fail_mat_expire BEFORE DELETE ON p9_trades WHEN OLD.oid=" + failOid
          + " BEGIN SELECT RAISE(ABORT, 'simulated transient material delete failure'); END");
      try {
        var first = Phase9Auction.settleExpiredListings(db, BASE_SEC + 1000L);
        require(first.expiredReturned() == 1, "healthy sibling must return despite failure and orphan: " + first);
        require(scalar(db, "SELECT count(*) FROM p9_trades WHERE owner IN (1,2)") == 0L,
            "healthy and orphan rows must be cleared");
        require(scalar(db, "SELECT count(*) FROM economy_auction_escrow WHERE seller IN (1,2)") == 0L,
            "healthy and orphan escrow rows must be cleared");
        require(scalar(db, "SELECT count(*) FROM p9_trades WHERE oid=" + failOid) == 1L,
            "failing row must roll back cleanly");
        require(scalar(db, "SELECT balance FROM economy_system_account "
            + "WHERE account='system:orphan_escrow' AND asset='ITEM:Material_Ore_01'") == 6L,
            "hard-deleted seller material must be forfeited to system:orphan_escrow");
        require(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=2") == 0L,
            "hard-deleted seller must not receive mail");
        require(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1") == 1L,
            "healthy seller must receive return mail");
      } finally {
        exec(db, "DROP TRIGGER IF EXISTS tr_fail_mat_expire");
      }

      var retry = Phase9Auction.settleExpiredListings(db, BASE_SEC + 1000L);
      require(retry.expiredReturned() == 1, "previously failed row must return on retry: " + retry);
      require(scalar(db, "SELECT count(*) FROM p9_trades") == 0L
          && scalar(db, "SELECT count(*) FROM economy_auction_escrow") == 0L,
          "all expired material rows must be cleared after retry");
      assertLedgerBalanced(db);
    }
  }

  private static void scenarioBatchLimit() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-mat-limit-");
    try (Database db = openFixture(dir)) {
      long matRow = insertMaterial(db, 1L, 0, 8001L, 10);
      for (int i = 0; i < 5; i++) {
        registerMaterial(db, 1L, matRow, 1, 50L, BASE_SEC + 500L);
      }
      require(AuctionEscrow.expireListings(db, BASE_SEC + 500L, 2) == 2, "first batch must process 2");
      require(scalar(db, "SELECT count(*) FROM p9_trades") == 3L, "3 rows should remain");
      require(AuctionEscrow.expireListings(db, BASE_SEC + 500L, 2) == 2, "second batch must process 2");
      require(scalar(db, "SELECT count(*) FROM p9_trades") == 1L, "1 row should remain");
      require(AuctionEscrow.expireListings(db, BASE_SEC + 500L, 2) == 1, "final batch must process 1");
      require(scalar(db, "SELECT count(*) FROM p9_trades") == 0L, "all rows should be cleared");
    }
  }

  private static Database openFixture(Path dir) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    Database db = new Database(dir.resolve("mat-expiry.db").toString(), SoloBalance.from(props));
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, "
          + "dia INTEGER, level INTEGER DEFAULT 60, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT, "
          + "scope TEXT DEFAULT 'SHARED')");
      st.execute("INSERT INTO inventory_tab_map(tab_value,code) VALUES "
          + "(0,'EQUIPMENT_TAB'),(3,'MATERIAL_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, "
          + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, "
          + "durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, "
          + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, "
          + "InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, "
          + "Grade TEXT DEFAULT 'LOW', MaxStackCount INTEGER DEFAULT 99, "
          + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, "
          + "milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, "
          + "sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, "
          + "quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, "
          + "claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, "
          + "UNIQUE(owner,milestone))");
      st.execute("CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL, "
          + "mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) VALUES "
          + "(1,'Alice',5000,0,60),(2,'Bob',5000,0,60),(3,'Carol',5000,0,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,"
          + "Grade,MaxStackCount) VALUES "
          + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010100',60,'RARE',1),"
          + "(13,'Material_Ore_01','NONE','MATERIAL_TAB','040500',1,'LOW',99)");
    }
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    return db;
  }

  private static long insertMaterial(Database db, long owner, int slot, long serial, int qty)
      throws SQLException {
    String sql = "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
        + "enhance_level,option_choice) VALUES(?,?,?,?,0,'Material_Ore_01',13,'LOW',0.0,?,0,3,0,NULL) "
        + "RETURNING id";
    try (Connection conn = db.open(); var stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      stmt.setInt(2, 10 + slot);
      stmt.setInt(3, slot);
      stmt.setLong(4, serial);
      stmt.setInt(5, qty);
      try (var rows = stmt.executeQuery()) {
        require(rows.next(), "failed to insert material");
        return rows.getLong(1);
      }
    }
  }

  private static void insertEquip(Database db, long owner, int slot, long serial) throws SQLException {
    String sql = "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
        + "enhance_level,option_choice) VALUES(?,?,?,?,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0,NULL)";
    try (Connection conn = db.open(); var stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      stmt.setInt(2, 1 + slot);
      stmt.setInt(3, slot);
      stmt.setLong(4, serial);
      stmt.executeUpdate();
    }
  }

  private static void registerMaterial(
      Database db, long owner, long rowId, int units, long price, long expires) throws Exception {
    TradeModels.runImmediate(db, conn -> AuctionEscrow.register(conn, owner, rowId, units, price, expires));
  }

  private static long activeQuota(Database db, long sellerId, long nowSec) throws SQLException {
    try (Connection conn = db.open()) {
      return Phase9Auction.countActiveListingsAcrossTables(conn, sellerId, nowSec);
    }
  }

  private static void assertLedgerBalanced(Database db) throws SQLException {
    long unbalanced = scalar(db,
        "SELECT count(*) FROM (SELECT tx_id FROM economy_double_entry_journal "
            + "GROUP BY tx_id HAVING sum(delta_amount)<>0)");
    require(unbalanced == 0L, "ledger transactions must be zero-sum");
  }

  private static long scalar(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement(); var rows = st.executeQuery(sql)) {
      require(rows.next(), "expected aggregate row");
      return rows.getLong(1);
    }
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
