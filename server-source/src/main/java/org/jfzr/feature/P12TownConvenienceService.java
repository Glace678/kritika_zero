/* 【模块职责】独立承接 0xFA1F 在线/离线批量售卖原子事务、1:1 原价回购持久化与附带表安全清理。
 * 【上游入口与下游输出】P12InventoryTransformService.handleShopSellItems 委托调用，更新主库存、回购表、钱包与复式账本。
 * 【线程模型与不变量】单一 runAtomic 事务先写 BuyBackService.remember 再扣库存与清附带表；在线缺表或非法输入 fail-closed 原子回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动查价、回购或清理逻辑后复跑 P12TownConvenienceBatchSellRegression 与四组基线回归。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.BuyBackService;
import org.jfzr.economy.RebuyWire;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.TownStackSaleJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.feature.P12StockSaveBridge.Outcome;
import org.jfzr.feature.P12StockSaveBridge.SellItemRequest;
import org.jfzr.feature.P12StockSaveBridge.StockActionResult;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/**
 * Atomic town-convenience service owning {@code 0xFA1F ShopSystem::SellItems} batch sales,
 * canonical SDB pricing, 1:1 original-price buyback snapshotting, and table-safe aux cleanup.
 */
public final class P12TownConvenienceService {
  public static final String RESOURCE_DIR_PROP = P12TownParcelSupportService.RESOURCE_DIR_PROP;
  public static final String PARCEL_BOX_TABLE_FILE = P12TownParcelSupportService.PARCEL_BOX_TABLE_FILE;
  public static final String EXP_SUPPORT_TABLE_FILE = P12TownParcelSupportService.EXP_SUPPORT_TABLE_FILE;
  public static final String SUMMON_NPC_TABLE_FILE = P12TownParcelSupportService.SUMMON_NPC_TABLE_FILE;
  public static final int S2C_EXP_SUPPORT_COUNT_CHANGED = P12TownParcelSupportService.S2C_EXP_SUPPORT_COUNT_CHANGED;
  public static final int S2C_SYNC_EXP_SUPPORT_INFO = P12TownParcelSupportService.S2C_SYNC_EXP_SUPPORT_INFO;
  public static final int S2C_SUMMON_NPC_BY_ITEM = P12TownParcelSupportService.S2C_SUMMON_NPC_BY_ITEM;
  public static final String SUMMON_NPC_PUSH_KEY = P12TownParcelSupportService.SUMMON_NPC_PUSH_KEY;
  public static final String EXP_SUPPORT_COUNT_PUSH_KEY = P12TownParcelSupportService.EXP_SUPPORT_COUNT_PUSH_KEY;
  public static final String EXP_SUPPORT_SYNC_PUSH_KEY = P12TownParcelSupportService.EXP_SUPPORT_SYNC_PUSH_KEY;
  public static final int DEFAULT_CAPACITY = P12TownAvatarQuickSlotService.DEFAULT_CAPACITY;
  public static final int MAX_CAPACITY = P12TownAvatarQuickSlotService.MAX_CAPACITY;
  public static final String RENAME_TICKET_BIND = P12TownRenameGivenNameService.RENAME_TICKET_BIND;
  public static final String RENAME_TICKET_UNBIND = P12TownRenameGivenNameService.RENAME_TICKET_UNBIND;
  public static final String EQUIP_GIVEN_NAME_TABLE = P12TownRenameGivenNameService.EQUIP_GIVEN_NAME_TABLE;
  public static final String EQUIP_GIVEN_NAME_COST_ITEM_ID_PROP = P12EquipGivenNamePolicy.COST_ITEM_ID_PROP;
  public static final String EQUIP_GIVEN_NAME_COST_ITEM_COUNT_PROP = P12EquipGivenNamePolicy.COST_ITEM_COUNT_PROP;
  public static final String EQUIP_GIVEN_NAME_COST_GOLD_PROP = P12EquipGivenNamePolicy.COST_GOLD_PROP;
  private static final int MAX_SELL_BATCH = 256;
  private static final int OP_SHOP_SELL_ITEMS = 0xFA1F;
  private static final List<String> LOCK_COLUMNS = List.of("is_locked", "locked", "lock_state");
  private static final Set<String> UNLOCKED_VALUES =
      Set.of("", "0", "false", "no", "n", "unlocked");
  private static final ThreadLocal<PendingRebuySync> PENDING_REBUY_SYNC = new ThreadLocal<>();

  record PendingRebuySync(int characterId, String vendor) {}

