// 【模块职责】提供 L092 一口价事务外审计补记与满包购买结构化安全兜底胶囊。
// 【上游入口与下游输出】供 Phase9GameplayRouter 异常分支与 Phase9Auction.executeBuyout 接线调用，落盘 p12_market_audit_log 或返回结构化失败码。
// 【线程模型与不变量】事务外审计独占独立连接并做有界重试，绝不覆盖原业务异常；满包拒绝回滚事务，确保买家金币与 ACTIVE 拍品零损坏。
// 【安全修改指南】修改后使用 java -ea org.jfzr.loadlab.L092_AuctionSniperBotWarfareTest 验证事务外审计与满包兜底。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.Callable;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.P12MarketAudit.AbnormalPriceBlockedException;
import org.jfzr.feature.P12MarketAudit.SameAccountTradeException;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Auction.Settlement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Standalone L092 defense capsule for out-of-transaction market audit persistence
 * and structured full-bag buyout handling on the 0x3356 auction buyout path.
 */
public final class L092_BuyoutAuditAndFullBagGuard {
  private static final Logger LOG = LoggerFactory.getLogger(L092_BuyoutAuditAndFullBagGuard.class);

  public static final String ERR_BUYOUT_FULL_BAG = "INVENTORY_SLOTCOUNT_DEFICIENCY";
  public static final String ERR_SAME_ACCOUNT_BLOCK = "SAME_ACCOUNT_BLOCK";
  public static final String ERR_ABNORMAL_PRICE_BLOCK = "ABNORMAL_PRICE_BLOCK";
  public static final String ERR_BUYOUT_REJECTED = "BUYOUT_REJECTED";

  private static final String EVENT_SAME_ACCOUNT_BLOCK = "SAME_ACCOUNT_BLOCK";
  private static final String EVENT_ABNORMAL_PRICE = "ABNORMAL_PRICE";
  private static final String AUCTION_SENDER = "拍卖行";
  private static final int MAX_AUDIT_RETRY_ATTEMPTS = 5;
  private static final long AUDIT_RETRY_BASE_MS = 10L;
  private static final int MAX_CAUSE_UNWRAP_DEPTH = 4;

  private L092_BuyoutAuditAndFullBagGuard() {}

  /**
   * Unchecked structured rejection for full-bag buyouts.
   * Extends IllegalArgumentException so outer SQLite transactions roll back cleanly
   * and Phase9GameplayRouter.dispatchOutcome maps it to a structured status=1 reply.
   */
  public static final class BuyoutFullBagException extends IllegalArgumentException {
    private final long listingId;
    private final long buyerId;
    private final String errorCode;

    public BuyoutFullBagException(long listingId, long buyerId, Throwable cause) {
      super(ERR_BUYOUT_FULL_BAG + " (listingId=" + listingId + ", buyerId=" + buyerId + ")", cause);
      this.listingId = listingId;
      this.buyerId = buyerId;
      this.errorCode = ERR_BUYOUT_FULL_BAG;
    }

    public long listingId() {
      return listingId;
    }

    public long buyerId() {
      return buyerId;
    }

    public String errorCode() {
      return errorCode;
    }
  }

  public record AuditPersistResult(
      boolean persisted, int attempts, String eventType, String failureReason) {}

  public record BuyoutGuardResult(
      int status, String errorCode, Settlement settlement, boolean auditPersisted) {
    public boolean succeeded() {
      return status == 0 && settlement != null;
    }
  }

