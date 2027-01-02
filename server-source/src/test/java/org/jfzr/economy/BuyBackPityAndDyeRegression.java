// 【模块职责】验证默认商人回购流程下强化保底与染色伴生表的快照、还原与级联清理。
// 【上游入口与下游输出】直接驱动 TownShopSync.sell 与 BuyBackService.restore，校验 SQLite 状态。
// 【线程模型与不变量】单线程独立临时库，开启 PRAGMA foreign_keys=ON 且关闭保险箱开关。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改伴生表约束或序列重分配逻辑后重跑本回归。

package org.jfzr.economy;

import static org.jfzr.testing.GameAssertions.require;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.game.TownShopSync;

public final class BuyBackPityAndDyeRegression {
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String GEAR_ID = "EQ_Test_Sword_01";
  private static final String POTION_ID = "Consume_Test_Potion_01";

  private BuyBackPityAndDyeRegression() {}

  public static void main(String[] args) throws Exception {
    require(!Boolean.getBoolean("jfzr.p14.merchantRecoveryVault"), "vault must be disabled by default");
    Path dir = Files.createTempDirectory("buyback-pity-dye-");
    Path dbPath = dir.resolve("test.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      setupSchema(db);
      verifyFullSellAndRestore(db);
      verifySlotFallbackAndSerialCollision(db);
      verifyPartialStackRepurchase(db);
      verifyEvictionCascade(db);
      verifyLegacyDbLazyTables(db);
      verifyWithoutOptionalTables(db);
      System.out.println("BuyBackPityAndDyeRegression PASS");
    } finally {
      deleteTree(dir);
    }
  }

  private static void setupSchema(Database db) throws Exception {
    db.applySchema();
    EconomyTransaction.write(
        db,
        c -> {
          require(queryLong(c, "PRAGMA foreign_keys") == 1L, "foreign_keys must be ON");
          try (var st = c.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_inventory("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
                    + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
                    + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
                    + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
                    + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
                    + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
                    + "enhance_level INTEGER NOT NULL DEFAULT 0,"
                    + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,"
                    + "option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS equipment_instance_status("
                    + "instance_id INTEGER NOT NULL,"
                    + "kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),"
                    + "status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,"
                    + "PRIMARY KEY(instance_id,kind,status_key))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS ClassInfo"
                    + "(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS ShopInfo"
                    + "(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS FixedNpcInfo"
                    + "(row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS ItemInfo"
                    + "(row_id INTEGER PRIMARY KEY, Id TEXT, SellPrice INTEGER, PriceCategory TEXT,"
                    + " Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT,"
                    + " MaxPossessionLimit INTEGER, MaxStackCount INTEGER)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_inventory_expansion"
                    + "(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS inventory_tab_map"
                    + "(code TEXT, tab_value INTEGER, scope TEXT)");
            st.execute(
                """
                INSERT INTO inventory_tab_map(code,tab_value,scope)
                VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE')""");
            st.execute(
                "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo"
                    + "(ExpandLevel INTEGER, SlotSize INTEGER,"
                    + " CashInventoryNumber INTEGER, src_file TEXT)");
            st.execute(
                "INSERT INTO InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file)"
                    + " VALUES(1,48,0,'GeneralInfo_CN.xml')");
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
            addColumnIfMissing(c, "option_choice", "option_choice TEXT");
            addColumnIfMissing(c, "expire_time", "expire_time TEXT");
            addColumnIfMissing(c, "tab", "tab INTEGER NOT NULL DEFAULT 0");
            seedFixtures(st);
          }
          return null;
        });
  }