  static PendingRebuySync consumePendingRebuyVendor() {
    PendingRebuySync pending = PENDING_REBUY_SYNC.get();
    PENDING_REBUY_SYNC.remove();
    return pending;
  }

  private P12TownConvenienceService() {}

  public static void ensureSchema(P12WaveStateDao stateDao) {
    P12TownParcelSupportService.ensureSchema(stateDao);
  }

  static void handleSendParcelBox(
      P12WaveStateDao stateDao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    P12TownParcelSupportService.handleSendParcelBox(stateDao, characterId, session, packet, overrides);
  }

  static void handleRequestExpSupportItem(
      P12WaveStateDao stateDao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    P12TownParcelSupportService.handleRequestExpSupportItem(stateDao, characterId, session, packet, overrides);
  }

  static void handleSummonNpcPrepare(
      P12WaveStateDao stateDao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    P12TownParcelSupportService.handleSummonNpcPrepare(stateDao, characterId, session, packet, overrides);
  }

  static void handleSummonNpcByItem(
      P12WaveStateDao stateDao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    P12TownParcelSupportService.handleSummonNpcByItem(stateDao, characterId, session, packet, overrides);
  }

  public static Packet buildExpSupportCountChangedPush(long newRewardReceivableCount) {
    return P12TownParcelSupportService.buildExpSupportCountChangedPush(newRewardReceivableCount);
  }

  public static Packet buildSyncExpSupportInfoPush(
      long point, long rewardReceivedCount, long rewardReceivableCount) {
    return P12TownParcelSupportService.buildSyncExpSupportInfoPush(
        point, rewardReceivedCount, rewardReceivableCount);
  }

  public static Packet buildSummonNpcByItemPush(
      int result, long remainingChallengeCount, long reviveLimitCount, String playerId, String npcId) {
    return P12TownParcelSupportService.buildSummonNpcByItemPush(
        result, remainingChallengeCount, reviveLimitCount, playerId, npcId);
  }

  static void handlePlayMiniSlotGame(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet,
      Map<String, Object> overrides) {
    P12TownQuizSlotService.handlePlayMiniSlotGame(
        stateDao, characterId, clientSession, packet, overrides);
  }

  static void handleOpenQuizBox(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet,
      Map<String, Object> overrides) {
    P12TownQuizSlotService.handleOpenQuizBox(
        stateDao, characterId, clientSession, packet, overrides);
  }

  static void handleAnswerQuiz(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet,
      Map<String, Object> overrides) {
    P12TownQuizSlotService.handleAnswerQuiz(
        stateDao, characterId, clientSession, packet, overrides);
  }

  public static Map<Integer, Map<Integer, Long>> loadAvatarQuickSlots(
      Database database, long characterId) {
    return P12TownAvatarQuickSlotService.loadAvatarQuickSlots(database, characterId);
  }

  public static long loadAvatarQuickSlotPremiumCount(Database database, long characterId) {
    return P12TownAvatarQuickSlotService.loadAvatarQuickSlotPremiumCount(database, characterId);
  }

  static void handleAvatarQuickSlotList(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet,
      Map<String, Object> overrides) {
    P12TownAvatarQuickSlotService.handleAvatarQuickSlotList(
        stateDao, characterId, clientSession, packet, overrides);
  }

  static void handleRegistAvatarQuickSlot(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet,
      Map<String, Object> overrides) {
    P12TownAvatarQuickSlotService.handleRegistAvatarQuickSlot(
        stateDao, characterId, clientSession, packet, overrides);
  }

  static void handleEquipAvatarQuickSlot(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet,
      Map<String, Object> overrides) {
    P12TownAvatarQuickSlotService.handleEquipAvatarQuickSlot(
        stateDao, characterId, clientSession, packet, overrides);
  }

  public static void handleCharacterRename(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet,
      Map<String, Object> overrides) {
    P12TownRenameGivenNameService.handleCharacterRename(
        stateDao, characterId, clientSession, packet, overrides);
  }

  public static void handleChangeEquipGivenName(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet,
      Map<String, Object> overrides) {
    P12TownRenameGivenNameService.handleChangeEquipGivenName(
        stateDao, characterId, clientSession, packet, overrides);
  }

  public static Map<Long, String> loadEquipGivenNames(Connection connection, long characterId)
      throws SQLException {
    return P12TownRenameGivenNameService.loadEquipGivenNames(connection, characterId);
  }

