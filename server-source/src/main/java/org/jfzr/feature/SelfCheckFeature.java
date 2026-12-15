// 【模块职责】离线自检本地商店、钱包和持久功能的准备状态。
// 【上游入口与下游输出】CLI 以只读方式复制源数据库快照，在隔离副本经 FeatureDb 检查目录。
// 【线程模型与不变量】合成测试账号只写快照；不得拿真人数据库做执行验证。
// 【安全修改指南（供人类与轻量 AI 阅读）】改检查覆盖隔离复制、错误商品及领取差额。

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

  public SelfCheckFeature() {}

  public static void main(String[] args) throws Exception {
    java.nio.file.Path file;
    if (args.length == 0) {
      file = java.nio.file.Path.of(ServerConfig.load().databasePath());
    } else if (args.length == 1) {
      file = java.nio.file.Path.of(args[0]);
    } else {
      throw new IllegalArgumentException("Usage: SelfCheckFeature [source-database]");
    }

    new SelfCheckFeature().runSnapshot(file);
  }

  public void run(Database source) {
    try {
      runSnapshot(source.file());
    } catch (Exception ex) {
      throw new IllegalStateException("Cannot complete isolated feature check", ex);
    }
  }

  private void runSnapshot(java.nio.file.Path file) throws Exception {
    var source = file.toRealPath();
    var scratch = java.nio.file.Files.createTempDirectory(source.getParent(), ".feature-check-");
    var snapshot = scratch.resolve("snapshot.db");
    try {
      copySnapshot(source, snapshot);
      try (var db = new Database(snapshot.toString())) {
        runIsolated(db);
      }
    } finally {
      for (String name :
          List.of("snapshot.db-wal", "snapshot.db-shm", "snapshot.db-journal", "snapshot.db")) {
        java.nio.file.Files.deleteIfExists(scratch.resolve(name));
      }

      java.nio.file.Files.delete(scratch);
    }
  }

  private static void copySnapshot(java.nio.file.Path source, java.nio.file.Path dest)
      throws Exception {
    Class.forName("org.sqlite.JDBC");
    String url = "jdbc:sqlite:" + source.toRealPath().toUri().toASCIIString() + "?mode=ro";
    try (var readOnly = java.sql.DriverManager.getConnection(url);
        var copy = readOnly.prepareStatement("VACUUM INTO ?")) {
      copy.setString(1, dest.toString());
      copy.execute();
    }
  }

  private void runIsolated(Database inputDatabase) {
    FeatureSchema.apply(inputDatabase);
    FeatureDb featureDb = new FeatureDb(inputDatabase);

    try {
      this.step1Schema(inputDatabase);
      this.step2Products(inputDatabase);
      this.step3Cash(inputDatabase);
      this.step4Storage(inputDatabase, featureDb);
      this.step5Vip(inputDatabase, featureDb);
    } catch (Exception failure) {
      this.fail++;
      System.out.println("[FAIL] \u5f02\u5e38: " + failure);
      failure.printStackTrace();
    } finally {
      this.cleanup(inputDatabase);
    }

    System.out.printf(
        "%n==== \u4e94\u7cfb\u7edf\u81ea\u68c0: %d \u901a\u8fc7 / %d \u5931\u8d25 ====%n",
        this.pass, this.fail);
    if (this.fail > 0) {
      throw new IllegalStateException("SelfCheckFeature \u5931\u8d25 " + this.fail + " \u9879");
    }
  }

  private void check(String checkKey, boolean enabled) {
    if (enabled) {
      this.pass++;
      System.out.println("[ OK ] " + checkKey);
    } else {
      this.fail++;
      System.out.println("[FAIL] " + checkKey);
    }
  }

  private void step1Schema(Database inputDatabase) throws Exception {
    try (Connection connection = inputDatabase.open()) {
      for (String text :
          List.of(
              "cash_product",
              "character_cash_storage",
              "account_vip",
              "character_vip_reward",
              "cash_purchase_log")) {
        this.check("\u8868\u5b58\u5728 " + text, this.tableExists(connection, text));
      }

      this.check(
          "character_inventory.option_choice \u5b58\u5728",
          this.columnExists(connection, "character_inventory", "option_choice"));
    }
  }

  private void step2Products(Database inputDatabase) throws Exception {
    try (Connection connection = inputDatabase.open()) {
      int currentScalar = this.scalar(connection, "SELECT count(*) FROM cash_product");
      this.check(
          "\u5546\u54c1\u79cd\u5b50 > 30000\uff08\u5b9e\u9645 " + currentScalar + "\uff09",
          currentScalar > 30000);
      int localScalar =
          this.scalar(connection, "SELECT count(*) FROM cash_product WHERE category='MEMBERSHIP'");
      this.check(
          "\u4f1a\u5458\u5546\u54c1 3 \u6863\uff08\u5b9e\u9645 " + localScalar + "\uff09",
          localScalar == 3);
      int scalar2 = this.scalar(connection, "SELECT count(*) FROM cash_product WHERE featured=1");
      this.check(
          "\u7cbe\u9009\u5df2\u6807\u8bb0\uff08\u5b9e\u9645 " + scalar2 + "\uff09", scalar2 > 0);
      int wrongPrices =
          this.scalar(
              connection,
              "SELECT COUNT(*) FROM cash_product WHERE"
                  + " (category<>'MEMBERSHIP' AND (price_point<>90 OR discount_price<>90))"
                  + " OR (category='MEMBERSHIP' AND price_point NOT IN (1,90))");
      this.check("普通商品售价/折扣为 90；会员种子价格兼容首次安装和现有库", wrongPrices == 0);
      int invalid =
          this.scalar(
              connection,
              "SELECT COUNT(*) FROM cash_product WHERE on_shelf NOT IN (0,1) OR on_shelf IS NULL");
      int listed = this.scalar(connection, "SELECT COUNT(*) FROM cash_product WHERE on_shelf=1");
      this.check("有可售商品，已上架及保留未上架商品均有有效状态", listed > 0 && invalid == 0);
      int scalar3 =
          this.scalar(
              connection,
              "SELECT count(*) FROM cash_product WHERE category='AVATAR' AND sub_category=''");
      this.check(
          "AVATAR \u5168\u90e8\u6709\u5b50\u5206\u7c7b\uff08\u7f3a\u5931 " + scalar3 + "\uff09",
          scalar3 == 0);
      int scalar4 =
          this.scalar(
              connection,
              "SELECT count(DISTINCT sub_category) FROM cash_product WHERE category='AVATAR' AND sub_category IN ('HEAD','FACE','UPPER','LOWER','HAND','FOOT','BACK','UPPERACC','LOWERACC')");
      this.check("原版装备部位覆盖 9 项（实际 " + scalar4 + "）", scalar4 == 9);
    }
  }

  private void step3Cash(Database inputDatabase) throws Exception {
    FeatureDb featureDb = new FeatureDb(inputDatabase);
    try (var connection = inputDatabase.open();
        var insertAccount =
            connection.prepareStatement("INSERT INTO account(id,login,cash_point) VALUES(?,?,0)")) {
      insertAccount.setLong(1, TEST_ACC);
      insertAccount.setString(2, "local-feature-check-" + java.util.UUID.randomUUID());
      insertAccount.executeUpdate();
      this.check("新合成账号初始点券为 0", featureDb.cashPoint(TEST_ACC) == 0);
    }

    boolean deductCash = featureDb.deductCash(-999001L, 1);
    this.check(
        "\u8d26\u53f7\u4e0d\u5b58\u5728/\u4f59\u989d\u4e0d\u8db3\u65f6\u6263\u51cf\u88ab\u62d2",
        !deductCash);
  }

  private void step4Storage(Database inputDatabase, FeatureDb featureDb) throws Exception {
    this.cleanupStorage(inputDatabase);

    for (int index = 0; index < FeatureConfig.STORAGE_CAP; index++) {
      featureDb.addStorage(-999001L, 15561L, "CN_Avatar_01_C001_High_UPPER_A", "TEST");
    }

    int storageStoredCount = featureDb.storageStoredCount(-999001L);
    this.check(
        "\u4fdd\u5b58\u7bb1\u4e0a\u9650 "
            + FeatureConfig.STORAGE_CAP
            + "\uff08\u5b9e\u9645 "
            + storageStoredCount
            + "\uff09",
        storageStoredCount == FeatureConfig.STORAGE_CAP);
    FeatureService featureService = new FeatureService(featureDb);
    FeatureService.Result result =
        featureService.purchase(-999001L, -999001L, "___NOT_A_PRODUCT___");
    this.check(
        "\u672a\u77e5\u5546\u54c1\u8d2d\u4e70\u88ab\u62d2",
        !result.ok() && "NO_PRODUCT".equals(result.code()));
    FeatureService.Result currentResult = featureService.claim(-999001L, -999001L, -1L);
    this.check("\u65e0\u6548\u9886\u53d6\u88ab\u62d2", !currentResult.ok());
    this.check(
        "\u65e0\u6548\u9886\u53d6\u540e\u4ecd\u4e3a\u672a\u9886\u53d6",
        featureDb.storageStoredCount(-999001L) == FeatureConfig.STORAGE_CAP);
  }

  private void step5Vip(Database inputDatabase, FeatureDb featureDb) throws Exception {
    this.cleanupVip(inputDatabase);
    FeatureService featureService = new FeatureService(featureDb);
    boolean dailyVip = featureService.dailyVip(-999001L);
    boolean currentDailyVip = featureService.dailyVip(-999001L);
    this.check("\u6bcf\u65e5\u9996\u6b21\u767b\u5f55\u53d1\u653e", dailyVip);
    this.check("\u540c\u65e5\u4e0d\u91cd\u590d\u53d1\u653e", !currentDailyVip);
    FeatureDb.Vip vip = featureDb.vip(-999001L);
    this.check(
        "\u79ef\u5206 = "
            + FeatureConfig.DAILY_VIP_POINT
            + "\uff08\u5b9e\u9645 "
            + vip.point()
            + "\uff09",
        vip.point() == (long) FeatureConfig.DAILY_VIP_POINT);
    this.check("\u6bb5\u4f4d 0\u21921", FeatureConfig.stepFor(0L) == 1);
    this.check("\u6bb5\u4f4d 100\u21922", FeatureConfig.stepFor(100L) == 2);
    this.check("\u6bb5\u4f4d 2199\u21926", FeatureConfig.stepFor(2199L) == 6);
    this.check("\u6bb5\u4f4d 2200\u21927", FeatureConfig.stepFor(2200L) == 7);
    this.check(
        "\u79ef\u5206\u4e0d\u6e05\u96f6\uff08\u7d2f\u52a0\u540e \u2265 \u521d\u59cb\uff09",
        featureDb.vip(-999001L).point() >= (long) FeatureConfig.DAILY_VIP_POINT);
  }

  private void cleanup(Database inputDatabase) {
    this.cleanupStorage(inputDatabase);
    this.cleanupVip(inputDatabase);
  }

  private void cleanupStorage(Database inputDatabase) {
    try (Connection connection = inputDatabase.open();
        PreparedStatement deleteCharacterCashStorage =
            connection.prepareStatement(
                "DELETE FROM character_cash_storage WHERE character_id=?"); ) {
      deleteCharacterCashStorage.setLong(1, -999001L);
      deleteCharacterCashStorage.executeUpdate();
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot reset isolated storage fixture", failure);
    }
  }

  private void cleanupVip(Database inputDatabase) {
    try (Connection connection = inputDatabase.open();
        PreparedStatement deleteAccountVip =
            connection.prepareStatement("DELETE FROM account_vip WHERE account_id=?"); ) {
      deleteAccountVip.setLong(1, -999001L);
      deleteAccountVip.executeUpdate();
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot reset isolated loyalty fixture", failure);
    }

    try (Connection currentConnection = inputDatabase.open();
        PreparedStatement deleteCharacterVipReward =
            currentConnection.prepareStatement(
                "DELETE FROM character_vip_reward WHERE character_id=?"); ) {
      deleteCharacterVipReward.setLong(1, -999001L);
      deleteCharacterVipReward.executeUpdate();
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot reset isolated loyalty fixture", currentFailure);
    }
  }

  private boolean tableExists(Connection connection, String tableExistsKey) throws Exception {
    boolean enabled;
    try (PreparedStatement findSqliteMaster =
        connection.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      findSqliteMaster.setString(1, tableExistsKey);

      try (ResultSet rows = findSqliteMaster.executeQuery()) {
        enabled = rows.next();
      }
    }

    return enabled;
  }

  private boolean columnExists(
      Connection connection, String columnExistsKey, String inputColumnExistsKey) throws Exception {
    try (PreparedStatement statement =
            connection.prepareStatement("PRAGMA table_info(" + columnExistsKey + ")");
        ResultSet rows = statement.executeQuery(); ) {
      while (rows.next()) {
        if (inputColumnExistsKey.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
    }

    return false;
  }

  private int scalar(Connection connection, String scalarKey) throws Exception {
    int number;
    try (PreparedStatement statement = connection.prepareStatement(scalarKey);
        ResultSet rows = statement.executeQuery(); ) {
      number = rows.next() ? rows.getInt(1) : 0;
    }

    return number;
  }
}
