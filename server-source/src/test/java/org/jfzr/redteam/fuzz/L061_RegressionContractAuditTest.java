package org.jfzr.redteam.fuzz;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.game.GameContext;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.QuestSync;
import org.jfzr.protocol.GroundLootCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.redteam.guards.L061_WireAndPoseContractGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * L061 独占离线回归契约诊断测试：
 * 1) 核验 SessionVillagePose 世界坐标上限加固健康（拦截 200_000f，确认 MonsterLootLifecycleRegression:L905 属旧测试过期）；
 * 2) 精准报告 S2C 2884 / 12051 缺少 UpdateDateTime 字段失配，并端到端复现编码丢弃根因；
 * 3) 核验 C-02（默认 FairPlay 瞬移吸物）已在生产生效，隔离 L061_StageClearLootFuzzTest_PR1215 M6 过期复现断言误报。
 */
public final class L061_RegressionContractAuditTest {
  private static final int OP_POSITION_SYNC = 0xA8B2;
  private static final int OP_LOOT_PICKUP_RESULT = 51373;
  private static int assertions;

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l061-contract-audit-");
    try {
      verifyPoseBoundsHardeningAndPickupConsistency(root.resolve("pose"));
      verifyRankingWireSchemaMismatchAndEncodingDrop();
      verifyC02ProductionHardeningEffective(root.resolve("c02"));
      System.out.println(
          "ALL L061_RegressionContractAuditTest CHECKS PASSED (assertions=" + assertions + ")");
    } finally {
      deleteTree(root);
    }
  }

  /**
   * 1. 验证 SessionVillagePose 正确拦截 200_000f 越界坐标（安全加固本身健康），
   * 同时核验 MonsterLootSync.pickup 对严格 Y 轴越界与合法坐标的一致性。
   */
  private static void verifyPoseBoundsHardeningAndPickupConsistency(Path dir) throws Exception {
    check(
        L061_WireAndPoseContractGuard.worldCoordLimit() == 100_000.0,
        "worldCoordLimit should equal VillageMotionFields.DEFAULT_MAX_WORLD_COORD (100_000.0)");

    float[] legacyOutOfBounds = new float[] {200_000f, 5f, 5000f};
    var oobVerdict = L061_WireAndPoseContractGuard.auditPoseAndLootBounds(legacyOutOfBounds);
    check(!oobVerdict.poseAccepted(), "SessionVillagePose must reject 200_000f out-of-bounds X");
    check(
        oobVerdict.poseError().contains("out of world bounds"),
        "SessionVillagePose must report out of world bounds, got: " + oobVerdict.poseError());
    check(!oobVerdict.fairPlayWithinBounds(), "FairPlayReportBridge must also reject 200_000f");
    check(oobVerdict.consistent(), "Pose and FairPlay bounds must be consistent for 200_000f");
    check(
        L061_WireAndPoseContractGuard.isExpectedOutOfBoundsPoseRejection(legacyOutOfBounds),
        "isExpectedOutOfBoundsPoseRejection must flag 200_000f");

    // Non-finite, negative out-of-bounds, and wrong-arity vectors must all be rejected.
    for (float[] bad :
        new float[][] {
          new float[] {-100_001f, 0f, 0f},
          new float[] {0f, 0f, 100_001f},
          new float[] {Float.NaN, 0f, 0f},
          new float[] {0f, Float.POSITIVE_INFINITY, 0f},
          new float[] {1f, 2f}
        }) {
      var v = L061_WireAndPoseContractGuard.auditPoseAndLootBounds(bad);
      check(!v.poseAccepted() && !v.fairPlayWithinBounds() && v.consistent(),
          "invalid vector must be rejected consistently: " + Arrays.toString(bad));
    }

    // In-bounds and exact SAFE_BOUNDS edge coordinates must be accepted by both sides.
    for (float[] valid :
        new float[][] {
          new float[] {5000f, 5f, 5000f},
          new float[] {100_000f, 10_000f, -100_000f},
          new float[] {-100_000f, -10_000f, 100_000f}
        }) {
      var v = L061_WireAndPoseContractGuard.auditPoseAndLootBounds(valid);
      check(v.poseAccepted() && v.fairPlayWithinBounds() && v.consistent(),
          "valid coordinate must pass both pose and loot bounds: " + Arrays.toString(valid));
    }

    // Y in (10_000, 100_000] passes SessionVillagePose but is rejected by MonsterLootSync.pickup.
    float[] strictYOutOfBounds = new float[] {5000f, 50_000f, 5000f};
    var strictYVerdict = L061_WireAndPoseContractGuard.auditPoseAndLootBounds(strictYOutOfBounds);
    check(
        strictYVerdict.poseAccepted() && !strictYVerdict.fairPlayWithinBounds() && strictYVerdict.consistent(),
        "strict Y coordinate must pass pose check and be caught by FairPlay/loot bounds");

    // End-to-end check: Session.scenePosition throws on 200_000f while strict Y is rejected by pickup.
    try (Harness h = Harness.open(dir, "pose.db")) {
      var drops = persistDropsAt(h.db, 11L, "run-pose", "sec1", 6001, 5000f, 5f, 5000f);
      int serial = drops.getFirst().serial();
      byte[] pickupReq = new PacketWriter().u32(serial).toByteArray();
      QuestSync quests = new QuestSync(h.ctx);
      Session s = h.newSession("pose-sess", 11, 4001, "run-pose", "St1", "sec1");
      s.markLootActorSent(serial);

      boolean threw = false;
      try {
        s.scenePosition(legacyOutOfBounds);
      } catch (IllegalArgumentException expected) {
        threw = true;
      }
      check(threw, "Session.scenePosition(200_000f) must throw IllegalArgumentException");

      s.scenePosition(strictYOutOfBounds);
      MonsterLootSync.pickup(h.ctx, quests, s, pickupReq);
      checkRejectedFrame(h.channel, serial, "strict-Y out-of-bounds pickup");
      check(scalar(h.db, "SELECT count(*) FROM monster_ground_loot WHERE state='GROUND'") == drops.size(),
          "out-of-bounds pickup must keep all drops in GROUND state");
    }
    System.out.println("  [OK] Case 1: SessionVillagePose 200_000f hardening healthy & loot bounds consistent");
  }

  /**
   * 2. 精准报告 S2C 2884 (SearchPlayerFromArenaRank) 与 S2C 12051 (SearchPlayerFromMonsterWaveRank)
   * 的 UpdateDateTime 字段失配，并对照列表路由 S2C 53940 / 32883 验证编码丢弃根因。
   */
  private static void verifyRankingWireSchemaMismatchAndEncodingDrop() {
    var arenaSearch = L061_WireAndPoseContractGuard.auditArenaSearchContract();
    check(arenaSearch.c2sOpcode() == P12CombatStageService.OP_SEARCH_ARENA_RANK,
        "arena search C2S must be 0x17F1 (6129)");
    check(arenaSearch.s2cOpcode() == L061_WireAndPoseContractGuard.S2C_SEARCH_ARENA_RANK,
        "arena search S2C must be 2884");
    check(!arenaSearch.aligned(), "S2C 2884 must be reported as unaligned in c76e293b7");
    check(
        arenaSearch.droppedWrittenFields().equals(Set.of(L061_WireAndPoseContractGuard.FIELD_UPDATE_DATE_TIME)),
        "S2C 2884 droppedWrittenFields must be exactly [UpdateDateTime], got "
            + arenaSearch.droppedWrittenFields());
    check(
        arenaSearch.missingDeclaredFields().isEmpty(),
        "S2C 2884 must have no missing declared fields, got " + arenaSearch.missingDeclaredFields());

    var waveSearch = L061_WireAndPoseContractGuard.auditMonsterWaveSearchContract();
    check(waveSearch.c2sOpcode() == P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK,
        "monster wave search C2S must be 0xE252 (57938)");
    check(waveSearch.s2cOpcode() == L061_WireAndPoseContractGuard.S2C_SEARCH_MONSTER_WAVE_RANK,
        "monster wave search S2C must be 12051");
    check(!waveSearch.aligned(), "S2C 12051 must be reported as unaligned in c76e293b7");
    check(
        waveSearch.droppedWrittenFields().equals(Set.of(L061_WireAndPoseContractGuard.FIELD_UPDATE_DATE_TIME)),
        "S2C 12051 droppedWrittenFields must be exactly [UpdateDateTime], got "
            + waveSearch.droppedWrittenFields());
    check(
        waveSearch.missingDeclaredFields().isEmpty(),
        "S2C 12051 must have no missing declared fields, got " + waveSearch.missingDeclaredFields());

    // Contrast: list replies S2C 53940 and S2C 32883 DO declare UpdateDateTime and are fully aligned.
    var arenaList = L061_WireAndPoseContractGuard.auditArenaListContract();
    var waveList = L061_WireAndPoseContractGuard.auditMonsterWaveListContract();
    check(
        arenaList.aligned() && arenaList.declaredFields().contains(L061_WireAndPoseContractGuard.FIELD_UPDATE_DATE_TIME),
        "S2C 53940 ArenaRankList must be aligned and declare UpdateDateTime");
    check(
        waveList.aligned() && waveList.declaredFields().contains(L061_WireAndPoseContractGuard.FIELD_UPDATE_DATE_TIME),
        "S2C 32883 MonsterWaveRankList must be aligned and declare UpdateDateTime");

    var allReports = L061_WireAndPoseContractGuard.auditAllStageRankingContracts();
    check(allReports.size() == 4, "auditAllStageRankingContracts must return 4 ranking routes");

    // End-to-end codec proof: StageRankingStore-style overrides lose UpdateDateTime on S2C 2884 & 12051.
    long sampleTicks = RankingPersistenceService.toDateTimeTicks(1_700_000_000_000L);
    Map<String, Object> overrides = buildSampleSearchOverrides(sampleTicks);
    var arenaRoute = P12BinaryWireCodec.route(P12CombatStageService.OP_SEARCH_ARENA_RANK);
    Packet arenaPacket = P12BinaryWireCodec.encodeReply(arenaRoute, overrides);
    Map<String, Object> decodedArena = P12BinaryWireCodec.decodeReply(arenaRoute, arenaPacket.body());
    check(!decodedArena.containsKey(L061_WireAndPoseContractGuard.FIELD_UPDATE_DATE_TIME),
        "S2C 2884 wire roundtrip drops UpdateDateTime, explaining StageRankingHardeningRegression:L296 NPE");
    check("Hero_256".equals(decodedArena.get("PlayerId")),
        "S2C 2884 wire roundtrip preserves declared PlayerId field");

    var waveRoute = P12BinaryWireCodec.route(P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK);
    Packet wavePacket = P12BinaryWireCodec.encodeReply(waveRoute, overrides);
    Map<String, Object> decodedWave = P12BinaryWireCodec.decodeReply(waveRoute, wavePacket.body());
    check(!decodedWave.containsKey(L061_WireAndPoseContractGuard.FIELD_UPDATE_DATE_TIME),
        "S2C 12051 wire roundtrip drops UpdateDateTime, explaining StageRankingHardeningRegression:L325 NPE");
    System.out.println("  [OK] Case 2: S2C 2884 & 12051 UpdateDateTime schema mismatch precisely diagnosed");
  }

  /**
   * 3. 验证 C-02（默认 FairPlay 瞬移吸物）已在生产生效：
   * - 默认 enforceReports=false 下，0xA8B2 瞬移不再覆写 session.scenePosition；
   * - 良性技能洗白 lastSignal 后，粘性移动违规窗口仍阻断 MonsterLootSync.pickup；
   * - 合法走位与近距拾取 100% 放行。
   */
  private static void verifyC02ProductionHardeningEffective(Path dir) throws Exception {
    try (Harness h = Harness.open(dir, "c02.db")) {
      check(!FairPlayReportBridge.enforceReportsEnabled(),
          "C-02 precondition: default jfzr.p9.enforceReports should be false");
      var farDrops = persistDropsAt(h.db, 11L, "run-c02", "sec1", 7001, 3000f, 5f, 3000f);
      int farSerial = farDrops.getFirst().serial();
      var nearDrops = persistDropsAt(h.db, 11L, "run-c02", "sec1", 7002, 180f, 5f, 160f);
      int nearSerial = nearDrops.getFirst().serial();
      long initialTotalGround = scalar(h.db, "SELECT count(*) FROM monster_ground_loot WHERE state='GROUND'");

      QuestSync quests = new QuestSync(h.ctx);
      Session attacker = h.newSession("c02-attacker", 11, 5001, "run-c02", "St1", "sec1");
      attacker.markLootActorSent(farSerial);
      float[] origin = new float[] {100f, 5f, 100f};
      float[] lootPos = new float[] {3000f, 5f, 3000f};
      attacker.scenePosition(origin);

      FairPlayReportBridge.checkPosition(h.db, attacker, origin, 1000L);
      byte[] tpBody = new PacketWriter()
          .u32(5001).f32(lootPos[0]).f32(lootPos[1]).f32(lootPos[2]).u32(1050).toByteArray();
      P12CombatReports.handle(h.ctx, attacker, new Packet(OP_POSITION_SYNC, tpBody));

      // Production C-02 fix: teleport packet must NOT overwrite scenePosition.
      float[] afterTpPos = attacker.scenePosition();
      check(
          Math.abs(afterTpPos[0] - origin[0]) < 0.01f && Math.abs(afterTpPos[2] - origin[2]) < 0.01f,
          "C-02 production fix: teleport 0xA8B2 must not overwrite scenePosition (M6 repro is now obsolete)");
      Signal tpSignal = FairPlayReportBridge.lastSignal(attacker);
      check(!tpSignal.allowedEvent(), "FairPlay must record movement violation on teleport");

      // Benign skill cast overwrites generic lastSignal, but sticky movement violation remains active.
      FairPlayReportBridge.checkSkillCast(h.db, attacker, 0x1234, 0L, 0L);
      check(FairPlayReportBridge.lastSignal(attacker).allowedEvent(),
          "benign skill cast updates generic lastSignal to OK");
      check(
          FairPlayReportBridge.hasActiveMovementViolation(attacker, System.currentTimeMillis(), 10_000L),
          "C-02 production fix: sticky movement violation must survive benign skill cast");

      MonsterLootSync.pickup(h.ctx, quests, attacker, new PacketWriter().u32(farSerial).toByteArray());
      checkRejectedFrame(h.channel, farSerial, "C-02 teleport pickup after benign skill cast");
      check(scalar(h.db, "SELECT count(*) FROM monster_ground_loot WHERE state='GROUND'") == initialTotalGround,
          "C-02 must block loot claim after teleport + skill wash");
      FairPlayReportBridge.clear(attacker);

      // Legitimate walk + pickup negative control must still pass.
      Session legit = h.newSession("c02-legit", 11, 5002, "run-c02", "St1", "sec1");
      legit.markLootActorSent(nearSerial);
      legit.scenePosition(origin);
      FairPlayReportBridge.checkPosition(h.db, legit, origin, 2000L);
      byte[] walkBody = new PacketWriter()
          .u32(5002).f32(180f).f32(5f).f32(160f).u32(2500).toByteArray();
      P12CombatReports.handle(h.ctx, legit, new Packet(OP_POSITION_SYNC, walkBody));
      float[] walkedPos = legit.scenePosition();
      check(
          Math.abs(walkedPos[0] - 180f) < 0.01f && Math.abs(walkedPos[2] - 160f) < 0.01f,
          "legitimate walk 0xA8B2 must update scenePosition");
      MonsterLootSync.pickup(h.ctx, quests, legit, new PacketWriter().u32(nearSerial).toByteArray());
      check(
          scalar(h.db, "SELECT count(*) FROM monster_ground_loot WHERE state='GROUND'")
              == initialTotalGround - 1L,
          "legitimate walk pickup must claim the nearby ground drop");
      FairPlayReportBridge.clear(legit);
    }
    System.out.println("  [OK] Case 3: C-02 production hardening verified active (M6 repro obsolete, legit flow intact)");
  }

  private static Map<String, Object> buildSampleSearchOverrides(long updateTicks) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("Result", 0);
    map.put("RankNumber", 256L);
    map.put("OidPlayer", 10256L);
    map.put("PlayerId", "Hero_256");
    map.put("Level", 70L);
    map.put("AttackPowerForSecond", 45_000L);
    map.put("Point", 25_000L);
    map.put("UpdateDateTime", updateTicks);
    map.put("ClearSectorCount", 9L);
    map.put("TotalCount", 300L);
    map.put("IsOvercome", true);
    map.put("ClassType", 1);
    return map;
  }

  private static List<MonsterLootDao.Ground> persistDropsAt(
      Database db,
      long charId,
      String runId,
      String sectorId,
      int npcSerial,
      float x,
      float y,
      float z) {
    var dao = new MonsterLootDao(db, new Random(11));
    var drops = dao.death(charId, runId, "St1", "NORMAL", sectorId, npcSerial, "Mob1", x, y, z);
    check(!drops.isEmpty(), "persistDropsAt must create ground drops");
    return drops;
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
          int len = (bytes[off] & 0xFF) | ((bytes[off + 1] & 0xFF) << 8);
          if (len < 6 || len > bytes.length - off) {
            break;
          }
          int op = (bytes[off + 4] & 0xFF) | ((bytes[off + 5] & 0xFF) << 8);
          opcodes.add(op);
          if (op == OP_LOOT_PICKUP_RESULT) {
            resultBody = Arrays.copyOfRange(bytes, off + 6, off + len);
          }
          off += len;
        }
      } finally {
        buf.release();
      }
    }
    check(opcodes.equals(List.of(OP_LOOT_PICKUP_RESULT)),
        label + " expected only 51373, got " + opcodes);
    check(Arrays.equals(resultBody, GroundLootCodec.result(serial, 2)),
        label + " must return GroundLootCodec result 2");
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "scalar query returned no rows: " + sql);
      return rs.getLong(1);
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

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  private static void deleteTree(Path path) {
    if (path == null || !Files.exists(path)) {
      return;
    }
    try (var walk = Files.walk(path)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (IOException ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (IOException ignored) {
      // Best-effort temp cleanup.
    }
  }

  private static final class Harness implements AutoCloseable {
    final Database db;
    final GameContext ctx;
    final EmbeddedChannel channel;

    private Harness(Database db, GameContext ctx, EmbeddedChannel channel) {
      this.db = db;
      this.ctx = ctx;
      this.channel = channel;
    }

    static Harness open(Path dir, String dbName) throws Exception {
      Files.createDirectories(dir);
      Path dbPath = dir.resolve(dbName);
      Path resDir = resolveResourceRoot(dir);
      Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
      seedBaseSchema(db);
      NpcClassifier.bindDatabase(db);
      ServerConfig cfg = new ServerConfig(
          "127.0.0.1", 23333, 23332, 23331,
          dbPath.toString(), resDir.toString(), ServerConfig.FrameMode.FRAMED, 4096,
          "L061AuditWorld", "COMFORTABLE", "127.0.0.1", "WARN",
          false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
          SoloBalance.VANILLA);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      GameContext ctx = ctor.newInstance(cfg, db);
      return new Harness(db, ctx, new EmbeddedChannel());
    }

    Session newSession(
        String id, int charId, int playerSerial, String runId, String stage, String sector) {
      Session s = new Session(id, channel, Stage.GAME);
      s.characterId(charId);
      s.accountId(1);
      s.account("l061_audit");
      s.playerSerial(playerSerial);
      s.villageEntry(false);
      s.dungeonRunId(runId);
      s.currentStage(stage);
      s.combatSector(sector);
      s.combatPlayerHp(100.0);
      return s;
    }

    @Override
    public void close() {
      NpcClassifier.bindDatabase(null);
      channel.finishAndReleaseAll();
      ctx.close();
    }

    private static Path resolveResourceRoot(Path dir) throws IOException {
      Path res = Files.createDirectories(dir.resolve("res"));
      Path formulaDir = Files.createDirectories(res.resolve("Common/Script/Formula"));
      Path stageDir = Files.createDirectories(res.resolve("Common/Database/Stage"));
      Path srcFormula = Files.isDirectory(Path.of("resource-minimal/Common/Script/Formula"))
          ? Path.of("resource-minimal/Common/Script/Formula")
          : Path.of("../resource-minimal/Common/Script/Formula");
      if (Files.isDirectory(srcFormula)) {
        Files.copy(srcFormula.resolve("NpcStatus.lua"), formulaDir.resolve("NpcStatus.lua"));
        Files.copy(
            srcFormula.resolve("RequiredValueTable.lua"),
            formulaDir.resolve("RequiredValueTable.lua"));
      }
      String diffXml = "<allm><StageDifficultySettings><item>"
          + "<Id value=\"NORMAL\"/><StatusIncreaseRate/>"
          + "</item></StageDifficultySettings></allm>";
      Files.writeString(stageDir.resolve("StageDifficultySettings.xml"), diffXml);
      return res;
    }

    private static void seedBaseSchema(Database db) throws Exception {
      String npcXml = "<item><Rank value=\"NORMAL\"/><ClassType value=\"WARRIOR\"/><Level value=\"10\"/>"
          + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"BY_NPC_ITEM_LIST\"/>"
          + "<ItemDropCount value=\"1\"/><DropNothingProbability value=\"0\"/><Items>"
          + "<item><Id value=\"TestGem\"/><Probability value=\"100\"/></item></Items></ItemDropInfo></item>";
      db.applySchema();
      exec(db,
          "INSERT INTO account(id,login,password_hash) VALUES(1,'l061_audit','x')",
          "INSERT INTO game_character(id,account_id,slot_index,name,gold,level,exp) "
              + "VALUES(11,1,0,'L061AuditHero',100,10,0)",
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
          "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,StageType TEXT,"
              + "Level INTEGER,ClearExp INTEGER,ClearGold INTEGER,ItemDropRule_Id TEXT,"
              + "ItemDropRule_EquipableItemLevelRange TEXT)",
          "INSERT OR REPLACE INTO StageInfo VALUES(1,'St1','STAGE',10,0,50,'R1','(1,10)')",
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(wire_value INTEGER PRIMARY KEY,name TEXT)",
          "INSERT OR REPLACE INTO stage_difficulty_enum VALUES(0,'NORMAL'),(9,'HERO')",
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
              + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
          "CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER NOT NULL,"
              + "status_key TEXT NOT NULL,value REAL NOT NULL,PRIMARY KEY(loot_id,status_key))");
    }
  }
}
