// 【模块职责】用四种普通礼包分别核对概率、选择、锁定与钥匙消耗规则。
// 【上游入口与下游输出】PhaseDProgressionRegression 在独立临时 SQLite 库运行。
// 【线程模型与不变量】复用同一测试角色；初始物品、奖励、钥匙和落盘数量不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持这些合成规则及每项原有断言，不把它们算作线上掉落。
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.feature.ConsumableUseService;
import org.jfzr.feature.PackageUseService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

final class ProgressionGiftBoxesRegression {
  private ProgressionGiftBoxesRegression() {}

  public static void main(String[] args) throws Exception {
    verifyServiceSync();
  }

  private static void seedDefinitions(Database db) throws Exception {
    PhaseDProgressionRegression.exec(db, "INSERT INTO ItemInfo VALUES"
        + "(20,'Box_Prob','CONSUME_TAB',10,0,'HIGH',0.0,'','1','OPEN_ITEMPACKAGE','0','0',''),"
        + "(21,'Box_Select','CONSUME_TAB',10,0,'HIGH',0.0,'','1','OPEN_ITEMPACKAGE','0','0',''),"
        + "(22,'Box_Lock','CONSUME_TAB',10,0,'HIGH',0.0,'','1','OPEN_ITEMPACKAGE','0','0',''),"
        + "(23,'Box_Keyed','CONSUME_TAB',10,0,'HIGH',0.0,'','1','OPEN_ITEMPACKAGE','0','0',''),"
        + "(24,'Key_Box','CONSUME_TAB',10,0,'LOW',0.0,'','1','','0','0','')");
    String openXml = "<item><UsableInfo><UseEffect type=\"wstring\" value=\"OPEN_ITEMPACKAGE\"/>"
        + "<CooldownCategory type=\"wstring\" value=\"NONE\"/>"
        + "<CanUseInVillage type=\"bool\" value=\"true\"/>"
        + "<Params type=\"associative_array\"><item type=\"pair\">"
        + "<key type=\"wstring\" value=\"ItemPackageId\"/>"
        + "<value type=\"wstring\" value=\"%s\"/></item></Params></UsableInfo></item>";
    PhaseDProgressionRegression.exec(db, "INSERT INTO consumable_item_definition VALUES('Box_Prob','" + String.format(openXml, "Box_Prob") + "'),"
        + "('Box_Select','" + String.format(openXml, "Box_Select") + "'),"
        + "('Box_Lock','" + String.format(openXml, "Box_Lock") + "'),"
        + "('Box_Keyed','" + String.format(openXml, "Box_Keyed") + "')");
  }

