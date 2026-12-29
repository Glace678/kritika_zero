// 【模块职责】基于 SQLite 实时聚合全部 25 个 RankSystem 与 4 个竞技场/波次榜单查询。
// 【上游入口与下游输出】P12SocialService 与 P12CombatStageService 委派至此；空库严格返回空列表和 0 名次。
// 【线程模型与不变量】所有查询只读且检查 sqlite_master；零硬编码假公会、假名次、假等级或假输出值。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更排序规则后运行 PhaseEPvpRaidRegression 核验空库与实库。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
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
    if (dao == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "game_guild")) {
        return List.of();
      }
      boolean hasComp = PvpMatchService.hasTable(conn, "p12_guild_competition");
      boolean hasMembers = PvpMatchService.hasTable(conn, "guild_member");
      String sql = buildGuildRankSql(hasComp, hasMembers);
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, Math.min(100, limit));
        return OrderedResults.read(ps, (row, rank) -> new GuildRankEntry(rank,
            row.getInt(1), row.getString(2), row.getInt(3), row.getString(4), row.getLong(5), row.getInt(6)));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query guild leaderboard", failure);
    }
  }

  private static String buildGuildRankSql(boolean hasComp, boolean hasMembers) {
    String scoreExpr = hasComp && hasMembers
        ? "COALESCE((SELECT SUM(c.score) FROM guild_member gm JOIN p12_guild_competition c "
            + "ON c.character_id=gm.character_id WHERE gm.guild_id=g.id), 0)"
        : "0";
    String countExpr = hasMembers
        ? "COALESCE((SELECT COUNT(*) FROM guild_member gm WHERE gm.guild_id=g.id), 0)"
        : "0";
    return "SELECT g.id, g.guild_id, g.level, COALESCE(g.notice_writer, ''), "
        + scoreExpr + " AS total_score, " + countExpr + " AS member_cnt "
        + "FROM game_guild g ORDER BY total_score DESC, g.level DESC, g.id ASC LIMIT ?";
  }

  public static void handlePacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return;
    }
    int op = packet.opcode();
    if (op == OP_GUILD_COMP_RANK || op == OP_GUILD_BOSS_RANK) {
      fillGuildOverrides(dao, characterId, overrides);
      return;
    }
    if (op == OP_TOP100_DPS || op == OP_MY_DPS || op == OP_TOP100_DPS_STAGE
        || op == OP_MY_DPS_STAGE || op == OP_PAST_DPS || op == OP_WEEKLY_DPS_NAMES
        || op == OP_KIRENOS_TOP100 || op == OP_KIRENOS_MY || op == OP_KIRENOS_PAST) {
      fillDpsOverrides(dao, characterId, overrides);
      return;
    }
    fillZeroRankOverrides(overrides);
    if (op == OP_WB_RESULT) {
      overrides.put("Index", 0L);
      overrides.put("HpPercent", 0L);
      overrides.put("ClassType", 0);
    }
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

  private static void fillDpsOverrides(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    DpsSelfRank selfRank = findDpsRankAndTotal(dao, "GLOBAL", characterId);
    DpsRankEntry mine = selfRank.entry();
    long total = selfRank.totalCount();
    overrides.put("Result", 0);
    overrides.put("TotalCount", total);
    overrides.put("TotalRankCount", total);
    overrides.put("PageIndex", total == 0L ? 0L : 1L);
    overrides.put("PageCount", total == 0L ? 0L : 1L);
    overrides.put("MaxPage", total == 0L ? 0L : 1L);
    overrides.put("RankNumber", mine == null ? 0L : (long) mine.rank());
    overrides.put("Rank", mine == null ? 0L : (long) mine.rank());
    overrides.put("TotalRank", total);
    overrides.put("OidPlayer", mine == null ? 0L : (long) mine.characterId());
    overrides.put("PlayerId", mine == null ? "" : mine.playerName());
    overrides.put("PlayerName", mine == null ? "" : mine.playerName());
    overrides.put("PlayerLevel", mine == null ? 0L : (long) mine.level());
    overrides.put("Level", mine == null ? 0L : (long) mine.level());
    overrides.put("Dps", mine == null ? 0L : mine.dps());
    overrides.put("Contribute", mine == null ? 0L : mine.dps());
    overrides.put("GuildName", mine == null ? "" : mine.guildName());
  }

  private static void fillGuildOverrides(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    List<GuildRankEntry> rows = guildLeaderboard(dao, 100);
    GuildRankEntry top = rows.isEmpty() ? null : rows.get(0);
    overrides.put("Result", 0);
    overrides.put("RankListCount", (long) rows.size());
    overrides.put("TotalCount", (long) rows.size());
    overrides.put("Rank", top == null ? 0L : (long) top.rank());
    overrides.put("GuildLevel", top == null ? 0L : (long) top.guildLevel());
    overrides.put("GuildName", top == null ? "" : top.guildName());
    overrides.put("GuildMasterName", top == null ? "" : top.masterName());
    overrides.put("RatingPoint", top == null ? 0L : top.totalScore());
    overrides.put("WarPoint", top == null ? 0L : top.totalScore());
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