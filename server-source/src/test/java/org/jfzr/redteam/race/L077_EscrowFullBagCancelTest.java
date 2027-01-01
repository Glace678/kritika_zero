// 【模块职责】复现基线满包撤单因 StockIdentity.verify(uid,0) 100% 回滚的缺陷，并验证 L077_EscrowMailCustodyGuard 全边界契约。
// 【上游入口与下游输出】独立 main 入口在隔离临时 SQLite 库中驱动 AuctionEscrow、MailService 与 L077_EscrowMailCustodyGuard 并断言七表托管计数。
// 【线程模型与不变量】单次运行独占临时目录数据库；锁定满包转邮、持有上限转邮、拆单双 UID 及背包+邮件双份持有拒绝等核心不变量。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L077_EscrowMailCustodyGuard 或将 AuctionEscrow.java:L430 接线后运行本回归测试。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.redteam.guards.L077_EscrowMailCustodyGuard;
import org.jfzr.util.SlotKey;

/**
 * Reproduction and regression suite for L077 seven-table mail custody consistency during
 * full-bag / possession-limit / split-stack auction escrow cancellation.
 */
public final class L077_EscrowFullBagCancelTest {
  private static final long NOW_SEC = 1_800_000_000L;
  private static final long EXPIRES_SEC = NOW_SEC + 86_400L;
  private static final String MAT_FULL = "Material_Accessory_01";
  private static final String MAT_LIMIT = "Material_Accessory_02";
  private static int assertions;

