// 【模块职责】管理公会远征进度、Boss 伤害贡献与参与成员钻石精确守恒分配。
// 【上游入口与下游输出】P12SocialService 按 6 个 GuildExpeditionSystem 及相关公会战 opcode 委派至此。
// 【线程模型与不变量】所有只读查询绝不写入或建表；分钻采用最大余数法保证总和严格守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动分钻或结算规则后运行 PhaseEPvpRaidRegression。
package org.jfzr.pvp;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.game.GuildSync;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L072_TreasuryLedgerGuard;
import org.jfzr.session.Session;

public final class GuildExpeditionService {
  public static final int OP_MY_STAGE_RECORDS = 0x1E19;
  public static final int OP_MY_RANK_LIST = 0x2773;
  public static final int OP_MY_RANK_INFO = 0x6E65;
  public static final int OP_CLEAR_INFO = 0x7C2A;
  public static final int OP_STAGE_TOP_RECORDS = 0xD65A;
  public static final int OP_TOP_RANK_LIST = 0xD84B;

  public static final int OP_GUILD_RECEIVE_SIEGE_REWARD = 0x021F;
  public static final int OP_GUILD_COMP_RECORD = 0x0DE3;
  public static final int OP_GUILD_COMP_STAGE_INFO = 0x2C44;
  public static final int OP_GUILD_COMP_BAN_SKILL = 0x3502;
  public static final int OP_GUILD_WITHDRAW_SIEGE = 0x47C9;
  public static final int OP_GUILD_BID_SIEGE = 0x5069;
  public static final int OP_GUILD_STAGE_CLEAR_TOPS = 0x512F;
  public static final int OP_GUILD_GET_SIEGE_ENTRY = 0x5414;
  public static final int OP_GUILD_COMP_APPLY = 0x5FFD;
  public static final int OP_GUILD_STAGE_CLEAR_RANK = 0x7C10;
  public static final int OP_GUILD_CONTRIB_RANK = 0xB263;
  public static final int OP_GUILD_DONATE_SIEGE_POINT = 0xC7BD;
  public static final int OP_GUILD_UPDATE_AUTH = 0xCA1A;
  public static final int OP_GUILD_COMP_MATCH_INFO = 0xCEF5;
  public static final int OP_GUILD_DISTRIBUTE_DIA = 0xDABA;
  public static final int OP_GUILD_COMP_START_STAGE = 0xDE09;
  public static final int OP_GUILD_BAN_SIEGE_SKILLS = 0xE0A1;

  public static final int OP_LEARN_GUILD_SKILL = 0x3C2D;
  public static final int OP_EXTEND_GUILD_SKILL_EXPIRATION = 0x3D31;
  public static final int OP_EXPIRE_GUILD_SKILL = 0x5CBC;
  public static final int OP_RESET_GUILD_SKILL = 0x78E9;
  public static final int OP_CHANGE_GUILD_ID = 0xD288;

