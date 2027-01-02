// 【模块职责】管理公会远征进度、Boss 伤害贡献与参与成员钻石精确守恒分配。
// 【上游入口与下游输出】P12SocialService 按 6 个 GuildExpeditionSystem 及相关公会战 opcode 委派至此。
// 【线程模型与不变量】所有只读查询绝不写入或建表；分钻采用最大余数法保证总和严格守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动分钻或结算规则后运行 PhaseEPvpRaidRegression。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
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

  public static final long SIEGE_DONATE_GOLD_PER_POINT = 100L;
  public static final int MAX_WEEKLY_DONATE_POINT = 10_000;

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

  public record BossBattleOutcome(
      int guildId, int stageLevel, long remainingHp, boolean defeated, long bossPointDelta) {}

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
    GuildExpeditionSchema.ensureGuildBossSchema(conn);
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    GuildExpeditionSchema.ensureSchema(conn);
  }

  public static long startExpedition(
      P12WaveStateDao dao, int guildId, String guildName, int stageHash, long bossMaxHp) {
    return GuildExpeditionRuns.startExpedition(dao, guildId, guildName, stageHash, bossMaxHp);
  }

  static boolean hasWeeklyClaimLock(
      Connection conn, int characterId, int stageHash, String weekKey) throws SQLException {
    return GuildExpeditionRuns.hasWeeklyClaimLock(conn, characterId, stageHash, weekKey);
  }

  static boolean hasAliveCharacterGuard(Connection conn) throws SQLException {
    return GuildExpeditionRuns.hasAliveCharacterGuard(conn);
  }

  public static long recordBossDamage(
      P12WaveStateDao dao, long runId, int characterId, String playerName, long damage) {
    return GuildExpeditionRuns.recordBossDamage(dao, runId, characterId, playerName, damage);
  }

  public static ExpeditionActionResult enterExpeditionStage(
      P12WaveStateDao dao, int characterId, int stageHash, long bossMaxHp) {
    return GuildExpeditionRuns.enterExpeditionStage(dao, characterId, stageHash, bossMaxHp);
  }

  public static ExpeditionActionResult reportExpeditionDamage(
      P12WaveStateDao dao, long runId, int characterId, String playerName, long damage) {
    return GuildExpeditionRuns.reportExpeditionDamage(dao, runId, characterId, playerName, damage);
  }

  public static ExpeditionActionResult settleExpeditionByOfficer(
      P12WaveStateDao dao, long runId, long diamondPool, int actorCharacterId) {
    return GuildExpeditionRuns.settleExpeditionByOfficer(dao, runId, diamondPool, actorCharacterId);
  }

  static void requireGuildMember(Connection conn, int guildId, int characterId)
      throws SQLException {
    GuildExpeditionRuns.requireGuildMember(conn, guildId, characterId);
  }

  // 仅供受信任服务端内部定时结算与既有回归夹具调用；协议入口必须调用带 actorCharacterId 的 4 参数重载。
  public static DiamondSplitResult settleAndDistributeDiamonds(
      P12WaveStateDao dao, long runId, long diamondPool) {
    return GuildExpeditionRuns.settleAndDistributeDiamonds(dao, runId, diamondPool);
  }

  public static DiamondSplitResult settleAndDistributeDiamonds(
      P12WaveStateDao dao, long runId, long diamondPool, int actorCharacterId) {
    return GuildExpeditionRuns.settleAndDistributeDiamonds(dao, runId, diamondPool, actorCharacterId);
  }

  public static long walletDiamonds(P12WaveStateDao dao, int characterId) {
    return GuildExpeditionRuns.walletDiamonds(dao, characterId);
  }

  public static void handlePacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    GuildSystemPackets.handlePacket(dao, characterId, session, packet, overrides);
  }

  public static int resolveCharacterGuildId(Connection conn, int characterId) throws SQLException {
    if (conn == null || characterId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")) {
      return 0;
    }
    String sql = GuildExpeditionRuns.hasAliveCharacterGuard(conn)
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

  static long toAppleMicros(long epochMillis) {
    if (epochMillis <= 0L) {
      return 0L;
    }
    return LoginProtocolCodec.appleMicroseconds(
        LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC));
  }

  static boolean hasColumn(Connection conn, String table, String column)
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

  public static byte[] encodeDistributeDiaRequest(
      int targetCharacterId, long amount, String requestKey) {
    return GuildDiamondDistribution.encodeDistributeDiaRequest(targetCharacterId, amount, requestKey);
  }

  public static byte[] encodeUpdateAuthorityRequest(Map<Integer, Integer> authorities) {
    return GuildManagementAuthority.encodeUpdateAuthorityRequest(authorities);
  }

  public static long depositGuildTreasuryDia(P12WaveStateDao dao, int guildId, long amount) {
    return GuildDiamondDistribution.depositGuildTreasuryDia(dao, guildId, amount);
  }

  public static long readGuildTreasuryDia(Database db, long guildId) {
    return GuildTreasuryLedger.read(db, guildId);
  }

  public static long readMemberReceivedDia(Database db, long guildId, long characterId) {
    return GuildTreasuryLedger.received(db, guildId, characterId);
  }

  public static boolean isValidAuthorityKey(int keyId) {
    return GuildManagementAuthority.isValidAuthorityKey(keyId);
  }

  public static boolean isValidAuthorityMask(int mask) {
    return GuildManagementAuthority.isValidAuthorityMask(mask);
  }

  public static int defaultAuthorityMask(int keyId) {
    return GuildManagementAuthority.defaultAuthorityMask(keyId);
  }

  public static Map<Integer, Integer> defaultAuthorityMatrix() {
    return GuildManagementAuthority.defaultAuthorityMatrix();
  }

  public static boolean hasAuthority(Connection conn, long guildId, String grade, int keyId)
      throws SQLException {
    return GuildManagementAuthority.hasAuthority(conn, guildId, grade, keyId);
  }

  public static boolean consumePendingAuthorityRefresh(long guildId) {
    return GuildManagementAuthority.consumePendingAuthorityRefresh(guildId);
  }

  public static List<Map<String, Object>> readGuildManagementAuthorityWire(
      Database db, long guildId) {
    return GuildManagementAuthority.readGuildManagementAuthorityWire(db, guildId);
  }

  static byte[] int32Le(int value) {
    return GuildManagementAuthority.int32Le(value);
  }

  public static String authorityKeyName(int keyId) {
    return GuildManagementAuthority.authorityKeyName(keyId);
  }

  public static int authorityKeyId(String keyName) {
    return GuildManagementAuthority.authorityKeyId(keyName);
  }

  record GuildMemberContext(int guildId, String grade, int level, boolean novice) {}

  public static String siegeCycleKey(long nowMillis) {
    return RaidInstanceService.weekKey(Instant.ofEpochMilli(nowMillis));
  }

  public static void occupySiegeZone(
      P12WaveStateDao dao, int guildId, int zoneId, boolean isAttackWin) {
    GuildSiegePresence.occupySiegeZone(dao, guildId, zoneId, isAttackWin);
  }

  public static void recordSiegeAttendance(
      P12WaveStateDao dao, int guildId, int characterId, int zoneId) {
    GuildSiegePresence.recordSiegeAttendance(dao, guildId, characterId, zoneId);
  }

  public static long refundSiegeBids(
      P12WaveStateDao dao, String cycleKey, int zoneId, int winnerGuildId) {
    return GuildSiegeBids.refundSiegeBids(dao, cycleKey, zoneId, winnerGuildId);
  }

  static GuildMemberContext findSiegeMember(Connection conn, int characterId)
      throws SQLException {
    return GuildSiegeEligibility.findSiegeMember(conn, characterId);
  }

  static GuildMemberContext findSiegeOfficer(Connection conn, int characterId)
      throws SQLException {
    return GuildSiegeEligibility.findSiegeOfficer(conn, characterId);
  }

  static GuildMemberContext requireSiegeMember(Connection conn, int characterId)
      throws SQLException {
    return GuildSiegeEligibility.requireSiegeMember(conn, characterId);
  }

  static GuildMemberContext requireSiegeOfficer(Connection conn, int characterId)
      throws SQLException {
    return GuildSiegeEligibility.requireSiegeOfficer(conn, characterId);
  }

  static GuildMemberContext loadGuildMemberContext(Connection conn, int characterId)
      throws SQLException {
    return GuildSiegeEligibility.loadGuildMemberContext(conn, characterId);
  }

  static long lookupReadOnlyGuildId(Connection conn, int characterId) throws SQLException {
    return GuildSiegeEligibility.lookupReadOnlyGuildId(conn, characterId);
  }

  static int readLeInt(byte[] body, int offset) {
    return GuildSiegePresence.readLeInt(body, offset);
  }

  public static long bossPoint(P12WaveStateDao dao, long guildId, long characterId) {
    return GuildBossProgress.bossPoint(dao, guildId, characterId);
  }

  public static BossBattleOutcome recordGuildBossBattleResult(
      P12WaveStateDao dao, int guildId, int characterId, long damage, long nowMs) {
    return GuildBossProgress.recordGuildBossBattleResult(dao, guildId, characterId, damage, nowMs);
  }

  public static boolean releaseGuildBossLock(
      P12WaveStateDao dao, int guildId, int characterId, long nowMs) {
    return GuildBossProgress.releaseGuildBossLock(dao, guildId, characterId, nowMs);
  }

  public static boolean startBossStage(
      P12WaveStateDao dao, int characterId, String fallbackName, long nowMs, long leaseMs) {
    return GuildBossStages.startBossStage(dao, characterId, fallbackName, nowMs, leaseMs);
  }

  public static CombatSettlementReceipt settleGuildBossBattle(
      P12WaveStateDao dao, String battleId, int guildId, int characterId,
      long damage, long treasuryDiaBonus, long weeklyWarPointDelta, long nowMs) {
    return GuildBattleSettlement.settleGuildBossBattle(
        dao, battleId, guildId, characterId, damage, treasuryDiaBonus, weeklyWarPointDelta,
        nowMs);
  }

  public static CombatSettlementReceipt settleSiegeZoneBattle(
      P12WaveStateDao dao, String battleId, int guildId, int zoneId, boolean isAttackWin,
      List<Integer> attendeeCharacterIds, long treasuryDiaReward, long memberWarPointDelta,
      long nowMs) {
    return GuildBattleSettlement.settleSiegeZoneBattle(
        dao, battleId, guildId, zoneId, isAttackWin, attendeeCharacterIds, treasuryDiaReward,
        memberWarPointDelta, nowMs);
  }

  public static CombatSettlementReceipt settleCompetitionRound(
      P12WaveStateDao dao, String roundId, String seasonKey, long guildId, long opponentGuildId,
      int roundNo, String stageId, long clearTimeMs, int myScore, int opponentScore,
      int resultCode, String victoryGuild, int ratingDelta, int warPointDelta,
      int actorCharacterId, String players, long nowMs) {
    return GuildBattleSettlement.settleCompetitionRound(
        dao, roundId, seasonKey, guildId, opponentGuildId, roundNo, stageId, clearTimeMs,
        myScore, opponentScore, resultCode, victoryGuild, ratingDelta, warPointDelta,
        actorCharacterId, players, nowMs);
  }

  public static CombatSettlementReceipt settleExpeditionCombat(
      P12WaveStateDao dao, String settlementId, long runId, int actorCharacterId, long diamondPool,
      String stageId, long clearDurationMs, String players, long treasuryDiaBonus, long nowMs) {
    return GuildBattleSettlement.settleExpeditionCombat(
        dao, settlementId, runId, actorCharacterId, diamondPool, stageId, clearDurationMs,
        players, treasuryDiaBonus, nowMs);
  }

  public static CombatSettlementReceipt depositTreasuryDiaIdempotent(
      P12WaveStateDao dao, String settlementId, int guildId, long amount, long nowMs) {
    return GuildBattleSettlement.depositTreasuryDiaIdempotent(dao, settlementId, guildId, amount, nowMs);
  }
}
