// 【模块职责】封装远征直开、攻城战结算与远征资格查询的单事务原子门禁胶囊，杜绝已解散/新手/被踢成员越权写入。
// 【上游入口与下游输出】供 GuildExpeditionService、GuildHandler 与 GuildDao 接线调用，复用 SQLite 写事务并返回 runId 或 CombatSettlementReceipt。
// 【线程模型与不变量】公会存活、novice=0、等级门槛与成员归属均在同一写事务内通过 INNER JOIN game_guild 原子校验；表/行缺失一律 fail-closed 回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改门禁逻辑或 SQL 后须运行 server-source/build.py 与 L087_ExpeditionSiegeEligibilityRaceTest 32 线程回归。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.GuildExpeditionService.CombatSettlementReceipt;
import org.jfzr.pvp.GuildRankStore;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RaidInstanceService;

/**
 * Loop L087 远征直开与攻城结算原子门禁胶囊（零冲突文件锁独立交付）。
 */
public final class L087_ExpeditionSiegeEligibilityGuard {
  public static final String ERR_GUILD_NOT_FOUND = "GUILD_NOT_FOUND_OR_DISSOLVED";
  public static final String ERR_NOVICE_GUILD = "NOVICE_GUILD_FORBIDDEN";
  public static final String ERR_GUILD_LEVEL_LOW = "GUILD_LEVEL_TOO_LOW";
  public static final String ERR_NOT_ACTIVE_MEMBER = "CHARACTER_NOT_ACTIVE_GUILD_MEMBER";
  public static final String ERR_SCHEMA_UNAVAILABLE = "GUILD_SCHEMA_UNAVAILABLE";

  private static final int SQLITE_CONSTRAINT = 19;
  private static final String SQL_GUILD_STATUS =
      "SELECT level, novice FROM game_guild WHERE id = ? LIMIT 1";
  private static final String SQL_MEMBER_JOIN_BASIC =
      "SELECT g.id, g.guild_id, g.level, g.novice, m.grade "
          + "FROM guild_member m INNER JOIN game_guild g ON g.id = m.guild_id "
          + "WHERE m.character_id = ? LIMIT 1";
  private static final String SQL_MEMBER_JOIN_ALIVE =
      "SELECT g.id, g.guild_id, g.level, g.novice, m.grade "
          + "FROM guild_member m INNER JOIN game_guild g ON g.id = m.guild_id "
          + "LEFT JOIN game_character ch ON ch.id = m.character_id "
          + "WHERE m.character_id = ? "
          + "AND (ch.id IS NULL OR ch.delete_at IS NULL OR trim(ch.delete_at) = '') LIMIT 1";
  private static final String SQL_HAS_ACTIVE_EXPEDITION =
      "SELECT 1 FROM guild_expedition_run WHERE guild_id = ? AND stage_hash = ? AND settled = 0 LIMIT 1";
  private static final String SQL_INSERT_EXPEDITION_RUN =
      "INSERT INTO guild_expedition_run(guild_id,guild_name,stage_hash,week_key,"
          + "boss_max_hp,boss_remaining_hp,state,started_at) VALUES(?,?,?,?,?,?,'ACTIVE',?)";
  private static final String SQL_CLAIM_SETTLEMENT =
      "INSERT OR IGNORE INTO guild_settlement_idempotency("
          + "settlement_id,settlement_type,guild_id,character_id,result_json,created_at) "
          + "VALUES(?,?,?,?,?,?)";
  private static final String SQL_OCCUPY_SIEGE_ZONE =
      "INSERT INTO guild_siege_zone(zone_id,owner_guild_id,occupied_at,state) "
          + "VALUES(?,?,?,'OCCUPIED') ON CONFLICT(zone_id) DO UPDATE SET "
          + "owner_guild_id=excluded.owner_guild_id, occupied_at=excluded.occupied_at, state='OCCUPIED'";
  private static final String SQL_DEPOSIT_TREASURY =
      "INSERT INTO guild_treasury_dia(guild_id,balance,updated_at) VALUES(?,?,?) "
          + "ON CONFLICT(guild_id) DO UPDATE SET balance=balance+excluded.balance, "
          + "updated_at=excluded.updated_at";

