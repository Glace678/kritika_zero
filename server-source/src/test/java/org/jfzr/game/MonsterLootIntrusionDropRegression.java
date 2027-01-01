// 【模块职责】验证乱入掉落 ID 接入怪物地面掉落生成链路及落库后核销不变量。
// 【上游入口与下游输出】独立运行于隔离临时 SQLite 数据库，调用 MonsterLootSync.drain 与 MonsterLootDao.death。
// 【线程模型与不变量】仅在掉落落库成功后清空 g12_stage_intrusion_run.drop_id；重放死亡不二次发奖；异常时不提前销毁凭证。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用合成测试数据，不访问真实存档；修改后运行本测试与 StageIntrusionSummonTransformRegression。
package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.protocol.GroundLootCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class MonsterLootIntrusionDropRegression {
  private MonsterLootIntrusionDropRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("monster_loot_intrusion_");
    try {
      verifyIntrusionDropLifecycle(tempDir);
      System.out.println("PASS: MonsterLootIntrusionDropRegression all checks passed");
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteRecursively(tempDir);
    }
  }

  private static void verifyIntrusionDropLifecycle(Path dir) throws Exception {
    Path dbPath = dir.resolve("intrusion_drop.db");
    Path resDir = Files.createDirectories(dir.resolve("res"));
    ServerConfig config = new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resDir.toString(), ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    try {
      seedSchema(db);
      NpcClassifier.bindDatabase(db);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, db);

      verifyRuleBasedIntrusionDropAndReplay(db, ctx, channel);
      verifyDirectItemFallbackDrop(db, ctx, channel);
      verifyMissingPlaceholderDropDoesNotBreakNormalLoot(db, ctx, channel);
      verifyDeathFailurePreservesIntrusionDropId(db, ctx, channel);
      verifyNonMatchingNpcDoesNotConsumeIntrusionDrop(db, ctx, channel);
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
    }
  }

  private static void verifyRuleBasedIntrusionDropAndReplay(
      Database db, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newCombatSession("intr-rule", channel, 11, 3001, "run-intr-rule", "St1", "sec1");
    killAndDrain(ctx, session, 701, "Mob1");
    List<Integer> opcodes = drainOpcodes(channel);
    check(opcodes.contains(GroundLootCodec.DROP),
        "rule intrusion death must emit GroundLootCodec.DROP, got " + opcodes);
    check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE run_id='run-intr-rule'"
        + " AND item_id='TestGem'") == 1L, "native drop missing on rule intrusion death");
    check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE run_id='run-intr-rule'"
        + " AND item_id='IntrusionRelic'") == 1L, "rule intrusion drop missing from monster_ground_loot");
    check("".equals(scalarText(db, "SELECT drop_id FROM g12_stage_intrusion_run"
        + " WHERE character_id=11 AND run_key='run-intr-rule'")),
        "rule intrusion drop_id must be cleared after loot persistence");

    MonsterLootDao dao = new MonsterLootDao(db, new Random(77));
    List<MonsterLootDao.Ground> replayDrops = dao.death(
        11L, "run-intr-rule", "St1", "NORMAL", "sec1",
        701, "Mob1", 100f, 5f, 100f, "Drop_Intrusion_Rule");
    check(replayDrops.isEmpty(), "replayed death serial must return empty drops");
    check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE run_id='run-intr-rule'") == 2L,
        "replayed death serial must not insert duplicate ground loot");
    System.out.println("  [OK] Case 1: rule intrusion drop persists ground loot, clears drop_id, and blocks replay");
  }

  private static void verifyDirectItemFallbackDrop(
      Database db, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newCombatSession("intr-direct", channel, 11, 3002, "run-intr-direct", "St1", "sec1");
    killAndDrain(ctx, session, 702, "Mob1");
    drainOpcodes(channel);
    check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE run_id='run-intr-direct'"
        + " AND item_id='TestGem'") == 1L, "native drop missing on direct intrusion death");
    check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE run_id='run-intr-direct'"
        + " AND item_id='IntrusionDirectGem'") == 1L,
        "direct item intrusion drop missing from monster_ground_loot");
    check("".equals(scalarText(db, "SELECT drop_id FROM g12_stage_intrusion_run"
        + " WHERE character_id=11 AND run_key='run-intr-direct'")),
        "direct item intrusion drop_id must be cleared after loot persistence");
    System.out.println("  [OK] Case 2: direct item fallback intrusion drop persists and clears drop_id");
  }

  private static void verifyMissingPlaceholderDropDoesNotBreakNormalLoot(
      Database db, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newCombatSession("intr-missing", channel, 11, 3003, "run-intr-missing", "St1", "sec1");
    killAndDrain(ctx, session, 703, "Mob1");
    drainOpcodes(channel);
    check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE run_id='run-intr-missing'"
        + " AND item_id='TestGem'") == 1L,
        "normal drop must still succeed when intrusion drop id is missing");
    check("".equals(scalarText(db, "SELECT drop_id FROM g12_stage_intrusion_run"
        + " WHERE character_id=11 AND run_key='run-intr-missing'")),
        "missing placeholder intrusion drop_id should be cleared after normal death settlement");
    System.out.println("  [OK] Case 3: missing intrusion drop placeholder preserves normal loot flow");
  }

  private static void verifyDeathFailurePreservesIntrusionDropId(
      Database db, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newCombatSession("intr-fail", channel, 11, 3004, "run-intr-fail", "St1", "sec1");
    killAndDrain(ctx, session, 704, "BrokenIntruder");
    List<Integer> failOpcodes = drainOpcodes(channel);
    check(failOpcodes.contains(3695),
        "broken NPC drop config must notify client with opcode 3695, got " + failOpcodes);
    check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE run_id='run-intr-fail'") == 0L,
        "broken NPC death must not persist ground loot");
    check("Drop_Intrusion_Rule".equals(scalarText(db, "SELECT drop_id FROM g12_stage_intrusion_run"
        + " WHERE character_id=11 AND run_key='run-intr-fail'")),
        "drop_id must NOT be cleared when monsterLootDao.death throws");
    System.out.println("  [OK] Case 4: death configuration failure preserves drop_id without premature consumption");
  }

  private static void verifyNonMatchingNpcDoesNotConsumeIntrusionDrop(
      Database db, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newCombatSession("intr-other", channel, 11, 3005, "run-intr-other", "St1", "sec1");
    killAndDrain(ctx, session, 705, "Mob1");
    drainOpcodes(channel);
    check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE run_id='run-intr-other'"
        + " AND item_id='TestGem'") == 1L, "normal mob must still drop native loot");
    check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE run_id='run-intr-other'"
        + " AND item_id='IntrusionRelic'") == 0L, "non-intrusion mob must not receive intrusion drop");
    check("Drop_Intrusion_Rule".equals(scalarText(db, "SELECT drop_id FROM g12_stage_intrusion_run"
        + " WHERE character_id=11 AND run_key='run-intr-other'")),
        "killing non-intrusion mob must preserve intrusion drop_id");
    System.out.println("  [OK] Case 5: non-matching NPC death leaves intrusion drop_id intact");
  }

  private static void killAndDrain(GameContext ctx, Session session, int serial, String npcId) {
    session.questNpc(serial, npcId);
    session.lootPosition(serial, new float[] {100f, 5f, 100f});
    session.noteQuestDeath(serial);
    MonsterLootSync.drain(ctx, session);
  }

  private static Session newCombatSession(
      String id, EmbeddedChannel channel, int charId,
      int playerSerial, String runId, String stage, String sector) {
    Session session = new Session(id, channel, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(playerSerial);
    session.villageEntry(false);
    session.dungeonRunId(runId);
    session.dungeonDifficulty(0);
    session.currentStage(stage);
    session.combatSector(sector);
    session.combatPlayerHp(100.0);
    return session;
  }

  private static void seedSchema(Database db) throws Exception {
    String npcXml = "<item><Rank value=\"NORMAL\"/><ClassType value=\"WARRIOR\"/><Level value=\"10\"/>"
        + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"BY_NPC_ITEM_LIST\"/>"
        + "<ItemDropCount value=\"1\"/><DropNothingProbability value=\"0\"/><Items>"
        + "<item><Id value=\"TestGem\"/><Probability value=\"100\"/></item></Items></ItemDropInfo></item>";
    String intrusionRuleXml =
        "<item><SurelyDropInfo><Specific><DropCount value=\"(1,1)\"/><DropInfos>"
            + "<item><ItemId value=\"IntrusionRelic\"/><Probability value=\"100\"/>"
            + "<DropCount value=\"(1,1)\"/></item></DropInfos></Specific></SurelyDropInfo></item>";
    db.applySchema();
    exec(db,
        "INSERT INTO account(id,login,password_hash) VALUES(1,'intr_test','x')",
        "INSERT INTO game_character(id,account_id,slot_index,name,gold) VALUES(11,1,0,'intr_test',100)",
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INTEGER,"
            + "MaxPossessionLimit INTEGER,Grade TEXT,InventoryTab TEXT,EquipInfo_MaxDurability INTEGER,"
            + "ItemLevel INTEGER DEFAULT 1,EquipInfo_EquipPart TEXT DEFAULT '',src_file TEXT DEFAULT '',"
            + "EquipInfo_Status_key TEXT DEFAULT '',EquipInfo_Status_value TEXT DEFAULT '')",
        "INSERT OR REPLACE INTO ItemInfo(row_id,Id,MaxStackCount,MaxPossessionLimit,Grade,InventoryTab,"
            + "EquipInfo_MaxDurability) VALUES"
            + "(1,'TestGem',10,0,'HIGH','BAG',100),"
            + "(2,'IntrusionRelic',10,0,'EPIC','BAG',100),"
            + "(3,'IntrusionDirectGem',10,0,'LEGEND','BAG',100)",
        "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Level INTEGER,"
            + "ItemDropRule_Id TEXT,ItemDropRule_EquipableItemLevelRange TEXT)",
        "INSERT OR REPLACE INTO StageInfo VALUES(1,'St1',10,'R1','(1,10)')",
        "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(wire_value INTEGER PRIMARY KEY,name TEXT)",
        "INSERT OR REPLACE INTO stage_difficulty_enum VALUES(0,'NORMAL')",
        "CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT,category TEXT,level INTEGER,definition_xml TEXT)",
        "CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,Ignorable TEXT,"
            + "AiScript TEXT,HpGaugeLine TEXT)",
        "INSERT OR REPLACE INTO Npc VALUES"
            + "(1,'Mob1','Goblin','false','AI_Normal','1'),"
            + "(2,'BrokenIntruder','Goblin','false','AI_Normal','1')",
        "CREATE TABLE IF NOT EXISTS monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER)",
        "INSERT OR REPLACE INTO monster_loot_rank VALUES('NORMAL',0)",
        "CREATE TABLE IF NOT EXISTS monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
        "INSERT OR REPLACE INTO monster_loot_gold VALUES('Basis',10),('Increment',5),('WARRIOR',1)",
        "CREATE TABLE IF NOT EXISTS monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT)",
        "INSERT INTO monster_loot_rule VALUES('Drop_Intrusion_Rule','NORMAL','NORMAL','" + intrusionRuleXml + "')",
        "CREATE TABLE IF NOT EXISTS monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE IF NOT EXISTS monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "INSERT OR REPLACE INTO monster_loot_npc_definition VALUES('Mob1','" + npcXml + "')",
        "INSERT OR REPLACE INTO monster_loot_npc VALUES('Mob1','" + npcXml + "')",
        "CREATE TABLE IF NOT EXISTS monster_loot_death(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
            + "sector_id TEXT NOT NULL,npc_serial INTEGER NOT NULL,npc_id TEXT NOT NULL,"
            + "PRIMARY KEY(character_id,run_id,sector_id,npc_serial))",
        "CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT NOT NULL,"
            + "npc_serial INTEGER NOT NULL,ordinal INTEGER NOT NULL,run_serial INTEGER,"
            + "item_id TEXT NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,"
            + "grade TEXT NOT NULL,status_xml TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,"
            + "z REAL NOT NULL,npc_rank INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "state TEXT NOT NULL DEFAULT 'GROUND',inventory_id INTEGER,"
            + "UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal),"
            + "UNIQUE(character_id,run_id,run_serial))",
        "CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER NOT NULL REFERENCES"
            + " monster_ground_loot(id) ON DELETE CASCADE,status_key TEXT NOT NULL,"
            + "value REAL NOT NULL,PRIMARY KEY(loot_id,status_key))",
        "CREATE TABLE IF NOT EXISTS g12_stage_intrusion_run("
            + "character_id INTEGER NOT NULL,run_key TEXT NOT NULL,stage_id TEXT NOT NULL,"
            + "npc_id TEXT NOT NULL,drop_id TEXT NOT NULL DEFAULT '',"
            + "triggered_at INTEGER NOT NULL,PRIMARY KEY(character_id,run_key))",
        "INSERT INTO g12_stage_intrusion_run VALUES"
            + "(11,'run-intr-rule','St1','Mob1','Drop_Intrusion_Rule',1000),"
            + "(11,'run-intr-direct','St1','Mob1','IntrusionDirectGem',1000),"
            + "(11,'run-intr-missing','St1','Mob1','Drop_Missing_Placeholder',1000),"
            + "(11,'run-intr-fail','St1','BrokenIntruder','Drop_Intrusion_Rule',1000),"
            + "(11,'run-intr-other','St1','OtherIntruderBoss','Drop_Intrusion_Rule',1000)");
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        for (int off = 0; off + 6 <= bytes.length; ) {
          int len = (bytes[off] & 255) | ((bytes[off + 1] & 255) << 8);
          if (len < 6 || len > bytes.length - off) {
            break;
          }
          opcodes.add((bytes[off + 4] & 255) | ((bytes[off + 5] & 255) << 8));
          off += len;
        }
      } finally {
        buf.release();
      }
    }
    return opcodes;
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

  private static String scalarText(Database db, String sql) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement(); var rows = stmt.executeQuery(sql)) {
      check(rows.next(), "missing text row for: " + sql);
      return rows.getString(1);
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
