// 【模块职责】端到端验证退回选角、切角、同账号顶号踢旧及并发断连时的在线模式清理与防串扰契约。
// 【上游入口与下游输出】使用隔离临时 SQLite 库、EmbeddedChannel 与真实 GameContext/GameHandler/SessionGatewayRouter 验证。
// 【线程模型与不变量】每次角色解绑与顶号接管均触发一次在线模式清理且幂等，旧连接迟到断连不干扰新会话。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在隔离临时库运行；修改 GameHandler/SessionGatewayRouter/Session 解绑逻辑后须复跑。
package org.jfzr.handler;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.PartyMiniGameBroadcaster;
import org.jfzr.pvp.PartyMiniGameService;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class DisconnectCleanupLifecycleRegression {
  private static int checks;

  private DisconnectCleanupLifecycleRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("disconnect-cleanup-lifecycle-");
    var config = buildConfig(dir.resolve("test.db"), dir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedTempDb(db);
      ctx = constructContext(config, db);
      var handler = new GameHandler(ctx);
      var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      testUnbindActiveCharacterCleansAllFourModes(ctx, handler, dao);
      testGatewaySelectionD102AndReselectCleanup(ctx, handler, dao);
      testSwitchChannelTakeoverCleansOldSession(ctx, handler, dao);
      testLateDisconnectDoesNotAffectNewSession(ctx, handler, dao);
      testConcurrentDisconnectVsTakeoverRace(ctx, handler, dao);
      testMiniGameThreePlayerDisconnectBroadcasts(dao);
      testThreePlayerMiniGameHostDisconnectHandover(ctx, handler, dao);
      testLogOffDisconnectCleansOnlineModesAndPersistsVillage(ctx, handler, dao);
      testRevokeAccountSessionsAndReapInactiveDisconnectCleanup(ctx, handler, dao);
      testDirectSessionManagerRevokeOwnershipAndTakeoverIsolation();
      testRevokedOldSessionDelayedDisconnectAfterTakeoverPreservesNewSession(ctx, handler, dao);
      System.out.println("PASS DisconnectCleanupLifecycleRegression checks=" + checks);
    } finally {
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDb(dir);
    }
  }

  private static void testUnbindActiveCharacterCleansAllFourModes(
      GameContext ctx, GameHandler handler, P12WaveStateDao dao) throws Exception {
    String account = "acct_unbind_all";
    var ch = new EmbeddedChannel();
    Session s1 = registerGameSession(ctx, "u1", ch);
    try {
      handler.onPacket(s1, issueSwitchPacket(ctx, account));
      int charA = 1001;
      int opponent = 1002;
      s1.characterId(charA);
      int pvpRoom = startRankedPvpMatch(dao, charA, opponent);
      int raidSerial = startInProgressRaid(dao, charA, 10010L, "R_UNBIND");
      long miniGameId = startTwoPlayerMiniGame(dao, charA, opponent, 21);
      seedAutoBattleRoom(dao, 601, opponent, 10020L, charA, 10010L);

      SessionGatewayRouter.unbindActiveCharacter(handler, s1);

      check(s1.characterId() == -1, "unbindActiveCharacter resets characterId to -1");
      assertAllFourModesCleaned(dao, pvpRoom, charA, opponent, raidSerial, miniGameId, 601);

      int ratingOppAfter = queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + opponent);
      int ratingAAfter = queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + charA);
      handler.onDisconnect(s1);
      check(queryInt(dao, "SELECT count(*) FROM pvp_match_history WHERE room_serial=" + pvpRoom) == 1,
          "subsequent disconnect after unbind does not double-settle PvP");
      check(queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + opponent) == ratingOppAfter
              && queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + charA) == ratingAAfter,
          "subsequent disconnect after unbind preserves PvP ratings");
    } finally {
      ctx.sessions().remove(s1);
      ch.finishAndReleaseAll();
    }
  }

  private static void testGatewaySelectionD102AndReselectCleanup(
      GameContext ctx, GameHandler handler, P12WaveStateDao dao) throws Exception {
    String account = "acct_d102_reselect";
    var ch = new EmbeddedChannel();
    Session s = registerGameSession(ctx, "d102", ch);
    try {
      handler.onPacket(s, issueSwitchPacket(ctx, account));
      int charB = 1101;
      int oppB = 1102;
      s.characterId(charB);
      int pvpRoomB = startRankedPvpMatch(dao, charB, oppB);
      int raidB = startInProgressRaid(dao, charB, 11010L, "R_D102");
      long miniB = startTwoPlayerMiniGame(dao, charB, oppB, 22);
      seedAutoBattleRoom(dao, 602, oppB, 11020L, charB, 11010L);

      handler.onPacket(s, new Packet(OpcodeCatalog.OP_GATEWAY_SELECTION_D102, new byte[0]));

      check(s.characterId() == -1, "OP_GATEWAY_SELECTION_D102 resets characterId to -1");
      assertAllFourModesCleaned(dao, pvpRoomB, charB, oppB, raidB, miniB, 602);

      // Reselecting another character on the same session must still clean up on disconnect.
      int charC = 1103;
      int oppC = 1104;
      s.characterId(charC);
      int pvpRoomC = startRankedPvpMatch(dao, charC, oppC);
      handler.onDisconnect(s);
      check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + pvpRoomC)),
          "reselected character cleaned up on disconnect");
      check(queryInt(dao, "SELECT winner_id FROM pvp_match_history WHERE room_serial=" + pvpRoomC) == oppC,
          "reselected character forfeit awards opponent");
      check(queryInt(dao, "SELECT count(*) FROM pvp_match_history WHERE room_serial=" + pvpRoomB) == 1,
          "earlier D102 character not double-settled on disconnect");
    } finally {
      ctx.sessions().remove(s);
      ch.finishAndReleaseAll();
    }
  }

  private static void testSwitchChannelTakeoverCleansOldSession(
      GameContext ctx, GameHandler handler, P12WaveStateDao dao) throws Exception {
    String account = "acct_takeover_pvp";
    var ch1 = new EmbeddedChannel();
    var ch2 = new EmbeddedChannel();
    Session s1 = registerGameSession(ctx, "tk1", ch1);
    Session s2 = registerGameSession(ctx, "tk2", ch2);
    try {
      handler.onPacket(s1, issueSwitchPacket(ctx, account));
      int charA = 1201;
      int opp = 1202;
      s1.characterId(charA);
      int pvpRoom = startRankedPvpMatch(dao, charA, opp);

      handler.onPacket(s2, issueSwitchPacket(ctx, account));

      check(s1.isRevoked() && !ch1.isOpen(), "s1 revoked and closed on takeover");
      check(s1.characterId() == -1, "s1 characterId reset during takeover");
      check(!s2.isRevoked() && ch2.isOpen(), "s2 active after takeover");
      check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + pvpRoom)),
          "takeover immediately settles old character PvP room");
      check(queryInt(dao, "SELECT winner_id FROM pvp_match_history WHERE room_serial=" + pvpRoom) == opp,
          "takeover awards win to opponent");
      int oppRating = queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + opp);
      int aRating = queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + charA);
      check(oppRating > 1500 && aRating < 1500, "takeover updates ranked Glicko-2 ratings");

      handler.onDisconnect(s1);
      check(queryInt(dao, "SELECT count(*) FROM pvp_match_history WHERE room_serial=" + pvpRoom) == 1,
          "delayed onDisconnect(s1) is idempotent");
      check(queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + opp) == oppRating
              && queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + charA) == aRating,
          "delayed onDisconnect(s1) does not alter ratings");
      check(ctx.sessions().isActiveAccountOwner(s2), "delayed onDisconnect(s1) preserves s2 ownership");
      handler.onDisconnect(s2);
    } finally {
      ctx.sessions().remove(s1);
      ctx.sessions().remove(s2);
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void testLateDisconnectDoesNotAffectNewSession(
      GameContext ctx, GameHandler handler, P12WaveStateDao dao) throws Exception {
    String account = "acct_late_dc_isolation";
    var ch1 = new EmbeddedChannel();
    var ch2 = new EmbeddedChannel();
    Session s1 = registerGameSession(ctx, "iso1", ch1);
    Session s2 = registerGameSession(ctx, "iso2", ch2);
    try {
      handler.onPacket(s1, issueSwitchPacket(ctx, account));
      s1.characterId(1301);
      handler.onDisconnect(s1);

      handler.onPacket(s2, issueSwitchPacket(ctx, account));
      int charB = 1302;
      int oppB = 1303;
      s2.characterId(charB);
      int pvpRoomB = startRankedPvpMatch(dao, charB, oppB);

      // Late duplicate disconnect callback for s1 must not touch s2 or charB's active PvP room.
      handler.onDisconnect(s1);
      check(ctx.sessions().isActiveAccountOwner(s2), "late s1 disconnect preserves s2 ownership");
      check(s2.characterId() == charB, "late s1 disconnect preserves s2 characterId");
      check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + pvpRoomB)),
          "late s1 disconnect leaves s2 PvP room PLAYING");
      check(queryInt(dao, "SELECT count(*) FROM pvp_match_history WHERE room_serial=" + pvpRoomB) == 0,
          "late s1 disconnect creates no match history for s2");

      handler.onDisconnect(s2);
      check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + pvpRoomB)),
          "normal s2 disconnect settles charB PvP room");
    } finally {
      ctx.sessions().remove(s1);
      ctx.sessions().remove(s2);
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void testConcurrentDisconnectVsTakeoverRace(
      GameContext ctx, GameHandler handler, P12WaveStateDao dao) throws Exception {
    for (int round = 0; round < 10; round++) {
      runConcurrentDisconnectTakeoverRound(ctx, handler, dao, round);
    }
  }

  private static void runConcurrentDisconnectTakeoverRound(
      GameContext ctx, GameHandler handler, P12WaveStateDao dao, int round) throws Exception {
    String account = "acct_dc_takeover_race_" + round;
    var ch1 = new EmbeddedChannel();
    var ch2 = new EmbeddedChannel();
    Session s1 = registerGameSession(ctx, "rc1-" + round, ch1);
    Session s2 = registerGameSession(ctx, "rc2-" + round, ch2);
    try {
      handler.onPacket(s1, issueSwitchPacket(ctx, account));
      int charA = 1400 + round * 2;
      int opp = charA + 1;
      s1.characterId(charA);
      int pvpRoom = startRankedPvpMatch(dao, charA, opp);
      Packet switchS2 = issueSwitchPacket(ctx, account);

      var barrier = new CyclicBarrier(2);
      var failure = new AtomicReference<Throwable>();
      Thread tDc = runAtBarrier(barrier, failure, () -> handler.onDisconnect(s1));
      Thread tTakeover = runAtBarrier(barrier, failure, () -> handler.onPacket(s2, switchS2));
      tDc.join(5000L);
      tTakeover.join(5000L);
      check(!tDc.isAlive() && !tTakeover.isAlive(), "race threads finished round=" + round);
      if (failure.get() != null) {
        throw new AssertionError("race threw exception round=" + round, failure.get());
      }
      check(!s2.isRevoked() && ch2.isOpen(), "s2 active after concurrent race round=" + round);
      check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + pvpRoom)),
          "PvP room settled once in concurrent race round=" + round);
      check(queryInt(dao, "SELECT count(*) FROM pvp_match_history WHERE room_serial=" + pvpRoom) == 1,
          "PvP match history has single row in concurrent race round=" + round);
      handler.onDisconnect(s2);
    } finally {
      ctx.sessions().remove(s1);
      ctx.sessions().remove(s2);
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void testThreePlayerMiniGameHostDisconnectHandover(
      GameContext ctx, GameHandler handler, P12WaveStateDao dao) throws Exception {
    String account = "acct_mg_3p_host_dc";
    var ch = new EmbeddedChannel();
    Session hostSession = registerGameSession(ctx, "mg3p", ch);
    try {
      handler.onPacket(hostSession, issueSwitchPacket(ctx, account));
      int hostId = 1501;
      int memberB = 1502;
      int memberC = 1503;
      hostSession.characterId(hostId);

      long matchId = PartyMiniGameService.autoMatch(dao, hostId, "MGHost", 41);
      PartyMiniGameService.autoMatch(dao, memberB, "MGB", 41);
      PartyMiniGameService.autoMatch(dao, memberC, "MGC", 41);
      PartyMiniGameService.setReady(dao, matchId, hostId, true);
      PartyMiniGameService.setReady(dao, matchId, memberB, true);
      PartyMiniGameService.setReady(dao, matchId, memberC, true);
      long startAt = 50_000L;
      check(PartyMiniGameService.startMatch(dao, matchId, hostId, startAt), "3p minigame started");

      handler.onDisconnect(hostSession);
      check("PLAYING".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + matchId)),
          "3p minigame stays PLAYING after host disconnect");
      check(queryInt(dao, "SELECT host_id FROM minigame_match WHERE match_id=" + matchId) == memberB,
          "3p minigame host_id transferred to memberB on disconnect");
      check(queryInt(dao, "SELECT active_actor_id FROM minigame_match WHERE match_id=" + matchId) == memberB,
          "3p minigame active_actor_id transferred to memberB on disconnect");

      PartyMiniGameService.performAction(dao, matchId, memberB, 1, startAt + 1_000L);
      PartyMiniGameService.performAction(dao, matchId, memberC, 6, startAt + 2_000L);
      PartyMiniGameService.performAction(dao, matchId, memberB, 1, startAt + 3_000L);
      PartyMiniGameService.performAction(dao, matchId, memberC, 6, startAt + 4_000L);
      PartyMiniGameService.performAction(dao, matchId, memberB, 1, startAt + 5_000L);
      PartyMiniGameService.performAction(dao, matchId, memberC, 6, startAt + 6_000L);
      PartyMiniGameService.performAction(dao, matchId, memberB, 1, startAt + 7_000L);
      PartyMiniGameService.performAction(dao, matchId, memberC, 6, startAt + 8_000L);
      check(PartyMiniGameService.goalEventStage(dao, matchId, memberC, startAt + 9_000L) > 0L,
          "memberC goal recorded after host handover");
      var settled = PartyMiniGameService.endEventStage(dao, matchId, memberB, startAt + 10_000L);
      check(settled.newlySettled(), "new host memberB settles 3p match early");
      check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + matchId)),
          "3p minigame ENDED after new host settlement");
    } finally {
      ctx.sessions().remove(hostSession);
      ch.finishAndReleaseAll();
    }
  }

  private static void testLogOffDisconnectCleansOnlineModesAndPersistsVillage(
      GameContext ctx, GameHandler handler, P12WaveStateDao dao) throws Exception {
    String account = "acct_logoff_cleanup";
    var ch = new EmbeddedChannel();
    Session s = registerGameSession(ctx, "logoff1", ch);
    try {
      handler.onPacket(s, issueSwitchPacket(ctx, account));
      int charId = Math.toIntExact(
          ctx.characters().create(account, 0, "LogOffHero", 1, 1, null, null).id());
      int oppId = 1702;
      s.characterId(charId);
      seedVillageProgress(dao, charId, "Village_BeforeLogOff");
      s.villageEntry(true);
      s.currentStage("Village_AfterLogOff");
      int pvpRoom = startRankedPvpMatch(dao, charId, oppId);
      int raidSerial = startInProgressRaid(dao, charId, 17010L, "R_LOGOFF");
      long miniGameId = startTwoPlayerMiniGame(dao, charId, oppId, 23);
      seedAutoBattleRoom(dao, 603, oppId, 17020L, charId, 17010L);

      handler.onPacket(s, new Packet(OpcodeCatalog.OP_LOGOFF, new byte[0]));
      check(s.isRevoked(), "OP_LOGOFF revokes session");
      check(!ctx.sessions().isActiveAccountOwner(s), "OP_LOGOFF immediately clears active owner");
      check(ctx.sessions().activeAccountOwner(account) == null, "OP_LOGOFF clears activeAccountOwner");

      handler.onDisconnect(s);
      assertFourModesCleanedOnRevokeDisconnect(dao, pvpRoom, charId, oppId, raidSerial, miniGameId, 603);
      check("Village_AfterLogOff".equals(
              queryStr(dao, "SELECT current_village FROM character_progress WHERE character_id=" + charId)),
          "OP_LOGOFF disconnect persists village stage");

      handler.onDisconnect(s);
      check(queryInt(dao, "SELECT count(*) FROM pvp_match_history WHERE room_serial=" + pvpRoom) == 1,
          "duplicate disconnect after OP_LOGOFF does not double-settle");
    } finally {
      ctx.sessions().remove(s);
      ch.finishAndReleaseAll();
    }
  }

  private static void testRevokeAccountSessionsAndReapInactiveDisconnectCleanup(
      GameContext ctx, GameHandler handler, P12WaveStateDao dao) throws Exception {
    String banAccount = "acct_ban_revoke_dc";
    var chBan = new EmbeddedChannel();
    Session sBan = registerGameSession(ctx, "ban-dc-1", chBan);
    String reapAccount = "acct_reap_inactive_dc";
    var chReap = new EmbeddedChannel();
    Session sReap = registerGameSession(ctx, "reap-dc-1", chReap);
    try {
      handler.onPacket(sBan, issueSwitchPacket(ctx, banAccount));
      int banChar = 1801;
      int banOpp = 1802;
      sBan.characterId(banChar);
      int banPvp = startRankedPvpMatch(dao, banChar, banOpp);
      int banRaid = startInProgressRaid(dao, banChar, 18010L, "R_BAN_DC");
      long banMini = startTwoPlayerMiniGame(dao, banChar, banOpp, 24);
      seedAutoBattleRoom(dao, 604, banOpp, 18020L, banChar, 18010L);

      int revoked = ctx.sessions().revokeAccountSessions(banAccount);
      check(revoked >= 1, "revokeAccountSessions revokes target session");
      check(sBan.isRevoked(), "revokeAccountSessions marks session revoked");
      check(!ctx.sessions().isActiveAccountOwner(sBan), "revokeAccountSessions clears isActiveAccountOwner");
      check(ctx.sessions().activeAccountOwner(banAccount) == null, "revokeAccountSessions clears activeAccountOwner");

      handler.onDisconnect(sBan);
      assertFourModesCleanedOnRevokeDisconnect(dao, banPvp, banChar, banOpp, banRaid, banMini, 604);

      handler.onPacket(sReap, issueSwitchPacket(ctx, reapAccount));
      int reapChar = 1811;
      int reapOpp = 1812;
      sReap.characterId(reapChar);
      int reapPvp = startRankedPvpMatch(dao, reapChar, reapOpp);
      int reapRaid = startInProgressRaid(dao, reapChar, 18110L, "R_REAP_DC");
      long reapMini = startTwoPlayerMiniGame(dao, reapChar, reapOpp, 25);
      seedAutoBattleRoom(dao, 605, reapOpp, 18120L, reapChar, 18110L);

      List<Session> reaped = ctx.sessions().reapInactive(Duration.ZERO);
      check(reaped.contains(sReap), "reapInactive reaps idle session");
      check(sReap.isRevoked(), "reapInactive marks session revoked");
      check(!ctx.sessions().isActiveAccountOwner(sReap), "reapInactive clears isActiveAccountOwner");
      check(ctx.sessions().activeAccountOwner(reapAccount) == null, "reapInactive clears activeAccountOwner");

      handler.onDisconnect(sReap);
      assertFourModesCleanedOnRevokeDisconnect(dao, reapPvp, reapChar, reapOpp, reapRaid, reapMini, 605);
    } finally {
      ctx.sessions().remove(sBan);
      ctx.sessions().remove(sReap);
      chBan.finishAndReleaseAll();
      chReap.finishAndReleaseAll();
    }
  }

  private static void assertFourModesCleanedOnRevokeDisconnect(
      P12WaveStateDao dao, int pvpRoom, int charId, int opponentId,
      int raidSerial, long miniGameId, int autoRoomId) throws Exception {
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + pvpRoom)),
        "PvP room settled");
    check(queryInt(dao, "SELECT winner_id FROM pvp_match_history WHERE room_serial=" + pvpRoom) == opponentId,
        "PvP opponent awarded win");
    check(queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + opponentId) > 1500
            && queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + charId) < 1500,
        "PvP ranked rating settled");
    check(queryInt(dao, "SELECT is_delayed FROM raid_member WHERE raid_serial=" + raidSerial
            + " AND character_id=" + charId) == 1,
        "in-progress raid member marked delayed");
    check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + miniGameId)),
        "minigame ended");
    check(queryInt(dao, "SELECT reward_granted FROM minigame_match WHERE match_id=" + miniGameId) == 1,
        "minigame marked reward_granted");
    check(queryInt(dao, "SELECT count(*) FROM p14_auto_seat WHERE character_id=" + charId) == 0,
        "autobattle seat freed");
    check("WAITING".equals(queryStr(dao, "SELECT state FROM p14_auto_seat WHERE character_id=" + opponentId)),
        "autobattle opponent reset to WAITING");
    check(queryInt(dao, "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + autoRoomId
            + " AND winner_id=" + opponentId + " AND loser_id=" + charId
            + " AND seed_hex='FORFEIT_DISCONNECT'") == 1,
        "autobattle forfeit recorded");
    check("IDLE".equals(P12ProgressionMiscService.currentAutoBattleState(charId)),
        "autobattle memory state cleared");
  }

  private static void testDirectSessionManagerRevokeOwnershipAndTakeoverIsolation() {
    SessionManager mgr = new SessionManager();
    var ch1 = new EmbeddedChannel();
    var ch2 = new EmbeddedChannel();
    var ch3 = new EmbeddedChannel();
    try {
      Session s1 = new Session("dm-1", ch1, Stage.GAME);
      s1.account("direct_revoke_acct");
      check(mgr.claimAccountOwnership(s1) == null, "s1 claims ownership cleanly");
      check(mgr.isActiveAccountOwner(s1), "s1 is active owner before revoke");
      s1.revoke();
      check(!mgr.isActiveAccountOwner(s1), "s1 is no longer active owner after revoke");
      check(mgr.activeAccountOwner("direct_revoke_acct") == null, "activeAccountOwner is null after revoke");
      check(mgr.releaseAccountOwnership(s1), "releaseAccountOwnership returns true once after revoke");
      check(!mgr.releaseAccountOwnership(s1), "second releaseAccountOwnership returns false");

      Session sOld = new Session("dm-old", ch2, Stage.GAME);
      Session sNew = new Session("dm-new", ch3, Stage.GAME);
      sOld.account("direct_takeover_acct");
      sNew.account("direct_takeover_acct");
      check(mgr.claimAccountOwnership(sOld) == null, "sOld claims ownership");
      sOld.revoke();
      check(mgr.activeAccountOwner("direct_takeover_acct") == null, "activeAccountOwner is null after sOld revoke");
      check(mgr.claimAccountOwnership(sNew) == null, "sNew claims ownership after sOld revoke");
      check(mgr.isActiveAccountOwner(sNew), "sNew is active owner");
      check(!mgr.releaseAccountOwnership(sOld), "releaseAccountOwnership(sOld) returns false after sNew takeover");
      check(mgr.isActiveAccountOwner(sNew) && mgr.activeAccountOwner("direct_takeover_acct") == sNew,
          "releaseAccountOwnership(sOld) does not disturb sNew");
      check(mgr.releaseAccountOwnership(sNew), "releaseAccountOwnership(sNew) returns true");
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
      ch3.finishAndReleaseAll();
    }
  }

  private static void testRevokedOldSessionDelayedDisconnectAfterTakeoverPreservesNewSession(
      GameContext ctx, GameHandler handler, P12WaveStateDao dao) throws Exception {
    String account = "acct_revoked_takeover_dc";
    var ch1 = new EmbeddedChannel();
    var ch2 = new EmbeddedChannel();
    Session s1 = registerGameSession(ctx, "rt1", ch1);
    Session s2 = registerGameSession(ctx, "rt2", ch2);
    try {
      handler.onPacket(s1, issueSwitchPacket(ctx, account));
      int charOld = Math.toIntExact(
          ctx.characters().create(account, 0, "RevokedOldHero", 1, 1, null, null).id());
      s1.characterId(charOld);
      seedVillageProgress(dao, charOld, "Village_OldInit");
      s1.villageEntry(true);
      s1.currentStage("Village_OldExit");

      s1.revoke();
      check(!ctx.sessions().isActiveAccountOwner(s1), "revoked s1 is not active owner");
      check(ctx.sessions().activeAccountOwner(account) == null, "active owner cleared on s1 revoke");

      handler.onPacket(s2, issueSwitchPacket(ctx, account));
      int charNew = Math.toIntExact(
          ctx.characters().create(account, 1, "RevokedNewHero", 1, 1, null, null).id());
      int oppNew = 1903;
      s2.characterId(charNew);
      seedVillageProgress(dao, charNew, "Village_NewInit");
      s2.villageEntry(true);
      s2.currentStage("Village_NewExit");
      int pvpRoomNew = startRankedPvpMatch(dao, charNew, oppNew);

      handler.onDisconnect(s1);
      check(ctx.sessions().isActiveAccountOwner(s2), "delayed onDisconnect(s1) preserves s2 ownership");
      check(s2.characterId() == charNew, "delayed onDisconnect(s1) preserves s2 characterId");
      check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + pvpRoomNew)),
          "delayed onDisconnect(s1) keeps s2 PvP room PLAYING");
      check(queryInt(dao, "SELECT count(*) FROM pvp_match_history WHERE room_serial=" + pvpRoomNew) == 0,
          "delayed onDisconnect(s1) writes no PvP history for s2");
      check("Village_NewInit".equals(
              queryStr(dao, "SELECT current_village FROM character_progress WHERE character_id=" + charNew)),
          "delayed onDisconnect(s1) does not touch s2 village progress");

      handler.onDisconnect(s2);
      check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + pvpRoomNew)),
          "normal onDisconnect(s2) settles s2 PvP room");
      check("Village_NewExit".equals(
              queryStr(dao, "SELECT current_village FROM character_progress WHERE character_id=" + charNew)),
          "normal onDisconnect(s2) persists s2 village progress");
    } finally {
      ctx.sessions().remove(s1);
      ctx.sessions().remove(s2);
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void seedVillageProgress(P12WaveStateDao dao, int charId, String village) {
    dao.runAtomic(true, conn -> {
      try (Statement st = conn.createStatement()) {
        st.execute("INSERT OR REPLACE INTO character_progress(character_id, current_village) VALUES("
            + charId + ", '" + village + "')");
      }
      return null;
    });
  }

  private static Thread runAtBarrier(
      CyclicBarrier barrier, AtomicReference<Throwable> failure, Runnable action) {
    Thread thread = new Thread(() -> {
      try {
        barrier.await();
        action.run();
      } catch (Throwable ex) {
        failure.compareAndSet(null, ex);
      }
    });
    thread.start();
    return thread;
  }

  private static int startRankedPvpMatch(P12WaveStateDao dao, int hostId, int guestId) {
    int room = PvpMatchService.createRoom(
        dao, hostId, "P" + hostId, "Ranked" + hostId, "1V1", "Arena01", 2, 3, true);
    check(PvpMatchService.joinRoom(dao, room, guestId, "P" + guestId, 2), "guest joined ranked room");
    PvpMatchService.handlePacket(
        dao, guestId, null, new Packet(PvpMatchService.OP_READY, new byte[] {1}), new LinkedHashMap<>());
    PvpMatchService.handlePacket(
        dao, hostId, null, new Packet(PvpMatchService.OP_START_PVP, new byte[0]), new LinkedHashMap<>());
    return room;
  }

  private static int startInProgressRaid(
      P12WaveStateDao dao, int leaderId, long accountId, String regionId) {
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));
    int raid = RaidInstanceService.createRaid(
        dao, leaderId, accountId, "L" + leaderId, "Raid" + leaderId, regionId, 3);
    check(RaidInstanceService.startRaid(dao, raid, leaderId, wk), "raid started");
    return raid;
  }

  private static long startTwoPlayerMiniGame(
      P12WaveStateDao dao, int charA, int charB, int gameType) {
    long matchId = PartyMiniGameService.autoMatch(dao, charA, "M" + charA, gameType);
    PartyMiniGameService.autoMatch(dao, charB, "M" + charB, gameType);
    PartyMiniGameService.setReady(dao, matchId, charA, true);
    PartyMiniGameService.setReady(dao, matchId, charB, true);
    check(PartyMiniGameService.startMatch(dao, matchId, charA, 1000L), "minigame started");
    return matchId;
  }

  private static void testMiniGameThreePlayerDisconnectBroadcasts(P12WaveStateDao dao)
      throws Exception {
    Session s1 = new Session("dc-mg-1", null, Stage.GAME);
    s1.characterId(1601);
    s1.playerSerial(16001);
    s1.account("MG1");
    Session s2 = new Session("dc-mg-2", null, Stage.GAME);
    s2.characterId(1602);
    s2.playerSerial(16002);
    s2.account("MG2");
    Session s3 = new Session("dc-mg-3", null, Stage.GAME);
    s3.characterId(1603);
    s3.playerSerial(16003);
    s3.account("MG3");
    LinkedHashMap<String, List<Packet>> inbox = new LinkedHashMap<>();
    inbox.put(s1.id(), new ArrayList<>());
    inbox.put(s2.id(), new ArrayList<>());
    inbox.put(s3.id(), new ArrayList<>());
    PartyMiniGameService.setPacketSender(
        (sess, pkt) -> inbox.computeIfAbsent(sess.id(), ignored -> new ArrayList<>()).add(pkt));
    try {
      for (Session s : List.of(s1, s2, s3)) {
        LinkedHashMap<String, Object> ov = new LinkedHashMap<>();
        PartyMiniGameService.handlePacket(
            dao, s.characterId(), s, new Packet(PartyMiniGameService.OP_AUTO_MATCHING, new byte[0]), ov);
        check(Integer.valueOf(0).equals(ov.get("Result")), "3p minigame auto match ok");
      }
      long matchId = queryInt(dao, "SELECT match_id FROM minigame_player WHERE character_id=1601");
      for (Session s : List.of(s1, s2, s3)) {
        LinkedHashMap<String, Object> ov = new LinkedHashMap<>();
        PartyMiniGameService.handlePacket(
            dao, s.characterId(), s, new Packet(PartyMiniGameService.OP_READY, new byte[0]), ov);
        check(Integer.valueOf(0).equals(ov.get("Result")), "3p minigame ready ok");
      }
      LinkedHashMap<String, Object> startOv = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(
          dao, 1601, s1, new Packet(PartyMiniGameService.OP_START, new byte[0]), startOv);
      check(Integer.valueOf(0).equals(startOv.get("Result")), "3p minigame start ok");
      inbox.values().forEach(List::clear);

      // First disconnect (active actor 1601): remaining 2 players receive 55158 Leave with NextActorSerial=16002
      PartyMiniGameService.onDisconnect(dao, 1601);
      check(inbox.get(s1.id()).isEmpty(), "disconnected actor receives 0 Leave frames");
      check(inbox.get(s2.id()).size() == 1 && inbox.get(s3.id()).size() == 1,
          "remaining 2 players receive 55158 Leave");
      for (Session peer : List.of(s2, s3)) {
        Packet pkt = inbox.get(peer.id()).get(0);
        check(pkt.opcode() == PartyMiniGameBroadcaster.S2C_LEAVE, "first disconnect emits 55158 Leave");
        var dec = P12BinaryWireCodec.decodeS2c(PartyMiniGameBroadcaster.S2C_LEAVE, pkt.body());
        check("MG1".equals(dec.get("PlayerId"))
            && ((Number) dec.get("ActorSerial")).intValue() == 16001
            && ((Number) dec.get("NextActorSerial")).intValue() == 16002,
            "Leave NextActorSerial matches handed-over actor 16002");
      }
      check(queryInt(dao, "SELECT active_actor_id FROM minigame_match WHERE match_id=" + matchId) == 1602,
          "DB active_actor_id handed over to 1602");
      check(PartyMiniGameService.roomSessionCount(matchId) == 2, "room session count is 2");
      inbox.values().forEach(List::clear);

      // Second disconnect (1602): remaining < 2 triggers early close -> s3 receives Leave(55158) + End(21176)
      PartyMiniGameService.onDisconnect(dao, 1602);
      check(inbox.get(s3.id()).size() == 2, "last online player receives Leave + End");
      Packet leavePkt = inbox.get(s3.id()).get(0);
      Packet endPkt = inbox.get(s3.id()).get(1);
      check(leavePkt.opcode() == PartyMiniGameBroadcaster.S2C_LEAVE, "second disconnect emits Leave first");
      check(endPkt.opcode() == PartyMiniGameBroadcaster.S2C_END, "early close emits 21176 End");
      var decLeave2 = P12BinaryWireCodec.decodeS2c(PartyMiniGameBroadcaster.S2C_LEAVE, leavePkt.body());
      check("MG2".equals(decLeave2.get("PlayerId"))
          && ((Number) decLeave2.get("ActorSerial")).intValue() == 16002
          && ((Number) decLeave2.get("NextActorSerial")).intValue() == 0,
          "second Leave NextActorSerial is 0 on close");
      var decEnd = P12BinaryWireCodec.decodeS2c(PartyMiniGameBroadcaster.S2C_END, endPkt.body());
      check(((Number) decEnd.get("EndType")).intValue() == PartyMiniGameBroadcaster.END_TYPE_EARLY_CLOSE
          && ((Number) decEnd.get("PlayerEndRewardInfoList")).longValue() == 0L,
          "early close 21176 End decoded cleanly");
      check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + matchId)),
          "match marked ENDED in SQLite");
      check(!PartyMiniGameService.hasRoom(matchId) && PartyMiniGameService.roomSessionCount(matchId) == 0,
          "room session index cleaned up on early close");
    } finally {
      PartyMiniGameService.resetPacketSender();
    }
  }

  private static void seedAutoBattleRoom(
      P12WaveStateDao dao, int roomId, int ownerId, long ownerAccount, int guestId, long guestAccount) {
    dao.runAtomic(true, conn -> {
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS p14_auto_room("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, stage_id TEXT NOT NULL,"
            + "owner_id INTEGER NOT NULL UNIQUE, cost INTEGER NOT NULL CHECK(cost=0))");
        st.execute("CREATE TABLE IF NOT EXISTS p14_auto_seat("
            + "character_id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + "room_id INTEGER NOT NULL REFERENCES p14_auto_room(id) ON DELETE CASCADE,"
            + "seat INTEGER NOT NULL CHECK(seat IN(0,1)), state TEXT NOT NULL,"
            + "UNIQUE(room_id,seat), UNIQUE(room_id,account_id))");
        st.execute("CREATE TABLE IF NOT EXISTS p14_auto_card("
            + "character_id INTEGER NOT NULL REFERENCES p14_auto_seat(character_id) ON DELETE CASCADE,"
            + "card_id TEXT NOT NULL, pos_x INTEGER NOT NULL, pos_y INTEGER NOT NULL,"
            + "PRIMARY KEY(character_id,card_id), UNIQUE(character_id,pos_x,pos_y))");
        st.execute("INSERT INTO p14_auto_room(id,title,stage_id,owner_id,cost) VALUES("
            + roomId + ",'Duel','RgCd01_St01'," + ownerId + ",0)");
        st.execute("INSERT INTO p14_auto_seat(character_id,account_id,room_id,seat,state) VALUES"
            + "(" + ownerId + "," + ownerAccount + "," + roomId + ",0,'LOCKED'),"
            + "(" + guestId + "," + guestAccount + "," + roomId + ",1,'POSITIONED')");
        st.execute("INSERT INTO p14_auto_card(character_id,card_id,pos_x,pos_y) VALUES"
            + "(" + ownerId + ",'CardA',0,0),(" + guestId + ",'CardB',0,0)");
      }
      return null;
    });
  }

  private static void assertAllFourModesCleaned(
      P12WaveStateDao dao, int pvpRoom, int charId, int opponentId,
      int raidSerial, long miniGameId, int autoRoomId) throws Exception {
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + pvpRoom)),
        "PvP room settled");
    check(queryInt(dao, "SELECT winner_id FROM pvp_match_history WHERE room_serial=" + pvpRoom) == opponentId,
        "PvP opponent awarded win");
    check(queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + opponentId) > 1500
            && queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + charId) < 1500,
        "PvP ranked rating settled");
    check("FAILED".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + raidSerial)),
        "in-progress raid marked FAILED");
    check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + miniGameId)),
        "minigame ended");
    check(queryInt(dao, "SELECT reward_granted FROM minigame_match WHERE match_id=" + miniGameId) == 1,
        "minigame marked reward_granted");
    check(queryInt(dao, "SELECT count(*) FROM p14_auto_seat WHERE character_id=" + charId) == 0,
        "autobattle seat freed");
    check("WAITING".equals(queryStr(dao, "SELECT state FROM p14_auto_seat WHERE character_id=" + opponentId)),
        "autobattle opponent reset to WAITING");
    check(queryInt(dao, "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + autoRoomId
            + " AND winner_id=" + opponentId + " AND loser_id=" + charId
            + " AND seed_hex='FORFEIT_DISCONNECT'") == 1,
        "autobattle forfeit recorded");
    check("IDLE".equals(P12ProgressionMiscService.currentAutoBattleState(charId)),
        "autobattle memory state cleared");
  }

  private static Session registerGameSession(GameContext ctx, String id, EmbeddedChannel channel) {
    Session session = new Session(id, channel, Stage.GAME);
    ctx.sessions().add(session);
    return session;
  }

  private static Packet issueSwitchPacket(GameContext ctx, String account) {
    ctx.accounts().findOrCreate(account, "");
    var gatewayChannel = new EmbeddedChannel();
    try {
      Session gatewaySession = new Session("gw-" + account, gatewayChannel, Stage.GATEWAY);
      gatewaySession.account(account);
      Packet allow = ctx.loginFrames().allowSwitchChannel(gatewaySession);
      PacketReader reader = new PacketReader(allow.body());
      reader.u32();
      String channelId = readWide(reader);
      String accountId = readWide(reader);
      String sessionKey = readWide(reader);
      PacketWriter writer = new PacketWriter();
      writeWide(writer, channelId);
      writeWide(writer, accountId);
      writeWide(writer, sessionKey);
      return new Packet(OpcodeCatalog.OP_SWITCH_CHANNEL, writer.toByteArray());
    } finally {
      gatewayChannel.finishAndReleaseAll();
    }
  }

  private static String readWide(PacketReader reader) {
    int count = reader.u16();
    byte[] raw = reader.bytes(count * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void writeWide(PacketWriter writer, String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    writer.u16(text.length() + 1);
    writer.bytes(utf16);
    writer.u16(0);
  }

  private static int queryInt(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "missing row for: " + sql);
      return rs.getInt(1);
    }
  }

  private static String queryStr(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "missing row for: " + sql);
      return rs.getString(1);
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

  private static void seedTempDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS login_channel(number INTEGER, id TEXT PRIMARY KEY, title TEXT, enabled INTEGER, capacity INTEGER, min_pvp_point INTEGER, max_pvp_point INTEGER, property_id TEXT, crowded_low INTEGER, crowded_high INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS login_protocol_config(key TEXT PRIMARY KEY, value TEXT NOT NULL, evidence TEXT NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS account_login_profile(account_id INTEGER PRIMARY KEY, premium_slots INTEGER NOT NULL DEFAULT 0, kirenos_spent_fatigue INTEGER NOT NULL DEFAULT 0, is_returnee INTEGER NOT NULL DEFAULT 0, return_expiration TEXT, returnee_grade INTEGER NOT NULL DEFAULT 0, yesterday_fatigue_used INTEGER NOT NULL DEFAULT 0, return_attend_count INTEGER NOT NULL DEFAULT 0, returnee_fatigue_seed_grade INTEGER NOT NULL DEFAULT 0, leave_days INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS account_item_package_fever(account_id INTEGER NOT NULL, package_id INTEGER NOT NULL, point INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,package_id))");
      s.execute("INSERT OR IGNORE INTO login_channel VALUES(1,'local-game','LocalGame',1,1000,0,0,'prop',100,800)");
      s.execute("INSERT OR IGNORE INTO login_protocol_config VALUES('default.channel.id','local-game','test'),('world.id','local-world','test'),('payments.url','','test'),('portal.id','','test'),('gateway.channel.id','local-login','test'),('period.event.elapsed.day','0','test')");
    }
  }

  private static void deleteTempDb(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    for (String f : new ArrayList<>(List.of("test.db-wal", "test.db-shm", "test.db-journal", "test.db"))) {
      Files.deleteIfExists(dir.resolve(f));
    }
    Files.deleteIfExists(dir);
  }

  private static void check(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }
}