  public static void ensureEquipGivenNameSchema(P12WaveStateDao stateDao) {
    P12TownRenameGivenNameService.ensureEquipGivenNameSchema(stateDao);
  }

  public static void recordExpSupportProgressInTx(
      Connection conn, int characterId, long pointDelta, int receivableDelta, long nowMillis)
      throws SQLException {
    P12TownParcelSupportService.recordExpSupportProgressInTx(
        conn, characterId, pointDelta, receivableDelta, nowMillis);
  }

  public static void handleUnlockBankExpired(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet,
      Map<String, Object> overrides) {
    P12TownBankTeleportService.handleUnlockBankExpired(
        stateDao, characterId, clientSession, packet, overrides);
  }

  public static void handleShopTeleportVillage(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet,
      Map<String, Object> overrides) {
    P12TownBankTeleportService.handleShopTeleportVillage(
        stateDao, characterId, clientSession, packet, overrides);
  }

  public static void handleApplyCashOption(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet,
      Map<String, Object> overrides) {
    P12TownBankTeleportService.handleApplyCashOption(
        stateDao, characterId, clientSession, packet, overrides);
  }

  public static boolean unlockBankExpired(
      P12WaveStateDao stateDao, int characterId, Session clientSession, int category, int page,
      int slot, long nowMillis, Map<String, Object> overrides) {
    return P12TownBankTeleportService.unlockBankExpired(
        stateDao, characterId, clientSession, category, page, slot, nowMillis, overrides);
  }

  public static boolean shopTeleportVillage(
      P12WaveStateDao stateDao, int characterId, Session clientSession, int fixedNpcHash,
      Map<String, Object> overrides) {
    return P12TownBankTeleportService.shopTeleportVillage(
        stateDao, characterId, clientSession, fixedNpcHash, overrides);
  }

  public static boolean applyCashOption(
      P12WaveStateDao stateDao, int characterId, Session clientSession, int cashTab, int cashSlot,
      long targetInstanceId, String cashOptionId, Map<String, Object> overrides) {
    return P12TownBankTeleportService.applyCashOption(
        stateDao, characterId, clientSession, cashTab, cashSlot,
        targetInstanceId, cashOptionId, overrides);
  }

  public static void handleOtherPlayerDetail(
      P12WaveStateDao stateDao, int requesterCharacterId, Session clientSession, Packet packet,
      Map<String, Object> overrides) {
    P12TownOtherPlayerDetailService.handleOtherPlayerDetail(
        stateDao, requesterCharacterId, clientSession, packet, overrides);
  }

