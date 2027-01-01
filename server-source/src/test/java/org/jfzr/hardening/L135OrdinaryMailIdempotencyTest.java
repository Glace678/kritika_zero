// 【模块职责】验证 OrdinaryMailJournal 读写双路径防二次借记、sent 参数强校验及 returned 幂等重放核验。
// 【上游入口与下游输出】直接驱动 OrdinaryMailJournal 与 SQLite 统一复式账本，输出通过断言或失败异常。
// 【线程模型与不变量】单线程临时 SQLite 库并开启外键约束；测试结束清理临时库文件，要求所有复式分录严格借贷平衡。
// 【安全修改指南】新增用例保持独立 mailId 与临时库隔离，不修改生产表结构；回归执行 L135OrdinaryMailIdempotencyTest。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.MailService.Message;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.zenith.OrdinaryMailJournal;
import org.jfzr.economy.zenith.OrdinaryMailJournal.BookedEscrow;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

public final class L135OrdinaryMailIdempotencyTest {
  private static final int OP_BETTING_REWARD = 0xAB57;
  private static final int OP_LEGACY_BETTING_REWARD = 0xA89C;

  private L135OrdinaryMailIdempotencyTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l135-ordinary-mail-");
    Path dbPath = dir.resolve("l135.db");
    try (Connection conn = openLedgerDb(dbPath)) {
      testClaimedMailBlocksReadProofAndStaleForfeitOrReturn(conn);
      testReturnedAndForfeitedBlockStaleClaim(conn);
      testSentRejectsNegativeCurrencyAndSelfMail(conn);
      testReturnedReplayRequiresMatchingTargetAndAssets(conn);
      testBettingOverflowMailClaimReplayAndLegacyCompat(conn);
      testBettingSystemSourceNegativeControls(conn);
      assertAllJournalPairsBalanced(conn);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
    testBettingOverflowMailServiceClaimAndLiquidation();
    System.out.println("PASS: L135OrdinaryMailIdempotencyTest");
  }

  private static void testClaimedMailBlocksReadProofAndStaleForfeitOrReturn(Connection conn)
      throws SQLException {
    long sender = 101L;
    long recipient = 202L;
    long mailId = 3001L;
    var item = new EscrowedItemSpec(90001L, 90001L, "Equip_Blade_01", 10L, "RARE", 100.0, 2, 0, "", 0, 1);
    var mail = new Message(mailId, "普通邮件", "含金币钻石物品", 0L, 500, "Equip_Blade_01", 2, false, false);

    OrdinaryMailJournal.sent(conn, sender, recipient, mailId, 500, 9500L, 30L, 70L, List.of(item));
    BookedEscrow cached = OrdinaryMailJournal.bookedEscrow(conn, recipient, mail, 30L, List.of(item));
    check(cached != null && cached.gold() == 500 && cached.dia() == 30L && cached.items().size() == 1,
        "领取前 bookedEscrow 应返回完整托管凭证");

    OrdinaryMailJournal.claimed(conn, recipient, mail, cached, 10500L, 130L);

    BookedEscrow afterClaim = OrdinaryMailJournal.bookedEscrow(conn, recipient, mail, 30L, List.of(item));
    check(afterClaim == null, "邮件领取后再调用 bookedEscrow 必须返回 null");

    expectSqlException(
        () -> OrdinaryMailJournal.forfeited(conn, recipient, mailId, cached, "ordinary-mail:refund:202:3001"),
        "使用已领取旧 BookedEscrow 调用 forfeited 必须抛出 SQLException");
    expectSqlException(
        () -> OrdinaryMailJournal.returned(conn, recipient, mailId, sender, 3002L, cached),
        "使用已领取旧 BookedEscrow 调用 returned 必须抛出 SQLException");

    String escrowAccount = "escrow:mail:" + recipient + ":" + mailId;
    check(accountNet(conn, escrowAccount, "GOLD") == 0L, "已领取托管账户 GOLD 净余额必须保持 0");
    check(accountNet(conn, escrowAccount, "DIA") == 0L, "已领取托管账户 DIA 净余额必须保持 0");
    check(accountNet(conn, escrowAccount, "ITEM:Equip_Blade_01") == 0L, "已领取托管账户 ITEM 净余额必须保持 0");
  }

