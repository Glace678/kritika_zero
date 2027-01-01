/* 【模块职责】验证材料托管拍卖 5% 扣税、满钱包货币邮件兜底、满包撤单物品邮件兜底及并发抢拍/撤单互斥。
 * 【上游入口与下游输出】通过 LedgerFixture 驱动 0x7373/0x3356/0x9E6C 协议与 MailService，核对主表、邮箱与复式账。
 * 【线程模型与不变量】并发抢拍与抢拍/撤单互斥仅允许单方胜出；所有资金、手续费与物品 UID 在单事务内守恒。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 AuctionEscrow 或 AuctionMarket 后使用 javac+java 运行本回归验证。
 */

package org.jfzr.economy.zenith;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;

public final class AuctionEscrowTaxAndMailFallbackRegression {
  private static final String FEE_SQL =
      "SELECT coalesce(sum(balance),0) FROM economy_system_account "
          + "WHERE account='system:auction_fee' AND asset='GOLD'";

  private AuctionEscrowTaxAndMailFallbackRegression() {}

  public static void main(String[] args) throws Exception {
    int total = 0;
    total += testFivePercentTaxAndRounding();
    total += testFullWalletCurrencyMailFallback();
    total += testFullBagCancelItemMailFallback();
    total += testExpiredItemMailSettlementAndLiquidation();
    total += testSoftDeleteExpiryMailReturnAndRecovery();
    total += testHardDeleteExpiryForfeitsToOrphanEscrow();
    total += testConcurrentBuyAndCancelMutex();
    System.out.printf("PASS AuctionEscrowTaxAndMailFallbackRegression checks=%d%n", total);
  }

  private static void installMailTables(LedgerFixture fx) throws SQLException {
    fx.exec("""
        CREATE TABLE IF NOT EXISTS track2_mail (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
          milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,
          sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),
          item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),
          is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,
          deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone)
        )
        """);
    fx.exec("""
        CREATE TABLE IF NOT EXISTS p4_mail_delivery (
          owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
          source_key TEXT NOT NULL,
          mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,
          PRIMARY KEY(owner,source_key)
        )
        """);
    fx.exec("CREATE TABLE IF NOT EXISTS p4_character_level (character_id INTEGER PRIMARY KEY, level INTEGER NOT NULL)");
    fx.exec("""
        CREATE TABLE IF NOT EXISTS p12_cash_exchange_order (
          order_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL,
          status TEXT NOT NULL, gold_amount INTEGER NOT NULL
        )
        """);
  }

  private static int testFivePercentTaxAndRounding() throws Exception {
    try (var fx = new LedgerFixture()) {
      installMailTables(fx);
      fx.insert(1, 3, 0, 71001L, 1, 5);
      fx.check(fx.market(fx.marketA, 0x7373, "mat", 3, 0, 500L, 0, 2) == 0, "挂牌 2 个单价 500 材料成功");
      long oid = fx.value("SELECT oid FROM p9_trades");
      fx.check(fx.market(fx.marketB, 0x3356, -oid, 2) == 0, "买家 1000 金币成交成功");
      fx.wallet(1, 1_000_950L, 10_000L);
      fx.wallet(2, 999_000L, 10_000L);
      fx.check(fx.value(FEE_SQL) == 50L, "1000 金币成交手续费账本应增加 50");
      fx.check(fx.value("""
          SELECT count(*) FROM economy_double_entry_journal
          WHERE sink_account='system:auction_fee' AND asset_type='GOLD' AND delta_amount=50 AND side=1
          """) == 1L, "复式账本应记录 +50 手续费贷方分录");

      // 低额取整验证：19 金币 -> ceil(19 * 5%) = 1；39 金币 -> ceil(39 * 5%) = 2
      fx.check(fx.market(fx.marketA, 0x7373, "mat", 3, 0, 19L, 0, 1) == 0, "挂牌 19 金币材料成功");
      long oidLow = fx.value("SELECT oid FROM p9_trades");
      fx.check(fx.market(fx.marketB, 0x3356, -oidLow, 1) == 0, "19 金币最低 1 金币税边界成交成功");
      fx.wallet(1, 1_000_968L, 10_000L);
      fx.wallet(2, 998_981L, 10_000L);
      fx.check(fx.value(FEE_SQL) == 51L, "19 金币按 ceil 取整手续费为 1");

      fx.check(fx.market(fx.marketA, 0x7373, "mat", 3, 0, 39L, 0, 1) == 0, "挂牌 39 金币材料成功");
      long oidCeil = fx.value("SELECT oid FROM p9_trades");
      fx.check(fx.market(fx.marketB, 0x3356, -oidCeil, 1) == 0, "39 金币成交成功");
      fx.wallet(1, 1_001_005L, 10_000L);
      fx.wallet(2, 998_942L, 10_000L);
      fx.check(fx.value(FEE_SQL) == 53L, "39 金币按 ceil 取整手续费应为 2");
      fx.audit();
      return fx.checks();
    }
  }

