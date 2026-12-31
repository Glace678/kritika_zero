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
import java.util.Optional;
import java.util.OptionalLong;
import org.jfzr.session.Session;

public record CommunityIdentity(
    int characterId, long accountId, String login, String name, int level, String className) {
  public CommunityIdentity {
    className = className == null ? "" : className;
  }

  public CommunityIdentity(int characterId, long accountId, String login, String name, int level) {
    this(characterId, accountId, login, name, level, "");
  }

  public static CommunityIdentity owner(Connection connection, Session session) throws SQLException {
    require(session != null, "missing selected identity");
    int selected = session.characterId();
    String boundLogin = session.account();
    require(selected > 0 && boundLogin != null && !boundLogin.isBlank(), "missing selected identity");
    requireDirectory(connection);
    // LoginBusinessFrames 的公开归属查询以已绑定登录名取 account.id；
    // Session.accountId 是协议值，并非这个库主键。角色、登录名、有效帐号必须同时对应。
    long ownerId = account(connection, boundLogin);
    CommunityIdentity actor = unique(connection, personSql(connection, "ch.id=?"), selected);
    require(actor.accountId == ownerId && actor.login.equals(boundLogin), "wrong owner");
    require(session.characterId() == selected && session.account().equals(boundLogin), "selection changed");
    return actor;
  }

  public static void requireDirectory(Connection connection) throws SQLException {
    require(hasTables(connection, "account", "game_character"), "identity directory unavailable");
  }

  public static Optional<CommunityIdentity> findByCharacterId(Connection connection, int characterId)
      throws SQLException {
    if (characterId <= 0 || !hasTables(connection, "account", "game_character")) {
      return Optional.empty();
    }
    String sql = personSql(connection, "ch.id=? LIMIT 2");
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        CommunityIdentity person = readRow(rows);
        if (rows.next() || person.characterId <= 0 || person.accountId <= 0) {
          return Optional.empty();
        }
        return Optional.of(person);
      }
    }
  }

  static CommunityIdentity player(Connection connection, String playerName) throws SQLException {
    return unique(connection, personSql(connection, "ch.name=? LIMIT 2"), playerName);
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

  static boolean hasTables(Connection connection, String... names) throws SQLException {
    StringBuilder sql = new StringBuilder(
        "SELECT count(*) FROM sqlite_schema WHERE type='table' AND name IN (");
    for (int i = 0; i < names.length; i++) {
      if (i > 0) {
        sql.append(',');
      }
      sql.append('?');
    }
    sql.append(')');
    try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
      for (int i = 0; i < names.length; i++) {
        statement.setString(i + 1, names[i]);
      }
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() && rows.getInt(1) == names.length;
      }
    }
  }

  static String classNameExpression(Connection connection, String charAlias) throws SQLException {
    if (!hasTables(connection, "ClassInfo")) {
      return "''";
    }
    String columnExpr = resolveClassInfoColumn(connection);
    if (columnExpr == null) {
      return "''";
    }
    return "COALESCE((SELECT " + columnExpr + " FROM ClassInfo ci "
        + "WHERE CAST(ci.ClassType AS INTEGER)=" + charAlias + ".class_id LIMIT 1), '')";
  }

  private static String resolveClassInfoColumn(Connection connection) throws SQLException {
    boolean hasClassName = false;
    boolean hasId = false;
    try (PreparedStatement statement = connection.prepareStatement("PRAGMA table_info(ClassInfo)");
        ResultSet rows = statement.executeQuery()) {
      while (rows.next()) {
        String col = rows.getString("name");
        if ("ClassName".equals(col)) {
          hasClassName = true;
        } else if ("Id".equals(col)) {
          hasId = true;
        }
      }
    }
    if (hasClassName && hasId) {
      return "COALESCE(NULLIF(ci.ClassName, ''), ci.Id, '')";
    }
    if (hasClassName) {
      return "COALESCE(ci.ClassName, '')";
    }
    return hasId ? "COALESCE(ci.Id, '')" : null;
  }

  private static String personSql(Connection connection, String filter) throws SQLException {
    String classExpr = classNameExpression(connection, "ch");
    return "SELECT ch.id, ch.account_id, a.login, ch.name, ch.level, " + classExpr
        + " FROM game_character ch JOIN account a ON a.id=ch.account_id"
        + " WHERE ch.delete_at IS NULL AND a.banned=0 AND " + filter;
  }
  private static CommunityIdentity unique(Connection connection, String sql, Object parameter)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setObject(1, parameter);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "character not found");
        CommunityIdentity person = readRow(rows);
        require(!rows.next(), "ambiguous character");
        require(person.characterId > 0 && person.accountId > 0 && person.level > 0, "bad identity");
        require(!person.login.isBlank() && !person.name.isBlank(), "empty identity");
        return person;
      }
    }
  }

  private static CommunityIdentity readRow(ResultSet rows) throws SQLException {
    return new CommunityIdentity(
        rows.getInt(1),
        rows.getLong(2),
        rows.getString(3),
        rows.getString(4),
        rows.getInt(5),
        rows.getString(6));
  }
}
