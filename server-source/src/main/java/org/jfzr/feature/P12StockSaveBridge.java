/*
 * 【模块职责】把交易、点券兑换与批量出售落入角色主存档及复式账本。
 * 【上游入口与下游输出】P12 服务调用；0x5005、0xFA1F、0xBB33、0x057A、0xCB21 同步变更角色、库存、托管和流水。
 * 【线程模型与不变量】沿用 runAtomic 的 IMMEDIATE 或 SAVEPOINT；失败整单回滚，UID 不能分身。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动槽位或税率后运行 ZenithLedgerRegression 及 P12DeepeningRegression。
 */
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.economy.zenith.CashEscrow;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.TradeJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.util.SlotKey;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

/**
 * Feature-flagged, rollback-safe atomic bridge between Phase 12 Waves 1-5 economy/inventory/trade
 * mutations and stock save tables ({@code game_character}, {@code character_inventory}).
 *
 * <p>Enabled by default unless stock sync or the main ledger is disabled, and automatically
 * disabled whenever {@code -Djfzr.p12.waves=false}. Every stock mutation executes inside the same
 * SQLite transaction ({@link P12WaveStateDao#runAtomic}) as the corresponding {@code p12_*} ledger
 * write, enforcing non-negative wallet CAS, 1-to-1 equipment UID conservation, and live
 * Bellman-Ford zero-arbitrage checks with full rollback on any rejection.
 */
public final class P12StockSaveBridge {
  public static final String STOCK_SYNC_FLAG = "jfzr.p12.stockSync";
  public static final String STOCK_GOLD_SYNC_KEY = "_p12StockGoldSync";
  private static final long PET_ADOPT_GOLD_COST = 500L;
  private static final long JEWEL_UPGRADE_GOLD_COST = 250L;
  private static final AtomicLong UID_SEQUENCE =
      new AtomicLong((System.currentTimeMillis() & 0x7FFFFFFFL) << 16);

  private P12StockSaveBridge() {}

  public enum Outcome {
    COMMITTED,
    REJECTED,
    NOT_APPLICABLE
  }

  public record StockActionResult(Outcome outcome, long primaryId, long secondaryValue) {
    public boolean applied() {
      return this.outcome == Outcome.COMMITTED;
    }

    public boolean rejected() {
      return this.outcome == Outcome.REJECTED;
    }
  }

  /** One item entry decoded from binary {@code 0xFA1F ShopSystem::SellItems}. */
  public record SellItemRequest(int tabCategory, int slotIndex, int count) {}

  private record OwnedRow(long rowId, int tab, int slotIndex, long canonicalUid) {}

  public static boolean isEnabled() {
    return P12WaveRouter.isEnabled()
        && UnifiedGameLedgerRepository.enabled()
        && Boolean.parseBoolean(System.getProperty(STOCK_SYNC_FLAG, "true"));
  }

  static boolean hasStockOwner(P12WaveStateDao dao, int character) {
    if (!isEnabled()) {
      return false;
    }
    try (var connection = dao.database().open()) {
      return hasStockTable(connection, "game_character") && hasStockCharacter(connection, character);
    } catch (SQLException failure) {
      throw new IllegalStateException("Could not verify selected stock character", failure);
    }
  }

  private static boolean explicitStockSync() {
    return isEnabled() && Boolean.getBoolean(STOCK_SYNC_FLAG);
  }

  /** Resolves a real 64-bit stock inventory UID from {@code (character_id, slot_index)}. */
  public static long resolveStockItemUidBySlot(
      P12WaveStateDao stateDao, int characterId, int slotIndex) {
    return resolveStockItemUidBySlot(stateDao, characterId, -1, slotIndex);
  }

