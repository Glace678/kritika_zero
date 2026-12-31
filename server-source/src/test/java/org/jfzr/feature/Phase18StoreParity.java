// 【模块职责】在临时 SQLite 中从真实单机商店入口核对成功、拒绝、并发限购及故障回滚。
// 【上游入口与下游输出】接受一份尚不存在的数据库路径，只使用自造角色和商品。
// 【线程模型与不变量】两个购买线程各自开连接；一份商品只能成功一次，不保留部分扣款。
// 【安全修改指南（供人类与轻量 AI 阅读）】不要指向现有存档，必须同时核对钱包、保存箱和流水。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.random.RandomGenerator;
import java.util.stream.IntStream;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.jfzr.balance.SoloBalance;
import org.jfzr.balance.SoloEconomy;
import org.jfzr.economy.SalvageFormulas;
import org.jfzr.data.Database;

public final class Phase18StoreParity {
  private static final String COLUMNS =
      "id product_id item_row_id item_id category sub_category price_point on_shelf purchase_limit featured memo "
      + "oid_product product_name item_count usable_class discount_price category_id expire_product kpoint_limit "
      + "account_max_quantity purchase_interval sale_period_start sale_period_end is_refundable is_presentable "
      + "is_cash_usable is_kpoint_usable is_mileage_usable is_gold_usable is_relation_sort_desc product_type "
      + "product_tag limit_product_count sold_count order_category limit_week limit_time "
      + "is_buyable_vip sort is_new";

