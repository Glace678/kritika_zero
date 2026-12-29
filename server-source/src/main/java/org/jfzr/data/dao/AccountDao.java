/* 【模块职责】提供账号目录查找或创建、登录时间和点券字段读写。
 * 【上游入口与下游输出】GameContext 持有 DAO，LoginBusinessFrames 和 FeatureHandler 消费账号或余额。
 * 【线程模型与不变量】登录名冲突时插入不覆盖，写余额使用单条账号限定 UPDATE。
 * 【安全修改指南（供人类与轻量 AI 阅读）】只用虚拟账号检查重复登录名和缺行；此处不是独立认证结论。
 */

package org.jfzr.data.dao;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.data.Database;

public final class AccountDao {
  private final Database db;

  public AccountDao(Database inputDb) {
    this.db = inputDb;
  }

  public Account findOrCreate(String login, String password) {
    try (Connection connection = db.open()) {
      Account existing = findByLogin(connection, login);
      if (existing != null) {
        return existing;
      }

      try (PreparedStatement insert =
          connection.prepareStatement(
              "INSERT INTO account(login,password_hash,publisher) VALUES(?,?,'tencent') ON CONFLICT(login) DO NOTHING")) {
        insert.setString(1, login);
        insert.setString(2, sha256(password == null ? "" : password));
        insert.executeUpdate();
      }
      Account stored = findByLogin(connection, login);
      if (stored == null) {
        throw new IllegalStateException("Account was not stored");
      }

      return stored;
    } catch (Exception failure) {
      throw new IllegalStateException("Account lookup or creation failed", failure);
    }
  }

  public Account findByLogin(String login) {
    if (login == null || login.isBlank()) {
      return null;
    }
    try (Connection connection = db.open()) {
      return findByLogin(connection, login);
    } catch (Exception failure) {
      throw new IllegalStateException("Account lookup failed", failure);
    }
  }

  private static Account findByLogin(Connection connection, String login)
      throws java.sql.SQLException {
    try (PreparedStatement select =
        connection.prepareStatement(
            "SELECT id,login,publisher,banned,cash_point FROM account WHERE login=?")) {
      select.setString(1, login);
      try (ResultSet rows = select.executeQuery()) {
        return rows.next()
            ? new Account(
                rows.getLong(1),
                rows.getString(2),
                rows.getString(3),
                rows.getInt(4) != 0,
                rows.getInt(5))
            : null;
      }
    }
  }

  public void touchLogin(long touchLoginId) {
    try {
      try (Connection connection = this.db.open();
          PreparedStatement updateAccount =
              connection.prepareStatement(
                  "UPDATE account SET last_login_at = datetime('now') WHERE id = ?"); ) {
        updateAccount.setLong(1, touchLoginId);
        updateAccount.executeUpdate();
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u66f4\u65b0\u767b\u5f55\u65f6\u95f4\u5931\u8d25: " + touchLoginId, currentFailure);
    }
  }

  public int cashPoint(long cashPointId) {
    try {
      int number;
      try (Connection connection = this.db.open();
          PreparedStatement findAccount =
              connection.prepareStatement("SELECT cash_point FROM account WHERE id = ?"); ) {
        findAccount.setLong(1, cashPointId);

        try (ResultSet rows = findAccount.executeQuery()) {
          number = rows.next() ? rows.getInt(1) : 0;
        }
      }

      return number;
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u8bfb\u70b9\u5238\u5931\u8d25: " + cashPointId, currentFailure);
    }
  }

  public void adjustCashPoint(long adjustCashPointId, int adjustCashPointIndex) {
    try {
      try (Connection connection = this.db.open();
          PreparedStatement updateAccount =
              connection.prepareStatement(
                  "UPDATE account SET cash_point = MAX(0, cash_point + ?) WHERE id = ?"); ) {
        updateAccount.setInt(1, adjustCashPointIndex);
        updateAccount.setLong(2, adjustCashPointId);
        updateAccount.executeUpdate();
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u8c03\u6574\u70b9\u5238\u5931\u8d25: " + adjustCashPointId, currentFailure);
    }
  }

  private static String sha256(String sha256Key) throws Exception {
    MessageDigest messageDigest = MessageDigest.getInstance("SHA-256");
    byte[] digest = messageDigest.digest(sha256Key.getBytes(StandardCharsets.UTF_8));
    StringBuilder textBuilder = new StringBuilder(digest.length * 2);

    for (byte flag : digest) {
      textBuilder.append(String.format("%02x", flag));
    }

    return textBuilder.toString();
  }

  public static record Account(
      long id, String login, String publisher, boolean banned, int cashPoint) {}
}