  public static StockActionResult sellInventoryItemsAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      List<SellItemRequest> items,
      String visibleNpcId,
      boolean online) {
    PENDING_REBUY_SYNC.remove();
    if (!P12StockSaveBridge.isEnabled() || stateDao == null || characterId <= 0) {
      Outcome outcome = online ? Outcome.REJECTED : Outcome.NOT_APPLICABLE;
      return new StockActionResult(outcome, 0L, 0L);
    }
    if (items == null
        || items.isEmpty()
        || items.size() > MAX_SELL_BATCH
        || !P12EconomyService.enforceRuntimeArbitrageGuard(stateDao)) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
    long nowMillis = System.currentTimeMillis();
    boolean soloEnabled =
        stateDao.database() != null
            && stateDao.database().solo() != null
            && stateDao.database().solo().enabled();
    try {
      StockActionResult result =
          stateDao.runAtomic(
              true,
              connection ->
                  executeBatchSaleInTx(
                      connection, characterId, items, visibleNpcId, online, soloEnabled, nowMillis));
      if (result.applied() && visibleNpcId != null && !visibleNpcId.isBlank()) {
        PENDING_REBUY_SYNC.set(new PendingRebuySync(characterId, visibleNpcId));
      }
      return result;
    } catch (BusinessRejectionException rejected) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
  }

  static StockActionResult executeBatchSaleInTx(
      Connection connection,
      int characterId,
      List<SellItemRequest> items,
      String visibleNpcId,
      boolean online,
      boolean soloEnabled,
      long nowMillis)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")) {
      if (online) {
        throw new BusinessRejectionException("Missing game_character table for online sale");
      }
      return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
    }
    if (!TradeModels.tableExists(connection, "character_inventory")
        || !StockLedgerRows.hasStockCharacter(connection, characterId)) {
      throw new BusinessRejectionException("Missing inventory owner or stock schema");
    }
    verifyCanonicalShopNpcInTx(connection, visibleNpcId, online);

    boolean hasTab = StockLedgerRows.hasColumn(connection, "character_inventory", "tab");
    boolean hasItemRowId = StockLedgerRows.hasColumn(connection, "character_inventory", "item_row_id");
    boolean canBuyBack = canRememberBuyBackInTx(connection, visibleNpcId);
    boolean canCapturePreview =
        canBuyBack && canCaptureRebuyPreviewInTx(connection, soloEnabled, hasTab, hasItemRowId);
    boolean trackBuyBackJournal =
        canBuyBack
            && UnifiedGameLedgerRepository.enabled()
            && StockIdentity.hasIdentityColumns(connection);
    SlotContext slot =
        new SlotContext(
            characterId, visibleNpcId, hasTab, hasItemRowId, canBuyBack, canCapturePreview);
    Set<Long> touched = new HashSet<>();
    List<InventorySlotSync> syncedSlots = new ArrayList<>(items.size());
    long totalGold;
    long nextGold;
    if (trackBuyBackJournal) {
      long[] trackedTotals =
          executeTrackedBuyBackBatchInTx(connection, slot, items, touched, syncedSlots);
      totalGold = trackedTotals[0];
      nextGold = trackedTotals[1];
    } else {
      long[] aggregateTotals =
          executeAggregateBatchInTx(connection, slot, items, touched, syncedSlots);
      totalGold = aggregateTotals[0];
      nextGold = aggregateTotals[1];
    }
    return new StockActionResult(Outcome.COMMITTED, totalGold, nextGold, List.copyOf(syncedSlots));
  }

  private static long[] executeTrackedBuyBackBatchInTx(
      Connection connection,
      SlotContext ctx,
      List<SellItemRequest> items,
      Set<Long> touched,
      List<InventorySlotSync> syncedSlots)
      throws SQLException {
    long[] wallet = StockLedgerRows.readCharacterWallet(connection, ctx.characterId());
    long beforeGold = wallet[0];
    long dia = wallet[1];
    long totalGold = 0L;
    for (SellItemRequest req : items) {
      long slotGold =
          executeTrackedBuyBackSlotInTx(connection, ctx, req, beforeGold, touched, syncedSlots);
      beforeGold = addGoldWithinCapOrReject(beforeGold, slotGold);
      totalGold = addExactOrReject(totalGold, slotGold);
    }
    StockIdentity.assertWallet(connection, ctx.characterId(), beforeGold, dia);
    return new long[] {totalGold, beforeGold};
  }

  private static long executeTrackedBuyBackSlotInTx(
      Connection connection,
      SlotContext ctx,
      SellItemRequest req,
      long beforeGold,
      Set<Long> touched,
      List<InventorySlotSync> syncedSlots)
      throws SQLException {
    validateSellRequest(req, ctx.hasTab());
    SlotRow slotRow = loadSellableSlotInTx(connection, ctx, req, touched);
    int sellCount = req.count() > 0 ? req.count() : slotRow.stackCount();
    if (sellCount > slotRow.stackCount()) {
      throw new BusinessRejectionException("Sell count exceeds stack size");
    }
    long unitPrice = resolveSafeSellPriceInTx(connection, slotRow.itemRowId(), slotRow.itemId());
    long slotGold = multiplyExactOrReject(unitPrice, sellCount);
    addGoldWithinCapOrReject(beforeGold, slotGold);
    if (sellCount == slotRow.stackCount()) {
      return executeTrackedFullBuyBackSlotInTx(
          connection, ctx, req, slotRow, sellCount, unitPrice, slotGold, syncedSlots);
    }
    TownStackSaleJournal.Sale sale =
        TownStackSaleJournal.capture(
            connection,
            null,
            ctx.characterId(),
            slotRow.rowId(),
            slotRow.stackCount(),
            sellCount,
            unitPrice);
    if (sale == null) {
      throw new BusinessRejectionException("Missing merchant sale journal capture");
    }
    long ticket =
        rememberBuyBackOrReject(connection, ctx, slotRow.rowId(), sellCount, unitPrice);
    applyInventoryDeductionInTx(
        connection, ctx.characterId(), slotRow.rowId(), slotRow.stackCount(), sellCount);
    long[] after = StockLedgerRows.adjustCharacterWallet(connection, ctx.characterId(), slotGold, 0L);
    sale.record(connection, ticket, ctx.visibleNpcId(), beforeGold, after[0], after[1], OP_SHOP_SELL_ITEMS);
    syncedSlots.add(new InventorySlotSync(slotRow.resolvedTab(), req.slotIndex(), 0));
    return slotGold;
  }

  private static long executeTrackedFullBuyBackSlotInTx(
      Connection connection,
      SlotContext ctx,
      SellItemRequest req,
      SlotRow slotRow,
      int sellCount,
      long unitPrice,
      long slotGold,
      List<InventorySlotSync> syncedSlots)
      throws SQLException {
    long uid = StockIdentity.owned(connection, ctx.characterId(), slotRow.rowId());
    StockIdentity.assertStack(
        connection, ctx.characterId(), uid, slotRow.itemId(), slotRow.stackCount());
    long ticket =
        rememberBuyBackOrReject(connection, ctx, slotRow.rowId(), sellCount, unitPrice);
    applyInventoryDeductionInTx(
        connection, ctx.characterId(), slotRow.rowId(), slotRow.stackCount(), sellCount);
    StockIdentity.verify(connection, uid, 1);
    long[] after = StockLedgerRows.adjustCharacterWallet(connection, ctx.characterId(), slotGold, 0L);
    StockIdentity.assertWallet(connection, ctx.characterId(), after[0], after[1]);
    String requestKey =
        "town-full:sell:" + ticket + ":" + ctx.characterId() + ":" + ctx.visibleNpcId();
    var journal = new UnifiedGameLedgerRepository(connection, OP_SHOP_SELL_ITEMS, requestKey);
    journal.consume(
        ctx.characterId(), "shop", UnifiedGameLedgerRepository.item(slotRow.itemId()), uid, sellCount, 0);
    journal.grant(ctx.characterId(), "shop", "GOLD", 0, slotGold, after[0]);
    syncedSlots.add(new InventorySlotSync(slotRow.resolvedTab(), req.slotIndex(), 0));
    return slotGold;
  }

  private static long[] executeAggregateBatchInTx(
      Connection connection,
      SlotContext ctx,
      List<SellItemRequest> items,
      Set<Long> touched,
      List<InventorySlotSync> syncedSlots)
      throws SQLException {
    long[] wallet = StockLedgerRows.readCharacterWallet(connection, ctx.characterId());
    long runningGold = wallet[0];
    var journal = new UnifiedGameLedgerRepository(connection, OP_SHOP_SELL_ITEMS, null);
    long totalGold = 0L;
    for (SellItemRequest req : items) {
      long pieceGold =
          executeSingleSlotSaleInTx(connection, ctx, req, journal, touched, syncedSlots);
      runningGold = addGoldWithinCapOrReject(runningGold, pieceGold);
      totalGold = addExactOrReject(totalGold, pieceGold);
    }
    long[] after = StockLedgerRows.adjustCharacterWallet(connection, ctx.characterId(), totalGold, 0L);
    StockIdentity.assertWallet(connection, ctx.characterId(), after[0], after[1]);
    long nextGold = after[0];
    journal.grant(ctx.characterId(), "shop", "GOLD", 0, totalGold, nextGold);
    return new long[] {totalGold, nextGold};
  }

  private record SlotContext(
      int characterId,
      String visibleNpcId,
      boolean hasTab,
      boolean hasItemRowId,
      boolean canBuyBack,
      boolean canCapturePreview) {}

  private record SlotRow(
      long rowId, String itemId, int stackCount, int resolvedTab, long itemRowId, long itemSerial) {}

  private static void verifyCanonicalShopNpcInTx(
      Connection connection, String visibleNpcId, boolean online) throws SQLException {
    if (visibleNpcId == null || visibleNpcId.isBlank()) {
      if (online) {
        throw new BusinessRejectionException("Missing visible shop NPC for online sale");
      }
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
    String sql =
        "SELECT f.Shop_row_id FROM FixedNpcInfo f "
            + "JOIN ShopInfo i ON i.row_id = f.Shop_row_id "
            + "WHERE f.Id = ? AND f.Shop_table = 'ShopInfo' AND i.IsCanonical <> 0 "
            + "ORDER BY f.row_id LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, visibleNpcId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("NPC does not host a canonical shop: " + visibleNpcId);
        }
      }
    }
  }

  private static boolean canRememberBuyBackInTx(Connection connection, String visibleNpcId)
      throws SQLException {
    if (visibleNpcId == null || visibleNpcId.isBlank()) {
      return false;
    }
    return TradeModels.tableExists(connection, "track2_merchant_sale")
        && TradeModels.tableExists(connection, "track2_merchant_status")
        && TradeModels.tableExists(connection, "solo_enhance_blessing")
        && TradeModels.tableExists(connection, "equipment_instance_status")
        && StockLedgerRows.hasColumn(connection, "character_inventory", "created_at");
  }

  private static boolean canCaptureRebuyPreviewInTx(
      Connection connection, boolean soloEnabled, boolean hasTab, boolean hasItemRowId)
      throws SQLException {
    if (!soloEnabled || !hasTab || !hasItemRowId) {
      return false;
    }
    return TradeModels.tableExists(connection, "ItemInfo")
        && TradeModels.tableExists(connection, "item_detail")
        && TradeModels.tableExists(connection, "equipment_level_status")
        && TradeModels.columnExists(connection, "ItemInfo", "EquipInfo_MaxDurability")
        && StockLedgerRows.hasColumn(connection, "character_inventory", "option_choice")
        && StockLedgerRows.hasColumn(connection, "character_inventory", "grade")
        && StockLedgerRows.hasColumn(connection, "character_inventory", "durability")
        && StockLedgerRows.hasColumn(connection, "character_inventory", "enhance_level")
        && StockLedgerRows.hasColumn(connection, "character_inventory", "expire_time");
  }

  private static long executeSingleSlotSaleInTx(
      Connection connection,
      SlotContext ctx,
      SellItemRequest req,
      UnifiedGameLedgerRepository journal,
      Set<Long> touched,
      List<InventorySlotSync> syncedSlots)
      throws SQLException {
    validateSellRequest(req, ctx.hasTab());
    SlotRow slotRow = loadSellableSlotInTx(connection, ctx, req, touched);
    int sellCount = req.count() > 0 ? req.count() : slotRow.stackCount();
    if (sellCount > slotRow.stackCount()) {
      throw new BusinessRejectionException("Sell count exceeds stack size");
    }
    long unitPrice = resolveSafeSellPriceInTx(connection, slotRow.itemRowId(), slotRow.itemId());
    long slotGold = multiplyExactOrReject(unitPrice, sellCount);
    long uid = StockIdentity.owned(connection, ctx.characterId(), slotRow.rowId());
    if (ctx.canBuyBack()) {
      rememberBuyBackOrReject(connection, ctx, slotRow.rowId(), sellCount, unitPrice);
    }
    applyInventoryDeductionInTx(
        connection, ctx.characterId(), slotRow.rowId(), slotRow.stackCount(), sellCount);
    int remaining = slotRow.stackCount() - sellCount;
    StockIdentity.assertStack(connection, ctx.characterId(), uid, slotRow.itemId(), remaining);
    journal.consume(
        ctx.characterId(),
        "shop",
        UnifiedGameLedgerRepository.item(slotRow.itemId()),
        uid,
        sellCount,
        remaining);
    syncedSlots.add(new InventorySlotSync(slotRow.resolvedTab(), req.slotIndex(), 0));
    return slotGold;
  }

  private static void validateSellRequest(SellItemRequest req, boolean hasTab) {
    if (req == null || req.slotIndex() < 0 || req.count() < 0 || req.tabCategory() < -1) {
      throw new BusinessRejectionException("Invalid sell slot request");
    }
    if (req.tabCategory() >= 0 && (!hasTab || req.count() == 0)) {
      throw new BusinessRejectionException("Invalid tabbed sell slot request");
    }
  }

  private static SlotRow loadSellableSlotInTx(
      Connection connection, SlotContext ctx, SellItemRequest req, Set<Long> touched)
      throws SQLException {
    boolean filterTab = ctx.hasTab() && req.tabCategory() >= 0;
    boolean hasExpireTime = StockLedgerRows.hasColumn(connection, "character_inventory", "expire_time");
    boolean hasSerial = StockLedgerRows.hasColumn(connection, "character_inventory", "item_serial");
    boolean hasSerialHi =
        hasSerial && StockLedgerRows.hasColumn(connection, "character_inventory", "item_serial_hi");
    String lockColumn = detectLockColumn(connection);
    String tabSelect = ctx.hasTab() ? ", tab" : ", 0";
    String rowIdSelect = ctx.hasItemRowId() ? ", COALESCE(item_row_id, 0)" : ", 0";
    String serialSelect = hasSerial ? ", COALESCE(item_serial, 0)" : ", 0";
    String serialHiSelect = hasSerialHi ? ", COALESCE(item_serial_hi, 0)" : ", 0";
    String lockSelect = lockColumn != null ? ", COALESCE(CAST(" + lockColumn + " AS TEXT), '')" : ", ''";
    String whereTab = filterTab ? " AND tab = ?" : "";
    String expireFilter =
        hasExpireTime
            ? " AND (COALESCE(expire_time,'')='' OR julianday(expire_time)>julianday('now'))"
            : "";
    String sql =
        "SELECT id, item_id, stack_count"
            + tabSelect
            + rowIdSelect
            + serialSelect
            + serialHiSelect
            + lockSelect
            + " FROM character_inventory WHERE character_id = ?"
            + whereTab
            + " AND slot_index = ? AND equipped = 0"
            + expireFilter
            + " LIMIT 2";
    SlotRow slotRow;
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, ctx.characterId());
      if (filterTab) {
        query.setInt(2, req.tabCategory());
        query.setInt(3, req.slotIndex());
      } else {
        query.setInt(2, req.slotIndex());
      }
      try (ResultSet rows = query.executeQuery()) {
        slotRow = readSingleSlotRow(rows, req.slotIndex(), touched);
      }
    }
    assertPetNotBoundInTx(connection, ctx.characterId(), slotRow.itemId(), slotRow.itemSerial());
    return slotRow;
  }

  private static String detectLockColumn(Connection connection) throws SQLException {
    for (String column : LOCK_COLUMNS) {
      if (StockLedgerRows.hasColumn(connection, "character_inventory", column)) {
        return column;
      }
    }
    return null;
  }

  private static SlotRow readSingleSlotRow(ResultSet rows, int slotIndex, Set<Long> touched)
      throws SQLException {
    if (!rows.next()) {
      throw new BusinessRejectionException("No sellable unequipped item at slot " + slotIndex);
    }
    long rowId = rows.getLong(1);
    String itemId = rows.getString(2);
    long quantity = rows.getLong(3);
    int resolvedTab = rows.getInt(4);
    long itemRowId = rows.getLong(5);
    long serialLo = rows.getLong(6);
    long serialHi = rows.getLong(7);
    String lockValue = rows.getString(8);
    if (isLockedValue(lockValue)) {
      throw new BusinessRejectionException("Locked item cannot be sold at slot " + slotIndex);
    }
    if (quantity < 1L || quantity > Integer.MAX_VALUE || rows.next() || !touched.add(rowId)) {
      throw new BusinessRejectionException("Ambiguous sale or invalid stack count");
    }
    long fullSerial = (serialHi << 32) | (serialLo & 0xFFFFFFFFL);
    return new SlotRow(rowId, itemId, (int) quantity, resolvedTab, itemRowId, fullSerial);
  }

  private static boolean isLockedValue(String lockValue) {
    if (lockValue == null) {
      return false;
    }
    return !UNLOCKED_VALUES.contains(lockValue.trim().toLowerCase(Locale.ROOT));
  }

  private static void assertPetNotBoundInTx(
      Connection connection, int characterId, String itemId, long petSerial) throws SQLException {
    if (petSerial > 0L) {
      var pet = PetAndServantLifecycleService.getPetInTx(connection, characterId, petSerial);
      if (pet.isPresent() && pet.get().summoned()) {
        throw new BusinessRejectionException("Summoned pet cannot be sold: " + petSerial);
      }
    }
    if (PetAndServantLifecycleService.isPetInExpeditionInTx(
        connection, characterId, itemId, petSerial)) {
      throw new BusinessRejectionException("Expedition pet cannot be sold: " + itemId);
    }
    if (isPetRidingInTx(connection, characterId, itemId, petSerial)) {
      throw new BusinessRejectionException("Riding pet or servant cannot be sold: " + itemId);
    }
  }

  private static boolean isPetRidingInTx(
      Connection connection, int characterId, String itemId, long petSerial) throws SQLException {
    if (!TradeModels.tableExists(connection, "p19_servant_ride_state")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM p19_servant_ride_state "
            + "WHERE character_id = ? AND riding = 1 "
            + "AND ((servant_serial > 0 AND servant_serial = ?) OR servant_id = ?) LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setLong(2, petSerial);
      query.setString(3, itemId == null ? "" : itemId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static long resolveSafeSellPriceInTx(
      Connection connection, long itemRowId, String itemId) throws SQLException {
    long unitPrice = queryItemInfoSellPriceByRowId(connection, itemRowId);
    if (unitPrice <= 0L) {
      Optional<P12ContentCatalogDao.ItemPriceRecord> priceRec =
          P12ContentCatalogDao.findItemPriceInConnection(connection, itemId);
      if (priceRec.isEmpty() || !priceRec.get().canSell() || priceRec.get().sellPrice() <= 0L) {
        throw new BusinessRejectionException("Item not sellable in catalog: " + itemId);
      }
      unitPrice = priceRec.get().sellPrice();
    }
    enforceAntiArbitrageCeiling(itemId, unitPrice);
    var minUnitBuy = P12ContentCatalogDao.findMinUnitBuyGoldInConnection(connection, itemId);
    if (minUnitBuy.isPresent() && unitPrice > minUnitBuy.getAsLong()) {
      throw new BusinessRejectionException("Sell price exceeds shop buy price: " + itemId);
    }
    return unitPrice;
  }

  private static long queryItemInfoSellPriceByRowId(Connection connection, long itemRowId)
      throws SQLException {
    if (itemRowId <= 0L
        || !TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.columnExists(connection, "ItemInfo", "SellPrice")) {
      return 0L;
    }
    boolean hasCanSell = TradeModels.columnExists(connection, "ItemInfo", "CanSellTotheShop");
    String sql =
        hasCanSell
            ? "SELECT SellPrice, CanSellTotheShop FROM ItemInfo WHERE row_id = ? LIMIT 1"
            : "SELECT SellPrice, '' FROM ItemInfo WHERE row_id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, itemRowId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return 0L;
        }
        String rawSellPrice = rows.getString(1);
        String rawCanSell = rows.getString(2);
        if (!parseCanSellFlag(rawCanSell)) {
          throw new BusinessRejectionException("Item marked unsellable in ItemInfo: " + itemRowId);
        }
        if (rawSellPrice == null || rawSellPrice.isBlank()) {
          return 0L;
        }
        long parsed = parsePriceOrReject(rawSellPrice, itemRowId);
        if (parsed <= 0L) {
          throw new BusinessRejectionException("Non-positive SellPrice in ItemInfo: " + itemRowId);
        }
        return parsed;
      }
    }
  }

  private static boolean parseCanSellFlag(String text) {
    if (text == null || text.isBlank()) {
      return true;
    }
    String lower = text.trim().toLowerCase(Locale.ROOT);
    return !("false".equals(lower) || "no".equals(lower) || "0".equals(lower));
  }

  private static long parsePriceOrReject(String rawSellPrice, long itemRowId) {
    try {
      return (long) Double.parseDouble(rawSellPrice.trim());
    } catch (NumberFormatException bad) {
      throw new BusinessRejectionException("Invalid SellPrice in ItemInfo: " + itemRowId);
    }
  }

  private static void enforceAntiArbitrageCeiling(String itemId, long unitPrice) {
    if (itemId != null
        && itemId.startsWith("P12_Pet_")
        && unitPrice > P12StockSaveBridge.PET_ADOPT_GOLD_COST) {
      throw new BusinessRejectionException("Synthetic pet sell arbitrage blocked");
    }
    if (itemId != null
        && itemId.startsWith("Jewel_Tier_")
        && unitPrice > P12StockSaveBridge.JEWEL_UPGRADE_GOLD_COST) {
      throw new BusinessRejectionException("Synthetic jewel sell arbitrage blocked");
    }
  }

  private static long rememberBuyBackOrReject(
      Connection connection,
      SlotContext ctx,
      long rowId,
      int sellCount,
      long unitPrice)
      throws SQLException {
    try {
      long ticket =
          BuyBackService.remember(
              connection, ctx.characterId(), ctx.visibleNpcId(), rowId, sellCount, unitPrice);
      if (ctx.canCapturePreview()) {
        RebuyWire.capture(connection, ticket, ctx.characterId(), rowId, sellCount);
      }
      return ticket;
    } catch (IllegalArgumentException rejected) {
      throw new BusinessRejectionException("BuyBack snapshot rejected: " + rejected.getMessage());
    }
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
    InventoryActionDao.deleteItemAuxRowsInTx(connection, characterId, rowId);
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

  private static long addGoldWithinCapOrReject(long currentGold, long deltaGold) {
    long nextGold = addExactOrReject(currentGold, deltaGold);
    if (nextGold > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Native gold bound");
    }
    return nextGold;
  }

  private static long addExactOrReject(long left, long right) {
    try {
      return Math.addExact(left, right);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("Batch sale gold overflow");
    }
  }

  private static long multiplyExactOrReject(long unitPrice, int sellCount) {
    try {
      return Math.multiplyExact(unitPrice, (long) sellCount);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("Sale price arithmetic overflow");
    }
  }
}
