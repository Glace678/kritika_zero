// 【模块职责】处理公会邀请、角色标识匹配和本人接受邀请。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

final class GuildInvitations {
  static GuildDao.Change invite(
      GuildDao owner,
      long inviteId,
      String inviteKey,
      String inputInviteKey,
      String localInviteKey) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild = GuildDirectory.current(connection, inviteId);
          if (!(currentGuild != null
              && currentGuild.id().equals(inviteKey)
              && !currentGuild.novice())) {
            return new GuildDao.Change(3, currentGuild, 0L, false);
          }
          GuildMembership.pruneOrphanRows(connection, currentGuild.oid());
          currentGuild = GuildGovernance.healMasterIfMissing(connection, currentGuild);
          if (currentGuild == null) {
            return new GuildDao.Change(3, null, 0L, false);
          }

          if (!List.of("MASTER", "MANAGER")
              .contains(GuildMembership.grade(connection, inviteId, currentGuild.oid()))) {
            return new GuildDao.Change(5, currentGuild, 0L, false);
          }
          long identifier = 0L;

          try (PreparedStatement findGameCharacter =
              connection.prepareStatement(
                  "SELECT id FROM game_character WHERE name=? AND "
                      + GuildDao.alivePredicate(connection, "")
                      + " ORDER BY id DESC LIMIT 1")) {
            findGameCharacter.setString(1, localInviteKey);

            try (ResultSet rows = findGameCharacter.executeQuery()) {
              if (rows.next()) {
                identifier = rows.getLong(1);
              }
            }
          }

          if (identifier == 0L) {
            return new GuildDao.Change(6, currentGuild, 0L, false);
          }
          if (GuildDirectory.current(connection, identifier) != null) {
            return new GuildDao.Change(11, currentGuild, identifier, false);
          }
          if (!matchesInviterName(connection, inviteId, inputInviteKey)) {
            return new GuildDao.Change(5, currentGuild, identifier, false);
          }

          if (GuildMembership.count(connection, "guild_member", currentGuild.oid())
              >= currentGuild.capacity()) {
            return new GuildDao.Change(8, currentGuild, identifier, false);
          }
          recordInvitation(connection, currentGuild.oid(), identifier, inviteId);

