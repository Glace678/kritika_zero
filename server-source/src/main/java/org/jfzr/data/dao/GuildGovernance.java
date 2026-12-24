// 【模块职责】依原有权限处理退出、解散、编辑公告、成员职级与移交。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;

final class GuildGovernance {
  static GuildDao.Change leave(GuildDao owner, long leaveId, String leaveKey) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild = GuildDirectory.current(connection, leaveId);
          if (currentGuild == null || !currentGuild.id().equals(leaveKey)) {
            return new GuildDao.Change(2, currentGuild, leaveId, false);
          } else if (currentGuild.novice()) {
            if (!owner.db.solo().enabled()) {
              return new GuildDao.Change(4, currentGuild, leaveId, false);
            }

            // Explicit solo withdrawal from the automatic novice guild; prevents rejoining on the
            // next login.
            GuildMembership.remove(connection, leaveId);
            try (var insertCharacterNoviceGuild =
                connection.prepareStatement(
                    "INSERT INTO character_novice_guild VALUES(?,'LEAVED',?) ON CONFLICT(character_id) DO UPDATE SET state='LEAVED',updated_at=excluded.updated_at")) {
              insertCharacterNoviceGuild.setLong(1, leaveId);
              insertCharacterNoviceGuild.setLong(2, GuildMembership.now());
              insertCharacterNoviceGuild.executeUpdate();
            }
            GuildMembership.clearPending(connection, leaveId);
            return new GuildDao.Change(0, currentGuild, leaveId, true);
          } else if (currentGuild.master() == leaveId) {
            return new GuildDao.Change(3, currentGuild, leaveId, false);
          } else {
            GuildMembership.remove(connection, leaveId);
            GuildMembership.clearPending(connection, leaveId);
            return new GuildDao.Change(0, currentGuild, leaveId, true);
          }
        });
  }

  static GuildDao.Change breakup(GuildDao owner, long breakupId, String breakupKey) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild = GuildDirectory.current(connection, breakupId);
          if (currentGuild == null || !currentGuild.id().equals(breakupKey)) {
            return new GuildDao.Change(1, currentGuild, breakupId, false);
          } else if (!currentGuild.novice() && currentGuild.master() == breakupId) {
            for (String text : List.of("guild_member", "guild_application", "guild_invitation")) {
              try (PreparedStatement statement =
                  connection.prepareStatement("DELETE FROM " + text + " WHERE guild_id=?")) {
                statement.setLong(1, currentGuild.oid());
                statement.executeUpdate();
              }
            }

            try (PreparedStatement deleteGameGuild =
                connection.prepareStatement("DELETE FROM game_guild WHERE id=?")) {
              deleteGameGuild.setLong(1, currentGuild.oid());
              deleteGameGuild.executeUpdate();
            }

            return new GuildDao.Change(0, currentGuild, breakupId, true);
          } else {
            return new GuildDao.Change(2, currentGuild, breakupId, false);
          }
        });
  }

  static GuildDao.Change kick(GuildDao owner, long kickId, String kickKey, String inputKickKey) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild = GuildDirectory.current(connection, kickId);
          if (!(currentGuild != null && currentGuild.id().equals(kickKey))) {
            return new GuildDao.Change(1, currentGuild, 0L, false);
          }

          if (!currentGuild.novice()
              && List.of("MASTER", "MANAGER")
                  .contains(GuildMembership.grade(connection, kickId, currentGuild.oid()))) {
            long identifier = 0L;
            String currentKey = "";

            try (PreparedStatement findGuildMember =
                connection.prepareStatement(
                    "SELECT m.character_id,m.grade FROM guild_member m JOIN game_character ch ON ch.id=m.character_id WHERE m.guild_id=? AND ch.name=?")) {
              findGuildMember.setLong(1, currentGuild.oid());
              findGuildMember.setString(2, inputKickKey);

              try (ResultSet rows = findGuildMember.executeQuery()) {
                if (rows.next()) {
                  identifier = rows.getLong(1);
                  currentKey = rows.getString(2);
                }
              }
            }

            if (identifier == 0L) {
              return new GuildDao.Change(2, currentGuild, 0L, false);
            } else if (identifier != kickId
                && !currentKey.equals("MASTER")
                && (!GuildMembership.grade(connection, kickId, currentGuild.oid()).equals("MANAGER")
                    || !currentKey.equals("MANAGER"))) {
              GuildMembership.remove(connection, identifier);
              return new GuildDao.Change(0, currentGuild, identifier, true);
            } else {
              return new GuildDao.Change(5, currentGuild, identifier, false);
            }
          } else {
            return new GuildDao.Change(5, currentGuild, 0L, false);
          }
        });
  }

  static int cancel(GuildDao owner, long cancelId, long inputCancelId, String cancelKey) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild = GuildDirectory.find(connection, inputCancelId, cancelKey);
          if (currentGuild != null && !currentGuild.novice()) {
            try (PreparedStatement deleteGuildApplication =
                connection.prepareStatement(
                    "DELETE FROM guild_application WHERE guild_id=? AND character_id=?")) {
              deleteGuildApplication.setLong(1, currentGuild.oid());
              deleteGuildApplication.setLong(2, cancelId);
              deleteGuildApplication.executeUpdate();
            }

            return 0;
          } else {
            return 1;
          }
        });
  }

  static Map<String, Object> dynamic(GuildDao owner, long dynamicId) {
    GuildMembership.reconcile(owner, dynamicId);
    GuildDao.Guild currentGuild = GuildDirectory.current(owner, dynamicId);
    String text =
        currentGuild == null
            ? "UNKNOWN"
            : GuildDirectory.members(owner, currentGuild.oid()).stream()
                .filter(member -> member.character() == dynamicId)
                .findFirst()
                .map(GuildDao.Member::grade)
                .orElse("UNKNOWN");
    String currentText = "NONE";

    try (Connection connection = owner.db.open();
        PreparedStatement findCharacterNoviceGuild =
            connection.prepareStatement(
                "SELECT state FROM character_novice_guild WHERE character_id=?"); ) {
      findCharacterNoviceGuild.setLong(1, dynamicId);

      try (ResultSet rows = findCharacterNoviceGuild.executeQuery()) {
        if (rows.next()) {
          currentText = rows.getString(1);
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }

    return Map.of(
        "OidGuild",
        currentGuild == null ? 0L : currentGuild.oid(),
        "GradeInGuild",
        text,
        "NoviceGuildJoin",
        currentText);
  }

  static GuildDao.Change edit(
      GuildDao owner,
      long editId,
      String editKey,
      String inputEditKey,
      String inputKey,
      String localEditKey,
      String editKey2) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild = GuildDirectory.current(connection, editId);
          if (!(currentGuild != null
              && currentGuild.id().equals(editKey)
              && !currentGuild.novice())) {
            return new GuildDao.Change(3, currentGuild, 0L, false);
          }

          String currentGrade = GuildMembership.grade(connection, editId, currentGuild.oid());
          boolean enabled = currentGrade.equals("MASTER");
          boolean currentEnabled = enabled || currentGrade.equals("MANAGER");
          if (inputKey.equals("notice")) {
            return editGuildNotice(
                connection, editId, currentGuild, currentEnabled, localEditKey, editKey2);
          }
          if (inputKey.equals("promotion")) {
            return editGuildPromotion(
                connection, editId, currentGuild, currentEnabled, localEditKey);
          }
          return editGuildMember(
              connection,
              editId,
              inputEditKey,
              inputKey,
              localEditKey,
              editKey2,
              currentGuild,
              enabled,
              currentEnabled);
        });
  }

  static GuildDao.Change delegate(
      GuildDao owner,
      long delegateId,
      String delegateKey,
      String inputDelegateKey,
      String localDelegateKey) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild = GuildDirectory.current(connection, delegateId);
          if (currentGuild != null
              && !currentGuild.novice()
              && currentGuild.id().equals(delegateKey)
              && currentGuild.master() == delegateId) {
            long identifier = 0L;

            try (PreparedStatement findGuildMember =
                connection.prepareStatement(
                    "SELECT ch.id FROM guild_member m JOIN game_character ch ON ch.id=m.character_id WHERE m.guild_id=? AND ch.name=?")) {
              findGuildMember.setLong(1, currentGuild.oid());
              findGuildMember.setString(2, localDelegateKey);

              try (ResultSet rows = findGuildMember.executeQuery()) {
                if (rows.next()) {
                  identifier = rows.getLong(1);
                }
              }
            }

            try (PreparedStatement findGameCharacter =
                connection.prepareStatement("SELECT name FROM game_character WHERE id=?")) {
              findGameCharacter.setLong(1, delegateId);

              try (ResultSet currentRows = findGameCharacter.executeQuery()) {
                if (!currentRows.next()
                    || !currentRows.getString(1).equals(inputDelegateKey)
                    || identifier == 0L
                    || identifier == delegateId) {
                  return new GuildDao.Change(1, currentGuild, identifier, false);
                }
              }
            }

            try (PreparedStatement updateGuildMember =
                connection.prepareStatement(
                    "UPDATE guild_member SET grade=CASE WHEN character_id=? THEN 'MASTER' ELSE 'NORMAL' END WHERE character_id IN (?,?) AND guild_id=?")) {
              updateGuildMember.setLong(1, identifier);
              updateGuildMember.setLong(2, identifier);
              updateGuildMember.setLong(3, delegateId);
              updateGuildMember.setLong(4, currentGuild.oid());
              updateGuildMember.executeUpdate();
            }

            try (PreparedStatement updateGameGuild =
                connection.prepareStatement(
                    "UPDATE game_guild SET master_character_id=? WHERE id=?")) {
              updateGameGuild.setLong(1, identifier);
              updateGameGuild.setLong(2, currentGuild.oid());
              updateGameGuild.executeUpdate();
            }

            return new GuildDao.Change(
                0, GuildDirectory.find(connection, currentGuild.oid(), ""), identifier, true);
          } else {
            return new GuildDao.Change(1, currentGuild, 0L, false);
          }
        });
  }

  static GuildDao.Change editGuildNotice(
      Connection connection,
      long editId,
      GuildDao.Guild currentGuild,
      boolean currentEnabled,
      String localEditKey,
      String editKey2)
      throws Exception {
    if (currentEnabled
        && localEditKey.length() <= GuildDirectory.number(connection, "MaxNoticeTitle")
        && editKey2.length() <= GuildDirectory.number(connection, "MaxNoticeContent")) {
      try (PreparedStatement updateGameGuild =
          connection.prepareStatement(
              "UPDATE game_guild SET notice_title=?,notice_content=?,notice_time=?,notice_writer=(SELECT name FROM game_character WHERE id=?) WHERE id=?")) {
        updateGameGuild.setString(1, localEditKey);
        updateGameGuild.setString(2, editKey2);
        updateGameGuild.setLong(3, GuildMembership.now());
        updateGameGuild.setLong(4, editId);
        updateGameGuild.setLong(5, currentGuild.oid());
        updateGameGuild.executeUpdate();
      }

      return new GuildDao.Change(
          0, GuildDirectory.find(connection, currentGuild.oid(), ""), editId, true);
    } else {
      return new GuildDao.Change(3, currentGuild, 0L, false);
    }
  }

  static GuildDao.Change editGuildPromotion(
      Connection connection,
      long editId,
      GuildDao.Guild currentGuild,
      boolean currentEnabled,
      String localEditKey)
      throws Exception {
    if (currentEnabled
        && localEditKey.length() <= GuildDirectory.number(connection, "MaxPromotion")) {
      try (PreparedStatement currentUpdateGameGuild =
          connection.prepareStatement("UPDATE game_guild SET promotion=? WHERE id=?")) {
        currentUpdateGameGuild.setString(1, localEditKey);
        currentUpdateGameGuild.setLong(2, currentGuild.oid());
        currentUpdateGameGuild.executeUpdate();
      }

      return new GuildDao.Change(
          0, GuildDirectory.find(connection, currentGuild.oid(), ""), editId, true);
    } else {
      return new GuildDao.Change(3, currentGuild, 0L, false);
    }
  }

  static GuildDao.Change editGuildMember(
      Connection connection,
      long editId,
      String inputEditKey,
      String inputKey,
      String localEditKey,
      String editKey2,
      GuildDao.Guild currentGuild,
      boolean enabled,
      boolean currentEnabled)
      throws Exception {
    long identifier = 0L;
    String currentKey = "";

    try (PreparedStatement findGuildMember =
        connection.prepareStatement(
            "SELECT ch.id,m.grade FROM guild_member m JOIN game_character ch ON ch.id=m.character_id WHERE m.guild_id=? AND ch.name=?")) {
      findGuildMember.setLong(1, currentGuild.oid());
      findGuildMember.setString(2, inputEditKey);

      try (ResultSet rows = findGuildMember.executeQuery()) {
        if (rows.next()) {
          identifier = rows.getLong(1);
          currentKey = rows.getString(2);
        }
      }
    }

    if (identifier == 0L) {
      return new GuildDao.Change(2, currentGuild, 0L, false);
    } else {
      if (inputKey.equals("memo")) {
        if (identifier != editId && !currentEnabled) {
          return new GuildDao.Change(3, currentGuild, identifier, false);
        }

        try (PreparedStatement updateGuildMember =
            connection.prepareStatement("UPDATE guild_member SET memo=? WHERE character_id=?")) {
          updateGuildMember.setString(1, localEditKey);
          updateGuildMember.setLong(2, identifier);
          updateGuildMember.executeUpdate();
        }
      } else {
        if (!inputKey.equals("grade")) {
          throw new IllegalArgumentException("Unknown guild edit");
        }

        if (!enabled
            || identifier == editId
            || currentKey.equals("MASTER")
            || !List.of("NORMAL", "MANAGER").contains(localEditKey)) {
          return new GuildDao.Change(3, currentGuild, identifier, false);
        }

        try (PreparedStatement currentUpdateGuildMember =
            connection.prepareStatement(
                "UPDATE guild_member SET grade=?,title=? WHERE character_id=?")) {
          currentUpdateGuildMember.setString(1, localEditKey);
          currentUpdateGuildMember.setString(2, editKey2);
          currentUpdateGuildMember.setLong(3, identifier);
          currentUpdateGuildMember.executeUpdate();
        }
      }

      return new GuildDao.Change(0, currentGuild, identifier, true);
    }
  }
}
