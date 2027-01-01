// 【模块职责】处理 6 条公会竞赛路由与 3 条通关/贡献榜路由的权限校验、状态推进与只读回包。
// 【上游入口与下游输出】GuildExpeditionService 按 ADVANCED_GUILD_OPCODES 委派至此；读写 GuildCompetitionStore。
// 【线程模型与不变量】严格校验非新手公会、原版等级/人数门槛与 MASTER/MANAGER 职级；绝不写入 p12_guild_competition。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更校验码或回包字段后运行 GuildCompetitionAndRankRegression 与 P12AllWavesRegression。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.game.GuildSync;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.GuildCompetitionStore.CompEntry;
import org.jfzr.pvp.GuildCompetitionStore.CompRound;
import org.jfzr.pvp.GuildCompetitionStore.GuildActor;
import org.jfzr.pvp.GuildCompetitionWire.StageRankFilter;
import org.jfzr.pvp.GuildCompetitionWire.StartStageRequest;
import org.jfzr.pvp.GuildRankStore.MemberWarRankPage;
import org.jfzr.pvp.GuildRankStore.MemberWarRankRow;
import org.jfzr.pvp.GuildRankStore.StageClearRankPage;
import org.jfzr.pvp.GuildRankStore.StageClearRankRow;
import org.jfzr.session.Session;
import org.jfzr.world.zenithboss.WorldBossQueries;

final class GuildCompetitionService {
  static final int RESULT_OK = 0;
  static final int RESULT_NO_GUILD = 1;
  static final int RESULT_NOVICE_GUILD = 2;
  static final int RESULT_NO_AUTHORITY = 3;
  static final int RESULT_THRESHOLD_NOT_MET = 4;
  static final int RESULT_NOT_APPLIED = 5;
  static final int RESULT_NO_OPPONENT = 6;
  static final int RESULT_ALREADY_SETTLED = 7;
  static final int RESULT_ATTEMPT_LIMIT_REACHED = 8;

  private GuildCompetitionService() {}

