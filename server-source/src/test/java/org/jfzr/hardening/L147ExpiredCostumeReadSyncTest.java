// 【模块职责】L147 专项回归测试：校验过期/畸形日期时装与宠物从外观快照、预设、偏好同步与他人详情回退战力中统一剥离。
// 【上游入口与下游输出】独立临时 SQLite 库，验证 CharacterAppearanceService、WearPreferences 与 P12TownConvenienceService 输出。
// 【线程模型与不变量】仅使用临时库与只读验证，已过期/畸形日期项不泄漏到外观与战力，永久/未过期项与显式可见性偏好保留。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后运行 org.jfzr.hardening.L147ExpiredCostumeReadSyncTest，确保全部断言输出 PASS。

package org.jfzr.hardening;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.CharacterAppearanceService;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.feature.WearPreferences;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;

public final class L147ExpiredCostumeReadSyncTest {
  private static int checks;

  private L147ExpiredCostumeReadSyncTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l147-expired-costume-");
    try {
      testAppearanceSnapshotObserverAndPreset(work.resolve("appearance.db"));
      testWearPreferencesAvatarFiltering(
          work.resolve("prefs-full.db"),
          work.resolve("prefs-minimal.db"),
          work.resolve("prefs-no-expire.db"));
      testOtherPlayerDetailFallbackStats(work.resolve("other-detail.db"));
      System.out.println("PASS L147ExpiredCostumeReadSyncTest checks=" + checks);
    } finally {
      deleteTree(work);
    }
  }

  private static void testAppearanceSnapshotObserverAndPreset(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedAppearanceSchema(db);
      sql(db,
          "INSERT INTO game_character(id,name,level,delete_at) VALUES"
              + "(1,'HeroOne',50,NULL),(2,'HeroTwo',50,NULL)",
          "INSERT INTO ItemInfo VALUES"
              + "(1,'AvHeadNull','RARE','','HEAD','SET_2','Attack','10'),"
              + "(2,'AvUpperEmpty','RARE','','UPPER','SET_2','Attack','20'),"
              + "(3,'AvLowerExpired','RARE','','LOWER','SET_2','Attack','100'),"
              + "(4,'AvShoesCorrupt','RARE','','SHOES','SET_2','Attack','200'),"
              + "(5,'LookHeadBlank','RARE','','HEAD','','',''),"
              + "(6,'LookUpperExpired','RARE','','UPPER','','',''),"
              + "(7,'LookLowerCorrupt','RARE','','LOWER','','',''),"
              + "(8,'PetFuture','RARE','PET_01','PET','','Crit','15'),"
              + "(9,'PetExpired','RARE','PET_02','PET','','Crit','99')",
          "INSERT INTO character_inventory VALUES"
              + "(101,1,0,-1,101,0,1,'AvHeadNull',4,1,'RARE',100.0,2,NULL),"
              + "(102,1,0,-1,102,0,2,'AvUpperEmpty',4,1,'RARE',100.0,1,''),"
              + "(103,1,0,-1,103,0,3,'AvLowerExpired',4,1,'RARE',100.0,5,'2020-01-01 00:00:00'),"
              + "(104,1,0,-1,104,0,4,'AvShoesCorrupt',4,1,'RARE',100.0,5,'not-a-date'),"
              + "(105,1,0,-1,105,0,5,'LookHeadBlank',4,1,'RARE',100.0,0,'  \t\r\n '),"
              + "(106,1,0,-1,106,0,6,'LookUpperExpired',4,1,'RARE',100.0,0,'2020-01-01T00:00:00Z'),"
              + "(107,1,0,-1,107,0,7,'LookLowerCorrupt',4,1,'RARE',100.0,0,'bad-ts'),"
              + "(108,1,0,-1,108,0,8,'PetFuture',5,1,'RARE',100.0,0,'2099-12-31T23:59:59Z'),"
              + "(201,2,0,-1,201,0,4,'AvShoesCorrupt',4,1,'RARE',100.0,3,'invalid-date'),"
              + "(202,2,0,-1,202,0,9,'PetExpired',5,1,'RARE',100.0,0,'2020-01-01 00:00:00')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,1,101,1),(1,1,4,102,1),(1,1,7,103,1),(1,1,8,104,1),"
              + "(1,2,1,105,1),(1,2,4,106,1),(1,2,7,107,1),(1,3,0,108,1),"
              + "(2,1,8,201,1),(2,3,0,202,1)",
          "INSERT INTO p4_avatar_visibility(character_id,tab,slot,visible) VALUES(1,1,7,0)");

      verifyHeroOneAppearance(db);
      verifyHeroTwoExpiredOnly(db);
    }
  }

  private static void verifyHeroOneAppearance(Database db) {
    var service = new CharacterAppearanceService();
    var snap = service.snapshot(db, 1L);
    Set<String> partIds =
        snap.displayedParts().stream()
            .map(CharacterAppearanceService.DisplayedPart::itemId)
            .collect(Collectors.toSet());
    require(
        partIds.equals(Set.of("AvHeadNull", "AvUpperEmpty", "LookHeadBlank", "PetFuture")),
        "snapshot displayedParts 仅保留永久与未过期的 tab=1/2/3 项");

    var bonuses = snap.wardrobeBonuses();
    require(bonuses.skippedLookCount() == 1, "仅统计未过期的 1 件 tab=2 外观件");
    require(
        Double.compare(bonuses.itemBonuses().get("Attack"), 30.0) == 0,
        "item Attack 仅累加未过期件 10 + 20");
    require(
        Double.compare(bonuses.itemBonuses().get("Crit"), 15.0) == 0,
        "未来未过期宠物 Crit=15 保留");
    require(
        Double.compare(bonuses.setBonuses().get("Attack"), 100.0) == 0
            && bonuses.setDetails().size() == 1,
        "仅触发 2 件套加成，过期/畸形日期件不计入 3 件套");

    var vis = snap.avatarVisibility();
    require(Boolean.FALSE.equals(vis.get(1).get(7)), "显式 p4_avatar_visibility 偏好保留");
    require(Boolean.TRUE.equals(vis.get(1).get(1)) && Boolean.TRUE.equals(vis.get(1).get(4)),
        "有效 tab=1 穿戴槽保留可见性回退");
    require(!vis.get(1).containsKey(8), "畸形日期 tab=1 槽位不产生可见性回退");
    require(
        vis.get(2).equals(Map.of(1, Boolean.TRUE)),
        "tab=2 仅保留未过期外观槽位可见性，过期与畸形槽位被剔除");

    var observer = service.observerSnapshot(db, 1L, "ObsHero");
    Set<String> observerIds =
        observer.renderParts().stream()
            .map(CharacterAppearanceService.DisplayedPart::itemId)
            .collect(Collectors.toSet());
    require(observerIds.equals(partIds), "observerSnapshot 展示部件与 snapshot 完全一致");

    var preset = service.savePreset(db, 1L, 0, "CleanPreset");
    Set<String> presetIds =
        preset.capturedParts().stream()
            .map(CharacterAppearanceService.DisplayedPart::itemId)
            .collect(Collectors.toSet());
    require(presetIds.equals(partIds), "savePreset 不混入已过期或畸形日期部件");
  }

  private static void verifyHeroTwoExpiredOnly(Database db) {
    var service = new CharacterAppearanceService();
    var snap = service.snapshot(db, 2L);
    require(snap.displayedParts().isEmpty(), "仅穿戴过期宠物与畸形时装时 snapshot 展示列表为空");
    require(snap.wardrobeBonuses().totalBonuses().isEmpty(), "过期宠物与畸形时装无属性加成");
    require(snap.avatarVisibility().isEmpty(), "过期项不伪造可见性偏好");
    require(
        service.observerSnapshot(db, 2L, "HeroTwo").renderParts().isEmpty(),
        "observerSnapshot 不含过期宠物与畸形时装");
    require(
        service.savePreset(db, 2L, 0, "EmptyPreset").capturedParts().isEmpty(),
        "savePreset 不含过期宠物与畸形时装");
  }

  private static void testWearPreferencesAvatarFiltering(
      Path fullDbPath, Path minimalDbPath, Path noExpireColDbPath) throws Exception {
    try (var db = new Database(fullDbPath.toString(), SoloBalance.VANILLA)) {
      seedAppearanceSchema(db);
      sql(db,
          "INSERT INTO game_character(id,name,level,delete_at) VALUES(1,'PrefHero',30,NULL)",
          "INSERT INTO character_inventory VALUES"
              + "(301,1,0,-1,301,0,1,'ActiveAv',4,1,'RARE',100.0,0,NULL),"
              + "(302,1,0,-1,302,0,2,'ExpiredAv',4,1,'RARE',100.0,0,'2020-01-01 00:00:00'),"
              + "(303,1,0,-1,303,0,3,'UnequippedAv',4,0,'RARE',100.0,0,'2099-12-31 23:59:59'),"
              + "(304,1,0,-1,304,0,4,'ActiveLook',4,1,'RARE',100.0,0,'2099-12-31 23:59:59'),"
              + "(305,1,0,-1,305,0,5,'CorruptLook',4,1,'RARE',100.0,0,'bad-date'),"
              + "(306,1,0,-1,306,0,6,'ExpiredExplicit',4,1,'RARE',100.0,0,'2020-01-01 00:00:00')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,1,301,1),(1,1,4,302,1),(1,1,8,303,1),"
              + "(1,2,1,304,1),(1,2,4,305,1),(1,1,7,306,1)",
          "INSERT INTO p4_avatar_visibility(character_id,tab,slot,visible) VALUES"
              + "(1,1,7,0),(1,2,10,0)");

      Map<Integer, Map<Integer, Integer>> prefs = toNestedPreferenceMap(WearPreferences.avatar(db, 1L));
      require(
          prefs.equals(Map.of(1, Map.of(1, 1, 7, 0), 2, Map.of(1, 1, 10, 0))),
          "WearPreferences.avatar 剔除过期/畸形/未穿戴 p3_worn，保留有效穿戴与 p4 显式偏好");
    }

    try (var db = new Database(minimalDbPath.toString(), SoloBalance.VANILLA)) {
      sql(db,
          "CREATE TABLE p4_avatar_visibility(character_id INTEGER,tab INTEGER,slot INTEGER,visible INTEGER)",
          "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,visible INTEGER)",
          "INSERT INTO p3_worn VALUES(1,1,2,901,1)");
      Map<Integer, Map<Integer, Integer>> prefs = toNestedPreferenceMap(WearPreferences.avatar(db, 1L));
      require(
          prefs.equals(Map.of(1, Map.of(2, 1))),
          "极简库缺失 character_inventory 时 WearPreferences.avatar 兼容回退原 p3_worn 查询");
    }

    try (var db = new Database(noExpireColDbPath.toString(), SoloBalance.VANILLA)) {
      sql(db,
          "CREATE TABLE p4_avatar_visibility(character_id INTEGER,tab INTEGER,slot INTEGER,visible INTEGER)",
          "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,visible INTEGER)",
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,equipped INTEGER)",
          "INSERT INTO character_inventory VALUES(901,1,1),(902,1,0)",
          "INSERT INTO p3_worn VALUES(1,1,2,901,1),(1,1,3,902,1)");
      Map<Integer, Map<Integer, Integer>> prefs = toNestedPreferenceMap(WearPreferences.avatar(db, 1L));
      require(
          prefs.equals(Map.of(1, Map.of(2, 1))),
          "character_inventory 缺失 expire_time 列时仍过滤 equipped=1 且不报错");
    }
  }

  private static void testOtherPlayerDetailFallbackStats(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedAppearanceSchema(db);
      sql(db,
          "INSERT INTO game_character(id,name,level,delete_at) VALUES"
              + "(1,'BaselineChar',20,NULL),"
              + "(2,'ExpiredOnlyChar',20,NULL),"
              + "(3,'ActiveCostumeChar',20,NULL)",
          "INSERT INTO ItemInfo VALUES"
              + "(1,'ExpiredHighEnh','RARE','','HEAD','SET_2','Attack','500'),"
              + "(2,'ExpiredLookHigh','RARE','','UPPER','','',''),"
              + "(3,'CorruptPetHigh','RARE','PET_01','PET','','Attack','300'),"
              + "(4,'ActiveCostume','RARE','','HEAD','','Attack','100')",
          "INSERT INTO character_inventory VALUES"
              + "(401,2,0,-1,401,0,1,'ExpiredHighEnh',4,1,'RARE',100.0,12,'2020-01-01 00:00:00'),"
              + "(402,2,0,-1,402,0,2,'ExpiredLookHigh',4,1,'RARE',100.0,10,'2020-01-01T00:00:00Z'),"
              + "(403,2,0,-1,403,0,3,'CorruptPetHigh',5,1,'RARE',100.0,8,'bad-date'),"
              + "(404,3,0,-1,404,0,4,'ActiveCostume',4,1,'RARE',100.0,5,'2099-12-31 23:59:59')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(2,1,1,401,1),(2,2,4,402,1),(2,3,0,403,1),(3,1,1,404,1)");

      var stateDao = new P12WaveStateDao(db);
      var baseOut = queryOtherPlayerDetail(stateDao, "BaselineChar");
      var expiredOut = queryOtherPlayerDetail(stateDao, "ExpiredOnlyChar");
      var activeOut = queryOtherPlayerDetail(stateDao, "ActiveCostumeChar");

      require(Integer.valueOf(0).equals(baseOut.get("Result")), "BaselineChar 查询成功");
      require(Integer.valueOf(0).equals(expiredOut.get("Result")), "ExpiredOnlyChar 查询成功");
      require(Integer.valueOf(0).equals(activeOut.get("Result")), "ActiveCostumeChar 查询成功");

      long baseTier = ((Number) baseOut.get("TierAttackPower")).longValue();
      long expiredTier = ((Number) expiredOut.get("TierAttackPower")).longValue();
      long activeTier = ((Number) activeOut.get("TierAttackPower")).longValue();
      float basePower = ((Number) baseOut.get("TotalAttackPower")).floatValue();
      float expiredPower = ((Number) expiredOut.get("TotalAttackPower")).floatValue();
      float activePower = ((Number) activeOut.get("TotalAttackPower")).floatValue();

      require(
          expiredTier == baseTier && Float.compare(expiredPower, basePower) == 0,
          "仅穿戴过期/畸形时装与宠物时他人详情回退战力与裸号基准完全一致");
      require(
          activeTier > baseTier && activePower > basePower,
          "穿戴有效未过期时装时他人详情回退战力正常累加");
    }
  }

  private static Map<String, Object> queryOtherPlayerDetail(
      P12WaveStateDao stateDao, String targetName) {
    byte[] utf16 = targetName.getBytes(StandardCharsets.UTF_16LE);
    var writer = new PacketWriter();
    writer.u16(targetName.length() + 1);
    writer.bytes(utf16);
    writer.u16(0);
    var packet = new Packet(0xC7FE, writer.toByteArray());
    var overrides = new LinkedHashMap<String, Object>();
    P12TownConvenienceService.handleOtherPlayerDetail(stateDao, 99, null, packet, overrides);
    return overrides;
  }

  @SuppressWarnings("unchecked")
  private static Map<Integer, Map<Integer, Integer>> toNestedPreferenceMap(
      List<Map<String, Object>> raw) {
    var result = new HashMap<Integer, Map<Integer, Integer>>();
    for (var tabEntry : raw) {
      int tab = ((Number) tabEntry.get("Key")).intValue();
      var slots = new HashMap<Integer, Integer>();
      for (var slotEntry : (List<Map<String, Object>>) tabEntry.get("Value")) {
        slots.put(
            ((Number) slotEntry.get("Key")).intValue(),
            ((Number) slotEntry.get("Value")).intValue());
      }
      result.put(tab, Map.copyOf(slots));
    }
    return Map.copyOf(result);
  }

  private static void seedAppearanceSchema(Database db) throws Exception {
    sql(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,name TEXT,level INTEGER DEFAULT 1,delete_at TEXT)",
        "CREATE TABLE EquipmentSetInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipParts TEXT,src_file TEXT)",
        "CREATE TABLE EquipEffectInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,MinEquipedCount INTEGER)",
        "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,Id TEXT,IncreaseType TEXT,Value REAL)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Grade TEXT,"
            + "EquipInfo_PetInfoId TEXT,EquipInfo_EquipPart TEXT,EquipInfo_EquipmentSetInfoId TEXT,"
            + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,slot_key INTEGER,"
            + "slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,item_row_id INTEGER,"
            + "item_id TEXT,tab INTEGER,equipped INTEGER,grade TEXT DEFAULT 'RARE',durability REAL DEFAULT 100.0,"
            + "enhance_level INTEGER DEFAULT 0,expire_time TEXT)",
        "CREATE TABLE p3_worn(character_id INTEGER NOT NULL,tab INTEGER NOT NULL,slot INTEGER NOT NULL,"
            + "instance INTEGER NOT NULL,visible INTEGER NOT NULL DEFAULT 1,PRIMARY KEY(character_id,tab,slot))",
        "CREATE TABLE p3_dye(instance INTEGER NOT NULL,channel INTEGER NOT NULL,color INTEGER NOT NULL,"
            + "PRIMARY KEY(instance,channel))",
        "CREATE TABLE p4_avatar_visibility(character_id INTEGER NOT NULL,tab INTEGER NOT NULL,"
            + "slot INTEGER NOT NULL,visible INTEGER NOT NULL,PRIMARY KEY(character_id,tab,slot))",
        "CREATE TABLE p4_hidden_equipment(character_id INTEGER NOT NULL,selector INTEGER NOT NULL,"
            + "hidden INTEGER NOT NULL,PRIMARY KEY(character_id,selector))",
        "INSERT INTO EquipmentSetInfo VALUES(1,'SET_2','HEAD|UPPER|LOWER|SHOES','Item/EquipmentSetAvatarInfo_CN.xml')",
        "INSERT INTO EquipEffectInfo VALUES(10,'EquipmentSetInfo','1',2),(11,'EquipmentSetInfo','1',3)",
        "INSERT INTO IncreaseStatus VALUES"
            + "(100,'EquipEffectInfo','10','Attack','ADD',100.0),"
            + "(101,'EquipEffectInfo','11','Attack','ADD',250.0)");
  }

  private static void sql(Database db, String... statements) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.executeUpdate(sql);
      }
    }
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
