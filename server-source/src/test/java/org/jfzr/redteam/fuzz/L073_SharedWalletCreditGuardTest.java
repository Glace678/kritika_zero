/* 【模块职责】对 L073_SharedWalletCreditGuard 执行 5 类隔离库实弹回归与基线漏洞对照测试。
 * 【上游入口与下游输出】独立 main() 运行；在 /tmp 临时 SQLite 库中验证 PvpMatchService 基线漏洞、双币复式记账、
 *   FAIL_FAST_ROLLBACK 事务回滚、MAIL_FALLBACK_SYSTEM 分币种转邮及 MailService.claimDetailed 领取闭环与非法边界。
 * 【线程模型与不变量】单线程隔离临时库，每用例结束后清理临时文件，严禁污染仓库目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L073_SharedWalletCreditGuard 后必须运行本测试确认全部 5 类用例通过。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.MailService;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.redteam.guards.L073_SharedWalletCreditGuard;
import org.jfzr.redteam.guards.L073_SharedWalletCreditGuard.CreditOutcome;
import org.jfzr.redteam.guards.L073_SharedWalletCreditGuard.OverflowPolicy;

/**
 * L073 共享钱包入账守卫实弹回归与基线对照测试。
 */
public final class L073_SharedWalletCreditGuardTest {
  private static final int TEST_OPCODE = 0xDEFA;
  private static final long NEAR_CAP_GOLD = Integer.MAX_VALUE - 7L; // 2147483640

  private L073_SharedWalletCreditGuardTest() {}

  public static void main(String[] args) throws Exception {
    case1BaselineNearCapDoubleLossAndNoLedger();
    case2NormalDualCurrencyCreditLedgerAndDuplicateKey();
    case3FailFastRollbackPreservesClaimAndRecoversAfterSpend();
    case4MailFallbackSystemPartialCreditAndClaimClosure();
    case5BoundaryNoCharacterNoopAndInvalidArgs();
    System.out.println("PASS: L073_SharedWalletCreditGuardTest (all 5 cases verified)");
  }

