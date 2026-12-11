package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import org.jfzr.balance.SoloCatalogPolicy;
import org.jfzr.data.Database;
import org.jfzr.feature.store.AccountWalletCheckoutStore;
import org.jfzr.feature.store.AppearanceDyeStore;
import org.jfzr.feature.store.CashShopCatalogStore;
import org.jfzr.feature.store.ConsumableInventoryStore;
import org.jfzr.feature.store.DailyActivityStore;
import org.jfzr.feature.store.PackageVipStorageStore;
import org.jfzr.feature.store.TitleCollectionStore;

/**
 * 外围特性与商城系统数据访问统一门面（Facade）。
 * <p>将持久化逻辑按业务域委派至 {@code org.jfzr.feature.store.*} 七大高内聚领域 Store
 * （外观染色、每日任务签到、称号与收藏被动、商城目录检索、账号点券钱包、消耗品背包、礼包保存箱与 VIP），
 * 并 100% 保持历史公开方法签名与嵌套记录类型向后兼容。
 */
public final class FeatureDb {
  private final Database db;
  private final AppearanceDyeStore appearanceStore;
  private final DailyActivityStore dailyStore;
  private final TitleCollectionStore titleCollectionStore;
  private final CashShopCatalogStore shopCatalogStore;
  private final ConsumableInventoryStore inventoryStore;
  private final PackageVipStorageStore vipStorageStore;

  /**
   * 构造特性数据库门面并在单机模式下确保商城目录视图就绪。
   *
   * @param database 数据库连接源
   */
  public FeatureDb(Database database) {
    this.db = Objects.requireNonNull(database, "database");
    if (this.db.solo().enabled()) {
      try (var connection = this.db.open()) {
        SoloCatalogPolicy.install(connection);
      } catch (SQLException failure) {
        throw new IllegalStateException("Could not open solo catalog view", failure);
      }
    }
    this.appearanceStore = new AppearanceDyeStore(this.db);
    this.dailyStore = new DailyActivityStore(this.db);
    this.titleCollectionStore = new TitleCollectionStore(this.db);
    this.shopCatalogStore = new CashShopCatalogStore(this.db);
    this.inventoryStore = new ConsumableInventoryStore(this.db);
    this.vipStorageStore = new PackageVipStorageStore(this.db, this.inventoryStore);
  }

  /** 返回外观、装备显隐与染色领域 Store。 */
  public AppearanceDyeStore appearanceStore() { return this.appearanceStore; }

  /** 返回每日重置、签到时间戳与日常复活石领域 Store。 */
  public DailyActivityStore dailyStore() { return this.dailyStore; }

  /** 返回称号佩戴与图鉴收藏被动加成领域 Store。 */
  public TitleCollectionStore titleCollectionStore() { return this.titleCollectionStore; }

  /** 返回商城目录检索领域 Store。 */
  public CashShopCatalogStore shopCatalogStore() { return this.shopCatalogStore; }

  /** 返回账号点券钱包与单机商城结账领域 Store。 */
  public AccountWalletCheckoutStore walletCheckoutStore() { return this.shopCatalogStore.walletStore(); }

  /** 返回消耗品扣减与背包槽位管理领域 Store。 */
  public ConsumableInventoryStore inventoryStore() { return this.inventoryStore; }

  /** 返回礼包保存箱与 VIP 段位会员领域 Store。 */
  public PackageVipStorageStore vipStorageStore() { return this.vipStorageStore; }

  /** 返回底层 {@link Database} 实例。 */
  public Database database() { return this.db; }

  /** 判断当前数据库是否启用单机重平衡模式。 */
  public boolean soloEnabled() { return this.db.solo().enabled(); }

  /** 返回当前商城目录表/视图名（供同包 {@link FeatureLedger} 复用）。 */
  String catalog() { return this.db.solo().enabled() ? SoloCatalogPolicy.VIEW : "cash_product"; }

