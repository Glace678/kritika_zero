// 【职责】处理开远征、进本、伤害、结算和成员分钻。
// 【上下游】GuildExpeditionService 保留原入口，本模块只管具体业务。
// 【不变量】每步沿用原事务；周锁、活动状态和奖池总额按原规则校验。
// 【修改指南】先核对正常 SQLite 落盘与原 P12 报文，再改行为。
package org.jfzr.pvp;

import static org.jfzr.pvp.GuildExpeditionService.AUTH_KEY_SIEGE;
import static org.jfzr.pvp.GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL;
import static org.jfzr.pvp.GuildExpeditionService.RESULT_ALREADY_ACTIVE;
import static org.jfzr.pvp.GuildExpeditionService.RESULT_GUILD_LEVEL_TOO_LOW;
import static org.jfzr.pvp.GuildExpeditionService.RESULT_INVALID_STATE;
import static org.jfzr.pvp.GuildExpeditionService.RESULT_NOVICE_GUILD_FORBIDDEN;
import static org.jfzr.pvp.GuildExpeditionService.RESULT_NO_GUILD;
import static org.jfzr.pvp.GuildExpeditionService.RESULT_OK;
import static org.jfzr.pvp.GuildExpeditionService.RESULT_PERMISSION_DENIED;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.pvp.GuildExpeditionService.DiamondSplitResult;
import org.jfzr.pvp.GuildExpeditionService.ExpeditionActionResult;
import org.jfzr.pvp.GuildExpeditionService.MemberShare;

final class GuildExpeditionRuns {
  private GuildExpeditionRuns() {}

  static long startExpedition(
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
    GuildExpeditionSchema.ensureSchema(conn);
    validateGuildEligibilityIfPresent(conn, guildId);
    if (hasActiveExpedition(conn, guildId, stageHash)) {
      return 0L;
    }
    return GuildExpeditionWrites.start(conn, guildId, guildName, stageHash, bossMaxHp, nowMs);
  }

  static boolean hasWeeklyClaimLock(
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

  static boolean hasAliveCharacterGuard(Connection conn) throws SQLException {
    return PvpMatchService.hasTable(conn, "game_character")
        && GuildExpeditionService.hasColumn(conn, "game_character", "delete_at");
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

  static long recordBossDamage(
      P12WaveStateDao dao, long runId, int characterId, String playerName, long damage) {
    if (dao == null || runId <= 0L || characterId <= 0 || damage <= 0L) {
      throw new BusinessRejectionException("Invalid expedition damage report");
    }
    return dao.runAtomic(true, conn -> GuildExpeditionWrites.recordDamage(conn, runId, characterId, playerName, damage));
  }

  private static void validateGuildEligibilityIfPresent(Connection conn, int guildId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_guild")
        || !GuildExpeditionService.hasColumn(conn, "game_guild", "level")
        || !GuildExpeditionService.hasColumn(conn, "game_guild", "novice")) {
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

  static ExpeditionActionResult enterExpeditionStage(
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
    GuildExpeditionSchema.ensureSchema(conn);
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

  static ExpeditionActionResult reportExpeditionDamage(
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

  static ExpeditionActionResult settleExpeditionByOfficer(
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

  static void requireGuildMember(Connection conn, int guildId, int characterId)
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
  static DiamondSplitResult settleAndDistributeDiamonds(
      P12WaveStateDao dao, long runId, long diamondPool) {
    if (dao == null || runId <= 0L || diamondPool < 0L) {
      throw new BusinessRejectionException("Invalid diamond split request");
    }
    return dao.runAtomic(true, conn -> settleAtomic(conn, runId, diamondPool, null));
  }

  static DiamondSplitResult settleAndDistributeDiamonds(
      P12WaveStateDao dao, long runId, long diamondPool, int actorCharacterId) {
    if (dao == null || runId <= 0L || diamondPool < 0L || actorCharacterId <= 0) {
      throw new BusinessRejectionException("Invalid diamond split request");
    }
    return dao.runAtomic(true, conn -> settleAtomic(conn, runId, diamondPool, actorCharacterId));
  }

  static DiamondSplitResult settleAtomic(
      Connection conn, long runId, long diamondPool, Integer actorCharacterId) throws SQLException {
    GuildExpeditionSchema.ensureSchema(conn);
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
    List<MemberShare> raw = GuildExpeditionRewards.loadRawContributions(conn, runId, guildId, stageHash, weekKey);
    long totalDamage = raw.stream().mapToLong(MemberShare::damageDealt).reduce(0L, Math::addExact);
    if (raw.isEmpty() || totalDamage <= 0L) {
      if (GuildExpeditionRewards.loadHistoricalDamage(conn, runId) <= 0L) {
        throw new BusinessRejectionException("No damage contributors to split diamonds");
      }
      GuildExpeditionWrites.closeRun(conn, runId, 0L, now);
      return new DiamondSplitResult(runId, 0L, 0L, List.of());
    }
    List<MemberShare> shares = GuildExpeditionRewards.computeHamiltonSplit(raw, totalDamage, diamondPool);
    for (MemberShare share : shares) {
      GuildExpeditionRewards.awardMemberShare(conn, runId, guildId, stageHash, weekKey, share, now);
    }
    GuildExpeditionWrites.closeRun(conn, runId, diamondPool, now);
    return new DiamondSplitResult(runId, diamondPool, totalDamage, shares);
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
        if (!rs.next() || !GuildManagementAuthority.hasAuthority(conn, guildId, rs.getString(1), AUTH_KEY_SIEGE)) {
          throw new BusinessRejectionException(
              "Character " + actorCharacterId + " lacks officer authority for guild " + guildId);
        }
      }
    }
  }

  static boolean hasGuildMemberGradeColumn(Connection conn) throws SQLException {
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

  static long walletDiamonds(P12WaveStateDao dao, int characterId) {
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
}