  /**
   * One-line router hook for Phase9GameplayRouter.dispatchOutcome catch branch.
   * Persists SAME_ACCOUNT_BLOCK / ABNORMAL_PRICE audit events out of transaction
   * using an independent connection. Never throws.
   */
  public static AuditPersistResult recordRejectedAuditOutOfTx(Database db, Throwable rejected) {
    Throwable unwrapped = findAuditBlockException(rejected);
    if (unwrapped instanceof SameAccountTradeException blocked) {
      return recordRejectedAuditOutOfTx(
          db,
          EVENT_SAME_ACCOUNT_BLOCK,
          blocked.channel(),
          blocked.refId(),
          blocked.sellerId(),
          blocked.buyerId(),
          "",
          0L,
          0L,
          0.0,
          "same-account wash-trade blocked (out-of-tx)");
    }
    if (unwrapped instanceof AbnormalPriceBlockedException blocked) {
      return recordRejectedAuditOutOfTx(
          db,
          EVENT_ABNORMAL_PRICE,
          blocked.channel(),
          blocked.refId(),
          blocked.sellerId(),
          blocked.buyerId(),
          blocked.itemId(),
          blocked.unitPrice(),
          blocked.referencePrice(),
          blocked.deviationRatio(),
          "hard-blocked by price deviation threshold (out-of-tx)");
    }
    return new AuditPersistResult(false, 0, "", "not-audit-block-exception");
  }

  /**
   * Persists a blocked market audit row on an independent auto-committed/immediate
   * connection so outer transaction rollback cannot erase the audit record.
   * Bounded retries protect against transient SQLite lock contention and never throw.
   */
  public static AuditPersistResult recordRejectedAuditOutOfTx(
      Database db,
      String eventType,
      String channel,
      long refId,
      long sellerId,
      long buyerId,
      String itemId,
      long unitPrice,
      long referencePrice,
      double deviationRatio,
      String detail) {
    String safeEvent = eventType == null ? "" : eventType.trim();
    String safeChannel = channel == null ? "" : channel.trim();
    if (db == null || safeEvent.isEmpty() || safeChannel.isEmpty()) {
      return new AuditPersistResult(false, 0, safeEvent, "invalid-audit-arguments");
    }
    String safeItem = itemId == null ? "" : itemId;
    String safeDetail = detail == null ? "" : detail;
    long createdAt = System.currentTimeMillis();
    Exception lastError = null;
    for (int attempt = 1; attempt <= MAX_AUDIT_RETRY_ATTEMPTS; attempt++) {
      try {
        persistSingleAttempt(
            db, safeEvent, safeChannel, refId, sellerId, buyerId,
            safeItem, unitPrice, referencePrice, deviationRatio, safeDetail, createdAt);
        return new AuditPersistResult(true, attempt, safeEvent, "");
      } catch (Exception failure) {
        lastError = failure;
        if (!isTransientBusy(failure) || attempt >= MAX_AUDIT_RETRY_ATTEMPTS) {
          logAuditFallback(
              safeEvent, safeChannel, refId, sellerId, buyerId,
              safeItem, unitPrice, referencePrice, deviationRatio, attempt, failure);
          return new AuditPersistResult(false, attempt, safeEvent, failure.getMessage());
        }
        sleepBackoff(attempt);
      }
    }
    String reason = lastError == null ? "unknown-error" : lastError.getMessage();
    return new AuditPersistResult(false, MAX_AUDIT_RETRY_ATTEMPTS, safeEvent, reason);
  }

  /**
   * One-line drop-in guard for Phase9Auction.executeBuyout (L366).
   * Converts checked RewardInventory.Full into unchecked BuyoutFullBagException so
   * the transaction rolls back cleanly (buyer gold untouched, listing stays ACTIVE)
   * and Phase9GameplayRouter returns a structured status=1 reply instead of hanging.
   */
  public static void insertBuyoutItemOrRejectFullBag(
      Connection conn, long buyerId, long listingId, EscrowedItemSpec resolved) throws Exception {
    try {
      TradeModels.insertRestoredItem(conn, buyerId, resolved);
    } catch (RewardInventory.Full bagFull) {
      String itemId = resolved == null ? "" : resolved.itemId();
      LOG.warn(
          "[L092-full-bag] Rejected buyout due to full inventory: listingId={} buyerId={} itemId={} code={}",
          listingId, buyerId, itemId, ERR_BUYOUT_FULL_BAG);
      throw new BuyoutFullBagException(listingId, buyerId, bagFull);
    }
  }