  private static int testFullWalletCurrencyMailFallback() throws Exception {
    try (var fx = new LedgerFixture()) {
      installMailTables(fx);
      fx.exec("UPDATE game_character SET gold=? WHERE id=1", (long) Integer.MAX_VALUE);
      fx.insert(1, 3, 0, 72001L, 1, 2);
      fx.check(fx.market(fx.marketA, 0x7373, "mat", 3, 0, 1000L, 0, 1) == 0, "满钱包卖家挂牌成功");
      long oid = fx.value("SELECT oid FROM p9_trades");

      fx.check(fx.market(fx.marketB, 0x3356, -oid, 1) == 0, "卖家满钱包时买家仍可正常成交");
      fx.wallet(1, Integer.MAX_VALUE, 10_000L);
      fx.wallet(2, 999_000L, 10_000L);
      fx.check(fx.value(FEE_SQL) == 50L, "满钱包成交仍准确计提 50 手续费");
      long mailId = fx.value("SELECT id FROM track2_mail WHERE owner=1 AND gold=950 AND claimed=0");
      fx.check(fx.value("SELECT count(*) FROM mail_currency_meta WHERE mail_id=? AND mail_kind='AUCTION'", mailId) == 1L,
          "货币兜底邮件类型应为 AUCTION");
      fx.check(fx.value("""
          SELECT count(*) FROM economy_double_entry_journal
          WHERE sink_account=? AND asset_type='GOLD' AND delta_amount=950 AND side=1
          """, "escrow:mail:1:" + mailId) == 1L, "满钱包收益应记入邮件托管复式分录");

      // 卖家腾出钱包空间后可正常领取邮件净收益
      fx.exec("UPDATE game_character SET gold=? WHERE id=1", (long) Integer.MAX_VALUE - 1000L);
      var claim = new MailService(fx.db).claim(1L, mailId);
      fx.check(claim.wallet() == (long) Integer.MAX_VALUE - 50L, "领取货币邮件后钱包应精准增加 950");
      fx.wallet(1, (long) Integer.MAX_VALUE - 50L, 10_000L);

      // 接近上限（剩余 10 金币，不足容纳 950 净收益）同样走邮件兜底
      fx.exec("UPDATE game_character SET gold=? WHERE id=1", (long) Integer.MAX_VALUE - 10L);
      fx.check(fx.market(fx.marketA, 0x7373, "mat", 3, 0, 1000L, 0, 1) == 0, "近上限卖家挂牌成功");
      long oidNear = fx.value("SELECT oid FROM p9_trades");
      fx.check(fx.market(fx.marketB, 0x3356, -oidNear, 1) == 0, "近上限卖家成交走邮件兜底");
      fx.wallet(1, (long) Integer.MAX_VALUE - 10L, 10_000L);
      fx.check(fx.value(FEE_SQL) == 100L, "累计手续费账本应为 100");
      fx.check(fx.value("SELECT count(*) FROM track2_mail WHERE owner=1 AND gold=950 AND claimed=0") == 1L,
          "近上限卖家收到新的未领取 950 货币邮件");
      fx.audit();
      return fx.checks();
    }
  }

