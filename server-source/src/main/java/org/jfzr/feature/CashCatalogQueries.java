// 【模块职责】读取原版货架、分类和同一组商品展示字段。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.io.ByteArrayOutputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.CashProductCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;

final class CashCatalogQueries {
  static final int CASH_PRODUCT_TYPE16 = 39297;

  record IntrusionCandidate(long oidProduct, String productId, int pricePoint) {}

  static List<IntrusionCandidate> listIntrusionCandidates(Connection connection, int limit)
      throws SQLException {
    return listIntrusionCandidates(connection, 0L, 0, limit);
  }

  static List<IntrusionCandidate> listIntrusionCandidates(
      Connection connection, long accountId, int roleClass, int limit) throws SQLException {
    int safeLimit = Math.max(1, limit);
    if (!TradeModels.tableExists(connection, "cash_product")) {
      return List.of();
    }
    Set<String> cols = loadTableColumns(connection, "cash_product");
    String sql =
        buildDynamicProductSelect(cols)
            + " WHERE on_shelf = 1 AND price_point > 0"
            + " ORDER BY COALESCE(oid_product, 0), product_id";
    LocalDateTime now = DailyGrants.now();
    var candidates = new ArrayList<IntrusionCandidate>();
    try (PreparedStatement statement = connection.prepareStatement(sql);
        ResultSet rows = statement.executeQuery()) {
      while (rows.next() && candidates.size() < safeLimit) {
        FeatureDb.Product product = readDynamicProduct(rows);
        if (CashShopCatalogPolicy.isCatalogProductVisible(
            connection, product, accountId, roleClass, now)) {
          int effectivePrice =
              CashShopCatalogPolicy.effectivePrice(product.price(), product.discountPrice());
          candidates.add(
              new IntrusionCandidate(product.oidProduct(), product.productId(), effectivePrice));
        }
      }
    }
    return candidates;
  }
  static final String PRODUCT_SELECT = "SELECT id, product_id, item_row_id, item_id, category, sub_category, price_point,"
      + " on_shelf, purchase_limit, featured, memo, oid_product, product_name,"
      + " item_count, usable_class, discount_price, category_id, expire_product,"
      + " kpoint_limit, account_max_quantity, purchase_interval, sale_period_start,"
      + " sale_period_end, is_refundable, is_presentable, is_cash_usable,"
      + " is_kpoint_usable, is_mileage_usable, is_gold_usable, is_relation_sort_desc,"
      + " product_type, product_tag, limit_product_count, sold_count, order_category,"
      + " limit_week, limit_time, is_buyable_vip FROM ";

  static List<FeatureDb.Product> products(
      FeatureDb owner, String category, String subcategory, boolean enabled, int limit) {
    return products(owner, category, subcategory, enabled, limit, 0L, 0);
  }

  static List<FeatureDb.Product> products(
      FeatureDb owner,
      String category,
      String subcategory,
      boolean enabled,
      int limit,
      long accountId,
      int roleClass) {
    StringBuilder textBuilder =
        new StringBuilder(
            CashCatalogQueries.PRODUCT_SELECT
                + owner.catalog()
                + " WHERE on_shelf=1");
    if (category != null && !category.isEmpty()) {
      textBuilder.append(" AND category=?");
    }

    if (subcategory != null && !subcategory.isEmpty()) {
      textBuilder.append(" AND sub_category=?");
    }

    if (enabled) {
      textBuilder.append(" AND featured=1");
    }

    textBuilder.append(" ORDER BY featured DESC, sub_category, sort");

    try (Connection connection = owner.db.open();
        PreparedStatement statement = connection.prepareStatement(textBuilder.toString())) {
      int number = 1;
      if (category != null && !category.isEmpty()) {
        statement.setString(number++, category);
      }

      if (subcategory != null && !subcategory.isEmpty()) {
        statement.setString(number++, subcategory);
      }

      return readVisibleProducts(connection, statement, 0, limit, accountId, roleClass);
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u67e5\u8be2\u5546\u54c1\u5931\u8d25", currentFailure);
    }
  }

