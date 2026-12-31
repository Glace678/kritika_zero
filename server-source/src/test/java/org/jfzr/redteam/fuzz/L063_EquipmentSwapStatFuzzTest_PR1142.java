// 【模块职责】实弹回归验证 L063 Exploit-6：槽位解锁/回收、角色升级/转职触发修订号递增及边界安全跳过。
// 【上游入口与下游输出】独立运行于临时 SQLite 库，验证 L063_SnapshotRevisionTriggerGuard、Phase3Gear 与 EquipmentDao。
// 【线程模型与不变量】单线程隔离临时目录，不读写生产存档，运行结束后在 finally 中自动清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 javac + java 直接执行，全部场景 PASS 方可交付。

package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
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
import org.jfzr.redteam.guards.L063_SnapshotRevisionTriggerGuard;

public final class L063_EquipmentSwapStatFuzzTest_PR1142 {
  private L063_EquipmentSwapStatFuzzTest_PR1142() {}

  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("断言失败: " + detail);
    }
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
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
    Object[] args = new Object[ctor.getParameterCount()];
    Class<?>[] types = ctor.getParameterTypes();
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

  private static void seedFullSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,class_id INTEGER,"
            + "level INTEGER,delete_at TEXT)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,EquipCategories TEXT)",
        "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,vip_point INTEGER,"
            + "membership_expire TEXT)",
        "CREATE TABLE p3_status_revision(character_id INTEGER PRIMARY KEY"
            + " REFERENCES game_character(id) ON DELETE CASCADE,revision INTEGER NOT NULL)",
        "CREATE TABLE equipment_slot_map(slot TEXT PRIMARY KEY,equip_tab TEXT,tab_index INTEGER,"
            + "slot_index INTEGER,inventory_tab TEXT,enabled INTEGER,required_unlock TEXT)",
        "CREATE TABLE character_quest_equip_unlock(character_id INTEGER NOT NULL,"
            + "equip_part TEXT NOT NULL,source_quest TEXT NOT NULL,"
            + "PRIMARY KEY(character_id,equip_part))",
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
            + "instance_id INTEGER,source TEXT,PRIMARY KEY(character_id,slot))",
        "INSERT INTO ClassInfo VALUES(1,1,'SWORD|BELT_CAT'),(2,2,'STAFF|BELT_CAT')",
        "INSERT INTO equipment_slot_map VALUES"
            + "('MAIN_WEAPON','BASIC',0,0,'EQUIPMENT_TAB',1,NULL),"
            + "('BELT','BASIC',0,20,'EQUIPMENT_TAB',1,'BELT')",
        "INSERT INTO game_character VALUES(1,100,1,30,NULL),(2,200,1,30,NULL)",
        "INSERT INTO p3_status_revision VALUES(1,1),(2,1)",
        "INSERT INTO item_detail VALUES"
            + "(106,'LOCKED_BELT',30,'RARE',NULL,NULL),"
            + "(109,'HIGH_LVL_SWORD',60,'RARE',NULL,NULL),"
            + "(110,'MAGE_STAFF',30,'RARE',NULL,NULL)",
        "INSERT INTO ItemInfo(row_id,Id,src_file,EquipInfo_Status_key,EquipInfo_Status_value,"
            + "EquipInfo_BaseStatusId,EquipInfo_MaxDurability,EquipInfo_EquipCategory,"
            + "EquipInfo_LimitLevel) VALUES"
            + "(106,'LOCKED_BELT',NULL,'Strength','25.0',NULL,100.0,'BELT_CAT','(1,70)'),"
            + "(109,'HIGH_LVL_SWORD',NULL,'Strength','80.0',NULL,100.0,'SWORD','(50,70)'),"
            + "(110,'MAGE_STAFF',NULL,'Strength','60.0',NULL,100.0,'STAFF','(1,70)')");
  }

  private static boolean triggerExists(Connection conn, String triggerName) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='trigger' AND name=? LIMIT 1")) {
      ps.setString(1, triggerName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void verifyExploit6BeltUnlockAndRevoke(Path tempDir, Path resourceRoot)
      throws Exception {
    Path dbPath = tempDir.resolve("l063-exploit6-belt.db");
    try (Database db = openSoloDb(dbPath)) {
      seedFullSchema(db);
      attachDummyCatalog(db);
      try (Connection conn = db.open()) {
        L063_SnapshotRevisionTriggerGuard.installMissingRevisionTriggers(conn);
        L063_SnapshotRevisionTriggerGuard.installMissingRevisionTriggers(conn);
      }
      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(20,1,4,-1,0,2020,0,'LOCKED_BELT',106,'RARE',100.0,1,1,0,NULL)",
          "INSERT INTO character_equipment VALUES(1,'BELT',106,20,'test')");

      EquipmentDao eqDao = new EquipmentDao(db, resourceRoot.toString());
      long revBefore = Phase3Gear.revision(db, 1L).sequence();
      long revChar2Before = Phase3Gear.revision(db, 2L).sequence();

      // 预热 BELT 未解锁缓存（items=0）
      check(eqDao.snapshot(1L).items().isEmpty(), "未解锁 BELT 预热缓存应返回 items=0");

      // 插入 BELT 解锁记录后，同一 EquipmentDao 实例必须立即返回 items=1
      exec(
          db,
          "INSERT INTO character_quest_equip_unlock(character_id,equip_part,source_quest)"
              + " VALUES(1,'BELT','Q_BELT_UNLOCK')");
      long revAfterUnlock = Phase3Gear.revision(db, 1L).sequence();
      check(revAfterUnlock == revBefore + 1, "插入 BELT 解锁记录应递增角色1修订号");
      check(Phase3Gear.revision(db, 2L).sequence() == revChar2Before, "角色1解锁不应影响角色2");

      EquipmentSnapshot unlockedSnap = eqDao.snapshot(1L);
      check(
          unlockedSnap.items().size() == 1 && "BELT".equals(unlockedSnap.items().get(0).slot()),
          "解锁 BELT 后同一 EquipmentDao 实例应立即返回 items=1");

      // 删除 BELT 解锁记录后，同一 EquipmentDao 实例必须立即回到 items=0
      exec(db, "DELETE FROM character_quest_equip_unlock WHERE character_id=1 AND equip_part='BELT'");
      check(Phase3Gear.revision(db, 1L).sequence() == revAfterUnlock + 1, "删除解锁记录应递增修订号");
      check(eqDao.snapshot(1L).items().isEmpty(), "撤销 BELT 解锁后应立即返回 items=0");
    }
    System.out.println("PASS: Exploit-6 BELT 槽位解锁与撤销立即刷新 EquipmentDao 缓存");
  }

  private static void verifyLevelUpAndClassChangeTriggers(Path tempDir, Path resourceRoot)
      throws Exception {
    Path dbPath = tempDir.resolve("l063-level-class.db");
    try (Database db = openSoloDb(dbPath)) {
      seedFullSchema(db);
      attachDummyCatalog(db);
      try (Connection conn = db.open()) {
        L063_SnapshotRevisionTriggerGuard.installMissingRevisionTriggers(conn);
      }
      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(30,1,4,-1,0,3030,0,'HIGH_LVL_SWORD',109,'RARE',100.0,1,1,0,NULL)",
          "INSERT INTO character_equipment VALUES(1,'MAIN_WEAPON',109,30,'test')");

      EquipmentDao eqDao = new EquipmentDao(db, resourceRoot.toString());
      check(eqDao.snapshot(1L).items().isEmpty(), "30级角色穿戴(50,70)武器应被过滤，缓存 items=0");

      long revBeforeLevel = Phase3Gear.revision(db, 1L).sequence();
      exec(db, "UPDATE game_character SET level=60 WHERE id=1");
      long revAfterLevel = Phase3Gear.revision(db, 1L).sequence();
      check(revAfterLevel == revBeforeLevel + 1, "UPDATE game_character SET level=60 应递增修订号");

      EquipmentSnapshot lv60Snap = eqDao.snapshot(1L);
      check(
          lv60Snap.items().size() == 1 && lv60Snap.items().get(0).inventoryId() == 30L,
          "升级至60级后同一 EquipmentDao 实例应立即返回高等级武器");

      // 无变化更新不应误增修订号
      exec(db, "UPDATE game_character SET level=60, class_id=1 WHERE id=1");
      check(Phase3Gear.revision(db, 1L).sequence() == revAfterLevel, "无变化更新不应误增修订号");

      // 转职至职业 2（不再允许 SWORD）应立即递增修订号并刷新快照
      exec(db, "UPDATE game_character SET class_id=2 WHERE id=1");
      check(Phase3Gear.revision(db, 1L).sequence() == revAfterLevel + 1, "转职应立即递增修订号");
      check(eqDao.snapshot(1L).items().isEmpty(), "转职后原职业专属武器应立即从缓存中过滤");
    }
    System.out.println("PASS: 角色升级与转职立即递增修订号并刷新 EquipmentDao 缓存");
  }

  private static void verifyMinimalSchemaSkips(Path tempDir) throws Exception {
    Path minDbPath = tempDir.resolve("l063-minimal-no-unlock.db");
    try (Database db = openSoloDb(minDbPath)) {
      exec(
          db,
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id INTEGER,level INTEGER)",
          "CREATE TABLE p3_status_revision(character_id INTEGER PRIMARY KEY"
              + " REFERENCES game_character(id) ON DELETE CASCADE,revision INTEGER NOT NULL)",
          "INSERT INTO game_character VALUES(1,1,10)");
      try (Connection conn = db.open()) {
        L063_SnapshotRevisionTriggerGuard.installMissingRevisionTriggers(conn);
        check(!triggerExists(conn, "p3_rev_character_quest_equip_unlock_INSERT"), "缺表跳过 INSERT");
        check(!triggerExists(conn, "p3_rev_character_quest_equip_unlock_DELETE"), "缺表跳过 DELETE");
        check(triggerExists(conn, "p3_rev_game_character_level_class"), "仍应安装等级/职业触发器");
      }
      exec(db, "UPDATE game_character SET level=60 WHERE id=1");
      try (Connection conn = db.open();
          Statement st = conn.createStatement();
          ResultSet rs = st.executeQuery("SELECT revision FROM p3_status_revision WHERE character_id=1")) {
        check(rs.next() && rs.getLong(1) == 1L, "最小化库升级后应写入 revision=1");
      }
    }

    Path emptyDbPath = tempDir.resolve("l063-no-rev-table.db");
    try (Database db = openSoloDb(emptyDbPath)) {
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id INTEGER,level INTEGER)");
      try (Connection conn = db.open()) {
        L063_SnapshotRevisionTriggerGuard.installMissingRevisionTriggers(conn);
      }
    }
    System.out.println("PASS: 最小化库缺少解锁表或修订表时安全跳过");
  }

  private static void verifyDeletedCharacterForeignKeySafety(Path tempDir) throws Exception {
    Path fkDbPath = tempDir.resolve("l063-deleted-char-fk.db");
    try (Database db = openSoloDb(fkDbPath)) {
      seedFullSchema(db);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("PRAGMA foreign_keys = ON");
        L063_SnapshotRevisionTriggerGuard.installMissingRevisionTriggers(conn);
        st.execute("DELETE FROM game_character WHERE id=2");
        st.execute(
            "INSERT INTO character_quest_equip_unlock(character_id,equip_part,source_quest)"
                + " VALUES(2,'BELT','ORPHAN_Q')");
        st.execute(
            "DELETE FROM character_quest_equip_unlock WHERE character_id=2 AND equip_part='BELT'");
      }
    }
    System.out.println("PASS: 开启外键约束时已删除角色解锁表增删无外键冲突");
  }

  private static void deleteTree(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  // 清理临时目录失败时不掩盖主测试结论
                }
              });
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l063-trigger-guard-");
    Path resourceRoot = tempDir.resolve("res");
    Files.createDirectories(resourceRoot.resolve("Common/Database"));
    try {
      verifyExploit6BeltUnlockAndRevoke(tempDir, resourceRoot);
      verifyLevelUpAndClassChangeTriggers(tempDir, resourceRoot);
      verifyMinimalSchemaSkips(tempDir);
      verifyDeletedCharacterForeignKeySafety(tempDir);
      System.out.println("ALL PASS: L063_EquipmentSwapStatFuzzTest");
    } finally {
      deleteTree(tempDir);
    }
  }
}
