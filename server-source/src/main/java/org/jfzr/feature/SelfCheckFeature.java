package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;

public final class SelfCheckFeature {
  private static final long TEST_CHAR = -999001L;
  private static final long TEST_ACC = -999001L;
  private int pass;
  private int fail;

  public SelfCheckFeature() {
  }

  public static void main(String[] args) throws Exception {
    java.nio.file.Path file;
    if (args.length == 0) file = java.nio.file.Path.of(ServerConfig.load().databasePath());
    else if (args.length == 1) file = java.nio.file.Path.of(args[0]);
    else throw new IllegalArgumentException("Usage: SelfCheckFeature [source-database]");
    new SelfCheckFeature().runSnapshot(file);
  }

  public void run(Database source) {
    try { runSnapshot(source.file()); }
    catch (Exception ex) { throw new IllegalStateException("Cannot complete isolated feature check", ex); }
  }

  private void runSnapshot(java.nio.file.Path file) throws Exception {
    var source = file.toRealPath();
    var scratch = java.nio.file.Files.createTempDirectory(source.getParent(), ".feature-check-");
    var snapshot = scratch.resolve("snapshot.db");
    try {
      copySnapshot(source, snapshot);
      try (var db = new Database(snapshot.toString())) { runIsolated(db); }
    } finally {
      for (String name : List.of("snapshot.db-wal","snapshot.db-shm","snapshot.db-journal","snapshot.db"))
        java.nio.file.Files.deleteIfExists(scratch.resolve(name));
      java.nio.file.Files.delete(scratch);
    }
  }

  private static void copySnapshot(java.nio.file.Path source, java.nio.file.Path dest) throws Exception {
    Class.forName("org.sqlite.JDBC");
    String url = "jdbc:sqlite:" + source.toRealPath().toUri().toASCIIString() + "?mode=ro";
    try (var readOnly = java.sql.DriverManager.getConnection(url);
         var copy = readOnly.prepareStatement("VACUUM INTO ?")) {
      copy.setString(1, dest.toString());
      copy.execute();
    }
  }

  private void runIsolated(Database var1) {
    FeatureSchema.apply(var1);
    FeatureDb var2 = new FeatureDb(var1);

    try {
      this.step1Schema(var1);
      this.step2Products(var1);
      this.step3Cash(var1);
      this.step4Storage(var1, var2);
      this.step5Vip(var1, var2);
    } catch (Exception var7) {
      this.fail++;
      System.out.println("[FAIL] \u5f02\u5e38: " + var7);
      var7.printStackTrace();
    } finally {
      this.cleanup(var1);
    }

    System.out.printf("%n==== \u4e94\u7cfb\u7edf\u81ea\u68c0: %d \u901a\u8fc7 / %d \u5931\u8d25 ====%n", this.pass, this.fail);
    if (this.fail > 0) {
      throw new IllegalStateException("SelfCheckFeature \u5931\u8d25 " + this.fail + " \u9879");
    }
  }

  private void check(String var1, boolean var2) {
    if (var2) {
      this.pass++;
      System.out.println("[ OK ] " + var1);
    } else {
      this.fail++;
      System.out.println("[FAIL] " + var1);
    }
  }

  private void step1Schema(Database var1) throws Exception {
    try (Connection var2 = var1.open()) {
      for (String var4 : List.of("cash_product", "character_cash_storage", "account_vip", "character_vip_reward", "cash_purchase_log")) {
        this.check("\u8868\u5b58\u5728 " + var4, this.tableExists(var2, var4));
      }

      this.check("character_inventory.option_choice \u5b58\u5728", this.columnExists(var2, "character_inventory", "option_choice"));
    }
  }

