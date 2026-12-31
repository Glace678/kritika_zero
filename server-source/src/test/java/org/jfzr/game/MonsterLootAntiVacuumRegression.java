// 【模块职责】验证 MonsterLootSync 怪物受检坐标隔离、位移时间令牌桶与违规锁存窗口。
// 【上游入口与下游输出】直接驱动 MonsterLootSync.noteSpawn/notePosition/drain/pickup 与 FairPlayReportBridge，校验隔离临时库与发包回执。
// 【线程模型与不变量】单线程按可注入单调时钟运行；异常坐标与超预算位移零副作用拒绝，合法拉怪与慢速移动拾取正常入账。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用合成测试数据，修改 MonsterLootSync 后必须运行本回归与既有掉落回归。
package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.protocol.GroundLootCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class MonsterLootAntiVacuumRegression {
  private MonsterLootAntiVacuumRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("monster_loot_anti_vacuum_");
    try {
      verifyMonsterCoordinateIsolation(tempDir.resolve("case1_monster_isolation"));
      verifyViolationLatchAndZeroMsBurstBlocked(tempDir.resolve("case2_latch_and_burst"));
      verifyTokenBucketExhaustionLatchesAndRecovers(tempDir.resolve("case2b_bucket_latch"));
      verifyLegitimatePullAndTimedWalkPickup(tempDir.resolve("case3_legit_control"));
      System.out.println("PASS: MonsterLootAntiVacuumRegression all checks passed");
    } finally {
      MonsterLootSync.resetClockForTest();
      NpcClassifier.bindDatabase(null);
      deleteRecursively(tempDir);
    }
  }

  private static void verifyMonsterCoordinateIsolation(Path dir) throws Exception {
    AtomicLong clock = new AtomicLong(System.currentTimeMillis());
    MonsterLootSync.setClockForTest(clock::get);
    try (Harness h = Harness.create(dir, "case1.db")) {
      Session s = newSession("anti-vac-case1", h.channel, 11, 1001, "run-c1", "St1", "sec1");
      s.scenePosition(new float[] {100f, 5f, 100f});
      s.questNpc(5001, "Mob1");

      MonsterLootSync.noteSpawn(h.ctx, s, waveSpawnPacket(5001, 5000f, 5000f));
      // 模拟上游 refreshNpcPose 抢先无校验覆写 session.lootPosition。
      s.lootPosition(5001, new float[] {100f, 5f, 100f});
      MonsterLootSync.notePosition(s, packetA8B2(5001, 100f, 5f, 100f));
      MonsterLootSync.notePosition(s, packet1E82(5001, 100f, 5f, 100f));

      s.noteQuestDeath(5001);
      MonsterLootSync.drain(h.ctx, s);
      drainOpcodes(h.channel);

      List<MonsterLootDao.Ground> drops = new MonsterLootDao(h.db).ground(11L, "run-c1", "sec1");
      check(!drops.isEmpty(), "怪物击杀后应生成地面掉落");
      for (MonsterLootDao.Ground drop : drops) {
        check(drop.x() == 5000f && drop.y() == 5f && drop.z() == 5000f,
            "掉落坐标必须保持受检锚点 (5000,5,5000)，实际为 ("
                + drop.x() + "," + drop.y() + "," + drop.z() + ")");
        MonsterLootSync.pickup(h.ctx, h.quests, s, pickupReq(drop.serial()));
        checkRejectedCode2(h.channel, drop.serial(), "坐标投毒后远端拾取");
      }
      check(scalar(h.db, "SELECT gold FROM game_character WHERE id=11") == 100L, "拒绝后金币不得变化");
      check(scalar(h.db, "SELECT count(*) FROM character_inventory WHERE character_id=11") == 0L,
          "拒绝后背包不得新增物品");
      check(scalar(h.db, "SELECT count(*) FROM monster_ground_loot WHERE state='GROUND'") == drops.size(),
          "拒绝后地面掉落必须维持 GROUND");
      System.out.println("  [OK] Case 1: 上游污染 session.lootPosition 不影响受检坐标与掉落生成");
    } finally {
      MonsterLootSync.resetClockForTest();
    }
  }

  private static void verifyViolationLatchAndZeroMsBurstBlocked(Path dir) throws Exception {
    AtomicLong clock = new AtomicLong(System.currentTimeMillis());
    MonsterLootSync.setClockForTest(clock::get);
    Session session = null;
    try (Harness h = Harness.create(dir, "case2.db")) {
      check(!FairPlayReportBridge.enforceReportsEnabled(), "默认 jfzr.p9.enforceReports 应为 false");
      var drops = persistGoldDropAt(h.db, 11L, "run-c2", "sec1", 5002, 5000f, 5f, 5000f, 500L);
      int serial = drops.get(0).serial();

      session = newSession("anti-vac-case2", h.channel, 11, 2001, "run-c2", "St1", "sec1");
      session.markLootActorSent(serial);
      session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
      session.combatPlayerHp(500.0);
      session.combatPlayerMp(200.0);
      session.scenePosition(new float[] {100f, 5f, 100f});

      FairPlayReportBridge.checkPosition(h.db, session, new float[] {100f, 5f, 100f}, 1000L);
      FairPlayReportBridge.checkPosition(h.db, session, new float[] {5000f, 5f, 5000f}, 1050L);
      check(FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.DISCONTINUITY,
          "远距瞬移应触发 DISCONTINUITY");
      MonsterLootSync.notePosition(session, packetA8B2(2001, 100f, 5f, 100f));

      // 调用普通技能将 FairPlayReportBridge.lastSignal 覆写为 OK。
      FairPlayReportBridge.checkSkillCast(h.db, session, 1, 100L, 10L);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "普通技能应将 lastSignal 洗白为 OK");

      // 在 0 ms 内连发 18 次 0x3EEC 步进包跨越 ~6930 单位。
      for (int step = 1; step <= 18; step++) {
        float coord = 100f + (4900f * step / 18f);
        MonsterLootSync.notePosition(session, packet3EEC(2001, coord, 5f, coord));
      }
      session.scenePosition(new float[] {5000f, 5f, 5000f});
      MonsterLootSync.pickup(h.ctx, h.quests, session, pickupReq(serial));
      checkRejectedCode2(h.channel, serial, "洗白信号 + 0ms 18连发 0x3EEC 步进拾取");
      check(scalar(h.db, "SELECT gold FROM game_character WHERE id=11") == 100L, "金币增量必须为 0");
      check(scalar(h.db, "SELECT count(*) FROM monster_ground_loot WHERE state='GROUND'") == 1L,
          "地面掉落不得被删除");
      System.out.println("  [OK] Case 2: 违规锁存与 0ms 18连发 0x3EEC 步进拦截通过");
    } finally {
      if (session != null) {
        FairPlayReportBridge.clear(session);
      }
      MonsterLootSync.resetClockForTest();
    }
  }

  private static void verifyTokenBucketExhaustionLatchesAndRecovers(Path dir) throws Exception {
    AtomicLong clock = new AtomicLong(System.currentTimeMillis());
    MonsterLootSync.setClockForTest(clock::get);
    try (Harness h = Harness.create(dir, "case2b.db")) {
      var farDrops = persistGoldDropAt(h.db, 11L, "run-c2b", "sec1", 5003, 5000f, 5f, 5000f, 500L);
      var nearDrops = persistGoldDropAt(h.db, 11L, "run-c2b", "sec1", 5004, 120f, 5f, 120f, 60L);
      int farSerial = farDrops.get(0).serial();
      int nearSerial = nearDrops.get(0).serial();

      Session s = newSession("anti-vac-case2b", h.channel, 11, 2002, "run-c2b", "St1", "sec1");
      s.markLootActorSent(farSerial);
      s.markLootActorSent(nearSerial);
      s.scenePosition(new float[] {100f, 5f, 100f});
      MonsterLootSync.notePosition(s, packetA8B2(2002, 100f, 5f, 100f));

      // 0 ms 连发 18 次合法通道 0xA8B2 步进包，应迅速耗尽令牌桶并锁存违规窗口。
      for (int step = 1; step <= 18; step++) {
        float coord = 100f + (4900f * step / 18f);
        MonsterLootSync.notePosition(s, packetA8B2(2002, coord, 5f, coord));
      }
      s.scenePosition(new float[] {5000f, 5f, 5000f});
      MonsterLootSync.pickup(h.ctx, h.quests, s, pickupReq(farSerial));
      checkRejectedCode2(h.channel, farSerial, "0ms 18连发 0xA8B2 令牌桶耗尽");

      // 冷却窗口内（+1500 ms）即使回到原位也应被锁存拒绝。
      clock.addAndGet(1500L);
      s.scenePosition(new float[] {120f, 5f, 120f});
      MonsterLootSync.pickup(h.ctx, h.quests, s, pickupReq(nearSerial));
      checkRejectedCode2(h.channel, nearSerial, "违规锁存冷却期内拾取");

      // 超过 3000 ms 冷却窗口后，近距离合法拾取恢复。
      clock.addAndGet(2000L);
      MonsterLootSync.pickup(h.ctx, h.quests, s, pickupReq(nearSerial));
      List<Integer> opcodes = drainOpcodes(h.channel);
      check(opcodes.contains(51373) && opcodes.contains(63424),
          "冷却期满后近距拾取应成功，收到 " + opcodes);
      check(scalar(h.db, "SELECT gold FROM game_character WHERE id=11") == 160L, "近距拾取金币应入账");
      System.out.println("  [OK] Case 2b: 0ms 0xA8B2 令牌桶耗尽锁存 3000ms 并在期满后恢复");
    } finally {
      MonsterLootSync.resetClockForTest();
    }
  }

  private static void verifyLegitimatePullAndTimedWalkPickup(Path dir) throws Exception {
    AtomicLong clock = new AtomicLong(System.currentTimeMillis());
    MonsterLootSync.setClockForTest(clock::get);
    try (Harness h = Harness.create(dir, "case3.db")) {
      Session s = newSession("anti-vac-case3", h.channel, 11, 3001, "run-c3", "St1", "sec1");
      s.scenePosition(new float[] {100f, 5f, 100f});
      s.questNpc(6001, "Mob1");

      MonsterLootSync.noteSpawn(h.ctx, s, waveSpawnPacket(6001, 300f, 300f));
      MonsterLootSync.notePosition(s, packetA8B2(6001, 550f, 5f, 300f));
      MonsterLootSync.notePosition(s, packetA8B2(6001, 800f, 5f, 320f));
      s.noteQuestDeath(6001);
      MonsterLootSync.drain(h.ctx, s);
      drainOpcodes(h.channel);

      List<MonsterLootDao.Ground> drops = new MonsterLootDao(h.db).ground(11L, "run-c3", "sec1");
      check(!drops.isEmpty(), "合法击杀后应生成掉落");
      for (MonsterLootDao.Ground drop : drops) {
        check(drop.x() == 800f && drop.y() == 5f && drop.z() == 320f,
            "合法拉怪掉落应生成于最新受检坐标 (800,5,320)");
      }

      MonsterLootSync.notePosition(s, packetA8B2(3001, 100f, 5f, 100f));
      clock.addAndGet(400L);
      MonsterLootSync.notePosition(s, packetA8B2(3001, 450f, 5f, 210f));
      clock.addAndGet(400L);
      MonsterLootSync.notePosition(s, packetA8B2(3001, 780f, 5f, 320f));
      s.scenePosition(new float[] {780f, 5f, 320f});

      for (MonsterLootDao.Ground drop : drops) {
        MonsterLootSync.pickup(h.ctx, h.quests, s, pickupReq(drop.serial()));
        List<Integer> opcodes = drainOpcodes(h.channel);
        check(opcodes.contains(51373) && opcodes.contains(63424),
            "合法移动拾取应返回成功并移除地面物，收到 " + opcodes);
      }
      check(scalar(h.db, "SELECT count(*) FROM monster_ground_loot WHERE state='PICKED'") == drops.size(),
          "所有合法掉落应转为 PICKED");
      check(scalar(h.db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=11") >= 1L,
          "合法拾取物品应入账背包");
      System.out.println("  [OK] Case 3: 合法拉怪与定时移动拾取正常通过");
    } finally {
      MonsterLootSync.resetClockForTest();
    }
  }

  private static final class Harness implements AutoCloseable {
    final Database db;
    final EmbeddedChannel channel;
    final GameContext ctx;
    final QuestSync quests;

    private Harness(Database db, EmbeddedChannel channel, GameContext ctx, QuestSync quests) {
      this.db = db;
      this.channel = channel;
      this.ctx = ctx;
      this.quests = quests;
    }

    static Harness create(Path dir, String dbName) throws Exception {
      Files.createDirectories(dir);
      Path dbPath = dir.resolve(dbName);
      Path resDir = Files.createDirectories(dir.resolve("res"));
      Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
      EmbeddedChannel channel = new EmbeddedChannel();
      seedSchema(db);
      NpcClassifier.bindDatabase(db);
      ServerConfig config = new ServerConfig(
          "127.0.0.1", 23333, 23332, 23331,
          dbPath.toString(), resDir.toString(), ServerConfig.FrameMode.FRAMED, 4096,
          "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
          false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
          SoloBalance.VANILLA);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      GameContext ctx = ctor.newInstance(config, db);
      return new Harness(db, channel, ctx, new QuestSync(ctx));
    }

    @Override
    public void close() {
      channel.finishAndReleaseAll();
      ctx.close();
    }
  }

  private static Session newSession(
      String id, EmbeddedChannel channel, int charId, int playerSerial,
      String runId, String stage, String sector) {
    Session s = new Session(id, channel, Stage.GAME);
    s.characterId(charId);
    s.playerSerial(playerSerial);
    s.villageEntry(false);
    s.dungeonRunId(runId);
    s.currentStage(stage);
    s.combatSector(sector);
    s.combatPlayerHp(100.0);
    return s;
  }

  private static List<MonsterLootDao.Ground> persistGoldDropAt(
      Database db, long charId, String runId, String sector, int npcSerial,
      float x, float y, float z, long gold) throws Exception {
    try (Connection conn = db.open()) {
      try (var ps = conn.prepareStatement(
          "INSERT INTO monster_loot_death(character_id,run_id,sector_id,npc_serial,npc_id)"
              + " VALUES(?,?,?,?,?)")) {
        ps.setLong(1, charId);
        ps.setString(2, runId);
        ps.setString(3, sector);
        ps.setInt(4, npcSerial);
        ps.setString(5, "Mob1");
        ps.executeUpdate();
      }
      int nextRunSerial = (int) scalar(db,
          "SELECT COALESCE(MAX(run_serial),0) + 1 FROM monster_ground_loot"
              + " WHERE character_id=" + charId + " AND run_id='" + runId + "'");
      try (var ps = conn.prepareStatement(
          "INSERT INTO monster_ground_loot(character_id,run_id,sector_id,npc_serial,ordinal,"
              + "run_serial,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level,state)"
              + " VALUES(?,?,?,?,0,?,'Gold',1,?,'LOW','',?,?,?,0,0,'GROUND')")) {
        ps.setLong(1, charId);
        ps.setString(2, runId);
        ps.setString(3, sector);
        ps.setInt(4, npcSerial);
        ps.setInt(5, nextRunSerial);
        ps.setLong(6, gold);
        ps.setFloat(7, x);
        ps.setFloat(8, y);
        ps.setFloat(9, z);
        ps.executeUpdate();
      }
    }
    return new MonsterLootDao(db).ground(charId, runId, sector).stream()
        .filter(drop -> drop.npcSerial() == npcSerial)
        .toList();
  }

  private static byte[] pickupReq(int serial) {
    return new PacketWriter().u32(serial).toByteArray();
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
    w.u32(Float.floatToRawIntBits(x)).u32(Float.floatToRawIntBits(z));
    return new Packet(27988, w.toByteArray());
  }

  private static Packet packetA8B2(int serial, float x, float y, float z) {
    PacketWriter w = new PacketWriter();
    w.u32(serial)
        .u32(Float.floatToRawIntBits(x))
        .u32(Float.floatToRawIntBits(y))
        .u32(Float.floatToRawIntBits(z))
        .u32(0);
    return new Packet(43186, w.toByteArray());
  }

  private static Packet packet1E82(int serial, float x, float y, float z) {
    PacketWriter w = new PacketWriter();
    w.u16(OpcodeHash.hash16("SyncList")).u16(52878).u32(1).u32(serial)
        .u16(OpcodeHash.hash16("item_second_0")).u16(5073)
        .u32(Float.floatToRawIntBits(x))
        .u32(Float.floatToRawIntBits(y))
        .u32(Float.floatToRawIntBits(z));
    for (int i = 0; i < 5; i++) {
      w.u32(Float.floatToRawIntBits(0f));
    }
    w.u8(0).u8(0);
    return new Packet(7810, w.toByteArray());
  }

  private static Packet packet3EEC(int serial, float x, float y, float z) {
    PacketWriter w = new PacketWriter();
    w.u32(serial).u32(0).u32(0).u8(0)
        .u32(Float.floatToRawIntBits(x))
        .u32(Float.floatToRawIntBits(y))
        .u32(Float.floatToRawIntBits(z))
        .u16(0).u16(0).u16(0).u16(0)
        .u32(Float.floatToRawIntBits(0f)).u32(0).u32(0).u32(Float.floatToRawIntBits(0f))
        .u8(0).u32(0).u16(0).u8(0);
    return new Packet(16108, w.toByteArray());
  }

  private static void checkRejectedCode2(EmbeddedChannel channel, int serial, String label) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    byte[] resultBody = null;
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      resultBody = parseFrames(buf, opcodes, resultBody);
    }
    check(opcodes.equals(List.of(51373)), label + " 应仅发送 51373，实际收到 " + opcodes);
    check(Arrays.equals(resultBody, GroundLootCodec.result(serial, 2)),
        label + " 必须返回拒绝码 2");
  }

  private static byte[] parseFrames(ByteBuf buf, List<Integer> opcodes, byte[] prevResult) {
    byte[] resultBody = prevResult;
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
    return resultBody;
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        parseFrames(buf, opcodes, null);
      }
    }
    return opcodes;
  }

  private static void seedSchema(Database db) throws Exception {
    String npcXml = "<item><Rank value=\"NORMAL\"/><ClassType value=\"WARRIOR\"/><Level value=\"10\"/>"
        + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"BY_NPC_ITEM_LIST\"/>"
        + "<ItemDropCount value=\"1\"/><DropNothingProbability value=\"0\"/><Items>"
        + "<item><Id value=\"TestGem\"/><Probability value=\"100\"/></item></Items></ItemDropInfo></item>";
    db.applySchema();
    exec(db,
        "INSERT INTO account(id,login,password_hash) VALUES(1,'loot_anti_vac','x')",
        "INSERT INTO game_character(id,account_id,slot_index,name,gold) VALUES(11,1,0,'anti_vac',100)",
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

  private static void exec(Database db, String... statements) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.execute(sql);
      }
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement(); var rows = stmt.executeQuery(sql)) {
      check(rows.next(), "缺少标量结果: " + sql);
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
          // 清理临时目录失败不影响测试结论。
        }
      });
    }
  }
}
