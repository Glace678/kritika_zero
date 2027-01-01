// 【模块职责】保留 22 种榜单和 4 种关卡排行的外部入口、操作码及返回类型。
// 【上游入口与下游输出】现有客户端和服务从此分发到对应榜单。
// 【线程模型与不变量】公开方法与内部记录的二进制签名保持不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】结算结果和世界 Boss 领奖始终转给 WorldBossQueries，不恢复旧分支。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RankingPersistenceService {
  static final Logger log = LoggerFactory.getLogger(RankingPersistenceService.class);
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
  private static final long DOTNET_EPOCH_OFFSET_MILLIS = 62_135_596_800_000L;
  private static final long TICKS_PER_MILLI = 10_000L;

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

  // 骑士团赛季归档名次默认分档金币奖励（无外部配表前的单一权威入口）
  public static final long KIRENOS_REWARD_GOLD_RANK_1 = 500_000L;
  public static final long KIRENOS_REWARD_GOLD_TOP_3 = 300_000L;
  public static final long KIRENOS_REWARD_GOLD_TOP_10 = 150_000L;
  public static final long KIRENOS_REWARD_GOLD_TOP_100 = 80_000L;
  public static final long KIRENOS_REWARD_GOLD_PARTICIPATION = 30_000L;

  static final String KIRENOS_CLAIM_DDL =
      "CREATE TABLE IF NOT EXISTS rank_kirenos_reward_claim ("
          + "season_key TEXT NOT NULL, character_id INTEGER NOT NULL, "
          + "claimed_rank INTEGER NOT NULL, claimed_at INTEGER NOT NULL, "
          + "PRIMARY KEY (season_key, character_id))";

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
    KIRENOS_CLAIM_DDL,
    "CREATE TABLE IF NOT EXISTS rank_vip_cash_record ("
        + "character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL DEFAULT '', "
        + "use_cash_amount INTEGER NOT NULL DEFAULT 0 CHECK(use_cash_amount >= 0), "
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS rank_vip_cash_tx ("
        + "tx_key TEXT PRIMARY KEY, character_id INTEGER NOT NULL, "
        + "delta_amount INTEGER NOT NULL CHECK(delta_amount > 0), created_at INTEGER NOT NULL)"
  };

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
    RankScoreWrites.recordDps(
        dao, characterId, playerName, classType, level,
        stageGroupId, guildName, dps, clearTimeMs, overcome);
  }

  public static void recordCombatPower(
      P12WaveStateDao dao, int characterId, String playerName, int classType,
      int level, String guildName, long combatPower) {
    RankScoreWrites.recordCombatPower(
        dao, characterId, playerName,
        classType, level, guildName, combatPower);
  }

  public static TopRankerPair queryWeeklyDpsTopRankerPair(Database db) {
    return RankSeasons.queryWeeklyDpsTopRankerPair(db);
  }

  public static List<GuildExpeditionTopRankEntry> queryGuildExpeditionTopRankList(Database db) {
    return RankSeasons.queryGuildExpeditionTopRankList(db);
  }

  public static List<GuildExpeditionTopRankEntry> queryGuildExpeditionTopRankList(
      Database db, int limit) {
    return RankSeasons.queryGuildExpeditionTopRankList(db, limit);
  }

  public static TopRankerPair queryPvpTournamentFinalPlayerPair(Database db) {
    return RankSeasons.queryPvpTournamentFinalPlayerPair(db);
  }

  public static TopRankerPair queryPvpTournamentFinalPlayerPair(Database db, int seasonId) {
    return RankSeasons.queryPvpTournamentFinalPlayerPair(db, seasonId);
  }

  public static boolean recordVipCashUsage(
      P12WaveStateDao dao, int characterId, String playerName, long deltaCashAmount) {
    return VipRankLedger.recordVipCashUsage(dao, characterId, playerName, deltaCashAmount);
  }

  public static boolean recordVipCashUsage(
      P12WaveStateDao dao, int characterId, String playerName, long deltaCashAmount, String txKey) {
    return VipRankLedger.recordVipCashUsage(dao, characterId, playerName, deltaCashAmount, txKey);
  }

  public static List<VipRankEntry> vipCashLeaderboard(P12WaveStateDao dao, int limit) {
    return VipRankLedger.vipCashLeaderboard(dao, limit);
  }

  public static List<DpsRankEntry> dpsLeaderboard(
      P12WaveStateDao dao, String stageGroupId, int limit) {
    return DpsRankStore.dpsLeaderboard(dao, stageGroupId, limit);
  }

  public static List<CombatPowerEntry> combatPowerLeaderboard(P12WaveStateDao dao, int limit) {
    return DpsRankStore.combatPowerLeaderboard(dao, limit);
  }

  public static List<GuildRankEntry> guildLeaderboard(P12WaveStateDao dao, int limit) {
    return GuildCompetitionRankQueries.guildLeaderboard(dao, limit);
  }

  public static List<GuildRankEntry> guildLeaderboard(
      P12WaveStateDao dao, String mode, String seasonKey, int limit) {
    return GuildCompetitionRankQueries.guildLeaderboard(dao, mode, seasonKey, limit);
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
      GuildRankResponses.fillGuildCompetitionOverrides(dao, characterId, overrides);
      return;
    }
    if (op == OP_GUILD_BOSS_RANK) {
      GuildRankResponses.fillGuildBossOverrides(dao, characterId, overrides);
      return;
    }
    if (op == OP_CHAOS_TOP100 || op == OP_CHAOS_MY) {
      DpsRankResponses.fillChaosTowerOverrides(dao, characterId, op, overrides);
      return;
    }
    if (op == OP_VIP_RANK) {
      VipRankLedger.fillVipOverrides(dao, characterId, overrides);
      return;
    }
    if (op == OP_TOP100_DPS || op == OP_MY_DPS) {
      DpsRankResponses.handleNormalDps(dao, characterId, packet, overrides);
      return;
    }
    if (op == OP_TOP100_DPS_STAGE || op == OP_MY_DPS_STAGE) {
      DpsRankResponses.handleStageDps(dao, characterId, packet, overrides);
      return;
    }
    if (op == OP_KIRENOS_TOP100 || op == OP_KIRENOS_MY) {
      DpsRankResponses.handleKirenosDps(dao, characterId, packet, overrides);
      return;
    }
    if (op == OP_PAST_DPS || op == OP_KIRENOS_PAST) {
      DpsRankResponses.handlePastDps(dao, packet, overrides);
      return;
    }
    if (op == OP_WB_INDIV_RANK || op == OP_WB_INDIV_MY) {
      BossRankResponses.fillWorldBossIndividualRank(dao, characterId, op == OP_WB_INDIV_MY, packet.body(), overrides);
      return;
    }
    if (op == OP_WB_GUILD_RANK) {
      BossRankResponses.fillWorldBossGuildRank(dao, packet.body(), overrides);
      return;
    }
    if (op == OP_WB_CONTRIB) {
      BossRankResponses.fillWorldBossContribution(dao, packet.body(), overrides);
      return;
    }
    if (op == OP_MENTOR_TOP100 || op == OP_MENTOR_MY) {
      DpsRankResponses.fillMentorRankOverrides(dao, characterId, op == OP_MENTOR_TOP100, overrides);
      return;
    }
    if (op == OP_KIRENOS_REWARD) {
      KirenosRankRewards.handleKirenosReward(dao, characterId, packet.body(), overrides);
      return;
    }
    fillZeroRankOverrides(overrides);
  }

  /**
   * 冻结当前 CURRENT 赛季 DPS/骑士团记录到指定归档期数（事务原子且幂等，重复调用不覆盖既有快照）。
   */
  public static int archiveCurrentSeason(P12WaveStateDao dao, String archiveSeasonKey) {
    return RankSeasons.archiveCurrentSeason(dao, archiveSeasonKey);
  }

  /**
   * 只读查询已归档期数列表（严格排除 CURRENT），按最近更新时间倒序返回。
   */
  public static List<String> listArchivedSeasons(P12WaveStateDao dao) {
    return RankSeasons.listArchivedSeasons(dao);
  }

  /**
   * 面向战斗上报（P12CombatReports OP_UPDATE_DPS）的公开委托写入入口。
   * 内置合理性阈值校验、每角色最小写入节流与 BETTER_DPS_RUN_SQL 只保留更高纪录。
   */
  public static boolean recordDpsFromCombatReport(
      P12WaveStateDao dao, Session session, int characterId, String stageGroupId,
      long dps, long clearTimeMs, boolean overcome) {
    return RankScoreWrites.recordDpsFromCombatReport(
        dao, session, characterId,
        stageGroupId, dps, clearTimeMs, overcome);
  }

  public static boolean recordDpsFromCombatReport(
      P12WaveStateDao dao, Session session, int characterId, String stageGroupId,
      long dps, long clearTimeMs, boolean overcome, long nowMs, long throttleWindowMs) {
    return RankScoreWrites.recordDpsFromCombatReport(
        dao, session, characterId, stageGroupId,
        dps, clearTimeMs, overcome, nowMs, throttleWindowMs);
  }

  public static void resetCombatReportThrottleForTest() {
    RankScoreWrites.resetCombatReportThrottleForTest();
  }

  public static void handleStageRank(
      P12WaveStateDao dao, int characterId, Session session, int opcode,
      Map<String, Object> overrides) {
    DpsRankResponses.handleStageRank(dao, characterId, session, opcode, overrides);
  }

  public static long toDateTimeTicks(long epochMillis) {
    return epochMillis <= 0L ? 0L : (epochMillis + DOTNET_EPOCH_OFFSET_MILLIS) * TICKS_PER_MILLI;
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
}
