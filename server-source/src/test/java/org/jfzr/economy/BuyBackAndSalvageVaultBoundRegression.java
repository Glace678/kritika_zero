// 【模块职责】验证商店回购与恢复保险箱端到端持久化 is_bound、旧库懒迁移、缺列 fail-closed 与并发守恒。
// 【上游入口与下游输出】驱动 TownShopSync.sell、BuyBackService 与 SalvageRecoveryVault/SalvageVaultSnapshot 验证 SQLite 持久化。
// 【线程模型与不变量】独立临时库执行单线程与双线程并发测试；已绑定装备不得解绑，缺列含绑定票据必回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 schema.sql、BuyBackService 或 SalvageVaultSnapshot 后运行本回归。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;

public final class BuyBackAndSalvageVaultBoundRegression {
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String GEAR_ID = "EQ_Test_Bound_Sword_01";

  private BuyBackAndSalvageVaultBoundRegression() {}

  public static void main(String[] args) throws Exception {
    verifyBuyBackBoundAndConcurrent();
    verifyBuyBackLegacyAndFailClosed();
    verifySalvageVaultWithBoundColumn(true);
    verifySalvageVaultWithBoundColumn(false);
    verifySalvageVaultLegacyUpgradeAndFailClosed();
    System.out.println("BuyBackAndSalvageVaultBoundRegression PASS");
  }