  /** Resolves a real 64-bit stock inventory UID from {@code (character_id, tab, slot_index)}. */
  public static long resolveStockItemUidBySlot(
      P12WaveStateDao stateDao, int characterId, int tabIndex, int slotIndex) {
    if (!isEnabled() || stateDao == null || characterId <= 0 || slotIndex < 0) {
      return -1L;
    }
    try (Connection connection = stateDao.database().open()) {
      if (!hasStockTable(connection, "character_inventory")) {
        return -1L;
      }
      boolean filterTab = tabIndex >= 0 && hasColumn(connection, "character_inventory", "tab");
      String sql =
          filterTab
              ? "SELECT id, item_serial, COALESCE(item_serial_hi, 0) FROM character_inventory "
                  + "WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0 LIMIT 2"
              : "SELECT id, item_serial, COALESCE(item_serial_hi, 0) FROM character_inventory "
                  + "WHERE character_id = ? AND slot_index = ? AND equipped = 0 LIMIT 2";
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setInt(1, characterId);
        if (filterTab) {
          statement.setInt(2, tabIndex);
          statement.setInt(3, slotIndex);
        } else {
          statement.setInt(2, slotIndex);
        }
        try (ResultSet rows = statement.executeQuery()) {
          if (rows.next()) {
            long serial64 = (rows.getLong(3) << 32) | (rows.getLong(2) & 0xFFFFFFFFL);
            long uid = serial64 != 0L ? serial64 : rows.getLong(1);
            return rows.next() ? -1L : uid;
          }
        }
      }
    } catch (SQLException ignored) {
      return -1L;
    }
    return -1L;
  }

  /**
   * Atomically settles a bilateral trade against {@code game_character} (gold/dia with 5% dia fee),
   * {@code character_inventory} (in-place 1-to-1 UID ownership transfer), and
   * {@code p12_trade_escrow} inside a single SQLite transaction.
   */
  public static Outcome commitBilateralTradeAtomic(
      P12WaveStateDao stateDao,
      P12SocialService.TradeEscrowState beforeCommit,
      P12SocialService.TradeEscrowState afterCommit,
      String itemsACsvAfter,
      String itemsBCsvAfter) {
    return commitBilateralTradeAtomic(stateDao, beforeCommit, afterCommit, itemsACsvAfter, itemsBCsvAfter, null);
  }

  static Outcome commitBilateralTradeAtomic(
      P12WaveStateDao stateDao,
      P12SocialService.TradeEscrowState beforeCommit,
      P12SocialService.TradeEscrowState afterCommit,
      String itemsACsvAfter, String itemsBCsvAfter, Map<Long, Integer> quantities) {
    if (!isEnabled() || stateDao == null) {
      return Outcome.NOT_APPLICABLE;
    }
    int partyA = beforeCommit.initiatorId();
    int partyB = beforeCommit.partnerId();
    try {
      return stateDao.runAtomic(
          true,
          connection -> {
            if (!hasStockTable(connection, "game_character")) {
              return Outcome.NOT_APPLICABLE;
            }
            if (partyA <= 0 || partyB <= 0 || partyA == partyB
                || !hasStockCharacter(connection, partyA) || !hasStockCharacter(connection, partyB)
                || !TradeJournal.ids(afterCommit.itemsA()).equals(itemsACsvAfter)
                || !TradeJournal.ids(afterCommit.itemsB()).equals(itemsBCsvAfter)) {
              throw new BusinessRejectionException("Invalid trade identity or missing participant");
            }
            var journal = new TradeJournal(connection, beforeCommit, afterCommit, quantities);
            applyBilateralWalletSwap(connection, partyA, partyB, beforeCommit, journal);
            applyBilateralInventorySwap(connection, partyA, partyB, beforeCommit, journal);
            writeCommittedEscrowRow(connection, afterCommit, itemsACsvAfter, itemsBCsvAfter);
            return Outcome.COMMITTED;
          });
    } catch (BusinessRejectionException rejected) {
      return Outcome.REJECTED;
    }
  }

  /** Atomically escrows seller gold from {@code game_character} into a LISTED exchange order. */
  public static StockActionResult registerCashExchangeGoldAtomic(
      P12WaveStateDao stateDao, int characterId, long goldAmount, float rate) {
    if (!Float.isFinite(rate) || rate <= 0 || goldAmount <= 0 || goldAmount > Integer.MAX_VALUE) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
    // Only for older server-side callers. Reject ambiguous non-integral quotations.
    double quotient = (double) goldAmount / rate;
    if (quotient != Math.rint(quotient)) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
    return registerQuotedGoldAtomic(stateDao, characterId, goldAmount, (long) quotient);
  }

  public static StockActionResult registerQuotedGoldAtomic(
      P12WaveStateDao stateDao, int characterId, long goldAmount, long salePrice) {
    if (salePrice <= 0L || salePrice > Integer.MAX_VALUE) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
    float rate = (float) ((double) goldAmount / salePrice);
    if (!isEnabled() || stateDao == null || characterId <= 0) {
      return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
    }
    if (!P12EconomyService.enforceRuntimeArbitrageGuard(stateDao)) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
    long nowMillis = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true,
          connection -> {
            if (!hasStockTable(connection, "game_character")) {
              return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
            }
            if (!hasStockCharacter(connection, characterId)) {
              throw new BusinessRejectionException("Unknown stock owner");
            }
            if (goldAmount <= 0L
                || goldAmount > Integer.MAX_VALUE
                || !Float.isFinite(rate)
                || rate <= 0.0F) {
              throw new BusinessRejectionException("Invalid gold amount or exchange rate");
            }
            long nextGold = adjustCharacterWallet(connection, characterId, -goldAmount, 0L)[0];
            long orderId = insertExchangeOrder(connection, characterId, goldAmount, rate, nowMillis);
            new CashEscrow(orderId, characterId, goldAmount, salePrice).register(connection, nextGold);
            return new StockActionResult(Outcome.COMMITTED, orderId, nextGold);
          });
    } catch (BusinessRejectionException rejected) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
  }

  /** Atomically cancels seller's LISTED order and refunds escrowed gold to {@code game_character}. */
  public static StockActionResult unregisterCashExchangeGoldAtomic(
      P12WaveStateDao stateDao, int characterId, long orderId) {
    if (!isEnabled() || stateDao == null || characterId <= 0 || orderId <= 0L) {
      return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
    }
    long nowMillis = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true,
          connection -> {
            if (!hasStockTable(connection, "game_character")) {
              return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
            }
            if (!hasStockCharacter(connection, characterId)) {
              throw new BusinessRejectionException("Unknown stock owner");
            }
            long refundGold = cancelListedOrderInTx(connection, orderId, characterId, nowMillis);
            if (refundGold <= 0L) {
              throw new BusinessRejectionException("Order not LISTED for seller");
            }
            var quote = CashEscrow.withdraw(connection, orderId, characterId, refundGold);
            long nextGold = adjustCharacterWallet(connection, characterId, refundGold, 0L)[0];
            quote.cancel(connection, nextGold);
            return new StockActionResult(Outcome.COMMITTED, orderId, nextGold);
          });
    } catch (BusinessRejectionException rejected) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
  }

  /** Atomically matches a LISTED exchange order, settling gold and dia across buyer and seller. */
  public static StockActionResult buyCashExchangeGoldAtomic(
      P12WaveStateDao stateDao, int buyerId, long orderId, String idemKey, long declaredDiaCost) {
    return buyQuotedGoldAtomic(stateDao, buyerId, orderId, idemKey, -1L, declaredDiaCost);
  }

  static StockActionResult buyQuotedGoldAtomic(
      P12WaveStateDao stateDao, int buyerId, long orderId, String idemKey,
      long declaredGold, long declaredDiaCost) {
    if (!isEnabled() || stateDao == null || buyerId <= 0 || orderId <= 0L) {
      return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
    }
    if (!P12EconomyService.enforceRuntimeArbitrageGuard(stateDao)) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
    long nowMillis = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true,
          connection -> {
            if (!hasStockTable(connection, "game_character")) {
              return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
            }
            if (!hasStockCharacter(connection, buyerId)) {
              throw new BusinessRejectionException("Unknown stock owner");
            }
            if (!claimIdemInTx(connection, buyerId, idemKey, "CashExchange.BuyGold", nowMillis)) {
              throw new BusinessRejectionException("Duplicate BuyGold idempotency key");
            }
            P12WaveStateDao.CashExchangeOrderRow order =
                matchListedOrderInTx(connection, orderId, nowMillis);
            if (order == null) {
              throw new BusinessRejectionException("Exchange order unavailable");
            }
            var quote = CashEscrow.withdraw(connection, orderId, order.sellerCharacterId(), order.goldAmount());
            if (buyerId == quote.seller() || declaredDiaCost != quote.dia()
                || (declaredGold != -1L && declaredGold != quote.gold())) {
              throw new BusinessRejectionException("Order terms do not match the seller quote");
            }
            long[] buyer = adjustCharacterWallet(connection, buyerId, quote.gold(), -quote.dia());
            long[] seller = adjustCharacterWallet(connection, quote.seller(), 0L, quote.dia());
            quote.match(connection, buyerId, buyer, seller);
            return new StockActionResult(Outcome.COMMITTED, order.orderId(), order.goldAmount());
          });
    } catch (BusinessRejectionException rejected) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
  }

  /** Atomically deducts betting stake from {@code game_character.gold} and records the ticket. */
  public static StockActionResult placeBettingStakeAtomic(
      P12WaveStateDao stateDao, int characterId, int roundId, int optionId, long stake) {
    if (!explicitStockSync() || stateDao == null || characterId <= 0) {
      return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
    }
    if (!P12EconomyService.enforceRuntimeArbitrageGuard(stateDao) || stake <= 0L) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
    long nowMillis = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true,
          connection -> {
            if (!hasStockTable(connection, "game_character")
                || !hasStockCharacter(connection, characterId)) {
              return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
            }
            long nextGold = adjustCharacterWallet(connection, characterId, -stake, 0L)[0];
            long ticketId =
                insertBettingTicketInTx(connection, characterId, roundId, optionId, stake, nowMillis);
            return new StockActionResult(Outcome.COMMITTED, ticketId, nextGold);
          });
    } catch (BusinessRejectionException rejected) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
  }

  /** Atomically marks one PLACED betting ticket CLAIMED and credits bounded non-arbitrage payout. */
  public static StockActionResult claimBettingRewardAtomic(
      P12WaveStateDao stateDao, int characterId) {
    if (!explicitStockSync() || stateDao == null || characterId <= 0) {
      return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
    }
    long nowMillis = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true,
          connection -> {
            if (!hasStockTable(connection, "game_character")
                || !hasStockCharacter(connection, characterId)) {
              return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
            }
            long[] ticket = claimPlacedTicketInTx(connection, characterId, nowMillis);
            if (ticket == null) {
              throw new BusinessRejectionException("No claimable betting ticket");
            }
            long nextGold = adjustCharacterWallet(connection, characterId, ticket[1], 0L)[0];
            return new StockActionResult(Outcome.COMMITTED, ticket[0], nextGold);
          });
    } catch (BusinessRejectionException rejected) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
  }

  /** Atomically charges gold and grants an adopted pet item with a unique UID in inventory. */
  public static StockActionResult adoptPetFromShopAtomic(
      P12WaveStateDao stateDao, int characterId, int itemHash) {
    if (!explicitStockSync() || stateDao == null || characterId <= 0) {
      return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
    }
    if (!P12EconomyService.enforceRuntimeArbitrageGuard(stateDao)) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
    long nowMillis = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true,
          connection -> {
            if (!hasStockTable(connection, "game_character")
                || !hasStockTable(connection, "character_inventory")
                || !hasStockCharacter(connection, characterId)) {
              return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
            }
            adjustCharacterWallet(connection, characterId, -PET_ADOPT_GOLD_COST, 0L);
            long uid =
                grantInventoryItemInTx(
                    connection, characterId, "P12_Pet_" + itemHash, itemHash, "RARE", 1);
            int adopted =
                incrementProgressionInTx(
                    connection, characterId, "pets_adopted", "ADOPTED", 1, nowMillis);
            return new StockActionResult(Outcome.COMMITTED, uid, adopted);
          });
    } catch (BusinessRejectionException rejected) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
  }

  /**
   * Atomically sells an unequipped inventory item at its real catalog {@code sell_price}, enforcing
   * Bellman-Ford zero-arbitrage and deleting the row before crediting {@code game_character.gold}.
   */
  public static StockActionResult sellInventoryItemAtomic(
      P12WaveStateDao stateDao, int characterId, int slotIndex) {
    if (slotIndex < 0) {
      return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
    }
    return sellInventoryItemsAtomic(
        stateDao, characterId, List.of(new SellItemRequest(-1, slotIndex, 0)));
  }

  /**
   * Atomically sells one or more unequipped inventory slots decoded from {@code 0xFA1F SellItems}
   * on the same SQLite write connection without opening nested connections.
   */
  public static StockActionResult sellInventoryItemsAtomic(
      P12WaveStateDao stateDao, int characterId, List<SellItemRequest> items) {
    if (!isEnabled() || stateDao == null || characterId <= 0) {
      return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
    }
    if (items == null || items.isEmpty() || items.size() > 256
        || !P12EconomyService.enforceRuntimeArbitrageGuard(stateDao)) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
    long nowMillis = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true,
          connection -> {
            if (!hasStockTable(connection, "game_character")) {
              return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
            }
            if (!hasStockTable(connection, "character_inventory") || !hasStockCharacter(connection, characterId)) {
              throw new BusinessRejectionException("Missing inventory owner or stock schema");
            }
            return executeInventoryBatchSaleInTx(connection, characterId, items, nowMillis);
          });
    } catch (BusinessRejectionException rejected) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
  }

  /** Atomically charges gold and upgrades/grants a jewel item in {@code character_inventory}. */
  public static StockActionResult upgradeJewelItemAtomic(
      P12WaveStateDao stateDao, int characterId) {
    if (!explicitStockSync() || stateDao == null || characterId <= 0) {
      return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
    }
    if (!P12EconomyService.enforceRuntimeArbitrageGuard(stateDao)) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
    long nowMillis = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true,
          connection -> {
            if (!hasStockTable(connection, "game_character")
                || !hasStockTable(connection, "character_inventory")
                || !hasStockCharacter(connection, characterId)) {
              return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
            }
            adjustCharacterWallet(connection, characterId, -JEWEL_UPGRADE_GOLD_COST, 0L);
            int tier =
                incrementProgressionInTx(connection, characterId, "jewel_upgrade_count", "UP", 1, nowMillis);
            long jewelUid = upgradeOrGrantJewelInTx(connection, characterId, Math.min(10, tier));
            return new StockActionResult(Outcome.COMMITTED, jewelUid, tier);
          });
    } catch (BusinessRejectionException rejected) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
  }

  private static void applyBilateralWalletSwap(
      Connection connection,
      int partyA,
      int partyB,
      P12SocialService.TradeEscrowState beforeCommit, TradeJournal journal)
      throws SQLException {
    long goldA = beforeCommit.gold();
    long goldB = beforeCommit.partnerGold();
    long diaA = beforeCommit.dia();
    long diaB = beforeCommit.partnerDia();
    if (goldA < 0L || goldB < 0L || diaA < 0L || diaB < 0L) {
      throw new BusinessRejectionException("Negative trade currency");
    }
    long netDiaToB = diaA - (diaA / 20L);
    long netDiaToA = diaB - (diaB / 20L);
    long deltaGoldA;
    long deltaGoldB;
    long deltaDiaA;
    long deltaDiaB;
    try {
      deltaGoldA = Math.subtractExact(goldB, goldA);
      deltaGoldB = Math.subtractExact(goldA, goldB);
      deltaDiaA = Math.subtractExact(netDiaToA, diaA);
      deltaDiaB = Math.subtractExact(netDiaToB, diaB);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("Trade currency delta overflow");
    }
    long[] walletA = readCharacterWallet(connection, partyA);
    long[] walletB = readCharacterWallet(connection, partyB);
    if (walletA[0] < goldA || walletA[1] < diaA || walletB[0] < goldB || walletB[1] < diaB) {
      throw new BusinessRejectionException("Insufficient currency for bilateral trade");
    }
    long[] afterA = adjustCharacterWallet(connection, partyA, deltaGoldA, deltaDiaA);
    long[] afterB = adjustCharacterWallet(connection, partyB, deltaGoldB, deltaDiaB);
    journal.wallet(connection, walletA, walletB, afterA, afterB);
  }

  private static void applyBilateralInventorySwap(
      Connection connection,
      int partyA,
      int partyB,
      P12SocialService.TradeEscrowState beforeCommit, TradeJournal journal)
      throws SQLException {
    Set<Long> itemsA = beforeCommit.itemsA();
    Set<Long> itemsB = beforeCommit.itemsB();
    if (itemsA.isEmpty() && itemsB.isEmpty()) {
      return;
    }
    if (!hasStockTable(connection, "character_inventory")) {
      throw new BusinessRejectionException("character_inventory missing for item trade");
    }
    boolean hasTab = hasColumn(connection, "character_inventory", "tab");
    Set<Long> beforeUidsA = loadCharacterInventoryUids(connection, partyA);
    Set<Long> beforeUidsB = loadCharacterInventoryUids(connection, partyB);
    List<OwnedRow> outA = resolveOutgoingRows(connection, partyA, itemsA, hasTab);
    List<OwnedRow> outB = resolveOutgoingRows(connection, partyB, itemsB, hasTab);
    Map<Integer, Integer> slotsForA = planRecipientSlots(connection, partyB, outB, outA, hasTab);
    Map<Integer, Integer> slotsForB = planRecipientSlots(connection, partyA, outA, outB, hasTab);
    stageOutgoing(connection, partyA, outA);
    stageOutgoing(connection, partyB, outB);
    executePlannedMoves(connection, partyA, partyB, outA, slotsForA, journal);
    executePlannedMoves(connection, partyB, partyA, outB, slotsForB, journal);
    Set<Long> afterUidsA = loadCharacterInventoryUids(connection, partyA);
    Set<Long> afterUidsB = loadCharacterInventoryUids(connection, partyB);
    if (!P12EconomyService.verifyUidConservation(beforeUidsA, beforeUidsB, afterUidsA, afterUidsB)) {
      throw new BusinessRejectionException("Stock inventory UID conservation violated");
    }
  }

  private static List<OwnedRow> resolveOutgoingRows(
      Connection connection, int ownerId, Set<Long> itemUids, boolean hasTab) throws SQLException {
    List<OwnedRow> resolved = new ArrayList<>(itemUids.size());
    Set<Long> seenRows = new HashSet<>();
    for (Long uid : itemUids) {
      OwnedRow row = findOwnedUnequippedRow(connection, ownerId, uid, hasTab);
      if (row == null || !seenRows.add(row.rowId())) {
        throw new BusinessRejectionException("Escrowed item UID not owned unequipped: " + uid);
      }
      resolved.add(row);
    }
    return resolved;
  }

  private static Map<Integer, Integer> planRecipientSlots(
      Connection connection,
      int recipientId,
      List<OwnedRow> recipientOutgoing,
      List<OwnedRow> incoming,
      boolean hasTab)
      throws SQLException {
    Set<Long> vacatedIds = new HashSet<>(recipientOutgoing.size() * 2);
    for (OwnedRow out : recipientOutgoing) {
      vacatedIds.add(out.rowId());
    }
    Map<Integer, Set<Integer>> usedByTab = new HashMap<>();
    Map<Integer, Integer> assignments = new HashMap<>(incoming.size() * 2);
    for (int index = 0; index < incoming.size(); index++) {
      int tabKey = hasTab ? incoming.get(index).tab() : 0;
      Set<Integer> used = usedByTab.get(tabKey);
      if (used == null) {
        used = loadUsedSlots(connection, recipientId, tabKey, hasTab, vacatedIds);
        usedByTab.put(tabKey, used);
      }
      int freeSlot = nextUnusedSlot(used);
      if (freeSlot < 0) {
        throw new BusinessRejectionException("Recipient inventory full: " + recipientId);
      }
      used.add(freeSlot);
      assignments.put(index, freeSlot);
    }
    return assignments;
  }

  private static void stageOutgoing(Connection connection, int owner, List<OwnedRow> outgoing)
      throws SQLException {
    // Reserve private negative slots only inside this transaction, before either recipient is filled.
    String sql = """
        UPDATE character_inventory SET slot_index=?,slot_key=?
        WHERE id=? AND character_id=? AND equipped=0 AND slot_index=?
        """;
    try (var statement = connection.prepareStatement(sql)) {
      int reserved = Integer.MIN_VALUE;
      for (var row : outgoing) {
        StockIdentity.verify(connection, row.canonicalUid(), 1);
        statement.setInt(1, reserved);
        statement.setInt(2, reserved++);
        statement.setLong(3, row.rowId());
        statement.setInt(4, owner);
        statement.setInt(5, row.slotIndex());
        if (row.slotIndex() < 0 || statement.executeUpdate() != 1) {
          throw new BusinessRejectionException("Invalid outgoing slot");
        }
      }
    }
  }

  private static void executePlannedMoves(
      Connection connection,
      int fromCharId,
      int toCharId,
      List<OwnedRow> rows,
      Map<Integer, Integer> targetSlots, TradeJournal journal)
      throws SQLException {
    String updateSql =
        "UPDATE character_inventory SET character_id = ?, slot_index = ?, slot_key = ? "
            + "WHERE id = ? AND character_id = ? AND equipped = 0";
    for (int index = 0; index < rows.size(); index++) {
      OwnedRow row = rows.get(index);
      int targetSlot = targetSlots.get(index);
      try (PreparedStatement statement = connection.prepareStatement(updateSql)) {
        statement.setInt(1, toCharId);
        statement.setInt(2, targetSlot);
        statement.setInt(3, SlotKey.of(targetSlot));
        statement.setLong(4, row.rowId());
        statement.setInt(5, fromCharId);
        if (statement.executeUpdate() != 1) {
          throw new BusinessRejectionException(
              "Concurrent inventory modification on row " + row.rowId());
        }
        journal.move(connection, fromCharId, toCharId, row.rowId(), row.canonicalUid());
      }
    }
  }

  private static OwnedRow findOwnedUnequippedRow(
      Connection connection, int characterId, long itemUid, boolean hasTab) throws SQLException {
    String sql =
        hasTab
            ? "SELECT id, item_serial, COALESCE(item_serial_hi, 0), COALESCE(tab, 0), slot_index "
                + "FROM character_inventory WHERE character_id = ? AND equipped = 0"
            : "SELECT id, item_serial, COALESCE(item_serial_hi, 0), 0, slot_index "
                + "FROM character_inventory WHERE character_id = ? AND equipped = 0";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          long rowId = rows.getLong(1);
          long serial64 = (rows.getLong(3) << 32) | (rows.getLong(2) & 0xFFFFFFFFL);
          long canonicalUid = serial64 != 0L ? serial64 : rowId;
          if (canonicalUid == itemUid) {
            return new OwnedRow(rowId, rows.getInt(4), rows.getInt(5), canonicalUid);
          }
        }
      }
    }
    return null;
  }

  private static Set<Long> loadCharacterInventoryUids(Connection connection, int characterId)
      throws SQLException {
    Set<Long> uids = new HashSet<>();
    String sql =
        "SELECT id, item_serial, COALESCE(item_serial_hi, 0) FROM character_inventory "
            + "WHERE character_id = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          long serial64 = (rows.getLong(3) << 32) | (rows.getLong(2) & 0xFFFFFFFFL);
          if (!uids.add(serial64 != 0L ? serial64 : rows.getLong(1))) {
            throw new BusinessRejectionException("Duplicate stock item identity");
          }
        }
      }
    }
    return uids;
  }

  private static Set<Integer> loadUsedSlots(
      Connection connection, int characterId, int tab, boolean hasTab, Set<Long> excludeRowIds)
      throws SQLException {
    Set<Integer> used = new HashSet<>();
    String sql =
        hasTab
            ? "SELECT id, slot_index FROM character_inventory "
                + "WHERE character_id = ? AND tab = ? AND equipped = 0"
            : "SELECT id, slot_index FROM character_inventory "
                + "WHERE character_id = ? AND equipped = 0";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      if (hasTab) {
        statement.setInt(2, tab);
      }
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          if (!excludeRowIds.contains(rows.getLong(1))) {
            used.add(rows.getInt(2));
          }
        }
      }
    }
    return used;
  }

  private static int nextUnusedSlot(Set<Integer> used) {
    for (int slot = 0; slot < InventoryDao.SLOT_COUNT; slot++) {
      if (!used.contains(slot)) {
        return slot;
      }
    }
    return -1;
  }

  private static StockActionResult executeInventoryBatchSaleInTx(
      Connection connection, int characterId, List<SellItemRequest> items, long nowMillis)
      throws SQLException {
    boolean hasTab = hasColumn(connection, "character_inventory", "tab");
    var journal = new UnifiedGameLedgerRepository(connection, 0xFA1F, null);
    Set<Long> touched = new HashSet<>();
    long totalGold = 0L;
    for (SellItemRequest req : items) {
      long pieceGold = executeSingleSlotSaleInTx(connection, characterId, req, hasTab, journal, touched);
      try {
        totalGold = Math.addExact(totalGold, pieceGold);
      } catch (ArithmeticException overflow) {
        throw new BusinessRejectionException("Batch sale gold overflow");
      }
    }
    long[] after = adjustCharacterWallet(connection, characterId, totalGold, 0L);
    StockIdentity.assertWallet(connection, characterId, after[0], after[1]);
    long nextGold = after[0];
    journal.grant(characterId, "shop", "GOLD", 0, totalGold, nextGold);
    incrementProgressionInTx(
        connection, characterId, "shop_batch_sells", "SOLD", items.size(), nowMillis);
    return new StockActionResult(Outcome.COMMITTED, totalGold, nextGold);
  }

  private static long executeSingleSlotSaleInTx(
      Connection connection, int characterId, SellItemRequest req, boolean hasTab,
      UnifiedGameLedgerRepository journal, Set<Long> touched)
      throws SQLException {
    if (req == null || req.slotIndex() < 0 || req.count() < 0 || req.tabCategory() < -1
        || req.tabCategory() >= 0 && (!hasTab || req.count() == 0)) {
      throw new BusinessRejectionException("Invalid sell slot request");
    }
    boolean filterTab = hasTab && req.tabCategory() >= 0;
    String selectSql =
        filterTab
            ? "SELECT id, item_id, stack_count FROM character_inventory "
                + "WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0 LIMIT 2"
            : "SELECT id, item_id, stack_count FROM character_inventory "
                + "WHERE character_id = ? AND slot_index = ? AND equipped = 0 LIMIT 2";
    long rowId;
    String itemId;
    int stackCount;
    try (PreparedStatement query = connection.prepareStatement(selectSql)) {
      query.setInt(1, characterId);
      if (filterTab) {
        query.setInt(2, req.tabCategory());
        query.setInt(3, req.slotIndex());
      } else {
        query.setInt(2, req.slotIndex());
      }
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException(
              "No sellable unequipped item at slot " + req.slotIndex());
        }
        rowId = rows.getLong(1);
        itemId = rows.getString(2);
        long quantity = rows.getLong(3);
        if (quantity < 1 || quantity > Integer.MAX_VALUE || rows.next() || !touched.add(rowId)) {
          throw new BusinessRejectionException("Ambiguous sale or invalid stack count");
        }
        stackCount = (int) quantity;
      }
    }
    int sellCount = req.count() > 0 ? req.count() : stackCount;
    if (sellCount > stackCount) {
      throw new BusinessRejectionException("Sell count exceeds stack size");
    }
    long unitPrice = resolveSafeSellPriceInTx(connection, itemId);
    long slotGold;
    try {
      slotGold = Math.multiplyExact(unitPrice, (long) sellCount);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("Sale price arithmetic overflow");
    }
    long uid = StockIdentity.owned(connection, characterId, rowId);
    applyInventoryDeductionInTx(connection, characterId, rowId, stackCount, sellCount);
    StockIdentity.assertStack(connection, characterId, uid, itemId, stackCount - sellCount);
    journal.consume(characterId, "shop", UnifiedGameLedgerRepository.item(itemId),
        uid, sellCount, stackCount - sellCount);
    return slotGold;
  }

  private static long resolveSafeSellPriceInTx(Connection connection, String itemId)
      throws SQLException {
    Optional<P12ContentCatalogDao.ItemPriceRecord> priceRec =
        P12ContentCatalogDao.findItemPriceInConnection(connection, itemId);
    if (priceRec.isEmpty() || !priceRec.get().canSell() || priceRec.get().sellPrice() <= 0L) {
      throw new BusinessRejectionException("Item not sellable in catalog: " + itemId);
    }
    long unitPrice = priceRec.get().sellPrice();
    if (itemId != null && itemId.startsWith("P12_Pet_") && unitPrice > PET_ADOPT_GOLD_COST) {
      throw new BusinessRejectionException("Synthetic pet sell arbitrage blocked");
    }
    if (itemId != null && itemId.startsWith("Jewel_Tier_") && unitPrice > JEWEL_UPGRADE_GOLD_COST) {
      throw new BusinessRejectionException("Synthetic jewel sell arbitrage blocked");
    }
    return unitPrice;
  }

  private static void applyInventoryDeductionInTx(
      Connection connection, int characterId, long rowId, int stackCount, int sellCount)
      throws SQLException {
    if (sellCount < stackCount) {
      String updateSql =
          "UPDATE character_inventory SET stack_count = stack_count - ? "
              + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count >= ?";
      try (PreparedStatement update = connection.prepareStatement(updateSql)) {
        update.setInt(1, sellCount);
        update.setLong(2, rowId);
        update.setInt(3, characterId);
        update.setInt(4, sellCount);
        if (update.executeUpdate() != 1) {
          throw new BusinessRejectionException("Concurrent stack modification on row " + rowId);
        }
      }
      return;
    }
    cleanupEquipmentAuxTablesInTx(connection, characterId, rowId);
    try (var clear = connection.prepareStatement("DELETE FROM economy_enhance_pity WHERE instance_id=?")) {
      clear.setLong(1, rowId);
      clear.executeUpdate();
    }
    String deleteSql =
        "DELETE FROM character_inventory WHERE id = ? AND character_id = ? AND equipped = 0";
    try (PreparedStatement delete = connection.prepareStatement(deleteSql)) {
      delete.setLong(1, rowId);
      delete.setInt(2, characterId);
      if (delete.executeUpdate() != 1) {
        throw new BusinessRejectionException("Item already sold or moved");
      }
    }
  }

  private static void cleanupEquipmentAuxTablesInTx(
      Connection connection, int characterId, long rowId) throws SQLException {
    if (hasStockTable(connection, "equipment_instance_status")) {
      try (PreparedStatement clean =
          connection.prepareStatement("DELETE FROM equipment_instance_status WHERE instance_id = ?")) {
        clean.setLong(1, rowId);
        clean.executeUpdate();
      }
    }
    if (hasStockTable(connection, "solo_enhance_blessing")) {
      try (PreparedStatement clean =
          connection.prepareStatement(
              "DELETE FROM solo_enhance_blessing WHERE instance_id = ? AND character_id = ?")) {
        clean.setLong(1, rowId);
        clean.setInt(2, characterId);
        clean.executeUpdate();
      }
    }
  }

  private static long upgradeOrGrantJewelInTx(Connection connection, int characterId, int tier)
      throws SQLException {
    String findSql =
        "SELECT id, item_serial, COALESCE(item_serial_hi, 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id LIKE 'Jewel_Tier_%' AND equipped = 0 LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(findSql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (rows.next()) {
          long rowId = rows.getLong(1);
          long uid = (rows.getLong(3) << 32) | (rows.getLong(2) & 0xFFFFFFFFL);
          try (PreparedStatement update =
              connection.prepareStatement(
                  "UPDATE character_inventory SET item_id = ?, enhance_level = enhance_level + 1 "
                      + "WHERE id = ? AND character_id = ?")) {
            update.setString(1, "Jewel_Tier_" + tier);
            update.setLong(2, rowId);
            update.setInt(3, characterId);
            update.executeUpdate();
          }
          return uid != 0L ? uid : rowId;
        }
      }
    }
    return grantInventoryItemInTx(connection, characterId, "Jewel_Tier_" + tier, tier, "RARE", 1);
  }

  private static long grantInventoryItemInTx(
      Connection connection,
      int characterId,
      String itemId,
      long itemRowId,
      String grade,
      int stackCount)
      throws SQLException {
    boolean hasTab = hasColumn(connection, "character_inventory", "tab");
    int freeSlot = nextUnusedSlot(loadUsedSlots(connection, characterId, 0, hasTab, Set.of()));
    if (freeSlot < 0) {
      throw new BusinessRejectionException("Inventory full for character " + characterId);
    }
    long uid = UID_SEQUENCE.incrementAndGet();
    long lo = uid & 0xFFFFFFFFL;
    long hi = (uid >>> 32) & 0xFFFFFFFFL;
    String insertSql =
        "INSERT INTO character_inventory "
            + "(character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, "
            + "item_row_id, grade, durability, stack_count, equipped) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 100.0, ?, 0)";
    try (PreparedStatement insert = connection.prepareStatement(insertSql)) {
      insert.setInt(1, characterId);
      insert.setInt(2, InventoryDao.SLOT_KEY_BASE + freeSlot);
      insert.setInt(3, freeSlot);
      insert.setLong(4, lo);
      insert.setLong(5, hi);
      insert.setString(6, itemId);
      insert.setLong(7, itemRowId);
      insert.setString(8, grade);
      insert.setInt(9, Math.max(1, stackCount));
      insert.executeUpdate();
    }
    return uid;
  }

  private static long[] readCharacterWallet(Connection connection, int characterId)
      throws SQLException {
    String sql = """
        SELECT gold,dia FROM game_character WHERE id=? AND typeof(gold)='integer' AND typeof(dia)='integer'
          AND gold BETWEEN 0 AND 2147483647 AND dia BETWEEN 0 AND 2147483647
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Unknown stock character: " + characterId);
        }
        return new long[] {rows.getLong(1), rows.getLong(2)};
      }
    }
  }

  private static long[] adjustCharacterWallet(
      Connection connection, int characterId, long goldDelta, long diaDelta) throws SQLException {
    long[] current = readCharacterWallet(connection, characterId);
    long nextGold;
    long nextDia;
    try {
      nextGold = Math.addExact(current[0], goldDelta);
      nextDia = Math.addExact(current[1], diaDelta);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("Wallet arithmetic overflow");
    }
    if (nextGold < 0L || nextGold > Integer.MAX_VALUE || nextDia < 0L || nextDia > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Insufficient funds or wallet ceiling exceeded");
    }
    String updateSql =
        "UPDATE game_character SET gold = ?, dia = ?, updated_at = datetime('now') "
            + "WHERE id = ? AND gold = ? AND dia = ?";
    try (PreparedStatement statement = connection.prepareStatement(updateSql)) {
      statement.setLong(1, nextGold);
      statement.setLong(2, nextDia);
      statement.setInt(3, characterId);
      statement.setLong(4, current[0]);
      statement.setLong(5, current[1]);
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent wallet mutation detected");
      }
    }
    return new long[] {nextGold, nextDia};
  }

  private static void writeCommittedEscrowRow(
      Connection connection,
      P12SocialService.TradeEscrowState afterCommit,
      String itemsACsv,
      String itemsBCsv)
      throws SQLException {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_trade_escrow "
            + "(trade_id, initiator_id, partner_id, gold_a, gold_b, items_a, items_b, state, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, 'COMMITTED', ?) "
            + "ON CONFLICT(trade_id) DO UPDATE SET "
            + "partner_id = excluded.partner_id, gold_a = excluded.gold_a, gold_b = excluded.gold_b, "
            + "items_a = excluded.items_a, items_b = excluded.items_b, state = 'COMMITTED', "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
      statement.setString(1, afterCommit.tradeId());
      statement.setInt(2, afterCommit.initiatorId());
      statement.setInt(3, afterCommit.partnerId());
      statement.setLong(4, Math.max(0L, afterCommit.gold()));
      statement.setLong(5, Math.max(0L, afterCommit.partnerGold()));
      statement.setString(6, itemsACsv);
      statement.setString(7, itemsBCsv);
      statement.setLong(8, nowMillis);
      statement.executeUpdate();
    }
  }

  private static long insertExchangeOrder(
      Connection connection, int characterId, long goldAmount, float rate, long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_cash_exchange_order "
            + "(character_id, gold_amount, exchange_rate, status, updated_at) "
            + "VALUES (?, ?, ?, 'LISTED', ?)";
    try (PreparedStatement statement =
        connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      statement.setInt(1, characterId);
      statement.setLong(2, goldAmount);
      statement.setFloat(3, rate);
      statement.setLong(4, nowMillis);
      statement.executeUpdate();
      try (ResultSet keys = statement.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  private static long cancelListedOrderInTx(
      Connection connection, long orderId, int characterId, long nowMillis) throws SQLException {
    long goldAmount = 0L;
    String selectSql =
        "SELECT gold_amount FROM p12_cash_exchange_order "
            + "WHERE order_id = ? AND character_id = ? AND status = 'LISTED'";
    try (PreparedStatement query = connection.prepareStatement(selectSql)) {
      query.setLong(1, orderId);
      query.setInt(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return 0L;
        }
        goldAmount = rows.getLong(1);
      }
    }
    String updateSql =
        "UPDATE p12_cash_exchange_order SET status = 'CANCELLED', updated_at = ? "
            + "WHERE order_id = ? AND character_id = ? AND status = 'LISTED'";
    try (PreparedStatement update = connection.prepareStatement(updateSql)) {
      update.setLong(1, nowMillis);
      update.setLong(2, orderId);
      update.setInt(3, characterId);
      return update.executeUpdate() == 1 ? goldAmount : 0L;
    }
  }

  private static P12WaveStateDao.CashExchangeOrderRow matchListedOrderInTx(
      Connection connection, long orderId, long nowMillis) throws SQLException {
    String selectSql =
        "SELECT order_id, character_id, gold_amount, exchange_rate "
            + "FROM p12_cash_exchange_order WHERE order_id = ? AND status = 'LISTED'";
    P12WaveStateDao.CashExchangeOrderRow row = null;
    try (PreparedStatement query = connection.prepareStatement(selectSql)) {
      query.setLong(1, orderId);
      try (ResultSet rows = query.executeQuery()) {
        if (rows.next()) {
          row =
              new P12WaveStateDao.CashExchangeOrderRow(
                  rows.getLong(1), rows.getInt(2), rows.getLong(3), rows.getFloat(4));
        }
      }
    }
    if (row == null) {
      return null;
    }
    String updateSql =
        "UPDATE p12_cash_exchange_order SET status = 'MATCHED', updated_at = ? "
            + "WHERE order_id = ? AND status = 'LISTED'";
    try (PreparedStatement update = connection.prepareStatement(updateSql)) {
      update.setLong(1, nowMillis);
      update.setLong(2, orderId);
      return update.executeUpdate() == 1 ? row : null;
    }
  }

  private static boolean claimIdemInTx(
      Connection connection, int characterId, String idemKey, String operation, long nowMillis)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO p12_idempotency_ledger "
            + "(character_id, idem_key, operation, result_code, created_at) VALUES (?, ?, ?, 0, ?)";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, idemKey);
      statement.setString(3, operation);
      statement.setLong(4, nowMillis);
      return statement.executeUpdate() == 1;
    }
  }

  private static long insertBettingTicketInTx(
      Connection connection,
      int characterId,
      int roundId,
      int optionId,
      long stake,
      long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_betting_ticket "
            + "(character_id, round_id, option_id, stake, status, updated_at) "
            + "VALUES (?, ?, ?, ?, 'PLACED', ?)";
    try (PreparedStatement statement =
        connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      statement.setInt(1, characterId);
      statement.setInt(2, roundId);
      statement.setInt(3, optionId);
      statement.setLong(4, stake);
      statement.setLong(5, nowMillis);
      statement.executeUpdate();
      try (ResultSet keys = statement.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  private static long[] claimPlacedTicketInTx(
      Connection connection, int characterId, long nowMillis) throws SQLException {
    String selectSql =
        "SELECT ticket_id, stake FROM p12_betting_ticket "
            + "WHERE character_id = ? AND status = 'PLACED' ORDER BY ticket_id ASC LIMIT 1";
    long ticketId;
    long stake;
    try (PreparedStatement query = connection.prepareStatement(selectSql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        ticketId = rows.getLong(1);
        stake = rows.getLong(2);
      }
    }
    String updateSql =
        "UPDATE p12_betting_ticket SET status = 'CLAIMED', updated_at = ? "
            + "WHERE ticket_id = ? AND status = 'PLACED'";
    try (PreparedStatement update = connection.prepareStatement(updateSql)) {
      update.setLong(1, nowMillis);
      update.setLong(2, ticketId);
      return update.executeUpdate() == 1 ? new long[] {ticketId, stake} : null;
    }
  }

  private static int incrementProgressionInTx(
      Connection connection,
      int characterId,
      String stateKey,
      String stateValue,
      int delta,
      long nowMillis)
      throws SQLException {
    String upsertSql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value = excluded.state_value, level_value = level_value + excluded.level_value, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
      statement.setInt(1, characterId);
      statement.setString(2, stateKey);
      statement.setString(3, stateValue);
      statement.setInt(4, delta);
      statement.setLong(5, nowMillis);
      statement.executeUpdate();
    }
    try (PreparedStatement query =
        connection.prepareStatement(
            "SELECT level_value FROM p12_progression_state WHERE character_id = ? AND state_key = ?")) {
      query.setInt(1, characterId);
      query.setString(2, stateKey);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : delta;
      }
    }
  }

  public static String resolveCharacterName(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return "";
    }
    try (Connection connection = stateDao.database().open()) {
      if (!hasStockTable(connection, "game_character")) {
        return "";
      }
      String sql = "SELECT name FROM game_character WHERE id = ? LIMIT 1";
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setInt(1, characterId);
        try (ResultSet rows = statement.executeQuery()) {
          return rows.next() && rows.getString(1) != null ? rows.getString(1) : "";
        }
      }
    } catch (SQLException failure) {
      return "";
    }
  }

  private static boolean hasColumn(Connection connection, String tableName, String columnName)
      throws SQLException {
    if (!"character_inventory".equals(tableName)) {
      throw new IllegalArgumentException("Unsupported PRAGMA table: " + tableName);
    }
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("PRAGMA table_info(character_inventory)")) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean hasStockTable(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, tableName);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean hasStockCharacter(Connection connection, int characterId)
      throws SQLException {
    String sql = "SELECT 1 FROM game_character WHERE id = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }
}