  static void handlePacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    int op = packet.opcode();
    switch (op) {
      case GuildExpeditionService.OP_GUILD_COMP_APPLY ->
          handleApply(dao, characterId, overrides);
      case GuildExpeditionService.OP_GUILD_COMP_BAN_SKILL ->
          handleSetBanSkills(dao, characterId, packet.body(), overrides);
      case GuildExpeditionService.OP_GUILD_COMP_STAGE_INFO ->
          handleStageInfo(dao, characterId, overrides);
      case GuildExpeditionService.OP_GUILD_COMP_MATCH_INFO ->
          handleMatchInfo(dao, characterId, overrides);
      case GuildExpeditionService.OP_GUILD_COMP_START_STAGE ->
          handleStartStage(dao, characterId, session, packet.body(), overrides);
      case GuildExpeditionService.OP_GUILD_COMP_RECORD ->
          handleRecordInfo(dao, characterId, overrides);
      case GuildExpeditionService.OP_GUILD_STAGE_CLEAR_TOPS ->
          handleStageClearTops(dao, overrides);
      case GuildExpeditionService.OP_GUILD_STAGE_CLEAR_RANK ->
          handleStageClearRankInfo(dao, characterId, packet.body(), overrides);
      case GuildExpeditionService.OP_GUILD_CONTRIB_RANK ->
          handleContributionRank(dao, characterId, overrides);
      default -> overrides.put("Result", RESULT_NO_GUILD);
    }
  }

  private static int validateOfficerEligibility(Connection conn, GuildActor actor)
      throws SQLException {
    if (actor == null) {
      return RESULT_NO_GUILD;
    }
    if (actor.novice()) {
      return RESULT_NOVICE_GUILD;
    }
    if (!GuildDao.hasAuthority(conn, actor.guildId(), actor.grade(), GuildDao.AUTH_KEY_SIEGE)) {
      return RESULT_NO_AUTHORITY;
    }
    int minLevel = GuildCompetitionStore.readRuleInt(
        conn, "GuildCompetitionMinLevel", GuildCompetitionStore.DEFAULT_MIN_GUILD_LEVEL);
    int minMembers = GuildCompetitionStore.readRuleInt(
        conn, "GuildCompetitionMinMembers", GuildCompetitionStore.DEFAULT_MIN_GUILD_MEMBERS);
    if (actor.guildLevel() < minLevel || actor.memberCount() < minMembers) {
      return RESULT_THRESHOLD_NOT_MET;
    }
    return RESULT_OK;
  }

  private static void handleApply(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    long[] syncedGuildId = {0L};
    int result = dao.runAtomic(true, conn -> {
      GuildActor actor = GuildCompetitionStore.loadActor(conn, characterId);
      int check = validateOfficerEligibility(conn, actor);
      if (check != RESULT_OK) {
        return check;
      }
      GuildCompetitionStore.applyCompetition(
          conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, actor.guildId());
      syncedGuildId[0] = actor.guildId();
      return RESULT_OK;
    });
    overrides.put("Result", result);
    if (result == RESULT_OK && syncedGuildId[0] > 0L) {
      GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
    }
  }

  private static void handleSetBanSkills(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    List<String> skills = GuildCompetitionWire.parseBanSkillList(body);
    String json = GuildCompetitionWire.encodeBanSkillsJson(skills);
    long[] syncedGuildId = {0L};
    int result = dao.runAtomic(true, conn -> {
      GuildActor actor = GuildCompetitionStore.loadActor(conn, characterId);
      int check = validateOfficerEligibility(conn, actor);
      if (check != RESULT_OK) {
        return check;
      }
      boolean updated = GuildCompetitionStore.updateBanSkills(
          conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, actor.guildId(), json);
      if (updated) {
        syncedGuildId[0] = actor.guildId();
      }
      return updated ? RESULT_OK : RESULT_NOT_APPLIED;
    });
    overrides.put("Result", result);
    if (result == RESULT_OK && syncedGuildId[0] > 0L) {
      GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
    }
  }

  private static void handleStartStage(
      P12WaveStateDao dao, int characterId, Session session, byte[] body,
      Map<String, Object> overrides) {
    StartStageRequest req = GuildCompetitionWire.parseStartStageRequest(body);
    long[] syncedGuildId = {0L};
    String[] banSkillsHolder = {"[]"};
    int result = dao.runAtomic(true, conn -> {
      GuildActor actor = GuildCompetitionStore.loadActor(conn, characterId);
      if (actor == null) {
        return RESULT_NO_GUILD;
      }
      if (actor.novice()) {
        return RESULT_NOVICE_GUILD;
      }
      CompEntry entry = GuildCompetitionStore.loadEntry(
          conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, actor.guildId());
      int stateErr = validateEntryForStart(entry);
      if (stateErr != RESULT_OK) {
        return stateErr;
      }
      boolean started = GuildCompetitionStore.recordStageAttempt(
          conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, actor.guildId(),
          req.roundNo(), req.stageId());
      if (!started) {
        return RESULT_ATTEMPT_LIMIT_REACHED;
      }
      syncedGuildId[0] = actor.guildId();
      banSkillsHolder[0] = resolveStageBanSkillsJson(conn, entry);
      return RESULT_OK;
    });
    overrides.put("Result", result);
    overrides.put("StageId", req.stageId());
    overrides.put("RoundNo", req.roundNo());
    if (result == RESULT_OK) {
      List<String> banned = GuildCompetitionWire.parseBanSkillsJson(banSkillsHolder[0]);
      overrides.put(WorldBossQueries.PUSH_PACKETS_KEY, buildStartStageSuccessPackets(banned));
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
      return;
    }
    String playerName = resolveSessionPlayerName(session);
    overrides.put(
        WorldBossQueries.PUSH_PACKETS_KEY,
        List.of(buildStartStageFailedPacket(playerName, result)));
  }

  private static int validateEntryForStart(CompEntry entry) {
    if (entry == null || !entry.applied()) {
      return RESULT_NOT_APPLIED;
    }
    if (entry.state() == GuildCompetitionStore.STATE_SETTLED) {
      return RESULT_ALREADY_SETTLED;
    }
    if (entry.isNoOpponent() || entry.opponentGuildId() <= 0L) {
      return RESULT_NO_OPPONENT;
    }
    return RESULT_OK;
  }

  private static String resolveStageBanSkillsJson(Connection conn, CompEntry entry)
      throws SQLException {
    if (entry.opponentGuildId() > 0L) {
      CompEntry opponent = GuildCompetitionStore.loadEntry(
          conn, entry.seasonKey(), entry.opponentGuildId());
      if (opponent != null && opponent.banSkillsJson() != null
          && !"[]".equals(opponent.banSkillsJson().trim())) {
        return opponent.banSkillsJson();
      }
    }
    return entry.banSkillsJson() == null ? "[]" : entry.banSkillsJson();
  }

  private static List<Packet> buildStartStageSuccessPackets(List<String> bannedSkills) {
    Packet banList = P12BinaryWireCodec.encodeS2c(
        GuildCompetitionWire.S2C_COMP_BANNED_SKILL_LIST,
        Map.of("BannedSkills", GuildCompetitionWire.encodeBannedSkillsArray(bannedSkills)));
    Packet timerStart = P12BinaryWireCodec.encodeS2c(
        GuildCompetitionWire.S2C_START_GUILD_TIME_RECORD, Map.of());
    return List.of(banList, timerStart);
  }

  private static Packet buildStartStageFailedPacket(String playerName, int resultCode) {
    return P12BinaryWireCodec.encodeS2c(
        GuildCompetitionWire.S2C_START_STAGE_FAILED,
        Map.of(
            "PlayerIds", GuildCompetitionWire.encodePlayerIdsArray(playerName),
            "BlockExpiration", 0L,
            "Result", resultCode));
  }

  private static String resolveSessionPlayerName(Session session) {
    if (session == null || session.account() == null) {
      return "";
    }
    return session.account();
  }

  private static void handleStageInfo(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    try (Connection conn = dao.database().open()) {
      GuildActor actor = GuildCompetitionStore.loadActor(conn, characterId);
      if (actor == null) {
        fillEmptyStageInfo(overrides, "");
        return;
      }
      CompEntry entry = GuildCompetitionStore.loadEntry(
          conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, actor.guildId());
      if (entry == null) {
        fillEmptyStageInfo(overrides, actor.guildName());
        return;
      }
      List<CompRound> myRounds = GuildCompetitionStore.loadRounds(
          conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, actor.guildId());
      List<CompRound> oppRounds = entry.isNoOpponent()
          ? List.of()
          : GuildCompetitionStore.loadRounds(
              conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, entry.opponentGuildId());
      overrides.put("State", entry.state());
      overrides.put("GuildName_2", entry.guildName());
      overrides.put("RatingPoint_3", entry.ratingPoint());
      overrides.put("GuildName_5", entry.isNoOpponent() ? "" : entry.opponentGuildName());
      overrides.put("RatingPoint_6", entry.isNoOpponent() ? 0 : entry.opponentRatingPoint());
      overrides.put("WarPoint", entry.warPoint());
      overrides.put("IsNoOpponent", entry.isNoOpponent());
      overrides.put("IsApplied", entry.applied());
      overrides.put("StageClearTimes", GuildCompetitionWire.encodeStageClearTimes(myRounds));
      overrides.put("RoundResults", GuildCompetitionWire.encodeRoundResults(myRounds));
      overrides.put("StageLimits", GuildCompetitionWire.encodeStageLimits(myRounds));
      overrides.put("Stages", GuildCompetitionWire.encodeStagesArray(myRounds, oppRounds));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild competition stage info", failure);
    }
  }

  private static void fillEmptyStageInfo(Map<String, Object> overrides, String guildName) {
    overrides.put("State", GuildCompetitionStore.STATE_IDLE);
    overrides.put("GuildName_2", guildName);
    overrides.put("RatingPoint_3", 0);
    overrides.put("GuildName_5", "");
    overrides.put("RatingPoint_6", 0);
    overrides.put("WarPoint", 0);
    overrides.put("IsNoOpponent", true);
    overrides.put("IsApplied", false);
  }

  private static void handleMatchInfo(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    try (Connection conn = dao.database().open()) {
      GuildActor actor = GuildCompetitionStore.loadActor(conn, characterId);
      if (actor == null) {
        overrides.put("IsNoOpponent", true);
        return;
      }
      CompEntry entry = GuildCompetitionStore.loadEntry(
          conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, actor.guildId());
      if (entry == null) {
        overrides.put("IsNoOpponent", true);
        return;
      }
      List<CompRound> myRounds = GuildCompetitionStore.loadRounds(
          conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, actor.guildId());
      List<CompRound> oppRounds = entry.isNoOpponent()
          ? List.of()
          : GuildCompetitionStore.loadRounds(
              conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, entry.opponentGuildId());
      overrides.put("MyGuildRounds", GuildCompetitionWire.encodeGuildRoundsMap(myRounds));
      overrides.put("OpponentGuildRounds", GuildCompetitionWire.encodeGuildRoundsMap(oppRounds));
      overrides.put("IsNoOpponent", entry.isNoOpponent());
      overrides.put("Stages", GuildCompetitionWire.encodeStagesArray(myRounds, oppRounds));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild competition match info", failure);
    }
  }

  private static void handleRecordInfo(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    try (Connection conn = dao.database().open()) {
      GuildActor actor = GuildCompetitionStore.loadActor(conn, characterId);
      if (actor == null) {
        fillEmptyRecordInfo(overrides, "");
        return;
      }
      CompEntry entry = GuildCompetitionStore.loadEntry(
          conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, actor.guildId());
      if (entry == null) {
        fillEmptyRecordInfo(overrides, actor.guildName());
        return;
      }
      List<CompRound> rounds = GuildCompetitionStore.loadRounds(
          conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, actor.guildId());
      overrides.put("GuildName", entry.guildName());
      overrides.put("RatingPoint", entry.ratingPoint());
      overrides.put("CompetitionInfo", GuildCompetitionWire.encodeCompetitionInfoMap(rounds));
      overrides.put("IsNoOpponent", entry.isNoOpponent());
      overrides.put("Histories", GuildCompetitionWire.encodeHistoriesArray(rounds));
      overrides.put("VictoryGuild", resolveVictoryGuild(entry, rounds));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild competition record info", failure);
    }
  }

  private static void fillEmptyRecordInfo(Map<String, Object> overrides, String guildName) {
    overrides.put("GuildName", guildName);
    overrides.put("RatingPoint", 0);
    overrides.put("IsNoOpponent", true);
    overrides.put("VictoryGuild", "");
  }

  private static String resolveVictoryGuild(CompEntry entry, List<CompRound> rounds) {
    for (int i = rounds.size() - 1; i >= 0; i--) {
      String winner = rounds.get(i).victoryGuild();
      if (winner != null && !winner.isBlank()) {
        return winner;
      }
    }
    if (entry.state() == GuildCompetitionStore.STATE_SETTLED
        && entry.applied() && entry.isNoOpponent()) {
      return entry.guildName();
    }
    return "";
  }

  private static void handleStageClearTops(
      P12WaveStateDao dao, Map<String, Object> overrides) {
    try (Connection conn = dao.database().open()) {
      List<StageClearRankRow> tops = GuildRankStore.loadStageClearTops(conn);
      if (!tops.isEmpty()) {
        overrides.put("Tops", GuildCompetitionWire.encodeStageClearTops(tops));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read stage clear rank tops", failure);
    }
  }

  private static void handleStageClearRankInfo(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    StageRankFilter filter = GuildCompetitionWire.parseStageRankFilter(body);
    try (Connection conn = dao.database().open()) {
      GuildActor actor = GuildCompetitionStore.loadActor(conn, characterId);
      long myGuildId = actor == null ? 0L : actor.guildId();
      StageClearRankPage page = GuildRankStore.loadStageClearRankPage(
          conn, filter.stageHash(), filter.stageId(), myGuildId);
      if (!page.topRows().isEmpty()) {
        overrides.put("Infos", GuildCompetitionWire.encodeStageClearRankInfos(page.topRows()));
      }
      overrides.put("MyGuildRank", page.myGuildRank());
      overrides.put("MyGuildDuration", page.myGuildDurationMs());
      overrides.put("Result", "SUCCESS");
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read stage clear rank info", failure);
    }
  }

  private static void handleContributionRank(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    try (Connection conn = dao.database().open()) {
      GuildActor actor = GuildCompetitionStore.loadActor(conn, characterId);
      if (actor == null) {
        overrides.put("Result", RESULT_NO_GUILD);
        overrides.put("OidGuild", 0L);
        overrides.put("MyRank", 0L);
        overrides.put("WeeklyContributionWarPoint", 0L);
        overrides.put("RankCount", 0);
        overrides.put(WorldBossQueries.PUSH_PACKETS_KEY, List.of(buildContributionRankPacket(List.of())));
        return;
      }
      MemberWarRankPage page = GuildRankStore.loadMemberWeeklyWarRankPage(
          conn, GuildRankStore.currentWeekKey(), actor.guildId(), characterId);
      List<MemberWarRankRow> rows = page.rowsIncludingSelf();
      overrides.put("Result", RESULT_OK);
      overrides.put("OidGuild", actor.guildId());
      overrides.put("MyRank", page.myRank());
      overrides.put("WeeklyContributionWarPoint", GuildCompetitionWire.clampU32(page.myWeeklyWarPoint()));
      overrides.put("RankCount", rows.size());
      overrides.put(WorldBossQueries.PUSH_PACKETS_KEY, List.of(buildContributionRankPacket(rows)));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild contribution rank", failure);
    }
  }

  private static Packet buildContributionRankPacket(List<MemberWarRankRow> rows) {
    return P12BinaryWireCodec.encodeS2c(
        GuildCompetitionWire.S2C_MEMBER_INFO_CHANGED_BULK_INT,
        Map.of(
            "ChangeName", GuildCompetitionWire.CHANGE_WEEKLY_CONTRIBUTION_WAR_POINT,
            "Members", GuildCompetitionWire.encodeContributionRankMap(rows)));
  }

  static void settleRoundAtomic(
      Connection conn, String seasonKey, long guildId, long opponentGuildId, int roundNo,
      String stageId, long clearTimeMs, int myScore, int opponentScore, int resultCode,
      String victoryGuild, int ratingDelta, int warPointDelta, int actorCharacterId,
      String players, long nowMs) throws SQLException {
    GuildCompetitionStore.recordRoundResultAtomic(
        conn, seasonKey, guildId, opponentGuildId, roundNo, stageId,
        clearTimeMs, myScore, opponentScore, resultCode, victoryGuild,
        ratingDelta, warPointDelta, nowMs);
    if (clearTimeMs > 0L) {
      GuildRankStore.recordStageClearAtomic(conn, guildId, 0, stageId, clearTimeMs, players, nowMs);
    }
    if (actorCharacterId > 0 && warPointDelta > 0) {
      String weekKey = RaidInstanceService.weekKey(java.time.Instant.ofEpochMilli(nowMs));
      GuildRankStore.addMemberWeeklyWarPointAtomic(
          conn, weekKey, guildId, actorCharacterId, warPointDelta, nowMs);
    }
  }
}
