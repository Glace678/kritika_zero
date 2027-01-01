/* 【模块职责】将线上双人面对面交易的已结算快照原子写入复式账本，确保双边余额守恒、税费入账与托管户归零。
 * 【上游入口与下游输出】由 TradeSettlement.commit 在同一 BEGIN IMMEDIATE 事务提交前调用，写入 economy_ledger_tx、economy_double_entry_journal 与 economy_system_account。
 * 【线程模型与不变量】无内部共享状态，不自行开/提交事务；以 "trade:" + tradeId 保证严格幂等，借贷净额与托管期末余额恒为 0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更税率或账本校验规则后，复跑 TradeEscrowTamperFuzzTest 与 PhaseDEconomyRegression。
 */

package org.jfzr.redteam.guards;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.item;
import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.player;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels.SettlementResult;
import org.jfzr.economy.TradeModels.TradeSession;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12SocialService;

public final class L067_LiveTradeLedgerBridgeGuard {
  public static final String TRADE_KEY_PREFIX = "trade:";
  public static final String TRADE_FEE_ACCOUNT = "system:trade_fee";
  public static final int TRADE_SETTLE_OPCODE = P12SocialService.OP_TRADE_SECOND_CONFIRM;

  private L067_LiveTradeLedgerBridgeGuard() {}

  public record TransferredItem(
      long fromCharacterId,
      long toCharacterId,
      long itemUid,
      String itemId,
      int stackCount) {}

  public record TradeLedgerCommitSnapshot(
      String tradeId,
      long initiatorId,
      long partnerId,
      long initiatorGoldBefore,
      long partnerGoldBefore,
      long initiatorDiaBefore,
      long partnerDiaBefore,
      long initiatorGoldOffered,
      long partnerGoldOffered,
      long initiatorDiaOffered,
      long partnerDiaOffered,
      long initiatorGoldAfter,
      long partnerGoldAfter,
      long initiatorDiaAfter,
      long partnerDiaAfter,
      long totalDiaFee,
      List<TransferredItem> transferredItems) {
    public TradeLedgerCommitSnapshot {
      transferredItems = transferredItems == null ? List.of() : List.copyOf(transferredItems);
    }
  }

  public record TradeLedgerReceipt(
      long txId,
      String requestKey,
      int doubleEntryRows,
      long totalDiaFee,
      long escrowGoldBalance,
      long escrowDiaBalance,
      int itemsRecorded) {}

  public static TradeLedgerReceipt recordCommittedTrade(
      Connection connection, TradeLedgerCommitSnapshot snapshot) throws SQLException {
    if (connection == null || snapshot == null) {
      throw new IllegalArgumentException("Connection and trade snapshot are required");
    }
    validateSnapshot(snapshot);
    String requestKey = TRADE_KEY_PREFIX + snapshot.tradeId();
    UnifiedGameLedgerRepository ledger =
        new UnifiedGameLedgerRepository(connection, TRADE_SETTLE_OPCODE, requestKey);
    StockIdentity.assertWallet(
        connection, snapshot.initiatorId(), snapshot.initiatorGoldAfter(), snapshot.initiatorDiaAfter());
    StockIdentity.assertWallet(
        connection, snapshot.partnerId(), snapshot.partnerGoldAfter(), snapshot.partnerDiaAfter());
    postCurrency(
        ledger, requestKey, "GOLD", snapshot.initiatorId(), snapshot.partnerId(),
        snapshot.initiatorGoldOffered(), snapshot.partnerGoldOffered(),
        snapshot.initiatorGoldBefore(), snapshot.partnerGoldBefore(),
        snapshot.initiatorGoldAfter(), snapshot.partnerGoldAfter());
    postCurrency(
        ledger, requestKey, "DIA", snapshot.initiatorId(), snapshot.partnerId(),
        snapshot.initiatorDiaOffered(), snapshot.partnerDiaOffered(),
        snapshot.initiatorDiaBefore(), snapshot.partnerDiaBefore(),
        snapshot.initiatorDiaAfter(), snapshot.partnerDiaAfter());
    postItems(connection, ledger, snapshot);
    return verifyPostWriteInvariants(connection, requestKey, snapshot);
  }

