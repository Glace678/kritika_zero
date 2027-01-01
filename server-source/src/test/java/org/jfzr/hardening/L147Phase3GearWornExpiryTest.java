// 【模块职责】L147 专项回归测试：校验 Phase3Gear.worn 过滤过期时装/宠物/14号槽位足迹，同时保留 Phase3Gear.change 卸下与替换过期槽位能力。
// 【上游入口与下游输出】独立临时 SQLite 库，验证 Phase3Gear、RoleWardrobeView、WardrobeStatusBonuses、CharacterAppearanceService 与 WearPreferences 口径一致。
// 【线程模型与不变量】Phase3Gear.worn 保持纯只读不写库；已过期 1 秒与畸形时间项 fail-closed 剔除，<=0 与未过期项保留，过期槽位可正常卸下或覆盖。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后运行 org.jfzr.hardening.L147Phase3GearWornExpiryTest，确认全部断言 PASS。

package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.CharacterAppearanceService;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.feature.WardrobeStatusBonuses;
import org.jfzr.feature.WearPreferences;
import org.jfzr.protocol.EquipmentActionCodec;
import org.jfzr.protocol.EquipmentBuilder;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;

public final class L147Phase3GearWornExpiryTest {
  private static final DateTimeFormatter SQL_UTC =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);
  private static int checks;

  private L147Phase3GearWornExpiryTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l147-p3gear-worn-expiry-");
    try {
      testWornFilteringAndRoleWardrobeView(work.resolve("worn-filter.db"));
      testExpiredSlotUnequipAndReplace(work.resolve("change-expired.db"));
      testLegacySchemaWithoutExpireTime(work.resolve("legacy-no-expire.db"));
      System.out.println("PASS L147Phase3GearWornExpiryTest checks=" + checks);
    } finally {
      deleteTree(work);
    }
  }

  private static void testWornFilteringAndRoleWardrobeView(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedFullSchema(db);
      Instant now = Instant.now();
      String expiredIso1s = SQL_UTC.format(now.minusSeconds(2));
      String expiredSec1s = String.valueOf(now.getEpochSecond() - 2);
      String expiredMs1s = String.valueOf(now.toEpochMilli() - 2000L);
      String futureIso = SQL_UTC.format(now.plusSeconds(3600));
      String futureSec = String.valueOf(now.getEpochSecond() + 3600);
      String futureMs = String.valueOf(now.toEpochMilli() + 3_600_000L);

      sql(
          db,
          "INSERT INTO game_character(id,name,class_id,level,delete_at) VALUES(1,'WardrobeHero',1,50,NULL)",
          "INSERT INTO ItemInfo VALUES"
              + "(1,'AvExpiredIso','RARE','','HEAD','AVATAR_TAB','AVATAR','(1,99)','','SET_A','Attack','50'),"
              + "(2,'FootprintExpiredSec','RARE','','FOOTPRINT','AVATAR_TAB','AVATAR','(1,99)','','','Attack','20'),"
              + "(3,'PetExpiredMs','RARE','PET_EXP','PET','PET_TAB','PET','(1,99)','','','Crit','30'),"
              + "(4,'LookExpiredFootprint','RARE','','FOOTPRINT','AVATAR_TAB','AVATAR','(1,99)','','','',''),"
              + "(5,'AvMalformed','RARE','','UPPER','AVATAR_TAB','AVATAR','(1,99)','','SET_A','Attack','80'),"
              + "(6,'AvPermZero','RARE','','LOWER','AVATAR_TAB','AVATAR','(1,99)','','SET_A','Attack','10'),"
              + "(7,'AvPermNeg','RARE','','HAND','AVATAR_TAB','AVATAR','(1,99)','','SET_A','Attack','15'),"
              + "(8,'AvFutureSec','RARE','','BACK','AVATAR_TAB','AVATAR','(1,99)','','','Attack','25'),"
              + "(9,'LookFutureMs','RARE','','HEAD','AVATAR_TAB','AVATAR','(1,99)','','','',''),"
              + "(10,'LookPermNull','RARE','','UPPER','AVATAR_TAB','AVATAR','(1,99)','','','',''),"
              + "(11,'LookFutureIso','RARE','','LOWER','AVATAR_TAB','AVATAR','(1,99)','','','','')",
          "INSERT INTO character_inventory VALUES"
              + "(101,1,0,-1,1001,0,1,'AvExpiredIso',4,1,1,'RARE',100.0,0,NULL,'" + expiredIso1s + "'),"
              + "(102,1,0,-1,1002,0,2,'FootprintExpiredSec',4,1,1,'RARE',100.0,0,NULL,'" + expiredSec1s + "'),"
              + "(103,1,0,-1,1003,0,3,'PetExpiredMs',5,1,1,'RARE',100.0,0,NULL,'" + expiredMs1s + "'),"
              + "(104,1,0,-1,1004,0,4,'LookExpiredFootprint',4,1,1,'RARE',100.0,0,NULL,'" + expiredIso1s + "'),"
              + "(105,1,0,-1,1005,0,5,'AvMalformed',4,1,1,'RARE',100.0,0,NULL,'not-a-date'),"
              + "(106,1,0,-1,1006,0,6,'AvPermZero',4,1,1,'RARE',100.0,0,NULL,'0'),"
              + "(107,1,0,-1,1007,0,7,'AvPermNeg',4,1,1,'RARE',100.0,0,NULL,'-1'),"
              + "(108,1,0,-1,1008,0,8,'AvFutureSec',4,1,1,'RARE',100.0,0,NULL,'" + futureSec + "'),"
              + "(109,1,0,-1,1009,0,9,'LookFutureMs',4,1,1,'RARE',100.0,0,NULL,'" + futureMs + "'),"
              + "(110,1,0,-1,1010,0,10,'LookPermNull',4,1,1,'RARE',100.0,0,NULL,NULL),"
              + "(111,1,0,-1,1011,0,11,'LookFutureIso',4,1,1,'RARE',100.0,0,NULL,'" + futureIso + "')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,1,101,1),(1,1,14,102,1),(1,3,0,103,1),(1,2,14,104,1),(1,1,4,105,1),"
              + "(1,1,7,106,1),(1,1,3,107,1),(1,1,5,108,1),(1,2,1,109,1),(1,2,4,110,1),(1,2,7,111,1)");

      List<Phase3Gear.Worn> worn = Phase3Gear.worn(db, 1L);
      Set<String> expectedActive =
          Set.of("AvPermZero", "AvPermNeg", "AvFutureSec", "LookFutureMs", "LookPermNull", "LookFutureIso");
      Set<String> actualIds = worn.stream().map(Phase3Gear.Worn::id).collect(Collectors.toSet());
      require(actualIds.equals(expectedActive), "Phase3Gear.worn 仅保留永久(NULL/0/-1)与未过期(ISO/秒/毫秒)记录，got=" + actualIds);

      // 只读不变量：p3_worn 与 character_inventory.equipped 不被改写
      require(queryInt(db, "SELECT COUNT(*) FROM p3_worn WHERE character_id=1") == 11,
          "Phase3Gear.worn 不得删除 p3_worn 行");
      require(queryInt(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id=1 AND equipped=1") == 11,
          "Phase3Gear.worn 不得修改 character_inventory.equipped");

      // 下游 RoleWardrobeView (56648 装备位置包) 不包含任何过期序列号
      byte[] baseLoc = EquipmentBuilder.buildLocations("acc1", "WardrobeHero", List.of());
      byte[] patchedLoc = invokeRoleWardrobeLocations("WardrobeHero", 1L, worn, baseLoc);
      Set<Long> emittedSerials = parseLocationSerials(patchedLoc);
      Set<Long> expectedSerials = Set.of(1006L, 1007L, 1008L, 1009L, 1010L, 1011L);
      require(emittedSerials.equals(expectedSerials),
          "RoleWardrobeView 56648 仅下发有效穿戴序列号，got=" + emittedSerials);

      // 四处口径一致：CharacterAppearanceService、WardrobeStatusBonuses、WearPreferences
      var appearance = new CharacterAppearanceService().snapshot(db, 1L);
      Set<String> appearanceIds =
          appearance.displayedParts().stream()
              .map(CharacterAppearanceService.DisplayedPart::itemId)
              .collect(Collectors.toSet());
      require(appearanceIds.equals(expectedActive),
          "CharacterAppearanceService 与 Phase3Gear.worn 过滤结果完全一致");

      var breakdown = WardrobeStatusBonuses.breakdown(db, 1L);
      require(Double.compare(breakdown.itemBonuses().get("Attack"), 50.0) == 0,
          "WardrobeStatusBonuses 仅汇总有效 tab=1 属性 10+15+25=50");
      require(!breakdown.itemBonuses().containsKey("Crit"),
          "已过期毫秒级宠物 Crit 不计入属性");

      var prefTabs = WearPreferences.avatar(db, 1L);
      require(prefTabs.size() == 2, "WearPreferences.avatar 仅保留 tab=1 与 tab=2 有效穿戴槽");
    }
  }

  private static void testExpiredSlotUnequipAndReplace(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedFullSchema(db);
      Instant now = Instant.now();
      String expiredIso = SQL_UTC.format(now.minusSeconds(5));
      String expiredSec = String.valueOf(now.getEpochSecond() - 5);
      String expiredMs = String.valueOf(now.toEpochMilli() - 5000L);
      String futureSec = String.valueOf(now.getEpochSecond() + 3600);

      sql(
          db,
          "INSERT INTO game_character(id,name,class_id,level,delete_at) VALUES(1,'SwapHero',1,50,NULL)",
          "INSERT INTO ItemInfo VALUES"
              + "(1,'ExpiredHead','RARE','','HEAD','AVATAR_TAB','AVATAR','(1,99)','','','',''),"
              + "(2,'ExpiredFootprint','RARE','','FOOTPRINT','AVATAR_TAB','AVATAR','(1,99)','','','',''),"
              + "(3,'ExpiredPet','RARE','PET_01','PET','PET_TAB','PET','(1,99)','','','',''),"
              + "(4,'FreshHead','RARE','','HEAD','AVATAR_TAB','AVATAR','(1,99)','','','',''),"
              + "(5,'BagExpiredHead','RARE','','HEAD','AVATAR_TAB','AVATAR','(1,99)','','','',''),"
              + "(6,'BagZeroPermHead','RARE','','HEAD','AVATAR_TAB','AVATAR','(1,99)','','','','')",
          "INSERT INTO character_inventory VALUES"
              + "(201,1,0,-1,2001,0,1,'ExpiredHead',4,1,1,'RARE',100.0,0,NULL,'" + expiredIso + "'),"
              + "(202,1,0,-1,2002,0,2,'ExpiredFootprint',4,1,1,'RARE',100.0,0,NULL,'" + expiredSec + "'),"
              + "(203,1,0,-1,2003,0,3,'ExpiredPet',5,1,1,'RARE',100.0,0,NULL,'" + expiredMs + "'),"
              + "(204,1,1,0,2004,0,4,'FreshHead',4,0,1,'RARE',100.0,0,NULL,'" + futureSec + "'),"
              + "(205,1,2,1,2005,0,5,'BagExpiredHead',4,0,1,'RARE',100.0,0,NULL,'" + expiredMs + "'),"
              + "(206,1,3,2,2006,0,6,'BagZeroPermHead',4,0,1,'RARE',100.0,0,NULL,'0')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,1,201,1),(1,1,14,202,1),(1,3,0,203,1)");

      require(Phase3Gear.worn(db, 1L).isEmpty(), "穿戴中的 3 件已过期道具在 worn() 中全部被过滤");

      // 1. 卸下已过期 14 号槽位足迹到空背包格 slot=5
      var unequipFoot =
          Phase3Gear.change(db, 1L, new EquipmentActionCodec.Request("AVATAR", 14, "AVATAR_TAB", 5), false);
      require(unequipFoot.oldItem() != null && unequipFoot.oldItem().id() == 202L,
          "已过期 14 号足迹槽位可正常卸下回背包格 5");
      require(queryInt(db, "SELECT COUNT(*) FROM p3_worn WHERE character_id=1 AND tab=1 AND slot=14") == 0,
          "卸下足迹后 p3_worn 对应行已清除");

      // 2. 卸下已过期宠物到 PET_TAB 空背包格 slot=0
      var unequipPet =
          Phase3Gear.change(db, 1L, new EquipmentActionCodec.Request("PET", 0, "PET_TAB", 0), false);
      require(unequipPet.oldItem() != null && unequipPet.oldItem().id() == 203L,
          "已过期宠物槽位可正常卸下回宠物背包格 0");
      require(queryInt(db, "SELECT COUNT(*) FROM p3_worn WHERE character_id=1 AND tab=3 AND slot=0") == 0,
          "卸下宠物后 p3_worn 对应行已清除");

      // 3. 禁止穿戴背包中已过期（毫秒时间戳）的时装
      expectIllegalArgument(
          () -> Phase3Gear.change(db, 1L, new EquipmentActionCodec.Request("AVATAR", 1, "AVATAR_TAB", 1), true),
          "穿戴背包中已过期毫秒时间戳时装必须被拒绝");

      // 4. 穿戴新有效时装覆盖已过期头饰槽位（slot=1 <-> bagSlot=0）
      var replaceHead =
          Phase3Gear.change(db, 1L, new EquipmentActionCodec.Request("AVATAR", 1, "AVATAR_TAB", 0), true);
      require(replaceHead.oldItem() != null && replaceHead.oldItem().id() == 201L,
          "覆盖已过期头饰槽位时，旧过期头饰被换回背包格 0");
      List<Phase3Gear.Worn> afterReplace = Phase3Gear.worn(db, 1L);
      require(afterReplace.size() == 1 && "FreshHead".equals(afterReplace.get(0).id()),
          "覆盖后 Phase3Gear.worn 返回新穿戴的有效头饰 FreshHead");

      // 5. 穿戴 expire_time='0' 的永久时装覆盖头饰槽位（slot=1 <-> bagSlot=2）
      var replaceZero =
          Phase3Gear.change(db, 1L, new EquipmentActionCodec.Request("AVATAR", 1, "AVATAR_TAB", 2), true);
      require(replaceZero.oldItem() != null && replaceZero.oldItem().id() == 204L,
          "expire_time='0' 永久时装允许正常穿戴并替换原槽位");
      List<Phase3Gear.Worn> afterZero = Phase3Gear.worn(db, 1L);
      require(afterZero.size() == 1 && "BagZeroPermHead".equals(afterZero.get(0).id()),
          "expire_time='0' 穿戴后在 Phase3Gear.worn 正常展示");
    }
  }

  private static void testLegacySchemaWithoutExpireTime(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      sql(
          db,
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipInfo_PetInfoId TEXT,"
              + "EquipInfo_EquipmentSetInfoId TEXT,EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT)",
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,"
              + "item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,item_row_id INTEGER,"
              + "item_id TEXT,equipped INTEGER,grade TEXT DEFAULT 'RARE',durability REAL DEFAULT 100.0,"
              + "enhance_level INTEGER DEFAULT 0)",
          "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,visible INTEGER)",
          "CREATE TABLE p4_avatar_visibility(character_id INTEGER,tab INTEGER,slot INTEGER,visible INTEGER)",
          "INSERT INTO ItemInfo VALUES(1,'LegacyHat','','','','')",
          "INSERT INTO character_inventory VALUES(301,1,3001,0,1,'LegacyHat',1,'RARE',100.0,0)",
          "INSERT INTO p3_worn VALUES(1,1,1,301,1)");

      List<Phase3Gear.Worn> worn = Phase3Gear.worn(db, 1L);
      require(worn.size() == 1 && "LegacyHat".equals(worn.get(0).id()),
          "缺 expire_time 列的旧库保持兼容返回有效穿戴");
    }
  }

  private static byte[] invokeRoleWardrobeLocations(
      String characterName, long cid, List<Phase3Gear.Worn> items, byte[] original)
      throws Exception {
    Class<?> wardrobeClass = Class.forName("org.jfzr.protocol.RoleListBuilder$Wardrobe");
    Constructor<?> ctor = wardrobeClass.getDeclaredConstructor(long.class, List.class);
    ctor.setAccessible(true);
    Object wardrobe = ctor.newInstance(cid, items);

    Class<?> viewClass = Class.forName("org.jfzr.protocol.RoleWardrobeView");
    Method method =
        viewClass.getDeclaredMethod(
            "withWardrobe",
            org.jfzr.game.GameContext.class,
            Map.class,
            int.class,
            byte[].class);
    method.setAccessible(true);
    return (byte[]) method.invoke(null, null, Map.of(characterName, wardrobe), 56648, original);
  }

  private static Set<Long> parseLocationSerials(byte[] payload) {
    var reader = new PacketReader(payload);
    QuestCodec.readString(reader);
    QuestCodec.readString(reader);
    reader.u16();
    reader.u16();
    int count = Math.toIntExact(reader.u32());
    var serials = new HashSet<Long>();
    for (int i = 0; i < count; i++) {
      reader.u16();
      reader.u16();
      reader.u32();
      reader.u16();
      reader.u16();
      reader.u32();
      reader.u32();
      serials.add(reader.u64());
    }
    return serials;
  }

  private static void seedFullSchema(Database db) throws Exception {
    sql(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,name TEXT,class_id INTEGER DEFAULT 1,level INTEGER DEFAULT 1,delete_at TEXT)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,ClassType TEXT,EquipCategories TEXT)",
        "CREATE TABLE inventory_tab_map(code TEXT,scope TEXT,tab_value INTEGER)",
        "CREATE TABLE character_inventory_capacity(character_id INTEGER,tab INTEGER,capacity INTEGER,PRIMARY KEY(character_id,tab))",
        "CREATE TABLE EquipmentSetInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipParts TEXT,src_file TEXT)",
        "CREATE TABLE EquipEffectInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,MinEquipedCount INTEGER)",
        "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,Id TEXT,IncreaseType TEXT,Value REAL)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Grade TEXT,"
            + "EquipInfo_PetInfoId TEXT,EquipInfo_EquipPart TEXT,InventoryTab TEXT,"
            + "EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,StatusCondition_key TEXT,"
            + "EquipInfo_EquipmentSetInfoId TEXT,EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,slot_key INTEGER,"
            + "slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,item_row_id INTEGER,"
            + "item_id TEXT,tab INTEGER,equipped INTEGER,stack_count INTEGER DEFAULT 1,grade TEXT DEFAULT 'RARE',"
            + "durability REAL DEFAULT 100.0,enhance_level INTEGER DEFAULT 0,option_choice TEXT,expire_time TEXT)",
        "CREATE TABLE p3_worn(character_id INTEGER NOT NULL,tab INTEGER NOT NULL,slot INTEGER NOT NULL,"
            + "instance INTEGER NOT NULL UNIQUE,visible INTEGER NOT NULL DEFAULT 1,PRIMARY KEY(character_id,tab,slot))",
        "CREATE TABLE p3_dye(instance INTEGER NOT NULL,channel INTEGER NOT NULL,color INTEGER NOT NULL,"
            + "PRIMARY KEY(instance,channel))",
        "CREATE TABLE p4_avatar_visibility(character_id INTEGER NOT NULL,tab INTEGER NOT NULL,"
            + "slot INTEGER NOT NULL,visible INTEGER NOT NULL,PRIMARY KEY(character_id,tab,slot))",
        "CREATE TABLE p4_hidden_equipment(character_id INTEGER NOT NULL,selector INTEGER NOT NULL,"
            + "hidden INTEGER NOT NULL,PRIMARY KEY(character_id,selector))",
        "INSERT INTO ClassInfo VALUES(1,'1','AVATAR|PET')",
        "INSERT INTO inventory_tab_map VALUES('AVATAR_TAB','AVATAR',4),('PET_TAB','PET',5)",
        "INSERT INTO character_inventory_capacity VALUES(1,4,24),(1,5,24)");
  }

  private static int queryInt(Database db, String query) throws Exception {
    try (var conn = db.open();
        var stmt = conn.createStatement();
        var rs = stmt.executeQuery(query)) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static void sql(Database db, String... statements) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.executeUpdate(sql);
      }
    }
  }

  private static void expectIllegalArgument(Runnable action, String message) {
    checks++;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("FAILED (expected IllegalArgumentException): " + message);
  }

  private static void require(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // 临时测试目录尽力清理
        }
      });
    }
  }
}
