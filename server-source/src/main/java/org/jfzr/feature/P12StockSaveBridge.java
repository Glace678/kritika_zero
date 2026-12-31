/* 【模块职责】把交易、点券兑换与批量出售落入角色主存档及复式账本。
 * 【上游入口与下游输出】P12 服务调用；0x5005、0xFA1F、0xBB33、0x057A、0xCB21 同步变更角色、库存、托管和流水。
 * 【线程模型与不变量】沿用 runAtomic 的 IMMEDIATE 或 SAVEPOINT；失败整单回滚，UID 不能分身。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动槽位或税率后运行 ZenithLedgerRegression 及 P12DeepeningRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.CashEscrow;
import org.jfzr.economy.zenith.EconomyWriteReplayGuard;
import org.jfzr.economy.zenith.EconomyWriteReplayGuard.VerifiedEnvelope;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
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
  public static final String STOCK_CASH_SYNC_KEY = "_p12StockCashSync";
  public static final String STOCK_INVENTORY_SYNC_KEY = "_p12StockInventorySync";
  public static final String STOCK_ITEMS_SYNC_KEY = "_p12StockItemsSync";
  public static final String STOCK_REBUY_VENDOR_SYNC_KEY = "_p12StockRebuyVendorSync";
  public static final String PROGRESSION_SYNC_KEY = "_p12ProgressionSync";
  public static final String WEAR_SYNC_KEY = "__wear_sync";
  public static final String TELEPORT_VILLAGE_SYNC_KEY = "_p12TeleportVillageSync";
  public static final String STOCK_EQUIP_STATUS_REFRESH_KEY = "_p12StockEquipStatusRefresh";

  static final long PET_ADOPT_GOLD_COST = 500L;
  static final long JEWEL_UPGRADE_GOLD_COST = 250L;

  private P12StockSaveBridge() {}

  public enum Outcome {
    COMMITTED,
    REJECTED,
    NOT_APPLICABLE
  }

  public record InventorySlotSync(int tab, int slot, int acquiredDelta) {}

  public record VillageTravelSync(String targetVillage, String startingSector) {}

  public record StockActionResult(
      Outcome outcome, long primaryId, long secondaryValue, List<InventorySlotSync> syncedSlots) {
    public StockActionResult(Outcome outcome, long primaryId, long secondaryValue) {
      this(outcome, primaryId, secondaryValue, List.of());
    }

    public boolean applied() {
      return this.outcome == Outcome.COMMITTED;
    }

    public boolean rejected() {
      return this.outcome == Outcome.REJECTED;
    }
  }

  /** One item entry decoded from binary {@code 0xFA1F ShopSystem::SellItems}. */
  public record SellItemRequest(int tabCategory, int slotIndex, int count) {}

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
      return TradeModels.tableExists(connection, "game_character")
          && StockLedgerRows.hasStockCharacter(connection, character);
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
    return StockInventoryTransactions.resolveSlot(stateDao, characterId, tabIndex, slotIndex);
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
    return StockTradeSettlement.commit(stateDao, beforeCommit, afterCommit,
        itemsACsvAfter, itemsBCsvAfter, quantities);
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
    long expiresAtMillis = System.currentTimeMillis() + P12CashExchange.DEFAULT_ORDER_DURATION_MS;
    return registerQuotedGoldAtomic(stateDao, characterId, goldAmount, salePrice, expiresAtMillis);
  }

  public static StockActionResult registerQuotedGoldAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      long goldAmount,
      long salePrice,
      long expiresAtMillis) {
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
    P12CashExchange.ensureMetaSchema(stateDao);
    long nowMillis = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true,
          connection -> {
            if (!TradeModels.tableExists(connection, "game_character")) {
              return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
            }
            if (!StockLedgerRows.hasStockCharacter(connection, characterId)) {
              throw new BusinessRejectionException("Unknown stock owner");
            }
            if (goldAmount <= 0L
                || goldAmount > Integer.MAX_VALUE
                || !Float.isFinite(rate)
                || rate <= 0.0F) {
              throw new BusinessRejectionException("Invalid gold amount or exchange rate");
            }
            long nextGold = StockLedgerRows.adjustCharacterWallet(connection, characterId, -goldAmount, 0L)[0];
            long orderId = StockLedgerRows.insertExchangeOrder(
                connection, characterId, goldAmount, rate, nowMillis);
            new CashEscrow(orderId, characterId, goldAmount, salePrice).register(connection, nextGold);
            P12CashExchange.recordOrderMetaInTx(
                connection, orderId, characterId, goldAmount, salePrice, expiresAtMillis, nowMillis);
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
            if (!TradeModels.tableExists(connection, "game_character")) {
              return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
            }
            if (!StockLedgerRows.hasStockCharacter(connection, characterId)) {
              throw new BusinessRejectionException("Unknown stock owner");
            }
            long refundGold = StockLedgerRows.cancelListedOrderInTx(connection, orderId, characterId, nowMillis);
            if (refundGold <= 0L) {
              throw new BusinessRejectionException("Order not LISTED for seller");
            }
            var quote = CashEscrow.withdraw(connection, orderId, characterId, refundGold);
            long nextGold = StockLedgerRows.adjustCharacterWallet(connection, characterId, refundGold, 0L)[0];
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
            if (!TradeModels.tableExists(connection, "game_character")) {
              return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
            }
            if (!StockLedgerRows.hasStockCharacter(connection, buyerId)) {
              throw new BusinessRejectionException("Unknown stock owner");
            }
            if (!StockLedgerRows.claimIdemInTx(connection, buyerId, idemKey, "CashExchange.BuyGold", nowMillis)) {
              throw new BusinessRejectionException("Duplicate BuyGold idempotency key");
            }
            P12CashExchange.assertOrderNotExpiredInTx(connection, orderId, nowMillis);
            P12WaveStateDao.CashExchangeOrderRow order =
                StockLedgerRows.matchListedOrderInTx(connection, orderId, nowMillis);
            if (order == null) {
              throw new BusinessRejectionException("Exchange order unavailable");
            }
            var quote = CashEscrow.withdraw(connection, orderId, order.sellerCharacterId(), order.goldAmount());
            if (buyerId == quote.seller() || declaredDiaCost != quote.dia()
                || (declaredGold != -1L && declaredGold != quote.gold())) {
              throw new BusinessRejectionException("Order terms do not match the seller quote");
            }
            long[] buyer = StockLedgerRows.adjustCharacterWallet(connection, buyerId, quote.gold(), -quote.dia());
            long[] seller = StockLedgerRows.adjustCharacterWallet(connection, quote.seller(), 0L, quote.dia());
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
    if (!P12EconomyService.enforceRuntimeArbitrageGuard(stateDao)
        || stake <= 0L
        || stake > Integer.MAX_VALUE) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
    try {
      return stateDao.runAtomic(
          true,
          connection -> {
            if (!TradeModels.tableExists(connection, "game_character")
                || !StockLedgerRows.hasStockCharacter(connection, characterId)) {
              return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
            }
            long nowMillis = System.currentTimeMillis();
            int activeRoundId =
                StockLedgerRows.resolveOpenBettingRoundInTx(connection, roundId, nowMillis);
            StockLedgerRows.assertBettingTicketQuotaInTx(connection, characterId, activeRoundId);
            long[] after = StockLedgerRows.adjustCharacterWallet(connection, characterId, -stake, 0L);
            long ticketId =
                StockLedgerRows.insertBettingTicketInTx(
                    connection, characterId, activeRoundId, optionId, stake, nowMillis);
            if (ticketId <= 0L) {
              throw new BusinessRejectionException("Failed to persist betting ticket");
            }
            P12EconomyService.recordBettingStakeLedgerInTx(
                connection, activeRoundId, ticketId, characterId, stake, after);
            return new StockActionResult(Outcome.COMMITTED, ticketId, after[0]);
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
            if (!TradeModels.tableExists(connection, "game_character")
                || !StockLedgerRows.hasStockCharacter(connection, characterId)) {
              return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
            }
            long[] ticket = StockLedgerRows.claimPlacedTicketInTx(connection, characterId, nowMillis);
            if (ticket == null || ticket[1] <= 0L || ticket[1] > Integer.MAX_VALUE) {
              throw new BusinessRejectionException("No claimable betting ticket");
            }
            int roundId = (int) ticket[2];
            long[] after =
                StockLedgerRows.adjustCharacterWallet(connection, characterId, ticket[1], 0L);
            P12EconomyService.recordBettingPayoutLedgerInTx(
                connection,
                roundId,
                "bet:payout:ticket:" + ticket[0],
                characterId,
                ticket[1],
                after);
            return new StockActionResult(Outcome.COMMITTED, ticket[0], after[0]);
          });
    } catch (BusinessRejectionException rejected) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
  }

  /** Atomically charges gold and grants an adopted pet item with a unique UID in inventory. */
  public static StockActionResult adoptPetFromShopAtomic(
      P12WaveStateDao stateDao, int characterId, int itemHash) {
    return adoptPetFromShopAtomic(stateDao, characterId, itemHash, null, null, 0L, false);
  }

  static StockActionResult adoptPetFromShopAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      int itemHash,
      String visibleNpcId,
      Predicate<String> visibleNpcPredicate,
      long tierAttackPower,
      boolean online) {
    return adoptPetFromShopAtomic(
        stateDao, characterId, itemHash, visibleNpcId, visibleNpcPredicate, tierAttackPower, online, null);
  }

  static StockActionResult adoptPetFromShopAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      int itemHash,
      String visibleNpcId,
      Predicate<String> visibleNpcPredicate,
      long tierAttackPower,
      boolean online,
      VerifiedEnvelope envelope) {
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
          connection ->
              adoptPet(
                  connection,
                  characterId,
                  itemHash,
                  nowMillis,
                  visibleNpcId,
                  visibleNpcPredicate,
                  tierAttackPower,
                  online,
                  envelope));
    } catch (BusinessRejectionException rejected) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
  }

  private static StockActionResult adoptPet(
      Connection connection,
      int character,
      int itemHash,
      long now,
      String visibleNpcId,
      Predicate<String> visibleNpcPredicate,
      long tierAttackPower,
      boolean online,
      VerifiedEnvelope envelope)
      throws SQLException {
    if (!EconomyWriteReplayGuard.claimPersistentInTx(connection, character, envelope)) {
      throw new BusinessRejectionException("Duplicate adopt pet replay");
    }
    if (!hasInventoryOwner(connection, character)) {
      return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
    }
    List<Integer> allowedShopRowIds =
        resolveAllowedCanonicalShopsInTx(connection, visibleNpcId, visibleNpcPredicate, online);
    return StockPetCatalog.adoptPetInTx(
        connection, character, itemHash, now, allowedShopRowIds, tierAttackPower, online);
  }

  private static boolean hasInventoryOwner(Connection connection, int character) throws SQLException {
    return TradeModels.tableExists(connection, "game_character")
        && TradeModels.tableExists(connection, "character_inventory")
        && StockLedgerRows.hasStockCharacter(connection, character);
  }

  private static List<Integer> resolveAllowedCanonicalShopsInTx(
      Connection connection,
      String visibleNpcId,
      Predicate<String> visibleNpcPredicate,
      boolean online)
      throws SQLException {
    boolean hasFixedNpc = TradeModels.tableExists(connection, "FixedNpcInfo");
    boolean hasShopInfo = TradeModels.tableExists(connection, "ShopInfo");
    if (!hasFixedNpc && !hasShopInfo) {
      return null;
    }
    if (visibleNpcId != null) {
      if (!hasFixedNpc || !hasShopInfo) {
        throw new BusinessRejectionException("Missing canonical shop catalog tables");
      }
      int shopRowId = requireCanonicalShopRowIdInTx(connection, visibleNpcId);
      return List.of(shopRowId);
    }
    if (!online) {
      return null;
    }
    if (!hasFixedNpc || !hasShopInfo || visibleNpcPredicate == null) {
      throw new BusinessRejectionException("Missing visible canonical shop NPC");
    }
    List<Integer> shopRowIds = new ArrayList<>();
    String sql =
        "SELECT f.Id, f.Shop_row_id FROM FixedNpcInfo f "
            + "JOIN ShopInfo i ON i.row_id = f.Shop_row_id "
            + "WHERE f.Shop_table = 'ShopInfo' AND i.IsCanonical = 1 "
            + "ORDER BY f.row_id";
    try (PreparedStatement query = connection.prepareStatement(sql);
        ResultSet rows = query.executeQuery()) {
      while (rows.next()) {
        String npcId = rows.getString(1);
        if (npcId != null && visibleNpcPredicate.test(npcId)) {
          int shopRowId = rows.getInt(2);
          if (!shopRowIds.contains(shopRowId)) {
            shopRowIds.add(shopRowId);
          }
        }
      }
    }
    if (shopRowIds.isEmpty()) {
      throw new BusinessRejectionException("No visible canonical shop NPC for online session");
    }
    return List.copyOf(shopRowIds);
  }

  private static int requireCanonicalShopRowIdInTx(Connection connection, String npcId)
      throws SQLException {
    String sql =
        "SELECT f.Shop_row_id FROM FixedNpcInfo f "
            + "JOIN ShopInfo i ON i.row_id = f.Shop_row_id "
            + "WHERE f.Id = ? AND f.Shop_table = 'ShopInfo' AND i.IsCanonical = 1 "
            + "ORDER BY f.row_id LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, npcId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("NPC does not host a canonical shop: " + npcId);
        }
        return rows.getInt(1);
      }
    }
  }

  private static void verifyCanonicalShopNpcIfPresentInTx(
      Connection connection, String visibleNpcId) throws SQLException {
    if (visibleNpcId == null) {
      return;
    }
    boolean hasFixedNpc = TradeModels.tableExists(connection, "FixedNpcInfo");
    boolean hasShopInfo = TradeModels.tableExists(connection, "ShopInfo");
    if (!hasFixedNpc && !hasShopInfo) {
      return;
    }
    if (!hasFixedNpc || !hasShopInfo) {
      throw new BusinessRejectionException("Missing canonical shop catalog tables");
    }
    requireCanonicalShopRowIdInTx(connection, visibleNpcId);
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
        stateDao, characterId, List.of(new SellItemRequest(-1, slotIndex, 0)), null);
  }

  /**
   * Atomically sells one or more unequipped inventory slots decoded from {@code 0xFA1F SellItems}
   * on the same SQLite write connection without opening nested connections.
   */
  public static StockActionResult sellInventoryItemsAtomic(
      P12WaveStateDao stateDao, int characterId, List<SellItemRequest> items) {
    return sellInventoryItemsAtomic(stateDao, characterId, items, null);
  }

  static StockActionResult sellInventoryItemsAtomic(
      P12WaveStateDao stateDao, int characterId, List<SellItemRequest> items, String visibleNpcId) {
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
            if (!TradeModels.tableExists(connection, "game_character")) {
              return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
            }
            if (!TradeModels.tableExists(connection, "character_inventory")
                || !StockLedgerRows.hasStockCharacter(connection, characterId)) {
              throw new BusinessRejectionException("Missing inventory owner or stock schema");
            }
            verifyCanonicalShopNpcIfPresentInTx(connection, visibleNpcId);
            return StockInventoryTransactions.executeInventoryBatchSaleInTx(
                connection, characterId, items, nowMillis);
          });
    } catch (BusinessRejectionException rejected) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
  }

  /** Atomically charges gold and upgrades/grants a jewel item in {@code character_inventory}. */
  public static StockActionResult upgradeJewelItemAtomic(
      P12WaveStateDao stateDao, int characterId) {
    if (!isEnabled() || stateDao == null || characterId <= 0) {
      return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
    }
    if (!P12EconomyService.enforceRuntimeArbitrageGuard(stateDao)) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
    long nowMillis = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(true, connection -> upgradeJewel(connection, characterId, nowMillis));
    } catch (BusinessRejectionException rejected) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
  }

  private static StockActionResult upgradeJewel(Connection connection, int character, long now)
      throws SQLException {
    if (!hasInventoryOwner(connection, character)) {
      return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
    }
    long[] after =
        StockLedgerRows.adjustCharacterWallet(connection, character, -JEWEL_UPGRADE_GOLD_COST, 0L);
    int tier = StockLedgerRows.incrementProgressionInTx(
        connection, character, "jewel_upgrade_count", "UP", 1, now);
    long uid = StockInventoryTransactions.upgradeOrGrantJewelInTx(connection, character, Math.min(10, tier));
    if (UnifiedGameLedgerRepository.enabled() && StockIdentity.hasIdentityColumns(connection)) {
      var journal =
          new UnifiedGameLedgerRepository(
              connection, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, null);
      StockIdentity.assertWallet(connection, character, after[0], after[1]);
      journal.consume(character, "jewel_upgrade", "GOLD", 0, JEWEL_UPGRADE_GOLD_COST, after[0]);
    }
    return new StockActionResult(Outcome.COMMITTED, uid, tier);
  }

  public static String resolveCharacterName(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return "";
    }
    try (Connection connection = stateDao.database().open()) {
      if (!TradeModels.tableExists(connection, "game_character")) {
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
      org.slf4j.LoggerFactory.getLogger(P12StockSaveBridge.class)
          .warn("Unable to resolve the stock character name", failure);
      return "";
    }
  }

}
