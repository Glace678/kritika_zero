// 【模块职责】保留角色公会原有入口、记录与即时 SQLite 写事务。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;

public final class GuildDao {
  public static final long DEFAULT_SKILL_DURATION_MS = 30L * 24L * 60L * 60L * 1000L;
  public static final long DEFAULT_RENAME_COOLDOWN_MS = 7L * 24L * 60L * 60L * 1000L;
  private static final int DEFAULT_MAX_GUILD_ID_LENGTH = 12;
  private static final String DDL_SKILL_STATE =
      "CREATE TABLE IF NOT EXISTS guild_skill_state("
          + "guild_id INTEGER NOT NULL, skill_id TEXT NOT NULL, "
          + "level INTEGER NOT NULL CHECK(level >= 0), sp_cost INTEGER NOT NULL DEFAULT 0, "
          + "expiration_time_ms INTEGER NOT NULL DEFAULT 0, buff_active INTEGER NOT NULL DEFAULT 1, "
          + "updated_at INTEGER NOT NULL, PRIMARY KEY(guild_id, skill_id))";
  private static final String DDL_RENAME_COOLDOWN =
      "CREATE TABLE IF NOT EXISTS guild_rename_cooldown("
          + "guild_id INTEGER PRIMARY KEY, last_renamed_at INTEGER NOT NULL, "
          + "block_expiration_ms INTEGER NOT NULL)";

  final Database db;

  public GuildDao(Database inputDb) {
    this.db = inputDb;
  }

  <T> T transaction(GuildDao.Work<T> work) {
    try (Connection connection = db.open(); var tx = new org.jfzr.feature.WriteTxn(connection)) {
      T value = work.run(connection);
      tx.commit();
      return value;
    } catch (Exception failure) {
      throw new IllegalStateException("Guild transaction failed", failure);
    }
  }

  public String rule(String ruleKey) {
    return GuildDirectory.rule(this, ruleKey);
  }

  public GuildDao.Guild current(long currentId) {
    return GuildDirectory.current(this, currentId);
  }

  public GuildDao.Guild find(long findId, String findKey) {
    return GuildDirectory.find(this, findId, findKey);
  }

  public GuildDao.Transition reconcile(long reconcileId) {
    return GuildMembership.reconcile(this, reconcileId);
  }

  public List<GuildDao.Guild> search(String searchKey, int searchIndex, int inputSearchIndex,
      int localSearchIndex, int searchIndex2) {
    return GuildDirectory.search(
        this, searchKey, searchIndex, inputSearchIndex, localSearchIndex, searchIndex2);
  }

  public record FloatingLabel(String player, String guild, String nickname) {}

  public List<FloatingLabel> floatingLabels(List<String> names) {
    return GuildDirectory.floatingLabels(this, names);
  }