  private void step2Products(Database var1) throws Exception {
    try (Connection var2 = var1.open()) {
      int var3 = this.scalar(var2, "SELECT count(*) FROM cash_product");
      this.check("\u5546\u54c1\u79cd\u5b50 > 30000\uff08\u5b9e\u9645 " + var3 + "\uff09", var3 > 30000);
      int var4 = this.scalar(var2, "SELECT count(*) FROM cash_product WHERE category='MEMBERSHIP'");
      this.check("\u4f1a\u5458\u5546\u54c1 3 \u6863\uff08\u5b9e\u9645 " + var4 + "\uff09", var4 == 3);
      int var5 = this.scalar(var2, "SELECT count(*) FROM cash_product WHERE featured=1");
      this.check("\u7cbe\u9009\u5df2\u6807\u8bb0\uff08\u5b9e\u9645 " + var5 + "\uff09", var5 > 0);
      int wrongPrices = this.scalar(var2, "SELECT COUNT(*) FROM cash_product WHERE"
          + " (category<>'MEMBERSHIP' AND (price_point<>90 OR discount_price<>90))"
          + " OR (category='MEMBERSHIP' AND price_point NOT IN (1,90))");
      this.check("普通商品售价/折扣为 90；会员种子价格兼容首次安装和现有库", wrongPrices==0);
      int invalid = this.scalar(var2, "SELECT COUNT(*) FROM cash_product WHERE on_shelf NOT IN (0,1) OR on_shelf IS NULL");
      int listed = this.scalar(var2, "SELECT COUNT(*) FROM cash_product WHERE on_shelf=1");
      this.check("有可售商品，已上架及保留未上架商品均有有效状态", listed>0 && invalid==0);
      int var9 = this.scalar(var2, "SELECT count(*) FROM cash_product WHERE category='AVATAR' AND sub_category=''");
      this.check("AVATAR \u5168\u90e8\u6709\u5b50\u5206\u7c7b\uff08\u7f3a\u5931 " + var9 + "\uff09", var9 == 0);
      int var10 = this.scalar(
        var2,
        "SELECT count(DISTINCT sub_category) FROM cash_product WHERE category='AVATAR' AND sub_category IN ('HEAD','FACE','UPPER','LOWER','HAND','FOOT','BACK','UPPERACC','LOWERACC')"
      );
      this.check("原版装备部位覆盖 9 项（实际 " + var10 + "）", var10 == 9);
    }
  }

  private void step3Cash(Database var1) throws Exception {
    FeatureDb var2 = new FeatureDb(var1);
    try (var c = var1.open(); var q = c.prepareStatement("INSERT INTO account(id,login,cash_point) VALUES(?,?,0)")) {
      q.setLong(1, TEST_ACC); q.setString(2, "local-feature-check-" + java.util.UUID.randomUUID());
      q.executeUpdate();
      this.check("新合成账号初始点券为 0", var2.cashPoint(TEST_ACC) == 0);
    }

    boolean var9 = var2.deductCash(-999001L, 1);
    this.check("\u8d26\u53f7\u4e0d\u5b58\u5728/\u4f59\u989d\u4e0d\u8db3\u65f6\u6263\u51cf\u88ab\u62d2", !var9);
  }

  private void step4Storage(Database var1, FeatureDb var2) throws Exception {
    this.cleanupStorage(var1);

    for (int var3 = 0; var3 < FeatureConfig.STORAGE_CAP; var3++) {
      var2.addStorage(-999001L, 15561L, "CN_Avatar_01_C001_High_UPPER_A", "TEST");
    }

    int var7 = var2.storageStoredCount(-999001L);
    this.check("\u4fdd\u5b58\u7bb1\u4e0a\u9650 " + FeatureConfig.STORAGE_CAP + "\uff08\u5b9e\u9645 " + var7 + "\uff09", var7 == FeatureConfig.STORAGE_CAP);
    FeatureService var4 = new FeatureService(var2);
    FeatureService.Result var5 = var4.purchase(-999001L, -999001L, "___NOT_A_PRODUCT___");
    this.check("\u672a\u77e5\u5546\u54c1\u8d2d\u4e70\u88ab\u62d2", !var5.ok() && "NO_PRODUCT".equals(var5.code()));
    FeatureService.Result var6 = var4.claim(-999001L, -999001L, -1L);
    this.check("\u65e0\u6548\u9886\u53d6\u88ab\u62d2", !var6.ok());
    this.check("\u65e0\u6548\u9886\u53d6\u540e\u4ecd\u4e3a\u672a\u9886\u53d6", var2.storageStoredCount(-999001L) == FeatureConfig.STORAGE_CAP);
  }