  private static int testFullBagCancelItemMailFallback() throws Exception {
    try (var fx = new LedgerFixture()) {
      installMailTables(fx);
      fx.insert(1, 3, 0, 73001L, 1, 5);
      fx.check(fx.market(fx.marketA, 0x7373, "mat", 3, 0, 200L, 0, 5) == 0, "挂牌整堆材料成功");
      long oid = fx.value("SELECT oid FROM p9_trades");

      // 将卖家材料页签全部 32 格填满
      for (int slot = 0; slot < InventoryDao.SLOT_COUNT; slot++) {
        fx.insert(1, 3, slot, 74000L + slot, 1, 1);
      }

      // 同时验证：买家满包时拍单仍应被拒并回滚
      for (int slot = 0; slot < InventoryDao.SLOT_COUNT; slot++) {
        fx.insert(2, 3, slot, 75000L + slot, 1, 1);
      }
      fx.check(fx.market(fx.marketB, 0x3356, -oid, 1) != 0, "买家满包购买应拒单回滚");
      fx.wallet(2, 1_000_000L, 10_000L);
      fx.check(fx.value("SELECT qty FROM p9_trades WHERE oid=?", oid) == 5L, "拒单后挂单数量不变");

      // 卖家满包撤单：成功、释放挂单配额、材料转入系统物品邮件
      fx.check(fx.market(fx.marketA, 0x9E6C, -oid) == 0, "卖家满包撤单应成功并走邮件兜底");
      fx.check(fx.value("SELECT count(*) FROM p9_trades") == 0L, "p9_trades 挂单配额立即释放");
      fx.check(fx.value("SELECT count(*) FROM economy_auction_escrow") == 0L, "托管记录立即清空");
      long mailId = fx.value("SELECT mail_id FROM mail_attachments WHERE item_uid=73001 AND state='HELD'");
      fx.check(fx.value("SELECT stack_count FROM mail_attachments WHERE mail_id=? AND item_uid=73001", mailId) == 5L,
          "邮件附件应保留原 UID 与数量 5");
      fx.check(fx.value("SELECT count(*) FROM mail_currency_meta WHERE mail_id=? AND mail_kind='AUCTION'", mailId) == 1L,
          "撤单邮件类型应为 AUCTION");
      fx.check(fx.value("""
          SELECT count(*) FROM economy_double_entry_journal
          WHERE sink_account=? AND asset_type='ITEM:Material_Accessory_01' AND item_uid=73001 AND delta_amount=5 AND side=1
          """, "escrow:mail:1:" + mailId) == 1L, "撤单转邮件应记录完整复式分录");

      // 腾出一个材料格后领取邮件，原 UID 完整恢复回背包并核销托管账本
      String cancelAsset = "ITEM:" + LedgerFixture.MATERIAL;
      fx.check(accountItemNet(fx, "escrow:mail:1:" + mailId, cancelAsset, 73001L) == 5L,
          "领取前 escrow:mail 持有 +5 个撤单材料");
      long sellerItemBefore = accountItemNet(fx, "character:1", cancelAsset, 73001L);
      fx.exec("DELETE FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=0");
      var claim = new MailService(fx.db).claim(1L, mailId);
      fx.check(claim.grants().size() == 1 && claim.grants().getFirst().added() == 5, "领取撤单邮件应恢复 5 个材料");
      StockIdentity.assertStack(fx.observer, 1L, 73001L, LedgerFixture.MATERIAL, 5);
      fx.check(fx.value("SELECT count(*) FROM mail_attachments WHERE mail_id=? AND state='CLAIMED'", mailId) == 1L,
          "附件状态应更新为 CLAIMED");
      fx.check(accountItemNet(fx, "escrow:mail:1:" + mailId, cancelAsset, 73001L) == 0L,
          "领取撤单邮件后 escrow:mail 物品净额归零");
      fx.check(accountItemNet(fx, "character:1", cancelAsset, 73001L) - sellerItemBefore == 5L,
          "领取撤单邮件后 character:1 物品净额增加 +5");
      fx.check(fx.value("SELECT count(*) FROM economy_ledger_tx WHERE request_key=?",
          "ordinary-mail:claim:1:" + mailId) == 1L, "领取撤单邮件应写入 ordinary-mail:claim 分录");
      try (Connection conn = fx.db.open()) {
        var claimedMsg = new MailService.Message(mailId, "t", "c", 0L, 0, LedgerFixture.MATERIAL, 5, true, true);
        var spec = new EscrowedItemSpec(
            73001L, 73001L, LedgerFixture.MATERIAL, 1L, "MIDDLE", 80.25, 5, 0, null, 3, 0);
        boolean rejectedReplay = false;
        try {
          OrdinaryMailJournal.bookedEscrow(conn, 1L, claimedMsg, 0L, List.of(spec));
        } catch (SQLException expected) {
          rejectedReplay = "Invalid booked ordinary mail settlement".equals(expected.getMessage());
        }
        fx.check(rejectedReplay, "已领取撤单物品邮件重放 bookedEscrow 应被拒绝");
      }
      assertBalancedJournal(fx);
      fx.audit();
      return fx.checks();
    }
  }

