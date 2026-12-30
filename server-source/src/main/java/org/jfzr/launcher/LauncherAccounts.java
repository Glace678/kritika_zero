// 【模块职责】为本机启动流程提供隔离账户登记和登录判断。
// 【上游入口与下游输出】启动器接口传入账户操作，本模块经自有存储返回结果。
// 【线程模型与不变量】账户操作受持久化一致性约束，不与其他库共享身份。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅用新建库和合成账户验证正常注册及登录。
package org.jfzr.launcher;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.handler.GatewayHandler;

public final class LauncherAccounts {
  private final Database db;

  public LauncherAccounts(Database inputDb) {
    this.db = inputDb;
  }

  public void register(String registerKey, String inputRegisterKey) throws Exception {
    if (!GatewayHandler.isValidAccountName(registerKey)) {
      throw new IllegalArgumentException(
          "\u8d26\u53f7\u987b\u4e3a 3 \u81f3 32 \u4f4d\u5b57\u6bcd\u3001\u6570\u5b57\u6216\u4e0b\u5212\u7ebf");
    }
    if (inputRegisterKey == null
        || inputRegisterKey.length() < 6
        || inputRegisterKey.length() > 128) {
      throw new IllegalArgumentException("\u5bc6\u7801\u987b\u4e3a 6 \u81f3 128 \u4f4d");
    }
    try (Connection connection = this.db.open()) {
      if (existsByLowerLogin(connection, registerKey)) {
        throw new IllegalArgumentException(
            "\u8d26\u53f7\u5df2\u5b58\u5728\uff0c\u8bf7\u76f4\u63a5\u767b\u5f55");
      }
      try (PreparedStatement insertAccount =
          connection.prepareStatement(
              "INSERT OR IGNORE INTO account(login,password_hash,publisher) VALUES(?,?,'tencent')")) {
        insertAccount.setString(1, registerKey);
        insertAccount.setString(2, hash(inputRegisterKey));
        if (insertAccount.executeUpdate() != 1) {
          throw new IllegalArgumentException(
              "\u8d26\u53f7\u5df2\u5b58\u5728\uff0c\u8bf7\u76f4\u63a5\u767b\u5f55");
        }
      }
    }
  }

  public String authenticateCanonical(String authenticateKey, String inputAuthenticateKey)
      throws Exception {
    if (!GatewayHandler.isValidAccountName(authenticateKey)
        || inputAuthenticateKey == null
        || inputAuthenticateKey.isEmpty()
        || inputAuthenticateKey.length() > 128) {
      return null;
    }
    String canonicalLogin;
    try (Connection connection = this.db.open();
        PreparedStatement findAccount =
            connection.prepareStatement(
                "SELECT login,password_hash,banned FROM account WHERE LOWER(login)=?")) {
      findAccount.setString(1, authenticateKey.toLowerCase(Locale.ROOT));

      try (ResultSet rows = findAccount.executeQuery()) {
        if (!rows.next()
            || rows.getInt(3) != 0
            || !GatewayHandler.verifySaltedPassword(inputAuthenticateKey, rows.getString(2))) {
          return null;
        }
        canonicalLogin = rows.getString(1);
      }
    }
    if (canonicalLogin == null
        || canonicalLogin.isBlank()
        || FairPlayBanStore.activeBan(this.db, canonicalLogin, 0L, "") != null) {
      return null;
    }
    return canonicalLogin;
  }

  public boolean authenticate(String authenticateKey, String inputAuthenticateKey)
      throws Exception {
    return authenticateCanonical(authenticateKey, inputAuthenticateKey) != null;
  }

  private static boolean existsByLowerLogin(Connection connection, String login)
      throws SQLException {
    try (PreparedStatement select =
        connection.prepareStatement("SELECT 1 FROM account WHERE LOWER(login)=?")) {
      select.setString(1, login.toLowerCase(Locale.ROOT));
      try (ResultSet rows = select.executeQuery()) {
        return rows.next();
      }
    }
  }

  public static String hash(String hashKey) throws Exception {
    return GatewayHandler.hashSaltedPassword(hashKey);
  }
}
