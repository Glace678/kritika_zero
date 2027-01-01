/* 【模块职责】回归验证附魔服务的未鉴定装备拦截、卷轴品级/装备等级/角色等级区间校验与精简 schema 兼容。
 * 【上游入口与下游输出】独立运行于临时 SQLite 库，直接覆盖 EnchantWireQueries 与 EnchantService。
 * 【线程模型与不变量】所有拒绝分支均在事务提交前抛出异常，卷轴库存与 character_item_enchants 保持零改动。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更附魔校验或 ItemSnap 字段后运行本测试与全量 economy 回归。
 */
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.economy.EnchantService;

public final class L134EnchantGuardTest {
  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("l134-enchant-guard-");
    try {
      testIdentifyStateGuards(tmp.resolve("identify.db"));
      testScrollLimitGuards(tmp.resolve("limits-game-char.db"), "game_character");
      testScrollLimitGuards(tmp.resolve("limits-characters.db"), "characters");
      testInstanceGradePriority(tmp.resolve("instance-grade.db"));
      testMinimalSchemaCompat(tmp.resolve("minimal.db"));
      System.out.println("ALL L134 ENCHANT GUARD CHECKS PASSED!");
    } finally {
      deleteRecursive(tmp);
    }
  }

  private static void testIdentifyStateGuards(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedFullSchema(db, "game_character");
      exec(db, "INSERT INTO game_character VALUES(1, 65)");
      exec(db, "INSERT INTO ItemInfo VALUES"
          + "(1,'Sword_Unid_False','EQUIPMENT_TAB',1,'RARE','MAIN_WEAPON','60','','false','','','','AttackPower','100.0'),"
          + "(2,'Sword_Unid_Zero','EQUIPMENT_TAB',1,'RARE','MAIN_WEAPON','60','','0','','','','AttackPower','100.0'),"
          + "(3,'Sword_Default_True','EQUIPMENT_TAB',1,'RARE','MAIN_WEAPON','60','','true','','','','AttackPower','100.0'),"
          + "(4,'Avatar_Hat_Empty','AVATAR_TAB',1,'RARE','AVATAR_HEAD','1','','','','','','AttackPower','10.0'),"
          + "(5,'Avatar_Hat_True','AVATAR_TAB',1,'RARE','AVATAR_HEAD','1','','true','','','','AttackPower','10.0'),"
          + "(10,'Scroll_Equip','CONSUME_TAB',10,'RARE','','60','ENCHANT','','(0,0)','(0,0)','(0,0)','AttackPower','120.0'),"
          + "(11,'Scroll_Avatar','CONSUME_TAB',10,'RARE','','1','ENCHANT_AVATAR','','','','','AttackPower','50.0')");
      exec(db, "INSERT INTO EnchantInfo VALUES"
          + "(1,'Scroll_Equip','MAIN_WEAPON'),(2,'Scroll_Avatar','AVATAR_HEAD')");
      exec(db, "INSERT INTO IncreaseStatus VALUES"
          + "(1,'EnchantInfo','1','0','AttackPower','ADD','120.0'),"
          + "(2,'EnchantInfo','2','0','AttackPower','ADD','50.0')");
      exec(db, "INSERT INTO character_inventory VALUES"
          + "(101,1,0,0,'Sword_Unid_False',1,'RARE',1,0,0,''),"
          + "(102,1,1,1,'Sword_Unid_Zero',2,'RARE',1,0,0,NULL),"
          + "(103,1,2,2,'Sword_Unid_False',1,'RARE',1,0,0,'p3:SDB-identify'),"
          + "(104,1,3,3,'Sword_Default_True',3,'RARE',1,0,0,''),"
          + "(105,1,0,0,'Avatar_Hat_Empty',4,'RARE',1,0,2,''),"
          + "(106,1,1,1,'Avatar_Hat_True',5,'RARE',1,0,2,''),"
          + "(201,1,0,0,'Scroll_Equip',10,'RARE',5,0,1,''),"
          + "(202,1,1,1,'Scroll_Avatar',11,'RARE',5,0,1,'')");

      var svc = new EnchantService(db);
      expectReject(() -> svc.applyEnchant(1L, 101L, 201L, 0, new Random(1)),
          "unidentified EquipInfo_Identified='false' with empty option_choice must be rejected");
      expectReject(() -> svc.applyEnchant(1L, 102L, 201L, 0, new Random(2)),
          "unidentified EquipInfo_Identified='0' with NULL option_choice must be rejected");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201") == 5,
          "rejected unidentified attempts must not consume scroll");
      check(queryLong(db, "SELECT COUNT(*) FROM character_item_enchants WHERE inventory_id IN (101,102)") == 0,
          "rejected unidentified attempts must not write character_item_enchants");

      var res103 = svc.applyEnchant(1L, 103L, 201L, 0, new Random(3));
      check(res103.remainingScrolls() == 4, "identified via option_choice must succeed");
      var res104 = svc.applyEnchant(1L, 104L, 201L, 0, new Random(4));
      check(res104.remainingScrolls() == 3, "default EquipInfo_Identified='true' must succeed");
      var res105 = svc.applyEnchant(1L, 105L, 202L, 0, new Random(5));
      check(res105.remainingScrolls() == 4, "avatar enchant with empty EquipInfo_Identified must succeed");
      var res106 = svc.applyEnchant(1L, 106L, 202L, 0, new Random(6));
      check(res106.remainingScrolls() == 3, "avatar enchant with EquipInfo_Identified='true' must succeed");
    }
    System.out.println("PASS [1/4]: 未鉴定装备拦截与已鉴定/时装附魔放行");
  }

  private static void testScrollLimitGuards(Path dbPath, String charTable) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedFullSchema(db, charTable);
      exec(db, "INSERT INTO " + charTable + " VALUES(1, 55)");
      exec(db, "INSERT INTO ItemInfo VALUES"
          + "(1,'Sword_Rare_Lv60','EQUIPMENT_TAB',1,'RARE','MAIN_WEAPON','60','','true','','','','AttackPower','100.0'),"
          + "(2,'Sword_Myth_Lv60','EQUIPMENT_TAB',1,'MYTH','MAIN_WEAPON','60','','true','','','','AttackPower','200.0'),"
          + "(3,'Sword_Rare_Lv70','EQUIPMENT_TAB',1,'RARE','MAIN_WEAPON','70','','true','','','','AttackPower','150.0'),"
          + "(10,'Scroll_Limited','CONSUME_TAB',10,'RARE','','60','ENCHANT','','(1,4)','(50,65)','(50,70)','AttackPower','120.0'),"
          + "(11,'Scroll_Unlimited','CONSUME_TAB',10,'RARE','','60','ENCHANT','','(0,0)','(0,0)','(0,0)','AttackPower','80.0')");
      exec(db, "INSERT INTO EnchantInfo VALUES"
          + "(1,'Scroll_Limited','MAIN_WEAPON'),(2,'Scroll_Unlimited','MAIN_WEAPON')");
      exec(db, "INSERT INTO IncreaseStatus VALUES"
          + "(1,'EnchantInfo','1','0','AttackPower','ADD','120.0'),"
          + "(2,'EnchantInfo','2','0','AttackPower','ADD','80.0')");
      exec(db, "INSERT INTO character_inventory VALUES"
          + "(101,1,0,0,'Sword_Rare_Lv60',1,'RARE',1,0,0,''),"
          + "(102,1,1,1,'Sword_Myth_Lv60',2,'MYTH',1,0,0,''),"
          + "(103,1,2,2,'Sword_Rare_Lv70',3,'RARE',1,0,0,''),"
          + "(201,1,0,0,'Scroll_Limited',10,'RARE',5,0,1,''),"
          + "(202,1,1,1,'Scroll_Unlimited',11,'RARE',5,0,1,'')");

      var svc = new EnchantService(db);
      expectReject(() -> svc.applyEnchant(1L, 102L, 201L, 0, new Random(11)),
          "MYTH(6) grade out of (1,4) must be rejected");
      expectReject(() -> svc.applyEnchant(1L, 103L, 201L, 0, new Random(12)),
          "item level 70 out of (50,65) must be rejected");

      exec(db, "UPDATE " + charTable + " SET level=40 WHERE id=1");
      expectReject(() -> svc.applyEnchant(1L, 101L, 201L, 0, new Random(13)),
          "character level 40 out of (50,70) must be rejected (" + charTable + ")");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201") == 5,
          "all limit rejections must preserve scroll stack (" + charTable + ")");
      check(queryLong(db, "SELECT COUNT(*) FROM character_item_enchants") == 0,
          "all limit rejections must write zero enchant rows (" + charTable + ")");

      exec(db, "UPDATE " + charTable + " SET level=55 WHERE id=1");
      var okLimited = svc.applyEnchant(1L, 101L, 201L, 0, new Random(14));
      check(okLimited.remainingScrolls() == 4,
          "in-range grade/itemLevel/charLevel must succeed (" + charTable + ")");
      var okUnlimited = svc.applyEnchant(1L, 102L, 202L, 0, new Random(15));
      check(okUnlimited.remainingScrolls() == 4,
          "(0,0) unlimited scroll must succeed on MYTH (" + charTable + ")");
    }
    System.out.println("PASS [2/4]: 卷轴品级/装备等级/角色等级区间校验与回滚 (" + charTable + ")");
  }

  private static void testInstanceGradePriority(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedFullSchema(db, "game_character");
      exec(db, "INSERT INTO game_character VALUES(1, 65)");
      exec(db, "INSERT INTO ItemInfo VALUES"
          + "(1,'Sword_Random_LowTpl','EQUIPMENT_TAB',1,'LOW','MAIN_WEAPON','60','','true','','','','AttackPower','100.0'),"
          + "(2,'Sword_MythTpl','EQUIPMENT_TAB',1,'MYTH','MAIN_WEAPON','60','','true','','','','AttackPower','200.0'),"
          + "(3,'Sword_EmptyTpl','EQUIPMENT_TAB',1,'','MAIN_WEAPON','60','','true','','','','AttackPower','50.0'),"
          + "(10,'Scroll_LowTier','CONSUME_TAB',10,'RARE','','60','ENCHANT','','(1,4)','(0,0)','(0,0)','AttackPower','120.0'),"
          + "(11,'Scroll_HighTier','CONSUME_TAB',10,'LEGENDARY','','60','ENCHANT','','(5,7)','(0,0)','(0,0)','AttackPower','240.0')");
      exec(db, "INSERT INTO EnchantInfo VALUES"
          + "(1,'Scroll_LowTier','MAIN_WEAPON'),(2,'Scroll_HighTier','MAIN_WEAPON')");
      exec(db, "INSERT INTO IncreaseStatus VALUES"
          + "(1,'EnchantInfo','1','0','AttackPower','ADD','120.0'),"
          + "(2,'EnchantInfo','2','0','AttackPower','ADD','240.0')");
      exec(db, "INSERT INTO character_inventory VALUES"
          + "(101,1,0,0,'Sword_Random_LowTpl',1,'LEGENDARY',1,0,0,''),"
          + "(102,1,1,1,'Sword_MythTpl',2,NULL,1,0,0,''),"
          + "(103,1,2,2,'Sword_MythTpl',2,'',1,0,0,''),"
          + "(104,1,3,3,'Sword_MythTpl',2,'   ',1,0,0,''),"
          + "(105,1,4,4,'Sword_EmptyTpl',3,'',1,0,0,''),"
          + "(201,1,0,0,'Scroll_LowTier',10,'RARE',5,0,1,''),"
          + "(202,1,1,1,'Scroll_HighTier',11,'LEGENDARY',5,0,1,'')");

      var svc = new EnchantService(db);
      expectReject(() -> svc.applyEnchant(1L, 101L, 201L, 0, new Random(31)),
          "instance LEGENDARY with template LOW must reject (1,4) low-tier scroll");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201") == 5,
          "rejected low-tier scroll on LEGENDARY instance must not consume scroll");
      check(queryLong(db, "SELECT COUNT(*) FROM character_item_enchants WHERE inventory_id=101") == 0,
          "rejected low-tier scroll on LEGENDARY instance must not write enchant row");

      var highOk = svc.applyEnchant(1L, 101L, 202L, 0, new Random(32));
      check(highOk.remainingScrolls() == 4,
          "instance LEGENDARY with template LOW must accept (5,7) high-tier scroll");

      expectReject(() -> svc.applyEnchant(1L, 102L, 201L, 0, new Random(33)),
          "NULL v.grade must fall back to ItemInfo.Grade MYTH and reject (1,4)");
      expectReject(() -> svc.applyEnchant(1L, 103L, 201L, 0, new Random(34)),
          "empty v.grade must fall back to ItemInfo.Grade MYTH and reject (1,4)");
      expectReject(() -> svc.applyEnchant(1L, 104L, 201L, 0, new Random(35)),
          "blank v.grade must fall back to ItemInfo.Grade MYTH and reject (1,4)");
      check(svc.applyEnchant(1L, 102L, 202L, 0, new Random(36)).remainingScrolls() == 3,
          "NULL v.grade falling back to MYTH must accept (5,7)");

      expectReject(() -> svc.applyEnchant(1L, 105L, 202L, 0, new Random(37)),
          "empty v.grade and empty ItemInfo.Grade must fall back to LOW and reject (5,7)");
      check(svc.applyEnchant(1L, 105L, 201L, 0, new Random(38)).remainingScrolls() == 4,
          "empty v.grade and empty ItemInfo.Grade falling back to LOW must accept (1,4)");
    }
    System.out.println("PASS [3/4]: 实例品级优先读取与空值回退双向附魔校验");
  }

  private static void testMinimalSchemaCompat(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, "
          + "Grade TEXT, EquipInfo_EquipPart TEXT, ItemLevel TEXT, UsableInfo_UseEffect TEXT)");
      exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INT, "
          + "slot_index INT, item_id TEXT, item_row_id INT, stack_count INT, equipped INT)");
      exec(db, "CREATE TABLE EnchantInfo(row_id INTEGER PRIMARY KEY, Id TEXT, AvailableEquipPartInfos TEXT)");
      exec(db, "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
          + "_parent_row_id TEXT, _ordinal TEXT, Id TEXT, IncreaseType TEXT, Value TEXT)");
      exec(db, "INSERT INTO ItemInfo VALUES"
          + "(1,'Min_Sword','RARE','MAIN_WEAPON','40',''),"
          + "(2,'Min_Scroll','RARE','','40','ENCHANT')");
      exec(db, "INSERT INTO EnchantInfo VALUES(1,'Min_Scroll','MAIN_WEAPON')");
      exec(db, "INSERT INTO IncreaseStatus VALUES(1,'EnchantInfo','1','0','AttackPower','ADD','99.0')");
      exec(db, "INSERT INTO character_inventory VALUES"
          + "(101,1,0,'Min_Sword',1,1,0),"
          + "(201,1,1,'Min_Scroll',2,3,0)");

      var svc = new EnchantService(db);
      var res = svc.applyEnchant(1L, 101L, 201L, 0, new Random(21));
      check(res.remainingScrolls() == 2 && res.entry().statValue() == 99.0f,
          "minimal schema without identify/limit/character tables must enchant cleanly");
    }
    System.out.println("PASS [4/4]: 精简 schema 缺列/缺表安全降级零异常兼容");
  }

  private static void seedFullSchema(Database db, String charTable) throws Exception {
    exec(db, "CREATE TABLE " + charTable + "(id INTEGER PRIMARY KEY, level INT)");
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(db, "INSERT INTO inventory_tab_map VALUES"
        + "('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('AVATAR_TAB',2,'ROLE')");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
        + "MaxStackCount INT, Grade TEXT, EquipInfo_EquipPart TEXT, ItemLevel TEXT, "
        + "UsableInfo_UseEffect TEXT, EquipInfo_Identified TEXT, "
        + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, "
        + "UsableInfo_LimitLevel TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INT, "
        + "slot_key INT, slot_index INT, item_id TEXT, item_row_id INT, grade TEXT, "
        + "stack_count INT, equipped INT, tab INT, option_choice TEXT)");
    exec(db, "CREATE TABLE EnchantInfo(row_id INTEGER PRIMARY KEY, Id TEXT, AvailableEquipPartInfos TEXT)");
    exec(db, "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
        + "_parent_row_id TEXT, _ordinal TEXT, Id TEXT, IncreaseType TEXT, Value TEXT)");
    try (Connection conn = db.open()) {
      EnchantService.ensureSchema(conn);
    }
  }

  @FunctionalInterface
  private interface ThrowingRun {
    void run() throws Exception;
  }

  private static void expectReject(ThrowingRun action, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected rejection: " + message);
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void deleteRecursive(Path path) {
    try (var walk = Files.walk(path)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort cleanup of temp directory.
        }
      });
    } catch (Exception ignored) {
      // Best-effort cleanup of temp directory.
    }
  }
}
