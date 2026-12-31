// 【模块职责】提供跨直接交易、拍卖/材料拍卖与点券交易所的已删角色三态判定与经济容错结算守卫。
// 【上游入口与下游输出】供 TradeSettlement、Phase9Auction、AuctionEscrow 与 P12CashExchange 委托调用；操作调用方 SQLite 事务。
// 【线程模型与不变量】不自行开启或提交事务；严禁对 HARD_DELETED 角色写背包或发邮件，对存活/软删角色严格遵守 32 位钱包上限与账本守恒。
// 【安全修改指南】变更三态判定、孤儿核销或冷却期策略后，构建并运行 org.jfzr.redteam.fuzz.L055_DeletedEconomyFuzzTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItem;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.TradeModels.TradeCurrency;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Zero-conflict economy fault-tolerance guard for soft-deleted and hard-deleted characters. */
public final class L055_DeletedCharacterEconomyGuard {
  private static final Logger log = LoggerFactory.getLogger(L055_DeletedCharacterEconomyGuard.class);
  private static final Pattern SQL_ALIAS_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
  private static final String DEFAULT_MAIL_SENDER = "冒险者协会";

  public enum CharacterLifeState {
    ACTIVE,
    SOFT_DELETED,
    HARD_DELETED
  }

  public record TradeRefundOutcome(
      String tradeId,
      int itemsReturned,
      int itemsOrphaned,
      long goldReturned,
      long goldOrphaned,
      long diaReturned,
      long diaOrphaned,
      String finalStatus) {}

  public record OrphanCreditAction(
      boolean canCredit,
      CharacterLifeState recipientState,
      boolean shouldForfeitToOrphan,
      String channel,
      long refId,
      long recipientId,
      long amount,
      String reason) {}

  private L055_DeletedCharacterEconomyGuard() {}

  public static CharacterLifeState inspectCharacterState(Connection conn, long characterId)
      throws SQLException {
    requireConnection(conn);
    if (characterId <= 0L || !TradeModels.tableExists(conn, "game_character")) {
      return CharacterLifeState.HARD_DELETED;
    }
    if (!TradeModels.columnExists(conn, "game_character", "delete_at")) {
      return rowExists(conn, "SELECT 1 FROM game_character WHERE id=? LIMIT 1", characterId)
          ? CharacterLifeState.ACTIVE
          : CharacterLifeState.HARD_DELETED;
    }
    return queryDeleteAtState(conn, characterId);
  }

  public static TradeRefundOutcome refundTradeFaultTolerant(Connection conn, String tradeId)
      throws Exception {
    requireConnection(conn);
    if (tradeId == null || tradeId.isBlank()) {
      throw new IllegalArgumentException("tradeId must not be blank");
    }
    String status = loadSessionStatus(conn, tradeId);
    if ("COMMITTED".equals(status) || "ROLLED_BACK".equals(status)) {
      return new TradeRefundOutcome(tradeId, 0, 0, 0L, 0L, 0L, 0L, status);
    }
    int[] itemCounts = settleEscrowedItems(conn, tradeId);
    long[] currencyTotals = settleEscrowedCurrencies(conn, tradeId);
    int updated = executeUpdate(
        conn,
        "UPDATE trade_sessions SET status='ROLLED_BACK',version=version+1,updated_at=? WHERE trade_id=?",
        Instant.now().getEpochSecond(),
        tradeId);
    if (updated != 1) {
      throw new IllegalStateException("Failed to mark trade session ROLLED_BACK: " + tradeId);
    }
    return new TradeRefundOutcome(
        tradeId,
        itemCounts[0],
        itemCounts[1],
        currencyTotals[0],
        currencyTotals[1],
        currencyTotals[2],
        currencyTotals[3],
        "ROLLED_BACK");
  }

  public static boolean canCreditCharacterSafely(Connection conn, long characterId)
      throws SQLException {
    return inspectCharacterState(conn, characterId) != CharacterLifeState.HARD_DELETED;
  }

  public static OrphanCreditAction resolveMissingRecipient(
      Connection conn, String channel, long refId, long recipientId, long amount)
      throws SQLException {
    requireConnection(conn);
    if (amount < 0L) {
      throw new IllegalArgumentException("Credit amount must be non-negative: " + amount);
    }
    String safeChannel = (channel == null || channel.isBlank()) ? "UNKNOWN" : channel.trim();
    CharacterLifeState state = inspectCharacterState(conn, recipientId);
    if (state != CharacterLifeState.HARD_DELETED) {
      return new OrphanCreditAction(
          true, state, false, safeChannel, refId, recipientId, amount, "RECIPIENT_PRESENT");
    }
    log.warn(
        "[L055] Orphan credit write-off required: channel={} refId={} recipientId={} amount={} state={}",
        safeChannel, refId, recipientId, amount, state);
    return new OrphanCreditAction(
        false, state, true, safeChannel, refId, recipientId, amount, "HARD_DELETED_ORPHAN_WRITEOFF");
  }