  private static void testReturnedAndForfeitedBlockStaleClaim(Connection conn) throws SQLException {
    long sender = 103L;
    long recipient = 204L;
    long mailReturned = 3101L;
    var msgReturned = new Message(mailReturned, "退信", "测试", 0L, 400, "", 0, false, false);
    OrdinaryMailJournal.sent(conn, sender, recipient, mailReturned, 400, 9600L);
    BookedEscrow cachedReturned = OrdinaryMailJournal.bookedEscrow(conn, recipient, msgReturned, 0L, List.of());
    check(cachedReturned != null, "退信前 bookedEscrow 应非空");

    OrdinaryMailJournal.returned(conn, recipient, mailReturned, sender, 3102L, cachedReturned);
    check(OrdinaryMailJournal.bookedEscrow(conn, recipient, msgReturned, 0L, List.of()) == null,
        "退信后原邮件 bookedEscrow 必须返回 null");
    expectSqlException(
        () -> OrdinaryMailJournal.claimed(conn, recipient, msgReturned, cachedReturned, 10400L, 0L),
        "退信后使用旧 BookedEscrow 调用 claimed 必须抛出 SQLException");
    check(accountNet(conn, cachedReturned.account(), "GOLD") == 0L, "退信后原托管净余额必须保持 0");

    long mailForfeited = 3201L;
    var msgForfeited = new Message(mailForfeited, "没收", "测试", 0L, 250, "", 0, false, false);
    OrdinaryMailJournal.sent(conn, sender, recipient, mailForfeited, 250, 9350L);
    BookedEscrow cachedForfeited = OrdinaryMailJournal.bookedEscrow(conn, recipient, msgForfeited, 0L, List.of());
    check(cachedForfeited != null, "没收前 bookedEscrow 应非空");

    OrdinaryMailJournal.forfeited(
        conn, recipient, mailForfeited, cachedForfeited, "ordinary-mail:refund:204:3201");
    check(OrdinaryMailJournal.bookedEscrow(conn, recipient, msgForfeited, 0L, List.of()) == null,
        "没收后 bookedEscrow 必须返回 null");
    expectSqlException(
        () -> OrdinaryMailJournal.claimed(conn, recipient, msgForfeited, cachedForfeited, 10250L, 0L),
        "没收后使用旧 BookedEscrow 调用 claimed 必须抛出 SQLException");
    expectSqlException(
        () -> OrdinaryMailJournal.forfeited(
            conn, recipient, mailForfeited, cachedForfeited, "ordinary-mail:refund-alt:204:3201"),
        "更换 idempotencyKey 二次没收必须抛出 SQLException");
    check(accountNet(conn, cachedForfeited.account(), "GOLD") == 0L, "没收后托管净余额必须保持 0");
  }

  private static void testSentRejectsNegativeCurrencyAndSelfMail(Connection conn) throws SQLException {
    expectSqlException(
        () -> OrdinaryMailJournal.sent(conn, 10L, 20L, 4001L, -100, 9900L, 10L, 90L, List.of()),
        "sent(gold=-100, dia=10) 必须抛出 SQLException");
    expectSqlException(
        () -> OrdinaryMailJournal.sent(conn, 10L, 20L, 4002L, 100, 9900L, -10L, 90L, List.of()),
        "sent(gold=100, dia=-10) 必须抛出 SQLException");
    expectSqlException(
        () -> OrdinaryMailJournal.sent(conn, 10L, 10L, 4003L, 100, 9900L, 0L, 0L, List.of()),
        "sent(sender==recipient) 必须抛出 SQLException");
    expectSqlException(
        () -> OrdinaryMailJournal.sent(conn, 0L, 20L, 4004L, 100, 9900L, 0L, 0L, List.of()),
        "sent(sender<=0) 必须抛出 SQLException");
    expectSqlException(
        () -> OrdinaryMailJournal.sent(conn, 10L, 0L, 4005L, 100, 9900L, 0L, 0L, List.of()),
        "sent(recipient<=0) 必须抛出 SQLException");
    expectSqlException(
        () -> OrdinaryMailJournal.sent(conn, 10L, 20L, 0L, 100, 9900L, 0L, 0L, List.of()),
        "sent(mailId<=0) 必须抛出 SQLException");
  }

