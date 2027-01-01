// 【模块职责】验证 StageSectorRouter 0x75AA/0xD753 接入 StagePortals 统一门距校验后的拦截与放行行为。
// 【上游入口与下游输出】通过 EmbeddedChannel 驱动真实 StageSectorRouter，使用独立临时 SQLite 与最小 Stage XML。
// 【线程模型与不变量】无头单线程回放，不依赖外部私有资源包或生产数据库，结束时彻底清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整门距容差或路由守卫时同步更新本回归测试并运行验证。
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StagePortals;
import org.jfzr.world.stage.StageWaveRuntime;

public final class StageSectorGateReachRegression {
  private static final String STAGE = "GateReachStage01";
  private static final String DB_ONLY_STAGE = "DbFallbackVillage01";
  private static final String SECTOR_1 = "Sector01";
  private static final String SECTOR_2 = "Sector02";
  private static final String GATE = "WarpGate01";
  private static final int OP_STEP_IN = 0x75AA;
  private static final int OP_STEP_IN_REPLY = 25479;
  private static final int OP_CHANGE_SECTOR = 0xD753;

  private static int checks;

  private StageSectorGateReachRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.extraSwitchFrames", "false");
    Path root = Files.createTempDirectory("gate-reach-router-");
    Path resources = root.resolve("res");
    Path dbPath = root.resolve("test.db");
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    Database db = null;
    try {
      writeResources(resources);
      db = new Database(dbPath.toString(), SoloBalance.VANILLA);
      seedDb(db);
      ServerConfig config = new ServerConfig(
          "127.0.0.1", 23333, 23332, 23331,
          dbPath.toString(), resources.toString(), ServerConfig.FrameMode.FRAMED, 4096,
          "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
          false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
          SoloBalance.VANILLA);
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);
      Session session = createSession(ctx, channel);

