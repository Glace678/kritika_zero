/* 【模块职责】统一收敛共享钱包发奖入账：强制双分录复式记账、分币种独立上限判定，以及回滚/系统邮件溢出双策略。
 * 【上游入口与下游输出】供 PvpMatchStore.creditWalletIfPresent 及 7 条跨模块发奖链路接线调用；
 *   下游只读复用 UnifiedGameLedgerRepository.grant 写 economy_double_entry_journal，以及 MailService.deliverCurrencyMail 投递系统邮件。
 * 【线程模型与不变量】全静态无全局可变状态，必须在调用方写事务（BEGIN IMMEDIATE / SAVEPOINT）内执行，严禁自行 commit/rollback；
 *   系统邮件回退路径严禁写 escrow:mail:... 分录，避免触发 OrdinaryMailJournal 白名单锁邮。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更上限或记账规则后运行 L073_SharedWalletCreditGuardTest 与 PhaseEPvpRaidRegression。
 */

package org.jfzr.redteam.guards;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.MailService;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

/**
 * L073 共享钱包入账零冲突守卫胶囊。
 */
public final class L073_SharedWalletCreditGuard {
  public static final long WALLET_CURRENCY_CAP = Integer.MAX_VALUE;
  public static final int MIN_OPCODE = 1;
  public static final int MAX_OPCODE = 65535;
  public static final String REJECT_WALLET_CAP_OVERFLOW = "WALLET_CAP_OVERFLOW";
  public static final String DEFAULT_MAIL_SENDER = "系统发奖";
  public static final String DEFAULT_MAIL_KIND = "SYSTEM";
  public static final String DEFAULT_MAIL_TITLE = "奖励溢出补发";
  public static final String DEFAULT_MAIL_CONTENT =
      "因角色钱包货币已接近上限，溢出部分奖励已通过系统邮件补发，请腾出空间后领取。";

  private static final int MAX_MAIL_SOURCE_KEY_LEN = 100;
  private static final int MAX_MAIL_TITLE_LEN = 120;
  private static final int MAX_MAIL_CONTENT_LEN = 2048;

  private L073_SharedWalletCreditGuard() {}

  /** 货币超过 {@link Integer#MAX_VALUE} 上限时的处置策略。 */
  public enum OverflowPolicy {
    /** 快速失败并抛出 BusinessRejectionException("WALLET_CAP_OVERFLOW")，交由外层事务整体回滚。 */
    FAIL_FAST_ROLLBACK,
    /** 未溢出币种正常入钱包记账，溢出币种走 MailService.deliverCurrencyMail(SYSTEM) 幂等转邮。 */
    MAIL_FALLBACK_SYSTEM
  }

  /** 入账执行结果快照。 */
  public record CreditOutcome(
      Status status,
      long goldCredited,
      long diaCredited,
      long goldAfter,
      long diaAfter,
      long mailId,
      boolean ledgerRecorded) {

    public enum Status {
      CREDITED,
      MAIL_FALLBACK,
      SKIPPED_NO_CHARACTER,
      NOOP
    }
  }

  /** 默认采用 {@link OverflowPolicy#FAIL_FAST_ROLLBACK} 策略的便捷重载。 */
  public static CreditOutcome creditWalletWithLedger(
      Connection conn,
      int characterId,
      long gold,
      long dia,
      int opcode,
      String sourceTag,
      String requestKey)
      throws SQLException {
    return creditWalletWithLedger(
        conn,
        characterId,
        gold,
        dia,
        opcode,
        sourceTag,
        requestKey,
        OverflowPolicy.FAIL_FAST_ROLLBACK,
        null,
        null);
  }

  /**
   * 在调用方已开启的写事务内，执行带复式账本与上限守卫的共享钱包入账。
   */
  public static CreditOutcome creditWalletWithLedger(
      Connection conn,
      int characterId,
      long gold,
      long dia,
      int opcode,
      String sourceTag,
      String requestKey,
      OverflowPolicy policy,
      String mailTitle,
      String mailContent)
      throws SQLException {
    validateArguments(conn, characterId, gold, dia, opcode, sourceTag, requestKey);
    if (gold == 0L && dia == 0L) {
      return new CreditOutcome(CreditOutcome.Status.NOOP, 0L, 0L, 0L, 0L, 0L, false);
    }
    if (!tableExists(conn, "game_character")) {
      return new CreditOutcome(CreditOutcome.Status.SKIPPED_NO_CHARACTER, 0L, 0L, 0L, 0L, 0L, false);
    }
    boolean hasDeleteAt = columnExists(conn, "game_character", "delete_at");
    long[] current = readWallet(conn, characterId, hasDeleteAt);
    if (current == null) {
      return new CreditOutcome(CreditOutcome.Status.SKIPPED_NO_CHARACTER, 0L, 0L, 0L, 0L, 0L, false);
    }
    return executeGuardedCredit(
        conn,
        characterId,
        hasDeleteAt,
        current[0],
        current[1],
        gold,
        dia,
        opcode,
        sourceTag.trim(),
        requestKey.trim(),
        policy == null ? OverflowPolicy.FAIL_FAST_ROLLBACK : policy,
        mailTitle,
        mailContent);
  }

