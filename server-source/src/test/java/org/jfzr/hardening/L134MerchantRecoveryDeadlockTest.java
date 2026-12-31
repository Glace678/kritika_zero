/* 【模块职责】回归验证 L134 商人恢复保险箱附魔/宝石孔防残留、历史死锁自愈与限时装备过滤。
 * 【上游入口与下游输出】构造隔离 SQLite 库，驱动 TownShopSync.sell、MerchantRecoveryVault 与 BuyBackService。
 * 【线程模型与不变量】单进程独占临时库；售出伴生表零残留、历史冲突行自愈、买回价严格等于 sold_for 且禁重复赎回。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 MerchantRecoveryVault 或 SalvageVaultSnapshot 清理/恢复逻辑后重跑本测试。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.economy.BuyBackService;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.MerchantRecoveryVault;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.NativeItemCodec;

public final class L134MerchantRecoveryDeadlockTest {
  private static final String FLAG = "jfzr.p14.merchantRecoveryVault";
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final long START_GOLD = 200_000L;
  private static final long SELL_PRICE = 1_250L;

  private L134MerchantRecoveryDeadlockTest() {}

  public static void main(String[] args) throws Exception {
    Path resource = args.length > 0
        ? Path.of(args[0]).toAbsolutePath().normalize()
        : Path.of("resource-minimal").toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("jfzr-l134-merchant-deadlock-");
    System.setProperty(FLAG, "true");
    try {
      verifySellAndRestoreWithEnchantAndSocket(tempDir.resolve("normal-flow.db"), resource);
      verifyLegacyDeadlockedTicketSelfHeals(tempDir.resolve("legacy-deadlock.db"), resource);
      verifyTimedSingletonNotBlockedByVault(tempDir.resolve("timed-item.db"), resource);
      verifyMinimalSchemaWithoutExtensionTables(tempDir.resolve("minimal-schema.db"), resource);
    } finally {
      System.clearProperty(FLAG);
    }
    System.out.println(
        "PASS L134MerchantRecoveryDeadlockTest sellCleanupRestore=true "
            + "legacyDeadlockSelfHeal=true timedSingletonBypass=true minimalSchema=true");
  }

  private static void verifySellAndRestoreWithEnchantAndSocket(Path dbFile, Path resource)
      throws Exception {
    try (Database db = openSeededDb(dbFile, resource, true)) {
      long targetId = itemIdAt(db, 0, 5);
      long siblingId = itemIdAt(db, 0, 6);
      seedEnchantsAndSocket(db, targetId, siblingId);
      byte[] wireBefore = encodeGearAt(db, 0, 5);
      List<String> enchantsBefore = readEnchants(db, targetId);
      String socketBefore = readSocket(db, targetId);
      require(enchantsBefore.size() == 2 && !socketBefore.isEmpty(), "应先写入测试附魔与宝石孔");

      long afterSell = TownShopSync.sell(db, OWNER, VENDOR, 0, 5, 1);
      require(afterSell == START_GOLD + SELL_PRICE, "售出后金币应准确增加 sold_for");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", targetId) == 0,
          "售出后主库存行必须已删除");
      require(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=?", targetId) == 0,
          "settle 必须清理已售装备的附魔残留行");
      require(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=?", targetId) == 0,
          "settle 必须清理已售装备的宝石孔残留行");
      require(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=?", siblingId) == 1,
          "同角色其他装备附魔行不得被误删");
      require(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=?", siblingId) == 1,
          "同角色其他装备宝石孔行不得被误删");

      long soldFor = scalar(db, "SELECT sold_for FROM track2_merchant_sale WHERE owner=?", OWNER);
      long legacySale = scalar(db, "SELECT id FROM track2_merchant_sale WHERE owner=?", OWNER);
      require(soldFor == SELL_PRICE, "track2_merchant_sale.sold_for 应等于售出价格");

      var vault = new MerchantRecoveryVault(db);
      var offers = vault.offers(OWNER);
      require(offers.size() == 1 && offers.getFirst().price() == soldFor, "保险箱票据价格须等于 sold_for");
      long ticket = offers.getFirst().ticket();

      var restored = vault.restore(OWNER, ticket);
      require(restored.instance() == targetId && restored.slot() == 5, "须按原 instance_id 与原槽位恢复");
      require(restored.wallet() == afterSell - soldFor && restored.wallet() == START_GOLD,
          "赎回扣款须严格等于 sold_for");
      require(Arrays.equals(wireBefore, encodeGearAt(db, 0, 5)), "赎回后原生字节编码须 100% 一致");
      require(enchantsBefore.equals(readEnchants(db, targetId)), "赎回后附魔属性须 100% 还原");
      require(socketBefore.equals(readSocket(db, targetId)), "赎回后宝石孔属性须 100% 还原");

      expectRejected(() -> vault.restore(OWNER, ticket), "No valid merchant recovery for this character");
      expectRejected(() -> new BuyBackService(db).restore(OWNER, VENDOR, legacySale), "No such sale");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == START_GOLD,
          "重复赎回被拒后不得扣款");
    }
  }

  private static void verifyLegacyDeadlockedTicketSelfHeals(Path dbFile, Path resource)
      throws Exception {
    try (Database db = openSeededDb(dbFile, resource, true)) {
      long targetId = itemIdAt(db, 0, 5);
      long siblingId = itemIdAt(db, 0, 6);
      seedEnchantsAndSocket(db, targetId, siblingId);
      byte[] wireBefore = encodeGearAt(db, 0, 5);
      List<String> enchantsBefore = readEnchants(db, targetId);
      String socketBefore = readSocket(db, targetId);

      long afterSell = TownShopSync.sell(db, OWNER, VENDOR, 0, 5, 1);
      long soldFor = scalar(db, "SELECT sold_for FROM track2_merchant_sale WHERE owner=?", OWNER);
      long legacySale = scalar(db, "SELECT id FROM track2_merchant_sale WHERE owner=?", OWNER);
      long ticket = new MerchantRecoveryVault(db).offers(OWNER).getFirst().ticket();

      // 注入升级前未清理的旧附魔与旧宝石孔残留行，复现历史死锁现场
      exec(db, """
          INSERT INTO character_item_enchants(
            character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,stat_key,
            increase_type,stat_value,relative_rate,market_product_id,applied_at)
          VALUES
            (1,%d,0,'STALE_ENC_0','Scroll_Stale','LOW','AttackPower','PLUS',1.0,0.0,0,1600000001),
            (1,%d,1,'STALE_ENC_1','Scroll_Stale','LOW','Critical','RATE',0.0,0.1,0,1600000002)
          """.formatted(targetId, targetId));
      exec(db, """
          INSERT INTO p12_item_jewel_sockets(
            character_id,item_row_id,socket_count,primary_socket_shape_id,
            secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at)
          VALUES (1,%d,1,'STALE_SHAPE','','','',1600000099)
          """.formatted(targetId));

      var restored = new BuyBackService(db).restore(OWNER, VENDOR, legacySale);
      require(restored.instance() == targetId && restored.wallet() == afterSell - soldFor,
          "历史死锁票据须自愈赎回且扣款等于 sold_for");
      require(Arrays.equals(wireBefore, encodeGearAt(db, 0, 5)), "自愈后原生字节须与快照一致");
      require(enchantsBefore.equals(readEnchants(db, targetId)), "自愈后附魔须按快照覆盖旧残留行");
      require(socketBefore.equals(readSocket(db, targetId)), "自愈后宝石孔须按快照覆盖旧残留行");
      require(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=?", siblingId) == 1,
          "自愈清理不得影响同角色其他装备附魔");
      expectRejected(() -> new MerchantRecoveryVault(db).restore(OWNER, ticket),
          "No valid merchant recovery for this character");
      expectRejected(() -> new BuyBackService(db).restore(OWNER, VENDOR, legacySale), "No such sale");
    }
  }

  private static void verifyTimedSingletonNotBlockedByVault(Path dbFile, Path resource)
      throws Exception {
    try (Database db = openSeededDb(dbFile, resource, true)) {
      exec(db, """
          INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab)
          VALUES (1,7,7,200003,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',100.0,1,0,3,'2099-12-31 23:59:59',0)
          """);
      long afterSell = TownShopSync.sell(db, OWNER, VENDOR, 0, 7, 1);
      require(afterSell == START_GOLD + SELL_PRICE, "限时独立装备应正常售出不被 singleton 误拦");
      require(new MerchantRecoveryVault(db).offers(OWNER).isEmpty(),
          "限时独立装备不应进入 MerchantRecoveryVault 快照");
    }
  }

  private static void verifyMinimalSchemaWithoutExtensionTables(Path dbFile, Path resource)
      throws Exception {
    try (Database db = openSeededDb(dbFile, resource, false)) {
      long targetId = itemIdAt(db, 0, 5);
      byte[] wireBefore = encodeGearAt(db, 0, 5);
      long afterSell = TownShopSync.sell(db, OWNER, VENDOR, 0, 5, 1);
      require(afterSell == START_GOLD + SELL_PRICE, "精简库无扩展表时应正常售出");
      var vault = new MerchantRecoveryVault(db);
      long ticket = vault.offers(OWNER).getFirst().ticket();
      var restored = vault.restore(OWNER, ticket);
      require(restored.instance() == targetId && restored.wallet() == START_GOLD,
          "精简库无扩展表时应正常赎回并扣回原价");
      require(Arrays.equals(wireBefore, encodeGearAt(db, 0, 5)), "精简库赎回后原生字节须一致");
    }
  }

  private static Database openSeededDb(Path dbFile, Path resource, boolean withExtensions)
      throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbFile.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db, resource.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
    seedCoreTables(db);
    if (withExtensions) {
      createExtensionTables(db);
    }
    return db;
  }

  private static void seedCoreTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l134-test','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'L134Hero',0,75," + START_GOLD + ")");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
      sql.execute("INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE')");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion"
          + "(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo"
          + "(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT, ItemLevel INTEGER, Grade TEXT,
            InventoryTab TEXT, EquipInfo_EquipPart TEXT, Disassemblable TEXT,
            MaxStackCount INTEGER, MaxPossessionLimit INTEGER, EquipInfo_MaxDurability REAL,
            SellPrice INTEGER, PriceCategory TEXT, CanSellTotheShop TEXT,
            src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)
          """);
      sql.execute("""
          INSERT INTO ItemInfo VALUES
            (1,'EQ_BlueSpring_75_01_Sword_00',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',
             1,0,100.0,%d,'WEAPON','true','Item/Weapon.xml','AttackPower','120')
          """.formatted(SELL_PRICE));
      sql.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType TEXT,Id TEXT)");
      sql.execute("INSERT INTO ClassInfo VALUES(1,'0','WARRIOR')");
      sql.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY,IsCanonical INTEGER)");
      sql.execute("INSERT INTO ShopInfo VALUES(1,1)");
      sql.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Shop_row_id INTEGER,Shop_table TEXT)");
      sql.execute("INSERT INTO FixedNpcInfo VALUES(1,'" + VENDOR + "',1,'ShopInfo')");
      sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing"
          + "(instance_id INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,misses INTEGER NOT NULL DEFAULT 0)");
      sql.execute("""
          INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)
          VALUES
            (1,5,5,200001,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',100.0,1,0,9,0),
            (1,6,6,200002,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',100.0,1,0,5,0)
          """);
      sql.execute("UPDATE item_serial_seq SET next_serial=200010 WHERE id=1");
    }
  }

  private static void createExtensionTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      EnchantService.ensureSchema(conn);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets (
            character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,
            socket_count INTEGER NOT NULL DEFAULT 0 CHECK(socket_count BETWEEN 0 AND 2),
            primary_socket_shape_id TEXT NOT NULL DEFAULT '',
            secondary_socket_shape_id TEXT NOT NULL DEFAULT '',
            primary_jewel_id TEXT NOT NULL DEFAULT '',
            secondary_jewel_id TEXT NOT NULL DEFAULT '',
            updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, item_row_id))
          """);
    }
  }

  private static void seedEnchantsAndSocket(Database db, long targetId, long siblingId)
      throws SQLException {
    exec(db, """
        INSERT INTO character_item_enchants(
          character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,stat_key,
          increase_type,stat_value,relative_rate,market_product_id,applied_at)
        VALUES
          (1,%d,0,'ENC_ATK_01','Scroll_Atk_01','RARE','AttackPower','PLUS',42.5,0.0,0,1700000001),
          (1,%d,1,'ENC_CRIT_02','Scroll_Crit_02','LEGENDARY','Critical','RATE',0.0,3.25,77,1700000002),
          (1,%d,0,'ENC_SIB_01','Scroll_Atk_01','RARE','AttackPower','PLUS',10.0,0.0,0,1700000003)
        """.formatted(targetId, targetId, siblingId));
    exec(db, """
        INSERT INTO p12_item_jewel_sockets(
          character_id,item_row_id,socket_count,primary_socket_shape_id,
          secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at)
        VALUES
          (1,%d,2,'SHAPE_RED','SHAPE_BLUE','','',1700000100),
          (1,%d,1,'SHAPE_GREEN','','','',1700000101)
        """.formatted(targetId, siblingId));
  }

  private static List<String> readEnchants(Database db, long inventoryId) throws SQLException {
    var rows = new ArrayList<String>();
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("""
            SELECT slot_index,enchant_id,scroll_item_id,grade,stat_key,increase_type,
              stat_value,relative_rate,market_product_id,applied_at
            FROM character_item_enchants WHERE character_id=1 AND inventory_id=? ORDER BY slot_index
            """)) {
      ps.setLong(1, inventoryId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(rs.getInt(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|"
              + rs.getString(4) + "|" + rs.getString(5) + "|" + rs.getString(6) + "|"
              + rs.getDouble(7) + "|" + rs.getDouble(8) + "|" + rs.getLong(9) + "|" + rs.getLong(10));
        }
      }
    }
    return rows;
  }

  private static String readSocket(Database db, long itemRowId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("""
            SELECT socket_count,primary_socket_shape_id,secondary_socket_shape_id,
              primary_jewel_id,secondary_jewel_id,updated_at
            FROM p12_item_jewel_sockets WHERE character_id=1 AND item_row_id=?
            """)) {
      ps.setLong(1, itemRowId);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          return "";
        }
        return rs.getInt(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|"
            + rs.getString(4) + "|" + rs.getString(5) + "|" + rs.getLong(6);
      }
    }
  }

  private static byte[] encodeGearAt(Database db, int tab, int slot) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT id,item_row_id,option_choice FROM character_inventory "
                + "WHERE character_id=1 AND tab=? AND slot_index=?")) {
      ps.setInt(1, tab);
      ps.setInt(2, slot);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "缺少目标装备槽位 tab=" + tab + " slot=" + slot);
        var row = new FeatureDb.InvRow(
            rs.getLong(1), slot, tab, rs.getLong(2), GEAR, 1, false, rs.getString(3));
        return NativeItemCodec.encode(InventoryItemBusiness.inventory(conn, row, 1));
      }
    }
  }

  private static long itemIdAt(Database db, int tab, int slot) throws SQLException {
    return scalar(db,
        "SELECT id FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=?",
        tab, slot);
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open(); var ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "查询未返回标量结果");
        return rs.getLong(1);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRun {
    void run() throws Exception;
  }

  private static void expectRejected(ThrowingRun action, String expectedSubstring) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage() != null && expected.getMessage().contains(expectedSubstring),
          "拒绝原因不符: " + expected.getMessage());
      return;
    }
    throw new AssertionError("预期应抛出包含如下文本的 IllegalArgumentException: " + expectedSubstring);
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