  private L087_ExpeditionSiegeEligibilityGuard() {}

  /** 单连接联表远征资格核验快照（结果码对齐 GuildDao.ExpeditionEligibility: 0/1/2/3）。 */
  public record EligibilitySnapshot(
      boolean eligible, int resultCode, long guildId, String guildName,
      int guildLevel, boolean novice, String grade) {}

  /** 在当前事务连接内严格校验公会存活、非新手且满足等级（fail-closed，取消缺行静默放行）。 */
  public static void requireActiveNonNoviceGuild(Connection conn, int guildId, int minLevel)
      throws SQLException {
    if (conn == null || guildId <= 0) {
      throw new BusinessRejectionException(ERR_GUILD_NOT_FOUND + ": " + guildId);
    }
    if (!hasGuildEligibilitySchema(conn)) {
      throw new BusinessRejectionException(ERR_SCHEMA_UNAVAILABLE);
    }
    try (PreparedStatement ps = conn.prepareStatement(SQL_GUILD_STATUS)) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException(ERR_GUILD_NOT_FOUND + ": " + guildId);
        }
        enforceGuildRow(guildId, rs.getInt(1), rs.getInt(2) != 0, minLevel);
      }
    }
  }

  /** 在当前事务连接内通过 INNER JOIN game_guild 原子校验成员归属、公会存活、非新手与等级。 */
  public static void requireActiveNonNoviceMember(
      Connection conn, int actorCharacterId, int guildId, int minLevel) throws SQLException {
    if (conn == null || actorCharacterId <= 0 || guildId <= 0) {
      throw new BusinessRejectionException(ERR_NOT_ACTIVE_MEMBER);
    }
    EligibilitySnapshot snap = checkExpeditionEligibilityAtomic(conn, actorCharacterId, minLevel);
    if (snap.resultCode() == GuildExpeditionService.RESULT_NO_GUILD || snap.guildId() != guildId) {
      throw new BusinessRejectionException(ERR_NOT_ACTIVE_MEMBER + ": char=" + actorCharacterId);
    }
    if (snap.resultCode() == GuildExpeditionService.RESULT_NOVICE_GUILD_FORBIDDEN) {
      throw new BusinessRejectionException(ERR_NOVICE_GUILD + ": " + guildId);
    }
    if (snap.resultCode() == GuildExpeditionService.RESULT_GUILD_LEVEL_TOO_LOW) {
      throw new BusinessRejectionException(ERR_GUILD_LEVEL_LOW + ": " + snap.guildLevel());
    }
  }

  /** 单连接原子核验角色远征资格，消除 GuildDao.expeditionEligibility 跨连接 TOCTOU 窗口。 */
  public static EligibilitySnapshot checkExpeditionEligibilityAtomic(
      Connection conn, long characterId, int minLevel) throws SQLException {
    if (conn == null || characterId <= 0L || !hasMemberAndGuildTables(conn)) {
      return noGuildSnapshot();
    }
    String sql = hasAliveCharacterGuard(conn) ? SQL_MEMBER_JOIN_ALIVE : SQL_MEMBER_JOIN_BASIC;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return noGuildSnapshot();
        }
        return evaluateMemberRow(rs, minLevel);
      }
    }
  }

  /** 严格版远征直开入口（保留原版 MIN_EXPEDITION_GUILD_LEVEL 门槛）。 */
  public static long startExpeditionStrict(
      P12WaveStateDao dao, int guildId, String guildName, int stageHash, long bossMaxHp) {
    return startExpeditionStrict(
        dao, guildId, guildName, stageHash, bossMaxHp,
        GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL, System.currentTimeMillis());
  }

  /** 在单次写事务内严格校验公会存活、非新手与等级后开启远征局，禁止已解散/伪造公会建单。 */
  public static long startExpeditionStrict(
      P12WaveStateDao dao, int guildId, String guildName, int stageHash,
      long bossMaxHp, int minLevel, long nowMs) {
    if (dao == null || bossMaxHp <= 0L) {
      return 0L;
    }
    int effectiveMin = minLevel > 0 ? minLevel : GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL;
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    String safeName = guildName == null ? "" : guildName;
    return dao.runAtomic(true, conn ->
        startExpeditionAtomic(conn, guildId, safeName, stageHash, bossMaxHp, effectiveMin, ts));
  }

  /** 严格版攻城据点战结算入口（透传 actorCharacterId 并在单写事务内复核成员归属与非新手公会）。 */
  public static CombatSettlementReceipt settleSiegeZoneBattleStrict(
      P12WaveStateDao dao, String settlementId, int actorCharacterId, int guildId, int zoneId,
      boolean isAttackWin, List<Integer> attendeeCharacterIds, long treasuryDiaReward,
      long memberWarPointDelta, long nowMs) {
    return settleSiegeZoneBattleStrict(
        dao, settlementId, actorCharacterId, guildId, zoneId, isAttackWin,
        attendeeCharacterIds, treasuryDiaReward, memberWarPointDelta, 0, nowMs);
  }

  /** 带显式最低公会等级门槛的严格攻城战结算入口。 */
  public static CombatSettlementReceipt settleSiegeZoneBattleStrict(
      P12WaveStateDao dao, String settlementId, int actorCharacterId, int guildId, int zoneId,
      boolean isAttackWin, List<Integer> attendeeCharacterIds, long treasuryDiaReward,
      long memberWarPointDelta, int minGuildLevel, long nowMs) {
    if (dao == null || settlementId == null || settlementId.isBlank()
        || actorCharacterId <= 0 || guildId <= 0 || zoneId <= 0) {
      String safeId = settlementId == null ? "" : settlementId;
      return rejectedSiegeReceipt(safeId, guildId, actorCharacterId, "Invalid siege settlement parameters");
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    List<Integer> safeAttendees = attendeeCharacterIds == null ? List.of() : attendeeCharacterIds;
    try {
      return dao.runAtomic(true, conn -> settleSiegeAtomic(
          conn, settlementId, actorCharacterId, guildId, zoneId, isAttackWin,
          safeAttendees, treasuryDiaReward, memberWarPointDelta, minGuildLevel, ts));
    } catch (BusinessRejectionException rejected) {
      String reason = rejected.getMessage() == null ? "Rejected" : rejected.getMessage();
      return rejectedSiegeReceipt(settlementId, guildId, actorCharacterId, reason);
    }
  }

  private static long startExpeditionAtomic(
      Connection conn, int guildId, String guildName, int stageHash,
      long bossMaxHp, int minLevel, long ts) throws SQLException {
    GuildExpeditionService.ensureSchema(conn);
    requireActiveNonNoviceGuild(conn, guildId, minLevel);
    if (hasActiveExpedition(conn, guildId, stageHash)) {
      return 0L;
    }
    String weekKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(ts));
    return insertExpeditionRun(conn, guildId, guildName, stageHash, weekKey, bossMaxHp, ts);
  }

  private static CombatSettlementReceipt settleSiegeAtomic(
      Connection conn, String settlementId, int actorCharacterId, int guildId, int zoneId,
      boolean isAttackWin, List<Integer> attendees, long treasuryDiaReward,
      long memberWarPointDelta, int minGuildLevel, long ts) throws SQLException {
    GuildExpeditionService.ensureSchema(conn);
    requireActiveNonNoviceMember(conn, actorCharacterId, guildId, minGuildLevel);
    String scopedId = "SIEGE:" + settlementId.trim();
    if (!tryClaimSettlementId(conn, scopedId, guildId, actorCharacterId, ts)) {
      return new CombatSettlementReceipt(
          true, true, settlementId, "GUILD_SIEGE", guildId, actorCharacterId, 0L, "DUPLICATE");
    }
    long nowSec = ts / 1000L;
    occupySiegeZoneAtomic(conn, guildId, zoneId, isAttackWin, nowSec);
    long recorded = recordAttendeesAtomic(
        conn, guildId, zoneId, attendees, memberWarPointDelta, minGuildLevel, nowSec, ts);
    if (treasuryDiaReward > 0L) {
      depositGuildTreasuryDiaAtomic(conn, guildId, treasuryDiaReward, ts);
    }
    return new CombatSettlementReceipt(
        true, false, settlementId, "GUILD_SIEGE", guildId, actorCharacterId, recorded, "OCCUPIED");
  }

  private static long recordAttendeesAtomic(
      Connection conn, int guildId, int zoneId, List<Integer> attendees,
      long memberWarPointDelta, int minGuildLevel, long nowSec, long ts) throws SQLException {
    String weekKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(ts));
    long recorded = 0L;
    for (Integer charId : attendees) {
      if (charId == null || charId <= 0) {
        continue;
      }
      requireActiveNonNoviceMember(conn, charId, guildId, minGuildLevel);
      recordSiegeAttendanceAtomic(conn, guildId, charId, zoneId, nowSec);
      if (memberWarPointDelta > 0L) {
        GuildRankStore.addMemberWeeklyWarPointAtomic(
            conn, weekKey, guildId, charId, memberWarPointDelta, ts);
      }
      recorded++;
    }
    return recorded;
  }

  private static void enforceGuildRow(int guildId, int level, boolean novice, int minLevel) {
    if (novice) {
      throw new BusinessRejectionException(ERR_NOVICE_GUILD + ": " + guildId);
    }
    if (minLevel > 0 && level < minLevel) {
      throw new BusinessRejectionException(
          ERR_GUILD_LEVEL_LOW + ": level=" + level + " required=" + minLevel);
    }
  }

  private static EligibilitySnapshot evaluateMemberRow(ResultSet rs, int minLevel)
      throws SQLException {
    long guildId = rs.getLong(1);
    String guildName = rs.getString(2) == null ? "" : rs.getString(2);
    int level = rs.getInt(3);
    boolean novice = rs.getInt(4) != 0;
    String grade = rs.getString(5) == null ? "" : rs.getString(5);
    if (novice) {
      return new EligibilitySnapshot(
          false, GuildExpeditionService.RESULT_NOVICE_GUILD_FORBIDDEN, guildId, guildName, level, true, grade);
    }
    if (minLevel > 0 && level < minLevel) {
      return new EligibilitySnapshot(
          false, GuildExpeditionService.RESULT_GUILD_LEVEL_TOO_LOW, guildId, guildName, level, false, grade);
    }
    return new EligibilitySnapshot(
        true, GuildExpeditionService.RESULT_OK, guildId, guildName, level, false, grade);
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

  private static long insertExpeditionRun(
      Connection conn, int guildId, String guildName, int stageHash,
      String weekKey, long bossMaxHp, long nowMs) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(SQL_INSERT_EXPEDITION_RUN, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, guildId);
      ps.setString(2, guildName);
      ps.setInt(3, stageHash);
      ps.setString(4, weekKey);
      ps.setLong(5, bossMaxHp);
      ps.setLong(6, bossMaxHp);
      ps.setLong(7, nowMs);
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

  private static boolean tryClaimSettlementId(
      Connection conn, String scopedId, int guildId, int actorCharacterId, long nowMs)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_CLAIM_SETTLEMENT)) {
      ps.setString(1, scopedId);
      ps.setString(2, "GUILD_SIEGE");
      ps.setInt(3, guildId);
      ps.setInt(4, actorCharacterId);
      ps.setString(5, "OK");
      ps.setLong(6, nowMs);
      return ps.executeUpdate() == 1;
    }
  }

  private static void occupySiegeZoneAtomic(
      Connection conn, int guildId, int zoneId, boolean isAttackWin, long nowSec)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_OCCUPY_SIEGE_ZONE)) {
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

  private static void recordSiegeAttendanceAtomic(
      Connection conn, int guildId, int characterId, int zoneId, long nowSec) throws SQLException {
    String existing = loadAttendedZones(conn, guildId, characterId);
    String merged = mergeAttendedZone(existing, zoneId, nowSec);
    String sql = "INSERT INTO guild_siege_member_progress(guild_id,character_id,attended_zones) "
        + "VALUES(?,?,?) ON CONFLICT(guild_id,character_id) "
        + "DO UPDATE SET attended_zones=excluded.attended_zones";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      ps.setString(3, merged);
      ps.executeUpdate();
    }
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
    Map<Integer, Long> zones = new LinkedHashMap<>();
    if (existing != null && !existing.isBlank()) {
      parseAttendedTokens(existing, nowSec, zones);
    }
    zones.put(zoneId, nowSec);
    StringBuilder sb = new StringBuilder();
    for (Map.Entry<Integer, Long> entry : zones.entrySet()) {
      if (sb.length() > 0) {
        sb.append(',');
      }
      sb.append(entry.getKey()).append(':').append(entry.getValue());
    }
    return sb.toString();
  }

  private static void parseAttendedTokens(String existing, long nowSec, Map<Integer, Long> out) {
    for (String token : existing.split(",")) {
      String trimmed = token.trim();
      if (!trimmed.isEmpty()) {
        parseSingleAttendedToken(trimmed, nowSec, out);
      }
    }
  }

  private static void parseSingleAttendedToken(String token, long nowSec, Map<Integer, Long> out) {
    String[] parts = token.split(":", 2);
    try {
      int z = Integer.parseInt(parts[0].trim());
      long ts = parts.length > 1 ? Long.parseLong(parts[1].trim()) : nowSec;
      if (z > 0) {
        out.put(z, ts);
      }
    } catch (NumberFormatException ignored) {
      // 忽略历史脏格式 token，避免破坏当前合法出战记录。
    }
  }

  private static void depositGuildTreasuryDiaAtomic(
      Connection conn, int guildId, long amount, long nowMs) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_DEPOSIT_TREASURY)) {
      ps.setInt(1, guildId);
      ps.setLong(2, amount);
      ps.setLong(3, nowMs);
      ps.executeUpdate();
    }
  }

  private static boolean isActiveStageUniqueViolation(SQLException failure) {
    String msg = failure.getMessage();
    if (msg == null) {
      return false;
    }
    boolean uniqueMsg = msg.contains("ux_guild_expedition_active_stage")
        || msg.contains("UNIQUE constraint failed: guild_expedition_run");
    return failure.getErrorCode() == SQLITE_CONSTRAINT || uniqueMsg;
  }

  private static boolean hasGuildEligibilitySchema(Connection conn) throws SQLException {
    return PvpMatchService.hasTable(conn, "game_guild")
        && hasColumn(conn, "game_guild", "level")
        && hasColumn(conn, "game_guild", "novice");
  }

  private static boolean hasMemberAndGuildTables(Connection conn) throws SQLException {
    return PvpMatchService.hasTable(conn, "guild_member") && hasGuildEligibilitySchema(conn);
  }

  private static boolean hasAliveCharacterGuard(Connection conn) throws SQLException {
    return PvpMatchService.hasTable(conn, "game_character")
        && hasColumn(conn, "game_character", "delete_at");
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

  private static EligibilitySnapshot noGuildSnapshot() {
    return new EligibilitySnapshot(
        false, GuildExpeditionService.RESULT_NO_GUILD, 0L, "", 0, false, "");
  }

  private static CombatSettlementReceipt rejectedSiegeReceipt(
      String settlementId, int guildId, int actorCharacterId, String reason) {
    return new CombatSettlementReceipt(
        false, false, settlementId, "GUILD_SIEGE", guildId, actorCharacterId, 0L, reason);
  }
}