  private static int testExpiredItemMailSettlementAndLiquidation() throws Exception {
    try (var fx = new LedgerFixture()) {
      installMailTables(fx);
      String asset = "ITEM:" + LedgerFixture.MATERIAL;

      // 1) 材料拍卖到期退回（0x9E6C）领取后托管归零、角色账本入账
      fx.insert(1, 3, 0, 77001L, 1, 4);
      fx.check(fx.market(fx.marketA, 0x7373, "mat", 3, 0, 300L, 0, 4) == 0, "到期领取用例挂牌 4 个材料成功");
      fx.check(AuctionEscrow.expireListings(fx.db, 1_900_000_000L, 10) == 1, "到期扫描退回 1 笔材料挂单");
      long expireMailId = fx.value("SELECT mail_id FROM mail_attachments WHERE item_uid=77001 AND state='HELD'");
      fx.check(expireMailId > 0L && accountItemNet(fx, "escrow:mail:1:" + expireMailId, asset, 77001L) == 4L,
          "到期退回领取前 escrow:mail 持有 +4 个材料");
      long sellerItemBefore = accountItemNet(fx, "character:1", asset, 77001L);
      var claim = new MailService(fx.db).claim(1L, expireMailId);
      fx.check(claim.grants().size() == 1 && claim.grants().getFirst().added() == 4, "领取到期邮件恢复 4 个材料");
      StockIdentity.assertStack(fx.observer, 1L, 77001L, LedgerFixture.MATERIAL, 4);
      fx.check(accountItemNet(fx, "escrow:mail:1:" + expireMailId, asset, 77001L) == 0L,
          "领取到期邮件后 escrow:mail 物品净额归零");
      fx.check(accountItemNet(fx, "character:1", asset, 77001L) - sellerItemBefore == 4L,
          "领取到期邮件后 character:1 物品净额增加 +4");
      fx.check(fx.value("SELECT count(*) FROM economy_ledger_tx WHERE request_key=?",
          "ordinary-mail:claim:1:" + expireMailId) == 1L, "领取到期邮件应写入 ordinary-mail:claim 分录");

      // 2) 材料拍卖到期退回未领邮件进入角色清理清算：托管归零并转入 system:orphan_escrow
      fx.insert(1, 3, 1, 77002L, 1, 3);
      fx.check(fx.market(fx.marketA, 0x7373, "mat", 3, 1, 300L, 0, 3) == 0, "到期清算用例挂牌 3 个材料成功");
      fx.check(AuctionEscrow.expireListings(fx.db, 1_900_000_000L, 10) == 1, "到期扫描退回待清算材料挂单");
      long liqMailId = fx.value("SELECT mail_id FROM mail_attachments WHERE item_uid=77002 AND state='HELD'");
      fx.check(liqMailId > 0L && accountItemNet(fx, "escrow:mail:1:" + liqMailId, asset, 77002L) == 3L,
          "清算前 escrow:mail 持有 +3 个到期材料");
      long orphanBefore = accountItemNet(fx, "system:orphan_escrow", asset, 77002L);
      int liquidated = TradeModels.runImmediate(
          fx.db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 1L));
      fx.check(liquidated == 1, "清理 1 封未领拍卖到期退回物品邮件");
      fx.check(accountItemNet(fx, "escrow:mail:1:" + liqMailId, asset, 77002L) == 0L,
          "清算后 escrow:mail 物品净额归零");
      fx.check(accountItemNet(fx, "system:orphan_escrow", asset, 77002L) - orphanBefore == 3L,
          "清算后 system:orphan_escrow 物品净额增加 +3");
      fx.check(fx.value("SELECT count(*) FROM economy_double_entry_journal WHERE source_account=?",
          "escrow:mail:orphan:1:" + liqMailId) == 0L, "清算未写入错配的 escrow:mail:orphan 借方分录");
      assertBalancedJournal(fx);
      fx.audit();
      return fx.checks();
    }
  }

  private static int testSoftDeleteExpiryMailReturnAndRecovery() throws Exception {
    try (var fx = new LedgerFixture()) {
      installMailTables(fx);
      fx.exec("ALTER TABLE game_character ADD COLUMN delete_at TEXT");
      String asset = "ITEM:" + LedgerFixture.MATERIAL;
      fx.insert(1, 3, 0, 920001L, 1, 5);
      fx.check(fx.market(fx.marketA, 0x7373, "mat", 3, 0, 1000L, 0, 5) == 0, "卖家挂牌 5 个材料成功");
      long oid = fx.value("SELECT oid FROM p9_trades");

      // 卖家进入软删除冷静期：其他买家买断应被拒，资金与托管数量不变
      fx.exec("UPDATE game_character SET delete_at='2026-01-01' WHERE id=1");
      fx.check(fx.market(fx.marketB, 0x3356, -oid, 5) != 0, "软删除冷静期内应拒绝买家买断");
      fx.wallet(1, 1_000_000L, 10_000L);
      fx.wallet(2, 1_000_000L, 10_000L);
      fx.check(fx.value("SELECT qty FROM economy_auction_escrow WHERE oid=?", oid) == 5L, "拒单后托管数量保持 5");

      // 挂单到期：退回系统邮件保留资产，不得没收至 system:orphan_escrow
      fx.check(AuctionEscrow.expireListings(fx.db, 1_900_000_000L, 10) == 1, "软删除卖家挂单到期应退邮 1 笔");
      fx.check(fx.value("SELECT count(*) FROM p9_trades") == 0L, "到期后 p9_trades 清空");
      fx.check(fx.value("SELECT count(*) FROM economy_auction_escrow") == 0L, "到期后托管记录清空");
      long mailId = fx.value("SELECT mail_id FROM mail_attachments WHERE item_uid=920001 AND state='HELD'");
      fx.check(fx.value("SELECT stack_count FROM mail_attachments WHERE mail_id=? AND item_uid=920001", mailId) == 5L,
          "退回邮件附件应保留 5 个原 UID 材料");
      fx.check(fx.value("SELECT count(*) FROM mail_currency_meta WHERE mail_id=? AND mail_kind='AUCTION'", mailId) == 1L,
          "到期退回邮件类型应为 AUCTION");
      fx.check(accountItemNet(fx, "escrow:mail:1:" + mailId, asset, 920001L) == 5L, "邮件托管账本应持有 +5");
      fx.check(accountItemNet(fx, "system:orphan_escrow", asset, 920001L) == 0L, "软删除冷静期不得没收至 orphan_escrow");
      fx.check(StockIdentity.countActiveCustody(fx.observer, 920001L) == 1L, "退邮后原 UID 活跃托管数为 1");

      // 冷静期内恢复角色并领取退回邮件，原 UID 完整回归背包且资产守恒
      fx.exec("UPDATE game_character SET delete_at=NULL WHERE id=1");
      var claim = new MailService(fx.db).claim(1L, mailId);
      fx.check(claim.grants().size() == 1 && claim.grants().getFirst().added() == 5, "恢复角色领取退邮应恢复 5 个材料");
      StockIdentity.assertStack(fx.observer, 1L, 920001L, LedgerFixture.MATERIAL, 5);
      fx.check(StockIdentity.countActiveCustody(fx.observer, 920001L) == 1L, "领取后原 UID 活跃托管数为 1");
      fx.check(accountItemNet(fx, "escrow:mail:1:" + mailId, asset, 920001L) == 0L, "领取后邮件托管净额归零");
      fx.check(accountItemNet(fx, "system:orphan_escrow", asset, 920001L) == 0L, "全程 orphan_escrow 增量为 0");
      assertBalancedJournal(fx);
      fx.audit();
      return fx.checks();
    }
  }

  private static int testHardDeleteExpiryForfeitsToOrphanEscrow() throws Exception {
    try (var fx = new LedgerFixture()) {
      installMailTables(fx);
      fx.exec("ALTER TABLE game_character ADD COLUMN delete_at TEXT");
      String asset = "ITEM:" + LedgerFixture.MATERIAL;
      fx.insert(1, 3, 0, 920002L, 1, 5);
      fx.check(fx.market(fx.marketA, 0x7373, "mat", 3, 0, 1000L, 0, 5) == 0, "硬删除对照卖家挂牌 5 个材料成功");

      // 角色物理硬删除后挂单到期：准确没收至 system:orphan_escrow 且不发邮件
      fx.exec("DELETE FROM game_character WHERE id=1");
      fx.check(AuctionEscrow.expireListings(fx.db, 1_900_000_000L, 10) == 0, "硬删除卖家到期 returned 应为 0");
      fx.check(fx.value("SELECT count(*) FROM p9_trades") == 0L, "硬删除到期后 p9_trades 清空");
      fx.check(fx.value("SELECT count(*) FROM economy_auction_escrow") == 0L, "硬删除到期后托管记录清空");
      fx.check(fx.value("SELECT count(*) FROM track2_mail WHERE owner=1") == 0L, "硬删除到期不应创建退回邮件");
      fx.check(accountItemNet(fx, "system:orphan_escrow", asset, 920002L) == 5L, "硬删除到期应没收 +5 至 orphan_escrow");
      fx.check(StockIdentity.countActiveCustody(fx.observer, 920002L) == 0L, "没收后原 UID 活跃托管数为 0");
      assertBalancedJournal(fx);
      fx.audit();
      return fx.checks();
    }
  }

  private static long accountItemNet(LedgerFixture fx, String account, String asset, long itemUid)
      throws SQLException {
    return fx.value("""
        SELECT COALESCE(SUM(CASE WHEN sink_account=? AND side=1 THEN delta_amount
            WHEN source_account=? AND side=-1 THEN delta_amount ELSE 0 END), 0)
        FROM economy_double_entry_journal
        WHERE asset_type=? AND item_uid=?
        """, account, account, asset, itemUid);
  }

  private static void assertBalancedJournal(LedgerFixture fx) throws SQLException {
    fx.check(fx.value("""
        SELECT COUNT(*) FROM (
          SELECT tx_id, pair_no FROM economy_double_entry_journal
          GROUP BY tx_id, pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0
        )
        """) == 0L, "全库双录借贷严格配平");
  }

  private static int testConcurrentBuyAndCancelMutex() throws Exception {
    try (var fx = new LedgerFixture()) {
      installMailTables(fx);
      // 1) 4 线程并发抢拍同一单件材料挂单，仅 1 线程成功
      fx.insert(1, 3, 0, 76001L, 1, 1);
      fx.check(fx.market(fx.marketA, 0x7373, "mat", 3, 0, 1000L, 0, 1) == 0, "并发抢拍挂单成功");
      long oidRace = fx.value("SELECT oid FROM p9_trades");
      int buyWins = runParallel(4, () -> fx.market(fx.marketB, 0x3356, -oidRace, 1) == 0);
      fx.check(buyWins == 1, "并发抢拍只允许 1 名买家胜出");
      fx.wallet(1, 1_000_950L, 10_000L);
      fx.wallet(2, 999_000L, 10_000L);
      fx.check(fx.value(FEE_SQL) == 50L, "并发抢拍手续费只计提一次");
      StockIdentity.assertStack(fx.observer, 2L, 76001L, LedgerFixture.MATERIAL, 1);

      // 2) 多轮并发抢拍 vs 卖家撤单互斥，每轮严格仅一方成功且资产守恒
      for (int round = 0; round < 6; round++) {
        long uid = 76100L + round;
        fx.insert(1, 3, 1 + round, uid, 1, 1);
        fx.check(fx.market(fx.marketA, 0x7373, "mat", 3, 1 + round, 1000L, 0, 1) == 0, "互斥轮次挂单成功");
        long oid = fx.value("SELECT oid FROM p9_trades");
        long sellerGoldBefore = fx.value("SELECT gold FROM game_character WHERE id=1");
        long buyerGoldBefore = fx.value("SELECT gold FROM game_character WHERE id=2");
        long feeBefore = fx.value(FEE_SQL);
        boolean[] outcome = runBuyVsCancel(fx, oid);
        fx.check(outcome[0] ^ outcome[1], "抢拍与撤单必须严格互斥，仅一方成功");
        if (outcome[0]) {
          fx.wallet(1, sellerGoldBefore + 950L, 10_000L);
          fx.wallet(2, buyerGoldBefore - 1000L, 10_000L);
          fx.check(fx.value(FEE_SQL) == feeBefore + 50L, "抢拍胜出时扣税 50");
          StockIdentity.assertStack(fx.observer, 2L, uid, LedgerFixture.MATERIAL, 1);
        } else {
          fx.wallet(1, sellerGoldBefore, 10_000L);
          fx.wallet(2, buyerGoldBefore, 10_000L);
          fx.check(fx.value(FEE_SQL) == feeBefore, "撤单胜出时无扣税");
          StockIdentity.assertStack(fx.observer, 1L, uid, LedgerFixture.MATERIAL, 1);
        }
        fx.check(fx.value("SELECT count(*) FROM p9_trades") == 0L, "每轮结束后无残留挂单");
      }
      fx.audit();
      return fx.checks();
    }
  }

  private interface BoolTask {
    boolean call() throws Exception;
  }

  private static int runParallel(int threads, BoolTask task) throws Exception {
    var ready = new CountDownLatch(threads);
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(threads)) {
      var futures = new ArrayList<Future<Boolean>>(threads);
      for (int i = 0; i < threads; i++) {
        futures.add(pool.submit(() -> {
          ready.countDown();
          start.await();
          return task.call();
        }));
      }
      ready.await();
      start.countDown();
      int wins = 0;
      for (var f : futures) {
        if (f.get()) {
          wins++;
        }
      }
      return wins;
    }
  }

  private static boolean[] runBuyVsCancel(LedgerFixture fx, long oid) throws Exception {
    var ready = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Future<Boolean> buy = pool.submit(() -> {
        ready.countDown();
        start.await();
        return fx.market(fx.marketB, 0x3356, -oid, 1) == 0;
      });
      Future<Boolean> cancel = pool.submit(() -> {
        ready.countDown();
        start.await();
        return fx.market(fx.marketA, 0x9E6C, -oid) == 0;
      });
      ready.await();
      start.countDown();
      return new boolean[] {buy.get(), cancel.get()};
    }
  }
}
