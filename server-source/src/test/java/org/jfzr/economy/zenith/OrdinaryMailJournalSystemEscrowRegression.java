// 【模块职责】验证系统邮件全资产托管核销：0xCB21 DIA、0x9E6C 拍卖退邮、去 opcode 聚合、清算与防伪拒单。
// 【上游入口与下游输出】通过 LedgerFixture、MailService 与 OrdinaryMailJournal 驱动端到端领件/清算并核对复式账本。
// 【线程模型与不变量】独立临时 SQLite 库单线程执行；已托管邮件核销/清算后净额归零，伪造或篡改凭证整事务回滚。
// 【安全修改指南】修改 OrdinaryMailJournal 后使用 javac+java 运行 OrdinaryMailJournalSystemEscrowRegression。
package org.jfzr.economy.zenith;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.economy.MailService;
import org.jfzr.economy.MailService.Message;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.zenith.OrdinaryMailJournal.BookedEscrow;

public final class OrdinaryMailJournalSystemEscrowRegression {
  private static final String EXPECTED_ERR = "Invalid booked ordinary mail settlement";

  private OrdinaryMailJournalSystemEscrowRegression() {}

  public static void main(String[] args) throws Exception {
    int total = 0;
    total += testCashExchangeDiaClaimAndLiquidation();
    total += testAuctionExpireAndCancelItemClaimAndLiquidation();
    total += testOpcodeAgnosticAndMultiLegAggregation();
    total += testUnbookedAndAntiForgeryRejections();
    System.out.printf("PASS OrdinaryMailJournalSystemEscrowRegression checks=%d%n", total);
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
    fx.exec("ALTER TABLE game_character ADD COLUMN delete_at INTEGER");
    try (Connection conn = fx.db.open()) {
      LedgerSchema.install(conn);
    }
  }

