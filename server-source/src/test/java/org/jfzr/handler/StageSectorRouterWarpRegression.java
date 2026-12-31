// 【模块职责】无头验证同副本切扇区与混沌塔换层后 FairPlayReportBridge.recordWarp 重锚及掉落立即拾取。
// 【上游入口与下游输出】通过 EmbeddedChannel 驱动 StageSectorRouter、FairPlayReportBridge 与 MonsterLootSync；使用隔离临时 SQLite。
// 【线程模型与不变量】单 JVM 隔离临时目录；同 StageRoom 共享物理世界时过门立即合法移动与拾取，伪造瞬移仍判 DISCONTINUITY。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 StageSectorRouter 传送或 FairPlay 重锚逻辑后复跑本测试核对 4 组场景。

package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.ChaosTower;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.game.GameContext;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.QuestSync;
import org.jfzr.game.StageSegmentSynthesizer;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageSectorRouterWarpRegression {
  private static final String OWNER = "sector-warp-owner";
  private static final String STAGE_ID = "Ep04Stage02";
  private static final String SECTOR_A = "Sector01";
  private static final String SECTOR_B = "Sector02";

  private StageSectorRouterWarpRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.extraSwitchFrames", "false");
    Path scratch = Files.createTempDirectory("sector-router-warp-");
    Path dbPath = scratch.resolve("fixture.db");
    Path resDir = Files.createDirectories(scratch.resolve("res"));
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedDatabase(db);
      ctx = newGameContext(dbPath, resDir, db);
      GameHandler handler = new GameHandler(ctx);
      QuestSync quests = new QuestSync(ctx);
      CharacterDao.Character role = createCharacter(ctx, 0, "WarpHero", 20);

      verifyLinkedSectorWarpPickupAndTeleportBlock(db, ctx, handler, quests, role);
      verifyTowerFloorAdvanceReanchorsBaseline(db, handler, role);
      verifyInvalidSpawnDoesNotMutatePose(db, handler, role);
      System.out.println("PASS: StageSectorRouterWarpRegression all checks passed");
    } finally {
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTree(scratch);
    }
  }

  private static void verifyLinkedSectorWarpPickupAndTeleportBlock(
      Database db, GameContext ctx, GameHandler handler, QuestSync quests,
      CharacterDao.Character role) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = bindDungeonSession(role, channel, SECTOR_A, "run-sector-warp");
    try {
      ServerPhysicsWorld worldBefore = session.stageRoom().combat().physics();

      session.scenePosition(new float[] {100f, 5f, 100f});
      Signal initSig = FairPlayReportBridge.checkPosition(db, session, new float[] {100f, 5f, 100f}, 1000L);
      need(initSig == Signal.OK, "initial sector A sync must be OK, got " + initSig);

      var destB = new StageInfoDao.Destination(STAGE_ID, SECTOR_B, "WarpGateB");
      var planB = new StageSegmentSynthesizer.TransferPlan(0, 0, 1, 0, 0, false);
      StageSectorRouter.enterLinkedSector(handler, session, STAGE_ID, SECTOR_A, "WarpGateB", destB, planB);
      drainOpcodes(channel);

      need(session.stageRoom().combat().physics() == worldBefore,
          "same StageRoom must reuse ServerPhysicsWorld instance");
      float[] warped = session.scenePosition();
      need(warped != null && warped[0] >= 4900f && warped[2] >= 4900f,
          "enterLinkedSector must update scenePosition to far sector B spawn, got "
              + java.util.Arrays.toString(warped));

      int lootBSerial = insertGroundGold(
          db, role.id(), "run-sector-warp", SECTOR_B, 1, warped[0] + 20f, warped[1], warped[2] + 10f, 80L);
      int farLootSerial = insertGroundGold(
          db, role.id(), "run-sector-warp", SECTOR_B, 2, warped[0] + 4500f, warped[1], warped[2], 500L);

      float[] legitMove = new float[] {warped[0] + 20f, warped[1], warped[2] + 10f};
      Signal postWarpSig = FairPlayReportBridge.checkPosition(db, session, legitMove, 1050L);
      need(postWarpSig == Signal.OK, "first legit 0xA8B2 after sector warp must be OK, got " + postWarpSig);
      need(!FairPlayReportBridge.hasActiveMovementViolation(session, System.currentTimeMillis(), 3000L),
          "sector warp must not trigger 3s movement violation cooldown");

      session.markLootActorSent(lootBSerial);
      MonsterLootSync.notePosition(
          session, positionPacketA8B2(session.playerSerial(), legitMove[0], legitMove[1], legitMove[2]));
      session.scenePosition(legitMove);
      MonsterLootSync.pickup(ctx, quests, session, new PacketWriter().u32(lootBSerial).toByteArray());
      List<Integer> okOps = drainOpcodes(channel);
      need(okOps.contains(51373) && okOps.contains(63424),
          "legit pickup after sector warp must succeed immediately, got " + okOps);
      need(scalar(db, "SELECT gold FROM game_character WHERE id=" + role.id()) == 180L,
          "legit pickup must grant 80 gold");
      need(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE run_serial=1 AND state='PICKED'") == 1L,
          "sector B drop must become PICKED");

      verifyPostWarpTeleportBlocked(db, ctx, quests, session, channel, warped, farLootSerial);
      System.out.println("  [OK] Case 1&2: enterLinkedSector re-anchors FairPlay, immediate pickup succeeds, post-warp teleport blocked");
    } finally {
      FairPlayReportBridge.clear(session);
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyPostWarpTeleportBlocked(
      Database db, GameContext ctx, QuestSync quests, Session session,
      EmbeddedChannel channel, float[] warped, int farLootSerial) throws Exception {
    float[] forgedTeleport = new float[] {warped[0] + 4500f, warped[1], warped[2]};
    Signal cheatSig = FairPlayReportBridge.checkPosition(db, session, forgedTeleport, 1100L);
    need(cheatSig.kind() == Signal.Kind.DISCONTINUITY,
        "forged teleport after sector warp must trigger DISCONTINUITY, got " + cheatSig);
    need(FairPlayReportBridge.hasActiveMovementViolation(session, System.currentTimeMillis(), 3000L),
        "forged teleport must activate movement violation cooldown");

    session.markLootActorSent(farLootSerial);
    session.scenePosition(forgedTeleport);
    MonsterLootSync.pickup(ctx, quests, session, new PacketWriter().u32(farLootSerial).toByteArray());
    List<Integer> rejectOps = drainOpcodes(channel);
    need(rejectOps.contains(51373) && !rejectOps.contains(63424),
        "forged teleport pickup must be rejected, got " + rejectOps);
    need(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE run_serial=2 AND state='GROUND'") == 1L,
        "forged teleport drop must remain GROUND");
  }

  private static void verifyTowerFloorAdvanceReanchorsBaseline(
      Database db, GameHandler handler, CharacterDao.Character role) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = bindDungeonSession(role, channel, SECTOR_A, "run-tower-warp");
    try {
      ChaosTower tower = buildTwoFloorTower(new float[] {100f, 5f, 100f}, new float[] {4200f, 5f, 3800f});
      StageCombatState combat = session.stageRoom().combat();
      combat.tower(tower);
      Field sectorsField = StageCombatState.class.getDeclaredField("sectors");
      sectorsField.setAccessible(true);
      Object sectors = sectorsField.get(combat);
      Field clearedField = sectors.getClass().getDeclaredField("cleared");
      clearedField.setAccessible(true);
      clearedField.setBoolean(sectors, true);
      ServerPhysicsWorld worldBefore = combat.physics();

      session.scenePosition(new float[] {100f, 5f, 100f});
      Signal initSig = FairPlayReportBridge.checkPosition(db, session, new float[] {100f, 5f, 100f}, 2000L);
      need(initSig == Signal.OK, "initial tower floor 1 sync must be OK");

      Method advanceTower = StageSectorRouter.class.getDeclaredMethod(
          "advanceTower", GameHandler.class, Session.class, StageCombatState.class,
          ChaosTower.class, String.class);
      advanceTower.setAccessible(true);
      advanceTower.invoke(null, handler, session, combat, tower, "TowerGate01");
      drainOpcodes(channel);

      need(combat.physics() == worldBefore, "tower floor advance must reuse ServerPhysicsWorld");
      float[] pos = session.scenePosition();
      need(pos != null && pos[0] == 4200f && pos[1] == 5f && pos[2] == 3800f,
          "advanceTower must update scenePosition to floor 2 center");

      Signal postTowerSig = FairPlayReportBridge.checkPosition(
          db, session, new float[] {4210f, 5f, 3810f}, 2050L);
      need(postTowerSig == Signal.OK,
          "first legit 0xA8B2 after tower floor advance must be OK, got " + postTowerSig);
      need(!FairPlayReportBridge.hasActiveMovementViolation(session, System.currentTimeMillis(), 3000L),
          "tower floor advance must not trigger movement violation cooldown");

      Signal cheatSig = FairPlayReportBridge.checkPosition(
          db, session, new float[] {8800f, 5f, 3810f}, 2100L);
      need(cheatSig.kind() == Signal.Kind.DISCONTINUITY,
          "forged teleport after tower floor advance must trigger DISCONTINUITY, got " + cheatSig);
      System.out.println("  [OK] Case 3: advanceTower re-anchors FairPlay & preserves teleport detection");
    } finally {
      FairPlayReportBridge.clear(session);
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyInvalidSpawnDoesNotMutatePose(
      Database db, GameHandler handler, CharacterDao.Character role) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = bindDungeonSession(role, channel, SECTOR_A, "run-invalid-spawn");
    try {
      session.scenePosition(new float[] {100f, 5f, 100f});
      need(FairPlayReportBridge.checkPosition(db, session, new float[] {100f, 5f, 100f}, 3000L) == Signal.OK,
          "initial pose sync must be OK");
      var missingDest = new StageInfoDao.Destination(STAGE_ID, SECTOR_B, "MissingGate");
      var planB = new StageSegmentSynthesizer.TransferPlan(0, 0, 1, 0, 0, false);
      boolean threw = false;
      try {
        StageSectorRouter.enterLinkedSector(
            handler, session, STAGE_ID, SECTOR_A, "MissingGate", missingDest, planB);
      } catch (IllegalStateException expected) {
        threw = true;
      }
      need(threw, "missing spawn geometry must fail before mutating pose");
      float[] pos = session.scenePosition();
      need(pos != null && pos[0] == 100f && pos[1] == 5f && pos[2] == 100f,
          "missing spawn geometry must leave scenePosition untouched");
      FairPlayReportBridge.recordWarp(session, new float[] {Float.NaN, 5f, 5000f});
      Signal jumpSig = FairPlayReportBridge.checkPosition(
          db, session, new float[] {5000f, 5f, 5000f}, 3050L);
      need(jumpSig.kind() == Signal.Kind.DISCONTINUITY,
          "non-finite recordWarp must not re-anchor baseline, got " + jumpSig);
      System.out.println("  [OK] Case 4: invalid/non-finite spawn leaves pose and FairPlay baseline intact");
    } finally {
      FairPlayReportBridge.clear(session);
      channel.finishAndReleaseAll();
    }
  }

  private static ChaosTower buildTwoFloorTower(float[] floor1Center, float[] floor2Center)
      throws Exception {
    Class<?> roomClass = Class.forName("org.jfzr.combat.ChaosTower$Room");
    Constructor<?> roomCtor = roomClass.getDeclaredConstructor(
        ChaosTower.Source.class, List.class, List.class, List.class, float[].class);
    roomCtor.setAccessible(true);
    var gate = new SdbSectorReader.Gate(0, "TowerGate01", "(0, 0)", "(0, 0, 1)", "100");
    Object room1 = roomCtor.newInstance(
        new ChaosTower.Source(STAGE_ID, SECTOR_A), List.of(), List.of(), List.of(gate), floor1Center);
    Object room2 = roomCtor.newInstance(
        new ChaosTower.Source(STAGE_ID, SECTOR_B), List.of(), List.of(), List.of(), floor2Center);

    var floorRule = new ChaosTower.Floor(1.0, 1.0, 0.0, "");
    var plan = new ChaosTower.Plan(
        1, List.of(), Map.of(1, List.of(floorRule, floorRule)), null, Map.of());
    Constructor<ChaosTower> towerCtor = ChaosTower.class.getDeclaredConstructor(
        List.class, List.class, int.class, ChaosTower.Plan.class);
    towerCtor.setAccessible(true);
    ChaosTower tower = towerCtor.newInstance(
        List.of(floorRule, floorRule), List.of(room1, room2), 1, plan);
    Field delivered = ChaosTower.class.getDeclaredField("delivered");
    delivered.setAccessible(true);
    delivered.setBoolean(tower, true);
    return tower;
  }

  private static GameContext newGameContext(Path dbPath, Path resDir, Database db) throws Exception {
    var config = new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resDir.toString(), ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
    Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(
        ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static CharacterDao.Character createCharacter(
      GameContext ctx, int slot, String name, int level) throws Exception {
    var account = ctx.accounts().findOrCreate(OWNER, "");
    var role = ctx.characters().create(account.id(), slot, name, 27);
    try (Connection conn = ctx.database().open();
        var ps = conn.prepareStatement("UPDATE game_character SET level=?, gold=100 WHERE id=?")) {
      ps.setInt(1, level);
      ps.setLong(2, role.id());
      ps.executeUpdate();
    }
    return ctx.characters().findById(role.id());
  }

  private static Session bindDungeonSession(
      CharacterDao.Character role, EmbeddedChannel channel, String sector, String runId) {
    Session session = new Session("warp-reg-" + runId, channel, Stage.GAME);
    session.account(OWNER);
    session.accountId(role.accountId());
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(role.id()) + 1000);
    session.villageEntry(false);
    session.currentStage(STAGE_ID);
    session.combatSector(sector);
    session.dungeonDifficulty(0);
    session.dungeonRunId(runId);
    session.combatPlayerHp(100.0);
    return session;
  }

  private static int insertGroundGold(
      Database db, long charId, String runId, String sectorId, int runSerial,
      float x, float y, float z, long gold) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "INSERT INTO monster_ground_loot(character_id,run_id,sector_id,npc_serial,ordinal,"
                + "run_serial,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level,state)"
                + " VALUES(?,?,?,?,0,?,'Gold',1,?,'LOW','',?,?,?,0,0,'GROUND')")) {
      ps.setLong(1, charId);
      ps.setString(2, runId);
      ps.setString(3, sectorId);
      ps.setInt(4, 7000 + runSerial);
      ps.setInt(5, runSerial);
      ps.setLong(6, gold);
      ps.setFloat(7, x);
      ps.setFloat(8, y);
      ps.setFloat(9, z);
      ps.executeUpdate();
    }
    return MonsterLootDao.SERIAL_BASE + runSerial;
  }

  private static Packet positionPacketA8B2(int serial, float x, float y, float z) {
    return new Packet(43186, new PacketWriter()
        .u32(serial)
        .u32(Float.floatToRawIntBits(x))
        .u32(Float.floatToRawIntBits(y))
        .u32(Float.floatToRawIntBits(z))
        .u32(0)
        .toByteArray());
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    List<Integer> opcodes = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          int offset = 0;
          while (offset + FrameCodec.HEADER_LEN <= bytes.length) {
            int total = (bytes[offset] & 0xFF) | ((bytes[offset + 1] & 0xFF) << 8);
            if (total < FrameCodec.HEADER_LEN || offset + total > bytes.length) {
              break;
            }
            opcodes.add((bytes[offset + 4] & 0xFF) | ((bytes[offset + 5] & 0xFF) << 8));
            offset += total;
          }
        } finally {
          buf.release();
        }
      }
    }
    return opcodes;
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      runResourceSql(sql, "/gameplay_defaults.sql");
      sql.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
          + " ClassType INTEGER, EquipCategories TEXT, FirstStageId TEXT, DefaultQuest TEXT,"
          + " BaseStatusId TEXT, Scale TEXT)");
      sql.execute("INSERT OR REPLACE INTO ClassInfo VALUES(1,'F_WARRIOR',27,'','Ep01Village01','','','(1,1,1)')");
      sql.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
          + " MinimumLevelToGetLicense TEXT, EnterLevelRange TEXT, OpenAllDifficultiesByLevelUp TEXT)");
      sql.execute("INSERT OR REPLACE INTO StageInfo VALUES(1,'" + STAGE_ID + "','NORMAL','1','1~70','false')");
      sql.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, Id TEXT,"
          + " _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT,"
          + " SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      sql.execute("INSERT OR REPLACE INTO Sector VALUES(1,'" + SECTOR_A + "','StageInfo','1','0','(100,5,100)','','false')");
      sql.execute("INSERT OR REPLACE INTO Sector VALUES(2,'" + SECTOR_B + "','StageInfo','1','1','(5000,5,5000)','','false')");
      sql.execute("CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, Id TEXT,"
          + " Position TEXT, Direction TEXT, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
      sql.execute("INSERT OR REPLACE INTO WarpGate VALUES(1,'WarpGateB','(5000,5000)','(0,0,1)','Sector','2','0')");
      sql.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
          + " _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT,"
          + " Direction TEXT, LocationId TEXT, TeamId TEXT, DefaultActionId TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS PopGroupInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfosType(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
          + " _parent_row_id TEXT, _ordinal TEXT, Id TEXT, NpcId TEXT, Position TEXT, Direction TEXT, Scale TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
          + " _parent_row_id TEXT, _ordinal TEXT, Visible TEXT, QuestId TEXT, QuestType TEXT,"
          + " MinimumDifficulty TEXT, NpcId TEXT, Position TEXT, Direction TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS NpcCondition(row_id INTEGER PRIMARY KEY, Type TEXT,"
          + " Key TEXT, Value TEXT, ApprovedStages TEXT, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS sector_frame_segment("
          + "stage_id TEXT, sector_id TEXT, kind TEXT, lo INTEGER, hi INTEGER, PRIMARY KEY(stage_id, sector_id, kind))");
      sql.execute("CREATE TABLE IF NOT EXISTS character_equipment("
          + "character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL,"
          + " source TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP, instance_id INTEGER,"
          + " PRIMARY KEY(character_id, slot))");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER DEFAULT 0, slot_index INTEGER DEFAULT 0,"
          + " item_serial INTEGER DEFAULT 1, item_serial_hi INTEGER DEFAULT 0,"
          + " item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
          + " grade TEXT DEFAULT 'LEGEND', durability REAL DEFAULT 100,"
          + " stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,"
          + " enhance_level INTEGER DEFAULT 0, tab INTEGER DEFAULT 0)");
      sql.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT, category TEXT, level INTEGER, definition_xml TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT NOT NULL,"
          + "npc_serial INTEGER NOT NULL,ordinal INTEGER NOT NULL,run_serial INTEGER,"
          + "item_id TEXT NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,"
          + "grade TEXT NOT NULL,status_xml TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,"
          + "z REAL NOT NULL,npc_rank INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,"
          + "state TEXT NOT NULL DEFAULT 'GROUND',inventory_id INTEGER,"
          + "UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal),"
          + "UNIQUE(character_id,run_id,run_serial))");
      sql.execute("CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER NOT NULL REFERENCES"
          + " monster_ground_loot(id) ON DELETE CASCADE,status_key TEXT NOT NULL,"
          + "value REAL NOT NULL,PRIMARY KEY(loot_id,status_key))");
    }
  }

  private static void runResourceSql(Statement sql, String resource) throws Exception {
    try (var in = StageSectorRouterWarpRegression.class.getResourceAsStream(resource)) {
      need(in != null, "missing SQL resource: " + resource);
      String text = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      for (String part : text.split(";")) {
        String trimmed = part.trim();
        if (!trimmed.isEmpty()) {
          sql.execute(trimmed);
        }
      }
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void need(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup in test teardown.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup in test teardown.
    }
  }
}
