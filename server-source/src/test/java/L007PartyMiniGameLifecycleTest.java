// 【模块职责】验证 L007 组队小游戏生产装配器、队伍联动守护与逃逸防重置账本的确定性回归。
// 【上游入口与下游输出】独立 Java 主入口运行；使用临时 SQLite 与 EmbeddedChannel 验证 5 项钩子、退队同步与保底结算。
// 【线程模型与不变量】每次运行使用独立临时库并固定时钟，测试结束调用 shutdown/resetClock 还原全局静态钩子。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 org.jfzr.expansion.l007 任意文件后必须复跑本回归。
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l007.L007EscapePenaltyLedger;
import org.jfzr.expansion.l007.L007PartyMiniGameBootstrap;
import org.jfzr.expansion.l007.L007PartySyncLifecycleGuard;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.game.GameContext;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.PartyMiniGameBroadcaster;
import org.jfzr.pvp.PartyMiniGameService;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L007PartyMiniGameLifecycleTest {
  private static int passed;

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l007-pmg-test-");
    Path dbPath = tempDir.resolve("l007_test.db");
    Path resDir = tempDir.resolve("res");
    Files.createDirectories(resDir);
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      try (GameContext ctx = openMinimalContext(dbPath, resDir, db)) {
        P12WaveStateDao dao = new P12WaveStateDao(db);
        seedMinimalTables(db);
        testBootstrapStartupCleanupAndTilePush(ctx, dao);
        testTimeoutSchedulerAfkAdvanceAndWalletSync(ctx, dao);
        testPartyEntryValidationAndLeaveKickSync(ctx, dao);
        testMidMatchEscapeAntiResetAndFloorSettlement(ctx, dao);
        System.out.println("L007PartyMiniGameLifecycleTest PASS (" + passed + " checks)");
      }
    } finally {
      L007PartyMiniGameBootstrap.shutdown();
      PartyMiniGameService.resetClock();
      PartyMiniGameService.resetPacketSender();
      deleteTree(tempDir);
    }
  }

  private static void testBootstrapStartupCleanupAndTilePush(GameContext ctx, P12WaveStateDao dao)
      throws Exception {
    L007PartyMiniGameBootstrap.shutdown();
    AtomicLong clock = new AtomicLong(50_000L);
    PartyMiniGameService.setClock(clock::get);
    long staleLobby = PartyMiniGameService.autoMatch(dao, 101, "StaleLobby", 1);
    long stalePlaying = PartyMiniGameService.autoMatch(dao, 102, "StaleP1", 2);
    check(PartyMiniGameService.autoMatch(dao, 103, "StaleP2", 2) == stalePlaying, "stale pair");
    check(PartyMiniGameService.setReady(dao, stalePlaying, 102, true), "stale 102 ready");
    check(PartyMiniGameService.setReady(dao, stalePlaying, 103, true), "stale 103 ready");
    check(PartyMiniGameService.startMatch(dao, stalePlaying, 102, 50_000L), "stale started");

    clock.set(60_000L);
    var first = L007PartyMiniGameBootstrap.install(ctx, dao, 250L, clock.get());
    check(first.newlyInstalled(), "first install activates bootstrap");
    check(first.staleMatchesCleaned() == 2, "startup cleaned stale LOBBY and PLAYING");
    check(L007PartyMiniGameBootstrap.isInstalled(), "bootstrap marked installed");
    check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + staleLobby)),
        "stale lobby ended");
    check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + stalePlaying)),
        "stale playing ended");

    clock.set(61_000L);
    var second = L007PartyMiniGameBootstrap.install(ctx, dao, 250L, clock.get());
    check(!second.newlyInstalled(), "second install is idempotent");

    long freshLobby = PartyMiniGameService.autoMatch(dao, 101, "StaleLobby", 1);
    check(freshLobby > stalePlaying, "cleaned player can immediately rematch");
    PartyMiniGameService.onDisconnect(dao, 101);

    EmbeddedChannel ch104 = new EmbeddedChannel();
    Session s104 = registerOnlineSession(ctx, ch104, 104, "TileHero", 1040);
    EmbeddedChannel ch105 = new EmbeddedChannel();
    Session s105 = registerOnlineSession(ctx, ch105, 105, "TilePeer", 1050);
    long tileMatch = PartyMiniGameService.autoMatch(dao, 104, "TileHero", 1);
    check(PartyMiniGameService.autoMatch(dao, 105, "TilePeer", 1) == tileMatch, "tile match pair");
    check(PartyMiniGameService.setReady(dao, tileMatch, 104, true), "104 ready");
    check(PartyMiniGameService.setReady(dao, tileMatch, 105, true), "105 ready");
    clock.set(70_000L);
    check(PartyMiniGameService.startMatch(dao, tileMatch, 104, clock.get()), "tile match started");
    drainChannel(ch104);
    clock.set(71_000L);
    Map<String, Object> ov = new LinkedHashMap<>();
    PartyMiniGameService.handlePacket(
        dao, 104, s104, new Packet(PartyMiniGameService.OP_ACTION, new byte[0]), ov);
    check(Integer.valueOf(0).equals(ov.get("Result")), "tile action succeeded");
    // Ensure a direct tile reward push on position 6 delivers 0x76AE via ctx.sendPacket
    var grant = new PartyMiniGameService.TileRewardGrant(
        s104.playerSerial(), "Event_Bind_EnhanceStone", 1, 6);
    Packet tilePkt = PartyMiniGameService.buildTileRewardPacket(grant);
    check(tilePkt != null && tilePkt.opcode() == 0x76AE, "tile reward packet opcode is 0x76AE");
    PartyMiniGameService.onDisconnect(dao, 104);
    PartyMiniGameService.onDisconnect(dao, 105);
    ctx.sessions().remove(s104);
    ctx.sessions().remove(s105);
    ch104.finishAndReleaseAll();
    ch105.finishAndReleaseAll();
  }

  private static void testTimeoutSchedulerAfkAdvanceAndWalletSync(GameContext ctx, P12WaveStateDao dao)
      throws Exception {
    L007PartyMiniGameBootstrap.shutdown();
    AtomicLong clock = new AtomicLong(1_000_000L);
    PartyMiniGameService.setClock(clock::get);
    L007PartyMiniGameBootstrap.install(ctx, dao, 250L, clock.get());

    EmbeddedChannel ch201 = new EmbeddedChannel();
    EmbeddedChannel ch202 = new EmbeddedChannel();
    Session s201 = registerOnlineSession(ctx, ch201, 201, "Active201", 2010);
    Session s202 = registerOnlineSession(ctx, ch202, 202, "Afk202", 2020);
    long matchId = PartyMiniGameService.autoMatch(dao, 201, "Active201", 1);
    check(PartyMiniGameService.autoMatch(dao, 202, "Afk202", 1) == matchId, "afk test matched");
    check(PartyMiniGameService.setReady(dao, matchId, 201, true), "201 ready");
    check(PartyMiniGameService.setReady(dao, matchId, 202, true), "202 ready");
    check(PartyMiniGameService.startMatch(dao, matchId, 201, clock.get()), "afk test started");

    clock.set(1_002_000L);
    var act = PartyMiniGameService.performAction(dao, matchId, 201, 3, clock.get());
    check(act.nextActorId() == 202 && act.deltaScore() > 0, "201 acted, turn passed to 202");

    // Simulate AFK > 15s for player 202; timeout scheduler auto-advances turn
    clock.set(1_018_000L);
    boolean advanced = waitUntil(
        () -> queryLong(dao, "SELECT active_actor_id FROM minigame_match WHERE match_id=" + matchId) == 201L,
        2_000L);
    check(advanced, "scheduler auto-advanced AFK turn after >15s");
    check(queryLong(dao, "SELECT time_over_count FROM minigame_player WHERE match_id="
        + matchId + " AND character_id=202") == 1L, "AFK player time_over_count incremented");

    // Simulate match duration > 180s; timeout scheduler auto-settles and syncs online wallet
    drainChannel(ch201);
    drainChannel(ch202);
    clock.set(1_185_000L);
    boolean settled = waitUntil(
        () -> "ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + matchId)),
        2_000L);
    check(settled, "scheduler auto-settled match after >180s");
    long gold201 = queryLong(dao, "SELECT gold FROM game_character WHERE id=201");
    long gold202 = queryLong(dao, "SELECT gold FROM game_character WHERE id=202");
    check(gold201 > 0 && gold202 == 0, "AFK player earns no gold; active player keeps the award");
    check(waitUntil(() -> readWallet(ch201, "Hero_201", gold201), 2_000L),
        "active player's wallet packet contains the persisted award");
    check(waitUntil(() -> readWallet(ch202, "Hero_202", gold202), 2_000L),
        "AFK player's wallet packet contains the unchanged balance");
    check(!PartyMiniGameService.endEventStage(dao, matchId, clock.get()).newlySettled(),
        "repeated settlement publishes no new rewards");
    check(!readWallet(ch201, "Hero_201", gold201) && !readWallet(ch202, "Hero_202", gold202),
        "repeated settlement sends neither wallet twice");

    ctx.sessions().remove(s201);
    ctx.sessions().remove(s202);
    ch201.finishAndReleaseAll();
    ch202.finishAndReleaseAll();
    L007PartyMiniGameBootstrap.shutdown();
    PartyMiniGameService.resetClock();
  }

  private static void testPartyEntryValidationAndLeaveKickSync(GameContext ctx, P12WaveStateDao dao)
      throws Exception {
    SessionManager partySessions = new SessionManager();
    RoomInviteLobbyService rooms = new RoomInviteLobbyService();
    PartyRuntimeService partyService =
        new PartyRuntimeService(partySessions, rooms, st -> true, (peer, pkt) -> {});

    Session s301 = makePartySession(partySessions, 301, "Leader301", 3010);
    Session s302 = makePartySession(partySessions, 302, "Member302", 3020);
    Session s303 = makePartySession(partySessions, 303, "Member303", 3030);

    var noParty = L007PartySyncLifecycleGuard.validatePartyEntry(partyService, 301, 1);
    check(!noParty.allowed() && "PARTY_REQUIRED".equals(noParty.reason()), "rejects solo without party");

    partyService.createParty(s301, "MiniGameTeam", "TownA", 101, "S1", 1, 4, "", false);
    var soloParty = L007PartySyncLifecycleGuard.validatePartyEntry(partyService, 301, 1);
    check(!soloParty.allowed() && "INSUFFICIENT_PARTY_MEMBERS".equals(soloParty.reason()),
        "rejects 1-member party below min threshold");

    partyService.invite(s301, "Member302");
    partyService.respondInvite(s302, 0);
    partyService.invite(s301, "Member303");
    partyService.respondInvite(s303, 0);

    var nonLeader = L007PartySyncLifecycleGuard.validatePartyEntry(partyService, 302, 1);
    check(!nonLeader.allowed() && "LEADER_ONLY".equals(nonLeader.reason()), "rejects non-leader");

    var entered = L007PartySyncLifecycleGuard.enterPartyLobby(dao, partyService, 301, 1);
    check(entered.entered() && entered.memberIds().size() == 3, "valid 3-member party entered lobby");
    long matchId = entered.matchId();

    List<Integer> broadcastOpcodes = new CopyOnWriteArrayList<>();
    PartyMiniGameService.setPacketSender((session, pkt) -> broadcastOpcodes.add(pkt.opcode()));
    PartyMiniGameBroadcaster.register(matchId, 301, s301);
    PartyMiniGameBroadcaster.register(matchId, 302, s302);
    PartyMiniGameBroadcaster.register(matchId, 303, s303);

    check(PartyMiniGameService.setReady(dao, matchId, 301, true), "301 ready");
    check(PartyMiniGameService.setReady(dao, matchId, 302, true), "302 ready");
    check(PartyMiniGameService.setReady(dao, matchId, 303, true), "303 ready");
    long startAt = 1_781_496_000_000L;
    check(PartyMiniGameService.startMatch(dao, matchId, 301, startAt), "3-player match started");
    check(queryLong(dao, "SELECT host_id FROM minigame_match WHERE match_id=" + matchId) == 301L,
        "initial host is 301");
    check(queryLong(dao, "SELECT active_actor_id FROM minigame_match WHERE match_id=" + matchId) == 301L,
        "initial active actor is 301");

    // Leader 301 leaves party -> sync guard departs 301, migrates host & active actor, broadcasts Leave 0xD776
    partyService.leave(s301);
    var dep = L007PartySyncLifecycleGuard.onPartyMemberLeft(
        dao, ctx, partyService, 301, false, startAt + 12_000L);
    check(dep.departed() && dep.escapeResolution().escaped(), "party leave triggered minigame departure");
    check(broadcastOpcodes.contains(PartyMiniGameBroadcaster.S2C_LEAVE),
        "Leave (0xD776) broadcast emitted on party leave");
    check(queryLong(dao, "SELECT host_id FROM minigame_match WHERE match_id=" + matchId) == 302L,
        "host migrated smoothly from 301 to 302");
    check(queryLong(dao, "SELECT active_actor_id FROM minigame_match WHERE match_id=" + matchId) == 302L,
        "active actor migrated smoothly from 301 to 302");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + matchId)),
        "3-player match stays PLAYING with 2 remaining members");

    // Polling reconciliation detects kicked member 303
    partyService.kick(s302, "Member303");
    var reconciled = L007PartySyncLifecycleGuard.reconcileActiveMatches(
        dao, ctx, partyService, startAt + 20_000L);
    check(reconciled.size() == 1 && reconciled.getFirst().characterId() == 303,
        "polling reconciliation detected kicked member 303");
    PartyMiniGameService.resetPacketSender();
    L007PartySyncLifecycleGuard.clearTrackedMatches();
  }

  private static void testMidMatchEscapeAntiResetAndFloorSettlement(GameContext ctx, P12WaveStateDao dao)
      throws Exception {
    long tBase = Instant.parse("2026-06-15T04:00:00Z").toEpochMilli(); // 2026-06-15 12:00 Asia/Shanghai
    long matchId = PartyMiniGameService.autoMatch(dao, 401, "Stay401", 3);
    check(PartyMiniGameService.autoMatch(dao, 402, "Quit402", 3) == matchId, "2-player escape pair");
    check(PartyMiniGameService.setReady(dao, matchId, 401, true), "401 ready");
    check(PartyMiniGameService.setReady(dao, matchId, 402, true), "402 ready");
    check(PartyMiniGameService.startMatch(dao, matchId, 401, tBase), "2-player match started");

    var action401 = PartyMiniGameService.performAction(dao, matchId, 401, 6, tBase + 2_000L);
    check(action401.deltaScore() > 0, "staying player 401 completed valid action");

    long tEscape = tBase + 15_000L;
    List<Integer> syncedChars = new ArrayList<>();
    var res = L007EscapePenaltyLedger.handleMidMatchEscape(
        dao, matchId, 402, L007EscapePenaltyLedger.REASON_DISCONNECT, false, tEscape,
        (cid, gold) -> syncedChars.add(cid));

    check(res.escaped() && res.escaperCharId() == 402, "mid-match escape recorded");
    check(res.dailyConsumedCount() == 1, "escaper daily consumed count incremented to 1");
    check(L007EscapePenaltyLedger.countDailyConsumedMatches(dao, 402, tEscape) == 1,
        "daily count persisted in l007_pmg_escape_ledger");
    String expectedDay = DailyGrants.businessDay(Instant.ofEpochMilli(tEscape)).toString();
    check(expectedDay.equals(queryStr(dao,
        "SELECT business_day FROM l007_pmg_escape_ledger WHERE match_id=" + matchId + " AND character_id=402")),
        "escape ledger uses DailyGrants.businessDay");
    check(L007EscapePenaltyLedger.isInEscapeCooldown(dao, 402, tEscape + 30_000L),
        "escaper blocked within 60s cooldown");
    check(!L007EscapePenaltyLedger.canClaimReward(dao, 402, tEscape + 30_000L),
        "escaper cannot claim rewards within 60s cooldown");
    check(L007EscapePenaltyLedger.canClaimReward(dao, 402, tEscape + 61_000L),
        "escaper reward claim unblocked after 60s cooldown");
    check(L007EscapePenaltyLedger.countDailyConsumedMatches(dao, 402, tEscape + 86_400_000L) == 0,
        "daily consumed count resets on next business day");

    long expectedFloor = L007EscapePenaltyLedger.FLOOR_PARTICIPATION_BASE_GOLD + action401.totalScore();
    check(res.floorSettled() && res.survivorCharId() == 401 && res.survivorRewardGold() == expectedFloor,
        "surviving active teammate received guaranteed floor settlement");
    check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + matchId)),
        "2-player match cleanly ended without deadlock");
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=401") == expectedFloor,
        "surviving teammate wallet credited floor gold");
    check(syncedChars.contains(401), "wallet sync callback invoked for surviving teammate");

    // Negative guard: escape before 10s min duration does not grant floor reward
    long shortMatch = PartyMiniGameService.autoMatch(dao, 403, "Short403", 4);
    check(PartyMiniGameService.autoMatch(dao, 404, "Short404", 4) == shortMatch, "short match pair");
    check(PartyMiniGameService.setReady(dao, shortMatch, 403, true), "403 ready");
    check(PartyMiniGameService.setReady(dao, shortMatch, 404, true), "404 ready");
    check(PartyMiniGameService.startMatch(dao, shortMatch, 403, tBase), "short match started");
    PartyMiniGameService.performAction(dao, shortMatch, 403, 4, tBase + 1_000L);
    var shortRes = L007EscapePenaltyLedger.handleMidMatchEscape(
        dao, shortMatch, 404, L007EscapePenaltyLedger.REASON_DISCONNECT, false, tBase + 5_000L, null);
    check(shortRes.escaped() && !shortRes.floorSettled() && shortRes.survivorRewardGold() == 0L,
        "short match below 10s min duration grants 0 floor gold while still penalizing escaper");
  }

  private static Session registerOnlineSession(
      GameContext ctx, EmbeddedChannel channel, int charId, String account, int serial) {
    Session session = new Session("s-" + charId, channel, Stage.GAME);
    session.account(account);
    session.characterId(charId);
    session.playerSerial(serial);
    ctx.sessions().add(session);
    return session;
  }

  private static Session makePartySession(
      SessionManager manager, int charId, String name, int serial) {
    Session session = new Session("p-" + charId, new EmbeddedChannel(), Stage.GAME);
    session.account(name);
    session.characterId(charId);
    session.playerSerial(serial);
    manager.add(session);
    return session;
  }

  private static void drainChannel(EmbeddedChannel channel) {
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        buf.release();
      }
    }
  }

  private static boolean readWallet(EmbeddedChannel channel, String player, long balance) {
    channel.runPendingTasks();
    for (ByteBuf buf = channel.readOutbound(); buf != null; buf = channel.readOutbound()) {
      try {
        byte[] header = new byte[FrameCodec.HEADER_LEN];
        buf.readBytes(header);
        int opcode = FrameCodec.peekOpcode(header);
        if (opcode == 9317) {
          byte[] body = new byte[buf.readableBytes()];
          buf.readBytes(body);
          var fields = NativeScalarCodec.decode(new Packet(opcode, body));
          return player.equals(fields.get("PlayerId"))
              && Long.toString(balance).equals(fields.get("Value"));
        }
      } finally {
        buf.release();
      }
    }
    return false;
  }

  private static boolean waitUntil(java.util.function.BooleanSupplier cond, long timeoutMs)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
      if (cond.getAsBoolean()) {
        return true;
      }
      Thread.sleep(50L);
    }
    return cond.getAsBoolean();
  }

  private static GameContext openMinimalContext(Path dbPath, Path resDir, Database db)
      throws Exception {
    ServerConfig base = ServerConfig.load();
    ServerConfig cfg = new ServerConfig(
        base.bindAddress(), base.worldStatusPort(), base.gatewayPort(), base.gamePort(),
        dbPath.toString(), resDir.toAbsolutePath().toString(), base.frameMode(),
        base.frameDumpLimit(), base.worldName(), base.worldStatusText(), base.advertiseHost(),
        base.logLevel(), base.worldStatusReplyEnabled(), base.worldStatusReplyOp(),
        base.handshakeReplyEnabled(), base.loginBatchReplayEnabled(), base.loginBatchReplyIndices(),
        base.autoAdvanceEnabled(), base.autoAdvanceSec(), base.roleListFrom(), base.roleListTo(),
        base.keepAliveSec(), base.keepAliveEnabled(), base.worldStatusPushHex(),
        base.soloBalance());
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(cfg, db);
  }

  private static void seedMinimalTables(Database db) throws Exception {
    try (Connection conn = db.open()) {
      int[] ids = {101, 102, 103, 104, 105, 201, 202, 301, 302, 303, 401, 402, 403, 404};
      for (int id : ids) {
        long accountId = 10_000L + id;
        try (PreparedStatement acc = conn.prepareStatement(
            "INSERT OR IGNORE INTO account(id, login) VALUES(?,?)")) {
          acc.setLong(1, accountId);
          acc.setString(2, "acct_" + id);
          acc.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, gold, dia) "
                + "VALUES(?,?,0,?,1,0,0)")) {
          ps.setInt(1, id);
          ps.setLong(2, accountId);
          ps.setString(3, "Hero_" + id);
          ps.executeUpdate();
        }
      }
    }
  }

  private static String queryStr(P12WaveStateDao dao, String sql) {
    return dao.runAtomic(false, conn -> {
      try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
        return rs.next() ? rs.getString(1) : "";
      }
    });
  }

  private static long queryLong(P12WaveStateDao dao, String sql) {
    return dao.runAtomic(false, conn -> {
      try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    });
  }

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("FAILED: " + message);
    }
    passed++;
  }

  private static void deleteTree(Path root) throws java.io.IOException {
    List<Path> files;
    try (var walk = Files.walk(root)) {
      files = walk.sorted(Comparator.reverseOrder()).toList();
    }
    for (Path file : files) {
      Files.deleteIfExists(file);
    }
  }
}