  /**
   * 用例 1（基线漏洞复现）：隔离库上复用 PvpMatchService.claimSeasonReward 复现临近上限金钻双失且账本 0 行。
   */
  private static void case1BaselineNearCapDoubleLossAndNoLedger() throws Exception {
    Path dir = Files.createTempDirectory("l073-wallet-case1-");
    try (Database db = new Database(dir.resolve("case1.db").toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      int charId = seedCharacter(db, 1001, "NearCapBaseline", NEAR_CAP_GOLD, 0L);
      seedEndedSeasonGoldRating(dao, charId, PvpMatchService.DEFAULT_SEASON_ID);

      var res = PvpMatchService.claimSeasonReward(dao, charId, PvpMatchService.DEFAULT_SEASON_ID);
      long seasonClaimed = scalarLong(db,
          "SELECT season_reward_claimed FROM pvp_player_rating WHERE character_id=? AND season_id=?",
          charId, PvpMatchService.DEFAULT_SEASON_ID);
      long[] wallet = readWallet(db, charId);
      long journalRows = countJournalRowsIfExists(db);

      check(res.claimed() && res.goldReward() == 12000L && res.diaReward() == 120L,
          "baseline should report claimed=true with GOLD tier rewards (12000/120)");
      check(seasonClaimed == 1L, "baseline permanently flips season_reward_claimed=1");
      check(wallet[0] == NEAR_CAP_GOLD && wallet[1] == 0L,
          "baseline silently drops BOTH gold and dia when gold near cap: gold="
              + wallet[0] + ", dia=" + wallet[1]);
      check(journalRows == 0L, "baseline writes 0 rows to economy_double_entry_journal");
      System.out.println("CASE_1_PASS: baseline reproduced (claimed=true, seasonClaimed=1, "
          + "gold=" + wallet[0] + ", dia=" + wallet[1] + ", journalRows=" + journalRows + ")");
    } finally {
      deleteTree(dir);
    }
  }

  /**
   * 用例 2（正常双币入账与账本一致性）：发放金 12000 钻 120，验证 4 行复式分录、余额一致及重复 requestKey 拦截。
   */
  private static void case2NormalDualCurrencyCreditLedgerAndDuplicateKey() throws Exception {
    Path dir = Files.createTempDirectory("l073-wallet-case2-");
    try (Database db = new Database(dir.resolve("case2.db").toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      int charId = seedCharacter(db, 2001, "NormalHero", 5000L, 80L);
      String reqKey = "pvp:season:1:char:" + charId;

      CreditOutcome outcome = dao.runAtomic(true, conn ->
          L073_SharedWalletCreditGuard.creditWalletWithLedger(
              conn, charId, 12000L, 120L, TEST_OPCODE, "pvp_season_reward", reqKey));

      check(outcome.status() == CreditOutcome.Status.CREDITED, "status should be CREDITED");
      check(outcome.goldCredited() == 12000L && outcome.diaCredited() == 120L, "credited amounts mismatch");
      check(outcome.goldAfter() == 17000L && outcome.diaAfter() == 200L, "after balances mismatch");
      check(outcome.mailId() == 0L && outcome.ledgerRecorded(), "no mail and ledgerRecorded=true");

      long[] wallet = readWallet(db, charId);
      check(wallet[0] == 17000L && wallet[1] == 200L, "DB wallet should match outcome");
      verifyDualCurrencyJournal(db, charId, 12000L, 17000L, 120L, 200L);

      // 重复 requestKey 必须抛出 BusinessRejectionException("Duplicate settlement") 且不修改余额
      boolean dupRejected = false;
      try {
        dao.runAtomic(true, conn -> L073_SharedWalletCreditGuard.creditWalletWithLedger(
            conn, charId, 12000L, 120L, TEST_OPCODE, "pvp_season_reward", reqKey));
      } catch (BusinessRejectionException ex) {
        dupRejected = ex.getMessage() != null && ex.getMessage().contains("Duplicate settlement");
      }
      check(dupRejected, "duplicate requestKey must throw BusinessRejectionException(Duplicate settlement)");
      long[] walletAfterDup = readWallet(db, charId);
      check(walletAfterDup[0] == 17000L && walletAfterDup[1] == 200L, "duplicate attempt must roll back wallet");
      check(countJournalRowsIfExists(db) == 4L, "duplicate attempt must not add journal rows");
      System.out.println("CASE_2_PASS: dual-currency credit & 4-row journal & duplicate rejection verified");
    } finally {
      deleteTree(dir);
    }
  }

  /**
   * 用例 3（单币临近上限 FAIL_FAST_ROLLBACK）：事务内先置已领再溢出，验证整体回滚；消费金币后重领成功。
   */
  private static void case3FailFastRollbackPreservesClaimAndRecoversAfterSpend() throws Exception {
    Path dir = Files.createTempDirectory("l073-wallet-case3-");
    try (Database db = new Database(dir.resolve("case3.db").toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      int charId = seedCharacter(db, 3001, "RollbackHero", NEAR_CAP_GOLD, 50L);
      seedEndedSeasonGoldRating(dao, charId, PvpMatchService.DEFAULT_SEASON_ID);
      String reqKey = "pvp:season:1:char:" + charId;

      boolean overflowRejected = false;
      try {
        dao.runAtomic(true, conn -> {
          try (PreparedStatement up = conn.prepareStatement(
              "UPDATE pvp_player_rating SET season_reward_claimed=1 WHERE character_id=? AND season_id=?")) {
            up.setInt(1, charId);
            up.setInt(2, PvpMatchService.DEFAULT_SEASON_ID);
            up.executeUpdate();
          }
          return L073_SharedWalletCreditGuard.creditWalletWithLedger(
              conn, charId, 12000L, 120L, TEST_OPCODE, "pvp_season_reward", reqKey,
              OverflowPolicy.FAIL_FAST_ROLLBACK, null, null);
        });
      } catch (BusinessRejectionException ex) {
        overflowRejected = L073_SharedWalletCreditGuard.REJECT_WALLET_CAP_OVERFLOW.equals(ex.getMessage());
      }
      check(overflowRejected, "FAIL_FAST_ROLLBACK must throw WALLET_CAP_OVERFLOW");

      long seasonClaimed = scalarLong(db,
          "SELECT season_reward_claimed FROM pvp_player_rating WHERE character_id=? AND season_id=?",
          charId, PvpMatchService.DEFAULT_SEASON_ID);
      long[] walletAfterFail = readWallet(db, charId);
      check(seasonClaimed == 0L, "season_reward_claimed must be rolled back to 0");
      check(walletAfterFail[0] == NEAR_CAP_GOLD && walletAfterFail[1] == 50L,
          "wallet must remain untouched after rollback");
      check(countJournalRowsIfExists(db) == 0L, "journal rows must remain 0 after rollback");

      // 玩家消费金币腾出空间后重新领取应成功
      execSql(db, "UPDATE game_character SET gold = gold - 50000 WHERE id = " + charId);
      long expectedGold = NEAR_CAP_GOLD - 50000L + 12000L;
      long expectedDia = 50L + 120L;
      CreditOutcome retry = dao.runAtomic(true, conn -> {
        try (PreparedStatement up = conn.prepareStatement(
            "UPDATE pvp_player_rating SET season_reward_claimed=1 WHERE character_id=? AND season_id=?")) {
          up.setInt(1, charId);
          up.setInt(2, PvpMatchService.DEFAULT_SEASON_ID);
          up.executeUpdate();
        }
        return L073_SharedWalletCreditGuard.creditWalletWithLedger(
            conn, charId, 12000L, 120L, TEST_OPCODE, "pvp_season_reward", reqKey);
      });

      check(retry.status() == CreditOutcome.Status.CREDITED, "retry after spending must succeed");
      check(retry.goldAfter() == expectedGold && retry.diaAfter() == expectedDia, "retry balances mismatch");
      check(scalarLong(db,
          "SELECT season_reward_claimed FROM pvp_player_rating WHERE character_id=? AND season_id=?",
          charId, PvpMatchService.DEFAULT_SEASON_ID) == 1L, "season_reward_claimed should now be 1");
      verifyDualCurrencyJournal(db, charId, 12000L, expectedGold, 120L, expectedDia);
      System.out.println("CASE_3_PASS: FAIL_FAST_ROLLBACK rolled back claim flag & succeeded after spend");
    } finally {
      deleteTree(dir);
    }
  }

  /**
   * 用例 4（单币临近上限 MAIL_FALLBACK_SYSTEM + 邮箱可领取闭环）：
   * 钻 120 直接入钱包并写 2 行 DIA 分录，金 12000 投递至 track2_mail，扣减金币后 MailService.claimDetailed 正常领取。
   */
  private static void case4MailFallbackSystemPartialCreditAndClaimClosure() throws Exception {
    Path dir = Files.createTempDirectory("l073-wallet-case4-");
    try (Database db = new Database(dir.resolve("case4.db").toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      int charId = seedCharacter(db, 4001, "MailFallbackHero", NEAR_CAP_GOLD, 0L);
      String reqKey = "raid:loot:week2026W52:serial99:char:" + charId;

      CreditOutcome outcome = dao.runAtomic(true, conn ->
          L073_SharedWalletCreditGuard.creditWalletWithLedger(
              conn, charId, 12000L, 120L, TEST_OPCODE, "raid_loot_reward", reqKey,
              OverflowPolicy.MAIL_FALLBACK_SYSTEM, "团本战利品溢出补发", "金币已达上限，已通过系统邮件补发。"));

      check(outcome.status() == CreditOutcome.Status.MAIL_FALLBACK, "status should be MAIL_FALLBACK");
      check(outcome.goldCredited() == 0L && outcome.diaCredited() == 120L, "only dia should be credited directly");
      check(outcome.goldAfter() == NEAR_CAP_GOLD && outcome.diaAfter() == 120L, "post-credit wallet mismatch");
      check(outcome.mailId() > 0L && outcome.ledgerRecorded(), "mailId > 0 and ledgerRecorded=true");

      // 校验账本仅包含 2 行 DIA 借贷分录，且没有任何 escrow:mail:... 托管分录
      check(countJournalRowsIfExists(db) == 2L, "expected exactly 2 DIA journal rows");
      check(scalarLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal WHERE asset_type='DIA'") == 2L,
          "all 2 journal rows must be DIA");
      check(scalarLong(db,
          "SELECT COUNT(*) FROM economy_double_entry_journal WHERE sink_account LIKE 'escrow:mail:%'") == 0L,
          "must NOT write escrow:mail:... entries for SYSTEM fallback mail");

      // 校验邮件已落盘 track2_mail
      long mailGold = scalarLong(db, "SELECT gold FROM track2_mail WHERE id=? AND owner=?", outcome.mailId(), charId);
      check(mailGold == 12000L, "track2_mail should hold 12000 overflow gold");

      // 腾出金币空间后，经 MailService.claimDetailed 正常领取且无 OrdinaryMailJournal 异常
      execSql(db, "UPDATE game_character SET gold = gold - 50000 WHERE id = " + charId);
      long expectedGoldAfterClaim = NEAR_CAP_GOLD - 50000L + 12000L;
      MailService mailService = new MailService(db);
      MailService.ClaimDetail claimDetail = mailService.claimDetailed(charId, outcome.mailId());
      check(claimDetail.gold() == expectedGoldAfterClaim,
          "claimed gold mismatch: got=" + claimDetail.gold() + ", expected=" + expectedGoldAfterClaim);
      long[] walletAfterClaim = readWallet(db, charId);
      check(walletAfterClaim[0] == expectedGoldAfterClaim && walletAfterClaim[1] == 120L,
          "final wallet after mail claim mismatch");
      System.out.println("CASE_4_PASS: MAIL_FALLBACK_SYSTEM partial DIA credit + SYSTEM mail claimed cleanly");
    } finally {
      deleteTree(dir);
    }
  }

  /**
   * 用例 5（边界对照）：无角色行跳过、零额 NOOP，以及负金额/越界 opcode/空白 requestKey/空连接均抛 BusinessRejectionException。
   */
  private static void case5BoundaryNoCharacterNoopAndInvalidArgs() throws Exception {
    Path dir = Files.createTempDirectory("l073-wallet-case5-");
    try (Database db = new Database(dir.resolve("case5.db").toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 无角色行返回 SKIPPED_NO_CHARACTER 且不写账本
      CreditOutcome skipped = dao.runAtomic(true, conn ->
          L073_SharedWalletCreditGuard.creditWalletWithLedger(
              conn, 999999, 1000L, 10L, TEST_OPCODE, "pvp_season_reward", "missing:char:999999"));
      check(skipped.status() == CreditOutcome.Status.SKIPPED_NO_CHARACTER, "missing row must return SKIPPED_NO_CHARACTER");
      check(!skipped.ledgerRecorded() && countJournalRowsIfExists(db) == 0L, "skipped must not write ledger");

      // 零额返回 NOOP
      CreditOutcome noop = dao.runAtomic(true, conn ->
          L073_SharedWalletCreditGuard.creditWalletWithLedger(
              conn, 999999, 0L, 0L, TEST_OPCODE, "pvp_season_reward", "noop:key"));
      check(noop.status() == CreditOutcome.Status.NOOP, "zero amounts must return NOOP");

      // 非法参数逐项校验
      expectBusinessRejection(() -> L073_SharedWalletCreditGuard.creditWalletWithLedger(
          null, 1, 100L, 0L, TEST_OPCODE, "tag", "req:1"), "null connection");
      dao.runAtomic(true, conn -> {
        expectBusinessRejection(() -> L073_SharedWalletCreditGuard.creditWalletWithLedger(
            conn, 0, 100L, 0L, TEST_OPCODE, "tag", "req:2"), "characterId=0");
        expectBusinessRejection(() -> L073_SharedWalletCreditGuard.creditWalletWithLedger(
            conn, 1, -1L, 0L, TEST_OPCODE, "tag", "req:3"), "negative gold");
        expectBusinessRejection(() -> L073_SharedWalletCreditGuard.creditWalletWithLedger(
            conn, 1, 0L, -5L, TEST_OPCODE, "tag", "req:4"), "negative dia");
        expectBusinessRejection(() -> L073_SharedWalletCreditGuard.creditWalletWithLedger(
            conn, 1, 100L, 0L, 0, "tag", "req:5"), "opcode=0");
        expectBusinessRejection(() -> L073_SharedWalletCreditGuard.creditWalletWithLedger(
            conn, 1, 100L, 0L, 65536, "tag", "req:6"), "opcode=65536");
        expectBusinessRejection(() -> L073_SharedWalletCreditGuard.creditWalletWithLedger(
            conn, 1, 100L, 0L, TEST_OPCODE, "  ", "req:7"), "blank sourceTag");
        expectBusinessRejection(() -> L073_SharedWalletCreditGuard.creditWalletWithLedger(
            conn, 1, 100L, 0L, TEST_OPCODE, "tag", "  "), "blank requestKey");
        return null;
      });
      System.out.println("CASE_5_PASS: SKIPPED_NO_CHARACTER, NOOP, and invalid-arg rejections verified");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyDualCurrencyJournal(
      Database db, int charId, long goldDelta, long goldAfter, long diaDelta, long diaAfter)
      throws Exception {
    check(countJournalRowsIfExists(db) == 4L, "expected 4 journal rows (2 pairs)");
    String sink = "character:" + charId;
    long goldCreditAfter = scalarLong(db,
        "SELECT balance_after FROM economy_double_entry_journal "
            + "WHERE sink_account=? AND asset_type='GOLD' AND side=1 AND delta_amount=?",
        sink, goldDelta);
    long diaCreditAfter = scalarLong(db,
        "SELECT balance_after FROM economy_double_entry_journal "
            + "WHERE sink_account=? AND asset_type='DIA' AND side=1 AND delta_amount=?",
        sink, diaDelta);
    long distinctPairs = scalarLong(db,
        "SELECT COUNT(DISTINCT pair_no) FROM economy_double_entry_journal WHERE sink_account=?",
        sink);
    long sumDelta = scalarLong(db,
        "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal WHERE sink_account=?",
        sink);
    check(goldCreditAfter == goldAfter, "GOLD journal balance_after mismatch");
    check(diaCreditAfter == diaAfter, "DIA journal balance_after mismatch");
    check(distinctPairs == 2L, "expected 2 distinct pair_no");
    check(sumDelta == 0L, "double-entry debit+credit delta sum must be 0");
  }

  private static int seedCharacter(Database db, int charId, String name, long gold, long dia)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement acc = conn.prepareStatement(
            "INSERT OR IGNORE INTO account(id, login, password_hash) VALUES(?, ?, 'hash')");
        PreparedStatement ch = conn.prepareStatement(
            "INSERT INTO game_character(id, account_id, slot_index, name, exp, gold, dia) "
                + "VALUES(?, ?, 0, ?, 0, ?, ?)")) {
      acc.setInt(1, charId);
      acc.setString(2, "acc_" + charId);
      acc.executeUpdate();
      ch.setInt(1, charId);
      ch.setInt(2, charId);
      ch.setString(3, name);
      ch.setLong(4, gold);
      ch.setLong(5, dia);
      ch.executeUpdate();
    }
    return charId;
  }

  private static void seedEndedSeasonGoldRating(P12WaveStateDao dao, int charId, int seasonId) {
    dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      long now = System.currentTimeMillis();
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO pvp_player_rating("
              + "season_id, character_id, player_name, rating, peak_rating, deviation, volatility, "
              + "wins, losses, draws, streak, max_streak, tier, season_reward_claimed, updated_at) "
              + "VALUES(?, ?, 'Hero', 1600, 1600, 120.0, 0.06, 5, 1, 0, 2, 3, 'GOLD', 0, ?)")) {
        ps.setInt(1, seasonId);
        ps.setInt(2, charId);
        ps.setLong(3, now);
        ps.executeUpdate();
      }
      return null;
    });
    check(PvpMatchService.closeSeason(dao, seasonId), "season should close cleanly");
  }

  private static long[] readWallet(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT gold, dia FROM game_character WHERE id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character must exist: " + charId);
        return new long[] {rs.getLong(1), rs.getLong(2)};
      }
    }
  }

  private static long countJournalRowsIfExists(Database db) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement checkTbl = conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='economy_double_entry_journal'");
        ResultSet rs = checkTbl.executeQuery()) {
      if (!rs.next()) {
        return 0L;
      }
    }
    return scalarLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal");
  }

  private static long scalarLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "expected scalar row for: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectBusinessRejection(ThrowingAction action, String label) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    } catch (Exception unexpected) {
      throw new AssertionError(label + ": expected BusinessRejectionException, got " + unexpected, unexpected);
    }
    throw new AssertionError(label + ": expected BusinessRejectionException, but succeeded");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteTree(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // 清理临时目录失败不影响测试判定
        }
      });
    } catch (Exception ignored) {
      // 清理临时目录失败不影响测试判定
    }
  }
}
