// 【模块职责】验证 OrdinaryMailJournal 识别 0x9E6C 拍卖退件与 0xCB21 点券结算邮件并清零托管余额。
// 【上游入口与下游输出】直接驱动 LedgerSchema、UnifiedGameLedgerRepository 与 OrdinaryMailJournal，核对复式账本净余额。
// 【线程模型与不变量】单测独占 /tmp 临时 SQLite；已入账系统退邮领取后 escrow:mail:* 净余额归 0，未入账历史邮件返回 null。
// 【安全修改指南】通过 javac 与 java -Djfzr.economy.unifiedLedger=true 运行本测试，不修改 MailService/MailEscrow/P12CashExchange。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.economy.MailService.Message;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.zenith.OrdinaryMailJournal;
import org.jfzr.economy.zenith.OrdinaryMailJournal.BookedEscrow;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

public final class L135OrdinaryMailEscrowOrphanTest {
  private static int checks;

  private L135OrdinaryMailEscrowOrphanTest() {}

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l135-mail-escrow-", ".db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      try (var st = conn.createStatement()) {
        st.execute("PRAGMA foreign_keys = ON");
      }
      testAuctionReturnItemMailCleared(conn);
      testCashExchangeDiaOverflowMailCleared(conn);
      testCashExchangeEscrowCashSourceCleared(conn);
      testLegacyGoldSystemMailStillRecognized(conn);
      testBettingRewardOpcode0xAB57Cleared(conn);
      testBettingRewardLegacyOpcode0xA89CCleared(conn);
      testBettingRewardForgedAssetOrSourceRejected(conn);
      testUnbookedLegacyAndGmMailReturnNull(conn);
      testInvalidOpcodeSourceOrMismatchRejected(conn);
      assertDoubleEntryBalanced(conn);
    } finally {
      Files.deleteIfExists(dbFile);
    }
    System.out.printf("PASS L135OrdinaryMailEscrowOrphanTest checks=%d%n", checks);
  }

  private static void testAuctionReturnItemMailCleared(Connection conn) throws SQLException {
    long owner = 101L;
    long mailId = 1001L;
    long itemUid = 900001L;
    String itemId = "Material_Accessory_01";
    String sink = "escrow:mail:" + owner + ":" + mailId;
    var ledger = new UnifiedGameLedgerRepository(conn, 0x9E6C, "auction:expire:55:5");
    ledger.transfer("auction:55", sink, UnifiedGameLedgerRepository.item(itemId), itemUid, 5, 0, 5);

    Message mail = mailRow(mailId, 0, itemId, 5);
    List<EscrowedItemSpec> held = List.of(itemSpec(itemUid, itemId, 5));
    BookedEscrow booked = OrdinaryMailJournal.bookedEscrow(conn, owner, mail, 0L, held);
    check(booked != null, "0x9E6C 拍卖退件应返回非空 BookedEscrow");
    check(sink.equals(booked.account()), "0x9E6C 托管账户匹配");
    check(booked.gold() == 0 && booked.dia() == 0L, "0x9E6C 退件无金币与点券");
    check(booked.items().size() == 1, "0x9E6C 退件包含 1 条物品凭证");
    check(("ITEM:" + itemId).equals(booked.items().getFirst().asset())
        && booked.items().getFirst().itemUid() == itemUid
        && booked.items().getFirst().units() == 5, "0x9E6C 物品资产、UID 与数量精确一致");

    OrdinaryMailJournal.claimed(conn, owner, mail, booked, 0L, 0L);
    check(netEscrowBalance(conn, sink) == 0L, "0x9E6C 领取后 escrow:mail:* 净余额严格归 0");
    expectReject(() -> OrdinaryMailJournal.bookedEscrow(conn, owner, mail, 0L, held),
        "0x9E6C 领取后存在出账分录，重复校验应拒绝");
  }

  private static void testCashExchangeDiaOverflowMailCleared(Connection conn) throws SQLException {
    long seller = 201L;
    long buyer = 202L;
    long mailId = 2001L;
    long diaAmount = 350L;
    String sink = "escrow:mail:" + seller + ":" + mailId;
    // 复现 P12CashExchange.settleBuySellerDiaToMailInTx：pair_no=1 转金币，pair_no=2 转 DIA 到邮件托管
    var ledger = new UnifiedGameLedgerRepository(conn, 0xCB21, "settle:exchange:88");
    ledger.transfer("exchange:88", UnifiedGameLedgerRepository.player(buyer), "GOLD", 0L, 3500L, 0L, 3500L);
    ledger.transfer(UnifiedGameLedgerRepository.player(buyer), sink, "DIA", 0L, diaAmount, 650L, diaAmount);

    Message mail = mailRow(mailId, 0, "", 0);
    BookedEscrow booked = OrdinaryMailJournal.bookedEscrow(conn, seller, mail, diaAmount, List.of());
    check(booked != null, "0xCB21 点券溢出退邮应返回非空 BookedEscrow");
    check(sink.equals(booked.account()), "0xCB21 托管账户匹配");
    check(booked.gold() == 0 && booked.dia() == diaAmount && booked.items().isEmpty(),
        "0xCB21 BookedEscrow 仅含精确 DIA 金额");

    OrdinaryMailJournal.claimed(conn, seller, mail, booked, 0L, 1_000L + diaAmount);
    check(netEscrowBalance(conn, sink) == 0L, "0xCB21 领取后 escrow:mail:* 净余额严格归 0");
    expectReject(() -> OrdinaryMailJournal.bookedEscrow(conn, seller, mail, diaAmount, List.of()),
        "0xCB21 领取后存在出账分录，重复校验应拒绝");
  }

  private static void testCashExchangeEscrowCashSourceCleared(Connection conn) throws SQLException {
    long owner = 203L;
    long mailId = 2002L;
    String sink = "escrow:mail:" + owner + ":" + mailId;
    var ledger = new UnifiedGameLedgerRepository(conn, 0xCB21, "settle:cash-escrow:99");
    ledger.transfer("escrow:cash:99", sink, "GOLD", 0L, 800L, 0L, 800L);
    ledger.transfer("escrow:cash:99", sink, "DIA", 0L, 120L, 0L, 120L);

    Message mail = mailRow(mailId, 800, "", 0);
    BookedEscrow booked = OrdinaryMailJournal.bookedEscrow(conn, owner, mail, 120L, List.of());
    check(booked != null && booked.gold() == 800 && booked.dia() == 120L && booked.items().isEmpty(),
        "0xCB21 escrow:cash:* 转入的 GOLD/DIA 均应识别");

    OrdinaryMailJournal.claimed(conn, owner, mail, booked, 800L, 120L);
    check(netEscrowBalance(conn, sink) == 0L, "escrow:cash:* 领取后净余额严格归 0");
  }

  private static void testLegacyGoldSystemMailStillRecognized(Connection conn) throws SQLException {
    long seller = 301L;
    long buyer = 302L;
    long mailId = 3001L;
    String sink = "escrow:mail:" + seller + ":" + mailId;
    var ledger = new UnifiedGameLedgerRepository(conn, 0x3356, "auction:proceeds:301");
    ledger.transfer(UnifiedGameLedgerRepository.player(buyer), sink, "GOLD", 0L, 950L, 50L, 950L);

    Message mail = mailRow(mailId, 950, "", 0);
    BookedEscrow booked = OrdinaryMailJournal.bookedEscrow(conn, seller, mail, 0L, List.of());
    check(booked != null && booked.gold() == 950 && booked.dia() == 0L && booked.items().isEmpty(),
        "原有 0x3356 金币兜底邮件仍正常识别");
    OrdinaryMailJournal.claimed(conn, seller, mail, booked, 950L, 0L);
    check(netEscrowBalance(conn, sink) == 0L, "原有 0x3356 领取后净余额归 0");
  }

  private static void testBettingRewardOpcode0xAB57Cleared(Connection conn) throws SQLException {
    long winner = 311L;
    long mailId = 3101L;
    int payout = 3000;
    String sink = "escrow:mail:" + winner + ":" + mailId;
    var ledger = new UnifiedGameLedgerRepository(conn, 0xAB57, "bet:payout:7303:311");
    ledger.transfer("betting:round:7303", sink, "GOLD", 0L, payout, 0L, payout);

    Message mail = mailRow(mailId, payout, "", 0);
    BookedEscrow booked = OrdinaryMailJournal.bookedEscrow(conn, winner, mail, 0L, List.of());
    check(booked != null && sink.equals(booked.account())
        && booked.gold() == payout && booked.dia() == 0L && booked.items().isEmpty(),
        "0xAB57 竞猜溢出派奖邮件应返回有效 GOLD 凭证");

    OrdinaryMailJournal.claimed(conn, winner, mail, booked, payout, 0L);
    check(netEscrowBalance(conn, sink) == 0L, "0xAB57 竞猜邮件领取后 escrow:mail:* 净余额严格归 0");
    expectReject(() -> OrdinaryMailJournal.bookedEscrow(conn, winner, mail, 0L, List.of()),
        "0xAB57 领取后重复校验应拒绝");
  }

  private static void testBettingRewardLegacyOpcode0xA89CCleared(Connection conn) throws SQLException {
    long winner = 312L;
    long mailId = 3102L;
    int payout = 2500;
    String sink = "escrow:mail:" + winner + ":" + mailId;
    var ledger = new UnifiedGameLedgerRepository(conn, 0xA89C, "bet:payout:legacy:7304:312");
    ledger.transfer("betting:round:7304", sink, "GOLD", 0L, payout, 0L, payout);

    Message mail = mailRow(mailId, payout, "", 0);
    BookedEscrow booked = OrdinaryMailJournal.bookedEscrow(conn, winner, mail, 0L, List.of());
    check(booked != null && sink.equals(booked.account())
        && booked.gold() == payout && booked.dia() == 0L && booked.items().isEmpty(),
        "历史 0xA89C 竞猜派奖邮件应保持向后兼容");

    OrdinaryMailJournal.claimed(conn, winner, mail, booked, payout, 0L);
    check(netEscrowBalance(conn, sink) == 0L, "历史 0xA89C 竞猜邮件领取后 escrow:mail:* 净余额严格归 0");
    expectReject(() -> OrdinaryMailJournal.bookedEscrow(conn, winner, mail, 0L, List.of()),
        "历史 0xA89C 领取后重复校验应拒绝");
  }

  private static void testBettingRewardForgedAssetOrSourceRejected(Connection conn) throws SQLException {
    long owner = 313L;
    String itemId = "Material_Accessory_01";

    String forgedDiaSink = "escrow:mail:" + owner + ":3103";
    new UnifiedGameLedgerRepository(conn, 0xAB57, "bad:ab57:dia")
        .transfer("betting:round:7305", forgedDiaSink, "DIA", 0L, 100L, 0L, 100L);
    expectReject(() -> OrdinaryMailJournal.bookedEscrow(
        conn, owner, mailRow(3103L, 0, "", 0), 100L, List.of()),
        "0xAB57 携带 DIA 资产应拒绝");

    String forgedItemSink = "escrow:mail:" + owner + ":3104";
    new UnifiedGameLedgerRepository(conn, 0xAB57, "bad:ab57:item")
        .transfer("betting:round:7305", forgedItemSink, "ITEM:" + itemId, 903104L, 1, 0, 1);
    expectReject(() -> OrdinaryMailJournal.bookedEscrow(
        conn, owner, mailRow(3104L, 0, itemId, 1), 0L, List.of(itemSpec(903104L, itemId, 1))),
        "0xAB57 携带 ITEM:* 资产应拒绝");

    String forgedCharSourceSink = "escrow:mail:" + owner + ":3105";
    new UnifiedGameLedgerRepository(conn, 0xAB57, "bad:ab57:char-source")
        .transfer("character:314", forgedCharSourceSink, "GOLD", 0L, 500L, 0L, 500L);
    expectReject(() -> OrdinaryMailJournal.bookedEscrow(
        conn, owner, mailRow(3105L, 500, "", 0), 0L, List.of()),
        "0xAB57 非 betting:round:* (character:*) 来源应拒绝");

    String forgedSystemSourceSink = "escrow:mail:" + owner + ":3106";
    new UnifiedGameLedgerRepository(conn, 0xAB57, "bad:ab57:system-source")
        .transfer("system:betting", forgedSystemSourceSink, "GOLD", 0L, 500L, 0L, 500L);
    expectReject(() -> OrdinaryMailJournal.bookedEscrow(
        conn, owner, mailRow(3106L, 500, "", 0), 0L, List.of()),
        "0xAB57 非 betting:round:* (system:*) 来源应拒绝");

    String forgedLegacyDiaSink = "escrow:mail:" + owner + ":3107";
    new UnifiedGameLedgerRepository(conn, 0xA89C, "bad:a89c:dia")
        .transfer("betting:round:7305", forgedLegacyDiaSink, "DIA", 0L, 100L, 0L, 100L);
    expectReject(() -> OrdinaryMailJournal.bookedEscrow(
        conn, owner, mailRow(3107L, 0, "", 0), 100L, List.of()),
        "0xA89C 携带 DIA 资产应拒绝");
  }

  private static void testUnbookedLegacyAndGmMailReturnNull(Connection conn) throws SQLException {
    long owner = 401L;
    Message gmGold = mailRow(4001L, 500, "", 0);
    check(OrdinaryMailJournal.bookedEscrow(conn, owner, gmGold, 0L, List.of()) == null,
        "未入账历史金币系统邮件返回 null");

    Message gmDia = mailRow(4002L, 0, "", 0);
    check(OrdinaryMailJournal.bookedEscrow(conn, owner, gmDia, 200L, List.of()) == null,
        "未入账 GM 点券补偿邮件返回 null");

    String itemId = "Material_Accessory_01";
    Message gmItem = mailRow(4003L, 0, itemId, 3);
    check(OrdinaryMailJournal.bookedEscrow(conn, owner, gmItem, 0L, List.of(itemSpec(900403L, itemId, 3))) == null,
        "未入账 GM 物品补偿邮件返回 null");
  }

  private static void testInvalidOpcodeSourceOrMismatchRejected(Connection conn) throws SQLException {
    long owner = 501L;
    // 1) 0x9E6C 只能是 auction:* 来源且资产为 ITEM:*
    String badAssetSink = "escrow:mail:" + owner + ":5001";
    new UnifiedGameLedgerRepository(conn, 0x9E6C, "bad:9e6c:gold")
        .transfer("auction:10", badAssetSink, "GOLD", 0L, 100L, 0L, 100L);
    expectReject(() -> OrdinaryMailJournal.bookedEscrow(
        conn, owner, mailRow(5001L, 100, "", 0), 0L, List.of()), "0x9E6C 非 ITEM 资产应拒绝");

    String badSourceSink = "escrow:mail:" + owner + ":5002";
    String itemId = "Material_Accessory_01";
    new UnifiedGameLedgerRepository(conn, 0x9E6C, "bad:9e6c:source")
        .transfer("character:502", badSourceSink, "ITEM:" + itemId, 900502L, 2, 0, 2);
    expectReject(() -> OrdinaryMailJournal.bookedEscrow(
        conn, owner, mailRow(5002L, 0, itemId, 2), 0L, List.of(itemSpec(900502L, itemId, 2))),
        "0x9E6C 非 auction:* 来源应拒绝");

    // 2) 0xCB21 拒绝 ITEM:* 以及收件人自转
    String badCbItemSink = "escrow:mail:" + owner + ":5003";
    new UnifiedGameLedgerRepository(conn, 0xCB21, "bad:cb21:item")
        .transfer("character:502", badCbItemSink, "ITEM:" + itemId, 900503L, 1, 0, 1);
    expectReject(() -> OrdinaryMailJournal.bookedEscrow(
        conn, owner, mailRow(5003L, 0, itemId, 1), 0L, List.of(itemSpec(900503L, itemId, 1))),
        "0xCB21 携带 ITEM:* 资产应拒绝");

    String selfCbSink = "escrow:mail:" + owner + ":5004";
    new UnifiedGameLedgerRepository(conn, 0xCB21, "bad:cb21:self")
        .transfer(UnifiedGameLedgerRepository.player(owner), selfCbSink, "DIA", 0L, 50L, 10L, 50L);
    expectReject(() -> OrdinaryMailJournal.bookedEscrow(
        conn, owner, mailRow(5004L, 0, "", 0), 50L, List.of()), "0xCB21 收件人自转应拒绝");

    // 3) 邮件附件与账本不严格一致（多附件或数量不符）应拒绝
    String mismatchSink = "escrow:mail:" + owner + ":5005";
    new UnifiedGameLedgerRepository(conn, 0x9E6C, "bad:9e6c:mismatch")
        .transfer("auction:11", mismatchSink, "ITEM:" + itemId, 900505L, 5, 0, 5);
    expectReject(() -> OrdinaryMailJournal.bookedEscrow(
        conn, owner, mailRow(5005L, 0, itemId, 5), 0L,
        List.of(itemSpec(900505L, itemId, 5), itemSpec(900506L, itemId, 1))),
        "邮件附件多于账本贷记集合应拒绝");
  }

  private static Message mailRow(long id, int gold, String item, int count) {
    return new Message(id, "系统邮件", "内容", 1L, gold, item, count, false, false);
  }

  private static EscrowedItemSpec itemSpec(long uid, String itemId, int count) {
    return new EscrowedItemSpec(uid, uid, itemId, 1L, "COMMON", 100.0, count, 0, null, 3, 0);
  }

  private static long netEscrowBalance(Connection conn, String account) throws SQLException {
    String sql = """
        SELECT coalesce(sum(
          CASE
            WHEN sink_account=? AND side=1 THEN delta_amount
            WHEN source_account=? AND side=-1 THEN delta_amount
            ELSE 0
          END
        ), 0) FROM economy_double_entry_journal
        WHERE sink_account=? OR source_account=?
        """;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, account);
      ps.setString(2, account);
      ps.setString(3, account);
      ps.setString(4, account);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "查询托管净余额应返回一行");
        return rs.getLong(1);
      }
    }
  }

  private static void assertDoubleEntryBalanced(Connection conn) throws SQLException {
    String sql = """
        SELECT count(*) FROM (
          SELECT tx_id, pair_no FROM economy_double_entry_journal
          GROUP BY tx_id, pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0
        )
        """;
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      check(rs.next() && rs.getLong(1) == 0L, "所有复式分录借贷严格守恒");
    }
  }

  private interface SqlAction {
    void run() throws SQLException;
  }

  private static void expectReject(SqlAction action, String label) {
    try {
      action.run();
    } catch (SQLException expected) {
      check(true, label);
      return;
    }
    throw new AssertionError("Expected SQLException but succeeded: " + label);
  }

  private static void check(boolean condition, String label) {
    checks++;
    if (!condition) {
      throw new AssertionError("L135OrdinaryMailEscrowOrphanTest failed: " + label);
    }
  }
}
