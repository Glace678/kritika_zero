// 【模块职责】基于 SQLite 实时聚合 22 个 RankSystem 与 4 个竞技场/波次榜单查询；0x4BB9/0xC356/0xA135 由 P4ReadOnlyQueries 只读查询层负责。
// 【上游入口与下游输出】P12SocialService、P12CombatStageService 与 P4ReadOnlyQueries（周榜只读辅助）委派至此；空库严格返回空列表、空名与 0 名次。
// 【线程模型与不变量】所有查询只读且检查 sqlite_master；零硬编码假公会、假名次、假等级或假输出值。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更排序规则后运行 PhaseEPvpRaidRegression 核验空库与实库。
package org.jfzr.pvp;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12FriendMentorService.MentorRankEntry;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.jfzr.world.zenithboss.WorldBossService;

public final class RankingPersistenceService {
  public static final int OP_MY_DPS = 0x0492;
  public static final int OP_WB_INDIV_RANK = 0x0547;
  public static final int OP_WB_GUILD_RANK = 0x0806;
  public static final int OP_WB_INDIV_MY = 0x1032;
  public static final int OP_MY_DPS_STAGE = 0x21C4;
  public static final int OP_MENTOR_TOP100 = 0x2671;
  public static final int OP_TOP100_DPS_STAGE = 0x26F3;
  public static final int OP_VIP_RANK = 0x3E93;
  public static final int OP_GUILD_COMP_RANK = 0x5D80;
  public static final int OP_CHAOS_TOP100 = 0x5E0B;
  public static final int OP_WB_DMG_REWARD = 0x7C2B;
  public static final int OP_MENTOR_MY = 0x7FA3;
  public static final int OP_CHAOS_MY = 0x86CA;
  public static final int OP_WB_CONTRIB = 0x8C25;
  public static final int OP_KIRENOS_REWARD = 0x9914;
  public static final int OP_KIRENOS_TOP100 = 0x9F43;
  public static final int OP_KIRENOS_MY = 0xA521;
  public static final int OP_WB_RESULT = 0xB010;
  public static final int OP_KIRENOS_PAST = 0xB8FA;
  public static final int OP_GUILD_BOSS_RANK = 0xBFF5;
  public static final int OP_TOP100_DPS = 0xDBB2;
  public static final int OP_PAST_DPS = 0xEDAE;

  public static final int OP_STAGE_SEARCH_ARENA_RANK = 0x17F1;
  public static final int OP_STAGE_MONSTER_WAVE_RANK = 0xC215;
  public static final int OP_STAGE_SEARCH_MONSTER_WAVE_RANK = 0xE252;
  public static final int OP_STAGE_REQUEST_ARENA_RANK = 0xF27F;