  public static TradeLedgerReceipt ensureOrVerifyRecorded(
      Connection connection, TradeLedgerCommitSnapshot snapshot) throws SQLException {
    if (connection == null || snapshot == null) {
      throw new IllegalArgumentException("Connection and trade snapshot are required");
    }
    validateSnapshot(snapshot);
    String requestKey = TRADE_KEY_PREFIX + snapshot.tradeId();
    if (hasExistingLedgerTx(connection, requestKey)) {
      return verifyPostWriteInvariants(connection, requestKey, snapshot);
    }
    return recordCommittedTrade(connection, snapshot);
  }

  public static TradeLedgerCommitSnapshot captureFromSettledTransaction(
      Connection connection, TradeSession session, SettlementResult settled) throws SQLException {
    if (connection == null || session == null || settled == null) {
      throw new IllegalArgumentException("Connection, session, and settlement result are required");
    }
    if (!"COMMITTED".equals(settled.status()) || !session.tradeId().equals(settled.tradeId())) {
      throw new BusinessRejectionException("Settlement result does not match committed trade");
    }
    long[] offers = loadSettledCurrencyOffers(connection, session);
    long initFee = TradeTransactionService.calculateDiaFee(offers[2]);
    long partnerFee = TradeTransactionService.calculateDiaFee(offers[3]);
    long initGoldBefore = Math.addExact(
        Math.subtractExact(settled.initiatorGoldAfter(), offers[1]), offers[0]);
    long partnerGoldBefore = Math.addExact(
        Math.subtractExact(settled.partnerGoldAfter(), offers[0]), offers[1]);
    long initDiaBefore = Math.addExact(
        Math.subtractExact(settled.initiatorDiaAfter(), offers[3] - partnerFee), offers[2]);
    long partnerDiaBefore = Math.addExact(
        Math.subtractExact(settled.partnerDiaAfter(), offers[2] - initFee), offers[3]);
    List<TransferredItem> items = loadSettledItems(connection, session);
    return new TradeLedgerCommitSnapshot(
        session.tradeId(),
        session.initiatorId(),
        session.partnerId(),
        initGoldBefore,
        partnerGoldBefore,
        initDiaBefore,
        partnerDiaBefore,
        offers[0],
        offers[1],
        offers[2],
        offers[3],
        settled.initiatorGoldAfter(),
        settled.partnerGoldAfter(),
        settled.initiatorDiaAfter(),
        settled.partnerDiaAfter(),
        settled.diaFee(),
        items);
  }

  private static void validateSnapshot(TradeLedgerCommitSnapshot s) {
    if (s.tradeId() == null || s.tradeId().isBlank()) {
      throw new BusinessRejectionException("Missing tradeId");
    }
    if (s.initiatorId() <= 0L || s.partnerId() <= 0L || s.initiatorId() == s.partnerId()) {
      throw new BusinessRejectionException("Invalid trade participants");
    }
    validateAmountBounds(s);
    boolean empty = s.initiatorGoldOffered() == 0L && s.partnerGoldOffered() == 0L
        && s.initiatorDiaOffered() == 0L && s.partnerDiaOffered() == 0L
        && s.transferredItems().isEmpty();
    if (empty) {
      throw new BusinessRejectionException("Cannot record empty trade in double-entry ledger");
    }
    long initFee = TradeTransactionService.calculateDiaFee(s.initiatorDiaOffered());
    long partnerFee = TradeTransactionService.calculateDiaFee(s.partnerDiaOffered());
    long expectedFee = Math.addExact(initFee, partnerFee);
    if (s.totalDiaFee() != expectedFee) {
      throw new BusinessRejectionException("Trade diamond fee mismatch");
    }
    validateBilateralConservation(s, initFee, partnerFee);
    validateItemsShape(s);
  }

  private static void validateAmountBounds(TradeLedgerCommitSnapshot s) {
    long[] values = {
        s.initiatorGoldBefore(), s.partnerGoldBefore(), s.initiatorDiaBefore(), s.partnerDiaBefore(),
        s.initiatorGoldOffered(), s.partnerGoldOffered(), s.initiatorDiaOffered(), s.partnerDiaOffered(),
        s.initiatorGoldAfter(), s.partnerGoldAfter(), s.initiatorDiaAfter(), s.partnerDiaAfter(),
        s.totalDiaFee()
    };
    for (long value : values) {
      if (value < 0L || value > Integer.MAX_VALUE) {
        throw new BusinessRejectionException("Trade currency out of bounds: " + value);
      }
    }
    if (s.initiatorGoldOffered() > s.initiatorGoldBefore()
        || s.partnerGoldOffered() > s.partnerGoldBefore()
        || s.initiatorDiaOffered() > s.initiatorDiaBefore()
        || s.partnerDiaOffered() > s.partnerDiaBefore()) {
      throw new BusinessRejectionException("Offered currency exceeds pre-trade balance");
    }
  }