  private static void testReturnedReplayRequiresMatchingTargetAndAssets(Connection conn)
      throws SQLException {
    long sender = 501L;
    long recipient = 602L;
    long origMailId = 5001L;
    long returnMailId = 5002L;
    var item = new EscrowedItemSpec(91001L, 91001L, "Equip_Ring_01", 11L, "EPIC", 100.0, 1, 0, "", 0, 2);
    var origMail = new Message(origMailId, "退信重放", "测试", 0L, 700, "Equip_Ring_01", 1, false, false);

    OrdinaryMailJournal.sent(conn, sender, recipient, origMailId, 700, 9300L, 25L, 75L, List.of(item));
    BookedEscrow booked = OrdinaryMailJournal.bookedEscrow(conn, recipient, origMail, 25L, List.of(item));
    check(booked != null, "退信重放用例前置 bookedEscrow 应非空");

    OrdinaryMailJournal.returned(conn, recipient, origMailId, sender, returnMailId, booked);
    // 相同 request_key、目标账户和资产明细重放应幂等成功
    OrdinaryMailJournal.returned(conn, recipient, origMailId, sender, returnMailId, booked);

    // 不同 returnMailId / senderId / 金额明细重放必须拒绝
    expectSqlException(
        () -> OrdinaryMailJournal.returned(conn, recipient, origMailId, sender, returnMailId + 1L, booked),
        "returned 重放不同 returnMailId 必须抛出 SQLException");
    expectSqlException(
        () -> OrdinaryMailJournal.returned(conn, recipient, origMailId, sender + 1L, returnMailId, booked),
        "returned 重放不同 senderId 必须抛出 SQLException");
    var wrongGold = new BookedEscrow(booked.account(), 701, 25L, booked.items());
    expectSqlException(
        () -> OrdinaryMailJournal.returned(conn, recipient, origMailId, sender, returnMailId, wrongGold),
        "returned 重放不同金币金额必须抛出 SQLException");
    var missingDia = new BookedEscrow(booked.account(), 700, 0L, booked.items());
    expectSqlException(
        () -> OrdinaryMailJournal.returned(conn, recipient, origMailId, sender, returnMailId, missingDia),
        "returned 重放缺失钻石明细必须抛出 SQLException");
    var missingItems = new BookedEscrow(booked.account(), 700, 25L, List.of());
    expectSqlException(
        () -> OrdinaryMailJournal.returned(conn, recipient, origMailId, sender, returnMailId, missingItems),
        "returned 重放缺失物品明细必须抛出 SQLException");
  }

  private static void testBettingOverflowMailClaimReplayAndLegacyCompat(Connection conn)
      throws SQLException {
    long recipient = 701L;
    long mailId0xAb57 = 6001L;
    var mail0xAb57 = new Message(mailId0xAb57, "竞猜奖金溢出", "0xAB57测试", 0L, 3000, "", 0, false, false);
    String escrow0xAb57 = "escrow:mail:" + recipient + ":" + mailId0xAb57;
    new UnifiedGameLedgerRepository(conn, OP_BETTING_REWARD, "bet:payout:9001:701")
        .transfer("betting:round:9001", escrow0xAb57, "GOLD", 0L, 3000L, 0L, 3000L);

    BookedEscrow booked = OrdinaryMailJournal.bookedEscrow(conn, recipient, mail0xAb57, 0L, List.of());
    check(booked != null && booked.gold() == 3000 && booked.dia() == 0L && booked.items().isEmpty(),
        "0xAB57 竞猜溢出邮件应通过 bookedEscrow 校验");
    OrdinaryMailJournal.claimed(conn, recipient, mail0xAb57, booked, 13000L, 0L);
    check(accountNet(conn, escrow0xAb57, "GOLD") == 0L, "0xAB57 竞猜邮件领取后托管净额必须归零");
    expectSqlException(
        () -> OrdinaryMailJournal.bookedEscrow(conn, recipient, mail0xAb57, 0L, List.of()),
        "0xAB57 竞猜邮件已领取后再次调用 bookedEscrow 必须拒绝");
    boolean duplicateClaimRejected = false;
    try {
      OrdinaryMailJournal.claimed(conn, recipient, mail0xAb57, booked, 16000L, 0L);
    } catch (RuntimeException expected) {
      duplicateClaimRejected = expected.getMessage() != null
          && expected.getMessage().contains("Duplicate settlement");
    }
    check(duplicateClaimRejected, "0xAB57 竞猜邮件二次领取必须触发 Duplicate settlement 拒绝");
    expectSqlException(
        () -> OrdinaryMailJournal.forfeited(
            conn, recipient, mailId0xAb57, booked, "ordinary-mail:refund:701:6001"),
        "0xAB57 竞猜邮件已领取后再调用 forfeited 必须抛出 SQLException");

    long mailIdLegacy = 6002L;
    var mailLegacy = new Message(mailIdLegacy, "历史竞猜奖金", "0xA89C兼容测试", 0L, 2500, "", 0, false, false);
    String escrowLegacy = "escrow:mail:" + recipient + ":" + mailIdLegacy;
    new UnifiedGameLedgerRepository(conn, OP_LEGACY_BETTING_REWARD, "bet:payout:9002:701")
        .transfer("betting:round:9002", escrowLegacy, "GOLD", 0L, 2500L, 0L, 2500L);
    BookedEscrow legacyBooked = OrdinaryMailJournal.bookedEscrow(conn, recipient, mailLegacy, 0L, List.of());
    check(legacyBooked != null && legacyBooked.gold() == 2500, "历史 0xA89C 竞猜邮件仍应通过 bookedEscrow 校验");
    OrdinaryMailJournal.claimed(conn, recipient, mailLegacy, legacyBooked, 15500L, 0L);
    check(accountNet(conn, escrowLegacy, "GOLD") == 0L, "历史 0xA89C 竞猜邮件领取后托管净额必须归零");
  }

