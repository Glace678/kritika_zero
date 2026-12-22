// 【模块职责】将商城分类及原始装备部位映射到已创建商品。
// 【上游入口与下游输出】商城目录刷新时依次设置商店分类、装备和宠物分类。
// 【线程模型与不变量】复用调用方连接；保持生产顺序和原始分类 SQL 不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】分类调整须核对原商品 ID、次序和缺失原件策略。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class CashShopCategories {
  private static final Logger log = LoggerFactory.getLogger(FeatureSchema.class);

  private static final String[][] CATEGORIES =
            new String[][] {
              {"1", "NONE"},
              {"2", "HEAD"},
              {"3", "FACE"},
              {"4", "TOP"},
              {"5", "BOTTOM"},
              {"6", "HANDS"},
              {"7", "SHOES"},
              {"8", "UPPERACC"},
              {"9", "BACK"},
              {"10", "LOWER"},
              {"11", "ASSORTED"},
              {"12", "ACC"},
              {"101", "UNTRADABLE"},
              {"102", "CONSUME"},
              {"103", "CONSUME_RANDOM"},
              {"104", "CONSUME_ENHANCE"},
              {"105", "CONSUME_COMBAT"},
              {"106", "CONSUME_TIMELIMIT"},
              {"107", "CONSUME_TITLE"},
              {"108", "CONSUME_ADMISSION"},
              {"201", "CONSUME_ETC"},
              {"202", "PACKAGE"},
              {"203", "PACKAGE_LIMIT"},
              {"301", "MEMBERSHIP"},
              {"401", "EVENT"},
              {"501", "PET"},
              {"502", "PET_MATERIAL"},
              {"503", "PET_CONSUME"},
              {"504", "PET_EQUIPMENT"},
              {"601", "SMARTOFFER"},
              {"701", "CARD"}
            };

  static void seedShopCategories(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      currentStatement.executeUpdate(
          "CREATE TABLE IF NOT EXISTS cash_shop_category(id INTEGER PRIMARY KEY, name TEXT NOT NULL"
              + " UNIQUE)");
      currentStatement.executeUpdate("UPDATE cash_shop_category SET name='PET' WHERE id=501");
      currentStatement.executeUpdate(
          "UPDATE cash_shop_category SET name='MEMBERSHIP' WHERE id=301");
      currentStatement.executeUpdate("DELETE FROM cash_shop_category WHERE id=257");
      int number = 0;

      for (String[] parts : CATEGORIES) {
        number +=
            currentStatement.executeUpdate(
                "INSERT OR IGNORE INTO cash_shop_category(id,name) VALUES("
                    + parts[0]
                    + ",'"
                    + parts[1]
                    + "')");
      }

      if (number > 0) {
        log.info(
            "[feature] \u5546\u57ce\u5206\u7c7b\u8868 cash_shop_category \u5df2\u79cd\u5b50 {}"
                + " \u884c\uff08\u00a7\u4e94\u5341\u4e00 \u6307\u4ee4\u7ea7\u6620\u5c04\uff09",
            number);
      }
    }
  }

  private static void applyPerItemCategory(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      int number =
          currentStatement.executeUpdate(
              "UPDATE cash_product SET category_id = CASE sub_category WHEN 'HEAD' THEN 2 WHEN"
                  + " 'FACE' THEN 3 WHEN 'TOP' THEN 4 WHEN 'BOTTOM' THEN 5 WHEN 'HANDS' THEN 6 WHEN"
                  + " 'SHOES' THEN 7 WHEN 'UPPERACC' THEN 8 WHEN 'BACK' THEN 9 WHEN 'LOWER' THEN 10"
                  + " WHEN 'ASSORTED' THEN 11 WHEN 'ACC' THEN 12 ELSE category_id END WHERE"
                  + " sub_category <> ''");
      if (number > 0) {
        log.info(
            "[feature] \u6309 sub_category \u6062\u590d\u5546\u54c1\u5206\u7c7b category_id\uff1a{}"
                + " \u884c",
            number);
      }
    }
  }

  private static void restoreSubCategory(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      int number =
          currentStatement.executeUpdate(
              "UPDATE cash_product SET sub_category = CASE WHEN cash_option_id LIKE 'AvatarHEAD%'"
                  + " THEN 'HEAD' WHEN cash_option_id LIKE 'AvatarFACE%' THEN 'FACE' WHEN"
                  + " cash_option_id LIKE 'AvatarUPPERACC%' THEN 'UPPERACC' WHEN cash_option_id"
                  + " LIKE 'AvatarUPPER%' THEN 'TOP' WHEN cash_option_id LIKE 'AvatarLOWERACC%'"
                  + " THEN 'UPPERACC' WHEN cash_option_id LIKE 'AvatarLOWER%' THEN 'LOWER' WHEN"
                  + " cash_option_id LIKE 'AvatarHAND%' THEN 'HANDS' WHEN cash_option_id LIKE"
                  + " 'AvatarFOOT%' THEN 'SHOES' WHEN cash_option_id LIKE 'AvatarBACK%' THEN 'BACK'"
                  + " ELSE sub_category END WHERE sub_category = '' AND source ="
                  + " 'CashOptionTable'");
      if (number > 0) {
        log.info("[feature] \u8fd8\u539f sub_category\uff1a{} \u884c", number);
      }
    }
  }

  static void seedGenericCategory(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      int executeUpdate =
          currentStatement.executeUpdate(
              "UPDATE cash_product SET category_id = 101 WHERE source = 'GenericTest'");
      if (executeUpdate > 0) {
        log.info(
            "[feature] \u8bd5\u9a8c\u5546\u54c1\u5206\u7c7b\u7f6e"
                + " 101\uff08\u6d88\u8017\u54c1\u9875\uff09\uff1a{} \u884c",
            executeUpdate);
      }
    }
  }

  static void seedPetCategory(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement();
        ResultSet currentRows =
            currentStatement.executeQuery(
                "SELECT COUNT(*) FROM cash_product WHERE category_id=501"); ) {
      if (!currentRows.next() || currentRows.getInt(1) > 0) {
        return;
      }
    }

    try (Statement localStatement = connection.createStatement()) {
      int executeUpdate =
          localStatement.executeUpdate(
              "UPDATE cash_product SET category_id=501, on_shelf=1, is_new=0 WHERE id IN (SELECT id"
                  + " FROM cash_product   WHERE (product_id LIKE '%PET%' OR item_id LIKE '%PET%')  "
                  + "   AND source <> 'GenericTest' ORDER BY id LIMIT 50)");
      if (executeUpdate > 0) {
        log.info(
            "[feature] \u5ba0\u7269\u9875(PET=501)\u5546\u54c1\u64ad\u79cd\uff1a{}"
                + " \u884c\uff08\u5e93\u9a71\u52a8\uff0c\u53ef\u540e\u671f\u6539\u5e93\uff09",
            executeUpdate);
      }
    }
  }

  static void applyCategoryFromEquipPart(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      int number =
          currentStatement.executeUpdate(
              "UPDATE cash_product SET category_id = COALESCE((SELECT CASE i.EquipInfo_EquipPart"
                  + " WHEN 'HEAD' THEN 2 WHEN 'FACE' THEN 3 WHEN 'UPPER' THEN 4 WHEN 'LOWER' THEN 5"
                  + " WHEN 'HAND' THEN 6 WHEN 'FOOT' THEN 7 WHEN 'UPPERACC' THEN 8 WHEN 'BACK' THEN"
                  + " 9 WHEN 'LOWERACC' THEN 10 ELSE NULL END FROM ItemInfo i WHERE i.row_id ="
                  + " cash_product.item_row_id), category_id) WHERE source='CashOptionTable'");
      int executeUpdate =
          currentStatement.executeUpdate(
              "UPDATE cash_product SET sub_category = COALESCE((SELECT i.EquipInfo_EquipPart FROM"
                  + " ItemInfo i WHERE i.row_id = cash_product.item_row_id), sub_category) WHERE"
                  + " source='CashOptionTable'");
      if (number > 0) {
        log.info(
            "[feature] \u6743\u5a01\u90e8\u4f4d\u2192\u5206\u7c7b\uff1a{} \u884c\uff08\u542b"
                + " sub_category {} \u884c\uff09",
            number,
            executeUpdate);
      }
    }
  }
}
