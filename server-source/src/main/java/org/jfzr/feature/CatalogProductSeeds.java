// 【职责】从原目录库填充商城商品及真实价格、会员和标签。
// 【上下游】由 FeatureSchema 在原有 SQLite 事务中使用。
// 【不变量】不跨连接提交或改动原职业、数值与玩家资产。
// 【复核】比较空库、重复启动与中间行改变后的结果。
package org.jfzr.feature;

import static org.jfzr.feature.FeatureSchema.log;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

final class CatalogProductSeeds {
  private static final String DEV_OVERRIDES_PROP = "jfzr.catalog.allowDevOverrides";

  private CatalogProductSeeds() {}

  static boolean allowDevOverrides() {
    return Boolean.getBoolean(DEV_OVERRIDES_PROP);
  }

  private static boolean shouldSeedSkeletonInProd(Connection connection, String source)
      throws Exception {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT 1 FROM cash_product WHERE source = ? OR on_shelf = 1 OR source NOT IN"
                + " ('CashOptionTable', 'CashConsume', 'ItemPackage', 'Accessory') LIMIT 1")) {
      statement.setString(1, source);
      try (ResultSet rows = statement.executeQuery()) {
        return !rows.next();
      }
    }
  }

  private static int resolveSeedOnShelf(Connection connection, String source, String methodName)
      throws Exception {
    if (allowDevOverrides()) {
      log.warn(
          "[feature] 已启用开发覆盖开关 -D{}=true，{} 将以 on_shelf=1 写入",
          DEV_OVERRIDES_PROP,
          methodName);
      return 1;
    }
    if (!shouldSeedSkeletonInProd(connection, source)) {
      log.info(
          "[feature] 生产安全模式跳过既有目录低价回退播种（{}），如需调试请设置 -D{}=true",
          methodName,
          DEV_OVERRIDES_PROP);
      return -1;
    }
    return 0;
  }

  static void applyCashOnlyUsable(Connection connection) throws Exception {
    if (!allowDevOverrides()) {
      log.info(
          "[feature] 跳过全表强制点券支付覆写（applyCashOnlyUsable），如需调试请设置 -D{}=true",
          DEV_OVERRIDES_PROP);
      return;
    }
    log.warn(
        "[feature] 已启用开发覆盖开关 -D{}=true，执行全表强制点券支付覆写（applyCashOnlyUsable）",
        DEV_OVERRIDES_PROP);
    try (Statement statement = connection.createStatement()) {
      int executeUpdate =
          statement.executeUpdate(
              "UPDATE cash_product SET is_kpoint_usable = 0, is_cash_usable = 1 WHERE"
                  + " is_kpoint_usable <> 0 OR is_cash_usable <> 1");
      if (executeUpdate > 0) {
        log.info(
            "[feature]"
                + " \u5546\u54c1\u6539\u4e3a\u4ec5\u70b9\u5238\u53ef\u7528\uff08is_kpoint_usable=0,"
                + " is_cash_usable=1\uff09\uff1a{} \u884c",
            executeUpdate);
      }
    }
  }

  static void applyCashProductType(Connection connection) throws Exception {
    boolean devOverrides = allowDevOverrides();
    String sql;
    if (devOverrides) {
      log.warn(
          "[feature] 已启用开发覆盖开关 -D{}=true，执行全表强制点券商品类型覆写（applyCashProductType）",
          DEV_OVERRIDES_PROP);
      sql = "UPDATE cash_product SET product_type = 1 WHERE product_type IS NULL OR product_type <> 1";
    } else {
      sql = "UPDATE cash_product SET product_type = 1 WHERE product_type IS NULL OR product_type = 0";
    }
    try (Statement statement = connection.createStatement()) {
      int executeUpdate = statement.executeUpdate(sql);
      if (executeUpdate > 0) {
        log.info(
            "[feature]"
                + " \u5546\u54c1\u5e01\u79cd\u7f6e\u4e3a\u70b9\u5238\u5546\u57ce\uff08product_type=1"
                + " CASH_SHOP\uff09\uff1a{} \u884c",
            executeUpdate);
      }
    }
  }

  static void applyProductTagNew(Connection connection) throws Exception {
    try (Statement statement = connection.createStatement()) {
      int executeUpdate =
          statement.executeUpdate(
              "UPDATE cash_product SET product_tag = 0 WHERE product_tag <> 0");
      if (executeUpdate > 0) {
        log.info(
            "[feature] \u5546\u54c1 ProductTag \u7f6e"
                + " NONE(0)\uff08\u7528\u6237\u53e3\u5f84\uff1a\u7531\u201c\u65b0\u54c1"
                + "\u201d\u6539\u4e3a\u201c\u6240\u6709\u5546\u54c1\u201d\uff09\uff1a{}"
                + " \u884c",
            executeUpdate);
      }
    }
  }

  static void applyUserSalePolicy(Connection connection) throws Exception {
    if (!allowDevOverrides()) {
      log.info(
          "[feature] 跳过全表改价与限购覆写（applyUserSalePolicy），如需调试请设置 -D{}=true",
          DEV_OVERRIDES_PROP);
      return;
    }
    log.warn(
        "[feature] 已启用开发覆盖开关 -D{}=true，执行全表改价与限购覆写（applyUserSalePolicy）",
        DEV_OVERRIDES_PROP);
    try (Statement statement = connection.createStatement()) {
      int executeUpdate =
          statement.executeUpdate(
              "UPDATE cash_product SET price_point = 90, discount_price = 90 WHERE price_point <>"
                  + " 90 OR discount_price <> 90");
      int currentExecuteUpdate =
          statement.executeUpdate(
              "UPDATE cash_product SET purchase_limit = 9999 WHERE purchase_limit <> 9999");
      int localExecuteUpdate =
          statement.executeUpdate(
              "UPDATE cash_product SET sale_period_start = '', sale_period_end = '' WHERE"
                  + " sale_period_start <> '' OR sale_period_end <> ''");
      if (executeUpdate + currentExecuteUpdate + localExecuteUpdate > 0) {
        log.info(
            "[feature]"
                + " \u5546\u54c1\u552e\u5356\u53e3\u5f84\uff1aPrice=DiscountPrice=90\uff08"
                + "\u5361\u7247\u4ef7\u683c\u53d6"
                + " DiscountPrice\uff0c\u89c1 SlotController:1229\uff09{} \u884c / \u9650\u8d2d9999"
                + " {} \u884c / \u6e05\u552e\u5356\u671f {} \u884c",
            new Object[] {executeUpdate, currentExecuteUpdate, localExecuteUpdate});
      }
    }
  }

  static void fillOidProduct(Connection connection) throws Exception {
    try (Statement statement = connection.createStatement()) {
      int executeUpdate =
          statement.executeUpdate(
              "UPDATE cash_product SET oid_product = id WHERE oid_product = 0");
      if (executeUpdate > 0) {
        log.info(
            "[feature] cash_product.oid_product \u5df2\u8d4b\u503c {}"
                + " \u884c\uff08=id\uff0c\u81ea\u6d3d\u53e3\u5f84\uff09",
            executeUpdate);
      }
    }
  }

  static void fillProductName(Connection connection) throws Exception {
    try (Statement statement = connection.createStatement()) {
      int executeUpdate =
          statement.executeUpdate(
              "UPDATE cash_product SET product_name = COALESCE((SELECT Name_cn FROM ItemInfo WHERE"
                  + " ItemInfo.row_id = cash_product.item_row_id), '') WHERE product_name IS NULL"
                  + " OR product_name = ''");
      if (executeUpdate > 0) {
        log.info(
            "[feature] cash_product.product_name \u5df2\u56de\u586b {}"
                + " \u884c\uff08ItemInfo.Name_cn\uff09",
            executeUpdate);
      }
    }
  }

  static void seedConsumeProducts(Connection connection) throws Exception {
    int onShelf = resolveSeedOnShelf(connection, "CashConsume", "seedConsumeProducts");
    if (onShelf < 0) {
      return;
    }
    try (Statement statement = connection.createStatement()) {
      int changedRows =
          statement.executeUpdate(
              "INSERT OR IGNORE INTO cash_product(product_id, source, item_row_id, item_id,"
                  + " category, sub_category, price_point, on_shelf, purchase_limit, featured,"
                  + " memo, sort, category_id, product_tag) SELECT i.Id, 'CashConsume', i.row_id,"
                  + " i.Id, 'CONSUME', '', 90, "
                  + onShelf
                  + ", 9999, 0, '', i.row_id, 102, 0 FROM ItemInfo i"
                  + " WHERE i.src_file LIKE '%CashConsume%' AND i.Id IS NOT NULL");
      if (changedRows > 0) {
        log.info(
            "[feature] \u6d88\u8017\u54c1\u5546\u54c1\u5165\u5e93\uff1a{}"
                + " \u884c\uff08category_id=102 CONSUME, on_shelf={}\uff09",
            changedRows,
            onShelf);
      }
    }
  }

  static void seedPackageProducts(Connection connection) throws Exception {
    boolean devOverrides = allowDevOverrides();
    int onShelf = resolveSeedOnShelf(connection, "ItemPackage", "seedPackageProducts");
    try (Statement statement = connection.createStatement()) {
      int changedRows = 0;
      if (onShelf >= 0) {
        changedRows =
            statement.executeUpdate(
                "INSERT OR IGNORE INTO cash_product(product_id, source, item_row_id, item_id,"
                    + " category, sub_category, price_point, on_shelf, purchase_limit, featured,"
                    + " memo, sort, category_id, product_tag) SELECT t.Id, 'ItemPackage', t.row_id,"
                    + " t.Id, 'PACKAGE', '', 90, "
                    + onShelf
                    + ", 9999, 0, '', t.row_id, CASE WHEN t.Id LIKE"
                    + " '%SET%' THEN 11 ELSE 202 END, 0 FROM ItemPackageInfo p JOIN ItemInfo t ON"
                    + " t.Id = p.Id WHERE t.Id IS NOT NULL GROUP BY t.Id");
      }
      String setFilter =
          devOverrides
              ? "WHERE product_id IN (SELECT Id FROM ItemPackageInfo WHERE Id LIKE '%SET%')"
              : "WHERE category_id = 0 AND product_id IN (SELECT Id FROM ItemPackageInfo WHERE Id"
                  + " LIKE '%SET%')";
      String pkgFilter =
          devOverrides
              ? "WHERE source = 'ItemPackage' AND category_id <> 11"
              : "WHERE source = 'ItemPackage' AND category_id = 0";
      int executeUpdate =
          statement.executeUpdate("UPDATE cash_product SET category_id = 11 " + setFilter);
      int currentExecuteUpdate =
          statement.executeUpdate("UPDATE cash_product SET category_id = 202 " + pkgFilter);
      if (changedRows > 0 || executeUpdate > 0 || currentExecuteUpdate > 0) {
        log.info(
            "[feature] \u793c\u5305/\u5957\u88c5\uff1a\u65b0\u589e {} \u884c\uff1b\u5957\u88c5(11)"
                + " \u91cd\u5224 {} \u884c\uff1b\u793c\u5305(202) \u91cd\u5224 {} \u884c",
            new Object[] {changedRows, executeUpdate, currentExecuteUpdate});
      }
    }
  }

  static void seedAccessoryProducts(Connection connection) throws Exception {
    int onShelf = resolveSeedOnShelf(connection, "Accessory", "seedAccessoryProducts");
    if (onShelf < 0) {
      return;
    }
    try (Statement statement = connection.createStatement()) {
      int changedRows =
          statement.executeUpdate(
              "INSERT OR IGNORE INTO cash_product(product_id, source, item_row_id, item_id,"
                  + " category, sub_category, price_point, on_shelf, purchase_limit, featured,"
                  + " memo, sort, category_id, product_tag) SELECT i.Id, 'Accessory', i.row_id,"
                  + " i.Id, 'ACCESSORY', i.EquipInfo_EquipPart, 90, "
                  + onShelf
                  + ", 9999, 0, '', i.row_id, 12, 0"
                  + " FROM ItemInfo i WHERE i.EquipInfo_EquipPart IN"
                  + " ('FINGER','EAR','NECK','BELTACC') AND i.Id IS NOT NULL GROUP BY i.Id");
      if (changedRows > 0) {
        log.info(
            "[feature] \u9970\u54c1\u5546\u54c1\u5165\u5e93\uff1a{} \u884c\uff08category_id=12"
                + " ACC, on_shelf={}\uff09",
            changedRows,
            onShelf);
      }
    }
  }

  static void seedNewFlag(Connection connection) throws Exception {
    try (Statement statement = connection.createStatement()) {
      int executeUpdate =
          statement.executeUpdate(
              "UPDATE cash_product SET is_new = 1 WHERE id IN (SELECT id FROM cash_product ORDER BY"
                  + " id DESC LIMIT 50)");
      if (executeUpdate > 0) {
        log.info(
            "[feature] \u65b0\u54c1\u6807\u8bb0 is_new\uff1a\u9ed8\u8ba4\u6807\u8bb0\u6700\u65b0 {}"
                + " \u4ef6\uff08\u53ef\u7531\u5e93\u8c03\u6574\uff09",
            executeUpdate);
      }
    }
  }

  static void seedProducts(Connection connection) throws Exception {
    int onShelf = resolveSeedOnShelf(connection, "CashOptionTable", "seedProducts");
    if (onShelf < 0) {
      return;
    }
    String text =
        "INSERT OR IGNORE INTO cash_product(product_id, source, cash_option_id, item_row_id,"
            + " item_id, category, sub_category, price_point, on_shelf, purchase_limit, featured,"
            + " memo, sort) SELECT c.Id, 'CashOptionTable', c.CashOptionId, c.Item_row_id, i.Id,"
            + " 'AVATAR', CASE   WHEN c.CashOptionId LIKE 'AvatarHEAD%' THEN 'HEAD'   WHEN"
            + " c.CashOptionId LIKE 'AvatarFACE%' THEN 'FACE'   WHEN c.CashOptionId LIKE"
            + " 'AvatarUPPERACC%' THEN 'UPPERACC'   WHEN c.CashOptionId LIKE 'AvatarUPPER%' THEN"
            + " 'TOP'   WHEN c.CashOptionId LIKE 'AvatarLOWERACC%' THEN 'UPPERACC'   WHEN"
            + " c.CashOptionId LIKE 'AvatarLOWER%' THEN 'LOWER'   WHEN c.CashOptionId LIKE"
            + " 'AvatarHAND%' THEN 'HANDS'   WHEN c.CashOptionId LIKE 'AvatarFOOT%' THEN 'SHOES'  "
            + " WHEN c.CashOptionId LIKE 'AvatarBACK%' THEN 'BACK'   ELSE '' END, 1, "
            + onShelf
            + ", 0, 0, '',"
            + " c.row_id FROM CashOptionTable c JOIN ItemInfo i ON i.row_id = c.Item_row_id WHERE"
            + " c.Item_row_id > 0";

    try (Statement statement = connection.createStatement()) {
      int executeUpdate = statement.executeUpdate(text);
      if (executeUpdate > 0) {
        log.info(
            "[feature] \u5546\u54c1\u79cd\u5b50\u5bfc\u5165 {}"
                + " \u6761\uff08\u6e90\uff1aCashOptionTable, on_shelf={}\uff09",
            executeUpdate,
            onShelf);
      }
    }
  }

  static void seedGenericProduct(Connection connection) throws Exception {
    if (!allowDevOverrides()) {
      try (Statement statement = connection.createStatement()) {
        int offShelf =
            statement.executeUpdate(
                "UPDATE cash_product SET on_shelf = 0 WHERE source = 'GenericTest' AND on_shelf"
                    + " <> 0");
        if (offShelf > 0) {
          log.info("[feature] 生产安全模式已自动下架历史 GenericTest 测试商品：{} 行", offShelf);
        }
      }
      return;
    }
    log.warn(
        "[feature] 已启用开发覆盖开关 -D{}=true，允许播种 GenericTest 测试商品",
        DEV_OVERRIDES_PROP);
    try (Statement statement = connection.createStatement()) {
      int changedRows =
          statement.executeUpdate(
              "INSERT OR IGNORE INTO cash_product(product_id, source, item_row_id, item_id,"
                  + " category, sub_category, price_point, on_shelf, purchase_limit, featured,"
                  + " memo, sort, category_id, product_tag) SELECT i.Id, 'GenericTest', i.row_id,"
                  + " i.Id, 'CONSUME', '', 1, 1, 9999, 0, '', i.row_id, 101, 4 FROM ItemInfo i"
                  + " WHERE i.Name_cn LIKE '%\u9274\u5b9a%' AND i.Id IS NOT NULL ORDER BY i.row_id"
                  + " LIMIT 1");
      if (changedRows > 0) {
        log.info(
            "[feature] \u901a\u7528\u8bd5\u9a8c\u5546\u54c1\u5df2\u8865\u5165 cash_product\uff1a{}"
                + " \u884c\uff08ItemInfo \u540d\u79f0\u542b\u201c\u9274\u5b9a\u201d\uff09",
            changedRows);
      }
    }
  }

  static void markFeatured(Connection connection) throws Exception {
    String text =
        "UPDATE cash_product SET featured=1 WHERE id IN ( SELECT id FROM (  SELECT p.id,"
            + " ROW_NUMBER() OVER (PARTITION BY p.sub_category ORDER BY p.sort) rn  FROM"
            + " cash_product p JOIN ItemInfo i ON i.row_id = p.item_row_id  WHERE"
            + " p.category='AVATAR' AND p.sub_category <> '' AND i.Grade='LEGENDARY' ) WHERE rn <="
            + " 3)";

    try (Statement statement = connection.createStatement()) {
      int executeUpdate = statement.executeUpdate(text);
      if (executeUpdate > 0) {
        log.info("[feature] \u7cbe\u9009\u6807\u8bb0 {} \u4ef6", executeUpdate);
      }
    }
  }

  private static void offShelfLegacyTestMembership(Connection connection) throws Exception {
    try (Statement statement = connection.createStatement()) {
      int offShelf =
          statement.executeUpdate(
              "UPDATE cash_product SET on_shelf = 0 WHERE source = 'generated' AND category ="
                  + " 'MEMBERSHIP' AND price_point <= 1 AND on_shelf = 1");
      if (offShelf > 0) {
        log.info("[feature] 生产安全模式已自动下架历史低价会员占位商品：{} 行", offShelf);
      }
    }
  }

  static void seedMembership(Connection connection) throws Exception {
    boolean devOverrides = allowDevOverrides();
    if (!devOverrides) {
      offShelfLegacyTestMembership(connection);
    } else {
      log.warn(
          "[feature] 已启用开发覆盖开关 -D{}=true，会员种子将以 on_shelf=1 写入",
          DEV_OVERRIDES_PROP);
    }

    long identifier;
    String text;
    try (Statement statement = connection.createStatement();
        ResultSet currentRows =
            statement.executeQuery(
                "SELECT row_id, Id FROM ItemInfo WHERE Id='Cash_Contract_Membership_2Day'"
                    + " LIMIT 1"); ) {
      if (!currentRows.next()) {
        log.warn(
            "[feature] \u672a\u627e\u5230\u4f1a\u5458\u5238\u9053\u5177\uff0c\u8df3\u8fc7"
                + " MEMBERSHIP \u5546\u54c1\u79cd\u5b50");
        return;
      }

      identifier = currentRows.getLong(1);
      text = currentRows.getString(2);
    }

    insertMembershipPlaceholders(connection, identifier, text, devOverrides ? 1 : 0);
  }

  private static void insertMembershipPlaceholders(
      Connection connection, long identifier, String text, int onShelf) throws Exception {
    String[][] stringArray =
        new String[][] {
          {"JFZR_Membership_30D", "30"},
          {"JFZR_Membership_180D", "180"},
          {"JFZR_Membership_365D", "365"}
        };
    try (PreparedStatement insertCashProduct =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO cash_product(product_id, source, cash_option_id, item_row_id,"
                + " item_id, category, sub_category, price_point, on_shelf, purchase_limit,"
                + " featured, memo, sort) VALUES(?, 'generated', 'MemberShip', ?, ?, 'MEMBERSHIP',"
                + " 'MEMBERSHIP', 1, ?, 0, 0, ?, ?)")) {
      int sort = 900000;
      for (String[] parts : stringArray) {
        insertCashProduct.setString(1, parts[0]);
        insertCashProduct.setLong(2, identifier);
        insertCashProduct.setString(3, text);
        insertCashProduct.setInt(4, onShelf);
        insertCashProduct.setString(5, parts[1]);
        insertCashProduct.setInt(6, sort++);
        insertCashProduct.addBatch();
      }
      insertCashProduct.executeBatch();
    }
  }
}
