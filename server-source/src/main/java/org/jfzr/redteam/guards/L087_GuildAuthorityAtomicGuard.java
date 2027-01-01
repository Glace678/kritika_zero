// 【模块职责】提供公会权限矩阵单事务原子对齐防线胶囊，收口远征发钻结算、公会技能洗点与邀请/接受邀请写事务内实时鉴权。
// 【上游入口与下游输出】供 GuildExpeditionService.requireGuildOfficer、GuildInvitations 与 SoloGuildProgress 单行接入；复用调用方写事务 Connection，读 guild_member、game_character 与 guild_management_authority。
// 【线程模型与不变量】无共享可变状态；严格复用既有 AUTH_KEY_* 常量与默认位掩码矩阵，严禁在事务外预检后脱锁写入，软删除角色一律拒绝。
// 【安全修改指南】调整操作权限映射或写事务契约后，运行 python3 server-source/build.py 与 org.jfzr.redteam.race.L087_GuildAuthorityAtomicRaceTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

public final class L087_GuildAuthorityAtomicGuard {
  public static final String GRADE_MASTER = "MASTER";
  public static final int RESULT_OK = 0;
  public static final int RESULT_SKILL_DENIED = 1;
  public static final int RESULT_SKILL_NO_GOLD = 5;
  public static final int RESULT_GUILD_NOT_FOUND = 3;
  public static final int RESULT_NO_AUTHORITY = 5;
  public static final int RESULT_TARGET_NOT_FOUND = 6;
  public static final int RESULT_CAPACITY_FULL = 8;
  public static final int RESULT_TARGET_IN_GUILD = 11;

  private static final String TABLE_MEMBER = "guild_member";
  private static final String TABLE_CHARACTER = "game_character";
  private static final String TABLE_INVITATION = "guild_invitation";

  public enum GuildOperation {
    EXPEDITION_SETTLE(GuildDao.AUTH_KEY_DISTRIBUTE_DIA, false, false),
    RESET_GUILD_SKILLS(null, false, true),
    INVITE_MEMBER(GuildDao.AUTH_KEY_RECRUIT, true, false),
    ACCEPT_INVITE_RECHECK(GuildDao.AUTH_KEY_RECRUIT, true, false);

    private final String authorityKey;
    private final boolean defaultManagerAllowed;
    private final boolean masterOnly;

    GuildOperation(String authorityKey, boolean defaultManagerAllowed, boolean masterOnly) {
      this.authorityKey = authorityKey;
      this.defaultManagerAllowed = defaultManagerAllowed;
      this.masterOnly = masterOnly;
    }

    public String authorityKey() {
      return authorityKey;
    }

    public boolean defaultManagerAllowed() {
      return defaultManagerAllowed;
    }

    public boolean masterOnly() {
      return masterOnly;
    }
  }

  public record AtomicInviteResult(int resultCode, long guildOid, long targetId, boolean changed) {}

  private L087_GuildAuthorityAtomicGuard() {}

  public static boolean isAuthorized(
      Connection conn, long guildId, long characterId, GuildOperation operation)
      throws SQLException {
    if (conn == null || guildId <= 0L || characterId <= 0L || operation == null) {
      return false;
    }
    String grade = loadLiveMemberGrade(conn, guildId, characterId);
    if (isBlank(grade)) {
      return false;
    }
    if (operation.masterOnly()) {
      return GRADE_MASTER.equalsIgnoreCase(grade);
    }
    return GuildDao.hasAuthority(
        conn, guildId, grade, operation.authorityKey(), operation.defaultManagerAllowed());
  }

  public static void requireExpeditionSettleAuthority(
      Connection conn, int guildId, int actorCharacterId) throws SQLException {
    if (conn == null || !hasTable(conn, TABLE_MEMBER) || !hasColumn(conn, TABLE_MEMBER, "grade")) {
      throw new BusinessRejectionException("Guild officer authority metadata unavailable");
    }
    if (!isAuthorized(conn, guildId, actorCharacterId, GuildOperation.EXPEDITION_SETTLE)) {
      throw new BusinessRejectionException(
          "Character " + actorCharacterId
              + " lacks DISTRIBUTE_DIA authority for guild " + guildId);
    }
  }

  public static boolean canInviteInTx(
      Connection conn, long guildId, long inviterCharacterId) throws SQLException {
    return isAuthorized(conn, guildId, inviterCharacterId, GuildOperation.INVITE_MEMBER);
  }