  private static void verifyBuyBackBoundAndConcurrent() throws Exception {
    Path dir = Files.createTempDirectory("buyback-bound-modern-");
    try (Database db = new Database(dir.resolve("modern.db").toString(), SoloBalance.VANILLA)) {
      setupDb(db, true, true);
      verifySingleAndBatchBoundRoundtrip(db);
      verifyConcurrentBoundRepurchase(db);
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifySingleAndBatchBoundRoundtrip(Database db) throws Exception {
    EconomyTransaction.write(
        db,
        c -> {
          insertGear(c, 101L, 0, 1, 5101L, 9, true, true, 1);
          insertStatus(c, 101L, "AttackPower", 245.5);
          insertGear(c, 102L, 0, 2, 5102L, 7, true, true, 1);
          insertStatus(c, 102L, "CritRate", 18.0);
          insertGear(c, 103L, 0, 3, 5103L, 3, true, true, 0);
          return null;
        });

    long goldStart = readGold(db);
    TownShopSync.sell(db, OWNER, VENDOR, 0, 1, 1);
    TownShopSync.sell(db, OWNER, VENDOR, 0, 3, 1);

    // Simulate 0xFA1F batch sell sharing BuyBackService.remember contract
    long batchTicket =
        EconomyTransaction.write(
            db,
            c -> {
              long t = BuyBackService.remember(c, OWNER, VENDOR, 102L, 1, 500L);
              EconomyTransaction.change(c, "DELETE FROM equipment_instance_status WHERE instance_id=102");
              EconomyTransaction.change(c, "DELETE FROM character_inventory WHERE id=102");
              EconomyTransaction.gold(c, OWNER, 500L);
              return t;
            });

    BuyBackService service = new BuyBackService(db);
    List<BuyBackService.Offer> offers = service.list(OWNER, VENDOR);
    need(offers.size() == 3, "expected 3 buyback offers");
    for (BuyBackService.Offer offer : offers) {
      service.restore(OWNER, VENDOR, offer.ticket());
    }
    need(readGold(db) == goldStart, "net gold delta must be 0");

    try (Connection c = db.open()) {
      need(scalar(c, "SELECT is_bound FROM character_inventory WHERE id=101") == 1, "0xBE87 bound=1");
      need(scalar(c, "SELECT enhance_level FROM character_inventory WHERE id=101") == 9, "enhance=9");
      need(scalar(c, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=101") == 1, "status 101");
      need(scalar(c, "SELECT is_bound FROM character_inventory WHERE id=102") == 1, "0xFA1F bound=1");
      need(scalar(c, "SELECT enhance_level FROM character_inventory WHERE id=102") == 7, "enhance=7");
      need(scalar(c, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=102") == 1, "status 102");
      need(scalar(c, "SELECT is_bound FROM character_inventory WHERE id=103") == 0, "unbound remains 0");
      need(scalar(c, "SELECT count(*) FROM track2_merchant_sale WHERE id=?", batchTicket) == 0, "ticket deleted");
      need(scalar(c, "SELECT count(*) FROM track2_merchant_sale WHERE owner=?", OWNER) == 0, "all tickets deleted");
    }
  }

  private static void verifyConcurrentBoundRepurchase(Database db) throws Exception {
    EconomyTransaction.write(
        db,
        c -> {
          insertGear(c, 201L, 0, 4, 6201L, 11, true, true, 1);
          return null;
        });

    long goldBeforeSell = readGold(db);
    TownShopSync.sell(db, OWNER, VENDOR, 0, 4, 1);
    BuyBackService service = new BuyBackService(db);
    long ticket = service.list(OWNER, VENDOR).get(0).ticket();

    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger wins = new AtomicInteger();
    AtomicInteger rejects = new AtomicInteger();
    AtomicInteger unexpected = new AtomicInteger();

    Runnable worker =
        () -> {
          ready.countDown();
          try {
            start.await();
            service.restore(OWNER, VENDOR, ticket);
            wins.incrementAndGet();
          } catch (IllegalArgumentException e) {
            rejects.incrementAndGet();
          } catch (Exception e) {
            unexpected.incrementAndGet();
          }
        };

    Thread t1 = new Thread(worker);
    Thread t2 = new Thread(worker);
    t1.start();
    t2.start();
    ready.await();
    start.countDown();
    t1.join(5000);
    t2.join(5000);

    need(unexpected.get() == 0, "no unexpected errors in concurrent bound repurchase");
    need(wins.get() == 1 && rejects.get() == 1, "exactly one thread must win");
    need(readGold(db) == goldBeforeSell, "gold conserved under concurrent bound repurchase");
    try (Connection c = db.open()) {
      need(scalar(c, "SELECT count(*) FROM character_inventory WHERE id=201") == 1, "single item restored");
      need(scalar(c, "SELECT is_bound FROM character_inventory WHERE id=201") == 1, "concurrent bound=1");
    }
  }

  private static void verifyBuyBackLegacyAndFailClosed() throws Exception {
    Path dir = Files.createTempDirectory("buyback-bound-legacy-");
    try (Database db = new Database(dir.resolve("legacy.db").toString(), SoloBalance.VANILLA)) {
      setupDb(db, true, false);
      recreateLegacyMerchantSaleWithoutBound(db);

      EconomyTransaction.write(
          db,
          c -> {
            insertGear(c, 301L, 0, 1, 7301L, 5, true, false, 0);
            insertGear(c, 302L, 0, 2, 7302L, 6, true, false, 0);
            return null;
          });

      long goldStart = readGold(db);
      TownShopSync.sell(db, OWNER, VENDOR, 0, 1, 1);
      BuyBackService service = new BuyBackService(db);
      long ticketUnbound = service.list(OWNER, VENDOR).get(0).ticket();
      service.restore(OWNER, VENDOR, ticketUnbound);
      need(readGold(db) == goldStart, "legacy unbound roundtrip conserves gold");

      TownShopSync.sell(db, OWNER, VENDOR, 0, 2, 1);
      long ticketBound = service.list(OWNER, VENDOR).get(0).ticket();
      EconomyTransaction.write(
          db,
          c -> EconomyTransaction.change(c, "UPDATE track2_merchant_sale SET is_bound=1 WHERE id=?", ticketBound));

      long goldBeforeFail = readGold(db);
      expectIllegalState(() -> service.restore(OWNER, VENDOR, ticketBound), "is_bound");
      need(readGold(db) == goldBeforeFail, "gold must roll back on missing is_bound column");
      try (Connection c = db.open()) {
        need(scalar(c, "SELECT count(*) FROM character_inventory WHERE id=302") == 0, "no row written");
        need(scalar(c, "SELECT count(*) FROM track2_merchant_sale WHERE id=?", ticketBound) == 1, "ticket intact");
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifySalvageVaultWithBoundColumn(boolean withExpireTime) throws Exception {
    Path dir = Files.createTempDirectory("salvage-bound-");
    try (Database db = new Database(dir.resolve("vault.db").toString(), SoloBalance.VANILLA)) {
      db.applySchema();
      EquipmentMigration.apply(db, dir.toString());
      setupDb(db, withExpireTime, true);
      InventoryItemBusiness.bind(db, new EquipmentDao(db, dir.toString()));
      EconomyTransaction.write(
          db,
          c -> {
            insertGear(c, 401L, 0, 1, 8401L, 8, withExpireTime, true, 1);
            insertStatus(c, 401L, "AttackPower", 150.0);
            return null;
          });

      long ticketId;
      try (Connection c = db.open(); var tx = new WriteTxn(c)) {
        SalvageRecoveryVault.prepare(c, OWNER, 1);
        ticketId = SalvageVaultSnapshot.capture(c, OWNER, 401L, 200);
        need(scalar(c, "SELECT is_bound FROM p14_salvage_recovery WHERE ticket=?", ticketId) == 1, "captured bound=1");
        EconomyTransaction.change(c, "DELETE FROM equipment_instance_status WHERE instance_id=401");
        EconomyTransaction.change(c, "DELETE FROM character_inventory WHERE id=401");
        tx.commit();
      }

      try (Connection c = db.open(); var tx = new WriteTxn(c)) {
        SalvageVaultSnapshot.verifySchema(c);
        var stored = SalvageVaultSnapshot.stored(c, OWNER, ticketId);
        need(stored.bound() == 1, "stored ticket bound=1");
        SalvageVaultSnapshot.checkDestination(c, stored);
        SalvageVaultSnapshot.restore(c, stored);
        tx.commit();
      }

      try (Connection c = db.open()) {
        need(scalar(c, "SELECT is_bound FROM character_inventory WHERE id=401") == 1, "vault restored bound=1");
        need(scalar(c, "SELECT enhance_level FROM character_inventory WHERE id=401") == 8, "vault enhance=8");
      }

      // Uncertified extra column must still fail closed.
      try (Connection c = db.open(); Statement st = c.createStatement()) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN uncertified_extra TEXT");
        expectIllegalArg(
            () -> SalvageVaultSnapshot.verifySchema(c),
            "Inventory fields not yet certified for recovery");
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifySalvageVaultLegacyUpgradeAndFailClosed() throws Exception {
    Path dir = Files.createTempDirectory("salvage-legacy-upgrade-");
    try (Database db = new Database(dir.resolve("legacy-vault.db").toString(), SoloBalance.VANILLA)) {
      setupDb(db, false, false);
      EconomyTransaction.write(
          db,
          c -> {
            insertGear(c, 501L, 0, 1, 9501L, 4, false, false, 0);
            insertGear(c, 502L, 0, 2, 9502L, 5, false, false, 0);
            return null;
          });

      // Capture tickets with current table, then recreate legacy p14_salvage_recovery without is_bound.
      long ticket1;
      long ticket2;
      try (Connection c = db.open(); var tx = new WriteTxn(c)) {
        SalvageRecoveryVault.prepare(c, OWNER, 2);
        ticket1 = SalvageVaultSnapshot.capture(c, OWNER, 501L, 100);
        ticket2 = SalvageVaultSnapshot.capture(c, OWNER, 502L, 100);
        EconomyTransaction.change(c, "DELETE FROM character_inventory WHERE id IN (501,502)");
        tx.commit();
      }
      recreateLegacySalvageRecoveryWithoutBound(db);

      // Restore ticket1 directly via stored/restore WITHOUT calling prepare/makeTables.
      try (Connection c = db.open(); var tx = new WriteTxn(c)) {
        SalvageVaultSnapshot.verifySchema(c);
        var stored = SalvageVaultSnapshot.stored(c, OWNER, ticket1);
        SalvageVaultSnapshot.checkDestination(c, stored);
        SalvageVaultSnapshot.restore(c, stored);
        tx.commit();
      }
      try (Connection c = db.open()) {
        need(scalar(c, "SELECT count(*) FROM character_inventory WHERE id=501") == 1, "legacy vault restore ok");
      }

      // Inject is_bound=1 on ticket2 while character_inventory lacks is_bound -> must fail closed.
      EconomyTransaction.write(
          db,
          c -> EconomyTransaction.change(c, "UPDATE p14_salvage_recovery SET is_bound=1 WHERE ticket=?", ticket2));
      expectIllegalState(
          () ->
              EconomyTransaction.write(
                  db,
                  c -> {
                    SalvageVaultSnapshot.verifySchema(c);
                    var stored = SalvageVaultSnapshot.stored(c, OWNER, ticket2);
                    SalvageVaultSnapshot.checkDestination(c, stored);
                    SalvageVaultSnapshot.restore(c, stored);
                    return null;
                  }),
          "is_bound");
      try (Connection c = db.open()) {
        need(scalar(c, "SELECT count(*) FROM character_inventory WHERE id=502") == 0, "bound vault row rolled back");
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void recreateLegacyMerchantSaleWithoutBound(Database db) throws Exception {
    EconomyTransaction.write(
        db,
        c -> {
          try (Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS track2_merchant_status");
            st.execute("DROP TABLE IF EXISTS track2_merchant_pity");
            st.execute("DROP TABLE IF EXISTS track2_merchant_dye");
            st.execute("DROP TABLE IF EXISTS track2_merchant_sale");
            st.execute(
                """
                CREATE TABLE track2_merchant_sale (
                 id INTEGER PRIMARY KEY AUTOINCREMENT,
                 owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
                 vendor TEXT NOT NULL, sold_for INTEGER NOT NULL CHECK(sold_for>=0), original_instance INTEGER NOT NULL,
                 was_full INTEGER NOT NULL CHECK(was_full IN(0,1)), original_tab INTEGER NOT NULL, original_slot INTEGER NOT NULL,
                 item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, serial_lo INTEGER NOT NULL, serial_hi INTEGER NOT NULL,
                 grade TEXT, durability REAL, enhance_level INTEGER NOT NULL, amount INTEGER NOT NULL CHECK(amount>0),
                 option_choice TEXT, expire_time TEXT, created_at TEXT, misses INTEGER NOT NULL DEFAULT 0
                )""");
            st.execute(
                """
                CREATE TABLE track2_merchant_status (
                 sale INTEGER NOT NULL REFERENCES track2_merchant_sale(id) ON DELETE CASCADE, kind TEXT NOT NULL,
                 status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(sale,kind,status_key)
                )""");
          }
          return null;
        });
  }

  private static void recreateLegacySalvageRecoveryWithoutBound(Database db) throws Exception {
    try (Connection c = db.open(); Statement st = c.createStatement()) {
      st.execute("PRAGMA foreign_keys=OFF");
      st.execute(
          """
          CREATE TABLE p14_salvage_recovery_old (
            ticket INTEGER PRIMARY KEY AUTOINCREMENT, uid INTEGER NOT NULL UNIQUE,
            fee INTEGER NOT NULL CHECK(fee>=0), native_bytes BLOB NOT NULL
              CHECK(length(native_bytes) BETWEEN 1 AND 16384),
            id INTEGER NOT NULL UNIQUE, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL,
            slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER,
            item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT, durability REAL,
            stack_count INTEGER NOT NULL CHECK(stack_count=1), equipped INTEGER NOT NULL CHECK(equipped=0),
            enhance_level INTEGER NOT NULL, created_at TEXT, option_choice TEXT, expire_time TEXT,
            tab INTEGER NOT NULL
          ) STRICT""");
      st.execute(
          """
          INSERT INTO p14_salvage_recovery_old(
            ticket,uid,fee,native_bytes,id,character_id,slot_key,slot_index,item_serial,
            item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,
            enhance_level,created_at,option_choice,expire_time,tab)
          SELECT ticket,uid,fee,native_bytes,id,character_id,slot_key,slot_index,item_serial,
            item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,
            enhance_level,created_at,option_choice,expire_time,tab
          FROM p14_salvage_recovery""");
      st.execute("DROP TABLE p14_salvage_recovery");
      st.execute("ALTER TABLE p14_salvage_recovery_old RENAME TO p14_salvage_recovery");
      st.execute("PRAGMA foreign_keys=ON");
    }
  }

  private static void setupDb(Database db, boolean withExpire, boolean withBound) throws Exception {
    db.applySchema();
    EconomyTransaction.write(
        db,
        c -> {
          try (Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS character_inventory");
            String expireCol = withExpire ? "expire_time TEXT," : "";
            String boundCol = withBound ? ",is_bound INTEGER NOT NULL DEFAULT 0" : "";
            st.execute(
                "CREATE TABLE character_inventory("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
                    + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
                    + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
                    + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
                    + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
                    + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
                    + "enhance_level INTEGER NOT NULL DEFAULT 0,"
                    + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,"
                    + expireCol
                    + "tab INTEGER NOT NULL DEFAULT 0"
                    + boundCol
                    + ")");
            createSupportTables(st);
            seedFixtures(st);
          }
          return null;
        });
  }

  private static void createSupportTables(Statement st) throws SQLException {
    st.execute(
        "CREATE TABLE IF NOT EXISTS character_equipment("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,slot TEXT,"
            + "equip_id INTEGER,instance_id INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL,kind TEXT NOT NULL,status_key TEXT NOT NULL,"
            + "value REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(instance_id,kind,status_key))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS economy_enhance_pity("
            + "instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,"
            + "item_uid INTEGER NOT NULL,level INTEGER NOT NULL,misses INTEGER NOT NULL)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY,IsCanonical INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS FixedNpcInfo("
            + "row_id INTEGER PRIMARY KEY,Id TEXT,Shop_table TEXT,Shop_row_id INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS item_detail("
            + "equip_id INTEGER PRIMARY KEY,attack_power INTEGER DEFAULT 0)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY,Id TEXT,SellPrice INTEGER,PriceCategory TEXT,"
            + "Grade TEXT,ItemLevel INTEGER,CanSellTotheShop TEXT,MaxPossessionLimit INTEGER,"
            + "MaxStackCount INTEGER,EquipInfo_MaxDurability REAL,"
            + "EquipInfo_EquipPart TEXT,src_file TEXT,"
            + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
    st.execute("INSERT INTO inventory_tab_map(code,tab_value,scope) VALUES('EQUIPMENT_TAB',0,'ROLE')");
    st.execute(
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
            + "ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)");
    st.execute(
        "INSERT INTO InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file)"
            + " VALUES(1,48,0,'GeneralInfo_CN.xml')");
  }

  private static void seedFixtures(Statement st) throws SQLException {
    st.execute("INSERT INTO ClassInfo(row_id,Id,ClassType) VALUES(1,'WARRIOR',1)");
    st.execute("INSERT INTO ShopInfo(row_id,IsCanonical) VALUES(1,1)");
    st.execute(
        "INSERT INTO FixedNpcInfo(row_id,Id,Shop_table,Shop_row_id)"
            + " VALUES(1,'" + VENDOR + "','ShopInfo',1)");
    st.execute(
        "INSERT INTO ItemInfo(row_id,Id,SellPrice,PriceCategory,Grade,ItemLevel,CanSellTotheShop,"
            + "MaxPossessionLimit,MaxStackCount,EquipInfo_MaxDurability,"
            + "EquipInfo_EquipPart,src_file,EquipInfo_Status_key,EquipInfo_Status_value)"
            + " VALUES(1,'" + GEAR_ID + "',500,'WEAPON','RARE',75,'true',0,1,100.0,"
            + "'MAIN_WEAPON','Item/Weapon.xml','AttackPower','120')");
    st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'bound-regression','')");
    st.execute(
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
            + " VALUES(1,1,0,'BoundHero',1,75,100000,0)");
  }

  private static void insertGear(
      Connection c,
      long id,
      int tab,
      int slot,
      long serialLo,
      int enhanceLevel,
      boolean withExpire,
      boolean withBound,
      int bound)
      throws SQLException {
    String expireCol = withExpire ? ",expire_time" : "";
    String expireVal = withExpire ? ",''" : "";
    String boundCol = withBound ? ",is_bound" : "";
    String boundVal = withBound ? "," + bound : "";
    String sql =
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,"
            + "enhance_level,tab"
            + expireCol
            + boundCol
            + ") VALUES(?,?,?,?,?,?,?,1,'RARE',100.0,1,0,?,?"
            + expireVal
            + boundVal
            + ")";
    EconomyTransaction.change(
        c, sql, id, OWNER, (tab << 16) | slot, slot, serialLo, 0L, GEAR_ID, enhanceLevel, tab);
  }

  private static void insertStatus(Connection c, long instanceId, String key, double value)
      throws SQLException {
    EconomyTransaction.change(
        c,
        "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source)"
            + " VALUES(?,?,?,?,?)",
        instanceId,
        "STATUS",
        key,
        value,
        "test");
  }

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static void expectIllegalArg(Action action, String expectedFragment) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException e) {
      need(
          e.getMessage() != null && e.getMessage().contains(expectedFragment),
          "unexpected IAE message: " + e.getMessage());
      return;
    }
    throw new AssertionError("expected IllegalArgumentException containing: " + expectedFragment);
  }

  private static void expectIllegalState(Action action, String expectedFragment) throws Exception {
    try {
      action.run();
    } catch (IllegalStateException e) {
      need(
          e.getMessage() != null && e.getMessage().contains(expectedFragment),
          "unexpected ISE message: " + e.getMessage());
      return;
    }
    throw new AssertionError("expected IllegalStateException containing: " + expectedFragment);
  }

  private static long readGold(Database db) throws SQLException {
    try (Connection c = db.open()) {
      return scalar(c, "SELECT gold FROM game_character WHERE id=?", OWNER);
    }
  }

  private static long scalar(Connection c, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        need(rs.next(), "empty scalar query: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    } catch (Exception ignored) {
    }
  }

  private static void need(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
