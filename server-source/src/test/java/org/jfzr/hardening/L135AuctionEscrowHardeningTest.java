/* 【模块职责】验证 AuctionEscrow 软删宽限期退邮/硬删没收/购买拦截、过期候选对齐与 (expires, oid) 游标防队头阻塞，以及 CashEscrow 统一幂等键。
 * 【上游入口与下游输出】在隔离临时 SQLite 上直接驱动 AuctionEscrow 与 CashEscrow，核对主表、邮件、孤儿托管与复式账本。
 * 【线程模型与不变量】每用例独占临时库与 WAL；软删宽限期到期退回托管邮件且不可被购买，仅硬删没收至孤儿托管，队头漂移与异常行不饿死合法到期单。
 * 【安全修改指南（供人类与轻量 AI 阅读）】通过 build.py 编译 server.jar 后使用 javac+java 运行本测试。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.economy.zenith.CashEscrow;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.util.SlotKey;

public final class L135AuctionEscrowHardeningTest {
  private static final String MATERIAL = "Material_Accessory_01";
  private static final String MATERIAL_ASSET = "ITEM:" + MATERIAL;
  private static int assertions;

  private L135AuctionEscrowHardeningTest() {}

  public static void main(String[] args) throws Exception {
    testSoftDeletedSellerExpiryReturnsToMailAndRestoresOnClaim();
    testHardDeletedSellerExpiryForfeitsToOrphan();
    testSoftDeletedSellerPurchaseRejected();
    testMinimalSchemaWithoutDeleteAtStillWorks();
    testDriftedAndPoisonedHeadOfLineDoesNotStarveOid4();
    testAllPoisonedExceedingLimitAdvancesCursorToOid4();
    testCashEscrowForfeitUsesUnifiedSettleKey();
    System.out.printf("PASS L135AuctionEscrowHardeningTest assertions=%d%n", assertions);
  }

  private static void check(boolean ok, String label) {
    assertions++;
    if (!ok) {
      throw new AssertionError("L135AuctionEscrowHardeningTest failed: " + label);
    }
  }

  private static void testSoftDeletedSellerExpiryReturnsToMailAndRestoresOnClaim() throws Exception {
    try (var fx = new IsolatedDb(true)) {
      long rowId = fx.insertMaterial(1L, 0, 81001L, 3);
      TradeModels.runImmediate(fx.db, conn -> AuctionEscrow.register(conn, 1L, rowId, 3, 500L, 1_000L));
      fx.exec("UPDATE game_character SET delete_at='2026-12-30T00:00:00Z' WHERE id=1");

      int returned = AuctionEscrow.expireListings(fx.db, 2_000L, 10);
      check(returned == 1, "软删宽限期卖家到期应退回托管邮件");
      check(fx.scalar("SELECT count(*) FROM p9_trades") == 0L, "p9_trades 应清空");
      check(fx.scalar("SELECT count(*) FROM economy_auction_escrow") == 0L, "economy_auction_escrow 应清空");
      check(fx.scalar("""
          SELECT count(*) FROM mail_attachments
          WHERE state='HELD' AND item_uid=81001 AND stack_count=3
          """) == 1L, "软删宽限期到期应写入 1 条 HELD 状态且保留原 UID 与数量 3 的邮件附件");
      long mailId = fx.scalar("SELECT mail_id FROM mail_attachments WHERE item_uid=81001 AND state='HELD'");
      check(mailId > 0L, "退回邮件 ID 必须有效");
      check(fx.activeCustody(81001L) == 1L, "退回邮件后原 UID 活跃托管数必须为 1");
      check(fx.scalar("""
          SELECT coalesce(sum(balance),0) FROM economy_system_account
          WHERE account='system:orphan_escrow' AND asset='ITEM:Material_Accessory_01'
          """) == 0L, "软删宽限期卖家到期不得没收至 system:orphan_escrow");
      check(fx.accountItemNet("escrow:mail:1:" + mailId, MATERIAL_ASSET, 81001L) == 3L,
          "退回后 escrow:mail 净额必须为 +3");
      fx.assertJournalBalanced();

      // 恢复角色清除 delete_at 后，应可完整领回原 UID 与数量并使 escrow:mail 净额归零
      fx.exec("UPDATE game_character SET delete_at=NULL WHERE id=1");
      var claim = new MailService(fx.db).claim(1L, mailId);
      check(claim.grants().size() == 1 && claim.grants().getFirst().added() == 3,
          "恢复角色后应可完整领取 3 个退回材料");
      fx.assertStack(1L, 81001L, 3);
      check(fx.scalar("SELECT count(*) FROM mail_attachments WHERE mail_id=? AND state='CLAIMED'", mailId) == 1L,
          "领取后邮件附件状态应更新为 CLAIMED");
      check(fx.accountItemNet("escrow:mail:1:" + mailId, MATERIAL_ASSET, 81001L) == 0L,
          "领取后 escrow:mail 物品净额必须归零");
      fx.assertJournalBalanced();
    }
  }

  private static void testHardDeletedSellerExpiryForfeitsToOrphan() throws Exception {
    try (var fx = new IsolatedDb(true)) {
      long rowId = fx.insertMaterial(1L, 0, 81002L, 3);
      TradeModels.runImmediate(fx.db, conn -> AuctionEscrow.register(conn, 1L, rowId, 3, 500L, 1_000L));
      fx.exec("DELETE FROM game_character WHERE id=1");

      int returned = AuctionEscrow.expireListings(fx.db, 2_000L, 10);
      check(returned == 0, "物理硬删卖家到期不应计入退回邮箱数");
      check(fx.scalar("SELECT count(*) FROM track2_mail") == 0L, "硬删卖家到期 track2_mail 必须写 0 条");
      check(!fx.tableExists("mail_attachments")
          || fx.scalar("SELECT count(*) FROM mail_attachments") == 0L, "硬删卖家到期不得写入 mail_attachments");
      check(fx.scalar("SELECT count(*) FROM p9_trades") == 0L, "p9_trades 应清空");
      check(fx.scalar("SELECT count(*) FROM economy_auction_escrow") == 0L, "economy_auction_escrow 应清空");
      check(fx.scalar("""
          SELECT coalesce(sum(balance),0) FROM economy_system_account
          WHERE account='system:orphan_escrow' AND asset='ITEM:Material_Accessory_01'
          """) == 3L, "硬删卖家到期材料应精准增加 +3 至 system:orphan_escrow");
      check(fx.scalar("""
          SELECT count(*) FROM economy_double_entry_journal
          WHERE sink_account='system:orphan_escrow' AND asset_type='ITEM:Material_Accessory_01'
            AND item_uid=81002 AND delta_amount=3 AND side=1
          """) == 1L, "硬删孤儿托管应记录完整复式分录");
      check(fx.activeCustody(81002L) == 0L, "硬删没收后原 UID 活跃托管数必须归零");
      fx.assertJournalBalanced();
    }
  }

  private static void testSoftDeletedSellerPurchaseRejected() throws Exception {
    try (var fx = new IsolatedDb(true)) {
      long rowNormal = fx.insertMaterial(1L, 0, 82001L, 2);
      TradeModels.runImmediate(fx.db, conn -> AuctionEscrow.register(conn, 1L, rowNormal, 2, 400L, 5_000L));
      long oid = fx.scalar("SELECT oid FROM p9_trades");
      fx.exec("UPDATE game_character SET delete_at='2026-12-30T00:00:00Z' WHERE id=1");

      boolean rejected = false;
      try {
        TradeModels.runImmediate(fx.db, conn -> AuctionEscrow.settle(conn, 2L, oid, 1, 2_000L, false));
      } catch (BusinessRejectionException expected) {
        rejected = true;
      }
      check(rejected, "购买软删除卖家挂单必须被拒绝");
      check(fx.scalar("SELECT gold FROM game_character WHERE id=1") == 1_000_000L, "软删除卖家金币不得变动");
      check(fx.scalar("SELECT gold FROM game_character WHERE id=2") == 1_000_000L, "买家金币应完整回滚");
      check(fx.scalar("SELECT count(*) FROM track2_mail") == 0L, "软删除卖家不得收到货币邮件");
      check(fx.scalar("SELECT qty FROM economy_auction_escrow WHERE oid=?", oid) == 2L, "托管挂单应完整回滚");

      // 即使软删除卖家处于满钱包状态，也必须拒绝而不得走货币邮件兜底
      fx.exec("UPDATE game_character SET gold=? WHERE id=1", (long) Integer.MAX_VALUE);
      boolean rejectedFull = false;
      try {
        TradeModels.runImmediate(fx.db, conn -> AuctionEscrow.settle(conn, 2L, oid, 1, 2_000L, false));
      } catch (BusinessRejectionException expected) {
        rejectedFull = true;
      }
      check(rejectedFull, "满钱包软删除卖家购买也必须被拒绝");
      check(fx.scalar("SELECT count(*) FROM track2_mail") == 0L, "满钱包软删除卖家不得触发货币邮件");
      fx.assertJournalBalanced();
    }
  }

  private static void testMinimalSchemaWithoutDeleteAtStillWorks() throws Exception {
    try (var fx = new IsolatedDb(false)) {
      long rowExpire = fx.insertMaterial(1L, 0, 83001L, 2);
      long rowBuy = fx.insertMaterial(1L, 1, 83002L, 1);
      TradeModels.runImmediate(fx.db, conn -> AuctionEscrow.register(conn, 1L, rowExpire, 2, 300L, 1_000L));
      TradeModels.runImmediate(fx.db, conn -> AuctionEscrow.register(conn, 1L, rowBuy, 1, 200L, 5_000L));
      long buyOid = fx.scalar("SELECT oid FROM p9_trades WHERE expires=5000");

      int returned = AuctionEscrow.expireListings(fx.db, 2_000L, 5);
      check(returned == 1, "无 delete_at 列的最小测试库应正常退回邮件");
      check(fx.scalar("SELECT count(*) FROM track2_mail WHERE owner=1") == 1L, "最小测试库应写入 1 条退回邮件");
      check(fx.scalar("SELECT count(*) FROM economy_system_account WHERE account='system:orphan_escrow'") == 0L,
          "活跃卖家不应转入孤儿托管");

      int bought = TradeModels.runImmediate(
          fx.db, conn -> AuctionEscrow.settle(conn, 2L, buyOid, 1, 2_000L, false));
      check(bought == 1, "无 delete_at 列的最小测试库应正常成交");
      fx.assertJournalBalanced();
    }
  }

  private static void testDriftedAndPoisonedHeadOfLineDoesNotStarveOid4() throws Exception {
    try (var fx = new IsolatedDb(true)) {
      for (int i = 0; i < 4; i++) {
        long rowId = fx.insertMaterial(1L, i, 84001L + i, 1);
        long expires = 1_000L + (i / 2);
        TradeModels.runImmediate(fx.db, conn -> AuctionEscrow.register(conn, 1L, rowId, 1, 500L, expires));
      }
      // oid=1 价格漂移，oid=2 数量漂移，oid=3 触发写异常，oid=4 为合法到期挂单
      fx.exec("UPDATE p9_trades SET price=999 WHERE oid=1");
      fx.exec("UPDATE p9_trades SET qty=2 WHERE oid=2");
      fx.exec("""
          CREATE TRIGGER poison_oid3 BEFORE DELETE ON p9_trades
          WHEN OLD.oid = 3
          BEGIN SELECT RAISE(ABORT, 'simulated poisoned escrow row 3'); END
          """);

      int returned = AuctionEscrow.expireListings(fx.db, 2_000L, 2);
      check(returned == 1, "队头漂移与异常行超过 limit 时，合法 oid=4 必须在单轮结清");
      check(fx.scalar("SELECT count(*) FROM p9_trades WHERE oid=4") == 0L, "oid=4 应从 p9_trades 清除");
      check(fx.scalar("SELECT count(*) FROM economy_auction_escrow WHERE oid=4") == 0L, "oid=4 应从托管表清除");
      check(fx.scalar("SELECT count(*) FROM mail_attachments WHERE item_uid=84004 AND state='HELD'") == 1L,
          "oid=4 材料应退回至卖家邮件附件");
      check(fx.scalar("SELECT count(*) FROM economy_auction_escrow WHERE oid IN (1,2,3)") == 3L,
          "漂移行与异常行应被安全跳过而非误删");
      fx.assertJournalBalanced();
    }
  }

  private static void testAllPoisonedExceedingLimitAdvancesCursorToOid4() throws Exception {
    try (var fx = new IsolatedDb(true)) {
      for (int i = 0; i < 4; i++) {
        long rowId = fx.insertMaterial(1L, i, 85001L + i, 1);
        TradeModels.runImmediate(fx.db, conn -> AuctionEscrow.register(conn, 1L, rowId, 1, 500L, 1_000L));
      }
      // 3 条对齐但全部抛出运行时异常的队头行（超过 limit=2），验证多页游标推进至 oid=4
      fx.exec("""
          CREATE TRIGGER poison_head_three BEFORE DELETE ON p9_trades
          WHEN OLD.oid IN (1, 2, 3)
          BEGIN SELECT RAISE(ABORT, 'simulated poisoned head row'); END
          """);

      int returned = AuctionEscrow.expireListings(fx.db, 2_000L, 2);
      check(returned == 1, "3 条队头异常行超过 limit=2 时，游标应翻页推进并结清 oid=4");
      check(fx.scalar("SELECT count(*) FROM p9_trades WHERE oid=4") == 0L, "oid=4 应已结清");
      check(fx.scalar("SELECT count(*) FROM mail_attachments WHERE item_uid=85004 AND state='HELD'") == 1L,
          "oid=4 邮件附件应已生成");
      check(fx.scalar("SELECT count(*) FROM economy_auction_escrow WHERE oid IN (1,2,3)") == 3L,
          "3 条异常行应保留等待后续修复");
      fx.assertJournalBalanced();
    }
  }

  private static void testCashEscrowForfeitUsesUnifiedSettleKey() throws Exception {
    try (var fx = new IsolatedDb(true)) {
      long orderId = 501L;
      CashEscrow quote = new CashEscrow(orderId, 1, 1_000L, 100L);
      TradeModels.runImmediate(fx.db, conn -> {
        try (var st = conn.prepareStatement("UPDATE game_character SET gold=gold-1000 WHERE id=1")) {
          st.executeUpdate();
        }
        quote.register(conn, 999_000L);
        return 1;
      });

      CashEscrow forfeited = TradeModels.runImmediate(
          fx.db, conn -> CashEscrow.forfeitOrphan(conn, orderId, 1, 1_000L));
      check(forfeited.order() == orderId && forfeited.gold() == 1_000L, "forfeitOrphan 返回正确报价");
      check(fx.scalar("SELECT count(*) FROM economy_ledger_tx WHERE request_key='settle:exchange:501'") == 1L,
          "forfeitOrphan 必须写入统一幂等键 settle:exchange:501");
      check(fx.scalar("SELECT count(*) FROM economy_ledger_tx WHERE request_key='forfeit:exchange:501'") == 0L,
          "不得再写入旧的 forfeit: 幂等键");
      check(fx.scalar("""
          SELECT coalesce(sum(balance),0) FROM economy_system_account
          WHERE account='system:orphan_escrow' AND asset='GOLD'
          """) == 1_000L, "孤儿托管账户应入账 1000 金币");

      // 同一 orderId 尝试通过 cancel 再次结算，必须被统一 settle: 幂等键拦截
      boolean duplicateBlocked = false;
      try {
        TradeModels.runImmediate(fx.db, conn -> {
          try (var st = conn.prepareStatement("UPDATE game_character SET gold=gold+1000 WHERE id=1")) {
            st.executeUpdate();
          }
          quote.cancel(conn, 1_000_000L);
          return 1;
        });
      } catch (BusinessRejectionException expected) {
        duplicateBlocked = true;
      }
      check(duplicateBlocked, "统一 settle: 幂等键必须阻止没收后重放 cancel 结算");
      fx.assertJournalBalanced();
    }
  }

  private static final class IsolatedDb implements AutoCloseable {
    final Path dir;
    final Path dbPath;
    final Database db;

    IsolatedDb(boolean includeDeleteAt) throws Exception {
      dir = Files.createTempDirectory("l135-escrow-");
      dbPath = dir.resolve("l135.db");
      db = new Database(dbPath.toString());
      seed(includeDeleteAt);
    }

    private void seed(boolean includeDeleteAt) throws SQLException {
      String deleteCol = includeDeleteAt ? ", delete_at TEXT" : "";
      exec("CREATE TABLE game_character("
          + "id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL,"
          + " gold INTEGER NOT NULL, dia INTEGER NOT NULL" + deleteCol + ", updated_at TEXT)");
      exec("INSERT INTO game_character(id,name,account_id,gold,dia) VALUES"
          + " (1,'Seller',101,1000000,10000),(2,'Buyer',102,1000000,10000)");
      exec("""
          CREATE TABLE character_inventory (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER REFERENCES game_character(id),
            slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0,
            item_id TEXT NOT NULL, item_row_id INTEGER,
            grade TEXT NOT NULL DEFAULT 'MIDDLE', durability REAL NOT NULL DEFAULT 80.25,
            stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0,
            tab INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0,
            expire_time TEXT, option_choice TEXT
          )
          """);
      exec("""
          CREATE TABLE ItemInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT,
            BindType TEXT DEFAULT 'NONE', MarketCategory TEXT DEFAULT '050200',
            ItemLevel INTEGER DEFAULT 30, Grade TEXT DEFAULT 'MIDDLE',
            MaxStackCount INTEGER DEFAULT 9999, MaxPossessionLimit INTEGER DEFAULT 29997
          )
          """);
      exec("INSERT INTO ItemInfo(row_id,Id,InventoryTab) VALUES (1,'" + MATERIAL + "','MATERIAL_TAB')");
      exec("""
          CREATE TABLE p9_trades (
            oid INTEGER PRIMARY KEY AUTOINCREMENT,
            owner INTEGER NOT NULL, item TEXT NOT NULL,
            qty INTEGER NOT NULL, price INTEGER NOT NULL, expires INTEGER NOT NULL
          )
          """);
      exec("""
          CREATE TABLE track2_mail (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
            milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,
            sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),
            item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),
            is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,
            deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone)
          )
          """);
      exec("""
          CREATE TABLE p4_mail_delivery (
            owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
            source_key TEXT NOT NULL,
            mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,
            PRIMARY KEY(owner,source_key)
          )
          """);
    }

    long insertMaterial(long owner, int slot, long uid, int qty) throws SQLException {
      String sql = """
          INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,tab)
          VALUES(?,?,?,?,?, ?,1,'MIDDLE',80.25,?,0,3) RETURNING id
          """;
      try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, owner);
        ps.setLong(2, SlotKey.of(slot));
        ps.setInt(3, slot);
        ps.setLong(4, uid & 0xFFFFFFFFL);
        ps.setLong(5, uid >>> 32);
        ps.setString(6, MATERIAL);
        ps.setInt(7, qty);
        try (ResultSet rs = ps.executeQuery()) {
          rs.next();
          return rs.getLong(1);
        }
      }
    }

    void exec(String sql, Object... args) throws SQLException {
      try (Connection conn = db.open()) {
        if (args.length == 0) {
          try (Statement st = conn.createStatement()) {
            st.execute(sql);
          }
          return;
        }
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
          for (int i = 0; i < args.length; i++) {
            ps.setObject(i + 1, args[i]);
          }
          ps.executeUpdate();
        }
      }
    }

    long scalar(String sql, Object... args) throws SQLException {
      try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
        for (int i = 0; i < args.length; i++) {
          ps.setObject(i + 1, args[i]);
        }
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    }

    long accountItemNet(String account, String asset, long itemUid) throws SQLException {
      return scalar("""
          SELECT COALESCE(SUM(CASE WHEN sink_account=? AND side=1 THEN delta_amount
              WHEN source_account=? AND side=-1 THEN delta_amount ELSE 0 END), 0)
          FROM economy_double_entry_journal
          WHERE asset_type=? AND item_uid=?
          """, account, account, asset, itemUid);
    }

    long activeCustody(long itemUid) throws SQLException {
      try (Connection conn = db.open()) {
        return StockIdentity.countActiveCustody(conn, itemUid);
      }
    }

    void assertStack(long owner, long itemUid, int qty) throws SQLException {
      try (Connection conn = db.open()) {
        StockIdentity.assertStack(conn, owner, itemUid, MATERIAL, qty);
      }
    }

    boolean tableExists(String name) throws SQLException {
      try (Connection conn = db.open()) {
        return StockIdentity.table(conn, name);
      }
    }

    void assertJournalBalanced() throws SQLException {
      long unbalanced = scalar("""
          SELECT count(*) FROM (
            SELECT tx_id, pair_no FROM economy_double_entry_journal
            GROUP BY tx_id, pair_no
            HAVING count(*) <> 2 OR sum(delta_amount) <> 0
          )
          """);
      check(unbalanced == 0L, "复式账本必须严格借贷平衡");
    }

    @Override
    public void close() throws Exception {
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }
}