  private static CreditOutcome executeGuardedCredit(
      Connection conn,
      int characterId,
      boolean hasDeleteAt,
      long curGold,
      long curDia,
      long gold,
      long dia,
      int opcode,
      String cleanSourceTag,
      String cleanRequestKey,
      OverflowPolicy policy,
      String mailTitle,
      String mailContent)
      throws SQLException {
    boolean goldOverflow = isCurrencyOverflow(curGold, gold);
    boolean diaOverflow = isCurrencyOverflow(curDia, dia);
    boolean anyOverflow = goldOverflow || diaOverflow;
    if (anyOverflow && policy == OverflowPolicy.FAIL_FAST_ROLLBACK) {
      throw new BusinessRejectionException(REJECT_WALLET_CAP_OVERFLOW);
    }
    long overflowGold = goldOverflow ? gold : 0L;
    long overflowDia = diaOverflow ? dia : 0L;
    if (anyOverflow && !canDeliverFallbackMail(conn, overflowGold, overflowDia)) {
      throw new BusinessRejectionException(REJECT_WALLET_CAP_OVERFLOW);
    }

    long directGold = goldOverflow ? 0L : gold;
    long directDia = diaOverflow ? 0L : dia;
    long goldAfter = curGold;
    long diaAfter = curDia;
    boolean ledgerRecorded = false;
    if (directGold > 0L || directDia > 0L) {
      applyPerCurrencyUpdates(conn, characterId, hasDeleteAt, directGold, directDia);
      long[] updated = readWallet(conn, characterId, hasDeleteAt);
      if (updated == null) {
        throw new BusinessRejectionException("CHARACTER_NOT_FOUND_AFTER_CREDIT");
      }
      goldAfter = updated[0];
      diaAfter = updated[1];
      ledgerRecorded = recordDoubleEntryLedger(
          conn, characterId, opcode, cleanSourceTag, cleanRequestKey,
          directGold, directDia, goldAfter, diaAfter);
    }
    if (!anyOverflow) {
      return new CreditOutcome(
          CreditOutcome.Status.CREDITED, directGold, directDia, goldAfter, diaAfter, 0L, ledgerRecorded);
    }
    long mailId = deliverOverflowSystemMail(
        conn, characterId, cleanRequestKey, mailTitle, mailContent, overflowGold, overflowDia);
    return new CreditOutcome(
        CreditOutcome.Status.MAIL_FALLBACK,
        directGold,
        directDia,
        goldAfter,
        diaAfter,
        mailId,
        ledgerRecorded);
  }

  private static void validateArguments(
      Connection conn,
      int characterId,
      long gold,
      long dia,
      int opcode,
      String sourceTag,
      String requestKey) {
    if (conn == null) {
      throw new BusinessRejectionException("missing database connection for wallet credit");
    }
    if (characterId <= 0) {
      throw new BusinessRejectionException("invalid character id for wallet credit: " + characterId);
    }
    if (gold < 0L || dia < 0L) {
      throw new BusinessRejectionException("negative wallet credit amount");
    }
    if (opcode < MIN_OPCODE || opcode > MAX_OPCODE) {
      throw new BusinessRejectionException("invalid ledger opcode: " + opcode);
    }
    if (sourceTag == null || sourceTag.isBlank()) {
      throw new BusinessRejectionException("missing ledger source tag");
    }
    if (requestKey == null || requestKey.isBlank()) {
      throw new BusinessRejectionException("missing ledger request key");
    }
  }

  private static boolean isCurrencyOverflow(long currentBalance, long delta) {
    if (delta <= 0L) {
      return false;
    }
    return currentBalance < 0L || currentBalance > WALLET_CURRENCY_CAP
        || delta > WALLET_CURRENCY_CAP - currentBalance;
  }

  private static boolean canDeliverFallbackMail(
      Connection conn, long overflowGold, long overflowDia) throws SQLException {
    if (overflowGold > WALLET_CURRENCY_CAP || overflowDia > WALLET_CURRENCY_CAP) {
      return false;
    }
    return tableExists(conn, "track2_mail");
  }

