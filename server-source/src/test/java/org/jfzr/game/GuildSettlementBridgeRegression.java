// 【模块职责】专项回归验证远征单事务周锁状态机、并发退会防 TOCTOU、周榜/软删/退会过滤与战斗结算桥接幂等契约。
// 【上游入口与下游输出】经 GuildHandler、GuildExpeditionService、GuildRankStore 与 GuildCompetitionStore 在隔离 SQLite 核验。
// 【线程模型与不变量】独立临时库与并发线程池；严禁未捕获 BusinessRejectionException 或 SQLITE_BUSY 死锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更远征周锁、排行榜过滤或结算桥接幂等契约后运行本回归。

package org.jfzr.game;

import static org.jfzr.testing.SqliteFixture.executeSql;
import static org.jfzr.testing.SqliteFixture.longOrZero;

import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.GuildCompetitionStore;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.GuildRankStore;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildSettlementBridgeRegression {
  private GuildSettlementBridgeRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-settlement-bridge-");
    Path dbPath = dir.resolve("settlement_bridge.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      createGuildTables(db);
      runAllChecks(dir, dbPath, db);
      System.out.println("PASS: GuildSettlementBridgeRegression");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void runAllChecks(Path dir, Path dbPath, Database db) throws Exception {
    var accounts = new AccountDao(db);
    var characters = new CharacterDao(db);
    var acc = accounts.findOrCreate("bridge_acc", "");
    var master = characters.create(acc.id(), 0, "BridgeMaster", 11);
    var memberA = characters.create(acc.id(), 1, "BridgeMemberA", 11);
    var deletedMember = characters.create(acc.id(), 2, "BridgeSoftDeleted", 11);
    var leaver = characters.create(acc.id(), 3, "BridgeLeaver", 11);
    var rivalMaster = characters.create(acc.id(), 4, "RivalMaster", 11);

    int guildId = (int) insertGuild(db, "BridgeGuild", master.id(), 5, 0);
    int rivalGuildId = (int) insertGuild(db, "RivalGuild", rivalMaster.id(), 5, 0);
    insertMember(db, master.id(), guildId, "MASTER");
    insertMember(db, memberA.id(), guildId, "NORMAL");
    insertMember(db, deletedMember.id(), guildId, "NORMAL");
    insertMember(db, leaver.id(), guildId, "NORMAL");
    insertMember(db, rivalMaster.id(), rivalGuildId, "MASTER");

    P12WaveStateDao dao = new P12WaveStateDao(db);
    var loop = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var ch = new LocalChannel();
    loop.register(ch).syncUninterruptibly();
    ServerConfig cfg = new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135, dbPath.toString(), dir.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
        "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
    GameContext ctx = new GameContext(
        cfg, db, org.jfzr.protocol.WaveSpawner.prepareResourceRoot(dir.toString()));
    try {
      GuildHandler handler = new GuildHandler(ctx);
      Session session = new Session("bridge-e2e", ch, Stage.GAME);
      session.account("bridge_acc");

      verifyConcurrentLeaveToctouAndEligibility(db, dao, leaver, guildId);
      verifyCrossWeekAndWeeklyLockDamageGuard(db, dao, handler, session, master, memberA, guildId);
      verifySoftDeletedExcludedAndRankBoardIsolation(
          db, dao, handler, session, master, memberA, deletedMember, leaver, guildId);
      verifyResolveCharacterGuildIdAfterLeave(db, leaver, guildId);
      verifyIdempotentSettlementBridge(
          db, dao, handler, session, master, memberA, guildId, rivalGuildId);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      ctx.close();
      ch.close().syncUninterruptibly();
      loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void verifyConcurrentLeaveToctouAndEligibility(
      Database db, P12WaveStateDao dao, CharacterDao.Character leaver, int guildId)
      throws Exception {
    // 1. Concurrent leave vs enterExpeditionStage must never leak uncaught BusinessRejectionException
    //    and once removed, subsequent enters must deterministically return RESULT_NO_GUILD.
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      CountDownLatch ready = new CountDownLatch(2);
      CountDownLatch go = new CountDownLatch(1);
      int stageHash = 9501;
      Future<GuildExpeditionService.ExpeditionActionResult> enterFuture = pool.submit(() -> {
        ready.countDown();
        go.await(2, TimeUnit.SECONDS);
        return GuildExpeditionService.enterExpeditionStage(dao, (int) leaver.id(), stageHash, 1000L);
      });
      Future<Void> leaveFuture = pool.submit(() -> {
        ready.countDown();
        go.await(2, TimeUnit.SECONDS);
        try (Connection conn = db.open();
            PreparedStatement ps = conn.prepareStatement("DELETE FROM guild_member WHERE character_id=?")) {
          ps.setLong(1, leaver.id());
          ps.executeUpdate();
        }
        return null;
      });
      ready.await(2, TimeUnit.SECONDS);
      go.countDown();
      var res = enterFuture.get(5, TimeUnit.SECONDS);
      leaveFuture.get(5, TimeUnit.SECONDS);
      require(res != null, "concurrent enter must return structured result");
      if (!res.ok()) {
        require(res.resultCode() == GuildExpeditionService.RESULT_NO_GUILD
            || res.resultCode() == GuildExpeditionService.RESULT_INVALID_STATE,
            "rejected concurrent enter must use standard error code");
      } else {
        // Clean up if enter won the race before delete committed
        executeSql(db, "DELETE FROM guild_expedition_run WHERE run_id=" + res.runId());
      }
      // After leave is committed, enter MUST return RESULT_NO_GUILD and create 0 runs
      var afterLeave = GuildExpeditionService.enterExpeditionStage(dao, (int) leaver.id(), stageHash, 1000L);
      require(afterLeave.resultCode() == GuildExpeditionService.RESULT_NO_GUILD,
          "post-leave enter must return RESULT_NO_GUILD");
      long runCount = 0L;
      try (Connection conn = db.open()) {
        if (org.jfzr.pvp.PvpMatchService.hasTable(conn, "guild_expedition_run")) {
          runCount = longOrZero(db, "SELECT COUNT(*) FROM guild_expedition_run WHERE stage_hash=" + stageHash);
        }
      }
      require(runCount == 0L, "post-leave enter must not create dirty expedition run");
    } finally {
      pool.shutdownNow();
    }
    // Re-insert leaver temporarily for later leave-history test
    insertMember(db, leaver.id(), guildId, "NORMAL");
  }

  private static void verifyCrossWeekAndWeeklyLockDamageGuard(
      Database db, P12WaveStateDao dao, GuildHandler handler, Session session,
      CharacterDao.Character master, CharacterDao.Character memberA, int guildId) throws Exception {
    int stageHash = 9502;
    session.selectCharacter(master);
    var started = handler.enterExpeditionStage(session, stageHash, 1000L);
    require(started.ok(), "start stage 9502");
    long runId = started.runId();

    // Mutate run week_key to an expired week -> damage must be rejected!
    executeSql(db, "UPDATE guild_expedition_run SET week_key='2020-W01' WHERE run_id=" + runId);
    var expiredDmg = handler.reportExpeditionDamage(session, runId, 300L);
    require(!expiredDmg.ok(), "cross-week damage must be rejected");
    require(longOrZero(db, "SELECT boss_remaining_hp FROM guild_expedition_run WHERE run_id=" + runId) == 1000L,
        "expired run HP must remain untouched");

    // Restore current week_key, defeat and settle
    String curWeek = GuildRankStore.currentWeekKey();
    executeSql(db, "UPDATE guild_expedition_run SET week_key='" + curWeek + "' WHERE run_id=" + runId);
    var hit = handler.reportExpeditionDamage(session, runId, 1000L);
    require(hit.ok() && hit.remainingHp() == 0L, "defeat stage 9502");
    var settled = handler.settleExpedition(session, runId, 100L);
    require(settled.ok(), "settle stage 9502");

    // Master is now weekly-locked for stageHash 9502; memberA is unlocked
    var masterReenter = handler.enterExpeditionStage(session, stageHash, 800L);
    require(!masterReenter.ok(), "weekly-locked master cannot re-enter stage 9502");

    session.selectCharacter(memberA);
    var memberARestart = handler.enterExpeditionStage(session, stageHash, 800L);
    require(memberARestart.ok(), "unlocked memberA can start new run");

    session.selectCharacter(master);
    var lockedDamage = handler.reportExpeditionDamage(session, memberARestart.runId(), 200L);
    require(!lockedDamage.ok(), "weekly-locked master damage must be rejected by recordDamageAtomic");
    require(longOrZero(db,
        "SELECT boss_remaining_hp FROM guild_expedition_run WHERE run_id=" + memberARestart.runId()) == 800L,
        "locked damage must not mutate boss HP");
  }

  private static void verifySoftDeletedExcludedAndRankBoardIsolation(
      Database db, P12WaveStateDao dao, GuildHandler handler, Session session,
      CharacterDao.Character master, CharacterDao.Character memberA,
      CharacterDao.Character deletedMember, CharacterDao.Character leaver, int guildId)
      throws Exception {
    int stageHash = 9503;
    session.selectCharacter(master);
    var start = handler.enterExpeditionStage(session, stageHash, 1000L);
    require(start.ok(), "start stage 9503");
    long runId = start.runId();

    // memberA deals 500, deletedMember deals 300, leaver deals 200
    session.selectCharacter(memberA);
    require(handler.reportExpeditionDamage(session, runId, 500L).ok(), "memberA dmg 500");
    session.selectCharacter(deletedMember);
    require(handler.reportExpeditionDamage(session, runId, 300L).ok(), "deletedMember dmg 300");
    session.selectCharacter(leaver);
    require(handler.reportExpeditionDamage(session, runId, 200L).ok(), "leaver dmg 200");

    // Soft-delete deletedMember and remove leaver from guild_member BEFORE settlement
    executeSql(db, "UPDATE game_character SET delete_at='2026-12-30T00:00:00Z' WHERE id=" + deletedMember.id());
    executeSql(db, "DELETE FROM guild_member WHERE character_id=" + leaver.id());

    session.selectCharacter(master);
    var settled = handler.settleExpedition(session, runId, 200L);
    require(settled.ok() && settled.split() != null, "settlement succeeds for remaining alive member");
    require(settled.split().shares().size() == 1
        && settled.split().shares().get(0).characterId() == (int) memberA.id()
        && settled.split().shares().get(0).diamonds() == 200L,
        "100% diamond pool goes to alive active memberA; soft-deleted & leaver excluded");
    require(GuildExpeditionService.walletDiamonds(dao, (int) deletedMember.id()) == 0L,
        "soft-deleted character receives 0 diamonds");
    require(GuildExpeditionService.walletDiamonds(dao, (int) leaver.id()) == 0L,
        "ex-member leaver receives 0 diamonds");

    // Insert an old-week settled run AND an unsettled current-week run with huge clear_points
    // Verify rank board (0x6E65 / 0xD65A) excludes both!
    long oldWeekRun = GuildExpeditionService.startExpedition(dao, guildId, "BridgeGuild", 9504, 100L);
    executeSql(db, "UPDATE guild_expedition_run SET week_key='2020-W01', settled=1, state='CLEARED', "
        + "boss_remaining_hp=0, clear_time_sec=10 WHERE run_id=" + oldWeekRun);
    executeSql(db, "INSERT INTO guild_expedition_contrib(run_id,character_id,player_name,damage_dealt,"
        + "clear_points,diamonds_awarded,updated_at) VALUES(" + oldWeekRun + "," + memberA.id()
        + ",'BridgeMemberA',999999,9999,0,1000)");

    long unsettledRun = GuildExpeditionService.startExpedition(dao, guildId, "BridgeGuild", 9505, 100L);
    executeSql(db, "INSERT INTO guild_expedition_contrib(run_id,character_id,player_name,damage_dealt,"
        + "clear_points,diamonds_awarded,updated_at) VALUES(" + unsettledRun + "," + memberA.id()
        + ",'BridgeMemberA',888888,8888,0,1000)");

    Map<String, Object> rankOv = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(
        dao, (int) master.id(), session,
        new Packet(GuildExpeditionService.OP_MY_RANK_INFO, new byte[0]), rankOv);
    long boardPoints = ((Number) rankOv.get("TotalPoint")).longValue();
    String curWeek = GuildRankStore.currentWeekKey();
    long expectedPoints = longOrZero(db,
        "SELECT COALESCE(SUM(c.clear_points),0) FROM guild_expedition_run r "
            + "JOIN guild_expedition_contrib c ON c.run_id=r.run_id "
            + "WHERE r.guild_id=" + guildId + " AND r.settled=1 AND r.week_key='" + curWeek + "'");
    require(boardPoints == expectedPoints && boardPoints < 8888L,
        "rank board must count only current-week settled runs (got " + boardPoints + ", expected " + expectedPoints + ")");

    // Stage top query for old-week stage 9504 must return empty list
    Map<String, Object> oldStageOv = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(
        dao, (int) master.id(), session,
        new Packet(GuildExpeditionService.OP_STAGE_TOP_RECORDS, new PacketWriter().u32(9504).toByteArray()),
        oldStageOv);
    var topList = (P12BinaryWireCodec.ContainerPayload) oldStageOv.get("TopRecordList");
    require(topList != null && topList.arrayItems().isEmpty(),
        "cross-week settled stage 9504 must not appear in current-week stage top board");
  }

  private static void verifyResolveCharacterGuildIdAfterLeave(
      Database db, CharacterDao.Character leaver, int oldGuildId) throws Exception {
    try (Connection conn = db.open()) {
      int resolved = GuildExpeditionService.resolveCharacterGuildId(conn, (int) leaver.id());
      require(resolved == 0,
          "resolveCharacterGuildId must return 0 after leaving guild, not old guild " + oldGuildId);
    }
  }

  private static void verifyIdempotentSettlementBridge(
      Database db, P12WaveStateDao dao, GuildHandler handler, Session session,
      CharacterDao.Character master, CharacterDao.Character memberA,
      int guildId, int rivalGuildId) throws Exception {
    // 1. Expedition combat bridge (idempotent replay)
    int stageHash = 9506;
    session.selectCharacter(master);
    var start = handler.enterExpeditionStage(session, stageHash, 600L);
    require(start.ok(), "start stage 9506 for bridge");
    require(handler.reportExpeditionDamage(session, start.runId(), 600L).ok(), "defeat stage 9506");

    var expFirst = handler.settleExpeditionCombat(
        session, "exped-settle-9506", start.runId(), 50L, "ExpedStage_9506", 12345L, "BridgeMaster", 25L);
    require(expFirst.ok() && !expFirst.duplicate(), "first expedition bridge settlement succeeds");
    long treasuryAfterExp = GuildExpeditionService.readGuildTreasuryDia(db, guildId);
    require(treasuryAfterExp == 25L, "expedition bridge deposited 25 treasury dia");
    long warAfterExp = GuildRankStore.readMemberWeeklyWarPoint(db, guildId, master.id());
    require(warAfterExp == 6L, "expedition bridge credited weekly war points");

    var expDup = handler.settleExpeditionCombat(
        session, "exped-settle-9506", start.runId(), 50L, "ExpedStage_9506", 12345L, "BridgeMaster", 25L);
    require(expDup.ok() && expDup.duplicate(), "replayed expedition bridge returns duplicate=true");
    require(GuildExpeditionService.readGuildTreasuryDia(db, guildId) == 25L,
        "replayed expedition bridge must not double-deposit treasury");
    require(GuildRankStore.readMemberWeeklyWarPoint(db, guildId, master.id()) == 6L,
        "replayed expedition bridge must not double-credit war points");

    // 2. Guild Boss battle bridge (idempotent replay)
    executeSql(db, "UPDATE game_character SET gold=500000 WHERE id=" + master.id());
    Map<String, Object> summonOv = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(
        dao, (int) master.id(), session,
        new Packet(GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]), summonOv);
    require(Integer.valueOf(0).equals(summonOv.get("Result")), "summon guild boss stage 1");

    var bossFirst = handler.settleGuildBossBattle(session, "boss-battle-1", 1_000_000L, 40L, 30L);
    require(bossFirst.ok() && !bossFirst.duplicate(), "first boss bridge settlement succeeds");
    long bossPts1 = GuildExpeditionService.bossPoint(dao, guildId, master.id());
    long treasuryAfterBoss = GuildExpeditionService.readGuildTreasuryDia(db, guildId);
    require(bossPts1 == 200L, "boss bridge credited 100 damage + 100 clear = 200 bossPoint");
    require(treasuryAfterBoss == 65L, "boss bridge deposited 40 treasury dia (25 + 40 = 65)");

    var bossDup = handler.settleGuildBossBattle(session, "boss-battle-1", 1_000_000L, 40L, 30L);
    require(bossDup.ok() && bossDup.duplicate(), "replayed boss battleId returns duplicate=true");
    require(GuildExpeditionService.bossPoint(dao, guildId, master.id()) == bossPts1,
        "replayed boss bridge must not double-credit bossPoint");
    require(GuildExpeditionService.readGuildTreasuryDia(db, guildId) == 65L,
        "replayed boss bridge must not double-deposit treasury");

    // 3. Siege zone battle bridge (idempotent replay)
    var siegeFirst = handler.settleSiegeZoneBattle(
        session, "siege-battle-101", 101, true, List.of((int) master.id(), (int) memberA.id()), 35L, 50L);
    require(siegeFirst.ok() && !siegeFirst.duplicate() && siegeFirst.primaryValue() == 2L,
        "first siege bridge settlement succeeds for 2 attendees");
    require(longOrZero(db, "SELECT attack_win_count FROM guild_siege_stats WHERE guild_id=" + guildId) == 1L,
        "siege bridge incremented attack_win_count to 1");
    require(GuildExpeditionService.readGuildTreasuryDia(db, guildId) == 100L,
        "siege bridge deposited 35 treasury dia (65 + 35 = 100)");

    var siegeDup = handler.settleSiegeZoneBattle(
        session, "siege-battle-101", 101, true, List.of((int) master.id(), (int) memberA.id()), 35L, 50L);
    require(siegeDup.ok() && siegeDup.duplicate(), "replayed siege battleId returns duplicate=true");
    require(longOrZero(db, "SELECT attack_win_count FROM guild_siege_stats WHERE guild_id=" + guildId) == 1L,
        "replayed siege bridge must not double-increment attack_win_count");
    require(GuildExpeditionService.readGuildTreasuryDia(db, guildId) == 100L,
        "replayed siege bridge must not double-deposit treasury");

    // 4. Competition round bridge (idempotent replay)
    try (Connection conn = db.open()) {
      GuildCompetitionStore.applyCompetition(conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, guildId);
    }
    long warBeforeComp = GuildRankStore.readMemberWeeklyWarPoint(db, guildId, master.id());
    var compFirst = handler.settleCompetitionRound(
        session, "comp-round-1", GuildCompetitionStore.DEFAULT_SEASON_KEY, rivalGuildId,
        1, "CompBridgeStage_01", 29500L, 150, 90, 1, "BridgeGuild", 40, 120, "BridgeMaster");
    require(compFirst.ok() && !compFirst.duplicate(), "first competition round bridge succeeds");
    Map<String, Object> compPts = GuildRankStore.readGuildCompetitionPoints(db, guildId);
    require(Long.valueOf(1040L).equals(compPts.get("RatingPoint"))
        && Long.valueOf(120L).equals(compPts.get("WarPoint")),
        "competition bridge updated rating and war points");
    require(GuildRankStore.readMemberWeeklyWarPoint(db, guildId, master.id()) == warBeforeComp + 120L,
        "competition bridge credited member weekly war point");

    var compDup = handler.settleCompetitionRound(
        session, "comp-round-1", GuildCompetitionStore.DEFAULT_SEASON_KEY, rivalGuildId,
        1, "CompBridgeStage_01", 29500L, 150, 90, 1, "BridgeGuild", 40, 120, "BridgeMaster");
    require(compDup.ok() && compDup.duplicate(), "replayed competition roundId returns duplicate=true");
    Map<String, Object> compPtsAfter = GuildRankStore.readGuildCompetitionPoints(db, guildId);
    require(Long.valueOf(1040L).equals(compPtsAfter.get("RatingPoint"))
        && Long.valueOf(120L).equals(compPtsAfter.get("WarPoint")),
        "replayed competition bridge must not double-credit rating/war points");
    require(GuildRankStore.readMemberWeeklyWarPoint(db, guildId, master.id()) == warBeforeComp + 120L,
        "replayed competition bridge must not double-credit member weekly war points");

    // 5. Standalone idempotent treasury deposit bridge
    var dep1 = GuildExpeditionService.depositTreasuryDiaIdempotent(dao, "treasury-tx-1", guildId, 50L, System.currentTimeMillis());
    var dep2 = GuildExpeditionService.depositTreasuryDiaIdempotent(dao, "treasury-tx-1", guildId, 50L, System.currentTimeMillis());
    require(dep1.ok() && !dep1.duplicate() && dep1.primaryValue() == 150L, "first treasury deposit -> 150");
    require(dep2.ok() && dep2.duplicate() && dep2.primaryValue() == 150L, "replayed treasury deposit -> 150");
    require(GuildExpeditionService.depositGuildTreasuryDia(dao, guildId, Long.MAX_VALUE - 150L) == Long.MAX_VALUE,
        "entire signed-integer treasury range is exact");
    try {
      GuildExpeditionService.depositTreasuryDiaIdempotent(dao, "over-limit", guildId, 1L, 100L);
      throw new AssertionError("unrepresentable deposit was accepted");
    } catch (P12WaveStateDao.BusinessRejectionException rejected) {
      require("TREASURY_OVERFLOW".equals(rejected.getMessage()), "overflow has its own business reason");
    }
    require(longOrZero(db, "SELECT COUNT(*) FROM guild_settlement_idempotency WHERE settlement_id='TREASURY:over-limit'") == 0L,
        "overflow must not reserve the settlement ID");
  }

  private static void createGuildTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id TEXT NOT NULL UNIQUE, "
          + "promotion TEXT NOT NULL DEFAULT '', master_character_id INTEGER, "
          + "level INTEGER NOT NULL DEFAULT 1, capacity INTEGER NOT NULL DEFAULT 50, "
          + "novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0, "
          + "notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '', "
          + "notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member("
          + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '', "
          + "contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0, "
          + "joined_at INTEGER NOT NULL DEFAULT 1)");
    }
  }

  private static long insertGuild(
      Database db, String name, long masterCharId, int level, int novice) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_guild(guild_id,master_character_id,level,novice) VALUES(?,?,?,?)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, name);
      ps.setLong(2, masterCharId);
      ps.setInt(3, level);
      ps.setInt(4, novice);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        require(keys.next(), "insert guild generated key");
        return keys.getLong(1);
      }
    }
  }

  private static void insertMember(Database db, long charId, long guildId, String grade)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(?,?,?,1)")) {
      ps.setLong(1, charId);
      ps.setLong(2, guildId);
      ps.setString(3, grade);
      ps.executeUpdate();
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("GuildSettlementBridgeRegression failed: " + message);
    }
  }
}