  private static void validateBilateralConservation(
      TradeLedgerCommitSnapshot s, long initFee, long partnerFee) {
    long expectedInitGold = s.initiatorGoldBefore() - s.initiatorGoldOffered() + s.partnerGoldOffered();
    long expectedPartnerGold = s.partnerGoldBefore() - s.partnerGoldOffered() + s.initiatorGoldOffered();
    long expectedInitDia =
        s.initiatorDiaBefore() - s.initiatorDiaOffered() + (s.partnerDiaOffered() - partnerFee);
    long expectedPartnerDia =
        s.partnerDiaBefore() - s.partnerDiaOffered() + (s.initiatorDiaOffered() - initFee);
    if (expectedInitGold != s.initiatorGoldAfter() || expectedPartnerGold != s.partnerGoldAfter()) {
      throw new BusinessRejectionException("Unbalanced trade gold conservation");
    }
    if (expectedInitDia != s.initiatorDiaAfter() || expectedPartnerDia != s.partnerDiaAfter()) {
      throw new BusinessRejectionException("Unbalanced trade diamond conservation");
    }
    long totalGoldBefore = Math.addExact(s.initiatorGoldBefore(), s.partnerGoldBefore());
    long totalGoldAfter = Math.addExact(s.initiatorGoldAfter(), s.partnerGoldAfter());
    long totalDiaBefore = Math.addExact(s.initiatorDiaBefore(), s.partnerDiaBefore());
    long totalDiaAfter = Math.addExact(
        Math.addExact(s.initiatorDiaAfter(), s.partnerDiaAfter()), s.totalDiaFee());
    if (totalGoldBefore != totalGoldAfter || totalDiaBefore != totalDiaAfter) {
      throw new BusinessRejectionException("Aggregate trade conservation violation");
    }
  }

  private static void validateItemsShape(TradeLedgerCommitSnapshot s) {
    Set<Long> seenUids = new HashSet<>();
    for (TransferredItem moved : s.transferredItems()) {
      if (moved == null || moved.itemUid() <= 0L || moved.stackCount() <= 0
          || moved.itemId() == null || moved.itemId().isBlank()) {
        throw new BusinessRejectionException("Invalid transferred item payload");
      }
      boolean forward = moved.fromCharacterId() == s.initiatorId()
          && moved.toCharacterId() == s.partnerId();
      boolean reverse = moved.fromCharacterId() == s.partnerId()
          && moved.toCharacterId() == s.initiatorId();
      if (!forward && !reverse) {
        throw new BusinessRejectionException("Transferred item endpoints do not match trade participants");
      }
      if (!seenUids.add(moved.itemUid())) {
        throw new BusinessRejectionException("Duplicate transferred item UID: " + moved.itemUid());
      }
    }
  }

  private static void postCurrency(
      UnifiedGameLedgerRepository ledger,
      String escrow,
      String asset,
      long initiatorId,
      long partnerId,
      long offerA,
      long offerB,
      long startA,
      long startB,
      long endA,
      long endB)
      throws SQLException {
    String accountA = player(initiatorId);
    String accountB = player(partnerId);
    long feeA = "DIA".equals(asset) ? TradeTransactionService.calculateDiaFee(offerA) : 0L;
    long feeB = "DIA".equals(asset) ? TradeTransactionService.calculateDiaFee(offerB) : 0L;
    long netA = offerA - feeA;
    long netB = offerB - feeB;
    long fees = feeA + feeB;
    if (offerA > 0L) {
      ledger.transfer(accountA, escrow, asset, 0L, offerA, startA - offerA, offerA);
    }
    if (offerB > 0L) {
      ledger.transfer(accountB, escrow, asset, 0L, offerB, startB - offerB, offerA + offerB);
    }
    if (netA > 0L) {
      ledger.transfer(escrow, accountB, asset, 0L, netA, netB + fees, endB);
    }
    if (netB > 0L) {
      ledger.transfer(escrow, accountA, asset, 0L, netB, fees, endA);
    }
    if (fees > 0L) {
      ledger.fee(escrow, fees);
    }
  }

