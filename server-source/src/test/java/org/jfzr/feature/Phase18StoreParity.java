// 【模块职责】在临时 SQLite 中从真实单机商店入口核对成功、拒绝、并发限购及故障回滚。
// 【上游入口与下游输出】接受一份尚不存在的数据库路径，只使用自造角色和商品。
// 【线程模型与不变量】两个购买线程各自开连接；一份商品只能成功一次，不保留部分扣款。
// 【安全修改指南（供人类与轻量 AI 阅读）】不要指向现有存档，必须同时核对钱包、保存箱和流水。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class Phase18StoreParity {
  private static final String COLUMNS =
      "id product_id item_row_id item_id category sub_category price_point on_shelf purchase_limit featured memo "
      + "oid_product product_name item_count usable_class discount_price category_id expire_product kpoint_limit "
      + "account_max_quantity purchase_interval sale_period_start sale_period_end is_refundable is_presentable "
      + "is_cash_usable is_kpoint_usable is_mileage_usable is_gold_usable is_relation_sort_desc product_type "
      + "product_tag limit_product_count sold_count order_category limit_week limit_time is_buyable_vip sort is_new";

  private static void schema(Statement sql) throws Exception {
    String columns = String.join(",", Arrays.stream(COLUMNS.split(" ")).map(c -> c + " NUMERIC").toList());
    sql.execute("CREATE TABLE cash_product(" + columns + ")");
    sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY,cash_point INTEGER,bound_cash_point INTEGER)");
    sql.execute("CREATE TABLE game_character(id,account_id,class_id,level)");
    sql.execute("CREATE TABLE inventory_tab_map(code)");
    sql.execute("CREATE TABLE ItemInfo(row_id,Id,InventoryTab,Name_cn,IconPath,IconPathByGrade_value,EquipInfo_EquipPart)");
    sql.execute("CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY,character_id,item_row_id,item_id,"
        + "product_id,status,tab,slot_index,stack_count)");
    sql.execute("CREATE TABLE cash_purchase_log(account_id,character_id,product_id,price_point,cash_point_after,result)");
    sql.execute("INSERT INTO account VALUES(1,12,4)");
    sql.execute("INSERT INTO game_character VALUES(7,1,1,30)");
    sql.execute("CREATE TRIGGER phase18_abort_log BEFORE INSERT ON cash_purchase_log "
        + "WHEN NEW.product_id='fixture-fail' BEGIN SELECT RAISE(ABORT,'fixture log full'); END");
  }

  private static void offer(Connection c, int id, String product, int price) throws Exception {
    try (var row = c.prepareStatement("INSERT INTO cash_product(id,product_id,item_row_id,item_id,category,"
        + "price_point,on_shelf,purchase_limit,oid_product,product_name,item_count,usable_class,"
        + "account_max_quantity,purchase_interval,is_cash_usable,product_type,sort)"
        + " VALUES(?,?,1,'fixture-gear','GEAR',?,1,1,?,'fixture',2,0,1,0,1,1,0)")) {
      row.setInt(1, id);
      row.setString(2, product);
      row.setInt(3, price);
      row.setInt(4, id);
      row.executeUpdate();
    }
  }

  private static void state(Database db, int cash, int count) throws Exception {
    try (var c = db.open(); var s = c.createStatement(); var r = s.executeQuery(
        "SELECT cash_point,bound_cash_point,(SELECT count(*) FROM character_cash_storage),"
        + "(SELECT count(*) FROM cash_purchase_log) FROM account WHERE id=1")) {
      if (!r.next() || r.getInt(1) != cash || r.getInt(2) != 4
          || r.getInt(3) != count || r.getInt(4) != count) {
        throw new AssertionError("partial debit, delivery or ledger");
      }
    }
  }

  private static void compete(FeatureDb shop) throws Exception {
    try (var pool = Executors.newFixedThreadPool(2)) {
      var start = new CountDownLatch(1);
      java.util.concurrent.Callable<String> buy = () -> {
        start.await();
        return shop.soloPurchase(1, 7, "fixture").code();
      };
      var first = pool.submit(buy);
      var second = pool.submit(buy);
      start.countDown();
      var codes = new java.util.ArrayList<>(java.util.List.of(first.get(), second.get()));
      java.util.Collections.sort(codes);
      if (!codes.equals(java.util.List.of("LIMIT", "OK"))) {
        throw new AssertionError(codes);
      }
    }
  }

  private static void rewardClaims(Database db, FeatureDb shop) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE character_vip_reward(character_id INTEGER NOT NULL,step INTEGER NOT NULL,"
          + "PRIMARY KEY(character_id,step))");
      sql.execute("CREATE TRIGGER fixture_reward_ignore BEFORE INSERT ON character_vip_reward "
          + "WHEN NEW.step=3 BEGIN SELECT RAISE(IGNORE); END");
    }
    var service = new FeatureService(shop);
    var roles = java.util.List.of(7L, 8L);
    try (var pool = Executors.newFixedThreadPool(8)) {
      var start = new CountDownLatch(1);
      var claims = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
      for (int claimant = 0; claimant < 8; claimant++) {
        claims.add(pool.submit(() -> {
          start.await();
          return service.grantStepRewards(1, 3, roles);
        }));
      }
      start.countDown();
      int reported = 0;
      for (var claim : claims) {
        reported += claim.get();
      }
      if (reported != 4 || service.grantStepRewards(1, 3, roles) != 0) {
        throw new AssertionError("VIP claim count must equal the rows actually added: " + reported);
      }
    }
    try (var connection = db.open(); var sql = connection.createStatement();
        var rows = sql.executeQuery("SELECT COUNT(*),MAX(step) FROM character_vip_reward")) {
      if (!rows.next() || rows.getInt(1) != 4 || rows.getInt(2) != 2) {
        throw new AssertionError("VIP role/step ledger mismatch");
      }
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 1 || Files.exists(Path.of(args[0]))) {
      throw new IllegalArgumentException("new test DB required");
    }
    try (var db = new Database(args[0], SoloBalance.from(new Properties()))) {
      try (var c = db.open(); var s = c.createStatement()) {
        schema(s);
        offer(c, 1, "fixture", 3);
        offer(c, 2, "fixture-expensive", 99);
        offer(c, 3, "fixture-fail", 2);
      }
      var shop = new FeatureDb(db);
      if (shop.product("fixture").itemCount() != 2 || !shop.soloPurchase(1, 7, "missing").code().equals("UNAVAILABLE")
          || !shop.soloPurchase(1, 7, "fixture-expensive").code().equals("NO_CASH")) {
        throw new AssertionError();
      }
      try {
        shop.soloPurchase(1, 7, "fixture-fail");
        throw new AssertionError("injected SQLite failure must abort");
      } catch (IllegalStateException expected) {
        if (!(expected.getCause() instanceof java.sql.SQLException)) {
          throw expected;
        }
      }
      state(db, 12, 0);
      compete(shop);
      state(db, 9, 1);
      rewardClaims(db, shop);
      System.out.println("P18-SHOP: UNAVAILABLE,NO_CASH,ROLLBACK,LIMIT,OK; cash=9,bound=4,storage=1,log=1");
    }
  }
}