  /** 在既有事务连接上计算保存箱最小空闲槽位（供同包 {@link FeatureLedger} 复用）。 */
  int nextSlotIndex(Connection connection, long characterId, String storageTab) throws SQLException {
    return PackageVipStorageStore.nextStorageSlotIndex(connection, characterId, storageTab);
  }

  /** 按营业日刷新并返回角色每日免费复活石额度。 */
  public long dailyRevival(long roleId, LocalDateTime stamp) {
    return this.dailyStore.dailyRevival(
        roleId, stamp, DailyGrants.businessDay(stamp), DailyGrants::recordedDay);
  }

  /** 计算客户端展示用有效会员到期时间。 */
  public String displayMembership(FeatureDb.Vip rawVip) { return this.vipStorageStore.displayMembership(rawVip); }

  /** 执行单机模式点券商城原子购买。 */
  public FeatureService.Result soloPurchase(long accountId, long characterId, String productId) {
    return this.shopCatalogStore.soloPurchase(accountId, characterId, productId);
  }

  /** 读取静默屏蔽的 UI 教程通知 ID 列表。 */
  public List<String> suppressedTutorialNotices() { return this.dailyStore.suppressedTutorialNotices(); }

  /** 按主/子分类及推荐标记查询在架商品。 */
  public List<FeatureDb.Product> products(String category, String subCategory, boolean featuredOnly, int limit) {
    return this.shopCatalogStore.products(category, subCategory, featuredOnly, limit);
  }

  /** 按商品字符串 ID 查询单个商品。 */
  public FeatureDb.Product product(String productId) { return this.shopCatalogStore.product(productId); }

  /** 按商品数值 OID 查询单个商品。 */
  public FeatureDb.Product productByOid(long oidProduct) { return this.shopCatalogStore.productByOid(oidProduct); }

  /** 按物品定义 {@code row_id} 查询关联商品。 */
  public FeatureDb.Product productByItemRow(long itemRowId) { return this.shopCatalogStore.productByItemRow(itemRowId); }

  /** 读取商城目录全部商品 ID。 */
  public List<String> productIds() { return this.shopCatalogStore.productIds(); }

  /** 按分类 ID 分页查询在架商品。 */
  public List<FeatureDb.Product> productsByCategoryId(int categoryId, int limit, boolean excludeNew, int offset) {
    return this.shopCatalogStore.productsByCategoryId(categoryId, limit, excludeNew, offset);
  }

  /** 读取所有商城分类 ID。 */
  public List<Integer> allCategoryIds() { return this.shopCatalogStore.allCategoryIds(); }

  /** 统计在架推荐商品总数。 */
  public int countFeatured() { return this.shopCatalogStore.countFeatured(); }

  /** 分页查询在架推荐商品。 */
  public List<FeatureDb.Product> productsFeatured(int limit, int offset) { return this.shopCatalogStore.productsFeatured(limit, offset); }

  /** 分页查询在架新品商品。 */
  public List<FeatureDb.Product> productsNew(int limit, int offset) { return this.shopCatalogStore.productsNew(limit, offset); }

  /** 统计指定分类下的在架商品数。 */
  public int countByCategoryId(int categoryId) { return this.shopCatalogStore.countByCategoryId(categoryId); }

  /** 查询商城分类名称。 */
  public String categoryName(int categoryId) { return this.shopCatalogStore.categoryName(categoryId); }

  /** 查询账号普通点券余额。 */
  public int cashPoint(long accountId) { return this.shopCatalogStore.cashPoint(accountId); }

  /** 查询账号绑定点券余额。 */
  public int boundCashPoint(long accountId) { return this.shopCatalogStore.boundCashPoint(accountId); }

  /** 原子扣减账号普通点券。 */
  public boolean deductCash(long accountId, int amount) { return this.shopCatalogStore.deductCash(accountId, amount); }

  /** 统计角色保存箱未领取条目数量。 */
  public int storageStoredCount(long characterId) { return this.vipStorageStore.storageStoredCount(characterId); }