  public static boolean verifyInviterOrPurgeInTx(
      Connection conn, long guildId, long inviterCharacterId, long inviteeCharacterId)
      throws SQLException {
    if (isAuthorized(conn, guildId, inviterCharacterId, GuildOperation.ACCEPT_INVITE_RECHECK)) {
      return true;
    }
    if (conn != null && guildId > 0L && inviteeCharacterId > 0L && hasTable(conn, TABLE_INVITATION)) {
      deleteInvitationRow(conn, guildId, inviteeCharacterId);
    }
    return false;
  }

  public static GuildDao.ActorGuild loadMasterGuildForSkillReset(
      Connection conn, long characterId, String requestedGuildId) throws SQLException {
    if (conn == null || characterId <= 0L) {
      return null;
    }
    GuildDao.ActorGuild actor = GuildDao.loadActorGuild(conn, characterId);
    if (actor == null || actor.novice()) {
      return null;
    }
    if (!isBlank(requestedGuildId) && !Objects.equals(actor.id(), requestedGuildId)) {
      return null;
    }
    if (!isAuthorized(conn, actor.oid(), characterId, GuildOperation.RESET_GUILD_SKILLS)) {
      return null;
    }
    return actor;
  }

  public static AtomicInviteResult inviteInSingleTx(
      Connection conn, long inviterId, long guildOid, String targetName) throws SQLException {
    if (conn == null || inviterId <= 0L || guildOid <= 0L || isBlank(targetName)) {
      return new AtomicInviteResult(RESULT_GUILD_NOT_FOUND, guildOid, 0L, false);
    }
    int capacity = loadGuildCapacityIfActive(conn, guildOid);
    if (capacity <= 0) {
      return new AtomicInviteResult(RESULT_GUILD_NOT_FOUND, guildOid, 0L, false);
    }
    if (!canInviteInTx(conn, guildOid, inviterId)) {
      return new AtomicInviteResult(RESULT_NO_AUTHORITY, guildOid, 0L, false);
    }
    long targetId = findAliveCharacterIdByName(conn, targetName);
    if (targetId <= 0L) {
      return new AtomicInviteResult(RESULT_TARGET_NOT_FOUND, guildOid, 0L, false);
    }
    if (hasAnyGuildMembership(conn, targetId)) {
      return new AtomicInviteResult(RESULT_TARGET_IN_GUILD, guildOid, targetId, false);
    }
    if (countGuildMembers(conn, guildOid) >= capacity) {
      return new AtomicInviteResult(RESULT_CAPACITY_FULL, guildOid, targetId, false);
    }
    upsertInvitationRow(conn, guildOid, targetId, inviterId);
    return new AtomicInviteResult(RESULT_OK, guildOid, targetId, true);
  }

  public static AtomicInviteResult acceptInviteInSingleTx(
      Connection conn, long inviteeId, long guildOid, boolean accept) throws SQLException {
    if (conn == null || inviteeId <= 0L || guildOid <= 0L) {
      return new AtomicInviteResult(1, guildOid, inviteeId, false);
    }
    int capacity = loadGuildCapacityIfActive(conn, guildOid);
    if (capacity <= 0) {
      return new AtomicInviteResult(1, guildOid, inviteeId, false);
    }
    long inviterId = loadInvitationInviterId(conn, guildOid, inviteeId);
    if (inviterId <= 0L) {
      return new AtomicInviteResult(RESULT_NO_AUTHORITY, guildOid, inviteeId, false);
    }
    if (!verifyInviterOrPurgeInTx(conn, guildOid, inviterId, inviteeId)) {
      return new AtomicInviteResult(RESULT_NO_AUTHORITY, guildOid, inviteeId, false);
    }
    return finalizeInviteAcceptance(conn, guildOid, inviteeId, inviterId, capacity, accept);
  }

