// 【模块职责】拍卖实时打款孤儿参与方兜底胶囊：收款角色存在时走钱包入账或满包退邮件，硬删除时转入孤儿托管账本。
// 【上游入口与下游输出】供 Phase9Auction 实时出价/买断事务传入已加锁 SQLite 连接；下游调用 TradeModels、MailService 与 UnifiedGameLedgerRepository。
// 【线程模型与不变量】仅在调用方 SQLite 写事务内运行，不自行提交；amount<=0 直接跳过，满包存在角色不误判为孤儿，金币严格守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更孤儿分录规则或钱包上限判断后，运行 L077_AuctionDeletedParticipantTest 与 AuctionExpiryAndPriceRegression。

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
 * Zero-conflict orphan credit fallback guard for live auction bidding and buyout settlements.
 */
public final class L077_AuctionOrphanCreditGuard {
  private static final Logger log = LoggerFactory.getLogger(L077_AuctionOrphanCreditGuard.class);
  private static final String AUCTION_SENDER = "拍卖行";
  private static final String AUCTION_MAIL_KIND = "AUCTION";
  private static final int ORPHAN_SETTLEMENT_OPCODE = 0x057B;

  public enum Outcome {
    SKIPPED,
    WALLET_CREDITED,
    MAIL_DELIVERED,
    FORFEITED_TO_ORPHAN
  }

  private L077_AuctionOrphanCreditGuard() {}

  /**
   * Credits gold to an existing character (wallet first, currency mail fallback at 32-bit cap),
   * or forfeits the gold to {@code system:orphan_escrow} when the recipient character was
   * hard-deleted from {@code game_character}.
   */
  public static Outcome creditOrForfeitToOrphan(
      Connection conn,
      long recipientId,
      long amount,
      String escrowAccount,
      String reason,
      String sourceKey,
      String title,
      String content)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (amount <= 0L) {
      return Outcome.SKIPPED;
    }
    if (characterExists(conn, recipientId)) {
      return creditExistingRecipient(conn, recipientId, amount, sourceKey, title, content);
    }
    forfeitToOrphan(conn, recipientId, amount, escrowAccount, reason, sourceKey);
    return Outcome.FORFEITED_TO_ORPHAN;
  }

  private static Outcome creditExistingRecipient(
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

  private static void forfeitToOrphan(
      Connection conn,
      long recipientId,
      long amount,
      String escrowAccount,
      String reason,
      String sourceKey)
      throws SQLException {
    if (escrowAccount == null || escrowAccount.isBlank()) {
      throw new IllegalArgumentException("Escrow account must not be blank");
    }
    if (UnifiedGameLedgerRepository.enabled()) {
      String requestKey = sourceKey == null || sourceKey.isBlank() ? null : sourceKey.trim();
      var ledger = new UnifiedGameLedgerRepository(conn, ORPHAN_SETTLEMENT_OPCODE, requestKey);
      ledger.forfeitToOrphanEscrow(escrowAccount, "GOLD", amount);
    }
    log.warn(
        "Auction orphan participant credit forfeited to orphan escrow: reason={} recipientId={} amount={} escrowAccount={} sourceKey={}",
        reason,
        recipientId,
        amount,
        escrowAccount,
        sourceKey);
  }

  private static boolean characterExists(Connection conn, long characterId) throws SQLException {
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
}