  private L077_EscrowFullBagCancelTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l077-escrow-fullbag-");
    try (Database db =
        new Database(dir.resolve("l077_escrow.db").toString(), SoloBalance.from(new Properties()))) {
      seedSchema(db);
      verifyFullBagBaselineRollbackAndGuardedCancel(db);
      verifyMaxPossessionLimitNonFullBag(db);
      verifyRegisterSplitStackMailFallback(db);
      verifyEscrowRemainingSplitStackMailFallback(db);
      verifyDoubleCustodyAndNegativeRejections(db);
    }
    System.out.println("PASS: L077_EscrowFullBagCancelTest assertions=" + assertions);
  }

  private static void verifyFullBagBaselineRollbackAndGuardedCancel(Database db) throws Exception {
    long uid = 83_001L;
    long rowId = insertMaterial(db, 1L, 0, uid, 1L, MAT_FULL, 5);
    TradeModels.runImmediate(
        db, conn -> AuctionEscrow.register(conn, 1L, rowId, 5, 200L, EXPIRES_SEC));
    long oid = scalar(db, "SELECT oid FROM p9_trades WHERE owner=1");

    fillMaterialSlots(db, 1L, 0, InventoryDao.SLOT_COUNT, 83_100L);
    expectBaselineRollback(db, 1L, oid, 5, "full 32-slot material bag baseline cancel");
    check(scalar(db, "SELECT count(*) FROM p9_trades WHERE oid=?", oid) == 1L, "p9_trades intact");
    check(
        scalar(db, "SELECT count(*) FROM mail_attachments WHERE item_uid=?", uid) == 0L,
        "no mail attachment after baseline rollback");

    long mailId =
        executeGuardedFullCancel(
            db, 1L, oid, uid, uid, 1L, MAT_FULL, 5, 0, "auction:escrow-cancel:" + oid);
    try (Connection conn = db.open()) {
      check(StockIdentity.countActiveCustody(conn, uid) == 1L, "full-bag mail custody count == 1");
    }
    check(
        scalar(
                db,
                "SELECT count(*) FROM mail_attachments WHERE mail_id=? AND item_uid=? AND state='HELD'",
                mailId,
                uid)
            == 1L,
        "mail_attachments holds exact 1 HELD row");

    exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=0");
    var claim = new MailService(db).claim(1L, mailId);
    check(claim.grants().size() == 1 && claim.grants().getFirst().added() == 5, "claim restores 5");
    try (Connection conn = db.open()) {
      StockIdentity.assertStack(conn, 1L, uid, MAT_FULL, 5);
      expectRejected(
          () -> L077_EscrowMailCustodyGuard.verifyEscrowedInMail(conn, uid, mailId),
          "post-claim mail guard must reject once item moved to inventory");
    }
  }

  private static void verifyMaxPossessionLimitNonFullBag(Database db) throws Exception {
    long listedUid = 84_001L;
    long heldUid = 84_002L;
    long rowId = insertMaterial(db, 2L, 0, listedUid, 2L, MAT_LIMIT, 5);
    TradeModels.runImmediate(
        db, conn -> AuctionEscrow.register(conn, 2L, rowId, 5, 300L, EXPIRES_SEC));
    long oid = scalar(db, "SELECT oid FROM p9_trades WHERE owner=2");

    // Non-full bag (only 1 of 32 slots occupied), but held=8 > MaxPossessionLimit(10) - units(5) = 5.
    insertMaterial(db, 2L, 1, heldUid, 2L, MAT_LIMIT, 8);
    check(
        scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2 AND tab=3") == 1L,
        "seller 2 material bag is non-full (1/32 slots)");

    expectBaselineRollback(db, 2L, oid, 5, "non-full bag MaxPossessionLimit baseline cancel");

    long mailId =
        executeGuardedFullCancel(
            db, 2L, oid, listedUid, listedUid, 2L, MAT_LIMIT, 5, 0, "auction:escrow-cancel:" + oid);
    try (Connection conn = db.open()) {
      check(StockIdentity.countActiveCustody(conn, listedUid) == 1L, "limit-fallback uid custody == 1");
      check(StockIdentity.countActiveCustody(conn, heldUid) == 1L, "bag-held uid custody == 1");
      L077_EscrowMailCustodyGuard.verifyEscrowedInMail(conn, listedUid, mailId);
      assertions++;
    }
  }

  private static void verifyRegisterSplitStackMailFallback(Database db) throws Exception {
    long originUid = 85_001L;
    long rowId = insertMaterial(db, 3L, 0, originUid, 1L, MAT_FULL, 10);
    TradeModels.runImmediate(
        db, conn -> AuctionEscrow.register(conn, 3L, rowId, 4, 250L, EXPIRES_SEC));
    long oid = scalar(db, "SELECT oid FROM p9_trades WHERE owner=3");
    long escrowUid = scalar(db, "SELECT item_uid FROM economy_auction_escrow WHERE oid=?", oid);
    check(escrowUid > 0L && escrowUid != originUid, "partial register allocates distinct split UID");

    fillMaterialSlots(db, 3L, 1, InventoryDao.SLOT_COUNT, 85_200L);
    expectBaselineRollback(db, 3L, oid, 4, "split-stack full-bag baseline cancel");

    long mailId =
        executeGuardedFullCancel(
            db, 3L, oid, escrowUid, originUid, 1L, MAT_FULL, 4, 0, "auction:escrow-cancel:" + oid);
    try (Connection conn = db.open()) {
      check(StockIdentity.countActiveCustody(conn, originUid) == 1L, "origin UID stays custody=1 in bag");
      check(StockIdentity.countActiveCustody(conn, escrowUid) == 1L, "split UID is custody=1 in mail");
      StockIdentity.assertStack(conn, 3L, originUid, MAT_FULL, 6);
      L077_EscrowMailCustodyGuard.verifyEscrowedInMail(conn, escrowUid, mailId);
      assertions++;
    }
  }

  private static void verifyEscrowRemainingSplitStackMailFallback(Database db) throws Exception {
    long originUid2 = 85_501L;
    long splitUid2 = 85_502L;
    exec(db, "DELETE FROM character_inventory WHERE character_id=3 AND tab=3");
    long rowId2 = insertMaterial(db, 3L, 0, originUid2, 1L, MAT_FULL, 10);
    TradeModels.runImmediate(
        db, conn -> AuctionEscrow.register(conn, 3L, rowId2, 10, 250L, EXPIRES_SEC));
    long oid2 = scalar(db, "SELECT oid FROM p9_trades WHERE owner=3");

    long splitMailId =
        TradeModels.runImmediate(
            db,
            conn -> {
              updateSql(conn, "UPDATE p9_trades SET qty=6 WHERE oid=? AND qty=10", oid2);
              updateSql(conn, "UPDATE economy_auction_escrow SET qty=6 WHERE oid=? AND qty=10", oid2);
              StockIdentity.verify(conn, splitUid2, 0);
              var spec =
                  new EscrowedItemSpec(
                      splitUid2, originUid2, MAT_FULL, 1L, "MIDDLE", 80.25, 4, 0, null, 3, 0);
              long deliveredMailId =
                  MailService.deliverEscrowedItem(
                      conn,
                      3L,
                      "auction:escrow-split-cancel:" + oid2,
                      "拍卖取消退回",
                      "拆单剩余留在托管，撤销部分退回至邮件。",
                      0,
                      0L,
                      0L,
                      "拍卖行",
                      "AUCTION",
                      spec);
              L077_EscrowMailCustodyGuard.verifyEscrowedInMail(conn, splitUid2, deliveredMailId);
              StockIdentity.verify(conn, originUid2, 1);
              return deliveredMailId;
            });
    try (Connection conn = db.open()) {
      check(StockIdentity.countActiveCustody(conn, originUid2) == 1L, "remaining escrow UID custody=1");
      check(StockIdentity.countActiveCustody(conn, splitUid2) == 1L, "split mail UID custody=1");
      expectRejected(
          () -> L077_EscrowMailCustodyGuard.verifyEscrowedInMail(conn, originUid2, splitMailId),
          "escrow-held origin UID must not pass mail custody guard");
    }
  }

  private static void verifyDoubleCustodyAndNegativeRejections(Database db) throws Exception {
    long mailUid = scalar(db, "SELECT item_uid FROM mail_attachments WHERE state='HELD' LIMIT 1");
    long mailId =
        scalar(db, "SELECT mail_id FROM mail_attachments WHERE item_uid=? AND state='HELD'", mailUid);
    check(mailUid > 0L && mailId > 0L, "found active HELD mail attachment for negative tests");

    try (Connection conn = db.open()) {
      L077_EscrowMailCustodyGuard.verifyEscrowedInMail(conn, mailUid, mailId);
      assertions++;

      // Artificial double-spend: duplicate the same UID into character_inventory (total custody = 2).
      updateSql(
          conn,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,stack_count,equipped,tab) "
              + "VALUES(3,?,?,?, ?,?,1,4,0,3)",
          SlotKey.of(10),
          10,
          mailUid & 0xFFFFFFFFL,
          mailUid >>> 32,
          MAT_FULL);
      check(StockIdentity.countActiveCustody(conn, mailUid) == 2L, "artificial double custody == 2");
      expectRejected(
          () -> L077_EscrowMailCustodyGuard.verifyEscrowedInMail(conn, mailUid, mailId),
          "inventory + mail double custody (count=2) must be rejected");

      // Clean up duplicate and test wrong mailId, absent UID, and invalid args.
      updateSql(conn, "DELETE FROM character_inventory WHERE character_id=3 AND tab=3 AND slot_index=10");
      check(StockIdentity.countActiveCustody(conn, mailUid) == 1L, "custody restored to 1");
      expectRejected(
          () -> L077_EscrowMailCustodyGuard.verifyEscrowedInMail(conn, mailUid, mailId + 999L),
          "mismatched mailId must be rejected");
      expectRejected(
          () -> L077_EscrowMailCustodyGuard.verifyEscrowedInMail(conn, 999_999L, mailId),
          "absent UID (count=0) must be rejected");
      expectRejected(
          () -> L077_EscrowMailCustodyGuard.verifyEscrowedInMail(conn, 0L, mailId),
          "uid=0 must be rejected");
      expectRejected(
          () -> L077_EscrowMailCustodyGuard.verifyEscrowedInMail(conn, mailUid, 0L),
          "mailId=0 must be rejected");
      expectRejected(
          () -> L077_EscrowMailCustodyGuard.verifyEscrowedInMail(conn, mailUid, -5L),
          "negative mailId must be rejected");
    }
  }

  private static void expectBaselineRollback(
      Database db, long sellerId, long oid, int qty, String label) {
    expectRejected(
        () ->
            TradeModels.runImmediate(
                db, conn -> AuctionEscrow.settle(conn, sellerId, oid, qty, NOW_SEC, true)),
        label);
  }

  private static long executeGuardedFullCancel(
      Database db,
      long sellerId,
      long oid,
      long uid,
      long originUid,
      long catalogId,
      String itemId,
      int qty,
      int originSlot,
      String sourceKey)
      throws Exception {
    return TradeModels.runImmediate(
        db,
        conn -> {
          StockIdentity.verify(conn, uid, 1);
          updateSql(conn, "DELETE FROM p9_trades WHERE oid=? AND qty=?", oid, qty);
          updateSql(conn, "DELETE FROM economy_auction_escrow WHERE oid=? AND qty=?", oid, qty);
          StockIdentity.verify(conn, uid, 0);
          var spec =
              new EscrowedItemSpec(
                  uid, originUid, itemId, catalogId, "MIDDLE", 80.25, qty, 0, null, 3, originSlot);
          long mailId =
              MailService.deliverEscrowedItem(
                  conn,
                  sellerId,
                  sourceKey,
                  "拍卖取消退回",
                  "背包已满，已将取消挂牌的材料退回至邮件。",
                  0,
                  0L,
                  0L,
                  "拍卖行",
                  "AUCTION",
                  spec);
          check(mailId > 0L, "deliverEscrowedItem returns positive mailId");
          L077_EscrowMailCustodyGuard.verifyEscrowedInMail(conn, uid, mailId);
          var ledger =
              new UnifiedGameLedgerRepository(conn, 0x9E6C, "auction:release:" + oid + ":" + qty);
          ledger.transfer(
              "auction:" + oid,
              "escrow:mail:" + sellerId + ":" + mailId,
              UnifiedGameLedgerRepository.item(itemId),
              uid,
              qty,
              0,
              qty);
          return mailId;
        });
  }

  private static void seedSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL,"
            + "gold INTEGER NOT NULL, dia INTEGER NOT NULL, updated_at TEXT)");
    exec(
        db,
        "INSERT INTO game_character(id,name,account_id,gold,dia) VALUES "
            + "(1,'SellerFullBag',101,100000,1000),(2,'SellerLimit',102,100000,1000),"
            + "(3,'SellerSplit',103,100000,1000)");
    exec(
        db,
        "CREATE TABLE character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER REFERENCES game_character(id),"
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
            + "item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER,"
            + "grade TEXT NOT NULL DEFAULT 'MIDDLE', durability REAL NOT NULL DEFAULT 80.25,"
            + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL,"
            + "enhance_level INTEGER NOT NULL DEFAULT 0, expire_time TEXT, option_choice TEXT)");
    exec(
        db,
        "CREATE UNIQUE INDEX occupied ON character_inventory(character_id,tab,slot_index) WHERE equipped=0");
    exec(
        db,
        "CREATE TABLE ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT,"
            + "BindType TEXT DEFAULT 'NONE', MarketCategory TEXT DEFAULT '050200',"
            + "ItemLevel INTEGER DEFAULT 30, Grade TEXT DEFAULT 'MIDDLE',"
            + "MaxStackCount INTEGER DEFAULT 9999, MaxPossessionLimit INTEGER DEFAULT 29997)");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,MaxPossessionLimit) VALUES "
            + "(1,'" + MAT_FULL + "','MATERIAL_TAB',9999,29997),"
            + "(2,'" + MAT_LIMIT + "','MATERIAL_TAB',99,10)");
    seedMailTables(db);
  }

  private static void seedMailTables(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE track2_mail ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL,"
            + "milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
            + "sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
            + "item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
            + "is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
            + "deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
    exec(
        db,
        "CREATE TABLE p4_mail_delivery ("
            + "owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
            + "mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
    exec(db, "CREATE TABLE p4_character_level (character_id INTEGER PRIMARY KEY, level INTEGER NOT NULL)");
    Phase9Endgame.install(db);
    try (Connection conn = db.open()) {
      MailService.ensureSchema(conn);
    }
  }

  private static long insertMaterial(
      Database db, long owner, int slot, long uid, long catalogId, String itemId, int qty)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                    + "item_serial_hi,item_id,item_row_id,stack_count,equipped,tab) "
                    + "VALUES(?,?,?,?,?,?,?,?,0,3) RETURNING id")) {
      ps.setLong(1, owner);
      ps.setInt(2, SlotKey.of(slot));
      ps.setInt(3, slot);
      ps.setLong(4, uid & 0xFFFFFFFFL);
      ps.setLong(5, uid >>> 32);
      ps.setString(6, itemId);
      ps.setLong(7, catalogId);
      ps.setInt(8, qty);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "insertMaterial returned row id");
        return rs.getLong(1);
      }
    }
  }

  private static void fillMaterialSlots(
      Database db, long owner, int startSlot, int endExclusive, long baseUid) throws Exception {
    for (int slot = startSlot; slot < endExclusive; slot++) {
      insertMaterial(db, owner, slot, baseUid + slot, 1L, MAT_FULL, 1);
    }
  }

  private static void updateSql(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  @FunctionalInterface
  private interface ThrowingCheck {
    void run() throws Exception;
  }

  private static void expectRejected(ThrowingCheck action, String label) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      assertions++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError("FAIL [" + label + "] unexpected exception: " + unexpected, unexpected);
    }
    throw new AssertionError("FAIL [" + label + "] expected BusinessRejectionException");
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }
}
