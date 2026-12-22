// 【模块职责】把本地已登记商品映射为商城目录，不发奖、不扣款。
// 【上游入口与下游输出】FeatureSchema 在新建或原件变化时调用；使用同一事务。
// 【线程模型与不变量】保持商品、节令和会员种子次序；不写商城购买记录。
// 【安全修改指南（供人类与轻量 AI 阅读）】与基线对比新空库首次迁移和二次跳过时的精确目录。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class CashCatalogSeed {
  private static final Logger log = LoggerFactory.getLogger(FeatureSchema.class);

  static void seedCatalog(Connection connection) throws Exception {
    seedProducts(connection);
    markFeatured(connection);
    seedGenericProduct(connection);
    seedConsumeProducts(connection);
    seedPackageProducts(connection);
    seedAccessoryProducts(connection);
    fillCategoryId(connection);
    fillProductName(connection);
    fillOidProduct(connection);
    applyUserSalePolicy(connection);
    applyProductTagNew(connection);
    CashShopCategories.seedShopCategories(connection);
    CashShopCategories.applyCategoryFromEquipPart(connection);
    CashShopCategories.seedGenericCategory(connection);
    CashShopCategories.seedPetCategory(connection);
    applyCashProductType(connection);
    applyCashOnlyUsable(connection);
    seedNewFlag(connection);
    seedMembership(connection);
  }

  private static void applyCashOnlyUsable(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      int executeUpdate =
          currentStatement.executeUpdate(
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

  private static void applyCashProductType(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      int executeUpdate =
          currentStatement.executeUpdate(
              "UPDATE cash_product SET product_type = 1 WHERE product_type <> 1");
      if (executeUpdate > 0) {
        log.info(
            "[feature]"
                + " \u5546\u54c1\u5e01\u79cd\u7f6e\u4e3a\u70b9\u5238\u5546\u57ce\uff08product_type=1"
                + " CASH_SHOP\uff09\uff1a{} \u884c",
            executeUpdate);
      }
    }
  }

  private static void applyGenericCategory(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      int executeUpdate =
          currentStatement.executeUpdate(
              "UPDATE cash_product SET category_id = 1, sub_category = '' WHERE category_id <> 1 OR"
                  + " sub_category <> ''");
      if (executeUpdate > 0) {
        log.info(
            "[feature] \u5546\u54c1\u7edf\u4e00\u4e3a\u901a\u7528\u5206\u7c7b\uff08category_id=101"
                + " UNTRADABLE\uff0csub_category \u6e05\u7a7a\uff09\uff1a{} \u884c",
            executeUpdate);
      }
    }
  }

  private static void applyProductTagNew(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      int executeUpdate =
          currentStatement.executeUpdate(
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

  private static void applyUserSalePolicy(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      int executeUpdate =
          currentStatement.executeUpdate(
              "UPDATE cash_product SET price_point = 90, discount_price = 90 WHERE price_point <>"
                  + " 90 OR discount_price <> 90");
      int currentExecuteUpdate =
          currentStatement.executeUpdate(
              "UPDATE cash_product SET purchase_limit = 9999 WHERE purchase_limit <> 9999");
      int localExecuteUpdate =
          currentStatement.executeUpdate(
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

  private static void fillOidProduct(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      int executeUpdate =
          currentStatement.executeUpdate(
              "UPDATE cash_product SET oid_product = id WHERE oid_product = 0");
      if (executeUpdate > 0) {
        log.info(
            "[feature] cash_product.oid_product \u5df2\u8d4b\u503c {}"
                + " \u884c\uff08=id\uff0c\u81ea\u6d3d\u53e3\u5f84\uff09",
            executeUpdate);
      }
    }
  }

  private static void fillProductName(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      int executeUpdate =
          currentStatement.executeUpdate(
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

  private static void fillCategoryId(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      int number =
          currentStatement.executeUpdate(
              "UPDATE cash_product SET category_id = CASE WHEN sub_category='HEAD' THEN 2 WHEN"
                  + " sub_category='FACE' THEN 3 WHEN sub_category='TOP' THEN 4 WHEN"
                  + " sub_category='BOTTOM' THEN 5 WHEN sub_category='HANDS' THEN 6 WHEN"
                  + " sub_category='SHOES' THEN 7 WHEN sub_category='UPPERACC' THEN 8 WHEN"
                  + " sub_category='BACK' THEN 9 WHEN sub_category='LOWER' THEN 10 WHEN"
                  + " sub_category='ASSORTED' THEN 11 WHEN category='MEMBERSHIP' THEN 202 WHEN"
                  + " category='PACKAGE' THEN 202 ELSE 101 END WHERE category_id = 0");
      if (number > 0) {
        log.info(
            "[feature] cash_product.category_id \u5df2\u586b\u5145 {}"
                + " \u884c\uff08\u00a7\u5341\u4e03 \u6570\u503c\u8868\uff09",
            number);
      }
    }
  }

  private static void seedConsumeProducts(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      int number =
          currentStatement.executeUpdate(
              "INSERT OR IGNORE INTO cash_product(product_id, source, item_row_id, item_id,"
                  + " category, sub_category, price_point, on_shelf, purchase_limit, featured,"
                  + " memo, sort, category_id, product_tag) SELECT i.Id, 'CashConsume', i.row_id,"
                  + " i.Id, 'CONSUME', '', 90, 1, 9999, 0, '', i.row_id, 102, 0 FROM ItemInfo i"
                  + " WHERE i.src_file LIKE '%CashConsume%' AND i.Id IS NOT NULL");
      if (number > 0) {
        log.info(
            "[feature] \u6d88\u8017\u54c1\u5546\u54c1\u5165\u5e93\uff1a{}"
                + " \u884c\uff08category_id=102 CONSUME\uff09",
            number);
      }
    }
  }

  private static void seedPackageProducts(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      int number =
          currentStatement.executeUpdate(
              "INSERT OR IGNORE INTO cash_product(product_id, source, item_row_id, item_id,"
                  + " category, sub_category, price_point, on_shelf, purchase_limit, featured,"
                  + " memo, sort, category_id, product_tag) SELECT t.Id, 'ItemPackage', t.row_id,"
                  + " t.Id, 'PACKAGE', '', 90, 1, 9999, 0, '', t.row_id, CASE WHEN t.Id LIKE"
                  + " '%SET%' THEN 11 ELSE 202 END, 0 FROM ItemPackageInfo p JOIN ItemInfo t ON"
                  + " t.Id = p.Id WHERE t.Id IS NOT NULL GROUP BY t.Id");
      int executeUpdate =
          currentStatement.executeUpdate(
              "UPDATE cash_product SET category_id = 11 WHERE product_id IN (SELECT Id FROM"
                  + " ItemPackageInfo WHERE Id LIKE '%SET%')");
      int currentExecuteUpdate =
          currentStatement.executeUpdate(
              "UPDATE cash_product SET category_id = 202 WHERE source = 'ItemPackage' AND"
                  + " category_id <> 11");
      if (number > 0 || executeUpdate > 0 || currentExecuteUpdate > 0) {
        log.info(
            "[feature] \u793c\u5305/\u5957\u88c5\uff1a\u65b0\u589e {} \u884c\uff1b\u5957\u88c5(11)"
                + " \u91cd\u5224 {} \u884c\uff1b\u793c\u5305(202) \u91cd\u5224 {} \u884c",
            new Object[] {number, executeUpdate, currentExecuteUpdate});
      }
    }
  }

  private static void seedAccessoryProducts(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      int number =
          currentStatement.executeUpdate(
              "INSERT OR IGNORE INTO cash_product(product_id, source, item_row_id, item_id,"
                  + " category, sub_category, price_point, on_shelf, purchase_limit, featured,"
                  + " memo, sort, category_id, product_tag) SELECT i.Id, 'Accessory', i.row_id,"
                  + " i.Id, 'ACCESSORY', i.EquipInfo_EquipPart, 90, 1, 9999, 0, '', i.row_id, 12, 0"
                  + " FROM ItemInfo i WHERE i.EquipInfo_EquipPart IN"
                  + " ('FINGER','EAR','NECK','BELTACC') AND i.Id IS NOT NULL GROUP BY i.Id");
      if (number > 0) {
        log.info(
            "[feature] \u9970\u54c1\u5546\u54c1\u5165\u5e93\uff1a{} \u884c\uff08category_id=12"
                + " ACC\uff09",
            number);
      }
    }
  }

  private static void seedNewFlag(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      int executeUpdate =
          currentStatement.executeUpdate(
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

  private static void seedProducts(Connection connection) throws Exception {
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
            + " WHEN c.CashOptionId LIKE 'AvatarBACK%' THEN 'BACK'   ELSE '' END, 1, 1, 0, 0, '',"
            + " c.row_id FROM CashOptionTable c JOIN ItemInfo i ON i.row_id = c.Item_row_id WHERE"
            + " c.Item_row_id > 0";

    try (Statement currentStatement = connection.createStatement()) {
      int executeUpdate = currentStatement.executeUpdate(text);
      if (executeUpdate > 0) {
        log.info(
            "[feature] \u5546\u54c1\u79cd\u5b50\u5bfc\u5165 {}"
                + " \u6761\uff08\u6e90\uff1aCashOptionTable\uff09",
            executeUpdate);
      }
    }
  }

  private static void seedGenericProduct(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      int number =
          currentStatement.executeUpdate(
              "INSERT OR IGNORE INTO cash_product(product_id, source, item_row_id, item_id,"
                  + " category, sub_category, price_point, on_shelf, purchase_limit, featured,"
                  + " memo, sort, category_id, product_tag) SELECT i.Id, 'GenericTest', i.row_id,"
                  + " i.Id, 'CONSUME', '', 1, 1, 9999, 0, '', i.row_id, 101, 4 FROM ItemInfo i"
                  + " WHERE i.Name_cn LIKE '%\u9274\u5b9a%' AND i.Id IS NOT NULL ORDER BY i.row_id"
                  + " LIMIT 1");
      if (number > 0) {
        log.info(
            "[feature] \u901a\u7528\u8bd5\u9a8c\u5546\u54c1\u5df2\u8865\u5165 cash_product\uff1a{}"
                + " \u884c\uff08ItemInfo \u540d\u79f0\u542b\u201c\u9274\u5b9a\u201d\uff09",
            number);
      }
    }
  }

  private static void markFeatured(Connection connection) throws Exception {
    String text =
        "UPDATE cash_product SET featured=1 WHERE id IN ( SELECT id FROM (  SELECT p.id,"
            + " ROW_NUMBER() OVER (PARTITION BY p.sub_category ORDER BY p.sort) rn  FROM"
            + " cash_product p JOIN ItemInfo i ON i.row_id = p.item_row_id  WHERE"
            + " p.category='AVATAR' AND p.sub_category <> '' AND i.Grade='LEGENDARY' ) WHERE rn <="
            + " 3)";

    try (Statement currentStatement = connection.createStatement()) {
      int executeUpdate = currentStatement.executeUpdate(text);
      if (executeUpdate > 0) {
        log.info("[feature] \u7cbe\u9009\u6807\u8bb0 {} \u4ef6", executeUpdate);
      }
    }
  }

  private static void seedMembership(Connection connection) throws Exception {
    long identifier;
    String text;
    try (Statement currentStatement = connection.createStatement();
        ResultSet currentRows =
            currentStatement.executeQuery(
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
                + " 'MEMBERSHIP', 1, 1, 0, 0, ?, ?)")) {
      int number = 900000;

      for (String[] parts : stringArray) {
        insertCashProduct.setString(1, parts[0]);
        insertCashProduct.setLong(2, identifier);
        insertCashProduct.setString(3, text);
        insertCashProduct.setString(4, parts[1]);
        insertCashProduct.setInt(5, number++);
        insertCashProduct.addBatch();
      }

      insertCashProduct.executeBatch();
    }
  }
}