          return new GuildDao.Change(0, currentGuild, identifier, true);
        });
  }

  static GuildDao.Change acceptInvite(
      GuildDao owner,
      long acceptInviteId,
      String acceptInviteKey,
      long inputAcceptInviteId,
      String inputAcceptInviteKey,
      long localAcceptInviteId,
      String localAcceptInviteKey,
      boolean enabled) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild =
              GuildDirectory.find(connection, inputAcceptInviteId, acceptInviteKey);
          if (currentGuild == null
              || currentGuild.novice()
              || !currentGuild.id().equals(acceptInviteKey)) {
            return new GuildDao.Change(1, currentGuild, acceptInviteId, false);
          }
          GuildMembership.pruneOrphanRows(connection, currentGuild.oid());

          long inviterId =
              findMatchingInviter(
                  connection,
                  currentGuild.oid(),
                  acceptInviteId,
                  inputAcceptInviteKey,
                  localAcceptInviteId,
                  localAcceptInviteKey);
          if (inviterId == 0L) {
            return new GuildDao.Change(5, currentGuild, acceptInviteId, false);
          }
          if (!List.of("MASTER", "MANAGER")
              .contains(GuildMembership.grade(connection, inviterId, currentGuild.oid()))) {
            deleteInvitation(connection, currentGuild.oid(), acceptInviteId);
            return new GuildDao.Change(5, currentGuild, acceptInviteId, false);
          }

          if (enabled && GuildDirectory.current(connection, acceptInviteId) != null) {
            return new GuildDao.Change(3, currentGuild, acceptInviteId, false);
          }
          if (enabled
              && GuildMembership.count(connection, "guild_member", currentGuild.oid())
                  >= currentGuild.capacity()) {
            return new GuildDao.Change(6, currentGuild, acceptInviteId, false);
          }
          if (enabled) {
            GuildMembership.insertMember(connection, acceptInviteId, currentGuild, "NORMAL");
          } else {
            deleteInvitation(connection, currentGuild.oid(), acceptInviteId);
          }

          return new GuildDao.Change(enabled ? 0 : 8, currentGuild, inviterId, true);
        });
  }

  static void revokeByInviter(Connection connection, long guildId, long inviterId)
      throws SQLException {
    try (PreparedStatement deleteGuildInvitation =
        connection.prepareStatement(
            "DELETE FROM guild_invitation WHERE guild_id=? AND inviter_id=?")) {
      deleteGuildInvitation.setLong(1, guildId);
      deleteGuildInvitation.setLong(2, inviterId);
      deleteGuildInvitation.executeUpdate();
    }
  }

  private static long findMatchingInviter(
      Connection connection,
      long guildId,
      long acceptInviteId,
      String inputAcceptInviteKey,
      long localAcceptInviteId,
      String localAcceptInviteKey)
      throws Exception {
    String aliveCh = GuildDao.alivePredicate(connection, "ch");
    String aliveInv = GuildDao.alivePredicate(connection, "inv");
    try (PreparedStatement findGameCharacter =
        connection.prepareStatement(
            "SELECT ch.name,i.inviter_id,"
                + "(SELECT inv.name FROM game_character inv WHERE inv.id=i.inviter_id AND "
                + aliveInv + ") AS inviter"
                + " FROM guild_invitation i JOIN game_character ch ON ch.id=i.character_id"
                + " WHERE i.guild_id=? AND i.character_id=? AND " + aliveCh)) {
      findGameCharacter.setLong(1, guildId);
      findGameCharacter.setLong(2, acceptInviteId);

      try (ResultSet rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          return 0L;
        }
        String inviterName = rows.getString(3);
        if (inviterName == null) {
          deleteInvitation(connection, guildId, acceptInviteId);
          return 0L;
        }
        long inviterId = rows.getLong(2);
        if (!Objects.equals(rows.getString(1), localAcceptInviteKey)
            || !Objects.equals(inviterName, inputAcceptInviteKey)
            || GuildDirectory.identity(connection, inviterId) != localAcceptInviteId) {
          return 0L;
        }
        return inviterId;
      }
    }
  }

  private static void recordInvitation(Connection connection, long guild, long target, long inviter)
      throws SQLException {
    long created = GuildMembership.now();
    String sql = """
        INSERT INTO guild_invitation(guild_id,character_id,inviter_id,created_at) VALUES(?,?,?,?)
        ON CONFLICT(guild_id,character_id) DO UPDATE
        SET inviter_id=excluded.inviter_id,created_at=excluded.created_at
        """;
    try (var insert = connection.prepareStatement(sql)) {
      insert.setLong(1, guild);
      insert.setLong(2, target);
      insert.setLong(3, inviter);
      insert.setLong(4, created);
      if (insert.executeUpdate() != 1) {
        throw new SQLException("Guild invitation was not stored");
      }
    }
    try (var read = connection.prepareStatement(
        "SELECT inviter_id,created_at FROM guild_invitation WHERE guild_id=? AND character_id=?")) {
      read.setLong(1, guild);
      read.setLong(2, target);
      try (var rows = read.executeQuery()) {
        if (!rows.next() || rows.getLong(1) != inviter || rows.getLong(2) != created) {
          throw new SQLException("Guild invitation was not stored");
        }
      }
    }
  }

  private static void deleteInvitation(Connection connection, long guild, long character)
      throws SQLException {
    String condition = " WHERE guild_id=? AND character_id=?";
    try (var remove = connection.prepareStatement("DELETE FROM guild_invitation" + condition)) {
      remove.setLong(1, guild);
      remove.setLong(2, character);
      if (remove.executeUpdate() != 1) {
        throw new SQLException("Guild invitation was not declined");
      }
    }
    try (var read = connection.prepareStatement("SELECT 1 FROM guild_invitation" + condition)) {
      read.setLong(1, guild);
      read.setLong(2, character);
      try (var rows = read.executeQuery()) {
        if (rows.next()) {
          throw new SQLException("Guild invitation was not declined");
        }
      }
    }
  }

  static boolean matchesInviterName(Connection connection, long inviteId, String inputInviteKey)
      throws java.sql.SQLException {
    try (PreparedStatement currentFindGameCharacter =
        connection.prepareStatement(
            "SELECT name FROM game_character WHERE id=? AND "
                + GuildDao.alivePredicate(connection, ""))) {
      currentFindGameCharacter.setLong(1, inviteId);

      try (ResultSet currentRows = currentFindGameCharacter.executeQuery()) {
        return currentRows.next() && currentRows.getString(1).equals(inputInviteKey);
      }
    }
  }
}