  /** 查询角色保存箱条目列表。 */
  public List<FeatureDb.StorageRow> storage(long characterId, boolean storedOnly) {
    return this.vipStorageStore.storage(characterId, storedOnly);
  }

  /** 向角色保存箱默认 {@code PURCHASE} 分页添加单件物品。 */
  public long addStorage(long characterId, long itemRowId, String itemId, String productId) {
    return this.vipStorageStore.addStorage(characterId, itemRowId, itemId, productId, "PURCHASE", 1);
  }

  /** 向角色保存箱指定分页添加指定数量物品。 */
  public long addStorage(long characterId, long itemRowId, String itemId, String productId, String storageTab, int stackCount) {
    return this.vipStorageStore.addStorage(characterId, itemRowId, itemId, productId, storageTab, stackCount);
  }

  /** 将保存箱条目标记为已领取。 */
  public boolean markClaimed(long storageId, long characterId) { return this.vipStorageStore.markClaimed(storageId, characterId); }

  /** 查询角色金币余额。 */
  public long gold(long characterId) { return this.shopCatalogStore.gold(characterId); }

  /** 扣减背包消耗品堆叠数量。 */
  public int consumeInventory(long inventoryId, int consumeCount) { return this.inventoryStore.consumeInventory(inventoryId, consumeCount); }

  /** 查询角色普通复活石数量。 */
  public long reviveStone(long characterId) { return this.dailyStore.reviveStone(characterId); }

  /** 按营业日刷新角色每日免费复活石额度。 */
  public long refreshDailyRevive(long characterId, int dailyQuota, String businessDate) {
    return this.dailyStore.refreshDailyRevive(characterId, dailyQuota, businessDate);
  }

  /** 查询角色每日免费复活石余额。 */
  public long reviveDaily(long characterId) { return this.dailyStore.reviveDaily(characterId); }

  /** 查询角色网吧复活石余额。 */
  public long revivePcCafe(long characterId) { return this.dailyStore.revivePcCafe(characterId); }

  /** 消耗一枚复活石（优先扣减每日免费额度）。 */
  public long[] consumeRevive(long characterId) { return this.dailyStore.consumeRevive(characterId); }

  /** 查询账号贵族加速券到期时间。 */
  public String nobleTicket(long accountId) { return this.vipStorageStore.nobleTicket(accountId); }

  /** 读取账号或角色表的每日重置时间戳。 */
  public String dailyTime(String tableName, long recordId) { return this.dailyStore.dailyTime(tableName, recordId); }

  /** 更新账号或角色表的每日重置时间戳。 */
  public void setDailyTime(String tableName, long recordId, String timestamp) { this.dailyStore.setDailyTime(tableName, recordId, timestamp); }

  /** 直接设置角色每日复活石余额与日期。 */
  public void setDailyRevive(long characterId, int dailyQuota, String businessDate) {
    this.dailyStore.setDailyRevive(characterId, dailyQuota, businessDate);
  }

  /** 查询角色所属账号主键。 */
  public long accountIdOf(long characterId) { return this.dailyStore.accountIdOf(characterId); }

  /** 原子交换同一背包分页内的两个槽位。 */
  public FeatureDb.SlotMove swapSlots(long characterId, int tab, int sourceSlot, int targetSlot) {
    return this.inventoryStore.swapSlots(characterId, tab, sourceSlot, targetSlot);
  }

  /** 将保存箱物品提取转入角色背包。 */
  public FeatureDb.ClaimTransfer claimToInventory(long characterId, long storageId, int claimScope) {
    return this.vipStorageStore.claimToInventory(characterId, storageId, claimScope);
  }

  /** 查询物品定义对应的背包分页代码。 */
  public String itemTab(long itemRowId) { return this.inventoryStore.itemTab(itemRowId); }

  /** 查询角色背包全部物品列表。 */
  public List<FeatureDb.InvRow> inventory(long characterId) { return this.inventoryStore.inventory(characterId); }

