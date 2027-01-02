/* 【模块职责】L065 限时经济洗白实弹靶场与守卫胶囊自包含自动化测试套件（零 JUnit 依赖）。
 * 【上游入口与下游输出】构建隔离临时 SQLite 库与 SDB 资源目录，实弹复现未接线双路径洗白并验证守卫 5 类场景。
 * 【线程模型与不变量】单进程独占临时目录；覆盖限时分解拦截、限时合成拦截、限时恢复仓拦截、永久道具放行与老库兼容。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 L065_TimeLimitedEconomyGuard 或三条经济路径接线后必须重跑本套件。
 */

package org.jfzr.redteam.fuzz;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.SplittableRandom;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.CraftingService;
import org.jfzr.economy.DisassembleService;
import org.jfzr.economy.SalvageFormulas;
import org.jfzr.economy.SalvageRecoveryVault;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.redteam.guards.L065_TimeLimitedEconomyGuard;

public final class L065_TimeLimitedEconomyTest {
  private static final long OWNER = 1L;
  private static final long START_GOLD = 500_000L;
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final String SHARD = "material_Lapisium_Shard";
  private static final String STONE = "Event_Bind_EnhanceStone";
  private static final String CRAFT_MAT = "Mat_L065_Crystal";
  private static final String CRAFT_OUT = "EQ_L065_Crafted_Blade";
  private static final String NPC_ID = "NPC_L065_BLACKSMITH";
  private static final String SHOP_ID = "SHOP_L065_CRAFT";
  private static final String FUTURE_AT = "2099-12-31 23:59:59";
  private static final String EXPIRED_AT = "2020-01-01 00:00:00";

  private L065_TimeLimitedEconomyTest() {}

  public static void main(String[] args) throws Exception {
    Path resourceSource = args.length > 0
        ? Path.of(args[0]).toAbsolutePath().normalize()
        : Path.of("resource-minimal").toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("jfzr-l065-time-limited-economy-");
    Path testResource = prepareTestResource(resourceSource, tempDir.resolve("resource"));

    verifyCase1TimedDisassembleBlockedAndBaselineRepro(
        tempDir.resolve("case1-disassemble.db"), testResource);
    verifyCase2TimedCraftingBlockedAndBaselineRepro(
        tempDir.resolve("case2-craft.db"), testResource);
    verifyCase3TimedSalvageVaultReturnBlockedAndBaselineRepro(
        tempDir.resolve("case3-vault.db"), testResource);
    verifyCase4PermanentPositiveFlowAndMixedStacks(
        tempDir.resolve("case4-permanent.db"), testResource);
    verifyCase5LegacyDatabaseWithoutExpireTimeColumn(
        tempDir.resolve("case5-legacy.db"), testResource);

    System.out.println(
        "PASS L065_TimeLimitedEconomyTest case1Disassemble=true case2Craft=true "
            + "case3Vault=true case4Permanent=true case5Legacy=true");
  }

