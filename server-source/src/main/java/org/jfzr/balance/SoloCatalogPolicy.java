// 【模块职责】安装单机商店目录视图并计算存储容量。
// 【上游入口与下游输出】FeatureDb 调用安装，从原商品和 inventory_tab_map 筛选可列商品。
// 【线程模型与不变量】在调用者提供的 SQLite 连接执行 DDL，容量计算不写库存。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增商品分类先确认原货架与非 PENDING 背包映射，用 WorldBalanceAudit 复核。

package org.jfzr.balance;

import java.sql.*;

/**
 * Read-only projection of imported product rows. Both quote and debit select the same projection.
 * Previously listed items retain their original price, restrictions and currency flags.
 */
public final class SoloCatalogPolicy {
  private SoloCatalogPolicy() {}

  public static final String VIEW = "solo_track3_catalog_v1";

  public static void install(Connection connection) throws SQLException {
    // SQLite allows an ordinary view to reference its inputs before first-time content imports.
    // No game-supplied catalog rows are rewritten, nor do we duplicate all 48k rows in a mirror.
    String eligible =
        """
      p.on_shelf=0 AND i.row_id IS NOT NULL AND p.item_row_id>0 AND p.item_count BETWEEN 1 AND 9999
      AND p.oid_product BETWEEN 1 AND 4294967295 AND p.product_type=1 AND p.is_cash_usable=1
      AND p.purchase_interval=0 AND COALESCE(p.expire_product,0)=0 AND COALESCE(p.is_buyable_vip,0)=0
      AND COALESCE(trim(p.sale_period_start),'')='' AND COALESCE(trim(p.sale_period_end),'')=''
      AND COALESCE(trim(p.limit_week),'')='' AND COALESCE(trim(p.limit_time),'')=''
      AND EXISTS(SELECT 1 FROM inventory_tab_map m WHERE m.code=i.InventoryTab AND m.code<>'PENDING')
      AND p.category IN ('AVATAR','ACCESSORY','CONSUME','PACKAGE')
      AND COALESCE(NULLIF(trim(p.product_name),''),NULLIF(trim(i.Name_cn),'')) IS NOT NULL
      AND COALESCE(NULLIF(trim(i.IconPath),''),NULLIF(trim(i.IconPathByGrade_value),'')) IS NOT NULL
      """;
    String pricing =
        """
      CASE WHEN p.category='AVATAR' THEN 72 WHEN p.category='ACCESSORY' THEN 60 WHEN p.category='PACKAGE' THEN 108
           WHEN i.EquipInfo_EquipPart='PET' OR i.InventoryTab IN ('PET_TAB','PET_EQUIPMENT_TAB')
             OR instr(COALESCE(p.product_name,'')||COALESCE(i.Name_cn,''),'宠物')>0
             OR lower(i.Id) GLOB '*[_]pet[_]*' OR lower(i.Id) GLOB '*[_]petbox[_]*' THEN 96
           WHEN lower(i.Id) LIKE '%expand%' OR lower(i.Id) LIKE '%extend%' THEN 48
           WHEN lower(i.Id) LIKE '%reset%' THEN 36 ELSE 24 END
      """;
    String sql =
        """
      CREATE VIEW IF NOT EXISTS %s AS
      SELECT id,product_id,item_row_id,item_id,category,sub_category,
        CASE WHEN offer THEN solo_price ELSE original_price END AS price_point,
        CASE WHEN offer THEN 1 ELSE listed END AS on_shelf,purchase_limit,featured,memo,sort,oid_product,label AS product_name,
        item_count,usable_class,CASE WHEN offer THEN solo_price ELSE original_discount END AS discount_price,
        category_id,expire_product,CASE WHEN offer THEN solo_price ELSE original_k_limit END AS kpoint_limit,
        account_max_quantity,purchase_interval,sale_period_start,sale_period_end,is_refundable,is_presentable,
        is_cash_usable,CASE WHEN offer THEN 1 ELSE original_k_usable END AS is_kpoint_usable,
        is_mileage_usable,is_gold_usable,is_relation_sort_desc,product_type,product_tag,limit_product_count,sold_count,
        order_category,limit_week,limit_time,is_buyable_vip,is_new,offer AS solo_offer
      FROM (SELECT p.*,p.price_point AS original_price,p.on_shelf AS listed,p.discount_price AS original_discount,
             p.kpoint_limit AS original_k_limit,p.is_kpoint_usable AS original_k_usable,
             CASE WHEN p.on_shelf=0 THEN COALESCE(NULLIF(trim(p.product_name),''),i.Name_cn) ELSE p.product_name END AS label,
             (%s) AS offer,(%s) AS solo_price
            FROM cash_product p LEFT JOIN ItemInfo i ON i.row_id=p.item_row_id AND i.Id=p.item_id)
      """
            .formatted(VIEW, eligible, pricing);
    try (var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  public static int storage(int vanilla, int level) {
    int tierCapacity;
    if (level >= 55) {
      tierCapacity = 80;
    } else {
      if (level >= 35) {
        tierCapacity = 64;
      } else {
        if (level >= 15) {
          tierCapacity = 48;
        } else {
          tierCapacity = 35;
        }
      }
    }
    return Math.max(vanilla, tierCapacity);
  }
}