  /** 统计角色已用背包槽位数。 */
  public int usedSlots(long characterId) { return this.inventoryStore.usedSlots(characterId); }

  /** 查询物品最大堆叠数。 */
  public int maxStack(long itemRowId) { return this.inventoryStore.maxStack(itemRowId); }

  /** 原子向角色背包添加指定数量物品。 */
  public int addInventory(long characterId, long itemRowId, String itemId, int count) {
    return this.inventoryStore.addInventory(characterId, itemRowId, itemId, count, -1);
  }

  /** 原子向角色指定背包分页添加物品。 */
  public int addInventory(long characterId, long itemRowId, String itemId, int count, int requestedTab) {
    return this.inventoryStore.addInventory(characterId, itemRowId, itemId, count, requestedTab);
  }

  /** 写入背包时装实例的首次属性选择。 */
  public void setOptionChoice(long inventoryId, String optionChoice) { this.appearanceStore.setOptionChoice(inventoryId, optionChoice); }

  /** 查询账号 VIP 状态快照。 */
  public FeatureDb.Vip vip(long accountId) { return this.vipStorageStore.vip(accountId); }

  /** 保存账号 VIP 状态快照。 */
  public void saveVip(FeatureDb.Vip vipState) { this.vipStorageStore.saveVip(vipState); }

  /** 查询 VIP 积分对应的等级规则。 */
  public String[] vipRuleFor(long vipPoints) { return this.vipStorageStore.vipRuleFor(vipPoints); }

  /** 判断角色是否已领取指定 VIP 段位奖励。 */
  public boolean rewardGranted(long characterId, int vipStep) { return this.vipStorageStore.rewardGranted(characterId, vipStep); }

  /** 登记角色已领取指定 VIP 段位奖励。 */
  public void markReward(long characterId, int vipStep) { this.vipStorageStore.markReward(characterId, vipStep); }

  /** 记录点券商城购买日志。 */
  public void logPurchase(long accountId, long characterId, String productId, int pricePoint, int cashPointAfter, String result) {
    this.shopCatalogStore.logPurchase(accountId, characterId, productId, pricePoint, cashPointAfter, result);
  }

  /** 保存箱提取入包结果记录。 */
  public static record ClaimTransfer(String code, List<FeatureDb.InventoryChange> changes) {
    public boolean ok() { return "OK".equals(this.code); }
  }

  /** 角色背包单槽位物品快照记录。 */
  public static record InvRow(long id, int slot, int tab, long itemRowId, String itemId, int count, boolean equipped, String optionChoice) {}

  /** 背包堆叠或新增变更明细记录。 */
  public static record InventoryChange(FeatureDb.InvRow item, int added) {}

  /** 点券商城商品完整元数据记录。 */
  public static record Product(
      long id, String productId, long itemRowId, String itemId, String category, String subCategory,
      int price, int onShelf, int limit, int featured, String memo, long oidProduct, String productName,
      int itemCount, int usableClass, int discountPrice, int categoryId, int expireProduct, int kpointLimit,
      int accountMaxQuantity, int purchaseInterval, String salePeriodStart, String salePeriodEnd,
      int isRefundable, int isPresentable, int isCashUsable, int isKPointUsable, int isMileageUsable,
      int isGoldUsable, int isRelationSortDesc, int productType, int productTag, int limitProductCount,
      int soldCount, int orderCategory, String limitWeek, String limitTime, int isBuyableVip) {}

  /** 背包槽位交换前后状态记录。 */
  public static record SlotMove(FeatureDb.InvRow beforeSource, FeatureDb.InvRow beforeTarget, FeatureDb.InvRow source, FeatureDb.InvRow target) {}

  /** 角色现金保存箱单条记录。 */
  public static record StorageRow(long id, long itemRowId, String itemId, String status, String at, String tab, int slotIndex, int stackCount) {}

  /** 账号 VIP 积分与会员有效期状态记录。 */
  public static record Vip(long accountId, long point, int step, String lastDaily, String membershipExpire) {}
}
