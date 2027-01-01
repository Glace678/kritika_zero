// 【模块职责】处理 6 条公会竞赛路由与 3 条通关/贡献榜路由的权限校验、状态推进与只读回包。
// 【上游入口与下游输出】GuildExpeditionService 按 ADVANCED_GUILD_OPCODES 委派至此；读写 GuildCompetitionStore。
// 【线程模型与不变量】严格校验非新手公会、原版等级/人数门槛与 MASTER/MANAGER 职级；绝不写入 p12_guild_competition。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更校验码或回包字段后运行 GuildCompetitionAndRankRegression 与 P12AllWavesRegression。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
  static final int RESULT_INVALID_REQUEST = 6;
  static final String PROP_ALLOWED_STAGES = "jfzr.l072.comp.allowedStages";
  static final Set<String> DEFAULT_ALLOWED_STAGES = Set.of(
      "GuildCompStage01", "GuildCompStage02", "GuildCompStage03", "GuildCompStage04",
      "CompStage_01", "CompStage_02", "CompStage_03", "CompStage_04",
      "STAGE_COMP_01", "STAGE_COMP_02", "STAGE_COMP_03", "STAGE_BOSS_FINAL");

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
          handleStartStage(dao, characterId, packet.body(), overrides);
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
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    StartStageRequest req = GuildCompetitionWire.parseStartStageRequest(body);
    long[] syncedGuildId = {0L};
    int result = dao.runAtomic(true, conn -> {
      GuildActor actor = GuildCompetitionStore.loadActor(conn, characterId);
      if (actor == null) {
        return RESULT_NO_GUILD;
      }
      if (actor.novice()) {
        return RESULT_NOVICE_GUILD;
      }
      if (!GuildCompetitionStore.isValidStageAttempt(
          conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, actor.guildId(),
          req.roundNo(), req.stageId())) {
        return RESULT_INVALID_REQUEST;
      }
      boolean started = GuildCompetitionStore.recordStageAttempt(
          conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, actor.guildId(),
          req.roundNo(), req.stageId());
      if (started) {
        syncedGuildId[0] = actor.guildId();
      }
      return started ? RESULT_OK : RESULT_NOT_APPLIED;
    });
    overrides.put("Result", result);
    if (result == RESULT_OK && syncedGuildId[0] > 0L) {
      GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
    }
  }

  static Set<String> loadAllowedStages(Connection conn) throws SQLException {
    String configured = readRuleText(conn, "GuildCompetitionAllowedStages");
    if (configured == null || configured.isBlank()) {
      configured = System.getProperty(PROP_ALLOWED_STAGES);
    }
    if (configured == null || configured.isBlank()) {
      return DEFAULT_ALLOWED_STAGES;
    }
    Set<String> parsed = new LinkedHashSet<>();
    for (String token : configured.split(",")) {
      String trimmed = token.trim();
      if (!trimmed.isEmpty()) {
        parsed.add(trimmed);
      }
    }
    return parsed.isEmpty() ? DEFAULT_ALLOWED_STAGES : Set.copyOf(parsed);
  }

  private static String readRuleText(Connection conn, String key) throws SQLException {
    if (conn == null || !PvpMatchService.hasTable(conn, "guild_rule")) {
      return null;
    }
    try (PreparedStatement ps = conn.prepareStatement("SELECT value FROM guild_rule WHERE key = ?")) {
      ps.setString(1, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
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
      List<MemberWarRankRow> rows = GuildRankStore.loadMemberWeeklyWarRanks(
          conn, GuildRankStore.currentWeekKey(), actor.guildId());
      long myRank = 0L;
      long myPoint = 0L;
      for (int i = 0; i < rows.size(); i++) {
        MemberWarRankRow row = rows.get(i);
        if (row.characterId() == characterId) {
          myRank = i + 1L;
          myPoint = row.weeklyWarPoint();
          break;
        }
      }
      overrides.put("Result", RESULT_OK);
      overrides.put("OidGuild", actor.guildId());
      overrides.put("MyRank", myRank);
      overrides.put("WeeklyContributionWarPoint", myPoint);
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