  private static void applyPerCurrencyUpdates(
      Connection conn, int characterId, boolean hasDeleteAt, long directGold, long directDia)
      throws SQLException {
    String activeClause = hasDeleteAt ? " AND delete_at IS NULL" : "";
    if (directGold > 0L) {
      String sql = "UPDATE game_character SET gold = gold + ? WHERE id = ?"
          + activeClause + " AND gold + ? <= " + WALLET_CURRENCY_CAP;
      executeSingleRowUpdate(conn, sql, characterId, directGold);
    }
    if (directDia > 0L) {
      String sql = "UPDATE game_character SET dia = dia + ? WHERE id = ?"
          + activeClause + " AND dia + ? <= " + WALLET_CURRENCY_CAP;
      executeSingleRowUpdate(conn, sql, characterId, directDia);
    }
  }

  private static void executeSingleRowUpdate(
      Connection conn, String sql, int characterId, long amount) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, amount);
      ps.setInt(2, characterId);
      ps.setLong(3, amount);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException(REJECT_WALLET_CAP_OVERFLOW);
      }
    }
  }

  private static boolean recordDoubleEntryLedger(
      Connection conn,
      int characterId,
      int opcode,
      String sourceTag,
      String requestKey,
      long directGold,
      long directDia,
      long goldAfter,
      long diaAfter)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return false;
    }
    UnifiedGameLedgerRepository ledger = new UnifiedGameLedgerRepository(conn, opcode, requestKey);
    if (directGold > 0L) {
      ledger.grant(characterId, sourceTag, "GOLD", 0L, directGold, goldAfter);
    }
    if (directDia > 0L) {
      ledger.grant(characterId, sourceTag, "DIA", 0L, directDia, diaAfter);
    }
    return true;
  }

  private static long deliverOverflowSystemMail(
      Connection conn,
      int characterId,
      String requestKey,
      String mailTitle,
      String mailContent,
      long overflowGold,
      long overflowDia)
      throws SQLException {
    ensureMailDeliveryTable(conn);
    String mailSourceKey = deriveMailSourceKey(requestKey);
    String safeTitle = sanitizeText(mailTitle, DEFAULT_MAIL_TITLE, MAX_MAIL_TITLE_LEN);
    String safeContent = sanitizeText(mailContent, DEFAULT_MAIL_CONTENT, MAX_MAIL_CONTENT_LEN);
    // 严禁在 SYSTEM 邮件回退路径写 escrow:mail:<charId>:<mailId> 分录，避免触发 OrdinaryMailJournal 白名单锁邮。
    return MailService.deliverCurrencyMail(
        conn,
        characterId,
        mailSourceKey,
        safeTitle,
        safeContent,
        (int) overflowGold,
        overflowDia,
        0L,
        DEFAULT_MAIL_SENDER,
        DEFAULT_MAIL_KIND);
  }

  private static void ensureMailDeliveryTable(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
              + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + "source_key TEXT NOT NULL,"
              + "mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
              + "PRIMARY KEY(owner,source_key))");
    }
  }

  /** 由 requestKey 确定性派生满足 [A-Za-z0-9_.:-]{1,100} 的幂等邮件投递键。 */
  public static String deriveMailSourceKey(String requestKey) {
    String clean = requestKey == null ? "" : requestKey.trim();
    String sanitized = clean.replaceAll("[^A-Za-z0-9_.:-]", "_");
    String candidate = "l073:mail:" + sanitized;
    if (candidate.length() <= MAX_MAIL_SOURCE_KEY_LEN && sanitized.equals(clean)) {
      return candidate;
    }
    String digest = sha256HexPrefix(clean, 16);
    int maxPrefixLen = MAX_MAIL_SOURCE_KEY_LEN - "l073:mail:".length() - 1 - digest.length();
    String prefix = sanitized.length() > maxPrefixLen
        ? sanitized.substring(0, Math.max(0, maxPrefixLen))
        : sanitized;
    return "l073:mail:" + prefix + ":" + digest;
  }

  private static String sha256HexPrefix(String text, int hexChars) {
    try {
      byte[] hash = MessageDigest.getInstance("SHA-256")
          .digest(text.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(hash).substring(0, hexChars);
    } catch (NoSuchAlgorithmException unreachable) {
      throw new IllegalStateException("SHA-256 unavailable", unreachable);
    }
  }

  private static String sanitizeText(String raw, String fallback, int maxLen) {
    if (raw == null) {
      return fallback;
    }
    String clean = raw.replace('\0', ' ').trim();
    if (clean.isEmpty()) {
      return fallback;
    }
    return clean.length() > maxLen ? clean.substring(0, maxLen) : clean;
  }

  private static long[] readWallet(Connection conn, int characterId, boolean hasDeleteAt)
      throws SQLException {
    String sql = hasDeleteAt
        ? "SELECT gold, dia FROM game_character WHERE id=? AND delete_at IS NULL"
        : "SELECT gold, dia FROM game_character WHERE id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new long[] {rs.getLong(1), rs.getLong(2)};
      }
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean columnExists(Connection conn, String tableName, String columnName)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(" + tableName + ")");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }
}