  private static void verifyCase1TimedDisassembleBlockedAndBaselineRepro(
      Path dbFile, Path resource) throws Exception {
    System.setProperty("jfzr.p14.salvageRecoveryVault", "false");
    try (Database db = openModernDb(dbFile, resource)) {
      insertEquipment(db, 101L, 5, 200101L, FUTURE_AT);
      insertEquipment(db, 102L, 6, 200102L, EXPIRED_AT);

      try (Connection conn = db.open()) {
        require(L065_TimeLimitedEconomyGuard.hasExpireTimeColumn(conn),
            "modern DB must expose expire_time column");
        require(!L065_TimeLimitedEconomyGuard.isPermanentDisassembleSlot(conn, OWNER, 0, 5),
            "future-timed equipment slot must be rejected");
        require(!L065_TimeLimitedEconomyGuard.isPermanentDisassembleSlot(conn, OWNER, 0, 6),
            "expired-timed equipment slot must be rejected");
        expectBusinessRejection(
            () -> L065_TimeLimitedEconomyGuard.requirePermanentDisassembleSlot(conn, OWNER, 0, 5));
        expectBusinessRejection(
            () -> L065_TimeLimitedEconomyGuard.requirePermanentDisassembleSlot(conn, OWNER, 0, 6));
        String clause = L065_TimeLimitedEconomyGuard.permanentOnlySqlClause(conn, "v");
        long eligible = scalar(conn,
            "SELECT COUNT(*) FROM character_inventory v WHERE v.character_id=? AND v.tab=0"
                + " AND v.slot_index=5" + clause,
            OWNER);
        require(eligible == 0L, "permanent SQL clause must filter out timed equipment");
      }

      // 实弹复现：未接线主干默认放行未过期限时装备分解并发放 expire_time=<NULL> 永久材料
      var service = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(7));
      var result = service.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
      require(result.removed().size() == 1, "baseline live-fire should reproduce timed disassemble");
      long permanentShards = scalar(db,
          "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory"
              + " WHERE character_id=? AND item_id=? AND COALESCE(expire_time,'')=''",
          OWNER, SHARD);
      require(permanentShards > 0L, "baseline disassemble laundered timed gear into permanent shards");
      System.out.println("  [PASS] Case 1: 限时装备分解实弹复现 + 守卫 100% 拦截");
    }
  }

  private static void verifyCase2TimedCraftingBlockedAndBaselineRepro(
      Path dbFile, Path resource) throws Exception {
    try (Database db = openModernDb(dbFile, resource)) {
      insertMaterial(db, 201L, 0, 3, 300201L, CRAFT_MAT, 4, 10, FUTURE_AT);
      insertMaterial(db, 202L, 1, 3, 300202L, CRAFT_MAT, 4, 10, EXPIRED_AT);

      try (Connection conn = db.open()) {
        List<FeatureDb.InvRow> permanentRows =
            L065_TimeLimitedEconomyGuard.selectPermanentMaterialRows(conn, OWNER, CRAFT_MAT);
        require(permanentRows.isEmpty(),
            "guard must return empty candidate list when only timed materials exist");
        require(L065_TimeLimitedEconomyGuard.countPermanentMaterials(conn, OWNER, CRAFT_MAT) == 0L,
            "permanent material count must ignore timed stacks");
      }

      // 实弹复现：未接线主干 CraftingService 放行未过期限时材料合成并产出 expire_time=<NULL> 永久装备
      var crafting = new CraftingService(db, resource);
      var crafted = crafting.craft(OWNER, NPC_ID, 1, 1, 100.0);
      require(crafted.grants().size() == 1, "baseline live-fire should reproduce timed craft");
      long permanentOutput = scalar(db,
          "SELECT COUNT(*) FROM character_inventory"
              + " WHERE character_id=? AND item_id=? AND COALESCE(expire_time,'')=''",
          OWNER, CRAFT_OUT);
      require(permanentOutput == 1L, "baseline craft laundered timed material into permanent gear");
      System.out.println("  [PASS] Case 2: 限时材料 NPC 合成实弹复现 + 守卫 100% 拦截");
    }
  }

  private static void verifyCase3TimedSalvageVaultReturnBlockedAndBaselineRepro(
      Path dbFile, Path resource) throws Exception {
    System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
    try (Database db = openModernDb(dbFile, resource)) {
      // 将强化石设置为未过期限时道具，模拟用限时材料赎回永久装备
      insertMaterial(db, 302L, 0, 1, 300302L, STONE, 3, 2, FUTURE_AT);

      try (Connection conn = db.open()) {
        expectIllegalArgument(
            () -> L065_TimeLimitedEconomyGuard.boundPermanentMaterialUids(conn, OWNER, STONE, 1),
            "Missing granted materials to return");
        require(L065_TimeLimitedEconomyGuard.countPermanentMaterials(conn, OWNER, STONE) == 0L,
            "permanent stone count must be 0 when only timed stones exist");
        expectIllegalArgument(
            () -> L065_TimeLimitedEconomyGuard.removePermanentMaterials(conn, OWNER, STONE, 1),
            "Required reward item missing: " + STONE);

        // 实弹复现：未接线主干 SalvageRecoveryVault.boundMaterialUids/returnMaterial 放行未过期限时强化石退料
        Map<Long, Long> baselineUids = invokeVaultBoundMaterialUids(conn, OWNER, STONE, 1);
        require(baselineUids.containsKey(302L),
            "baseline SalvageRecoveryVault.boundMaterialUids should accept timed stone");
        var baselineReturned = invokeVaultReturnMaterial(conn, OWNER, STONE, 1);
        require(baselineReturned.size() == 1,
            "baseline SalvageRecoveryVault.returnMaterial should consume timed stone");
      }
      long timedRemaining = scalar(db,
          "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE id=302");
      require(timedRemaining == 1L, "baseline vault consumed timed stone stack");
      System.out.println("  [PASS] Case 3: 限时材料恢复仓赎回实弹复现 + 守卫 100% 拦截");
    }
  }

  private static void verifyCase4PermanentPositiveFlowAndMixedStacks(
      Path dbFile, Path resource) throws Exception {
    System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
    try (Database db = openModernDb(dbFile, resource)) {
      insertEquipment(db, 401L, 5, 200401L, "");
      insertEquipment(db, 402L, 6, 200402L, null);
      insertMaterial(db, 403L, 0, 3, 300403L, CRAFT_MAT, 4, 5, FUTURE_AT);
      insertMaterial(db, 404L, 1, 3, 300404L, CRAFT_MAT, 4, 6, "");
      insertMaterial(db, 405L, 2, 3, 300405L, CRAFT_MAT, 4, 4, null);

      try (Connection conn = db.open()) {
        require(L065_TimeLimitedEconomyGuard.isPermanentDisassembleSlot(conn, OWNER, 0, 5),
            "empty expire_time equipment must be allowed");
        require(L065_TimeLimitedEconomyGuard.isPermanentDisassembleSlot(conn, OWNER, 0, 6),
            "NULL expire_time equipment must be allowed");
        L065_TimeLimitedEconomyGuard.requirePermanentDisassembleSlot(conn, OWNER, 0, 5);
        L065_TimeLimitedEconomyGuard.requirePermanentDisassembleSlot(conn, OWNER, 0, 6);

        List<FeatureDb.InvRow> craftRows =
            L065_TimeLimitedEconomyGuard.selectPermanentMaterialRows(conn, OWNER, CRAFT_MAT);
        require(craftRows.size() == 2, "must select only the 2 permanent material rows");
        require(craftRows.get(0).id() == 404L && craftRows.get(1).id() == 405L,
            "timed material row 403 must be excluded");

        Map<Long, Long> bound =
            L065_TimeLimitedEconomyGuard.boundPermanentMaterialUids(conn, OWNER, CRAFT_MAT, 8);
        require(bound.size() == 2 && !bound.containsKey(403L),
            "bound UIDs must skip timed stack and cover permanent stacks");

        long permBefore = L065_TimeLimitedEconomyGuard.countPermanentMaterials(conn, OWNER, CRAFT_MAT);
        require(permBefore == 10L, "permanent material count should be 6+4=10");
        var removed = L065_TimeLimitedEconomyGuard.removePermanentMaterials(conn, OWNER, CRAFT_MAT, 7);
        require(removed.size() == 2, "should consume across the 2 permanent stacks only");
        require(scalar(conn, "SELECT stack_count FROM character_inventory WHERE id=403") == 5L,
            "timed material stack 403 must remain untouched");
        require(L065_TimeLimitedEconomyGuard.countPermanentMaterials(conn, OWNER, CRAFT_MAT) == 3L,
            "remaining permanent material count should be 3");
      }

      // 正向验证永久装备分解 + 恢复仓永久材料退料流程完整可用
      System.setProperty("jfzr.p14.salvageRecoveryVault", "false");
      var disassemble = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(0));
      var disResult = disassemble.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
      require(disResult.removed().size() == 1, "permanent gear disassemble must succeed");

      try (Connection conn = db.open()) {
        Map<Long, Long> stoneUids =
            L065_TimeLimitedEconomyGuard.boundPermanentMaterialUids(conn, OWNER, STONE, 1);
        require(!stoneUids.isEmpty(), "permanent granted stone must be accepted by guard");
        var returned = invokeVaultReturnMaterial(conn, OWNER, STONE, 1);
        require(returned.size() == 1, "permanent granted stone return must succeed");
      }
      System.out.println("  [PASS] Case 4: 永久道具正向放行与混合堆叠隔离验证通过");
    }
  }

  private static void verifyCase5LegacyDatabaseWithoutExpireTimeColumn(
      Path dbFile, Path resource) throws Exception {
    System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
    try (Database db = openLegacyDb(dbFile, resource)) {
      insertLegacyEquipment(db, 501L, 5, 200501L);
      insertLegacyMaterial(db, 502L, 0, 3, 300502L, CRAFT_MAT, 4, 10);

      try (Connection conn = db.open()) {
        require(!L065_TimeLimitedEconomyGuard.hasExpireTimeColumn(conn),
            "legacy DB must report expire_time column absent");
        require("".equals(L065_TimeLimitedEconomyGuard.permanentOnlySqlClause(conn, "v")),
            "legacy DB SQL clause must be empty");
        require(L065_TimeLimitedEconomyGuard.isPermanentDisassembleSlot(conn, OWNER, 0, 5),
            "legacy DB disassemble slot must be allowed");
        L065_TimeLimitedEconomyGuard.requirePermanentDisassembleSlot(conn, OWNER, 0, 5);

        var rows = L065_TimeLimitedEconomyGuard.selectPermanentMaterialRows(conn, OWNER, CRAFT_MAT);
        require(rows.size() == 1 && rows.getFirst().id() == 502L,
            "legacy DB must return crafting material rows without SQL error");
        var uids = L065_TimeLimitedEconomyGuard.boundPermanentMaterialUids(conn, OWNER, CRAFT_MAT, 5);
        require(uids.containsKey(502L), "legacy DB must bind material UIDs without SQL error");
        require(L065_TimeLimitedEconomyGuard.countPermanentMaterials(conn, OWNER, CRAFT_MAT) == 10L,
            "legacy DB permanent count must succeed");
      }

      // 端到端验证老库上的合成、分解与恢复仓退料无缺列异常
      var crafting = new CraftingService(db, resource);
      var crafted = crafting.craft(OWNER, NPC_ID, 1, 1, 100.0);
      require(crafted.grants().size() == 1, "legacy DB crafting must succeed");

      System.setProperty("jfzr.p14.salvageRecoveryVault", "false");
      var disassemble = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(0));
      var disResult = disassemble.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
      require(disResult.removed().size() == 1, "legacy DB disassemble must succeed");

      try (Connection conn = db.open()) {
        Map<Long, Long> stoneUids =
            L065_TimeLimitedEconomyGuard.boundPermanentMaterialUids(conn, OWNER, STONE, 1);
        require(!stoneUids.isEmpty(), "legacy DB stone UID binding must succeed");
        var removed = L065_TimeLimitedEconomyGuard.removePermanentMaterials(conn, OWNER, STONE, 1);
        require(removed.size() == 1, "legacy DB permanent material removal must succeed");
      }
      System.out.println("  [PASS] Case 5: 无 expire_time 列历史老库全链路兼容验证通过");
    }
  }

  private static Path prepareTestResource(Path source, Path target) throws Exception {
    Path formulaDst = target.resolve("Common/Script/Formula");
    Path dbDst = target.resolve("Common/Database");
    Files.createDirectories(formulaDst);
    Files.createDirectories(dbDst);
    for (String script : List.of(
        "PriceTable.lua", "GetPrice.lua", "GetDisassembleFee.lua", "GetDisassembleOutputId.lua")) {
      Files.copy(source.resolve("Common/Script/Formula").resolve(script), formulaDst.resolve(script));
    }
    Files.copy(source.resolve("Common/Database/DBList.xml"), dbDst.resolve("DBList.xml"));
    Files.writeString(dbDst.resolve("ItemDisassemblyInfo_CN.xml"), "<ItemDisassemblyInfo/>\n");
    Files.writeString(dbDst.resolve("GeneralInfo_CN.xml"), """
        <Sdb>
          <GeneralInfo>
            <MaxCraftAndBuyCount value="100"/>
          </GeneralInfo>
        </Sdb>
        """);
    Files.writeString(dbDst.resolve("ShopInfoList.xml"), """
        <Sdb>
          <ShopInfoList>
            <item value="/Database/ShopInfo_L065.xml"/>
          </ShopInfoList>
        </Sdb>
        """);
    Files.writeString(dbDst.resolve("ShopInfo_L065.xml"), """
        <Sdb>
          <ShopInfoList>
            <item>
              <Id value="%s"/>
              <CraftItems>
                <item>
                  <key value="1"/>
                  <value type="Apple::Sdb::ShopInfo::CraftItem">
                    <OutputItemId value="%s"/>
                    <OutputItemStackCount value="1"/>
                    <Order value="1"/>
                    <RequiredItems>
                      <item>
                        <key value="%s"/>
                        <value value="5"/>
                      </item>
                    </RequiredItems>
                    <RequiredGold value="1000"/>
                    <RequiredLevelRange value="(1, 99)"/>
                    <RequiredTierAttackPowerRange value="(0, 999999)"/>
                  </value>
                </item>
              </CraftItems>
            </item>
          </ShopInfoList>
        </Sdb>
        """.formatted(SHOP_ID, CRAFT_OUT, CRAFT_MAT));
    return target;
  }

  private static Database openModernDb(Path dbFile, Path resource) throws Exception {
    Database db = new Database(dbFile.toString(), soloBalance());
    db.applySchema();
    EquipmentMigration.apply(db, resource.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
    seedCommonCatalog(db, resource);
    return db;
  }

  private static Database openLegacyDb(Path dbFile, Path resource) throws Exception {
    Database db = new Database(dbFile.toString(), soloBalance());
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      createLegacyTables(sql);
    }
    seedCommonCatalog(db, resource);
    return db;
  }

  private static SoloBalance soloBalance() {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    return SoloBalance.from(props);
  }

  private static void createLegacyTables(Statement sql) throws SQLException {
    sql.execute("CREATE TABLE IF NOT EXISTS account(id INTEGER PRIMARY KEY,login TEXT,password_hash TEXT)");
    sql.execute("""
        CREATE TABLE IF NOT EXISTS game_character(
          id INTEGER PRIMARY KEY,account_id INTEGER,slot_index INTEGER,
          name TEXT,class_id INTEGER,level INTEGER,gold INTEGER,dia INTEGER DEFAULT 0)
        """);
    sql.execute("""
        CREATE TABLE IF NOT EXISTS character_inventory(
          id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,
          slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,
          item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,
          item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,
          grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,
          stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,
          enhance_level INTEGER NOT NULL DEFAULT 0,
          created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,
          tab INTEGER NOT NULL DEFAULT 0)
        """);
    sql.execute("CREATE TABLE IF NOT EXISTS item_serial_seq(id INTEGER PRIMARY KEY,next_serial INTEGER NOT NULL)");
    sql.execute("INSERT OR IGNORE INTO item_serial_seq(id,next_serial) VALUES(1,400000)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_equipment(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL,kind TEXT NOT NULL,status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(instance_id,kind,status_key))");
    sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing(instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,character_id INTEGER NOT NULL,misses INTEGER NOT NULL DEFAULT 0)");
    sql.execute("CREATE TABLE IF NOT EXISTS economy_enhance_pity(instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,item_uid INTEGER NOT NULL,level INTEGER NOT NULL,misses INTEGER NOT NULL)");
    sql.execute("CREATE TABLE IF NOT EXISTS economy_auction_escrow(id INTEGER PRIMARY KEY AUTOINCREMENT,item_uid INTEGER NOT NULL)");
  }

  private static void seedCommonCatalog(Database db, Path resource) throws Exception {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l065-test','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'L065Tester',0,75," + START_GOLD + ")");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
      sql.execute("INSERT INTO inventory_tab_map VALUES"
          + "('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY,Id TEXT,ItemLevel INTEGER,Grade TEXT,
            InventoryTab TEXT,EquipInfo_EquipPart TEXT,Disassemblable TEXT,
            MaxStackCount INTEGER,MaxPossessionLimit INTEGER,EquipInfo_MaxDurability REAL,
            EquipInfo_InitialEnhanceLevel TEXT,EnhanceInfo_InitialEnhanceLevel TEXT,
            src_file TEXT,EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT)
          """);
      sql.execute("""
          INSERT INTO ItemInfo VALUES
            (1,'EQ_BlueSpring_75_01_Sword_00',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',1,0,100.0,'0','0','Item/Weapon.xml','AttackPower','120'),
            (2,'material_Lapisium_Shard',1,'LOW','MATERIAL_TAB','','false',999,0,100.0,'0','0','Item/Material.xml',NULL,NULL),
            (3,'Event_Bind_EnhanceStone',1,'LOW','CONSUME_TAB','','false',999,0,100.0,'0','0','Item/Consume.xml',NULL,NULL),
            (4,'Mat_L065_Crystal',1,'LOW','MATERIAL_TAB','','false',999,0,100.0,'0','0','Item/Material.xml',NULL,NULL),
            (5,'EQ_L065_Crafted_Blade',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',1,0,100.0,'0','0','Item/Weapon.xml','AttackPower','150')
          """);
      sql.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY,Id TEXT,IsCanonical INTEGER)");
      sql.execute("INSERT INTO ShopInfo VALUES(1,'" + SHOP_ID + "',1)");
      sql.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo(Id TEXT,Shop_table TEXT,Shop_row_id INTEGER)");
      sql.execute("INSERT INTO FixedNpcInfo VALUES('" + NPC_ID + "','ShopInfo',1)");
      sql.execute("CREATE TABLE IF NOT EXISTS ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT)");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS DisassemblyOutput(
            row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,
            _ordinal TEXT,ItemId TEXT,QuantityRange TEXT)
          """);
      var formulas = new SalvageFormulas(resource);
      var quote = formulas.quote(GEAR, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", new SplittableRandom(0));
      sql.execute("INSERT INTO ItemDisassemblyInfo VALUES(1,'" + quote.outputKey() + "','ItemDisassemblyInfo_CN.xml')");
      sql.execute("INSERT INTO DisassemblyOutput VALUES(1,'ItemDisassemblyInfo','1','0','" + SHARD + "','(2,2)')");
      sql.execute("CREATE TABLE IF NOT EXISTS item_serial_seq(id INTEGER PRIMARY KEY,next_serial INTEGER NOT NULL)");
      sql.execute("INSERT OR REPLACE INTO item_serial_seq(id,next_serial) VALUES(1,500000)");
      sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing(instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,character_id INTEGER NOT NULL,misses INTEGER NOT NULL DEFAULT 0)");
      sql.execute("CREATE TABLE IF NOT EXISTS economy_enhance_pity(instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,item_uid INTEGER NOT NULL,level INTEGER NOT NULL,misses INTEGER NOT NULL)");
    }
  }

  private static void insertEquipment(
      Database db, long id, int slot, long serial, String expireTime) throws SQLException {
    String sql = """
        INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab)
        VALUES(?,1,?,?,?,0,?,1,'RARE',100.0,1,0,0,?,0)
        """;
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setInt(2, slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setString(5, GEAR);
      ps.setString(6, expireTime);
      ps.executeUpdate();
    }
  }

  private static void insertLegacyEquipment(Database db, long id, int slot, long serial)
      throws SQLException {
    String sql = """
        INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)
        VALUES(?,1,?,?,?,0,?,1,'RARE',100.0,1,0,0,0)
        """;
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setInt(2, slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setString(5, GEAR);
      ps.executeUpdate();
    }
  }

  private static void insertMaterial(
      Database db, long id, int slot, int tab, long serial, String itemId, long rowId, int count,
      String expireTime) throws SQLException {
    String sql = """
        INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab)
        VALUES(?,1,?,?,?,0,?,?,'LOW',100.0,?,0,0,?,?)
        """;
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setInt(2, slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setString(5, itemId);
      ps.setLong(6, rowId);
      ps.setInt(7, count);
      ps.setString(8, expireTime);
      ps.setInt(9, tab);
      ps.executeUpdate();
    }
  }

  private static void insertLegacyMaterial(
      Database db, long id, int slot, int tab, long serial, String itemId, long rowId, int count)
      throws SQLException {
    String sql = """
        INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)
        VALUES(?,1,?,?,?,0,?,?,'LOW',100.0,?,0,0,?)
        """;
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setInt(2, slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setString(5, itemId);
      ps.setLong(6, rowId);
      ps.setInt(7, count);
      ps.setInt(8, tab);
      ps.executeUpdate();
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<Long, Long> invokeVaultBoundMaterialUids(
      Connection conn, long owner, String key, int qty) throws Exception {
    Method bound = SalvageRecoveryVault.class.getDeclaredMethod(
        "boundMaterialUids", Connection.class, long.class, String.class, int.class);
    bound.setAccessible(true);
    return (Map<Long, Long>) bound.invoke(null, conn, owner, key, qty);
  }

  @SuppressWarnings("unchecked")
  private static List<org.jfzr.data.dao.RewardInventory.Removed> invokeVaultReturnMaterial(
      Connection conn, long owner, String key, int qty) throws Exception {
    Method ret = SalvageRecoveryVault.class.getDeclaredMethod(
        "returnMaterial",
        Connection.class,
        UnifiedGameLedgerRepository.class,
        long.class,
        String.class,
        int.class);
    ret.setAccessible(true);
    var ledger = new UnifiedGameLedgerRepository(conn, 0x6F6B, "l065-test:" + owner + ":" + key);
    return (List<org.jfzr.data.dao.RewardInventory.Removed>) ret.invoke(null, conn, ledger, owner, key, qty);
  }

  private static long scalar(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open()) {
      return scalar(conn, sql, args);
    }
  }

  private static long scalar(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "missing scalar row");
        return rs.getLong(1);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectBusinessRejection(ThrowingRunnable action) throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("expected BusinessRejectionException");
  }

  private static void expectIllegalArgument(ThrowingRunnable action, String expectedMessage)
      throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(expectedMessage.equals(expected.getMessage()),
          "expected '" + expectedMessage + "' but got '" + expected.getMessage() + "'");
      return;
    }
    throw new AssertionError("expected IllegalArgumentException: " + expectedMessage);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
