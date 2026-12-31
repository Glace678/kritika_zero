// 【模块职责】提供公会远征入场单事务原子校验与建局防线胶囊，阻断跨连接 TOCTOU 与幽灵活跃局。
// 【上游入口与下游输出】供 GuildExpeditionService 次日单行接线调用，直接读写 SQLite 远征与公会表并返回 ExpeditionActionResult。
// 【线程模型与不变量】成员资格联表校验、活跃局判重与写入必须在同一次 runAtomic(true) 写事务内序列化执行；表或行缺失一律 fail-closed。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改校验条件或返回码后运行 L087_GuildExpeditionEnterRaceTest 与 GuildExpeditionLifecycleRegression。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.GuildExpeditionService.ExpeditionActionResult;
import org.jfzr.pvp.PvpMatchService;

/**
 * Loop L087 独立远征入场原子防线胶囊。
 *
 * <p>在不修改存量文件与 Astra 禁区的前提下，将成员归属校验、公会存活与等级/新手检查、活跃局去重与 {@code guild_expedition_run}
 * 插入全部收口进单次 {@link P12WaveStateDao#runAtomic(boolean, P12WaveStateDao.SqlWriteWork)} 写事务。
 */
public final class L087_GuildExpeditionEntryGuard {
  private static final int SQLITE_CONSTRAINT = 19;
  private static final String SQL_VERIFY_MEMBER_AND_GUILD =
      "SELECT g.id, g.guild_id, g.level, g.novice, m.grade "
          + "FROM guild_member m INNER JOIN game_guild g ON g.id = m.guild_id "
          + "WHERE m.character_id = ? LIMIT 1";
  private static final String SQL_HAS_ACTIVE_EXPEDITION =
      "SELECT 1 FROM guild_expedition_run WHERE guild_id = ? AND stage_hash = ? AND settled = 0 LIMIT 1";
  private static final String SQL_INSERT_EXPEDITION_RUN =
      "INSERT INTO guild_expedition_run(guild_id, guild_name, stage_hash, boss_max_hp, "
          + "boss_remaining_hp, state, started_at) VALUES(?, ?, ?, ?, ?, 'ACTIVE', ?)";

  private L087_GuildExpeditionEntryGuard() {}

  /** 单事务联表成员与公会资格核验结果。 */
  public record MemberGuildVerification(
      int resultCode,
      int guildId,
      String guildName,
      int guildLevel,
      boolean novice,
      String grade,
      String reason) {
    public boolean ok() {
      return resultCode == GuildExpeditionService.RESULT_OK;
    }
  }

