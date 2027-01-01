/* 【模块职责】离线回归验证 L134 分解/商人恢复金库在 StockIdentity 7 表托管契约下的入库、赎回与冲突拦截。
 * 【上游入口与下游输出】构造隔离 SQLite 临时库，驱动 DisassembleService、TownShopSync、SalvageRecoveryVault 与 MerchantRecoveryVault。
 * 【线程模型与不变量】单进程独占临时库；验证伴生附魔/宝石孔与原生字节 100% 一致，且 mail_attachments/character_inventory 双份 UID 必回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 SalvageVaultSnapshot、SalvageRecoveryVault、DisassembleService 或 MerchantRecoveryVault 后必跑本测试。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.SplittableRandom;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.BuyBackService;
import org.jfzr.economy.DisassembleService;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.MerchantRecoveryVault;
import org.jfzr.economy.SalvageFormulas;
import org.jfzr.economy.SalvageRecoveryVault;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.NativeItemCodec;

public final class L134RecoveryVaultCustodyTest {
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final String SHARD = "material_Lapisium_Shard";
  private static final long START_GOLD = 500_000L;
  private static final long SELL_PRICE = 1_250L;
  private static final long GEAR_SERIAL = 200_001L;

  private L134RecoveryVaultCustodyTest() {}

  public static void main(String[] args) throws Exception {
    Path resource = args.length > 0
        ? Path.of(args[0]).toAbsolutePath().normalize()
        : Path.of("resource-minimal").toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("jfzr-l134-custody-");
    System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
    System.setProperty("jfzr.p14.merchantRecoveryVault", "true");
    try {
      verifySalvageRestoreFlow(tempDir.resolve("salvage-restore.db"), resource);
      verifyMerchantRestoreFlow(tempDir.resolve("merchant-restore.db"), resource);
      verifyMailAttachmentConflictRejected(tempDir.resolve("mail-conflict.db"), resource);
      verifyMerchantMailConflictRejected(tempDir.resolve("merchant-mail-conflict.db"), resource);
      verifyInventoryUidConflictRejected(tempDir.resolve("inv-conflict.db"), resource);
    } finally {
      System.clearProperty("jfzr.p14.salvageRecoveryVault");
      System.clearProperty("jfzr.p14.merchantRecoveryVault");
    }
    System.out.println(
        "PASS L134RecoveryVaultCustodyTest salvageRestore=true merchantRestore=true "
            + "mailConflictRejected=true merchantMailConflictRejected=true inventoryConflictRejected=true");
  }

  private static void verifySalvageRestoreFlow(Path dbFile, Path resource) throws Exception {
    try (Database db = openSeededDb(dbFile, resource)) {
      long gearId = itemIdAt(db, 0, 5);
      seedEnchantsSocketAndPity(db, gearId);
      byte[] wireBefore = encodeGearAt(db, 0, 5);
      List<String> enchantsBefore = readEnchants(db, gearId);
      String socketBefore = readSocket(db, gearId);

      var service = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(0));
      service.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
      require(custodyCount(db, GEAR_SERIAL) == 1, "分解入库后 7 表托管计数必须为 1");

      var vault = new SalvageRecoveryVault(db);
      long ticket = vault.offers(OWNER).getFirst().ticket();
      var recovered = vault.restore(OWNER, ticket);
      require(recovered.item().id() == gearId && recovered.wallet() == START_GOLD, "分解赎回结果不符");
      require(custodyCount(db, GEAR_SERIAL) == 1, "分解赎回后 7 表托管计数必须为 1");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery") == 0, "票据未销账");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_enchant") == 0, "附魔快照未级联删除");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_socket") == 0, "宝石孔快照未级联删除");
      require(Arrays.equals(wireBefore, encodeGearAt(db, 0, 5)), "分解赎回后原生字节不一致");
      require(enchantsBefore.equals(readEnchants(db, gearId)), "分解赎回后附魔不一致");
      require(socketBefore.equals(readSocket(db, gearId)), "分解赎回后宝石孔不一致");
      require(scalar(db, "SELECT misses FROM solo_enhance_blessing WHERE instance_id=?", gearId) == 4,
          "强化保底未还原");
      expectIllegalArg(() -> vault.restore(OWNER, ticket), "No active recovery for this character");
    }
  }

  private static void verifyMerchantRestoreFlow(Path dbFile, Path resource) throws Exception {
    try (Database db = openSeededDb(dbFile, resource)) {
      long gearId = itemIdAt(db, 0, 5);
      seedEnchantsSocketAndPity(db, gearId);
      byte[] wireBefore = encodeGearAt(db, 0, 5);
      List<String> enchantsBefore = readEnchants(db, gearId);
      String socketBefore = readSocket(db, gearId);

      long afterSell = TownShopSync.sell(db, OWNER, VENDOR, 0, 5, 1);
      require(afterSell == START_GOLD + SELL_PRICE, "售出后余额不符");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", gearId) == 0, "主库存未删除");
      require(custodyCount(db, GEAR_SERIAL) == 2, "商人入库后 7 表托管计数应为 2");

      long legacySale = scalar(db, "SELECT id FROM track2_merchant_sale WHERE owner=?", OWNER);
      var vault = new MerchantRecoveryVault(db);
      long ticket = vault.offers(OWNER).getFirst().ticket();
      var restored = vault.restore(OWNER, ticket);
      require(restored.instance() == gearId && restored.wallet() == START_GOLD, "商人赎回结果不符");
      require(custodyCount(db, GEAR_SERIAL) == 1, "商人赎回后 7 表托管计数必须为 1");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery") == 0, "商人主票据未销账");
      require(scalar(db, "SELECT count(*) FROM p14_merchant_recovery") == 0, "商人关联票据未级联删除");
      require(scalar(db, "SELECT count(*) FROM track2_merchant_sale") == 0, "商人投影未清理");
      require(Arrays.equals(wireBefore, encodeGearAt(db, 0, 5)), "商人赎回后原生字节不一致");
      require(enchantsBefore.equals(readEnchants(db, gearId)), "商人赎回后附魔不一致");
      require(socketBefore.equals(readSocket(db, gearId)), "商人赎回后宝石孔不一致");
      expectIllegalArg(() -> vault.restore(OWNER, ticket), "No valid merchant recovery for this character");
      expectIllegalArg(() -> new BuyBackService(db).restore(OWNER, VENDOR, legacySale), "No such sale");
    }
  }

  private static void verifyMailAttachmentConflictRejected(Path dbFile, Path resource) throws Exception {
    try (Database db = openSeededDb(dbFile, resource)) {
      var service = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(0));
      service.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
      var vault = new SalvageRecoveryVault(db);
      long ticket = vault.offers(OWNER).getFirst().ticket();
      long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER);

      exec(db, "CREATE TABLE IF NOT EXISTS mail_attachments(id INTEGER PRIMARY KEY,item_uid INTEGER NOT NULL,state TEXT NOT NULL)");
      exec(db, "INSERT INTO mail_attachments(id,item_uid,state) VALUES(1," + GEAR_SERIAL + ",'HELD')");
      require(custodyCount(db, GEAR_SERIAL) == 2, "注入邮件附件后托管计数应为 2");

      expectBusinessRejection(() -> vault.restore(OWNER, ticket), "Non-unique or absent stock identity");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=?", ticket) == 1,
          "冲突拒绝后票据须回滚保留");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=? AND tab=0", OWNER) == 0,
          "冲突拒绝后不得写回背包");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == goldBefore,
          "冲突拒绝后金币须回滚");
    }
  }

  private static void verifyMerchantMailConflictRejected(Path dbFile, Path resource) throws Exception {
    try (Database db = openSeededDb(dbFile, resource)) {
      TownShopSync.sell(db, OWNER, VENDOR, 0, 5, 1);
      var vault = new MerchantRecoveryVault(db);
      long ticket = vault.offers(OWNER).getFirst().ticket();
      long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER);

      exec(db, "CREATE TABLE IF NOT EXISTS mail_attachments(id INTEGER PRIMARY KEY,item_uid INTEGER NOT NULL,state TEXT NOT NULL)");
      exec(db, "INSERT INTO mail_attachments(id,item_uid,state) VALUES(1," + GEAR_SERIAL + ",'HELD')");
      require(custodyCount(db, GEAR_SERIAL) == 3, "注入邮件附件后商人托管计数应为 3");

      expectBusinessRejection(() -> vault.restore(OWNER, ticket), "Non-unique or absent stock identity");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=?", ticket) == 1,
          "商人冲突拒绝后票据须回滚保留");
      require(scalar(db, "SELECT count(*) FROM track2_merchant_sale WHERE owner=?", OWNER) == 1,
          "商人冲突拒绝后投影删除须完整回滚");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == goldBefore,
          "商人冲突拒绝后金币须回滚");
    }
  }

  private static void verifyInventoryUidConflictRejected(Path dbFile, Path resource) throws Exception {
    try (Database db = openSeededDb(dbFile, resource)) {
      var service = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(0));
      service.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
      var vault = new SalvageRecoveryVault(db);
      long ticket = vault.offers(OWNER).getFirst().ticket();
      long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER);

      exec(db, """
          INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)
          VALUES (1,7,7,%d,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',100.0,1,0,0,0)
          """.formatted(GEAR_SERIAL));
      require(custodyCount(db, GEAR_SERIAL) == 2, "注入同 UID 背包行后托管计数应为 2");

      expectBusinessRejection(() -> vault.restore(OWNER, ticket), "Non-unique or absent stock identity");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=?", ticket) == 1,
          "背包 UID 冲突拒绝后票据须回滚保留");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=? AND tab=0 AND slot_index=5",
          OWNER) == 0, "背包 UID 冲突拒绝后原槽位不得写入");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == goldBefore,
          "背包 UID 冲突拒绝后金币须回滚");
    }
  }

  private static Database openSeededDb(Path dbFile, Path resource) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbFile.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db, resource.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
    seedCoreTables(db, resource);
    seedExtensionTables(db);
    return db;
  }

  private static void seedCoreTables(Database db, Path resource) throws Exception {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l134-custody','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'CustodyHero',0,75," + START_GOLD + ")");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
      sql.execute("INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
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
             1,0,100.0,%d,'WEAPON','true','Item/Weapon.xml','AttackPower','120'),
            (2,'material_Lapisium_Shard',1,'LOW','MATERIAL_TAB','','false',
             999,0,100.0,10,'MATERIAL','true','Item/Material.xml',NULL,NULL),
            (3,'Event_Bind_EnhanceStone',1,'LOW','CONSUME_TAB','','false',
             999,0,100.0,10,'CONSUME','true','Item/Consume.xml',NULL,NULL)
          """.formatted(SELL_PRICE));
      sql.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType TEXT,Id TEXT)");
      sql.execute("INSERT INTO ClassInfo VALUES(1,'0','WARRIOR')");
      sql.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY,IsCanonical INTEGER)");
      sql.execute("INSERT INTO ShopInfo VALUES(1,1)");
      sql.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Shop_row_id INTEGER,Shop_table TEXT)");
      sql.execute("INSERT INTO FixedNpcInfo VALUES(1,'" + VENDOR + "',1,'ShopInfo')");
      sql.execute("CREATE TABLE IF NOT EXISTS ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS DisassemblyOutput(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,_ordinal TEXT,ItemId TEXT,QuantityRange TEXT)");
      var quote = new SalvageFormulas(resource)
          .quote(GEAR, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", new SplittableRandom(0));
      try (var ps = conn.prepareStatement("INSERT INTO ItemDisassemblyInfo VALUES(1,?,?)")) {
        ps.setString(1, quote.outputKey());
        ps.setString(2, "ItemDisassemblyInfo.xml");
        ps.executeUpdate();
      }
      sql.execute("INSERT INTO DisassemblyOutput VALUES(1,'ItemDisassemblyInfo','1','0','" + SHARD + "','(2,2)')");
      sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing(instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,character_id INTEGER NOT NULL,misses INTEGER NOT NULL DEFAULT 0)");
      sql.execute("""
          INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)
          VALUES (1,5,5,%d,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',100.0,1,0,9,0)
          """.formatted(GEAR_SERIAL));
      sql.execute("UPDATE item_serial_seq SET next_serial=200010 WHERE id=1");
    }
  }

  private static void seedExtensionTables(Database db) throws SQLException {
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

  private static void seedEnchantsSocketAndPity(Database db, long gearId) throws SQLException {
    exec(db, "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(" + gearId + ",1,4)");
    exec(db, """
        INSERT INTO character_item_enchants(
          character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,stat_key,
          increase_type,stat_value,relative_rate,market_product_id,applied_at)
        VALUES
          (1,%d,0,'ENC_ATK_01','Scroll_Atk_01','RARE','AttackPower','PLUS',42.5,0.0,0,1700000001),
          (1,%d,1,'ENC_CRIT_02','Scroll_Crit_02','LEGENDARY','Critical','RATE',0.0,3.25,77,1700000002)
        """.formatted(gearId, gearId));
    exec(db, """
        INSERT INTO p12_item_jewel_sockets(
          character_id,item_row_id,socket_count,primary_socket_shape_id,
          secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at)
        VALUES (1,%d,2,'SHAPE_RED','SHAPE_BLUE','','',1700000100)
        """.formatted(gearId));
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
        require(rs.next(), "缺少目标装备槽位");
        var row = new FeatureDb.InvRow(
            rs.getLong(1), slot, tab, rs.getLong(2), GEAR, 1, false, rs.getString(3));
        return NativeItemCodec.encode(InventoryItemBusiness.inventory(conn, row, 1));
      }
    }
  }

  private static long custodyCount(Database db, long uid) throws SQLException {
    try (Connection conn = db.open()) {
      return StockIdentity.countActiveCustody(conn, uid);
    }
  }

  private static long itemIdAt(Database db, int tab, int slot) throws SQLException {
    return scalar(db,
        "SELECT id FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=?", tab, slot);
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "查询未返回标量结果: " + sql);
        return rs.getLong(1);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRun {
    void run() throws Exception;
  }

  private static void expectIllegalArg(ThrowingRun action, String expectedSubstring) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage() != null && expected.getMessage().contains(expectedSubstring),
          "拒绝原因不符: " + expected.getMessage());
      return;
    }
    throw new AssertionError("预期应抛出包含如下文本的 IllegalArgumentException: " + expectedSubstring);
  }

  private static void expectBusinessRejection(ThrowingRun action, String expectedSubstring) throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      require(expected.getMessage() != null && expected.getMessage().contains(expectedSubstring),
          "业务拒绝原因不符: " + expected.getMessage());
      return;
    }
    throw new AssertionError("预期应抛出包含如下文本的 BusinessRejectionException: " + expectedSubstring);
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