  private static void testBettingSystemSourceNegativeControls(Connection conn) throws SQLException {
    long recipient = 702L;
    // 非法操作码 0xFFFF 必须拒绝
    long badOpcodeMailId = 6101L;
    var badOpcodeMail = new Message(badOpcodeMailId, "非法操作码", "测试", 0L, 500, "", 0, false, false);
    new UnifiedGameLedgerRepository(conn, 0xFFFF, "bet:bad-opcode:9101:702")
        .transfer("betting:round:9101", "escrow:mail:702:6101", "GOLD", 0L, 500L, 0L, 500L);
    expectSqlException(
        () -> OrdinaryMailJournal.bookedEscrow(conn, recipient, badOpcodeMail, 0L, List.of()),
        "未知操作码 0xFFFF 冒充竞猜来源必须抛出 SQLException");

    // 非法来源账户（非 betting:round:[1-9][0-9]{0,18}）必须拒绝
    long badSourceMailId = 6102L;
    var badSourceMail = new Message(badSourceMailId, "非法来源", "测试", 0L, 500, "", 0, false, false);
    new UnifiedGameLedgerRepository(conn, OP_BETTING_REWARD, "bet:bad-source:9102:702")
        .transfer("system:betting", "escrow:mail:702:6102", "GOLD", 0L, 500L, 0L, 500L);
    expectSqlException(
        () -> OrdinaryMailJournal.bookedEscrow(conn, recipient, badSourceMail, 0L, List.of()),
        "非 betting:round:* 来源账户使用 0xAB57 必须抛出 SQLException");

    long zeroRoundMailId = 6103L;
    var zeroRoundMail = new Message(zeroRoundMailId, "零局号来源", "测试", 0L, 500, "", 0, false, false);
    new UnifiedGameLedgerRepository(conn, OP_BETTING_REWARD, "bet:zero-round:9103:702")
        .transfer("betting:round:0", "escrow:mail:702:6103", "GOLD", 0L, 500L, 0L, 500L);
    expectSqlException(
        () -> OrdinaryMailJournal.bookedEscrow(conn, recipient, zeroRoundMail, 0L, List.of()),
        "betting:round:0 非法局号必须抛出 SQLException");

    // 非 GOLD 资产（DIA）冒充竞猜来源必须拒绝
    long badAssetMailId = 6104L;
    var badAssetMail = new Message(badAssetMailId, "非法资产", "测试", 0L, 0, "", 0, false, false);
    new UnifiedGameLedgerRepository(conn, OP_BETTING_REWARD, "bet:bad-asset:9104:702")
        .transfer("betting:round:9104", "escrow:mail:702:6104", "DIA", 0L, 100L, 0L, 100L);
    expectSqlException(
        () -> OrdinaryMailJournal.bookedEscrow(conn, recipient, badAssetMail, 100L, List.of()),
        "0xAB57 竞猜来源携带 DIA 资产必须抛出 SQLException");
  }

  private static void testBettingOverflowMailServiceClaimAndLiquidation() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l135-betting-mail-");
    Path dbPath = dir.resolve("l135_mail_service.db");
    try (Database db = new Database(dbPath.toString())) {
      seedMailServiceSchema(db);
      long claimMailId;
      long forfeitMailId;
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        claimMailId = MailService.deliverCurrencyMail(
            conn, 801L, "betting:payout:9201:801:1", "竞猜奖金溢出", "0xAB57领件测试",
            3000, 0L, 0L, "竞猜系统", "BETTING");
        new UnifiedGameLedgerRepository(conn, OP_BETTING_REWARD, "bet:payout:9201:801")
            .transfer("betting:round:9201", "escrow:mail:801:" + claimMailId, "GOLD", 0L, 3000L, 0L, 3000L);

        forfeitMailId = MailService.deliverCurrencyMail(
            conn, 802L, "betting:refund:9202:802:1", "竞猜流局退款", "0xAB57到期清算测试",
            5000, 0L, 0L, "竞猜系统", "BETTING");
        new UnifiedGameLedgerRepository(conn, OP_BETTING_REWARD, "bet:refund:9202:802")
            .transfer("betting:round:9202", "escrow:mail:802:" + forfeitMailId, "GOLD", 0L, 5000L, 0L, 5000L);
        conn.commit();
      }

