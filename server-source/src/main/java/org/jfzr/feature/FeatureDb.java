// 【模块职责】为本地功能集中读取和持久化账号、仓库及物品状态。
// 【上游入口与下游输出】FeatureService 和同步层调用；访问 account、character_cash_storage、采购日志等。
// 【线程模型与不变量】操作使用数据库连接，写入以结算事务为界；展示会员不替代资格校验。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增查询要绑定账号或角色，复核物品与余额差额。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.util.SlotKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FeatureDb {
  private static final Logger log = LoggerFactory.getLogger(FeatureDb.class);
  private final Database db;
  private Map<Long, String> itemTabCache;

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

  // Embedded single-player currency only. Read ownership, price and delivery capacity inside one
  // lock.
  private record PurchaseOwner(int cash, int roleClass, int bound, int level) {}

  private static PurchaseOwner loadPurchaseOwner(
      Connection connection, long account, long character) throws java.sql.SQLException {
    int cash, cls, bound, level;
    try (var findAccount =
        connection.prepareStatement(
            "SELECT a.cash_point,ch.class_id,a.bound_cash_point,ch.level FROM account a JOIN"
                + " game_character ch ON ch.account_id=a.id WHERE a.id=? AND ch.id=?")) {
      findAccount.setLong(1, account);
      findAccount.setLong(2, character);
      try (var rows = findAccount.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("No shop owner");
        }
        cash = rows.getInt(1);
        cls = rows.getInt(2);
        bound = rows.getInt(3);
        level = rows.getInt(4);
      }
    }
    return new PurchaseOwner(cash, cls, bound, level);
  }

  private record PurchaseOffer(
      long row,
      String item,
      int units,
      int price,
      int limit,
      int accountLimit,
      boolean allowBound) {}

  private PurchaseOffer loadPurchaseOffer(Connection connection, Statement tx, String id, int cls)
      throws java.sql.SQLException {
    long row;
    String item;
    int units, price, limit, accountLimit;
    boolean allowBound;
    try (var statement =
        connection.prepareStatement(
            "SELECT"
                + " item_row_id,item_id,item_count,price_point,purchase_limit,"
                + "account_max_quantity,usable_class,product_type,is_cash_usable,on_shelf,"
                + "purchase_interval,sale_period_start,sale_period_end,solo_offer"
                + " FROM "
                + catalog()
                + " WHERE product_id=?")) {
      statement.setString(1, id);
      try (var currentRows = statement.executeQuery()) {
        if (!currentRows.next()
            || currentRows.getInt(10) != 1
            || currentRows.getInt(9) != 1
            || currentRows.getInt(8) != 1
            || currentRows.getInt(7) != 0 && currentRows.getInt(7) != cls
            || currentRows.getInt(11) != 0
            || currentRows.getString(12) != null && !currentRows.getString(12).isBlank()
            || currentRows.getString(13) != null && !currentRows.getString(13).isBlank()) {
          tx.execute("ROLLBACK");
          return null;
        }
        row = currentRows.getLong(1);
        item = currentRows.getString(2);
        units = currentRows.getInt(3);
        price = currentRows.getInt(4);
        limit = currentRows.getInt(5);
        accountLimit = currentRows.getInt(6);
        allowBound = currentRows.getInt(14) == 1;
      }
    }
    return new PurchaseOffer(row, item, units, price, limit, accountLimit, allowBound);
  }

  private static boolean withinPurchaseLimits(
      Connection connection,
      Statement tx,
      long character,
      String id,
      long account,
      int level,
      int limit,
      int accountLimit)
      throws java.sql.SQLException {
    try (var findCharacterCashStorage =
        connection.prepareStatement(
            "SELECT (SELECT COUNT(*) FROM character_cash_storage WHERE character_id=? AND"
                + " status='STORED'),(SELECT COUNT(*) FROM cash_purchase_log WHERE character_id=?"
                + " AND product_id=? AND result='OK'),(SELECT COUNT(*) FROM cash_purchase_log WHERE"
                + " account_id=? AND product_id=? AND result='OK')")) {
      findCharacterCashStorage.setLong(1, character);
      findCharacterCashStorage.setLong(2, character);
      findCharacterCashStorage.setString(3, id);
      findCharacterCashStorage.setLong(4, account);
      findCharacterCashStorage.setString(5, id);
      try (var localRows = findCharacterCashStorage.executeQuery()) {
        localRows.next();
        if (localRows.getInt(1)
                >= org.jfzr.balance.SoloCatalogPolicy.storage(FeatureConfig.STORAGE_CAP, level)
            || limit > 0 && localRows.getInt(2) >= limit
            || accountLimit > 0 && localRows.getInt(3) >= accountLimit) {
          tx.execute("ROLLBACK");
          return false;
        }
      }
    }
    return true;
  }

  private FeatureService.Result performSoloPurchase(
      Connection connection, Statement tx, long account, long character, String id)
      throws Exception {
    var buyer = loadPurchaseOwner(connection, account, character);
    int cash = buyer.cash(), cls = buyer.roleClass(), bound = buyer.bound(), level = buyer.level();
    var offer = loadPurchaseOffer(connection, tx, id, cls);
    if (offer == null) {
      return new FeatureService.Result(false, "UNAVAILABLE", "此商品不适用于当前角色或活动。", cash);
    }
    long row = offer.row();
    String item = offer.item();
    int units = offer.units(),
        price = offer.price(),
        limit = offer.limit(),
        accountLimit = offer.accountLimit();
    boolean allowBound = offer.allowBound();
    int boundCost = allowBound ? Math.min(Math.max(0, bound), price) : 0;
    int cashCost = price - boundCost;
    if (price < 1 || units < 1 || units > 9999 || row <= 0 || cash < cashCost) {
      tx.execute("ROLLBACK");
      return new FeatureService.Result(false, "NO_CASH", "点券不足或商品配置无效。", cash);
    }
    if (!withinPurchaseLimits(connection, tx, character, id, account, level, limit, accountLimit)) {
      return new FeatureService.Result(false, "LIMIT", "保存箱已满或超出购买限额。", cash);
    }
    int slot = nextSlotIndex(connection, character, "PURCHASE");
    try (var insertCharacterCashStorage =
        connection.prepareStatement(
            "INSERT INTO"
                + " character_cash_storage(character_id,item_row_id,item_id,product_id,"
                + "status,tab,slot_index,stack_count)"
                + " VALUES(?,?,?,?,'STORED','PURCHASE',?,?)")) {
      insertCharacterCashStorage.setLong(1, character);
      insertCharacterCashStorage.setLong(2, row);
      insertCharacterCashStorage.setString(3, item);
      insertCharacterCashStorage.setString(4, id);
      insertCharacterCashStorage.setInt(5, slot);
      insertCharacterCashStorage.setInt(6, units);
      insertCharacterCashStorage.executeUpdate();
    }
    try (var updateAccount =
        connection.prepareStatement(
            "UPDATE account SET cash_point=cash_point-?,bound_cash_point=bound_cash_point-? WHERE"
                + " id=? AND cash_point>=? AND bound_cash_point>=?")) {
      updateAccount.setInt(1, cashCost);
      updateAccount.setInt(2, boundCost);
      updateAccount.setLong(3, account);
      updateAccount.setInt(4, cashCost);
      updateAccount.setInt(5, boundCost);
      if (updateAccount.executeUpdate() != 1) {
        throw new IllegalStateException("Wallet changed while checking out");
      }
    }
    try (var insertCashPurchaseLog =
        connection.prepareStatement(
            "INSERT INTO"
                + " cash_purchase_log(account_id,character_id,product_id,price_point,cash_point_after,result)"
                + " VALUES(?,?,?,?,?,'OK')")) {
      insertCashPurchaseLog.setLong(1, account);
      insertCashPurchaseLog.setLong(2, character);
      insertCashPurchaseLog.setString(3, id);
      insertCashPurchaseLog.setInt(4, price);
      insertCashPurchaseLog.setInt(5, cash - cashCost);
      insertCashPurchaseLog.executeUpdate();
    }
    tx.execute("COMMIT");
    return new FeatureService.Result(true, "OK", "购买成功", cash - cashCost);
  }

  private static void rollbackPurchase(Statement tx, Exception currentFailure) {
    try {
      tx.execute("ROLLBACK");
    } catch (java.sql.SQLException rollback) {
      currentFailure.addSuppressed(rollback);
    }
  }

  public FeatureService.Result soloPurchase(long account, long character, String id) {
    if (!db.solo().enabled()) {
      throw new IllegalStateException("Solo purchase requires the solo profile");
    }

    try (var connection = db.open();
        var tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        return performSoloPurchase(connection, tx, account, character, id);
      } catch (Exception currentFailure) {
        rollbackPurchase(tx, currentFailure);
        throw currentFailure;
      }
    } catch (Exception ex) {
      throw new IllegalStateException("Local-currency checkout failed", ex);
    }
  }

  public List<String> suppressedTutorialNotices() {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery(
                  "SELECT tutorial_id FROM ui_tutorial_notice_policy WHERE suppress_notice=1 ORDER"
                      + " BY tutorial_id"); ) {
        while (rows.next()) {
          entries.add(rows.getString(1));
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot read UI tutorial notice policy", currentFailure);
    }
  }

  public Database database() {
    return this.db;
  }

  public List<FeatureDb.Product> products(
      String productsKey, String inputProductsKey, boolean enabled, int productsIndex) {
    StringBuilder textBuilder =
        new StringBuilder(
            "SELECT id, product_id, item_row_id, item_id, category, sub_category, price_point,"
                + " on_shelf, purchase_limit, featured, memo, oid_product, product_name,"
                + " item_count, usable_class, discount_price, category_id, expire_product,"
                + " kpoint_limit, account_max_quantity, purchase_interval, sale_period_start,"
                + " sale_period_end, is_refundable, is_presentable, is_cash_usable,"
                + " is_kpoint_usable, is_mileage_usable, is_gold_usable, is_relation_sort_desc,"
                + " product_type, product_tag, limit_product_count, sold_count, order_category,"
                + " limit_week, limit_time, is_buyable_vip FROM "
                + catalog()
                + " WHERE on_shelf=1");
    if (productsKey != null && !productsKey.isEmpty()) {
      textBuilder.append(" AND category=?");
    }

    if (inputProductsKey != null && !inputProductsKey.isEmpty()) {
      textBuilder.append(" AND sub_category=?");
    }

    if (enabled) {
      textBuilder.append(" AND featured=1");
    }

    textBuilder.append(" ORDER BY featured DESC, sub_category, sort LIMIT ?");
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement statement = connection.prepareStatement(textBuilder.toString()); ) {
        int number = 1;
        if (productsKey != null && !productsKey.isEmpty()) {
          statement.setString(number++, productsKey);
        }

        if (inputProductsKey != null && !inputProductsKey.isEmpty()) {
          statement.setString(number++, inputProductsKey);
        }

        statement.setInt(number++, Math.max(1, productsIndex));

        try (ResultSet rows = statement.executeQuery()) {
          while (rows.next()) {
            entries.add(readProduct(rows));
          }
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u67e5\u8be2\u5546\u54c1\u5931\u8d25", currentFailure);
    }
  }

  public FeatureDb.Product product(String productKey) {
    try {
      FeatureDb.Product currentProduct;
      try (Connection connection = this.db.open();
          PreparedStatement statement =
              connection.prepareStatement(
                  "SELECT id, product_id, item_row_id, item_id, category, sub_category,"
                      + " price_point, on_shelf, purchase_limit, featured, memo, oid_product,"
                      + " product_name, item_count, usable_class, discount_price, category_id,"
                      + " expire_product, kpoint_limit, account_max_quantity, purchase_interval,"
                      + " sale_period_start, sale_period_end, is_refundable, is_presentable,"
                      + " is_cash_usable, is_kpoint_usable, is_mileage_usable, is_gold_usable,"
                      + " is_relation_sort_desc, product_type, product_tag, limit_product_count,"
                      + " sold_count, order_category, limit_week, limit_time, is_buyable_vip FROM "
                      + catalog()
                      + " WHERE product_id=?"); ) {
        statement.setString(1, productKey);

        try (ResultSet rows = statement.executeQuery()) {
          currentProduct = rows.next() ? readProduct(rows) : null;
        }
      }

      return currentProduct;
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u67e5\u8be2\u5546\u54c1\u5931\u8d25: " + productKey, currentFailure);
    }
  }

  public FeatureDb.Product productByOid(long productByOidId) {
    try {
      FeatureDb.Product currentProduct;
      try (Connection connection = this.db.open();
          PreparedStatement statement =
              connection.prepareStatement(
                  "SELECT id, product_id, item_row_id, item_id, category, sub_category,"
                      + " price_point, on_shelf, purchase_limit, featured, memo, oid_product,"
                      + " product_name, item_count, usable_class, discount_price, category_id,"
                      + " expire_product, kpoint_limit, account_max_quantity, purchase_interval,"
                      + " sale_period_start, sale_period_end, is_refundable, is_presentable,"
                      + " is_cash_usable, is_kpoint_usable, is_mileage_usable, is_gold_usable,"
                      + " is_relation_sort_desc, product_type, product_tag, limit_product_count,"
                      + " sold_count, order_category, limit_week, limit_time, is_buyable_vip FROM "
                      + catalog()
                      + " WHERE oid_product=?"); ) {
        statement.setLong(1, productByOidId);

        try (ResultSet rows = statement.executeQuery()) {
          currentProduct = rows.next() ? readProduct(rows) : null;
        }
      }

      return currentProduct;
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u6309 oid \u67e5\u8be2\u5546\u54c1\u5931\u8d25: " + productByOidId, currentFailure);
    }
  }

  public FeatureDb.Product productByItemRow(long productByItemRowId) {
    try {
      FeatureDb.Product currentProduct;
      try (Connection connection = this.db.open();
          PreparedStatement statement =
              connection.prepareStatement(
                  "SELECT id, product_id, item_row_id, item_id, category, sub_category,"
                      + " price_point, on_shelf, purchase_limit, featured, memo, oid_product,"
                      + " product_name, item_count, usable_class, discount_price, category_id,"
                      + " expire_product, kpoint_limit, account_max_quantity, purchase_interval,"
                      + " sale_period_start, sale_period_end, is_refundable, is_presentable,"
                      + " is_cash_usable, is_kpoint_usable, is_mileage_usable, is_gold_usable,"
                      + " is_relation_sort_desc, product_type, product_tag, limit_product_count,"
                      + " sold_count, order_category, limit_week, limit_time, is_buyable_vip FROM "
                      + catalog()
                      + " WHERE item_row_id=? LIMIT 1"); ) {
        statement.setLong(1, productByItemRowId);

        try (ResultSet rows = statement.executeQuery()) {
          currentProduct = rows.next() ? readProduct(rows) : null;
        }
      }

      return currentProduct;
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u6309 item_row_id \u67e5\u8be2\u5546\u54c1\u5931\u8d25: " + productByItemRowId,
          currentFailure);
    }
  }

  public List<String> productIds() {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          Statement statement = connection.createStatement();
          ResultSet rows = statement.executeQuery("SELECT product_id FROM " + catalog()); ) {
        while (rows.next()) {
          entries.add(rows.getString(1));
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u8bfb\u53d6\u5546\u54c1 Id \u5931\u8d25", currentFailure);
    }
  }

  private static FeatureDb.Product readProduct(ResultSet rows) throws Exception {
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

  public List<FeatureDb.Product> productsByCategoryId(
      int productsByCategoryIdIndex,
      int inputProductsByCategoryIdIndex,
      boolean enabled,
      int localProductsByCategoryIdIndex) {
    StringBuilder textBuilder =
        new StringBuilder(
            "SELECT id, product_id, item_row_id, item_id, category, sub_category, price_point,"
                + " on_shelf, purchase_limit, featured, memo, oid_product, product_name,"
                + " item_count, usable_class, discount_price, category_id, expire_product,"
                + " kpoint_limit, account_max_quantity, purchase_interval, sale_period_start,"
                + " sale_period_end, is_refundable, is_presentable, is_cash_usable,"
                + " is_kpoint_usable, is_mileage_usable, is_gold_usable, is_relation_sort_desc,"
                + " product_type, product_tag, limit_product_count, sold_count, order_category,"
                + " limit_week, limit_time, is_buyable_vip FROM "
                + catalog()
                + " WHERE on_shelf=1");
    if (productsByCategoryIdIndex > 0) {
      textBuilder.append(" AND category_id=?");
    }

    if (enabled) {
      textBuilder.append(" AND (is_new IS NULL OR is_new = 0)");
    }

    textBuilder.append(" ORDER BY featured DESC, sub_category, sort LIMIT ? OFFSET ?");
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement statement = connection.prepareStatement(textBuilder.toString()); ) {
        int number = 1;
        if (productsByCategoryIdIndex > 0) {
          statement.setInt(number++, productsByCategoryIdIndex);
        }

        statement.setInt(number++, Math.max(1, inputProductsByCategoryIdIndex));
        statement.setInt(number, Math.max(0, localProductsByCategoryIdIndex));

        try (ResultSet rows = statement.executeQuery()) {
          while (rows.next()) {
            entries.add(readProduct(rows));
          }
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot query cash_product by category", currentFailure);
    }
  }

  public List<Integer> allCategoryIds() {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery("SELECT id FROM cash_shop_category ORDER BY id"); ) {
        while (rows.next()) {
          entries.add(rows.getInt(1));
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot read cash_shop_category ids", currentFailure);
    }
  }

  public int countFeatured() {
    try {
      int number;
      try (Connection connection = this.db.open();
          Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery(
                  "SELECT count(*) FROM " + catalog() + " WHERE on_shelf=1 AND featured=1"); ) {
        number = rows.next() ? rows.getInt(1) : 0;
      }

      return number;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot count featured", currentFailure);
    }
  }

  public List<FeatureDb.Product> productsFeatured(
      int productsFeaturedIndex, int inputProductsFeaturedIndex) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement statement =
              connection.prepareStatement(
                  "SELECT id, product_id, item_row_id, item_id, category, sub_category,"
                      + " price_point, on_shelf, purchase_limit, featured, memo, oid_product,"
                      + " product_name, item_count, usable_class, discount_price, category_id,"
                      + " expire_product, kpoint_limit, account_max_quantity, purchase_interval,"
                      + " sale_period_start, sale_period_end, is_refundable, is_presentable,"
                      + " is_cash_usable, is_kpoint_usable, is_mileage_usable, is_gold_usable,"
                      + " is_relation_sort_desc, product_type, product_tag, limit_product_count,"
                      + " sold_count, order_category, limit_week, limit_time, is_buyable_vip FROM "
                      + catalog()
                      + " WHERE on_shelf=1 AND featured=1 ORDER BY sort LIMIT ? OFFSET ?"); ) {
        statement.setInt(1, Math.max(1, productsFeaturedIndex));
        statement.setInt(2, Math.max(0, inputProductsFeaturedIndex));

        try (ResultSet rows = statement.executeQuery()) {
          while (rows.next()) {
            entries.add(readProduct(rows));
          }
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot query featured products", currentFailure);
    }
  }

  public List<FeatureDb.Product> productsNew(int productsNewIndex, int inputProductsNewIndex) {
    StringBuilder textBuilder =
        new StringBuilder(
            "SELECT id, product_id, item_row_id, item_id, category, sub_category, price_point,"
                + " on_shelf, purchase_limit, featured, memo, oid_product, product_name,"
                + " item_count, usable_class, discount_price, category_id, expire_product,"
                + " kpoint_limit, account_max_quantity, purchase_interval, sale_period_start,"
                + " sale_period_end, is_refundable, is_presentable, is_cash_usable,"
                + " is_kpoint_usable, is_mileage_usable, is_gold_usable, is_relation_sort_desc,"
                + " product_type, product_tag, limit_product_count, sold_count, order_category,"
                + " limit_week, limit_time, is_buyable_vip FROM "
                + catalog()
                + " WHERE on_shelf=1 AND is_new = 1 ORDER BY id DESC LIMIT ? OFFSET ?");
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement statement = connection.prepareStatement(textBuilder.toString()); ) {
        statement.setInt(1, Math.max(1, productsNewIndex));
        statement.setInt(2, Math.max(0, inputProductsNewIndex));

        try (ResultSet rows = statement.executeQuery()) {
          while (rows.next()) {
            entries.add(readProduct(rows));
          }
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot query cash_product by tag", currentFailure);
    }
  }

  public int countByCategoryId(int countByCategoryIdIndex) {
    String text =
        "SELECT count(*) FROM "
            + catalog()
            + " WHERE on_shelf=1"
            + (countByCategoryIdIndex > 0 ? " AND category_id=?" : "");

    try {
      int number;
      try (Connection connection = this.db.open();
          PreparedStatement statement = connection.prepareStatement(text); ) {
        if (countByCategoryIdIndex > 0) {
          statement.setInt(1, countByCategoryIdIndex);
        }

        try (ResultSet rows = statement.executeQuery()) {
          number = rows.next() ? rows.getInt(1) : 0;
        }
      }

      return number;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot count cash_product by category", currentFailure);
    }
  }

  public String categoryName(int categoryNameIndex) {
    try {
      String text;
      try (Connection connection = this.db.open();
          PreparedStatement findCashShopCategory =
              connection.prepareStatement("SELECT name FROM cash_shop_category WHERE id=?"); ) {
        findCashShopCategory.setInt(1, categoryNameIndex);

        try (ResultSet rows = findCashShopCategory.executeQuery()) {
          text = rows.next() ? rows.getString(1) : null;
        }
      }

      return text;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot read cash_shop_category", currentFailure);
    }
  }

  public int cashPoint(long cashPointId) {
    try {
      int number;
      try (Connection connection = this.db.open();
          PreparedStatement findAccount =
              connection.prepareStatement("SELECT cash_point FROM account WHERE id=?"); ) {
        findAccount.setLong(1, cashPointId);

        try (ResultSet rows = findAccount.executeQuery()) {
          number = rows.next() ? rows.getInt(1) : 0;
        }
      }

      return number;
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u8bfb\u53d6\u70b9\u5238\u5931\u8d25: " + cashPointId, currentFailure);
    }
  }

  public int boundCashPoint(long boundCashPointId) {
    try {
      int number;
      try (Connection connection = this.db.open();
          PreparedStatement findAccount =
              connection.prepareStatement("SELECT bound_cash_point FROM account WHERE id=?"); ) {
        findAccount.setLong(1, boundCashPointId);

        try (ResultSet rows = findAccount.executeQuery()) {
          number = rows.next() ? rows.getInt(1) : 0;
        }
      }

      return number;
    } catch (Exception currentFailure) {
      return 0;
    }
  }

  public boolean deductCash(long deductCashId, int deductCashIndex) {
    if (deductCashIndex <= 0) {
      return false;
    }

    try {
      boolean enabled;
      try (Connection connection = this.db.open();
          PreparedStatement updateAccount =
              connection.prepareStatement(
                  "UPDATE account SET cash_point = cash_point - ? WHERE id=? AND cash_point"
                      + " >= ?"); ) {
        updateAccount.setInt(1, deductCashIndex);
        updateAccount.setLong(2, deductCashId);
        updateAccount.setInt(3, deductCashIndex);
        enabled = updateAccount.executeUpdate() == 1;
      }

      return enabled;
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u6263\u70b9\u5238\u5931\u8d25: " + deductCashId, currentFailure);
    }
  }

  public int storageStoredCount(long storageStoredCountId) {
    try {
      int number;
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterCashStorage =
              connection.prepareStatement(
                  "SELECT count(*) FROM character_cash_storage WHERE character_id=? AND"
                      + " status='STORED'"); ) {
        findCharacterCashStorage.setLong(1, storageStoredCountId);

        try (ResultSet rows = findCharacterCashStorage.executeQuery()) {
          number = rows.next() ? rows.getInt(1) : 0;
        }
      }

      return number;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u7edf\u8ba1\u4fdd\u5b58\u7bb1\u5931\u8d25", currentFailure);
    }
  }

  public List<FeatureDb.StorageRow> storage(long storageId, boolean enabled) {
    String text =
        "SELECT id, item_row_id, item_id, status, purchased_at, tab, slot_index, stack_count FROM"
            + " character_cash_storage WHERE character_id=?"
            + (enabled ? " AND status='STORED'" : "")
            + " ORDER BY tab, slot_index, id";
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement statement = connection.prepareStatement(text); ) {
        statement.setLong(1, storageId);

        try (ResultSet rows = statement.executeQuery()) {
          while (rows.next()) {
            entries.add(
                new FeatureDb.StorageRow(
                    rows.getLong("id"),
                    rows.getLong("item_row_id"),
                    rows.getString("item_id"),
                    rows.getString("status"),
                    rows.getString("purchased_at"),
                    rows.getString("tab"),
                    rows.getInt("slot_index"),
                    rows.getInt("stack_count")));
          }
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u8bfb\u53d6\u4fdd\u5b58\u7bb1\u5931\u8d25", currentFailure);
    }
  }

  public long addStorage(
      long addStorageId, long inputAddStorageId, String addStorageKey, String inputAddStorageKey) {
    return this.addStorage(
        addStorageId, inputAddStorageId, addStorageKey, inputAddStorageKey, "PURCHASE", 1);
  }

  public long addStorage(
      long addStorageId,
      long inputAddStorageId,
      String addStorageKey,
      String inputAddStorageKey,
      String localAddStorageKey,
      int addStorageIndex) {
    try (Connection connection = this.db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      long identifier;
      int currentNextSlotIndex = this.nextSlotIndex(connection, addStorageId, localAddStorageKey);

      try (PreparedStatement insertCharacterCashStorage =
          connection.prepareStatement(
              "INSERT INTO character_cash_storage(character_id, item_row_id, item_id, product_id,"
                  + " status, tab, slot_index, stack_count) VALUES(?,?,?,?, 'STORED', ?, ?, ?)",
              1)) {
        insertCharacterCashStorage.setLong(1, addStorageId);
        insertCharacterCashStorage.setLong(2, inputAddStorageId);
        insertCharacterCashStorage.setString(3, addStorageKey);
        insertCharacterCashStorage.setString(4, inputAddStorageKey);
        insertCharacterCashStorage.setString(
            5,
            localAddStorageKey != null && !localAddStorageKey.isBlank()
                ? localAddStorageKey
                : "PURCHASE");
        insertCharacterCashStorage.setInt(6, currentNextSlotIndex);
        insertCharacterCashStorage.setInt(7, Math.max(1, addStorageIndex));
        insertCharacterCashStorage.executeUpdate();

        try (ResultSet rows = insertCharacterCashStorage.getGeneratedKeys()) {
          long currentIdentifier = rows.next() ? rows.getLong(1) : -1L;
          log.info(
              "[storage] \u2605\u5165\u7bb1 char={} tab={} slot={} item={} \u00d7{} id={}",
              new Object[] {
                addStorageId,
                localAddStorageKey,
                currentNextSlotIndex,
                addStorageKey,
                Math.max(1, addStorageIndex),
                currentIdentifier
              });
          if (currentIdentifier < 0) {
            throw new IllegalStateException("Missing storage id");
          }

          identifier = currentIdentifier;
        }
      }
      tx.commit();
      return identifier;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u5199\u5165\u4fdd\u5b58\u7bb1\u5931\u8d25", currentFailure);
    }
  }

  int nextSlotIndex(Connection connection, long nextSlotIndexId, String nextSlotIndexKey)
      throws java.sql.SQLException {
    HashSet members = new HashSet();

    try (PreparedStatement findCharacterCashStorage =
        connection.prepareStatement(
            "SELECT slot_index FROM character_cash_storage WHERE character_id=? AND tab=? AND"
                + " status='STORED'")) {
      findCharacterCashStorage.setLong(1, nextSlotIndexId);
      findCharacterCashStorage.setString(
          2,
          nextSlotIndexKey != null && !nextSlotIndexKey.isBlank() ? nextSlotIndexKey : "PURCHASE");

      try (ResultSet rows = findCharacterCashStorage.executeQuery()) {
        while (rows.next()) {
          members.add(rows.getInt(1));
        }
      }
    }

    int number = 0;

    while (members.contains(number)) {
      number++;
    }

    return number;
  }

  public boolean markClaimed(long markClaimedId, long inputMarkClaimedId) {
    try {
      boolean enabled;
      try (Connection connection = this.db.open();
          PreparedStatement updateCharacterCashStorage =
              connection.prepareStatement(
                  "UPDATE character_cash_storage SET status='CLAIMED', claimed_at=CURRENT_TIMESTAMP"
                      + " WHERE id=? AND character_id=? AND status='STORED'"); ) {
        updateCharacterCashStorage.setLong(1, markClaimedId);
        updateCharacterCashStorage.setLong(2, inputMarkClaimedId);
        enabled = updateCharacterCashStorage.executeUpdate() == 1;
      }

      return enabled;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u6807\u8bb0\u9886\u53d6\u5931\u8d25", currentFailure);
    }
  }

  public long gold(long goldId) {
    try {
      long identifier;
      try (Connection connection = this.db.open();
          PreparedStatement findGameCharacter =
              connection.prepareStatement("SELECT gold FROM game_character WHERE id=?"); ) {
        findGameCharacter.setLong(1, goldId);

        try (ResultSet rows = findGameCharacter.executeQuery()) {
          identifier = rows.next() ? rows.getLong(1) : 0L;
        }
      }

      return identifier;
    } catch (Exception currentFailure) {
      log.warn("[gold] \u8bfb\u53d6\u5931\u8d25: {}", currentFailure.getMessage());
      return 0L;
    }
  }

  public int consumeInventory(long consumeInventoryId, int consumeInventoryIndex) {
    try (Connection connection = this.db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      int currentNumber;
      try (PreparedStatement findCharacterInventory =
          connection.prepareStatement("SELECT stack_count FROM character_inventory WHERE id=?")) {
        findCharacterInventory.setLong(1, consumeInventoryId);

        try (ResultSet rows = findCharacterInventory.executeQuery()) {
          if (!rows.next()) {
            return -1;
          }

          currentNumber = rows.getInt(1) - Math.max(1, consumeInventoryIndex);
        }
      }

      if (currentNumber <= 0) {
        try (PreparedStatement deleteCharacterInventory =
            connection.prepareStatement("DELETE FROM character_inventory WHERE id=?")) {
          deleteCharacterInventory.setLong(1, consumeInventoryId);
          deleteCharacterInventory.executeUpdate();
        }

        tx.commit();
        return 0;
      }

      try (PreparedStatement updateCharacterInventory =
          connection.prepareStatement("UPDATE character_inventory SET stack_count=? WHERE id=?")) {
        updateCharacterInventory.setInt(1, currentNumber);
        updateCharacterInventory.setLong(2, consumeInventoryId);
        updateCharacterInventory.executeUpdate();
      }

      tx.commit();
      return currentNumber;
    } catch (Exception currentFailure) {
      log.warn("[use] \u6263\u51cf\u5931\u8d25: {}", currentFailure.getMessage());
      return -1;
    }
  }

  public long reviveStone(long reviveStoneId) {
    try {
      long identifier;
      try (Connection connection = this.db.open();
          PreparedStatement findGameCharacter =
              connection.prepareStatement("SELECT revive_stone FROM game_character WHERE id=?"); ) {
        findGameCharacter.setLong(1, reviveStoneId);

        try (ResultSet rows = findGameCharacter.executeQuery()) {
          identifier = rows.next() ? rows.getLong(1) : 0L;
        }
      }

      return identifier;
    } catch (Exception currentFailure) {
      log.warn("[revive] \u8bfb\u53d6\u5931\u8d25: {}", currentFailure.getMessage());
      return 0L;
    }
  }

  public long refreshDailyRevive(
      long refreshDailyReviveId, int refreshDailyReviveIndex, String refreshDailyReviveKey) {
    try (Connection connection = this.db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      Object value = null;

      try (PreparedStatement findGameCharacter =
          connection.prepareStatement("SELECT revive_daily_date FROM game_character WHERE id=?")) {
        findGameCharacter.setLong(1, refreshDailyReviveId);

        try (ResultSet rows = findGameCharacter.executeQuery()) {
          if (!rows.next()) {
            return 0L;
          }

          value = rows.getString(1);
        }
      }

      if (refreshDailyReviveKey != null && !refreshDailyReviveKey.equals(value)) {
        try (PreparedStatement updateGameCharacter =
            connection.prepareStatement(
                "UPDATE game_character SET revive_stone_daily=?, revive_daily_date=? WHERE id=?")) {
          updateGameCharacter.setInt(1, Math.max(0, refreshDailyReviveIndex));
          updateGameCharacter.setString(2, refreshDailyReviveKey);
          updateGameCharacter.setLong(3, refreshDailyReviveId);
          updateGameCharacter.executeUpdate();
        }

        log.info(
            "[revive] \u2605\u6bcf\u65e5\u590d\u6d3b\u77f3\u5df2\u53d1\u653e {}"
                + " \u4e2a\uff08{}\uff09char={}",
            new Object[] {refreshDailyReviveIndex, refreshDailyReviveKey, refreshDailyReviveId});
        tx.commit();
        return (long) Math.max(0, refreshDailyReviveIndex);
      }

      tx.commit();
      return this.reviveDaily(refreshDailyReviveId);
    } catch (Exception currentFailure) {
      log.warn("[revive] \u6bcf\u65e5\u5237\u65b0\u5931\u8d25: {}", currentFailure.getMessage());
      return 0L;
    }
  }

  private static java.time.LocalDate latestReviveMarker(ResultSet rows)
      throws java.sql.SQLException {
    java.time.LocalDate marker = null;
    String raw = rows.getString(2);
    if (raw != null) {
      try {
        marker = java.time.LocalDate.parse(raw);
      } catch (java.time.DateTimeException ignored) {
        /* old installations may only have daily_time */
      }
    }

    var legacy = DailyGrants.recordedDay(rows.getString(3));
    if (legacy != null && (marker == null || marker.isBefore(legacy))) {
      marker = legacy;
    }
    return marker;
  }

  public long dailyRevival(long role, java.time.LocalDateTime stamp) {
    var day = DailyGrants.businessDay(stamp);
    try (var connection = db.open();
        var tx = new WriteTxn(connection)) {
      long balance;
      java.time.LocalDate marker = null;
      try (var findGameCharacter =
          connection.prepareStatement(
              "SELECT revive_stone_daily,revive_daily_date,daily_time FROM game_character WHERE"
                  + " id=?")) {
        findGameCharacter.setLong(1, role);
        try (var rows = findGameCharacter.executeQuery()) {
          if (!rows.next()) {
            return 0;
          }

          balance = rows.getLong(1);
          marker = latestReviveMarker(rows);
        }
      }
      if (marker == null || marker.isBefore(day)) {
        balance = DailyGrants.DAILY_REVIVE;
        try (var updateGameCharacter =
            connection.prepareStatement(
                "UPDATE game_character SET revive_stone_daily=?,revive_daily_date=?,daily_time=?"
                    + " WHERE id=?")) {
          updateGameCharacter.setLong(1, balance);
          updateGameCharacter.setString(2, day.toString());
          updateGameCharacter.setString(
              3,
              stamp
                  .withNano(0)
                  .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
          updateGameCharacter.setLong(4, role);
          if (updateGameCharacter.executeUpdate() != 1) {
            throw new java.sql.SQLException("Missing character");
          }
        }
      }
      tx.commit();
      return balance;
    } catch (java.sql.SQLException ex) {
      log.warn("[daily] character grant rolled back", ex);
      return 0;
    }
  }

  public long reviveDaily(long reviveDailyId) {
    return this.queryLong(
        reviveDailyId, "SELECT revive_stone_daily FROM game_character WHERE id=?");
  }

  public long revivePcCafe(long revivePcCafeId) {
    return this.queryLong(
        revivePcCafeId, "SELECT revive_stone_pccafe FROM game_character WHERE id=?");
  }

  private long queryLong(long queryLongId, String queryLongKey) {
    try {
      long identifier;
      try (Connection connection = this.db.open();
          PreparedStatement statement = connection.prepareStatement(queryLongKey); ) {
        statement.setLong(1, queryLongId);

        try (ResultSet rows = statement.executeQuery()) {
          identifier = rows.next() ? rows.getLong(1) : 0L;
        }
      }

      return identifier;
    } catch (Exception currentFailure) {
      log.warn("[revive] \u67e5\u8be2\u5931\u8d25: {}", currentFailure.getMessage());
      return 0L;
    }
  }

  public long[] consumeRevive(long consumeReviveId) {
    try (Connection connection = this.db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      long identifier = 0L;
      long currentIdentifier = 0L;

      try (PreparedStatement findGameCharacter =
          connection.prepareStatement(
              "SELECT revive_stone_daily, revive_stone FROM game_character WHERE id=?")) {
        findGameCharacter.setLong(1, consumeReviveId);

        try (ResultSet rows = findGameCharacter.executeQuery()) {
          if (!rows.next()) {
            return new long[] {0L, 0L};
          }

          identifier = rows.getLong(1);
          currentIdentifier = rows.getLong(2);
        }
      }

      if (identifier > 0L) {
        identifier--;
      } else if (currentIdentifier > 0L) {
        currentIdentifier--;
      }

      try (PreparedStatement updateGameCharacter =
          connection.prepareStatement(
              "UPDATE game_character SET revive_stone_daily=?, revive_stone=? WHERE id=?")) {
        updateGameCharacter.setLong(1, identifier);
        updateGameCharacter.setLong(2, currentIdentifier);
        updateGameCharacter.setLong(3, consumeReviveId);
        updateGameCharacter.executeUpdate();
      }

      log.info(
          "[revive] \u2605\u6263\u51cf\u540e \u6bcf\u65e5={} \u666e\u901a={}",
          identifier,
          currentIdentifier);
      tx.commit();
      return new long[] {identifier, currentIdentifier};
    } catch (Exception currentFailure) {
      log.warn("[revive] \u6263\u51cf\u5931\u8d25: {}", currentFailure.getMessage());
      return new long[] {0L, 0L};
    }
  }

  public String nobleTicket(long nobleTicketId) {
    try {
      String text;
      try (Connection connection = this.db.open();
          PreparedStatement findAccountVip =
              connection.prepareStatement(
                  "SELECT noble_ticket_expire FROM account_vip WHERE account_id=?"); ) {
        findAccountVip.setLong(1, nobleTicketId);

        try (ResultSet rows = findAccountVip.executeQuery()) {
          text = rows.next() ? rows.getString(1) : null;
        }
      }

      return text;
    } catch (Exception currentFailure) {
      log.warn("[vip] \u8bfb\u53d6\u52a0\u901f\u5238\u5931\u8d25: {}", currentFailure.getMessage());
      return null;
    }
  }

  public String dailyTime(String dailyTimeKey, long dailyTimeId) {
    String text = "id";

    try {
      String currentText;
      try (Connection connection = this.db.open();
          PreparedStatement statement =
              connection.prepareStatement(
                  "SELECT daily_time FROM " + dailyTimeKey + " WHERE " + text + "=?"); ) {
        statement.setLong(1, dailyTimeId);

        try (ResultSet rows = statement.executeQuery()) {
          currentText = rows.next() ? rows.getString(1) : null;
        }
      }

      return currentText;
    } catch (Exception currentFailure) {
      log.warn(
          "[daily] \u8bfb\u53d6 {} \u5931\u8d25: {}", dailyTimeKey, currentFailure.getMessage());
      return null;
    }
  }

  public void setDailyTime(
      String setDailyTimeKey, long setDailyTimeId, String inputSetDailyTimeKey) {
    String text = "id";

    try (Connection connection = this.db.open();
        PreparedStatement statement =
            connection.prepareStatement(
                "UPDATE " + setDailyTimeKey + " SET daily_time=? WHERE " + text + "=?"); ) {
      statement.setString(1, inputSetDailyTimeKey);
      statement.setLong(2, setDailyTimeId);
      statement.executeUpdate();
    } catch (Exception currentFailure) {
      log.warn(
          "[daily] \u5199\u5165 {} \u5931\u8d25: {}", setDailyTimeKey, currentFailure.getMessage());
    }
  }

  public void setDailyRevive(
      long setDailyReviveId, int setDailyReviveIndex, String setDailyReviveKey) {
    try (Connection connection = this.db.open();
        PreparedStatement updateGameCharacter =
            connection.prepareStatement(
                "UPDATE game_character SET revive_stone_daily=?, revive_daily_date=? WHERE"
                    + " id=?"); ) {
      updateGameCharacter.setInt(1, Math.max(0, setDailyReviveIndex));
      updateGameCharacter.setString(2, setDailyReviveKey);
      updateGameCharacter.setLong(3, setDailyReviveId);
      updateGameCharacter.executeUpdate();
    } catch (Exception currentFailure) {
      log.warn("[revive] \u8bbe\u7f6e\u6bcf\u65e5\u5931\u8d25: {}", currentFailure.getMessage());
    }
  }

  public long accountIdOf(long accountIdOfId) {
    return this.queryLong(accountIdOfId, "SELECT account_id FROM game_character WHERE id=?");
  }

  public FeatureDb.SlotMove swapSlots(
      long swapSlotsId, int swapSlotsIndex, int inputSwapSlotsIndex, int localSwapSlotsIndex) {
    int number = new InventoryCapacityDao(this.db).capacity(swapSlotsId, swapSlotsIndex);
    if (inputSwapSlotsIndex < 0
        || localSwapSlotsIndex < 0
        || inputSwapSlotsIndex >= number
        || localSwapSlotsIndex >= number) {
      throw new IllegalArgumentException("Inventory slot outside capacity");
    }
    try (Connection connection = this.db.open();
        org.jfzr.feature.WriteTxn tx = new org.jfzr.feature.WriteTxn(connection)) {
      FeatureDb.InvRow invRow =
          inventoryAt(connection, swapSlotsId, swapSlotsIndex, inputSwapSlotsIndex);
      FeatureDb.InvRow currentInvRow =
          inventoryAt(connection, swapSlotsId, swapSlotsIndex, localSwapSlotsIndex);
      if (invRow != null && inputSwapSlotsIndex != localSwapSlotsIndex) {
        try (PreparedStatement updateCharacterInventory =
            connection.prepareStatement(
                "UPDATE character_inventory SET slot_index=?,slot_key=? WHERE id=?")) {
          updateCharacterInventory.setInt(1, localSwapSlotsIndex);
          updateCharacterInventory.setInt(2, SlotKey.of(localSwapSlotsIndex));
          updateCharacterInventory.setLong(3, invRow.id());
          updateCharacterInventory.executeUpdate();
          if (currentInvRow != null) {
            updateCharacterInventory.setInt(1, inputSwapSlotsIndex);
            updateCharacterInventory.setInt(2, SlotKey.of(inputSwapSlotsIndex));
            updateCharacterInventory.setLong(3, currentInvRow.id());
            updateCharacterInventory.executeUpdate();
          }
        }
      }

      FeatureDb.SlotMove currentSlotMove =
          new FeatureDb.SlotMove(
              invRow,
              currentInvRow,
              inventoryAt(connection, swapSlotsId, swapSlotsIndex, inputSwapSlotsIndex),
              inventoryAt(connection, swapSlotsId, swapSlotsIndex, localSwapSlotsIndex));
      tx.commit();
      return currentSlotMove;
    } catch (Exception localFailure) {
      throw new IllegalStateException("Inventory move failed", localFailure);
    }
  }

  private static FeatureDb.InvRow inventoryAt(
      Connection connection, long inventoryAtId, int inputItemTabCache, int inventoryAtIndex)
      throws Exception {
    FeatureDb.InvRow invRow;
    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,option_choice FROM"
                + " character_inventory WHERE character_id=? AND tab=? AND slot_index=? AND"
                + " equipped=0")) {
      findCharacterInventory.setLong(1, inventoryAtId);
      findCharacterInventory.setInt(2, inputItemTabCache);
      findCharacterInventory.setInt(3, inventoryAtIndex);

      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        if (!rows.next()) {
          return null;
        }

        FeatureDb.InvRow currentInvRow =
            new FeatureDb.InvRow(
                rows.getLong(1),
                rows.getInt(2),
                rows.getInt(3),
                rows.getLong(4),
                rows.getString(5),
                rows.getInt(6),
                false,
                rows.getString(8));
        if (rows.next()) {
          throw new IllegalStateException("Duplicate items in the same inventory tab/slot");
        }

        invRow = currentInvRow;
      }
    }

    return invRow;
  }

  private static int itemInventoryTab(Connection connection, long itemInventoryTabId)
      throws Exception {
    int number;
    try (PreparedStatement findItemInfo =
        connection.prepareStatement(
            "SELECT m.tab_value FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab"
                + " WHERE i.row_id=? AND m.code<>'PENDING'")) {
      findItemInfo.setLong(1, itemInventoryTabId);

      try (ResultSet rows = findItemInfo.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException(
              "No verified inventory tab for item " + itemInventoryTabId);
        }

        number = rows.getInt(1);
      }
    }

    return number;
  }

  private static int mergeCashStorageStacks(
      Connection connection,
      long claimToInventoryId,
      int currentItemInventoryTab,
      long identifier,
      String text,
      int currentCapacity,
      int currentMaxStack,
      int currentNumber,
      ArrayList entries)
      throws Exception {
    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT slot_index,stack_count FROM character_inventory WHERE character_id=? AND"
                + " tab=? AND equipped=0 AND item_row_id=? AND item_id=? AND slot_index>=0"
                + " AND slot_index<? AND stack_count<? ORDER BY slot_index")) {
      findCharacterInventory.setLong(1, claimToInventoryId);
      findCharacterInventory.setInt(2, currentItemInventoryTab);
      findCharacterInventory.setLong(3, identifier);
      findCharacterInventory.setString(4, text);
      findCharacterInventory.setInt(5, currentCapacity);
      findCharacterInventory.setInt(6, currentMaxStack);
      ArrayList currentEntries = new ArrayList();

      try (ResultSet currentRows = findCharacterInventory.executeQuery()) {
        while (currentRows.next()) {
          currentEntries.add(new int[] {currentRows.getInt(1), currentRows.getInt(2)});
        }
      }

      for (int[] numbers : (java.lang.Iterable<int[]>) (java.lang.Iterable<?>) (currentEntries)) {
        if (currentNumber == 0) {
          break;
        }

        int localNumber = Math.min(currentNumber, currentMaxStack - numbers[1]);
        FeatureDb.InvRow invRow =
            inventoryAt(connection, claimToInventoryId, currentItemInventoryTab, numbers[0]);

        try (PreparedStatement updateCharacterInventory =
            connection.prepareStatement(
                "UPDATE character_inventory SET stack_count=? WHERE id=?")) {
          updateCharacterInventory.setInt(1, numbers[1] + localNumber);
          updateCharacterInventory.setLong(2, invRow.id());
          updateCharacterInventory.executeUpdate();
        }

        entries.add(
            new FeatureDb.InventoryChange(
                inventoryAt(connection, claimToInventoryId, currentItemInventoryTab, numbers[0]),
                localNumber));
        currentNumber -= localNumber;
      }
    }
    return currentNumber;
  }

  private void insertCashStorageStack(
      Connection connection,
      long claimToInventoryId,
      int currentItemInventoryTab,
      long identifier,
      String text,
      int number2,
      int number3)
      throws Exception {
    try (PreparedStatement insertCharacterInventory =
        connection.prepareStatement(
            "INSERT INTO"
                + " character_inventory(character_id,slot_key,slot_index,item_serial,"
                + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,"
                + "equipped,tab)"
                + " SELECT"
                + " ?,?,?,?,0,i.Id,i.row_id,coalesce(nullif(i.Grade,''),'LOW'),"
                + "coalesce(CAST(i.EquipInfo_MaxDurability"
                + " AS REAL),100),?,0,? FROM ItemInfo i WHERE i.row_id=? AND i.Id=?")) {
      insertCharacterInventory.setLong(1, claimToInventoryId);
      insertCharacterInventory.setInt(2, SlotKey.of(number2));
      insertCharacterInventory.setInt(3, number2);
      insertCharacterInventory.setLong(4, this.nextSerial(connection));
      insertCharacterInventory.setInt(5, number3);
      insertCharacterInventory.setInt(6, currentItemInventoryTab);
      insertCharacterInventory.setLong(7, identifier);
      insertCharacterInventory.setString(8, text);
      if (insertCharacterInventory.executeUpdate() != 1) {
        throw new IllegalStateException("Unresolved cash item definition");
      }
    }
  }

  private boolean insertRemainingCashStorage(
      Connection connection,
      long claimToInventoryId,
      int currentItemInventoryTab,
      long identifier,
      String text,
      int currentCapacity,
      int currentMaxStack,
      int currentNumber,
      ArrayList entries)
      throws Exception {
    while (currentNumber > 0) {
      int number2 = -1;
      int number3 = 0;

      while (true) {
        if (number3 < currentCapacity) {
          if (inventoryAt(connection, claimToInventoryId, currentItemInventoryTab, number3)
              != null) {
            number3++;
            continue;
          }

          number2 = number3;
        }

        if (number2 < 0) {
          return false;
        }

        number3 = Math.min(currentNumber, currentMaxStack);

        insertCashStorageStack(
            connection,
            claimToInventoryId,
            currentItemInventoryTab,
            identifier,
            text,
            number2,
            number3);
        entries.add(
            new FeatureDb.InventoryChange(
                inventoryAt(connection, claimToInventoryId, currentItemInventoryTab, number2),
                number3));
        currentNumber -= number3;
        break;
      }
    }
    return true;
  }

  private List<InventoryChange> transferStorageStacks(
      Connection connection, long claimToInventoryId, long identifier, String text, int number)
      throws Exception {
    int currentItemInventoryTab = itemInventoryTab(connection, identifier);
    int currentCapacity =
        InventoryCapacityDao.capacity(connection, claimToInventoryId, currentItemInventoryTab);
    int currentMaxStack = this.maxStack(identifier);
    int currentNumber = number;
    var entries = new ArrayList<InventoryChange>();

    currentNumber =
        mergeCashStorageStacks(
            connection,
            claimToInventoryId,
            currentItemInventoryTab,
            identifier,
            text,
            currentCapacity,
            currentMaxStack,
            currentNumber,
            entries);
    if (!insertRemainingCashStorage(
        connection,
        claimToInventoryId,
        currentItemInventoryTab,
        identifier,
        text,
        currentCapacity,
        currentMaxStack,
        currentNumber,
        entries)) {
      return null;
    }
    return entries;
  }

  private FeatureDb.ClaimTransfer transferCashStorage(
      Connection connection,
      WriteTxn tx,
      long claimToInventoryId,
      long inputItemTabCache,
      int claimToInventoryIndex)
      throws Exception {
    long identifier;
    String text;
    String currentText;
    String localText;
    int number;
    try (PreparedStatement findCharacterCashStorage =
        connection.prepareStatement(
            "SELECT item_row_id,item_id,stack_count,status,tab FROM character_cash_storage"
                + " WHERE id=? AND character_id=?")) {
      findCharacterCashStorage.setLong(1, inputItemTabCache);
      findCharacterCashStorage.setLong(2, claimToInventoryId);

      try (ResultSet rows = findCharacterCashStorage.executeQuery()) {
        if (!rows.next()) {
          tx.rollback();
          return new FeatureDb.ClaimTransfer("NO_ITEM", List.of());
        }

        identifier = rows.getLong(1);
        text = rows.getString(2);
        number = rows.getInt(3);
        currentText = rows.getString(4);
        localText = rows.getString(5);
      }
    }

    if (!"STORED".equals(currentText)) {
      tx.rollback();
      return new FeatureDb.ClaimTransfer("ALREADY_RECEIVE", List.of());
    }

    String text2 =
        switch (claimToInventoryIndex) {
          case 1 -> "ACCOUNT";
          case 2 -> "PLAYER";
          case 3 -> "EVENT";
          default -> "";
        };

    String text3 =
        localText != null && !localText.isBlank() && !"PURCHASE".equals(localText)
            ? localText
            : "ACCOUNT";
    if (!text2.equals(text3)) {
      tx.rollback();
      return new FeatureDb.ClaimTransfer("NO_ITEM", List.of());
    }

    if (number <= 0) {
      throw new IllegalStateException("Invalid storage quantity");
    }

    var entries = transferStorageStacks(connection, claimToInventoryId, identifier, text, number);
    if (entries == null) {
      tx.rollback();
      return new FeatureDb.ClaimTransfer("INVENTORY_FULL", List.of());
    }
    try (PreparedStatement updateCharacterCashStorage =
        connection.prepareStatement(
            "UPDATE character_cash_storage SET status='CLAIMED',claimed_at=CURRENT_TIMESTAMP"
                + " WHERE id=? AND character_id=? AND status='STORED'")) {
      updateCharacterCashStorage.setLong(1, inputItemTabCache);
      updateCharacterCashStorage.setLong(2, claimToInventoryId);
      if (updateCharacterCashStorage.executeUpdate() != 1) {
        throw new IllegalStateException("Storage claim changed during transfer");
      }
    }

    tx.commit();
    return new FeatureDb.ClaimTransfer("OK", List.copyOf(entries));
  }

  public FeatureDb.ClaimTransfer claimToInventory(
      long claimToInventoryId, long inputItemTabCache, int claimToInventoryIndex) {
    try (Connection connection = this.db.open();
        org.jfzr.feature.WriteTxn tx = new org.jfzr.feature.WriteTxn(connection)) {
      return transferCashStorage(
          connection, tx, claimToInventoryId, inputItemTabCache, claimToInventoryIndex);
    } catch (Exception localFailure) {
      throw new IllegalStateException("Storage inventory transfer failed", localFailure);
    }
  }

  public String itemTab(long itemTabId) {
    if (this.itemTabCache == null) {
      HashMap lookup = new HashMap();

      try (Connection connection = this.db.open();
          Statement statement = connection.createStatement();
          ResultSet rows = statement.executeQuery("SELECT row_id, InventoryTab FROM ItemInfo"); ) {
        while (rows.next()) {
          lookup.put(rows.getLong(1), rows.getString(2));
        }
      } catch (Exception currentFailure) {
        log.warn(
            "[inventory] \u88c5\u8f7d InventoryTab \u5931\u8d25: {}", currentFailure.getMessage());
      }

      this.itemTabCache = lookup;
    }

    return this.itemTabCache.get(itemTabId);
  }

  public List<FeatureDb.InvRow> inventory(long inventoryId) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterInventory =
              connection.prepareStatement(
                  "SELECT id, slot_index, tab, item_row_id, item_id, stack_count, equipped,"
                      + " option_choice FROM character_inventory WHERE character_id=? ORDER BY"
                      + " slot_index"); ) {
        findCharacterInventory.setLong(1, inventoryId);

        try (ResultSet rows = findCharacterInventory.executeQuery()) {
          while (rows.next()) {
            entries.add(
                new FeatureDb.InvRow(
                    rows.getLong("id"),
                    rows.getInt("slot_index"),
                    rows.getInt("tab"),
                    rows.getLong("item_row_id"),
                    rows.getString("item_id"),
                    rows.getInt("stack_count"),
                    rows.getInt("equipped") != 0,
                    rows.getString("option_choice")));
          }
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u8bfb\u53d6\u80cc\u5305\u5931\u8d25", currentFailure);
    }
  }

  public int usedSlots(long usedSlotsId) {
    try {
      int number;
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterInventory =
              connection.prepareStatement(
                  "SELECT count(*) FROM character_inventory WHERE character_id=? AND slot_index >="
                      + " 0"); ) {
        findCharacterInventory.setLong(1, usedSlotsId);

        try (ResultSet rows = findCharacterInventory.executeQuery()) {
          number = rows.next() ? rows.getInt(1) : 0;
        }
      }

      return number;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u7edf\u8ba1\u80cc\u5305\u5931\u8d25", currentFailure);
    }
  }

  public int maxStack(long maxStackId) {
    try {
      int number;
      try (Connection connection = this.db.open();
          PreparedStatement findItemInfo =
              connection.prepareStatement("SELECT MaxStackCount FROM ItemInfo WHERE row_id=?"); ) {
        findItemInfo.setLong(1, maxStackId);

        try (ResultSet rows = findItemInfo.executeQuery()) {
          if (!rows.next()) {
            return 1;
          }

          int currentNumber = rows.getInt(1);
          number = currentNumber <= 1 ? 1 : currentNumber;
        }
      }

      return number;
    } catch (Exception currentFailure) {
      return 1;
    }
  }

  public int addInventory(
      long addInventoryId,
      long inputAddInventoryId,
      String addInventoryKey,
      int addInventoryIndex) {
    return this.addInventory(
        addInventoryId, inputAddInventoryId, addInventoryKey, addInventoryIndex, -1);
  }

  private static List<long[]> collectPartialStacks(
      Connection connection, long cid, long row, String item, int tab, int cap)
      throws java.sql.SQLException {
    // Materialize IDs before issuing updates. A cursor over a changing stack-count index is
    // unstable.
    var stacks = new java.util.ArrayList<long[]>();
    if (cap > 1) {
      try (var findCharacterInventory =
          connection.prepareStatement(
              "SELECT id,stack_count FROM character_inventory WHERE character_id=? AND"
                  + " item_row_id=? AND item_id=? AND tab=? AND equipped=0 AND slot_index>=0 AND"
                  + " stack_count<? ORDER BY slot_index")) {
        findCharacterInventory.setLong(1, cid);
        findCharacterInventory.setLong(2, row);
        findCharacterInventory.setString(3, item);
        findCharacterInventory.setInt(4, tab);
        findCharacterInventory.setInt(5, cap);
        try (var rows = findCharacterInventory.executeQuery()) {
          while (rows.next()) {
            stacks.add(new long[] {rows.getLong(1), rows.getInt(2)});
          }
        }
      }
    }
    return stacks;
  }

  private static int extendPartialStacks(
      Connection connection, long cid, int cap, int remaining, List<long[]> stacks)
      throws java.sql.SQLException {
    try (var updateCharacterInventory =
        connection.prepareStatement(
            "UPDATE character_inventory SET stack_count=stack_count+? WHERE id=? AND character_id=?"
                + " AND equipped=0")) {
      for (long[] stack : stacks) {
        if (remaining == 0) {
          break;
        }
        int add = Math.min(remaining, cap - (int) stack[1]);
        updateCharacterInventory.setInt(1, add);
        updateCharacterInventory.setLong(2, stack[0]);
        updateCharacterInventory.setLong(3, cid);
        if (updateCharacterInventory.executeUpdate() != 1) {
          throw new java.sql.SQLException("Stack changed");
        }
        remaining -= add;
      }
    }
    return remaining;
  }

  public int addInventory(long cid, long row, String item, int count, int requestedTab) {
    if (count <= 0) {
      throw new IllegalArgumentException("Item count must be positive");
    }

    int cap = Math.max(1, maxStack(row));
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      int tab = itemInventoryTab(connection, row);
      if (requestedTab >= 0 && tab != requestedTab) {
        throw new IllegalArgumentException("Inventory tab mismatch");
      }

      int remaining = count, firstNew = -1;
      var stacks = collectPartialStacks(connection, cid, row, item, tab, cap);
      remaining = extendPartialStacks(connection, cid, cap, remaining, stacks);
      try (var insertCharacterInventory =
          connection.prepareStatement(
              "INSERT INTO"
                  + " character_inventory(character_id,slot_key,slot_index,item_serial,"
                  + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,"
                  + "equipped,tab)"
                  + " SELECT"
                  + " ?,?,?,?,0,i.Id,i.row_id,coalesce(i.Grade,'LOW'),coalesce(CAST(i.EquipInfo_MaxDurability"
                  + " AS REAL),100),?,0,? FROM ItemInfo i WHERE i.row_id=? AND i.Id=?")) {
        while (remaining > 0) {
          int slot = freeSlot(connection, cid, tab);
          if (slot < 0) {
            return -1;
          }
          int add = Math.min(remaining, cap);
          insertCharacterInventory.setLong(1, cid);
          insertCharacterInventory.setInt(2, SlotKey.of(slot));
          insertCharacterInventory.setInt(3, slot);
          insertCharacterInventory.setLong(4, nextSerial(connection));
          insertCharacterInventory.setInt(5, add);
          insertCharacterInventory.setInt(6, tab);
          insertCharacterInventory.setLong(7, row);
          insertCharacterInventory.setString(8, item);
          if (insertCharacterInventory.executeUpdate() != 1) {
            throw new IllegalArgumentException("Missing item definition");
          }
          if (firstNew < 0) {
            firstNew = slot;
          }
          remaining -= add;
        }
      }
      tx.commit();
      return firstNew; // preserve historical -1 for a stack-only credit
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Add inventory atomically", currentFailure);
    }
  }

  private int freeSlot(Connection connection, long freeSlotId, int freeSlotIndex) throws Exception {
    boolean[] booleanArray =
        new boolean[InventoryCapacityDao.capacity(connection, freeSlotId, freeSlotIndex)];

    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND"
                + " equipped=0 AND slot_index >= 0")) {
      findCharacterInventory.setLong(1, freeSlotId);
      findCharacterInventory.setInt(2, freeSlotIndex);

      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        while (rows.next()) {
          int number = rows.getInt(1);
          if (number >= 0 && number < booleanArray.length) {
            booleanArray[number] = true;
          }
        }
      }
    }

    for (int currentIndex = 0; currentIndex < booleanArray.length; currentIndex++) {
      if (!booleanArray[currentIndex]) {
        return currentIndex;
      }
    }

    return -1;
  }

  private long nextSerial(Connection connection) throws Exception {
    long identifier;
    try (Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "SELECT COALESCE(MAX(item_serial), 100000) + 1 FROM character_inventory"); ) {
      identifier = rows.next() ? rows.getLong(1) : 100001L;
    }

    return identifier;
  }

  public void setOptionChoice(long setOptionChoiceId, String setOptionChoiceKey) {
    try {
      try (Connection connection = this.db.open();
          PreparedStatement updateCharacterInventory =
              connection.prepareStatement(
                  "UPDATE character_inventory SET option_choice=? WHERE id=? AND (option_choice IS"
                      + " NULL OR option_choice='')"); ) {
        updateCharacterInventory.setString(1, setOptionChoiceKey);
        updateCharacterInventory.setLong(2, setOptionChoiceId);
        updateCharacterInventory.executeUpdate();
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u5199\u5165\u65f6\u88c5\u5c5e\u6027\u9009\u62e9\u5931\u8d25", currentFailure);
    }
  }

  public FeatureDb.Vip vip(long vipId) {
    try (Connection connection = this.db.open();
        PreparedStatement findAccountVip =
            connection.prepareStatement(
                "SELECT account_id, vip_point, vip_step, last_daily_grant, membership_expire FROM"
                    + " account_vip WHERE account_id=?"); ) {
      findAccountVip.setLong(1, vipId);

      try (ResultSet rows = findAccountVip.executeQuery()) {
        return rows.next()
            ? new FeatureDb.Vip(
                rows.getLong(1),
                rows.getLong(2),
                rows.getInt(3),
                rows.getString(4),
                rows.getString(5))
            : new FeatureDb.Vip(vipId, 0L, 1, null, null);
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u8bfb\u53d6 VIP \u5931\u8d25", currentFailure);
    }
  }

  public void saveVip(FeatureDb.Vip inputVip) {
    try {
      try (Connection connection = this.db.open();
          PreparedStatement insertAccountVip =
              connection.prepareStatement(
                  "INSERT INTO account_vip(account_id, vip_point, vip_step, last_daily_grant,"
                      + " membership_expire, updated_at) VALUES(?,?,?,?,?, CURRENT_TIMESTAMP) ON"
                      + " CONFLICT(account_id) DO UPDATE SET vip_point=excluded.vip_point,"
                      + " vip_step=excluded.vip_step, last_daily_grant=excluded.last_daily_grant,"
                      + " membership_expire=excluded.membership_expire,"
                      + " updated_at=CURRENT_TIMESTAMP"); ) {
        insertAccountVip.setLong(1, inputVip.accountId());
        insertAccountVip.setLong(2, inputVip.point());
        insertAccountVip.setInt(3, inputVip.step());
        insertAccountVip.setString(4, inputVip.lastDaily());
        insertAccountVip.setString(5, inputVip.membershipExpire());
        insertAccountVip.executeUpdate();
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u4fdd\u5b58 VIP \u5931\u8d25", currentFailure);
    }
  }

  public String[] vipRuleFor(long vipRuleForId) {
    try (Connection connection = this.db.open();
        PreparedStatement findVipLevelRule =
            connection.prepareStatement(
                "SELECT level, tier, sub FROM vip_level_rule WHERE min_point <= ? ORDER BY"
                    + " min_point DESC LIMIT 1"); ) {
      findVipLevelRule.setLong(1, vipRuleForId);

      try (ResultSet rows = findVipLevelRule.executeQuery()) {
        return rows.next()
            ? new String[] {rows.getString(1), rows.getString(2), rows.getString(3)}
            : new String[] {"1", "BRONZE", "1"};
      }
    } catch (Exception currentFailure) {
      log.warn(
          "[feature] \u8bfb\u53d6 VIP \u89c4\u5219\u5931\u8d25: {}", currentFailure.getMessage());
      return new String[] {"1", "BRONZE", "1"};
    }
  }

  public boolean rewardGranted(long rewardGrantedId, int rewardGrantedIndex) {
    try {
      boolean enabled;
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterVipReward =
              connection.prepareStatement(
                  "SELECT 1 FROM character_vip_reward WHERE character_id=? AND step=?"); ) {
        findCharacterVipReward.setLong(1, rewardGrantedId);
        findCharacterVipReward.setInt(2, rewardGrantedIndex);

        try (ResultSet rows = findCharacterVipReward.executeQuery()) {
          enabled = rows.next();
        }
      }

      return enabled;
    } catch (Exception currentFailure) {
      return false;
    }
  }

  public void markReward(long markRewardId, int markRewardIndex) {
    try {
      try (Connection connection = this.db.open();
          PreparedStatement insertCharacterVipReward =
              connection.prepareStatement(
                  "INSERT OR IGNORE INTO character_vip_reward(character_id, step) VALUES(?,?)"); ) {
        insertCharacterVipReward.setLong(1, markRewardId);
        insertCharacterVipReward.setInt(2, markRewardIndex);
        insertCharacterVipReward.executeUpdate();
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u767b\u8bb0 VIP \u5956\u52b1\u5931\u8d25", currentFailure);
    }
  }

  public void logPurchase(
      long logPurchaseId,
      long inputLogPurchaseId,
      String logPurchaseKey,
      int logPurchaseIndex,
      int inputLogPurchaseIndex,
      String inputLogPurchaseKey) {
    try (Connection connection = this.db.open();
        PreparedStatement insertCashPurchaseLog =
            connection.prepareStatement(
                "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point,"
                    + " cash_point_after, result) VALUES(?,?,?,?,?,?)"); ) {
      insertCashPurchaseLog.setLong(1, logPurchaseId);
      insertCashPurchaseLog.setLong(2, inputLogPurchaseId);
      insertCashPurchaseLog.setString(3, logPurchaseKey);
      insertCashPurchaseLog.setInt(4, logPurchaseIndex);
      insertCashPurchaseLog.setInt(5, inputLogPurchaseIndex);
      insertCashPurchaseLog.setString(6, inputLogPurchaseKey);
      insertCashPurchaseLog.executeUpdate();
    } catch (Exception currentFailure) {
      log.warn(
          "[feature] \u8d2d\u4e70\u65e5\u5fd7\u5199\u5165\u5931\u8d25: {}",
          currentFailure.getMessage());
    }
  }

  public static record ClaimTransfer(String code, List<FeatureDb.InventoryChange> changes) {
    public boolean ok() {
      return "OK".equals(this.code);
    }
  }

  public static record InvRow(
      long id,
      int slot,
      int tab,
      long itemRowId,
      String itemId,
      int count,
      boolean equipped,
      String optionChoice) {}

  public static record InventoryChange(FeatureDb.InvRow item, int added) {}

  public static record Product(
      long id,
      String productId,
      long itemRowId,
      String itemId,
      String category,
      String subCategory,
      int price,
      int onShelf,
      int limit,
      int featured,
      String memo,
      long oidProduct,
      String productName,
      int itemCount,
      int usableClass,
      int discountPrice,
      int categoryId,
      int expireProduct,
      int kpointLimit,
      int accountMaxQuantity,
      int purchaseInterval,
      String salePeriodStart,
      String salePeriodEnd,
      int isRefundable,
      int isPresentable,
      int isCashUsable,
      int isKPointUsable,
      int isMileageUsable,
      int isGoldUsable,
      int isRelationSortDesc,
      int productType,
      int productTag,
      int limitProductCount,
      int soldCount,
      int orderCategory,
      String limitWeek,
      String limitTime,
      int isBuyableVip) {}

  public static record SlotMove(
      FeatureDb.InvRow beforeSource,
      FeatureDb.InvRow beforeTarget,
      FeatureDb.InvRow source,
      FeatureDb.InvRow target) {}

  public static record StorageRow(
      long id,
      long itemRowId,
      String itemId,
      String status,
      String at,
      String tab,
      int slotIndex,
      int stackCount) {}

  public static record Vip(
      long accountId, long point, int step, String lastDaily, String membershipExpire) {}
}