  public static final String MODE_GUILD_COMPETITION = "COMPETITION";
  public static final String MODE_GUILD_BOSS = "GUILD_BOSS";
  public static final String DEFAULT_SEASON_KEY = "CURRENT";

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_MY_DPS, OP_WB_INDIV_RANK, OP_WB_GUILD_RANK, OP_WB_INDIV_MY, OP_MY_DPS_STAGE,
      OP_MENTOR_TOP100, OP_TOP100_DPS_STAGE, OP_VIP_RANK, OP_GUILD_COMP_RANK,
      OP_CHAOS_TOP100, OP_WB_DMG_REWARD, OP_MENTOR_MY, OP_CHAOS_MY, OP_WB_CONTRIB,
      OP_KIRENOS_REWARD, OP_KIRENOS_TOP100, OP_KIRENOS_MY, OP_WB_RESULT,
      OP_KIRENOS_PAST, OP_GUILD_BOSS_RANK, OP_TOP100_DPS, OP_PAST_DPS);

  public static final int WB_INDIV_RANK_ELEM_TYPE16 =
      OpcodeHash.hash16("Apple::WorldBossIndividualRankInfo");
  public static final int WB_GUILD_RANK_ELEM_TYPE16 =
      OpcodeHash.hash16("Apple::WorldBossGuildRankInfo");
  public static final int MENTOR_RANK_ELEM_TYPE16 =
      OpcodeHash.hash16("Apple::MentorRankInfo");

  private static final int DEFAULT_WB_PAGE_SIZE = 10;
  private static final int MAX_WB_PAGE_SIZE = 100;
  private static final long DOTNET_EPOCH_OFFSET_SECONDS = 62_135_596_800L;

  private static final String KIRENOS_CLAIM_DDL =
      "CREATE TABLE IF NOT EXISTS rank_kirenos_reward_claim ("
          + "season_key TEXT NOT NULL, character_id INTEGER NOT NULL, "
          + "claimed_rank INTEGER NOT NULL, claimed_at INTEGER NOT NULL, "
          + "PRIMARY KEY (season_key, character_id))";

  private static final String WB_REWARD_CLAIMS_DDL =
      "CREATE TABLE IF NOT EXISTS wb_reward_claims ("
          + "instance_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
          + "rank_pos INTEGER NOT NULL, finish_bonus INTEGER NOT NULL, "
          + "reward_points INTEGER NOT NULL, reward_items TEXT NOT NULL, "
          + "claimed_at INTEGER NOT NULL, PRIMARY KEY(instance_id, character_id))";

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
        + "updated_at INTEGER NOT NULL)",
    KIRENOS_CLAIM_DDL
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

  public record TopRankerPair(String first, String second) {}

  private record DpsSelfRank(DpsRankEntry entry, long totalCount) {}

  private record WbInstanceRow(
      long instanceId, int bossIndex, int bossLevel, long maxHp, long currentHp, String status,
      long windowEndEpoch, String finishPlayerName, int finishClassType, long killedAtEpoch) {
    boolean claimableAt(Instant now) {
      if ("KILLED".equals(status) || "EXPIRED".equals(status)) {
        return true;
      }
      return "ACTIVE".equals(status) && now.getEpochSecond() >= windowEndEpoch;
    }
  }

  private record WbIndivRankRow(
      int rank, long characterId, String playerName, long guildId, int classType, long totalDamage) {}

  private record WbGuildRankRow(
      int rank, long guildId, String guildName, int guildLevel, long totalDamage, int memberCount) {}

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

  public static TopRankerPair queryWeeklyDpsTopRankerPair(Database db) {
    if (db == null) {
      return new TopRankerPair("", "");
    }
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, "rank_dps_record")) {
        return new TopRankerPair("", "");
      }
      String sql = "SELECT player_name FROM rank_dps_record "
          + "WHERE stage_group_id='GLOBAL' AND season_key='CURRENT' "
          + "ORDER BY dps DESC, CASE WHEN clear_time_ms>0 THEN clear_time_ms ELSE 999999999 END ASC, "
          + "character_id ASC LIMIT 2";
      try (PreparedStatement ps = conn.prepareStatement(sql);
          ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new TopRankerPair("", "");
        }
        String rawFirst = rs.getString(1);
        String first = rawFirst == null ? "" : rawFirst;
        String second = "";
        if (rs.next()) {
          String rawSecond = rs.getString(1);
          second = rawSecond == null ? "" : rawSecond;
        }
        return new TopRankerPair(first, second);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query weekly DPS top rankers", failure);
    }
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
    if (op == OP_TOP100_DPS || op == OP_MY_DPS || op == OP_TOP100_DPS_STAGE
        || op == OP_MY_DPS_STAGE || op == OP_PAST_DPS
        || op == OP_KIRENOS_TOP100 || op == OP_KIRENOS_MY || op == OP_KIRENOS_PAST) {
      fillDpsOverrides(dao, characterId, overrides);
      return;
    }
    if (op == OP_WB_INDIV_RANK || op == OP_WB_INDIV_MY) {
      fillWorldBossIndividualRank(dao, characterId, op == OP_WB_INDIV_MY, packet.body(), overrides);
      return;
    }
    if (op == OP_WB_GUILD_RANK) {
      fillWorldBossGuildRank(dao, packet.body(), overrides);
      return;
    }
    if (op == OP_WB_CONTRIB) {
      fillWorldBossContribution(dao, packet.body(), overrides);
      return;
    }
    if (op == OP_WB_RESULT) {
      fillWorldBossResult(dao, characterId, overrides);
      return;
    }
    if (op == OP_WB_DMG_REWARD) {
      handleWorldBossDamageReward(dao, characterId, overrides);
      return;
    }
    if (op == OP_MENTOR_TOP100 || op == OP_MENTOR_MY) {
      fillMentorRankOverrides(dao, characterId, op == OP_MENTOR_TOP100, overrides);
      return;
    }
    if (op == OP_KIRENOS_REWARD) {
      handleKirenosReward(dao, characterId, packet.body(), overrides);
      return;
    }
    fillZeroRankOverrides(overrides);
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

  private static void fillWorldBossIndividualRank(
      P12WaveStateDao dao, int characterId, boolean selfPage, byte[] body,
      Map<String, Object> overrides) {
    putEmptyWbPage(overrides);
    int requestedPage = Math.max(1, readOptionalU32(body, 0, 1));
    int pageSize = clampWbPageSize(readOptionalU32(body, 4, DEFAULT_WB_PAGE_SIZE));
    try (Connection conn = dao.database().open()) {
      WbInstanceRow inst = queryLatestWbInstance(conn, Instant.now());
      if (inst == null) {
        return;
      }
      long total = countWbContributors(conn, inst.instanceId());
      if (total <= 0L) {
        return;
      }
      long pageCount = (total + pageSize - 1L) / pageSize;
      long pageIndex = requestedPage;
      if (selfPage) {
        int myRank = queryWbIndividualRank(conn, inst.instanceId(), characterId);
        if (myRank <= 0) {
          overrides.put("PageCount", pageCount);
          overrides.put("TotalCount", total);
          return;
        }
        pageIndex = ((myRank - 1L) / pageSize) + 1L;
      }
      long offset = (pageIndex - 1L) * pageSize;
      List<WbIndivRankRow> rows = queryWbIndividualPage(conn, inst.instanceId(), pageSize, offset);
      overrides.put("PageIndex", pageIndex);
      overrides.put("PageCount", pageCount);
      overrides.put("TotalCount", total);
      overrides.put("Ranks", encodeWbIndividualRanks(rows));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query world boss individual rank", failure);
    }
  }

  private static void fillWorldBossGuildRank(
      P12WaveStateDao dao, byte[] body, Map<String, Object> overrides) {
    putEmptyWbPage(overrides);
    int pageIndex = Math.max(1, readOptionalU32(body, 0, 1));
    int pageSize = clampWbPageSize(readOptionalU32(body, 4, DEFAULT_WB_PAGE_SIZE));
    try (Connection conn = dao.database().open()) {
      WbInstanceRow inst = queryLatestWbInstance(conn, Instant.now());
      if (inst == null || !PvpMatchService.hasTable(conn, "game_guild")) {
        return;
      }
      List<WbGuildRankRow> all = queryWbGuildRanks(conn, inst.instanceId());
      if (all.isEmpty()) {
        return;
      }
      long total = all.size();
      long pageCount = (total + pageSize - 1L) / pageSize;
      int start = (int) Math.min((long) all.size(), (long) (pageIndex - 1) * pageSize);
      int end = Math.min(all.size(), start + pageSize);
      List<WbGuildRankRow> slice = start < end ? all.subList(start, end) : List.of();
      overrides.put("PageIndex", (long) pageIndex);
      overrides.put("PageCount", pageCount);
      overrides.put("TotalCount", total);
      overrides.put("Ranks", encodeWbGuildRanks(slice));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query world boss guild rank", failure);
    }
  }

  private static void fillWorldBossContribution(
      P12WaveStateDao dao, byte[] body, Map<String, Object> overrides) {
    int type = readOptionalU32(body, 0, 0);
    overrides.put("Type", type);
    overrides.put("PlayerRank", ContainerPayload.arrayOf(List.of(), 0));
    overrides.put("GuildRank", ContainerPayload.arrayOf(List.of(), 0));
    try (Connection conn = dao.database().open()) {
      WbInstanceRow inst = queryLatestWbInstance(conn, Instant.now());
      if (inst == null) {
        return;
      }
      if (type != 2) {
        List<WorldBossService.DamageEntry> entries =
            WorldBossQueries.leaderboard(dao.database(), inst.instanceId(), MAX_WB_PAGE_SIZE);
        overrides.put("PlayerRank", encodeWbDamageEntries(entries));
      }
      if (type != 1 && PvpMatchService.hasTable(conn, "game_guild")) {
        List<WbGuildRankRow> guilds = queryWbGuildRanks(conn, inst.instanceId());
        int limit = Math.min(MAX_WB_PAGE_SIZE, guilds.size());
        overrides.put("GuildRank", encodeWbGuildRanks(guilds.subList(0, limit)));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query world boss contribution", failure);
    }
  }

  private static void fillWorldBossResult(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    putEmptyWbResult(overrides);
    try (Connection conn = dao.database().open()) {
      WbInstanceRow inst = queryLatestWbInstance(conn, Instant.now());
      if (inst == null) {
        return;
      }
      long hpPercent = inst.maxHp() > 0L
          ? Math.min(100L, Math.max(0L, (inst.currentHp() * 100L) / inst.maxHp()))
          : 0L;
      long updateEpoch = inst.killedAtEpoch() > 0L ? inst.killedAtEpoch() : inst.windowEndEpoch();
      overrides.put("Index", (long) inst.bossIndex());
      overrides.put("Level", (long) inst.bossLevel());
      overrides.put("HpPercent", hpPercent);
      overrides.put("PlayerName", inst.finishPlayerName());
      overrides.put("ClassType", inst.finishClassType());
      overrides.put("IsOvercome", "KILLED".equals(inst.status()));
      overrides.put("UpdateTime", toDotNetTicks(updateEpoch));

      long indivTotal = countWbContributors(conn, inst.instanceId());
      int indivRank = queryWbIndividualRank(conn, inst.instanceId(), characterId);
      long indivDmg = queryWbPlayerDamage(conn, inst.instanceId(), characterId);
      overrides.put("Rank_10", (long) indivRank);
      overrides.put("TotalRank_11", indivTotal);
      overrides.put("Contribute_12", indivDmg);

      if (PvpMatchService.hasTable(conn, "game_guild")) {
        List<WbGuildRankRow> guilds = queryWbGuildRanks(conn, inst.instanceId());
        long guildId = resolvePlayerGuildIdForWb(conn, inst.instanceId(), characterId);
        WbGuildRankRow mine = findGuildRankRow(guilds, guildId);
        overrides.put("Rank_14", mine == null ? 0L : (long) mine.rank());
        overrides.put("TotalRank_15", (long) guilds.size());
        overrides.put("Contribute_16", mine == null ? 0L : mine.totalDamage());
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query world boss result", failure);
    }
  }

  private static void handleWorldBossDamageReward(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("Hp", 0L);
    if (characterId <= 0) {
      return;
    }
    Instant now = Instant.now();
    WbInstanceRow inst;
    long playerDamage;
    boolean hasClaimsTable;
    try (Connection conn = dao.database().open()) {
      inst = queryLatestWbInstance(conn, now);
      if (inst == null) {
        return;
      }
      long hpClamped = Math.min(Math.max(0L, inst.currentHp()), 0xFFFF_FFFFL);
      overrides.put("Hp", hpClamped);
      if (!inst.claimableAt(now)) {
        overrides.put("Result", 2);
        return;
      }
      playerDamage = queryWbPlayerDamage(conn, inst.instanceId(), characterId);
      if (playerDamage <= 0L) {
        overrides.put("Result", 3);
        return;
      }
      hasClaimsTable = PvpMatchService.hasTable(conn, "wb_reward_claims");
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect world boss reward eligibility", failure);
    }
    if (!hasClaimsTable) {
      dao.runAtomic(true, conn -> {
        try (Statement stmt = conn.createStatement()) {
          stmt.execute(WB_REWARD_CLAIMS_DDL);
        }
        return null;
      });
    }
    try {
      WorldBossService.RewardClaimResult claim =
          WorldBossQueries.claimReward(dao.database(), inst.instanceId(), characterId, null, now);
      if (claim.claimed()) {
        overrides.put("Result", 0);
      } else {
        overrides.put("Result", claim.alreadyClaimed() ? 4 : 1);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to claim world boss reward", failure);
    }
  }

  private static void fillMentorRankOverrides(
      P12WaveStateDao dao, int characterId, boolean top100, Map<String, Object> overrides) {
    overrides.put("Result", 0);
    if (top100) {
      List<MentorRankEntry> top = P12FriendMentorService.topMentorRanks(dao, MAX_WB_PAGE_SIZE);
      overrides.put("Top100Rank", encodeMentorRanks(top));
      return;
    }
    MentorRankEntry mine = P12FriendMentorService.findMentorRank(dao, characterId);
    List<MentorRankEntry> rows = mine == null ? List.of() : List.of(mine);
    overrides.put("Rank", encodeMentorRanks(rows));
  }

  private static void handleKirenosReward(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    overrides.put("Result", 1);
    if (characterId <= 0) {
      return;
    }
    String requestedSeason = parseOptionalSeasonKey(body);
    if (requestedSeason != null && !isValidArchivedSeasonKey(requestedSeason)) {
      overrides.put("Result", 2);
      return;
    }
    String targetSeason;
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_dps_record")) {
        return;
      }
      targetSeason = requestedSeason != null ? requestedSeason : queryLatestArchivedSeason(conn);
      if (targetSeason == null || !isValidArchivedSeasonKey(targetSeason)) {
        overrides.put("Result", 2);
        return;
      }
      if (queryArchivedKirenosRank(conn, targetSeason, characterId) <= 0) {
        overrides.put("Result", 3);
        return;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to validate kirenos reward eligibility", failure);
    }
    int resultCode = claimKirenosRewardAtomic(dao, targetSeason, characterId);
    overrides.put("Result", resultCode);
  }

  private static int claimKirenosRewardAtomic(
      P12WaveStateDao dao, String seasonKey, int characterId) {
    return dao.runAtomic(true, conn -> {
      try (Statement stmt = conn.createStatement()) {
        stmt.execute(KIRENOS_CLAIM_DDL);
      }
      int rank = queryArchivedKirenosRank(conn, seasonKey, characterId);
      if (rank <= 0) {
        return 3;
      }
      String sql = "INSERT OR IGNORE INTO rank_kirenos_reward_claim("
          + "season_key, character_id, claimed_rank, claimed_at) VALUES(?,?,?,?)";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, seasonKey);
        ps.setInt(2, characterId);
        ps.setInt(3, rank);
        ps.setLong(4, System.currentTimeMillis());
        return ps.executeUpdate() == 1 ? 0 : 4;
      }
    });
  }

  private static String queryLatestArchivedSeason(Connection conn) throws SQLException {
    String sql = "SELECT season_key FROM rank_dps_record "
        + "WHERE season_key <> 'CURRENT' AND season_key <> '' AND dps > 0 "
        + "GROUP BY season_key ORDER BY MAX(updated_at) DESC, season_key DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static int queryArchivedKirenosRank(
      Connection conn, String seasonKey, int characterId) throws SQLException {
    String sql = "SELECT 1 + (SELECT COUNT(*) FROM rank_dps_record o "
        + "WHERE o.season_key=r.season_key AND o.stage_group_id=r.stage_group_id AND o.dps>0 "
        + "AND (o.dps>r.dps "
        + "OR (o.dps=r.dps AND (CASE WHEN o.clear_time_ms>0 THEN o.clear_time_ms ELSE 999999999 END)"
        + "<(CASE WHEN r.clear_time_ms>0 THEN r.clear_time_ms ELSE 999999999 END)) "
        + "OR (o.dps=r.dps AND (CASE WHEN o.clear_time_ms>0 THEN o.clear_time_ms ELSE 999999999 END)"
        + "=(CASE WHEN r.clear_time_ms>0 THEN r.clear_time_ms ELSE 999999999 END) "
        + "AND o.character_id<r.character_id))) "
        + "FROM rank_dps_record r WHERE r.season_key=? AND r.character_id=? AND r.dps>0 "
        + "ORDER BY CASE WHEN r.stage_group_id='GLOBAL' THEN 0 ELSE 1 END, r.dps DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static WbInstanceRow queryLatestWbInstance(Connection conn, Instant now)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "wb_instances")
        || !PvpMatchService.hasTable(conn, "wb_damage_log")) {
      return null;
    }
    long nowSec = now.getEpochSecond();
    String sql = "SELECT instance_id, boss_index, boss_level, max_hp, current_hp, status, "
        + "window_end, finish_player_name, finish_class_type, killed_at FROM wb_instances "
        + "ORDER BY CASE "
        + "WHEN status='ACTIVE' AND window_start <= ? AND window_end > ? THEN 0 "
        + "WHEN status='ACTIVE' AND window_end > ? THEN 1 ELSE 2 END, "
        + "instance_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowSec);
      ps.setLong(2, nowSec);
      ps.setLong(3, nowSec);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String finisher = rs.getString(8);
        return new WbInstanceRow(
            rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getLong(4), rs.getLong(5),
            rs.getString(6), rs.getLong(7), finisher == null ? "" : finisher,
            rs.getInt(9), rs.getLong(10));
      }
    }
  }

  private static long countWbContributors(Connection conn, long instanceId) throws SQLException {
    String sql = "SELECT COUNT(*) FROM wb_damage_log WHERE instance_id=? AND total_damage>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int queryWbIndividualRank(
      Connection conn, long instanceId, int characterId) throws SQLException {
    if (characterId <= 0) {
      return 0;
    }
    String sql = "SELECT 1 + (SELECT COUNT(*) FROM wb_damage_log b "
        + "WHERE b.instance_id=m.instance_id AND b.total_damage>0 AND ("
        + "b.total_damage>m.total_damage OR (b.total_damage=m.total_damage AND ("
        + "b.updated_at<m.updated_at OR (b.updated_at=m.updated_at AND b.character_id<m.character_id))))) "
        + "FROM wb_damage_log m WHERE m.instance_id=? AND m.character_id=? AND m.total_damage>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long queryWbPlayerDamage(
      Connection conn, long instanceId, int characterId) throws SQLException {
    if (characterId <= 0) {
      return 0L;
    }
    String sql = "SELECT total_damage FROM wb_damage_log WHERE instance_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static List<WbIndivRankRow> queryWbIndividualPage(
      Connection conn, long instanceId, int limit, long offset) throws SQLException {
    if (limit <= 0 || offset < 0L) {
      return List.of();
    }
    String sql = "SELECT character_id, player_name, guild_id, class_type, total_damage "
        + "FROM wb_damage_log WHERE instance_id=? AND total_damage>0 "
        + "ORDER BY total_damage DESC, updated_at ASC, character_id ASC LIMIT ? OFFSET ?";
    List<WbIndivRankRow> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setInt(2, limit);
      ps.setLong(3, offset);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = (int) offset + 1;
        while (rs.next()) {
          String name = rs.getString(2);
          out.add(new WbIndivRankRow(rank++, rs.getLong(1), name == null ? "" : name,
              rs.getLong(3), rs.getInt(4), rs.getLong(5)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static List<WbGuildRankRow> queryWbGuildRanks(Connection conn, long instanceId)
      throws SQLException {
    boolean hasMembers = PvpMatchService.hasTable(conn, "guild_member");
    String joinClause = hasMembers
        ? "LEFT JOIN guild_member gm ON gm.character_id=d.character_id "
            + "JOIN game_guild g ON g.id=COALESCE(gm.guild_id, d.guild_id)"
        : "JOIN game_guild g ON g.id=d.guild_id";
    String sql = "SELECT g.id, g.guild_id, g.level, SUM(d.total_damage) AS total_damage, "
        + "COUNT(DISTINCT d.character_id) AS member_cnt "
        + "FROM wb_damage_log d " + joinClause + " "
        + "WHERE d.instance_id=? AND d.total_damage>0 "
        + "GROUP BY g.id, g.guild_id, g.level "
        + "ORDER BY total_damage DESC, g.level DESC, g.id ASC";
    List<WbGuildRankRow> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = 1;
        while (rs.next()) {
          String name = rs.getString(2);
          out.add(new WbGuildRankRow(rank++, rs.getLong(1), name == null ? "" : name,
              rs.getInt(3), rs.getLong(4), rs.getInt(5)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static long resolvePlayerGuildIdForWb(
      Connection conn, long instanceId, int characterId) throws SQLException {
    if (characterId <= 0) {
      return 0L;
    }
    if (PvpMatchService.hasTable(conn, "guild_member")) {
      Integer memberGuild = loadCharacterGuildId(conn, characterId);
      if (memberGuild != null && memberGuild > 0) {
        return memberGuild;
      }
    }
    String sql = "SELECT guild_id FROM wb_damage_log WHERE instance_id=? AND character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static WbGuildRankRow findGuildRankRow(List<WbGuildRankRow> rows, long guildId) {
    if (guildId <= 0L) {
      return null;
    }
    for (WbGuildRankRow row : rows) {
      if (row.guildId() == guildId) {
        return row;
      }
    }
    return null;
  }

  private static ContainerPayload encodeWbIndividualRanks(List<WbIndivRankRow> rows) {
    if (rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (WbIndivRankRow row : rows) {
      items.add(new PacketWriter()
          .u32(row.rank())
          .u64(row.characterId())
          .bytes(RoleListBuilder.wstr(row.playerName()))
          .u32(row.classType())
          .u64(row.totalDamage())
          .u64(row.guildId())
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, WB_INDIV_RANK_ELEM_TYPE16);
  }

  private static ContainerPayload encodeWbDamageEntries(List<WorldBossService.DamageEntry> rows) {
    List<WbIndivRankRow> mapped = new ArrayList<>(rows.size());
    for (WorldBossService.DamageEntry row : rows) {
      if (row.totalDamage() > 0L) {
        String name = row.playerName() == null ? "" : row.playerName();
        mapped.add(new WbIndivRankRow(
            row.rank(), row.characterId(), name, row.guildId(), row.classType(), row.totalDamage()));
      }
    }
    return encodeWbIndividualRanks(mapped);
  }

  private static ContainerPayload encodeWbGuildRanks(List<WbGuildRankRow> rows) {
    if (rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (WbGuildRankRow row : rows) {
      items.add(new PacketWriter()
          .u32(row.rank())
          .u64(row.guildId())
          .bytes(RoleListBuilder.wstr(row.guildName()))
          .u32(row.guildLevel())
          .u64(row.totalDamage())
          .u32(row.memberCount())
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, WB_GUILD_RANK_ELEM_TYPE16);
  }

  private static ContainerPayload encodeMentorRanks(List<MentorRankEntry> rows) {
    if (rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (MentorRankEntry row : rows) {
      items.add(new PacketWriter()
          .u32(row.rank())
          .u64(row.mentorId())
          .bytes(RoleListBuilder.wstr(row.mentorName()))
          .u32(row.totalMilestonePoints())
          .u32(row.graduatedCount())
          .u32(row.activeApprenticeCount())
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, MENTOR_RANK_ELEM_TYPE16);
  }

  private static void putEmptyWbPage(Map<String, Object> overrides) {
    overrides.put("Result", 0);
    overrides.put("PageIndex", 0L);
    overrides.put("PageCount", 0L);
    overrides.put("TotalCount", 0L);
    overrides.put("Ranks", ContainerPayload.arrayOf(List.of(), 0));
  }

  private static void putEmptyWbResult(Map<String, Object> overrides) {
    overrides.put("Index", 0L);
    overrides.put("Level", 0L);
    overrides.put("HpPercent", 0L);
    overrides.put("PlayerName", "");
    overrides.put("ClassType", 0);
    overrides.put("IsOvercome", Boolean.FALSE);
    overrides.put("UpdateTime", 0L);
    overrides.put("Rank_10", 0L);
    overrides.put("TotalRank_11", 0L);
    overrides.put("Contribute_12", 0L);
    overrides.put("Rank_14", 0L);
    overrides.put("TotalRank_15", 0L);
    overrides.put("Contribute_16", 0L);
  }

  private static int clampWbPageSize(int requested) {
    if (requested <= 0) {
      return DEFAULT_WB_PAGE_SIZE;
    }
    return Math.min(MAX_WB_PAGE_SIZE, requested);
  }

  private static int readOptionalU32(byte[] body, int offset, int fallback) {
    if (body == null || body.length < offset + 4) {
      return fallback;
    }
    PacketReader reader = new PacketReader(body);
    if (offset > 0) {
      reader.bytes(offset);
    }
    long raw = reader.u32();
    return raw > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) raw;
  }

  private static String parseOptionalSeasonKey(byte[] body) {
    if (body == null || body.length < 2) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    int units = reader.u16();
    if (units < 1 || units * 2 > reader.remaining()) {
      return null;
    }
    byte[] raw = reader.bytes(units * 2);
    int byteLen = raw.length >= 2 && raw[raw.length - 1] == 0 && raw[raw.length - 2] == 0
        ? raw.length - 2
        : raw.length;
    String text = new String(raw, 0, byteLen, StandardCharsets.UTF_16LE).trim();
    return text.isEmpty() ? null : text;
  }

  private static boolean isValidArchivedSeasonKey(String seasonKey) {
    if (seasonKey == null || seasonKey.isBlank() || seasonKey.length() > MAX_STAGE_GROUP_LEN) {
      return false;
    }
    if (DEFAULT_SEASON_KEY.equalsIgnoreCase(seasonKey)) {
      return false;
    }
    return STAGE_GROUP_PATTERN.matcher(seasonKey).matches();
  }

  private static long toDotNetTicks(long epochSeconds) {
    if (epochSeconds <= 0L) {
      return 0L;
    }
    return (epochSeconds + DOTNET_EPOCH_OFFSET_SECONDS) * 10_000_000L;
  }
}