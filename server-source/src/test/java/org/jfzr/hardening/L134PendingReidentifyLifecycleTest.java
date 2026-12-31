// 【模块职责】离线回归验证 pending_reidentify_options 在重洗、制作、分解恢复金库与历史孤儿取消自愈全生命周期不变量。
// 【上游入口与下游输出】创建隔离临时 SQLite 与 XML 资源，驱动 RepairAndOptionService、CraftingService、DisassembleService 与 SalvageRecoveryVault。
// 【线程模型与不变量】单进程独占临时库，不触碰真实存档；覆盖 0xD73C->0xCA0C 清理、制作/分解事务原子清理及孤儿自愈解阻。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 pending_reidentify_options 清理或确认逻辑后必须全量运行本测试。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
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
import org.jfzr.economy.CraftingService;
import org.jfzr.economy.DisassembleService;
import org.jfzr.economy.RepairAndOptionService;
import org.jfzr.economy.SalvageFormulas;
import org.jfzr.economy.SalvageRecoveryVault;
import org.jfzr.protocol.InventoryItemBusiness;

public final class L134PendingReidentifyLifecycleTest {
  private static final long OWNER = 1L;
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final String SHARD = "material_Lapisium_Shard";
  private static final String STONE = "Event_Bind_EnhanceStone";