      MailService mailService = new MailService(db);
      MailService.Claim claim = mailService.claim(801L, claimMailId);
      check(claim.wallet() == 4000L, "0xAB57 竞猜溢出邮件经 MailService.claim 领取后钱包应精确增加 3000");
      boolean duplicateBlocked = false;
      try {
        mailService.claim(801L, claimMailId);
      } catch (IllegalArgumentException expected) {
        duplicateBlocked = true;
      }
      check(duplicateBlocked, "0xAB57 竞猜溢出邮件二次 MailService.claim 必须拒绝");

      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        try (var st = conn.createStatement()) {
          st.execute("UPDATE game_character SET delete_at = '2026-01-01T00:00:00Z' WHERE id = 802");
        }
        int liquidated = MailService.returnUnclaimedPlayerMailForCharacter(conn, 802L);
        conn.commit();
        check(liquidated == 1, "角色 802 到期清算应处理 1 封 0xAB57 未领竞猜邮件");
        check(queryLong(conn, "SELECT deleted FROM track2_mail WHERE id = ?", forfeitMailId) == 1L,
            "到期清算后 0xAB57 邮件必须标记 deleted = 1");
        check(queryLong(conn, "SELECT gold FROM game_character WHERE id = 802") == 1000L,
            "到期清算不应改变角色钱包原有 1000 金币");
        check(accountNet(conn, "escrow:mail:801:" + claimMailId, "GOLD") == 0L,
            "已领取 0xAB57 邮件托管账户净额必须归 0");
        check(accountNet(conn, "escrow:mail:802:" + forfeitMailId, "GOLD") == 0L,
            "到期清算 0xAB57 邮件托管账户净额必须归 0");
        check(accountNet(conn, "system:orphan_escrow", "GOLD") == 5000L,
            "到期清算后孤儿托管账户必须精确增加 5000 金币（总资产 1000 + 0 + 5000 = 6000 守恒）");
        assertAllJournalPairsBalanced(conn);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void seedMailServiceSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
          + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
          + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
          + " delete_at TEXT, updated_at TEXT)");
      st.execute("CREATE TABLE track2_mail ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
          + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
          + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
          + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
          + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
          + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      st.execute("CREATE TABLE p4_mail_delivery ("
          + "owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
          + " mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute("INSERT INTO account VALUES(1,'Char801',0,0),(2,'Char802',0,0)");
      st.execute("INSERT INTO game_character VALUES"
          + "(801,1,'Char801',1000,0,NULL,''),"
          + "(802,2,'Char802',1000,0,NULL,'')");
      MailService.ensureSchema(conn);
    }
  }

  private static long queryLong(Connection conn, String sql, Object... args) throws SQLException {
    try (var ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static Connection openLedgerDb(Path dbPath) throws SQLException {
    Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
    try (var st = conn.createStatement()) {
      st.execute("PRAGMA foreign_keys = ON");
    }
    return conn;
  }

  private static long accountNet(Connection conn, String account, String asset) throws SQLException {
    String sql = """
        SELECT coalesce(sum(
          CASE WHEN sink_account=? AND side=1 THEN delta_amount
               WHEN source_account=? AND side=-1 THEN delta_amount
               ELSE 0 END), 0)
          FROM economy_double_entry_journal
         WHERE asset_type=?
        """;
    try (var ps = conn.prepareStatement(sql)) {
      ps.setString(1, account);
      ps.setString(2, account);
      ps.setString(3, asset);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void assertAllJournalPairsBalanced(Connection conn) throws SQLException {
    String sql = """
        SELECT COUNT(*) FROM (
          SELECT tx_id, pair_no
            FROM economy_double_entry_journal
           GROUP BY tx_id, pair_no
          HAVING count(*) <> 2 OR sum(delta_amount) <> 0
        )
        """;
    try (var st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      check(rs.next() && rs.getLong(1) == 0L, "所有复式分录必须严格成对且借贷平衡");
    }
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws SQLException;
  }

  private static void expectSqlException(SqlAction action, String message) {
    try {
      action.run();
    } catch (SQLException expected) {
      return;
    }
    throw new AssertionError("期望抛出 SQLException 但未抛出: " + message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }
}