  /**
   * Optional executeCancel-aligned mail delivery fallback for full-bag buyouts.
   * Returns true if delivered via system mail, false if inserted directly into inventory.
   */
  public static boolean insertBuyoutItemOrMailFallback(
      Connection conn, long buyerId, long listingId, EscrowedItemSpec resolved) throws Exception {
    try {
      TradeModels.insertRestoredItem(conn, buyerId, resolved);
      return false;
    } catch (RewardInventory.Full bagFull) {
      MailService.deliverEscrowedItem(
          conn,
          buyerId,
          "auction:buyout-fullbag:" + listingId,
          "拍卖购买到货",
          "背包已满，您在拍卖行一口价购买的物品已通过系统邮件寄出，请及时查收。",
          0,
          0L,
          0L,
          AUCTION_SENDER,
          "AUCTION",
          resolved);
      return true;
    }
  }

  /**
   * Direct guarded wrapper around Phase9Auction.buyout.
   * Catches RewardInventory.Full and market audit blocks, returning a structured result
   * with zero uncaught full-bag exceptions.
   */
  public static BuyoutGuardResult executeBuyoutWithFullBagGuard(
      Database db, long buyerId, long listingId, long nowSec) {
    try {
      Settlement settlement = Phase9Auction.buyout(db, buyerId, listingId, nowSec);
      return new BuyoutGuardResult(0, "", settlement, false);
    } catch (RewardInventory.Full | BuyoutFullBagException fullBag) {
      LOG.warn(
          "[L092-full-bag] Guarded buyout rejected (bag full): listingId={} buyerId={} code={}",
          listingId, buyerId, ERR_BUYOUT_FULL_BAG);
      return new BuyoutGuardResult(1, ERR_BUYOUT_FULL_BAG, null, false);
    } catch (SameAccountTradeException blocked) {
      return new BuyoutGuardResult(1, ERR_SAME_ACCOUNT_BLOCK, null, true);
    } catch (AbnormalPriceBlockedException blocked) {
      return new BuyoutGuardResult(1, ERR_ABNORMAL_PRICE_BLOCK, null, true);
    } catch (IllegalArgumentException rejected) {
      return new BuyoutGuardResult(1, ERR_BUYOUT_REJECTED, null, false);
    } catch (Exception unexpected) {
      LOG.error(
          "[L092-buyout-guard] Unexpected buyout failure: listingId={} buyerId={}",
          listingId, buyerId, unexpected);
      return new BuyoutGuardResult(1, ERR_BUYOUT_REJECTED, null, false);
    }
  }

  /**
   * Generic guarded wrapper for transaction-scoped buyout actions (e.g. wire 0x3356
   * running inside conn.getAutoCommit() == false). Ensures out-of-tx audit persistence
   * on block exceptions and converts RewardInventory.Full into structured rejection.
   */
  public static BuyoutGuardResult executeBuyoutWithFullBagGuard(
      Database db, long buyerId, long listingId, Callable<Settlement> txAction) {
    if (txAction == null) {
      return new BuyoutGuardResult(1, ERR_BUYOUT_REJECTED, null, false);
    }
    try {
      Settlement settlement = txAction.call();
      return new BuyoutGuardResult(0, "", settlement, false);
    } catch (RewardInventory.Full | BuyoutFullBagException fullBag) {
      LOG.warn(
          "[L092-full-bag] Guarded tx buyout rejected (bag full): listingId={} buyerId={} code={}",
          listingId, buyerId, ERR_BUYOUT_FULL_BAG);
      return new BuyoutGuardResult(1, ERR_BUYOUT_FULL_BAG, null, false);
    } catch (IllegalArgumentException rejected) {
      return handleIllegalArgumentRejection(db, rejected);
    } catch (Exception unexpected) {
      if (findFullBagException(unexpected) != null) {
        LOG.warn(
            "[L092-full-bag] Guarded tx buyout rejected (wrapped bag full): listingId={} buyerId={} code={}",
            listingId, buyerId, ERR_BUYOUT_FULL_BAG);
        return new BuyoutGuardResult(1, ERR_BUYOUT_FULL_BAG, null, false);
      }
      LOG.error(
          "[L092-buyout-guard] Unexpected tx buyout failure: listingId={} buyerId={}",
          listingId, buyerId, unexpected);
      return new BuyoutGuardResult(1, ERR_BUYOUT_REJECTED, null, false);
    }
  }

