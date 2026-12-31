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
import org.jfzr.session.Stage;

public final class DisconnectCleanupLifecycleRegression {
  private static int checks;

  private DisconnectCleanupLifecycleRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("disconnect-cleanup-lifecycle-");
    Path minimalResources = Path.of("resource-minimal").toAbsolutePath().normalize();
    String resourceRoot = Files.isDirectory(minimalResources) ? minimalResources.toString() : dir.toString();
    var config = buildConfig(dir.resolve("test.db"), resourceRoot);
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
      testLogOffWithChannelCleansVillageAndAllModes(ctx, handler, dao);
      testLogOffWithoutChannelDrainsExperienceAndCleansModes(ctx, handler, dao);
      testPreRevokeKickCleansExperienceAndAllModes(ctx, handler, dao);
      testRevokeAccountSessionsKickCleansVillageAndAllModes(ctx, handler, dao);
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
      check(s1.isSharedStateCleaned(), "s1 shared state marked cleaned on takeover");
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
      boolean s2TookOver = !s2.isRevoked() && ch2.isOpen();
      if (s2TookOver) {
        check(ctx.sessions().isActiveAccountOwner(s2), "s2 owns account when takeover wins round=" + round);
      } else {
        check(!ch2.isOpen() && ctx.sessions().activeAccountOwner(account) == null,
            "s2 closed when disconnect revokes switch ticket first round=" + round);
      }
      check(s1.isSharedStateCleaned(), "s1 shared state cleaned in concurrent race round=" + round);
      check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + pvpRoom)),
          "PvP room settled once in concurrent race round=" + round);
      check(queryInt(dao, "SELECT count(*) FROM pvp_match_history WHERE room_serial=" + pvpRoom) == 1,
          "PvP match history has single row in concurrent race round=" + round);
      if (s2TookOver) {
        handler.onDisconnect(s2);
      }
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

  private static void testLogOffWithChannelCleansVillageAndAllModes(
      GameContext ctx, GameHandler handler, P12WaveStateDao dao) throws Exception {
    String account = "acct_logoff_channel";
    var ch = new EmbeddedChannel();
    Session s = registerGameSession(ctx, "logoff-ch", ch);
    try {
      handler.onPacket(s, issueSwitchPacket(ctx, account));
      int charId = 1701;
      int oppId = 1702;
      seedCharacterAndVillage(dao, account, charId, "LogOffCh", "TownBefore");
      s.characterId(charId);
      s.villageEntry(true);
      s.currentStage("TownLogOff");
      int pvpRoom = startRankedPvpMatch(dao, charId, oppId);
      int raidSerial = startInProgressRaid(dao, charId, 17010L, "R_LOGOFF_CH");
      long miniGameId = startTwoPlayerMiniGame(dao, charId, oppId, 23);
      seedAutoBattleRoom(dao, 603, oppId, 17020L, charId, 17010L);

      handler.onPacket(s, new Packet(OpcodeCatalog.OP_LOGOFF, new byte[0]));
      check(s.isRevoked(), "OP_LOGOFF revokes session immediately");
      check(!ctx.sessions().isActiveAccountOwner(s), "OP_LOGOFF releases SessionManager ownership immediately");
      check(!ch.isOpen(), "OP_LOGOFF closes channel");

      handler.onDisconnect(s);
      check(s.isSharedStateCleaned(), "OP_LOGOFF disconnect marks shared state cleaned");
      check("TownLogOff".equals(queryStr(dao, "SELECT current_village FROM character_progress WHERE character_id=" + charId)),
          "OP_LOGOFF disconnect persists exit village");
      assertAllFourModesCleaned(dao, pvpRoom, charId, oppId, raidSerial, miniGameId, 603);

      int oppRating = queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + oppId);
      handler.onDisconnect(s);
      check(queryInt(dao, "SELECT count(*) FROM pvp_match_history WHERE room_serial=" + pvpRoom) == 1,
          "duplicate disconnect after OP_LOGOFF does not double-settle PvP");
      check(queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + oppId) == oppRating,
          "duplicate disconnect after OP_LOGOFF preserves PvP rating");
    } finally {
      ctx.sessions().remove(s);
      ch.finishAndReleaseAll();
    }
  }

  private static void testLogOffWithoutChannelDrainsExperienceAndCleansModes(
      GameContext ctx, GameHandler handler, P12WaveStateDao dao) throws Exception {
    String account = "acct_logoff_noch";
    Session s = registerGameSession(ctx, "logoff-noch", null);
    try {
      handler.onPacket(s, issueSwitchPacket(ctx, account));
      int charId = 1711;
      int oppId = 1712;
      seedCharacterAndVillage(dao, account, charId, "LogOffNoCh", "TownInit");
      bindDungeonPendingExperience(s, charId, "run-logoff-noch", 9001);
      int pvpRoom = startRankedPvpMatch(dao, charId, oppId);
      int raidSerial = startInProgressRaid(dao, charId, 17110L, "R_LOGOFF_NOCH");
      long miniGameId = startTwoPlayerMiniGame(dao, charId, oppId, 24);
      seedAutoBattleRoom(dao, 604, oppId, 17120L, charId, 17110L);

      handler.onPacket(s, new Packet(OpcodeCatalog.OP_LOGOFF, new byte[0]));
      check(s.isRevoked(), "channel-less OP_LOGOFF revokes session");
      check(!ctx.sessions().isActiveAccountOwner(s), "channel-less OP_LOGOFF releases ownership");
      check(s.isSharedStateCleaned(), "channel-less OP_LOGOFF cleans shared state directly");
      check(s.takeExperienceDeaths().isEmpty(), "channel-less OP_LOGOFF drains pending XP queue");
      check(queryInt(dao, "SELECT exp FROM game_character WHERE id=" + charId) == 100,
          "channel-less OP_LOGOFF flushes pending monster XP to DB");
      check(queryInt(dao, "SELECT count(*) FROM monster_exp_death WHERE character_id=" + charId) == 1,
          "channel-less OP_LOGOFF records single monster_exp_death");
      assertAllFourModesCleaned(dao, pvpRoom, charId, oppId, raidSerial, miniGameId, 604);

      handler.onDisconnect(s);
      check(queryInt(dao, "SELECT exp FROM game_character WHERE id=" + charId) == 100,
          "duplicate disconnect after channel-less OP_LOGOFF does not double-grant XP");
      check(queryInt(dao, "SELECT count(*) FROM pvp_match_history WHERE room_serial=" + pvpRoom) == 1,
          "duplicate disconnect after channel-less OP_LOGOFF does not double-settle PvP");
    } finally {
      ctx.sessions().remove(s);
    }
  }

  private static void testPreRevokeKickCleansExperienceAndAllModes(
      GameContext ctx, GameHandler handler, P12WaveStateDao dao) throws Exception {
    String account = "acct_prerevoke_kick";
    var ch = new EmbeddedChannel();
    Session s = registerGameSession(ctx, "kick-revoke", ch);
    try {
      handler.onPacket(s, issueSwitchPacket(ctx, account));
      int charId = 1721;
      int oppId = 1722;
      seedCharacterAndVillage(dao, account, charId, "RevokeKick", "TownInit");
      bindDungeonPendingExperience(s, charId, "run-prerevoke-kick", 9002);
      int pvpRoom = startRankedPvpMatch(dao, charId, oppId);
      int raidSerial = startInProgressRaid(dao, charId, 17210L, "R_REVOKE_KICK");
      long miniGameId = startTwoPlayerMiniGame(dao, charId, oppId, 25);
      seedAutoBattleRoom(dao, 605, oppId, 17220L, charId, 17210L);

      s.revoke();
      ch.close();
      check(s.isRevoked(), "pre-revoke kick marks session revoked immediately");
      check(!ctx.sessions().isActiveAccountOwner(s), "pre-revoke kick releases ownership immediately");

      handler.onDisconnect(s);
      check(s.isSharedStateCleaned(), "pre-revoke kick disconnect cleans shared state");
      check(s.takeExperienceDeaths().isEmpty(), "pre-revoke kick disconnect drains pending XP queue");
      check(queryInt(dao, "SELECT exp FROM game_character WHERE id=" + charId) == 100,
          "pre-revoke kick disconnect flushes pending monster XP");
      check(queryInt(dao, "SELECT count(*) FROM monster_exp_death WHERE character_id=" + charId) == 1,
          "pre-revoke kick disconnect records single monster_exp_death");
      assertAllFourModesCleaned(dao, pvpRoom, charId, oppId, raidSerial, miniGameId, 605);

      handler.onDisconnect(s);
      check(queryInt(dao, "SELECT count(*) FROM pvp_match_history WHERE room_serial=" + pvpRoom) == 1,
          "duplicate disconnect after pre-revoke kick does not double-settle PvP");
    } finally {
      ctx.sessions().remove(s);
      ch.finishAndReleaseAll();
    }
  }

  private static void testRevokeAccountSessionsKickCleansVillageAndAllModes(
      GameContext ctx, GameHandler handler, P12WaveStateDao dao) throws Exception {
    String account = "acct_revoke_sessions_kick";
    var ch = new EmbeddedChannel();
    Session s = registerGameSession(ctx, "kick-mgr", ch);
    try {
      handler.onPacket(s, issueSwitchPacket(ctx, account));
      int charId = 1731;
      int oppId = 1732;
      seedCharacterAndVillage(dao, account, charId, "MgrKick", "TownOld");
      s.characterId(charId);
      s.villageEntry(true);
      s.currentStage("TownMgrKick");
      int pvpRoom = startRankedPvpMatch(dao, charId, oppId);
      int raidSerial = startInProgressRaid(dao, charId, 17310L, "R_MGR_KICK");
      long miniGameId = startTwoPlayerMiniGame(dao, charId, oppId, 26);
      seedAutoBattleRoom(dao, 606, oppId, 17320L, charId, 17310L);

      int revoked = ctx.sessions().revokeAccountSessions(account);
      check(revoked >= 1, "revokeAccountSessions revokes active game session");
      check(s.isRevoked() && !ch.isOpen(), "revokeAccountSessions revokes and closes channel");
      check(!ctx.sessions().isActiveAccountOwner(s), "revokeAccountSessions releases ownership");

      handler.onDisconnect(s);
      check(s.isSharedStateCleaned(), "revokeAccountSessions disconnect cleans shared state");
      check("TownMgrKick".equals(queryStr(dao, "SELECT current_village FROM character_progress WHERE character_id=" + charId)),
          "revokeAccountSessions disconnect persists exit village");
      assertAllFourModesCleaned(dao, pvpRoom, charId, oppId, raidSerial, miniGameId, 606);

      handler.onDisconnect(s);
      check(queryInt(dao, "SELECT count(*) FROM pvp_match_history WHERE room_serial=" + pvpRoom) == 1,
          "duplicate disconnect after revokeAccountSessions does not double-settle PvP");
    } finally {
      ctx.sessions().remove(s);
      ch.finishAndReleaseAll();
    }
  }

  private static void bindDungeonPendingExperience(
      Session s, int charId, String runId, int npcSerial) {
    s.characterId(charId);
    s.villageEntry(false);
    s.dungeonRunId(runId);
    s.currentStage("stage_ok");
    s.combatSector("sec1");
    s.combatPlayerHp(100.0);
    s.questNpc(npcSerial, "poc2_mob");
    s.noteQuestDeath(npcSerial);
  }

  private static void seedCharacterAndVillage(
      P12WaveStateDao dao, String account, int charId, String name, String village) {
    dao.runAtomic(true, conn -> {
      try (Statement st = conn.createStatement()) {
        long accountId = 1L;
        try (ResultSet rs = st.executeQuery("SELECT id FROM account WHERE login='" + account + "'")) {
          if (rs.next()) {
            accountId = rs.getLong(1);
          }
        }
        st.execute("INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, class_id, level, exp) "
            + "VALUES(" + charId + "," + accountId + ",0,'" + name + "',1,1,0)");
        st.execute("INSERT OR REPLACE INTO character_progress(character_id, enter_count, current_village, tutorial_done) "
            + "VALUES(" + charId + ",1,'" + village + "',1)");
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
    check("IN_PROGRESS".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + raidSerial)),
        "in-progress raid stays IN_PROGRESS during disconnect grace period");
    check(queryInt(dao, "SELECT is_delayed FROM raid_member WHERE raid_serial=" + raidSerial
            + " AND character_id=" + charId) == 1
            && queryInt(dao, "SELECT member_state FROM raid_member WHERE raid_serial=" + raidSerial
            + " AND character_id=" + charId) == 0,
        "in-progress raid member marked delayed on disconnect");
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
      seedExperienceFixtureTables(s);
    }
  }

  private static void seedExperienceFixtureTables(Statement st) throws Exception {
    st.execute("CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY, character_id INTEGER, title_id TEXT, expires_at INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))");
    st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT, ActionListId TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, Level INTEGER, IsStageLevelByPlayer TEXT, EnableGiveExpWhenNpcDie TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, Id TEXT, RaceId TEXT, Ignorable TEXT, AiScript TEXT, HpGaugeLine TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS NamedNpc(row_id INTEGER PRIMARY KEY, Id TEXT, BaseNpcId TEXT, Rank TEXT, Ignorable TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS monster_loot_npc_definition(npc_id TEXT PRIMARY KEY, definition_xml TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS monster_exp_setting(key TEXT PRIMARY KEY, value TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS monster_exp_curve(level INTEGER PRIMARY KEY, base_exp INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS monster_exp_multiplier(kind TEXT, name TEXT, multiplier REAL)");
    st.execute("CREATE TABLE IF NOT EXISTS monster_exp_level_diff(min_difference INTEGER, max_difference INTEGER, slope REAL, intercept REAL)");
    st.execute("CREATE TABLE IF NOT EXISTS monster_exp_death(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, npc_id TEXT NOT NULL, npc_level INTEGER NOT NULL, amount INTEGER NOT NULL, reason TEXT NOT NULL, PRIMARY KEY(character_id, run_id, stage_id, npc_serial))");
    st.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER, updated_at TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER, event_key TEXT, amount INTEGER, source TEXT, old_level INTEGER, new_level INTEGER, old_exp INTEGER, new_exp INTEGER, old_sp INTEGER, new_sp INTEGER, base_amount INTEGER, multiplier REAL, UNIQUE(character_id, event_key))");
    st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT, enabled INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS Skill(Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, SkillType TEXT, SkillDetailInfo_MinLevelToLearn INTEGER, SkillDetailInfo_LearnInterval INTEGER, SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_AutoLearnSkillLevel INTEGER, SkillDetailInfo_LimitedLevel INTEGER, SkillDetailInfo_SpToLearn INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS SkillPointInfo(row_id INTEGER, Id TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS SkillPointPerLevelInfo(row_id INTEGER, LevelRange TEXT, GainSkillPoint INTEGER, _parent_table TEXT, _parent_row_id TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER, item_row_id INTEGER, item_id TEXT, tab INTEGER DEFAULT 0, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, stack_count INTEGER, grade TEXT, durability REAL, enhance_level INTEGER DEFAULT 0, equipped INTEGER DEFAULT 0, option_choice TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL, source TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP, instance_id INTEGER, PRIMARY KEY(character_id, slot))");
    st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS class_actor_status_default(class_code TEXT, status_key TEXT, value REAL, source TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT, value TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER, required_rating REAL)");
    st.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT, status_value REAL, vip_step TEXT, step_level INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER, membership_expire INTEGER, vip_point INTEGER)");
    st.execute("INSERT OR IGNORE INTO stage_combat_power_critical_requirement VALUES(1, 100.0)");
    st.execute("INSERT OR IGNORE INTO stage_combat_power_setting VALUES('percent','100'),('attack_factor','1'),('primary_step','1'),('primary_step_bonus','0'),('primary_linear','0'),('critical_BaseProbability','0'),('critical_DeltaPerValueDiff','0'),('critical_Min','0'),('critical_Max','1')");
    st.execute("INSERT OR IGNORE INTO ClassInfo(row_id, ClassType, Id, ActionListId) VALUES(1, 1, 'F_WARRIOR', '')");
    st.execute("INSERT OR IGNORE INTO StageInfo VALUES(1, 'stage_ok', 'STAGE', 1, 'true', 'true')");
    st.execute("INSERT OR IGNORE INTO Npc(row_id, Id, RaceId, Ignorable, AiScript) VALUES(1, 'poc2_mob','actor','false','walk')");
    st.execute("INSERT OR IGNORE INTO monster_loot_npc_definition VALUES('poc2_mob','<item><Level value=\"1\"/><ClassType value=\"basic\"/><DefaultStatus><item type=\"pair\"><key value=\"Exp\"/><value value=\"100\"/></item></DefaultStatus></item>')");
    st.execute("INSERT OR IGNORE INTO monster_exp_setting VALUES('stage_default_give_exp','true'),('npc_default_give_exp','true'),('rate_min','0'),('rate_max','2'),('grant_min','1'),('grant_max','10000'),('dead_player_rate','0.5')");
    st.execute("INSERT OR IGNORE INTO monster_exp_curve VALUES(1, 100)");
    st.execute("INSERT OR IGNORE INTO monster_exp_multiplier VALUES('CLASS','basic',1.0),('RANK','NORMAL',1.0)");
    st.execute("INSERT OR IGNORE INTO monster_exp_level_diff VALUES(-200, 200, 0, 1)");
    st.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('progression.max_level','70'),('progression.experience_multiplier','1')");
    st.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(1, 1000),(2, 2000)");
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
