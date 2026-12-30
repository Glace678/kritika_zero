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
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.OpcodeHash;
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
  public static final String MODE_GUILD_WAR_POINT = "WAR_POINT";
  public static final String MODE_GUILD_BOSS = "GUILD_BOSS";
  public static final String DEFAULT_SEASON_KEY = "CURRENT";

  public static final int GUILD_COMP_RANK_ELEM_TYPE16 = 5252;
  public static final int VIP_RANK_ELEM_TYPE16 = 18207;
  public static final int GUILD_BOSS_GUILD_RANK_ELEM_TYPE16 =
      OpcodeHash.hash16("Apple::GuildBossGuildRankInfo");
  public static final int GUILD_BOSS_MEMBER_RANK_ELEM_TYPE16 =
      OpcodeHash.hash16("Apple::GuildBossMemberRankInfo");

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
        + "updated_at INTEGER NOT NULL)",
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

  public record GuildBossMemberEntry(
      int rank, int characterId, String playerName, long score, int stageCleared) {}

  public record VipRankEntry(
      int rank, int characterId, String playerName, long useCashAmount, long updatedAt) {}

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
      upsertVipCashRecord(conn, characterId, safeName, deltaCashAmount, now);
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

  private static void fillGuildCompetitionOverrides(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    long totalCount = 0L;
    GuildRankEntry selfGuild = null;
    List<GuildRankEntry> topGuilds = List.of();
    Map<Integer, Long> warPoints = Map.of();
    try (Connection conn = dao.database().open()) {
      if (PvpMatchService.hasTable(conn, "game_guild")) {
        totalCount = queryGuildTotal(conn);
        if (totalCount > 0L) {
          topGuilds = queryGuildLeaderboard(conn, MODE_GUILD_COMPETITION, DEFAULT_SEASON_KEY, 100);
          selfGuild = querySelfGuildRank(conn, characterId, MODE_GUILD_COMPETITION, DEFAULT_SEASON_KEY);
          warPoints = queryGuildWarPoints(conn, DEFAULT_SEASON_KEY);
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query guild competition overrides", failure);
    }
    List<byte[]> infoItems = new ArrayList<>(topGuilds.size());
    for (GuildRankEntry entry : topGuilds) {
      long warPoint = warPoints.getOrDefault(entry.guildId(), 0L);
      infoItems.add(encodeGuildCompetitionEntry(entry, warPoint));
    }
    long selfWarPoint = selfGuild == null ? 0L : warPoints.getOrDefault(selfGuild.guildId(), 0L);
    overrides.put("Result", 0);
    overrides.put("Infos", ContainerPayload.arrayOf(infoItems, GUILD_COMP_RANK_ELEM_TYPE16));
    overrides.put("RankListCount", (long) infoItems.size());
    overrides.put("TotalCount", totalCount);
    overrides.put("Rank", selfGuild == null ? 0L : (long) selfGuild.rank());
    overrides.put("GuildLevel", selfGuild == null ? 0L : (long) selfGuild.guildLevel());
    overrides.put("GuildName", selfGuild == null ? "" : selfGuild.guildName());
    overrides.put("GuildMasterName", selfGuild == null ? "" : selfGuild.masterName());
    overrides.put("RatingPoint", selfGuild == null ? 0L : selfGuild.totalScore());
    overrides.put("WarPoint", selfWarPoint);
  }

  private static void fillGuildBossOverrides(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    long totalCount = 0L;
    GuildRankEntry selfGuild = null;
    List<GuildRankEntry> topGuilds = List.of();
    List<GuildBossMemberEntry> memberRanks = List.of();
    try (Connection conn = dao.database().open()) {
      if (PvpMatchService.hasTable(conn, "game_guild")) {
        totalCount = queryGuildTotal(conn);
        if (totalCount > 0L) {
          topGuilds = queryGuildLeaderboard(conn, MODE_GUILD_BOSS, DEFAULT_SEASON_KEY, 100);
          selfGuild = querySelfGuildRank(conn, characterId, MODE_GUILD_BOSS, DEFAULT_SEASON_KEY);
          if (selfGuild != null) {
            memberRanks = queryGuildBossMemberRanks(conn, selfGuild.guildId(), DEFAULT_SEASON_KEY, 100);
          }
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query guild boss overrides", failure);
    }
    List<byte[]> guildItems = new ArrayList<>(topGuilds.size());
    for (GuildRankEntry entry : topGuilds) {
      guildItems.add(encodeGuildBossGuildEntry(entry));
    }
    List<byte[]> memberItems = new ArrayList<>(memberRanks.size());
    for (GuildBossMemberEntry entry : memberRanks) {
      memberItems.add(encodeGuildBossMemberEntry(entry));
    }
    overrides.put("Result", 0);
    overrides.put("GuildRanks", ContainerPayload.arrayOf(guildItems, GUILD_BOSS_GUILD_RANK_ELEM_TYPE16));
    overrides.put("MemberRanks", ContainerPayload.arrayOf(memberItems, GUILD_BOSS_MEMBER_RANK_ELEM_TYPE16));
    overrides.put("TotalCount", totalCount);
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
    long requestTime = LoginProtocolCodec.appleMicroseconds(LocalDateTime.now(ZoneOffset.UTC));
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
}