  static FeatureDb.Product product(FeatureDb owner, String productKey) {
    try (Connection connection = owner.db.open();
        PreparedStatement statement =
            connection.prepareStatement(
                CashCatalogQueries.PRODUCT_SELECT
                    + owner.catalog()
                    + " WHERE product_id=?")) {
      statement.setString(1, productKey);

      return readFirstProduct(statement);
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u67e5\u8be2\u5546\u54c1\u5931\u8d25: " + productKey, currentFailure);
    }
  }

  static FeatureDb.Product productByOid(FeatureDb owner, long productByOidId) {
    try (Connection connection = owner.db.open();
        PreparedStatement statement =
            connection.prepareStatement(
                CashCatalogQueries.PRODUCT_SELECT
                    + owner.catalog()
                    + " WHERE oid_product=?")) {
      statement.setLong(1, productByOidId);

      return readFirstProduct(statement);
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u6309 oid \u67e5\u8be2\u5546\u54c1\u5931\u8d25: " + productByOidId, currentFailure);
    }
  }

  static FeatureDb.Product productByItemRow(FeatureDb owner, long productByItemRowId) {
    try (Connection connection = owner.db.open();
        PreparedStatement statement =
            connection.prepareStatement(
                CashCatalogQueries.PRODUCT_SELECT
                    + owner.catalog()
                    + " WHERE item_row_id=? LIMIT 1")) {
      statement.setLong(1, productByItemRowId);

      return readFirstProduct(statement);
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u6309 item_row_id \u67e5\u8be2\u5546\u54c1\u5931\u8d25: " + productByItemRowId,
          currentFailure);
    }
  }

  static List<String> productIds(FeatureDb owner) {
    var entries = new ArrayList<String>();

    try (Connection connection = owner.db.open();
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("SELECT product_id FROM " + owner.catalog())) {
      while (rows.next()) {
        entries.add(rows.getString(1));
      }
      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u8bfb\u53d6\u5546\u54c1 Id \u5931\u8d25", currentFailure);
    }
  }

  private static FeatureDb.Product readFirstProduct(PreparedStatement statement) throws Exception {
    try (ResultSet rows = statement.executeQuery()) {
      return rows.next() ? readProduct(rows) : null;
    }
  }

  private static List<FeatureDb.Product> readVisibleProducts(
      Connection connection,
      PreparedStatement statement,
      int offset,
      int limit,
      long accountId,
      int roleClass)
      throws Exception {
    int safeOffset = Math.max(0, offset);
    int safeLimit = Math.max(1, limit);
    LocalDateTime now = DailyGrants.now();
    var matches = new ArrayList<FeatureDb.Product>();
    int skipped = 0;
    try (ResultSet rows = statement.executeQuery()) {
      while (rows.next() && matches.size() < safeLimit) {
        FeatureDb.Product product = readProduct(rows);
        if (!CashShopCatalogPolicy.isCatalogProductVisible(
            connection, product, accountId, roleClass, now)) {
          continue;
        }
        if (skipped < safeOffset) {
          skipped++;
          continue;
        }
        matches.add(product);
      }
    }
    return matches;
  }

  private static int countVisibleProducts(
      Connection connection, PreparedStatement statement, long accountId, int roleClass)
      throws Exception {
    LocalDateTime now = DailyGrants.now();
    int visibleCount = 0;
    try (ResultSet rows = statement.executeQuery()) {
      while (rows.next()) {
        FeatureDb.Product product = readProduct(rows);
        if (CashShopCatalogPolicy.isCatalogProductVisible(
            connection, product, accountId, roleClass, now)) {
          visibleCount++;
        }
      }
    }
    return visibleCount;
  }

  static FeatureDb.Product readProduct(ResultSet rows) throws Exception {
    return new FeatureDb.Product(
        rows.getLong("id"),
        rows.getString("product_id"),
        rows.getLong("item_row_id"),
        rows.getString("item_id"),
        rows.getString("category"),
        rows.getString("sub_category"),
        rows.getInt("price_point"),
        rows.getInt("on_shelf"),
        rows.getInt("purchase_limit"),
        rows.getInt("featured"),
        rows.getString("memo"),
        rows.getLong("oid_product"),
        rows.getString("product_name"),
        rows.getInt("item_count"),
        rows.getInt("usable_class"),
        rows.getInt("discount_price"),
        rows.getInt("category_id"),
        rows.getInt("expire_product"),
        rows.getInt("kpoint_limit"),
        rows.getInt("account_max_quantity"),
        rows.getInt("purchase_interval"),
        rows.getString("sale_period_start"),
        rows.getString("sale_period_end"),
        rows.getInt("is_refundable"),
        rows.getInt("is_presentable"),
        rows.getInt("is_cash_usable"),
        rows.getInt("is_kpoint_usable"),
        rows.getInt("is_mileage_usable"),
        rows.getInt("is_gold_usable"),
        rows.getInt("is_relation_sort_desc"),
        rows.getInt("product_type"),
        rows.getInt("product_tag"),
        rows.getInt("limit_product_count"),
        rows.getInt("sold_count"),
        rows.getInt("order_category"),
        rows.getString("limit_week"),
        rows.getString("limit_time"),
        rows.getInt("is_buyable_vip"));
  }

  static List<FeatureDb.Product> productsByCategoryId(
      FeatureDb owner, int categoryId, int limit, boolean excludeNew, int offset) {
    return productsByCategoryId(owner, categoryId, limit, excludeNew, offset, 0L, 0);
  }

  static List<FeatureDb.Product> productsByCategoryId(
      FeatureDb owner,
      int categoryId,
      int limit,
      boolean excludeNew,
      int offset,
      long accountId,
      int roleClass) {
    StringBuilder textBuilder =
        new StringBuilder(
            CashCatalogQueries.PRODUCT_SELECT
                + owner.catalog()
                + " WHERE on_shelf=1");
    if (categoryId > 0) {
      textBuilder.append(" AND category_id=?");
    }

    if (excludeNew) {
      textBuilder.append(" AND (is_new IS NULL OR is_new = 0)");
    }

    textBuilder.append(" ORDER BY featured DESC, sub_category, sort");

    try (Connection connection = owner.db.open();
        PreparedStatement statement = connection.prepareStatement(textBuilder.toString())) {
      int number = 1;
      if (categoryId > 0) {
        statement.setInt(number++, categoryId);
      }

      return readVisibleProducts(connection, statement, offset, limit, accountId, roleClass);
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot query cash_product by category", currentFailure);
    }
  }

  static List<Integer> allCategoryIds(FeatureDb owner) {
    var entries = new ArrayList<Integer>();

    try (Connection connection = owner.db.open();
        Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery("SELECT id FROM cash_shop_category ORDER BY id")) {
      while (rows.next()) {
        entries.add(rows.getInt(1));
      }
      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot read cash_shop_category ids", currentFailure);
    }
  }

  static int countFeatured(FeatureDb owner) {
    return countFeatured(owner, 0L, 0);
  }

  static int countFeatured(FeatureDb owner, long accountId, int roleClass) {
    String sql =
        CashCatalogQueries.PRODUCT_SELECT + owner.catalog() + " WHERE on_shelf=1 AND featured=1";
    try (Connection connection = owner.db.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      return countVisibleProducts(connection, statement, accountId, roleClass);
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot count featured", currentFailure);
    }
  }

  static List<FeatureDb.Product> productsFeatured(FeatureDb owner, int limit, int offset) {
    return productsFeatured(owner, limit, offset, 0L, 0);
  }

  static List<FeatureDb.Product> productsFeatured(
      FeatureDb owner, int limit, int offset, long accountId, int roleClass) {
    try (Connection connection = owner.db.open();
        PreparedStatement statement =
            connection.prepareStatement(
                CashCatalogQueries.PRODUCT_SELECT
                    + owner.catalog()
                    + " WHERE on_shelf=1 AND featured=1 ORDER BY sort")) {
      return readVisibleProducts(connection, statement, offset, limit, accountId, roleClass);
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot query featured products", currentFailure);
    }
  }

  static List<FeatureDb.Product> productsNew(FeatureDb owner, int limit, int offset) {
    return productsNew(owner, limit, offset, 0L, 0);
  }

  static List<FeatureDb.Product> productsNew(
      FeatureDb owner, int limit, int offset, long accountId, int roleClass) {
    String sql =
        CashCatalogQueries.PRODUCT_SELECT
            + owner.catalog()
            + " WHERE on_shelf=1 AND is_new = 1 ORDER BY id DESC";

    try (Connection connection = owner.db.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      return readVisibleProducts(connection, statement, offset, limit, accountId, roleClass);
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot query cash_product by tag", currentFailure);
    }
  }

  static int countByCategoryId(FeatureDb owner, int categoryId) {
    return countByCategoryId(owner, categoryId, false, 0L, 0);
  }

  static int countByCategoryId(FeatureDb owner, int categoryId, boolean excludeNew) {
    return countByCategoryId(owner, categoryId, excludeNew, 0L, 0);
  }

  static int countByCategoryId(
      FeatureDb owner, int categoryId, boolean excludeNew, long accountId, int roleClass) {
    StringBuilder textBuilder =
        new StringBuilder(
            CashCatalogQueries.PRODUCT_SELECT
                + owner.catalog()
                + " WHERE on_shelf=1");
    if (categoryId > 0) {
      textBuilder.append(" AND category_id=?");
    }
    if (excludeNew) {
      textBuilder.append(" AND (is_new IS NULL OR is_new = 0)");
    }

    try (Connection connection = owner.db.open();
        PreparedStatement statement = connection.prepareStatement(textBuilder.toString())) {
      if (categoryId > 0) {
        statement.setInt(1, categoryId);
      }

      return countVisibleProducts(connection, statement, accountId, roleClass);
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot count cash_product by category", currentFailure);
    }
  }

  static String categoryName(FeatureDb owner, int categoryNameIndex) {
    try (Connection connection = owner.db.open();
        PreparedStatement findCashShopCategory =
            connection.prepareStatement("SELECT name FROM cash_shop_category WHERE id=?")) {
      findCashShopCategory.setInt(1, categoryNameIndex);

      try (ResultSet rows = findCashShopCategory.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot read cash_shop_category", currentFailure);
    }
  }

  record CatalogProductRow(
      String sourceTable,
      long oidProduct,
      String productId,
      String category,
      long effectivePrice,
      boolean onShelf,
      boolean cashUsable,
      boolean goldUsable,
      int usableClass,
      int minLevel,
      int maxLevel,
      int isBuyableVip,
      String salePeriodStart,
      String salePeriodEnd,
      long salePeriodMicros,
      String limitWeek,
      String limitTime,
      int purchaseLimit,
      int accountMaxQuantity,
      int purchaseInterval,
      int limitProductCount,
      int soldCount,
      boolean hasSoldCount,
      boolean hasLimitProductCount) {
    String logProductKey() {
      if ("direct_purchase_product".equals(sourceTable)
          && (productId == null || productId.isBlank() || "#direct#".equals(productId))) {
        return P12EntitlementCatalogGuard.isOfficialPeriodPackage(oidProduct)
            ? "period_package:" + oidProduct
            : "direct_" + oidProduct;
      }
      return productId == null ? "" : productId;
    }
  }

  static Set<String> loadTableColumns(Connection connection, String tableName) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (PreparedStatement stmt = connection.prepareStatement("PRAGMA table_info(" + tableName + ")");
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        cols.add(rows.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }

  static String buildCashProductByOidSql(Set<String> cols) {
    return "SELECT "
        + colOrDefault(cols, "product_id", "''") + ", "
        + colOrDefault(cols, "category", "''") + ", "
        + colOrDefault(cols, "price_point", "0") + ", "
        + colOrDefault(cols, "discount_price", "0") + ", "
        + colOrDefault(cols, "on_shelf", "0") + ", "
        + colOrDefault(cols, "is_cash_usable", "0") + ", "
        + colOrDefault(cols, "is_gold_usable", "0") + ", "
        + colOrDefault(cols, "usable_class", "0") + ", "
        + colOrDefault(cols, "min_level", "0") + ", "
        + colOrDefault(cols, "max_level", "0") + ", "
        + colOrDefault(cols, "is_buyable_vip", "0") + ", "
        + colOrDefault(cols, "sale_period_start", "''") + ", "
        + colOrDefault(cols, "sale_period_end", "''") + ", "
        + colOrDefault(cols, "limit_week", "''") + ", "
        + colOrDefault(cols, "limit_time", "''") + ", "
        + colOrDefault(cols, "purchase_limit", "0") + ", "
        + colOrDefault(cols, "account_max_quantity", "0") + ", "
        + colOrDefault(cols, "purchase_interval", "0") + ", "
        + colOrDefault(cols, "limit_product_count", "0") + ", "
        + colOrDefault(cols, "sold_count", "0")
        + " FROM cash_product WHERE oid_product = ? LIMIT 1";
  }

  static CatalogProductRow queryCashProductByOid(
      PreparedStatement stmt, Set<String> cols, long oidProduct) throws SQLException {
    stmt.setLong(1, oidProduct);
    try (ResultSet rows = stmt.executeQuery()) {
      if (!rows.next()) {
        return null;
      }
      long basePrice = rows.getLong(3);
      long discount = rows.getLong(4);
      long effective = CashShopCatalogPolicy.resolveEffectivePrice(basePrice, discount);
      return new CatalogProductRow(
          "cash_product",
          oidProduct,
          rows.getString(1),
          rows.getString(2),
          effective,
          rows.getInt(5) == 1,
          rows.getInt(6) == 1,
          rows.getInt(7) == 1,
          rows.getInt(8),
          rows.getInt(9),
          rows.getInt(10),
          rows.getInt(11),
          rows.getString(12),
          rows.getString(13),
          0L,
          rows.getString(14),
          rows.getString(15),
          rows.getInt(16),
          rows.getInt(17),
          rows.getInt(18),
          rows.getInt(19),
          rows.getInt(20),
          cols.contains("sold_count"),
          cols.contains("limit_product_count"));
    }
  }

  static String buildDirectPurchaseByOidSql(Set<String> cols) {
    return "SELECT "
        + colOrDefault(cols, "product_id", "''") + ", "
        + colOrDefault(cols, "price", "0") + ", "
        + colOrDefault(cols, "discount_price", "0") + ", "
        + colOrDefault(cols, "enabled", "1") + ", "
        + colOrDefault(cols, "is_cash_usable", "0") + ", "
        + colOrDefault(cols, "is_gold_usable", "0") + ", "
        + colOrDefault(cols, "usable_class", "0") + ", "
        + colOrDefault(cols, "min_level", "0") + ", "
        + colOrDefault(cols, "max_level", "0") + ", "
        + colOrDefault(cols, "is_buyable_vip", "0") + ", "
        + colOrDefault(cols, "sale_period_start", "''") + ", "
        + colOrDefault(cols, "sale_period_end", "''") + ", "
        + colOrDefault(cols, "sale_period_micros", "0") + ", "
        + colOrDefault(cols, "limit_week", "''") + ", "
        + colOrDefault(cols, "limit_time", "''") + ", "
        + colOrDefault(cols, "purchase_limit", "0") + ", "
        + colOrDefault(cols, "account_max_quantity", "0") + ", "
        + colOrDefault(cols, "purchase_interval", "0") + ", "
        + colOrDefault(cols, "limit_product_count", "0") + ", "
        + colOrDefault(cols, "sold_count", "0")
        + " FROM direct_purchase_product WHERE oid_product = ? LIMIT 1";
  }

  static CatalogProductRow queryDirectPurchaseByOid(
      PreparedStatement stmt, Set<String> cols, long oidProduct) throws SQLException {
    stmt.setLong(1, oidProduct);
    try (ResultSet rows = stmt.executeQuery()) {
      if (!rows.next()) {
        return null;
      }
      long basePrice = rows.getLong(2);
      long discount = rows.getLong(3);
      long effective = CashShopCatalogPolicy.resolveEffectivePrice(basePrice, discount);
      return new CatalogProductRow(
          "direct_purchase_product",
          oidProduct,
          rows.getString(1),
          "DIRECT_PURCHASE",
          effective,
          rows.getInt(4) == 1,
          rows.getInt(5) == 1,
          rows.getInt(6) == 1,
          rows.getInt(7),
          rows.getInt(8),
          rows.getInt(9),
          rows.getInt(10),
          rows.getString(11),
          rows.getString(12),
          rows.getLong(13),
          rows.getString(14),
          rows.getString(15),
          rows.getInt(16),
          rows.getInt(17),
          rows.getInt(18),
          rows.getInt(19),
          rows.getInt(20),
          cols.contains("sold_count"),
          cols.contains("limit_product_count"));
    }
  }

  private static String colOrDefault(Set<String> cols, String name, String fallback) {
    return cols.contains(name) ? "COALESCE(" + name + ", " + fallback + ")" : fallback;
  }

  static long[] resolveViewerIdentity(Connection connection, int characterId) throws SQLException {
    if (characterId <= 0 || !TradeModels.tableExists(connection, "game_character")) {
      return new long[] {0L, 0L};
    }
    Set<String> cols = loadTableColumns(connection, "game_character");
    String classExpr = cols.contains("class_id") ? "COALESCE(class_id, 0)" : "0";
    String sql =
        "SELECT account_id, " + classExpr + " FROM game_character WHERE id = ? AND delete_at IS NULL";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? new long[] {rows.getLong(1), rows.getInt(2)} : new long[] {0L, 0L};
      }
    }
  }

  static List<FeatureDb.Product> queryHotProducts(
      Connection connection,
      long accountId,
      int roleClass,
      int categoryId,
      int limit,
      boolean realtime)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "cash_product")) {
      return List.of();
    }
    Set<String> cols = loadTableColumns(connection, "cash_product");
    List<FeatureDb.Product> candidates = loadVisibleProducts(connection, cols, accountId, roleClass, categoryId);
    Map<String, long[]> salesStats = loadPurchaseLogSales(connection);
    candidates.sort(buildHotComparator(salesStats, realtime));
    int cap = Math.max(1, limit);
    return candidates.size() > cap ? List.copyOf(candidates.subList(0, cap)) : List.copyOf(candidates);
  }

  static FeatureDb.Product queryProductDetail(
      Connection connection, long accountId, int roleClass, long oidProduct) throws SQLException {
    if (oidProduct <= 0L || !TradeModels.tableExists(connection, "cash_product")) {
      return null;
    }
    Set<String> cols = loadTableColumns(connection, "cash_product");
    if (!cols.contains("oid_product")) {
      return null;
    }
    String sql = buildDynamicProductSelect(cols) + " WHERE oid_product = ? LIMIT 1";
    LocalDateTime now = DailyGrants.now();
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        FeatureDb.Product product = readDynamicProduct(rows);
        return CashShopCatalogPolicy.isCatalogProductVisible(
                connection, product, accountId, roleClass, now)
            ? product
            : null;
      }
    }
  }

  private record HeldCouponTargets(boolean wildcard, Set<Long> oids) {}

  private static HeldCouponTargets loadHeldCouponTargets(Connection connection, int characterId)
      throws SQLException {
    Set<Long> allowedOids = new HashSet<>();
    boolean wildcard = false;
    String couponSql =
        "SELECT target_oid_product FROM p12_cashshop_coupon"
            + " WHERE character_id = ? AND status = 'AVAILABLE'"
            + " AND (expires_at <= 0 OR expires_at > ?)";
    try (PreparedStatement stmt = connection.prepareStatement(couponSql)) {
      stmt.setInt(1, characterId);
      stmt.setLong(2, System.currentTimeMillis());
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          long targetOid = rows.getLong(1);
          if (targetOid <= 0L) {
            wildcard = true;
          } else {
            allowedOids.add(targetOid);
          }
        }
      }
    }
    return new HeldCouponTargets(wildcard, allowedOids);
  }

  static List<FeatureDb.Product> queryDiscountCouponProducts(
      Connection connection, long accountId, int roleClass, int characterId) throws SQLException {
    if (characterId <= 0
        || !TradeModels.tableExists(connection, "cash_product")
        || !TradeModels.tableExists(connection, "p12_cashshop_coupon")) {
      return List.of();
    }
    HeldCouponTargets targets = loadHeldCouponTargets(connection, characterId);
    if (!targets.wildcard() && targets.oids().isEmpty()) {
      return List.of();
    }
    Set<String> cols = loadTableColumns(connection, "cash_product");
    List<FeatureDb.Product> visible = loadVisibleProducts(connection, cols, accountId, roleClass, 0);
    if (targets.wildcard()) {
      return List.copyOf(visible);
    }
    List<FeatureDb.Product> filtered = new ArrayList<>();
    for (FeatureDb.Product product : visible) {
      if (targets.oids().contains(product.oidProduct())) {
        filtered.add(product);
      }
    }
    return List.copyOf(filtered);
  }

  static ContainerPayload encodeProducts(List<FeatureDb.Product> products) {
    if (products == null || products.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), CASH_PRODUCT_TYPE16);
    }
    List<byte[]> items = new ArrayList<>(products.size());
    for (FeatureDb.Product product : products) {
      ByteArrayOutputStream out = new ByteArrayOutputStream(160);
      CashProductCodec.writeElement(out, toWireElement(product));
      byte[] raw = out.toByteArray();
      items.add(Arrays.copyOfRange(raw, 2, raw.length));
    }
    return ContainerPayload.arrayOf(items, CASH_PRODUCT_TYPE16);
  }

  private static List<FeatureDb.Product> loadVisibleProducts(
      Connection connection,
      Set<String> cols,
      long accountId,
      int roleClass,
      int categoryId)
      throws SQLException {
    StringBuilder sql = new StringBuilder(buildDynamicProductSelect(cols)).append(" WHERE on_shelf = 1");
    boolean filterCat = categoryId > 0 && cols.contains("category_id");
    if (filterCat) {
      sql.append(" AND category_id = ?");
    }
    LocalDateTime now = DailyGrants.now();
    List<FeatureDb.Product> visible = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(sql.toString())) {
      if (filterCat) {
        stmt.setInt(1, categoryId);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          FeatureDb.Product product = readDynamicProduct(rows);
          if (CashShopCatalogPolicy.isCatalogProductVisible(
              connection, product, accountId, roleClass, now)) {
            visible.add(product);
          }
        }
      }
    }
    return visible;
  }

  private static Map<String, long[]> loadPurchaseLogSales(Connection connection) throws SQLException {
    Map<String, long[]> stats = new HashMap<>();
    if (!TradeModels.tableExists(connection, "cash_purchase_log")) {
      return stats;
    }
    String sql =
        "SELECT product_id, COUNT(*), MAX(id) FROM cash_purchase_log"
            + " WHERE result = 'OK' GROUP BY product_id";
    try (PreparedStatement stmt = connection.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        stats.put(rows.getString(1), new long[] {rows.getLong(2), rows.getLong(3)});
      }
    }
    return stats;
  }

  private static Comparator<FeatureDb.Product> buildHotComparator(
      Map<String, long[]> salesStats, boolean realtime) {
    return (a, b) -> {
      long[] sa = salesStats.getOrDefault(a.productId(), new long[] {0L, 0L});
      long[] sb = salesStats.getOrDefault(b.productId(), new long[] {0L, 0L});
      int cmp = realtime ? Long.compare(sb[1], sa[1]) : Long.compare(sb[0], sa[0]);
      if (cmp != 0) {
        return cmp;
      }
      cmp = Long.compare(sb[0], sa[0]);
      if (cmp != 0) {
        return cmp;
      }
      cmp = Integer.compare(b.soldCount(), a.soldCount());
      if (cmp != 0) {
        return cmp;
      }
      cmp = Integer.compare(b.featured(), a.featured());
      if (cmp != 0) {
        return cmp;
      }
      return Long.compare(a.oidProduct(), b.oidProduct());
    };
  }

  private static String buildDynamicProductSelect(Set<String> cols) {
    return "SELECT "
        + colOr(cols, "id", "0") + " AS id, "
        + colOr(cols, "product_id", "''") + " AS product_id, "
        + colOr(cols, "item_row_id", "0") + " AS item_row_id, "
        + colOr(cols, "item_id", "''") + " AS item_id, "
        + colOr(cols, "category", "''") + " AS category, "
        + colOr(cols, "sub_category", "''") + " AS sub_category, "
        + colOr(cols, "price_point", "0") + " AS price_point, "
        + colOr(cols, "on_shelf", "0") + " AS on_shelf, "
        + colOr(cols, "purchase_limit", "0") + " AS purchase_limit, "
        + colOr(cols, "featured", "0") + " AS featured, "
        + colOr(cols, "memo", "''") + " AS memo, "
        + colOr(cols, "oid_product", "0") + " AS oid_product, "
        + colOr(cols, "product_name", "''") + " AS product_name, "
        + colOr(cols, "item_count", "1") + " AS item_count, "
        + colOr(cols, "usable_class", "0") + " AS usable_class, "
        + colOr(cols, "discount_price", "0") + " AS discount_price, "
        + colOr(cols, "category_id", "0") + " AS category_id, "
        + colOr(cols, "expire_product", "0") + " AS expire_product, "
        + colOr(cols, "kpoint_limit", "0") + " AS kpoint_limit, "
        + colOr(cols, "account_max_quantity", "0") + " AS account_max_quantity, "
        + colOr(cols, "purchase_interval", "0") + " AS purchase_interval, "
        + colOr(cols, "sale_period_start", "''") + " AS sale_period_start, "
        + colOr(cols, "sale_period_end", "''") + " AS sale_period_end, "
        + colOr(cols, "is_refundable", "0") + " AS is_refundable, "
        + colOr(cols, "is_presentable", "0") + " AS is_presentable, "
        + colOr(cols, "is_cash_usable", "0") + " AS is_cash_usable, "
        + colOr(cols, "is_kpoint_usable", "0") + " AS is_kpoint_usable, "
        + colOr(cols, "is_mileage_usable", "0") + " AS is_mileage_usable, "
        + colOr(cols, "is_gold_usable", "0") + " AS is_gold_usable, "
        + colOr(cols, "is_relation_sort_desc", "0") + " AS is_relation_sort_desc, "
        + colOr(cols, "product_type", "1") + " AS product_type, "
        + colOr(cols, "product_tag", "0") + " AS product_tag, "
        + colOr(cols, "limit_product_count", "0") + " AS limit_product_count, "
        + colOr(cols, "sold_count", "0") + " AS sold_count, "
        + colOr(cols, "order_category", "0") + " AS order_category, "
        + colOr(cols, "limit_week", "''") + " AS limit_week, "
        + colOr(cols, "limit_time", "''") + " AS limit_time, "
        + colOr(cols, "is_buyable_vip", "0") + " AS is_buyable_vip"
        + " FROM cash_product";
  }

  private static String colOr(Set<String> cols, String name, String fallback) {
    return cols.contains(name) ? "COALESCE(" + name + ", " + fallback + ")" : fallback;
  }

  private static FeatureDb.Product readDynamicProduct(ResultSet rows) throws SQLException {
    try {
      return readProduct(rows);
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception unexpected) {
      throw new SQLException("Failed to read cash_product row", unexpected);
    }
  }

  private static CashProductCodec.Element toWireElement(FeatureDb.Product product) {
    CashProductCodec.Element el = new CashProductCodec.Element();
    el.oidProduct = product.oidProduct();
    el.productId = product.productId() == null ? "" : product.productId();
    if (product.productName() != null && !product.productName().isEmpty()) {
      el.productName = product.productName();
    } else if (product.itemId() != null && !product.itemId().isEmpty()) {
      el.productName = product.itemId();
    } else {
      el.productName = el.productId;
    }
    el.count = Math.max(1, product.itemCount());
    el.usableClass = product.usableClass();
    el.price = product.price();
    el.discountPrice = product.discountPrice();
    el.category = product.categoryId();
    el.expireProduct = product.expireProduct();
    el.kpointLimit = product.kpointLimit();
    el.accountMaxQuantity = product.accountMaxQuantity();
    el.purchaseInterval = product.purchaseInterval();
    el.refundable = product.isRefundable() != 0;
    el.presentable = product.isPresentable() != 0;
    el.cashUsable = product.isCashUsable() != 0;
    el.kpointUsable = product.isKPointUsable() != 0;
    el.mileageUsable = product.isMileageUsable() != 0;
    el.goldUsable = product.isGoldUsable() != 0;
    el.relationSortDesc = product.isRelationSortDesc() != 0;
    el.productType = product.productType();
    el.productTag = product.productTag();
    el.limitProductCount = product.limitProductCount();
    el.soldCount = product.soldCount();
    el.orderCategory = product.orderCategory();
    el.limitWeek = product.limitWeek() == null ? "" : product.limitWeek();
    el.limitTime = product.limitTime() == null ? "" : product.limitTime();
    el.buyableVip = product.isBuyableVip() != 0;
    el.salePeriodMicros =
        CashProductCodec.salePeriodFromDb(product.salePeriodStart(), product.salePeriodEnd());
    return el;
  }
}