  /**
   * 在同一写事务连接内严格核验角色成员资格与公会状态（fail-closed）。
   *
   * <p>若公会表缺失、无匹配联表记录、归属公会不匹配、新手公会或公会等级不足，一律返回对应拒绝码。
   */
  public static MemberGuildVerification requireActiveMemberAndGuildAtomic(
      Connection conn, int characterId, int expectedGuildId, int minGuildLevel)
      throws SQLException {
    if (conn == null || characterId <= 0) {
      return rejected(GuildExpeditionService.RESULT_INVALID_STATE, "Invalid character or connection");
    }
    if (!hasGuildCoreTables(conn)) {
      return rejected(GuildExpeditionService.RESULT_NO_GUILD, "Guild tables unavailable");
    }
    int requiredLevel = resolveMinGuildLevel(minGuildLevel);
    try (PreparedStatement ps = conn.prepareStatement(SQL_VERIFY_MEMBER_AND_GUILD)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return rejected(GuildExpeditionService.RESULT_NO_GUILD, "Character is not in an active guild");
        }
        return evaluateMemberRow(rs, expectedGuildId, requiredLevel);
      }
    }
  }

  /**
   * 供 {@code startExpedition} 次日接线点替换 {@code validateGuildEligibilityIfPresent} 使用的严格校验。
   *
   * <p>表/列缺失或 {@code game_guild} 无匹配行时一律 fail-closed 抛出 {@link BusinessRejectionException}。
   */
  public static void requireGuildExistsAndEligibleAtomic(
      Connection conn, int guildId, int minGuildLevel) throws SQLException {
    if (conn == null || guildId <= 0) {
      throw new BusinessRejectionException("Invalid guild id for expedition: " + guildId);
    }
    if (!PvpMatchService.hasTable(conn, "game_guild")
        || !hasColumn(conn, "game_guild", "level")
        || !hasColumn(conn, "game_guild", "novice")) {
      throw new BusinessRejectionException("Guild schema unavailable for expedition: " + guildId);
    }
    int requiredLevel = resolveMinGuildLevel(minGuildLevel);
    try (PreparedStatement ps = conn.prepareStatement("SELECT level, novice FROM game_guild WHERE id = ?")) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Guild not found or already dissolved: " + guildId);
        }
        enforceGuildEligibility(guildId, rs.getInt(1), rs.getInt(2) != 0, requiredLevel);
      }
    }
  }

  /**
   * 在单次 {@code dao.runAtomic(true, ...)} 写事务内原子完成建表保障、成员资格校验、活跃局去重与入场写入。
   */
  public static ExpeditionActionResult enterExpeditionStageAtomic(
      P12WaveStateDao dao, int characterId, int stageHash, long bossMaxHp, int minGuildLevel) {
    if (dao == null || characterId <= 0 || stageHash == 0 || bossMaxHp <= 0L) {
      return new ExpeditionActionResult(
          GuildExpeditionService.RESULT_INVALID_STATE,
          0L,
          0L,
          null,
          "Invalid expedition start parameters");
    }
    return dao.runAtomic(
        true,
        conn -> executeEnterInWriteTxn(conn, characterId, stageHash, bossMaxHp, minGuildLevel));
  }

  private static ExpeditionActionResult executeEnterInWriteTxn(
      Connection conn, int characterId, int stageHash, long bossMaxHp, int minGuildLevel)
      throws SQLException {
    GuildExpeditionService.ensureSchema(conn);
    MemberGuildVerification verified =
        requireActiveMemberAndGuildAtomic(conn, characterId, 0, minGuildLevel);
    if (!verified.ok()) {
      return new ExpeditionActionResult(verified.resultCode(), 0L, 0L, null, verified.reason());
    }
    if (hasActiveExpedition(conn, verified.guildId(), stageHash)) {
      return alreadyActiveResult();
    }
    long runId = insertActiveRun(conn, verified.guildId(), verified.guildName(), stageHash, bossMaxHp);
    if (runId <= 0L) {
      return alreadyActiveResult();
    }
    return new ExpeditionActionResult(
        GuildExpeditionService.RESULT_OK, runId, bossMaxHp, null, "STARTED");
  }

  private static MemberGuildVerification evaluateMemberRow(
      ResultSet rs, int expectedGuildId, int requiredLevel) throws SQLException {
    int guildId = rs.getInt(1);
    String guildName = rs.getString(2) == null ? "" : rs.getString(2);
    int level = rs.getInt(3);
    boolean novice = rs.getInt(4) != 0;
    String grade = rs.getString(5) == null ? "" : rs.getString(5);
    if (expectedGuildId > 0 && guildId != expectedGuildId) {
      return rejected(GuildExpeditionService.RESULT_NO_GUILD, "Character guild mismatch");
    }
    if (novice) {
      return rejected(GuildExpeditionService.RESULT_NOVICE_GUILD_FORBIDDEN, "Novice guild forbidden");
    }
    if (level < requiredLevel) {
      return rejected(
          GuildExpeditionService.RESULT_GUILD_LEVEL_TOO_LOW, "Guild level below unlock threshold");
    }
    return new MemberGuildVerification(
        GuildExpeditionService.RESULT_OK, guildId, guildName, level, false, grade, "OK");
  }

  private static void enforceGuildEligibility(
      int guildId, int level, boolean novice, int requiredLevel) {
    if (novice) {
      throw new BusinessRejectionException("Novice guild cannot start expedition: " + guildId);
    }
    if (level < requiredLevel) {
      throw new BusinessRejectionException(
          "Guild level " + level + " below expedition unlock level " + requiredLevel);
    }
  }

  private static boolean hasActiveExpedition(Connection conn, int guildId, int stageHash)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_HAS_ACTIVE_EXPEDITION)) {
      ps.setInt(1, guildId);
      ps.setInt(2, stageHash);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long insertActiveRun(
      Connection conn, int guildId, String guildName, int stageHash, long bossMaxHp)
      throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(SQL_INSERT_EXPEDITION_RUN, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, guildId);
      ps.setString(2, guildName);
      ps.setInt(3, stageHash);
      ps.setLong(4, bossMaxHp);
      ps.setLong(5, bossMaxHp);
      ps.setLong(6, System.currentTimeMillis());
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    } catch (SQLException failure) {
      if (isActiveStageUniqueViolation(failure)) {
        return 0L;
      }
      throw failure;
    }
  }

  private static boolean isActiveStageUniqueViolation(SQLException failure) {
    String msg = failure.getMessage();
    if (msg == null) {
      return false;
    }
    boolean uniqueMsg =
        msg.contains("ux_guild_expedition_active_stage")
            || msg.contains("UNIQUE constraint failed: guild_expedition_run");
    return failure.getErrorCode() == SQLITE_CONSTRAINT || uniqueMsg;
  }

  private static boolean hasGuildCoreTables(Connection conn) throws SQLException {
    return PvpMatchService.hasTable(conn, "guild_member")
        && PvpMatchService.hasTable(conn, "game_guild");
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

  private static int resolveMinGuildLevel(int minGuildLevel) {
    return minGuildLevel > 0 ? minGuildLevel : GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL;
  }

  private static MemberGuildVerification rejected(int resultCode, String reason) {
    return new MemberGuildVerification(resultCode, 0, "", 0, false, "", reason);
  }

  private static ExpeditionActionResult alreadyActiveResult() {
    return new ExpeditionActionResult(
        GuildExpeditionService.RESULT_ALREADY_ACTIVE,
        0L,
        0L,
        null,
        "Active expedition already exists for stage");
  }
}
