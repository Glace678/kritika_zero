// 【模块职责】为本机启动流程提供隔离账户登记和登录判断。
// 【上游入口与下游输出】启动器接口传入账户操作，本模块经自有存储返回结果。
// 【线程模型与不变量】账户操作受持久化一致性约束，不与其他库共享身份。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅用新建库和合成账户验证正常注册及登录。
package org.jfzr.launcher;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Base64;
import java.util.Locale;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.handler.GatewayHandler;

public final class LauncherAccounts {
  public static final String INVALID_CREDENTIALS_MESSAGE = "Invalid login or password.";
  public static final String ACCOUNT_BANNED_MESSAGE = "Account is banned.";
  private static final int DUMMY_PBKDF2_ITERATIONS = 210_000;
  private static final String DUMMY_PBKDF2_HASH = createDummyPbkdf2Hash();

  public enum AuthStatus {
    OK,
    INVALID_CREDENTIALS,
    ACCOUNT_BANNED
  }

  public record AuthOutcome(AuthStatus status, String message) {
    public boolean authenticated() {
      return status == AuthStatus.OK;
    }
  }

  private record AccountRow(long id, String passwordHash, boolean banned) {}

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

  public boolean authenticate(String authenticateKey, String inputAuthenticateKey)
      throws Exception {
    return authenticateDetailed(authenticateKey, inputAuthenticateKey).authenticated();
  }

  public AuthOutcome authenticateDetailed(String authenticateKey, String inputAuthenticateKey)
      throws Exception {
    if (!GatewayHandler.isValidAccountName(authenticateKey)
        || inputAuthenticateKey == null
        || inputAuthenticateKey.isEmpty()
        || inputAuthenticateKey.length() > 128) {
      return invalidCredentials();
    }
    AccountRow row = findAccount(authenticateKey);
    if (row == null) {
      verifyDummyPbkdf2(inputAuthenticateKey);
      return invalidCredentials();
    }
    boolean passwordOk = verifyStoredPasswordConstantTime(inputAuthenticateKey, row.passwordHash());
    if (!passwordOk) {
      return invalidCredentials();
    }
    if (row.banned() || isFairPlayBanned(authenticateKey, row.id())) {
      return new AuthOutcome(AuthStatus.ACCOUNT_BANNED, ACCOUNT_BANNED_MESSAGE);
    }
    return new AuthOutcome(AuthStatus.OK, "");
  }

  private boolean isFairPlayBanned(String login, long accountId) {
    String canonical = login.trim().toLowerCase(Locale.ROOT);
    if (FairPlayBanStore.activeBan(this.db, canonical, 0L, "") != null) {
      return true;
    }
    return accountId > 0L
        && FairPlayBanStore.activeBan(this.db, Long.toString(accountId), 0L, "") != null;
  }

  private AccountRow findAccount(String login) throws SQLException {
    try (Connection connection = this.db.open();
        PreparedStatement findAccount =
            connection.prepareStatement(
                "SELECT id,password_hash,banned FROM account WHERE LOWER(login)=?")) {
      findAccount.setString(1, login.toLowerCase(Locale.ROOT));
      try (ResultSet rows = findAccount.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new AccountRow(rows.getLong(1), rows.getString(2), rows.getInt(3) != 0);
      }
    }
  }

  private static boolean verifyStoredPasswordConstantTime(String password, String storedHash)
      throws GeneralSecurityException {
    if (isValidPbkdf2Format(storedHash)) {
      return GatewayHandler.verifySaltedPassword(password, storedHash);
    }
    if (storedHash != null && storedHash.startsWith("sha256$")) {
      boolean matched = GatewayHandler.verifySaltedPassword(password, storedHash);
      if (!matched) {
        verifyDummyPbkdf2(password);
      }
      return matched;
    }
    verifyDummyPbkdf2(password);
    return false;
  }

  private static boolean isValidPbkdf2Format(String storedHash) {
    if (storedHash == null || !storedHash.startsWith("pbkdf2$")) {
      return false;
    }
    String[] parts = storedHash.split("\\$");
    if (parts.length != 4) {
      return false;
    }
    try {
      int iterations = Integer.parseInt(parts[1]);
      byte[] salt = Base64.getDecoder().decode(parts[2]);
      byte[] expected = Base64.getDecoder().decode(parts[3]);
      return iterations >= 10_000
          && iterations <= 2_000_000
          && salt.length >= 8
          && expected.length > 0;
    } catch (IllegalArgumentException malformed) {
      return false;
    }
  }

  private static void verifyDummyPbkdf2(String password) throws GeneralSecurityException {
    GatewayHandler.verifySaltedPassword(password, DUMMY_PBKDF2_HASH);
  }

  private static String createDummyPbkdf2Hash() {
    SecureRandom random = new SecureRandom();
    byte[] salt = new byte[16];
    byte[] derived = new byte[32];
    random.nextBytes(salt);
    random.nextBytes(derived);
    return "pbkdf2$"
        + DUMMY_PBKDF2_ITERATIONS
        + "$"
        + Base64.getEncoder().encodeToString(salt)
        + "$"
        + Base64.getEncoder().encodeToString(derived);
  }

  private static AuthOutcome invalidCredentials() {
    return new AuthOutcome(AuthStatus.INVALID_CREDENTIALS, INVALID_CREDENTIALS_MESSAGE);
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
