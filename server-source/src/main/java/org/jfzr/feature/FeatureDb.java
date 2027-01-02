// 【模块职责】保留活动/库存服务原有 DAO 入口、连接来源及对外记录类型。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FeatureDb {
  static final Logger log = LoggerFactory.getLogger(FeatureDb.class);

  final Database db;

  public FeatureDb(Database inputDb) {
    this.db = inputDb;
    if (db.solo().enabled()) {
      try (var connection = db.open()) {
        org.jfzr.balance.SoloCatalogPolicy.install(connection);
      } catch (java.sql.SQLException sqlFailure) {
        throw new IllegalStateException("Could not open solo catalog view", sqlFailure);
      }
    }
  }

  public String displayMembership(FeatureDb.Vip raw) {
    return org.jfzr.balance.SoloQuality.effectiveMembership(
        db, raw.accountId(), raw.membershipExpire());
  }

  String catalog() {
    return db.solo().enabled() ? org.jfzr.balance.SoloCatalogPolicy.VIEW : "cash_product";
  }

  public boolean soloEnabled() {
    return db.solo().enabled();
  }

  public FeatureService.Result soloPurchase(long account, long character, String id) {
    return CashShopStore.soloPurchase(this, account, character, id);
  }

  public List<String> suppressedTutorialNotices() {
    return ProgressionRewardStore.suppressedTutorialNotices(this);
  }

  public Database database() {
    return this.db;
  }

  public List<FeatureDb.Product> products(
      String productsKey, String inputProductsKey, boolean enabled, int productsIndex) {
    return CashCatalogQueries.products(this, productsKey, inputProductsKey, enabled, productsIndex);
  }

  public FeatureDb.Product product(String productKey) {
    return CashCatalogQueries.product(this, productKey);
  }

  public FeatureDb.Product productByOid(long productByOidId) {
    return CashCatalogQueries.productByOid(this, productByOidId);
  }

  public FeatureDb.Product productByItemRow(long productByItemRowId) {
    return CashCatalogQueries.productByItemRow(this, productByItemRowId);
  }

  public List<String> productIds() {
    return CashCatalogQueries.productIds(this);
  }

  public List<FeatureDb.Product> productsByCategoryId(int productsByCategoryIdIndex,
      int inputProductsByCategoryIdIndex, boolean enabled, int localProductsByCategoryIdIndex) {
    return CashCatalogQueries.productsByCategoryId(this, productsByCategoryIdIndex,
        inputProductsByCategoryIdIndex, enabled, localProductsByCategoryIdIndex);
  }

  public List<Integer> allCategoryIds() {
    return CashCatalogQueries.allCategoryIds(this);
  }

  public int countFeatured() {
    return CashCatalogQueries.countFeatured(this);
  }

  public List<FeatureDb.Product> productsFeatured(
      int productsFeaturedIndex, int inputProductsFeaturedIndex) {
    return CashCatalogQueries.productsFeatured(
        this, productsFeaturedIndex, inputProductsFeaturedIndex);
  }

  public List<FeatureDb.Product> productsNew(int productsNewIndex, int inputProductsNewIndex) {
    return CashCatalogQueries.productsNew(this, productsNewIndex, inputProductsNewIndex);
  }

  public int countByCategoryId(int countByCategoryIdIndex) {
    return CashCatalogQueries.countByCategoryId(this, countByCategoryIdIndex);
  }

  public String categoryName(int categoryNameIndex) {
    return CashCatalogQueries.categoryName(this, categoryNameIndex);
  }

  public int cashPoint(long cashPointId) {
    return CharacterWalletStore.cashPoint(this, cashPointId);
  }

  public int boundCashPoint(long boundCashPointId) {
    return CharacterWalletStore.boundCashPoint(this, boundCashPointId);
  }

  public boolean deductCash(long deductCashId, int deductCashIndex) {
    return CharacterWalletStore.deductCash(this, deductCashId, deductCashIndex);
  }

  public int storageStoredCount(long storageStoredCountId) {
    return InventoryStorageStore.storageStoredCount(this, storageStoredCountId);
  }

  public List<FeatureDb.StorageRow> storage(long storageId, boolean enabled) {
    return InventoryStorageStore.storage(this, storageId, enabled);
  }

  public long addStorage(
      long addStorageId, long inputAddStorageId, String addStorageKey, String inputAddStorageKey) {
    return InventoryStorageStore.addStorage(
        this, addStorageId, inputAddStorageId, addStorageKey, inputAddStorageKey);
  }

  public long addStorage(long addStorageId, long inputAddStorageId, String addStorageKey,
      String inputAddStorageKey, String localAddStorageKey, int addStorageIndex) {
    return InventoryStorageStore.addStorage(this, addStorageId, inputAddStorageId, addStorageKey,
        inputAddStorageKey, localAddStorageKey, addStorageIndex);
  }

  int nextSlotIndex(Connection connection, long nextSlotIndexId, String nextSlotIndexKey)
      throws java.sql.SQLException {
    return InventoryStorageStore.nextSlotIndex(connection, nextSlotIndexId, nextSlotIndexKey);
  }

  public boolean markClaimed(long markClaimedId, long inputMarkClaimedId) {
    return InventoryStorageStore.markClaimed(this, markClaimedId, inputMarkClaimedId);
  }

  public long gold(long goldId) {
    return CharacterWalletStore.gold(this, goldId);
  }

  public int consumeInventory(long consumeInventoryId, int consumeInventoryIndex) {
    return InventoryStackWrites.consumeInventory(this, consumeInventoryId, consumeInventoryIndex);
  }

  public long reviveStone(long reviveStoneId) {
    return DailyReviveStore.reviveStone(this, reviveStoneId);
  }

  public long refreshDailyRevive(
      long refreshDailyReviveId, int refreshDailyReviveIndex, String refreshDailyReviveKey) {
    return DailyReviveStore.refreshDailyRevive(
        this, refreshDailyReviveId, refreshDailyReviveIndex, refreshDailyReviveKey);
  }

  public long dailyRevival(long role, java.time.LocalDateTime stamp) {
    return DailyReviveStore.dailyRevival(this, role, stamp);
  }

  public long reviveDaily(long reviveDailyId) {
    return DailyReviveStore.reviveDaily(this, reviveDailyId);
  }

  public long revivePcCafe(long revivePcCafeId) {
    return DailyReviveStore.revivePcCafe(this, revivePcCafeId);
  }

  public long[] consumeRevive(long consumeReviveId) {
    return DailyReviveStore.consumeRevive(this, consumeReviveId);
  }

  public String nobleTicket(long nobleTicketId) {
    return DailyReviveStore.nobleTicket(this, nobleTicketId);
  }

  public String dailyTime(String dailyTimeKey, long dailyTimeId) {
    return DailyReviveStore.dailyTime(this, dailyTimeKey, dailyTimeId);
  }

  public void setDailyTime(String setDailyTimeKey, long setDailyTimeId, String inputSetDailyTimeKey) {
    DailyReviveStore.setDailyTime(this, setDailyTimeKey, setDailyTimeId, inputSetDailyTimeKey);
  }

  public void setDailyRevive(
      long setDailyReviveId, int setDailyReviveIndex, String setDailyReviveKey) {
    DailyReviveStore.setDailyRevive(this, setDailyReviveId, setDailyReviveIndex, setDailyReviveKey);
  }

  public long accountIdOf(long accountIdOfId) {
    return DailyReviveStore.accountIdOf(this, accountIdOfId);
  }

  public FeatureDb.SlotMove swapSlots(long character, int tab, int sourceSlot, int targetSlot) {
    return InventoryBagStore.swapSlots(this, character, tab, sourceSlot, targetSlot);
  }

  public FeatureDb.ClaimTransfer claimToInventory(
      long claimToInventoryId, long inputItemTabCache, int claimToInventoryIndex) {
    return InventoryStorageStore.claimToInventory(
        this, claimToInventoryId, inputItemTabCache, claimToInventoryIndex);
  }

  public String itemTab(long itemTabId) {
    return InventoryBagStore.itemTab(this, itemTabId);
  }

  public List<FeatureDb.InvRow> inventory(long inventoryId) {
    return InventoryBagStore.inventory(this, inventoryId);
  }

  List<FeatureDb.InvRow> inventory(Connection snapshot, long character) throws java.sql.SQLException {
    return InventoryBagStore.inventory(snapshot, character);
  }

  public int usedSlots(long usedSlotsId) {
    return InventoryBagStore.usedSlots(this, usedSlotsId);
  }

  public int maxStack(long maxStackId) {
    return InventoryBagStore.maxStack(this, maxStackId);
  }

  public int addInventory(
      long addInventoryId, long inputAddInventoryId, String addInventoryKey, int addInventoryIndex) {
    return InventoryStackWrites.addInventory(
        this, addInventoryId, inputAddInventoryId, addInventoryKey, addInventoryIndex);
  }

  public int addInventory(long cid, long row, String item, int count, int requestedTab) {
    return InventoryStackWrites.addInventory(this, cid, row, item, count, requestedTab);
  }

  public void setOptionChoice(long setOptionChoiceId, String setOptionChoiceKey) {
    ProgressionRewardStore.setOptionChoice(this, setOptionChoiceId, setOptionChoiceKey);
  }

  public FeatureDb.Vip vip(long vipId) {
    return ProgressionRewardStore.vip(this, vipId);
  }

  public void saveVip(FeatureDb.Vip inputVip) {
    ProgressionRewardStore.saveVip(this, inputVip);
  }

  public String[] vipRuleFor(long vipRuleForId) {
    return ProgressionRewardStore.vipRuleFor(this, vipRuleForId);
  }

  public boolean rewardGranted(long rewardGrantedId, int rewardGrantedIndex) {
    return ProgressionRewardStore.rewardGranted(this, rewardGrantedId, rewardGrantedIndex);
  }

  public void markReward(long characterId, int step) {
    recordRewardIfNew(characterId, step);
  }

  boolean recordRewardIfNew(long characterId, int step) {
    return ProgressionRewardStore.recordRewardIfNew(this, characterId, step);
  }

  public void logPurchase(long logPurchaseId, long inputLogPurchaseId, String logPurchaseKey,
      int logPurchaseIndex, int inputLogPurchaseIndex, String inputLogPurchaseKey) {
    CashShopStore.logPurchase(this, logPurchaseId, inputLogPurchaseId, logPurchaseKey,
        logPurchaseIndex, inputLogPurchaseIndex, inputLogPurchaseKey);
  }

  public static record ClaimTransfer(String code, List<FeatureDb.InventoryChange> changes) {
    public boolean ok() {
      return "OK".equals(this.code);
    }
  }

  public static record InvRow(long id, int slot, int tab, long itemRowId, String itemId, int count,
      boolean equipped, String optionChoice) {
    public static final String SELECT_COLUMNS =
        "id,slot_index,tab,item_row_id,item_id,stack_count,equipped,option_choice";

    public static InvRow fromResultSet(ResultSet row) throws SQLException {
      return new InvRow(row.getLong(1), row.getInt(2), row.getInt(3), row.getLong(4),
          row.getString(5), row.getInt(6), row.getInt(7) != 0, row.getString(8));
    }
  }

  public static record InventoryChange(FeatureDb.InvRow item, int added) {}

  public static record Product(long id, String productId, long itemRowId, String itemId,
      String category, String subCategory, int price, int onShelf, int limit, int featured,
      String memo, long oidProduct, String productName, int itemCount, int usableClass,
      int discountPrice, int categoryId, int expireProduct, int kpointLimit, int accountMaxQuantity,
      int purchaseInterval, String salePeriodStart, String salePeriodEnd, int isRefundable,
      int isPresentable, int isCashUsable, int isKPointUsable, int isMileageUsable, int isGoldUsable,
      int isRelationSortDesc, int productType, int productTag, int limitProductCount, int soldCount,
      int orderCategory, String limitWeek, String limitTime, int isBuyableVip) {}

  public static record SlotMove(FeatureDb.InvRow beforeSource, FeatureDb.InvRow beforeTarget,
      FeatureDb.InvRow source, FeatureDb.InvRow target) {}

  public static record StorageRow(long id, long itemRowId, String itemId, String status, String at,
      String tab, int slotIndex, int stackCount) {}

  public static record Vip(
      long accountId, long point, int step, String lastDaily, String membershipExpire) {}
}
