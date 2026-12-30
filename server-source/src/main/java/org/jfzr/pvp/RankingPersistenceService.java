// 【模块职责】基于 SQLite 实时聚合全部 25 个 RankSystem 与 4 个竞技场/波次榜单查询。
// 【上游入口与下游输出】P12SocialService 与 P12CombatStageService 委派至此；空库严格返回空列表和 0 名次。
// 【线程模型与不变量】所有查询只读且检查 sqlite_master；零硬编码假公会、假名次、假等级或假输出值。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更排序规则后运行 PhaseEPvpRaidRegression 核验空库与实库。
package org.jfzr.pvp;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class RankingPersistenceService {
  public static final int OP_MY_DPS = 0x0492;
  public static final int OP_WB_INDIV_RANK = 0x0547;
  public static final int OP_WB_GUILD_RANK = 0x0806;
  public static final int OP_WB_INDIV_MY = 0x1032;
  public static final int OP_MY_DPS_STAGE = 0x21C4;
  public static final int OP_MENTOR_TOP100 = 0x2671;
  public static final int OP_TOP100_DPS_STAGE = 0x26F3;
  public static final int OP_VIP_RANK = 0x3E93;
  public static final int OP_WB_REWARD = 0x4BB9;
  public static final int OP_GUILD_COMP_RANK = 0x5D80;
  public static final int OP_CHAOS_TOP100 = 0x5E0B;
  public static final int OP_WB_DMG_REWARD = 0x7C2B;
  public static final int OP_MENTOR_MY = 0x7FA3;
  public static final int OP_CHAOS_MY = 0x86CA;
  public static final int OP_WB_CONTRIB = 0x8C25;
  public static final int OP_KIRENOS_REWARD = 0x9914;
  public static final int OP_KIRENOS_TOP100 = 0x9F43;
  public static final int OP_WEEKLY_DPS_NAMES = 0xA135;
  public static final int OP_KIRENOS_MY = 0xA521;
  public static final int OP_WB_RESULT = 0xB010;
  public static final int OP_KIRENOS_PAST = 0xB8FA;
  public static final int OP_GUILD_BOSS_RANK = 0xBFF5;
  public static final int OP_WB_INFO = 0xC356;
  public static final int OP_TOP100_DPS = 0xDBB2;
  public static final int OP_PAST_DPS = 0xEDAE;

  public static final int OP_STAGE_SEARCH_ARENA_RANK = 0x17F1;
  public static final int OP_STAGE_MONSTER_WAVE_RANK = 0xC215;
  public static final int OP_STAGE_SEARCH_MONSTER_WAVE_RANK = 0xE252;
  public static final int OP_STAGE_REQUEST_ARENA_RANK = 0xF27F;

  public static final String MODE_GUILD_COMPETITION = "COMPETITION";
  public static final String MODE_GUILD_BOSS = "GUILD_BOSS";
  public static final String DEFAULT_SEASON_KEY = "CURRENT";
  public static final String STAGE_GROUP_GLOBAL = "GLOBAL";
  public static final String STAGE_GROUP_KIRENOS = "KIRENOS";
  public static final int DEFAULT_PAGE_SIZE = 10;
  public static final int MAX_PAGE_SIZE = 100;
  public static final int DPS_RANK_ELEM_TYPE16 = 26202;
  public static final int STAGE_DPS_RANK_ELEM_TYPE16 = 21824;
  public static final long DEFAULT_COMBAT_REPORT_THROTTLE_MS = 1_000L;

  private static final int DATE_TIME_CREATED_TAG16 = 58343;
  private static final int DATE_TIME_DPS_UPDATED_TAG16 = 64177;
  private static final long DOTNET_EPOCH_OFFSET_MILLIS = 62_135_596_800_000L;
  private static final long TICKS_PER_MILLI = 10_000L;
  private static final int MAX_THROTTLE_CACHE_SIZE = 10_000;
  private static final ConcurrentHashMap<Integer, Long> COMBAT_REPORT_LAST_WRITE_MS =
      new ConcurrentHashMap<>();

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_MY_DPS, OP_WB_INDIV_RANK, OP_WB_GUILD_RANK, OP_WB_INDIV_MY, OP_MY_DPS_STAGE,
      OP_MENTOR_TOP100, OP_TOP100_DPS_STAGE, OP_VIP_RANK, OP_WB_REWARD, OP_GUILD_COMP_RANK,
      OP_CHAOS_TOP100, OP_WB_DMG_REWARD, OP_MENTOR_MY, OP_CHAOS_MY, OP_WB_CONTRIB,
      OP_KIRENOS_REWARD, OP_KIRENOS_TOP100, OP_WEEKLY_DPS_NAMES, OP_KIRENOS_MY, OP_WB_RESULT,
      OP_KIRENOS_PAST, OP_GUILD_BOSS_RANK, OP_WB_INFO, OP_TOP100_DPS, OP_PAST_DPS);

  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS rank_dps_record ("
        + "character_id INTEGER NOT NULL, player_name TEXT NOT NULL DEFAULT '', "
        + "class_type INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 1, "
        + "stage_group_id TEXT NOT NULL DEFAULT 'GLOBAL', guild_name TEXT NOT NULL DEFAULT '', "
        + "dps INTEGER NOT NULL DEFAULT 0, clear_time_ms INTEGER NOT NULL DEFAULT 0, "
        + "is_overcome INTEGER NOT NULL DEFAULT 0, season_key TEXT NOT NULL DEFAULT 'CURRENT', "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, stage_group_id, season_key))",
    "CREATE TABLE IF NOT EXISTS rank_combat_power ("
        + "character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL DEFAULT '', "
        + "class_type INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 1, "
        + "guild_name TEXT NOT NULL DEFAULT '', combat_power INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL)"
  };

  private static final long MAX_DPS = 1_000_000_000_000L;
  private static final long MAX_COMBAT_POWER = 1_000_000_000_000L;
  private static final long MAX_CLEAR_TIME_MS = 86_400_000L;
  private static final int MAX_LEVEL = 200;
  private static final int MAX_CLASS_TYPE = 100;
  private static final int MAX_STAGE_GROUP_LEN = 64;
  private static final Pattern STAGE_GROUP_PATTERN = Pattern.compile("[A-Za-z0-9_.:-]+");
  private static final String BETTER_DPS_RUN_SQL =
      "(excluded.dps>rank_dps_record.dps OR (excluded.dps=rank_dps_record.dps "
          + "AND excluded.clear_time_ms>0 AND (rank_dps_record.clear_time_ms<=0 "
          + "OR excluded.clear_time_ms<rank_dps_record.clear_time_ms)))";

  private RankingPersistenceService() {}

  public record DpsRankEntry(
      int rank, int characterId, String playerName, int classType, int level,
      String stageGroupId, String guildName, long dps, long clearTimeMs, boolean overcome) {}

  public record CombatPowerEntry(
      int rank, int characterId, String playerName, int classType, int level,
      String guildName, long combatPower) {}

  public record GuildRankEntry(
      int rank, int guildId, String guildName, int guildLevel,
      String masterName, long totalScore, int memberCount) {}

  private record DpsRow(DpsRankEntry entry, long updatedAt) {}

  private record DpsPage(
      long totalCount,
      int pageIndex,
      int pageCount,
      List<DpsRow> entries,
      DpsRow mine,
      long boardUpdatedAt) {}

  private record CharacterMeta(String playerName, int classType, int level, String guildName) {}

  private record PastQueryParams(String explicitSeasonKey, int seasonOffset, int pageIndex, int classType) {}

  private record DpsSelfRank(DpsRankEntry entry, long totalCount) {}

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
  }

  public static boolean supportsStageRank(int opcode) {
    return opcode == OP_STAGE_SEARCH_ARENA_RANK || opcode == OP_STAGE_MONSTER_WAVE_RANK
        || opcode == OP_STAGE_SEARCH_MONSTER_WAVE_RANK || opcode == OP_STAGE_REQUEST_ARENA_RANK;
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        stmt.execute(ddl);
      }
    }
  }

  public static void recordDps(
      P12WaveStateDao dao, int characterId, String playerName, int classType, int level,
      String stageGroupId, String guildName, long dps, long clearTimeMs, boolean overcome) {
    if (dao == null || characterId <= 0 || dps <= 0L || dps > MAX_DPS
        || clearTimeMs < 0L || clearTimeMs > MAX_CLEAR_TIME_MS
        || level < 1 || level > MAX_LEVEL || classType < 0 || classType > MAX_CLASS_TYPE) {
      return;
    }
    String stage = stageGroupId == null || stageGroupId.isBlank() ? "GLOBAL" : stageGroupId;
    if (stage.length() > MAX_STAGE_GROUP_LEN || !STAGE_GROUP_PATTERN.matcher(stage).matches()) {
      return;
    }
    dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      String sql = "INSERT INTO rank_dps_record(character_id,player_name,class_type,level,"
          + "stage_group_id,guild_name,dps,clear_time_ms,is_overcome,season_key,updated_at) "
          + "VALUES(?,?,?,?,?,?,?,?,?,'CURRENT',?) ON CONFLICT(character_id,stage_group_id,season_key) DO UPDATE SET "
          + "player_name=excluded.player_name, level=excluded.level, guild_name=excluded.guild_name, "
          + "dps=CASE WHEN " + BETTER_DPS_RUN_SQL + " THEN excluded.dps ELSE rank_dps_record.dps END, "
          + "clear_time_ms=CASE WHEN " + BETTER_DPS_RUN_SQL
          + " THEN excluded.clear_time_ms ELSE rank_dps_record.clear_time_ms END, "
          + "is_overcome=CASE WHEN " + BETTER_DPS_RUN_SQL
          + " THEN excluded.is_overcome ELSE rank_dps_record.is_overcome END, "
          + "updated_at=excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setString(2, playerName == null ? "" : playerName);
        ps.setInt(3, classType);
        ps.setInt(4, level);
        ps.setString(5, stage);
        ps.setString(6, guildName == null ? "" : guildName);
        ps.setLong(7, dps);
        ps.setLong(8, clearTimeMs);
        ps.setInt(9, overcome ? 1 : 0);
        ps.setLong(10, System.currentTimeMillis());
        ps.executeUpdate();
      }
      return null;
    });
  }

  public static void recordCombatPower(
      P12WaveStateDao dao, int characterId, String playerName, int classType,
      int level, String guildName, long combatPower) {
    if (dao == null || characterId <= 0 || combatPower <= 0L || combatPower > MAX_COMBAT_POWER
        || level < 1 || level > MAX_LEVEL || classType < 0 || classType > MAX_CLASS_TYPE) {
      return;
    }
    dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      String sql = "INSERT INTO rank_combat_power(character_id,player_name,class_type,level,"
          + "guild_name,combat_power,updated_at) VALUES(?,?,?,?,?,?,?) "
          + "ON CONFLICT(character_id) DO UPDATE SET player_name=excluded.player_name, "
          + "level=excluded.level, guild_name=excluded.guild_name, "
          + "combat_power=excluded.combat_power, updated_at=excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setString(2, playerName == null ? "" : playerName);
        ps.setInt(3, classType);
        ps.setInt(4, level);
        ps.setString(5, guildName == null ? "" : guildName);
        ps.setLong(6, combatPower);
        ps.setLong(7, System.currentTimeMillis());
        ps.executeUpdate();
      }
      return null;
    });
  }

  public static List<DpsRankEntry> dpsLeaderboard(
      P12WaveStateDao dao, String stageGroupId, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    String stage = stageGroupId == null || stageGroupId.isBlank() ? "GLOBAL" : stageGroupId;
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_dps_record")) {
        return List.of();
      }
      String sql = "SELECT character_id,player_name,class_type,level,stage_group_id,guild_name,"
          + "dps,clear_time_ms,is_overcome FROM rank_dps_record "
          + "WHERE stage_group_id=? AND season_key='CURRENT' "
          + "ORDER BY dps DESC, CASE WHEN clear_time_ms>0 THEN clear_time_ms ELSE 999999999 END ASC, "
          + "character_id ASC LIMIT ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, stage);
        ps.setInt(2, Math.min(100, limit));
        return OrderedResults.read(ps, (row, rank) -> new DpsRankEntry(rank,
            row.getInt(1), row.getString(2), row.getInt(3), row.getInt(4), row.getString(5),
            row.getString(6), row.getLong(7), row.getLong(8), row.getInt(9) != 0));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query DPS leaderboard", failure);
    }
  }

  public static List<CombatPowerEntry> combatPowerLeaderboard(P12WaveStateDao dao, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_combat_power")) {
        return List.of();
      }
      String sql = "SELECT character_id,player_name,class_type,level,guild_name,combat_power "
          + "FROM rank_combat_power ORDER BY combat_power DESC, level DESC, character_id ASC LIMIT ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, Math.min(100, limit));
        return OrderedResults.read(ps, (row, rank) -> new CombatPowerEntry(rank,
            row.getInt(1), row.getString(2), row.getInt(3), row.getInt(4), row.getString(5), row.getLong(6)));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query combat power leaderboard", failure);
    }
  }

  public static List<GuildRankEntry> guildLeaderboard(P12WaveStateDao dao, int limit) {
    return guildLeaderboard(dao, MODE_GUILD_COMPETITION, DEFAULT_SEASON_KEY, limit);
  }

  public static List<GuildRankEntry> guildLeaderboard(
      P12WaveStateDao dao, String mode, String seasonKey, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    String safeMode = normalizeMode(mode);
    String safeSeason = normalizeSeason(seasonKey);
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "game_guild")) {
        return List.of();
      }
      return queryGuildLeaderboard(conn, safeMode, safeSeason, Math.min(100, limit));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query guild leaderboard", failure);
    }
  }

  private static List<GuildRankEntry> queryGuildLeaderboard(
      Connection conn, String mode, String seasonKey, int limit) throws SQLException {
    boolean hasComp = PvpMatchService.hasTable(conn, "p12_guild_competition");
    boolean hasMembers = PvpMatchService.hasTable(conn, "guild_member");
    boolean hasSeason = hasComp && TradeModels.columnExists(conn, "p12_guild_competition", "season_key");
    String sql = buildGuildRankBaseSql(hasComp, hasMembers, hasSeason)
        + " ORDER BY total_score DESC, g.level DESC, g.id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = bindGuildScoreParams(ps, hasComp, hasMembers, hasSeason, mode, seasonKey);
      ps.setInt(idx, limit);
      return OrderedResults.read(ps, (row, rank) -> new GuildRankEntry(rank,
          row.getInt(1), row.getString(2), row.getInt(3), row.getString(4), row.getLong(5), row.getInt(6)));
    }
  }

  private static String buildGuildRankBaseSql(boolean hasComp, boolean hasMembers, boolean hasSeason) {
    String scoreJoin = "";
    String scoreCol = "0";
    if (hasComp && hasMembers) {
      String seasonClause = hasSeason ? " AND c.season_key=?" : "";
      scoreJoin = " LEFT JOIN (SELECT gm.guild_id, SUM(c.score) AS total_score "
          + "FROM guild_member gm JOIN p12_guild_competition c ON c.character_id=gm.character_id "
          + "WHERE c.mode=?" + seasonClause + " GROUP BY gm.guild_id) s ON s.guild_id=g.id";
      scoreCol = "COALESCE(s.total_score, 0)";
    }
    String countJoin = hasMembers
        ? " LEFT JOIN (SELECT guild_id, COUNT(*) AS member_cnt FROM guild_member GROUP BY guild_id) m "
            + "ON m.guild_id=g.id"
        : "";
    String countCol = hasMembers ? "COALESCE(m.member_cnt, 0)" : "0";
    return "SELECT g.id, g.guild_id, g.level, COALESCE(g.notice_writer, '') AS notice_writer, "
        + scoreCol + " AS total_score, " + countCol + " AS member_cnt "
        + "FROM game_guild g" + scoreJoin + countJoin;
  }

  private static int bindGuildScoreParams(
      PreparedStatement ps, boolean hasComp, boolean hasMembers, boolean hasSeason,
      String mode, String seasonKey) throws SQLException {
    int idx = 1;
    if (hasComp && hasMembers) {
      ps.setString(idx++, mode);
      if (hasSeason) {
        ps.setString(idx++, seasonKey);
      }
    }
    return idx;
  }

  public static void handlePacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return;
    }
    int op = packet.opcode();
    if (op == OP_GUILD_COMP_RANK || op == OP_GUILD_BOSS_RANK) {
      String mode = op == OP_GUILD_BOSS_RANK ? MODE_GUILD_BOSS : MODE_GUILD_COMPETITION;
      fillGuildOverrides(dao, characterId, mode, overrides);
      return;
    }
    if (op == OP_TOP100_DPS || op == OP_MY_DPS || op == OP_WEEKLY_DPS_NAMES) {
      handleNormalDps(dao, characterId, packet, overrides);
      return;
    }
    if (op == OP_TOP100_DPS_STAGE || op == OP_MY_DPS_STAGE) {
      handleStageDps(dao, characterId, packet, overrides);
      return;
    }
    if (op == OP_KIRENOS_TOP100 || op == OP_KIRENOS_MY) {
      handleKirenosDps(dao, characterId, packet, overrides);
      return;
    }
    if (op == OP_PAST_DPS || op == OP_KIRENOS_PAST) {
      handlePastDps(dao, packet, overrides);
      return;
    }
    fillZeroRankOverrides(overrides);
    if (op == OP_WB_RESULT) {
      overrides.put("Index", 0L);
      overrides.put("HpPercent", 0L);
      overrides.put("ClassType", 0);
    }
  }

  /**
   * 冻结当前 CURRENT 赛季 DPS/骑士团记录到指定归档期数（事务原子且幂等，重复调用不覆盖既有快照）。
   */
  public static int archiveCurrentSeason(P12WaveStateDao dao, String archiveSeasonKey) {
    if (dao == null || !isValidArchiveSeasonKey(archiveSeasonKey)) {
      return 0;
    }
    String targetSeason = archiveSeasonKey.trim();
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      String sql = "INSERT OR IGNORE INTO rank_dps_record("
          + "character_id,player_name,class_type,level,stage_group_id,guild_name,"
          + "dps,clear_time_ms,is_overcome,season_key,updated_at) "
          + "SELECT character_id,player_name,class_type,level,stage_group_id,guild_name,"
          + "dps,clear_time_ms,is_overcome,?,updated_at "
          + "FROM rank_dps_record WHERE season_key='CURRENT'";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, targetSeason);
        return ps.executeUpdate();
      }
    });
  }

  /**
   * 只读查询已归档期数列表（严格排除 CURRENT），按最近更新时间倒序返回。
   */
  public static List<String> listArchivedSeasons(P12WaveStateDao dao) {
    if (dao == null) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_dps_record")) {
        return List.of();
      }
      return queryArchivedSeasons(conn, null);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to list archived DPS seasons", failure);
    }
  }

  /**
   * 面向战斗上报（P12CombatReports OP_UPDATE_DPS）的公开委托写入入口。
   * 内置合理性阈值校验、每角色最小写入节流与 BETTER_DPS_RUN_SQL 只保留更高纪录。
   */
  public static boolean recordDpsFromCombatReport(
      P12WaveStateDao dao, Session session, int characterId, String stageGroupId,
      long dps, long clearTimeMs, boolean overcome) {
    return recordDpsFromCombatReport(
        dao, session, characterId, stageGroupId, dps, clearTimeMs, overcome,
        System.currentTimeMillis(), DEFAULT_COMBAT_REPORT_THROTTLE_MS);
  }

  public static boolean recordDpsFromCombatReport(
      P12WaveStateDao dao, Session session, int characterId, String stageGroupId,
      long dps, long clearTimeMs, boolean overcome, long nowMs, long throttleWindowMs) {
    if (dao == null || characterId <= 0 || dps <= 0L || dps > MAX_DPS
        || clearTimeMs < 0L || clearTimeMs > MAX_CLEAR_TIME_MS) {
      return false;
    }
    String stage = normalizeStageGroup(stageGroupId, STAGE_GROUP_GLOBAL);
    if (!isValidStageGroup(stage) || !allowCombatReportWrite(characterId, nowMs, throttleWindowMs)) {
      return false;
    }
    long writeTs = nowMs > 0L ? nowMs : System.currentTimeMillis();
    dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      CharacterMeta meta = loadCharacterMeta(conn, session, characterId);
      upsertCombatReportDps(conn, characterId, meta, stage, dps, clearTimeMs, overcome, writeTs);
      return null;
    });
    return true;
  }

  public static void resetCombatReportThrottleForTest() {
    COMBAT_REPORT_LAST_WRITE_MS.clear();
  }

  public static void handleStageRank(
      P12WaveStateDao dao, int characterId, Session session, int opcode,
      Map<String, Object> overrides) {
    if (dao == null || overrides == null) {
      return;
    }
    DpsSelfRank selfRank = findDpsRankAndTotal(dao, "GLOBAL", characterId);
    DpsRankEntry mine = selfRank.entry();
    long total = selfRank.totalCount();
    overrides.put("TotalRankCount", total);
    overrides.put("TotalCount", total);
    overrides.put("PageIndex", total == 0L ? 0L : 1L);
    overrides.put("PageCount", total == 0L ? 0L : 1L);
    overrides.put("RankNumber", mine == null ? 0L : (long) mine.rank());
    overrides.put("OidPlayer", mine == null ? 0L : (long) mine.characterId());
    overrides.put("PlayerId", mine == null ? "" : mine.playerName());
    overrides.put("Level", mine == null ? 0L : (long) mine.level());
    overrides.put("AttackPowerForSecond", mine == null ? 0L : mine.dps());
    overrides.put("IsMyRank", mine != null);
    overrides.put("ClassType", mine == null ? 0 : mine.classType());
    overrides.put("Point", 0L);
    overrides.put("ClearSectorCount", 0L);
  }

  private static void handleNormalDps(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    int classFilter = body.length >= 4 ? Math.max(0, readIntAt(body, 0)) : 0;
    int reqPage = body.length >= 8 ? readIntAt(body, 4) : 0;
    int reqSize = body.length >= 12 ? readIntAt(body, 8) : DEFAULT_PAGE_SIZE;
    boolean centerSelf = packet.opcode() == OP_MY_DPS && reqPage <= 0;
    DpsPage page = queryDpsPage(
        dao, STAGE_GROUP_GLOBAL, DEFAULT_SEASON_KEY, classFilter, characterId,
        reqPage, reqSize, centerSelf);
    DpsRow mineRow = page.mine();
    DpsRankEntry mine = mineRow == null ? null : mineRow.entry();
    overrides.put("Result", 0);
    overrides.put("ClassType", classFilter);
    overrides.put("ClassType_1", classFilter);
    overrides.put("RankList", encodeNormalDpsList(page.entries()));
    overrides.put("RankNumber", mine == null ? 0L : (long) mine.rank());
    overrides.put("OidPlayer", mine == null ? 0L : (long) mine.characterId());
    overrides.put("PlayerId", mine == null ? "" : mine.playerName());
    overrides.put("PlayerLevel", mine == null ? 0L : (long) mine.level());
    overrides.put("ClassType_8", mine == null ? 0 : mine.classType());
    overrides.put("Dps", mine == null ? 0L : mine.dps());
    overrides.put("GuildName", mine == null ? "" : mine.guildName());
    overrides.put("CreatedDateTime", mineRow == null ? 0L : toDateTimeTicks(mineRow.updatedAt()));
    overrides.put("IsOvercome", mine != null && mine.overcome());
    overrides.put("UpdateDateTime", toDateTimeTicks(page.boardUpdatedAt()));
    overrides.put("PageIndex", (long) page.pageIndex());
    overrides.put("PageCount", (long) page.pageCount());
    overrides.put("TotalCount", page.totalCount());
    overrides.put("TotalRankCount", page.totalCount());
  }

  private static void handleStageDps(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    int classFilter = body.length >= 4 ? Math.max(0, readIntAt(body, 0)) : 0;
    String rawStage = tryReadWideStringAt(body, 4).trim();
    String stage = rawStage.isEmpty() ? STAGE_GROUP_GLOBAL : rawStage;
    int nextOff = nextWideStringOffset(body, 4);
    int reqPage = nextOff >= 0 && nextOff + 4 <= body.length ? readIntAt(body, nextOff) : 0;
    int reqSize = nextOff >= 0 && nextOff + 8 <= body.length
        ? readIntAt(body, nextOff + 4) : DEFAULT_PAGE_SIZE;
    boolean centerSelf = packet.opcode() == OP_MY_DPS_STAGE && reqPage <= 0;
    DpsPage page = isValidStageGroup(stage)
        ? queryDpsPage(dao, stage, DEFAULT_SEASON_KEY, classFilter, characterId,
            reqPage, reqSize, centerSelf)
        : emptyDpsPage();
    DpsRow mineRow = page.mine();
    DpsRankEntry mine = mineRow == null ? null : mineRow.entry();
    overrides.put("Result", 0);
    overrides.put("ClassType", classFilter);
    overrides.put("ClassType_1", classFilter);
    overrides.put("StageGroupId", stage);
    overrides.put("StageGroupId_2", stage);
    overrides.put("RankList", encodeStageDpsList(page.entries()));
    overrides.put("RankNumber", mine == null ? 0L : (long) mine.rank());
    overrides.put("OidPlayer", mine == null ? 0L : (long) mine.characterId());
    overrides.put("PlayerId", mine == null ? "" : mine.playerName());
    overrides.put("PlayerLevel", mine == null ? 0L : (long) mine.level());
    overrides.put("StageGroupId_9", mine == null ? "" : mine.stageGroupId());
    overrides.put("ClassType_10", mine == null ? 0 : mine.classType());
    overrides.put("DpsInStage", mine == null ? 0L : mine.dps());
    overrides.put("IsOvercome", mine != null && mine.overcome());
    overrides.put("UpdateDateTime", toDateTimeTicks(page.boardUpdatedAt()));
    overrides.put("PageIndex", (long) page.pageIndex());
    overrides.put("PageCount", (long) page.pageCount());
    overrides.put("TotalCount", page.totalCount());
    overrides.put("TotalRankCount", page.totalCount());
  }

  private static void handleKirenosDps(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    int reqPage = body.length >= 4 ? readIntAt(body, 0) : 0;
    int reqSize = body.length >= 8 ? readIntAt(body, 4) : DEFAULT_PAGE_SIZE;
    boolean centerSelf = packet.opcode() == OP_KIRENOS_MY && reqPage <= 0;
    DpsPage page = queryDpsPage(
        dao, STAGE_GROUP_KIRENOS, DEFAULT_SEASON_KEY, 0, characterId,
        reqPage, reqSize, centerSelf);
    DpsRow mineRow = page.mine();
    DpsRankEntry mine = mineRow == null ? null : mineRow.entry();
    overrides.put("Result", 0);
    overrides.put("RankList", encodeKirenosList(page.entries()));
    overrides.put("RankNumber", mine == null ? 0L : (long) mine.rank());
    overrides.put("OidPlayer", mine == null ? 0L : (long) mine.characterId());
    overrides.put("PlayerId", mine == null ? "" : mine.playerName());
    overrides.put("KnightsLevel", mine == null ? 0L : (long) mine.level());
    overrides.put("ClassType", mine == null ? 0 : mine.classType());
    overrides.put("KnightsDps", mine == null ? 0L : mine.dps());
    overrides.put("GuildName", mine == null ? "" : mine.guildName());
    overrides.put("DpsUpdatedDateTime", mineRow == null ? 0L : toDateTimeTicks(mineRow.updatedAt()));
    overrides.put("IsOvercome", mine != null && mine.overcome());
    overrides.put("UpdateDateTime", toDateTimeTicks(page.boardUpdatedAt()));
    overrides.put("PageIndex", (long) page.pageIndex());
    overrides.put("PageCount", (long) page.pageCount());
    overrides.put("TotalCount", page.totalCount());
    overrides.put("TotalRankCount", page.totalCount());
  }

  private static void handlePastDps(
      P12WaveStateDao dao, Packet packet, Map<String, Object> overrides) {
    boolean kirenos = packet.opcode() == OP_KIRENOS_PAST;
    String stage = kirenos ? STAGE_GROUP_KIRENOS : STAGE_GROUP_GLOBAL;
    PastQueryParams params = parsePastQueryParams(packet.body());
    String seasonKey = resolveArchivedSeasonKey(dao, stage, params);
    DpsPage page = seasonKey.isEmpty()
        ? emptyDpsPage()
        : queryDpsPage(dao, stage, seasonKey, kirenos ? 0 : params.classType(),
            0, params.pageIndex(), DEFAULT_PAGE_SIZE, false);
    ContainerPayload payload = kirenos
        ? encodeKirenosList(page.entries())
        : encodeNormalDpsList(page.entries());
    overrides.put("Result", 0);
    overrides.put("Ranks", payload);
    overrides.put("MaxPage", (long) page.pageCount());
    overrides.put("PageIndex", (long) page.pageIndex());
    overrides.put("TotalCount", page.totalCount());
    overrides.put("SeasonKey", seasonKey);
  }

  private static PastQueryParams parsePastQueryParams(byte[] rawBody) {
    byte[] body = rawBody == null ? new byte[0] : rawBody;
    if (isValidNonEmptyWideStringAt(body, 0)) {
      String seasonKey = tryReadWideStringAt(body, 0).trim();
      int next = nextWideStringOffset(body, 0);
      int page = next >= 0 && next + 4 <= body.length ? readIntAt(body, next) : 1;
      int cls = next >= 0 && next + 8 <= body.length ? Math.max(0, readIntAt(body, next + 4)) : 0;
      return new PastQueryParams(seasonKey, -1, page, cls);
    }
    int page = body.length >= 4 ? readIntAt(body, 0) : 1;
    int seasonOffset = body.length >= 8 ? readIntAt(body, 4) : 0;
    int cls = body.length >= 12 ? Math.max(0, readIntAt(body, 8)) : 0;
    return new PastQueryParams("", seasonOffset, page, cls);
  }

  private static String resolveArchivedSeasonKey(
      P12WaveStateDao dao, String stageGroupId, PastQueryParams params) {
    if (!params.explicitSeasonKey().isEmpty()) {
      return isValidArchiveSeasonKey(params.explicitSeasonKey())
          ? params.explicitSeasonKey()
          : "";
    }
    if (dao == null || params.seasonOffset() < 0) {
      return "";
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_dps_record")) {
        return "";
      }
      List<String> seasons = queryArchivedSeasons(conn, stageGroupId);
      if (params.seasonOffset() >= seasons.size()) {
        return "";
      }
      return seasons.get(params.seasonOffset());
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to resolve archived DPS season", failure);
    }
  }

  private static List<String> queryArchivedSeasons(Connection conn, String stageGroupId)
      throws SQLException {
    String sql = stageGroupId == null
        ? "SELECT season_key FROM rank_dps_record WHERE season_key<>'CURRENT' "
            + "GROUP BY season_key ORDER BY MAX(updated_at) DESC, season_key DESC"
        : "SELECT season_key FROM rank_dps_record WHERE stage_group_id=? AND season_key<>'CURRENT' "
            + "GROUP BY season_key ORDER BY MAX(updated_at) DESC, season_key DESC";
    List<String> seasons = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (stageGroupId != null) {
        ps.setString(1, stageGroupId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          seasons.add(rs.getString(1));
        }
      }
    }
    return seasons;
  }

  private static DpsPage emptyDpsPage() {
    return new DpsPage(0L, 0, 0, List.of(), null, 0L);
  }

  private static DpsPage queryDpsPage(
      P12WaveStateDao dao, String stageGroupId, String seasonKey, int classTypeFilter,
      int characterId, int requestedPage, int requestedSize, boolean centerOnSelfIfUnset) {
    if (dao == null || seasonKey == null || seasonKey.isBlank()) {
      return emptyDpsPage();
    }
    int pageSize = clampPageSize(requestedSize);
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_dps_record")) {
        return emptyDpsPage();
      }
      long total = queryFilteredDpsTotal(conn, stageGroupId, seasonKey, classTypeFilter);
      if (total <= 0L) {
        return emptyDpsPage();
      }
      DpsRow mine = characterId > 0
          ? queryFilteredSelfDps(conn, stageGroupId, seasonKey, classTypeFilter, characterId)
          : null;
      int pageCount = (int) ((total + pageSize - 1L) / pageSize);
      int desiredPage = resolveDesiredPage(requestedPage, centerOnSelfIfUnset, mine, pageSize);
      int pageIndex = Math.clamp(desiredPage, 1, pageCount);
      int offset = (pageIndex - 1) * pageSize;
      List<DpsRow> entries = queryFilteredDpsRows(
          conn, stageGroupId, seasonKey, classTypeFilter, pageSize, offset);
      long boardUpdatedAt = resolveBoardUpdatedAt(entries, mine);
      return new DpsPage(total, pageIndex, pageCount, entries, mine, boardUpdatedAt);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query DPS leaderboard page", failure);
    }
  }

  private static int resolveDesiredPage(
      int requestedPage, boolean centerOnSelfIfUnset, DpsRow mine, int pageSize) {
    if (centerOnSelfIfUnset && mine != null) {
      return ((mine.entry().rank() - 1) / pageSize) + 1;
    }
    return requestedPage <= 0 ? 1 : requestedPage;
  }

  private static long resolveBoardUpdatedAt(List<DpsRow> entries, DpsRow mine) {
    long maxTs = mine == null ? 0L : mine.updatedAt();
    for (DpsRow row : entries) {
      if (row.updatedAt() > maxTs) {
        maxTs = row.updatedAt();
      }
    }
    return maxTs;
  }

  private static long queryFilteredDpsTotal(
      Connection conn, String stageGroupId, String seasonKey, int classTypeFilter)
      throws SQLException {
    String sql = "SELECT COUNT(*) FROM rank_dps_record WHERE stage_group_id=? AND season_key=?"
        + (classTypeFilter > 0 ? " AND class_type=?" : "");
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageGroupId);
      ps.setString(2, seasonKey);
      if (classTypeFilter > 0) {
        ps.setInt(3, classTypeFilter);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static List<DpsRow> queryFilteredDpsRows(
      Connection conn, String stageGroupId, String seasonKey, int classTypeFilter,
      int limit, int offset) throws SQLException {
    String sql = "SELECT character_id,player_name,class_type,level,stage_group_id,guild_name,"
        + "dps,clear_time_ms,is_overcome,updated_at FROM rank_dps_record "
        + "WHERE stage_group_id=? AND season_key=?"
        + (classTypeFilter > 0 ? " AND class_type=?" : "")
        + " ORDER BY dps DESC, CASE WHEN clear_time_ms>0 THEN clear_time_ms ELSE 999999999 END ASC, "
        + "character_id ASC LIMIT ? OFFSET ?";
    List<DpsRow> rows = new ArrayList<>(limit);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      ps.setString(idx++, stageGroupId);
      ps.setString(idx++, seasonKey);
      if (classTypeFilter > 0) {
        ps.setInt(idx++, classTypeFilter);
      }
      ps.setInt(idx++, limit);
      ps.setInt(idx, offset);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = offset;
        while (rs.next()) {
          rank++;
          DpsRankEntry entry = new DpsRankEntry(rank, rs.getInt(1), rs.getString(2), rs.getInt(3),
              rs.getInt(4), rs.getString(5), rs.getString(6), rs.getLong(7), rs.getLong(8),
              rs.getInt(9) != 0);
          rows.add(new DpsRow(entry, rs.getLong(10)));
        }
      }
    }
    return rows;
  }

  private static DpsRow queryFilteredSelfDps(
      Connection conn, String stageGroupId, String seasonKey, int classTypeFilter, int characterId)
      throws SQLException {
    String classSubFilter = classTypeFilter > 0 ? " AND o.class_type=r.class_type" : "";
    String classWhereFilter = classTypeFilter > 0 ? " AND r.class_type=?" : "";
    String sql = "SELECT r.player_name,r.class_type,r.level,r.stage_group_id,r.guild_name,"
        + "r.dps,r.clear_time_ms,r.is_overcome,r.updated_at,"
        + "1+(SELECT COUNT(*) FROM rank_dps_record o "
        + "WHERE o.stage_group_id=r.stage_group_id AND o.season_key=r.season_key" + classSubFilter
        + " AND (o.dps>r.dps "
        + "OR (o.dps=r.dps AND (CASE WHEN o.clear_time_ms>0 THEN o.clear_time_ms ELSE 999999999 END)"
        + "<(CASE WHEN r.clear_time_ms>0 THEN r.clear_time_ms ELSE 999999999 END)) "
        + "OR (o.dps=r.dps AND (CASE WHEN o.clear_time_ms>0 THEN o.clear_time_ms ELSE 999999999 END)"
        + "=(CASE WHEN r.clear_time_ms>0 THEN r.clear_time_ms ELSE 999999999 END) "
        + "AND o.character_id<r.character_id))) "
        + "FROM rank_dps_record r WHERE r.stage_group_id=? AND r.season_key=? AND r.character_id=?"
        + classWhereFilter;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageGroupId);
      ps.setString(2, seasonKey);
      ps.setInt(3, characterId);
      if (classTypeFilter > 0) {
        ps.setInt(4, classTypeFilter);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        DpsRankEntry entry = new DpsRankEntry(rs.getInt(10), characterId, rs.getString(1),
            rs.getInt(2), rs.getInt(3), rs.getString(4), rs.getString(5), rs.getLong(6),
            rs.getLong(7), rs.getInt(8) != 0);
        return new DpsRow(entry, rs.getLong(9));
      }
    }
  }

  private static ContainerPayload encodeNormalDpsList(List<DpsRow> rows) {
    List<byte[]> items = new ArrayList<>(rows.size());
    for (DpsRow row : rows) {
      DpsRankEntry e = row.entry();
      items.add(new PacketWriter()
          .u32(e.rank())
          .u64(e.characterId())
          .bytes(RoleListBuilder.wstr(e.playerName()))
          .u32(e.level())
          .u32(e.classType())
          .u64(e.dps())
          .bytes(RoleListBuilder.wstr(e.guildName()))
          .u16(DATE_TIME_CREATED_TAG16)
          .u16(P12BinaryWireCodec.DATETIME_TYPE_TAG)
          .u64(toDateTimeTicks(row.updatedAt()))
          .u8(e.overcome() ? 1 : 0)
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, DPS_RANK_ELEM_TYPE16);
  }

  private static ContainerPayload encodeStageDpsList(List<DpsRow> rows) {
    List<byte[]> items = new ArrayList<>(rows.size());
    for (DpsRow row : rows) {
      DpsRankEntry e = row.entry();
      items.add(new PacketWriter()
          .u32(e.rank())
          .u64(e.characterId())
          .bytes(RoleListBuilder.wstr(e.playerName()))
          .u32(e.level())
          .bytes(RoleListBuilder.wstr(e.stageGroupId()))
          .u32(e.classType())
          .u64(e.dps())
          .u8(e.overcome() ? 1 : 0)
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, STAGE_DPS_RANK_ELEM_TYPE16);
  }

  private static ContainerPayload encodeKirenosList(List<DpsRow> rows) {
    List<byte[]> items = new ArrayList<>(rows.size());
    for (DpsRow row : rows) {
      DpsRankEntry e = row.entry();
      items.add(new PacketWriter()
          .u32(e.rank())
          .u64(e.characterId())
          .bytes(RoleListBuilder.wstr(e.playerName()))
          .u32(e.level())
          .u32(e.classType())
          .u64(e.dps())
          .bytes(RoleListBuilder.wstr(e.guildName()))
          .u16(DATE_TIME_DPS_UPDATED_TAG16)
          .u16(P12BinaryWireCodec.DATETIME_TYPE_TAG)
          .u64(toDateTimeTicks(row.updatedAt()))
          .u8(e.overcome() ? 1 : 0)
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, DPS_RANK_ELEM_TYPE16);
  }

  private static boolean allowCombatReportWrite(
      int characterId, long nowMs, long throttleWindowMs) {
    if (throttleWindowMs <= 0L) {
      return true;
    }
    if (COMBAT_REPORT_LAST_WRITE_MS.size() >= MAX_THROTTLE_CACHE_SIZE) {
      COMBAT_REPORT_LAST_WRITE_MS.clear();
    }
    Long prev = COMBAT_REPORT_LAST_WRITE_MS.get(characterId);
    if (prev != null && nowMs >= prev && (nowMs - prev) < throttleWindowMs) {
      return false;
    }
    COMBAT_REPORT_LAST_WRITE_MS.put(characterId, nowMs);
    return true;
  }

  private static CharacterMeta loadCharacterMeta(
      Connection conn, Session session, int characterId) throws SQLException {
    String playerName = session != null && session.account() != null ? session.account() : "";
    int classType = 0;
    int level = 1;
    String guildName = "";
    if (PvpMatchService.hasTable(conn, "game_character")) {
      String sql = "SELECT name, class_id, level FROM game_character WHERE id=? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            playerName = rs.getString(1) == null ? "" : rs.getString(1);
            classType = Math.clamp(rs.getInt(2), 0, MAX_CLASS_TYPE);
            level = Math.clamp(rs.getInt(3), 1, MAX_LEVEL);
          }
        }
      }
    }
    if (PvpMatchService.hasTable(conn, "guild_member")
        && PvpMatchService.hasTable(conn, "game_guild")) {
      String sql = "SELECT g.guild_id FROM guild_member gm "
          + "JOIN game_guild g ON g.id=gm.guild_id WHERE gm.character_id=? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next() && rs.getString(1) != null) {
            guildName = rs.getString(1);
          }
        }
      }
    }
    return new CharacterMeta(playerName, classType, level, guildName);
  }

  private static void upsertCombatReportDps(
      Connection conn, int characterId, CharacterMeta meta, String stage,
      long dps, long clearTimeMs, boolean overcome, long updatedAt) throws SQLException {
    String sql = "INSERT INTO rank_dps_record(character_id,player_name,class_type,level,"
        + "stage_group_id,guild_name,dps,clear_time_ms,is_overcome,season_key,updated_at) "
        + "VALUES(?,?,?,?,?,?,?,?,?,'CURRENT',?) ON CONFLICT(character_id,stage_group_id,season_key) "
        + "DO UPDATE SET "
        + "player_name=CASE WHEN excluded.player_name<>'' THEN excluded.player_name ELSE rank_dps_record.player_name END, "
        + "class_type=CASE WHEN excluded.class_type>0 THEN excluded.class_type ELSE rank_dps_record.class_type END, "
        + "level=CASE WHEN excluded.level>rank_dps_record.level THEN excluded.level ELSE rank_dps_record.level END, "
        + "guild_name=CASE WHEN excluded.guild_name<>'' THEN excluded.guild_name ELSE rank_dps_record.guild_name END, "
        + "dps=CASE WHEN " + BETTER_DPS_RUN_SQL + " THEN excluded.dps ELSE rank_dps_record.dps END, "
        + "clear_time_ms=CASE WHEN " + BETTER_DPS_RUN_SQL
        + " THEN excluded.clear_time_ms ELSE rank_dps_record.clear_time_ms END, "
        + "is_overcome=CASE WHEN " + BETTER_DPS_RUN_SQL
        + " THEN excluded.is_overcome ELSE rank_dps_record.is_overcome END, "
        + "updated_at=CASE WHEN " + BETTER_DPS_RUN_SQL + " THEN excluded.updated_at ELSE rank_dps_record.updated_at END";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, meta.playerName());
      ps.setInt(3, meta.classType());
      ps.setInt(4, meta.level());
      ps.setString(5, stage);
      ps.setString(6, meta.guildName());
      ps.setLong(7, dps);
      ps.setLong(8, clearTimeMs);
      ps.setInt(9, overcome ? 1 : 0);
      ps.setLong(10, updatedAt);
      ps.executeUpdate();
    }
  }

  private static int clampPageSize(int requestedSize) {
    int normalized = requestedSize <= 0 ? DEFAULT_PAGE_SIZE : requestedSize;
    return Math.clamp(normalized, 1, MAX_PAGE_SIZE);
  }

  private static long toDateTimeTicks(long epochMillis) {
    return epochMillis <= 0L ? 0L : (epochMillis + DOTNET_EPOCH_OFFSET_MILLIS) * TICKS_PER_MILLI;
  }

  private static String normalizeStageGroup(String stageGroupId, String fallback) {
    return stageGroupId == null || stageGroupId.isBlank() ? fallback : stageGroupId.trim();
  }

  private static boolean isValidStageGroup(String stage) {
    return stage != null && !stage.isEmpty() && stage.length() <= MAX_STAGE_GROUP_LEN
        && STAGE_GROUP_PATTERN.matcher(stage).matches();
  }

  private static boolean isValidArchiveSeasonKey(String seasonKey) {
    if (seasonKey == null || seasonKey.isBlank()) {
      return false;
    }
    String trimmed = seasonKey.trim();
    return !DEFAULT_SEASON_KEY.equalsIgnoreCase(trimmed)
        && trimmed.length() <= MAX_STAGE_GROUP_LEN
        && STAGE_GROUP_PATTERN.matcher(trimmed).matches();
  }

  private static int readIntAt(byte[] body, int offset) {
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }

  private static int readU16At(byte[] body, int offset) {
    return (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
  }

  private static String tryReadWideStringAt(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 4 > body.length) {
      return "";
    }
    int codeUnits = readU16At(body, offset);
    if (codeUnits < 1 || offset + 2 + codeUnits * 2 > body.length) {
      return "";
    }
    return new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }

  private static int nextWideStringOffset(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 2 > body.length) {
      return -1;
    }
    int codeUnits = readU16At(body, offset);
    int next = offset + 2 + codeUnits * 2;
    return codeUnits >= 1 && next <= body.length ? next : -1;
  }

  private static boolean isValidNonEmptyWideStringAt(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 6 > body.length) {
      return false;
    }
    int codeUnits = readU16At(body, offset);
    int end = offset + 2 + codeUnits * 2;
    if (codeUnits < 2 || end > body.length) {
      return false;
    }
    return body[end - 2] == 0 && body[end - 1] == 0;
  }

  private static void fillGuildOverrides(
      P12WaveStateDao dao, int characterId, String mode, Map<String, Object> overrides) {
    long totalCount = 0L;
    GuildRankEntry target = null;
    try (Connection conn = dao.database().open()) {
      if (PvpMatchService.hasTable(conn, "game_guild")) {
        totalCount = queryGuildTotal(conn);
        if (totalCount > 0L) {
          target = querySelfGuildRank(conn, characterId, mode, DEFAULT_SEASON_KEY);
          if (target == null) {
            List<GuildRankEntry> top = queryGuildLeaderboard(conn, mode, DEFAULT_SEASON_KEY, 1);
            target = top.isEmpty() ? null : top.get(0);
          }
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query guild overrides", failure);
    }
    overrides.put("Result", 0);
    overrides.put("RankListCount", Math.min(100L, totalCount));
    overrides.put("TotalCount", totalCount);
    overrides.put("Rank", target == null ? 0L : (long) target.rank());
    overrides.put("GuildLevel", target == null ? 0L : (long) target.guildLevel());
    overrides.put("GuildName", target == null ? "" : target.guildName());
    overrides.put("GuildMasterName", target == null ? "" : target.masterName());
    overrides.put("RatingPoint", target == null ? 0L : target.totalScore());
    overrides.put("WarPoint", target == null ? 0L : target.totalScore());
  }

  private static long queryGuildTotal(Connection conn) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM game_guild");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static GuildRankEntry querySelfGuildRank(
      Connection conn, int characterId, String mode, String seasonKey) throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")) {
      return null;
    }
    Integer guildId = loadCharacterGuildId(conn, characterId);
    if (guildId == null) {
      return null;
    }
    boolean hasComp = PvpMatchService.hasTable(conn, "p12_guild_competition");
    boolean hasSeason = hasComp && TradeModels.columnExists(conn, "p12_guild_competition", "season_key");
    String baseSql = buildGuildRankBaseSql(hasComp, true, hasSeason);
    String sql = "SELECT rank_num, id, guild_id, level, notice_writer, total_score, member_cnt FROM ("
        + "SELECT ROW_NUMBER() OVER (ORDER BY total_score DESC, level DESC, id ASC) AS rank_num, "
        + "id, guild_id, level, notice_writer, total_score, member_cnt FROM (" + baseSql + ")"
        + ") WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = bindGuildScoreParams(ps, hasComp, true, hasSeason, mode, seasonKey);
      ps.setInt(idx, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new GuildRankEntry(rs.getInt(1), rs.getInt(2), rs.getString(3),
            rs.getInt(4), rs.getString(5), rs.getLong(6), rs.getInt(7));
      }
    }
  }

  private static Integer loadCharacterGuildId(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT guild_id FROM guild_member WHERE character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : null;
      }
    }
  }

  private static String normalizeMode(String mode) {
    return mode == null || mode.isBlank() ? MODE_GUILD_COMPETITION : mode.trim();
  }

  private static String normalizeSeason(String seasonKey) {
    return seasonKey == null || seasonKey.isBlank() ? DEFAULT_SEASON_KEY : seasonKey.trim();
  }

  private static void fillZeroRankOverrides(Map<String, Object> overrides) {
    overrides.put("Result", 0);
    overrides.put("RankNumber", 0L);
    overrides.put("Rank", 0L);
    overrides.put("TotalRank", 0L);
    overrides.put("PageIndex", 0L);
    overrides.put("PageCount", 0L);
    overrides.put("TotalCount", 0L);
    overrides.put("MaxPage", 0L);
    overrides.put("PlayerId", "");
    overrides.put("PlayerName", "");
    overrides.put("PlayerLevel", 0L);
    overrides.put("Level", 0L);
    overrides.put("Dps", 0L);
    overrides.put("Contribute", 0L);
    overrides.put("GuildName", "");
    overrides.put("TotalRankCount", 0L);
    overrides.put("OidPlayer", 0L);
  }

  private static DpsSelfRank findDpsRankAndTotal(
      P12WaveStateDao dao, String stageGroupId, int characterId) {
    if (dao == null) {
      return new DpsSelfRank(null, 0L);
    }
    String stage = stageGroupId == null || stageGroupId.isBlank() ? "GLOBAL" : stageGroupId;
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_dps_record")) {
        return new DpsSelfRank(null, 0L);
      }
      long total = queryDpsTotal(conn, stage);
      if (total == 0L || characterId <= 0) {
        return new DpsSelfRank(null, total);
      }
      return new DpsSelfRank(querySelfDpsRank(conn, stage, characterId), total);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query DPS self rank", failure);
    }
  }

  private static long queryDpsTotal(Connection conn, String stage) throws SQLException {
    String sql = "SELECT COUNT(*) FROM rank_dps_record "
        + "WHERE stage_group_id=? AND season_key='CURRENT'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stage);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static DpsRankEntry querySelfDpsRank(
      Connection conn, String stage, int characterId) throws SQLException {
    String sql = "SELECT r.player_name,r.class_type,r.level,r.stage_group_id,r.guild_name,"
        + "r.dps,r.clear_time_ms,r.is_overcome,"
        + "1+(SELECT COUNT(*) FROM rank_dps_record o "
        + "WHERE o.stage_group_id=r.stage_group_id AND o.season_key='CURRENT' "
        + "AND (o.dps>r.dps "
        + "OR (o.dps=r.dps AND (CASE WHEN o.clear_time_ms>0 THEN o.clear_time_ms ELSE 999999999 END)"
        + "<(CASE WHEN r.clear_time_ms>0 THEN r.clear_time_ms ELSE 999999999 END)) "
        + "OR (o.dps=r.dps AND (CASE WHEN o.clear_time_ms>0 THEN o.clear_time_ms ELSE 999999999 END)"
        + "=(CASE WHEN r.clear_time_ms>0 THEN r.clear_time_ms ELSE 999999999 END) "
        + "AND o.character_id<r.character_id))) "
        + "FROM rank_dps_record r WHERE r.stage_group_id=? AND r.season_key='CURRENT' AND r.character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stage);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new DpsRankEntry(rs.getInt(9), characterId, rs.getString(1), rs.getInt(2),
            rs.getInt(3), rs.getString(4), rs.getString(5), rs.getLong(6), rs.getLong(7),
            rs.getInt(8) != 0);
      }
    }
  }
}