  private L134PendingReidentifyLifecycleTest() {}

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("l134-pending-lifecycle-");
    Path customRes = seedResources(tmp.resolve("res"));
    Path minimalRes = resolveMinimalResource(args);
    testStageThenReassignClearsPending(tmp.resolve("s1-reassign.db"), customRes);
    testCraftConsumesPendingGearUnblocksOther(tmp.resolve("s2-craft.db"), customRes);
    testDisassembleAndVaultRestoreNoResurrection(tmp.resolve("s3-salvage.db"), minimalRes);
    testOrphanSelfHealingUnblocksConfirm(tmp.resolve("s4-orphan.db"), customRes);
    System.out.println("ALL L134 PENDING REIDENTIFY LIFECYCLE TESTS PASSED (4/4)!");
  }

  private static void testStageThenReassignClearsPending(Path dbFile, Path res) throws Exception {
    try (Database db = openSimpleDb(dbFile)) {
      seedReidentifyDb(db);
      var service = new RepairAndOptionService(db, res);
      var staged =
          service.reidentifyWithModifiers(
              OWNER, 0, 0, "Cat_AllGood",
              new RepairAndOptionService.ReidentifyModifiers("Prot_Keep", "", Map.of()), 101L);
      req(staged.instance() == 101L && staged.pending(), "staged target must be 101 and pending");
      req(pendingCount(db, OWNER, 101L) == 1, "0xD73C stage must persist pending row");

      var reassigned = service.reassignNative(OWNER, 101L, 202L, 202L);
      req(reassigned.instance() == 101L, "0xCA0C reassign must target 101");
      req(pendingCount(db, OWNER, 101L) == 0, "0xCA0C reassign must clear pending row");
      String statsAfterReassign = queryStats(db, 101L);
      req(statsAfterReassign.contains("NormalOpt=12.0"),
          "0xCA0C must persist NormalOpt=12.0: " + statsAfterReassign);

      var confirmAfter = service.confirmPendingReidentify(OWNER, null, true);
      req(confirmAfter == null, "0x9F4C(confirm=true) after 0xCA0C must find no pending record");
      req(statsAfterReassign.equals(queryStats(db, 101L)),
          "0x9F4C after 0xCA0C must not roll back options");
    }
    System.out.println("PASS [1/4]: 0xD73C -> 0xCA0C automatically clears pending and blocks rollback");
  }

  private static void testCraftConsumesPendingGearUnblocksOther(Path dbFile, Path res)
      throws Exception {
    try (Database db = openSimpleDb(dbFile)) {
      seedReidentifyDb(db);
      seedCraftingTables(db);
      var repairSvc = new RepairAndOptionService(db, res);
      var craftSvc = new CraftingService(db, res);

      repairSvc.reidentifyWithModifiers(
          OWNER, 0, 0, "Cat_AllGood",
          new RepairAndOptionService.ReidentifyModifiers("Prot_Keep", "", Map.of()), 301L);
      exec(db, "UPDATE pending_reidentify_options SET created_at_ms=1000 WHERE instance_id=101");
      insertPending(db, OWNER, 102L, "{\"GoodOpt\":50.0}", 2000L);
      req(pendingCount(db, OWNER, 101L) == 1 && pendingCount(db, OWNER, 102L) == 1,
          "both weapons must have pending rows before craft");

      craftSvc.craft(OWNER, "Npc_Craft_01", 1, 1, 100.0);
      req(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=102") == 0,
          "craft must consume weapon 102");
      req(pendingCount(db, OWNER, 102L) == 0,
          "craft must clear pending row of consumed weapon 102");
      req(pendingCount(db, OWNER, 101L) == 1,
          "craft must keep unrelated weapon 101 pending row intact");

      var confirmed = repairSvc.confirmPendingReidentify(OWNER, null, true);
      req(confirmed != null && confirmed.instance() == 101L && confirmed.confirmed()
          && confirmed.status() == RepairAndOptionService.PendingConfirmStatus.APPLIED,
          "confirming remaining weapon 101 must succeed without being blocked");
      req(pendingCount(db, OWNER, 101L) == 0, "weapon 101 pending row deleted after confirm");
      req(queryStats(db, 101L).contains("GoodOpt=50.0"),
          "weapon 101 candidate options applied on confirm");
    }
    System.out.println("PASS [2/4]: Crafting consumes pending gear, clears pending, and keeps other confirm working");
  }

  private static void testDisassembleAndVaultRestoreNoResurrection(Path dbFile, Path minimalRes)
      throws Exception {
    String prevVault = System.getProperty("jfzr.p14.salvageRecoveryVault");
    try {
      System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
      try (Database db = openVaultDb(dbFile, minimalRes)) {
        long targetId = scalar(db, "SELECT id FROM character_inventory WHERE tab=0 AND slot_index=5");
        long siblingId = scalar(db, "SELECT id FROM character_inventory WHERE tab=0 AND slot_index=6");
        seedPendingTable(db);
        insertPending(db, OWNER, targetId, "{\"AttackPower\":999.0}", 1000L);
        insertPending(db, OWNER, siblingId, "{\"AttackPower\":888.0}", 900L);
        req(pendingCount(db, OWNER, targetId) == 1, "target pending row seeded");

        var disassemble =
            new DisassembleService(db, new SalvageFormulas(minimalRes), new SplittableRandom(0));
        disassemble.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
        req(pendingCount(db, OWNER, targetId) == 0,
            "vault disassemble must clear target pending row");
        req(pendingCount(db, OWNER, siblingId) == 1,
            "vault disassemble must not touch sibling pending row");

        var vault = new SalvageRecoveryVault(db);
        long ticket = vault.offers(OWNER).getFirst().ticket();

        // Injecting an orphan pending row for the vaulted id must be blocked by SalvageVaultSnapshot.rejectReferenced.
        insertPending(db, OWNER, targetId, "{\"AttackPower\":777.0}", 2000L);
        expectReject(
            () -> vault.restore(OWNER, ticket),
            "pending_reidentify_options");
        exec(db, "DELETE FROM pending_reidentify_options WHERE character_id=1 AND instance_id=" + targetId);

        var recovered = vault.restore(OWNER, ticket);
        req(recovered.item().id() == targetId, "vault restore must preserve original instance_id");
        req(pendingCount(db, OWNER, targetId) == 0,
            "vault restore must not resurrect cleared pending row");

        // Direct (non-vault) disassemble must also clear pending via cleanupExtendedAttributes.
        System.setProperty("jfzr.p14.salvageRecoveryVault", "false");
        disassemble.execute(OWNER, List.of(new DisassembleService.Slot(0, 6)));
        req(pendingCount(db, OWNER, siblingId) == 0,
            "direct disassemble must clear sibling pending row");
      }
    } finally {
      restoreProperty("jfzr.p14.salvageRecoveryVault", prevVault);
    }
    System.out.println("PASS [3/4]: Disassemble clears pending and SalvageRecoveryVault restore prevents resurrection");
  }

  private static void testOrphanSelfHealingUnblocksConfirm(Path dbFile, Path res)
      throws Exception {
    try (Database db = openSimpleDb(dbFile)) {
      seedReidentifyDb(db);
      var service = new RepairAndOptionService(db, res);

      // Stage valid pending on weapon 101 (older), then inject newer historical orphan 999999.
      service.reidentifyWithModifiers(
          OWNER, 0, 0, "Cat_AllGood",
          new RepairAndOptionService.ReidentifyModifiers("Prot_Keep", "", Map.of()), 401L);
      exec(db, "UPDATE pending_reidentify_options SET created_at_ms=1000 WHERE instance_id=101");
      insertPending(db, OWNER, 999999L, "{\"GoodOpt\":50.0}", 9000L);

      var cancelled = service.confirmPendingReidentify(OWNER, null, false);
      req(cancelled != null && cancelled.instance() == 999999L
          && !cancelled.confirmed()
          && cancelled.status() == RepairAndOptionService.PendingConfirmStatus.STALE_CLEARED
          && cancelled.worn() == null && cancelled.appliedOptions().isEmpty(),
          "confirm=false must delete orphan and return STALE_CLEARED result");
      req(pendingCount(db, OWNER, 999999L) == 0, "orphan 999999 must be deleted on cancel");

      var confirmed101 = service.confirmPendingReidentify(OWNER, null, true);
      req(confirmed101 != null && confirmed101.instance() == 101L && confirmed101.confirmed()
          && confirmed101.status() == RepairAndOptionService.PendingConfirmStatus.APPLIED,
          "weapon 101 confirm must succeed once orphan is cleared");

      // Also verify confirm=true on a newer orphan deletes the orphan and returns STALE_CLEARED, unblocking 102.
      service.reidentifyWithModifiers(
          OWNER, 0, 1, "Cat_AllGood",
          new RepairAndOptionService.ReidentifyModifiers("Prot_Keep", "", Map.of()), 402L);
      exec(db, "UPDATE pending_reidentify_options SET created_at_ms=1000 WHERE instance_id=102");
      insertPending(db, OWNER, 888888L, "{\"GoodOpt\":50.0}", 9500L);

      var staleOnConfirm = service.confirmPendingReidentify(OWNER, null, true);
      req(staleOnConfirm != null && staleOnConfirm.instance() == 888888L
          && !staleOnConfirm.confirmed()
          && staleOnConfirm.status() == RepairAndOptionService.PendingConfirmStatus.STALE_CLEARED
          && staleOnConfirm.worn() == null && staleOnConfirm.appliedOptions().isEmpty(),
          "confirm=true on orphan must delete orphan and return STALE_CLEARED");
      req(pendingCount(db, OWNER, 888888L) == 0,
          "confirm=true on orphan must persist orphan deletion");

      var confirmed102 = service.confirmPendingReidentify(OWNER, null, true);
      req(confirmed102 != null && confirmed102.instance() == 102L && confirmed102.confirmed()
          && confirmed102.status() == RepairAndOptionService.PendingConfirmStatus.APPLIED,
          "weapon 102 confirm must succeed after orphan deletion on STALE_CLEARED confirm=true");
    }
    System.out.println("PASS [4/4]: Pre-seeded historical orphan self-heals on confirm=false and confirm=true");
  }

  private static Path resolveMinimalResource(String[] args) {
    if (args.length > 0) {
      return Path.of(args[0]).toAbsolutePath().normalize();
    }
    Path cwd = Path.of("resource-minimal").toAbsolutePath().normalize();
    if (Files.isDirectory(cwd)) {
      return cwd;
    }
    return Path.of("../resource-minimal").toAbsolutePath().normalize();
  }

  private static Database openSimpleDb(Path dbFile) throws Exception {
    return new Database(dbFile.toString(), SoloBalance.from(new Properties()));
  }

  private static Database openVaultDb(Path dbFile, Path resource) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbFile.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db, resource.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l134-vault','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'VaultHero',0,75,500000)");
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
            src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)
          """);
      sql.execute("""
          INSERT INTO ItemInfo VALUES
            (1,'EQ_BlueSpring_75_01_Sword_00',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',1,0,100.0,'Item/Weapon.xml','AttackPower','120'),
            (2,'material_Lapisium_Shard',1,'LOW','MATERIAL_TAB','','false',999,0,100.0,'Item/Material.xml',NULL,NULL),
            (3,'Event_Bind_EnhanceStone',1,'LOW','CONSUME_TAB','','false',999,0,100.0,'Item/Consume.xml',NULL,NULL)
          """);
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
      sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing(instance_id INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,misses INTEGER NOT NULL DEFAULT 0)");
      sql.execute("""
          INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)
          VALUES
            (1,5,5,200001,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',100.0,1,0,9,0),
            (1,6,6,200002,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',100.0,1,0,5,0)
          """);
      sql.execute("UPDATE item_serial_seq SET next_serial=200010 WHERE id=1");
    }
    return db;
  }

  private static void seedReidentifyDb(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INT, level INT)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
        + "EquipInfo_EquipPart TEXT, EquipInfo_EquipCategory TEXT, ItemLevel TEXT, "
        + "EquipInfo_MaxDurability REAL, EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, "
        + "EquipInfo_Status_value TEXT, EquipInfo_SpecificIdentifyTableId TEXT, "
        + "UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
        + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, "
        + "UsableInfo_LimitLevel TEXT, Grade TEXT DEFAULT 'RARE', MaxStackCount INT DEFAULT 1, "
        + "MaxPossessionLimit INT DEFAULT 0, EquipInfo_InitialEnhanceLevel TEXT DEFAULT '0', "
        + "EnhanceInfo_InitialEnhanceLevel TEXT DEFAULT '0')");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
        + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
        + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, "
        + "enhance_level INT DEFAULT 0, tab INT, option_choice TEXT, expire_time TEXT)");
    exec(db, "CREATE TABLE character_equipment(character_id INT, slot TEXT, instance_id INT)");
    exec(db, "CREATE TABLE item_detail(equip_id INT, attack_power REAL)");
    exec(db, "CREATE TABLE equipment_instance_status(instance_id INT, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    exec(db, "CREATE TABLE equipment_level_status(level INT, status_key TEXT, factor REAL)");
    exec(db, "CREATE TABLE item_status_by_level(level INT, attack_power REAL)");
    exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INTEGER PRIMARY KEY, character_id INTEGER, misses INTEGER DEFAULT 0)");
    exec(db, "INSERT INTO game_character VALUES(1, 50000, 65)");
    exec(db, "INSERT INTO equipment_level_status VALUES(60,'AttackPower',1.0),(60,'GoodOpt',1.0),(60,'NormalOpt',1.0)");
    exec(db, "INSERT INTO ItemInfo(row_id,Id,InventoryTab,EquipInfo_EquipPart,EquipInfo_EquipCategory,"
        + "ItemLevel,EquipInfo_MaxDurability,EquipInfo_Identified,EquipInfo_Status_key,EquipInfo_Status_value,"
        + "EquipInfo_SpecificIdentifyTableId,UsableInfo_UseEffect,UsableInfo_Params_key,UsableInfo_Params_value,"
        + "UsableInfo_TargetLimitGrade,UsableInfo_TargetLimitItemLevel,UsableInfo_LimitLevel,Grade,MaxStackCount) VALUES"
        + "(1,'Wep_A','EQUIPMENT_TAB','MAIN_WEAPON','','60',100.0,'true',NULL,NULL,'','','','','','','','RARE',1),"
        + "(2,'Wep_B','EQUIPMENT_TAB','MAIN_WEAPON','','60',100.0,'true',NULL,NULL,'','','','','','','','RARE',1),"
        + "(3,'Craft_Out','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','','','','','','','RARE',99),"
        + "(10,'Cat_AllGood','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99),"
        + "(11,'Cat_Normal','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99),"
        + "(12,'Prot_Keep','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_PROTECT','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99)");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time) VALUES"
        + "(101,1,0,0,1001,1,'Wep_A',1,'RARE',100.0,1,0,0,'p3:SDB-identify',NULL),"
        + "(102,1,1,1,1002,1,'Wep_B',2,'RARE',100.0,1,0,0,'p3:SDB-identify',NULL),"
        + "(201,1,0,0,2001,1,'Cat_AllGood',10,'RARE',0.0,5,0,1,NULL,'2099-01-01 00:00:00'),"
        + "(202,1,1,1,2002,1,'Cat_Normal',11,'RARE',0.0,5,0,1,NULL,'2099-01-01 00:00:00'),"
        + "(203,1,2,2,2003,1,'Prot_Keep',12,'RARE',0.0,10,0,1,NULL,'2099-01-01 00:00:00')");
    exec(db, "INSERT INTO equipment_instance_status VALUES"
        + "(101,'STATUS','AttackPower',99.0,'p3:SDB-identify'),"
        + "(102,'STATUS','AttackPower',88.0,'p3:SDB-identify')");
  }

  private static void seedCraftingTables(Database db) throws Exception {
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(db, "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE')");
    exec(db, "CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INT)");
    exec(db, "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1, 24, 0, 'GeneralInfo_CN.xml')");
    exec(db, "CREATE TABLE FixedNpcInfo(Id TEXT, Shop_table TEXT, Shop_row_id INT)");
    exec(db, "CREATE TABLE ShopInfo(row_id INT PRIMARY KEY, Id TEXT, IsCanonical INT)");
    exec(db, "INSERT INTO ShopInfo VALUES(1, 'Shop_Craft_01', 1)");
    exec(db, "INSERT INTO FixedNpcInfo VALUES('Npc_Craft_01', 'ShopInfo', 1)");
  }

  private static void seedPendingTable(Database db) throws Exception {
    exec(db, """
        CREATE TABLE IF NOT EXISTS pending_reidentify_options(
          character_id INTEGER NOT NULL,
          instance_id INTEGER NOT NULL,
          candidate_options_json TEXT NOT NULL,
          locked_indices_json TEXT NOT NULL,
          protector_item_id TEXT NOT NULL DEFAULT '',
          evaluation_item_id TEXT NOT NULL DEFAULT '',
          catalyst_item_id TEXT NOT NULL DEFAULT '',
          created_at_ms INTEGER NOT NULL,
          PRIMARY KEY(character_id, instance_id))
        """);
  }

  private static void insertPending(
      Database db, long owner, long instanceId, String candidateJson, long createdAtMs)
      throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("""
            INSERT INTO pending_reidentify_options(
              character_id,instance_id,candidate_options_json,locked_indices_json,
              protector_item_id,evaluation_item_id,catalyst_item_id,created_at_ms)
            VALUES(?,?,?,'[]','','','Cat_AllGood',?)
            """)) {
      ps.setLong(1, owner);
      ps.setLong(2, instanceId);
      ps.setString(3, candidateJson);
      ps.setLong(4, createdAtMs);
      ps.executeUpdate();
    }
  }

  private static Path seedResources(Path res) throws Exception {
    Path dbDir = res.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Path luaDir = res.resolve("Common/Script/Formula");
    Files.createDirectories(itemDir);
    Files.createDirectories(dbDir.resolve("Shop"));
    Files.createDirectories(luaDir);
    Files.writeString(dbDir.resolve("GeneralInfo_CN.xml"), """
        <root><item>
          <RepairFeeRateOfEquipmentPrice value="0.1"/>
          <WeaponDurabilityDecreasePerHit value="0.1"/>
          <ArmorDurabilityDecreasePerHit value="0.1"/>
          <AccessoryDurabilityDecreasePerHit value="0.1"/>
          <MaxCraftAndBuyCount value="99"/>
        </item></root>
        """);
    Files.writeString(dbDir.resolve("IdentifyOptionList.xml"),
        "<root><item><item value=\"/Database/IdentifyPools.xml\"/></item></root>");
    Files.writeString(dbDir.resolve("IdentifyPools.xml"), """
        <root><item>
          <item><EquipPart value="MAIN_WEAPON"/><Grade value="RARE"/><EquipCategory value=""/><Id value=""/>
            <OptionDetails><item><LevelRange value="(1, 100)"/><StatusCountRange value="(1, 1)"/>
              <Statuses><item><IncreaseType value="ADD"/><Id value="NormalOpt"/><ValueRange value="(12, 12)"/><Probability value="1.0"/></item></Statuses>
            </item></OptionDetails>
            <GoodOptionDetails><item><LevelRange value="(1, 100)"/><StatusCountRange value="(1, 1)"/>
              <Statuses><item><IncreaseType value="ADD"/><Id value="GoodOpt"/><ValueRange value="(50, 50)"/><Probability value="1.0"/></item></Statuses>
            </item></GoodOptionDetails>
          </item>
        </item></root>
        """);
    Files.writeString(itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost><item><CostType value=\"IDENTIFY\"/><Grade value=\"RARE\"/>"
            + "<LevelRange value=\"(1, 100)\"/><Gold value=\"100\"/><Materials/></item></IdentifyCost></item></root>");
    Files.writeString(dbDir.resolve("ShopInfoList.xml"),
        "<root><item><item value=\"/Database/Shop/ShopCraft.xml\"/></item></root>");
    Files.writeString(dbDir.resolve("Shop/ShopCraft.xml"), """
        <root><item><item>
          <Id value="Shop_Craft_01"/>
          <CraftItems><item>
            <key value="1"/>
            <value type="Apple::Sdb::ShopInfo::CraftItem">
              <OutputItemId value="Craft_Out"/>
              <OutputItemStackCount value="1"/>
              <Order value="1"/>
              <RequiredItems><item><key value="Wep_B"/><value value="1"/></item></RequiredItems>
              <RequiredGold value="100"/>
              <RequiredLevelRange value="(1, 99)"/>
              <RequiredTierAttackPowerRange value="(0, 999999)"/>
            </value>
          </item></CraftItems>
        </item></item></root>
        """);
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleOutputId.lua"), "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return res;
  }

  private static long pendingCount(Database db, long owner, long instanceId) throws Exception {
    return scalar(
        db,
        "SELECT count(*) FROM pending_reidentify_options WHERE character_id=? AND instance_id=?",
        owner,
        instanceId);
  }

  private static String queryStats(Database db, long instanceId) throws Exception {
    var sb = new StringBuilder();
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT status_key,value FROM equipment_instance_status WHERE instance_id=? ORDER BY status_key")) {
      ps.setLong(1, instanceId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          sb.append(rs.getString(1)).append('=').append(rs.getDouble(2)).append(';');
        }
      }
    }
    return sb.toString();
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); var ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (var rs = ps.executeQuery()) {
        req(rs.next(), "empty scalar query: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static void expectReject(Action action, String expectedSnippet) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      req(expected.getMessage() != null && expected.getMessage().contains(expectedSnippet),
          "expected message containing '" + expectedSnippet + "', got: " + expected.getMessage());
      return;
    }
    throw new AssertionError("Expected rejection containing: " + expectedSnippet);
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void req(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
