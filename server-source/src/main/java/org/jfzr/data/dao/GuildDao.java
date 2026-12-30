// 【模块职责】保留角色公会原有入口、记录与即时 SQLite 写事务。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;

public final class GuildDao {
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

  public GuildDao.ExpeditionEligibility expeditionEligibility(long characterId, int minLevel) {
    GuildDao.Guild guild = current(characterId);
    if (guild == null) {
      return new GuildDao.ExpeditionEligibility(null, "", false, 1);
    }
    String grade = "";
    try (var connection = db.open();
        var ps = connection.prepareStatement(
            "SELECT grade FROM guild_member WHERE character_id=? AND guild_id=?")) {
      ps.setLong(1, characterId);
      ps.setLong(2, guild.oid());
      try (var rs = ps.executeQuery()) {
        if (rs.next()) {
          grade = rs.getString(1) == null ? "" : rs.getString(1);
        }
      }
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException("Cannot read guild member grade", failure);
    }
    if (guild.novice()) {
      return new GuildDao.ExpeditionEligibility(guild, grade, false, 2);
    }
    if (guild.level() < minLevel) {
      return new GuildDao.ExpeditionEligibility(guild, grade, false, 3);
    }
    return new GuildDao.ExpeditionEligibility(guild, grade, true, 0);
  }

  public static record ExpeditionEligibility(
      GuildDao.Guild guild, String grade, boolean eligible, int resultCode) {}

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