  private static Throwable findFullBagException(Throwable error) {
    Throwable cursor = error;
    for (int depth = 0; depth <= MAX_CAUSE_UNWRAP_DEPTH && cursor != null; depth++) {
      if (cursor instanceof RewardInventory.Full || cursor instanceof BuyoutFullBagException) {
        return cursor;
      }
      cursor = cursor.getCause();
    }
    return null;
  }

  private static BuyoutGuardResult handleIllegalArgumentRejection(
      Database db, IllegalArgumentException rejected) {
    Throwable auditBlock = findAuditBlockException(rejected);
    if (auditBlock instanceof SameAccountTradeException) {
      AuditPersistResult persisted = recordRejectedAuditOutOfTx(db, auditBlock);
      return new BuyoutGuardResult(1, ERR_SAME_ACCOUNT_BLOCK, null, persisted.persisted());
    }
    if (auditBlock instanceof AbnormalPriceBlockedException) {
      AuditPersistResult persisted = recordRejectedAuditOutOfTx(db, auditBlock);
      return new BuyoutGuardResult(1, ERR_ABNORMAL_PRICE_BLOCK, null, persisted.persisted());
    }
    return new BuyoutGuardResult(1, ERR_BUYOUT_REJECTED, null, false);
  }

  private static void persistSingleAttempt(
      Database db,
      String eventType,
      String channel,
      long refId,
      long sellerId,
      long buyerId,
      String itemId,
      long unitPrice,
      long referencePrice,
      double deviationRatio,
      String detail,
      long createdAt) throws Exception {
    TradeModels.runImmediate(
        db,
        conn -> {
          P12MarketAudit.recordAuditEventInTx(
              conn,
              eventType,
              channel,
              refId,
              sellerId,
              buyerId,
              itemId,
              unitPrice,
              referencePrice,
              deviationRatio,
              true,
              detail,
              createdAt);
          return null;
        });
  }

  private static Throwable findAuditBlockException(Throwable error) {
    Throwable cursor = error;
    for (int depth = 0; depth <= MAX_CAUSE_UNWRAP_DEPTH && cursor != null; depth++) {
      if (cursor instanceof SameAccountTradeException
          || cursor instanceof AbnormalPriceBlockedException) {
        return cursor;
      }
      cursor = cursor.getCause();
    }
    return null;
  }

  private static boolean isTransientBusy(Throwable error) {
    Throwable cursor = error;
    for (int depth = 0; depth <= MAX_CAUSE_UNWRAP_DEPTH && cursor != null; depth++) {
      if (cursor instanceof SQLException sqlEx && isBusySqlException(sqlEx)) {
        return true;
      }
      cursor = cursor.getCause();
    }
    return false;
  }

  private static boolean isBusySqlException(SQLException error) {
    int code = error.getErrorCode();
    if (code == 5 || code == 6) {
      return true;
    }
    String message = error.getMessage();
    return message != null
        && (message.contains("SQLITE_BUSY") || message.contains("database is locked"));
  }

  private static void sleepBackoff(int attempt) {
    try {
      Thread.sleep(AUDIT_RETRY_BASE_MS * attempt);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void logAuditFallback(
      String eventType,
      String channel,
      long refId,
      long sellerId,
      long buyerId,
      String itemId,
      long unitPrice,
      long referencePrice,
      double deviationRatio,
      int attempts,
      Exception failure) {
    LOG.warn(
        "[L092-audit-fallback] Failed to persist out-of-tx audit after {} attempt(s): "
            + "event={} channel={} refId={} sellerId={} buyerId={} item={} unit={} ref={} ratio={} reason={}",
        attempts,
        eventType,
        channel,
        refId,
        sellerId,
        buyerId,
        itemId,
        unitPrice,
        referencePrice,
        deviationRatio,
        failure.getMessage());
  }
}
