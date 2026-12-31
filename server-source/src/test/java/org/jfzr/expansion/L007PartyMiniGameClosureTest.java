// 【模块职责】验证 L007 组队小游戏逃逸保底风控、60s 冷却、同账号拦截、int32 封顶、原子组队入房与防挂机契约闭环。
// 【上游入口与下游输出】独立 Java 主入口运行；使用临时 SQLite 与 EmbeddedChannel 驱动 PartyMiniGameService 与 L007 扩展类。
// 【线程模型与不变量】每次运行使用独立临时库并固定时钟，测试结束调用 shutdown/resetClock/clearTrackedMatches 还原全局状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L007 逃逸账本、保底结算或组队入房守卫后必须复跑本测试。
package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l007.L007EscapePenaltyLedger;
import org.jfzr.expansion.l007.L007PartyMiniGameBootstrap;
import org.jfzr.expansion.l007.L007PartySyncLifecycleGuard;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.game.GameContext;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.pvp.PartyMiniGameService;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L007PartyMiniGameClosureTest {
  private static int passed;

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l007-pmg-closure-");
    Path dbPath = tempDir.resolve("l007_closure.db");
    Path resDir = tempDir.resolve("res");
    Files.createDirectories(resDir);
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      try (GameContext ctx = openMinimalContext(dbPath, resDir, db)) {
        P12WaveStateDao dao = new P12WaveStateDao(db);
        seedTestAccounts(db);
        testAntiAfkZeroRewardContract(ctx, dao);
        testRotatingAltFloorBlockedBy60sCooldown(dao);
        testSameAccountMultiBoxBlockedFromFloor(dao);
        testInt32WalletCapBlocksFloorOverflow(dao);
        testAtomicPartyLobbyRollbackOnSplitOrFull(dao);
        System.out.println("L007PartyMiniGameClosureTest PASS (" + passed + " checks)");
      }
    } finally {
      L007PartyMiniGameBootstrap.shutdown();
      L007PartySyncLifecycleGuard.clearTrackedMatches();
      PartyMiniGameService.resetClock();
      PartyMiniGameService.resetPacketSender();
      deleteTree(tempDir);
    }
  }

  private static void testAntiAfkZeroRewardContract(GameContext ctx, P12WaveStateDao dao)
      throws Exception {
    L007PartyMiniGameBootstrap.shutdown();
    AtomicLong clock = new AtomicLong(1_000_000L);
    PartyMiniGameService.setClock(clock::get);
    L007PartyMiniGameBootstrap.install(ctx, dao, 250L, clock.get());

    EmbeddedChannel ch201 = new EmbeddedChannel();
    EmbeddedChannel ch202 = new EmbeddedChannel();
    Session s201 = registerOnlineSession(ctx, ch201, 201, "Active201", 2010);
    Session s202 = registerOnlineSession(ctx, ch202, 202, "Afk202", 2020);
    long matchId = startTwoPlayerMatch(dao, 201, "Active201", 202, "Afk202", 1, clock.get());

    clock.set(1_002_000L);
    var act = PartyMiniGameService.performAction(dao, matchId, 201, 3, clock.get());
    check(act.nextActorId() == 202 && act.deltaScore() > 0, "201 manual action passed turn to 202");

    clock.set(1_018_000L);
    boolean advanced = waitUntil(
        () -> queryLong(dao, "SELECT active_actor_id FROM minigame_match WHERE match_id=" + matchId) == 201L,
        2_000L);
    check(advanced, "scheduler auto-advanced AFK player 202 after >15s");
    check(queryLong(dao, "SELECT COUNT(*) FROM minigame_round_log WHERE match_id="
        + matchId + " AND character_id=202 AND is_auto_timeout=1") >= 1L,
        "202 only has auto-timeout log entries");

    drainChannel(ch201);
    drainChannel(ch202);
    clock.set(1_185_000L);
    boolean settled = waitUntil(
        () -> "ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + matchId)),
        2_000L);
    check(settled, "scheduler auto-settled match after >180s");
    check(waitUntil(() -> !ch201.outboundMessages().isEmpty(), 2_000L),
        "active player 201 received wallet sync frame");
    Thread.sleep(200L);

    long gold201 = queryLong(dao, "SELECT gold FROM game_character WHERE id=201");
    long gold202 = queryLong(dao, "SELECT gold FROM game_character WHERE id=202");
    check(gold201 > 0L && countOutboundFrames(ch201) > 0,
        "active player 201 rewarded gold and received wallet sync frame");
    check(gold202 == 0L && countOutboundFrames(ch202) == 0,
        "AFK player 202 got 0 gold and received no wallet sync frame (a3caef2ba)");

    ctx.sessions().remove(s201);
    ctx.sessions().remove(s202);
    ch201.finishAndReleaseAll();
    ch202.finishAndReleaseAll();
    L007PartyMiniGameBootstrap.shutdown();
    PartyMiniGameService.resetClock();
  }

  private static void testRotatingAltFloorBlockedBy60sCooldown(P12WaveStateDao dao) {
    long tBase = Instant.parse("2026-06-15T04:00:00Z").toEpochMilli();
    long match1 = startTwoPlayerMatch(dao, 401, "Farmer401", 402, "Alt402", 3, tBase);
    var act1 = PartyMiniGameService.performAction(dao, match1, 401, 5, tBase + 2_000L);
    check(act1.deltaScore() > 0, "401 completed valid action in match 1");

    long tEsc1 = tBase + 15_000L;
    List<Integer> synced = new ArrayList<>();
    var res1 = L007EscapePenaltyLedger.handleMidMatchEscape(
        dao, match1, 402, L007EscapePenaltyLedger.REASON_PARTY_LEAVE, false, tEsc1,
        (cid, gold) -> synced.add(cid));
    long expectedFloor1 = L007EscapePenaltyLedger.FLOOR_PARTICIPATION_BASE_GOLD + act1.totalScore();
    check(res1.escaped() && res1.floorSettled() && res1.survivorRewardGold() == expectedFloor1,
        "match 1 granted initial floor gold to 401");
    check(synced.contains(401), "wallet sync callback fired for match 1");

    // 10s later, 401 queues with rotated alt 405 and 405 escapes after 15s (still within 60s of tEsc1)
    long tMatch2 = tEsc1 + 10_000L;
    long match2 = startTwoPlayerMatch(dao, 401, "Farmer401", 405, "Alt405", 3, tMatch2);
    PartyMiniGameService.performAction(dao, match2, 401, 4, tMatch2 + 2_000L);
    long tEsc2 = tMatch2 + 15_000L;
    var res2 = L007EscapePenaltyLedger.handleMidMatchEscape(
        dao, match2, 405, L007EscapePenaltyLedger.REASON_PARTY_LEAVE, false, tEsc2, null);
    check(res2.escaped() && !res2.floorSettled() && res2.survivorRewardGold() == 0L,
        "2nd rotating-alt floor gold blocked within 60s reward cooldown");
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=401") == expectedFloor1,
        "401 wallet unchanged after 2nd blocked floor attempt");

    var eligEscaper = dao.runAtomic(false, conn ->
        L007EscapePenaltyLedger.evaluateRewardEligibility(conn, 0L, 402, tEsc1 + 20_000L));
    check(!eligEscaper.eligible() && "ESCAPE_COOLDOWN".equals(eligEscaper.reason()),
        "evaluateRewardEligibility reports ESCAPE_COOLDOWN for escaper");
    var eligSurvivor = dao.runAtomic(false, conn ->
        L007EscapePenaltyLedger.evaluateRewardEligibility(conn, 0L, 401, tEsc2));
    check(!eligSurvivor.eligible() && "REWARD_COOLDOWN".equals(eligSurvivor.reason()),
        "evaluateRewardEligibility reports REWARD_COOLDOWN for survivor within 60s");
    var eligAfter = dao.runAtomic(false, conn ->
        L007EscapePenaltyLedger.evaluateRewardEligibility(conn, 0L, 401, tEsc1 + 61_000L));
    check(eligAfter.eligible(), "survivor eligible again after 60s cooldown");
  }

  private static void testSameAccountMultiBoxBlockedFromFloor(P12WaveStateDao dao) {
    long tBase = Instant.parse("2026-06-15T05:00:00Z").toEpochMilli();
    long matchId = dao.runAtomic(true, conn -> {
      PartyMiniGameService.ensureSchema(conn);
      long id = insertPlayingMatch(conn, 501, 502, tBase);
      insertManualRoundLog(conn, id, 501, 15, tBase + 2_000L);
      return id;
    });

    var res = L007EscapePenaltyLedger.handleMidMatchEscape(
        dao, matchId, 502, L007EscapePenaltyLedger.REASON_DISCONNECT, false, tBase + 15_000L, null);
    check(res.escaped() && !res.floorSettled() && res.survivorRewardGold() == 0L,
        "same-account multi-boxing blocked from two-player floor gold");
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=501") == 0L,
        "same-account survivor 501 wallet remains 0");
  }

  private static void testInt32WalletCapBlocksFloorOverflow(P12WaveStateDao dao) {
    long nearCap = Integer.MAX_VALUE - 50L;
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE game_character SET gold=? WHERE id=601")) {
        ps.setLong(1, nearCap);
        ps.executeUpdate();
      }
      return null;
    });

    long tBase = Instant.parse("2026-06-15T06:00:00Z").toEpochMilli();
    long matchId = startTwoPlayerMatch(dao, 601, "Rich601", 602, "Peer602", 4, tBase);
    PartyMiniGameService.performAction(dao, matchId, 601, 3, tBase + 2_000L);

    List<Integer> synced = new ArrayList<>();
    var res = L007EscapePenaltyLedger.handleMidMatchEscape(
        dao, matchId, 602, L007EscapePenaltyLedger.REASON_DISCONNECT, false, tBase + 15_000L,
        (cid, gold) -> synced.add(cid));
    check(res.escaped() && !res.floorSettled() && res.survivorRewardGold() == 0L,
        "int32 wallet cap guard blocked floor gold overflow");
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=601") == nearCap,
        "601 balance preserved at Integer.MAX_VALUE - 50 without overflow");
    check(queryLong(dao, "SELECT reward_claimed FROM minigame_player WHERE match_id="
        + matchId + " AND character_id=601") == 0L,
        "reward_claimed reverted when int32 guard rejects credit");
    check(synced.isEmpty(), "no wallet sync fired when int32 cap rejects floor gold");
  }

  private static void testAtomicPartyLobbyRollbackOnSplitOrFull(P12WaveStateDao dao) {
    L007PartySyncLifecycleGuard.clearTrackedMatches();
    SessionManager partySessions = new SessionManager();
    RoomInviteLobbyService rooms = new RoomInviteLobbyService();
    PartyRuntimeService partyService =
        new PartyRuntimeService(partySessions, rooms, st -> true, (peer, pkt) -> {});

    // Pre-fill a WAITING lobby in mode 1 with 2 strangers (only 2 slots left for a 3-player party)
    long strangerLobby = PartyMiniGameService.autoMatch(dao, 701, "Stranger701", 1);
    check(PartyMiniGameService.autoMatch(dao, 702, "Stranger702", 1) == strangerLobby,
        "strangers occupy 2/4 slots in mode 1 lobby");

    Session s711 = makePartySession(partySessions, 711, "Leader711", 7110);
    Session s712 = makePartySession(partySessions, 712, "Member712", 7120);
    Session s713 = makePartySession(partySessions, 713, "Member713", 7130);
    partyService.createParty(s711, "FullTeam", "TownA", 101, "S1", 1, 4, "", false);
    partyService.invite(s711, "Member712");
    partyService.respondInvite(s712, 0);
    partyService.invite(s711, "Member713");
    partyService.respondInvite(s713, 0);

    var splitAttempt = L007PartySyncLifecycleGuard.enterPartyLobby(dao, partyService, 711, 1);
    check(!splitAttempt.entered() && "PARTY_SPLIT_OR_ROOM_FULL".equals(splitAttempt.reason()),
        "3-member party rejected with PARTY_SPLIT_OR_ROOM_FULL when lobby only has 2 free slots");
    check(splitAttempt.matchId() == 0L && splitAttempt.memberIds().isEmpty(),
        "failed party entry returns empty matchId and memberIds");
    check(queryLong(dao, "SELECT COUNT(*) FROM minigame_player p JOIN minigame_match m "
        + "ON m.match_id=p.match_id WHERE m.state<>'ENDED' AND p.character_id IN (711,712,713)") == 0L,
        "all 3 party members rolled back from both original and overflow rooms");
    check(queryLong(dao, "SELECT COUNT(*) FROM minigame_player WHERE match_id=" + strangerLobby) == 2L,
        "stranger lobby preserved with original 2 strangers intact");

    // Clean mode 2 accepts the entire 3-member party atomically
    var okAttempt = L007PartySyncLifecycleGuard.enterPartyLobby(dao, partyService, 711, 2);
    check(okAttempt.entered() && "OK".equals(okAttempt.reason()) && okAttempt.memberIds().size() == 3,
        "3-member party atomically entered empty mode 2 lobby");
    PartyMiniGameService.onDisconnect(dao, 701);
    PartyMiniGameService.onDisconnect(dao, 702);
    PartyMiniGameService.onDisconnect(dao, 711);
    PartyMiniGameService.onDisconnect(dao, 712);
    PartyMiniGameService.onDisconnect(dao, 713);
    L007PartySyncLifecycleGuard.clearTrackedMatches();
  }

  private static long startTwoPlayerMatch(
      P12WaveStateDao dao, int p1, String n1, int p2, String n2, int mode, long startAt) {
    long matchId = PartyMiniGameService.autoMatch(dao, p1, n1, mode);
    check(PartyMiniGameService.autoMatch(dao, p2, n2, mode) == matchId, "2-player pair matched");
    check(PartyMiniGameService.setReady(dao, matchId, p1, true), p1 + " ready");
    check(PartyMiniGameService.setReady(dao, matchId, p2, true), p2 + " ready");
    check(PartyMiniGameService.startMatch(dao, matchId, p1, startAt), "match started");
    return matchId;
  }

  private static long insertPlayingMatch(Connection conn, int p1, int p2, long startedAt)
      throws SQLException {
    long matchId;
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO minigame_match(party_id,mode_type,board_index,state,host_id,active_actor_id,"
            + "created_at,started_at,turn_started_at,time_limit_sec) "
            + "VALUES('same-acct',3,1,'PLAYING',?,?,?,?,?,180)",
        Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, p1);
      ps.setInt(2, p1);
      ps.setLong(3, startedAt);
      ps.setLong(4, startedAt);
      ps.setLong(5, startedAt);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        matchId = keys.next() ? keys.getLong(1) : 0L;
      }
    }
    insertPlayer(conn, matchId, p1, "SameAcct_" + p1, 15, startedAt);
    insertPlayer(conn, matchId, p2, "SameAcct_" + p2, 0, startedAt);
    return matchId;
  }

  private static void insertPlayer(
      Connection conn, long matchId, int charId, String name, int score, long now)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO minigame_player(match_id,character_id,player_name,is_ready,score,updated_at) "
            + "VALUES(?,?,?,1,?,?)")) {
      ps.setLong(1, matchId);
      ps.setInt(2, charId);
      ps.setString(3, name);
      ps.setInt(4, score);
      ps.setLong(5, now);
      ps.executeUpdate();
    }
  }

  private static void insertManualRoundLog(
      Connection conn, long matchId, int charId, int deltaScore, long now) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO minigame_round_log(match_id,round_number,character_id,dice_roll,prev_position,"
            + "new_position,delta_score,is_auto_timeout,created_at) VALUES(?,1,?,3,0,3,?,0,?)")) {
      ps.setLong(1, matchId);
      ps.setInt(2, charId);
      ps.setInt(3, deltaScore);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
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

  private static int countOutboundFrames(EmbeddedChannel channel) {
    int count = 0;
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      count++;
      if (msg instanceof ByteBuf buf) {
        buf.release();
      }
    }
    return count;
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

  private static void seedTestAccounts(Database db) throws Exception {
    int[] uniqueIds = {201, 202, 401, 402, 405, 601, 602, 701, 702, 711, 712, 713};
    try (Connection conn = db.open()) {
      for (int id : uniqueIds) {
        insertAccountAndChar(conn, 10_000L + id, id, 0);
      }
      // 501 and 502 intentionally share the same account_id = 50_000L
      insertAccountAndChar(conn, 50_000L, 501, 0);
      insertAccountAndChar(conn, 50_000L, 502, 1);
    }
  }

  private static void insertAccountAndChar(Connection conn, long accountId, int charId, int slot)
      throws Exception {
    try (PreparedStatement acc = conn.prepareStatement(
        "INSERT OR IGNORE INTO account(id, login) VALUES(?,?)")) {
      acc.setLong(1, accountId);
      acc.setString(2, "acct_" + accountId);
      acc.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, gold, dia) "
            + "VALUES(?,?,?,?,1,0,0)")) {
      ps.setInt(1, charId);
      ps.setLong(2, accountId);
      ps.setInt(3, slot);
      ps.setString(4, "Hero_" + charId);
      ps.executeUpdate();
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

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort cleanup of temp test directory
        }
      });
    } catch (Exception ignored) {
      // Best-effort cleanup of temp test directory
    }
  }
}
