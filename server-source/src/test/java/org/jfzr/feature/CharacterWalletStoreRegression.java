// 【职责】通过本地合成 SQLite 夹具验证 CharacterWalletStore 钱包读取成功、空行与失败传播。
// 【上下游】FeatureDb 与 CharacterWalletStore 钱包查询入口；仅使用临时目录 SQLite，不接触正式存档。
// 【线程模型与不变量】正常角色返回真实余额，缺失角色/账号返回 0，gold 与非缺列 boundCashPoint 异常抛出 IllegalStateException，仅缺 bound_cash_point 列保留旧库 0 回退。
// 【复核】验证正常金币与绑定点券、缺失记录、缺表/缺列/关闭库 SQL 失败与 boundCashPoint 旧库兼容路径。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.CashPointJournal;

public final class CharacterWalletStoreRegression {
  private CharacterWalletStoreRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = args.length > 0
        ? Files.createDirectories(Path.of(args[0]))
        : Files.createTempDirectory("character-wallet-store-");
    checkNormalAndMissingGold(root.resolve("normal.sqlite"));
    checkMissingTableThrows(root.resolve("missing-table.sqlite"));
    checkMissingGoldColumnThrows(root.resolve("missing-column.sqlite"));
    checkBoundCashLegacyFallback(root.resolve("legacy-bound-cash.sqlite"));
    checkNormalAndMissingBoundCash(root.resolve("normal-bound-cash.sqlite"));
    checkMissingAccountTableBoundCashThrows(root.resolve("missing-account-table.sqlite"));
    checkClosedDatabaseBoundCashThrows(root.resolve("closed-bound-cash.sqlite"));
    checkCashJournalCreditCapAndShopShortWindowReplay(root.resolve("cash-journal-replay.sqlite"));
    System.out.println("PASS CharacterWalletStore gold failure propagation, legacy boundCashPoint fallback, and cash journal replay guard");
  }

  private static void checkNormalAndMissingGold(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL)");
        sql.execute("INSERT INTO game_character(id, gold) VALUES(101, 5000000123), (102, 0)");
      }
      FeatureDb wallet = new FeatureDb(db);
      require(wallet.gold(101L) == 5_000_000_123L, "existing character gold mismatch");
      require(wallet.gold(102L) == 0L, "zero gold character mismatch");
      require(wallet.gold(999L) == 0L, "missing character should return 0L");
    }
  }

  private static void checkMissingTableThrows(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      FeatureDb wallet = new FeatureDb(db);
      expectGoldFailure(wallet, 404L, "missing game_character table");
    }
  }

  private static void checkMissingGoldColumnThrows(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY)");
        sql.execute("INSERT INTO game_character(id) VALUES(505)");
      }
      FeatureDb wallet = new FeatureDb(db);
      expectGoldFailure(wallet, 505L, "missing gold column");
    }
  }

  private static void checkBoundCashLegacyFallback(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, cash_point INTEGER NOT NULL)");
        sql.execute("INSERT INTO account(id, cash_point) VALUES(7, 320)");
      }
      FeatureDb wallet = new FeatureDb(db);
      require(wallet.cashPoint(7L) == 320, "cashPoint read mismatch");
      require(wallet.cashPoint(8L) == 0, "missing account cashPoint should return 0");
      require(wallet.boundCashPoint(7L) == 0, "legacy schema without bound_cash_point should fall back to 0");
    }
  }

  private static void checkNormalAndMissingBoundCash(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute(
            "CREATE TABLE account(id INTEGER PRIMARY KEY, cash_point INTEGER NOT NULL,"
                + " bound_cash_point INTEGER NOT NULL)");
        sql.execute(
            "INSERT INTO account(id, cash_point, bound_cash_point) VALUES(11, 320, 450), (12, 0, 0)");
      }
      FeatureDb wallet = new FeatureDb(db);
      require(wallet.boundCashPoint(11L) == 450, "existing account boundCashPoint mismatch");
      require(wallet.boundCashPoint(12L) == 0, "zero boundCashPoint account mismatch");
      require(wallet.boundCashPoint(999L) == 0, "missing account boundCashPoint should return 0");
    }
  }

  private static void checkMissingAccountTableBoundCashThrows(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      FeatureDb wallet = new FeatureDb(db);
      expectBoundCashFailure(wallet, 404L, "missing account table");
    }
  }

  private static void checkClosedDatabaseBoundCashThrows(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute(
          "CREATE TABLE account(id INTEGER PRIMARY KEY, cash_point INTEGER NOT NULL,"
              + " bound_cash_point INTEGER NOT NULL)");
      sql.execute("INSERT INTO account(id, cash_point, bound_cash_point) VALUES(77, 100, 50)");
    }
    FeatureDb wallet = new FeatureDb(db);
    db.close();
    expectBoundCashFailure(wallet, 77L, "closed database");
  }

  private static void expectGoldFailure(FeatureDb wallet, long goldId, String scenario) {
    try {
      wallet.gold(goldId);
      throw new AssertionError("expected IllegalStateException for " + scenario);
    } catch (IllegalStateException failure) {
      require(failure.getMessage() != null && failure.getMessage().contains(Long.toString(goldId)),
          "failure message missing goldId for " + scenario + ": " + failure.getMessage());
      require(failure.getCause() instanceof SQLException,
          "failure cause should be SQLException for " + scenario + ": " + failure.getCause());
    }
  }

  private static void expectBoundCashFailure(FeatureDb wallet, long accountId, String scenario) {
    try {
      wallet.boundCashPoint(accountId);
      throw new AssertionError("expected IllegalStateException for " + scenario);
    } catch (IllegalStateException failure) {
      require(
          failure.getMessage() != null && failure.getMessage().contains(Long.toString(accountId)),
          "failure message missing accountId for " + scenario + ": " + failure.getMessage());
      require(failure.getCause() instanceof SQLException,
          "failure cause should be SQLException for " + scenario + ": " + failure.getCause());
    }
  }

  private static void checkCashJournalCreditCapAndShopShortWindowReplay(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      db.applySchema();
      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("""
            CREATE TABLE IF NOT EXISTS character_inventory(
              id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,
              slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,
              item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,
              item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,
              grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100,
              stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,
              enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP,
              option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0
            )""");
        FeatureStorageLayout.createTables(conn);
        FeatureStorageLayout.addColumns(conn);
        sql.execute("""
            CREATE TABLE IF NOT EXISTS ItemInfo (
              row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, Name_cn TEXT DEFAULT '',
              IconPath TEXT DEFAULT '', IconPathByGrade_value TEXT DEFAULT '',
              EquipInfo_EquipPart TEXT DEFAULT '',
              InventoryTab TEXT NOT NULL, MaxStackCount INTEGER NOT NULL DEFAULT 1,
              Grade TEXT DEFAULT 'NORMAL', EquipInfo_MaxDurability REAL DEFAULT 100
            )""");
        sql.execute("INSERT OR REPLACE INTO ItemInfo VALUES (10, 'Cash_Potion', 'CashPotion', '', '', '', 'CONSUME_TAB', 5, 'RARE', 100)");
        sql.execute("INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point)"
            + " VALUES(1,'ReplayAlice','h',2000,50)");
        sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
            + " VALUES(101,1,0,'ReplayAlice',1,60,0,0)");
        sql.execute("""
            INSERT INTO cash_product(product_id,oid_product,product_name,category,price_point,on_shelf,
              product_type,is_cash_usable,is_kpoint_usable,item_row_id,item_id,item_count,memo)
            VALUES ('prod_solo',2001,'SoloPack','PACKAGE',300,1,1,1,1,10,'Cash_Potion',1,''),
                   ('JFZR_Membership_30D',2002,'Vip30','MEMBERSHIP',200,1,2,1,0,0,'',1,'30'),
                   ('entitlement_slot',9001,'Slot','ENTITLEMENT',150,1,1,1,0,0,'',1,'')
            """);
        sql.execute("""
            CREATE TABLE IF NOT EXISTS direct_purchase_product(
              oid_product INTEGER PRIMARY KEY, product_id TEXT DEFAULT '#direct#',
              price INTEGER NOT NULL, discount_price INTEGER NOT NULL DEFAULT 0,
              is_cash_usable INTEGER NOT NULL DEFAULT 1, is_gold_usable INTEGER NOT NULL DEFAULT 0,
              enabled INTEGER NOT NULL DEFAULT 1)
            """);
        sql.execute("""
            INSERT INTO direct_purchase_product(oid_product,product_id,price,discount_price,
              is_cash_usable,is_gold_usable,enabled)
            VALUES (104100301,'#direct#',150,150,1,0,1)
            """);
      }
      FeatureDb featureDb = new FeatureDb(db);
      AtomicLong clockMs = new AtomicLong(5_000L);
      CashPointJournal.ReplayKeyWindow window =
          new CashPointJournal.ReplayKeyWindow(CashPointJournal.DEFAULT_REPLAY_WINDOW_MS, clockMs::get);

      // 1. 0xC30D 单机主商城 3 秒短窗重复发包被 Duplicate cash settlement 拒绝
      String c30dKey1 = window.resolve("shop-c30d", "101", "sess-1", "body-c30d");
      var solo1 = CashShopStore.soloPurchase(featureDb, 1L, 101L, "prod_solo", c30dKey1);
      require(solo1.ok(), "0xC30D 首次单机购买成功");
      int cashAfterSolo1 = featureDb.cashPoint(1L);
      clockMs.set(6_500L);
      String c30dKey2 = window.resolve("shop-c30d", "101", "sess-1", "body-c30d");
      require(c30dKey1.equals(c30dKey2), "3 秒内 0xC30D 键一致");
      expectDuplicateCashRejection(
          () -> CashShopStore.soloPurchase(featureDb, 1L, 101L, "prod_solo", c30dKey2),
          "0xC30D solo duplicate");
      require(featureDb.cashPoint(1L) == cashAfterSolo1, "0xC30D 重复购买未二次扣费");

      // 2. 0x16C3 会员购买 3 秒短窗重复发包被 Duplicate cash settlement 拒绝
      String memKey1 = window.resolve("shop-16c3", "101", "sess-1", "57");
      var mem1 = FeatureLedger.purchase(featureDb, 1L, 101L, "JFZR_Membership_30D", 0x16C3, memKey1);
      require(mem1.ok(), "0x16C3 首次会员购买成功");
      int cashAfterMem1 = featureDb.cashPoint(1L);
      clockMs.set(7_500L);
      String memKey2 = window.resolve("shop-16c3", "101", "sess-1", "57");
      require(memKey1.equals(memKey2), "3 秒内 0x16C3 键一致");
      expectDuplicateCashRejection(
          () -> FeatureLedger.purchase(featureDb, 1L, 101L, "JFZR_Membership_30D", 0x16C3, memKey2),
          "0x16C3 membership duplicate");
      require(featureDb.cashPoint(1L) == cashAfterMem1, "0x16C3 重复购买未二次扣费");

      // 3. P12 权益点券消费 3 秒短窗重复发包被 Duplicate cash settlement 拒绝
      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      P12EntitlementTransactions.ensureQuotaSchema(stateDao);
      P12EntitlementTransactions.ensurePointLedgerSchema(stateDao);
      String p12Key1 = P12EntitlementTransactions.resolvePurchaseRequestKey(
          window, 1L, 101, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, 104100301L);
      stateDao.runAtomic(
          true,
          conn ->
              P12EntitlementTransactions.executePurchaseInTx(
                  conn,
                  101,
                  P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT,
                  104100301L,
                  "premium_player_slot",
                  0L,
                  0L,
                  null,
                  0,
                  null,
                  null,
                  clockMs.get(),
                  null,
                  p12Key1));
      int cashAfterP12 = featureDb.cashPoint(1L);
      clockMs.set(8_000L);
      String p12Key2 = P12EntitlementTransactions.resolvePurchaseRequestKey(
          window, 1L, 101, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, 104100301L);
      require(p12Key1.equals(p12Key2), "3 秒内 P12 消费键一致");
      expectDuplicateCashRejection(
          () ->
              stateDao.runAtomic(
                  true,
                  conn ->
                      P12EntitlementTransactions.executePurchaseInTx(
                          conn,
                          101,
                          P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT,
                          104100301L,
                          "premium_player_slot",
                          0L,
                          0L,
                          null,
                          0,
                          null,
                          null,
                          clockMs.get(),
                          null,
                          p12Key2)),
          "P12 cashshop duplicate");
      require(featureDb.cashPoint(1L) == cashAfterP12, "P12 重复消费未二次扣费");

      // 4. CashPointJournal.credit 绑定点券入账与超上限校验
      try (var conn = db.open(); var tx = new WriteTxn(conn)) {
        try (var st = conn.createStatement()) {
          st.execute("UPDATE account SET cash_point=cash_point+20, bound_cash_point=bound_cash_point+30 WHERE id=1");
        }
        long expectedCash = cashAfterP12 + 20L;
        long expectedBound;
        try (var st = conn.createStatement();
            var rs = st.executeQuery("SELECT bound_cash_point FROM account WHERE id=1")) {
          require(rs.next(), "account row missing");
          expectedBound = rs.getLong(1);
        }
        CashPointJournal.credit(
            conn, 0x5706, "wallet-credit-test:1", 1L, "cash_shop_refund", 20L, 30L, expectedCash, expectedBound);
        boolean capRejected = false;
        try {
          CashPointJournal.credit(
              conn, 0x5706, "wallet-credit-cap", 1L, "cash_shop_refund", 10L, 0L, (long) Integer.MAX_VALUE + 1L, 0L);
        } catch (BusinessRejectionException expected) {
          capRejected = true;
        }
        require(capRejected, "CashPointJournal.credit 拒绝超过 Integer.MAX_VALUE 的余额");
        tx.commit();
      }
      require(featureDb.cashPoint(1L) == cashAfterP12 + 20, "CashPointJournal.credit 后 cash_point 一致");
    }
  }

  private static void expectDuplicateCashRejection(Runnable action, String scenario) {
    try {
      action.run();
      throw new AssertionError("expected Duplicate cash settlement for " + scenario);
    } catch (BusinessRejectionException expected) {
      require("Duplicate cash settlement".equals(expected.getMessage()),
          "unexpected rejection message for " + scenario + ": " + expected.getMessage());
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
