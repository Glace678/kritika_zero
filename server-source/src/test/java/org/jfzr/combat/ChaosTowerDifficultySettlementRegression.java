// 【模块职责】验证混沌塔 1..10 档位与会话基础执照难度解耦后的终层落库、0xBA2A 下发、翻牌领奖及普通副本守卫。
// 【上游入口与下游输出】覆盖 0xD20F 入塔、CombatActionRouter.settleOnOwner、TowerSettlement、StageSettlementPreparation 与 StageSettlementSync.claim。
// 【线程模型与不变量】在独立临时 SQLite 与资源目录中顺序执行，不触碰真实存档或全局资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先构建 server.jar，再编译并执行本类与 ChaosTowerDifficultyBuffSyncRegression。

package org.jfzr.combat;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.balance.SoloLootPolicy;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StageLicenseCodec;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.protocol.StageSettlementCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ChaosTowerDifficultySettlementRegression {
  private static final String TEMPLATE_STAGE = "Ep01Stage01";
  private static final String TEMPLATE_SECTOR = "Sector01";

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("chaos-tower-settlement-regression-");
    Path resDir = work.resolve("resources");
    Path dbPath = work.resolve("test.sqlite");
    seedResources(resDir);

    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resourceRoot");
    String prevResDot = System.getProperty("jfzr.resource.root");
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resourceRoot", resDir.toString());
    System.setProperty("jfzr.resource.root", resDir.toString());

    GameContext ctx = null;
    try {
      ServerConfig config = ServerConfig.load();
      Database db = new Database(config.databasePath(), config.soloBalance());
      db.applySchema();
      seedDatabase(db);
      ctx = constructContext(config, db);

      testTowerDifficultyWeightMapping();
      testTier10FullSettlementAndClaim(ctx);
      testTiers2And9SettlementAndUnlockProgression(ctx);
      testOrdinaryStageUnconfiguredDifficultyRejected(ctx);
      testTowerSettlementRejectsUnmappedSessionDifficulty(ctx, resDir);

      System.out.println("CHAOS_TOWER_DIFFICULTY_SETTLEMENT_REGRESSION OK");
    } finally {
      if (ctx != null) {
        ctx.close();
      }
      restoreProperty("jfzr.db.path", prevDb);
      restoreProperty("jfzr.resourceRoot", prevRes);
      restoreProperty("jfzr.resource.root", prevResDot);
      deleteRecursively(work);
    }
  }

  private static void testTowerDifficultyWeightMapping() {
    check(SoloLootPolicy.towerDifficultyWeight(0) == 0, "tier <= 1 weight must be 0");
    check(SoloLootPolicy.towerDifficultyWeight(1) == 0, "tier 1 weight must be 0");
    check(SoloLootPolicy.towerDifficultyWeight(2) == 1, "tier 2 weight must be 1");
    check(SoloLootPolicy.towerDifficultyWeight(3) == 2, "tier 3 weight must be 2");
    check(SoloLootPolicy.towerDifficultyWeight(4) == 3, "tier 4 weight must be 3");
    check(SoloLootPolicy.towerDifficultyWeight(10) == 3, "tier 10 weight must be 3");
  }

  private static void testTier10FullSettlementAndClaim(GameContext ctx) throws Exception {
    ctx.accounts().findOrCreate("tower_t10_user", "");
    var role = ctx.characters().create("tower_t10_user", 0, "TowerT10", 1, 60, null, null);
    int charId = (int) role.id();
    seedCharacterLicenses(ctx.database(), charId);

    P12WaveStateDao dao = new P12WaveStateDao(ctx.database());
    dao.upsertProgressionState(charId, "chaos_tower_max_difficulty", "10", 10);

    GameHandler handler = new GameHandler(ctx);
    var channel = new EmbeddedChannel();
    try {
      Session session = newGameSession(ctx, channel, "tower_t10_user", charId, 5001);
      sendSelectDifficulty(ctx.database(), session, 10);
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_difficulty", 0) == 10,
          "tier 10 must persist when max unlocked is 10");

      // Enter ChaosTower_Rank via 0xD20F with base license difficulty 1 (NORMAL)
      handler.onPacket(session, new Packet(53775, encodeStartStageBody(ChaosTower.ID, 1)));
      session.gate().discard("test-loaded");
      List<WireFrame> enterFrames = drainAllFrames(channel);
      check(
          enterFrames.stream().noneMatch(f -> f.opcode() == StageLicenseCodec.FAILED),
          "tier 10 entry with requested=1 must succeed");
      ChaosTower tower = session.stageRoom().combat().tower();
      check(tower != null && tower.difficulty() == 10, "active tower must bind tier 10");
      check(
          session.dungeonDifficulty() == 1,
          "session.dungeonDifficulty must remain authorized base difficulty 1");

      // Verify 36249 start packet and 0x73D2 sync packet both report Difficulty=10
      Packet startPkt = tower.start(session, null);
      NativeWireCodec.Decoded startDecoded =
          StageLifecycleNativeCodec.decode(36249, startPkt.body());
      check(
          asLong(startDecoded.values(), "Difficulty") == 10L,
          "ChaosTower.start must carry Difficulty=10");
      Packet syncPkt = tower.syncPacket(session, ChaosTower.SYNC_ENTER);
      Map<String, Object> syncInfo =
          asMap(
              NativeStructuredCodec.decode(ChaosTower.OP_SYNC_CHAOS_TOWER, syncPkt.body()).values(),
              "Info");
      check(
          asLong(syncInfo, "Difficulty") == 10L,
          "ChaosTower.syncPacket must carry Difficulty=10");

      // Clear final floor and run full CombatActionRouter.settleOnOwner
      clearFinalFloorAndSettle(handler, session, tower);
      List<WireFrame> settleFrames = drainAllFrames(channel);
      check(
          settleFrames.stream().anyMatch(f -> f.opcode() == StageSettlementCodec.CLEAR),
          "tier 10 final floor clear must emit 0xBA2A (CLEAR)");

      String runId = session.dungeonRunId();
      StageSettlementDao settlementDao = new StageSettlementDao(ctx.database());
      StageSettlementDao.Run run = settlementDao.find(charId, runId);
      check(run != null, "tier 10 stage_settlement_run must be persisted");
      check(ChaosTower.ID.equals(run.stageId()), "settlement stage_id must be ChaosTower_Rank");
      check("NORMAL".equals(run.difficulty()), "settlement difficulty must be NORMAL");
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_max_difficulty", 0) == 10,
          "tier 10 clear must keep chaos_tower_max_difficulty at 10");

      // Claim card 0 via 0x1B1D -> StageSettlementSync.claim
      handler.onPacket(
          session,
          new Packet(StageSettlementCodec.REQUEST, new PacketWriter().u32(0).toByteArray()));
      List<WireFrame> claimFrames = drainAllFrames(channel);
      check(
          claimFrames.stream().anyMatch(f -> f.opcode() == StageSettlementCodec.REWARD),
          "tier 10 card claim must emit REWARD receipt");

      StageSettlementDao.Run claimedRun = settlementDao.find(charId, runId);
      check(
          claimedRun != null && Integer.valueOf(0).equals(claimedRun.chosenIndex()),
          "tier 10 card claim must persist chosen_index=0");
      int itemCount =
          queryInt(
              ctx.database(),
              "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                  + "WHERE character_id=" + charId + " AND item_id='TowerRewardItem'");
      check(itemCount == 2, "tier 10 card claim must award 2x TowerRewardItem, got " + itemCount);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testTiers2And9SettlementAndUnlockProgression(GameContext ctx)
      throws Exception {
    runTierClearAndVerifyUnlock(ctx, "tower_t2_user", "TowerT2", 5002, 2, 3);
    runTierClearAndVerifyUnlock(ctx, "tower_t9_user", "TowerT9", 5003, 9, 10);
  }

  private static void runTierClearAndVerifyUnlock(
      GameContext ctx,
      String account,
      String charName,
      int serial,
      int tier,
      int expectedNextMax)
      throws Exception {
    ctx.accounts().findOrCreate(account, "");
    var role = ctx.characters().create(account, 0, charName, 1, 60, null, null);
    int charId = (int) role.id();
    seedCharacterLicenses(ctx.database(), charId);

    P12WaveStateDao dao = new P12WaveStateDao(ctx.database());
    dao.upsertProgressionState(charId, "chaos_tower_max_difficulty", Integer.toString(tier), tier);

    GameHandler handler = new GameHandler(ctx);
    var channel = new EmbeddedChannel();
    try {
      Session session = newGameSession(ctx, channel, account, charId, serial);
      sendSelectDifficulty(ctx.database(), session, tier);

      handler.onPacket(session, new Packet(53775, encodeStartStageBody(ChaosTower.ID, 1)));
      session.gate().discard("test-loaded");
      drainAllFrames(channel);
      ChaosTower tower = session.stageRoom().combat().tower();
      check(tower != null && tower.difficulty() == tier, "expected active tower tier " + tier);
      check(
          session.dungeonDifficulty() == 1,
          "session.dungeonDifficulty must remain 1 for tier " + tier);

      clearFinalFloorAndSettle(handler, session, tower);
      List<WireFrame> settleFrames = drainAllFrames(channel);
      check(
          settleFrames.stream().anyMatch(f -> f.opcode() == StageSettlementCodec.CLEAR),
          "tier " + tier + " must emit 0xBA2A even when stage_difficulty_rule only has NORMAL");
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_max_difficulty", 0) == expectedNextMax,
          "clearing tier " + tier + " must unlock tier " + expectedNextMax);

      handler.onPacket(
          session,
          new Packet(StageSettlementCodec.REQUEST, new PacketWriter().u32(1).toByteArray()));
      List<WireFrame> claimFrames = drainAllFrames(channel);
      check(
          claimFrames.stream().anyMatch(f -> f.opcode() == StageSettlementCodec.REWARD),
          "tier " + tier + " card claim must emit REWARD receipt");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testOrdinaryStageUnconfiguredDifficultyRejected(GameContext ctx)
      throws Exception {
    ctx.accounts().findOrCreate("ordinary_stage_user", "");
    var role = ctx.characters().create("ordinary_stage_user", 0, "OrdinaryTester", 1, 60, null, null);
    int charId = (int) role.id();
    String runId = "ordinary-unconfigured-run";

    // Pre-insert a valid board for Ep01Stage01 with difficulty='MASTER' (not in stage_difficulty_rule)
    try (Connection conn = ctx.database().open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO stage_settlement_run(character_id,run_id,stage_id,difficulty,clear_rank,"
              + "rule_id,stage_level,vip_active,reward_count,card_count) VALUES "
              + "(" + charId + ",'" + runId + "','" + TEMPLATE_STAGE + "','MASTER','S','R1',60,0,1,4)");
      for (int card = 0; card < 4; card++) {
        st.execute(
            "INSERT INTO stage_settlement_reward(character_id,run_id,card_index,reward_index,"
                + "reward_type,kind,item_id,item_row_id,quantity,gold,grade,item_level) VALUES "
                + "(" + charId + ",'" + runId + "'," + card + ",0,0,'ITEM','TowerRewardItem',1,1,0,'RARE',60)");
      }
    }

    StageSettlementDao settlementDao = new StageSettlementDao(ctx.database());
    boolean rejected = false;
    try {
      settlementDao.prepareOpen(charId, runId, TEMPLATE_STAGE, "MASTER", "S", 4, null, null);
    } catch (IllegalStateException ex) {
      Throwable cause = ex.getCause();
      if (cause instanceof IllegalArgumentException
          && cause.getMessage() != null
          && cause.getMessage().contains("Unconfigured cleared difficulty")) {
        rejected = true;
      }
    }
    check(
        rejected,
        "ordinary stage prepareOpen with unconfigured difficulty must still reject with Unconfigured cleared difficulty");
  }

  private static void testTowerSettlementRejectsUnmappedSessionDifficulty(
      GameContext ctx, Path resDir) throws Exception {
    ctx.accounts().findOrCreate("tower_invalid_diff_user", "");
    var role =
        ctx.characters().create("tower_invalid_diff_user", 0, "InvalidDiff", 1, 60, null, null);
    int charId = (int) role.id();
    P12WaveStateDao dao = new P12WaveStateDao(ctx.database());
    dao.upsertProgressionState(charId, "chaos_tower_max_difficulty", "10", 10);

    var channel = new EmbeddedChannel();
    try {
      Session session = new Session("tower-invalid-diff", channel, Stage.GAME);
      session.characterId(charId);
      session.playerSerial(5009);
      session.currentStage(ChaosTower.ID);
      session.dungeonDifficulty(10); // wire_value=10 is absent from stage_difficulty_enum
      session.dungeonRunId("invalid-diff-run");
      session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 5_000L);

      ChaosTower tower = ChaosTower.create(ctx.database(), resDir, charId, 10, new Random(77));
      advanceToLastFloor(tower);
      var combat = session.stageRoom().combat();
      publishSettlement(combat);

      boolean threw = false;
      try {
        tower.prepareSettlement(ctx, session);
      } catch (IllegalStateException expected) {
        threw =
            expected.getMessage() != null
                && expected.getMessage().contains("Unknown session license difficulty");
      }
      check(
          threw,
          "TowerSettlement.prepare must explicitly throw IllegalStateException for unmapped session difficulty");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void clearFinalFloorAndSettle(
      GameHandler handler, Session session, ChaosTower tower) throws Exception {
    advanceToLastFloor(tower);
    session.combatBossSector(true);
    StageCombatState combat = session.stageRoom().combat();
    combat.enterSectorAfterGate(session, tower.source().sector());
    for (Packet spawn : tower.spawn(session, false)) {
      combat.noteFrame(session, 0, spawn.opcode(), spawn.body());
    }
    combat.markDestroyed(combat.aliveSerials());
    check(combat.sendSectorClearProbe(session, "final-floor-clear"), "floor 20 must clear");
    drainAllFrames((EmbeddedChannel) session.channel());

    Method settleOnOwner =
        CombatActionRouter.class.getDeclaredMethod(
            "settleOnOwner", GameHandler.class, Session.class, StageCombatState.class, long.class);
    settleOnOwner.setAccessible(true);
    settleOnOwner.invoke(null, handler, session, combat, combat.settlementEpoch());
  }

  private static Session newGameSession(
      GameContext ctx, EmbeddedChannel channel, String account, int charId, int serial) {
    Session session = new Session("sess-" + charId, channel, Stage.GAME);
    session.account(account);
    session.characterId(charId);
    session.playerSerial(serial);
    session.currentStage("TestVillage");
    session.villageEntry(true);
    session.dungeonDifficulty(1);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static void sendSelectDifficulty(Database db, Session session, int difficulty) {
    boolean prevVillage = session.villageEntry();
    session.villageEntry(false);
    try {
      byte[] body = new PacketWriter().u32(difficulty).toByteArray();
      boolean handled =
          P12WaveRouter.dispatch(
              db, session, new Packet(P12CombatStageService.OP_SELECT_CHAOS_DIFFICULTY, body), p -> {});
      check(handled, "OP_SELECT_CHAOS_DIFFICULTY must be dispatched");
    } finally {
      session.villageEntry(prevVillage);
    }
  }

  private static void advanceToLastFloor(ChaosTower tower) throws Exception {
    var indexField = ChaosTower.class.getDeclaredField("index");
    indexField.setAccessible(true);
    indexField.setInt(tower, 19);
  }

  private static void publishSettlement(StageCombatState combat) throws Exception {
    var settlementField = combat.getClass().getDeclaredField("settlement");
    settlementField.setAccessible(true);
    Object settlement = settlementField.get(combat);
    var publish = settlement.getClass().getDeclaredMethod("publish");
    publish.setAccessible(true);
    publish.invoke(settlement);
  }

  private record WireFrame(int opcode, byte[] body) {}

  private static List<WireFrame> drainAllFrames(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<WireFrame> out = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          if (raw.length >= 6) {
            int opcode = (raw[4] & 0xFF) | ((raw[5] & 0xFF) << 8);
            byte[] body = new byte[raw.length - 6];
            System.arraycopy(raw, 6, body, 0, body.length);
            out.add(new WireFrame(opcode, body));
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static byte[] encodeStartStageBody(String stageId, int difficulty) {
    return new PacketWriter()
        .u32(ItemHash.of(stageId))
        .u32(difficulty)
        .u8(1)
        .bytes(RoleListBuilder.wstr(""))
        .u8(0)
        .u8(0)
        .u8(1)
        .u8(0)
        .u32(0)
        .u32(0)
        .toByteArray();
  }

  private static void seedCharacterLicenses(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR REPLACE INTO character_stage_license"
              + "(character_id, stage_id, difficulty, oid, license_type, source) VALUES "
              + "(" + characterId + ", 'TestVillage', 'NORMAL', " + (10_000 + characterId) + ", 'OPEN', 'test'),"
              + "(" + characterId + ", '" + ChaosTower.ID + "', 'NORMAL', " + (20_000 + characterId) + ", 'OPEN', 'test')");
    }
  }

  private static int queryInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void seedResources(Path resDir) throws Exception {
    Path formulaDir = Files.createDirectories(resDir.resolve("Common/Script/Formula"));
    Path stageDir = Files.createDirectories(resDir.resolve("Common/Database/Stage"));
    Path dbDir = Files.createDirectories(resDir.resolve("Common/Database"));
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));

    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(
        dbDir.resolve("GeneralInfo.xml"),
        "<allm><GeneralInfo><DefaultLicenses/></GeneralInfo></allm>");
    Files.writeString(
        dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"60\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(
        dbDir.resolve("ArmorGaugeInfo.xml"),
        "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(
        dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/>"
            + "<ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons>"
            + "</item></ToughnessGaugeInfo></allm>");
    Files.writeString(dbDir.resolve("Npc.xml"), "<Root/>");

    Path repoMinimal = Path.of("../resource-minimal").toAbsolutePath().normalize();
    if (!Files.isDirectory(repoMinimal)) {
      repoMinimal = Path.of("resource-minimal").toAbsolutePath().normalize();
    }
    Files.copy(
        repoMinimal.resolve("Common/Script/Formula/NpcStatus.lua"),
        formulaDir.resolve("NpcStatus.lua"));
    Files.copy(
        repoMinimal.resolve("Common/Script/Formula/RequiredValueTable.lua"),
        formulaDir.resolve("RequiredValueTable.lua"));
    Files.copy(
        repoMinimal.resolve("Common/Script/Formula/ScoreFomula.lua"),
        formulaDir.resolve("ScoreFomula.lua"));

    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate>"
            + "<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></allm>\n");
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<Root><StageBuff/></Root>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<Root><StatusDeltaInfo/></Root>");

    StringBuilder floorInfos = new StringBuilder();
    for (int tier = 1; tier <= 10; tier++) {
      floorInfos.append("<item><key value=\"").append(tier).append("\"/><value>");
      for (int f = 1; f <= 20; f++) {
        floorInfos
            .append("<item><key value=\"")
            .append(f)
            .append("\"/><value><NpcStatusBonus>")
            .append("<item><key value=\"AttackPower\"/><value value=\"")
            .append(tier)
            .append("\"/></item>")
            .append("<item><key value=\"MaxHp\"/><value value=\"")
            .append(tier)
            .append("\"/></item>")
            .append("</NpcStatusBonus><RewardId value=\"R1\"/></value></item>");
      }
      floorInfos.append("</value></item>");
    }

    String xml =
        "<Root><ChaosTowerInfo>"
            + "<StageId value=\"" + ChaosTower.ID + "\"/>"
            + "<Enable value=\"true\"/><NpcLevel value=\"60\"/>"
            + "<CandidateStageInfos><item><key value=\"" + TEMPLATE_STAGE
            + "\"/><value value=\"" + TEMPLATE_SECTOR + "\"/></item></CandidateStageInfos>"
            + "<FloorInfos>" + floorInfos + "</FloorInfos>"
            + "<RewardTable><item><key value=\"R1\"/><value>"
            + "<item><key value=\"TowerRewardItem\"/><value value=\"2\"/></item>"
            + "</value></item></RewardTable>"
            + "<SelectBuffListOnFloor/>"
            + "<BuffTable/>"
            + "</ChaosTowerInfo></Root>";
    Files.writeString(dbDir.resolve("ChaosTowerInfo_CN.xml"), xml);
  }

  private static void seedDatabase(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS StageInfo (row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT, "
              + "StageType TEXT, Enable TEXT, EnterLevels TEXT, EnterLevelRange TEXT, "
              + "MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, Level TEXT, "
              + "IsStageLevelByPlayer TEXT, MaxDailyPlayCount TEXT, RandomSector_Enable TEXT, "
              + "RecommandLevel TEXT, QuickServiceNpcPosition TEXT, ClearExp INTEGER DEFAULT 0, "
              + "ClearGold INTEGER DEFAULT 0, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo (row_id INTEGER PRIMARY KEY, "
              + "Id TEXT, StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO StageDifficultySettingInfo(row_id, Id, "
              + "StageClearBonus_ExpBonusRate, StageClearBonus_GoldBonusRate) "
              + "VALUES (1, 'NORMAL', '0', '0')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo (row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT, DefaultQuest TEXT)");
      st.execute("INSERT OR IGNORE INTO ClassInfo(row_id, ClassType, Id, DefaultQuest) VALUES (1, 1, 'Warrior', '')");
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      st.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(quest_id TEXT, event TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER UNIQUE, license_type TEXT, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      st.execute("CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, next_difficulty TEXT, cleared_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, run_id))");
      st.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, return_x REAL, return_y REAL, return_z REAL, return_dir_x REAL, return_dir_z REAL, entered_at TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      st.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER NOT NULL DEFAULT 0, tier TEXT NOT NULL DEFAULT 'BRONZE', sub INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT OR IGNORE INTO vip_level_rule(level, min_point, tier, sub) VALUES(1, 0, 'BRONZE', 1)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT, step_level INTEGER, bonus INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO vip_fatigue_rule(vip_step, step_level, bonus) VALUES('BRONZE', 1, 0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Sector (row_id INTEGER PRIMARY KEY, _ordinal INTEGER DEFAULT 0, "
              + "_parent_table TEXT, _parent_row_id TEXT, Id TEXT, SectorCenterPosition TEXT, "
              + "SectorRebirthPosition TEXT, OverrideQuickServiceNpcPosition TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS PopInfo (row_id INTEGER PRIMARY KEY, _ordinal INTEGER, "
              + "_parent_table TEXT, _parent_type TEXT, _parent_row_id TEXT, NpcId TEXT, "
              + "Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS WarpGate (row_id INTEGER PRIMARY KEY, _ordinal INTEGER, "
              + "_parent_table TEXT, _parent_type TEXT, _parent_row_id TEXT, Id TEXT, "
              + "Position TEXT, Direction TEXT, Radius TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Npc (row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, "
              + "Rank TEXT, Level TEXT, DeltaLevel TEXT, RaceId TEXT, src_file TEXT, "
              + "Unhitable TEXT, Ignorable TEXT, AiScript TEXT, HpGaugeLine TEXT, _parent_type TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS NamedNpc (row_id INTEGER PRIMARY KEY, Id TEXT, "
              + "BaseNpcId TEXT, Rank TEXT, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS RaceInfo (row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS npc_vital_default (npc_id TEXT PRIMARY KEY, "
              + "absolute_hp REAL, hp_rate REAL, little_hp INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS npc_vital_race (race_id TEXT PRIMARY KEY, hp_rate REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, "
              + "ItemLevel TEXT, MaxStackCount TEXT, MaxPossessionLimit TEXT, "
              + "EquipInfo_MaxDurability TEXT, EquipInfo_EquipPart TEXT, EquipInfo_BaseStatusId TEXT, "
              + "EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, src_file TEXT, "
              + "Category TEXT, InventoryTab TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map (code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL DEFAULT 'ACCOUNT')");
      st.execute(
          "INSERT OR IGNORE INTO inventory_tab_map(code, tab_value, scope) VALUES ('CONSUMABLE', 1, 'ACCOUNT')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL,kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(instance_id,kind,status_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_detail (equip_id INTEGER PRIMARY KEY,item_def_id TEXT NOT NULL,name_key TEXT,name_cn TEXT,icon_path TEXT,mesh_path TEXT,item_level INTEGER,grade TEXT,equip_category TEXT,equip_part TEXT,base_status_id TEXT,drop_model_category TEXT,attack_power REAL,uid_lo INTEGER,uid_mid INTEGER,uid_hi INTEGER,src_file TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY,required_exp INTEGER NOT NULL CHECK(required_exp>0),source TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY,skill_points INTEGER NOT NULL CHECK(skill_points>=0),updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER NOT NULL,event_key TEXT NOT NULL,amount INTEGER NOT NULL CHECK(amount>=0),source TEXT NOT NULL,old_level INTEGER NOT NULL,new_level INTEGER NOT NULL,old_exp INTEGER NOT NULL,new_exp INTEGER NOT NULL,old_sp INTEGER NOT NULL,new_sp INTEGER NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,event_key))");
      try {
        st.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
      } catch (Exception ignored) {
        // Column may already exist in schema.
      }
      st.execute(
          "CREATE TABLE IF NOT EXISTS SkillPointInfo (row_id INTEGER PRIMARY KEY, Id TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO SkillPointInfo(row_id, Id) VALUES (1, 'Warrior')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS SkillPointPerLevelInfo (row_id INTEGER PRIMARY KEY, "
              + "_parent_table TEXT, _parent_row_id TEXT, LevelRange TEXT, GainSkillPoint INTEGER)");
      st.execute(
          "INSERT OR IGNORE INTO SkillPointPerLevelInfo(row_id, _parent_table, _parent_row_id, "
              + "LevelRange, GainSkillPoint) VALUES (1, 'SkillPointInfo', '1', '(1,70)', 5)");
      st.execute(
          "INSERT OR IGNORE INTO gameplay_setting(key, value) VALUES ('character.max_level', '70'),('progression.max_level', '70')");
      for (int lv = 1; lv <= 70; lv++) {
        st.execute(
            "INSERT OR IGNORE INTO character_exp_curve(level, required_exp, source) VALUES ("
                + lv + ", " + (lv * 10000) + ", 'test')");
      }
      st.execute(
          "CREATE TABLE IF NOT EXISTS Quest (row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, "
              + "src_file TEXT, AcceptNpc TEXT, CompleteNpc TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_rule_definition (quest_id TEXT PRIMARY KEY, category TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY,definition_xml TEXT NOT NULL,source TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,title_id TEXT NOT NULL,source_quest TEXT NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,UNIQUE(character_id,title_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL,status_key TEXT NOT NULL,value INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(character_id,status_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER NOT NULL,equip_part TEXT NOT NULL,source_quest TEXT NOT NULL,PRIMARY KEY(character_id,equip_part))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_equip_part_enum(name TEXT PRIMARY KEY,wire_value INTEGER NOT NULL,source TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip (account_id INTEGER PRIMARY KEY, "
              + "vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");

      st.execute(
          "INSERT OR REPLACE INTO StageInfo(row_id,Id,Type,StageType,Enable,EnterLevels,"
              + "EnterLevelRange,MinimumLevelToGetLicense,OpenAllDifficultiesByLevelUp,Level,"
              + "IsStageLevelByPlayer,MaxDailyPlayCount,RandomSector_Enable,src_file) VALUES "
              + "(1,'" + TEMPLATE_STAGE + "','STAGE','STAGE','true','(1,70)','(1,70)','1','true','60','false','0','false','s1.xml'),"
              + "(2,'" + ChaosTower.ID + "','STAGE','STAGE','true','(1,70)','(1,70)','1','true','60','false','5','false','tower.xml'),"
              + "(3,'TestVillage','VILLAGE','VILLAGE','true','(1,70)','(1,70)','1','true','1','false','0','false','v.xml')");
      // Only NORMAL is configured in stage_difficulty_rule for ChaosTower_Rank and Ep01Stage01
      st.execute(
          "INSERT OR REPLACE INTO stage_difficulty_rule(stage_id, difficulty) VALUES "
              + "('TestVillage','NORMAL'),"
              + "('" + TEMPLATE_STAGE + "','NORMAL'),"
              + "('" + ChaosTower.ID + "','NORMAL')");
      st.execute(
          "INSERT OR REPLACE INTO Sector(row_id,_parent_table,_parent_row_id,Id,"
              + "SectorCenterPosition,SectorRebirthPosition) VALUES "
              + "(10,'StageInfo','1','" + TEMPLATE_SECTOR + "','(0,0,0)','(0,0,0)')");
      st.execute(
          "INSERT OR REPLACE INTO PopInfo(row_id,_ordinal,_parent_table,_parent_type,"
              + "_parent_row_id,NpcId,Position,Direction,LocationId,TeamId) "
              + "VALUES (100,0,'Sector','Apple::Sdb::Sector','10','TestMob_01',"
              + "'(10,0,10)','(0,0,1)','','MONSTER')");
      st.execute(
          "INSERT OR REPLACE INTO WarpGate(row_id,_ordinal,_parent_table,_parent_type,"
              + "_parent_row_id,Id,Position,Direction,Radius) "
              + "VALUES (200,0,'Sector','Apple::Sdb::Sector','10','Gate1','(20,0,20)','(0,0,1)','5')");
      st.execute(
          "INSERT OR REPLACE INTO Npc(row_id,Id,ClassType,Rank,Level,DeltaLevel,RaceId,"
              + "src_file,Unhitable,Ignorable,AiScript,HpGaugeLine,_parent_type) "
              + "VALUES (1,'TestMob_01','WARRIOR','NORMAL','60','0','HUMAN','Npc.xml','0','false','AI_Test','1','')");
      st.execute(
          "INSERT OR REPLACE INTO npc_vital_default(npc_id,absolute_hp,hp_rate,little_hp) "
              + "VALUES ('TestMob_01',1000.0,1.0,0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_settlement_run(character_id INTEGER NOT NULL,run_id "
              + "TEXT NOT NULL,stage_id TEXT NOT NULL,difficulty TEXT NOT NULL,clear_rank TEXT "
              + "NOT NULL,rule_id TEXT NOT NULL,stage_level INTEGER NOT NULL,vip_active INTEGER "
              + "NOT NULL,reward_count INTEGER NOT NULL,card_count INTEGER NOT NULL,chosen_index "
              + "INTEGER,receipt BLOB,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,claimed_at "
              + "TEXT,PRIMARY KEY(character_id,run_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_settlement_reward(character_id INTEGER NOT NULL,"
              + "run_id TEXT NOT NULL,card_index INTEGER NOT NULL,reward_index INTEGER NOT NULL,"
              + "reward_type INTEGER NOT NULL,kind TEXT NOT NULL,item_id TEXT NOT NULL,"
              + "item_row_id INTEGER NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,"
              + "grade TEXT NOT NULL,item_level INTEGER NOT NULL,inventory_id INTEGER,"
              + "PRIMARY KEY(character_id,run_id,card_index,reward_index))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_settlement_reward_status(character_id INTEGER NOT NULL,"
              + "run_id TEXT NOT NULL,card_index INTEGER NOT NULL,reward_index INTEGER NOT NULL,"
              + "status_key TEXT NOT NULL,value REAL NOT NULL,"
              + "PRIMARY KEY(character_id,run_id,card_index,reward_index,status_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_settlement_receipt(character_id INTEGER NOT NULL,"
              + "run_id TEXT NOT NULL,card_index INTEGER NOT NULL,body BLOB NOT NULL,"
              + "PRIMARY KEY(character_id,run_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS solo_run_performance(character_id INTEGER NOT NULL,"
              + "run_id TEXT NOT NULL,kills INTEGER NOT NULL,hits INTEGER NOT NULL,"
              + "deaths INTEGER NOT NULL,score INTEGER NOT NULL,tier TEXT NOT NULL,"
              + "PRIMARY KEY(character_id,run_id))");
      // Matches stage_difficulty_enum.tsv: 1..9 exist, wire_value=10 does NOT exist
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum (wire_value INTEGER PRIMARY KEY, name TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO stage_difficulty_enum(wire_value,name) VALUES "
              + "(1,'NORMAL'),(2,'CHALLENGE'),(3,'MASTER'),(4,'EXPERT'),(5,'HARD'),"
              + "(6,'VERY_HARD'),(7,'HELL'),(8,'EXTREME'),(9,'HERO')");
      st.execute(
          "INSERT OR REPLACE INTO ItemInfo(row_id,Id,Grade,ItemLevel,MaxStackCount,"
              + "MaxPossessionLimit,EquipInfo_MaxDurability,Category,InventoryTab) VALUES "
              + "(1,'TowerRewardItem','RARE','60','99','0','0','MATERIAL','CONSUMABLE'),"
              + "(2,'Event_Bind_EnhanceStone','RARE','60','999','0','0','MATERIAL','CONSUMABLE')");
    }
  }

  private static long asLong(Map<String, Object> map, String key) {
    Object value = map.get(key);
    check(value instanceof Number, "expected numeric field " + key + ", got " + value);
    return ((Number) value).longValue();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asMap(Map<String, Object> map, String key) {
    Object value = map.get(key);
    check(value instanceof Map<?, ?>, "expected map field " + key + ", got " + value);
    return (Map<String, Object>) value;
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static void deleteRecursively(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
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