  public static final int OP_SUMMON_GUILD_BOSS = 0x12CB;
  public static final int OP_START_BOSS_STAGE = 0x1F32;
  public static final int OP_REWARD_GUILD_BOSS = 0x8C54;
  public static final int OP_GET_GUILD_BOSS_INFOS = 0x9186;
  public static final int OP_IS_BOSS_STAGE_STARTABLE = 0x99F7;
  public static final int OP_GET_GUILD_BOSS_REWARD_INFO = 0xF67E;

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_MY_STAGE_RECORDS, OP_MY_RANK_LIST, OP_MY_RANK_INFO,
      OP_CLEAR_INFO, OP_STAGE_TOP_RECORDS, OP_TOP_RANK_LIST);

  private static final Set<Integer> COMPETITION_OPCODES = Set.of(
      OP_GUILD_COMP_RECORD, OP_GUILD_COMP_STAGE_INFO, OP_GUILD_COMP_BAN_SKILL,
      OP_GUILD_COMP_APPLY, OP_GUILD_COMP_MATCH_INFO, OP_GUILD_COMP_START_STAGE,
      OP_GUILD_STAGE_CLEAR_TOPS, OP_GUILD_STAGE_CLEAR_RANK, OP_GUILD_CONTRIB_RANK);

  private static final Set<Integer> SKILL_LIFECYCLE_OPCODES = Set.of(
      OP_LEARN_GUILD_SKILL, OP_EXTEND_GUILD_SKILL_EXPIRATION,
      OP_EXPIRE_GUILD_SKILL, OP_RESET_GUILD_SKILL, OP_CHANGE_GUILD_ID);

  private static final Set<Integer> GUILD_BOSS_OPCODES = Set.of(
      OP_SUMMON_GUILD_BOSS, OP_START_BOSS_STAGE, OP_REWARD_GUILD_BOSS,
      OP_GET_GUILD_BOSS_INFOS, OP_IS_BOSS_STAGE_STARTABLE, OP_GET_GUILD_BOSS_REWARD_INFO);

  public static final Set<Integer> ADVANCED_GUILD_OPCODES = Set.of(
      OP_LEARN_GUILD_SKILL, OP_EXTEND_GUILD_SKILL_EXPIRATION,
      OP_EXPIRE_GUILD_SKILL, OP_RESET_GUILD_SKILL, OP_CHANGE_GUILD_ID,
      OP_GUILD_DISTRIBUTE_DIA, OP_GUILD_UPDATE_AUTH,
      OP_GUILD_RECEIVE_SIEGE_REWARD, OP_GUILD_WITHDRAW_SIEGE,
      OP_GUILD_BID_SIEGE, OP_GUILD_GET_SIEGE_ENTRY,
      OP_GUILD_DONATE_SIEGE_POINT, OP_GUILD_BAN_SIEGE_SKILLS,
      OP_GUILD_COMP_RECORD, OP_GUILD_COMP_STAGE_INFO, OP_GUILD_COMP_BAN_SKILL,
      OP_GUILD_COMP_APPLY, OP_GUILD_COMP_MATCH_INFO, OP_GUILD_COMP_START_STAGE,
      OP_GUILD_STAGE_CLEAR_TOPS, OP_GUILD_STAGE_CLEAR_RANK, OP_GUILD_CONTRIB_RANK,
      OP_SUMMON_GUILD_BOSS, OP_START_BOSS_STAGE, OP_REWARD_GUILD_BOSS,
      OP_GET_GUILD_BOSS_INFOS, OP_IS_BOSS_STAGE_STARTABLE, OP_GET_GUILD_BOSS_REWARD_INFO);

  public static final int DEFAULT_MIN_SIEGE_GUILD_LEVEL = 3;
  public static final long SIEGE_REWARD_COINS = 100L;
  public static final long DEFAULT_DONATE_GOLD_PER_POINT = 100L;
  public static final int DEFAULT_MAX_WEEKLY_DONATE_POINT = 100_000;
  public static final int DEFAULT_MAX_SIEGE_ZONE_ID = 1_000;
  public static final int DEFAULT_MAX_SIEGE_BID_POINT = 10_000_000;
  private static final int MAX_SINGLE_DONATE_POINT = DEFAULT_MAX_WEEKLY_DONATE_POINT;
  public static final long SIEGE_DONATE_GOLD_PER_POINT = 100L;
  public static final int MAX_WEEKLY_DONATE_POINT = 10_000;
  private static final int MAX_BANNED_SKILLS = 10;
  private static final int SIEGE_AUTHORITY_BIT = 1;
  private static final int NATIVE_TRAILER_BYTES = 3;
  private static final int MAX_NATIVE_PAYLOAD_BYTES = 65526;

  public static final int AUTH_MASK_MASTER = GuildDao.AUTH_MASK_MASTER;
  public static final int AUTH_MASK_MANAGER = GuildDao.AUTH_MASK_MANAGER;
  public static final int AUTH_MASK_NORMAL = GuildDao.AUTH_MASK_NORMAL;
  public static final int AUTH_MASK_ALL = GuildDao.AUTH_MASK_ALL;

  public static final int AUTH_KEY_KICK = 1;
  public static final int AUTH_KEY_NOTICE = 2;
  public static final int AUTH_KEY_PROMOTION = 3;
  public static final int AUTH_KEY_RECRUIT = 4;
  public static final int AUTH_KEY_SIEGE = 5;
  public static final int AUTH_KEY_DISTRIBUTE_DIA = 6;
  public static final int AUTH_KEY_MEMO = 7;

  private static final int[] ORDERED_AUTH_KEYS = {
    AUTH_KEY_KICK, AUTH_KEY_NOTICE, AUTH_KEY_PROMOTION, AUTH_KEY_RECRUIT,
    AUTH_KEY_SIEGE, AUTH_KEY_DISTRIBUTE_DIA, AUTH_KEY_MEMO
  };
  private static final Set<Integer> VALID_AUTH_KEYS = Set.of(
      AUTH_KEY_KICK, AUTH_KEY_NOTICE, AUTH_KEY_PROMOTION, AUTH_KEY_RECRUIT,
      AUTH_KEY_SIEGE, AUTH_KEY_DISTRIBUTE_DIA, AUTH_KEY_MEMO);
  private static final Set<Long> PENDING_AUTHORITY_REFRESH = ConcurrentHashMap.newKeySet();

  private static final int AUTH_MAP_FIELD_TAG = 53856;
  private static final int MAX_AUTH_ENTRIES = 64;

  public static final int MIN_EXPEDITION_GUILD_LEVEL = 2;
  public static final int RANK_INFO_TYPE16 =
      OpcodeHash.hash16("Apple::GuildExpeditionRankInfo");
  public static final int STAGE_RECORD_TYPE16 =
      OpcodeHash.hash16("Apple::GuildExpeditionStageRecord");

  public static final int RESULT_OK = 0;
  public static final int RESULT_NO_GUILD = 1;
  public static final int RESULT_NOVICE_GUILD_FORBIDDEN = 2;
  public static final int RESULT_GUILD_LEVEL_TOO_LOW = 3;
  public static final int RESULT_ALREADY_ACTIVE = 4;
  public static final int RESULT_PERMISSION_DENIED = 5;
  public static final int RESULT_INVALID_STATE = 6;

  private static final int MAX_RANK_LIST_ROWS = 20;

  public static final int SPAWN_INFO_TYPE16 = OpcodeHash.hash16("Apple::Guild::BossSpawnInfo");
  public static final long DEFAULT_BOSS_LOCK_LEASE_MS = 10L * 60L * 1000L;

  public record BossStageSpec(
      int stageLevel, int minGuildLevel, long summonGoldCost,
      String bossId, long maxHp, long clearBossPoint, long rewardGold) {}

  private static final List<BossStageSpec> BOSS_STAGES = List.of(
      new BossStageSpec(1, 2, 100_000L, "GuildBoss_Stage01", 1_000_000L, 100L, 20_000L),
      new BossStageSpec(2, 4, 200_000L, "GuildBoss_Stage02", 2_500_000L, 200L, 40_000L),
      new BossStageSpec(3, 6, 350_000L, "GuildBoss_Stage03", 5_000_000L, 350L, 70_000L),
      new BossStageSpec(4, 8, 500_000L, "GuildBoss_Stage04", 8_000_000L, 500L, 100_000L),
      new BossStageSpec(5, 10, 800_000L, "GuildBoss_Stage05", 12_000_000L, 750L, 150_000L));

  private static final String[] GUILD_BOSS_SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS guild_boss_spawn ("
        + "guild_id INTEGER PRIMARY KEY, stage_level INTEGER NOT NULL DEFAULT 1, "
        + "boss_id TEXT NOT NULL DEFAULT '', boss_max_hp INTEGER NOT NULL DEFAULT 0, "
        + "boss_remaining_hp INTEGER NOT NULL DEFAULT 0, state TEXT NOT NULL DEFAULT 'IDLE', "
        + "playing_character_id INTEGER NOT NULL DEFAULT 0, "
        + "playing_player_id TEXT NOT NULL DEFAULT '', "
        + "lock_expires_at INTEGER NOT NULL DEFAULT 0, spawned_at INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE IF NOT EXISTS guild_boss_member_progress ("
        + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "boss_point INTEGER NOT NULL DEFAULT 0, rewarded_level INTEGER NOT NULL DEFAULT 0, "
        + "highest_cleared_stage_level INTEGER NOT NULL DEFAULT 0, "
        + "last_reward_reacquisitionable INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (guild_id, character_id))",
    "CREATE TABLE IF NOT EXISTS guild_boss_character_weekly_reward ("
        + "character_id INTEGER NOT NULL, week_key TEXT NOT NULL, "
        + "max_rewarded_level INTEGER NOT NULL DEFAULT 0, "
        + "last_guild_id INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (character_id, week_key))"
  };

  private record GuildActor(
      int guildId, int guildLevel, boolean novice, String grade, String playerName) {}

  private record BossSpawnRow(
      int guildId, int stageLevel, String bossId, long maxHp, long remainingHp,
      String state, int playingCharacterId, String playingPlayerId,
      long lockExpiresAt, long spawnedAt) {}

  public record BossBattleOutcome(
      int guildId, int stageLevel, long remainingHp, boolean defeated, long bossPointDelta) {}

  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS guild_expedition_run ("
        + "run_id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id INTEGER NOT NULL, "
        + "guild_name TEXT NOT NULL, stage_hash INTEGER NOT NULL, "
        + "week_key TEXT NOT NULL DEFAULT '', "
        + "boss_max_hp INTEGER NOT NULL, boss_remaining_hp INTEGER NOT NULL, "
        + "state TEXT NOT NULL, clear_time_sec INTEGER NOT NULL DEFAULT 0, "
        + "diamond_pool INTEGER NOT NULL DEFAULT 0, settled INTEGER NOT NULL DEFAULT 0, "
        + "started_at INTEGER NOT NULL, completed_at INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE IF NOT EXISTS guild_expedition_contrib ("
        + "run_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "player_name TEXT NOT NULL, damage_dealt INTEGER NOT NULL DEFAULT 0, "
        + "clear_points INTEGER NOT NULL DEFAULT 0, diamonds_awarded INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (run_id, character_id))",
    "CREATE TABLE IF NOT EXISTS guild_expedition_wallet ("
        + "character_id INTEGER PRIMARY KEY, diamonds INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS guild_expedition_claim_lock ("
        + "character_id INTEGER NOT NULL, stage_hash INTEGER NOT NULL, "
        + "week_key TEXT NOT NULL, run_id INTEGER NOT NULL, "
        + "guild_id INTEGER NOT NULL, claimed_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, stage_hash, week_key))",
    "CREATE UNIQUE INDEX IF NOT EXISTS ux_guild_expedition_active_stage "
        + "ON guild_expedition_run(guild_id, stage_hash) WHERE settled = 0",
    "CREATE TABLE IF NOT EXISTS guild_treasury_dia ("
        + "guild_id INTEGER PRIMARY KEY, balance INTEGER NOT NULL DEFAULT 0 CHECK(balance >= 0), "
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS guild_dia_distribution ("
        + "dist_id INTEGER PRIMARY KEY AUTOINCREMENT, request_key TEXT NOT NULL UNIQUE, "
        + "guild_id INTEGER NOT NULL, actor_character_id INTEGER NOT NULL, "
        + "target_character_id INTEGER NOT NULL, amount INTEGER NOT NULL CHECK(amount > 0), "
        + "created_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS guild_management_authority ("
        + "guild_id INTEGER NOT NULL, authority_key TEXT NOT NULL, "
        + "granted_mask INTEGER NOT NULL, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY(guild_id, authority_key))",
    "CREATE TABLE IF NOT EXISTS guild_siege_zone ("
        + "zone_id INTEGER PRIMARY KEY, owner_guild_id INTEGER NOT NULL, "
        + "occupied_at INTEGER NOT NULL, state TEXT NOT NULL)",
    "CREATE TABLE IF NOT EXISTS guild_siege_bid ("
        + "cycle_key TEXT NOT NULL, zone_id INTEGER NOT NULL, "
        + "guild_id INTEGER NOT NULL, bid_point INTEGER NOT NULL, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (cycle_key, zone_id, guild_id))",
    "CREATE TABLE IF NOT EXISTS guild_siege_stats ("
        + "guild_id INTEGER PRIMARY KEY, point INTEGER NOT NULL DEFAULT 0, "
        + "attack_win_count INTEGER NOT NULL DEFAULT 0, "
        + "defence_win_count INTEGER NOT NULL DEFAULT 0, "
        + "weekly_donate_war_point INTEGER NOT NULL DEFAULT 0, "
        + "weekly_donate_war_point_time INTEGER NOT NULL DEFAULT 0, "
        + "weekly_donate_week_key TEXT NOT NULL DEFAULT '')",
    "CREATE TABLE IF NOT EXISTS guild_siege_member_progress ("
        + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "siege_coin INTEGER NOT NULL DEFAULT 0, "
        + "total_siege_point INTEGER NOT NULL DEFAULT 0, "
        + "weekly_siege_point INTEGER NOT NULL DEFAULT 0, "
        + "weekly_donate_coin INTEGER NOT NULL DEFAULT 0, "
        + "weekly_cycle_key TEXT NOT NULL DEFAULT '', "
        + "weekly_week_key TEXT NOT NULL DEFAULT '', "
        + "attended_zones TEXT NOT NULL DEFAULT '', PRIMARY KEY (guild_id, character_id))",
    "CREATE TABLE IF NOT EXISTS guild_siege_ban_skill ("
        + "guild_id INTEGER NOT NULL, cycle_key TEXT NOT NULL, "
        + "skill_list TEXT NOT NULL, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (guild_id, cycle_key))",
    "CREATE TABLE IF NOT EXISTS guild_siege_reward_claim ("
        + "character_id INTEGER NOT NULL, cycle_key TEXT NOT NULL, "
        + "zone_id INTEGER NOT NULL, guild_id INTEGER NOT NULL, "
        + "claimed_at INTEGER NOT NULL, PRIMARY KEY (character_id, cycle_key, zone_id))",
    "CREATE TABLE IF NOT EXISTS guild_settlement_idempotency ("
        + "settlement_id TEXT PRIMARY KEY, settlement_type TEXT NOT NULL, "
        + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL DEFAULT 0, "
        + "result_json TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL)"
  };

  private GuildExpeditionService() {}

  public record MemberShare(int characterId, String playerName, long damageDealt, long diamonds) {}

  public record DiamondSplitResult(
      long runId, long diamondPool, long totalDamage, List<MemberShare> shares) {}

  public record ExpeditionSummary(
      long runId, int guildId, String guildName, int stageHash,
      long bossMaxHp, long bossRemainingHp, String state, boolean settled) {}

  public record ExpeditionActionResult(
      int resultCode, long runId, long remainingHp, DiamondSplitResult split, String reason) {
    public boolean ok() {
      return resultCode == RESULT_OK;
    }
  }

  public record CombatSettlementReceipt(
      boolean ok, boolean duplicate, String settlementId, String settlementType,
      int guildId, int characterId, long primaryValue, String reason) {}

  private record GuildRankRow(
      long rankNumber, long oidGuild, String guildId, long guildLevel,
      long masterOid, String masterPlayerId, long joinMemberCount,
      long clearPoint, long clearTimeSec, long updatedAtMs) {}

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode) || ADVANCED_GUILD_OPCODES.contains(opcode);
  }

  public static BossStageSpec bossStageSpec(int stageLevel) {
    if (stageLevel < 1 || stageLevel > BOSS_STAGES.size()) {
      return null;
    }
    return BOSS_STAGES.get(stageLevel - 1);
  }

  public static void ensureGuildBossSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : GUILD_BOSS_SCHEMA_DDL) {
        stmt.execute(ddl);
      }
    }
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        stmt.execute(ddl);
      }
      if (!hasColumn(conn, "guild_expedition_run", "week_key")) {
        stmt.execute("ALTER TABLE guild_expedition_run ADD COLUMN week_key TEXT NOT NULL DEFAULT ''");
      }
    }
    ensureTableColumn(
        conn, "guild_siege_member_progress", "weekly_cycle_key", "TEXT NOT NULL DEFAULT ''");
  }

  private static void ensureTableColumn(
      Connection conn, String tableName, String columnName, String columnDef) throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return;
        }
      }
    }
    try (Statement stmt = conn.createStatement()) {
      stmt.execute("ALTER TABLE " + tableName + " ADD COLUMN " + columnName + " " + columnDef);
    }
    ensureColumn(conn, "guild_siege_stats", "weekly_donate_week_key", "TEXT NOT NULL DEFAULT ''");
    ensureColumn(conn, "guild_siege_member_progress", "weekly_week_key", "TEXT NOT NULL DEFAULT ''");
  }

  private static void ensureColumn(
      Connection conn, String table, String column, String definition) throws SQLException {
    if (hasColumn(conn, table, column)) {
      return;
    }
    try (Statement stmt = conn.createStatement()) {
      stmt.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
    }
  }

  public static long startExpedition(
      P12WaveStateDao dao, int guildId, String guildName, int stageHash, long bossMaxHp) {
    if (dao == null || guildId <= 0 || bossMaxHp <= 0L) {
      return 0L;
    }
    String safeName = guildName == null ? "" : guildName;
    long now = System.currentTimeMillis();
    return dao.runAtomic(true, conn ->
        startExpeditionAtomic(conn, guildId, safeName, stageHash, bossMaxHp, now));
  }

  private static long startExpeditionAtomic(
      Connection conn, int guildId, String guildName, int stageHash, long bossMaxHp, long nowMs)
      throws SQLException {
    ensureSchema(conn);
    validateGuildEligibilityIfPresent(conn, guildId);
    if (hasActiveExpedition(conn, guildId, stageHash)) {
      return 0L;
    }
    String weekKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(nowMs));
    String sql = "INSERT INTO guild_expedition_run(guild_id,guild_name,stage_hash,week_key,"
        + "boss_max_hp,boss_remaining_hp,state,started_at) VALUES(?,?,?,?,?,?,'ACTIVE',?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, guildId);
      ps.setString(2, guildName == null ? "" : guildName);
      ps.setInt(3, stageHash);
      ps.setString(4, weekKey);
      ps.setLong(5, bossMaxHp);
      ps.setLong(6, bossMaxHp);
      ps.setLong(7, nowMs);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  private static boolean hasWeeklyClaimLock(
      Connection conn, int characterId, int stageHash, String weekKey) throws SQLException {
    if (characterId <= 0 || weekKey == null || weekKey.isBlank()
        || !PvpMatchService.hasTable(conn, "guild_expedition_claim_lock")) {
      return false;
    }
    String sql = "SELECT 1 FROM guild_expedition_claim_lock "
        + "WHERE character_id=? AND stage_hash=? AND week_key=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, stageHash);
      ps.setString(3, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasAliveCharacterGuard(Connection conn) throws SQLException {
    return PvpMatchService.hasTable(conn, "game_character")
        && hasColumn(conn, "game_character", "delete_at");
  }

  private static boolean hasActiveExpedition(Connection conn, int guildId, int stageHash)
      throws SQLException {
    String sql = "SELECT 1 FROM guild_expedition_run WHERE guild_id=? AND stage_hash=? AND settled=0 LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, stageHash);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public static long recordBossDamage(
      P12WaveStateDao dao, long runId, int characterId, String playerName, long damage) {
    if (dao == null || runId <= 0L || characterId <= 0 || damage <= 0L) {
      throw new BusinessRejectionException("Invalid expedition damage report");
    }
    return dao.runAtomic(true, conn -> recordDamageAtomic(conn, runId, characterId, playerName, damage));
  }

  private static void validateGuildEligibilityIfPresent(Connection conn, int guildId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_guild")
        || !hasColumn(conn, "game_guild", "level")
        || !hasColumn(conn, "game_guild", "novice")) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT level, novice FROM game_guild WHERE id=?")) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return;
        }
        int level = rs.getInt(1);
        boolean novice = rs.getInt(2) != 0;
        if (novice) {
          throw new BusinessRejectionException("Novice guild cannot start expedition: " + guildId);
        }
        if (level < MIN_EXPEDITION_GUILD_LEVEL) {
          throw new BusinessRejectionException(
              "Guild level " + level + " below expedition unlock level " + MIN_EXPEDITION_GUILD_LEVEL);
        }
      }
    }
  }

  public static ExpeditionActionResult enterExpeditionStage(
      P12WaveStateDao dao, int characterId, int stageHash, long bossMaxHp) {
    if (dao == null || characterId <= 0 || stageHash == 0 || bossMaxHp <= 0L) {
      return new ExpeditionActionResult(
          RESULT_INVALID_STATE, 0L, 0L, null, "Invalid expedition start parameters");
    }
    long nowMs = System.currentTimeMillis();
    String currentWeek = RaidInstanceService.weekKey(Instant.ofEpochMilli(nowMs));
    try {
      return dao.runAtomic(true, conn ->
          enterExpeditionStageAtomic(conn, characterId, stageHash, bossMaxHp, currentWeek, nowMs));
    } catch (BusinessRejectionException rejection) {
      return mapExpeditionRejection(rejection, 0L);
    }
  }

  private static ExpeditionActionResult enterExpeditionStageAtomic(
      Connection conn, int characterId, int stageHash, long bossMaxHp,
      String currentWeek, long nowMs) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member")
        || !PvpMatchService.hasTable(conn, "game_guild")) {
      return new ExpeditionActionResult(
          RESULT_NO_GUILD, 0L, 0L, null, "Guild tables unavailable");
    }
    boolean aliveGuard = hasAliveCharacterGuard(conn);
    String sql = aliveGuard
        ? "SELECT g.id, g.guild_id, g.level, g.novice "
            + "FROM guild_member m INNER JOIN game_guild g ON g.id = m.guild_id "
            + "LEFT JOIN game_character ch ON ch.id = m.character_id "
            + "WHERE m.character_id = ? "
            + "AND (ch.id IS NULL OR ch.delete_at IS NULL OR trim(ch.delete_at) = '') LIMIT 1"
        : "SELECT g.id, g.guild_id, g.level, g.novice "
            + "FROM guild_member m INNER JOIN game_guild g ON g.id = m.guild_id "
            + "WHERE m.character_id = ? LIMIT 1";
    int guildId;
    String guildName;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new ExpeditionActionResult(
              RESULT_NO_GUILD, 0L, 0L, null, "Character is not in a guild");
        }
        guildId = rs.getInt(1);
        guildName = rs.getString(2);
        int level = rs.getInt(3);
        if (rs.getInt(4) != 0) {
          return new ExpeditionActionResult(
              RESULT_NOVICE_GUILD_FORBIDDEN, 0L, 0L, null, "Novice guild forbidden");
        }
        if (level < MIN_EXPEDITION_GUILD_LEVEL) {
          return new ExpeditionActionResult(
              RESULT_GUILD_LEVEL_TOO_LOW, 0L, 0L, null, "Guild level below unlock threshold");
        }
      }
    }
    ensureSchema(conn);
    if (hasWeeklyClaimLock(conn, characterId, stageHash, currentWeek)) {
      return new ExpeditionActionResult(
          RESULT_INVALID_STATE, 0L, 0L, null, "Weekly expedition lock active for stage");
    }
    long runId = startExpeditionAtomic(conn, guildId, guildName, stageHash, bossMaxHp, nowMs);
    if (runId <= 0L) {
      return new ExpeditionActionResult(
          RESULT_ALREADY_ACTIVE, 0L, 0L, null, "Active expedition already exists for stage");
    }
    return new ExpeditionActionResult(RESULT_OK, runId, bossMaxHp, null, "STARTED");
  }

  private static ExpeditionActionResult mapExpeditionRejection(
      BusinessRejectionException rejection, long runId) {
    String msg = rejection.getMessage() == null ? "Rejected" : rejection.getMessage();
    int code = RESULT_INVALID_STATE;
    if (msg.contains("Novice guild")) {
      code = RESULT_NOVICE_GUILD_FORBIDDEN;
    } else if (msg.contains("below expedition unlock level")) {
      code = RESULT_GUILD_LEVEL_TOO_LOW;
    } else if (msg.contains("not a member")) {
      code = RESULT_PERMISSION_DENIED;
    }
    return new ExpeditionActionResult(code, runId, 0L, null, msg);
  }

  public static ExpeditionActionResult reportExpeditionDamage(
      P12WaveStateDao dao, long runId, int characterId, String playerName, long damage) {
    try {
      long remaining = recordBossDamage(dao, runId, characterId, playerName, damage);
      return new ExpeditionActionResult(
          RESULT_OK, runId, remaining, null, remaining == 0L ? "BOSS_DEFEATED" : "ACTIVE");
    } catch (BusinessRejectionException rejection) {
      String msg = rejection.getMessage() == null ? "Rejected" : rejection.getMessage();
      int code = msg.contains("not a member") ? RESULT_PERMISSION_DENIED : RESULT_INVALID_STATE;
      return new ExpeditionActionResult(code, runId, -1L, null, msg);
    }
  }

  public static ExpeditionActionResult settleExpeditionByOfficer(
      P12WaveStateDao dao, long runId, long diamondPool, int actorCharacterId) {
    try {
      DiamondSplitResult split =
          settleAndDistributeDiamonds(dao, runId, diamondPool, actorCharacterId);
      return new ExpeditionActionResult(RESULT_OK, runId, 0L, split, "CLEARED");
    } catch (BusinessRejectionException rejection) {
      String msg = rejection.getMessage() == null ? "Rejected" : rejection.getMessage();
      int code = msg.contains("officer authority") ? RESULT_PERMISSION_DENIED : RESULT_INVALID_STATE;
      return new ExpeditionActionResult(code, runId, -1L, null, msg);
    }
  }

  private static long recordDamageAtomic(
      Connection conn, long runId, int characterId, String playerName, long damage)
      throws SQLException {
    ensureSchema(conn);
    int guildId = 0;
    int stageHash = 0;
    String runWeekKey = "";
    long remaining = 0L;
    String state = "";
    int settled = 1;
    long startedAt = 0L;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT guild_id, stage_hash, week_key, boss_remaining_hp, state, settled, started_at "
            + "FROM guild_expedition_run WHERE run_id=?")) {
      ps.setLong(1, runId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Expedition not found: " + runId);
        }
        guildId = rs.getInt(1);
        stageHash = rs.getInt(2);
        runWeekKey = rs.getString(3) == null ? "" : rs.getString(3);
        remaining = rs.getLong(4);
        state = rs.getString(5);
        settled = rs.getInt(6);
        startedAt = rs.getLong(7);
      }
    }
    if (settled != 0 || !"ACTIVE".equals(state) || remaining <= 0L) {
      throw new BusinessRejectionException("Expedition not active for damage: " + runId);
    }
    long now = System.currentTimeMillis();
    String currentWeek = RaidInstanceService.weekKey(Instant.ofEpochMilli(now));
    String effectiveRunWeek = !runWeekKey.isBlank()
        ? runWeekKey
        : (startedAt > 0L ? RaidInstanceService.weekKey(Instant.ofEpochMilli(startedAt)) : "");
    if (!currentWeek.equals(effectiveRunWeek)) {
      throw new BusinessRejectionException("Expedition run week expired: " + runId);
    }
    requireGuildMember(conn, guildId, characterId);
    if (hasWeeklyClaimLock(conn, characterId, stageHash, currentWeek)) {
      throw new BusinessRejectionException(
          "Weekly expedition lock active for character " + characterId + " stage " + stageHash);
    }
    long effective = Math.min(damage, remaining);
    long nextHp = remaining - effective;
    upsertContribution(conn, runId, characterId, playerName, effective, now);
    updateRunAfterDamage(conn, runId, nextHp, startedAt, now);
    return nextHp;
  }

  private static void upsertContribution(
      Connection conn, long runId, int characterId, String playerName, long effective, long now)
      throws SQLException {
    String upsert = "INSERT INTO guild_expedition_contrib(run_id,character_id,player_name,"
        + "damage_dealt,clear_points,diamonds_awarded,updated_at) VALUES(?,?,?,?,?,0,?) "
        + "ON CONFLICT(run_id,character_id) DO UPDATE SET "
        + "damage_dealt=damage_dealt+excluded.damage_dealt, "
        + "clear_points=clear_points+excluded.clear_points, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(upsert)) {
      ps.setLong(1, runId);
      ps.setInt(2, characterId);
      ps.setString(3, playerName == null ? "" : playerName);
      ps.setLong(4, effective);
      ps.setLong(5, Math.max(1L, effective / 100L));
      ps.setLong(6, now);
      ps.executeUpdate();
    }
  }

  private static void updateRunAfterDamage(
      Connection conn, long runId, long nextHp, long startedAt, long now) throws SQLException {
    if (nextHp == 0L) {
      long elapsedSec = startedAt > 0L ? (now - startedAt) / 1000L : 1L;
      long clearTimeSec = Math.max(1L, elapsedSec);
      try (PreparedStatement up = conn.prepareStatement(
          "UPDATE guild_expedition_run SET boss_remaining_hp=0, state='BOSS_DEFEATED', "
              + "clear_time_sec=? WHERE run_id=?")) {
        up.setLong(1, clearTimeSec);
        up.setLong(2, runId);
        up.executeUpdate();
      }
      return;
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE guild_expedition_run SET boss_remaining_hp=?, state='ACTIVE' WHERE run_id=?")) {
      up.setLong(1, nextHp);
      up.setLong(2, runId);
      up.executeUpdate();
    }
  }

  private static void requireGuildMember(Connection conn, int guildId, int characterId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member")) {
      throw new BusinessRejectionException("Guild membership table unavailable");
    }
    String sql = hasAliveCharacterGuard(conn)
        ? "SELECT 1 FROM guild_member m LEFT JOIN game_character ch ON ch.id = m.character_id "
            + "WHERE m.character_id=? AND m.guild_id=? "
            + "AND (ch.id IS NULL OR ch.delete_at IS NULL OR trim(ch.delete_at) = '')"
        : "SELECT 1 FROM guild_member WHERE character_id=? AND guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException(
              "Character " + characterId + " is not a member of guild " + guildId);
        }
      }
    }
  }

  // 仅供受信任服务端内部定时结算与既有回归夹具调用；协议入口必须调用带 actorCharacterId 的 4 参数重载。
  public static DiamondSplitResult settleAndDistributeDiamonds(
      P12WaveStateDao dao, long runId, long diamondPool) {
    if (dao == null || runId <= 0L || diamondPool < 0L) {
      throw new BusinessRejectionException("Invalid diamond split request");
    }
    return dao.runAtomic(true, conn -> settleAtomic(conn, runId, diamondPool, null));
  }

  public static DiamondSplitResult settleAndDistributeDiamonds(
      P12WaveStateDao dao, long runId, long diamondPool, int actorCharacterId) {
    if (dao == null || runId <= 0L || diamondPool < 0L || actorCharacterId <= 0) {
      throw new BusinessRejectionException("Invalid diamond split request");
    }
    return dao.runAtomic(true, conn -> settleAtomic(conn, runId, diamondPool, actorCharacterId));
  }

  private static DiamondSplitResult settleAtomic(
      Connection conn, long runId, long diamondPool, Integer actorCharacterId) throws SQLException {
    ensureSchema(conn);
    int guildId;
    int stageHash;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT guild_id, stage_hash, state, boss_remaining_hp, settled "
            + "FROM guild_expedition_run WHERE run_id=?")) {
      ps.setLong(1, runId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Expedition not found: " + runId);
        }
        guildId = rs.getInt(1);
        stageHash = rs.getInt(2);
        String state = rs.getString(3);
        long bossRemainingHp = rs.getLong(4);
        int settled = rs.getInt(5);
        if (settled != 0 || !"BOSS_DEFEATED".equals(state) || bossRemainingHp != 0L) {
          throw new BusinessRejectionException(
              "Expedition not eligible for settlement: " + runId);
        }
      }
    }
    if (actorCharacterId != null) {
      requireGuildOfficer(conn, guildId, actorCharacterId);
    }
    long now = System.currentTimeMillis();
    String weekKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(now));
    List<MemberShare> raw = loadRawContributions(conn, runId, guildId, stageHash, weekKey);
    long totalDamage = raw.stream().mapToLong(MemberShare::damageDealt).sum();
    if (raw.isEmpty() || totalDamage <= 0L) {
      if (loadHistoricalDamage(conn, runId) <= 0L) {
        throw new BusinessRejectionException("No damage contributors to split diamonds");
      }
      markRunCleared(conn, runId, 0L, now);
      return new DiamondSplitResult(runId, 0L, 0L, List.of());
    }
    List<MemberShare> shares = computeHamiltonSplit(raw, totalDamage, diamondPool);
    for (MemberShare share : shares) {
      awardMemberShare(conn, runId, guildId, stageHash, weekKey, share, now);
    }
    markRunCleared(conn, runId, diamondPool, now);
    return new DiamondSplitResult(runId, diamondPool, totalDamage, shares);
  }

  private static long loadHistoricalDamage(Connection conn, long runId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COALESCE(SUM(damage_dealt),0) FROM guild_expedition_contrib WHERE run_id=?")) {
      ps.setLong(1, runId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void markRunCleared(Connection conn, long runId, long diamondPool, long now)
      throws SQLException {
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE guild_expedition_run SET state='CLEARED', diamond_pool=?, settled=1, completed_at=? WHERE run_id=?")) {
      up.setLong(1, diamondPool);
      up.setLong(2, now);
      up.setLong(3, runId);
      up.executeUpdate();
    }
  }

  private static void requireGuildOfficer(Connection conn, int guildId, int actorCharacterId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member") || !hasGuildMemberGradeColumn(conn)) {
      throw new BusinessRejectionException("Guild officer authority metadata unavailable");
    }
    String sql = "SELECT grade FROM guild_member WHERE character_id=? AND guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, actorCharacterId);
      ps.setInt(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || !hasAuthority(conn, guildId, rs.getString(1), AUTH_KEY_SIEGE)) {
          throw new BusinessRejectionException(
              "Character " + actorCharacterId + " lacks officer authority for guild " + guildId);
        }
      }
    }
  }

  private static boolean hasGuildMemberGradeColumn(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(guild_member)")) {
      while (rs.next()) {
        if ("grade".equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static void awardMemberShare(
      Connection conn, long runId, int guildId, int stageHash, String weekKey,
      MemberShare share, long now) throws SQLException {
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE guild_expedition_contrib SET diamonds_awarded=?, updated_at=? WHERE run_id=? AND character_id=?")) {
      up.setLong(1, share.diamonds());
      up.setLong(2, now);
      up.setLong(3, runId);
      up.setInt(4, share.characterId());
      up.executeUpdate();
    }
    if (share.diamonds() > 0L) {
      String lockSql = "INSERT INTO guild_expedition_claim_lock("
          + "character_id,stage_hash,week_key,run_id,guild_id,claimed_at) VALUES(?,?,?,?,?,?)";
      try (PreparedStatement lock = conn.prepareStatement(lockSql)) {
        lock.setInt(1, share.characterId());
        lock.setInt(2, stageHash);
        lock.setString(3, weekKey);
        lock.setLong(4, runId);
        lock.setInt(5, guildId);
        lock.setLong(6, now);
        lock.executeUpdate();
      }
      creditExpeditionWallet(conn, runId, share.characterId(), share.diamonds(), now);
    }
  }

  private static List<MemberShare> computeHamiltonSplit(
      List<MemberShare> raw, long totalDamage, long diamondPool) {
    record Remainder(int index, long rem, long dmg, int charId) {}
    long[] floors = new long[raw.size()];
    long allocated = 0L;
    List<Remainder> rems = new ArrayList<>(raw.size());
    for (int i = 0; i < raw.size(); i++) {
      MemberShare m = raw.get(i);
      BigInteger prod = BigInteger.valueOf(diamondPool).multiply(BigInteger.valueOf(m.damageDealt()));
      BigInteger[] qr = prod.divideAndRemainder(BigInteger.valueOf(totalDamage));
      floors[i] = qr[0].longValueExact();
      allocated += floors[i];
      rems.add(new Remainder(i, qr[1].longValueExact(), m.damageDealt(), m.characterId()));
    }
    long leftover = diamondPool - allocated;
    rems.sort(Comparator.comparingLong(Remainder::rem).reversed()
        .thenComparing(Comparator.comparingLong(Remainder::dmg).reversed())
        .thenComparingInt(Remainder::charId));
    for (int i = 0; i < leftover; i++) {
      floors[rems.get(i).index()]++;
    }
    List<MemberShare> result = new ArrayList<>(raw.size());
    for (int i = 0; i < raw.size(); i++) {
      MemberShare m = raw.get(i);
      result.add(new MemberShare(m.characterId(), m.playerName(), m.damageDealt(), floors[i]));
    }
    return result;
  }

  public static long walletDiamonds(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return 0L;
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "guild_expedition_wallet")) {
        return 0L;
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT diamonds FROM guild_expedition_wallet WHERE character_id=?")) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read expedition diamonds", failure);
    }
  }

  public static void handlePacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return;
    }
    int op = packet.opcode();
    String account = session != null && session.account() != null ? session.account() : "";
    overrides.put("Result", 0);
    overrides.put("PlayerId", account);
    if (op == OP_MY_STAGE_RECORDS) {
      fillMyStageRecordList(dao, characterId, overrides);
      return;
    }
    if (op == OP_MY_RANK_LIST) {
      fillMyRankList(dao, characterId, overrides);
      return;
    }
    if (op == OP_MY_RANK_INFO) {
      fillMyRankInfo(dao, characterId, overrides);
      return;
    }
    if (op == OP_STAGE_TOP_RECORDS) {
      fillStageTopRecordList(dao, packet, overrides);
      return;
    }
    if (op == OP_CLEAR_INFO || op == OP_TOP_RANK_LIST) {
      fillReadOnlyExpedition(dao, characterId, overrides);
      return;
    }
    if (COMPETITION_OPCODES.contains(op)) {
      GuildCompetitionService.handlePacket(dao, characterId, session, packet, overrides);
      return;
    }
    if (GUILD_BOSS_OPCODES.contains(op)) {
      handleGuildBossPacket(dao, characterId, session, packet, overrides);
      return;
    }
    byte[] rawBody = packet.body();
    byte[] body = normalizeNativePayload(packet);
    if (op == OP_GUILD_WITHDRAW_SIEGE) {
      handleWithdrawSiegeZone(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_BID_SIEGE) {
      handleBidSiege(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_GET_SIEGE_ENTRY) {
      handleGetSiegeEntry(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_DONATE_SIEGE_POINT) {
      handleDonateSiegePoint(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_BAN_SIEGE_SKILLS) {
      handleBanSiegeSkills(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_RECEIVE_SIEGE_REWARD) {
      handleReceiveSiegeReward(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_DISTRIBUTE_DIA) {
      handleDistributeDia(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_UPDATE_AUTH) {
      handleUpdateManagementAuthority(dao, characterId, rawBody, body, overrides);
      return;
    }
    if (SKILL_LIFECYCLE_OPCODES.contains(op)) {
      handleAdvancedGuildPacket(dao, characterId, account, op, body, overrides);
    }
  }

  private static byte[] normalizeNativePayload(Packet packet) {
    byte[] body = packet.body();
    if (body == null
        || body.length < NATIVE_TRAILER_BYTES
        || body.length > MAX_NATIVE_PAYLOAD_BYTES + NATIVE_TRAILER_BYTES) {
      return body;
    }
    try {
      return NativeRequestEnvelope.payload(packet, 0, MAX_NATIVE_PAYLOAD_BYTES);
    } catch (IllegalArgumentException trailerlessOrMalformed) {
      return body;
    }
  }

  private static void handleAdvancedGuildPacket(
      P12WaveStateDao dao, int characterId, String account, int op, byte[] body,
      Map<String, Object> overrides) {
    if (characterId <= 0 || !hasGuildBaseTables(dao)) {
      fillAdvancedFailure(op, account, overrides);
      return;
    }
    long nowMs = System.currentTimeMillis();
    List<String> args = decodeWideArgs(body);
    if (body != null && body.length > 0 && args == null) {
      fillAdvancedFailure(op, account, overrides);
      return;
    }
    List<String> safeArgs = args == null ? List.of() : args;
    dao.runAtomic(true, conn -> {
      GuildDao.ensureLifecycleSchema(conn);
      return null;
    });
    if (op == OP_CHANGE_GUILD_ID) {
      String reqGuild = safeArgs.size() >= 2 ? safeArgs.get(0) : "";
      String newName = targetArg(safeArgs);
      long[] syncedGuildId = {0L};
      boolean[] goldDebited = {false};
      GuildDao.RenameResult res;
      try {
        res = dao.runAtomic(true, conn -> {
          long cost = GuildDao.renameGoldCost(conn);
          var renameRes = GuildDao.renameGuild(conn, characterId, reqGuild, newName, nowMs);
          if (renameRes.result() == 0) {
            goldDebited[0] = cost > 0L;
            var actor = GuildDao.loadActorGuild(conn, characterId);
            if (actor != null) {
              syncedGuildId[0] = actor.oid();
            }
          }
          return renameRes;
        });
      } catch (BusinessRejectionException rejected) {
        fillAdvancedFailure(op, account, overrides);
        return;
      }
      overrides.put("GuildId", res.guildId());
      overrides.put("BlockExpiration", SoloGuildProgress.toAppleMicros(res.blockExpirationMs()));
      overrides.put("Result", res.result());
      if (res.result() == 0) {
        if (goldDebited[0]) {
          overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
        }
        if (syncedGuildId[0] > 0L) {
          GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
        }
      }
      return;
    }
    long[] syncedGuildId = {0L};
    boolean[] goldDebited = {false};
    GuildDao.SkillLifecycleResult res;
    try {
      res = dao.runAtomic(true, conn -> {
        var lifecycleRes = dispatchSkillLifecycle(conn, characterId, op, safeArgs, nowMs);
        if (lifecycleRes.result() == 0) {
          goldDebited[0] = (op == OP_EXTEND_GUILD_SKILL_EXPIRATION
              && GuildDao.skillExtendGoldCost(conn) > 0L)
              || (op == OP_RESET_GUILD_SKILL && GuildDao.skillResetGoldCost(conn) > 0L);
          var actor = GuildDao.loadActorGuild(conn, characterId);
          if (actor != null) {
            syncedGuildId[0] = actor.oid();
          }
        }
        return lifecycleRes;
      });
    } catch (BusinessRejectionException rejected) {
      fillAdvancedFailure(op, account, overrides);
      return;
    }
    overrides.put("Result", res.result());
    if (op == OP_EXTEND_GUILD_SKILL_EXPIRATION) {
      overrides.put("GuildId", res.guildId());
      overrides.put("PlayerId", res.playerId().isBlank() ? account : res.playerId());
      overrides.put("ExpirationTime", SoloGuildProgress.toAppleMicros(res.expirationTimeMs()));
    }
    if (res.result() == 0) {
      if (goldDebited[0]) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
    }
  }

  private static String targetArg(List<String> args) {
    if (args.size() >= 2) {
      return args.get(1);
    }
    if (args.size() == 1) {
      return args.get(0);
    }
    return "";
  }

  private static GuildDao.SkillLifecycleResult dispatchSkillLifecycle(
      Connection conn, int characterId, int op, List<String> args, long nowMs) throws SQLException {
    String reqGuild = args.size() >= 2 ? args.get(0) : "";
    String skillArg = targetArg(args);
    if (op == OP_LEARN_GUILD_SKILL) {
      return SoloGuildProgress.learnSkill(conn, characterId, reqGuild, skillArg, nowMs);
    }
    if (op == OP_EXTEND_GUILD_SKILL_EXPIRATION) {
      return SoloGuildProgress.extendSkillExpiration(conn, characterId, reqGuild, skillArg, nowMs);
    }
    if (op == OP_EXPIRE_GUILD_SKILL) {
      return SoloGuildProgress.expireGuildSkills(conn, characterId, reqGuild, skillArg, nowMs);
    }
    String resetGuild = args.isEmpty() ? "" : args.get(0);
    return SoloGuildProgress.resetGuildSkills(conn, characterId, resetGuild, nowMs);
  }

  private static boolean hasGuildBaseTables(P12WaveStateDao dao) {
    try (Connection conn = dao.database().open()) {
      return GuildDao.hasTable(conn, "game_guild") && GuildDao.hasTable(conn, "guild_member");
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect guild tables", failure);
    }
  }

  private static void fillAdvancedFailure(int op, String account, Map<String, Object> overrides) {
    overrides.put("Result", 1);
    if (op == OP_EXTEND_GUILD_SKILL_EXPIRATION) {
      overrides.put("GuildId", "");
      overrides.put("PlayerId", account);
      overrides.put("ExpirationTime", 0L);
    } else if (op == OP_CHANGE_GUILD_ID) {
      overrides.put("GuildId", "");
      overrides.put("BlockExpiration", 0L);
    }
  }

  private static List<String> decodeWideArgs(byte[] body) {
    if (body == null || body.length == 0) {
      return List.of();
    }
    List<String> out = new ArrayList<>(2);
    int pos = 0;
    while (pos < body.length && out.size() < 2) {
      if (pos + 4 > body.length) {
        return null;
      }
      int units = (body[pos] & 0xFF) | ((body[pos + 1] & 0xFF) << 8);
      int end = pos + 2 + units * 2;
      if (units < 1 || end > body.length || body[end - 2] != 0 || body[end - 1] != 0) {
        return null;
      }
      out.add(new String(body, pos + 2, (units - 1) * 2, StandardCharsets.UTF_16LE));
      pos = end;
    }
    if (pos != body.length) {
      return null;
    }
    return out;
  }

  private static void fillMyStageRecordList(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    fillReadOnlyExpedition(dao, characterId, overrides);
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "guild_expedition_run")
          || !PvpMatchService.hasTable(conn, "guild_expedition_contrib")) {
        overrides.put("StageRecordList", ContainerPayload.mapOf(List.of(), 0, STAGE_RECORD_TYPE16));
        return;
      }
      int guildId = resolveCharacterGuildId(conn, characterId);
      if (guildId <= 0) {
        overrides.put("StageRecordList", ContainerPayload.mapOf(List.of(), 0, STAGE_RECORD_TYPE16));
        return;
      }
      List<Map.Entry<byte[], byte[]>> entries = loadGuildStageRecordEntries(conn, guildId);
      overrides.put("StageRecordList", ContainerPayload.mapOf(entries, 0, STAGE_RECORD_TYPE16));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild stage records", failure);
    }
  }

  private static List<Map.Entry<byte[], byte[]>> loadGuildStageRecordEntries(
      Connection conn, int guildId) throws SQLException {
    boolean hasWeekKey = hasColumn(conn, "guild_expedition_run", "week_key");
    String currentWeek = RaidInstanceService.weekKey(Instant.now());
    String andWeek2 = hasWeekKey ? " AND r2.week_key = ?" : "";
    String andWeek = hasWeekKey ? " AND r.week_key = ?" : "";
    String sql = "SELECT r.stage_hash, "
        + "COALESCE(SUM(c.run_points), 0) AS pts, "
        + "COALESCE(SUM(r.clear_time_sec), 0) AS clear_sec, "
        + "(SELECT COUNT(DISTINCT c2.character_id) FROM guild_expedition_run r2 "
        + "  JOIN guild_expedition_contrib c2 ON c2.run_id = r2.run_id "
        + "  WHERE r2.guild_id = r.guild_id AND r2.stage_hash = r.stage_hash "
        + "  AND r2.settled = 1" + andWeek2 + ") AS members, "
        + "MAX(CASE WHEN r.completed_at > 0 THEN r.completed_at ELSE r.started_at END) AS ts "
        + "FROM guild_expedition_run r "
        + "LEFT JOIN (SELECT run_id, COALESCE(SUM(clear_points), 0) AS run_points "
        + "  FROM guild_expedition_contrib GROUP BY run_id) c ON c.run_id = r.run_id "
        + "WHERE r.guild_id = ? AND r.settled = 1" + andWeek
        + " GROUP BY r.stage_hash ORDER BY r.stage_hash ASC";
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      if (hasWeekKey) {
        ps.setString(idx++, currentWeek);
      }
      ps.setInt(idx++, guildId);
      if (hasWeekKey) {
        ps.setString(idx, currentWeek);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int stageHash = rs.getInt(1);
          byte[] keyBytes = new PacketWriter().u32(stageHash).toByteArray();
          byte[] valBytes = new PacketWriter()
              .u32(stageHash)
              .u32(rs.getLong(2))
              .u32(rs.getLong(3))
              .u32(rs.getLong(4))
              .u64(toAppleMicros(rs.getLong(5)))
              .toByteArray();
          entries.add(Map.entry(keyBytes, valBytes));
        }
      }
    }
    return entries;
  }

  private static void fillMyRankList(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    putZeroRankListOverrides(overrides);
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "guild_expedition_run")
          || !PvpMatchService.hasTable(conn, "guild_expedition_contrib")) {
        return;
      }
      int myGuildId = resolveCharacterGuildId(conn, characterId);
      if (myGuildId <= 0) {
        return;
      }
      List<GuildRankRow> allRanks = loadGuildRankBoard(conn);
      GuildRankRow mine = null;
      for (GuildRankRow row : allRanks) {
        if (row.oidGuild() == myGuildId) {
          mine = row;
          break;
        }
      }
      if (mine == null) {
        return;
      }
      putRankScalars(overrides, mine);
      List<byte[]> items = new ArrayList<>(Math.min(allRanks.size(), MAX_RANK_LIST_ROWS));
      for (int i = 0; i < allRanks.size() && i < MAX_RANK_LIST_ROWS; i++) {
        items.add(encodeRankInfo(allRanks.get(i)));
      }
      overrides.put("MyRankList", ContainerPayload.arrayOf(items, RANK_INFO_TYPE16));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild expedition rank list", failure);
    }
  }

  private static void fillMyRankInfo(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    overrides.put("OidGuild", 0L);
    overrides.put("RankNumber", 0L);
    overrides.put("JoinMemberCount", 0L);
    overrides.put("TotalPoint", 0L);
    overrides.put("TotalClearSecond", 0L);
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "guild_expedition_run")
          || !PvpMatchService.hasTable(conn, "guild_expedition_contrib")) {
        return;
      }
      int myGuildId = resolveCharacterGuildId(conn, characterId);
      if (myGuildId <= 0) {
        return;
      }
      for (GuildRankRow row : loadGuildRankBoard(conn)) {
        if (row.oidGuild() == myGuildId) {
          overrides.put("OidGuild", row.oidGuild());
          overrides.put("RankNumber", row.rankNumber());
          overrides.put("JoinMemberCount", row.joinMemberCount());
          overrides.put("TotalPoint", row.clearPoint());
          overrides.put("TotalClearSecond", row.clearTimeSec());
          return;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild expedition rank info", failure);
    }
  }

  private static void fillStageTopRecordList(
      P12WaveStateDao dao, Packet packet, Map<String, Object> overrides) {
    int stageHash = readStageHash(packet);
    overrides.put("StageHash", stageHash);
    overrides.put("TopRecordList", ContainerPayload.arrayOf(List.of(), RANK_INFO_TYPE16));
    overrides.put("UpdatedTime", 0L);
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "guild_expedition_run")
          || !PvpMatchService.hasTable(conn, "guild_expedition_contrib")) {
        return;
      }
      List<GuildRankRow> topRows = loadStageTopBoard(conn, stageHash);
      if (topRows.isEmpty()) {
        return;
      }
      List<byte[]> items = new ArrayList<>(topRows.size());
      long latestMs = 0L;
      for (GuildRankRow row : topRows) {
        items.add(encodeRankInfo(row));
        if (row.updatedAtMs() > latestMs) {
          latestMs = row.updatedAtMs();
        }
      }
      overrides.put("TopRecordList", ContainerPayload.arrayOf(items, RANK_INFO_TYPE16));
      overrides.put("UpdatedTime", toAppleMicros(latestMs));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read stage top expedition records", failure);
    }
  }

  private static void putZeroRankListOverrides(Map<String, Object> overrides) {
    overrides.put("RankNumber", 0L);
    overrides.put("OidGuild", 0L);
    overrides.put("GuildId", "");
    overrides.put("GuildLevel", 0L);
    overrides.put("GuildMasterOidPlayer", 0L);
    overrides.put("GuildMasterPlayerId", "");
    overrides.put("JoinMemberCount", 0L);
    overrides.put("ClearPoint", 0L);
    overrides.put("ClearTime", 0L);
    overrides.put("MyRankList", ContainerPayload.arrayOf(List.of(), RANK_INFO_TYPE16));
  }

  private static void putRankScalars(Map<String, Object> overrides, GuildRankRow row) {
    overrides.put("RankNumber", row.rankNumber());
    overrides.put("OidGuild", row.oidGuild());
    overrides.put("GuildId", row.guildId());
    overrides.put("GuildLevel", row.guildLevel());
    overrides.put("GuildMasterOidPlayer", row.masterOid());
    overrides.put("GuildMasterPlayerId", row.masterPlayerId());
    overrides.put("JoinMemberCount", row.joinMemberCount());
    overrides.put("ClearPoint", row.clearPoint());
    overrides.put("ClearTime", row.clearTimeSec());
  }

  private static byte[] encodeRankInfo(GuildRankRow row) {
    return new PacketWriter()
        .u32(row.rankNumber())
        .u64(row.oidGuild())
        .bytes(RoleListBuilder.wstr(row.guildId()))
        .u32(row.guildLevel())
        .u64(row.masterOid())
        .bytes(RoleListBuilder.wstr(row.masterPlayerId()))
        .u32(row.joinMemberCount())
        .u32(row.clearPoint())
        .u32(row.clearTimeSec())
        .toByteArray();
  }

  private static List<GuildRankRow> loadGuildRankBoard(Connection conn) throws SQLException {
    boolean hasGuild = PvpMatchService.hasTable(conn, "game_guild")
        && hasColumn(conn, "game_guild", "master_character_id");
    boolean hasCharName = PvpMatchService.hasTable(conn, "game_character")
        && hasColumn(conn, "game_character", "name");
    boolean hasWeekKey = hasColumn(conn, "guild_expedition_run", "week_key");
    String currentWeek = hasWeekKey ? RaidInstanceService.weekKey(Instant.now()) : null;
    String sql = buildRankBoardSql(hasGuild, hasCharName, false, hasWeekKey);
    return executeRankQuery(conn, sql, null, currentWeek);
  }

  private static List<GuildRankRow> loadStageTopBoard(Connection conn, int stageHash)
      throws SQLException {
    boolean hasGuild = PvpMatchService.hasTable(conn, "game_guild")
        && hasColumn(conn, "game_guild", "master_character_id");
    boolean hasCharName = PvpMatchService.hasTable(conn, "game_character")
        && hasColumn(conn, "game_character", "name");
    boolean hasWeekKey = hasColumn(conn, "guild_expedition_run", "week_key");
    String currentWeek = hasWeekKey ? RaidInstanceService.weekKey(Instant.now()) : null;
    String sql = buildRankBoardSql(hasGuild, hasCharName, true, hasWeekKey);
    return executeRankQuery(conn, sql, stageHash, currentWeek);
  }

  private static String buildRankBoardSql(
      boolean hasGuild, boolean hasCharName, boolean filterStage, boolean hasWeekKey) {
    String guildNameExpr = hasGuild ? "COALESCE(g.guild_id, agg.guild_name)" : "agg.guild_name";
    String guildLevelExpr = hasGuild ? "COALESCE(g.level, 0)" : "0";
    String masterOidExpr = hasGuild ? "COALESCE(g.master_character_id, 0)" : "0";
    String masterNameExpr = (hasGuild && hasCharName) ? "COALESCE(ch.name, '')" : "''";
    String andWeek2 = hasWeekKey ? " AND r2.week_key = ? " : "";
    String andStage2 = filterStage ? " AND r2.stage_hash = ? " : "";
    String andWeek = hasWeekKey ? " AND r.week_key = ? " : "";
    String andStage = filterStage ? " AND r.stage_hash = ? " : "";
    String joinGuild = hasGuild ? "LEFT JOIN game_guild g ON g.id = agg.guild_id " : "";
    String joinChar = (hasGuild && hasCharName)
        ? "LEFT JOIN game_character ch ON ch.id = g.master_character_id " : "";
    return "SELECT agg.guild_id, " + guildNameExpr + ", " + guildLevelExpr + ", "
        + masterOidExpr + ", " + masterNameExpr + ", "
        + "agg.join_members, agg.total_points, agg.total_clear_sec, agg.latest_ts "
        + "FROM ("
        + "  SELECT r.guild_id, MAX(r.guild_name) AS guild_name, "
        + "    (SELECT COUNT(DISTINCT c2.character_id) FROM guild_expedition_run r2 "
        + "      JOIN guild_expedition_contrib c2 ON c2.run_id = r2.run_id "
        + "      WHERE r2.guild_id = r.guild_id AND r2.settled = 1" + andWeek2 + andStage2 + ") AS join_members, "
        + "    COALESCE(SUM(c.run_points), 0) AS total_points, "
        + "    COALESCE(SUM(r.clear_time_sec), 0) AS total_clear_sec, "
        + "    MAX(CASE WHEN r.completed_at > 0 THEN r.completed_at ELSE r.started_at END) AS latest_ts "
        + "  FROM guild_expedition_run r "
        + "  LEFT JOIN (SELECT run_id, COALESCE(SUM(clear_points), 0) AS run_points "
        + "    FROM guild_expedition_contrib GROUP BY run_id) c ON c.run_id = r.run_id "
        + "  WHERE r.settled = 1" + andWeek + andStage
        + "  GROUP BY r.guild_id"
        + ") agg "
        + joinGuild + joinChar
        + "ORDER BY agg.total_points DESC, "
        + "CASE WHEN agg.total_clear_sec > 0 THEN agg.total_clear_sec ELSE 2147483647 END ASC, "
        + "agg.guild_id ASC";
  }

  private static List<GuildRankRow> executeRankQuery(
      Connection conn, String sql, Integer stageHash, String weekKey) throws SQLException {
    List<GuildRankRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      if (weekKey != null) {
        ps.setString(idx++, weekKey);
      }
      if (stageHash != null) {
        ps.setInt(idx++, stageHash);
      }
      if (weekKey != null) {
        ps.setString(idx++, weekKey);
      }
      if (stageHash != null) {
        ps.setInt(idx, stageHash);
      }
      try (ResultSet rs = ps.executeQuery()) {
        long rank = 1L;
        while (rs.next()) {
          rows.add(new GuildRankRow(
              rank++,
              rs.getLong(1),
              rs.getString(2) == null ? "" : rs.getString(2),
              rs.getLong(3),
              rs.getLong(4),
              rs.getString(5) == null ? "" : rs.getString(5),
              rs.getLong(6),
              rs.getLong(7),
              rs.getLong(8),
              rs.getLong(9)));
          if (stageHash != null && rows.size() >= MAX_RANK_LIST_ROWS) {
            break;
          }
        }
      }
    }
    return rows;
  }

  public static int resolveCharacterGuildId(Connection conn, int characterId) throws SQLException {
    if (conn == null || characterId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")) {
      return 0;
    }
    String sql = hasAliveCharacterGuard(conn)
        ? "SELECT m.guild_id FROM guild_member m "
            + "LEFT JOIN game_character ch ON ch.id = m.character_id "
            + "WHERE m.character_id=? "
            + "AND (ch.id IS NULL OR ch.delete_at IS NULL OR trim(ch.delete_at) = '') LIMIT 1"
        : "SELECT guild_id FROM guild_member WHERE character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readStageHash(Packet packet) {
    byte[] body = packet.body();
    if (body == null || body.length < 4) {
      return 0;
    }
    return (body[0] & 0xFF)
        | ((body[1] & 0xFF) << 8)
        | ((body[2] & 0xFF) << 16)
        | ((body[3] & 0xFF) << 24);
  }

  private static long toAppleMicros(long epochMillis) {
    if (epochMillis <= 0L) {
      return 0L;
    }
    return LoginProtocolCodec.appleMicroseconds(
        LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC));
  }

  private static boolean hasColumn(Connection conn, String table, String column)
      throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static void fillReadOnlyExpedition(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "guild_expedition_run")) {
        overrides.put("GuildName", "");
        overrides.put("GuildId", "");
        overrides.put("OidGuild", 0L);
        overrides.put("GuildLevel", 0L);
        overrides.put("RankNumber", 0L);
        overrides.put("JoinMemberCount", 0L);
        overrides.put("TotalPoint", 0L);
        overrides.put("RatingPoint", 0);
        return;
      }
      String sql = "SELECT r.guild_id, r.guild_name, COUNT(c.character_id), COALESCE(SUM(c.clear_points),0) "
          + "FROM guild_expedition_run r LEFT JOIN guild_expedition_contrib c ON c.run_id=r.run_id "
          + "WHERE EXISTS (SELECT 1 FROM guild_expedition_contrib me WHERE me.run_id=r.run_id AND me.character_id=?) "
          + "GROUP BY r.run_id ORDER BY r.run_id DESC LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            long pts = rs.getLong(4);
            overrides.put("OidGuild", rs.getLong(1));
            overrides.put("GuildId", rs.getString(2));
            overrides.put("GuildName", rs.getString(2));
            overrides.put("JoinMemberCount", rs.getLong(3));
            overrides.put("TotalPoint", pts);
            overrides.put("RatingPoint", (int) pts);
            overrides.put("RankNumber", computeGuildExpeditionRank(conn, pts));
            return;
          }
        }
      }
      overrides.put("GuildName", "");
      overrides.put("GuildId", "");
      overrides.put("OidGuild", 0L);
      overrides.put("JoinMemberCount", 0L);
      overrides.put("TotalPoint", 0L);
      overrides.put("RatingPoint", 0);
      overrides.put("RankNumber", 0L);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read expedition stats", failure);
    }
  }

  private static List<MemberShare> loadRawContributions(
      Connection conn, long runId, int guildId, int stageHash, String weekKey)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member")) {
      throw new BusinessRejectionException("Guild membership table unavailable");
    }
    String aliveJoin = hasAliveCharacterGuard(conn)
        ? "INNER JOIN game_character ch ON ch.id = c.character_id "
            + "AND (ch.delete_at IS NULL OR trim(ch.delete_at) = '') "
        : "";
    List<MemberShare> list = new ArrayList<>();
    String sql = "SELECT c.character_id, c.player_name, c.damage_dealt "
        + "FROM guild_expedition_contrib c "
        + "INNER JOIN guild_member gm ON gm.character_id = c.character_id AND gm.guild_id = ? "
        + aliveJoin
        + "WHERE c.run_id=? AND c.damage_dealt>0 "
        + "AND NOT EXISTS (SELECT 1 FROM guild_expedition_claim_lock l "
        + "WHERE l.character_id = c.character_id AND l.stage_hash = ? AND l.week_key = ?) "
        + "ORDER BY c.character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setLong(2, runId);
      ps.setInt(3, stageHash);
      ps.setString(4, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          list.add(new MemberShare(rs.getInt(1), rs.getString(2), rs.getLong(3), 0L));
        }
      }
    }
    return list;
  }

  private static void creditExpeditionWallet(
      Connection conn, long runId, int characterId, long diamonds, long now) throws SQLException {
    if (diamonds <= 0L) {
      return;
    }
    String sql = "INSERT INTO guild_expedition_wallet(character_id,diamonds,updated_at) "
        + "VALUES(?,?,?) ON CONFLICT(character_id) DO UPDATE SET "
        + "diamonds=diamonds+excluded.diamonds, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, diamonds);
      ps.setLong(3, now);
      ps.executeUpdate();
    }
    PvpMatchStore.creditWalletIfPresent(conn, characterId, 0L, diamonds);
    if (UnifiedGameLedgerRepository.enabled() && PvpMatchService.hasTable(conn, "game_character")) {
      long diaAfter = L072_TreasuryLedgerGuard.readCharacterDia(conn, characterId);
      String requestKey = "guild:exp:dia:" + runId + ":" + characterId;
      L072_TreasuryLedgerGuard.recordGuildRewardGrant(
          conn,
          OP_CLEAR_INFO,
          requestKey,
          characterId,
          "guild_expedition_reward",
          "DIA",
          diamonds,
          diaAfter);
    }
  }

  private static long computeGuildExpeditionRank(Connection conn, long myPoints)
      throws SQLException {
    String sql = "SELECT COUNT(*) + 1 FROM ("
        + "SELECT r.run_id, COALESCE(SUM(c.clear_points),0) AS pts "
        + "FROM guild_expedition_run r LEFT JOIN guild_expedition_contrib c ON c.run_id=r.run_id "
        + "GROUP BY r.run_id HAVING pts > ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, myPoints);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 1L;
      }
    }
  }

  public static byte[] encodeDistributeDiaRequest(
      int targetCharacterId, long amount, String requestKey) {
    PacketWriter writer = new PacketWriter();
    writer.u32(Integer.toUnsignedLong(targetCharacterId));
    writer.u64(amount);
    if (requestKey != null && !requestKey.isBlank()) {
      writer.bytes(RoleListBuilder.wstr(requestKey));
    }
    return writer.toByteArray();
  }

  public static byte[] encodeUpdateAuthorityRequest(Map<Integer, Integer> authorities) {
    PacketWriter writer = new PacketWriter();
    writer.u16(AUTH_MAP_FIELD_TAG).u16(P12BinaryWireCodec.MAP_TYPE_TAG);
    if (authorities == null || authorities.isEmpty()) {
      writer.u32(0L);
      return writer.toByteArray();
    }
    TreeMap<Integer, Integer> ordered = new TreeMap<>(authorities);
    writer.u32(ordered.size());
    for (Map.Entry<Integer, Integer> entry : ordered.entrySet()) {
      writer.u32(Integer.toUnsignedLong(entry.getKey()));
      writer.u32(Integer.toUnsignedLong(entry.getValue()));
    }
    return writer.toByteArray();
  }

  public static long depositGuildTreasuryDia(P12WaveStateDao dao, int guildId, long amount) {
    if (dao == null || guildId <= 0 || amount <= 0L) {
      throw new BusinessRejectionException("Invalid treasury deposit");
    }
    long now = System.currentTimeMillis();
    long balance = dao.runAtomic(true, conn -> depositGuildTreasuryDiaAtomic(conn, guildId, amount, now));
    GuildSync.refreshGuild(dao.database(), guildId);
    return balance;
  }

  private static long depositGuildTreasuryDiaAtomic(
      Connection conn, int guildId, long amount, long nowMs) throws SQLException {
    ensureSchema(conn);
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    String sql = "INSERT INTO guild_treasury_dia(guild_id,balance,updated_at) VALUES(?,?,?) "
        + "ON CONFLICT(guild_id) DO UPDATE SET balance=balance+excluded.balance, "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setLong(2, amount);
      ps.setLong(3, ts);
      ps.executeUpdate();
    }
    long balance = readTreasuryBalance(conn, guildId);
    if (UnifiedGameLedgerRepository.enabled()) {
      L072_TreasuryLedgerGuard.recordTreasuryDepositLedger(conn, guildId, amount, balance);
    }
    return balance;
  }

  public static long readGuildTreasuryDia(Database db, long guildId) {
    if (db == null || guildId <= 0L) {
      return 0L;
    }
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, "guild_treasury_dia")) {
        return 0L;
      }
      return readTreasuryBalance(conn, guildId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild treasury dia", failure);
    }
  }

  public static long readMemberReceivedDia(Database db, long guildId, long characterId) {
    if (db == null || guildId <= 0L || characterId <= 0L) {
      return 0L;
    }
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, "guild_dia_distribution")) {
        return 0L;
      }
      String sql = "SELECT COALESCE(SUM(amount),0) FROM guild_dia_distribution "
          + "WHERE guild_id=? AND target_character_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, guildId);
        ps.setLong(2, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read member received dia", failure);
    }
  }

  public static boolean isValidAuthorityKey(int keyId) {
    return VALID_AUTH_KEYS.contains(keyId);
  }

  public static boolean isValidAuthorityMask(int mask) {
    return mask >= 0 && (mask & ~AUTH_MASK_ALL) == 0;
  }

  public static int defaultAuthorityMask(int keyId) {
    if (keyId == AUTH_KEY_DISTRIBUTE_DIA) {
      return AUTH_MASK_MASTER;
    }
    return AUTH_MASK_MASTER | AUTH_MASK_MANAGER;
  }

  public static Map<Integer, Integer> defaultAuthorityMatrix() {
    TreeMap<Integer, Integer> defaults = new TreeMap<>();
    for (int keyId : ORDERED_AUTH_KEYS) {
      defaults.put(keyId, defaultAuthorityMask(keyId));
    }
    return defaults;
  }

  public static boolean hasAuthority(Connection conn, long guildId, String grade, int keyId)
      throws SQLException {
    boolean defaultManagerAllowed = (defaultAuthorityMask(keyId) & AUTH_MASK_MANAGER) != 0;
    return GuildDao.hasAuthority(
        conn, guildId, grade, authorityKeyName(keyId), defaultManagerAllowed);
  }

  public static boolean consumePendingAuthorityRefresh(long guildId) {
    return guildId > 0L && PENDING_AUTHORITY_REFRESH.remove(guildId);
  }

  public static List<Map<String, Object>> readGuildManagementAuthorityWire(
      Database db, long guildId) {
    if (db == null || guildId <= 0L) {
      return List.of();
    }
    try (Connection conn = db.open()) {
      Map<Integer, Integer> effective = readEffectiveAuthorityMap(conn, guildId);
      List<Map<String, Object>> wire = new ArrayList<>(effective.size());
      for (Map.Entry<Integer, Integer> entry : effective.entrySet()) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("Key", (long) entry.getKey());
        item.put("Value", (long) entry.getValue());
        wire.add(item);
      }
      return wire;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild management authority", failure);
    }
  }

  private static Map<Integer, Integer> readEffectiveAuthorityMap(Connection conn, long guildId)
      throws SQLException {
    if (guildId <= 0L) {
      return Map.of();
    }
    if (!PvpMatchService.hasTable(conn, "guild_management_authority")) {
      return defaultAuthorityMatrix();
    }
    Map<Integer, Integer> persisted = loadAuthorityMap(conn, guildId);
    return persisted.isEmpty() ? defaultAuthorityMatrix() : persisted;
  }

  private record DistributeDiaRequest(int targetCharacterId, long amount, String requestKey) {}

  private record ActorGuild(int guildId, String grade) {}

  private static void handleDistributeDia(
      P12WaveStateDao dao, int actorCharacterId, byte[] body, Map<String, Object> overrides) {
    DistributeDiaRequest req = parseDistributeDiaRequest(body);
    if (req == null) {
      overrides.put("Result", "INVALID_PAYLOAD");
      return;
    }
    if (req.amount() <= 0L || req.amount() > Integer.MAX_VALUE) {
      overrides.put("Result", "INVALID_AMOUNT");
      return;
    }
    if (actorCharacterId <= 0) {
      overrides.put("Result", "UNAUTHORIZED");
      return;
    }
    try {
      int syncedGuildId = dao.runAtomic(true, conn -> distributeDiaAtomic(conn, actorCharacterId, req));
      overrides.put("Result", "OK");
      if (syncedGuildId > 0) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId);
      }
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", rejected.getMessage());
    }
  }

  private static int distributeDiaAtomic(
      Connection conn, int actorCharacterId, DistributeDiaRequest req) throws SQLException {
    ensureSchema(conn);
    ActorGuild actor = loadAuthorizedActor(conn, actorCharacterId, false);
    if (!canDistributeDia(conn, actor)) {
      throw new BusinessRejectionException("UNAUTHORIZED");
    }
    if (!isGuildMember(conn, actor.guildId(), req.targetCharacterId())) {
      throw new BusinessRejectionException("TARGET_NOT_IN_GUILD");
    }
    if (hasDistributionKey(conn, req.requestKey())) {
      throw new BusinessRejectionException("DUPLICATE_REQUEST");
    }
    long now = System.currentTimeMillis();
    L072_TreasuryLedgerGuard.enforceDistributeDiaQuota(conn, actor.guildId(), req.amount(), now);
    L072_TreasuryLedgerGuard.assertWalletHeadroom(conn, req.targetCharacterId(), 0L, req.amount());
    deductTreasuryDia(conn, actor.guildId(), req.amount(), now);
    long treasuryAfter = readTreasuryBalance(conn, actor.guildId());
    long targetDiaAfter = creditCharacterDia(conn, req.targetCharacterId(), req.amount());
    recordDiaDistribution(conn, req.requestKey(), actor.guildId(), actorCharacterId,
        req.targetCharacterId(), req.amount(), now);
    var ledger = new UnifiedGameLedgerRepository(
        conn, OP_GUILD_DISTRIBUTE_DIA, "guild:dia:dist:" + req.requestKey());
    ledger.transfer(
        "guild:" + actor.guildId(),
        UnifiedGameLedgerRepository.player(req.targetCharacterId()),
        "DIA",
        0L,
        req.amount(),
        treasuryAfter,
        targetDiaAfter);
    return actor.guildId();
  }

  private static DistributeDiaRequest parseDistributeDiaRequest(byte[] body) {
    if (body == null || body.length < 12) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    int targetCharacterId = (int) reader.u32();
    long amount = reader.u64();
    if (targetCharacterId <= 0) {
      return null;
    }
    String requestKey;
    if (reader.remaining() == 0) {
      requestKey = "auto:" + targetCharacterId + ":" + amount + ":" + UUID.randomUUID();
    } else {
      requestKey = readStrictWideString(reader);
      if (requestKey == null || requestKey.isBlank() || reader.remaining() != 0) {
        return null;
      }
    }
    return new DistributeDiaRequest(targetCharacterId, amount, requestKey);
  }

  private static String readStrictWideString(PacketReader reader) {
    if (reader.remaining() < 2) {
      return null;
    }
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      return null;
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      return null;
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static ActorGuild loadAuthorizedActor(
      Connection conn, int actorCharacterId, boolean masterOnly) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member") || !hasGuildMemberGradeColumn(conn)) {
      throw new BusinessRejectionException("UNAUTHORIZED");
    }
    int guildId = 0;
    String grade = "";
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT guild_id, grade FROM guild_member WHERE character_id=?")) {
      ps.setInt(1, actorCharacterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          guildId = rs.getInt(1);
          grade = rs.getString(2);
        }
      }
    }
    if (guildId <= 0 || isNoviceGuild(conn, guildId)) {
      throw new BusinessRejectionException("UNAUTHORIZED");
    }
    if (masterOnly && !"MASTER".equals(grade)) {
      throw new BusinessRejectionException("UNAUTHORIZED");
    }
    return new ActorGuild(guildId, grade == null ? "" : grade);
  }

  private static boolean isNoviceGuild(Connection conn, int guildId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_guild")) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT novice FROM game_guild WHERE id=?")) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return !rs.next() || rs.getInt(1) != 0;
      }
    }
  }

  private static boolean canDistributeDia(Connection conn, ActorGuild actor) throws SQLException {
    return hasAuthority(conn, actor.guildId(), actor.grade(), AUTH_KEY_DISTRIBUTE_DIA);
  }

  private static boolean isGuildMember(Connection conn, int guildId, int targetCharacterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM guild_member WHERE character_id=? AND guild_id=?")) {
      ps.setInt(1, targetCharacterId);
      ps.setInt(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasDistributionKey(Connection conn, String requestKey) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM guild_dia_distribution WHERE request_key=?")) {
      ps.setString(1, requestKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void deductTreasuryDia(Connection conn, int guildId, long amount, long now)
      throws SQLException {
    String sql = "UPDATE guild_treasury_dia SET balance = balance - ?, updated_at = ? "
        + "WHERE guild_id = ? AND balance >= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, amount);
      ps.setLong(2, now);
      ps.setInt(3, guildId);
      ps.setLong(4, amount);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("INSUFFICIENT_DIA");
      }
    }
  }

  private static long readTreasuryBalance(Connection conn, long guildId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT balance FROM guild_treasury_dia WHERE guild_id=?")) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long creditCharacterDia(Connection conn, int targetCharacterId, long amount)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      throw new BusinessRejectionException("TARGET_NOT_FOUND");
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE game_character SET dia = dia + ? WHERE id = ? AND dia + ? <= 2147483647")) {
      ps.setLong(1, amount);
      ps.setInt(2, targetCharacterId);
      ps.setLong(3, amount);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("TARGET_NOT_FOUND");
      }
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT dia FROM game_character WHERE id = ?")) {
      ps.setInt(1, targetCharacterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("TARGET_NOT_FOUND");
        }
        return rs.getLong(1);
      }
    }
  }

  private static void recordDiaDistribution(
      Connection conn, String requestKey, int guildId, int actorCharacterId,
      int targetCharacterId, long amount, long now) throws SQLException {
    String sql = "INSERT INTO guild_dia_distribution("
        + "request_key,guild_id,actor_character_id,target_character_id,amount,created_at) "
        + "VALUES(?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, requestKey);
      ps.setInt(2, guildId);
      ps.setInt(3, actorCharacterId);
      ps.setInt(4, targetCharacterId);
      ps.setLong(5, amount);
      ps.setLong(6, now);
      ps.executeUpdate();
    }
  }

  private static void handleUpdateManagementAuthority(
      P12WaveStateDao dao, int actorCharacterId, byte[] rawBody, byte[] body,
      Map<String, Object> overrides) {
    if (rawBody == null || rawBody.length == 0) {
      rejectAuthorityUpdate(overrides, true);
      return;
    }
    Map<Integer, Integer> requested = parseUpdateAuthorityRequest(body);
    if (requested == null || requested.isEmpty() || actorCharacterId <= 0) {
      rejectAuthorityUpdate(dao, actorCharacterId, overrides);
      return;
    }
    try {
      long[] updatedGuildId = new long[1];
      long[] syncedGuildId = {0L};
      Map<Integer, Integer> persisted = dao.runAtomic(true, conn -> {
        ensureSchema(conn);
        ActorGuild actor = loadAuthorizedActor(conn, actorCharacterId, true);
        upsertAuthorityEntries(conn, actor.guildId(), requested, System.currentTimeMillis());
        updatedGuildId[0] = actor.guildId();
        syncedGuildId[0] = actor.guildId();
        return loadAuthorityMap(conn, actor.guildId());
      });
      if (updatedGuildId[0] > 0L) {
        PENDING_AUTHORITY_REFRESH.add(updatedGuildId[0]);
      }
      overrides.put("Result", 0);
      overrides.put("ManagementAuthorityList", toAuthorityContainerPayload(persisted));
      overrides.remove("zenith.suppressUnresolvedReply");
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
    } catch (BusinessRejectionException rejected) {
      rejectAuthorityUpdate(overrides, true);
    }
  }

  private static void rejectAuthorityUpdate(Map<String, Object> overrides, boolean suppressReply) {
    overrides.put("Result", 1);
    if (suppressReply) {
      overrides.put("zenith.suppressUnresolvedReply", true);
    } else {
      overrides.put("ManagementAuthorityList", toAuthorityContainerPayload(Map.of()));
      overrides.remove("zenith.suppressUnresolvedReply");
    }
  }

  private static void rejectAuthorityUpdate(
      P12WaveStateDao dao, int actorCharacterId, Map<String, Object> overrides) {
    Map<Integer, Integer> current = readCurrentAuthorityMapReadOnly(dao, actorCharacterId);
    overrides.put("Result", 1);
    overrides.put("ManagementAuthorityList", toAuthorityContainerPayload(current));
    overrides.remove("zenith.suppressUnresolvedReply");
  }

  private static Map<Integer, Integer> readCurrentAuthorityMapReadOnly(
      P12WaveStateDao dao, int actorCharacterId) {
    if (dao == null || actorCharacterId <= 0) {
      return Map.of();
    }
    try (Connection conn = dao.database().open()) {
      long guildId = lookupReadOnlyGuildId(conn, actorCharacterId);
      if (guildId <= 0L) {
        return Map.of();
      }
      return readEffectiveAuthorityMap(conn, guildId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read current guild management authority", failure);
    }
  }

  private static Map<Integer, Integer> parseUpdateAuthorityRequest(byte[] body) {
    if (body == null || body.length < 8) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    int firstWord = reader.u16();
    int secondWord = reader.u16();
    long count;
    if (secondWord == P12BinaryWireCodec.MAP_TYPE_TAG && body.length >= 8) {
      count = reader.u32();
    } else {
      reader = new PacketReader(body);
      count = reader.u32();
    }
    if (count <= 0L || count > MAX_AUTH_ENTRIES || reader.remaining() != count * 8L) {
      return null;
    }
    TreeMap<Integer, Integer> result = new TreeMap<>();
    for (int i = 0; i < count; i++) {
      int keyId = (int) reader.u32();
      int mask = (int) reader.u32();
      if (!isValidAuthorityKey(keyId) || !isValidAuthorityMask(mask)) {
        return null;
      }
      result.put(keyId, mask);
    }
    return result;
  }

  private static void upsertAuthorityEntries(
      Connection conn, int guildId, Map<Integer, Integer> entries, long now) throws SQLException {
    String sql = "INSERT INTO guild_management_authority("
        + "guild_id,authority_key,granted_mask,updated_at) VALUES(?,?,?,?) "
        + "ON CONFLICT(guild_id,authority_key) DO UPDATE SET "
        + "granted_mask=excluded.granted_mask, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (Map.Entry<Integer, Integer> entry : entries.entrySet()) {
        ps.setInt(1, guildId);
        ps.setString(2, authorityKeyName(entry.getKey()));
        ps.setInt(3, entry.getValue());
        ps.setLong(4, now);
        ps.executeUpdate();
      }
    }
  }

  private static Map<Integer, Integer> loadAuthorityMap(Connection conn, long guildId)
      throws SQLException {
    TreeMap<Integer, Integer> map = new TreeMap<>();
    String sql = "SELECT authority_key, granted_mask FROM guild_management_authority "
        + "WHERE guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int keyId = authorityKeyId(rs.getString(1));
          if (keyId > 0) {
            map.put(keyId, rs.getInt(2));
          }
        }
      }
    }
    return map;
  }

  private static P12BinaryWireCodec.ContainerPayload toAuthorityContainerPayload(
      Map<Integer, Integer> persisted) {
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(persisted.size());
    for (Map.Entry<Integer, Integer> entry : persisted.entrySet()) {
      entries.add(new AbstractMap.SimpleImmutableEntry<>(
          int32Le(entry.getKey()), int32Le(entry.getValue())));
    }
    return P12BinaryWireCodec.ContainerPayload.mapOf(entries);
  }

  private static byte[] int32Le(int value) {
    return new byte[] {
      (byte) (value & 0xFF),
      (byte) ((value >>> 8) & 0xFF),
      (byte) ((value >>> 16) & 0xFF),
      (byte) ((value >>> 24) & 0xFF)
    };
  }

  public static String authorityKeyName(int keyId) {
    return switch (keyId) {
      case AUTH_KEY_KICK -> "KICK";
      case AUTH_KEY_NOTICE -> "NOTICE";
      case AUTH_KEY_PROMOTION -> "PROMOTION";
      case AUTH_KEY_RECRUIT -> "RECRUIT";
      case AUTH_KEY_SIEGE -> "SIEGE";
      case AUTH_KEY_DISTRIBUTE_DIA -> "DISTRIBUTE_DIA";
      case AUTH_KEY_MEMO -> "MEMO";
      default -> "AUTH_" + keyId;
    };
  }

  public static int authorityKeyId(String keyName) {
    if (keyName == null || keyName.isBlank()) {
      return 0;
    }
    return switch (keyName) {
      case "KICK" -> AUTH_KEY_KICK;
      case "NOTICE" -> AUTH_KEY_NOTICE;
      case "PROMOTION" -> AUTH_KEY_PROMOTION;
      case "RECRUIT" -> AUTH_KEY_RECRUIT;
      case "SIEGE" -> AUTH_KEY_SIEGE;
      case "DISTRIBUTE_DIA" -> AUTH_KEY_DISTRIBUTE_DIA;
      case "MEMO" -> AUTH_KEY_MEMO;
      default -> parseGenericAuthorityId(keyName);
    };
  }

  private static int parseGenericAuthorityId(String keyName) {
    if (!keyName.startsWith("AUTH_")) {
      return 0;
    }
    try {
      int parsed = Integer.parseInt(keyName.substring(5));
      return Math.max(0, parsed);
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }

  record GuildMemberContext(int guildId, String grade, int level, boolean novice) {}

  public static String siegeCycleKey(long nowMillis) {
    return RaidInstanceService.weekKey(Instant.ofEpochMilli(nowMillis));
  }

  public static void occupySiegeZone(
      P12WaveStateDao dao, int guildId, int zoneId, boolean isAttackWin) {
    if (dao == null || guildId <= 0 || zoneId <= 0) {
      throw new BusinessRejectionException("Invalid siege zone occupation request");
    }
    long nowSec = System.currentTimeMillis() / 1000L;
    dao.runAtomic(true, conn -> {
      occupySiegeZoneAtomic(conn, guildId, zoneId, isAttackWin, nowSec);
      return null;
    });
    GuildSync.refreshGuild(dao.database(), guildId);
  }

  private static void occupySiegeZoneAtomic(
      Connection conn, int guildId, int zoneId, boolean isAttackWin, long nowSec)
      throws SQLException {
    ensureSchema(conn);
    String zoneSql = "INSERT INTO guild_siege_zone(zone_id,owner_guild_id,occupied_at,state) "
        + "VALUES(?,?,?,'OCCUPIED') ON CONFLICT(zone_id) DO UPDATE SET "
        + "owner_guild_id=excluded.owner_guild_id, occupied_at=excluded.occupied_at, state='OCCUPIED'";
    try (PreparedStatement ps = conn.prepareStatement(zoneSql)) {
      ps.setInt(1, zoneId);
      ps.setInt(2, guildId);
      ps.setLong(3, nowSec);
      ps.executeUpdate();
    }
    String winCol = isAttackWin ? "attack_win_count" : "defence_win_count";
    String statsSql = "INSERT INTO guild_siege_stats(guild_id," + winCol + ") VALUES(?,1) "
        + "ON CONFLICT(guild_id) DO UPDATE SET " + winCol + "=" + winCol + "+1";
    try (PreparedStatement ps = conn.prepareStatement(statsSql)) {
      ps.setInt(1, guildId);
      ps.executeUpdate();
    }
  }

  public static void recordSiegeAttendance(
      P12WaveStateDao dao, int guildId, int characterId, int zoneId) {
    if (dao == null || guildId <= 0 || characterId <= 0 || zoneId <= 0) {
      throw new BusinessRejectionException("Invalid siege attendance record");
    }
    long nowSec = System.currentTimeMillis() / 1000L;
    dao.runAtomic(true, conn -> {
      recordSiegeAttendanceAtomic(conn, guildId, characterId, zoneId, nowSec);
      return null;
    });
    GuildSync.refreshGuild(dao.database(), guildId);
  }

  private static void recordSiegeAttendanceAtomic(
      Connection conn, int guildId, int characterId, int zoneId, long nowSec)
      throws SQLException {
    ensureSchema(conn);
    requireGuildMember(conn, guildId, characterId);
    String existing = loadAttendedZones(conn, guildId, characterId);
    String merged = mergeAttendedZone(existing, zoneId, nowSec);
    String sql = "INSERT INTO guild_siege_member_progress(guild_id,character_id,attended_zones) "
        + "VALUES(?,?,?) ON CONFLICT(guild_id,character_id) DO UPDATE SET attended_zones=excluded.attended_zones";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      ps.setString(3, merged);
      ps.executeUpdate();
    }
  }

  private static void handleWithdrawSiegeZone(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    int zoneId = parseZoneId(body);
    if (characterId <= 0 || zoneId <= 0) {
      overrides.put("Result", "INVALID_PAYLOAD");
      return;
    }
    try {
      long[] syncedGuildId = {0L};
      String outcome = dao.runAtomic(true, conn -> {
        GuildMemberContext ctx = requireSiegeOfficer(conn, characterId);
        ensureSchema(conn);
        overrides.put("OidGuild", (long) ctx.guildId());
        String sql = "UPDATE guild_siege_zone SET state='WITHDRAWN' "
            + "WHERE zone_id=? AND owner_guild_id=? AND state='OCCUPIED'";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
          ps.setInt(1, zoneId);
          ps.setInt(2, ctx.guildId());
          if (ps.executeUpdate() == 0) {
            throw new BusinessRejectionException("NOT_OCCUPIED");
          }
        }
        syncedGuildId[0] = ctx.guildId();
        return "OK";
      });
      overrides.put("Result", outcome);
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", rejected.getMessage());
    }
  }

  private static void handleBidSiege(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (characterId <= 0 || body == null || body.length < 8) {
      overrides.put("Result", 1);
      return;
    }
    int zoneId = readLeInt(body, 0);
    int bidPoint = readLeInt(body, 4);
    if (zoneId <= 0 || bidPoint <= 0) {
      overrides.put("Result", 1);
      return;
    }
    long now = System.currentTimeMillis();
    String cycleKey = siegeCycleKey(now);
    try {
      long[] syncedGuildId = {0L};
      dao.runAtomic(true, conn -> {
        int maxZoneId = readGuildRulePositiveInt(
            conn, DEFAULT_MAX_SIEGE_ZONE_ID, Integer.MAX_VALUE, "MaxSiegeZoneId", "SiegeMaxZoneId");
        int maxBidPoint = readGuildRulePositiveInt(
            conn, DEFAULT_MAX_SIEGE_BID_POINT, Integer.MAX_VALUE - 1, "MaxSiegeBidPoint", "SiegeMaxBidPoint");
        if (zoneId > maxZoneId || bidPoint > maxBidPoint) {
          throw new BusinessRejectionException("INVALID_PARAM");
        }
        GuildMemberContext ctx = requireSiegeOfficer(conn, characterId);
        ensureSchema(conn);
        overrides.put("OidGuild", (long) ctx.guildId());
        long prevBid = readExistingBid(conn, cycleKey, zoneId, ctx.guildId());
        if (bidPoint <= prevBid) {
          throw new BusinessRejectionException("BID_TOO_LOW");
        }
        long delta = (long) bidPoint - prevBid;
        ensureGuildSiegeStatsRow(conn, ctx.guildId());
        if (!debitGuildSiegePoint(conn, ctx.guildId(), delta)) {
          throw new BusinessRejectionException("INSUFFICIENT_POINT");
        }
        upsertGuildSiegeBid(conn, cycleKey, zoneId, ctx.guildId(), bidPoint, now / 1000L);
        syncedGuildId[0] = ctx.guildId();
        refundOutbidGuilds(conn, cycleKey, zoneId, ctx.guildId(), bidPoint);
        return null;
      });
      overrides.put("Result", 0);
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", mapBidRejectionResult(rejected.getMessage()));
    }
  }

  private static int mapBidRejectionResult(String reason) {
    if ("INVALID_PARAM".equals(reason)) {
      return 1;
    }
    if ("BID_TOO_LOW".equals(reason)) {
      return 3;
    }
    if ("INSUFFICIENT_POINT".equals(reason)) {
      return 4;
    }
    return 2;
  }

  public static long refundSiegeBids(
      P12WaveStateDao dao, String cycleKey, int zoneId, int winnerGuildId) {
    if (dao == null || cycleKey == null || cycleKey.isBlank() || zoneId <= 0) {
      return 0L;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      List<long[]> toRefund = new ArrayList<>();
      String query = winnerGuildId > 0
          ? "SELECT guild_id, bid_point FROM guild_siege_bid "
              + "WHERE cycle_key=? AND zone_id=? AND guild_id!=?"
          : "SELECT guild_id, bid_point FROM guild_siege_bid WHERE cycle_key=? AND zone_id=?";
      try (PreparedStatement ps = conn.prepareStatement(query)) {
        ps.setString(1, cycleKey);
        ps.setInt(2, zoneId);
        if (winnerGuildId > 0) {
          ps.setInt(3, winnerGuildId);
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            toRefund.add(new long[] {rs.getInt(1), rs.getLong(2)});
          }
        }
      }
      long totalRefunded = 0L;
      for (long[] row : toRefund) {
        int guildId = (int) row[0];
        long amount = row[1];
        if (amount > 0L) {
          creditGuildSiegePoint(conn, guildId, amount);
          totalRefunded += amount;
        }
        deleteSiegeBid(conn, cycleKey, zoneId, guildId);
      }
      return totalRefunded;
    });
  }

  private static boolean debitGuildSiegePoint(Connection conn, int guildId, long delta)
      throws SQLException {
    if (delta <= 0L) {
      return false;
    }
    String sql = "UPDATE guild_siege_stats SET point=point-? WHERE guild_id=? AND point>=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, delta);
      ps.setInt(2, guildId);
      ps.setLong(3, delta);
      return ps.executeUpdate() == 1;
    }
  }

  private static void upsertGuildSiegeBid(
      Connection conn, String cycleKey, int zoneId, int guildId, int bidPoint, long nowSec)
      throws SQLException {
    String sql = "INSERT INTO guild_siege_bid(cycle_key,zone_id,guild_id,bid_point,updated_at) "
        + "VALUES(?,?,?,?,?) ON CONFLICT(cycle_key,zone_id,guild_id) "
        + "DO UPDATE SET bid_point=excluded.bid_point, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, cycleKey);
      ps.setInt(2, zoneId);
      ps.setInt(3, guildId);
      ps.setInt(4, bidPoint);
      ps.setLong(5, nowSec);
      ps.executeUpdate();
    }
  }

  private static void creditGuildSiegePoint(Connection conn, int guildId, long delta)
      throws SQLException {
    if (delta <= 0L) {
      return;
    }
    String sql = "INSERT INTO guild_siege_stats(guild_id,point) VALUES(?,?) "
        + "ON CONFLICT(guild_id) DO UPDATE SET point=point+excluded.point";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setLong(2, delta);
      ps.executeUpdate();
    }
  }

  private static void refundOutbidGuilds(
      Connection conn, String cycleKey, int zoneId, int bidderGuildId, int bidPoint)
      throws SQLException {
    List<long[]> outbid = new ArrayList<>();
    String sql = "SELECT guild_id, bid_point FROM guild_siege_bid "
        + "WHERE cycle_key=? AND zone_id=? AND guild_id!=? AND bid_point<?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, cycleKey);
      ps.setInt(2, zoneId);
      ps.setInt(3, bidderGuildId);
      ps.setInt(4, bidPoint);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          outbid.add(new long[] {rs.getInt(1), rs.getLong(2)});
        }
      }
    }
    for (long[] row : outbid) {
      int otherGuildId = (int) row[0];
      long refund = row[1];
      if (refund > 0L) {
        creditGuildSiegePoint(conn, otherGuildId, refund);
      }
      deleteSiegeBid(conn, cycleKey, zoneId, otherGuildId);
    }
  }

  private static void deleteSiegeBid(
      Connection conn, String cycleKey, int zoneId, int guildId) throws SQLException {
    String sql = "DELETE FROM guild_siege_bid WHERE cycle_key=? AND zone_id=? AND guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, cycleKey);
      ps.setInt(2, zoneId);
      ps.setInt(3, guildId);
      ps.executeUpdate();
    }
  }

  private static void handleGetSiegeEntry(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    int zoneFilter = (body != null && body.length >= 4) ? readLeInt(body, 0) : 0;
    long nowSec = System.currentTimeMillis() / 1000L;
    String cycleKey = siegeCycleKey(nowSec * 1000L);
    try (Connection conn = dao.database().open()) {
      overrides.put("OidGuild", lookupReadOnlyGuildId(conn, characterId));
      boolean hasZones = PvpMatchService.hasTable(conn, "guild_siege_zone");
      boolean hasBids = PvpMatchService.hasTable(conn, "guild_siege_bid");
      if (!hasZones && !hasBids) {
        overrides.put("RedTeamList", ContainerPayload.mapOf(List.of()));
        overrides.put("BlueTeamList", ContainerPayload.mapOf(List.of()));
        overrides.put("History", ContainerPayload.mapOf(List.of()));
        overrides.put("ElapsedCurrentStepSeconds", 0.0F);
        return;
      }
      long[] earliestSec = {Long.MAX_VALUE};
      List<Map.Entry<byte[], byte[]>> blue = hasZones
          ? readZoneMapEntries(conn, zoneFilter, true, earliestSec) : List.of();
      List<Map.Entry<byte[], byte[]>> history = hasZones
          ? readZoneMapEntries(conn, zoneFilter, false, earliestSec) : List.of();
      List<Map.Entry<byte[], byte[]>> red = hasBids
          ? readTopBidEntries(conn, cycleKey, zoneFilter, earliestSec) : List.of();
      float elapsed = earliestSec[0] == Long.MAX_VALUE
          ? 0.0F : (float) Math.max(0L, nowSec - earliestSec[0]);
      overrides.put("RedTeamList", ContainerPayload.mapOf(red));
      overrides.put("BlueTeamList", ContainerPayload.mapOf(blue));
      overrides.put("History", ContainerPayload.mapOf(history));
      overrides.put("ElapsedCurrentStepSeconds", elapsed);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read siege entry", failure);
    }
  }

  private static void handleDonateSiegePoint(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (characterId <= 0 || body == null || body.length < 4) {
      overrides.put("Result", 1);
      return;
    }
    int amount = readLeInt(body, 0);
    if (amount <= 0 || amount > MAX_SINGLE_DONATE_POINT) {
      overrides.put("Result", 1);
      return;
    }
    long now = System.currentTimeMillis();
    long nowSec = now / 1000L;
    String cycleKey = siegeCycleKey(now);
    try {
      long[] syncedGuildId = {0L};
      boolean[] goldDebited = {false};
      dao.runAtomic(true, conn -> {
        GuildMemberContext ctx = requireSiegeMember(conn, characterId);
        ensureSchema(conn);
        overrides.put("OidGuild", (long) ctx.guildId());
        int maxWeeklyDonate = readGuildRulePositiveInt(
            conn, DEFAULT_MAX_WEEKLY_DONATE_POINT, Integer.MAX_VALUE,
            "SiegeMaxWeeklyDonatePoint", "MaxWeeklyDonateSiegePoint");
        long currentWeekly = readMemberWeeklyDonate(conn, ctx.guildId(), characterId, cycleKey);
        if (currentWeekly + amount > maxWeeklyDonate) {
          throw new BusinessRejectionException("DONATE_LIMIT_EXCEEDED");
        }
        long goldPerPoint = readGuildRulePositiveLong(
            conn, DEFAULT_DONATE_GOLD_PER_POINT, Long.MAX_VALUE,
            "SiegeDonateGoldPerPoint", "DonateSiegeGoldPerPoint");
        long goldCost = computeGoldCost(amount, goldPerPoint);
        if (!debitCharacterGold(conn, characterId, goldCost)) {
          throw new BusinessRejectionException("INSUFFICIENT_GOLD");
        }
        if (goldCost > 0L) {
          goldDebited[0] = true;
          if (UnifiedGameLedgerRepository.enabled()) {
            long goldAfter = L072_TreasuryLedgerGuard.readCharacterGold(conn, characterId);
            String requestKey = "guild:siege:donate:" + ctx.guildId() + ":" + characterId + ":"
                + now + ":" + UUID.randomUUID();
            L072_TreasuryLedgerGuard.recordGuildGoldSink(
                conn,
                OP_GUILD_DONATE_SIEGE_POINT,
                requestKey,
                characterId,
                "guild_siege_donate",
                goldCost,
                goldAfter);
          }
        }
        creditGuildSiegeDonate(conn, ctx.guildId(), amount, nowSec, cycleKey);
        creditMemberSiegeDonate(conn, ctx.guildId(), characterId, amount, cycleKey);
        GuildRankStore.addMemberWeeklyWarPointAtomic(
            conn, GuildRankStore.currentWeekKey(), ctx.guildId(), characterId, amount, nowSec * 1000L);
        syncedGuildId[0] = ctx.guildId();
        return null;
      });
      overrides.put("Result", 0);
      if (goldDebited[0]) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", mapDonateRejectionResult(rejected.getMessage()));
    }
  }

  private static int mapDonateRejectionResult(String reason) {
    if ("INVALID_PARAM".equals(reason)) {
      return 1;
    }
    if ("INSUFFICIENT_GOLD".equals(reason)) {
      return 4;
    }
    if ("DONATE_LIMIT_EXCEEDED".equals(reason)) {
      return 5;
    }
    return 2;
  }

  private static long computeGoldCost(int amount, long goldPerPoint) {
    try {
      return Math.multiplyExact((long) amount, goldPerPoint);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("INVALID_PARAM");
    }
  }

  private static long readMemberWeeklyDonate(
      Connection conn, int guildId, int characterId, String cycleKey) throws SQLException {
    String sql = "SELECT weekly_donate_coin, weekly_cycle_key FROM guild_siege_member_progress "
        + "WHERE guild_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || !cycleKey.equals(rs.getString(2))) {
          return 0L;
        }
        return Math.max(0L, rs.getLong(1));
      }
    }
  }

  private static void creditGuildSiegeDonate(
      Connection conn, int guildId, int amount, long nowSec, String cycleKey) throws SQLException {
    boolean sameWeek = isGuildDonateSameCycle(conn, guildId, cycleKey);
    String weeklyExpr = sameWeek
        ? "weekly_donate_war_point+excluded.weekly_donate_war_point"
        : "excluded.weekly_donate_war_point";
    String statsSql = "INSERT INTO guild_siege_stats("
        + "guild_id,point,weekly_donate_war_point,weekly_donate_war_point_time) "
        + "VALUES(?,?,?,?) ON CONFLICT(guild_id) DO UPDATE SET "
        + "point=point+excluded.point, "
        + "weekly_donate_war_point=" + weeklyExpr + ", "
        + "weekly_donate_war_point_time=excluded.weekly_donate_war_point_time";
    try (PreparedStatement ps = conn.prepareStatement(statsSql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, amount);
      ps.setInt(3, amount);
      ps.setLong(4, nowSec);
      ps.executeUpdate();
    }
  }

  private static boolean isGuildDonateSameCycle(
      Connection conn, int guildId, String cycleKey) throws SQLException {
    String sql = "SELECT weekly_donate_war_point_time FROM guild_siege_stats WHERE guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        long lastSec = rs.getLong(1);
        return lastSec > 0L && cycleKey.equals(siegeCycleKey(lastSec * 1000L));
      }
    }
  }

  private static void creditMemberSiegeDonate(
      Connection conn, int guildId, int characterId, int amount, String cycleKey)
      throws SQLException {
    String memberSql = "INSERT INTO guild_siege_member_progress("
        + "guild_id,character_id,total_siege_point,weekly_siege_point,"
        + "weekly_donate_coin,weekly_cycle_key) "
        + "VALUES(?,?,?,?,?,?) ON CONFLICT(guild_id,character_id) DO UPDATE SET "
        + "total_siege_point=total_siege_point+excluded.total_siege_point, "
        + "weekly_siege_point=CASE WHEN weekly_cycle_key=excluded.weekly_cycle_key "
        + "THEN weekly_siege_point+excluded.weekly_siege_point ELSE excluded.weekly_siege_point END, "
        + "weekly_donate_coin=CASE WHEN weekly_cycle_key=excluded.weekly_cycle_key "
        + "THEN weekly_donate_coin+excluded.weekly_donate_coin ELSE excluded.weekly_donate_coin END, "
        + "weekly_cycle_key=excluded.weekly_cycle_key";
    try (PreparedStatement ps = conn.prepareStatement(memberSql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      ps.setInt(3, amount);
      ps.setInt(4, amount);
      ps.setInt(5, amount);
      ps.setString(6, cycleKey);
      ps.executeUpdate();
    }
  }

  private static void handleBanSiegeSkills(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    List<Integer> skills = parseSkillIds(body);
    if (characterId <= 0 || skills.isEmpty()) {
      overrides.put("Result", 1);
      return;
    }
    long now = System.currentTimeMillis();
    String cycleKey = siegeCycleKey(now);
    String csv = joinInts(skills);
    try {
      long[] syncedGuildId = {0L};
      dao.runAtomic(true, conn -> {
        GuildMemberContext ctx = requireSiegeOfficer(conn, characterId);
        ensureSchema(conn);
        overrides.put("OidGuild", (long) ctx.guildId());
        String sql = "INSERT INTO guild_siege_ban_skill(guild_id,cycle_key,skill_list,updated_at) "
            + "VALUES(?,?,?,?) ON CONFLICT(guild_id,cycle_key) DO UPDATE SET "
            + "skill_list=excluded.skill_list, updated_at=excluded.updated_at";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
          ps.setInt(1, ctx.guildId());
          ps.setString(2, cycleKey);
          ps.setString(3, csv);
          ps.setLong(4, now / 1000L);
          ps.executeUpdate();
        }
        syncedGuildId[0] = ctx.guildId();
        return null;
      });
      overrides.put("Result", 0);
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 2);
    }
  }

  private static void handleReceiveSiegeReward(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    int zoneId = parseZoneId(body);
    if (characterId <= 0 || zoneId <= 0) {
      overrides.put("Result", 1);
      return;
    }
    long now = System.currentTimeMillis();
    long nowSec = now / 1000L;
    String cycleKey = siegeCycleKey(now);
    try {
      long[] syncedGuildId = {0L};
      dao.runAtomic(true, conn -> {
        GuildMemberContext ctx = requireSiegeMember(conn, characterId);
        ensureSchema(conn);
        overrides.put("OidGuild", (long) ctx.guildId());
        if (!isZoneOccupiedByGuild(conn, zoneId, ctx.guildId())) {
          throw new BusinessRejectionException("NOT_OCCUPIED");
        }
        String attended = loadAttendedZones(conn, ctx.guildId(), characterId);
        if (!hasAttendedZone(attended, zoneId, cycleKey)) {
          throw new BusinessRejectionException("NOT_ATTENDED");
        }
        String lockSql = "INSERT OR IGNORE INTO guild_siege_reward_claim("
            + "character_id,cycle_key,zone_id,guild_id,claimed_at) VALUES(?,?,?,?,?)";
        try (PreparedStatement ps = conn.prepareStatement(lockSql)) {
          ps.setInt(1, characterId);
          ps.setString(2, cycleKey);
          ps.setInt(3, zoneId);
          ps.setInt(4, ctx.guildId());
          ps.setLong(5, nowSec);
          if (ps.executeUpdate() == 0) {
            throw new BusinessRejectionException("ALREADY_CLAIMED");
          }
        }
        String creditSql = "UPDATE guild_siege_member_progress "
            + "SET siege_coin=siege_coin+? WHERE guild_id=? AND character_id=?";
        try (PreparedStatement ps = conn.prepareStatement(creditSql)) {
          ps.setLong(1, SIEGE_REWARD_COINS);
          ps.setInt(2, ctx.guildId());
          ps.setInt(3, characterId);
          if (ps.executeUpdate() != 1) {
            throw new BusinessRejectionException("NOT_ATTENDED");
          }
        }
        syncedGuildId[0] = ctx.guildId();
        return null;
      });
      overrides.put("Result", 0);
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
    } catch (BusinessRejectionException rejected) {
      String reason = rejected.getMessage();
      if ("ALREADY_CLAIMED".equals(reason)) {
        overrides.put("Result", 4);
      } else if ("NOT_ATTENDED".equals(reason)) {
        overrides.put("Result", 3);
      } else if ("ZONE_NOT_OCCUPIED".equals(reason)) {
        overrides.put("Result", 5);
      } else {
        overrides.put("Result", 2);
      }
    }
  }

  static GuildMemberContext findSiegeMember(Connection conn, int characterId)
      throws SQLException {
    GuildMemberContext ctx = loadGuildMemberContext(conn, characterId);
    if (ctx == null || ctx.novice() || ctx.level() < minSiegeGuildLevel(conn)) {
      return null;
    }
    return ctx;
  }

  static GuildMemberContext findSiegeOfficer(Connection conn, int characterId)
      throws SQLException {
    GuildMemberContext ctx = findSiegeMember(conn, characterId);
    if (ctx == null) {
      return null;
    }
    boolean isMaster = "MASTER".equalsIgnoreCase(ctx.grade());
    boolean isManager = "MANAGER".equalsIgnoreCase(ctx.grade());
    if (!isMaster && !isManager) {
      return null;
    }
    if (isManager && !hasManagerSiegeAuthority(conn, ctx.guildId())) {
      return null;
    }
    return ctx;
  }

  static GuildMemberContext requireSiegeMember(Connection conn, int characterId)
      throws SQLException {
    GuildMemberContext ctx = findSiegeMember(conn, characterId);
    if (ctx == null) {
      throw new BusinessRejectionException("UNAUTHORIZED");
    }
    return ctx;
  }

  static GuildMemberContext requireSiegeOfficer(Connection conn, int characterId)
      throws SQLException {
    GuildMemberContext ctx = findSiegeOfficer(conn, characterId);
    if (ctx == null) {
      throw new BusinessRejectionException("UNAUTHORIZED");
    }
    return ctx;
  }

  static GuildMemberContext loadGuildMemberContext(Connection conn, int characterId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member")
        || !PvpMatchService.hasTable(conn, "game_guild")) {
      return null;
    }
    String sql = "SELECT gm.guild_id, gm.grade, g.level, g.novice "
        + "FROM guild_member gm JOIN game_guild g ON g.id = gm.guild_id "
        + "WHERE gm.character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new GuildMemberContext(
            rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getInt(4) != 0);
      }
    }
  }

  private static int minSiegeGuildLevel(Connection conn) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_rule")) {
      return DEFAULT_MIN_SIEGE_GUILD_LEVEL;
    }
    String sql = "SELECT value FROM guild_rule "
        + "WHERE key IN ('SiegeUnlockLevel','SiegeCreatableLevel','MinSiegeGuildLevel') LIMIT 1";
    try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
      if (rs.next()) {
        try {
          return Math.max(1, Integer.parseInt(rs.getString(1).trim()));
        } catch (NumberFormatException ignored) {
          return DEFAULT_MIN_SIEGE_GUILD_LEVEL;
        }
      }
    }
    return DEFAULT_MIN_SIEGE_GUILD_LEVEL;
  }

  private static int readGuildRulePositiveInt(
      Connection conn, int defaultValue, int maxValue, String... keys) throws SQLException {
    long value = readGuildRulePositiveLong(conn, defaultValue, maxValue, keys);
    return (int) Math.min(maxValue, value);
  }

  private static long readGuildRulePositiveLong(
      Connection conn, long defaultValue, long maxValue, String... keys) throws SQLException {
    if (keys.length == 0 || !PvpMatchService.hasTable(conn, "guild_rule")) {
      return defaultValue;
    }
    String placeholders = String.join(",", java.util.Collections.nCopies(keys.length, "?"));
    String sql = "SELECT value FROM guild_rule WHERE key IN (" + placeholders + ") LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < keys.length; i++) {
        ps.setString(i + 1, keys[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return defaultValue;
        }
        return parsePositiveBoundedLong(rs.getString(1), defaultValue, maxValue);
      }
    }
  }

  private static long parsePositiveBoundedLong(String raw, long defaultValue, long maxValue) {
    if (raw == null || raw.isBlank()) {
      return defaultValue;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed > 0L ? Math.min(maxValue, parsed) : defaultValue;
    } catch (NumberFormatException ignored) {
      return defaultValue;
    }
  }

  private static boolean hasManagerSiegeAuthority(Connection conn, int guildId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_management_authority")) {
      return true;
    }
    String sql = "SELECT granted_mask FROM guild_management_authority "
        + "WHERE guild_id=? AND authority_key='SIEGE' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return !rs.next() || (rs.getInt(1) & AUTH_MASK_MANAGER) != 0;
      }
    }
  }

  private static long lookupReadOnlyGuildId(Connection conn, int characterId) throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")) {
      return 0L;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT guild_id FROM guild_member WHERE character_id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long readExistingBid(
      Connection conn, String cycleKey, int zoneId, int guildId) throws SQLException {
    String sql = "SELECT bid_point FROM guild_siege_bid "
        + "WHERE cycle_key=? AND zone_id=? AND guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, cycleKey);
      ps.setInt(2, zoneId);
      ps.setInt(3, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void ensureGuildSiegeStatsRow(Connection conn, int guildId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT OR IGNORE INTO guild_siege_stats(guild_id) VALUES(?)")) {
      ps.setInt(1, guildId);
      ps.executeUpdate();
    }
  }

  private static List<Map.Entry<byte[], byte[]>> readZoneMapEntries(
      Connection conn, int zoneFilter, boolean occupiedOnly, long[] earliestSec)
      throws SQLException {
    String sql = occupiedOnly
        ? "SELECT zone_id, owner_guild_id, occupied_at FROM guild_siege_zone "
            + "WHERE state='OCCUPIED'" + (zoneFilter > 0 ? " AND zone_id=?" : "")
            + " ORDER BY zone_id ASC"
        : "SELECT zone_id, owner_guild_id, occupied_at FROM guild_siege_zone"
            + (zoneFilter > 0 ? " WHERE zone_id=?" : "")
            + " ORDER BY zone_id ASC";
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (zoneFilter > 0) {
        ps.setInt(1, zoneFilter);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int zId = rs.getInt(1);
          int gId = rs.getInt(2);
          long ts = rs.getLong(3);
          if (ts > 0L && ts < earliestSec[0]) {
            earliestSec[0] = ts;
          }
          entries.add(Map.entry(encodeU32(zId), encodeU32(gId)));
        }
      }
    }
    return entries;
  }

  private static List<Map.Entry<byte[], byte[]>> readTopBidEntries(
      Connection conn, String cycleKey, int zoneFilter, long[] earliestSec) throws SQLException {
    String sql = "SELECT zone_id, guild_id, updated_at FROM guild_siege_bid "
        + "WHERE cycle_key=?" + (zoneFilter > 0 ? " AND zone_id=?" : "")
        + " ORDER BY zone_id ASC, bid_point DESC, updated_at ASC";
    Map<Integer, Integer> topByZone = new LinkedHashMap<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, cycleKey);
      if (zoneFilter > 0) {
        ps.setInt(2, zoneFilter);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int zId = rs.getInt(1);
          int gId = rs.getInt(2);
          long ts = rs.getLong(3);
          if (ts > 0L && ts < earliestSec[0]) {
            earliestSec[0] = ts;
          }
          topByZone.putIfAbsent(zId, gId);
        }
      }
    }
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(topByZone.size());
    for (Map.Entry<Integer, Integer> e : topByZone.entrySet()) {
      entries.add(Map.entry(encodeU32(e.getKey()), encodeU32(e.getValue())));
    }
    return entries;
  }

  private static String loadAttendedZones(Connection conn, int guildId, int characterId)
      throws SQLException {
    String sql = "SELECT attended_zones FROM guild_siege_member_progress "
        + "WHERE guild_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static String mergeAttendedZone(String existing, int zoneId, long nowSec) {
    Map<Integer, Long> map = new LinkedHashMap<>();
    if (existing != null && !existing.isBlank()) {
      for (String token : existing.split(",")) {
        String trimmed = token.trim();
        if (trimmed.isEmpty()) {
          continue;
        }
        String[] parts = trimmed.split(":", 2);
        try {
          int z = Integer.parseInt(parts[0].trim());
          long ts = parts.length > 1 ? Long.parseLong(parts[1].trim()) : nowSec;
          if (z > 0) {
            map.put(z, ts);
          }
        } catch (NumberFormatException ignored) {
          // ignore malformed historical token
        }
      }
    }
    map.put(zoneId, nowSec);
    StringBuilder sb = new StringBuilder();
    for (Map.Entry<Integer, Long> e : map.entrySet()) {
      if (sb.length() > 0) {
        sb.append(',');
      }
      sb.append(e.getKey()).append(':').append(e.getValue());
    }
    return sb.toString();
  }

  private static boolean isZoneOccupiedByGuild(Connection conn, int zoneId, int guildId)
      throws SQLException {
    String sql = "SELECT 1 FROM guild_siege_zone "
        + "WHERE zone_id=? AND owner_guild_id=? AND state='OCCUPIED' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, zoneId);
      ps.setInt(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasAttendedZone(
      String attendedZones, int zoneId, String expectedCycleKey) {
    if (attendedZones == null || attendedZones.isBlank()
        || zoneId <= 0 || expectedCycleKey == null || expectedCycleKey.isBlank()) {
      return false;
    }
    for (String token : attendedZones.split(",")) {
      if (matchesAttendedZoneToken(token, zoneId, expectedCycleKey)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesAttendedZoneToken(
      String token, int zoneId, String expectedCycleKey) {
    String trimmed = token.trim();
    if (trimmed.isEmpty()) {
      return false;
    }
    String[] parts = trimmed.split(":", 2);
    if (parts.length < 2) {
      return false;
    }
    try {
      int parsedZoneId = Integer.parseInt(parts[0].trim());
      long epochSec = Long.parseLong(parts[1].trim());
      if (parsedZoneId != zoneId || epochSec <= 0L) {
        return false;
      }
      long epochMillis = Math.multiplyExact(epochSec, 1000L);
      return expectedCycleKey.equals(siegeCycleKey(epochMillis));
    } catch (NumberFormatException | ArithmeticException | DateTimeException malformed) {
      return false;
    }
  }

  private static int parseZoneId(byte[] body) {
    if (body == null || body.length < 4) {
      return 0;
    }
    if (body.length == 4) {
      int raw = readLeInt(body, 0);
      return raw > 0 ? raw : 0;
    }
    if (body.length < 6) {
      return 0;
    }
    int codeUnits = (body[0] & 0xFF) | ((body[1] & 0xFF) << 8);
    if (codeUnits < 2
        || 2 + codeUnits * 2 != body.length
        || body[body.length - 1] != 0
        || body[body.length - 2] != 0) {
      return 0;
    }
    String text = new String(body, 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE).trim();
    return parseTrailingPositiveInt(text);
  }

  private static int parseTrailingPositiveInt(String text) {
    if (text == null || text.isEmpty()) {
      return 0;
    }
    int end = text.length();
    int start = end;
    while (start > 0 && Character.isDigit(text.charAt(start - 1))) {
      start--;
    }
    if (start == end) {
      return 0;
    }
    try {
      int val = Integer.parseInt(text.substring(start, end));
      return val > 0 ? val : 0;
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }

  private static List<Integer> parseSkillIds(byte[] body) {
    if (body == null || body.length < 4 || (body.length % 4) != 0) {
      return List.of();
    }
    int offset = resolveSkillIdsOffset(body);
    if (offset < 0 || offset >= body.length) {
      return List.of();
    }
    int count = (body.length - offset) / 4;
    if (count <= 0 || count > MAX_BANNED_SKILLS) {
      return List.of();
    }
    TreeSet<Integer> ids = new TreeSet<>();
    for (int pos = offset; pos < body.length; pos += 4) {
      int skillId = readLeInt(body, pos);
      if (skillId <= 0) {
        return List.of();
      }
      ids.add(skillId);
    }
    return new ArrayList<>(ids);
  }

  private static int resolveSkillIdsOffset(byte[] body) {
    if (body.length >= 8) {
      int secondWord = (body[2] & 0xFF) | ((body[3] & 0xFF) << 8);
      if (secondWord == P12BinaryWireCodec.ARRAY_TYPE_TAG) {
        long declared = Integer.toUnsignedLong(readLeInt(body, 4));
        return declared > 0L && declared <= MAX_BANNED_SKILLS && 8L + declared * 4L == body.length
            ? 8
            : -1;
      }
    }
    int first = readLeInt(body, 0);
    if (first <= 0) {
      return -1;
    }
    if (first <= MAX_BANNED_SKILLS) {
      return 4L + first * 4L == body.length ? 4 : -1;
    }
    return 0;
  }

  private static String joinInts(List<Integer> values) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < values.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(values.get(i));
    }
    return sb.toString();
  }

  private static int readLeInt(byte[] body, int offset) {
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }

  private static byte[] encodeU32(int value) {
    return new PacketWriter().u32(Integer.toUnsignedLong(value)).toByteArray();
  }

  public static long bossPoint(P12WaveStateDao dao, long guildId, long characterId) {
    if (dao == null || guildId <= 0L || characterId <= 0L) {
      return 0L;
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "guild_boss_member_progress")) {
        return 0L;
      }
      String sql = "SELECT boss_point FROM guild_boss_member_progress WHERE guild_id=? AND character_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, guildId);
        ps.setLong(2, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? Math.max(0L, rs.getLong(1)) : 0L;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild boss point", failure);
    }
  }

  public static BossBattleOutcome recordGuildBossBattleResult(
      P12WaveStateDao dao, int guildId, int characterId, long damage, long nowMs) {
    if (dao == null || guildId <= 0 || characterId <= 0 || damage < 0L) {
      throw new BusinessRejectionException("Invalid guild boss battle result");
    }
    BossBattleOutcome outcome =
        dao.runAtomic(true, conn -> settleBossBattleAtomic(conn, guildId, characterId, damage, nowMs));
    GuildSync.refreshAfterBossPointChange(dao.database(), outcome.guildId());
    return outcome;
  }

  public static boolean releaseGuildBossLock(
      P12WaveStateDao dao, int guildId, int characterId, long nowMs) {
    if (dao == null || guildId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      if (!PvpMatchService.hasTable(conn, "guild_boss_spawn")) {
        return false;
      }
      String sql = "UPDATE guild_boss_spawn SET playing_character_id=0, playing_player_id='', "
          + "lock_expires_at=0 WHERE guild_id=? AND playing_character_id>0 "
          + "AND (playing_character_id=? OR (lock_expires_at>0 AND lock_expires_at<=?))";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, guildId);
        ps.setInt(2, characterId);
        ps.setLong(3, nowMs);
        return ps.executeUpdate() > 0;
      }
    });
  }

  private static BossBattleOutcome settleBossBattleAtomic(
      Connection conn, int guildId, int characterId, long damage, long nowMs) throws SQLException {
    ensureGuildBossSchema(conn);
    requireGuildMember(conn, guildId, characterId);
    BossSpawnRow spawn = loadBossSpawn(conn, guildId);
    if (spawn == null || !"ACTIVE".equals(spawn.state()) || spawn.remainingHp() <= 0L) {
      throw new BusinessRejectionException("No active guild boss for guild " + guildId);
    }
    boolean heldByOther = spawn.playingCharacterId() > 0
        && spawn.playingCharacterId() != characterId
        && spawn.lockExpiresAt() > nowMs;
    if (heldByOther) {
      throw new BusinessRejectionException("Guild boss stage is locked by another member");
    }
    long effective = Math.min(damage, spawn.remainingHp());
    long nextHp = spawn.remainingHp() - effective;
    boolean defeated = nextHp == 0L;
    BossStageSpec spec = bossStageSpec(spawn.stageLevel());
    long damagePts = effective > 0L ? Math.max(1L, effective / 10_000L) : 0L;
    long clearPts = defeated && spec != null ? spec.clearBossPoint() : 0L;
    long deltaPts = damagePts + clearPts;
    updateBossAfterBattle(conn, guildId, nextHp, defeated);
    creditBossProgress(conn, guildId, characterId, deltaPts, defeated ? spawn.stageLevel() : 0, nowMs);
    if (defeated) {
      propagateGuildClearLevel(conn, guildId, spawn.stageLevel(), nowMs);
    }
    return new BossBattleOutcome(guildId, spawn.stageLevel(), nextHp, defeated, deltaPts);
  }

  private static void updateBossAfterBattle(
      Connection conn, int guildId, long nextHp, boolean defeated) throws SQLException {
    String sql = "UPDATE guild_boss_spawn SET boss_remaining_hp=?, state=?, "
        + "playing_character_id=0, playing_player_id='', lock_expires_at=0 WHERE guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nextHp);
      ps.setString(2, defeated ? "CLEARED" : "ACTIVE");
      ps.setInt(3, guildId);
      ps.executeUpdate();
    }
  }

  private static void creditBossProgress(
      Connection conn, int guildId, int characterId, long deltaPts, int clearedStage, long nowMs)
      throws SQLException {
    String sql = "INSERT INTO guild_boss_member_progress("
        + "guild_id,character_id,boss_point,rewarded_level,highest_cleared_stage_level,"
        + "last_reward_reacquisitionable,updated_at) VALUES(?,?,?,0,?,0,?) "
        + "ON CONFLICT(guild_id,character_id) DO UPDATE SET "
        + "boss_point=boss_point+excluded.boss_point, "
        + "highest_cleared_stage_level=MAX(highest_cleared_stage_level,excluded.highest_cleared_stage_level), "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      ps.setLong(3, deltaPts);
      ps.setInt(4, clearedStage);
      ps.setLong(5, nowMs);
      ps.executeUpdate();
    }
  }

  private static void propagateGuildClearLevel(
      Connection conn, int guildId, int clearedStage, long nowMs) throws SQLException {
    String sql = "UPDATE guild_boss_member_progress "
        + "SET highest_cleared_stage_level=MAX(highest_cleared_stage_level,?), "
        + "updated_at=? WHERE guild_id=? AND boss_point>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, clearedStage);
      ps.setLong(2, nowMs);
      ps.setInt(3, guildId);
      ps.executeUpdate();
    }
  }

  private static void handleGuildBossPacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    long nowMs = System.currentTimeMillis();
    switch (packet.opcode()) {
      case OP_SUMMON_GUILD_BOSS ->
          handleSummonGuildBoss(dao, characterId, packet.body(), nowMs, overrides);
      case OP_GET_GUILD_BOSS_INFOS ->
          handleGetGuildBossInfos(dao, characterId, nowMs, overrides);
      case OP_IS_BOSS_STAGE_STARTABLE ->
          handleIsBossStageStartable(dao, characterId, nowMs, overrides);
      case OP_START_BOSS_STAGE ->
          handleStartBossStage(dao, characterId, session, nowMs, DEFAULT_BOSS_LOCK_LEASE_MS, overrides);
      case OP_GET_GUILD_BOSS_REWARD_INFO ->
          handleGetGuildBossRewardInfo(dao, characterId, overrides);
      case OP_REWARD_GUILD_BOSS ->
          handleRewardGuildBoss(dao, characterId, packet.body(), nowMs, overrides);
      default -> overrides.put("Result", 1);
    }
  }

  private static void handleSummonGuildBoss(
      P12WaveStateDao dao, int characterId, byte[] body, long nowMs, Map<String, Object> overrides) {
    int requestedStage = readOptionalU32(body);
    long[] syncedGuildId = {0L};
    boolean[] goldDebited = {false};
    int result;
    try {
      result = dao.runAtomic(true, conn -> {
        GuildActor actor = loadGuildActor(conn, characterId, "");
        overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
        if (actor == null) {
          return 1;
        }
        if (actor.novice()) {
          return 2;
        }
        if (!hasAuthority(conn, actor.guildId(), actor.grade(), AUTH_KEY_SIEGE)) {
          return 5;
        }
        ensureGuildBossSchema(conn);
        BossSpawnRow existing = loadBossSpawn(conn, actor.guildId());
        if (existing != null && "ACTIVE".equals(existing.state()) && existing.remainingHp() > 0L) {
          return 6;
        }
        int stageLevel = resolveSummonStage(requestedStage, existing, actor.guildLevel());
        BossStageSpec spec = bossStageSpec(stageLevel);
        if (spec == null) {
          return 1;
        }
        if (actor.guildLevel() < spec.minGuildLevel()) {
          return 3;
        }
        if (!debitCharacterGold(conn, characterId, spec.summonGoldCost())) {
          return 4;
        }
        if (spec.summonGoldCost() > 0L) {
          goldDebited[0] = true;
          if (UnifiedGameLedgerRepository.enabled()) {
            long goldAfter = L072_TreasuryLedgerGuard.readCharacterGold(conn, characterId);
            L072_TreasuryLedgerGuard.recordBossSummonGoldSink(
                conn, characterId, spec.summonGoldCost(), goldAfter);
          }
        }
        upsertActiveBossSpawn(conn, actor.guildId(), spec, nowMs);
        syncedGuildId[0] = actor.guildId();
        return 0;
      });
    } catch (BusinessRejectionException rejected) {
      result = 4;
    }
    overrides.put("Result", result);
    if (result == 0) {
      if (goldDebited[0]) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
    }
  }

  private static int resolveSummonStage(
      int requestedStage, BossSpawnRow existing, int guildLevel) {
    if (requestedStage > 0) {
      return requestedStage;
    }
    if (existing != null && "CLEARED".equals(existing.state())) {
      int next = existing.stageLevel() + 1;
      BossStageSpec nextSpec = bossStageSpec(next);
      if (nextSpec != null && guildLevel >= nextSpec.minGuildLevel()) {
        return next;
      }
    }
    return 1;
  }

  private static boolean debitCharacterGold(Connection conn, int characterId, long cost)
      throws SQLException {
    if (cost <= 0L) {
      return true;
    }
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      return false;
    }
    String sql = "UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, cost);
      ps.setInt(2, characterId);
      ps.setLong(3, cost);
      return ps.executeUpdate() == 1;
    }
  }

  private static void upsertActiveBossSpawn(
      Connection conn, int guildId, BossStageSpec spec, long nowMs) throws SQLException {
    String sql = "INSERT INTO guild_boss_spawn("
        + "guild_id,stage_level,boss_id,boss_max_hp,boss_remaining_hp,state,"
        + "playing_character_id,playing_player_id,lock_expires_at,spawned_at) "
        + "VALUES(?,?,?,?,?,'ACTIVE',0,'',0,?) "
        + "ON CONFLICT(guild_id) DO UPDATE SET "
        + "stage_level=excluded.stage_level, boss_id=excluded.boss_id, "
        + "boss_max_hp=excluded.boss_max_hp, boss_remaining_hp=excluded.boss_remaining_hp, "
        + "state='ACTIVE', playing_character_id=0, playing_player_id='', "
        + "lock_expires_at=0, spawned_at=excluded.spawned_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, spec.stageLevel());
      ps.setString(3, spec.bossId());
      ps.setLong(4, spec.maxHp());
      ps.setLong(5, spec.maxHp());
      ps.setLong(6, nowMs);
      ps.executeUpdate();
    }
  }

  private static void handleGetGuildBossInfos(
      P12WaveStateDao dao, int characterId, long nowMs, Map<String, Object> overrides) {
    GuildActor actor;
    BossSpawnRow spawn;
    try (Connection conn = dao.database().open()) {
      actor = loadGuildActor(conn, characterId, "");
      spawn = actor != null && !actor.novice() && PvpMatchService.hasTable(conn, "guild_boss_spawn")
          ? loadBossSpawn(conn, actor.guildId())
          : null;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query guild boss info", failure);
    }
    overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
    overrides.put("Result", 0);
    if (spawn == null || !"ACTIVE".equals(spawn.state()) || spawn.remainingHp() <= 0L) {
      overrides.put("PlayingPlayerId", "");
      overrides.put("SpawnInfos", ContainerPayload.arrayOf(List.of(), SPAWN_INFO_TYPE16));
      return;
    }
    String playingId = spawn.playingPlayerId();
    if (spawn.playingCharacterId() > 0 && spawn.lockExpiresAt() > 0L && spawn.lockExpiresAt() <= nowMs) {
      releaseGuildBossLock(dao, actor.guildId(), 0, nowMs);
      playingId = "";
    }
    overrides.put("PlayingPlayerId", playingId);
    overrides.put("SpawnInfos", ContainerPayload.arrayOf(List.of(encodeSpawnInfo(spawn)), SPAWN_INFO_TYPE16));
  }

  private static byte[] encodeSpawnInfo(BossSpawnRow spawn) {
    PacketWriter writer = new PacketWriter();
    writer.u32(spawn.stageLevel());
    writer.bytes(RoleListBuilder.wstr(spawn.bossId()));
    writer.u64(spawn.maxHp());
    writer.u64(spawn.remainingHp());
    writer.u64(spawn.spawnedAt());
    return writer.toByteArray();
  }

  private static void handleIsBossStageStartable(
      P12WaveStateDao dao, int characterId, long nowMs, Map<String, Object> overrides) {
    try (Connection conn = dao.database().open()) {
      GuildActor actor = loadGuildActor(conn, characterId, "");
      overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
      if (actor == null || actor.novice() || !PvpMatchService.hasTable(conn, "guild_boss_spawn")) {
        overrides.put("Startable", false);
        return;
      }
      BossSpawnRow spawn = loadBossSpawn(conn, actor.guildId());
      boolean active = spawn != null && "ACTIVE".equals(spawn.state()) && spawn.remainingHp() > 0L;
      boolean unlocked = spawn != null && (spawn.playingCharacterId() == 0
          || spawn.playingCharacterId() == characterId
          || spawn.lockExpiresAt() <= nowMs);
      overrides.put("Startable", active && unlocked);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to check guild boss startable state", failure);
    }
  }

  public static boolean startBossStage(
      P12WaveStateDao dao, int characterId, String fallbackName, long nowMs, long leaseMs) {
    Map<String, Object> ignored = new java.util.LinkedHashMap<>();
    Session synthetic = new Session("boss-start-" + characterId, null, null);
    synthetic.account(fallbackName == null ? "" : fallbackName);
    handleStartBossStage(dao, characterId, synthetic, nowMs, leaseMs, ignored);
    return Integer.valueOf(0).equals(ignored.get("Result"));
  }

  private static void handleStartBossStage(
      P12WaveStateDao dao, int characterId, Session session, long nowMs, long leaseMs,
      Map<String, Object> overrides) {
    String fallbackName = session != null && session.account() != null ? session.account() : "";
    long safeLease = Math.max(1_000L, leaseMs);
    long[] syncedGuildId = {0L};
    boolean acquired = dao.runAtomic(true, conn -> {
      GuildActor actor = loadGuildActor(conn, characterId, fallbackName);
      overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
      if (actor == null || actor.novice() || !PvpMatchService.hasTable(conn, "guild_boss_spawn")) {
        return false;
      }
      String sql = "UPDATE guild_boss_spawn "
          + "SET playing_character_id=?, playing_player_id=?, lock_expires_at=? "
          + "WHERE guild_id=? AND state='ACTIVE' AND boss_remaining_hp>0 "
          + "AND (playing_character_id=0 OR playing_character_id=? OR lock_expires_at<=?)";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setString(2, actor.playerName());
        ps.setLong(3, nowMs + safeLease);
        ps.setInt(4, actor.guildId());
        ps.setInt(5, characterId);
        ps.setLong(6, nowMs);
        if (ps.executeUpdate() == 1) {
          overrides.put("PlayingPlayerId", actor.playerName());
          syncedGuildId[0] = actor.guildId();
          return true;
        }
      }
      return false;
    });
    if (acquired) {
      overrides.put("Result", 0);
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
      return;
    }
    overrides.put("Result", 1);
    overrides.put("zenith.suppressUnresolvedReply", true);
  }

  private static void handleGetGuildBossRewardInfo(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    overrides.put("RewardedLevel", 0L);
    overrides.put("BossPoint", 0L);
    overrides.put("HighestClearedStageLevel", 0L);
    overrides.put("LastRewardReacquisitionable", false);
    String weekKey = siegeCycleKey(System.currentTimeMillis());
    try (Connection conn = dao.database().open()) {
      GuildActor actor = loadGuildActor(conn, characterId, "");
      overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
      if (actor == null || actor.novice()) {
        return;
      }
      long rewardedLevel = 0L;
      if (PvpMatchService.hasTable(conn, "guild_boss_member_progress")) {
        String sql = "SELECT rewarded_level, boss_point, highest_cleared_stage_level, "
            + "last_reward_reacquisitionable FROM guild_boss_member_progress "
            + "WHERE guild_id=? AND character_id=?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
          ps.setInt(1, actor.guildId());
          ps.setInt(2, characterId);
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              rewardedLevel = Math.max(0L, rs.getLong(1));
              overrides.put("BossPoint", Math.max(0L, rs.getLong(2)));
              overrides.put("HighestClearedStageLevel", Math.max(0L, rs.getLong(3)));
              overrides.put("LastRewardReacquisitionable", rs.getInt(4) != 0);
            }
          }
        }
      }
      if (PvpMatchService.hasTable(conn, "guild_boss_character_weekly_reward")) {
        rewardedLevel = Math.max(rewardedLevel,
            loadCharacterWeeklyBossRewardedLevel(conn, characterId, weekKey));
      }
      overrides.put("RewardedLevel", rewardedLevel);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild boss reward info", failure);
    }
  }

  private static void handleRewardGuildBoss(
      P12WaveStateDao dao, int characterId, byte[] body, long nowMs, Map<String, Object> overrides) {
    int requestedLevel = readOptionalU32(body);
    long[] syncedGuildId = {0L};
    boolean[] goldCredited = {false};
    String weekKey = siegeCycleKey(nowMs);
    boolean claimed;
    try {
      claimed = dao.runAtomic(true, conn -> {
        GuildActor actor = loadGuildActor(conn, characterId, "");
        overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
        if (actor == null || actor.novice()) {
          return false;
        }
        ensureGuildBossSchema(conn);
        long[] progress = loadMemberBossProgress(conn, actor.guildId(), characterId);
        int guildRewarded = (int) progress[0];
        int highestCleared = (int) progress[1];
        long bossPoint = progress[2];
        if (bossPoint <= 0L) {
          return false;
        }
        int weeklyRewarded = loadCharacterWeeklyBossRewardedLevel(conn, characterId, weekKey);
        int effectiveRewarded = Math.max(guildRewarded, weeklyRewarded);
        int nextLevel = effectiveRewarded + 1;
        if (requestedLevel > 0 && requestedLevel != nextLevel) {
          return false;
        }
        BossStageSpec spec = bossStageSpec(nextLevel);
        if (spec == null || nextLevel > highestCleared) {
          return false;
        }
        if (!advanceCharacterWeeklyBossReward(conn, characterId, weekKey, nextLevel, actor.guildId(), nowMs)) {
          return false;
        }
        if (!advanceMemberBossRewardLevel(conn, actor.guildId(), characterId, nextLevel, nowMs)) {
          throw new BusinessRejectionException("MEMBER_BOSS_REWARD_CONFLICT");
        }
        PvpMatchStore.creditWalletIfPresent(conn, characterId, spec.rewardGold(), 0L);
        if (spec.rewardGold() > 0L) {
          goldCredited[0] = true;
          if (UnifiedGameLedgerRepository.enabled()
              && PvpMatchService.hasTable(conn, "game_character")) {
            long goldAfter = L072_TreasuryLedgerGuard.readCharacterGold(conn, characterId);
            String rewardKey = "guild:boss:reward:" + actor.guildId() + ":" + characterId + ":"
                + weekKey + ":" + nextLevel;
            L072_TreasuryLedgerGuard.recordGuildRewardGrant(
                conn,
                OP_REWARD_GUILD_BOSS,
                rewardKey,
                characterId,
                "guild_boss_reward",
                "GOLD",
                spec.rewardGold(),
                goldAfter);
          }
        }
        overrides.put("RewardedLevel", (long) nextLevel);
        syncedGuildId[0] = actor.guildId();
        return true;
      });
    } catch (BusinessRejectionException rejected) {
      claimed = false;
    }
    if (claimed) {
      overrides.put("Result", 0);
      if (goldCredited[0]) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
      return;
    }
    overrides.put("Result", 1);
    overrides.put("zenith.suppressUnresolvedReply", true);
  }

  private static long[] loadMemberBossProgress(Connection conn, int guildId, int characterId)
      throws SQLException {
    String sql = "SELECT rewarded_level, highest_cleared_stage_level, boss_point "
        + "FROM guild_boss_member_progress WHERE guild_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next()
            ? new long[] {rs.getInt(1), rs.getInt(2), rs.getLong(3)}
            : new long[] {0L, 0L, 0L};
      }
    }
  }

  private static int loadCharacterWeeklyBossRewardedLevel(
      Connection conn, int characterId, String weekKey) throws SQLException {
    String sql = "SELECT max_rewarded_level FROM guild_boss_character_weekly_reward "
        + "WHERE character_id=? AND week_key=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0, rs.getInt(1)) : 0;
      }
    }
  }

  private static boolean advanceCharacterWeeklyBossReward(
      Connection conn, int characterId, String weekKey, int nextLevel, int guildId, long nowMs)
      throws SQLException {
    String sql = "INSERT INTO guild_boss_character_weekly_reward("
        + "character_id,week_key,max_rewarded_level,last_guild_id,updated_at) "
        + "VALUES(?,?,?,?,?) ON CONFLICT(character_id,week_key) DO UPDATE SET "
        + "max_rewarded_level=excluded.max_rewarded_level, "
        + "last_guild_id=excluded.last_guild_id, "
        + "updated_at=excluded.updated_at "
        + "WHERE guild_boss_character_weekly_reward.max_rewarded_level < excluded.max_rewarded_level";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, weekKey);
      ps.setInt(3, nextLevel);
      ps.setInt(4, guildId);
      ps.setLong(5, nowMs);
      return ps.executeUpdate() == 1;
    }
  }

  private static boolean advanceMemberBossRewardLevel(
      Connection conn, int guildId, int characterId, int nextLevel, long nowMs)
      throws SQLException {
    String sql = "UPDATE guild_boss_member_progress "
        + "SET rewarded_level=?, last_reward_reacquisitionable=0, updated_at=? "
        + "WHERE guild_id=? AND character_id=? AND boss_point>0 "
        + "AND rewarded_level<? AND highest_cleared_stage_level>=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, nextLevel);
      ps.setLong(2, nowMs);
      ps.setInt(3, guildId);
      ps.setInt(4, characterId);
      ps.setInt(5, nextLevel);
      ps.setInt(6, nextLevel);
      return ps.executeUpdate() == 1;
    }
  }

  private static GuildActor loadGuildActor(Connection conn, int characterId, String fallbackName)
      throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")
        || !PvpMatchService.hasTable(conn, "game_guild")) {
      return null;
    }
    String sql = "SELECT g.id, g.level, g.novice, m.grade FROM guild_member m "
        + "JOIN game_guild g ON g.id = m.guild_id WHERE m.character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String name = resolveCharacterName(conn, characterId, fallbackName);
        return new GuildActor(
            rs.getInt(1), rs.getInt(2), rs.getInt(3) != 0, rs.getString(4), name);
      }
    }
  }

  private static String resolveCharacterName(Connection conn, int characterId, String fallbackName)
      throws SQLException {
    if (PvpMatchService.hasTable(conn, "game_character") && hasColumn(conn, "game_character", "name")) {
      try (PreparedStatement ps = conn.prepareStatement("SELECT name FROM game_character WHERE id=?")) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next() && rs.getString(1) != null && !rs.getString(1).isBlank()) {
            return rs.getString(1);
          }
        }
      }
    }
    return fallbackName == null ? "" : fallbackName;
  }

  private static BossSpawnRow loadBossSpawn(Connection conn, int guildId) throws SQLException {
    String sql = "SELECT guild_id, stage_level, boss_id, boss_max_hp, boss_remaining_hp, state, "
        + "playing_character_id, playing_player_id, lock_expires_at, spawned_at "
        + "FROM guild_boss_spawn WHERE guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new BossSpawnRow(
            rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getLong(4), rs.getLong(5),
            rs.getString(6), rs.getInt(7), rs.getString(8), rs.getLong(9), rs.getLong(10));
      }
    }
  }

  private static int readOptionalU32(byte[] body) {
    if (body == null || body.length < 4) {
      return 0;
    }
    int raw = (body[0] & 0xFF)
        | ((body[1] & 0xFF) << 8)
        | ((body[2] & 0xFF) << 16)
        | ((body[3] & 0xFF) << 24);
    return Math.max(0, raw);
  }

  private static boolean tryClaimSettlementId(
      Connection conn, String scopedId, String type, int guildId, int characterId, long nowMs)
      throws SQLException {
    String sql = "INSERT OR IGNORE INTO guild_settlement_idempotency("
        + "settlement_id,settlement_type,guild_id,character_id,result_json,created_at) "
        + "VALUES(?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, scopedId);
      ps.setString(2, type);
      ps.setInt(3, guildId);
      ps.setInt(4, characterId);
      ps.setString(5, "OK");
      ps.setLong(6, nowMs);
      return ps.executeUpdate() == 1;
    }
  }

  public static CombatSettlementReceipt settleGuildBossBattle(
      P12WaveStateDao dao, String battleId, int guildId, int characterId,
      long damage, long treasuryDiaBonus, long weeklyWarPointDelta, long nowMs) {
    if (dao == null || battleId == null || battleId.isBlank()
        || guildId <= 0 || characterId <= 0 || damage < 0L) {
      return new CombatSettlementReceipt(
          false, false, battleId == null ? "" : battleId, "GUILD_BOSS",
          guildId, characterId, 0L, "Invalid guild boss settlement parameters");
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    String scopedId = "BOSS:" + battleId.trim();
    try {
      return dao.runAtomic(true, conn -> {
        ensureSchema(conn);
        ensureGuildBossSchema(conn);
        if (!tryClaimSettlementId(conn, scopedId, "GUILD_BOSS", guildId, characterId, ts)) {
          return new CombatSettlementReceipt(
              true, true, battleId, "GUILD_BOSS", guildId, characterId, 0L, "DUPLICATE");
        }
        BossBattleOutcome outcome = settleBossBattleAtomic(conn, guildId, characterId, damage, ts);
        if (treasuryDiaBonus > 0L) {
          depositGuildTreasuryDiaAtomic(conn, guildId, treasuryDiaBonus, ts);
        }
        if (weeklyWarPointDelta > 0L) {
          String weekKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(ts));
          GuildRankStore.addMemberWeeklyWarPointAtomic(
              conn, weekKey, guildId, characterId, weeklyWarPointDelta, ts);
        }
        return new CombatSettlementReceipt(
            true, false, battleId, "GUILD_BOSS", guildId, characterId,
            outcome.bossPointDelta(), outcome.defeated() ? "BOSS_DEFEATED" : "DAMAGE_RECORDED");
      });
    } catch (BusinessRejectionException rejected) {
      return new CombatSettlementReceipt(
          false, false, battleId, "GUILD_BOSS", guildId, characterId, 0L,
          rejected.getMessage() == null ? "Rejected" : rejected.getMessage());
    }
  }

  public static CombatSettlementReceipt settleSiegeZoneBattle(
      P12WaveStateDao dao, String battleId, int guildId, int zoneId, boolean isAttackWin,
      List<Integer> attendeeCharacterIds, long treasuryDiaReward, long memberWarPointDelta,
      long nowMs) {
    if (dao == null || battleId == null || battleId.isBlank() || guildId <= 0 || zoneId <= 0) {
      return new CombatSettlementReceipt(
          false, false, battleId == null ? "" : battleId, "GUILD_SIEGE",
          guildId, 0, 0L, "Invalid siege settlement parameters");
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    long nowSec = ts / 1000L;
    String scopedId = "SIEGE:" + battleId.trim();
    List<Integer> safeAttendees = attendeeCharacterIds == null ? List.of() : attendeeCharacterIds;
    try {
      return dao.runAtomic(true, conn -> {
        ensureSchema(conn);
        if (!tryClaimSettlementId(conn, scopedId, "GUILD_SIEGE", guildId, 0, ts)) {
          return new CombatSettlementReceipt(
              true, true, battleId, "GUILD_SIEGE", guildId, 0, 0L, "DUPLICATE");
        }
        occupySiegeZoneAtomic(conn, guildId, zoneId, isAttackWin, nowSec);
        String weekKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(ts));
        long recorded = 0L;
        for (Integer charId : safeAttendees) {
          if (charId == null || charId <= 0) {
            continue;
          }
          recordSiegeAttendanceAtomic(conn, guildId, charId, zoneId, nowSec);
          if (memberWarPointDelta > 0L) {
            GuildRankStore.addMemberWeeklyWarPointAtomic(
                conn, weekKey, guildId, charId, memberWarPointDelta, ts);
          }
          recorded++;
        }
        if (treasuryDiaReward > 0L) {
          depositGuildTreasuryDiaAtomic(conn, guildId, treasuryDiaReward, ts);
        }
        return new CombatSettlementReceipt(
            true, false, battleId, "GUILD_SIEGE", guildId, 0, recorded, "OCCUPIED");
      });
    } catch (BusinessRejectionException rejected) {
      return new CombatSettlementReceipt(
          false, false, battleId, "GUILD_SIEGE", guildId, 0, 0L,
          rejected.getMessage() == null ? "Rejected" : rejected.getMessage());
    }
  }

  public static CombatSettlementReceipt settleCompetitionRound(
      P12WaveStateDao dao, String roundId, String seasonKey, long guildId, long opponentGuildId,
      int roundNo, String stageId, long clearTimeMs, int myScore, int opponentScore,
      int resultCode, String victoryGuild, int ratingDelta, int warPointDelta,
      int actorCharacterId, String players, long nowMs) {
    if (dao == null || roundId == null || roundId.isBlank()
        || guildId <= 0L || stageId == null || stageId.isBlank()) {
      return new CombatSettlementReceipt(
          false, false, roundId == null ? "" : roundId, "GUILD_COMPETITION",
          (int) Math.max(0L, guildId), actorCharacterId, 0L, "Invalid competition round parameters");
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    String scopedId = "COMP:" + roundId.trim();
    int intGuildId = Math.toIntExact(guildId);
    try {
      return dao.runAtomic(true, conn -> {
        ensureSchema(conn);
        GuildCompetitionStore.ensureSchema(conn);
        if (actorCharacterId > 0) {
          requireGuildMember(conn, intGuildId, actorCharacterId);
        }
        if (!tryClaimSettlementId(
            conn, scopedId, "GUILD_COMPETITION", intGuildId, Math.max(0, actorCharacterId), ts)) {
          return new CombatSettlementReceipt(
              true, true, roundId, "GUILD_COMPETITION", intGuildId,
              Math.max(0, actorCharacterId), 0L, "DUPLICATE");
        }
        GuildCompetitionService.settleRoundAtomic(
            conn, seasonKey, guildId, opponentGuildId, roundNo, stageId, clearTimeMs,
            myScore, opponentScore, resultCode, victoryGuild, ratingDelta, warPointDelta,
            actorCharacterId, players, ts);
        return new CombatSettlementReceipt(
            true, false, roundId, "GUILD_COMPETITION", intGuildId,
            Math.max(0, actorCharacterId), Math.max(0L, clearTimeMs), "SETTLED");
      });
    } catch (BusinessRejectionException rejected) {
      return new CombatSettlementReceipt(
          false, false, roundId, "GUILD_COMPETITION", intGuildId,
          Math.max(0, actorCharacterId), 0L,
          rejected.getMessage() == null ? "Rejected" : rejected.getMessage());
    }
  }

  public static CombatSettlementReceipt settleExpeditionCombat(
      P12WaveStateDao dao, String settlementId, long runId, int actorCharacterId, long diamondPool,
      String stageId, long clearDurationMs, String players, long treasuryDiaBonus, long nowMs) {
    if (dao == null || settlementId == null || settlementId.isBlank()
        || runId <= 0L || diamondPool < 0L) {
      return new CombatSettlementReceipt(
          false, false, settlementId == null ? "" : settlementId, "GUILD_EXPEDITION",
          0, actorCharacterId, 0L, "Invalid expedition settlement parameters");
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    String scopedId = "EXPED:" + settlementId.trim();
    try {
      return dao.runAtomic(true, conn -> {
        ensureSchema(conn);
        int guildId = 0;
        int stageHash = 0;
        long clearTimeSec = 0L;
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT guild_id, stage_hash, clear_time_sec FROM guild_expedition_run WHERE run_id=?")) {
          ps.setLong(1, runId);
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              guildId = rs.getInt(1);
              stageHash = rs.getInt(2);
              clearTimeSec = rs.getLong(3);
            }
          }
        }
        if (!tryClaimSettlementId(
            conn, scopedId, "GUILD_EXPEDITION", guildId, Math.max(0, actorCharacterId), ts)) {
          return new CombatSettlementReceipt(
              true, true, settlementId, "GUILD_EXPEDITION", guildId,
              Math.max(0, actorCharacterId), 0L, "DUPLICATE");
        }
        DiamondSplitResult split =
            settleAtomic(conn, runId, diamondPool, actorCharacterId > 0 ? actorCharacterId : null);
        long resolvedDurationMs = clearDurationMs > 0L ? clearDurationMs : clearTimeSec * 1000L;
        if (guildId > 0 && resolvedDurationMs > 0L) {
          GuildRankStore.recordStageClearAtomic(
              conn, guildId, stageHash, stageId, resolvedDurationMs, players, ts);
        }
        String weekKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(ts));
        for (MemberShare share : split.shares()) {
          long warPts = Math.max(1L, share.damageDealt() / 100L);
          GuildRankStore.addMemberWeeklyWarPointAtomic(
              conn, weekKey, guildId, share.characterId(), warPts, ts);
        }
        if (guildId > 0 && treasuryDiaBonus > 0L) {
          depositGuildTreasuryDiaAtomic(conn, guildId, treasuryDiaBonus, ts);
        }
        return new CombatSettlementReceipt(
            true, false, settlementId, "GUILD_EXPEDITION", guildId,
            Math.max(0, actorCharacterId), split.diamondPool(), "CLEARED");
      });
    } catch (BusinessRejectionException rejected) {
      return new CombatSettlementReceipt(
          false, false, settlementId, "GUILD_EXPEDITION", 0, Math.max(0, actorCharacterId), 0L,
          rejected.getMessage() == null ? "Rejected" : rejected.getMessage());
    }
  }

  public static CombatSettlementReceipt depositTreasuryDiaIdempotent(
      P12WaveStateDao dao, String settlementId, int guildId, long amount, long nowMs) {
    if (dao == null || settlementId == null || settlementId.isBlank()
        || guildId <= 0 || amount <= 0L) {
      return new CombatSettlementReceipt(
          false, false, settlementId == null ? "" : settlementId, "GUILD_TREASURY",
          guildId, 0, 0L, "Invalid treasury deposit parameters");
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    String scopedId = "TREASURY:" + settlementId.trim();
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      if (!tryClaimSettlementId(conn, scopedId, "GUILD_TREASURY", guildId, 0, ts)) {
        long currentBalance = readTreasuryBalance(conn, guildId);
        return new CombatSettlementReceipt(
            true, true, settlementId, "GUILD_TREASURY", guildId, 0, currentBalance, "DUPLICATE");
      }
      long nextBalance = depositGuildTreasuryDiaAtomic(conn, guildId, amount, ts);
      return new CombatSettlementReceipt(
          true, false, settlementId, "GUILD_TREASURY", guildId, 0, nextBalance, "DEPOSITED");
    });
  }
}
