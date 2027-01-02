/* 【模块职责】提供账号目录查找或创建、登录时间和点券字段读写。
 * 【上游入口与下游输出】GameContext 持有 DAO，LoginBusinessFrames 和 FeatureHandler 消费账号或余额。
 * 【线程模型与不变量】登录名冲突时插入不覆盖，写余额使用单条账号限定 UPDATE。
 * 【安全修改指南（供人类与轻量 AI 阅读）】只用虚拟账号检查重复登录名和缺行；此处不是独立认证结论。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Locale;
import org.jfzr.data.Database;
import org.jfzr.handler.GatewayHandler;

public final class AccountDao {
  private static final String LOCKED_PASSWORD_HASH = "!locked";
  private final Database db;

  public AccountDao(Database inputDb) {
    this.db = inputDb;
  }

  public Account findOrCreate(String login, String password) {
    if (login == null || login.isBlank()) {
      throw new IllegalArgumentException("Account login must not be blank");
    }
    String normalized = login.trim();
    try (Connection connection = db.open()) {
      Account existing = findByLogin(connection, normalized);
      if (existing != null) {
        return existing;
      }

      String storedHash =
          password == null || password.isEmpty()
              ? LOCKED_PASSWORD_HASH
              : GatewayHandler.hashSaltedPassword(password);
      try (PreparedStatement insert =
          connection.prepareStatement(
              "INSERT INTO account(login,password_hash,publisher) VALUES(?,?,'tencent') ON CONFLICT DO NOTHING")) {
        insert.setString(1, normalized);
        insert.setString(2, storedHash);
        insert.executeUpdate();
      }
      Account stored = findByLogin(connection, normalized);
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
            "SELECT id,login,publisher,banned,cash_point FROM account WHERE LOWER(login)=?")) {
      select.setString(1, login.trim().toLowerCase(Locale.ROOT));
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
                  "UPDATE account SET cash_point = MIN(2147483647, MAX(0, cash_point + ?)) WHERE id = ?"); ) {
        updateAccount.setInt(1, adjustCashPointIndex);
        updateAccount.setLong(2, adjustCashPointId);
        updateAccount.executeUpdate();
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u8c03\u6574\u70b9\u5238\u5931\u8d25: " + adjustCashPointId, currentFailure);
    }
  }

  public AccountBanState checkBanState(long accountId, String login) {
    if (accountId <= 0L && (login == null || login.isBlank())) {
      return AccountBanState.MISSING;
    }
    try (Connection connection = this.db.open()) {
      return accountId > 0L
          ? checkBanStateById(connection, accountId)
          : checkBanStateByLogin(connection, login);
    } catch (Exception failure) {
      throw new IllegalStateException("Account ban check failed", failure);
    }
  }

  private static AccountBanState checkBanStateById(Connection connection, long accountId)
      throws java.sql.SQLException {
    try (PreparedStatement select =
        connection.prepareStatement("SELECT banned FROM account WHERE id = ? LIMIT 1")) {
      select.setLong(1, accountId);
      return readBanState(select);
    }
  }

  private static AccountBanState checkBanStateByLogin(Connection connection, String login)
      throws java.sql.SQLException {
    try (PreparedStatement select =
        connection.prepareStatement("SELECT banned FROM account WHERE LOWER(login) = ? LIMIT 1")) {
      select.setString(1, login.trim().toLowerCase(Locale.ROOT));
      return readBanState(select);
    }
  }

  private static AccountBanState readBanState(PreparedStatement select)
      throws java.sql.SQLException {
    try (ResultSet rows = select.executeQuery()) {
      if (!rows.next()) {
        return AccountBanState.MISSING;
      }
      return rows.getInt(1) != 0 ? AccountBanState.BANNED : AccountBanState.ACTIVE;
    }
  }

  public enum AccountBanState {
    ACTIVE,
    BANNED,
    MISSING
  }

  public static record Account(
      long id, String login, String publisher, boolean banned, int cashPoint) {}
}
