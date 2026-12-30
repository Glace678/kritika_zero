/* 【模块职责】把会话、帐号名称、角色名称和持久化编号按其实际类型对应，避免互相代用。
 * 【上游入口与下游输出】好友与对战服务传入当前事务，只投影 account 和 game_character 的公开身份与等级。
 * 【线程模型与不变量】在调用方的 WAL 写事务内查询；角色缺失、软删除、非唯一名称或归属不符一律拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】关系表变化后复核本类 SQL，运行 ZenithSocialRegression。
 */

package org.jfzr.social.community;

import static org.jfzr.social.community.SocialBody.require;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.OptionalLong;
import org.jfzr.session.Session;

public record CommunityIdentity(int characterId, long accountId, String login, String name, int level) {
  private static final String PERSON = """
      SELECT ch.id, ch.account_id, a.login, ch.name, ch.level
      FROM game_character ch JOIN account a ON a.id=ch.account_id
      WHERE ch.delete_at IS NULL AND
      """;

  public static CommunityIdentity owner(Connection connection, Session session) throws SQLException {
    int selected = session.characterId();
    String boundLogin = session.account();
    require(selected > 0 && !boundLogin.isBlank(), "missing selected identity");
    requireDirectory(connection);
    // LoginBusinessFrames 的公开归属查询以已绑定登录名取 account.id；
    // Session.accountId 是协议值，并非这个库主键。角色、登录名、有效帐号必须同时对应。
    long ownerId = account(connection, boundLogin);
    CommunityIdentity actor = unique(connection, PERSON + " ch.id=?", selected);
    require(actor.accountId == ownerId && actor.login.equals(boundLogin), "wrong owner");
    require(session.characterId() == selected && session.account().equals(boundLogin), "selection changed");
    return actor;
  }

  public static void requireDirectory(Connection connection) throws SQLException {
    String available = "SELECT count(*) FROM sqlite_schema WHERE type='table' AND name IN ('account',"
        + "'game_character')";
    try (PreparedStatement statement = connection.prepareStatement(available);
        ResultSet rows = statement.executeQuery()) {
      require(rows.next() && rows.getInt(1) == 2, "identity directory unavailable");
    }
  }

  static CommunityIdentity player(Connection connection, String playerName) throws SQLException {
    return unique(connection, PERSON + " ch.name=? LIMIT 2", playerName);
  }

  static long account(Connection connection, String login) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(
        "SELECT id FROM account WHERE login=? AND banned=0")) {
      statement.setString(1, login);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "account not found");
        long oid = rows.getLong(1);
        require(oid > 0 && !rows.next(), "ambiguous account");
        return oid;
      }
    }
  }

  static OptionalLong findAccountAnyStatus(Connection connection, String login) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(
        "SELECT id FROM account WHERE login=?")) {
      statement.setString(1, login);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return OptionalLong.empty();
        }
        long oid = rows.getLong(1);
        require(oid > 0 && !rows.next(), "ambiguous account");
        return OptionalLong.of(oid);
      }
    }
  }

  private static CommunityIdentity unique(Connection connection, String sql, Object parameter)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setObject(1, parameter);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "character not found");
        var person = new CommunityIdentity(
            rows.getInt(1), rows.getLong(2), rows.getString(3), rows.getString(4), rows.getInt(5));
        require(!rows.next(), "ambiguous character");
        require(person.characterId > 0 && person.accountId > 0 && person.level > 0, "bad identity");
        require(!person.login.isBlank() && !person.name.isBlank(), "empty identity");
        return person;
      }
    }
  }
}