  private static int testCashExchangeDiaClaimAndLiquidation() throws Exception {
    try (var fx = new LedgerFixture()) {
      installMailTables(fx);
      var mail = new MailService(fx.db);

      // 1) 0xCB21 DIA 溢出系统邮件领取：写 2 条 0x3096 分录且托管净额归 0
      long claimMailId = TradeModels.runImmediate(fx.db, conn -> {
        long id = MailService.deliverCurrencyMail(
            conn, 1L, "cash_exchange:buy:8801", "点券成交", "溢出点券", 0, 450L, 0L, "点券交易所", "CASH_EXCHANGE");
        var ledger = new UnifiedGameLedgerRepository(conn, 0xCB21, "settle:exchange:8801");
        ledger.transfer("character:2", "escrow:mail:1:" + id, "DIA", 0L, 450L, 9550L, 450L);
        return id;
      });
      String claimSink = "escrow:mail:1:" + claimMailId;
      fx.check(accountNet(fx, claimSink, "DIA", 0L) == 450L, "领取前 0xCB21 DIA 托管为 +450");
      long diaBefore = fx.value("SELECT dia FROM game_character WHERE id=1");
      mail.claimDetailed(1L, claimMailId);
      fx.check(fx.value("SELECT dia FROM game_character WHERE id=1") == diaBefore + 450L, "领取后角色 DIA +450");
      fx.check(accountNet(fx, claimSink, "DIA", 0L) == 0L, "领取后 0xCB21 escrow:mail DIA 净额归 0");
      fx.check(claimEntryCount(fx, claimSink, "DIA") == 2L, "领取后新增 2 条 0x3096 DIA 核销分录");

      // 2) 0xCB21 未领 DIA 系统邮件清算：经 forfeited 转入 system:orphan_escrow 且不写 orphan 错配账户
      long liqMailId = TradeModels.runImmediate(fx.db, conn -> {
        long id = MailService.deliverCurrencyMail(
            conn, 1L, "cash_exchange:buy:8802", "点券成交", "溢出点券", 0, 320L, 0L, "点券交易所", "CASH_EXCHANGE");
        var ledger = new UnifiedGameLedgerRepository(conn, 0xCB21, "partial:exchange:8802:2:1000:500");
        ledger.transfer("character:2", "escrow:mail:1:" + id, "DIA", 0L, 320L, 9230L, 320L);
        return id;
      });
      String liqSink = "escrow:mail:1:" + liqMailId;
      long orphanBefore = accountNet(fx, "system:orphan_escrow", "DIA", 0L);
      int count = TradeModels.runImmediate(fx.db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 1L));
      fx.check(count == 1, "清算 1 封未领 0xCB21 DIA 邮件");
      fx.check(accountNet(fx, liqSink, "DIA", 0L) == 0L, "清算后 0xCB21 escrow:mail DIA 净额归 0");
      fx.check(accountNet(fx, "system:orphan_escrow", "DIA", 0L) - orphanBefore == 320L,
          "清算后 system:orphan_escrow 增加 +320 DIA");
      fx.check(orphanMismatchCount(fx, "escrow:mail:orphan:1:" + liqMailId) == 0L,
          "清算未落入 escrow:mail:orphan:* 账户");
      assertBalanced(fx);
      return fx.checks();
    }
  }

  private static int testAuctionExpireAndCancelItemClaimAndLiquidation() throws Exception {
    try (var fx = new LedgerFixture()) {
      installMailTables(fx);
      String asset = "ITEM:" + LedgerFixture.MATERIAL;
      var mail = new MailService(fx.db);

      // 1) 拍卖到期退回（0x9E6C）领取：原 UID 恢复、2 条 0x3096 ITEM 分录、托管归 0
      fx.insert(1, 3, 0, 81001L, 1, 4);
      fx.check(fx.market(fx.marketA, 0x7373, "mat", 3, 0, 300L, 0, 4) == 0, "到期领件挂牌成功");
      fx.check(AuctionEscrow.expireListings(fx.db, 1_900_000_000L, 10) == 1, "到期退回 1 笔材料");
      long expMailId = fx.value("SELECT mail_id FROM mail_attachments WHERE item_uid=81001 AND state='HELD'");
      String expSink = "escrow:mail:1:" + expMailId;
      fx.check(accountNet(fx, expSink, asset, 81001L) == 4L, "到期退邮领取前托管持有 +4");
      mail.claim(1L, expMailId);
      StockIdentity.assertStack(fx.observer, 1L, 81001L, LedgerFixture.MATERIAL, 4);
      fx.check(accountNet(fx, expSink, asset, 81001L) == 0L, "到期退邮领取后托管归 0");
      fx.check(claimEntryCount(fx, expSink, asset) == 2L, "到期退邮领取新增 2 条 0x3096 ITEM 分录");

      // 2) 满包撤单退邮（0x9E6C, auction:release:*）领取：原 UID 恢复、托管归 0
      long cancelMailId = TradeModels.runImmediate(fx.db, conn -> {
        var spec = new EscrowedItemSpec(
            81002L, 81002L, LedgerFixture.MATERIAL, 1L, "MIDDLE", 80.25, 3, 0, null, 3, 1);
        long id = MailService.deliverEscrowedItem(
            conn, 1L, "auction:escrow-cancel:901", "拍卖取消退回", "满包退邮", 0, 0L, 0L, "拍卖行", "AUCTION", spec);
        var ledger = new UnifiedGameLedgerRepository(conn, 0x9E6C, "auction:release:901:3");
        ledger.transfer("auction:901", "escrow:mail:1:" + id, asset, 81002L, 3L, 0L, 3L);
        return id;
      });
      String cancelSink = "escrow:mail:1:" + cancelMailId;
      mail.claim(1L, cancelMailId);
      StockIdentity.assertStack(fx.observer, 1L, 81002L, LedgerFixture.MATERIAL, 3);
      fx.check(accountNet(fx, cancelSink, asset, 81002L) == 0L, "满包撤单退邮领取后托管归 0");
      fx.check(claimEntryCount(fx, cancelSink, asset) == 2L, "满包撤单退邮领取新增 2 条 0x3096 ITEM 分录");

      // 3) 拍卖到期退回未领邮件清算：经 forfeited 转入 system:orphan_escrow
      fx.insert(1, 3, 2, 81003L, 1, 2);
      fx.check(fx.market(fx.marketA, 0x7373, "mat", 3, 2, 300L, 0, 2) == 0, "到期清算挂牌成功");
      fx.check(AuctionEscrow.expireListings(fx.db, 1_900_000_000L, 10) == 1, "到期退回待清算材料");
      long liqMailId = fx.value("SELECT mail_id FROM mail_attachments WHERE item_uid=81003 AND state='HELD'");
      String liqSink = "escrow:mail:1:" + liqMailId;
      long orphanBefore = accountNet(fx, "system:orphan_escrow", asset, 81003L);
      int count = TradeModels.runImmediate(fx.db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 1L));
      fx.check(count == 1, "清算 1 封未领拍卖退邮");
      fx.check(accountNet(fx, liqSink, asset, 81003L) == 0L, "清算后拍卖退邮托管归 0");
      fx.check(accountNet(fx, "system:orphan_escrow", asset, 81003L) - orphanBefore == 2L,
          "清算后 system:orphan_escrow 增加 +2 道具");
      fx.check(orphanMismatchCount(fx, "escrow:mail:orphan:1:" + liqMailId) == 0L,
          "清算未写入 escrow:mail:orphan:*");
      assertBalanced(fx);
      return fx.checks();
    }
  }

  private static int testOpcodeAgnosticAndMultiLegAggregation() throws Exception {
    try (var fx = new LedgerFixture()) {
      installMailTables(fx);
      String asset = "ITEM:" + LedgerFixture.MATERIAL;
      long uid = 82001L;
      var spec = new EscrowedItemSpec(uid, uid, LedgerFixture.MATERIAL, 1L, "MIDDLE", 80.25, 6, 0, null, 3, 0);
      try (Connection conn = fx.db.open()) {
        long mailId = 7001L;
        String sink = "escrow:mail:1:" + mailId;
        // 使用未在白名单枚举过的未来 opcode (0x7F01) 与受信任业务域前缀，并跨两笔分录聚合 GOLD
        var tx1 = new UnifiedGameLedgerRepository(conn, 0x7F01, "cash_exchange:future:7001:a");
        tx1.transfer("exchange:500", sink, "GOLD", 0L, 400L, 200L, 400L);
        tx1.transfer("character:2", sink, "DIA", 0L, 150L, 9850L, 150L);
        var tx2 = new UnifiedGameLedgerRepository(conn, 0x7F02, "auction:future:7001:b");
        tx2.transfer("betting:round:9", sink, "GOLD", 0L, 200L, 0L, 600L);
        tx2.transfer("auction:501", sink, asset, uid, 6L, 0L, 6L);

        var msg = new Message(mailId, "未来系统邮件", "多资产聚合", 1L, 600, LedgerFixture.MATERIAL, 6, false, false);
        BookedEscrow booked = OrdinaryMailJournal.bookedEscrow(conn, 1L, msg, 150L, List.of(spec));
        fx.check(booked != null && booked.gold() == 600 && booked.dia() == 150L && booked.items().size() == 1,
            "未知 opcode + 受信任业务域前缀的多资产聚合应正确构建 BookedEscrow");
        OrdinaryMailJournal.claimed(conn, 1L, msg, booked, 1_000_600L, 10_150L);
        fx.check(accountNet(fx, sink, "GOLD", 0L) == 0L, "多笔 GOLD 聚合核销后净额归 0");
        fx.check(accountNet(fx, sink, "DIA", 0L) == 0L, "DIA 核销后净额归 0");
        fx.check(accountNet(fx, sink, asset, uid) == 0L, "ITEM 核销后净额归 0");
        expectInvalid(() -> OrdinaryMailJournal.bookedEscrow(conn, 1L, msg, 150L, List.of(spec)), fx,
            "已核销多资产托管邮件重放必须被拒绝");
      }
      assertBalanced(fx);
      return fx.checks();
    }
  }

  private static int testUnbookedAndAntiForgeryRejections() throws Exception {
    try (var fx = new LedgerFixture()) {
      installMailTables(fx);
      var mail = new MailService(fx.db);

      // 1) 未入账普通系统邮件正常放行且不写托管分录
      long beforeRows = fx.value("SELECT COUNT(*) FROM economy_double_entry_journal");
      long plainId = TradeModels.runImmediate(fx.db, conn -> MailService.deliverCurrencyMail(
          conn, 1L, "sys:plain:1", "系统奖励", "无托管", 50, 25L, 0L, "系统", "SYSTEM"));
      mail.claimDetailed(1L, plainId);
      fx.check(fx.value("SELECT COUNT(*) FROM economy_double_entry_journal") == beforeRows,
          "未入账系统邮件领取不写复式分录");

      // 2) 伪造 request_key 被拒绝并回滚钱包
      long forgedId = TradeModels.runImmediate(fx.db, conn -> {
        long id = MailService.deliverCurrencyMail(
            conn, 1L, "sys:forged-key:1", "伪造", "伪造key", 300, 0L, 0L, "系统", "SYSTEM");
        new UnifiedGameLedgerRepository(conn, 0x057A, "bad:escrow:" + id)
            .transfer("exchange:999", "escrow:mail:1:" + id, "GOLD", 0L, 300L, 0L, 300L);
        return id;
      });
      long goldBefore = fx.value("SELECT gold FROM game_character WHERE id=1");
      expectInvalid(() -> mail.claimDetailed(1L, forgedId), fx, "伪造 request_key 拒绝领件");
      fx.check(fx.value("SELECT gold FROM game_character WHERE id=1") == goldBefore, "伪造 key 回滚金币");

      // 3) 托管金额与邮件载荷不一致被拒绝并回滚
      long mismatchId = TradeModels.runImmediate(fx.db, conn -> {
        long id = MailService.deliverCurrencyMail(
            conn, 1L, "sys:tampered:1", "篡改", "金额不符", 0, 500L, 0L, "系统", "SYSTEM");
        new UnifiedGameLedgerRepository(conn, 0xCB21, "cash_exchange:tampered:" + id)
            .transfer("character:2", "escrow:mail:1:" + id, "DIA", 0L, 400L, 9600L, 400L);
        return id;
      });
      long diaBefore = fx.value("SELECT dia FROM game_character WHERE id=1");
      expectInvalid(() -> mail.claimDetailed(1L, mismatchId), fx, "托管 DIA 与邮件不符拒绝领件");
      fx.check(fx.value("SELECT dia FROM game_character WHERE id=1") == diaBefore, "金额不符回滚 DIA");

      // 4) 收件人自转被拒绝
      long selfId = TradeModels.runImmediate(fx.db, conn -> {
        long id = MailService.deliverCurrencyMail(
            conn, 1L, "sys:self:1", "自转", "自转", 0, 100L, 0L, "系统", "SYSTEM");
        new UnifiedGameLedgerRepository(conn, 0xCB21, "cash_exchange:self:" + id)
            .transfer("character:1", "escrow:mail:1:" + id, "DIA", 0L, 100L, 9900L, 100L);
        return id;
      });
      expectInvalid(() -> mail.claimDetailed(1L, selfId), fx, "收件人自转凭证拒绝领件");
      assertBalanced(fx);
      return fx.checks();
    }
  }

  private static long accountNet(LedgerFixture fx, String account, String asset, long uid) throws SQLException {
    try (Connection conn = fx.db.open();
        PreparedStatement ps = conn.prepareStatement("""
            SELECT COALESCE(SUM(
              CASE WHEN sink_account=? AND side=1 THEN delta_amount
                   WHEN source_account=? AND side=-1 THEN delta_amount
                   ELSE 0 END), 0)
              FROM economy_double_entry_journal
             WHERE asset_type=? AND item_uid=?
            """)) {
      ps.setString(1, account);
      ps.setString(2, account);
      ps.setString(3, asset);
      ps.setLong(4, uid);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long claimEntryCount(LedgerFixture fx, String sourceAccount, String asset) throws SQLException {
    return fx.value("""
        SELECT COUNT(*) FROM economy_double_entry_journal j
          JOIN economy_ledger_tx t ON t.tx_id=j.tx_id
         WHERE t.reason_opcode=12438 AND j.source_account=? AND j.asset_type=?
        """, sourceAccount, asset);
  }

  private static long orphanMismatchCount(LedgerFixture fx, String orphanAccount) throws SQLException {
    return fx.value(
        "SELECT COUNT(*) FROM economy_double_entry_journal WHERE source_account=?", orphanAccount);
  }

  private static void assertBalanced(LedgerFixture fx) throws SQLException {
    long unbalanced = fx.value("""
        SELECT COUNT(*) FROM (
          SELECT tx_id, pair_no FROM economy_double_entry_journal
           GROUP BY tx_id, pair_no HAVING COUNT(*)<>2 OR SUM(delta_amount)<>0
        )
        """);
    fx.check(unbalanced == 0L, "全账本复式分录借贷严格平衡");
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectInvalid(ThrowingAction action, LedgerFixture fx, String label) throws Exception {
    try {
      action.run();
    } catch (SQLException expected) {
      fx.check(EXPECTED_ERR.equals(expected.getMessage()), label);
      return;
    }
    throw new AssertionError("Expected SQLException but succeeded: " + label);
  }
}