  public int memberCount(long guildId) {
    String sql = "SELECT count(*) FROM guild_member m JOIN game_character c ON c.id=m.character_id WHERE m.guild_id=?";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setLong(1, guildId);
      try (var rows = query.executeQuery()) {
        rows.next();
        return rows.getInt(1);
      }
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException("Cannot count guild members", failure);
    }
  }

  public List<GuildDao.Member> members(long membersId) {
    return GuildDirectory.members(this, membersId);
  }

  public List<GuildDao.Applicant> applicants(long applicantsId) {
    return GuildDirectory.applicants(this, applicantsId);
  }

  public GuildDao.Change create(long createId, String createKey, String inputCreateKey) {
    return GuildMembership.create(this, createId, createKey, inputCreateKey);
  }

  public int available(long availableId, String availableKey) {
    return GuildDirectory.available(this, availableId, availableKey);
  }

  public GuildDao.Change apply(
      long applyId, long inputApplyId, String applyKey, String inputApplyKey) {
    return GuildMembership.apply(this, applyId, inputApplyId, applyKey, inputApplyKey);
  }

  public GuildDao.Change approve(
      long approveId, String approveKey, long inputApproveId, boolean enabled) {
    return GuildMembership.approve(this, approveId, approveKey, inputApproveId, enabled);
  }

  public GuildDao.Change leave(long leaveId, String leaveKey) {
    return GuildGovernance.leave(this, leaveId, leaveKey);
  }

  public GuildDao.Change breakup(long breakupId, String breakupKey) {
    return GuildGovernance.breakup(this, breakupId, breakupKey);
  }

  public GuildDao.Change kick(long kickId, String kickKey, String inputKickKey) {
    return GuildGovernance.kick(this, kickId, kickKey, inputKickKey);
  }

  public GuildDao.Change cancel(long cancelId, long inputCancelId, String cancelKey) {
    return GuildGovernance.cancel(this, cancelId, inputCancelId, cancelKey);
  }

  public Map<String, Object> dynamic(long dynamicId) {
    return GuildGovernance.dynamic(this, dynamicId);
  }

  public GuildDao.Change edit(long editId, String editKey, String inputEditKey, String inputKey,
      String localEditKey, String editKey2) {
    return GuildGovernance.edit(
        this, editId, editKey, inputEditKey, inputKey, localEditKey, editKey2);
  }

  public long character(String characterKey) {
    return GuildDirectory.character(this, characterKey);
  }

  public GuildDao.Change invite(
      long inviteId, String inviteKey, String inputInviteKey, String localInviteKey) {
    return GuildInvitations.invite(this, inviteId, inviteKey, inputInviteKey, localInviteKey);
  }

  public GuildDao.Change acceptInvite(long acceptInviteId, String acceptInviteKey,
      long inputAcceptInviteId, String inputAcceptInviteKey, long localAcceptInviteId,
      String localAcceptInviteKey, boolean enabled) {
    return GuildInvitations.acceptInvite(this, acceptInviteId, acceptInviteKey, inputAcceptInviteId,
        inputAcceptInviteKey, localAcceptInviteId, localAcceptInviteKey, enabled);
  }

  public GuildDao.Change delegate(
      long delegateId, String delegateKey, String inputDelegateKey, String localDelegateKey) {
    return GuildGovernance.delegate(
        this, delegateId, delegateKey, inputDelegateKey, localDelegateKey);
  }

  public static boolean hasTable(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  public static void ensureLifecycleSchema(Connection connection) throws SQLException {
    try (Statement stmt = connection.createStatement()) {
      stmt.execute(DDL_SKILL_STATE);
      stmt.execute(DDL_RENAME_COOLDOWN);
    }
  }

  public static List<SkillStateRow> readSkillStates(Connection connection, long guildId)
      throws SQLException {
    if (guildId <= 0L || !hasTable(connection, "guild_skill_state")) {
      return null;
    }
    String sql = "SELECT skill_id, level, sp_cost, expiration_time_ms, buff_active "
        + "FROM guild_skill_state WHERE guild_id=? ORDER BY skill_id ASC";
    List<SkillStateRow> list = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          list.add(new SkillStateRow(
              rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getLong(4), rs.getInt(5) != 0));
        }
      }
    }
    return list.isEmpty() ? null : List.copyOf(list);
  }

  public static RenameResult renameGuild(
      Connection conn, long characterId, String requestedGuildId, String newGuildId, long nowMs)
      throws SQLException {
    ActorGuild actor = loadActorGuild(conn, characterId);
    if (actor == null) {
      return new RenameResult(1, "", 0L);
    }
    long existingBlock = loadRenameBlockExpiration(conn, actor.oid());
    if (actor.novice() || actor.master() != characterId || !"MASTER".equals(actor.grade())) {
      return new RenameResult(2, actor.id(), existingBlock);
    }
    if (requestedGuildId != null && !requestedGuildId.isBlank() && !actor.id().equals(requestedGuildId)) {
      return new RenameResult(1, actor.id(), existingBlock);
    }
    if (!isValidGuildName(conn, newGuildId)) {
      return new RenameResult(3, actor.id(), existingBlock);
    }
    if (existingBlock > nowMs) {
      return new RenameResult(5, actor.id(), existingBlock);
    }
    if (guildNameExists(conn, newGuildId)) {
      return new RenameResult(4, actor.id(), existingBlock);
    }
    try (PreparedStatement up = conn.prepareStatement("UPDATE game_guild SET guild_id=? WHERE id=?")) {
      up.setString(1, newGuildId);
      up.setLong(2, actor.oid());
      up.executeUpdate();
    }
    long nextBlock = nowMs + renameCooldownMs(conn);
    String cdSql = "INSERT INTO guild_rename_cooldown(guild_id,last_renamed_at,block_expiration_ms) "
        + "VALUES(?,?,?) ON CONFLICT(guild_id) DO UPDATE SET "
        + "last_renamed_at=excluded.last_renamed_at, block_expiration_ms=excluded.block_expiration_ms";
    try (PreparedStatement cd = conn.prepareStatement(cdSql)) {
      cd.setLong(1, actor.oid());
      cd.setLong(2, nowMs);
      cd.setLong(3, nextBlock);
      cd.executeUpdate();
    }
    return new RenameResult(0, newGuildId, nextBlock);
  }

  public static ActorGuild loadOfficerGuild(
      Connection conn, long characterId, String requestedGuildId) throws SQLException {
    ActorGuild actor = loadActorGuild(conn, characterId);
    if (actor == null || actor.novice()) {
      return null;
    }
    if (!"MASTER".equals(actor.grade()) && !"MANAGER".equals(actor.grade())) {
      return null;
    }
    if (requestedGuildId != null && !requestedGuildId.isBlank() && !actor.id().equals(requestedGuildId)) {
      return null;
    }
    return actor;
  }

  public static ActorGuild loadActorGuild(Connection conn, long characterId) throws SQLException {
    if (characterId <= 0L || !hasTable(conn, "game_guild") || !hasTable(conn, "guild_member")) {
      return null;
    }
    boolean hasChar = hasTable(conn, "game_character");
    String charJoin = hasChar ? "LEFT JOIN game_character ch ON ch.id=m.character_id" : "";
    String nameExpr = hasChar ? "COALESCE(ch.name,'')" : "''";
    String sql = "SELECT g.id, g.guild_id, COALESCE(g.master_character_id,0), g.level, g.novice, "
        + "m.grade, " + nameExpr + " FROM guild_member m JOIN game_guild g ON g.id=m.guild_id "
        + charJoin + " WHERE m.character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new ActorGuild(
            rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4),
            rs.getInt(5) != 0, rs.getString(6), rs.getString(7));
      }
    }
  }

  public static long skillDurationMs(Connection conn) throws SQLException {
    int days = readRuleInt(conn, "GuildSkillExpirationDays", 0);
    return days > 0 ? days * 86_400_000L : DEFAULT_SKILL_DURATION_MS;
  }

  private static long loadRenameBlockExpiration(Connection conn, long guildId) throws SQLException {
    if (!hasTable(conn, "guild_rename_cooldown")) {
      return 0L;
    }
    String sql = "SELECT block_expiration_ms FROM guild_rename_cooldown WHERE guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static boolean isValidGuildName(Connection conn, String name) throws SQLException {
    if (name == null || name.isBlank() || !name.equals(name.strip())) {
      return false;
    }
    if (name.codePoints().anyMatch(cp -> !Character.isLetterOrDigit(cp))) {
      return false;
    }
    int maxLen = readRuleInt(conn, "MaxGuildIdLength", DEFAULT_MAX_GUILD_ID_LENGTH);
    return name.length() <= maxLen;
  }

  private static boolean guildNameExists(Connection conn, String name) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM game_guild WHERE guild_id=? LIMIT 1")) {
      ps.setString(1, name);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long renameCooldownMs(Connection conn) throws SQLException {
    int days = readRuleInt(conn, "GuildRenameCooldownDays", 0);
    return days > 0 ? days * 86_400_000L : DEFAULT_RENAME_COOLDOWN_MS;
  }

  private static int readRuleInt(Connection conn, String key, int fallback) throws SQLException {
    if (!hasTable(conn, "guild_rule")) {
      return fallback;
    }
    try (PreparedStatement ps = conn.prepareStatement("SELECT value FROM guild_rule WHERE key=?")) {
      ps.setString(1, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Integer.parseInt(rs.getString(1).trim()) : fallback;
      }
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  public record ActorGuild(
      long oid, String id, long master, int level, boolean novice, String grade, String playerName) {}

  public record SkillStateRow(
      String skillId, int level, int spCost, long expirationTimeMs, boolean buffActive) {}

  public record SkillLifecycleResult(
      int result, String guildId, String playerId, long expirationTimeMs) {}

  public record RenameResult(int result, String guildId, long blockExpirationMs) {}

  public static record Applicant(
      long character, String name, String classCode, int level, String memo, long oidPlayer) {}

  public static record Change(int result, GuildDao.Guild guild, long target, boolean changed) {}

  public static record Guild(long oid, String id, String promotion, long master, int level,
      int capacity, boolean novice, boolean hidden, String noticeTitle, String noticeContent,
      String noticeWriter, long noticeTime) {}

  public static record Member(long character, long guild, String name, int level, String classCode,
      String grade, String title, String memo, long joined, long contribution, long coin,
      long oidPlayer) {}

  public static record Transition(GuildDao.Guild before, GuildDao.Guild after, boolean changed) {}

  @FunctionalInterface
  interface Work<T> {
    T run(Connection connection) throws Exception;
  }
}
