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
import org.jfzr.util.InventoryTabIndex;
import org.jfzr.util.SlotKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FeatureDb {
  private static final Logger log = LoggerFactory.getLogger(FeatureDb.class);
  private final Database db;
  private Map<Long, String> itemTabCache;

  public FeatureDb(Database var1) {
    this.db = var1;
    if(db.solo().enabled())try(var c=db.open()){org.jfzr.balance.SoloCatalogPolicy.install(c);}
    catch(java.sql.SQLException e){throw new IllegalStateException("Could not open solo catalog view",e);}
  }

  public String displayMembership(FeatureDb.Vip raw){return org.jfzr.balance.SoloQuality.effectiveMembership(db,raw.accountId(),raw.membershipExpire());}
  String catalog(){return db.solo().enabled()?org.jfzr.balance.SoloCatalogPolicy.VIEW:"cash_product";}
  public boolean soloEnabled(){return db.solo().enabled();}
  // Embedded single-player currency only. Read ownership, price and delivery capacity inside one lock.
  public FeatureService.Result soloPurchase(long account,long character,String id) {
    if(!db.solo().enabled())throw new IllegalStateException("Solo purchase requires the solo profile");
    try(var c=db.open();var tx=c.createStatement()){
      tx.execute("BEGIN IMMEDIATE");
      try{
        int cash,cls,bound,level;
        try(var q=c.prepareStatement("SELECT a.cash_point,ch.class_id,a.bound_cash_point,ch.level FROM account a JOIN game_character ch ON ch.account_id=a.id WHERE a.id=? AND ch.id=?")){
          q.setLong(1,account);q.setLong(2,character);try(var r=q.executeQuery()){if(!r.next())throw new IllegalStateException("No shop owner");cash=r.getInt(1);cls=r.getInt(2);bound=r.getInt(3);level=r.getInt(4);}}
        long row;String item;int units,price,limit,accountLimit;boolean allowBound;
        try(var q=c.prepareStatement("SELECT item_row_id,item_id,item_count,price_point,purchase_limit,account_max_quantity,usable_class,product_type,is_cash_usable,on_shelf,purchase_interval,sale_period_start,sale_period_end,solo_offer FROM "+catalog()+" WHERE product_id=?")){
          q.setString(1,id);try(var r=q.executeQuery()){
            if(!r.next() || r.getInt(10)!=1||r.getInt(9)!=1||r.getInt(8)!=1||r.getInt(7)!=0&&r.getInt(7)!=cls ||r.getInt(11)!=0 ||r.getString(12)!=null&&!r.getString(12).isBlank()||r.getString(13)!=null&&!r.getString(13).isBlank()){
              tx.execute("ROLLBACK");return new FeatureService.Result(false,"UNAVAILABLE","此商品不适用于当前角色或活动。",cash);}
            row=r.getLong(1);item=r.getString(2);units=r.getInt(3);price=r.getInt(4);limit=r.getInt(5);accountLimit=r.getInt(6);allowBound=r.getInt(14)==1;
          }
        }
        int boundCost=allowBound?Math.min(Math.max(0,bound),price):0;int cashCost=price-boundCost;
        if(price<1||units<1||units>9999||row<=0||cash<cashCost){tx.execute("ROLLBACK");return new FeatureService.Result(false,"NO_CASH","点券不足或商品配置无效。",cash);}
        try(var q=c.prepareStatement("SELECT (SELECT COUNT(*) FROM character_cash_storage WHERE character_id=? AND status='STORED'),(SELECT COUNT(*) FROM cash_purchase_log WHERE character_id=? AND product_id=? AND result='OK'),(SELECT COUNT(*) FROM cash_purchase_log WHERE account_id=? AND product_id=? AND result='OK')")){
          q.setLong(1,character);q.setLong(2,character);q.setString(3,id);q.setLong(4,account);q.setString(5,id);try(var r=q.executeQuery()){
            r.next();if(r.getInt(1)>=org.jfzr.balance.SoloCatalogPolicy.storage(FeatureConfig.STORAGE_CAP,level)||limit>0&&r.getInt(2)>=limit||accountLimit>0&&r.getInt(3)>=accountLimit){tx.execute("ROLLBACK");return new FeatureService.Result(false,"LIMIT","保存箱已满或超出购买限额。",cash);}
          }
        }
        int slot=nextSlotIndex(c,character,"PURCHASE");
        try(var q=c.prepareStatement("INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,status,tab,slot_index,stack_count) VALUES(?,?,?,?,'STORED','PURCHASE',?,?)")){
          q.setLong(1,character);q.setLong(2,row);q.setString(3,item);q.setString(4,id);q.setInt(5,slot);q.setInt(6,units);q.executeUpdate();}
        try(var q=c.prepareStatement("UPDATE account SET cash_point=cash_point-?,bound_cash_point=bound_cash_point-? WHERE id=? AND cash_point>=? AND bound_cash_point>=?")){q.setInt(1,cashCost);q.setInt(2,boundCost);q.setLong(3,account);q.setInt(4,cashCost);q.setInt(5,boundCost);if(q.executeUpdate()!=1)throw new IllegalStateException("Wallet changed while checking out");}
        try(var q=c.prepareStatement("INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,cash_point_after,result) VALUES(?,?,?,?,?,'OK')")){q.setLong(1,account);q.setLong(2,character);q.setString(3,id);q.setInt(4,price);q.setInt(5,cash-cashCost);q.executeUpdate();}
        tx.execute("COMMIT");return new FeatureService.Result(true,"OK","购买成功",cash-cashCost);
      }catch(Exception e){
        try { tx.execute("ROLLBACK"); }
        catch (java.sql.SQLException rollback) { e.addSuppressed(rollback); }
        throw e;
      }
    }catch(Exception ex){throw new IllegalStateException("Local-currency checkout failed",ex);}
  }
  public List<String> suppressedTutorialNotices() {
    ArrayList var1 = new ArrayList();

    try {
      try (
        Connection var2 = this.db.open();
        Statement var3 = var2.createStatement();
        ResultSet var4 = var3.executeQuery("SELECT tutorial_id FROM ui_tutorial_notice_policy WHERE suppress_notice=1 ORDER BY tutorial_id");
      ) {
        while (var4.next()) {
          var1.add(var4.getString(1));
        }
      }

      return var1;
    } catch (Exception var13) {
      throw new IllegalStateException("Cannot read UI tutorial notice policy", var13);
    }
  }

  public Database database() {
    return this.db;
  }

  public List<FeatureDb.Product> products(String var1, String var2, boolean var3, int var4) {
    StringBuilder var5 = new StringBuilder(
      "SELECT id, product_id, item_row_id, item_id, category, sub_category, price_point, on_shelf, purchase_limit, featured, memo, oid_product, product_name, item_count, usable_class, discount_price, category_id, expire_product, kpoint_limit, account_max_quantity, purchase_interval, sale_period_start, sale_period_end, is_refundable, is_presentable, is_cash_usable, is_kpoint_usable, is_mileage_usable, is_gold_usable, is_relation_sort_desc, product_type, product_tag, limit_product_count, sold_count, order_category, limit_week, limit_time, is_buyable_vip FROM "+catalog()+" WHERE on_shelf=1"
    );
    if (var1 != null && !var1.isEmpty()) {
      var5.append(" AND category=?");
    }

    if (var2 != null && !var2.isEmpty()) {
      var5.append(" AND sub_category=?");
    }

    if (var3) {
      var5.append(" AND featured=1");
    }

    var5.append(" ORDER BY featured DESC, sub_category, sort LIMIT ?");
    ArrayList var6 = new ArrayList();

    try {
      try (
        Connection var7 = this.db.open();
        PreparedStatement var8 = var7.prepareStatement(var5.toString());
      ) {
        int var9 = 1;
        if (var1 != null && !var1.isEmpty()) {
          var8.setString(var9++, var1);
        }

        if (var2 != null && !var2.isEmpty()) {
          var8.setString(var9++, var2);
        }

        var8.setInt(var9++, Math.max(1, var4));

        try (ResultSet var10 = var8.executeQuery()) {
          while (var10.next()) {
            var6.add(readProduct(var10));
          }
        }
      }

      return var6;
    } catch (Exception var19) {
      throw new IllegalStateException("\u67e5\u8be2\u5546\u54c1\u5931\u8d25", var19);
    }
  }

  public FeatureDb.Product product(String var1) {
    try {
      FeatureDb.Product var5;
      try (
        Connection var2 = this.db.open();
        PreparedStatement var3 = var2.prepareStatement(
          "SELECT id, product_id, item_row_id, item_id, category, sub_category, price_point, on_shelf, purchase_limit, featured, memo, oid_product, product_name, item_count, usable_class, discount_price, category_id, expire_product, kpoint_limit, account_max_quantity, purchase_interval, sale_period_start, sale_period_end, is_refundable, is_presentable, is_cash_usable, is_kpoint_usable, is_mileage_usable, is_gold_usable, is_relation_sort_desc, product_type, product_tag, limit_product_count, sold_count, order_category, limit_week, limit_time, is_buyable_vip FROM "+catalog()+" WHERE product_id=?"
        );
      ) {
        var3.setString(1, var1);

        try (ResultSet var4 = var3.executeQuery()) {
          var5 = var4.next() ? readProduct(var4) : null;
        }
      }

      return var5;
    } catch (Exception var13) {
      throw new IllegalStateException("\u67e5\u8be2\u5546\u54c1\u5931\u8d25: " + var1, var13);
    }
  }

  public FeatureDb.Product productByOid(long var1) {
    try {
      FeatureDb.Product var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT id, product_id, item_row_id, item_id, category, sub_category, price_point, on_shelf, purchase_limit, featured, memo, oid_product, product_name, item_count, usable_class, discount_price, category_id, expire_product, kpoint_limit, account_max_quantity, purchase_interval, sale_period_start, sale_period_end, is_refundable, is_presentable, is_cash_usable, is_kpoint_usable, is_mileage_usable, is_gold_usable, is_relation_sort_desc, product_type, product_tag, limit_product_count, sold_count, order_category, limit_week, limit_time, is_buyable_vip FROM "+catalog()+" WHERE oid_product=?"
        );
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? readProduct(var5) : null;
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("\u6309 oid \u67e5\u8be2\u5546\u54c1\u5931\u8d25: " + var1, var14);
    }
  }

  public FeatureDb.Product productByItemRow(long var1) {
    try {
      FeatureDb.Product var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT id, product_id, item_row_id, item_id, category, sub_category, price_point, on_shelf, purchase_limit, featured, memo, oid_product, product_name, item_count, usable_class, discount_price, category_id, expire_product, kpoint_limit, account_max_quantity, purchase_interval, sale_period_start, sale_period_end, is_refundable, is_presentable, is_cash_usable, is_kpoint_usable, is_mileage_usable, is_gold_usable, is_relation_sort_desc, product_type, product_tag, limit_product_count, sold_count, order_category, limit_week, limit_time, is_buyable_vip FROM "+catalog()+" WHERE item_row_id=? LIMIT 1"
        );
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? readProduct(var5) : null;
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("\u6309 item_row_id \u67e5\u8be2\u5546\u54c1\u5931\u8d25: " + var1, var14);
    }
  }

  public List<String> productIds() {
    ArrayList var1 = new ArrayList();

    try {
      try (
        Connection var2 = this.db.open();
        Statement var3 = var2.createStatement();
        ResultSet var4 = var3.executeQuery("SELECT product_id FROM "+catalog());
      ) {
        while (var4.next()) {
          var1.add(var4.getString(1));
        }
      }

      return var1;
    } catch (Exception var13) {
      throw new IllegalStateException("\u8bfb\u53d6\u5546\u54c1 Id \u5931\u8d25", var13);
    }
  }

  private static FeatureDb.Product readProduct(ResultSet var0) throws Exception {
    return new FeatureDb.Product(
      var0.getLong("id"),
      var0.getString("product_id"),
      var0.getLong("item_row_id"),
      var0.getString("item_id"),
      var0.getString("category"),
      var0.getString("sub_category"),
      var0.getInt("price_point"),
      var0.getInt("on_shelf"),
      var0.getInt("purchase_limit"),
      var0.getInt("featured"),
      var0.getString("memo"),
      var0.getLong("oid_product"),
      var0.getString("product_name"),
      var0.getInt("item_count"),
      var0.getInt("usable_class"),
      var0.getInt("discount_price"),
      var0.getInt("category_id"),
      var0.getInt("expire_product"),
      var0.getInt("kpoint_limit"),
      var0.getInt("account_max_quantity"),
      var0.getInt("purchase_interval"),
      var0.getString("sale_period_start"),
      var0.getString("sale_period_end"),
      var0.getInt("is_refundable"),
      var0.getInt("is_presentable"),
      var0.getInt("is_cash_usable"),
      var0.getInt("is_kpoint_usable"),
      var0.getInt("is_mileage_usable"),
      var0.getInt("is_gold_usable"),
      var0.getInt("is_relation_sort_desc"),
      var0.getInt("product_type"),
      var0.getInt("product_tag"),
      var0.getInt("limit_product_count"),
      var0.getInt("sold_count"),
      var0.getInt("order_category"),
      var0.getString("limit_week"),
      var0.getString("limit_time"),
      var0.getInt("is_buyable_vip")
    );
  }

  public List<FeatureDb.Product> productsByCategoryId(int var1, int var2, boolean var3, int var4) {
    StringBuilder var5 = new StringBuilder(
      "SELECT id, product_id, item_row_id, item_id, category, sub_category, price_point, on_shelf, purchase_limit, featured, memo, oid_product, product_name, item_count, usable_class, discount_price, category_id, expire_product, kpoint_limit, account_max_quantity, purchase_interval, sale_period_start, sale_period_end, is_refundable, is_presentable, is_cash_usable, is_kpoint_usable, is_mileage_usable, is_gold_usable, is_relation_sort_desc, product_type, product_tag, limit_product_count, sold_count, order_category, limit_week, limit_time, is_buyable_vip FROM "+catalog()+" WHERE on_shelf=1"
    );
    if (var1 > 0) {
      var5.append(" AND category_id=?");
    }

    if (var3) {
      var5.append(" AND (is_new IS NULL OR is_new = 0)");
    }

    var5.append(" ORDER BY featured DESC, sub_category, sort LIMIT ? OFFSET ?");
    ArrayList var6 = new ArrayList();

    try {
      try (
        Connection var7 = this.db.open();
        PreparedStatement var8 = var7.prepareStatement(var5.toString());
      ) {
        int var9 = 1;
        if (var1 > 0) {
          var8.setInt(var9++, var1);
        }

        var8.setInt(var9++, Math.max(1, var2));
        var8.setInt(var9, Math.max(0, var4));

        try (ResultSet var10 = var8.executeQuery()) {
          while (var10.next()) {
            var6.add(readProduct(var10));
          }
        }
      }

      return var6;
    } catch (Exception var19) {
      throw new IllegalStateException("Cannot query cash_product by category", var19);
    }
  }

  public List<Integer> allCategoryIds() {
    ArrayList var1 = new ArrayList();

    try {
      try (
        Connection var2 = this.db.open();
        Statement var3 = var2.createStatement();
        ResultSet var4 = var3.executeQuery("SELECT id FROM cash_shop_category ORDER BY id");
      ) {
        while (var4.next()) {
          var1.add(var4.getInt(1));
        }
      }

      return var1;
    } catch (Exception var13) {
      throw new IllegalStateException("Cannot read cash_shop_category ids", var13);
    }
  }

  public int countFeatured() {
    try {
      int var4;
      try (
        Connection var1 = this.db.open();
        Statement var2 = var1.createStatement();
        ResultSet var3 = var2.executeQuery("SELECT count(*) FROM "+catalog()+" WHERE on_shelf=1 AND featured=1");
      ) {
        var4 = var3.next() ? var3.getInt(1) : 0;
      }

      return var4;
    } catch (Exception var12) {
      throw new IllegalStateException("Cannot count featured", var12);
    }
  }

  public List<FeatureDb.Product> productsFeatured(int var1, int var2) {
    ArrayList var3 = new ArrayList();

    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(
          "SELECT id, product_id, item_row_id, item_id, category, sub_category, price_point, on_shelf, purchase_limit, featured, memo, oid_product, product_name, item_count, usable_class, discount_price, category_id, expire_product, kpoint_limit, account_max_quantity, purchase_interval, sale_period_start, sale_period_end, is_refundable, is_presentable, is_cash_usable, is_kpoint_usable, is_mileage_usable, is_gold_usable, is_relation_sort_desc, product_type, product_tag, limit_product_count, sold_count, order_category, limit_week, limit_time, is_buyable_vip FROM "+catalog()+" WHERE on_shelf=1 AND featured=1 ORDER BY sort LIMIT ? OFFSET ?"
        );
      ) {
        var5.setInt(1, Math.max(1, var1));
        var5.setInt(2, Math.max(0, var2));

        try (ResultSet var6 = var5.executeQuery()) {
          while (var6.next()) {
            var3.add(readProduct(var6));
          }
        }
      }

      return var3;
    } catch (Exception var15) {
      throw new IllegalStateException("Cannot query featured products", var15);
    }
  }

  public List<FeatureDb.Product> productsNew(int var1, int var2) {
    StringBuilder var3 = new StringBuilder(
      "SELECT id, product_id, item_row_id, item_id, category, sub_category, price_point, on_shelf, purchase_limit, featured, memo, oid_product, product_name, item_count, usable_class, discount_price, category_id, expire_product, kpoint_limit, account_max_quantity, purchase_interval, sale_period_start, sale_period_end, is_refundable, is_presentable, is_cash_usable, is_kpoint_usable, is_mileage_usable, is_gold_usable, is_relation_sort_desc, product_type, product_tag, limit_product_count, sold_count, order_category, limit_week, limit_time, is_buyable_vip FROM "+catalog()+" WHERE on_shelf=1 AND is_new = 1 ORDER BY id DESC LIMIT ? OFFSET ?"
    );
    ArrayList var4 = new ArrayList();

    try {
      try (
        Connection var5 = this.db.open();
        PreparedStatement var6 = var5.prepareStatement(var3.toString());
      ) {
        var6.setInt(1, Math.max(1, var1));
        var6.setInt(2, Math.max(0, var2));

        try (ResultSet var7 = var6.executeQuery()) {
          while (var7.next()) {
            var4.add(readProduct(var7));
          }
        }
      }

      return var4;
    } catch (Exception var16) {
      throw new IllegalStateException("Cannot query cash_product by tag", var16);
    }
  }

  public int countByCategoryId(int var1) {
    String var2 = "SELECT count(*) FROM "+catalog()+" WHERE on_shelf=1" + (var1 > 0 ? " AND category_id=?" : "");

    try {
      int var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(var2);
      ) {
        if (var1 > 0) {
          var4.setInt(1, var1);
        }

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? var5.getInt(1) : 0;
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("Cannot count cash_product by category", var14);
    }
  }

  public String categoryName(int var1) {
    try {
      String var5;
      try (
        Connection var2 = this.db.open();
        PreparedStatement var3 = var2.prepareStatement("SELECT name FROM cash_shop_category WHERE id=?");
      ) {
        var3.setInt(1, var1);

        try (ResultSet var4 = var3.executeQuery()) {
          var5 = var4.next() ? var4.getString(1) : null;
        }
      }

      return var5;
    } catch (Exception var13) {
      throw new IllegalStateException("Cannot read cash_shop_category", var13);
    }
  }

  public int cashPoint(long var1) {
    try {
      int var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("SELECT cash_point FROM account WHERE id=?");
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? var5.getInt(1) : 0;
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("\u8bfb\u53d6\u70b9\u5238\u5931\u8d25: " + var1, var14);
    }
  }

  public int boundCashPoint(long var1) {
    try {
      int var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("SELECT bound_cash_point FROM account WHERE id=?");
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? var5.getInt(1) : 0;
        }
      }

      return var6;
    } catch (Exception var14) {
      return 0;
    }
  }

  public boolean deductCash(long var1, int var3) {
    if (var3 <= 0) return false;
    try {
      boolean var6;
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement("UPDATE account SET cash_point = cash_point - ? WHERE id=? AND cash_point >= ?");
      ) {
        var5.setInt(1, var3);
        var5.setLong(2, var1);
        var5.setInt(3, var3);
        var6 = var5.executeUpdate() == 1;
      }

      return var6;
    } catch (Exception var12) {
      throw new IllegalStateException("\u6263\u70b9\u5238\u5931\u8d25: " + var1, var12);
    }
  }

  public int storageStoredCount(long var1) {
    try {
      int var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("SELECT count(*) FROM character_cash_storage WHERE character_id=? AND status='STORED'");
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? var5.getInt(1) : 0;
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("\u7edf\u8ba1\u4fdd\u5b58\u7bb1\u5931\u8d25", var14);
    }
  }

  public List<FeatureDb.StorageRow> storage(long var1, boolean var3) {
    String var4 = "SELECT id, item_row_id, item_id, status, purchased_at, tab, slot_index, stack_count FROM character_cash_storage WHERE character_id=?"
      + (var3 ? " AND status='STORED'" : "")
      + " ORDER BY tab, slot_index, id";
    ArrayList var5 = new ArrayList();

    try {
      try (
        Connection var6 = this.db.open();
        PreparedStatement var7 = var6.prepareStatement(var4);
      ) {
        var7.setLong(1, var1);

        try (ResultSet var8 = var7.executeQuery()) {
          while (var8.next()) {
            var5.add(
              new FeatureDb.StorageRow(
                var8.getLong("id"),
                var8.getLong("item_row_id"),
                var8.getString("item_id"),
                var8.getString("status"),
                var8.getString("purchased_at"),
                var8.getString("tab"),
                var8.getInt("slot_index"),
                var8.getInt("stack_count")
              )
            );
          }
        }
      }

      return var5;
    } catch (Exception var17) {
      throw new IllegalStateException("\u8bfb\u53d6\u4fdd\u5b58\u7bb1\u5931\u8d25", var17);
    }
  }

  public long addStorage(long var1, long var3, String var5, String var6) {
    return this.addStorage(var1, var3, var5, var6, "PURCHASE", 1);
  }

  public long addStorage(long var1, long var3, String var5, String var6, String var7, int var8) {
    try {
      long var15;
      try (Connection var9 = this.db.open(); WriteTxn tx=new WriteTxn(var9)) {
        int var10 = this.nextSlotIndex(var9, var1, var7);

        try (PreparedStatement var11 = var9.prepareStatement(
            "INSERT INTO character_cash_storage(character_id, item_row_id, item_id, product_id, status, tab, slot_index, stack_count) VALUES(?,?,?,?, 'STORED', ?, ?, ?)",
            1
          )) {
          var11.setLong(1, var1);
          var11.setLong(2, var3);
          var11.setString(3, var5);
          var11.setString(4, var6);
          var11.setString(5, var7 != null && !var7.isBlank() ? var7 : "PURCHASE");
          var11.setInt(6, var10);
          var11.setInt(7, Math.max(1, var8));
          var11.executeUpdate();

          try (ResultSet var12 = var11.getGeneratedKeys()) {
            long var13 = var12.next() ? var12.getLong(1) : -1L;
            log.info(
              "[storage] \u2605\u5165\u7bb1 char={} tab={} slot={} item={} \u00d7{} id={}", new Object[]{var1, var7, var10, var5, Math.max(1, var8), var13}
            );
            if(var13<0)throw new IllegalStateException("Missing storage id");
            var15 = var13;
          }
        }
        tx.commit();
      }

      return var15;
    } catch (Exception var23) {
      throw new IllegalStateException("\u5199\u5165\u4fdd\u5b58\u7bb1\u5931\u8d25", var23);
    }
  }

  int nextSlotIndex(Connection var1, long var2, String var4) throws java.sql.SQLException {
    HashSet var5 = new HashSet();

    try (PreparedStatement var6 = var1.prepareStatement("SELECT slot_index FROM character_cash_storage WHERE character_id=? AND tab=? AND status='STORED'")) {
      var6.setLong(1, var2);
      var6.setString(2, var4 != null && !var4.isBlank() ? var4 : "PURCHASE");

      try (ResultSet var7 = var6.executeQuery()) {
        while (var7.next()) {
          var5.add(var7.getInt(1));
        }
      }
    }

    int var14 = 0;

    while (var5.contains(var14)) {
      var14++;
    }

    return var14;
  }

  public boolean markClaimed(long var1, long var3) {
    try {
      boolean var7;
      try (
        Connection var5 = this.db.open();
        PreparedStatement var6 = var5.prepareStatement(
          "UPDATE character_cash_storage SET status='CLAIMED', claimed_at=CURRENT_TIMESTAMP WHERE id=? AND character_id=? AND status='STORED'"
        );
      ) {
        var6.setLong(1, var1);
        var6.setLong(2, var3);
        var7 = var6.executeUpdate() == 1;
      }

      return var7;
    } catch (Exception var13) {
      throw new IllegalStateException("\u6807\u8bb0\u9886\u53d6\u5931\u8d25", var13);
    }
  }

  public long gold(long var1) {
    try {
      long var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("SELECT gold FROM game_character WHERE id=?");
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? var5.getLong(1) : 0L;
        }
      }

      return var6;
    } catch (Exception var14) {
      log.warn("[gold] \u8bfb\u53d6\u5931\u8d25: {}", var14.getMessage());
      return 0L;
    }
  }

  public int consumeInventory(long var1, int var3) {
    try {
      int var22;
      try (Connection var4 = this.db.open(); WriteTxn tx = new WriteTxn(var4)) {
        int var5;
        try (PreparedStatement var6 = var4.prepareStatement("SELECT stack_count FROM character_inventory WHERE id=?")) {
          var6.setLong(1, var1);

          try (ResultSet var7 = var6.executeQuery()) {
            if (!var7.next()) {
              return -1;
            }

            var5 = var7.getInt(1) - Math.max(1, var3);
          }
        }

        if (var5 <= 0) {
          try (PreparedStatement var23 = var4.prepareStatement("DELETE FROM character_inventory WHERE id=?")) {
            var23.setLong(1, var1);
            var23.executeUpdate();
          }

          tx.commit();
          return 0;
        }

        try (PreparedStatement var21 = var4.prepareStatement("UPDATE character_inventory SET stack_count=? WHERE id=?")) {
          var21.setInt(1, var5);
          var21.setLong(2, var1);
          var21.executeUpdate();
        }

        tx.commit();
        var22 = var5;
      }

      return var22;
    } catch (Exception var20) {
      log.warn("[use] \u6263\u51cf\u5931\u8d25: {}", var20.getMessage());
      return -1;
    }
  }

  public long reviveStone(long var1) {
    try {
      long var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("SELECT revive_stone FROM game_character WHERE id=?");
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? var5.getLong(1) : 0L;
        }
      }

      return var6;
    } catch (Exception var14) {
      log.warn("[revive] \u8bfb\u53d6\u5931\u8d25: {}", var14.getMessage());
      return 0L;
    }
  }

  public long refreshDailyRevive(long var1, int var3, String var4) {
    try {
      long var21;
      try (Connection var5 = this.db.open(); WriteTxn tx = new WriteTxn(var5)) {
        Object var6 = null;

        try (PreparedStatement var7 = var5.prepareStatement("SELECT revive_daily_date FROM game_character WHERE id=?")) {
          var7.setLong(1, var1);

          try (ResultSet var8 = var7.executeQuery()) {
            if (!var8.next()) {
              return 0L;
            }

            var6 = var8.getString(1);
          }
        }

        if (var4 != null && !var4.equals(var6)) {
          try (PreparedStatement var22 = var5.prepareStatement("UPDATE game_character SET revive_stone_daily=?, revive_daily_date=? WHERE id=?")) {
            var22.setInt(1, Math.max(0, var3));
            var22.setString(2, var4);
            var22.setLong(3, var1);
            var22.executeUpdate();
          }

          log.info("[revive] \u2605\u6bcf\u65e5\u590d\u6d3b\u77f3\u5df2\u53d1\u653e {} \u4e2a\uff08{}\uff09char={}", new Object[]{var3, var4, var1});
          tx.commit();
          return (long)Math.max(0, var3);
        }

        tx.commit();
        var21 = this.reviveDaily(var1);
      }

      return var21;
    } catch (Exception var19) {
      log.warn("[revive] \u6bcf\u65e5\u5237\u65b0\u5931\u8d25: {}", var19.getMessage());
      return 0L;
    }
  }

  public long dailyRevival(long role, java.time.LocalDateTime stamp) {
    var day = DailyGrants.businessDay(stamp);
    try (var c = db.open(); var tx = new WriteTxn(c)) {
      long balance;
      java.time.LocalDate marker = null;
      try (var q = c.prepareStatement("SELECT revive_stone_daily,revive_daily_date,daily_time FROM game_character WHERE id=?")) {
        q.setLong(1, role);
        try (var r = q.executeQuery()) {
          if (!r.next()) return 0;
          balance = r.getLong(1);
          String raw = r.getString(2);
          if (raw != null) try { marker = java.time.LocalDate.parse(raw); }
          catch (java.time.DateTimeException ignored) { /* old installations may only have daily_time */ }
          var legacy = DailyGrants.recordedDay(r.getString(3));
          if (legacy != null && (marker == null || marker.isBefore(legacy))) marker = legacy;
        }
      }
      if (marker == null || marker.isBefore(day)) {
        balance = DailyGrants.DAILY_REVIVE;
        try (var q = c.prepareStatement("UPDATE game_character SET revive_stone_daily=?,revive_daily_date=?,daily_time=? WHERE id=?")) {
          q.setLong(1, balance); q.setString(2, day.toString());
          q.setString(3, stamp.withNano(0).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
          q.setLong(4, role);
          if (q.executeUpdate()!=1) throw new java.sql.SQLException("Missing character");
        }
      }
      tx.commit();
      return balance;
    } catch (java.sql.SQLException ex) {
      log.warn("[daily] character grant rolled back", ex);
      return 0;
    }
  }

  public long reviveDaily(long var1) {
    return this.queryLong(var1, "SELECT revive_stone_daily FROM game_character WHERE id=?");
  }

  public long revivePcCafe(long var1) {
    return this.queryLong(var1, "SELECT revive_stone_pccafe FROM game_character WHERE id=?");
  }

  private long queryLong(long var1, String var3) {
    try {
      long var7;
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(var3);
      ) {
        var5.setLong(1, var1);

        try (ResultSet var6 = var5.executeQuery()) {
          var7 = var6.next() ? var6.getLong(1) : 0L;
        }
      }

      return var7;
    } catch (Exception var15) {
      log.warn("[revive] \u67e5\u8be2\u5931\u8d25: {}", var15.getMessage());
      return 0L;
    }
  }

  public long[] consumeRevive(long var1) {
    try {
      long[] var24;
      try (Connection var3 = this.db.open(); WriteTxn tx = new WriteTxn(var3)) {
        long var4 = 0L;
        long var6 = 0L;

        try (PreparedStatement var8 = var3.prepareStatement("SELECT revive_stone_daily, revive_stone FROM game_character WHERE id=?")) {
          var8.setLong(1, var1);

          try (ResultSet var9 = var8.executeQuery()) {
            if (!var9.next()) {
              return new long[]{0L, 0L};
            }

            var4 = var9.getLong(1);
            var6 = var9.getLong(2);
          }
        }

        if (var4 > 0L) {
          var4--;
        } else if (var6 > 0L) {
          var6--;
        }

        try (PreparedStatement var23 = var3.prepareStatement("UPDATE game_character SET revive_stone_daily=?, revive_stone=? WHERE id=?")) {
          var23.setLong(1, var4);
          var23.setLong(2, var6);
          var23.setLong(3, var1);
          var23.executeUpdate();
        }

        log.info("[revive] \u2605\u6263\u51cf\u540e \u6bcf\u65e5={} \u666e\u901a={}", var4, var6);
        tx.commit();
        var24 = new long[]{var4, var6};
      }

      return var24;
    } catch (Exception var20) {
      log.warn("[revive] \u6263\u51cf\u5931\u8d25: {}", var20.getMessage());
      return new long[]{0L, 0L};
    }
  }

  public String nobleTicket(long var1) {
    try {
      String var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("SELECT noble_ticket_expire FROM account_vip WHERE account_id=?");
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? var5.getString(1) : null;
        }
      }

      return var6;
    } catch (Exception var14) {
      log.warn("[vip] \u8bfb\u53d6\u52a0\u901f\u5238\u5931\u8d25: {}", var14.getMessage());
      return null;
    }
  }

  public String dailyTime(String var1, long var2) {
    String var4 = "id";

    try {
      String var8;
      try (
        Connection var5 = this.db.open();
        PreparedStatement var6 = var5.prepareStatement("SELECT daily_time FROM " + var1 + " WHERE " + var4 + "=?");
      ) {
        var6.setLong(1, var2);

        try (ResultSet var7 = var6.executeQuery()) {
          var8 = var7.next() ? var7.getString(1) : null;
        }
      }

      return var8;
    } catch (Exception var16) {
      log.warn("[daily] \u8bfb\u53d6 {} \u5931\u8d25: {}", var1, var16.getMessage());
      return null;
    }
  }

  public void setDailyTime(String var1, long var2, String var4) {
    String var5 = "id";

    try (
      Connection var6 = this.db.open();
      PreparedStatement var7 = var6.prepareStatement("UPDATE " + var1 + " SET daily_time=? WHERE " + var5 + "=?");
    ) {
      var7.setString(1, var4);
      var7.setLong(2, var2);
      var7.executeUpdate();
    } catch (Exception var14) {
      log.warn("[daily] \u5199\u5165 {} \u5931\u8d25: {}", var1, var14.getMessage());
    }
  }

  public void setDailyRevive(long var1, int var3, String var4) {
    try (
      Connection var5 = this.db.open();
      PreparedStatement var6 = var5.prepareStatement("UPDATE game_character SET revive_stone_daily=?, revive_daily_date=? WHERE id=?");
    ) {
      var6.setInt(1, Math.max(0, var3));
      var6.setString(2, var4);
      var6.setLong(3, var1);
      var6.executeUpdate();
    } catch (Exception var13) {
      log.warn("[revive] \u8bbe\u7f6e\u6bcf\u65e5\u5931\u8d25: {}", var13.getMessage());
    }
  }

  public long accountIdOf(long var1) {
    return this.queryLong(var1, "SELECT account_id FROM game_character WHERE id=?");
  }

  public FeatureDb.SlotMove swapSlots(long var1, int var3, int var4, int var5) {
    int var6 = new InventoryCapacityDao(this.db).capacity(var1, var3);
    if (var4 >= 0 && var5 >= 0 && var4 < var6 && var5 < var6) {
      try {
        FeatureDb.SlotMove var11;
        try (Connection var7 = this.db.open(); org.jfzr.feature.WriteTxn tx = new org.jfzr.feature.WriteTxn(var7)) {

          try {
            FeatureDb.InvRow var8 = inventoryAt(var7, var1, var3, var4);
            FeatureDb.InvRow var9 = inventoryAt(var7, var1, var3, var5);
            if (var8 != null && var4 != var5) {
              try (PreparedStatement var10 = var7.prepareStatement("UPDATE character_inventory SET slot_index=?,slot_key=? WHERE id=?")) {
                var10.setInt(1, var5);
                var10.setInt(2, SlotKey.of(var5));
                var10.setLong(3, var8.id());
                var10.executeUpdate();
                if (var9 != null) {
                  var10.setInt(1, var4);
                  var10.setInt(2, SlotKey.of(var4));
                  var10.setLong(3, var9.id());
                  var10.executeUpdate();
                }
              }
            }

            FeatureDb.SlotMove var19 = new FeatureDb.SlotMove(var8, var9, inventoryAt(var7, var1, var3, var4), inventoryAt(var7, var1, var3, var5));
            tx.commit();
            var11 = var19;
          } catch (Exception var16) {
            // WriteTxn.close() preserves the primary exception if rollback also fails.
            throw var16;
          }
        }

        return var11;
      } catch (Exception var18) {
        throw new IllegalStateException("Inventory move failed", var18);
      }
    } else {
      throw new IllegalArgumentException("Inventory slot outside capacity");
    }
  }

  private static FeatureDb.InvRow inventoryAt(Connection var0, long var1, int var3, int var4) throws Exception {
    FeatureDb.InvRow var8;
    try (PreparedStatement var5 = var0.prepareStatement(
        "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,option_choice FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0"
      )) {
      var5.setLong(1, var1);
      var5.setInt(2, var3);
      var5.setInt(3, var4);

      try (ResultSet var6 = var5.executeQuery()) {
        if (!var6.next()) {
          return null;
        }

        FeatureDb.InvRow var13 = new FeatureDb.InvRow(
          var6.getLong(1), var6.getInt(2), var6.getInt(3), var6.getLong(4), var6.getString(5), var6.getInt(6), false, var6.getString(8)
        );
        if (var6.next()) {
          throw new IllegalStateException("Duplicate items in the same inventory tab/slot");
        }

        var8 = var13;
      }
    }

    return var8;
  }

  private static int itemInventoryTab(Connection var0, long var1) throws Exception {
    int var5;
    try (PreparedStatement var3 = var0.prepareStatement(
        "SELECT m.tab_value FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab WHERE i.row_id=? AND m.code<>'PENDING'"
      )) {
      var3.setLong(1, var1);

      try (ResultSet var4 = var3.executeQuery()) {
        if (!var4.next()) {
          throw new IllegalStateException("No verified inventory tab for item " + var1);
        }

        var5 = var4.getInt(1);
      }
    }

    return var5;
  }

  public FeatureDb.ClaimTransfer claimToInventory(long var1, long var3, int var5) {
    try {
      FeatureDb.ClaimTransfer var54;
      try (Connection var6 = this.db.open(); org.jfzr.feature.WriteTxn tx = new org.jfzr.feature.WriteTxn(var6)) {

        try {
          long var7;
          String var9;
          String var10;
          String var11;
          int var12;
          try (PreparedStatement var13 = var6.prepareStatement(
              "SELECT item_row_id,item_id,stack_count,status,tab FROM character_cash_storage WHERE id=? AND character_id=?"
            )) {
            var13.setLong(1, var3);
            var13.setLong(2, var1);

            try (ResultSet var14 = var13.executeQuery()) {
              if (!var14.next()) {
                tx.rollback();
                return new FeatureDb.ClaimTransfer("NO_ITEM", List.of());
              }

              var7 = var14.getLong(1);
              var9 = var14.getString(2);
              var12 = var14.getInt(3);
              var10 = var14.getString(4);
              var11 = var14.getString(5);
            }
          }

          if (!"STORED".equals(var10)) {
            tx.rollback();
            return new FeatureDb.ClaimTransfer("ALREADY_RECEIVE", List.of());
          }

          String var47 = var5 == 1 ? "ACCOUNT" : (var5 == 2 ? "PLAYER" : (var5 == 3 ? "EVENT" : ""));
          String var49 = var11 != null && !var11.isBlank() && !"PURCHASE".equals(var11) ? var11 : "ACCOUNT";
          if (!var47.equals(var49)) {
            tx.rollback();
            return new FeatureDb.ClaimTransfer("NO_ITEM", List.of());
          }

          if (var12 <= 0) {
            throw new IllegalStateException("Invalid storage quantity");
          }

          int var50 = itemInventoryTab(var6, var7);
          int var16 = InventoryCapacityDao.capacity(var6, var1, var50);
          int var17 = this.maxStack(var7);
          int var18 = var12;
          ArrayList var19 = new ArrayList();

          try (PreparedStatement var20 = var6.prepareStatement(
              "SELECT slot_index,stack_count FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0 AND item_row_id=? AND item_id=? AND slot_index>=0 AND slot_index<? AND stack_count<? ORDER BY slot_index"
            )) {
            var20.setLong(1, var1);
            var20.setInt(2, var50);
            var20.setLong(3, var7);
            var20.setString(4, var9);
            var20.setInt(5, var16);
            var20.setInt(6, var17);
            ArrayList var21 = new ArrayList();

            try (ResultSet var22 = var20.executeQuery()) {
              while (var22.next()) {
                var21.add(new int[]{var22.getInt(1), var22.getInt(2)});
              }
            }

            for (int[] var23 : (java.lang.Iterable<int[]>)(java.lang.Iterable<?>)(var21)) {
              if (var18 == 0) {
                break;
              }

              int var24 = Math.min(var18, var17 - var23[1]);
              FeatureDb.InvRow var25 = inventoryAt(var6, var1, var50, var23[0]);

              try (PreparedStatement var26 = var6.prepareStatement("UPDATE character_inventory SET stack_count=? WHERE id=?")) {
                var26.setInt(1, var23[1] + var24);
                var26.setLong(2, var25.id());
                var26.executeUpdate();
              }

              var19.add(new FeatureDb.InventoryChange(inventoryAt(var6, var1, var50, var23[0]), var24));
              var18 -= var24;
            }
          }

          while (var18 > 0) {
            int var52 = -1;
            int var55 = 0;

            while (true) {
              if (var55 < var16) {
                if (inventoryAt(var6, var1, var50, var55) != null) {
                  var55++;
                  continue;
                }

                var52 = var55;
              }

              if (var52 < 0) {
                tx.rollback();
                return new FeatureDb.ClaimTransfer("INVENTORY_FULL", List.of());
              }

              var55 = Math.min(var18, var17);

              try (PreparedStatement var59 = var6.prepareStatement(
                  "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) SELECT ?,?,?,?,0,i.Id,i.row_id,coalesce(nullif(i.Grade,''),'LOW'),coalesce(CAST(i.EquipInfo_MaxDurability AS REAL),100),?,0,? FROM ItemInfo i WHERE i.row_id=? AND i.Id=?"
                )) {
                var59.setLong(1, var1);
                var59.setInt(2, SlotKey.of(var52));
                var59.setInt(3, var52);
                var59.setLong(4, this.nextSerial(var6));
                var59.setInt(5,var55);var59.setInt(6,var50);var59.setLong(7,var7);var59.setString(8,var9);
                if(var59.executeUpdate()!=1) throw new IllegalStateException("Unresolved cash item definition");
              }

              var19.add(new FeatureDb.InventoryChange(inventoryAt(var6, var1, var50, var52), var55));
              var18 -= var55;
              break;
            }
          }

          try (PreparedStatement var53 = var6.prepareStatement(
              "UPDATE character_cash_storage SET status='CLAIMED',claimed_at=CURRENT_TIMESTAMP WHERE id=? AND character_id=? AND status='STORED'"
            )) {
            var53.setLong(1, var3);
            var53.setLong(2, var1);
            if (var53.executeUpdate() != 1) {
              throw new IllegalStateException("Storage claim changed during transfer");
            }
          }

          tx.commit();
          var54 = new FeatureDb.ClaimTransfer("OK", List.copyOf(var19));
        } catch (Exception var44) {
          // try-with-resources will roll back and suppress any secondary failure.
          throw var44;
        }
      }

      return var54;
    } catch (Exception var46) {
      throw new IllegalStateException("Storage inventory transfer failed", var46);
    }
  }

  public String itemTab(long var1) {
    if (this.itemTabCache == null) {
      HashMap var3 = new HashMap();

      try (
        Connection var4 = this.db.open();
        Statement var5 = var4.createStatement();
        ResultSet var6 = var5.executeQuery("SELECT row_id, InventoryTab FROM ItemInfo");
      ) {
        while (var6.next()) {
          var3.put(var6.getLong(1), var6.getString(2));
        }
      } catch (Exception var15) {
        log.warn("[inventory] \u88c5\u8f7d InventoryTab \u5931\u8d25: {}", var15.getMessage());
      }

      this.itemTabCache = var3;
    }

    return this.itemTabCache.get(var1);
  }

  public List<FeatureDb.InvRow> inventory(long var1) {
    ArrayList var3 = new ArrayList();

    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(
          "SELECT id, slot_index, tab, item_row_id, item_id, stack_count, equipped, option_choice FROM character_inventory WHERE character_id=? ORDER BY slot_index"
        );
      ) {
        var5.setLong(1, var1);

        try (ResultSet var6 = var5.executeQuery()) {
          while (var6.next()) {
            var3.add(
              new FeatureDb.InvRow(
                var6.getLong("id"),
                var6.getInt("slot_index"),
                var6.getInt("tab"),
                var6.getLong("item_row_id"),
                var6.getString("item_id"),
                var6.getInt("stack_count"),
                var6.getInt("equipped") != 0,
                var6.getString("option_choice")
              )
            );
          }
        }
      }

      return var3;
    } catch (Exception var15) {
      throw new IllegalStateException("\u8bfb\u53d6\u80cc\u5305\u5931\u8d25", var15);
    }
  }

  public int usedSlots(long var1) {
    try {
      int var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("SELECT count(*) FROM character_inventory WHERE character_id=? AND slot_index >= 0");
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? var5.getInt(1) : 0;
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("\u7edf\u8ba1\u80cc\u5305\u5931\u8d25", var14);
    }
  }

  public int maxStack(long var1) {
    try {
      int var7;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("SELECT MaxStackCount FROM ItemInfo WHERE row_id=?");
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          if (!var5.next()) {
            return 1;
          }

          int var6 = var5.getInt(1);
          var7 = var6 <= 1 ? 1 : var6;
        }
      }

      return var7;
    } catch (Exception var14) {
      return 1;
    }
  }

  public int addInventory(long var1, long var3, String var5, int var6) {
    return this.addInventory(var1, var3, var5, var6, -1);
  }

  public int addInventory(long cid,long row,String item,int count,int requestedTab) {
    if(count<=0)throw new IllegalArgumentException("Item count must be positive");
    int cap=Math.max(1,maxStack(row));
    try(Connection c=db.open(); WriteTxn tx=new WriteTxn(c)){
      int tab=itemInventoryTab(c,row);
      if(requestedTab>=0&&tab!=requestedTab)throw new IllegalArgumentException("Inventory tab mismatch");
      int remaining=count,firstNew=-1;
      // Materialize IDs before issuing updates. A cursor over a changing stack-count index is unstable.
      var stacks=new java.util.ArrayList<long[]>();
      if(cap>1)try(var q=c.prepareStatement("SELECT id,stack_count FROM character_inventory WHERE character_id=? AND item_row_id=? AND item_id=? AND tab=? AND equipped=0 AND slot_index>=0 AND stack_count<? ORDER BY slot_index")){
        q.setLong(1,cid);q.setLong(2,row);q.setString(3,item);q.setInt(4,tab);q.setInt(5,cap);try(var r=q.executeQuery()){while(r.next())stacks.add(new long[]{r.getLong(1),r.getInt(2)});}
      }
      try(var q=c.prepareStatement("UPDATE character_inventory SET stack_count=stack_count+? WHERE id=? AND character_id=? AND equipped=0")){
        for(long[] stack:stacks){if(remaining==0)break;int add=Math.min(remaining,cap-(int)stack[1]);q.setInt(1,add);q.setLong(2,stack[0]);q.setLong(3,cid);if(q.executeUpdate()!=1)throw new java.sql.SQLException("Stack changed");remaining-=add;}
      }
      try(var q=c.prepareStatement("INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) SELECT ?,?,?,?,0,i.Id,i.row_id,coalesce(i.Grade,'LOW'),coalesce(CAST(i.EquipInfo_MaxDurability AS REAL),100),?,0,? FROM ItemInfo i WHERE i.row_id=? AND i.Id=?")){
        while(remaining>0){int slot=freeSlot(c,cid,tab);if(slot<0)return -1;int add=Math.min(remaining,cap);
          q.setLong(1,cid);q.setInt(2,SlotKey.of(slot));q.setInt(3,slot);q.setLong(4,nextSerial(c));q.setInt(5,add);q.setInt(6,tab);q.setLong(7,row);q.setString(8,item);
          if(q.executeUpdate()!=1)throw new IllegalArgumentException("Missing item definition");if(firstNew<0)firstNew=slot;remaining-=add;
        }
      }
      tx.commit();return firstNew; // preserve historical -1 for a stack-only credit
    }catch(Exception e){throw new IllegalStateException("Add inventory atomically",e);}
  }

  private int freeSlot(Connection var1, long var2, int var4) throws Exception {
    boolean[] var5 = new boolean[InventoryCapacityDao.capacity(var1, var2, var4)];

    try (PreparedStatement var6 = var1.prepareStatement(
        "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0 AND slot_index >= 0"
      )) {
      var6.setLong(1, var2);
      var6.setInt(2, var4);

      try (ResultSet var7 = var6.executeQuery()) {
        while (var7.next()) {
          int var8 = var7.getInt(1);
          if (var8 >= 0 && var8 < var5.length) {
            var5[var8] = true;
          }
        }
      }
    }

    for (int var14 = 0; var14 < var5.length; var14++) {
      if (!var5[var14]) {
        return var14;
      }
    }

    return -1;
  }

  private long nextSerial(Connection var1) throws Exception {
    long var4;
    try (
      Statement var2 = var1.createStatement();
      ResultSet var3 = var2.executeQuery("SELECT COALESCE(MAX(item_serial), 100000) + 1 FROM character_inventory");
    ) {
      var4 = var3.next() ? var3.getLong(1) : 100001L;
    }

    return var4;
  }

  public void setOptionChoice(long var1, String var3) {
    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(
          "UPDATE character_inventory SET option_choice=? WHERE id=? AND (option_choice IS NULL OR option_choice='')"
        );
      ) {
        var5.setString(1, var3);
        var5.setLong(2, var1);
        var5.executeUpdate();
      }
    } catch (Exception var12) {
      throw new IllegalStateException("\u5199\u5165\u65f6\u88c5\u5c5e\u6027\u9009\u62e9\u5931\u8d25", var12);
    }
  }

  public FeatureDb.Vip vip(long var1) {
    try (
      Connection var3 = this.db.open();
      PreparedStatement var4 = var3.prepareStatement(
        "SELECT account_id, vip_point, vip_step, last_daily_grant, membership_expire FROM account_vip WHERE account_id=?"
      );
    ) {
      var4.setLong(1, var1);

      try (ResultSet var5 = var4.executeQuery()) {
        return var5.next()
          ? new FeatureDb.Vip(var5.getLong(1), var5.getLong(2), var5.getInt(3), var5.getString(4), var5.getString(5))
          : new FeatureDb.Vip(var1, 0L, 1, null, null);
      }
    } catch (Exception var14) {
      throw new IllegalStateException("\u8bfb\u53d6 VIP \u5931\u8d25", var14);
    }
  }

  public void saveVip(FeatureDb.Vip var1) {
    try {
      try (
        Connection var2 = this.db.open();
        PreparedStatement var3 = var2.prepareStatement(
          "INSERT INTO account_vip(account_id, vip_point, vip_step, last_daily_grant, membership_expire, updated_at) VALUES(?,?,?,?,?, CURRENT_TIMESTAMP) ON CONFLICT(account_id) DO UPDATE SET vip_point=excluded.vip_point, vip_step=excluded.vip_step, last_daily_grant=excluded.last_daily_grant, membership_expire=excluded.membership_expire, updated_at=CURRENT_TIMESTAMP"
        );
      ) {
        var3.setLong(1, var1.accountId());
        var3.setLong(2, var1.point());
        var3.setInt(3, var1.step());
        var3.setString(4, var1.lastDaily());
        var3.setString(5, var1.membershipExpire());
        var3.executeUpdate();
      }
    } catch (Exception var10) {
      throw new IllegalStateException("\u4fdd\u5b58 VIP \u5931\u8d25", var10);
    }
  }

  public String[] vipRuleFor(long var1) {
    try (
      Connection var3 = this.db.open();
      PreparedStatement var4 = var3.prepareStatement("SELECT level, tier, sub FROM vip_level_rule WHERE min_point <= ? ORDER BY min_point DESC LIMIT 1");
    ) {
      var4.setLong(1, var1);

      try (ResultSet var5 = var4.executeQuery()) {
        return var5.next() ? new String[]{var5.getString(1), var5.getString(2), var5.getString(3)} : new String[]{"1", "BRONZE", "1"};
      }
    } catch (Exception var14) {
      log.warn("[feature] \u8bfb\u53d6 VIP \u89c4\u5219\u5931\u8d25: {}", var14.getMessage());
      return new String[]{"1", "BRONZE", "1"};
    }
  }

  public boolean rewardGranted(long var1, int var3) {
    try {
      boolean var7;
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement("SELECT 1 FROM character_vip_reward WHERE character_id=? AND step=?");
      ) {
        var5.setLong(1, var1);
        var5.setInt(2, var3);

        try (ResultSet var6 = var5.executeQuery()) {
          var7 = var6.next();
        }
      }

      return var7;
    } catch (Exception var15) {
      return false;
    }
  }

  public void markReward(long var1, int var3) {
    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement("INSERT OR IGNORE INTO character_vip_reward(character_id, step) VALUES(?,?)");
      ) {
        var5.setLong(1, var1);
        var5.setInt(2, var3);
        var5.executeUpdate();
      }
    } catch (Exception var12) {
      throw new IllegalStateException("\u767b\u8bb0 VIP \u5956\u52b1\u5931\u8d25", var12);
    }
  }

  public void logPurchase(long var1, long var3, String var5, int var6, int var7, String var8) {
    try (
      Connection var9 = this.db.open();
      PreparedStatement var10 = var9.prepareStatement(
        "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point, cash_point_after, result) VALUES(?,?,?,?,?,?)"
      );
    ) {
      var10.setLong(1, var1);
      var10.setLong(2, var3);
      var10.setString(3, var5);
      var10.setInt(4, var6);
      var10.setInt(5, var7);
      var10.setString(6, var8);
      var10.executeUpdate();
    } catch (Exception var17) {
      log.warn("[feature] \u8d2d\u4e70\u65e5\u5fd7\u5199\u5165\u5931\u8d25: {}", var17.getMessage());
    }
  }

  public static record ClaimTransfer(String code, List<FeatureDb.InventoryChange> changes) {
    public boolean ok() {
      return "OK".equals(this.code);
    }
  }

  public static record InvRow(long id, int slot, int tab, long itemRowId, String itemId, int count, boolean equipped, String optionChoice) {
  }

  public static record InventoryChange(FeatureDb.InvRow item, int added) {
  }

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
    int isBuyableVip
  ) {
  }

  public static record SlotMove(FeatureDb.InvRow beforeSource, FeatureDb.InvRow beforeTarget, FeatureDb.InvRow source, FeatureDb.InvRow target) {
  }

  public static record StorageRow(long id, long itemRowId, String itemId, String status, String at, String tab, int slotIndex, int stackCount) {
  }

  public static record Vip(long accountId, long point, int step, String lastDaily, String membershipExpire) {
  }
}