  private static void schema(Statement sql) throws Exception {
    String columns = String.join(",", Arrays.stream(COLUMNS.split(" ")).map(c -> c + " NUMERIC").toList());
    sql.execute("CREATE TABLE cash_product(" + columns + ")");
    sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY,cash_point INTEGER,bound_cash_point INTEGER)");
    sql.execute("CREATE TABLE game_character(id,account_id,class_id,level)");
    sql.execute("CREATE TABLE inventory_tab_map(code)");
    sql.execute("CREATE TABLE ItemInfo(row_id,Id,InventoryTab,Name_cn,IconPath,IconPathByGrade_value,EquipInfo_EquipPart)");
    sql.execute("CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY,character_id,item_row_id,item_id,"
        + "product_id,status,tab,slot_index,stack_count)");
    sql.execute("CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY,account_id,character_id,product_id,price_point,cash_point_after,result)");
    sql.execute("INSERT INTO account VALUES(1,12,4)");
    sql.execute("INSERT INTO game_character VALUES(7,1,1,30)");
    sql.execute("CREATE TRIGGER phase18_abort_log BEFORE INSERT ON cash_purchase_log "
        + "WHEN NEW.product_id='fixture-fail' BEGIN SELECT RAISE(ABORT,'fixture log full'); END");
  }

  private static void offer(Connection connection, int id, String product, int price) throws Exception {
    try (var row = connection.prepareStatement("INSERT INTO cash_product(id,product_id,item_row_id,item_id,category,"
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
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(
            "SELECT cash_point,bound_cash_point,(SELECT count(*) FROM character_cash_storage),"
                + "(SELECT count(*) FROM cash_purchase_log) FROM account WHERE id=1")) {
      if (!rows.next() || rows.getInt(1) != cash || rows.getInt(2) != 4
          || rows.getInt(3) != count || rows.getInt(4) != count) {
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
    try (var connection = db.open();
        var sql = connection.createStatement();
        var rows = sql.executeQuery("SELECT COUNT(*),MAX(step) FROM character_vip_reward")) {
      if (!rows.next() || rows.getInt(1) != 4 || rows.getInt(2) != 2) {
        throw new AssertionError("VIP role/step ledger mismatch");
      }
    }
  }

  private static final String[] ORACLE_GRADES = {
      "LOW", "MIDDLE", "HIGH", "RARE", "RARE1", "RARE2", "RARE3", "LEGENDARY", "MYTH",
      "HEAVEN", "rare", null, "UNKNOWN"};
  private static final String[] ORACLE_CATEGORIES = {
      "COMMON", "CONSUME", "MATERIAL", "EQUIPMENT", "WEAPON", "ARMOR", "ACCESSORY",
      "", "OTHER", "equipment", null};

  private static final double[] ORACLE_ROLLS = {0.0125, 0.9375};

  private static int[] oracleLevels() {
    return IntStream.concat(IntStream.rangeClosed(1, 150),
        IntStream.of(-20, 0, 151, 200, Integer.MIN_VALUE, Integer.MAX_VALUE)).toArray();
  }

  private static int[] oracleRange(int start, int end) {
    return IntStream.concat(IntStream.rangeClosed(start, end),
        IntStream.of(Integer.MIN_VALUE, Integer.MAX_VALUE)).toArray();
  }

  private static BufferedWriter newOracleOutput(Path path) throws IOException {
    return Files.newBufferedWriter(path, StandardCharsets.UTF_8,
        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
  }

  private static void writeSoloOracle(Path output) throws IOException {
    try (var out = newOracleOutput(output)) {
      for (int level : oracleLevels()) {
        writeSellLevel(out, level);
        for (int enhance : oracleRange(-1, 21)) {
          out.write("fee\t" + level + "\t" + enhance + "\t"
              + SoloEconomy.enhanceFee(level, enhance) + "\n");
        }
      }
      for (int enhance : oracleRange(-2, 23)) {
        for (int misses : oracleRange(-2, 13)) {
          out.write("chance\t" + enhance + "\t" + misses + "\t"
              + SoloEconomy.enhanceChance(enhance, misses) + "\n");
        }
      }
    }
  }

  private static void writeSellLevel(BufferedWriter out, int level) throws IOException {
    for (int grade = 0; grade < ORACLE_GRADES.length; grade++) {
      for (int category = 0; category < ORACLE_CATEGORIES.length; category++) {
        int amount = SoloEconomy.sell(level, ORACLE_GRADES[grade], ORACLE_CATEGORIES[category]);
        out.write("sell\t" + level + "\t" + grade + "\t" + category + "\t" + amount + "\n");
      }
    }
  }

  private record FixedRoll(double roll) implements RandomGenerator {
    @Override
    public long nextLong() {
      return 0L;
    }

    @Override
    public double nextDouble() {
      return roll;
    }
  }

  private static String decoded(String input) {
    return new String(Base64.getDecoder().decode(input), StandardCharsets.UTF_8);
  }

  private static void writeSalvageOracle(Path resource, Path data, Path quotes, Path prices)
      throws IOException {
    var formulas = new SalvageFormulas(resource);
    var priceKeys = new LinkedHashSet<PriceKey>();
    try (var input = Files.newBufferedReader(data, StandardCharsets.UTF_8);
        var out = newOracleOutput(quotes)) {
      for (String line; (line = input.readLine()) != null; ) {
        String[] row = line.split("\t", -1);
        int level = Integer.parseInt(row[1]);
        String item = decoded(row[0]);
        String grade = decoded(row[2]);
        String tab = decoded(row[3]);
        String part = decoded(row[4]);
        priceKeys.add(new PriceKey(level, grade));
        for (double roll : ORACLE_ROLLS) {
          var quote = formulas.quote(item, level, grade, tab, part, new FixedRoll(roll));
          out.write(quote.outputKey() + "\t" + quote.fee() + "\n");
        }
      }
    }
    try (var out = newOracleOutput(prices)) {
      for (PriceKey key : priceKeys) {
        double value = formulas.equipmentPrice(key.level(), key.grade());
        String grade = Base64.getEncoder().encodeToString(key.grade().getBytes(StandardCharsets.UTF_8));
        out.write(key.level() + "\t" + grade + "\t"
            + Long.toUnsignedString(Double.doubleToRawLongBits(value), 16) + "\n");
      }
    }
  }

  private record PriceKey(int level, String grade) {}

  private static void verifyPurchaseReceipt(String mode, Path path) throws Exception {
    if (Files.exists(path)) {
      throw new IllegalArgumentException("new test DB required");
    }
    try (var db = new Database(path.toString(), SoloBalance.from(new Properties()))) {
      try (var conn = db.open(); var sql = conn.createStatement()) {
        schema(sql);
        offer(conn, 1, "fixture", 3);
        sql.execute("CREATE TRIGGER failed_purchase " + purchaseFault(mode));
      }
      var shop = new FeatureDb(db);
      rejectPurchaseFault(shop, mode);
      state(db, 12, 0);
      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("DROP TRIGGER failed_purchase");
      }
      if (!shop.soloPurchase(1, 7, "fixture").code().equals("OK")) {
        throw new AssertionError("valid purchase retry was not accepted");
      }
      state(db, 9, 1);
      checkExactPurchaseRows(db);
      if (!shop.soloPurchase(1, 7, "fixture").code().equals("LIMIT")) {
        throw new AssertionError("ordinary purchase limit failed after retry");
      }
      state(db, 9, 1);
    }
  }

  private static void rejectPurchaseFault(FeatureDb shop, String mode) throws Exception {
    try {
      shop.soloPurchase(1, 7, "fixture");
      throw new AssertionError("Ordinary purchase receipt fault returned success");
    } catch (org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException rejected) {
      // The R4 cash journal checks the debited wallet before the final order readback.
      if (!mode.equals("wallet-rewrite") && !mode.equals("wallet-delete") && !mode.equals("history-wallet-change")) {
        throw rejected;
      }
    } catch (IllegalStateException expected) {
      if (!(expected.getCause() instanceof java.sql.SQLException)) {
        throw expected;
      }
    }
  }

  private static String purchaseFault(String mode) {
    return switch (mode) {
      case "storage-ignore" -> "BEFORE INSERT ON character_cash_storage BEGIN SELECT RAISE(IGNORE); END";
      case "storage-delete" -> "AFTER INSERT ON character_cash_storage BEGIN DELETE FROM character_cash_storage"
          + " WHERE rowid=NEW.rowid; END";
      case "storage-rewrite" -> "AFTER INSERT ON character_cash_storage BEGIN UPDATE character_cash_storage"
          + " SET stack_count=NEW.stack_count+1 WHERE rowid=NEW.rowid; END";
      case "wallet-rewrite" -> "AFTER UPDATE ON account BEGIN UPDATE account SET cash_point=NEW.cash_point+1"
          + " WHERE id=NEW.id; END";
      case "wallet-delete" -> "AFTER UPDATE ON account BEGIN DELETE FROM account WHERE id=NEW.id; END";
      case "history-ignore" -> "BEFORE INSERT ON cash_purchase_log BEGIN SELECT RAISE(IGNORE); END";
      case "history-delete" -> "AFTER INSERT ON cash_purchase_log BEGIN DELETE FROM cash_purchase_log"
          + " WHERE rowid=NEW.rowid; END";
      case "history-rewrite" -> "AFTER INSERT ON cash_purchase_log BEGIN UPDATE cash_purchase_log"
          + " SET cash_point_after=NEW.cash_point_after+1 WHERE rowid=NEW.rowid; END";
      case "history-split-change" -> "AFTER INSERT ON cash_purchase_log BEGIN UPDATE cash_purchase_log"
          + " SET paid_cash_point=paid_cash_point+1 WHERE rowid=NEW.rowid; END";
      case "storage-link-change" -> "AFTER INSERT ON character_cash_storage BEGIN UPDATE character_cash_storage"
          + " SET purchase_log_id=NEW.purchase_log_id+1 WHERE rowid=NEW.rowid; END";
      case "storage-history-change" -> "AFTER INSERT ON character_cash_storage BEGIN UPDATE cash_purchase_log"
          + " SET price_point=price_point+1 WHERE rowid=NEW.purchase_log_id; END";
      case "history-wallet-change" -> "AFTER INSERT ON cash_purchase_log BEGIN UPDATE account"
          + " SET cash_point=NEW.cash_point_after+1 WHERE id=NEW.account_id; END";
      case "storage-wallet-change" -> "AFTER INSERT ON character_cash_storage BEGIN UPDATE account"
          + " SET bound_cash_point=bound_cash_point+1 WHERE id=1; END";
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static void checkExactPurchaseRows(Database db) throws Exception {
    String query = """
        SELECT (SELECT count(*) FROM character_cash_storage WHERE character_id=7 AND item_row_id=1
          AND item_id='fixture-gear' AND product_id='fixture' AND status='STORED'
          AND tab='PURCHASE' AND stack_count=2),
          (SELECT count(*) FROM cash_purchase_log WHERE account_id=1 AND character_id=7
          AND product_id='fixture' AND price_point=3 AND cash_point_after=9 AND result='OK')
        """;
    try (var conn = db.open();
        var sql = conn.createStatement();
        var row = sql.executeQuery(query)) {
      if (!row.next() || row.getInt(1) != 1 || row.getInt(2) != 1) {
        throw new AssertionError("valid purchase did not persist an exact delivery and receipt");
      }
    }
  }

  private static void injectedStoreFailure(FeatureDb shop) throws Exception {
    try {
      shop.soloPurchase(1, 7, "fixture-fail");
      throw new AssertionError("injected SQLite failure must abort");
    } catch (IllegalStateException expected) {
      if (!(expected.getCause() instanceof java.sql.SQLException)) {
        throw expected;
      }
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && "--classic-solo-oracle".equals(args[0])) {
      writeSoloOracle(Path.of(args[1]));
      return;
    }
    if (args.length == 5 && "--classic-salvage-oracle".equals(args[0])) {
      writeSalvageOracle(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]), Path.of(args[4]));
      return;
    }
    if (args.length == 2 && args[0].startsWith("--purchase-receipt-")) {
      verifyPurchaseReceipt(args[0].substring("--purchase-receipt-".length()), Path.of(args[1]));
      return;
    }
    if (args.length != 1 || Files.exists(Path.of(args[0]))) {
      throw new IllegalArgumentException("new test DB required");
    }
    try (var db = new Database(args[0], SoloBalance.from(new Properties()))) {
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        schema(statement);
        offer(connection, 1, "fixture", 3);
        offer(connection, 2, "fixture-expensive", 99);
        offer(connection, 3, "fixture-fail", 2);
      }
      var shop = new FeatureDb(db);
      if (shop.product("fixture").itemCount() != 2
          || !shop.soloPurchase(1, 7, "missing").code().equals("UNAVAILABLE")
          || !shop.soloPurchase(1, 7, "fixture-expensive").code().equals("NO_CASH")) {
        throw new AssertionError();
      }
      injectedStoreFailure(shop);
      state(db, 12, 0);
      compete(shop);
      state(db, 9, 1);
      rewardClaims(db, shop);
      System.out.println("P18-SHOP: UNAVAILABLE,NO_CASH,ROLLBACK,LIMIT,OK; cash=9,bound=4,storage=1,log=1");
    }
  }
}
