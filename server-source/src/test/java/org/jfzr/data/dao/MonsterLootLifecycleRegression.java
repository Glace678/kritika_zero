// 【模块职责】验证地面掉落局内序列号解耦、按副本/角色事务清理及旧库迁移回填。
// 【上游入口与下游输出】独立运行于隔离临时 SQLite 数据库，调用 MonsterLootDao 与 MonsterLootMigration。
// 【线程模型与不变量】每组用例使用独立临时库；全局主键超限时局内序号仍从 1 起分配且拾取幂等。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用合成测试数据，不访问真实存档或静态库。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.MonsterLootMigration;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.NpcClassifier;

public final class MonsterLootLifecycleRegression {
  private MonsterLootLifecycleRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("monster_loot_lifecycle_");
    try {
      verifyGlobalIdOverflowDoesNotBlock(tempDir.resolve("case1_overflow.db"));
      verifyPurgeRunIsolation(tempDir.resolve("case2_purge_run.db"));
      verifyPurgeCharacterIsolation(tempDir.resolve("case3_purge_char.db"));
      verifyLegacyMigrationAndStalePurge(tempDir.resolve("case4_migration_stale.db"));
      verifyPersonalBankPossessionLimitBlocksGroundClaim(tempDir.resolve("case5_bank_limit.db"));
      System.out.println("PASS: MonsterLootLifecycleRegression all checks passed");
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteRecursively(tempDir);
    }
  }

  private static void verifyGlobalIdOverflowDoesNotBlock(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedRuntimeSchema(db);
      exec(db,
          "INSERT INTO game_character VALUES(11, 100)",
          "INSERT INTO monster_ground_loot(id,character_id,run_id,sector_id,npc_serial,ordinal,"
              + "run_serial,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level)"
              + " VALUES(536870912,99,'seed','sec0',1,0,1,'Gold',1,1,'LOW','',0,0,0,0,0)",
          "DELETE FROM monster_ground_loot WHERE id=536870912");
      check(scalar(db, "SELECT seq FROM sqlite_sequence WHERE name='monster_ground_loot'")
          == 536870912L, "sqlite_sequence seed failed");

      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(13));
      List<MonsterLootDao.Ground> drops =
          dao.death(11L, "run-overflow", "St1", "NORMAL", "sec1", 200, "Mob1", 1f, 2f, 3f);
      check(!drops.isEmpty(), "expected at least one drop");
      var first = drops.get(0);
      check(first.id() > 536870911L, "expected global id > 536870911, got " + first.id());
      check(first.runSerial() == 1, "expected runSerial == 1, got " + first.runSerial());
      check(first.serial() == MonsterLootDao.SERIAL_BASE + 1,
          "expected serial 1610612737, got " + first.serial());

      var restored = dao.ground(11L, "run-overflow", "sec1");
      check(restored.size() == drops.size() && restored.get(0).serial() == first.serial(),
          "restored ground serial mismatch");

      var claim = dao.claim(11L, "run-overflow", "sec1", first.serial());
      check(claim.result() == 0 && !claim.replay(), "first claim failed: " + claim.result());
      var replay = dao.claim(11L, "run-overflow", "sec1", first.serial());
      check(replay.result() == 0 && replay.replay(), "replay claim must be idempotent");
      check(replay.afterGold() == claim.afterGold(), "replay must not double-grant gold");
      System.out.println("  [OK] Case 1: global id > 536870911 with run_serial=1 & idempotent claim");
    }
  }

  private static void verifyPurgeRunIsolation(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedRuntimeSchema(db);
      exec(db, "INSERT INTO game_character VALUES(11, 100)");
      var item = new MonsterLootDao.Item("TestGem", 1, 0L, "HIGH", Map.of("atk", 12.5), 3);
      persistSampleRun(db, 11L, "run-old", "sec1", 101, item);
      var activeDrops = persistSampleRun(db, 11L, "run-active", "sec1", 102, item);

      var dao = new MonsterLootDao(db, new Random(7));
      int deleted = dao.purgeRun(11L, "run-old");
      check(deleted > 0, "purgeRun should delete rows");
      check(scalar(db, "SELECT count(*) FROM monster_loot_death WHERE run_id='run-old'") == 0,
          "run-old death receipt remained");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE run_id='run-old'") == 0,
          "run-old ground loot remained");
      check(scalar(db, "SELECT count(*) FROM monster_ground_status WHERE loot_id NOT IN"
          + " (SELECT id FROM monster_ground_loot)") == 0, "orphan status remained");

      check(scalar(db, "SELECT count(*) FROM monster_loot_death WHERE run_id='run-active'") == 1,
          "run-active death receipt was harmed");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE run_id='run-active'") == 1,
          "run-active ground loot was harmed");
      check(scalar(db, "SELECT count(*) FROM monster_ground_status") == 1,
          "run-active status was harmed");

      var claim = dao.claim(11L, "run-active", "sec1", activeDrops.get(0).serial());
      check(claim.result() == 0 && !claim.replay(), "run-active claim should succeed");
      System.out.println("  [OK] Case 2: purgeRun removes run-old and preserves run-active");
    }
  }

  private static void verifyPurgeCharacterIsolation(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedRuntimeSchema(db);
      exec(db, "INSERT INTO game_character VALUES(11, 100),(22, 200)");
      var item = new MonsterLootDao.Item("TestGem", 1, 0L, "HIGH", Map.of("atk", 9.0), 1);
      persistSampleRun(db, 11L, "run-1", "sec1", 101, item);
      persistSampleRun(db, 11L, "run-2", "sec1", 102, item);
      persistSampleRun(db, 22L, "run-1", "sec1", 101, item);

      var dao = new MonsterLootDao(db, new Random(7));
      dao.purgeCharacter(11L);
      check(scalar(db, "SELECT count(*) FROM monster_loot_death WHERE character_id=11") == 0,
          "char 11 death remained");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE character_id=11") == 0,
          "char 11 ground remained");
      check(scalar(db, "SELECT count(*) FROM monster_ground_status") == 1,
          "expected only char 22 status to remain");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE character_id=22") == 1,
          "char 22 ground was harmed");
      check(scalar(db, "SELECT count(*) FROM monster_loot_death WHERE character_id=22") == 1,
          "char 22 death was harmed");
      System.out.println("  [OK] Case 3: purgeCharacter clears target character and keeps others");
    }
  }

  private static void verifyLegacyMigrationAndStalePurge(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      String expired = LocalDateTime.now().minusHours(2).toString();
      String pending = LocalDateTime.now().plusHours(24).toString();
      exec(db,
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY,delete_at TEXT)",
          "INSERT INTO game_character VALUES(1,NULL),(2,'" + pending + "'),(3,'" + expired + "')",
          "CREATE TABLE monster_loot_import(source TEXT PRIMARY KEY)",
          "INSERT INTO monster_loot_import VALUES('enabled-cn-v1')",
          "CREATE TABLE monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT,source TEXT)",
          "CREATE TABLE monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT,source TEXT)",
          "CREATE TABLE monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT,source TEXT)",
          "CREATE TABLE monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
          "CREATE TABLE monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER,drop_count INTEGER)",
          "CREATE TABLE monster_loot_death(character_id INTEGER,run_id TEXT,sector_id TEXT,npc_serial INTEGER,npc_id TEXT)",
          "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,"
              + "run_id TEXT,sector_id TEXT,npc_serial INTEGER,ordinal INTEGER,item_id TEXT,"
              + "quantity INTEGER,gold INTEGER,grade TEXT,status_xml TEXT,x REAL,y REAL,z REAL,"
              + "npc_rank INTEGER,enhance_level INTEGER DEFAULT 0,state TEXT DEFAULT 'GROUND',inventory_id INTEGER)",
          "CREATE TABLE monster_ground_status(loot_id INTEGER,status_key TEXT,value REAL)",
          "INSERT INTO monster_ground_loot(character_id,run_id,sector_id,npc_serial,ordinal,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank) VALUES"
              + "(1,'r1','s1',1,0,'Gold',1,5,'LOW','',0,0,0,0),"
              + "(1,'r1','s1',1,1,'Gold',1,6,'LOW','',0,0,0,0),"
              + "(2,'r1','s1',1,0,'Gold',1,7,'LOW','',0,0,0,0),"
              + "(3,'r1','s1',1,0,'Gold',1,8,'LOW','',0,0,0,0),"
              + "(999,'r1','s1',1,0,'Gold',1,9,'LOW','',0,0,0,0)",
          "INSERT INTO monster_ground_status VALUES(4,'k',1.0),(5,'k',2.0),(8888,'orphan',3.0)",
          "INSERT INTO monster_loot_death VALUES(1,'r1','s1',1,'M'),(2,'r1','s1',1,'M'),"
              + "(3,'r1','s1',1,'M'),(999,'r1','s1',1,'M')");

      MonsterLootMigration.apply(db, dbPath.getParent().toString());
      check(scalar(db, "SELECT run_serial FROM monster_ground_loot WHERE id=1") == 1, "backfill #1");
      check(scalar(db, "SELECT run_serial FROM monster_ground_loot WHERE id=2") == 2, "backfill #2");
      check(scalar(db, "SELECT run_serial FROM monster_ground_loot WHERE id=3") == 1, "backfill #3");

      var dao = new MonsterLootDao(db, new Random(7));
      dao.purgeStaleCharacters();
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE character_id IN (1,2)") == 3,
          "active & pending-delete characters must survive");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE character_id IN (3,999)") == 0,
          "expired & orphaned characters must be purged");
      check(scalar(db, "SELECT count(*) FROM monster_loot_death WHERE character_id IN (3,999)") == 0,
          "expired & orphaned deaths must be purged");
      check(scalar(db, "SELECT count(*) FROM monster_ground_status") == 0,
          "expired & orphaned statuses must be purged");
      System.out.println("  [OK] Case 4: legacy migration backfill & stale character purge");
    }
  }

  private static void verifyPersonalBankPossessionLimitBlocksGroundClaim(Path dbPath)
      throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedRuntimeSchema(db);
      exec(db,
          "INSERT INTO game_character VALUES(11, 100)",
          "INSERT INTO ItemInfo VALUES(2,'UniqueRelic',1,1,'EPIC','BAG',100)",
          "CREATE TABLE p8_bank_item(id INTEGER PRIMARY KEY AUTOINCREMENT,owner_id INTEGER NOT NULL,"
              + "category INTEGER NOT NULL,page INTEGER NOT NULL,slot INTEGER NOT NULL,"
              + "item_row_id INTEGER NOT NULL,item_id TEXT NOT NULL,stack_count INTEGER NOT NULL)",
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES(11,0,0,0,2,'UniqueRelic',1)");

      var dropItem = new MonsterLootDao.Item("UniqueRelic", 1, 0L, "EPIC", Map.of(), 0);
      var drops = persistSampleRun(db, 11L, "run-limit", "sec1", 105, dropItem);
      var dao = new MonsterLootDao(db, new Random(7));
      var claim = dao.claim(11L, "run-limit", "sec1", drops.get(0).serial());
      check(claim.result() == 3 && !claim.replay() && claim.changes().isEmpty(),
          "ground claim exceeding MaxPossessionLimit via personal bank must return result=3, got "
              + claim.result());
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE id=" + drops.get(0).id()
          + " AND state='GROUND'") == 1, "rejected ground drop must remain in GROUND state");
      check(scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory"
          + " WHERE character_id=11 AND item_id='UniqueRelic'") == 0,
          "rejected ground claim must not insert into character_inventory");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 100L,
          "rejected ground claim must not mutate gold");
      System.out.println("  [OK] Case 5: personal bank stock blocks ground loot claim via MaxPossessionLimit");
    }
  }

  private static List<MonsterLootDao.Ground> persistSampleRun(
      Database db, long charId, String runId, String sector, int npcSerial,
      MonsterLootDao.Item item) throws Exception {
    try (Connection conn = db.open(); var txn = WriteTxn.withFiveSecondWait(conn)) {
      GroundLootPersistence.recordDeath(conn, charId, runId, sector, npcSerial, "Mob1");
      var drops = GroundLootPersistence.persistGroundDrops(
          conn, charId, runId, sector, npcSerial, 1f, 2f, 3f, 0, List.of(item));
      txn.commit();
      return drops;
    }
  }

  private static void seedRuntimeSchema(Database db) throws Exception {
    String npcXml = "<item><Rank value=\"NORMAL\"/><ClassType value=\"WARRIOR\"/><Level value=\"10\"/>"
        + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"BY_NPC_ITEM_LIST\"/>"
        + "<ItemDropCount value=\"1\"/><DropNothingProbability value=\"0\"/><Items>"
        + "<item><Id value=\"TestGem\"/><Probability value=\"100\"/></item></Items></ItemDropInfo></item>";
    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INTEGER,"
            + "MaxPossessionLimit INTEGER,Grade TEXT,InventoryTab TEXT,EquipInfo_MaxDurability INTEGER)",
        "CREATE TABLE inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)",
        "INSERT INTO inventory_tab_map VALUES('BAG',1,'ACCOUNT')",
        "INSERT INTO ItemInfo VALUES(1,'TestGem',10,0,'HIGH','BAG',100)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,"
            + "slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER,"
            + "item_id TEXT,item_row_id INTEGER,grade TEXT,durability INTEGER,stack_count INTEGER,"
            + "equipped INTEGER,tab INTEGER,option_choice TEXT,enhance_level INTEGER DEFAULT 0)",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,"
            + "value REAL,source TEXT,PRIMARY KEY(instance_id,kind,status_key))",
        "CREATE TABLE character_quest(character_id INTEGER,quest_id TEXT,state TEXT)",
        "CREATE TABLE quest_rule_definition(quest_id TEXT,category TEXT,level INTEGER,definition_xml TEXT)",
        "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Level INTEGER,"
            + "ItemDropRule_Id TEXT,ItemDropRule_EquipableItemLevelRange TEXT)",
        "INSERT INTO StageInfo VALUES(1,'St1',10,'R1','(1,10)')",
        "CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,Ignorable TEXT,"
            + "AiScript TEXT,HpGaugeLine TEXT)",
        "INSERT INTO Npc VALUES(1,'Mob1','Goblin','false','AI_Normal','1')",
        "CREATE TABLE monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER)",
        "INSERT INTO monster_loot_rank VALUES('NORMAL',0)",
        "CREATE TABLE monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
        "INSERT INTO monster_loot_gold VALUES('Basis',10),('Increment',5),('WARRIOR',1)",
        "CREATE TABLE monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT)",
        "CREATE TABLE monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "INSERT INTO monster_loot_npc_definition VALUES('Mob1','" + npcXml + "')",
        "INSERT INTO monster_loot_npc VALUES('Mob1','" + npcXml + "')",
        "CREATE TABLE monster_loot_death(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
            + "sector_id TEXT NOT NULL,npc_serial INTEGER NOT NULL,npc_id TEXT NOT NULL,"
            + "PRIMARY KEY(character_id,run_id,sector_id,npc_serial))",
        "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT NOT NULL,"
            + "npc_serial INTEGER NOT NULL,ordinal INTEGER NOT NULL,run_serial INTEGER,"
            + "item_id TEXT NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,"
            + "grade TEXT NOT NULL,status_xml TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,"
            + "z REAL NOT NULL,npc_rank INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "state TEXT NOT NULL DEFAULT 'GROUND',inventory_id INTEGER,"
            + "UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal),"
            + "UNIQUE(character_id,run_id,run_serial))",
        "CREATE TABLE monster_ground_status(loot_id INTEGER NOT NULL REFERENCES"
            + " monster_ground_loot(id) ON DELETE CASCADE,status_key TEXT NOT NULL,"
            + "value REAL NOT NULL,PRIMARY KEY(loot_id,status_key))");
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.execute(sql);
      }
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement(); var rows = stmt.executeQuery(sql)) {
      check(rows.next(), "missing scalar row for: " + sql);
      return rows.getLong(1);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
        }
      });
    }
  }
}
