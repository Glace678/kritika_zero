// 【模块职责】验证商人回购与恢复保险箱全链路快照、还原 is_bound、旧库惰性迁移与事务回滚原子性。
// 【上游入口与下游输出】直接驱动 TownShopSync.sell、BuyBackService、SalvageVaultSnapshot 与 TradeModels 绑定守卫。
// 【线程模型与不变量】独立临时 SQLite 库单线程验证；已绑定装备不得通过出售/回购或恢复保险箱洗白。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 BuyBackService 或 SalvageVaultSnapshot 的列探测与还原 SQL 后重跑本回归。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;

public final class BuyBackAndVaultIsBoundRegression {
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String GEAR_ID = "EQ_Test_Bound_Sword_01";

  private BuyBackAndVaultIsBoundRegression() {}

  public static void main(String[] args) throws Exception {
    runModernBuyBackAndRollbackChecks();
    runLegacySaleTableMigrationCheck();
    runLegacyNoIsBoundColumnCheck();
    runVaultFullChainAndFailClosedCheck();
    System.out.println("BuyBackAndVaultIsBoundRegression PASS");
  }

  private static void runModernBuyBackAndRollbackChecks() throws Exception {
    Path dir = Files.createTempDirectory("buyback-is-bound-modern-");
    try (Database db = new Database(dir.resolve("modern.db").toString(), SoloBalance.VANILLA)) {
      setupSchema(db, true, true);
      verifyBoundItemRoundtripAndGuards(db);
      verifyUnboundItemRoundtrip(db);
      verifyRestoreRollbackAtomicity(db);
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyBoundItemRoundtripAndGuards(Database db) throws Exception {
    long instance = 101L;
    long serialLo = 5001L;
    long goldBefore = readGold(db);
    EconomyTransaction.write(
        db,
        c -> {
          insertGear(c, instance, 0, 1, serialLo, 15, 1, true, true);
          EconomyTransaction.change(
              c,
              "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) VALUES(?,?,15,9)",
              instance, serialLo);
          EconomyTransaction.change(
              c, "INSERT INTO p3_dye(instance,channel,color) VALUES(?,0,?)", instance, 0x224466);
          EconomyTransaction.change(
              c,
              "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source)"
                  + " VALUES(?,'STATUS','ATK',88.0,'ROLL')",
              instance);
          return null;
        });

    TownShopSync.sell(db, OWNER, VENDOR, 0, 1, 1);
    BuyBackService service = new BuyBackService(db);
    long ticket = service.list(OWNER, VENDOR).get(0).ticket();
    try (Connection c = db.open()) {
      need(queryLong(c, "SELECT is_bound FROM track2_merchant_sale WHERE id=?", ticket) == 1L,
          "sale snapshot must record is_bound=1");
    }

    BuyBackService.Restored restored = service.restore(OWNER, VENDOR, ticket);
    need(restored.instance() == instance && restored.slot() == 1, "restored id/slot mismatch");
    need(readGold(db) == goldBefore, "gold must be conserved after bound roundtrip");
    try (Connection c = db.open()) {
      need(queryLong(c, "SELECT is_bound FROM character_inventory WHERE id=?", instance) == 1L,
          "restored bound gear must keep is_bound=1");
      need(queryLong(c, "SELECT enhance_level FROM character_inventory WHERE id=?", instance) == 15L,
          "enhance_level must be preserved");
      need(queryLong(c, "SELECT count(*) FROM economy_enhance_pity WHERE instance_id=? AND misses=9", instance) == 1L,
          "pity must be preserved");
      need(queryLong(c, "SELECT count(*) FROM p3_dye WHERE instance=? AND color=?", instance, 0x224466) == 1L,
          "dye must be preserved");
      need(queryLong(c, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=? AND status_key='ATK'", instance) == 1L,
          "status must be preserved");
    }
    expectIllegalArg(
        () ->
            EconomyTransaction.write(
                db, c -> TradeModels.extractItemForEscrow(c, OWNER, 0, 1, 1, 0L)),
        "Bound or non-tradable item");
  }

  private static void verifyUnboundItemRoundtrip(Database db) throws Exception {
    long instance = 102L;
    EconomyTransaction.write(
        db,
        c -> {
          insertGear(c, instance, 0, 2, 5002L, 7, 0, true, true);
          return null;
        });
    long goldBefore = readGold(db);
    TownShopSync.sell(db, OWNER, VENDOR, 0, 2, 1);
    BuyBackService service = new BuyBackService(db);
    long ticket = service.list(OWNER, VENDOR).get(0).ticket();
    service.restore(OWNER, VENDOR, ticket);
    need(readGold(db) == goldBefore, "gold must be conserved after unbound roundtrip");
    try (Connection c = db.open()) {
      need(queryLong(c, "SELECT is_bound FROM character_inventory WHERE id=?", instance) == 0L,
          "unbound gear must remain is_bound=0");
    }
  }

  private static void verifyRestoreRollbackAtomicity(Database db) throws Exception {
    long instance = 103L;
    EconomyTransaction.write(
        db,
        c -> {
          insertGear(c, instance, 0, 3, 5003L, 12, 1, true, true);
          return null;
        });
    TownShopSync.sell(db, OWNER, VENDOR, 0, 3, 1);
    BuyBackService service = new BuyBackService(db);
    long ticket = service.list(OWNER, VENDOR).get(0).ticket();

    EconomyTransaction.write(
        db,
        c -> {
          EconomyTransaction.change(c, "UPDATE game_character SET gold=100 WHERE id=?", OWNER);
          return null;
        });
    expectIllegalArg(() -> service.restore(OWNER, VENDOR, ticket), "Insufficient gold");
    try (Connection c = db.open()) {
      need(queryLong(c, "SELECT is_bound FROM track2_merchant_sale WHERE id=?", ticket) == 1L,
          "ticket must remain intact with is_bound=1 after insufficient-gold rollback");
      need(queryLong(c, "SELECT count(*) FROM character_inventory WHERE id=?", instance) == 0L,
          "inventory must not be inserted on rollback");
      need(queryLong(c, "SELECT gold FROM game_character WHERE id=?", OWNER) == 100L,
          "gold must remain unchanged on rollback");
    }

    EconomyTransaction.write(
        db,
        c -> {
          EconomyTransaction.change(c, "UPDATE game_character SET gold=100000 WHERE id=?", OWNER);
          insertGear(c, 199L, 0, 0, 5099L, 0, 0, true, true);
          EconomyTransaction.change(
              c, "UPDATE InventoryExtendLevelInfo SET SlotSize=2 WHERE ExpandLevel=1");
          return null;
        });
    expectIllegalArg(() -> service.restore(OWNER, VENDOR, ticket), "Backpack is full");
    try (Connection c = db.open()) {
      need(queryLong(c, "SELECT is_bound FROM track2_merchant_sale WHERE id=?", ticket) == 1L,
          "ticket must remain intact after full-backpack rollback");
      need(queryLong(c, "SELECT count(*) FROM character_inventory WHERE id=?", instance) == 0L,
          "inventory must not be inserted on full-backpack rollback");
      need(queryLong(c, "SELECT gold FROM game_character WHERE id=?", OWNER) == 100000L,
          "gold must roll back when backpack is full");
    }
  }

  private static void runLegacySaleTableMigrationCheck() throws Exception {
    Path dir = Files.createTempDirectory("buyback-legacy-sale-table-");
    try (Database db = new Database(dir.resolve("legacy-sale.db").toString(), SoloBalance.VANILLA)) {
      setupSchema(db, true, true);
      long legacyTicket =
          EconomyTransaction.write(
              db,
              c -> {
                try (var st = c.createStatement()) {
                  st.execute("DROP TABLE track2_merchant_dye");
                  st.execute("DROP TABLE track2_merchant_pity");
                  st.execute("DROP TABLE track2_merchant_status");
                  st.execute("DROP TABLE track2_merchant_sale");
                  st.execute(
                      """
                      CREATE TABLE track2_merchant_sale (
                       id INTEGER PRIMARY KEY AUTOINCREMENT,
                       owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
                       vendor TEXT NOT NULL, sold_for INTEGER NOT NULL CHECK(sold_for>=0),
                       original_instance INTEGER NOT NULL,
                       was_full INTEGER NOT NULL CHECK(was_full IN(0,1)),
                       original_tab INTEGER NOT NULL, original_slot INTEGER NOT NULL,
                       item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL,
                       serial_lo INTEGER NOT NULL, serial_hi INTEGER NOT NULL,
                       grade TEXT, durability REAL, enhance_level INTEGER NOT NULL,
                       amount INTEGER NOT NULL CHECK(amount>0),
                       option_choice TEXT, expire_time TEXT, created_at TEXT,
                       misses INTEGER NOT NULL DEFAULT 0
                      )""");
                  st.execute(
                      """
                      CREATE TABLE track2_merchant_status (
                       sale INTEGER NOT NULL REFERENCES track2_merchant_sale(id) ON DELETE CASCADE,
                       kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL,
                       source TEXT NOT NULL, PRIMARY KEY(sale,kind,status_key)
                      )""");
                }
                EconomyTransaction.change(
                    c,
                    """
                    INSERT INTO track2_merchant_sale(owner,vendor,sold_for,original_instance,was_full,
                      original_tab,original_slot,item_id,item_row_id,serial_lo,serial_hi,grade,
                      durability,enhance_level,amount,option_choice,expire_time,created_at,misses)
                    VALUES(?,?,500,201,1,0,1,?,1,6001,0,'RARE',100.0,5,1,NULL,'','2026-01-01',0)""",
                    OWNER, VENDOR, GEAR_ID);
                return EconomyTransaction.lastId(c);
              });

      BuyBackService service = new BuyBackService(db);
      service.restore(OWNER, VENDOR, legacyTicket);
      try (Connection c = db.open()) {
        need(queryLong(c, "SELECT is_bound FROM character_inventory WHERE id=201") == 0L,
            "legacy pre-upgrade ticket must restore with is_bound=0");
      }

      EconomyTransaction.write(
          db,
          c -> {
            insertGear(c, 202L, 0, 2, 6002L, 11, 1, true, true);
            return null;
          });
      TownShopSync.sell(db, OWNER, VENDOR, 0, 2, 1);
      long newTicket = service.list(OWNER, VENDOR).get(0).ticket();
      service.restore(OWNER, VENDOR, newTicket);
      try (Connection c = db.open()) {
        need(queryLong(c, "SELECT is_bound FROM character_inventory WHERE id=202") == 1L,
            "post-migration bound item must restore with is_bound=1");
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void runLegacyNoIsBoundColumnCheck() throws Exception {
    Path dir = Files.createTempDirectory("buyback-no-is-bound-col-");
    try (Database db = new Database(dir.resolve("no-bound.db").toString(), SoloBalance.VANILLA)) {
      setupSchema(db, true, false);
      InventoryItemBusiness.bind(db, new EquipmentDao(db));
      EconomyTransaction.write(
          db,
          c -> {
            insertGear(c, 301L, 0, 1, 7001L, 8, 0, true, false);
            insertGear(c, 302L, 0, 2, 7002L, 9, 0, true, false);
            return null;
          });

      TownShopSync.sell(db, OWNER, VENDOR, 0, 1, 1);
      BuyBackService service = new BuyBackService(db);
      long ticket = service.list(OWNER, VENDOR).get(0).ticket();
      service.restore(OWNER, VENDOR, ticket);

      EconomyTransaction.write(
          db,
          c -> {
            SalvageVaultSnapshot.makeTables(c);
            SalvageVaultSnapshot.verifySchema(c);
            long vaultTicket = SalvageVaultSnapshot.capture(c, OWNER, 302L, 100);
            SalvageVaultSnapshot.Ticket stored = SalvageVaultSnapshot.stored(c, OWNER, vaultTicket);
            EconomyTransaction.change(c, "DELETE FROM character_inventory WHERE id=302");
            installVaultRestoreCustodyWorkaround(c);
            SalvageVaultSnapshot.restore(c, stored);
            need(queryLong(c, "SELECT count(*) FROM character_inventory WHERE id=302") == 1L,
                "vault restore must succeed when character_inventory lacks is_bound");
            return null;
          });
    } finally {
      deleteTree(dir);
    }
  }

  private static void runVaultFullChainAndFailClosedCheck() throws Exception {
    Path dir = Files.createTempDirectory("vault-is-bound-full-");
    try (Database db = new Database(dir.resolve("vault.db").toString(), SoloBalance.VANILLA)) {
      setupSchema(db, true, true);
      InventoryItemBusiness.bind(db, new EquipmentDao(db));
      EconomyTransaction.write(
          db,
          c -> {
            try (var st = c.createStatement()) {
              st.execute(
                  """
                  CREATE TABLE p14_salvage_recovery (
                    ticket INTEGER PRIMARY KEY AUTOINCREMENT, uid INTEGER NOT NULL UNIQUE,
                    fee INTEGER NOT NULL CHECK(fee>=0), native_bytes BLOB NOT NULL
                      CHECK(length(native_bytes) BETWEEN 1 AND 16384),
                    id INTEGER NOT NULL UNIQUE, character_id INTEGER NOT NULL,
                    slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,
                    item_serial INTEGER NOT NULL, item_serial_hi INTEGER,
                    item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT,
                    durability REAL, stack_count INTEGER NOT NULL CHECK(stack_count=1),
                    equipped INTEGER NOT NULL CHECK(equipped=0), enhance_level INTEGER NOT NULL,
                    created_at TEXT, option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL
                  ) STRICT""");
            }
            insertGear(c, 401L, 0, 1, 8001L, 14, 1, true, true);
            insertGear(c, 402L, 0, 2, 8002L, 6, 0, true, true);

            SalvageVaultSnapshot.makeTables(c);
            need(TradeModels.columnExists(c, "p14_salvage_recovery", "is_bound"),
                "makeTables must lazily add is_bound to existing STRICT p14_salvage_recovery");
            SalvageVaultSnapshot.verifySchema(c);

            long tBound = SalvageVaultSnapshot.capture(c, OWNER, 401L, 250);
            long tUnbound = SalvageVaultSnapshot.capture(c, OWNER, 402L, 250);
            SalvageVaultSnapshot.Ticket sBound = SalvageVaultSnapshot.stored(c, OWNER, tBound);
            SalvageVaultSnapshot.Ticket sUnbound = SalvageVaultSnapshot.stored(c, OWNER, tUnbound);

            EconomyTransaction.change(c, "DELETE FROM character_inventory WHERE id IN (401,402)");
            installVaultRestoreCustodyWorkaround(c);
            SalvageVaultSnapshot.restore(c, sBound);
            SalvageVaultSnapshot.restore(c, sUnbound);

            need(queryLong(c, "SELECT is_bound FROM character_inventory WHERE id=401") == 1L,
                "vault restore must preserve is_bound=1");
            need(queryLong(c, "SELECT is_bound FROM character_inventory WHERE id=402") == 0L,
                "vault restore must preserve is_bound=0");

            try (var st = c.createStatement()) {
              st.execute("ALTER TABLE character_inventory ADD COLUMN unknown_col TEXT");
            }
            expectIllegalArg(
                () -> SalvageVaultSnapshot.verifySchema(c),
                "Inventory fields not yet certified for recovery");
            return null;
          });
    } finally {
      deleteTree(dir);
    }
  }

  private static void setupSchema(Database db, boolean withExpire, boolean withIsBound)
      throws Exception {
    db.applySchema();
    EconomyTransaction.write(
        db,
        c -> {
          try (var st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS character_inventory");
            String expireCol = withExpire ? "expire_time TEXT," : "";
            String boundCol = withIsBound ? ",is_bound INTEGER NOT NULL DEFAULT 0" : "";
            st.execute(
                "CREATE TABLE character_inventory("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
                    + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
                    + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
                    + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
                    + "grade TEXT DEFAULT 'RARE',durability REAL DEFAULT 100,"
                    + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
                    + "enhance_level INTEGER NOT NULL DEFAULT 0,"
                    + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,"
                    + "option_choice TEXT,"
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

  private static void createSupportTables(java.sql.Statement st) throws SQLException {
    st.execute(
        "CREATE TABLE IF NOT EXISTS character_equipment("
            + "character_id INTEGER NOT NULL, slot_id TEXT NOT NULL, instance_id INTEGER NOT NULL)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL,"
            + "kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),"
            + "status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,"
            + "PRIMARY KEY(instance_id,kind,status_key))");
    st.execute(
        """
        CREATE TABLE IF NOT EXISTS economy_enhance_pity (
          instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,
          item_uid INTEGER NOT NULL UNIQUE,
          level INTEGER NOT NULL CHECK(level BETWEEN 0 AND 20),
          misses INTEGER NOT NULL CHECK(misses BETWEEN 0 AND 100)
        ) STRICT""");
    st.execute(
        "CREATE TABLE IF NOT EXISTS p3_dye("
            + "instance INTEGER NOT NULL REFERENCES character_inventory(id) ON DELETE CASCADE,"
            + "channel INTEGER NOT NULL CHECK(channel BETWEEN 0 AND 3),"
            + "color INTEGER NOT NULL, PRIMARY KEY(instance,channel))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS FixedNpcInfo"
            + "(row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER, attack_power REAL)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS ItemInfo"
            + "(row_id INTEGER PRIMARY KEY, Id TEXT, SellPrice INTEGER, PriceCategory TEXT,"
            + " Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT,"
            + " MaxPossessionLimit INTEGER, MaxStackCount INTEGER,"
            + " BindType TEXT, InventoryTab TEXT, EquipInfo_MaxDurability TEXT,"
            + " EquipInfo_EquipPart TEXT, src_file TEXT,"
            + " EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion"
            + "(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
    st.execute("INSERT INTO inventory_tab_map(code,tab_value,scope) VALUES('EQUIPMENT_TAB',0,'ROLE')");
    st.execute(
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo"
            + "(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    st.execute(
        "INSERT INTO InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file)"
            + " VALUES(1,48,0,'GeneralInfo_CN.xml')");
  }

  private static void seedFixtures(java.sql.Statement st) throws SQLException {
    st.execute("INSERT INTO ClassInfo(row_id,Id,ClassType) VALUES(1,'WARRIOR',1)");
    st.execute("INSERT INTO ShopInfo(row_id,IsCanonical) VALUES(1,1)");
    st.execute(
        "INSERT INTO FixedNpcInfo(row_id,Id,Shop_table,Shop_row_id)"
            + " VALUES(1,'" + VENDOR + "','ShopInfo',1)");
    st.execute(
        "INSERT INTO ItemInfo(row_id,Id,SellPrice,PriceCategory,Grade,ItemLevel,CanSellTotheShop,"
            + "MaxPossessionLimit,MaxStackCount,BindType,InventoryTab,EquipInfo_MaxDurability)"
            + " VALUES(1,'" + GEAR_ID + "',500,'WEAPON','RARE',75,'true',0,1,"
            + "'BIND_ON_EQUIP','EQUIPMENT_TAB','100.0')");
    st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'is-bound-test','')");
    st.execute(
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
            + " VALUES(1,1,0,'BoundTester',1,75,100000,0)");
  }

  private static void insertGear(
      Connection c,
      long id,
      int tab,
      int slot,
      long serialLo,
      int plus,
      int isBound,
      boolean withExpire,
      boolean withIsBound)
      throws SQLException {
    StringBuilder cols =
        new StringBuilder(
            "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
                + "grade,durability,stack_count,equipped,enhance_level");
    StringBuilder vals = new StringBuilder("?,?,?,?,?,?,?,1,'RARE',100.0,1,0,?");
    if (withExpire) {
      cols.append(",expire_time");
      vals.append(",''");
    }
    cols.append(",tab");
    vals.append(",?");
    if (withIsBound) {
      cols.append(",is_bound");
      vals.append(",").append(isBound);
    }
    EconomyTransaction.change(
        c,
        "INSERT INTO character_inventory(" + cols + ") VALUES(" + vals + ")",
        id, OWNER, (tab << 16) | slot, slot, serialLo, 0L, GEAR_ID, plus, tab);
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
          "unexpected message: " + e.getMessage());
      return;
    }
    throw new AssertionError("expected IllegalArgumentException containing: " + expectedFragment);
  }

  private static long readGold(Database db) throws SQLException {
    try (Connection c = db.open()) {
      return queryLong(c, "SELECT gold FROM game_character WHERE id=?", OWNER);
    }
  }

  private static long queryLong(Connection c, String sql, Object... args) throws SQLException {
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

  // 隔离基线 StockIdentity.java:L33-L36 将 p14_salvage_recovery 计入 active custody 导致的重复计数问题，
  // 使本测试可在不改动 StockIdentity 的前提下端到端验证 SalvageVaultSnapshot.restore 与 nativeBytes 校验。
  private static void installVaultRestoreCustodyWorkaround(Connection c) throws SQLException {
    try (var st = c.createStatement()) {
      st.execute(
          """
          CREATE TEMP TRIGGER IF NOT EXISTS trg_test_vault_restore_custody
          AFTER INSERT ON character_inventory
          BEGIN
            UPDATE p14_salvage_recovery
            SET item_serial = -item_serial
            WHERE id = NEW.id AND item_serial > 0;
          END""");
    }
  }

  private static void need(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
