// 【模块职责】无头回归测试：验证四条完整切图路径（0x67EE/0xD20F/0x943F/0x16B4跨图）与发包失败清理的 LoadingGate 完整闭环。
// 【上游入口与下游输出】基于 EmbeddedChannel 与临时 SQLite 库，通过 GameHandler.onPacket 与 CrossStageTransfer 驱动真实分发链路。
// 【线程模型与不变量】所有状态隔离在临时目录与内存 Channel，校验旧 0xF704 不跨图重放、加载窗拦截非白名单包、加载完成帧关闭门禁。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整切图开闸、关闸或白名单策略后，须同步运行本测试与 ZenithDispatchRegression。
package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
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
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L138LoadingGateFullTransferTest {
  private static final int OP_STAGE_ENTER = 0x67EE;
  private static final int OP_STAGE_ENTER_MID = 0xD20F;
  private static final int OP_RETURN_VILLAGE = 0x943F;
  private static final int OP_STAGE_LOAD_REQUEST = 0xFE97;
  private static final int OP_ACTORS_LOADED = 0x9033;
  private static final int OP_ENHANCE = 0xE61E;
  private static final int OP_SHOP = 0x2878;
  private static final int OP_CHANGE_SECTOR = 0xD753;
  private static final int OP_GATED_STALE = 0xF704;
  private static final int OP_GATED_NEW = 0x4BE3;
  private static final int OP_JOIN_VILLAGE = 0xA425;
  private static final int OP_START_STAGE = 0x8D99;
  private static final int OP_RETURN_VILLAGE_OK = 0x2B67;
  private static final int OP_CLOCK = 0xEB45;

  private static int checks;

  private L138LoadingGateFullTransferTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("l138-loading-gate-");
    var config = buildConfig(dir.resolve("test.db"), dir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    try {
      seedTempResources(dir);
      seedTempDb(db);
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);

      testInitialStageEnterOpensGateAndAllowsMidEntry(handler, ctx, channel);
      testStageEnterMidDiscardsStaleReopensGateAndClosesOnLoad(handler, ctx, channel);
      testStageEnterMidRestartPreservesLoadingGateAndResetsOldRun(handler, ctx, channel);
      testReturnVillageDiscardsStaleReopensGateAndClosesOnLoad(handler, ctx, channel);
      testCrossStageDungeonDiscardsStaleReopensGateAndClosesOnLoad(handler, ctx, channel);
      testCrossStageVillageDiscardsStaleReopensGateAndClosesOnLoad(handler, ctx, channel);
      testSendFailureCleanupDiscardsOpenGate(ctx);

      System.out.println("PASS L138LoadingGateFullTransferTest checks=" + checks);
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDir(dir);
    }
  }

  private static void testInitialStageEnterOpensGateAndAllowsMidEntry(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newSelectedSession(ctx, channel, 1L);
    List<Integer> enterOps = dispatch(handler, session, channel, new Packet(OP_STAGE_ENTER, new byte[0]));
    check(enterOps.contains(OP_JOIN_VILLAGE), "0x67EE emits 0xA425 JoinVillage: " + enterOps);
    check(session.gate().isOpen(), "0x67EE opens LoadingGate before 0xFE97/0x9033");

    assertNonWhitelistedBlocked(handler, session, channel, "0x67EE");

    // 0xD20F is whitelisted during loading and must pass through without incrementing blocked hits.
    long hitsBeforeMid = blockedHits(handler);
    List<Integer> midOps = dispatch(
        handler, session, channel, startStagePacket("StageA", 1, true, false));
    check(blockedHits(handler) == hitsBeforeMid, "0xD20F allowed during 0x67EE loading window");
    check(midOps.contains(OP_START_STAGE), "0xD20F after 0x67EE emits 0x8D99 StartStage: " + midOps);
    check(session.gate().isOpen(), "0xD20F keeps LoadingGate open until client load ack");

    dispatch(handler, session, channel, new Packet(OP_STAGE_LOAD_REQUEST, new byte[0]));
    dispatch(handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
    check(!session.gate().isOpen(), "0xFE97/0x9033 closes LoadingGate after 0x67EE->0xD20F");
  }

  private static void testStageEnterMidDiscardsStaleReopensGateAndClosesOnLoad(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("VillageUnlocked");
    session.combatSector("Sector01");
    session.villageEntry(true);
    suspendStalePacket(session, "stale-before-0xD20F");

    List<Integer> ops = dispatch(
        handler, session, channel, startStagePacket("StageA", 1, false, false));
    check(ops.contains(OP_START_STAGE), "0xD20F emits 0x8D99 StartStage: " + ops);
    check(!session.villageEntry() && "StageA".equals(session.currentStage()),
        "0xD20F transitions session into StageA");
    check(session.gate().isOpen(), "0xD20F reopens LoadingGate after resetRun");

    assertNonWhitelistedBlocked(handler, session, channel, "0xD20F");

    List<Integer> loadReqOps = dispatch(
        handler, session, channel, new Packet(OP_STAGE_LOAD_REQUEST, new byte[0]));
    List<Integer> loadedOps = dispatch(
        handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
    check(!session.gate().isOpen(), "0xFE97/0x9033 closes LoadingGate after 0xD20F");
    check(!loadReqOps.contains(OP_GATED_STALE) && !loadedOps.contains(OP_GATED_STALE),
        "0xD20F discards stale 0xF704 without replay");
  }

  private static void testStageEnterMidRestartPreservesLoadingGateAndResetsOldRun(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.dungeonRunId("run-before-restart");
    session.clearedSectors().add("Sector01");
    session.pendingSectorName("Sector02");
    suspendStalePacket(session, "stale-before-0xD20F-restart");

    List<Integer> ops = dispatch(
        handler, session, channel, startStagePacket("StageA", 1, false, true));
    check(ops.contains(OP_START_STAGE), "0xD20F restart emits 0x8D99 StartStage: " + ops);
    check(session.clearedSectors().isEmpty() && session.pendingSectorName() == null,
        "0xD20F restart clears previous run sector state");
    check(session.gate().isOpen(), "0xD20F restart keeps LoadingGate open after StartStage");
    check(session.gate().bufferedFrames() == 0,
        "0xD20F restart discards stale buffered packets before reopening gate");

    assertNonWhitelistedBlocked(handler, session, channel, "0xD20F-restart");

    ctx.sendPacket(session, new Packet(OP_GATED_NEW, new byte[] {5, 6, 7, 8}));
    List<Integer> immediateOps = drainOpcodes(channel);
    check(immediateOps.isEmpty() && session.gate().bufferedFrames() == 1,
        "0xD20F restart buffers gated outbound packet during loading window");

    List<Integer> loadReqOps = dispatch(
        handler, session, channel, new Packet(OP_STAGE_LOAD_REQUEST, new byte[0]));
    List<Integer> loadedOps = dispatch(
        handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
    check(!session.gate().isOpen(), "0xFE97/0x9033 closes LoadingGate after 0xD20F restart");
    check(!loadReqOps.contains(OP_GATED_STALE) && !loadedOps.contains(OP_GATED_STALE),
        "0xD20F restart discards stale 0xF704 without replay");
    check(loadReqOps.contains(OP_GATED_NEW) || loadedOps.contains(OP_GATED_NEW),
        "0xD20F restart flushes gated outbound packet on load completion");
  }

  private static void testReturnVillageDiscardsStaleReopensGateAndClosesOnLoad(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.dungeonRunId("run-return-village");
    suspendStalePacket(session, "stale-before-0x943F");

    List<Integer> ops = dispatch(handler, session, channel, new Packet(OP_RETURN_VILLAGE, new byte[0]));
    check(ops.contains(OP_RETURN_VILLAGE_OK), "0x943F emits 0x2B67 ReturnVillage ok: " + ops);
    check(session.villageEntry() && "VillageUnlocked".equals(session.currentStage()),
        "0x943F transitions session to VillageUnlocked");
    check(session.gate().isOpen(), "0x943F reopens LoadingGate after discarding old dungeon gate");

    assertNonWhitelistedBlocked(handler, session, channel, "0x943F");

    List<Integer> loadedOps = dispatch(
        handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
    check(!session.gate().isOpen(), "0x9033 closes LoadingGate after 0x943F");
    check(!loadedOps.contains(OP_GATED_STALE), "0x943F discards stale 0xF704 without replay");
  }

  private static void testCrossStageDungeonDiscardsStaleReopensGateAndClosesOnLoad(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.dungeonRunId("run-cross-dungeon");
    suspendStalePacket(session, "stale-before-cross-dungeon");

    var dest = new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
    List<Integer> ops = invokeCrossStage(handler, session, channel, "StageA", "Sector01", "WarpGate01", dest);
    check(ops.contains(OP_START_STAGE) && ops.contains(OP_CLOCK),
        "0x16B4 cross-stage dungeon emits StartStage and clock: " + ops);
    check("StageB".equals(session.currentStage()) && !session.villageEntry(),
        "0x16B4 cross-stage dungeon updates session to StageB");
    check(session.gate().isOpen(), "0x16B4 cross-stage dungeon reopens LoadingGate");

    assertNonWhitelistedBlocked(handler, session, channel, "0x16B4-dungeon");

    List<Integer> loadReqOps = dispatch(
        handler, session, channel, new Packet(OP_STAGE_LOAD_REQUEST, new byte[0]));
    List<Integer> loadedOps = dispatch(
        handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
    check(!session.gate().isOpen(), "0xFE97/0x9033 closes LoadingGate after cross-stage dungeon");
    check(!loadReqOps.contains(OP_GATED_STALE) && !loadedOps.contains(OP_GATED_STALE),
        "0x16B4 cross-stage dungeon discards stale 0xF704 without replay");
  }

  private static void testCrossStageVillageDiscardsStaleReopensGateAndClosesOnLoad(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("StageB");
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.dungeonRunId("run-cross-village");
    suspendStalePacket(session, "stale-before-cross-village");

    var dest = new StageInfoDao.Destination("VillageUnlocked", "Sector01", "WarpGate01");
    List<Integer> ops = invokeCrossStage(handler, session, channel, "StageB", "Sector01", "WarpGate01", dest);
    check(ops.contains(OP_JOIN_VILLAGE) && ops.contains(OP_CLOCK),
        "0x16B4 cross-stage village emits JoinVillage and clock: " + ops);
    check("VillageUnlocked".equals(session.currentStage()) && session.villageEntry(),
        "0x16B4 cross-stage village updates session to VillageUnlocked");
    check(session.gate().isOpen(), "0x16B4 cross-stage village reopens LoadingGate");

    assertNonWhitelistedBlocked(handler, session, channel, "0x16B4-village");

    List<Integer> loadedOps = dispatch(
        handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
    check(!session.gate().isOpen(), "0x9033 closes LoadingGate after cross-stage village");
    check(!loadedOps.contains(OP_GATED_STALE),
        "0x16B4 cross-stage village discards stale 0xF704 without replay");
  }

  private static void testSendFailureCleanupDiscardsOpenGate(GameContext ctx) throws Exception {
    EmbeddedChannel failingChannel = new EmbeddedChannel();
    try {
      Session session = newSelectedSession(ctx, failingChannel, 1L);
      suspendStalePacket(session, "before-send-failure");
      check(session.gate().isOpen(), "precondition: gate open before send failure cleanup");

      Class<?> router = Class.forName("org.jfzr.handler.StageLifecycleRouter");
      Method cleanup = router.getDeclaredMethod("cleanupAfterSendFailure", Session.class);
      cleanup.setAccessible(true);
      cleanup.invoke(null, session);

      check(!session.gate().isOpen(), "cleanupAfterSendFailure discards open LoadingGate");
      check(!failingChannel.isOpen(), "cleanupAfterSendFailure closes channel");
    } finally {
      failingChannel.finishAndReleaseAll();
    }
  }

  private static void assertNonWhitelistedBlocked(
      GameHandler handler, Session session, EmbeddedChannel channel, String label) throws Exception {
    long hitsBefore = blockedHits(handler);
    List<Integer> enhanceOps = dispatch(handler, session, channel, new Packet(OP_ENHANCE, new byte[0]));
    List<Integer> shopOps = dispatch(handler, session, channel, new Packet(OP_SHOP, new byte[0]));
    List<Integer> sectorOps = dispatch(handler, session, channel, new Packet(OP_CHANGE_SECTOR, new byte[0]));
    long hitsAfter = blockedHits(handler);
    check(hitsAfter == hitsBefore + 3,
        label + " blocks 0xE61E/0x2878/0xD753 (expected +3 hits, got +" + (hitsAfter - hitsBefore) + ")");
    check(enhanceOps.isEmpty() && shopOps.isEmpty() && sectorOps.isEmpty(),
        label + " emits zero frames for blocked packets");
  }

  private static void suspendStalePacket(Session session, String reason) {
    check(session.gate().open(reason), "precondition: open LoadingGate for " + reason);
    check(session.gate().intercept(OP_GATED_STALE, new byte[] {1, 2, 3, 4}),
        "precondition: suspend stale 0xF704 for " + reason);
  }

  private static List<Integer> invokeCrossStage(
      GameHandler handler, Session session, EmbeddedChannel channel,
      String fromStage, String fromSector, String fromGate, StageInfoDao.Destination dest)
      throws Exception {
    Class<?> crossStage = Class.forName("org.jfzr.handler.CrossStageTransfer");
    Method useLink = crossStage.getDeclaredMethod(
        "useCrossStageLink", GameHandler.class, Session.class,
        String.class, String.class, String.class, StageInfoDao.Destination.class);
    useLink.setAccessible(true);
    Throwable[] thrown = new Throwable[1];
    channel.eventLoop().execute(() -> {
      try {
        useLink.invoke(null, handler, session, fromStage, fromSector, fromGate, dest);
      } catch (Throwable ex) {
        thrown[0] = ex;
      }
    });
    channel.runPendingTasks();
    if (thrown[0] != null) {
      throw new RuntimeException("useCrossStageLink failed", thrown[0]);
    }
    return drainOpcodes(channel);
  }

  private static List<Integer> dispatch(
      GameHandler handler, Session session, EmbeddedChannel channel, Packet packet) {
    channel.eventLoop().execute(() -> handler.onPacket(session, packet));
    channel.runPendingTasks();
    return drainOpcodes(channel);
  }

  private static long blockedHits(GameHandler handler) throws Exception {
    Method m = GameHandler.class.getDeclaredMethod("loadingGateBlockedHits");
    m.setAccessible(true);
    return (long) m.invoke(handler);
  }

  private static Packet startStagePacket(
      String stageId, int difficulty, boolean firstEntry, boolean restart) {
    return new Packet(
        OP_STAGE_ENTER_MID,
        new PacketWriter()
            .u32(Integer.toUnsignedLong(ItemHash.of(stageId)))
            .u32(difficulty)
            .u8(firstEntry ? 1 : 0)
            .bytes(RoleListBuilder.wstr(""))
            .u8(restart ? 1 : 0)
            .u8(0)
            .u8(0)
            .u8(0)
            .u32(0)
            .u32(0)
            .toByteArray());
  }

  private static Session newSelectedSession(GameContext ctx, EmbeddedChannel channel, long charId) {
    Session session = new Session("l138-" + charId, channel, Stage.GAME);
    session.account("l138User");
    session.accountId(1L);
    ctx.sessions().claimAccountOwnership(session);
    session.playerSerial(1001);
    var role = ctx.characters().findById(charId);
    check(role != null, "seeded character exists");
    session.selectCharacter(role);
    session.dungeonDifficulty(1);
    return session;
  }

  private static void seedTempDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, Scale TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Visible TEXT, QuestId TEXT, QuestType TEXT, MinimumDifficulty TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, DefaultQuest TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, CompleteNpc TEXT, AcceptNpc TEXT, StageIds TEXT, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, stage_id TEXT, difficulty TEXT, origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, on_notice INTEGER DEFAULT 0, notice_order INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT, completed_at INTEGER, submitted_at INTEGER, archived_at INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_title(character_id INTEGER, oid INTEGER, title_id TEXT, source_quest TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER, equip_part TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS sector_frame_segment(stage_id TEXT, sector_id TEXT, phase TEXT, start_frame INTEGER, end_frame INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_frame_segment(stage_id TEXT, phase TEXT, start_frame INTEGER, end_frame INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, slot TEXT, item_id TEXT, enhance INTEGER DEFAULT 0, PRIMARY KEY(character_id, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      s.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      s.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");

      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','VillageUnlocked'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false')");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test'),('CHALLENGE',2,'test')");
      s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'StageA','STAGE','Sector01','(0,0)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'StageB','STAGE','Sector01','(1,2)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(3,'VillageUnlocked','VILLAGE','Sector01','(3,4)','(0,0,8,8)','0','0','1','false','false','0','1','false','','','')");
      for (int i = 1; i <= 3; i++) {
        s.execute("INSERT OR IGNORE INTO Sector VALUES(" + i + ",'StageInfo','" + i + "','0','Sector01','(0,0,0)','sector_" + i + "','false')");
      }
      for (int i = 1; i <= 2; i++) {
        s.execute("INSERT OR IGNORE INTO PopInfo VALUES(" + i + ",'Sector','" + i + "','Apple::Sdb::Sector','0','TestGoblin','(2,0,2)','(0,0,1)','','1')");
      }
      s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('StageA','NORMAL'),('StageB','NORMAL')");
      s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point) VALUES(1,'l138User','x',0)");
      s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroL138',1,5,0,100)");
      s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'VillageUnlocked')");
      s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageA','NORMAL',1,0,'TEST')");
      s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageB','NORMAL',2,0,'TEST')");
    }
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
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

  private static void seedTempResources(Path root) throws Exception {
    Path formulaDir = root.resolve("Common/Script/Formula");
    Path stageDir = root.resolve("Common/Database/Stage");
    Files.createDirectories(formulaDir);
    Files.createDirectories(stageDir);
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 10;\n");
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate>"
            + "<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></allm>\n");
  }

  private static void deleteTempDir(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (java.io.IOException ex) {
          throw new java.io.UncheckedIOException(ex);
        }
      });
    }
  }

  private static void check(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }
}
