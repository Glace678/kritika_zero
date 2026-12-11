package org.jfzr.feature.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;

/**
 * 商城商品目录与分类检索领域存储（Store）。
 * <p>封装商城分类检索、推荐/新品分页查询及商品元数据映射，并将钱包结账操作委派给 {@link AccountWalletCheckoutStore}。
 */
public final class CashShopCatalogStore {
  private static final String PRODUCT_COLUMNS =
      "id, product_id, item_row_id, item_id, category, sub_category, price_point, on_shelf, purchase_limit, "
      + "featured, memo, oid_product, product_name, item_count, usable_class, discount_price, category_id, "
      + "expire_product, kpoint_limit, account_max_quantity, purchase_interval, sale_period_start, sale_period_end, "
      + "is_refundable, is_presentable, is_cash_usable, is_kpoint_usable, is_mileage_usable, is_gold_usable, "
      + "is_relation_sort_desc, product_type, product_tag, limit_product_count, sold_count, order_category, "
      + "limit_week, limit_time, is_buyable_vip";

  private final Database database;
  private final AccountWalletCheckoutStore walletStore;

  /** 构造商城商品目录 Store。 */
  public CashShopCatalogStore(Database database) {
    this.database = Objects.requireNonNull(database, "database");
    this.walletStore = new AccountWalletCheckoutStore(database);
  }

  /** 返回关联的账号钱包与结账 Store。 */
  public AccountWalletCheckoutStore walletStore() {
    return this.walletStore;
  }

  /** 返回当前模式对应的商城商品表或单机策略视图名。 */
  public String catalogTable() {
    return this.walletStore.catalogTable();
  }

  /** 执行单机模式点券商城原子购买。 */
  public FeatureService.Result soloPurchase(long accountId, long characterId, String productId) {
    return this.walletStore.soloPurchase(accountId, characterId, productId);
  }