      verifyRemoteWarpRejectedAndNearAccepted(ctx, handler, session, channel);
      verifyDbFallbackPreserved(handler, session, channel);
      System.out.println("PASS StageSectorGateReachRegression checks=" + checks);
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(root);
    }
  }

  private static void verifyRemoteWarpRejectedAndNearAccepted(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel)
      throws Exception {
    session.currentStage(STAGE);
    session.combatSector(SECTOR_1);
    session.dungeonRunId("run-gate-reach-1");
    session.villageEntry(false);
    session.clearedSectors().add(STAGE + "/" + SECTOR_1);
    setSectorCleared(session.stageRoom().combat(), session.playerSerial(), true);
    runOnLoop(channel, () -> {
      session.stageRoom().waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
      var passage = session.stageRoom().waves()
          .passage(session, session.stageRoom().combat(), STAGE, SECTOR_1);
      check(passage == StageWaveRuntime.Passage.READY,
          "precondition: cleared sector must have Passage.READY, got " + passage);
    });

    // 1. Cleared sector at spawn (0, 0, 0) far from gate (40, 0): both 0x75AA(stepIn=true) and 0xD753 rejected.
    session.scenePosition(new float[] {0.0F, 0.0F, 0.0F});
    runOnLoop(channel, () -> StageSectorRouter.onStepInWarpGate(
        handler, session, stepInPacket("ReachHero", true, GATE)));
    check(!drainOpcodes(channel).contains(OP_STEP_IN_REPLY),
        "remote 0x75AA stepIn=true from spawn must be rejected");
    check(StageSectorRouter.activeWarpGateState(1L, STAGE, SECTOR_1) == null,
        "remote 0x75AA must not persist StageWarpPresence");

    runOnLoop(channel, () -> StageSectorRouter.onChangeSector(
        handler, session, changeSectorPacket(GATE)));
    check(SECTOR_1.equals(session.combatSector()) && session.pendingSectorName() == null,
        "remote 0xD753 from spawn must be rejected without sector switch");
    drainOpcodes(channel);

    // 2. Uninitialized scenePosition (null) also rejected when static StageGraph geometry exists.
    session.scenePosition(null);
    runOnLoop(channel, () -> StageSectorRouter.onStepInWarpGate(
        handler, session, stepInPacket("ReachHero", true, GATE)));
    check(!drainOpcodes(channel).contains(OP_STEP_IN_REPLY),
        "null scenePosition 0x75AA stepIn=true must be rejected");
    runOnLoop(channel, () -> StageSectorRouter.onChangeSector(
        handler, session, changeSectorPacket(GATE)));
    check(SECTOR_1.equals(session.combatSector()) && session.pendingSectorName() == null,
        "null scenePosition 0xD753 must be rejected");
    drainOpcodes(channel);

    // 3. Move near gate (38, 0, 0) within radius(2.0) + DEFAULT_GATE_REACH_TOLERANCE(4.5): 0x75AA succeeds.
    session.scenePosition(new float[] {38.0F, 0.0F, 0.0F});
    runOnLoop(channel, () -> StageSectorRouter.onStepInWarpGate(
        handler, session, stepInPacket("ReachHero", true, GATE)));
    check(drainOpcodes(channel).contains(OP_STEP_IN_REPLY),
        "near-gate 0x75AA stepIn=true must succeed");
    var active = StageSectorRouter.activeWarpGateState(1L, STAGE, SECTOR_1);
    check(active != null && GATE.equals(active.gateId()) && active.stepIn(),
        "near-gate 0x75AA stepIn=true must persist active StageWarpPresence");

    // 4. Move far away (0, 0, 0) and send stepIn=false exit notification: must NOT be rejected.
    session.scenePosition(new float[] {0.0F, 0.0F, 0.0F});
    runOnLoop(channel, () -> StageSectorRouter.onStepInWarpGate(
        handler, session, stepInPacket("ReachHero", false, GATE)));
    check(drainOpcodes(channel).contains(OP_STEP_IN_REPLY),
        "far-away 0x75AA stepIn=false exit notification must not be rejected");
    check(StageSectorRouter.activeWarpGateState(1L, STAGE, SECTOR_1) == null,
        "far-away 0x75AA stepIn=false must clear active StageWarpPresence");

    // 5. Move within tolerance edge (40 - (2.0 + DEFAULT_GATE_REACH_TOLERANCE - 0.1)) and send 0xD753: succeeds.
    float edgeX = (float) (40.0 - (StagePortals.DEFAULT_GATE_RADIUS + StagePortals.DEFAULT_GATE_REACH_TOLERANCE - 0.1));
    session.scenePosition(new float[] {edgeX, 0.0F, 0.0F});
    runOnLoop(channel, () -> StageSectorRouter.onChangeSector(
        handler, session, changeSectorPacket(GATE)));
    check(SECTOR_2.equals(session.combatSector()) && SECTOR_2.equals(session.pendingSectorName()),
        "near-gate 0xD753 must transition to Sector02");
    drainOpcodes(channel);
  }

  private static void verifyDbFallbackPreserved(
      GameHandler handler, Session session, EmbeddedChannel channel) {
    session.currentStage(DB_ONLY_STAGE);
    session.combatSector(SECTOR_1);
    session.villageEntry(true);
    session.scenePosition(new float[] {999.0F, 0.0F, 999.0F});
    StageSectorRouter.onStepInWarpGate(handler, session, stepInPacket("ReachHero", true, GATE));
    check(drainOpcodes(channel).contains(OP_STEP_IN_REPLY),
        "DB-only fallback stage without StageGraph geometry must remain allowed");
  }

  private static Packet stepInPacket(String player, boolean stepIn, String gate) {
    byte[] body = new PacketWriter()
        .bytes(RoleListBuilder.wstr(player))
        .u8(stepIn ? 1 : 0)
        .bytes(RoleListBuilder.wstr(gate))
        .toByteArray();
    return new Packet(OP_STEP_IN, body);
  }

  private static Packet changeSectorPacket(String gateId) {
    byte[] utf16 = (gateId + "\0").getBytes(StandardCharsets.UTF_16LE);
    int units = gateId.length() + 1;
    byte[] body = new byte[2 + utf16.length + 3];
    body[0] = (byte) (units & 0xFF);
    body[1] = (byte) ((units >>> 8) & 0xFF);
    System.arraycopy(utf16, 0, body, 2, utf16.length);
    body[body.length - 3] = (byte) 40;
    int crc = computeNativeChecksum(OP_CHANGE_SECTOR, body);
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    Packet pkt = new Packet(OP_CHANGE_SECTOR, body);
    check(gateId.equals(StagePortals.requestedGate(pkt)),
        "changeSectorPacket must decode via StagePortals.requestedGate");
    return pkt;
  }

  private static int computeNativeChecksum(int opcode, byte[] body) {
    int[] table = new int[256];
    for (int i = 0; i < 256; i++) {
      int v = i << 8;
      for (int b = 0; b < 8; b++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = v;
    }
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    int[] hdr = {total, total >>> 8, stream, stream >>> 8, opcode, opcode >>> 8};
    for (int h : hdr) {
      crc = ((crc << 8) & 0xFFFF) ^ table[(crc >>> 8) ^ (h & 0xFF)];
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = ((crc << 8) & 0xFFFF) ^ table[(crc >>> 8) ^ (body[i] & 0xFF)];
    }
    return crc;
  }

  private static Session createSession(GameContext ctx, EmbeddedChannel channel) {
    Session s = new Session("gate-reach-test", channel, Stage.GAME);
    s.account("reachuser");
    s.accountId(1L);
    s.characterId(1);
    s.playerSerial(1001);
    s.dungeonDifficulty(1);
    ctx.sessions().add(s);
    ctx.sessions().claimAccountOwnership(s);
    return s;
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void writeResources(Path res) throws Exception {
    Path formulaSrc = Path.of("../resource-minimal/Common/Script/Formula").toAbsolutePath().normalize();
    if (!Files.isDirectory(formulaSrc)) {
      formulaSrc = Path.of("resource-minimal/Common/Script/Formula").toAbsolutePath().normalize();
    }
    if (Files.isDirectory(formulaSrc)) {
      Path formulaDst = res.resolve("Common/Script/Formula");
      Files.createDirectories(formulaDst);
      try (var stream = Files.list(formulaSrc)) {
        for (Path f : stream.toList()) {
          if (Files.isRegularFile(f)) {
            Files.copy(f, formulaDst.resolve(f.getFileName()));
          }
        }
      }
    }
    Path stageDir = res.resolve("Common/Database/Stage");
    Files.createDirectories(stageDir);
    String xml = """
        <?xml version="1.0" encoding="utf-8"?>
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="GateReachStage01"/>
          <StageType value="Normal"/>
          <StartingSectorId value="Sector01"/>
          <StartingPosition value="(0,0)"/>
          <Level value="1"/>
          <Sectors>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector01"/><SectorPath value="/Test/S1"/><SectorCenterPosition value="(0,0,0)"/>
              <WarpGates>
                <item><Id value="WarpGate01"/><Position value="(40,0)"/><Direction value="(0,0,1)"/><Radius value="2.0"/></item>
              </WarpGates>
            </item>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector02"/><SectorPath value="/Test/S2"/><SectorCenterPosition value="(50,0,0)"/>
              <IsBossSector value="true"/>
              <WarpGates>
                <item><Id value="WarpGate01"/><Position value="(50,0)"/><Direction value="(0,0,1)"/><Radius value="2.0"/></item>
              </WarpGates>
              <PopInfos>
                <item type="Apple::Sdb::SectorInfo::PopInfo">
                  <NpcId value="TestMob"/><Position value="(52,0)"/><Direction value="(0,0,1)"/>
                </item>
              </PopInfos>
            </item>
          </Sectors>
          <WarpGateLinkInfos>
            <item><Warpgates>
              <item><StageId value="GateReachStage01"/><SectorId value="Sector01"/><WarpGateId value="WarpGate01"/></item>
              <item><StageId value="GateReachStage01"/><SectorId value="Sector02"/><WarpGateId value="WarpGate01"/></item>
            </Warpgates></item>
          </WarpGateLinkInfos>
        </item></Stage></allm>
        """;
    Files.writeString(stageDir.resolve("GateReachStage01.xml"), xml, StandardCharsets.UTF_8);
  }

  private static void seedDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
      for (String col : List.of(
          "revive_stone INTEGER NOT NULL DEFAULT 0",
          "revive_stone_daily INTEGER NOT NULL DEFAULT 0",
          "revive_daily_date TEXT",
          "revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
          "daily_time TEXT")) {
        s.execute("ALTER TABLE game_character ADD COLUMN " + col);
      }
      s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT, DefaultActionId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfosType(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS PopGroupInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS SectorSpecificEventInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Condition_SpecificConditionType TEXT, Condition_MonsterCount TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_frame_segment(stage_id TEXT, kind TEXT, lo INTEGER, hi INTEGER, PRIMARY KEY(stage_id, kind))");
      s.execute("CREATE TABLE IF NOT EXISTS sector_frame_segment(stage_id TEXT, sector_id TEXT, kind TEXT, lo INTEGER, hi INTEGER, PRIMARY KEY(stage_id, sector_id, kind))");
      s.execute("CREATE TABLE IF NOT EXISTS protocol_frame_sequence(name TEXT, ordinal INTEGER, frame_index INTEGER, PRIMARY KEY(name, ordinal))");
      s.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL, source TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP, instance_id INTEGER, PRIMARY KEY(character_id, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0, item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, item_row_id INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, durability REAL NOT NULL DEFAULT 100, grade TEXT NOT NULL DEFAULT 'NORMAL', option_choice TEXT NOT NULL DEFAULT '')");
      s.execute("CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, BaseStatusId TEXT, DefaultStage TEXT, DefaultQuest TEXT, Scale TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, NpcId TEXT, Position TEXT, Direction TEXT, Scale TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Visible TEXT, QuestId TEXT, QuestType TEXT, MinimumDifficulty TEXT, NpcId TEXT, Position TEXT, Direction TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, membership_expire TEXT, vip_point INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value REAL)");

      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('warp_spawn_margin','1.0')");
      s.execute("INSERT OR IGNORE INTO role_protocol_scene_rule VALUES('scale_x','1.0'),('scale_y','1.0'),('scale_z','1.0'),('object_type','1'),('collision_group','1'),('team','PLAYER'),('direction_x','0.0'),('direction_y','0.0'),('direction_z','1.0')");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test')");
      s.execute("INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType) VALUES(1,'WARRIOR','1')");
      s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'reachuser','x',0,0)");
      s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'ReachHero',1,1,0,0)");
      s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'" + DB_ONLY_STAGE + "')");

      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'" + STAGE + "','Normal','" + SECTOR_1 + "','(0,0)','(0,0,4,4)','0','0','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'" + DB_ONLY_STAGE + "','VILLAGE','" + SECTOR_1 + "','(0,0)','(0,0,4,4)','0','0','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','" + SECTOR_1 + "','(0,0,0)','/Test/S1','false')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','1','1','" + SECTOR_2 + "','(50,0,0)','/Test/S2','true')");
      s.execute("INSERT OR IGNORE INTO PopInfo VALUES(1,'Sector','2','Apple::Sdb::Sector','0','TestMob','(52,0)','(0,0,1)','','','')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(3,'StageInfo','2','0','" + SECTOR_1 + "','(0,0,0)','/Test/V1','false')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(1,'Sector','3','0','" + GATE + "','(0,0)','(0,0,1)','" + DB_ONLY_STAGE + "','" + SECTOR_1 + "','" + GATE + "')");
    }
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
        for (int offset = 0; offset + 6 <= bytes.length; ) {
          int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
          if (length < 6 || length > bytes.length - offset) {
            break;
          }
          opcodes.add((bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8));
          offset += length;
        }
      } finally {
        buf.release();
      }
    }
    return opcodes;
  }

  private static void runOnLoop(EmbeddedChannel channel, Runnable task) {
    Throwable[] error = new Throwable[1];
    channel.eventLoop().execute(() -> {
      try {
        task.run();
      } catch (Throwable t) {
        error[0] = t;
      }
    });
    channel.runPendingTasks();
    if (error[0] instanceof RuntimeException re) {
      throw re;
    }
    if (error[0] instanceof Error err) {
      throw err;
    }
    if (error[0] != null) {
      throw new RuntimeException(error[0]);
    }
  }

  private static void setSectorCleared(StageCombatState combat, int playerSerial, boolean value)
      throws Exception {
    Field playerField = StageCombatState.class.getDeclaredField("playerSerial");
    playerField.setAccessible(true);
    playerField.setInt(combat, playerSerial);
    Field sectorsField = StageCombatState.class.getDeclaredField("sectors");
    sectorsField.setAccessible(true);
    Object sectors = sectorsField.get(combat);
    Field clearedField = sectors.getClass().getDeclaredField("cleared");
    clearedField.setAccessible(true);
    clearedField.setBoolean(sectors, value);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    checks++;
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
