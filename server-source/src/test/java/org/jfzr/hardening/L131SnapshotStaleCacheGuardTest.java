// 【模块职责】对抗验证 EquipmentDao.snapshot 在角色等级、职业与任务装备槽解锁态变更后立即失效并重建快照。
// 【上游入口与下游输出】独立运行于临时 SQLite 库，初始化真实 GearRevisionSchema.revisions 且不调用 L063 触发器守卫。
// 【线程模型与不变量】单线程隔离临时目录，验证缓存命中、状态指纹失效、缺表回退与角色隔离，finally 清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 javac + java -ea 运行本类，全部场景 PASS 方可交付。

package org.jfzr.hardening;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Stream;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.feature.SoloGuildProgress;

public final class L131SnapshotStaleCacheGuardTest {
  private L131SnapshotStaleCacheGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l131-snapshot-fingerprint-");
    Path resourceRoot = tempDir.resolve("Resource");
    Files.createDirectories(resourceRoot.resolve("Common/Database"));
    try {
      verifyLevelAndClassFingerprintInvalidation(tempDir, resourceRoot);
      verifyQuestEquipUnlockAndRevokeInvalidation(tempDir, resourceRoot);
      verifyMissingUnlockTableFallback(tempDir, resourceRoot);
      System.out.println("PASS L131SnapshotStaleCacheGuardTest");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyLevelAndClassFingerprintInvalidation(Path tempDir, Path resourceRoot)
      throws Exception {
    try (Database db = openSoloDb(tempDir.resolve("level-class.db"))) {
      seedBaseSchema(db, true);
      installProductionGearRevisionSchema(db);
      attachDummyCatalog(db);
      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(10,1,4,-1,0,1010,0,'HIGH_LVL_SWORD',109,'RARE',100.0,1,1,0,NULL),"
              + "(11,1,4,-1,0,1011,0,'MAGE_STAFF',110,'RARE',100.0,1,1,0,NULL),"
              + "(12,2,4,-1,0,1012,0,'WARRIOR_BASE_SWORD',108,'RARE',100.0,1,1,0,NULL)",
          "INSERT INTO character_equipment VALUES"
              + "(1,'MAIN_WEAPON',109,10,'test'),"
              + "(1,'SUB_WEAPON',110,11,'test'),"
              + "(2,'MAIN_WEAPON',108,12,'test')");

      EquipmentDao dao = new EquipmentDao(db, resourceRoot.toString());
      long revBefore = Phase3Gear.revision(db, 1L).sequence();

      // 角色1初始 Lv30 战士：HIGH_LVL_SWORD(50,70) 与 MAGE_STAFF(STAFF) 均不生效
      EquipmentSnapshot initial = dao.snapshot(1L);
      check(initial.items().isEmpty(), "Lv30 战士不应命中 Lv50-70 武器或法师法杖");
      EquipmentSnapshot cachedHit = dao.snapshot(1L);
      check(cachedHit == initial, "状态未变更时应命中缓存并返回同一快照实例");

      // 角色2 缓存基线
      EquipmentSnapshot char2Before = dao.snapshot(2L);
      check(char2Before.items().size() == 1, "角色2 基线应有 1 件生效武器");

      // 升级到 Lv60（未触动 p3_status_revision），应立即失效并使 HIGH_LVL_SWORD 生效
      exec(db, "UPDATE game_character SET level=60 WHERE id=1");
      check(Phase3Gear.revision(db, 1L).sequence() == revBefore, "验证生产触发器未递增修订号");
      EquipmentSnapshot afterLevelUp = dao.snapshot(1L);
      check(afterLevelUp.items().size() == 1, "升级至 Lv60 后应立即生效 1 件武器");
      check("HIGH_LVL_SWORD".equals(afterLevelUp.items().get(0).definitionId()), "生效武器应为 HIGH_LVL_SWORD");
      check(!afterLevelUp.revision().equals(initial.revision()), "升级后快照 digest 必须变化");

      // 继续升级超过上限 Lv75，(50,70) 应立即失效
      exec(db, "UPDATE game_character SET level=75 WHERE id=1");
      EquipmentSnapshot afterOverLevel = dao.snapshot(1L);
      check(afterOverLevel.items().isEmpty(), "超过等级上限 Lv75 后应立即失效");
      check(!afterOverLevel.revision().equals(afterLevelUp.revision()), "超上限后 digest 必须变化");

      // 转职为 class_id=2（允许 STAFF），MAGE_STAFF 应立即生效（Lv60 落在 (1,70)）
      exec(db, "UPDATE game_character SET level=60, class_id=2 WHERE id=1");
      EquipmentSnapshot afterClassChange = dao.snapshot(1L);
      check(afterClassChange.items().size() == 1, "转职为法师后应立即生效 1 件武器");
      check("MAGE_STAFF".equals(afterClassChange.items().get(0).definitionId()), "转职后生效武器应为 MAGE_STAFF");
      check(!afterClassChange.revision().equals(afterLevelUp.revision()), "转职后 digest 必须变化");

      // 角色2 不受角色1 状态变更影响
      check(dao.snapshot(2L) == char2Before, "角色1 变更不应影响角色2 缓存命中");
    }
    System.out.println("PASS: 角色升级、超上限与转职即时失效缓存并刷新 digest");
  }