  private static void seedPackageRules(Database db) throws Exception {
    PhaseDProgressionRegression.exec(db, "INSERT INTO consumable_package_definition VALUES"
        + "('Box_Prob','<item type=\"Apple::Sdb::ItemPackageInfo\">"
        + "<ItemPackageType type=\"wstring\" value=\"FIREWORK\"/>"
        + "<ItemPackageOpenType type=\"wstring\" value=\"EQUIPMENT\"/><PackageLists type=\"array\">"
        + "<item><RequireItemIds type=\"array\"/><ContainedItems type=\"array\">"
        + "<item><InfoType type=\"wstring\" value=\"Class\"/><Probability type=\"double\" value=\"0\"/>"
        + "<IsJackPot type=\"bool\" value=\"true\"/><ItemIdForClass type=\"array\">"
        + "<item><ClassList type=\"array\"><item type=\"wstring\" value=\"warrior\"/></ClassList>"
        + "<ItemList type=\"array\"><item>"
        + "<Id type=\"wstring\" value=\"Event_Bind_EnhanceStone\"/>"
        + "<Count type=\"int\" value=\"1\"/></item></ItemList></item>"
        + "</ItemIdForClass></item></ContainedItems></item></PackageLists></item>'),"
        + "('Box_Select','<item type=\"Apple::Sdb::ItemPackageInfo\">"
        + "<ItemPackageType type=\"wstring\" value=\"SELECTION\"/>"
        + "<PackageLists type=\"array\"><item><RequireItemIds type=\"array\"/>"
        + "<SelectionCount type=\"int\" value=\"1\"/>"
        + "<ContainedItems type=\"array\"><item>"
        + "<InfoType type=\"wstring\" value=\"DEFAULT\"/><Probability type=\"double\" value=\"1\"/>"
        + "<ItemList type=\"array\"><item><Id type=\"wstring\" value=\"Material_Ore\"/>"
        + "<Count type=\"int\" value=\"2\"/></item></ItemList></item>"
        + "</ContainedItems></item></PackageLists></item>'),"
        + "('Box_Lock','<item type=\"Apple::Sdb::ItemPackageInfo\"><PackageLists type=\"array\">"
        + "<item><RequireItemIds type=\"array\"/>"
        + "<RemainLockExpirationRange type=\"int2\" value=\"(1, 2)\"/>"
        + "<ContainedItems type=\"array\"/></item></PackageLists></item>'),"
        + "('Box_Keyed','<item type=\"Apple::Sdb::ItemPackageInfo\"><PackageLists type=\"array\">"
        + "<item><RequireItemIds type=\"array\"><item type=\"wstring\" value=\"Key_Box\"/>"
        + "</RequireItemIds>"
        + "<RequiredGold type=\"int\" value=\"100\"/><LevelRange type=\"int2\" value=\"(1, 60)\"/>"
        + "<ContainedItems type=\"array\"><item>"
        + "<InfoType type=\"wstring\" value=\"DEFAULT\"/><Probability type=\"double\" value=\"1\"/>"
        + "<ItemList type=\"array\"><item><Id type=\"wstring\" value=\"Material_Ore\"/>"
        + "<Count type=\"int\" value=\"1\"/></item></ItemList></item>"
        + "</ContainedItems></item></PackageLists></item>')");
  }

