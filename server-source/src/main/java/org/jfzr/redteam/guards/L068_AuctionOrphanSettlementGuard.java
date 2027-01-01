// 【模块职责】拍卖实时结算孤儿角色入账防线胶囊（L068）：存活角色走钱包/满额转邮件，硬删角色安全记入孤儿托管账本。
// 【上游入口与下游输出】供 Phase9Auction.creditGoldOrMail（L300）在已加锁 SQLite 写事务内调用；下游调用 TradeModels、MailService 与 UnifiedGameLedgerRepository。
// 【线程模型与不变量】纯无状态静态方法，仅在调用方写事务内执行且不自行提交；amount<=0 提前返回，幂等键非空唯一，全链路金币严格守恒。
// 【安全修改指南】修改入账或孤儿分录契约后，执行 python3 server-source/build.py 并运行 org.jfzr.redteam.fuzz.L068_AuctionOrphanSettlementFuzzTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-conflict orphan character settlement guard for live auction bid refunds and buyout proceeds.
 */
public final class L068_AuctionOrphanSettlementGuard {
  private static final Logger log = LoggerFactory.getLogger(L068_AuctionOrphanSettlementGuard.class);
  private static final String AUCTION_SENDER = "拍卖行";
  private static final String AUCTION_MAIL_KIND = "AUCTION";
  private static final String ORPHAN_SYSTEM_ACCOUNT = "system:orphan_escrow";
  private static final String ORPHAN_KEY_PREFIX = "orphan:";
  private static final String ORPHAN_ESCROW_PREFIX = "escrow:";
  private static final int ORPHAN_SETTLEMENT_OPCODE = 0x057B;

  public enum Outcome {
    SKIPPED,
    WALLET_CREDITED,
    MAIL_DELIVERED,
    FORFEITED_TO_ORPHAN
  }

  private L068_AuctionOrphanSettlementGuard() {}

  /**
   * 1-line drop-in guard matching {@code Phase9Auction.creditGoldOrMail} parameters.
   * Credits existing characters via wallet/mail fallback, or forfeits hard-deleted recipients to
   * {@code system:orphan_escrow} with a deterministic unique idempotency key derived from
   * {@code sourceKey}.
   */
  public static Outcome creditOrForfeitOrphan(
      Connection conn,
      long recipientId,
      long amount,
      String sourceKey,
      String title,
      String content)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (amount <= 0L) {
      return Outcome.SKIPPED;
    }
    String normalizedKey = requireSourceKey(sourceKey);
    String escrowAccount = ORPHAN_ESCROW_PREFIX + normalizedKey;
    return creditOrForfeitOrphan(
        conn, recipientId, amount, normalizedKey, escrowAccount, title, content);
  }

  /**
   * Credits gold to an existing character (wallet first, currency mail fallback at 32-bit cap),
   * or records the gold into {@code system:orphan_escrow} when the character was hard-deleted.
   */
  public static Outcome creditOrForfeitOrphan(
      Connection conn,
      long recipientId,
      long amount,
      String sourceKey,
      String escrowAccount,
      String title,
      String content)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (amount <= 0L) {
      return Outcome.SKIPPED;
    }
    if (amount > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Auction settlement amount exceeds 32-bit cap: " + amount);
    }
    String normalizedKey = requireSourceKey(sourceKey);
    String normalizedEscrow = requireEscrowAccount(escrowAccount);
    if (characterExists(conn, recipientId)) {
      return creditExistingCharacter(conn, recipientId, amount, normalizedKey, title, content);
    }
    forfeitOrphanGold(conn, recipientId, amount, normalizedKey, normalizedEscrow);
    return Outcome.FORFEITED_TO_ORPHAN;
  }

  /**
   * Mirrors {@code AuctionListingStore.characterExists}: returns true when a row exists in
   * {@code game_character} (including soft-deleted grace period), false if hard-deleted.
   */
  public static boolean characterExists(Connection conn, long characterId) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (characterId <= 0L) {
      return false;
    }
    try (PreparedStatement query =
        conn.prepareStatement("SELECT 1 FROM game_character WHERE id=? LIMIT 1")) {
      query.setLong(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static Outcome creditExistingCharacter(
      Connection conn, long recipientId, long amount, String sourceKey, String title, String content)
      throws SQLException {
    long current = TradeModels.readCharacterCurrency(conn, recipientId, "gold");
    if (amount <= (long) Integer.MAX_VALUE - current) {
      TradeModels.adjustCharacterCurrency(conn, recipientId, "gold", amount);
      return Outcome.WALLET_CREDITED;
    }
    MailService.deliverCurrencyMail(
        conn,
        recipientId,
        sourceKey,
        title,
        content,
        Math.toIntExact(amount),
        0L,
        0L,
        AUCTION_SENDER,
        AUCTION_MAIL_KIND);
    return Outcome.MAIL_DELIVERED;
  }

  private static void forfeitOrphanGold(
      Connection conn, long recipientId, long amount, String sourceKey, String escrowAccount)
      throws SQLException {
    String requestKey = ORPHAN_KEY_PREFIX + sourceKey;
    if (UnifiedGameLedgerRepository.enabled()) {
      var ledger = new UnifiedGameLedgerRepository(conn, ORPHAN_SETTLEMENT_OPCODE, requestKey);
      ledger.forfeitToOrphanEscrow(escrowAccount, "GOLD", amount);
    }
    log.warn(
        "[L068-orphan-settlement] Auction orphan recipient forfeited to orphan escrow: "
            + "recipientId={} amount={} requestKey={} escrowAccount={}",
        recipientId,
        amount,
        requestKey,
        escrowAccount);
  }

  private static String requireSourceKey(String sourceKey) {
    if (sourceKey == null || sourceKey.isBlank()) {
      throw new IllegalArgumentException("Auction settlement sourceKey must not be blank");
    }
    return sourceKey.trim();
  }

  private static String requireEscrowAccount(String escrowAccount) {
    if (escrowAccount == null || escrowAccount.isBlank()) {
      throw new IllegalArgumentException("Orphan escrow account must not be blank");
    }
    String trimmed = escrowAccount.trim();
    if (ORPHAN_SYSTEM_ACCOUNT.equals(trimmed)) {
      throw new IllegalArgumentException("Escrow source account cannot equal system:orphan_escrow");
    }
    return trimmed;
  }
}