  private static void verifyQuestEquipUnlockAndRevokeInvalidation(Path tempDir, Path resourceRoot)
      throws Exception {
    try (Database db = openSoloDb(tempDir.resolve("unlock-revoke.db"))) {
      seedBaseSchema(db, true);
      installProductionGearRevisionSchema(db);
      attachDummyCatalog(db);
      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(20,1,4,-1,0,2020,0,'LOCKED_EAR',106,'RARE',100.0,1,1,0,NULL),"
              + "(21,1,4,-1,0,2021,0,'LOCKED_FINGER',107,'RARE',100.0,1,1,0,NULL)",
          "INSERT INTO character_equipment VALUES"
              + "(1,'EAR',106,20,'test'),"
              + "(1,'FINGER',107,21,'test')");

      EquipmentDao dao = new EquipmentDao(db, resourceRoot.toString());
      long revBefore = Phase3Gear.revision(db, 1L).sequence();

      EquipmentSnapshot locked = dao.snapshot(1L);
      check(locked.items().isEmpty(), "未解锁 EAR/FINGER 时快照应为空");

      // 解锁 EAR，修订号不变但指纹变化
      exec(
          db,
          "INSERT INTO character_quest_equip_unlock(character_id,equip_part,source_quest)"
              + " VALUES(1,'EAR','Q_EAR')");
      check(Phase3Gear.revision(db, 1L).sequence() == revBefore, "验证生产触发器未递增修订号");
      EquipmentSnapshot earUnlocked = dao.snapshot(1L);
      check(earUnlocked.items().size() == 1 && "EAR".equals(earUnlocked.items().get(0).slot()),
          "解锁 EAR 后应立即返回 EAR 装备");
      check(!earUnlocked.revision().equals(locked.revision()), "解锁 EAR 后 digest 必须变化");

      // 再解锁 FINGER
      exec(
          db,
          "INSERT INTO character_quest_equip_unlock(character_id,equip_part,source_quest)"
              + " VALUES(1,'FINGER','Q_FINGER')");
      EquipmentSnapshot bothUnlocked = dao.snapshot(1L);
      check(bothUnlocked.items().size() == 2, "同时解锁 EAR 与 FINGER 后应返回 2 件装备");
      check(!bothUnlocked.revision().equals(earUnlocked.revision()), "新增 FINGER 解锁后 digest 必须变化");

      // 撤销 EAR 解锁
      exec(db, "DELETE FROM character_quest_equip_unlock WHERE character_id=1 AND equip_part='EAR'");
      EquipmentSnapshot onlyFinger = dao.snapshot(1L);
      check(onlyFinger.items().size() == 1 && "FINGER".equals(onlyFinger.items().get(0).slot()),
          "撤销 EAR 后应仅保留 FINGER 装备");
      check(!onlyFinger.revision().equals(bothUnlocked.revision()), "撤销 EAR 后 digest 必须变化");

      // 撤销 FINGER 解锁，恢复空集合
      exec(db, "DELETE FROM character_quest_equip_unlock WHERE character_id=1 AND equip_part='FINGER'");
      EquipmentSnapshot revokedAll = dao.snapshot(1L);
      check(revokedAll.items().isEmpty(), "全部撤销后快照应回到空集合");
      check(revokedAll.revision().equals(locked.revision()), "恢复空集合后 digest 应与初始空快照一致");
    }
    System.out.println("PASS: character_quest_equip_unlock 增删即时失效缓存并刷新 digest");
  }

  private static void verifyMissingUnlockTableFallback(Path tempDir, Path resourceRoot)
      throws Exception {
    try (Database db = openSoloDb(tempDir.resolve("missing-unlock-table.db"))) {
      seedBaseSchema(db, false);
      installProductionGearRevisionSchema(db);
      attachDummyCatalog(db);
      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(30,1,4,-1,0,3030,0,'HIGH_LVL_SWORD',109,'RARE',100.0,1,1,0,NULL)",
          "INSERT INTO character_equipment VALUES(1,'MAIN_WEAPON',109,30,'test')");

      EquipmentDao dao = new EquipmentDao(db, resourceRoot.toString());
      EquipmentSnapshot before = dao.snapshot(1L);
      check(before.items().isEmpty(), "缺少解锁表时不应抛异常，Lv30 应返回空集合");
      check(dao.snapshot(1L) == before, "缺少解锁表且状态未变时应正常命中缓存");

      exec(db, "UPDATE game_character SET level=60 WHERE id=1");
      EquipmentSnapshot after = dao.snapshot(1L);
      check(after.items().size() == 1, "缺少解锁表时升级仍应立即失效并重建快照");
      check(!after.revision().equals(before.revision()), "缺少解锁表时升级后 digest 必须变化");
    }
    System.out.println("PASS: 缺少 character_quest_equip_unlock 表安全回退为空签名且不抛 SQLException");
  }

  private static void installProductionGearRevisionSchema(Database db) throws Exception {
    Class<?> schemaClass = Class.forName("org.jfzr.feature.GearRevisionSchema");
    Method schemaMethod = schemaClass.getDeclaredMethod("schema", Connection.class);
    Method revisionsMethod = schemaClass.getDeclaredMethod("revisions", Connection.class);
    schemaMethod.setAccessible(true);
    revisionsMethod.setAccessible(true);
    try (Connection conn = db.open()) {
      schemaMethod.invoke(null, conn);
      revisionsMethod.invoke(null, conn);
    }
  }

  private static void seedBaseSchema(Database db, boolean createUnlockTable) throws Exception {
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,class_id INTEGER,"
            + "level INTEGER,delete_at TEXT)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,EquipCategories TEXT)",
        "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,vip_point INTEGER,"
            + "membership_expire TEXT)",
        "CREATE TABLE character_skill(character_id INTEGER,skill_id INTEGER)",
        "CREATE TABLE character_quest_permanent_stat(character_id INTEGER,stat_key TEXT,value REAL)",
        "CREATE TABLE game_guild(id INTEGER PRIMARY KEY,level INTEGER)",
        "CREATE TABLE guild_member(guild_id INTEGER,character_id INTEGER)",
        "CREATE TABLE equipment_slot_map(slot TEXT PRIMARY KEY,equip_tab TEXT,tab_index INTEGER,"
            + "slot_index INTEGER,inventory_tab TEXT,enabled INTEGER,required_unlock TEXT)",
        "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL)",
        "CREATE TABLE item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL)",
        "CREATE TABLE weapon_display_config(equip_id INTEGER PRIMARY KEY,panel_attack_power REAL)",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,"
            + "value REAL,source TEXT)",
        "CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT,item_level INTEGER,"
            + "grade TEXT,attack_power REAL,src_file TEXT)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,"
            + "EquipInfo_MaxDurability REAL,EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,"
            + "EquipInfo_PetInfoId TEXT DEFAULT '',EquipInfo_EquipmentSetInfoId TEXT DEFAULT '')",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,tab INTEGER,"
            + "slot_index INTEGER,slot_key INTEGER,item_serial INTEGER,item_serial_hi INTEGER,"
            + "item_id TEXT,item_row_id INTEGER,grade TEXT,durability REAL,stack_count INTEGER,"
            + "equipped INTEGER,enhance_level INTEGER,expire_time TEXT)",
        "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,"
            + "instance_id INTEGER,source TEXT,PRIMARY KEY(character_id,slot))");
    if (createUnlockTable) {
      exec(
          db,
          "CREATE TABLE character_quest_equip_unlock(character_id INTEGER NOT NULL,"
              + "equip_part TEXT NOT NULL,source_quest TEXT NOT NULL,"
              + "PRIMARY KEY(character_id,equip_part))");
    }
    exec(
        db,
        "INSERT INTO ClassInfo VALUES(1,1,'SWORD|ACC_CAT'),(2,2,'STAFF|ACC_CAT')",
        "INSERT INTO equipment_slot_map VALUES"
            + "('MAIN_WEAPON','BASIC',0,0,'EQUIPMENT_TAB',1,NULL),"
            + "('SUB_WEAPON','BASIC',0,1,'EQUIPMENT_TAB',1,NULL),"
            + "('EAR','BASIC',0,10,'EQUIPMENT_TAB',1,'EAR'),"
            + "('FINGER','BASIC',0,11,'EQUIPMENT_TAB',1,'FINGER')",
        "INSERT INTO game_character VALUES(1,100,1,30,NULL),(2,200,1,30,NULL)",
        "INSERT INTO item_detail VALUES"
            + "(106,'LOCKED_EAR',30,'RARE',NULL,NULL),"
            + "(107,'LOCKED_FINGER',30,'RARE',NULL,NULL),"
            + "(108,'WARRIOR_BASE_SWORD',10,'RARE',NULL,NULL),"
            + "(109,'HIGH_LVL_SWORD',60,'RARE',NULL,NULL),"
            + "(110,'MAGE_STAFF',30,'RARE',NULL,NULL)",
        "INSERT INTO ItemInfo(row_id,Id,src_file,EquipInfo_Status_key,EquipInfo_Status_value,"
            + "EquipInfo_BaseStatusId,EquipInfo_MaxDurability,EquipInfo_EquipCategory,"
            + "EquipInfo_LimitLevel) VALUES"
            + "(106,'LOCKED_EAR',NULL,'Strength','25.0',NULL,100.0,'ACC_CAT','(1,70)'),"
            + "(107,'LOCKED_FINGER',NULL,'Strength','30.0',NULL,100.0,'ACC_CAT','(1,70)'),"
            + "(108,'WARRIOR_BASE_SWORD',NULL,'Strength','20.0',NULL,100.0,'SWORD','(1,70)'),"
            + "(109,'HIGH_LVL_SWORD',NULL,'Strength','80.0',NULL,100.0,'SWORD','(50,70)'),"
            + "(110,'MAGE_STAFF',NULL,'Strength','60.0',NULL,100.0,'STAFF','(1,70)')");
  }

  private static Database openSoloDb(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.phase4.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  @SuppressWarnings("unchecked")
  private static void attachDummyCatalog(Database db) throws Exception {
    Field catalogsField = SoloGuildProgress.class.getDeclaredField("CATALOGS");
    catalogsField.setAccessible(true);
    Map<Database, Object> catalogs = (Map<Database, Object>) catalogsField.get(null);
    Class<?> catalogClass = Class.forName("org.jfzr.feature.AppearanceCatalog");
    var ctor = catalogClass.getDeclaredConstructors()[0];
    ctor.setAccessible(true);
    Class<?>[] types = ctor.getParameterTypes();
    Object[] args = new Object[types.length];
    for (int i = 0; i < types.length; i++) {
      args[i] = defaultCatalogArg(types[i]);
    }
    catalogs.put(db, ctor.newInstance(args));
  }

  private static Object defaultCatalogArg(Class<?> type) {
    if (type == int.class) {
      return 0;
    }
    if (type == String.class) {
      return "";
    }
    if (type == List.class) {
      return List.of();
    }
    if (type == Set.class) {
      return Set.of();
    }
    if (type == Map.class) {
      return Map.of();
    }
    return null;
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("断言失败: " + detail);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ignored) {
          // Best-effort temp cleanup.
        }
      });
    }
  }
}