  public static GuildDao.SkillLifecycleResult resetGuildSkillsInSingleTx(
      Connection conn, long characterId, String requestedGuildId, long nowMs) throws SQLException {
    GuildDao.ActorGuild actor = loadMasterGuildForSkillReset(conn, characterId, requestedGuildId);
    if (actor == null) {
      return new GuildDao.SkillLifecycleResult(RESULT_SKILL_DENIED, "", "", 0L);
    }
    long resetCost = GuildDao.skillResetGoldCost(conn);
    if (resetCost > 0L && !GuildDao.debitCharacterGold(conn, characterId, resetCost)) {
      return new GuildDao.SkillLifecycleResult(
          RESULT_SKILL_NO_GOLD, actor.id(), actor.playerName(), 0L);
    }
    String sql = "UPDATE guild_skill_state SET level=0, sp_cost=0, expiration_time_ms=0, "
        + "buff_active=0, updated_at=? WHERE guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setLong(2, actor.oid());
      ps.executeUpdate();
    }
    return new GuildDao.SkillLifecycleResult(RESULT_OK, actor.id(), actor.playerName(), 0L);
  }

  private static AtomicInviteResult finalizeInviteAcceptance(
      Connection conn, long guildOid, long inviteeId, long inviterId, int capacity, boolean accept)
      throws SQLException {
    if (!accept) {
      deleteInvitationRow(conn, guildOid, inviteeId);
      return new AtomicInviteResult(RESULT_CAPACITY_FULL, guildOid, inviterId, true);
    }
    if (hasAnyGuildMembership(conn, inviteeId)) {
      return new AtomicInviteResult(RESULT_GUILD_NOT_FOUND, guildOid, inviteeId, false);
    }
    if (countGuildMembers(conn, guildOid) >= capacity) {
      return new AtomicInviteResult(RESULT_TARGET_NOT_FOUND, guildOid, inviteeId, false);
    }
    insertNormalMember(conn, inviteeId, guildOid);
    deleteInvitationRow(conn, guildOid, inviteeId);
    return new AtomicInviteResult(RESULT_OK, guildOid, inviterId, true);
  }

  private static String loadLiveMemberGrade(Connection conn, long guildId, long characterId)
      throws SQLException {
    if (!hasTable(conn, TABLE_MEMBER) || !hasColumn(conn, TABLE_MEMBER, "grade")) {
      return "";
    }
    String sql = buildMemberGradeSql(conn);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Objects.toString(rs.getString(1), "") : "";
      }
    }
  }

  private static String buildMemberGradeSql(Connection conn) throws SQLException {
    if (!hasTable(conn, TABLE_CHARACTER)) {
      return "SELECT m.grade FROM guild_member m WHERE m.guild_id=? AND m.character_id=? LIMIT 1";
    }
    String aliveFilter = hasColumn(conn, TABLE_CHARACTER, "delete_at")
        ? " AND (ch.delete_at IS NULL OR trim(ch.delete_at) = '')"
        : "";
    return "SELECT m.grade FROM guild_member m "
        + "JOIN game_character ch ON ch.id=m.character_id "
        + "WHERE m.guild_id=? AND m.character_id=?" + aliveFilter + " LIMIT 1";
  }

  private static int loadGuildCapacityIfActive(Connection conn, long guildOid) throws SQLException {
    String sql = "SELECT capacity, novice FROM game_guild WHERE id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildOid);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || rs.getInt(2) != 0) {
          return 0;
        }
        return rs.getInt(1);
      }
    }
  }

  private static long findAliveCharacterIdByName(Connection conn, String name) throws SQLException {
    String alive = hasColumn(conn, TABLE_CHARACTER, "delete_at")
        ? " AND (delete_at IS NULL OR trim(delete_at) = '')"
        : "";
    String sql = "SELECT id FROM game_character WHERE name=?" + alive + " ORDER BY id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, name);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static boolean hasAnyGuildMembership(Connection conn, long characterId)
      throws SQLException {
    String sql = "SELECT 1 FROM guild_member WHERE character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int countGuildMembers(Connection conn, long guildOid) throws SQLException {
    String sql = "SELECT count(*) FROM guild_member WHERE guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildOid);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long loadInvitationInviterId(Connection conn, long guildOid, long inviteeId)
      throws SQLException {
    String sql = "SELECT inviter_id FROM guild_invitation WHERE guild_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildOid);
      ps.setLong(2, inviteeId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void upsertInvitationRow(
      Connection conn, long guildOid, long targetId, long inviterId) throws SQLException {
    String sql = "INSERT INTO guild_invitation(guild_id, character_id, inviter_id, created_at) "
        + "VALUES(?,?,?,?) ON CONFLICT(guild_id, character_id) "
        + "DO UPDATE SET inviter_id=excluded.inviter_id, created_at=excluded.created_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildOid);
      ps.setLong(2, targetId);
      ps.setLong(3, inviterId);
      ps.setLong(4, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  private static void insertNormalMember(Connection conn, long characterId, long guildOid)
      throws SQLException {
    String sql = "INSERT INTO guild_member(character_id, guild_id, grade, joined_at) "
        + "VALUES(?, ?, 'NORMAL', ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, guildOid);
      ps.setLong(3, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  private static void deleteInvitationRow(Connection conn, long guildOid, long inviteeId)
      throws SQLException {
    String sql = "DELETE FROM guild_invitation WHERE guild_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildOid);
      ps.setLong(2, inviteeId);
      ps.executeUpdate();
    }
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    String sql = "PRAGMA table_info(" + tableName + ")";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