  private void step5Vip(Database var1, FeatureDb var2) throws Exception {
    this.cleanupVip(var1);
    FeatureService var3 = new FeatureService(var2);
    boolean var4 = var3.dailyVip(-999001L);
    boolean var5 = var3.dailyVip(-999001L);
    this.check("\u6bcf\u65e5\u9996\u6b21\u767b\u5f55\u53d1\u653e", var4);
    this.check("\u540c\u65e5\u4e0d\u91cd\u590d\u53d1\u653e", !var5);
    FeatureDb.Vip var6 = var2.vip(-999001L);
    this.check(
      "\u79ef\u5206 = " + FeatureConfig.DAILY_VIP_POINT + "\uff08\u5b9e\u9645 " + var6.point() + "\uff09", var6.point() == (long)FeatureConfig.DAILY_VIP_POINT
    );
    this.check("\u6bb5\u4f4d 0\u21921", FeatureConfig.stepFor(0L) == 1);
    this.check("\u6bb5\u4f4d 100\u21922", FeatureConfig.stepFor(100L) == 2);
    this.check("\u6bb5\u4f4d 2199\u21926", FeatureConfig.stepFor(2199L) == 6);
    this.check("\u6bb5\u4f4d 2200\u21927", FeatureConfig.stepFor(2200L) == 7);
    this.check(
      "\u79ef\u5206\u4e0d\u6e05\u96f6\uff08\u7d2f\u52a0\u540e \u2265 \u521d\u59cb\uff09", var2.vip(-999001L).point() >= (long)FeatureConfig.DAILY_VIP_POINT
    );
  }

  private void cleanup(Database var1) {
    this.cleanupStorage(var1);
    this.cleanupVip(var1);
  }

  private void cleanupStorage(Database var1) {
    try (
      Connection var2 = var1.open();
      PreparedStatement var3 = var2.prepareStatement("DELETE FROM character_cash_storage WHERE character_id=?");
    ) {
      var3.setLong(1, -999001L);
      var3.executeUpdate();
    } catch (Exception var10) {
      throw new IllegalStateException("Cannot reset isolated storage fixture", var10);
    }
  }

  private void cleanupVip(Database var1) {
    try (
      Connection var2 = var1.open();
      PreparedStatement var3 = var2.prepareStatement("DELETE FROM account_vip WHERE account_id=?");
    ) {
      var3.setLong(1, -999001L);
      var3.executeUpdate();
    } catch (Exception var15) {
      throw new IllegalStateException("Cannot reset isolated loyalty fixture", var15);
    }

    try (
      Connection var16 = var1.open();
      PreparedStatement var17 = var16.prepareStatement("DELETE FROM character_vip_reward WHERE character_id=?");
    ) {
      var17.setLong(1, -999001L);
      var17.executeUpdate();
    } catch (Exception var12) {
      throw new IllegalStateException("Cannot reset isolated loyalty fixture", var12);
    }
  }

  private boolean tableExists(Connection var1, String var2) throws Exception {
    boolean var5;
    try (PreparedStatement var3 = var1.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      var3.setString(1, var2);

      try (ResultSet var4 = var3.executeQuery()) {
        var5 = var4.next();
      }
    }

    return var5;
  }

  private boolean columnExists(Connection var1, String var2, String var3) throws Exception {
    try (
      PreparedStatement var4 = var1.prepareStatement("PRAGMA table_info(" + var2 + ")");
      ResultSet var5 = var4.executeQuery();
    ) {
      while (var5.next()) {
        if (var3.equalsIgnoreCase(var5.getString("name"))) {
          return true;
        }
      }
    }

    return false;
  }

  private int scalar(Connection var1, String var2) throws Exception {
    int var5;
    try (
      PreparedStatement var3 = var1.prepareStatement(var2);
      ResultSet var4 = var3.executeQuery();
    ) {
      var5 = var4.next() ? var4.getInt(1) : 0;
    }

    return var5;
  }
}
