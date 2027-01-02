// 【模块职责】回归验证 MonsterLootSync 单包同怪去重、0ms 连发预算拒收、多怪独立计费及合法移动拾取。
// 【上游入口与下游输出】独立运行于临时 SQLite 数据库与 Netty EmbeddedChannel，驱动 MonsterLootSync 并校验拾取回包与落点。
// 【线程模型与不变量】每组用例使用独立隔离临时目录；单包或 0ms 连发拉怪不得突破单步预算，远距拾取必返 result=2。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 MonsterLootSync 怪物位移预算或去重逻辑后复跑本测试。

package org.jfzr.data.dao;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.QuestSync;
import org.jfzr.protocol.GroundLootCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class MonsterLootSinglePacketDragRegression {
  private record Sample(int serial, float x, float y, float z) {}

  private MonsterLootSinglePacketDragRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("monster_loot_single_pkt_drag_");
    try {
      verifySinglePacketFourStepDragTruncatedAndRemotePickupRejected(tempDir.resolve("case1_single_pkt"));
      verifyZeroMsMultiPacketBurstRejectedByBudget(tempDir.resolve("case2_zero_ms_burst"));
      verifyDistinctMonstersInSinglePacketIndependent(tempDir.resolve("case3_multi_monster"));
      verifyLegitimateTimedMonsterMoveAndPickupSucceeds(tempDir.resolve("case4_legit_timed"));
      verifyRunAndSectorSwitchClearsMonsterBudget(tempDir.resolve("case5_cleanup"));
      System.out.println("PASS: MonsterLootSinglePacketDragRegression all 5 cases passed");
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteRecursively(tempDir);
    }
  }

  private static void verifySinglePacketFourStepDragTruncatedAndRemotePickupRejected(Path dir)
      throws Exception {
    try (TestEnv env = openEnv(dir, "single_pkt")) {
      Session session = newCombatSession("drag-single", env.channel, 11, 1001, "run-single", "St1", "sec1");
      session.scenePosition(new float[] {100f, 5f, 100f});
      session.questNpc(5001, "Mob1");

      MonsterLootSync.noteSpawn(env.ctx, session, waveSpawnPacket(5001, 1600f, 100f));
      checkPositionEquals(session.lootPosition(5001), 1600f, 5f, 100f, "spawn anchor");

      // Single 0x1E82 packet containing 4 chained 300u drag steps for the same monster serial.
      Packet dragPacket = positionPacket1E82(List.of(
          new Sample(5001, 1300f, 5f, 100f),
          new Sample(5001, 1000f, 5f, 100f),
          new Sample(5001, 700f, 5f, 100f),
          new Sample(5001, 400f, 5f, 100f)));
      MonsterLootSync.notePosition(session, dragPacket);

      checkPositionEquals(
          session.lootPosition(5001), 1300f, 5f, 100f,
          "single 0x1E82 packet must process at most 1 step for same monster serial");

      session.noteQuestDeath(5001);
      MonsterLootSync.drain(env.ctx, session);
      drainOpcodes(env.channel);

      var drops = new MonsterLootDao(env.db).ground(11L, "run-single", "sec1");
      check(!drops.isEmpty(), "expected ground drops after monster death");
      for (var drop : drops) {
        byte[] req = new PacketWriter().u32(drop.serial()).toByteArray();
        MonsterLootSync.pickup(env.ctx, env.quests, session, req);
        checkRejectedFrame(env.channel, drop.serial(), "remote pickup after single-packet drag");
      }
      check(scalar(env.db, "SELECT gold FROM game_character WHERE id=11") == 100L,
          "gold must remain unchanged after blocked remote pickup");
      check(scalar(env.db, "SELECT count(*) FROM character_inventory WHERE character_id=11") == 0L,
          "inventory must remain empty after blocked remote pickup");
      check(scalar(env.db, "SELECT count(*) FROM monster_ground_loot WHERE state='GROUND'") == drops.size(),
          "drops must remain GROUND after blocked remote pickup");
      System.out.println("  [OK] Case 1: single 0x1E82 4-step drag truncated to 1 step & remote pickup returns result=2");
    }
  }

  private static void verifyZeroMsMultiPacketBurstRejectedByBudget(Path dir) throws Exception {
    try (TestEnv env = openEnv(dir, "zero_ms_burst")) {
      Session session = newCombatSession("drag-burst", env.channel, 11, 1002, "run-burst", "St1", "sec1");
      session.scenePosition(new float[] {100f, 5f, 100f});
      session.questNpc(5002, "Mob1");

      MonsterLootSync.noteSpawn(env.ctx, session, waveSpawnPacket(5002, 1600f, 100f));

      // 4 consecutive 0ms single-sample 0x1E82 packets: step 1 consumes 300/350 burst, steps 2..4 rejected.
      float[] targets = {1300f, 1000f, 700f, 400f};
      for (float targetX : targets) {
        MonsterLootSync.notePosition(
            session, positionPacket1E82(List.of(new Sample(5002, targetX, 5f, 100f))));
      }
      checkPositionEquals(
          session.lootPosition(5002), 1300f, 5f, 100f,
          "0ms multi-packet horizontal drag must stop after exhausting monster burst budget");

      // Also verify 0ms vertical burst cannot chain past vertical budget.
      MonsterLootSync.notePosition(session, positionPacketA8B2(5002, 1300f, 205f, 100f));
      checkPositionEquals(session.lootPosition(5002), 1300f, 205f, 100f, "first vertical step within burst");
      MonsterLootSync.notePosition(session, positionPacketA8B2(5002, 1300f, 300f, 100f));
      checkPositionEquals(
          session.lootPosition(5002), 1300f, 205f, 100f,
          "second 0ms vertical step exceeding remaining vertical budget must be rejected");

      session.noteQuestDeath(5002);
      MonsterLootSync.drain(env.ctx, session);
      drainOpcodes(env.channel);

      var drops = new MonsterLootDao(env.db).ground(11L, "run-burst", "sec1");
      check(!drops.isEmpty(), "expected drops after burst test death");
      for (var drop : drops) {
        byte[] req = new PacketWriter().u32(drop.serial()).toByteArray();
        MonsterLootSync.pickup(env.ctx, env.quests, session, req);
        checkRejectedFrame(env.channel, drop.serial(), "remote pickup after 0ms multi-packet drag");
      }
      System.out.println("  [OK] Case 2: 0ms multi-packet horizontal & vertical drag rejected by monster motion budget");
    }
  }

  private static void verifyDistinctMonstersInSinglePacketIndependent(Path dir) throws Exception {
    try (TestEnv env = openEnv(dir, "multi_monster")) {
      Session session = newCombatSession("multi-mob", env.channel, 11, 1003, "run-multi", "St1", "sec1");
      session.scenePosition(new float[] {100f, 5f, 100f});
      session.questNpc(6001, "Mob1");
      session.questNpc(6002, "Mob1");

      MonsterLootSync.noteSpawn(env.ctx, session, waveSpawnPacket(6001, 1000f, 100f));
      MonsterLootSync.noteSpawn(env.ctx, session, waveSpawnPacket(6002, 2000f, 200f));

      Packet combined = positionPacket1E82(List.of(
          new Sample(6001, 800f, 5f, 100f),
          new Sample(6002, 1800f, 5f, 200f),
          new Sample(6001, 600f, 5f, 100f),
          new Sample(6002, 1600f, 5f, 200f)));
      MonsterLootSync.notePosition(session, combined);

      checkPositionEquals(
          session.lootPosition(6001), 800f, 5f, 100f,
          "monster 6001 must advance once and ignore its own duplicate in same packet");
      checkPositionEquals(
          session.lootPosition(6002), 1800f, 5f, 200f,
          "monster 6002 must advance once independently of monster 6001");
      System.out.println("  [OK] Case 3: distinct monsters in one 0x1E82 packet deduplicate & budget independently");
    }
  }

  private static void verifyLegitimateTimedMonsterMoveAndPickupSucceeds(Path dir) throws Exception {
    try (TestEnv env = openEnv(dir, "legit_timed")) {
      Session session = newCombatSession("legit-mob", env.channel, 11, 1004, "run-legit", "St1", "sec1");
      session.scenePosition(new float[] {100f, 5f, 100f});
      session.questNpc(7001, "Mob1");

      MonsterLootSync.noteSpawn(env.ctx, session, waveSpawnPacket(7001, 700f, 100f));
      MonsterLootSync.notePosition(
          session, positionPacket1E82(List.of(new Sample(7001, 500f, 5f, 100f))));
      checkPositionEquals(session.lootPosition(7001), 500f, 5f, 100f, "first legit step");

      Thread.sleep(350L);
      MonsterLootSync.notePosition(
          session, positionPacket1E82(List.of(new Sample(7001, 300f, 5f, 100f))));
      checkPositionEquals(session.lootPosition(7001), 300f, 5f, 100f, "second legit step after dt refill");

      session.noteQuestDeath(7001);
      MonsterLootSync.drain(env.ctx, session);
      drainOpcodes(env.channel);

      var drops = new MonsterLootDao(env.db).ground(11L, "run-legit", "sec1");
      check(!drops.isEmpty(), "expected drops after legit timed kill");
      for (var drop : drops) {
        byte[] req = new PacketWriter().u32(drop.serial()).toByteArray();
        MonsterLootSync.pickup(env.ctx, env.quests, session, req);
        var opcodes = drainOpcodes(env.channel);
        check(opcodes.contains(51373) && opcodes.contains(63424),
            "legit pickup must emit 51373 and 63424, got " + opcodes);
      }
      check(scalar(env.db, "SELECT count(*) FROM monster_ground_loot WHERE state='PICKED'") == drops.size(),
          "all legit drops must be PICKED");
      check(scalar(env.db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=11") >= 1L,
          "legit pickup must grant item");
      System.out.println("  [OK] Case 4: legitimate timed monster movement, drop, and pickup succeed");
    }
  }

  private static void verifyRunAndSectorSwitchClearsMonsterBudget(Path dir) throws Exception {
    try (TestEnv env = openEnv(dir, "cleanup")) {
      Session session = newCombatSession("cleanup-mob", env.channel, 11, 1005, "run-clean-1", "St1", "sec1");
      session.scenePosition(new float[] {100f, 5f, 100f});
      session.questNpc(8001, "Mob1");

      MonsterLootSync.noteSpawn(env.ctx, session, waveSpawnPacket(8001, 1600f, 100f));
      MonsterLootSync.notePosition(
          session, positionPacket1E82(List.of(new Sample(8001, 1300f, 5f, 100f))));
      checkPositionEquals(session.lootPosition(8001), 1300f, 5f, 100f, "exhaust burst in run-clean-1");

      // Switch dungeon run and sector; reused serial 8001 must get fresh anchor & budget.
      MonsterLootSync.purgeRunIfChanged(env.ctx, 11L, "run-clean-1", "run-clean-2");
      session.dungeonRunId("run-clean-2");
      session.combatSector("sec2");
      session.questNpc(8001, "Mob1");
      MonsterLootSync.noteSpawn(env.ctx, session, waveSpawnPacket(8001, 500f, 100f));
      MonsterLootSync.notePosition(
          session, positionPacket1E82(List.of(new Sample(8001, 200f, 5f, 100f))));
      checkPositionEquals(
          session.lootPosition(8001), 200f, 5f, 100f,
          "reused monster serial in new run/sector must have fresh anchor & full burst budget");
      System.out.println("  [OK] Case 5: run/sector switch clears stale monster anchor and motion budget");
    }
  }

  private static final class TestEnv implements AutoCloseable {
    final Database db;
    final EmbeddedChannel channel;
    final GameContext ctx;
    final QuestSync quests;

    TestEnv(Database db, EmbeddedChannel channel, GameContext ctx, QuestSync quests) {
      this.db = db;
      this.channel = channel;
      this.ctx = ctx;
      this.quests = quests;
    }

    @Override
    public void close() {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
    }
  }

  private static TestEnv openEnv(Path dir, String name) throws Exception {
    Files.createDirectories(dir);
    Path dbPath = dir.resolve(name + ".db");
    Path resDir = Files.createDirectories(dir.resolve("res"));
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    EmbeddedChannel channel = new EmbeddedChannel();
    seedEntryContextSchema(db);
    NpcClassifier.bindDatabase(db);
    GameContext ctx = newGameContext(dbPath, resDir, db);
    return new TestEnv(db, channel, ctx, new QuestSync(ctx));
  }

  private static GameContext newGameContext(Path dbPath, Path resDir, Database db) throws Exception {
    ServerConfig config = new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resDir.toString(), ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Session newCombatSession(
      String id, EmbeddedChannel channel, int charId,
      int playerSerial, String runId, String stage, String sector) {
    Session session = new Session(id, channel, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(playerSerial);
    session.villageEntry(false);
    session.dungeonRunId(runId);
    session.currentStage(stage);
    session.combatSector(sector);
    session.combatPlayerHp(100.0);
    return session;
  }

  private static void seedEntryContextSchema(Database db) throws Exception {
    String npcXml = "<item><Rank value=\"NORMAL\"/><ClassType value=\"WARRIOR\"/><Level value=\"10\"/>"
        + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"BY_NPC_ITEM_LIST\"/>"
        + "<ItemDropCount value=\"1\"/><DropNothingProbability value=\"0\"/><Items>"
        + "<item><Id value=\"TestGem\"/><Probability value=\"100\"/></item></Items></ItemDropInfo></item>";
    db.applySchema();
    exec(db,
        "INSERT INTO account(id,login,password_hash) VALUES(1,'loot_drag','x')",
        "INSERT INTO game_character(id,account_id,slot_index,name,gold) VALUES(11,1,0,'loot_drag',100)",
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INTEGER,"
            + "MaxPossessionLimit INTEGER,Grade TEXT,InventoryTab TEXT,EquipInfo_MaxDurability INTEGER,"
            + "ItemLevel INTEGER DEFAULT 1,EquipInfo_EquipPart TEXT DEFAULT '',src_file TEXT DEFAULT '',"
            + "EquipInfo_Status_key TEXT DEFAULT '',EquipInfo_Status_value TEXT DEFAULT '')",
        "INSERT OR REPLACE INTO ItemInfo(row_id,Id,MaxStackCount,MaxPossessionLimit,Grade,InventoryTab,"
            + "EquipInfo_MaxDurability) VALUES(1,'TestGem',10,0,'HIGH','BAG',100)",
        "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY,attack_power REAL)",
        "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)",
        "INSERT INTO inventory_tab_map VALUES('BAG',1,'ACCOUNT')",
        "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER,slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,"
            + "item_serial_hi INTEGER,item_id TEXT,item_row_id INTEGER,grade TEXT,durability INTEGER,"
            + "stack_count INTEGER,equipped INTEGER,tab INTEGER,option_choice TEXT,"
            + "enhance_level INTEGER DEFAULT 0,expire_time TEXT DEFAULT '')",
        "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER,kind TEXT,"
            + "status_key TEXT,value REAL,source TEXT,PRIMARY KEY(instance_id,kind,status_key))",
        "CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER,quest_id TEXT,state TEXT)",
        "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Level INTEGER,"
            + "ItemDropRule_Id TEXT,ItemDropRule_EquipableItemLevelRange TEXT)",
        "INSERT OR REPLACE INTO StageInfo VALUES(1,'St1',10,'R1','(1,10)')",
        "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(wire_value INTEGER PRIMARY KEY,name TEXT)",
        "INSERT OR REPLACE INTO stage_difficulty_enum VALUES(0,'NORMAL')",
        "CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT,category TEXT,level INTEGER,definition_xml TEXT)",
        "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
            + "_parent_row_id TEXT,Id TEXT,SectorCenterPosition TEXT)",
        "INSERT OR REPLACE INTO Sector VALUES(1,'StageInfo','1','sec1','(0, 5, 0)')",
        "INSERT OR REPLACE INTO Sector VALUES(2,'StageInfo','1','sec2','(0, 5, 0)')",
        "CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,Ignorable TEXT,"
            + "AiScript TEXT,HpGaugeLine TEXT)",
        "INSERT OR REPLACE INTO Npc VALUES(1,'Mob1','Goblin','false','AI_Normal','1')",
        "CREATE TABLE IF NOT EXISTS monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER)",
        "INSERT OR REPLACE INTO monster_loot_rank VALUES('NORMAL',0)",
        "CREATE TABLE IF NOT EXISTS monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
        "INSERT OR REPLACE INTO monster_loot_gold VALUES('Basis',10),('Increment',5),('WARRIOR',1)",
        "CREATE TABLE IF NOT EXISTS monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT)",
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
            + "value REAL NOT NULL,PRIMARY KEY(loot_id,status_key))");
  }

  private static Packet waveSpawnPacket(int serial, float x, float z) {
    PacketWriter w = new PacketWriter();
    for (int i = 0; i < 4; i++) {
      w.bytes(RoleListBuilder.wstr("Mob1"));
    }
    w.u32(serial);
    for (int i = 0; i < 12; i++) {
      w.u32(0);
    }
    w.u32(Float.floatToRawIntBits(x));
    w.u32(Float.floatToRawIntBits(z));
    return new Packet(27988, w.toByteArray());
  }

  private static Packet positionPacket1E82(List<Sample> samples) {
    PacketWriter w = new PacketWriter();
    w.u16(OpcodeHash.hash16("SyncList"))
        .u16(52878)
        .u32(samples.size());
    for (int index = 0; index < samples.size(); index++) {
      Sample sample = samples.get(index);
      w.u32(sample.serial())
          .u16(OpcodeHash.hash16("item_second_" + index))
          .u16(5073)
          .u32(Float.floatToRawIntBits(sample.x()))
          .u32(Float.floatToRawIntBits(sample.y()))
          .u32(Float.floatToRawIntBits(sample.z()));
      for (int i = 0; i < 5; i++) {
        w.u32(Float.floatToRawIntBits(0f));
      }
      w.u8(0).u8(0);
    }
    return new Packet(7810, w.toByteArray());
  }

  private static Packet positionPacketA8B2(int serial, float x, float y, float z) {
    PacketWriter w = new PacketWriter();
    w.u32(serial)
        .u32(Float.floatToRawIntBits(x))
        .u32(Float.floatToRawIntBits(y))
        .u32(Float.floatToRawIntBits(z))
        .u32(0);
    return new Packet(43186, w.toByteArray());
  }

  private static void checkRejectedFrame(EmbeddedChannel channel, int serial, String label) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    byte[] resultBody = null;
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
          int op = (bytes[off + 4] & 255) | ((bytes[off + 5] & 255) << 8);
          opcodes.add(op);
          if (op == 51373) {
            resultBody = Arrays.copyOfRange(bytes, off + 6, off + len);
          }
          off += len;
        }
      } finally {
        buf.release();
      }
    }
    check(opcodes.equals(List.of(51373)), label + " expected only 51373, got " + opcodes);
    check(Arrays.equals(resultBody, GroundLootCodec.result(serial, 2)),
        label + " must return GroundLootCodec result 2");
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

  private static void checkPositionEquals(
      float[] actual, float x, float y, float z, String message) {
    check(actual != null && actual.length >= 3
        && actual[0] == x && actual[1] == y && actual[2] == z,
        message + " (got " + Arrays.toString(actual) + ")");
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
          // Best-effort cleanup of temporary test directory.
        }
      });
    }
  }
}
