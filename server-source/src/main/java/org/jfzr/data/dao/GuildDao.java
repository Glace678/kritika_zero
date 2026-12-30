// 【模块职责】保留角色公会原有入口、记录与即时 SQLite 写事务。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;

public final class GuildDao {
  static final String ALIVE_CHARACTER_PREDICATE =
      "(delete_at IS NULL OR trim(delete_at) = '')";

  final Database db;

  public GuildDao(Database inputDb) {
    this.db = inputDb;
  }

  static String alivePredicate(Connection connection, String alias) throws SQLException {
    if (!hasDeleteAtColumn(connection)) {
      return "1=1";
    }
    if (alias == null || alias.isEmpty()) {
      return ALIVE_CHARACTER_PREDICATE;
    }
    return "(" + alias + ".delete_at IS NULL OR trim(" + alias + ".delete_at) = '')";
  }

  private static boolean hasDeleteAtColumn(Connection connection) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement("PRAGMA table_info(game_character)");
        ResultSet rows = query.executeQuery()) {
      while (rows.next()) {
        if ("delete_at".equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  static boolean hasValidMaster(Connection connection, long guildId, long masterId)
      throws SQLException {
    if (masterId <= 0L) {
      return false;
    }
    String sql = "SELECT 1 FROM guild_member m JOIN game_character ch ON ch.id=m.character_id"
        + " WHERE m.guild_id=? AND m.character_id=?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, guildId);
      query.setLong(2, masterId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  static long findSuccessor(Connection connection, long guildId) throws SQLException {
    String sql = "SELECT m.character_id FROM guild_member m JOIN game_character ch ON ch.id=m.character_id"
        + " WHERE m.guild_id=? AND " + alivePredicate(connection, "ch")
        + " ORDER BY CASE m.grade WHEN 'MANAGER' THEN 0 ELSE 1 END, m.joined_at ASC, m.character_id ASC LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, guildId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  static void promoteSuccessor(
      Connection connection, long guildId, long successorId, long oldMasterId) throws SQLException {
    try (PreparedStatement memberUpdate = connection.prepareStatement(
        "UPDATE guild_member SET grade='MASTER' WHERE guild_id=? AND character_id=?")) {
      memberUpdate.setLong(1, guildId);
      memberUpdate.setLong(2, successorId);
      if (memberUpdate.executeUpdate() != 1) {
        throw new SQLException("Failed to promote guild master successor");
      }
    }
    try (PreparedStatement guildUpdate = connection.prepareStatement(
        "UPDATE game_guild SET master_character_id=? WHERE id=?")) {
      guildUpdate.setLong(1, successorId);
      guildUpdate.setLong(2, guildId);
      if (guildUpdate.executeUpdate() != 1) {
        throw new SQLException("Failed to update guild master");
      }
    }
    if (oldMasterId > 0L) {
      GuildInvitations.revokeByInviter(connection, guildId, oldMasterId);
    }
  }

  static boolean hasAnyMember(Connection connection, long guildId) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(
        "SELECT 1 FROM guild_member WHERE guild_id=? LIMIT 1")) {
      query.setLong(1, guildId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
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
    String searchColumn = switch (searchIndex) {
      case 1 -> "g.promotion";
      case 2 -> "COALESCE(ch.name,'')";
      default -> "g.guild_id";
    };
    try (Connection connection = db.open()) {
      String aliveCh = alivePredicate(connection, "ch");
      String aliveMember = alivePredicate(connection, "gc");
      String countSubquery =
          "(SELECT count(*) FROM guild_member gm JOIN game_character gc ON gc.id=gm.character_id"
              + " WHERE gm.guild_id=g.id AND " + aliveMember + ")";
      String orderBy = switch (searchIndex2) {
        case 1 -> "g.guild_id DESC";
        case 2 -> "COALESCE(ch.name,'') ASC";
        case 3 -> "COALESCE(ch.name,'') DESC";
        case 4 -> "g.level ASC";
        case 5 -> "g.level DESC";
        case 6 -> countSubquery + " ASC";
        case 7 -> countSubquery + " DESC";
        default -> "g.guild_id ASC";
      };
      String sql =
          "SELECT g.* FROM game_guild g LEFT JOIN game_character ch"
              + " ON ch.id=g.master_character_id AND " + aliveCh
              + " WHERE g.hidden=0 AND g.novice=0 AND g.level>=? AND (?<=0 OR g.level<=?) AND "
              + searchColumn + " LIKE ? ORDER BY " + orderBy;
      try (PreparedStatement findGameGuild = connection.prepareStatement(sql)) {
        findGameGuild.setInt(1, Math.max(0, inputSearchIndex));
        findGameGuild.setInt(2, localSearchIndex);
        findGameGuild.setInt(3, localSearchIndex);
        findGameGuild.setString(4, "%" + Objects.toString(searchKey, "") + "%");
        var matches = new ArrayList<GuildDao.Guild>();
        try (ResultSet rows = findGameGuild.executeQuery()) {
          while (rows.next()) {
            matches.add(GuildDirectory.read(rows));
          }
        }
        return matches;
      }
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  public record FloatingLabel(String player, String guild, String nickname) {}

  public List<FloatingLabel> floatingLabels(List<String> names) {
    if (names.isEmpty()) {
      return List.of();
    }
    try (var connection = db.open()) {
      connection.setAutoCommit(false);
      var labels = new ArrayList<FloatingLabel>();
      for (int start = 0; start < names.size(); start += 200) {
        int end = Math.min(names.size(), start + 200);
        appendLabels(connection, names.subList(start, end), labels);
      }
      connection.commit();
      return List.copyOf(labels);
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot read guild labels", failure);
    }
  }

  private static void appendLabels(
      Connection connection, List<String> names, List<FloatingLabel> labels) throws Exception {
    var values = new java.util.StringJoiner(",");
    for (int index = 0; index < names.size(); index++) {
      values.add("(" + index + ",?)");
    }
    String alive = alivePredicate(connection, "");
    String sql = "WITH requested(seq,name) AS (VALUES " + values + ") "
        + "SELECT r.name, g.id, g.guild_id, g.novice, m.title "
        + "FROM requested r JOIN game_character c ON c.id=("
        + "SELECT id FROM game_character WHERE name=r.name AND " + alive + " ORDER BY id ASC LIMIT 1) "
        + "LEFT JOIN guild_member m ON m.character_id=c.id "
        + "LEFT JOIN game_guild g ON g.id=m.guild_id "
        + "WHERE c.id>0 ORDER BY r.seq";
    try (var query = connection.prepareStatement(sql)) {
      for (int index = 0; index < names.size(); index++) {
        query.setString(index + 1, names.get(index));
      }
      readLabels(connection, query, labels);
    }
  }

  private static void readLabels(
      Connection connection, PreparedStatement query, List<FloatingLabel> labels) throws Exception {
    String noviceName = null;
    try (var rows = query.executeQuery()) {
      while (rows.next()) {
        String player = rows.getString(1);
        if (rows.getObject(2) == null) {
          labels.add(new FloatingLabel(player, "", ""));
          continue;
        }
        String guild = rows.getString(3);
        if (rows.getInt(4) != 0) {
          if (noviceName == null) {
            noviceName = GuildDirectory.rule(connection, "novice_name");
          }
          guild = noviceName;
        }
        labels.add(new FloatingLabel(player, guild, rows.getString(5)));
      }
    }
  }

  public int memberCount(long guildId) {
    try (var connection = db.open()) {
      String sql = "SELECT count(*) FROM guild_member m JOIN game_character c ON c.id=m.character_id"
          + " WHERE m.guild_id=? AND " + alivePredicate(connection, "c");
      try (var query = connection.prepareStatement(sql)) {
        query.setLong(1, guildId);
        try (var rows = query.executeQuery()) {
          rows.next();
          return rows.getInt(1);
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot count guild members", failure);
    }
  }

  public List<GuildDao.Member> members(long membersId) {
    try (Connection connection = db.open()) {
      String sql =
          "SELECT m.*,ch.name,ch.level,ci.Id AS class_code,COALESCE(ri.player_serial,ch.id) AS oid_player"
              + " FROM guild_member m JOIN game_character ch ON ch.id=m.character_id"
              + " LEFT JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id"
              + " LEFT JOIN character_protocol_identity ri ON ri.character_id=ch.id"
              + " WHERE m.guild_id=? AND " + alivePredicate(connection, "ch")
              + " GROUP BY ch.id ORDER BY CASE m.grade WHEN 'MASTER' THEN 0 WHEN 'MANAGER' THEN 1 ELSE 2 END,ch.id";
      try (PreparedStatement findGuildMember = connection.prepareStatement(sql)) {
        findGuildMember.setLong(1, membersId);
        var matches = new ArrayList<GuildDao.Member>();
        try (ResultSet rows = findGuildMember.executeQuery()) {
          while (rows.next()) {
            matches.add(new GuildDao.Member(
                rows.getLong("character_id"), rows.getLong("guild_id"),
                rows.getString("name"), rows.getInt("level"), rows.getString("class_code"),
                rows.getString("grade"), rows.getString("title"), rows.getString("memo"),
                rows.getLong("joined_at"), rows.getLong("contribution"),
                rows.getLong("coin"), rows.getLong("oid_player")));
          }
        }
        return matches;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Guild members read failed", failure);
    }
  }

  public List<GuildDao.Applicant> applicants(long applicantsId) {
    try (Connection connection = db.open()) {
      String sql =
          "SELECT a.character_id,ch.name,ch.level,ci.Id AS class_code,a.memo,COALESCE(ri.player_serial,ch.id) AS oid_player"
              + " FROM guild_application a JOIN game_character ch ON ch.id=a.character_id"
              + " LEFT JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id"
              + " LEFT JOIN character_protocol_identity ri ON ri.character_id=ch.id"
              + " WHERE a.guild_id=? AND " + alivePredicate(connection, "ch")
              + " GROUP BY ch.id ORDER BY a.created_at,ch.id";
      try (PreparedStatement findGuildApplication = connection.prepareStatement(sql)) {
        findGuildApplication.setLong(1, applicantsId);
        var matches = new ArrayList<GuildDao.Applicant>();
        try (ResultSet rows = findGuildApplication.executeQuery()) {
          while (rows.next()) {
            matches.add(new GuildDao.Applicant(
                rows.getLong(1), rows.getString(2), rows.getString(4),
                rows.getInt(3), rows.getString(5), rows.getLong(6)));
          }
        }
        return matches;
      }
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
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
    try (Connection connection = db.open()) {
      String sql = "SELECT id FROM game_character WHERE name=? AND "
          + alivePredicate(connection, "") + " ORDER BY id ASC LIMIT 1";
      try (PreparedStatement findGameCharacter = connection.prepareStatement(sql)) {
        findGameCharacter.setString(1, characterKey);
        try (ResultSet rows = findGameCharacter.executeQuery()) {
          return rows.next() ? rows.getLong(1) : 0L;
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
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