  private static void seedFixtures(java.sql.Statement st) throws SQLException {
    st.execute("INSERT INTO ClassInfo(row_id,Id,ClassType) VALUES(1,'WARRIOR',1)");
    st.execute("INSERT INTO ShopInfo(row_id,IsCanonical) VALUES(1,1)");
    st.execute(
        "INSERT INTO FixedNpcInfo(row_id,Id,Shop_table,Shop_row_id)"
            + " VALUES(1,'" + VENDOR + "','ShopInfo',1)");
    st.execute(
        "INSERT INTO ItemInfo(row_id,Id,SellPrice,PriceCategory,Grade,ItemLevel,CanSellTotheShop,"
            + "MaxPossessionLimit,MaxStackCount)"
            + " VALUES(1,'" + GEAR_ID + "',500,'WEAPON','RARE',75,'true',0,1)");
    st.execute(
        "INSERT INTO ItemInfo(row_id,Id,SellPrice,PriceCategory,Grade,ItemLevel,CanSellTotheShop,"
            + "MaxPossessionLimit,MaxStackCount)"
            + " VALUES(2,'" + POTION_ID + "',50,'CONSUME','NORMAL',1,'true',0,99)");
    st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'pity-dye-test','')");
    st.execute(
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
            + " VALUES(1,1,0,'Tester',1,75,100000,0)");
  }

  private static void verifyFullSellAndRestore(Database db) throws Exception {
    long instance = 101L;
    long serialHi = 1L;
    long serialLo = 5001L;
    long uid = (serialHi << 32) | (serialLo & 0xffffffffL);
    EconomyTransaction.write(
        db,
        c -> {
          insertGear(c, instance, 0, 2, serialLo, serialHi, 12);
          insertPity(c, instance, uid, 12, 15);
          insertBlessing(c, instance, 10);
          insertDye(c, instance, 0, 0x112233);
          insertDye(c, instance, 1, 0x445566);
          EconomyTransaction.change(
              c,
              "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source)"
                  + " VALUES(?,'STATUS','ATK',42.5,'ROLL')",
              instance);
          return null;
        });

    TownShopSync.sell(db, OWNER, VENDOR, 0, 2, 1);
    BuyBackService service = new BuyBackService(db);
    List<BuyBackService.Offer> offers = service.list(OWNER, VENDOR);
    require(offers.size() == 1, "expected 1 buyback offer");
    long ticket = offers.get(0).ticket();

    try (Connection c = db.open()) {
      require(count(c, "SELECT count(*) FROM character_inventory WHERE id=?", instance) == 0, "sold");
      require(count(c, "SELECT count(*) FROM economy_enhance_pity WHERE instance_id=?", instance) == 0, "pity cascaded");
      require(count(c, "SELECT count(*) FROM p3_dye WHERE instance=?", instance) == 0, "dye cascaded");
      require(count(c, "SELECT count(*) FROM track2_merchant_pity WHERE sale=? AND level=12 AND misses=15", ticket) == 1, "pity snapshot");
      require(count(c, "SELECT count(*) FROM track2_merchant_dye WHERE sale=?", ticket) == 2, "dye snapshot");
    }

    BuyBackService.Restored restored = service.restore(OWNER, VENDOR, ticket);
    require(restored.instance() == instance && restored.tab() == 0 && restored.slot() == 2, "same id/slot");

    try (Connection c = db.open()) {
      require(count(c, "SELECT count(*) FROM economy_enhance_pity WHERE instance_id=? AND item_uid=? AND level=12 AND misses=15", instance, uid) == 1, "pity restored");
      require(count(c, "SELECT count(*) FROM solo_enhance_blessing WHERE instance_id=? AND misses=10", instance) == 1, "blessing restored");
      require(count(c, "SELECT count(*) FROM p3_dye WHERE instance=? AND channel=0 AND color=?", instance, 0x112233) == 1, "dye ch0 restored");
      require(count(c, "SELECT count(*) FROM p3_dye WHERE instance=? AND channel=1 AND color=?", instance, 0x445566) == 1, "dye ch1 restored");
      require(count(c, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=? AND status_key='ATK'", instance) == 1, "status restored");
      require(count(c, "SELECT count(*) FROM track2_merchant_pity WHERE sale=?", ticket) == 0, "pity snapshot cleaned");
      require(count(c, "SELECT count(*) FROM track2_merchant_dye WHERE sale=?", ticket) == 0, "dye snapshot cleaned");
    }
  }

  private static void verifySlotFallbackAndSerialCollision(Database db) throws Exception {
    long instance = 102L;
    long blocker = 103L;
    long serialLo = 6001L;
    EconomyTransaction.write(
        db,
        c -> {
          insertGear(c, instance, 0, 3, serialLo, 0L, 15);
          insertPity(c, instance, serialLo, 15, 22);
          insertDye(c, instance, 2, 0x778899);
          return null;
        });

    TownShopSync.sell(db, OWNER, VENDOR, 0, 3, 1);
    long ticket = new BuyBackService(db).list(OWNER, VENDOR).get(0).ticket();

    EconomyTransaction.write(
        db,
        c -> {
          insertGear(c, blocker, 0, 3, serialLo, 0L, 0);
          return null;
        });

    BuyBackService.Restored restored = new BuyBackService(db).restore(OWNER, VENDOR, ticket);
    require(restored.instance() == instance && restored.slot() != 3, "must fall back to free slot");

    try (Connection c = db.open()) {
      long newLo = queryLong(c, "SELECT item_serial FROM character_inventory WHERE id=?", instance);
      long newHi = queryLong(c, "SELECT COALESCE(item_serial_hi,0) FROM character_inventory WHERE id=?", instance);
      long expectedUid = (newHi << 32) | (newLo & 0xffffffffL);
      require(expectedUid != serialLo, "serial collision must reallocate serial");
      require(count(c, "SELECT count(*) FROM economy_enhance_pity WHERE instance_id=? AND item_uid=? AND level=15 AND misses=22", instance, expectedUid) == 1, "recomputed uid pity restored");
      require(count(c, "SELECT count(*) FROM p3_dye WHERE instance=? AND channel=2 AND color=?", instance, 0x778899) == 1, "dye restored on fallback");
    }
  }

  private static void verifyPartialStackRepurchase(Database db) throws Exception {
    long stackId = 200L;
    EconomyTransaction.write(
        db,
        c -> {
          EconomyTransaction.change(
              c,
              """
              INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,
                item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,
                enhance_level,tab)
              VALUES(?,?,?,?,?,?,?,2,'NORMAL',100.0,5,0,0,1)""",
              stackId, OWNER, (1 << 16) | 4, 4, 8001L, 0L, POTION_ID);
          return null;
        });

    TownShopSync.sell(db, OWNER, VENDOR, 1, 4, 2);
    long ticket = new BuyBackService(db).list(OWNER, VENDOR).get(0).ticket();
    BuyBackService.Restored restored = new BuyBackService(db).restore(OWNER, VENDOR, ticket);
    require(restored.instance() != stackId, "partial stack must allocate new row");
    try (Connection c = db.open()) {
      require(count(c, "SELECT count(*) FROM economy_enhance_pity WHERE instance_id=?", restored.instance()) == 0, "no pity for partial stack");
      require(count(c, "SELECT count(*) FROM p3_dye WHERE instance=?", restored.instance()) == 0, "no dye for partial stack");
    }
  }

  private static void verifyEvictionCascade(Database db) throws Exception {
    for (int i = 0; i < 17; i++) {
      long id = 300L + i;
      int slot = 10 + i;
      long serial = 9000L + i;
      int misses = 11 + i;
      EconomyTransaction.write(
          db,
          c -> {
            insertGear(c, id, 0, slot, serial, 0L, 10);
            insertPity(c, id, serial, 10, misses);
            insertDye(c, id, 0, 0x100000 + misses);
            return null;
          });
      TownShopSync.sell(db, OWNER, VENDOR, 0, slot, 1);
    }

    try (Connection c = db.open()) {
      require(count(c, "SELECT count(*) FROM track2_merchant_sale WHERE owner=?", OWNER) == 16, "capped at 16 sales");
      require(count(c, "SELECT count(*) FROM track2_merchant_pity") == 16, "evicted pity cascaded");
      require(count(c, "SELECT count(*) FROM track2_merchant_dye") == 16, "evicted dye cascaded");
    }
  }

  private static void verifyLegacyDbLazyTables(Database db) throws Exception {
    EconomyTransaction.write(
        db,
        c -> {
          try (var st = c.createStatement()) {
            st.execute("DROP TABLE track2_merchant_pity");
            st.execute("DROP TABLE track2_merchant_dye");
          }
          insertGear(c, 501L, 0, 29, 9901L, 0L, 14);
          insertPity(c, 501L, 9901L, 14, 33);
          insertDye(c, 501L, 3, 0xABCDEF);
          return null;
        });

    TownShopSync.sell(db, OWNER, VENDOR, 0, 29, 1);
    long ticket = new BuyBackService(db).list(OWNER, VENDOR).get(0).ticket();
    new BuyBackService(db).restore(OWNER, VENDOR, ticket);
    try (Connection c = db.open()) {
      require(count(c, "SELECT count(*) FROM economy_enhance_pity WHERE instance_id=501 AND misses=33") == 1, "lazy pity restored");
      require(count(c, "SELECT count(*) FROM p3_dye WHERE instance=501 AND channel=3 AND color=?", 0xABCDEF) == 1, "lazy dye restored");
    }
  }

  private static void verifyWithoutOptionalTables(Database db) throws Exception {
    EconomyTransaction.write(
        db,
        c -> {
          try (var st = c.createStatement()) {
            st.execute("DROP TABLE economy_enhance_pity");
            st.execute("DROP TABLE p3_dye");
          }
          insertGear(c, 502L, 0, 30, 9902L, 0L, 5);
          return null;
        });

    TownShopSync.sell(db, OWNER, VENDOR, 0, 30, 1);
    long ticket = new BuyBackService(db).list(OWNER, VENDOR).get(0).ticket();
    BuyBackService.Restored restored = new BuyBackService(db).restore(OWNER, VENDOR, ticket);
    require(restored.instance() == 502L && restored.slot() == 30, "restore works without optional tables");
  }

  private static void insertGear(
      Connection c, long id, int tab, int slot, long serialLo, long serialHi, int plus)
      throws SQLException {
    EconomyTransaction.change(
        c,
        """
        INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,
          item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,
          enhance_level,tab)
        VALUES(?,?,?,?,?,?,?,1,'RARE',100.0,1,0,?,?)""",
        id, OWNER, (tab << 16) | slot, slot, serialLo, serialHi, GEAR_ID, plus, tab);
  }

  private static void insertPity(Connection c, long id, long uid, int level, int misses)
      throws SQLException {
    EconomyTransaction.change(
        c,
        "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) VALUES(?,?,?,?)",
        id, uid, level, misses);
  }

  private static void insertBlessing(Connection c, long id, int misses) throws SQLException {
    EconomyTransaction.change(
        c,
        "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?,?,?)",
        id, OWNER, misses);
  }

  private static void insertDye(Connection c, long id, int channel, int color) throws SQLException {
    EconomyTransaction.change(
        c, "INSERT INTO p3_dye(instance,channel,color) VALUES(?,?,?)", id, channel, color);
  }

  private static void addColumnIfMissing(Connection c, String name, String ddl)
      throws SQLException {
    if (count(c, "SELECT count(*) FROM pragma_table_info('character_inventory') WHERE name=?", name)
        == 0) {
      try (var st = c.createStatement()) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN " + ddl);
      }
    }
  }

  private static long count(Connection c, String sql, Object... args) throws SQLException {
    return queryLong(c, sql, args);
  }

  private static long queryLong(Connection c, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "empty scalar query: " + sql);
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

}