  private static void seedInventory(Database db) throws Exception {
    PhaseDProgressionRegression.exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
        + "(20,1,10,10,6001,0,'Box_Prob',20,'HIGH',0,1,0,1),(21,1,11,11,6002,0,'Box_Select',21,'HIGH',0,1,0,1),"
        + "(22,1,12,12,6003,0,'Box_Lock',22,'HIGH',0,1,0,1),(23,1,13,13,6004,0,'Box_Keyed',23,'HIGH',0,1,0,1),"
        + "(24,1,14,14,6005,0,'Key_Box',24,'LOW',0,1,0,1)");
  }

  static void verify(Database db) throws Exception {
    seedDefinitions(db);
    seedPackageRules(db);
    seedInventory(db);
    ConsumableUseDao dao = new ConsumableUseDao(db);
    var probRes = dao.use(1, 1, 10, false, false);
    PhaseDProgressionRegression.check(probRes.ok(),
        "FIREWORK/EQUIPMENT/Class/0-weight/IsJackPot box opens: " + probRes.code()
        + " | " + probRes.detail() + " | " + probRes.selectionIssue());
    PhaseDProgressionRegression.check(probRes.consumedItems().isEmpty() && probRes.walletGoldAfter() == null,
        "plain box outcome has no consumed keys or gold sync");
    PhaseDProgressionRegression.check(dao.open(1, 1, 11, false, false, "Box_Select", 1,
        Map.of("Material_Ore", 2)).ok(),
        "selection box opens");
    var lockRes = dao.use(1, 1, 12, false, false);
    PhaseDProgressionRegression.check("UNSUPPORTED_PACKAGE".equals(lockRes.code()) && !lockRes.ok(),
        "lock modifier returns status, no UOE");
    long goldBeforeKeyed = PhaseDProgressionRegression.queryLong(db, "SELECT gold FROM game_character WHERE id=1");
    var keyedRes = dao.use(1, 1, 13, false, false);
    PhaseDProgressionRegression.check(keyedRes.ok()
        && PhaseDProgressionRegression.queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE id=24") == 0,
        "keyed+gold+levelRange box consumes key and opens");
    PhaseDProgressionRegression.check(keyedRes.consumedItems().size() == 1
        && keyedRes.consumedItems().getFirst().before().slot() == 14
        && keyedRes.consumedItems().getFirst().after() == null,
        "keyed box outcome carries consumed key removal");
    PhaseDProgressionRegression.check(keyedRes.walletGoldAfter() != null
        && keyedRes.walletGoldAfter() == goldBeforeKeyed - 100L,
        "keyed box outcome carries post-debit gold balance");
    verifyServiceSync();
    System.out.println("PASS complex/probability/selectable/keyed gift boxes (0 UOE)");
  }

  private static void verifyServiceSync() throws Exception {
    Path dir = Files.createTempDirectory("gift-box-sync-");
    Path dbPath = dir.resolve("sync.db");
    Path cfgPath = dir.resolve("sync.properties");
    Properties props = new Properties();
    props.setProperty("db.path", dbPath.toString());
    props.setProperty("singleplayer.rebalance.enabled", "false");
    try (var out = Files.newOutputStream(cfgPath)) {
      props.store(out, "gift box sync regression");
    }
    ServerConfig config = loadConfig(cfgPath);
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedServiceSyncFixture(db);
      GameContext ctx = openContext(config, db);
      EmbeddedChannel ch = new EmbeddedChannel();
      try {
        Session session = createSession(ch);
        verifyConsumableServiceMultiSlotSync(ctx, session, ch, db);
        verifyPackageServiceSync(ctx, session, ch, db);
        verifyRollbackEmitsNoSync(ctx, session, ch, db);
        verifyPlainBoxEmitsNoGoldSync(ctx, session, ch);
      } finally {
        ch.finishAndReleaseAll();
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(cfgPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS ConsumableUseService & PackageUseService key/gold sync and rollback guards");
  }

  private static void verifyConsumableServiceMultiSlotSync(
      GameContext ctx, Session session, EmbeddedChannel ch, Database db) throws Exception {
    drainPackets(ch);
    byte[] req = new PacketWriter().u32(1).u16(0).toByteArray();
    ConsumableUseService.use(ctx, session, new Packet(0, req));
    List<Packet> frames = drainPackets(ch);
    List<Packet> inv = frames.stream().filter(p -> p.opcode() == 60812).toList();
    List<Packet> gold = frames.stream().filter(p -> p.opcode() == 9317).toList();
    PhaseDProgressionRegression.check(inv.size() == 4,
        "ConsumableUseService sends box + 2 key slots + reward 60812 (got=" + inv.size() + ")");
    assertSlotSync(inv.get(0), 1L, 0L, 0L);
    assertSlotSync(inv.get(1), 1L, 1L, 0L);
    assertSlotSync(inv.get(2), 1L, 2L, 3L);
    PhaseDProgressionRegression.check(gold.size() == 1, "ConsumableUseService sends one 9317 gold packet");
    PhaseDProgressionRegression.check("4850".equals(NativeScalarCodec.decode(gold.getFirst()).get("Value")),
        "ConsumableUseService gold packet carries 4850");
    PhaseDProgressionRegression.check(frames.stream().anyMatch(p -> p.opcode() == 14117),
        "ConsumableUseService sends 14117 reply");
    PhaseDProgressionRegression.check(
        PhaseDProgressionRegression.queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 4850L,
        "DB gold updated to 4850");
  }

  private static void verifyPackageServiceSync(
      GameContext ctx, Session session, EmbeddedChannel ch, Database db) throws Exception {
    drainPackets(ch);
    byte[] req = buildPackageOpenRequest("Box_Select_Keyed", Map.of("Material_Ore", 2), 1, 1, 3);
    PackageUseService.open(ctx, session, new Packet(0, req));
    List<Packet> frames = drainPackets(ch);
    List<Packet> inv = frames.stream().filter(p -> p.opcode() == 60812).toList();
    List<Packet> gold = frames.stream().filter(p -> p.opcode() == 9317).toList();
    PhaseDProgressionRegression.check(inv.size() == 3,
        "PackageUseService sends box + key slot + reward 60812 (got=" + inv.size() + ")");
    assertSlotSync(inv.get(0), 1L, 3L, 0L);
    assertSlotDelta(inv.get(0), -1);
    assertSlotSync(inv.get(1), 1L, 2L, 1L);
    assertSlotDelta(inv.get(1), -2);
    PhaseDProgressionRegression.check(gold.size() == 1, "PackageUseService sends one 9317 gold packet");
    PhaseDProgressionRegression.check("4600".equals(NativeScalarCodec.decode(gold.getFirst()).get("Value")),
        "PackageUseService gold packet carries 4600");
    PhaseDProgressionRegression.check(frames.stream().anyMatch(p -> p.opcode() == 59175),
        "PackageUseService sends 59175 reply");
    PhaseDProgressionRegression.check(
        PhaseDProgressionRegression.queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 4600L,
        "DB gold updated to 4600");
  }

  private static void verifyRollbackEmitsNoSync(
      GameContext ctx, Session session, EmbeddedChannel ch, Database db) throws Exception {
    drainPackets(ch);
    ConsumableUseService.use(ctx, session, new Packet(0, new PacketWriter().u32(1).u16(4).toByteArray()));
    List<Packet> selfFrames = drainPackets(ch);
    PhaseDProgressionRegression.check(selfFrames.stream().noneMatch(p -> p.opcode() == 60812 || p.opcode() == 9317),
        "SELF_REWARD_PACKAGE rollback emits no 60812 or 9317");
    PhaseDProgressionRegression.check(
        PhaseDProgressionRegression.queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 4600L
            && PhaseDProgressionRegression.queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=103") == 1L,
        "SELF_REWARD_PACKAGE rollback preserves gold and key stack");

    byte[] fullReq = buildPackageOpenRequest("Box_Full_Keyed", Map.of(), 1, 1, 5);
    PackageUseService.open(ctx, session, new Packet(0, fullReq));
    List<Packet> fullFrames = drainPackets(ch);
    PhaseDProgressionRegression.check(fullFrames.stream().noneMatch(p -> p.opcode() == 60812 || p.opcode() == 9317),
        "INVENTORY_FULL rollback emits no 60812 or 9317");
    PhaseDProgressionRegression.check(
        PhaseDProgressionRegression.queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 4600L
            && PhaseDProgressionRegression.queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=103") == 1L,
        "INVENTORY_FULL rollback preserves gold and key stack");
  }

  private static void verifyPlainBoxEmitsNoGoldSync(
      GameContext ctx, Session session, EmbeddedChannel ch) {
    drainPackets(ch);
    ConsumableUseService.use(ctx, session, new Packet(0, new PacketWriter().u32(1).u16(6).toByteArray()));
    List<Packet> frames = drainPackets(ch);
    PhaseDProgressionRegression.check(frames.stream().noneMatch(p -> p.opcode() == 9317),
        "plain box emits no 9317 gold sync");
    PhaseDProgressionRegression.check(frames.stream().filter(p -> p.opcode() == 60812).count() == 2,
        "plain box emits only box + reward 60812");
  }

  private static void seedServiceSyncFixture(Database db) throws Exception {
    db.applySchema();
    PhaseDProgressionRegression.exec(db, "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType TEXT,Id TEXT)");
    PhaseDProgressionRegression.exec(db, "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,"
        + "MaxStackCount INT,MaxPossessionLimit INT,Grade TEXT,EquipInfo_MaxDurability REAL,"
        + "ItemLevel TEXT DEFAULT '1',EquipInfo_EquipPart TEXT DEFAULT '',src_file TEXT DEFAULT '',"
        + "EquipInfo_Status_key TEXT DEFAULT '',EquipInfo_Status_value TEXT DEFAULT '',EquipInfo_BaseStatusId TEXT DEFAULT '')");
    PhaseDProgressionRegression.exec(db, "CREATE TABLE IF NOT EXISTS item_detail(equip_id INT,attack_power REAL)");
    PhaseDProgressionRegression.exec(db, "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INT,kind TEXT,status_key TEXT,value REAL)");
    PhaseDProgressionRegression.exec(db, "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INT,scope TEXT)");
    PhaseDProgressionRegression.exec(db, "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
    PhaseDProgressionRegression.exec(db, "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY,value TEXT)");
    PhaseDProgressionRegression.exec(db, "CREATE TABLE IF NOT EXISTS consumable_item_definition(item_id TEXT PRIMARY KEY,definition_xml TEXT)");
    PhaseDProgressionRegression.exec(db, "CREATE TABLE IF NOT EXISTS consumable_package_definition(package_id TEXT PRIMARY KEY,definition_xml TEXT)");
    PhaseDProgressionRegression.exec(db, "CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INT)");
    PhaseDProgressionRegression.exec(db, "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INT,slot_key INT,slot_index INT,item_serial INT,item_serial_hi INT,item_id TEXT,item_row_id INT,grade TEXT,durability REAL,stack_count INT,equipped INT,tab INT,enhance_level INT DEFAULT 0,option_choice TEXT,expire_time TEXT DEFAULT '',UNIQUE(character_id,tab,slot_index))");
    PhaseDProgressionRegression.exec(db, "CREATE TABLE IF NOT EXISTS character_item_cooldown(character_id INT,category TEXT,expires_ms INT,PRIMARY KEY(character_id,category))");
    PhaseDProgressionRegression.exec(db, "CREATE TABLE IF NOT EXISTS character_item_use_event(event_id TEXT,character_id INT,item_id TEXT,inventory_id INT,effect TEXT,result_detail TEXT)");
    PhaseDProgressionRegression.exec(db, "INSERT OR REPLACE INTO account(id,login,password_hash,cash_point) VALUES(1,'tester','',0)");
    PhaseDProgressionRegression.exec(db, "INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES(1,1,0,'Hero',1,60,5000)");
    PhaseDProgressionRegression.exec(db, "INSERT OR REPLACE INTO ClassInfo VALUES(1,'1','warrior')");
    PhaseDProgressionRegression.exec(db, "INSERT OR REPLACE INTO inventory_tab_map VALUES('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
    PhaseDProgressionRegression.exec(db, "INSERT OR REPLACE INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
    PhaseDProgressionRegression.exec(db, "INSERT OR REPLACE INTO gameplay_setting VALUES('consumable.max_package_open','10')");
    PhaseDProgressionRegression.exec(db, "INSERT OR REPLACE INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,MaxPossessionLimit,Grade,EquipInfo_MaxDurability) VALUES"
        + "(100,'Box_Keyed_Multi','CONSUME_TAB',10,0,'HIGH',0.0),"
        + "(101,'Box_Select_Keyed','CONSUME_TAB',10,0,'HIGH',0.0),"
        + "(102,'Box_Self','CONSUME_TAB',10,0,'HIGH',0.0),"
        + "(103,'Box_Full_Keyed','CONSUME_TAB',10,0,'HIGH',0.0),"
        + "(104,'Box_Plain','CONSUME_TAB',10,0,'HIGH',0.0),"
        + "(105,'Key_Box','CONSUME_TAB',10,0,'LOW',0.0),"
        + "(106,'Material_Ore','MATERIAL_TAB',99,0,'LOW',0.0),"
        + "(107,'Unique_Cap','MATERIAL_TAB',1,1,'RARE',0.0)");
    seedServiceSyncRules(db);
    PhaseDProgressionRegression.exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
        + "(101,1,0,0,7001,0,'Box_Keyed_Multi',100,'HIGH',0,1,0,1),"
        + "(102,1,1,1,7002,0,'Key_Box',105,'LOW',0,2,0,1),"
        + "(103,1,2,2,7003,0,'Key_Box',105,'LOW',0,4,0,1),"
        + "(104,1,3,3,7004,0,'Box_Select_Keyed',101,'HIGH',0,1,0,1),"
        + "(105,1,4,4,7005,0,'Box_Self',102,'HIGH',0,1,0,1),"
        + "(106,1,5,5,7006,0,'Box_Full_Keyed',103,'HIGH',0,1,0,1),"
        + "(107,1,6,6,7007,0,'Box_Plain',104,'HIGH',0,1,0,1),"
        + "(108,1,0,0,7008,0,'Unique_Cap',107,'RARE',0,1,0,3)");
  }

  private static void seedServiceSyncRules(Database db) throws Exception {
    String openXml = "<item><UsableInfo><UseEffect type=\"wstring\" value=\"OPEN_ITEMPACKAGE\"/>"
        + "<CooldownCategory type=\"wstring\" value=\"NONE\"/>"
        + "<CanUseInVillage type=\"bool\" value=\"true\"/>"
        + "<Params type=\"associative_array\"><item type=\"pair\">"
        + "<key type=\"wstring\" value=\"ItemPackageId\"/>"
        + "<value type=\"wstring\" value=\"%s\"/></item></Params></UsableInfo></item>";
    for (String id : List.of("Box_Keyed_Multi", "Box_Select_Keyed", "Box_Self", "Box_Full_Keyed", "Box_Plain")) {
      PhaseDProgressionRegression.exec(db, "INSERT OR REPLACE INTO consumable_item_definition VALUES('"
          + id + "','" + String.format(openXml, id) + "')");
    }
    PhaseDProgressionRegression.exec(db, "INSERT OR REPLACE INTO consumable_package_definition VALUES"
        + "('Box_Keyed_Multi','<item><PackageLists type=\"array\"><item>"
        + "<RequireItemIds type=\"array\"><item type=\"wstring\" value=\"Key_Box\"/></RequireItemIds>"
        + "<RequireItemCount type=\"int\" value=\"3\"/><RequiredGold type=\"int\" value=\"150\"/>"
        + "<ContainedItems type=\"array\"><item><InfoType type=\"wstring\" value=\"DEFAULT\"/>"
        + "<Probability type=\"double\" value=\"1\"/><ItemList type=\"array\"><item>"
        + "<Id type=\"wstring\" value=\"Material_Ore\"/><Count type=\"int\" value=\"1\"/></item></ItemList>"
        + "</item></ContainedItems></item></PackageLists></item>'),"
        + "('Box_Select_Keyed','<item><ItemPackageType type=\"wstring\" value=\"SELECTION\"/>"
        + "<PackageLists type=\"array\"><item>"
        + "<RequireItemIds type=\"array\"><item type=\"wstring\" value=\"Key_Box\"/></RequireItemIds>"
        + "<RequireItemCount type=\"int\" value=\"2\"/><RequiredGold type=\"int\" value=\"250\"/>"
        + "<SelectionCount type=\"int\" value=\"1\"/><ContainedItems type=\"array\"><item>"
        + "<InfoType type=\"wstring\" value=\"DEFAULT\"/><Probability type=\"double\" value=\"1\"/>"
        + "<ItemList type=\"array\"><item><Id type=\"wstring\" value=\"Material_Ore\"/>"
        + "<Count type=\"int\" value=\"2\"/></item></ItemList></item></ContainedItems></item></PackageLists></item>'),"
        + "('Box_Self','<item><PackageLists type=\"array\"><item>"
        + "<RequireItemIds type=\"array\"><item type=\"wstring\" value=\"Key_Box\"/></RequireItemIds>"
        + "<RequiredGold type=\"int\" value=\"100\"/><ContainedItems type=\"array\"><item>"
        + "<InfoType type=\"wstring\" value=\"DEFAULT\"/><Probability type=\"double\" value=\"1\"/>"
        + "<ItemList type=\"array\"><item><Id type=\"wstring\" value=\"Box_Self\"/>"
        + "<Count type=\"int\" value=\"1\"/></item></ItemList></item></ContainedItems></item></PackageLists></item>'),"
        + "('Box_Full_Keyed','<item><PackageLists type=\"array\"><item>"
        + "<RequireItemIds type=\"array\"><item type=\"wstring\" value=\"Key_Box\"/></RequireItemIds>"
        + "<RequiredGold type=\"int\" value=\"100\"/><ContainedItems type=\"array\"><item>"
        + "<InfoType type=\"wstring\" value=\"DEFAULT\"/><Probability type=\"double\" value=\"1\"/>"
        + "<ItemList type=\"array\"><item><Id type=\"wstring\" value=\"Unique_Cap\"/>"
        + "<Count type=\"int\" value=\"1\"/></item></ItemList></item></ContainedItems></item></PackageLists></item>'),"
        + "('Box_Plain','<item><PackageLists type=\"array\"><item><RequireItemIds type=\"array\"/>"
        + "<ContainedItems type=\"array\"><item><InfoType type=\"wstring\" value=\"DEFAULT\"/>"
        + "<Probability type=\"double\" value=\"1\"/><ItemList type=\"array\"><item>"
        + "<Id type=\"wstring\" value=\"Material_Ore\"/><Count type=\"int\" value=\"1\"/></item></ItemList>"
        + "</item></ContainedItems></item></PackageLists></item>')");
  }

  private static byte[] buildPackageOpenRequest(
      String item, Map<String, Integer> selected, int count, int tab, int slot) {
    PacketWriter w = new PacketWriter()
        .bytes(RoleListBuilder.wstr(item))
        .bytes(RoleListBuilder.wstr(""))
        .u16(OpcodeHash.hash16("SelectItemIds"))
        .u16(OpcodeHash.hash16("associative_array"))
        .u32(selected.size());
    for (var entry : selected.entrySet()) {
      w.bytes(RoleListBuilder.wstr(entry.getKey())).u32(entry.getValue());
    }
    return w.u32(count).u32(tab).u16(slot).u8(0).toByteArray();
  }

  private static ServerConfig loadConfig(Path cfgPath) throws Exception {
    String prev = System.getProperty("jfzr.config");
    try {
      System.setProperty("jfzr.config", cfgPath.toString());
      return ServerConfig.load();
    } finally {
      if (prev == null) {
        System.clearProperty("jfzr.config");
      } else {
        System.setProperty("jfzr.config", prev);
      }
    }
  }

  private static GameContext openContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Session createSession(EmbeddedChannel ch) {
    Session session = new Session("gift-box-sess", ch, Stage.GAME);
    session.account("tester");
    session.accountId(1L);
    session.characterId(1);
    session.playerSerial(1001);
    session.combatPlayerHp(100.0);
    return session;
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    for (Object msg = ch.readOutbound(); msg != null; msg = ch.readOutbound()) {
      if (msg instanceof Packet pkt) {
        out.add(pkt);
      } else if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            out.add(new Packet(op, Arrays.copyOfRange(raw, pos + FrameCodec.HEADER_LEN, pos + len)));
            pos += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static void assertSlotSync(Packet packet, long expectedTab, long expectedSlot, long expectedStack) {
    Map<String, Object> decoded = ActorInventoryNativeCodec.decode(60812, packet.body()).values();
    PhaseDProgressionRegression.check(((Number) decoded.get("TabIndex")).longValue() == expectedTab,
        "60812 TabIndex mismatch");
    PhaseDProgressionRegression.check(((Number) decoded.get("SlotIndex")).longValue() == expectedSlot,
        "60812 SlotIndex mismatch");
    @SuppressWarnings("unchecked")
    Map<String, Object> itemInfo = (Map<String, Object>) decoded.get("ItemInfo");
    if (expectedStack == 0L) {
      PhaseDProgressionRegression.check(((Number) itemInfo.get("ItemHash")).longValue() == 0L,
          "60812 empty slot has ItemHash=0");
    } else {
      PhaseDProgressionRegression.check(((Number) itemInfo.get("StackCount")).longValue() == expectedStack,
          "60812 remaining StackCount mismatch");
    }
  }

  private static void assertSlotDelta(Packet packet, int expectedDelta) {
    byte[] body = packet.body();
    PhaseDProgressionRegression.check(body.length >= 12, "60812 payload length >= 12");
    int offset = body.length - 12;
    int rawDelta = (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
    PhaseDProgressionRegression.check(rawDelta == expectedDelta,
        "60812 raw delta mismatch: expected=" + expectedDelta + " got=" + rawDelta);
  }
}
