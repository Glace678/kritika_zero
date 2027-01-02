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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.TransactionRollback;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12FriendMentorService.MentorRankEntry;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.world.zenithboss.WorldBossCatalog;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.jfzr.world.zenithboss.WorldBossRankRoutes;
import org.jfzr.world.zenithboss.WorldBossService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RankingPersistenceService {
  private static final Logger log = LoggerFactory.getLogger(RankingPersistenceService.class);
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
  public static final String MODE_GUILD_WAR_POINT = "WAR_POINT";
  public static final String MODE_GUILD_BOSS = "GUILD_BOSS";
  public static final String DEFAULT_SEASON_KEY = "CURRENT";
  public static final String STAGE_GROUP_GLOBAL = "GLOBAL";
  public static final String STAGE_GROUP_KIRENOS = "KIRENOS";
  public static final int DEFAULT_PAGE_SIZE = 10;
  public static final int MAX_PAGE_SIZE = 100;
  public static final int DEFAULT_EXPEDITION_TOP_LIMIT = 20;
  public static final int DPS_RANK_ELEM_TYPE16 = 26202;
  public static final int STAGE_DPS_RANK_ELEM_TYPE16 = 21824;
  public static final long DEFAULT_COMBAT_REPORT_THROTTLE_MS = 1_000L;

  private static final int DATE_TIME_CREATED_TAG16 = 58343;
  private static final int DATE_TIME_DPS_UPDATED_TAG16 = 64177;
  private static final long DOTNET_EPOCH_OFFSET_MILLIS = 62_135_596_800_000L;
  private static final long TICKS_PER_MILLI = 10_000L;
  private static final int MAX_THROTTLE_CACHE_SIZE = 10_000;
  private static final ConcurrentHashMap<String, Long> COMBAT_REPORT_LAST_WRITE_MS =
      new ConcurrentHashMap<>();

  public static final int GUILD_COMP_RANK_ELEM_TYPE16 = 5252;
  public static final int VIP_RANK_ELEM_TYPE16 = 18207;
  public static final int GUILD_BOSS_GUILD_RANK_ELEM_TYPE16 =
      OpcodeHash.hash16("Apple::GuildBossGuildRankInfo");
  public static final int GUILD_BOSS_MEMBER_RANK_ELEM_TYPE16 =
      OpcodeHash.hash16("Apple::GuildBossMemberRankInfo");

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

  // 骑士团赛季归档名次默认分档金币奖励（无外部配表前的单一权威入口）
  public static final long KIRENOS_REWARD_GOLD_RANK_1 = 500_000L;
  public static final long KIRENOS_REWARD_GOLD_TOP_3 = 300_000L;
  public static final long KIRENOS_REWARD_GOLD_TOP_10 = 150_000L;
  public static final long KIRENOS_REWARD_GOLD_TOP_100 = 80_000L;
  public static final long KIRENOS_REWARD_GOLD_PARTICIPATION = 30_000L;

  private static final String SEASON_SEAL_DDL =
      "CREATE TABLE IF NOT EXISTS rank_season_seal ("
          + "season_key TEXT PRIMARY KEY, sealed_at INTEGER NOT NULL)";

  private static final String KIRENOS_CLAIM_DDL =
      "CREATE TABLE IF NOT EXISTS rank_kirenos_reward_claim ("
          + "season_key TEXT NOT NULL, character_id INTEGER NOT NULL, "
          + "claimed_rank INTEGER NOT NULL, claimed_at INTEGER NOT NULL, "
          + "PRIMARY KEY (season_key, character_id), "
          + "UNIQUE (season_key, claimed_rank))";

  private static final String KIRENOS_CLAIM_RANK_UNIQUE_INDEX_DDL =
      "CREATE UNIQUE INDEX IF NOT EXISTS idx_rank_kirenos_claim_season_rank "
          + "ON rank_kirenos_reward_claim(season_key, claimed_rank)";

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
    SEASON_SEAL_DDL,
    KIRENOS_CLAIM_DDL,
    KIRENOS_CLAIM_RANK_UNIQUE_INDEX_DDL,
    "CREATE TABLE IF NOT EXISTS rank_vip_cash_record ("
        + "character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL DEFAULT '', "
        + "use_cash_amount INTEGER NOT NULL DEFAULT 0 CHECK(use_cash_amount >= 0), "
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS rank_vip_cash_tx ("
        + "tx_key TEXT PRIMARY KEY, character_id INTEGER NOT NULL, "
        + "delta_amount INTEGER NOT NULL CHECK(delta_amount > 0), created_at INTEGER NOT NULL)"
  };

  private static final long MAX_DPS = 1_000_000_000_000L;
  private static final long MAX_COMBAT_POWER = 1_000_000_000_000L;
  private static final long MAX_VIP_CASH = 2_000_000_000L;
  private static final long MAX_CLEAR_TIME_MS = 86_400_000L;
  private static final int MAX_LEVEL = 200;
  private static final int MAX_CLASS_TYPE = 100;
  private static final int MAX_STAGE_GROUP_LEN = 64;
  private static final int MAX_PLAYER_NAME_LEN = 64;
  private static final int MAX_TX_KEY_LEN = 128;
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

  public record GuildExpeditionTopRankEntry(
      int rank,
      long guildId,
      String guildName,
      int guildLevel,
      long masterCharacterId,
      String masterPlayerName,
      int joinMemberCount,
      long clearPoint,
      long clearTimeSec,
      long updatedAtMs) {}

  public record GuildBossMemberEntry(
      int rank, int characterId, String playerName, long score, int stageCleared) {}

  public record VipRankEntry(
      int rank, int characterId, String playerName, long useCashAmount, long updatedAt) {}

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
  private record GuildCompRankRow(GuildRankEntry entry, long warPoint) {}
  private record GuildCompSnapshot(
      long totalCount, List<GuildCompRankRow> topGuilds, GuildCompRankRow selfGuild) {}
  private record GuildBossSnapshot(
      long totalCount, List<GuildRankEntry> topGuilds, GuildRankEntry selfGuild,
      List<GuildBossMemberEntry> memberRanks) {}

  @FunctionalInterface
  private interface SqlReadWork<T> {
    T execute(Connection conn) throws SQLException;
  }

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

  public static List<GuildExpeditionTopRankEntry> queryGuildExpeditionTopRankList(Database db) {
    return queryGuildExpeditionTopRankList(db, DEFAULT_EXPEDITION_TOP_LIMIT);
  }

  public static List<GuildExpeditionTopRankEntry> queryGuildExpeditionTopRankList(
      Database db, int limit) {
    if (db == null || limit <= 0) {
      return List.of();
    }
    int safeLimit = Math.min(MAX_PAGE_SIZE, limit);
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, "guild_expedition_run")
          || !PvpMatchService.hasTable(conn, "guild_expedition_contrib")) {
        return List.of();
      }
      boolean hasGuild = PvpMatchService.hasTable(conn, "game_guild")
          && TradeModels.columnExists(conn, "game_guild", "master_character_id");
      boolean hasCharName = hasGuild && PvpMatchService.hasTable(conn, "game_character")
          && TradeModels.columnExists(conn, "game_character", "name");
      String sql = buildExpeditionTopRankSql(hasGuild, hasCharName);
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, safeLimit);
        return OrderedResults.read(ps, (row, rank) -> readExpeditionTopRankRow(row, rank));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query guild expedition top rank list", failure);
    }
  }

  private static String buildExpeditionTopRankSql(boolean hasGuild, boolean hasCharName) {
    String guildNameExpr = hasGuild ? "COALESCE(g.guild_id, agg.guild_name)" : "agg.guild_name";
    String guildLevelExpr = hasGuild ? "COALESCE(g.level, 0)" : "0";
    String masterOidExpr = hasGuild ? "COALESCE(g.master_character_id, 0)" : "0";
    String masterNameExpr = hasCharName ? "COALESCE(ch.name, '')" : "''";
    String joinGuild = hasGuild ? "LEFT JOIN game_guild g ON g.id = agg.guild_id " : "";
    String joinChar = hasCharName
        ? "LEFT JOIN game_character ch ON ch.id = g.master_character_id " : "";
    return "SELECT agg.guild_id, " + guildNameExpr + ", " + guildLevelExpr + ", "
        + masterOidExpr + ", " + masterNameExpr + ", "
        + "agg.join_members, agg.total_points, agg.total_clear_sec, agg.latest_ts "
        + "FROM ("
        + "  SELECT r.guild_id, MAX(r.guild_name) AS guild_name, "
        + "    (SELECT COUNT(DISTINCT c2.character_id) FROM guild_expedition_run r2 "
        + "      JOIN guild_expedition_contrib c2 ON c2.run_id = r2.run_id "
        + "      WHERE r2.guild_id = r.guild_id) AS join_members, "
        + "    COALESCE(SUM(c.run_points), 0) AS total_points, "
        + "    COALESCE(SUM(r.clear_time_sec), 0) AS total_clear_sec, "
        + "    MAX(CASE WHEN r.completed_at > 0 THEN r.completed_at ELSE r.started_at END) AS latest_ts "
        + "  FROM guild_expedition_run r "
        + "  LEFT JOIN (SELECT run_id, COALESCE(SUM(clear_points), 0) AS run_points "
        + "    FROM guild_expedition_contrib GROUP BY run_id) c ON c.run_id = r.run_id "
        + "  GROUP BY r.guild_id"
        + ") agg "
        + joinGuild + joinChar
        + "ORDER BY agg.total_points DESC, "
        + "CASE WHEN agg.total_clear_sec > 0 THEN agg.total_clear_sec ELSE 2147483647 END ASC, "
        + "agg.guild_id ASC LIMIT ?";
  }

  private static GuildExpeditionTopRankEntry readExpeditionTopRankRow(ResultSet row, int rank)
      throws SQLException {
    String rawGuildName = row.getString(2);
    String guildName = rawGuildName == null ? "" : rawGuildName;
    String rawMasterName = row.getString(5);
    String masterName = rawMasterName == null ? "" : rawMasterName;
    return new GuildExpeditionTopRankEntry(
        rank,
        row.getLong(1),
        guildName,
        row.getInt(3),
        row.getLong(4),
        masterName,
        row.getInt(6),
        row.getLong(7),
        row.getLong(8),
        row.getLong(9));
  }

  public static TopRankerPair queryPvpTournamentFinalPlayerPair(Database db) {
    return queryPvpTournamentFinalPlayerPairInternal(db, 0);
  }

  public static TopRankerPair queryPvpTournamentFinalPlayerPair(Database db, int seasonId) {
    if (seasonId <= 0) {
      return new TopRankerPair("", "");
    }
    return queryPvpTournamentFinalPlayerPairInternal(db, seasonId);
  }

  private static TopRankerPair queryPvpTournamentFinalPlayerPairInternal(
      Database db, int seasonId) {
    if (db == null) {
      return new TopRankerPair("", "");
    }
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_tournament_match")) {
        return new TopRankerPair("", "");
      }
      String sql = seasonId > 0
          ? "SELECT red_player_name, blue_player_name FROM pvp_tournament_match "
              + "WHERE season_id=? ORDER BY round_number DESC, match_id DESC LIMIT 1"
          : "SELECT red_player_name, blue_player_name FROM pvp_tournament_match "
              + "ORDER BY season_id DESC, round_number DESC, match_id DESC LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        if (seasonId > 0) {
          ps.setInt(1, seasonId);
        }
        return readTopRankerPairRow(ps);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query PvP tournament finalist pair", failure);
    }
  }

  private static TopRankerPair readTopRankerPairRow(PreparedStatement ps) throws SQLException {
    try (ResultSet rs = ps.executeQuery()) {
      if (!rs.next()) {
        return new TopRankerPair("", "");
      }
      String rawFirst = rs.getString(1);
      String rawSecond = rs.getString(2);
      String first = rawFirst == null ? "" : rawFirst;
      String second = rawSecond == null ? "" : rawSecond;
      return new TopRankerPair(first, second);
    }
  }

  public static boolean recordVipCashUsage(
      P12WaveStateDao dao, int characterId, String playerName, long deltaCashAmount) {
    return recordVipCashUsage(dao, characterId, playerName, deltaCashAmount, null);
  }

  public static boolean recordVipCashUsage(
      P12WaveStateDao dao, int characterId, String playerName, long deltaCashAmount, String txKey) {
    if (dao == null || characterId <= 0 || deltaCashAmount <= 0L || deltaCashAmount > MAX_VIP_CASH) {
      return false;
    }
    String safeName = playerName == null ? "" : playerName.trim();
    if (safeName.length() > MAX_PLAYER_NAME_LEN) {
      return false;
    }
    String safeTx = txKey == null ? "" : txKey.trim();
    if (safeTx.length() > MAX_TX_KEY_LEN) {
      return false;
    }
    long now = System.currentTimeMillis();
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      if (!safeTx.isEmpty() && !claimVipTxKey(conn, safeTx, characterId, deltaCashAmount, now)) {
        return false;
      }
      String resolvedName = safeName.isEmpty() ? loadCharacterName(conn, characterId) : safeName;
      upsertVipCashRecord(conn, characterId, resolvedName, deltaCashAmount, now);
      return true;
    });
  }

  private static boolean claimVipTxKey(
      Connection conn, String txKey, int characterId, long deltaCashAmount, long now)
      throws SQLException {
    String sql = "INSERT OR IGNORE INTO rank_vip_cash_tx"
        + "(tx_key,character_id,delta_amount,created_at) VALUES(?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, txKey);
      ps.setInt(2, characterId);
      ps.setLong(3, deltaCashAmount);
      ps.setLong(4, now);
      return ps.executeUpdate() > 0;
    }
  }

  private static void upsertVipCashRecord(
      Connection conn, int characterId, String safeName, long deltaCashAmount, long now)
      throws SQLException {
    String sql = "INSERT INTO rank_vip_cash_record(character_id,player_name,use_cash_amount,updated_at) "
        + "VALUES(?,?,?,?) ON CONFLICT(character_id) DO UPDATE SET "
        + "player_name=CASE WHEN excluded.player_name<>'' THEN excluded.player_name "
        + "ELSE rank_vip_cash_record.player_name END, "
        + "use_cash_amount=MIN(?, rank_vip_cash_record.use_cash_amount + excluded.use_cash_amount), "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, safeName);
      ps.setLong(3, deltaCashAmount);
      ps.setLong(4, now);
      ps.setLong(5, MAX_VIP_CASH);
      ps.executeUpdate();
    }
  }

  public static List<VipRankEntry> vipCashLeaderboard(P12WaveStateDao dao, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_vip_cash_record")) {
        return List.of();
      }
      return queryVipLeaderboard(conn, Math.min(100, limit));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query VIP cash leaderboard", failure);
    }
  }

  private static List<VipRankEntry> queryVipLeaderboard(Connection conn, int limit)
      throws SQLException {
    String sql = "SELECT character_id,player_name,use_cash_amount,updated_at "
        + "FROM rank_vip_cash_record WHERE use_cash_amount>0 "
        + "ORDER BY use_cash_amount DESC, character_id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, limit);
      return OrderedResults.read(ps, (row, rank) -> new VipRankEntry(
          rank, row.getInt(1), row.getString(2), row.getLong(3), row.getLong(4)));
    }
  }

  private static VipRankEntry querySelfVipRank(Connection conn, int characterId)
      throws SQLException {
    if (characterId <= 0) {
      return null;
    }
    String sql = "SELECT r.player_name,r.use_cash_amount,r.updated_at,"
        + "1+(SELECT COUNT(*) FROM rank_vip_cash_record o WHERE o.use_cash_amount>0 "
        + "AND (o.use_cash_amount>r.use_cash_amount "
        + "OR (o.use_cash_amount=r.use_cash_amount AND o.character_id<r.character_id))) "
        + "FROM rank_vip_cash_record r WHERE r.character_id=? AND r.use_cash_amount>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new VipRankEntry(rs.getInt(4), characterId, rs.getString(1),
            rs.getLong(2), rs.getLong(3));
      }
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
    if (MODE_GUILD_COMPETITION.equals(mode)) {
      String prodSeason = resolveProdCompSeason(conn, seasonKey);
      if (prodSeason != null) {
        List<GuildCompRankRow> rows = queryProdGuildCompLeaderboard(conn, prodSeason, limit);
        List<GuildRankEntry> result = new ArrayList<>(rows.size());
        for (GuildCompRankRow row : rows) {
          result.add(row.entry());
        }
        return result;
      }
    } else if (MODE_GUILD_BOSS.equals(mode) && hasGuildBossProgressRows(conn)) {
      return queryProdGuildBossLeaderboard(conn, limit);
    }
    return queryLegacyGuildLeaderboard(conn, mode, seasonKey, limit);
  }

  private static List<GuildRankEntry> queryLegacyGuildLeaderboard(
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
    if (op == OP_WB_RESULT || op == OP_WB_DMG_REWARD) {
      WorldBossQueries.handleRankSystemPacket(dao, characterId, session, packet, overrides);
      return;
    }
    if (op == OP_GUILD_COMP_RANK) {
      fillGuildCompetitionOverrides(dao, characterId, overrides);
      return;
    }
    if (op == OP_GUILD_BOSS_RANK) {
      fillGuildBossOverrides(dao, characterId, overrides);
      return;
    }
    if (op == OP_CHAOS_TOP100 || op == OP_CHAOS_MY) {
      fillChaosTowerOverrides(dao, characterId, op, overrides);
      return;
    }
    if (op == OP_VIP_RANK) {
      fillVipOverrides(dao, characterId, overrides);
      return;
    }
    if (op == OP_TOP100_DPS || op == OP_MY_DPS) {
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

  /**
   * 冻结当前 CURRENT 赛季 DPS/骑士团记录到指定归档期数（事务原子封板、幂等防追加，并清空 CURRENT 开启新赛季）。
   */
  public static int archiveCurrentSeason(P12WaveStateDao dao, String archiveSeasonKey) {
    if (dao == null || !isValidArchiveSeasonKey(archiveSeasonKey)) {
      return 0;
    }
    String targetSeason = archiveSeasonKey.trim();
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      if (hasArchivedSeasonRecords(conn, targetSeason)) {
        sealSeasonOnce(conn, targetSeason);
        return 0;
      }
      if (!sealSeasonOnce(conn, targetSeason)) {
        return 0;
      }
      int copied = copyCurrentSeasonToArchive(conn, targetSeason);
      clearCurrentSeasonRecords(conn);
      return copied;
    });
  }

  private static boolean hasArchivedSeasonRecords(Connection conn, String seasonKey)
      throws SQLException {
    String sql = "SELECT 1 FROM rank_dps_record WHERE season_key=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean sealSeasonOnce(Connection conn, String seasonKey) throws SQLException {
    String sql = "INSERT OR IGNORE INTO rank_season_seal(season_key, sealed_at) VALUES(?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setLong(2, System.currentTimeMillis());
      return ps.executeUpdate() == 1;
    }
  }

  private static int copyCurrentSeasonToArchive(Connection conn, String targetSeason)
      throws SQLException {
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
  }

  private static void clearCurrentSeasonRecords(Connection conn) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("DELETE FROM rank_dps_record WHERE season_key='CURRENT'")) {
      ps.executeUpdate();
    }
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
    if (!isValidStageGroup(stage)
        || !allowCombatReportWrite(characterId, stage, nowMs, throttleWindowMs)) {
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
      int characterId, String stageGroup, long nowMs, long throttleWindowMs) {
    if (throttleWindowMs <= 0L) {
      return true;
    }
    String throttleKey = characterId + ":" + stageGroup;
    boolean[] allowed = {false};
    COMBAT_REPORT_LAST_WRITE_MS.compute(
        throttleKey,
        (ignored, prev) -> {
          if (prev != null && nowMs >= prev && (nowMs - prev) < throttleWindowMs) {
            return prev;
          }
          allowed[0] = true;
          return nowMs;
        });
    if (allowed[0] && COMBAT_REPORT_LAST_WRITE_MS.size() > MAX_THROTTLE_CACHE_SIZE) {
      evictExpiredThrottleEntries(nowMs, throttleWindowMs);
    }
    return allowed[0];
  }

  private static void evictExpiredThrottleEntries(long nowMs, long throttleWindowMs) {
    COMBAT_REPORT_LAST_WRITE_MS.entrySet().removeIf(
        entry -> {
          Long ts = entry.getValue();
          return ts == null || (nowMs >= ts && (nowMs - ts) >= throttleWindowMs);
        });
    int excess = COMBAT_REPORT_LAST_WRITE_MS.size() - MAX_THROTTLE_CACHE_SIZE;
    if (excess <= 0) {
      return;
    }
    var iterator = COMBAT_REPORT_LAST_WRITE_MS.entrySet().iterator();
    while (excess > 0 && iterator.hasNext()) {
      iterator.next();
      iterator.remove();
      excess--;
    }
  }

  private static String loadCharacterName(Connection conn, int characterId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      return "";
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT name FROM game_character WHERE id=? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next() && rs.getString(1) != null) {
          return rs.getString(1).trim();
        }
      }
    }
    return "";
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

  public static long toDateTimeTicks(long epochMillis) {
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

  private static <T> T withReadSnapshot(
      P12WaveStateDao dao, String errorMessage, SqlReadWork<T> work) {
    try (Connection conn = dao.database().open()) {
      boolean txStarted = false;
      if (!dao.database().isReadOnlySnapshot()) {
        conn.setAutoCommit(false);
        txStarted = true;
      }
      try {
        T result = work.execute(conn);
        if (txStarted) {
          conn.commit();
        }
        return result;
      } catch (SQLException | RuntimeException failure) {
        if (txStarted) {
          TransactionRollback.connection(conn, failure);
        }
        throw failure;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException(errorMessage, failure);
    }
  }

  private static String resolveActiveGuildCompSeason(Connection conn) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_comp_entry")) {
      return null;
    }
    String sql = "SELECT season_key FROM guild_comp_entry "
        + "GROUP BY season_key ORDER BY MAX(updated_at) DESC, season_key DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static String resolveProdCompSeason(Connection conn, String requestedSeason)
      throws SQLException {
    if (DEFAULT_SEASON_KEY.equals(requestedSeason)) {
      return resolveActiveGuildCompSeason(conn);
    }
    if (!PvpMatchService.hasTable(conn, "guild_comp_entry")) {
      return null;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM guild_comp_entry WHERE season_key=? LIMIT 1")) {
      ps.setString(1, requestedSeason);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? requestedSeason : null;
      }
    }
  }

  private static boolean hasGuildBossProgressRows(Connection conn) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_boss_member_progress")) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM guild_boss_member_progress LIMIT 1");
        ResultSet rs = ps.executeQuery()) {
      return rs.next();
    }
  }

  private static String buildProdGuildCompBaseSql(boolean hasMembers) {
    String countJoin = hasMembers
        ? " LEFT JOIN (SELECT guild_id, COUNT(*) AS member_cnt FROM guild_member GROUP BY guild_id) m "
            + "ON m.guild_id=g.id"
        : "";
    String countCol = hasMembers ? "COALESCE(m.member_cnt, 0)" : "0";
    return "SELECT g.id, g.guild_id, g.level, COALESCE(g.notice_writer, '') AS notice_writer, "
        + "COALESCE(c.rating_point, 0) AS rating_point, COALESCE(c.war_point, 0) AS war_point, "
        + countCol + " AS member_cnt "
        + "FROM game_guild g "
        + "LEFT JOIN guild_comp_entry c ON c.guild_id=g.id AND c.season_key=?"
        + countJoin;
  }

  private static List<GuildCompRankRow> queryProdGuildCompLeaderboard(
      Connection conn, String seasonKey, int limit) throws SQLException {
    boolean hasMembers = PvpMatchService.hasTable(conn, "guild_member");
    String sql = buildProdGuildCompBaseSql(hasMembers)
        + " ORDER BY rating_point DESC, war_point DESC, g.id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setInt(2, limit);
      return OrderedResults.read(ps, (row, rank) -> new GuildCompRankRow(
          new GuildRankEntry(rank, row.getInt(1), row.getString(2), row.getInt(3),
              row.getString(4), row.getLong(5), row.getInt(7)),
          row.getLong(6)));
    }
  }

  private static GuildCompRankRow queryProdSelfGuildCompRank(
      Connection conn, int characterId, String seasonKey) throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")) {
      return null;
    }
    Integer guildId = loadCharacterGuildId(conn, characterId);
    if (guildId == null) {
      return null;
    }
    String baseSql = buildProdGuildCompBaseSql(true);
    String sql = "SELECT rank_num, id, guild_id, level, notice_writer, rating_point, war_point, member_cnt FROM ("
        + "SELECT ROW_NUMBER() OVER (ORDER BY rating_point DESC, war_point DESC, id ASC) AS rank_num, "
        + "id, guild_id, level, notice_writer, rating_point, war_point, member_cnt FROM (" + baseSql + ")"
        + ") WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setInt(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        GuildRankEntry entry = new GuildRankEntry(rs.getInt(1), rs.getInt(2), rs.getString(3),
            rs.getInt(4), rs.getString(5), rs.getLong(6), rs.getInt(8));
        return new GuildCompRankRow(entry, rs.getLong(7));
      }
    }
  }

  private static String buildProdGuildBossBaseSql(boolean hasMembers, boolean hasSpawn) {
    String spawnJoin = hasSpawn ? " LEFT JOIN guild_boss_spawn bs ON bs.guild_id=g.id" : "";
    String spawnCol = hasSpawn ? "COALESCE(bs.stage_level, 0)" : "0";
    String countJoin = hasMembers
        ? " LEFT JOIN (SELECT guild_id, COUNT(*) AS member_cnt FROM guild_member GROUP BY guild_id) m "
            + "ON m.guild_id=g.id"
        : "";
    String countCol = hasMembers ? "COALESCE(m.member_cnt, 0)" : "0";
    return "SELECT g.id, g.guild_id, g.level, COALESCE(g.notice_writer, '') AS notice_writer, "
        + "COALESCE(bp.total_score, 0) AS total_score, COALESCE(bp.max_stage, 0) AS max_stage, "
        + spawnCol + " AS spawn_stage, " + countCol + " AS member_cnt "
        + "FROM game_guild g "
        + "LEFT JOIN (SELECT guild_id, COALESCE(SUM(boss_point), 0) AS total_score, "
        + "COALESCE(MAX(highest_cleared_stage_level), 0) AS max_stage "
        + "FROM guild_boss_member_progress GROUP BY guild_id) bp ON bp.guild_id=g.id"
        + spawnJoin + countJoin;
  }

  private static List<GuildRankEntry> queryProdGuildBossLeaderboard(
      Connection conn, int limit) throws SQLException {
    boolean hasMembers = PvpMatchService.hasTable(conn, "guild_member");
    boolean hasSpawn = PvpMatchService.hasTable(conn, "guild_boss_spawn");
    String sql = buildProdGuildBossBaseSql(hasMembers, hasSpawn)
        + " ORDER BY total_score DESC, max_stage DESC, spawn_stage DESC, g.level DESC, g.id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, limit);
      return OrderedResults.read(ps, (row, rank) -> new GuildRankEntry(rank,
          row.getInt(1), row.getString(2), row.getInt(3), row.getString(4), row.getLong(5), row.getInt(8)));
    }
  }

  private static GuildRankEntry queryProdSelfGuildBossRank(
      Connection conn, int characterId) throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")) {
      return null;
    }
    Integer guildId = loadCharacterGuildId(conn, characterId);
    if (guildId == null) {
      return null;
    }
    boolean hasSpawn = PvpMatchService.hasTable(conn, "guild_boss_spawn");
    String baseSql = buildProdGuildBossBaseSql(true, hasSpawn);
    String sql = "SELECT rank_num, id, guild_id, level, notice_writer, total_score, member_cnt FROM ("
        + "SELECT ROW_NUMBER() OVER (ORDER BY total_score DESC, max_stage DESC, spawn_stage DESC, level DESC, id ASC) AS rank_num, "
        + "id, guild_id, level, notice_writer, total_score, member_cnt FROM (" + baseSql + ")"
        + ") WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new GuildRankEntry(rs.getInt(1), rs.getInt(2), rs.getString(3),
            rs.getInt(4), rs.getString(5), rs.getLong(6), rs.getInt(7));
      }
    }
  }

  private static GuildCompSnapshot queryGuildCompetitionSnapshot(
      Connection conn, int characterId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_guild")) {
      return new GuildCompSnapshot(0L, List.of(), null);
    }
    long totalCount = queryGuildTotal(conn);
    if (totalCount <= 0L) {
      return new GuildCompSnapshot(0L, List.of(), null);
    }
    String activeSeason = resolveActiveGuildCompSeason(conn);
    if (activeSeason != null) {
      List<GuildCompRankRow> topGuilds = queryProdGuildCompLeaderboard(conn, activeSeason, 100);
      GuildCompRankRow selfGuild = queryProdSelfGuildCompRank(conn, characterId, activeSeason);
      return new GuildCompSnapshot(totalCount, topGuilds, selfGuild);
    }
    List<GuildRankEntry> legacyTop =
        queryLegacyGuildLeaderboard(conn, MODE_GUILD_COMPETITION, DEFAULT_SEASON_KEY, 100);
    GuildRankEntry legacySelf =
        querySelfGuildRank(conn, characterId, MODE_GUILD_COMPETITION, DEFAULT_SEASON_KEY);
    Map<Integer, Long> warPoints = queryGuildWarPoints(conn, DEFAULT_SEASON_KEY);
    List<GuildCompRankRow> topRows = new ArrayList<>(legacyTop.size());
    for (GuildRankEntry entry : legacyTop) {
      topRows.add(new GuildCompRankRow(entry, warPoints.getOrDefault(entry.guildId(), 0L)));
    }
    GuildCompRankRow selfRow = legacySelf == null
        ? null
        : new GuildCompRankRow(legacySelf, warPoints.getOrDefault(legacySelf.guildId(), 0L));
    return new GuildCompSnapshot(totalCount, topRows, selfRow);
  }

  private static void fillGuildCompetitionOverrides(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    GuildCompSnapshot snapshot = withReadSnapshot(
        dao,
        "Failed to query guild competition overrides",
        conn -> queryGuildCompetitionSnapshot(conn, characterId));
    List<byte[]> infoItems = new ArrayList<>(snapshot.topGuilds().size());
    for (GuildCompRankRow row : snapshot.topGuilds()) {
      infoItems.add(encodeGuildCompetitionEntry(row.entry(), row.warPoint()));
    }
    GuildCompRankRow selfRow = snapshot.selfGuild();
    GuildRankEntry selfGuild = selfRow == null ? null : selfRow.entry();
    long selfWarPoint = selfRow == null ? 0L : selfRow.warPoint();
    overrides.put("Result", 0);
    overrides.put("Infos", ContainerPayload.arrayOf(infoItems, GUILD_COMP_RANK_ELEM_TYPE16));
    overrides.put("RankListCount", (long) infoItems.size());
    overrides.put("TotalCount", snapshot.totalCount());
    overrides.put("Rank", selfGuild == null ? 0L : (long) selfGuild.rank());
    overrides.put("GuildLevel", selfGuild == null ? 0L : (long) selfGuild.guildLevel());
    overrides.put("GuildName", selfGuild == null ? "" : selfGuild.guildName());
    overrides.put("GuildMasterName", selfGuild == null ? "" : selfGuild.masterName());
    overrides.put("RatingPoint", selfGuild == null ? 0L : selfGuild.totalScore());
    overrides.put("WarPoint", selfWarPoint);
  }

  private static GuildBossSnapshot queryGuildBossSnapshot(
      Connection conn, int characterId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_guild")) {
      return new GuildBossSnapshot(0L, List.of(), null, List.of());
    }
    long totalCount = queryGuildTotal(conn);
    if (totalCount <= 0L) {
      return new GuildBossSnapshot(0L, List.of(), null, List.of());
    }
    boolean useProdBoss = hasGuildBossProgressRows(conn);
    List<GuildRankEntry> topGuilds = useProdBoss
        ? queryProdGuildBossLeaderboard(conn, 100)
        : queryLegacyGuildLeaderboard(conn, MODE_GUILD_BOSS, DEFAULT_SEASON_KEY, 100);
    GuildRankEntry selfGuild = useProdBoss
        ? queryProdSelfGuildBossRank(conn, characterId)
        : querySelfGuildRank(conn, characterId, MODE_GUILD_BOSS, DEFAULT_SEASON_KEY);
    List<GuildBossMemberEntry> memberRanks = List.of();
    if (selfGuild != null) {
      memberRanks = useProdBoss
          ? queryProdGuildBossMemberRanks(conn, selfGuild.guildId(), 100)
          : queryGuildBossMemberRanks(conn, selfGuild.guildId(), DEFAULT_SEASON_KEY, 100);
    }
    return new GuildBossSnapshot(totalCount, topGuilds, selfGuild, memberRanks);
  }

  private static void fillGuildBossOverrides(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    GuildBossSnapshot snapshot = withReadSnapshot(
        dao,
        "Failed to query guild boss overrides",
        conn -> queryGuildBossSnapshot(conn, characterId));
    List<byte[]> guildItems = new ArrayList<>(snapshot.topGuilds().size());
    for (GuildRankEntry entry : snapshot.topGuilds()) {
      guildItems.add(encodeGuildBossGuildEntry(entry));
    }
    List<byte[]> memberItems = new ArrayList<>(snapshot.memberRanks().size());
    for (GuildBossMemberEntry entry : snapshot.memberRanks()) {
      memberItems.add(encodeGuildBossMemberEntry(entry));
    }
    GuildRankEntry selfGuild = snapshot.selfGuild();
    overrides.put("Result", 0);
    overrides.put("GuildRanks", ContainerPayload.arrayOf(guildItems, GUILD_BOSS_GUILD_RANK_ELEM_TYPE16));
    overrides.put("MemberRanks", ContainerPayload.arrayOf(memberItems, GUILD_BOSS_MEMBER_RANK_ELEM_TYPE16));
    overrides.put("TotalCount", snapshot.totalCount());
    overrides.put("Rank", selfGuild == null ? 0L : (long) selfGuild.rank());
    overrides.put("RatingPoint", selfGuild == null ? 0L : selfGuild.totalScore());
  }

  private static void fillChaosTowerOverrides(
      P12WaveStateDao dao, int characterId, int opcode, Map<String, Object> overrides) {
    int pageSize = opcode == OP_CHAOS_TOP100 ? 100 : 1;
    StageRankingStore.StageRankPage page = StageRankingStore.queryPage(
        dao, StageRankingStore.BOARD_CHAOS_TOWER, characterId, 1, pageSize);
    List<byte[]> items = new ArrayList<>();
    if (opcode == OP_CHAOS_TOP100) {
      for (StageRankingStore.StageRankEntry entry : page.entries()) {
        items.add(StageRankingStore.encodeChaosTowerEntry(entry));
      }
      overrides.put("Ranks", ContainerPayload.arrayOf(items, StageRankingStore.CHAOS_TOWER_RANK_ELEM_TYPE16));
    } else {
      if (page.targetEntry() != null) {
        items.add(StageRankingStore.encodeChaosTowerEntry(page.targetEntry()));
      }
      overrides.put("Rank", ContainerPayload.arrayOf(items, StageRankingStore.CHAOS_TOWER_RANK_ELEM_TYPE16));
    }
    overrides.put("Result", 0);
  }

  private static void fillVipOverrides(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    List<VipRankEntry> topEntries = List.of();
    VipRankEntry mine = null;
    try (Connection conn = dao.database().open()) {
      if (PvpMatchService.hasTable(conn, "rank_vip_cash_record")) {
        topEntries = queryVipLeaderboard(conn, 100);
        mine = querySelfVipRank(conn, characterId);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query VIP rank overrides", failure);
    }
    List<byte[]> topItems = new ArrayList<>(topEntries.size());
    for (VipRankEntry entry : topEntries) {
      topItems.add(encodeVipRankEntry(entry));
    }
    long requestTime = toDateTimeTicks(System.currentTimeMillis());
    overrides.put("Result", 0);
    overrides.put("TopRanks", ContainerPayload.arrayOf(topItems, VIP_RANK_ELEM_TYPE16));
    overrides.put("RankNumber", mine == null ? 0L : (long) mine.rank());
    overrides.put("PlayerName", mine == null ? "" : mine.playerName());
    overrides.put("UseCashAmount", mine == null ? 0L : mine.useCashAmount());
    overrides.put("RequestTime", requestTime);
  }

  private static Map<Integer, Long> queryGuildWarPoints(Connection conn, String seasonKey)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "p12_guild_competition")
        || !PvpMatchService.hasTable(conn, "guild_member")) {
      return Map.of();
    }
    boolean hasSeason = TradeModels.columnExists(conn, "p12_guild_competition", "season_key");
    String seasonClause = hasSeason ? " AND c.season_key=?" : "";
    String sql = "SELECT gm.guild_id, COALESCE(SUM(c.score), 0) "
        + "FROM guild_member gm JOIN p12_guild_competition c ON c.character_id=gm.character_id "
        + "WHERE c.mode=?" + seasonClause + " GROUP BY gm.guild_id";
    Map<Integer, Long> points = new HashMap<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, MODE_GUILD_WAR_POINT);
      if (hasSeason) {
        ps.setString(2, seasonKey);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          points.put(rs.getInt(1), rs.getLong(2));
        }
      }
    }
    return points;
  }

  private static List<GuildBossMemberEntry> queryProdGuildBossMemberRanks(
      Connection conn, int guildId, int limit) throws SQLException {
    if (guildId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")) {
      return List.of();
    }
    boolean hasChars = PvpMatchService.hasTable(conn, "game_character")
        && TradeModels.columnExists(conn, "game_character", "name");
    String nameCol = hasChars ? "COALESCE(ch.name, '')" : "''";
    String charJoin = hasChars ? " LEFT JOIN game_character ch ON ch.id=gm.character_id" : "";
    String sql = "SELECT gm.character_id, " + nameCol + ", COALESCE(bp.boss_point, 0) AS score, "
        + "COALESCE(bp.highest_cleared_stage_level, 0) AS stage_cleared "
        + "FROM guild_member gm" + charJoin
        + " LEFT JOIN guild_boss_member_progress bp "
        + "ON bp.guild_id=gm.guild_id AND bp.character_id=gm.character_id "
        + "WHERE gm.guild_id=? ORDER BY score DESC, stage_cleared DESC, gm.character_id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, Math.min(100, limit));
      return OrderedResults.read(ps, (row, rank) -> new GuildBossMemberEntry(
          rank, row.getInt(1), row.getString(2), row.getLong(3), row.getInt(4)));
    }
  }

  private static List<GuildBossMemberEntry> queryGuildBossMemberRanks(
      Connection conn, int guildId, String seasonKey, int limit) throws SQLException {
    if (guildId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")) {
      return List.of();
    }
    boolean hasComp = PvpMatchService.hasTable(conn, "p12_guild_competition");
    boolean hasSeason = hasComp && TradeModels.columnExists(conn, "p12_guild_competition", "season_key");
    boolean hasChars = PvpMatchService.hasTable(conn, "game_character")
        && TradeModels.columnExists(conn, "game_character", "name");
    String nameCol = hasChars ? "COALESCE(ch.name, '')" : "''";
    String charJoin = hasChars ? " LEFT JOIN game_character ch ON ch.id=gm.character_id" : "";
    String scoreCol = hasComp ? "COALESCE(c.score, 0)" : "0";
    String stageCol = hasComp ? "COALESCE(c.stage_cleared, 0)" : "0";
    String seasonClause = hasSeason ? " AND c.season_key=?" : "";
    String compJoin = hasComp
        ? " LEFT JOIN p12_guild_competition c ON c.character_id=gm.character_id AND c.mode=?"
            + seasonClause
        : "";
    String sql = "SELECT gm.character_id, " + nameCol + ", " + scoreCol + " AS score, "
        + stageCol + " AS stage_cleared FROM guild_member gm" + charJoin + compJoin
        + " WHERE gm.guild_id=? ORDER BY score DESC, stage_cleared DESC, gm.character_id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      if (hasComp) {
        ps.setString(idx++, MODE_GUILD_BOSS);
        if (hasSeason) {
          ps.setString(idx++, seasonKey);
        }
      }
      ps.setInt(idx++, guildId);
      ps.setInt(idx, Math.min(100, limit));
      return OrderedResults.read(ps, (row, rank) -> new GuildBossMemberEntry(
          rank, row.getInt(1), row.getString(2), row.getLong(3), row.getInt(4)));
    }
  }

  private static byte[] encodeGuildCompetitionEntry(GuildRankEntry entry, long warPoint) {
    return new PacketWriter()
        .u32(entry.rank())
        .u32(entry.guildLevel())
        .bytes(RoleListBuilder.wstr(entry.guildName()))
        .bytes(RoleListBuilder.wstr(entry.masterName()))
        .u32(entry.totalScore())
        .u32(warPoint)
        .toByteArray();
  }

  private static byte[] encodeGuildBossGuildEntry(GuildRankEntry entry) {
    return new PacketWriter()
        .u32(entry.rank())
        .u32(entry.guildLevel())
        .bytes(RoleListBuilder.wstr(entry.guildName()))
        .bytes(RoleListBuilder.wstr(entry.masterName()))
        .u64(entry.totalScore())
        .u32(entry.memberCount())
        .toByteArray();
  }

  private static byte[] encodeGuildBossMemberEntry(GuildBossMemberEntry entry) {
    return new PacketWriter()
        .u32(entry.rank())
        .u64(entry.characterId())
        .bytes(RoleListBuilder.wstr(entry.playerName()))
        .u64(entry.score())
        .u32(entry.stageCleared())
        .toByteArray();
  }

  private static byte[] encodeVipRankEntry(VipRankEntry entry) {
    return new PacketWriter()
        .u32(entry.rank())
        .bytes(RoleListBuilder.wstr(entry.playerName()))
        .u32(entry.useCashAmount())
        .toByteArray();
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
      long pageIndex = Math.min((long) requestedPage, pageCount);
      if (selfPage) {
        int myRank = queryWbIndividualRank(conn, inst.instanceId(), characterId);
        if (myRank <= 0) {
          overrides.put("PageCount", pageCount);
          overrides.put("TotalCount", total);
          return;
        }
        pageIndex = Math.min(((myRank - 1L) / pageSize) + 1L, pageCount);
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
    int requestedPage = Math.max(1, readOptionalU32(body, 0, 1));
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
      int pageIndex = (int) Math.min((long) requestedPage, pageCount);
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
    WorldBossCatalog catalog = WorldBossRankRoutes.loadConfiguredCatalog().orElse(null);
    if (catalog == null || !catalog.enabled()) {
      overrides.put("Result", WorldBossQueries.ERR_CATALOG_UNAVAILABLE);
      return;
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
          WorldBossQueries.claimReward(dao.database(), inst.instanceId(), characterId, catalog, now);
      if (claim.claimed()) {
        overrides.put("Result", 0);
      } else if ("catalog_unavailable".equals(claim.reason())) {
        overrides.put("Result", WorldBossQueries.ERR_CATALOG_UNAVAILABLE);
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

  public static long resolveKirenosRewardGold(int rank) {
    if (rank <= 0) {
      return 0L;
    }
    if (rank == 1) {
      return KIRENOS_REWARD_GOLD_RANK_1;
    }
    if (rank <= 3) {
      return KIRENOS_REWARD_GOLD_TOP_3;
    }
    if (rank <= 10) {
      return KIRENOS_REWARD_GOLD_TOP_10;
    }
    if (rank <= 100) {
      return KIRENOS_REWARD_GOLD_TOP_100;
    }
    return KIRENOS_REWARD_GOLD_PARTICIPATION;
  }
  private static final String KIRENOS_REWARD_TIERS_SETTING_KEY = "kirenos_rank_reward_tiers";
  private static final int KIRENOS_RESULT_OK = 0;
  private static final int KIRENOS_RESULT_UNRANKED = 3;
  private static final int KIRENOS_RESULT_ALREADY_CLAIMED = 4;
  private static final int KIRENOS_RESULT_INVENTORY_FULL = 5;
  private static final int KIRENOS_RESULT_GOLD_FAILED = 6;
  private static final int KIRENOS_RESULT_REWARD_INVALID = 7;
  private static final String REJECT_KIRENOS_INVENTORY_FULL = "KIRENOS_INVENTORY_FULL";
  private static final String REJECT_KIRENOS_GOLD_FAILED = "KIRENOS_GOLD_FAILED";
  private static final String REJECT_KIRENOS_REWARD_INVALID = "KIRENOS_REWARD_INVALID";

  private record KirenosRewardSpec(long gold, Map<String, Integer> items) {}

  private record KirenosRewardTier(int minRank, int maxRank, KirenosRewardSpec reward) {}

  private record KirenosClaimOutcome(
      String seasonKey, int resultCode, int rank, long grantedGold,
      List<FeatureDb.InventoryChange> grantedItems) {}

  private static final List<KirenosRewardTier> DEFAULT_KIRENOS_REWARD_TIERS = List.of(
      new KirenosRewardTier(1, 10, new KirenosRewardSpec(500_000L, Map.of())),
      new KirenosRewardTier(11, 50, new KirenosRewardSpec(300_000L, Map.of())),
      new KirenosRewardTier(51, 100, new KirenosRewardSpec(150_000L, Map.of())),
      new KirenosRewardTier(101, Integer.MAX_VALUE, new KirenosRewardSpec(50_000L, Map.of())));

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
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_dps_record")) {
        return;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to validate kirenos reward eligibility", failure);
    }
    KirenosClaimOutcome outcome = claimKirenosRewardAtomic(dao, requestedSeason, characterId);
    overrides.put("Result", outcome.resultCode());
    if (outcome.resultCode() == KIRENOS_RESULT_OK) {
      if (outcome.grantedGold() > 0L) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
      if (!outcome.grantedItems().isEmpty()) {
        overrides.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, outcome.grantedItems());
      }
    }
    log.info(
        "[kirenos-reward] season={} characterId={} rank={} result={} gold={} itemChanges={}",
        outcome.seasonKey(), characterId, outcome.rank(), outcome.resultCode(),
        outcome.grantedGold(), outcome.grantedItems().size());
  }

  private static KirenosClaimOutcome claimKirenosRewardAtomic(
      P12WaveStateDao dao, String requestedSeason, int characterId) {
    String[] resolvedSeason = {requestedSeason};
    int[] resolvedRank = {0};
    try {
      return dao.runAtomic(true, conn -> {
        if (!PvpMatchService.hasTable(conn, "rank_dps_record")) {
          return new KirenosClaimOutcome(null, 1, 0, 0L, List.of());
        }
        String targetSeason =
            requestedSeason != null ? requestedSeason : queryLatestArchivedSeason(conn);
        resolvedSeason[0] = targetSeason;
        if (targetSeason == null || !isValidArchivedSeasonKey(targetSeason)) {
          return new KirenosClaimOutcome(targetSeason, 2, 0, 0L, List.of());
        }
        int rank = queryArchivedKirenosRank(conn, targetSeason, characterId);
        resolvedRank[0] = rank;
        if (rank <= 0) {
          return new KirenosClaimOutcome(targetSeason, KIRENOS_RESULT_UNRANKED, 0, 0L, List.of());
        }
        ensureKirenosClaimSchema(conn);
        KirenosRewardSpec reward = resolveKirenosReward(conn, rank);
        if (reward == null) {
          return new KirenosClaimOutcome(
              targetSeason, KIRENOS_RESULT_REWARD_INVALID, rank, 0L, List.of());
        }
        if (!insertKirenosClaimReceipt(conn, targetSeason, characterId, rank)) {
          return new KirenosClaimOutcome(
              targetSeason, KIRENOS_RESULT_ALREADY_CLAIMED, rank, 0L, List.of());
        }
        List<FeatureDb.InventoryChange> grantedItems = grantKirenosReward(conn, characterId, reward);
        return new KirenosClaimOutcome(
            targetSeason, KIRENOS_RESULT_OK, rank, reward.gold(), grantedItems);
      });
    } catch (P12WaveStateDao.BusinessRejectionException rejected) {
      int code = mapKirenosRejectionCode(rejected.getMessage());
      return new KirenosClaimOutcome(resolvedSeason[0], code, resolvedRank[0], 0L, List.of());
    }
  }

  private static void ensureKirenosClaimSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(KIRENOS_CLAIM_DDL);
      stmt.execute(KIRENOS_CLAIM_RANK_UNIQUE_INDEX_DDL);
    }
  }

  private static boolean hasCharacterWalletRow(Connection conn, int characterId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      return false;
    }
    String sql = "SELECT 1 FROM game_character WHERE id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean insertKirenosClaimReceipt(
      Connection conn, String seasonKey, int characterId, int rank) throws SQLException {
    String sql = "INSERT OR IGNORE INTO rank_kirenos_reward_claim("
        + "season_key, character_id, claimed_rank, claimed_at) VALUES(?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setInt(2, characterId);
      ps.setInt(3, rank);
      ps.setLong(4, System.currentTimeMillis());
      return ps.executeUpdate() == 1;
    }
  }

  private static List<FeatureDb.InventoryChange> grantKirenosReward(
      Connection conn, int characterId, KirenosRewardSpec reward) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      throw new P12WaveStateDao.BusinessRejectionException(REJECT_KIRENOS_GOLD_FAILED);
    }
    if (reward.gold() > 0L) {
      String sql = "UPDATE game_character SET gold=gold+? "
          + "WHERE id=? AND delete_at IS NULL AND gold+?<=2147483647";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, reward.gold());
        ps.setInt(2, characterId);
        ps.setLong(3, reward.gold());
        if (ps.executeUpdate() != 1) {
          throw new P12WaveStateDao.BusinessRejectionException(REJECT_KIRENOS_GOLD_FAILED);
        }
      }
    } else {
      requireActiveCharacter(conn, characterId);
    }
    if (reward.items().isEmpty()) {
      return List.of();
    }
    List<FeatureDb.InventoryChange> granted = new ArrayList<>();
    for (Map.Entry<String, Integer> entry : reward.items().entrySet()) {
      granted.addAll(grantKirenosItem(conn, characterId, entry.getKey(), entry.getValue()));
    }
    return List.copyOf(granted);
  }

  private static void requireActiveCharacter(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new P12WaveStateDao.BusinessRejectionException(REJECT_KIRENOS_GOLD_FAILED);
        }
      }
    }
  }

  private static List<FeatureDb.InventoryChange> grantKirenosItem(
      Connection conn, int characterId, String itemId, int count) throws SQLException {
    try {
      return RewardInventory.give(conn, characterId, itemId, count);
    } catch (RewardInventory.Full full) {
      throw new P12WaveStateDao.BusinessRejectionException(REJECT_KIRENOS_INVENTORY_FULL);
    } catch (IllegalArgumentException invalid) {
      throw new P12WaveStateDao.BusinessRejectionException(REJECT_KIRENOS_REWARD_INVALID);
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception failure) {
      throw new SQLException("kirenos_reward_item_grant_failed", failure);
    }
  }

  private static int mapKirenosRejectionCode(String reason) {
    if (REJECT_KIRENOS_INVENTORY_FULL.equals(reason)) {
      return KIRENOS_RESULT_INVENTORY_FULL;
    }
    if (REJECT_KIRENOS_GOLD_FAILED.equals(reason)) {
      return KIRENOS_RESULT_GOLD_FAILED;
    }
    return KIRENOS_RESULT_REWARD_INVALID;
  }

  private static KirenosRewardSpec resolveKirenosReward(Connection conn, int rank)
      throws SQLException {
    String raw = readGameplaySetting(conn, KIRENOS_REWARD_TIERS_SETTING_KEY);
    List<KirenosRewardTier> tiers = DEFAULT_KIRENOS_REWARD_TIERS;
    if (raw != null && !raw.isBlank()) {
      List<KirenosRewardTier> parsed = parseKirenosRewardTiers(raw);
      if (parsed == null) {
        log.warn("[kirenos-reward] invalid gameplay_setting '{}', falling back to defaults",
            KIRENOS_REWARD_TIERS_SETTING_KEY);
      } else {
        tiers = parsed;
      }
    }
    for (KirenosRewardTier tier : tiers) {
      if (rank >= tier.minRank() && rank <= tier.maxRank()) {
        return tier.reward();
      }
    }
    return null;
  }

  private static String readGameplaySetting(Connection conn, String key) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "gameplay_setting")) {
      return null;
    }
    String sql = "SELECT value FROM gameplay_setting WHERE key=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static List<KirenosRewardTier> parseKirenosRewardTiers(String raw) {
    List<KirenosRewardTier> tiers = new ArrayList<>();
    for (String segment : raw.split(";")) {
      String trimmed = segment.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      int eq = trimmed.indexOf('=');
      if (eq <= 0 || eq >= trimmed.length() - 1) {
        return null;
      }
      int[] range = parseRankRange(trimmed.substring(0, eq).trim());
      KirenosRewardSpec spec = parseKirenosRewardSpec(trimmed.substring(eq + 1).trim());
      if (range == null || spec == null) {
        return null;
      }
      tiers.add(new KirenosRewardTier(range[0], range[1], spec));
    }
    return tiers.isEmpty() ? null : tiers;
  }

  private static int[] parseRankRange(String rangeText) {
    try {
      if (rangeText.endsWith("+")) {
        int min = Integer.parseInt(rangeText.substring(0, rangeText.length() - 1).trim());
        return min > 0 ? new int[] {min, Integer.MAX_VALUE} : null;
      }
      int dash = rangeText.indexOf('-');
      if (dash < 0) {
        int exact = Integer.parseInt(rangeText);
        return exact > 0 ? new int[] {exact, exact} : null;
      }
      int min = Integer.parseInt(rangeText.substring(0, dash).trim());
      String maxText = rangeText.substring(dash + 1).trim();
      int max = "*".equals(maxText) ? Integer.MAX_VALUE : Integer.parseInt(maxText);
      return (min > 0 && max >= min) ? new int[] {min, max} : null;
    } catch (NumberFormatException invalid) {
      return null;
    }
  }

  private static KirenosRewardSpec parseKirenosRewardSpec(String specText) {
    long[] gold = {0L};
    Map<String, Integer> items = new LinkedHashMap<>();
    for (String token : specText.split(",")) {
      if (!applyKirenosRewardToken(token.trim(), gold, items)) {
        return null;
      }
    }
    if (gold[0] == 0L && items.isEmpty()) {
      return null;
    }
    return new KirenosRewardSpec(gold[0], Map.copyOf(items));
  }

  private static boolean applyKirenosRewardToken(
      String token, long[] gold, Map<String, Integer> items) {
    String[] parts = token.split(":");
    if (parts.length < 2) {
      return false;
    }
    String kind = parts[0].trim();
    try {
      if ("gold".equals(kind) && parts.length == 2) {
        long amount = Long.parseLong(parts[1].trim());
        if (amount <= 0L || amount > Integer.MAX_VALUE) {
          return false;
        }
        long next = Math.addExact(gold[0], amount);
        if (next > Integer.MAX_VALUE) {
          return false;
        }
        gold[0] = next;
        return true;
      }
      if ("item".equals(kind) && (parts.length == 2 || parts.length == 3)) {
        String itemId = parts[1].trim();
        int count = parts.length == 3 ? Integer.parseInt(parts[2].trim()) : 1;
        if (itemId.isEmpty() || count <= 0) {
          return false;
        }
        items.merge(itemId, count, Math::addExact);
        return true;
      }
      return false;
    } catch (NumberFormatException | ArithmeticException invalid) {
      return false;
    }
  }

  private static String queryLatestArchivedSeason(Connection conn) throws SQLException {
    String sql = PvpMatchService.hasTable(conn, "rank_season_seal")
        ? "SELECT r.season_key FROM rank_dps_record r "
            + "LEFT JOIN rank_season_seal s ON s.season_key = r.season_key "
            + "WHERE r.stage_group_id=? AND r.season_key <> 'CURRENT' "
            + "AND r.season_key <> '' AND r.dps > 0 "
            + "GROUP BY r.season_key "
            + "ORDER BY COALESCE(MAX(s.sealed_at), 0) DESC, MAX(r.updated_at) DESC, "
            + "r.season_key DESC LIMIT 1"
        : "SELECT season_key FROM rank_dps_record "
            + "WHERE stage_group_id=? AND season_key <> 'CURRENT' "
            + "AND season_key <> '' AND dps > 0 "
            + "GROUP BY season_key ORDER BY MAX(updated_at) DESC, season_key DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, STAGE_GROUP_KIRENOS);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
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
        + "FROM rank_dps_record r "
        + "WHERE r.stage_group_id=? AND r.season_key=? AND r.character_id=? AND r.dps>0 "
        + "LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, STAGE_GROUP_KIRENOS);
      ps.setString(2, seasonKey);
      ps.setInt(3, characterId);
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
    boolean hasGuilds = PvpMatchService.hasTable(conn, "game_guild");
    String guildExpr = hasMembers ? "COALESCE(gm.guild_id, d.guild_id)" : "d.guild_id";
    String joinClause = (hasMembers ? "LEFT JOIN guild_member gm ON gm.character_id=d.character_id " : "")
        + (hasGuilds ? "LEFT JOIN game_guild g ON g.id=" + guildExpr : "");
    String nameExpr = hasGuilds ? "COALESCE(g.guild_id, '')" : "''";
    String levelExpr = hasGuilds ? "COALESCE(g.level, 0)" : "0";
    String sql = "SELECT " + guildExpr + " AS gid, " + nameExpr + ", " + levelExpr + ", "
        + "SUM(d.total_damage) AS total_damage, COUNT(DISTINCT d.character_id) AS member_cnt "
        + "FROM wb_damage_log d " + joinClause + " "
        + "WHERE d.instance_id=? AND d.total_damage>0 AND " + guildExpr + ">0 "
        + "GROUP BY gid, " + nameExpr + ", " + levelExpr + " "
        + "ORDER BY total_damage DESC, MIN(d.updated_at) ASC, gid ASC";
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