  public static boolean shouldForfeitExpiredCashEscrow(Connection conn, int sellerId)
      throws SQLException {
    return inspectCharacterState(conn, sellerId) == CharacterLifeState.HARD_DELETED;
  }

  public static String activeSellerFilterClause(String orderAlias) {
    if (orderAlias == null || !SQL_ALIAS_PATTERN.matcher(orderAlias).matches()) {
      throw new IllegalArgumentException("Invalid SQL table alias: " + orderAlias);
    }
    return "EXISTS (SELECT 1 FROM game_character gc WHERE gc.id = "
        + orderAlias
        + ".character_id AND (gc.delete_at IS NULL OR trim(gc.delete_at) = ''))";
  }

  private static CharacterLifeState queryDeleteAtState(Connection conn, long characterId)
      throws SQLException {
    String sql = "SELECT delete_at FROM game_character WHERE id=? LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return CharacterLifeState.HARD_DELETED;
        }
        String deleteAt = rows.getString(1);
        boolean active = deleteAt == null || deleteAt.trim().isEmpty();
        return active ? CharacterLifeState.ACTIVE : CharacterLifeState.SOFT_DELETED;
      }
    }
  }

  private static int[] settleEscrowedItems(Connection conn, String tradeId) throws Exception {
    int returned = 0;
    int orphaned = 0;
    for (EscrowedItem item : loadHeldEscrowedItems(conn, tradeId)) {
      CharacterLifeState ownerState = inspectCharacterState(conn, item.ownerId());
      if (ownerState == CharacterLifeState.HARD_DELETED) {
        markEscrowItemState(conn, item.escrowId(), "SETTLED");
        orphaned++;
        log.warn(
            "[L055] Orphaned trade escrow item for hard-deleted owner: tradeId={} escrowId={} ownerId={} itemUid={}",
            tradeId, item.escrowId(), item.ownerId(), item.itemUid());
        continue;
      }
      restoreEscrowedItem(conn, tradeId, item);
      markEscrowItemState(conn, item.escrowId(), "RETURNED");
      returned++;
    }
    return new int[] {returned, orphaned};
  }

  private static long[] settleEscrowedCurrencies(Connection conn, String tradeId)
      throws SQLException {
    long goldReturned = 0L;
    long goldOrphaned = 0L;
    long diaReturned = 0L;
    long diaOrphaned = 0L;
    for (TradeCurrency row : loadHeldCurrencies(conn, tradeId)) {
      boolean isGold = "GOLD".equals(row.asset());
      CharacterLifeState ownerState = inspectCharacterState(conn, row.ownerId());
      if (ownerState == CharacterLifeState.HARD_DELETED) {
        markEscrowCurrencyState(conn, tradeId, row.ownerId(), row.asset(), "SETTLED");
        if (isGold) {
          goldOrphaned = Math.addExact(goldOrphaned, row.amount());
        } else {
          diaOrphaned = Math.addExact(diaOrphaned, row.amount());
        }
        log.warn(
            "[L055] Orphaned trade escrow currency for hard-deleted owner: tradeId={} ownerId={} asset={} amount={}",
            tradeId, row.ownerId(), row.asset(), row.amount());
        continue;
      }
      if (row.amount() > 0L) {
        refundCurrencyOrMail(conn, tradeId, row.ownerId(), row.asset(), row.amount());
      }
      markEscrowCurrencyState(conn, tradeId, row.ownerId(), row.asset(), "RETURNED");
      if (isGold) {
        goldReturned = Math.addExact(goldReturned, row.amount());
      } else {
        diaReturned = Math.addExact(diaReturned, row.amount());
      }
    }
    return new long[] {goldReturned, goldOrphaned, diaReturned, diaOrphaned};
  }

  private static void refundCurrencyOrMail(
      Connection conn, String tradeId, long ownerId, String asset, long amount) throws SQLException {
    boolean isGold = "GOLD".equals(asset);
    String column = isGold ? "gold" : "dia";
    long current = TradeModels.readCharacterCurrency(conn, ownerId, column);
    if (amount <= (long) Integer.MAX_VALUE - current) {
      TradeModels.adjustCharacterCurrency(conn, ownerId, column, amount);
      return;
    }
    if (amount > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Refund currency exceeds wallet limit: " + amount);
    }
    String sourceKey = "trade-refund-currency:" + tradeId + ":" + ownerId + ":" + asset;
    int goldMail = isGold ? Math.toIntExact(amount) : 0;
    long diaMail = isGold ? 0L : amount;
    MailService.deliverCurrencyMail(
        conn,
        ownerId,
        sourceKey,
        "交易取消退回",
        "钱包已达上限，已将交易托管货币退回至系统邮件。",
        goldMail,
        diaMail,
        0L,
        DEFAULT_MAIL_SENDER,
        "SYSTEM");
  }

  private static void restoreEscrowedItem(Connection conn, String tradeId, EscrowedItem item)
      throws Exception {
    EscrowedItemSpec spec = toSpec(item);
    int remaining = TradeModels.tryMergeRestoredStack(conn, item.ownerId(), spec);
    if (remaining <= 0) {
      return;
    }
    EscrowedItemSpec leftover =
        remaining == spec.stackCount() ? spec : withStackCount(spec, remaining);
    EscrowedItemSpec resolved = TradeModels.resolveNonCollidingUid(conn, item.escrowId(), leftover);
    try {
      TradeModels.insertRestoredItem(conn, item.ownerId(), resolved);
    } catch (RewardInventory.Full bagFull) {
      EscrowedItemSpec mailSafe =
          TradeModels.resolveNonCollidingUidForMail(conn, item.escrowId(), resolved);
      String sourceKey = "trade-refund:" + tradeId + ":" + item.escrowId();
      MailService.deliverEscrowedItem(
          conn,
          item.ownerId(),
          sourceKey,
          "交易取消退回",
          "背包已满，已将交易托管物品退回至系统邮件。",
          0,
          0L,
          0L,
          DEFAULT_MAIL_SENDER,
          "SYSTEM",
          mailSafe);
    }
  }

  private static String loadSessionStatus(Connection conn, String tradeId) throws SQLException {
    String sql = "SELECT status FROM trade_sessions WHERE trade_id=?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tradeId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Trade session not found: " + tradeId);
        }
        return rows.getString(1);
      }
    }
  }

  private static List<EscrowedItem> loadHeldEscrowedItems(Connection conn, String tradeId)
      throws SQLException {
    String sql =
        "SELECT escrow_id,trade_id,owner_id,item_uid,origin_uid,item_id,item_row_id,"
            + "grade,durability,stack_count,enhance_level,option_choice,tab,origin_slot,state "
            + "FROM trade_escrow_items WHERE trade_id=? AND state='HELD' ORDER BY escrow_id";
    List<EscrowedItem> out = new ArrayList<>();
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tradeId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          out.add(
              new EscrowedItem(
                  rows.getLong(1),
                  rows.getString(2),
                  rows.getLong(3),
                  rows.getLong(4),
                  rows.getLong(5),
                  rows.getString(6),
                  rows.getLong(7),
                  rows.getString(8),
                  rows.getDouble(9),
                  rows.getInt(10),
                  rows.getInt(11),
                  rows.getString(12),
                  rows.getInt(13),
                  rows.getInt(14),
                  rows.getString(15)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static List<TradeCurrency> loadHeldCurrencies(Connection conn, String tradeId)
      throws SQLException {
    String sql =
        "SELECT trade_id,owner_id,asset,amount,state FROM trade_escrow_currency "
            + "WHERE trade_id=? AND state='HELD'";
    List<TradeCurrency> out = new ArrayList<>();
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tradeId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          out.add(
              new TradeCurrency(
                  rows.getString(1),
                  rows.getLong(2),
                  rows.getString(3),
                  rows.getLong(4),
                  rows.getString(5)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static void markEscrowItemState(Connection conn, long escrowId, String state)
      throws SQLException {
    int updated = executeUpdate(
        conn,
        "UPDATE trade_escrow_items SET state=? WHERE escrow_id=? AND state='HELD'",
        state,
        escrowId);
    if (updated != 1) {
      throw new IllegalStateException("Failed to update trade_escrow_items state: " + escrowId);
    }
  }

  private static void markEscrowCurrencyState(
      Connection conn, String tradeId, long ownerId, String asset, String state)
      throws SQLException {
    int updated = executeUpdate(
        conn,
        "UPDATE trade_escrow_currency SET state=? "
            + "WHERE trade_id=? AND owner_id=? AND asset=? AND state='HELD'",
        state,
        tradeId,
        ownerId,
        asset);
    if (updated != 1) {
      throw new IllegalStateException(
          "Failed to update trade_escrow_currency state: " + tradeId + ":" + ownerId + ":" + asset);
    }
  }

  private static boolean rowExists(Connection conn, String sql, long id) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, id);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static int executeUpdate(Connection conn, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        stmt.setObject(i + 1, args[i]);
      }
      return stmt.executeUpdate();
    }
  }

  private static void requireConnection(Connection conn) {
    if (conn == null) {
      throw new IllegalArgumentException("SQLite connection must not be null");
    }
  }

  private static EscrowedItemSpec toSpec(EscrowedItem item) {
    return new EscrowedItemSpec(
        item.itemUid(),
        item.originUid(),
        item.itemId(),
        item.itemRowId(),
        item.grade(),
        item.durability(),
        item.stackCount(),
        item.enhanceLevel(),
        item.optionChoice(),
        item.tab(),
        item.originSlot());
  }

  private static EscrowedItemSpec withStackCount(EscrowedItemSpec spec, int stackCount) {
    return new EscrowedItemSpec(
        spec.itemUid(),
        spec.originUid(),
        spec.itemId(),
        spec.itemRowId(),
        spec.grade(),
        spec.durability(),
        stackCount,
        spec.enhanceLevel(),
        spec.optionChoice(),
        spec.tab(),
        spec.originSlot());
  }
}