  /** 按主/子分类及推荐标记检索在架商品列表。 */
  public List<FeatureDb.Product> products(String category, String subCategory, boolean featuredOnly, int limit) {
    StringBuilder sql = new StringBuilder("SELECT ")
        .append(PRODUCT_COLUMNS)
        .append(" FROM ")
        .append(this.catalogTable())
        .append(" WHERE on_shelf=1");
    if (category != null && !category.isEmpty()) {
      sql.append(" AND category=?");
    }
    if (subCategory != null && !subCategory.isEmpty()) {
      sql.append(" AND sub_category=?");
    }
    if (featuredOnly) {
      sql.append(" AND featured=1");
    }
    sql.append(" ORDER BY featured DESC, sub_category, sort LIMIT ?");

    List<FeatureDb.Product> result = new ArrayList<>();
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(sql.toString())) {
      int paramIndex = 1;
      if (category != null && !category.isEmpty()) {
        statement.setString(paramIndex++, category);
      }
      if (subCategory != null && !subCategory.isEmpty()) {
        statement.setString(paramIndex++, subCategory);
      }
      statement.setInt(paramIndex, Math.max(1, limit));
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          result.add(readProduct(rows));
        }
      }
      return result;
    } catch (Exception failure) {
      throw new IllegalStateException("查询商品失败", failure);
    }
  }

  /** 按字符串商品 ID 查询单个商城商品。 */
  public FeatureDb.Product product(String productId) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "SELECT " + PRODUCT_COLUMNS + " FROM " + this.catalogTable() + " WHERE product_id=?")) {
      statement.setString(1, productId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? readProduct(rows) : null;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("查询商品失败: " + productId, failure);
    }
  }

  /** 按原生数值 {@code oid_product} 查询商城商品。 */
  public FeatureDb.Product productByOid(long oidProduct) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "SELECT " + PRODUCT_COLUMNS + " FROM " + this.catalogTable() + " WHERE oid_product=?")) {
      statement.setLong(1, oidProduct);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? readProduct(rows) : null;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("按 oid 查询商品失败: " + oidProduct, failure);
    }
  }

  /** 按关联的 {@code ItemInfo.row_id} 查询商城商品。 */
  public FeatureDb.Product productByItemRow(long itemRowId) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "SELECT " + PRODUCT_COLUMNS + " FROM " + this.catalogTable() + " WHERE item_row_id=? LIMIT 1")) {
      statement.setLong(1, itemRowId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? readProduct(rows) : null;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("按 item_row_id 查询商品失败: " + itemRowId, failure);
    }
  }

  /** 读取商城目录中全部商品 ID 列表。 */
  public List<String> productIds() {
    List<String> ids = new ArrayList<>();
    try (Connection connection = this.database.open();
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("SELECT product_id FROM " + this.catalogTable())) {
      while (rows.next()) {
        ids.add(rows.getString(1));
      }
      return ids;
    } catch (Exception failure) {
      throw new IllegalStateException("读取商品 Id 失败", failure);
    }
  }

  /** 按数值分类 ID 分页查询在架商品。 */
  public List<FeatureDb.Product> productsByCategoryId(int categoryId, int limit, boolean excludeNew, int offset) {
    StringBuilder sql = new StringBuilder("SELECT ")
        .append(PRODUCT_COLUMNS)
        .append(" FROM ")
        .append(this.catalogTable())
        .append(" WHERE on_shelf=1");
    if (categoryId > 0) {
      sql.append(" AND category_id=?");
    }
    if (excludeNew) {
      sql.append(" AND (is_new IS NULL OR is_new = 0)");
    }
    sql.append(" ORDER BY featured DESC, sub_category, sort LIMIT ? OFFSET ?");

    List<FeatureDb.Product> result = new ArrayList<>();
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(sql.toString())) {
      int paramIndex = 1;
      if (categoryId > 0) {
        statement.setInt(paramIndex++, categoryId);
      }
      statement.setInt(paramIndex++, Math.max(1, limit));
      statement.setInt(paramIndex, Math.max(0, offset));
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          result.add(readProduct(rows));
        }
      }
      return result;
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot query cash_product by category", failure);
    }
  }

  /** 读取所有商城分类数值 ID。 */
  public List<Integer> allCategoryIds() {
    List<Integer> categoryIds = new ArrayList<>();
    try (Connection connection = this.database.open();
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("SELECT id FROM cash_shop_category ORDER BY id")) {
      while (rows.next()) {
        categoryIds.add(rows.getInt(1));
      }
      return categoryIds;
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot read cash_shop_category ids", failure);
    }
  }

  /** 统计在架推荐（{@code featured=1}）商品总数。 */
  public int countFeatured() {
    try (Connection connection = this.database.open();
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(
            "SELECT count(*) FROM " + this.catalogTable() + " WHERE on_shelf=1 AND featured=1")) {
      return rows.next() ? rows.getInt(1) : 0;
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot count featured", failure);
    }
  }

  /** 分页查询在架推荐商品。 */
  public List<FeatureDb.Product> productsFeatured(int limit, int offset) {
    List<FeatureDb.Product> result = new ArrayList<>();
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "SELECT " + PRODUCT_COLUMNS + " FROM " + this.catalogTable()
            + " WHERE on_shelf=1 AND featured=1 ORDER BY sort LIMIT ? OFFSET ?")) {
      statement.setInt(1, Math.max(1, limit));
      statement.setInt(2, Math.max(0, offset));
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          result.add(readProduct(rows));
        }
      }
      return result;
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot query featured products", failure);
    }
  }

  /** 分页查询在架新品（{@code is_new=1}）商品。 */
  public List<FeatureDb.Product> productsNew(int limit, int offset) {
    List<FeatureDb.Product> result = new ArrayList<>();
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "SELECT " + PRODUCT_COLUMNS + " FROM " + this.catalogTable()
            + " WHERE on_shelf=1 AND is_new = 1 ORDER BY id DESC LIMIT ? OFFSET ?")) {
      statement.setInt(1, Math.max(1, limit));
      statement.setInt(2, Math.max(0, offset));
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          result.add(readProduct(rows));
        }
      }
      return result;
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot query cash_product by tag", failure);
    }
  }

  /** 统计指定分类下的在架商品总数。 */
  public int countByCategoryId(int categoryId) {
    String sql = "SELECT count(*) FROM " + this.catalogTable() + " WHERE on_shelf=1"
        + (categoryId > 0 ? " AND category_id=?" : "");
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      if (categoryId > 0) {
        statement.setInt(1, categoryId);
      }
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot count cash_product by category", failure);
    }
  }

  /** 查询商城分类名称。 */
  public String categoryName(int categoryId) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement("SELECT name FROM cash_shop_category WHERE id=?")) {
      statement.setInt(1, categoryId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot read cash_shop_category", failure);
    }
  }

  /** 查询账号普通点券余额。 */
  public int cashPoint(long accountId) { return this.walletStore.cashPoint(accountId); }

  /** 查询账号绑定点券余额。 */
  public int boundCashPoint(long accountId) { return this.walletStore.boundCashPoint(accountId); }

  /** 原子扣减账号普通点券。 */
  public boolean deductCash(long accountId, int amount) { return this.walletStore.deductCash(accountId, amount); }

  /** 查询角色持有金币数量。 */
  public long gold(long characterId) { return this.walletStore.gold(characterId); }

  /** 写入商城点券购买审计日志。 */
  public void logPurchase(long accountId, long characterId, String productId, int pricePoint, int cashPointAfter, String result) {
    this.walletStore.logPurchase(accountId, characterId, productId, pricePoint, cashPointAfter, result);
  }

  private static FeatureDb.Product readProduct(ResultSet row) throws Exception {
    return new FeatureDb.Product(
        row.getLong("id"), row.getString("product_id"), row.getLong("item_row_id"), row.getString("item_id"),
        row.getString("category"), row.getString("sub_category"), row.getInt("price_point"), row.getInt("on_shelf"),
        row.getInt("purchase_limit"), row.getInt("featured"), row.getString("memo"), row.getLong("oid_product"),
        row.getString("product_name"), row.getInt("item_count"), row.getInt("usable_class"), row.getInt("discount_price"),
        row.getInt("category_id"), row.getInt("expire_product"), row.getInt("kpoint_limit"), row.getInt("account_max_quantity"),
        row.getInt("purchase_interval"), row.getString("sale_period_start"), row.getString("sale_period_end"),
        row.getInt("is_refundable"), row.getInt("is_presentable"), row.getInt("is_cash_usable"), row.getInt("is_kpoint_usable"),
        row.getInt("is_mileage_usable"), row.getInt("is_gold_usable"), row.getInt("is_relation_sort_desc"),
        row.getInt("product_type"), row.getInt("product_tag"), row.getInt("limit_product_count"), row.getInt("sold_count"),
        row.getInt("order_category"), row.getString("limit_week"), row.getString("limit_time"), row.getInt("is_buyable_vip"));
  }
}
