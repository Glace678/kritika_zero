/* 【模块职责】确定性验证 L007 满钱包竞猜派彩与流局退款邮件托管操作码对齐 0xA89C、领奖删信与角色删号清算闭环。
 * 【上游入口与下游输出】在隔离临时 SQLite 上驱动 L007BettingConservationEngine、L007BettingLifecycleEngine、MailService 与 MailEscrow。
 * 【线程模型与不变量】单测独占临时库与真实事务；验证直接入钱包保持 0xAB57，邮件回退写入 0xA89C，总账守恒误差为 0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.expansion.L007BettingMailEscrowRegressionTest 运行。
 */

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.MailService;
import org.jfzr.economy.MailService.Claim;
import org.jfzr.economy.MailService.Message;
import org.jfzr.expansion.l007.L007BettingAuditPatrol;
import org.jfzr.expansion.l007.L007BettingAuditPatrol.AuditPatrolReport;
import org.jfzr.expansion.l007.L007BettingConservationEngine;
import org.jfzr.expansion.l007.L007BettingConservationEngine.ClaimOutcome;
import org.jfzr.expansion.l007.L007BettingLifecycleEngine;
import org.jfzr.expansion.l007.L007BettingOddsAndOptionGuard;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L073_BettingEscrowGuard;
import org.jfzr.session.Session;

/**
 * Deterministic SQLite regression for L007 full-wallet betting mail escrow alignment (0xA89C).
 *
 * <p>Read-only external boundaries (outside L007 write-lock scope, intentionally untouched):
 * <ul>
 *   <li>Legacy {@code P12EconomyService.disburseBettingPayoutByMailInTx} still books {@code 0xAB57}.</li>
 *   <li>{@code MailService.deliverEscrowedItem} soft-deleted character whitelist only permits
 *       {@code AUCTION}/{@code CASH_EXCHANGE}/{@code TRADE} and excludes {@code BETTING}/{@code BETTING_VOID}.</li>
 * </ul>
 */
public final class L007BettingMailEscrowRegressionTest {
  private static final int EXPECTED_MAIL_OPCODE =
      L073_BettingEscrowGuard.ORDINARY_MAIL_BETTING_SETTLEMENT_OPCODE;
  private static int assertions;

  private L007BettingMailEscrowRegressionTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    verifyConservationPayoutMailClaimDeleteAndLiquidation();
    verifyLifecycleVoidRefundMailClaimDeleteAndLiquidation();
    verifyDirectWalletPathsKeepLegacyOpcodeAndIdemKeys();
    System.out.println("L007_BETTING_MAIL_ESCROW_REGRESSION_TEST PASS assertions=" + assertions);
  }

  private static void verifyConservationPayoutMailClaimDeleteAndLiquidation() throws Exception {
    try (Fixture fx = new Fixture("l007-mail-payout-")) {
      int roundId = 7101;
      L007BettingConservationEngine.openRound(
          fx.dao, roundId, System.currentTimeMillis() + 60_000L, 0, 1_000_000L, List.of(1, 2));
      // Char 101 & 102 win on option 1 (500 each), Char 103 loses on option 2 (1000) -> payout 1000 each
      L007BettingConservationEngine.placeBet(fx.dao, 101, roundId, 1, 500L);
      L007BettingConservationEngine.placeBet(fx.dao, 102, roundId, 1, 500L);
      L007BettingConservationEngine.placeBet(fx.dao, 103, roundId, 2, 1000L);
      L007BettingConservationEngine.settleRound(fx.dao, roundId, 1, "TeamWin", 1_000_000L);

      // Push both winners near Integer.MAX_VALUE to trigger overflow mail fallback
      long nearCap = (long) Integer.MAX_VALUE - 100L;
      fx.setGold(101, nearCap);
      fx.setGold(102, nearCap);

      ClaimOutcome c101 = L007BettingConservationEngine.claimRoundOutcome(fx.dao, roundId, 101);
      ClaimOutcome c102 = L007BettingConservationEngine.claimRoundOutcome(fx.dao, roundId, 102);
      check(c101.usedMailFallback() && c101.paidGold() == 1000L, "char 101 payout used mail fallback");
      check(c102.usedMailFallback() && c102.paidGold() == 1000L, "char 102 payout used mail fallback");
      check(fx.goldOf(101) == nearCap && fx.goldOf(102) == nearCap, "full wallets unchanged before mail claim");

      check(
          fx.queryLong(
                  "SELECT reason_opcode FROM economy_ledger_tx WHERE request_key = ?",
                  "l007:bet:payout:" + roundId + ":101")
              == EXPECTED_MAIL_OPCODE,
          "char 101 payout mail ledger tx booked with 0xA89C");
      check(
          fx.queryLong(
                  "SELECT reason_opcode FROM economy_ledger_tx WHERE request_key = ?",
                  "l007:bet:payout:" + roundId + ":102")
              == EXPECTED_MAIL_OPCODE,
          "char 102 payout mail ledger tx booked with 0xA89C");

      AuditPatrolReport patrol = L007BettingAuditPatrol.runPatrol(fx.dao);
      check(patrol.passed() && patrol.violations() == 0, "conservation patrol passes with 0 error");
      check(
          patrol.roundAudits().get(0).conservationError() == 0L
              && patrol.roundAudits().get(0).roundAccountNet() == 0L,
          "round pool drained to 0 with 0 conservation error");

      // Char 101: unclaimed mail cannot be deleted; after freeing wallet space, claim + remove succeed
      List<Message> mails101 = fx.mailService.list(101L);
      check(mails101.size() == 1 && mails101.get(0).gold() == 1000, "char 101 received 1000g BETTING mail");
      long mailId101 = mails101.get(0).id();
      check(
          "BETTING".equals(fx.queryString("SELECT mail_kind FROM mail_currency_meta WHERE mail_id = ?", mailId101)),
          "payout mail_kind is BETTING");
      expectRemoveRejected(fx.mailService, 101L, mailId101, "unclaimed payout mail cannot be deleted");

      fx.setGold(101, 5000L);
      Claim claimed101 = fx.mailService.claim(101L, mailId101);
      check(claimed101.wallet() == 6000L && fx.goldOf(101) == 6000L, "char 101 claimed 1000g via MailService");
      check(
          fx.accountNetBalance("escrow:mail:101:" + mailId101) == 0L,
          "char 101 mail escrow account settled to 0 after claim");
      fx.mailService.remove(101L, mailId101);
      check(fx.mailService.list(101L).isEmpty(), "char 101 deleted claimed payout mail");

      // Char 102: character deletion liquidation via MailEscrow succeeds without SQLException
      List<Message> mails102 = fx.mailService.list(102L);
      check(mails102.size() == 1 && mails102.get(0).gold() == 1000, "char 102 has unclaimed payout mail");
      long mailId102 = mails102.get(0).id();
      int liquidated = fx.liquidateUnclaimedMail(102L);
      check(liquidated == 1, "char 102 character deletion liquidated 1 unclaimed payout mail");
      check(fx.mailService.list(102L).isEmpty(), "char 102 mail marked deleted after liquidation");
      check(
          fx.accountNetBalance("escrow:mail:102:" + mailId102) == 0L,
          "char 102 mail escrow account settled to 0 after liquidation");
    }
  }

  private static void verifyLifecycleVoidRefundMailClaimDeleteAndLiquidation() throws Exception {
    try (Fixture fx = new Fixture("l007-mail-void-")) {
      int roundId = 7202;
      Session alice = makeSession(101, 1L, "Alice");
      Session bob = makeSession(102, 2L, "Bob");
      try (L007BettingLifecycleEngine engine = new L007BettingLifecycleEngine(fx.dao, (c, p) -> {})) {
        long now = System.currentTimeMillis();
        check(engine.openRound(roundId, now, now + 60_000L, 500), "openRound 7202 succeeds");
        placeP12Bet(fx.db, alice, 1, 1500);
        placeP12Bet(fx.db, bob, 2, 2500);
        check(engine.voidRound(roundId, "MATCH_CANCELLED", now + 1000L).transitioned(), "round 7202 voided");

        long nearCap = (long) Integer.MAX_VALUE - 50L;
        fx.setGold(101, nearCap);
        fx.setGold(102, nearCap);

        long aliceRefund = engine.claimVoidRefund(roundId, 101, now + 2000L);
        check(aliceRefund == 1500L, "Alice void refund amount is 1500");
        Map<Integer, Long> swept = engine.refundAllVoidTickets(roundId, now + 3000L);
        check(swept.equals(Map.of(102, 2500L)), "Bob void refund swept for 2500");

        check(
            fx.queryLong(
                    "SELECT reason_opcode FROM economy_ledger_tx WHERE request_key = ?",
                    L007BettingLifecycleEngine.voidRefundIdemKey(roundId, 101))
                == EXPECTED_MAIL_OPCODE,
            "Alice void refund mail tx booked with 0xA89C");
        check(
            fx.queryLong(
                    "SELECT reason_opcode FROM economy_ledger_tx WHERE request_key = ?",
                    L007BettingLifecycleEngine.voidRefundIdemKey(roundId, 102))
                == EXPECTED_MAIL_OPCODE,
            "Bob void refund mail tx booked with 0xA89C");
        check(fx.accountNetBalance("betting:round:" + roundId) == 0L, "void round pool drained to 0");

        // Alice frees wallet space -> claims BETTING_VOID mail -> deletes mail
        List<Message> aliceMails = fx.mailService.list(101L);
        check(aliceMails.size() == 1 && aliceMails.get(0).gold() == 1500, "Alice got 1500g BETTING_VOID mail");
        long aliceMailId = aliceMails.get(0).id();
        check(
            "BETTING_VOID"
                .equals(fx.queryString("SELECT mail_kind FROM mail_currency_meta WHERE mail_id = ?", aliceMailId)),
            "void refund mail_kind is BETTING_VOID");
        expectRemoveRejected(fx.mailService, 101L, aliceMailId, "unclaimed void mail cannot be deleted");

        fx.setGold(101, 2000L);
        Claim aliceClaim = fx.mailService.claim(101L, aliceMailId);
        check(aliceClaim.wallet() == 3500L && fx.goldOf(101) == 3500L, "Alice claimed 1500g void refund mail");
        check(
            fx.accountNetBalance("escrow:mail:101:" + aliceMailId) == 0L,
            "Alice void mail escrow settled to 0");
        fx.mailService.remove(101L, aliceMailId);
        check(fx.mailService.list(101L).isEmpty(), "Alice deleted claimed void mail");

        // Bob keeps mail unclaimed -> character deletion liquidation succeeds
        List<Message> bobMails = fx.mailService.list(102L);
        check(bobMails.size() == 1 && bobMails.get(0).gold() == 2500, "Bob has unclaimed 2500g void mail");
        long bobMailId = bobMails.get(0).id();
        int liquidated = fx.liquidateUnclaimedMail(102L);
        check(liquidated == 1, "Bob character deletion liquidated 1 unclaimed void mail");
        check(fx.mailService.list(102L).isEmpty(), "Bob void mail marked deleted after liquidation");
        check(
            fx.accountNetBalance("escrow:mail:102:" + bobMailId) == 0L,
            "Bob void mail escrow settled to 0 after liquidation");
      }
    }
  }

  private static void verifyDirectWalletPathsKeepLegacyOpcodeAndIdemKeys() throws Exception {
    try (Fixture fx = new Fixture("l007-direct-wallet-")) {
      // Direct payout path in L007BettingConservationEngine stays on 0xAB57
      int payoutRound = 7301;
      L007BettingConservationEngine.openRound(
          fx.dao, payoutRound, System.currentTimeMillis() + 60_000L, 0, 1_000_000L, List.of(1, 2));
      L007BettingConservationEngine.placeBet(fx.dao, 101, payoutRound, 1, 500L);
      L007BettingConservationEngine.placeBet(fx.dao, 102, payoutRound, 2, 500L);
      L007BettingConservationEngine.settleRound(fx.dao, payoutRound, 1, "DirectWin", 1_000_000L);
      ClaimOutcome directPayout = L007BettingConservationEngine.claimRoundOutcome(fx.dao, payoutRound, 101);
      check(!directPayout.usedMailFallback() && directPayout.paidGold() == 1000L, "direct payout bypassed mail");
      check(
          fx.queryLong(
                  "SELECT reason_opcode FROM economy_ledger_tx WHERE request_key = ?",
                  "l007:bet:payout:" + payoutRound + ":101")
              == P12EconomyService.OP_BETTING_REWARD,
          "direct payout keeps 0xAB57 opcode and idem key");

      // Direct void refund path in L007BettingLedgerSupport stays on 0xAB57
      int voidRound = 7302;
      Session bob = makeSession(102, 2L, "Bob");
      try (L007BettingLifecycleEngine engine = new L007BettingLifecycleEngine(fx.dao, (c, p) -> {})) {
        long now = System.currentTimeMillis();
        check(engine.openRound(voidRound, now, now + 60_000L, 0), "openRound 7302 succeeds");
        placeP12Bet(fx.db, bob, 2, 800);
        check(engine.voidRound(voidRound, "CANCELLED", now + 1000L).transitioned(), "voidRound 7302 succeeds");
        long refunded = engine.claimVoidRefund(voidRound, 102, now + 2000L);
        check(refunded == 800L, "direct void refund credited 800");
        check(fx.mailService.list(102L).isEmpty(), "direct void refund sent no mail");
        check(
            fx.queryLong(
                    "SELECT reason_opcode FROM economy_ledger_tx WHERE request_key = ?",
                    L007BettingLifecycleEngine.voidRefundIdemKey(voidRound, 102))
                == P12EconomyService.OP_BETTING_REWARD,
            "direct void refund keeps 0xAB57 opcode and idem key");
      }
    }
  }

  private static void placeP12Bet(Database db, Session actor, int optionId, int stake) {
    List<Packet> sink = new ArrayList<>();
    byte[] body = new PacketWriter().u32(optionId).u32(stake).toByteArray();
    P12WaveRouter.dispatch(db, actor, new Packet(P12EconomyService.OP_BETTING_REQUEST, body), sink::add);
    check(!sink.isEmpty(), "P12WaveRouter replied to bet request");
    Map<String, Object> reply =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_BETTING_REQUEST), sink.get(0).body());
    check(((Number) reply.get("Result")).intValue() == 0, "P12 bet request accepted");
  }

  private static void expectRemoveRejected(
      MailService mailService, long owner, long mailId, String label) {
    assertions++;
    try {
      mailService.remove(owner, mailId);
      throw new AssertionError("Expected remove rejection: " + label);
    } catch (IllegalArgumentException expected) {
      // expected: unclaimed mail with currency cannot be deleted
    } catch (Exception other) {
      throw new AssertionError("Unexpected exception on " + label + ": " + other, other);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("l007-mail-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L007BettingMailEscrowRegressionTest failed: " + label);
    }
  }

  private static final class Fixture implements AutoCloseable {
    final Path dir;
    final Database db;
    final P12WaveStateDao dao;
    final MailService mailService;

    Fixture(String prefix) throws Exception {
      L007BettingOddsAndOptionGuard.clearAllInMemoryOptions();
      this.dir = Files.createTempDirectory(prefix);
      this.db = new Database(dir.resolve("l007-mail.db").toString(), SoloBalance.VANILLA);
      this.dao = new P12WaveStateDao(db);
      this.mailService = new MailService(db);
      seedSchema();
      L007BettingConservationEngine.ensureSchema(dao);
    }

    private void seedSchema() throws Exception {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
                + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
        st.execute(
            "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
                + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
                + " delete_at TEXT, updated_at TEXT)");
        st.execute(
            "CREATE TABLE character_inventory ("
                + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL,"
                + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
                + " slot_key INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0,"
                + " stack_count INTEGER NOT NULL DEFAULT 1, item_id TEXT NOT NULL DEFAULT '')");
        st.execute(
            "CREATE TABLE track2_mail ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
                + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
                + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
                + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
                + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
                + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
        st.execute(
            "CREATE TABLE p4_mail_delivery ("
                + "owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
                + " mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
        st.execute("INSERT INTO account VALUES(1,'Alice',5000,0),(2,'Bob',5000,0),(3,'Carol',5000,0)");
        st.execute(
            "INSERT INTO game_character VALUES"
                + "(101,1,'Alice',100000,1000,NULL,''),"
                + "(102,2,'Bob',100000,1000,NULL,''),"
                + "(103,3,'Carol',100000,1000,NULL,'')");
        MailService.ensureSchema(conn);
      }
    }

    void setGold(int charId, long gold) throws Exception {
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement("UPDATE game_character SET gold = ? WHERE id = ?")) {
        ps.setLong(1, gold);
        ps.setInt(2, charId);
        ps.executeUpdate();
      }
    }

    long goldOf(int charId) throws Exception {
      return queryLong("SELECT gold FROM game_character WHERE id = ?", charId);
    }

    int liquidateUnclaimedMail(long charId) throws Exception {
      return dao.runAtomic(
          true, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, charId));
    }

    long accountNetBalance(String account) throws Exception {
      return queryLong(
          "SELECT COALESCE(SUM(CASE WHEN sink_account = ? AND side = 1 THEN delta_amount"
              + " WHEN source_account = ? AND side = -1 THEN delta_amount ELSE 0 END), 0)"
              + " FROM economy_double_entry_journal",
          account,
          account);
    }

    long queryLong(String sql, Object... args) throws Exception {
      try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
        for (int i = 0; i < args.length; i++) {
          ps.setObject(i + 1, args[i]);
        }
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    }

    String queryString(String sql, Object... args) throws Exception {
      try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
        for (int i = 0; i < args.length; i++) {
          ps.setObject(i + 1, args[i]);
        }
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getString(1) : "";
        }
      }
    }

    @Override
    public void close() throws Exception {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.walk(dir)
          .sorted((a, b) -> b.compareTo(a))
          .forEach(p -> {
            try {
              Files.deleteIfExists(p);
            } catch (Exception ignored) {
              // best-effort temp cleanup
            }
          });
    }
  }
}