  private static void postItems(
      Connection connection,
      UnifiedGameLedgerRepository ledger,
      TradeLedgerCommitSnapshot snapshot)
      throws SQLException {
    for (TransferredItem moved : snapshot.transferredItems()) {
      StockIdentity.assertStack(
          connection, moved.toCharacterId(), moved.itemUid(), moved.itemId(), moved.stackCount());
      ledger.transfer(
          player(moved.fromCharacterId()),
          player(moved.toCharacterId()),
          item(moved.itemId()),
          moved.itemUid(),
          moved.stackCount(),
          0L,
          moved.stackCount());
    }
  }

  private static TradeLedgerReceipt verifyPostWriteInvariants(
      Connection connection, String requestKey, TradeLedgerCommitSnapshot snapshot)
      throws SQLException {
    long txCount = queryScalar(
        connection, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?", requestKey);
    if (txCount != 1L) {
      throw new BusinessRejectionException("Expected single ledger tx for " + requestKey);
    }
    long txId = queryScalar(connection, "SELECT tx_id FROM economy_ledger_tx WHERE request_key=?", requestKey);
    long opcode = queryScalar(connection, "SELECT reason_opcode FROM economy_ledger_tx WHERE tx_id=?", txId);
    if (opcode != TRADE_SETTLE_OPCODE) {
      throw new BusinessRejectionException("Unexpected ledger opcode for " + requestKey + ": " + opcode);
    }
    int rows = (int) queryScalar(
        connection, "SELECT COUNT(*) FROM economy_double_entry_journal WHERE tx_id=?", txId);
    int expectedRows = expectedJournalRows(snapshot);
    if (rows <= 0 || (rows & 1) != 0 || rows != expectedRows) {
      throw new BusinessRejectionException(
          "Incomplete or mismatched double-entry rows for " + requestKey + ": got=" + rows + " expected=" + expectedRows);
    }
    long unbalancedPairs = queryScalar(
        connection,
        "SELECT COUNT(*) FROM ("
            + "SELECT pair_no FROM economy_double_entry_journal WHERE tx_id=? GROUP BY pair_no "
            + "HAVING COUNT(*)<>2 OR SUM(delta_amount)<>0 OR SUM(side)<>0"
            + ")",
        txId);
    if (unbalancedPairs != 0L) {
      throw new BusinessRejectionException("Unbalanced double-entry journal pairs for " + requestKey);
    }
    long escrowGold = queryEscrowNetBalance(connection, txId, requestKey, "GOLD");
    long escrowDia = queryEscrowNetBalance(connection, txId, requestKey, "DIA");
    if (escrowGold != 0L || escrowDia != 0L) {
      throw new BusinessRejectionException(
          "Escrow account did not zero out: gold=" + escrowGold + " dia=" + escrowDia);
    }
    verifyJournalAmounts(connection, txId, requestKey, snapshot);
    return new TradeLedgerReceipt(
        txId, requestKey, rows, snapshot.totalDiaFee(), escrowGold, escrowDia,
        snapshot.transferredItems().size());
  }

  private static boolean hasExistingLedgerTx(Connection connection, String requestKey) throws SQLException {
    long tables = queryScalar(connection,
        "SELECT COUNT(*) FROM sqlite_master WHERE type='table' "
            + "AND name IN ('economy_ledger_tx','economy_double_entry_journal')");
    if (tables == 0L) {
      return false;
    }
    if (tables != 2L) {
      throw new BusinessRejectionException("Incomplete double-entry ledger schema");
    }
    return queryScalar(connection, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?", requestKey) > 0L;
  }

  private static int expectedJournalRows(TradeLedgerCommitSnapshot s) {
    long initNetDia = s.initiatorDiaOffered() - TradeTransactionService.calculateDiaFee(s.initiatorDiaOffered());
    long partnerNetDia = s.partnerDiaOffered() - TradeTransactionService.calculateDiaFee(s.partnerDiaOffered());
    int rows = s.transferredItems().size() * 2;
    for (long gold : new long[] {s.initiatorGoldOffered(), s.partnerGoldOffered()}) {
      if (gold > 0L) {
        rows += 4;
      }
    }
    for (long dia : new long[] {
        s.initiatorDiaOffered(), s.partnerDiaOffered(), initNetDia, partnerNetDia, s.totalDiaFee()}) {
      if (dia > 0L) {
        rows += 2;
      }
    }
    return rows;
  }

  private static void verifyJournalAmounts(
      Connection connection, long txId, String requestKey, TradeLedgerCommitSnapshot s) throws SQLException {
    String inSql = "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal "
        + "WHERE tx_id=? AND side=1 AND sink_account=? AND asset_type=?";
    long goldIn = queryScalar(connection, inSql, txId, requestKey, "GOLD");
    long diaIn = queryScalar(connection, inSql, txId, requestKey, "DIA");
    long feeIn = queryScalar(connection, inSql, txId, TRADE_FEE_ACCOUNT, "DIA");
    long itemPairs = queryScalar(connection,
        "SELECT COUNT(*) FROM economy_double_entry_journal WHERE tx_id=? AND side=1 AND asset_type GLOB 'ITEM:*'",
        txId);
    if (goldIn != s.initiatorGoldOffered() + s.partnerGoldOffered()
        || diaIn != s.initiatorDiaOffered() + s.partnerDiaOffered()
        || feeIn != s.totalDiaFee()
        || itemPairs != s.transferredItems().size()) {
      throw new BusinessRejectionException("Ledger journal amount mismatch for " + requestKey);
    }
  }

  private static long queryEscrowNetBalance(
      Connection connection, long txId, String escrowAccount, String asset) throws SQLException {
    String sql = "SELECT COALESCE(SUM(CASE "
        + "WHEN side=1 AND sink_account=? THEN delta_amount "
        + "WHEN side=-1 AND source_account=? THEN delta_amount "
        + "ELSE 0 END), 0) "
        + "FROM economy_double_entry_journal WHERE tx_id=? AND asset_type=?";
    return queryScalar(connection, sql, escrowAccount, escrowAccount, txId, asset);
  }

  private static long[] loadSettledCurrencyOffers(Connection connection, TradeSession session)
      throws SQLException {
    long[] offers = new long[4]; // [initGold, partnerGold, initDia, partnerDia]
    String sql = "SELECT owner_id, asset, amount FROM trade_escrow_currency "
        + "WHERE trade_id=? AND state='SETTLED'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, session.tradeId());
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          assignSettledCurrency(offers, session, rows.getLong(1), rows.getString(2), rows.getLong(3));
        }
      }
    }
    return offers;
  }

  private static void assignSettledCurrency(
      long[] offers, TradeSession session, long ownerId, String asset, long amount) {
    boolean isInit = ownerId == session.initiatorId();
    boolean isPartner = ownerId == session.partnerId();
    if (!isInit && !isPartner) {
      throw new BusinessRejectionException("Unexpected currency escrow owner: " + ownerId);
    }
    if ("GOLD".equals(asset)) {
      offers[isInit ? 0 : 1] = amount;
    } else if ("DIA".equals(asset)) {
      offers[isInit ? 2 : 3] = amount;
    } else {
      throw new BusinessRejectionException("Unsupported settled escrow asset: " + asset);
    }
  }

  private static List<TransferredItem> loadSettledItems(Connection connection, TradeSession session)
      throws SQLException {
    List<TransferredItem> items = new ArrayList<>();
    String sql = "SELECT owner_id, item_uid, item_id, stack_count FROM trade_escrow_items "
        + "WHERE trade_id=? AND state='SETTLED' ORDER BY escrow_id";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, session.tradeId());
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          long from = rows.getLong(1);
          long to = from == session.initiatorId() ? session.partnerId() : session.initiatorId();
          items.add(new TransferredItem(from, to, rows.getLong(2), rows.getString(3), rows.getInt(4)));
        }
      }
    }
    return List.copyOf(items);
  }

  private static long queryScalar(Connection connection, String sql, Object... params)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        stmt.setObject(i + 1, params[i]);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Expected scalar ledger result");
        }
        return rows.getLong(1);
      }
    }
  }
}
