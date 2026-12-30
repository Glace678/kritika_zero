// 【模块职责】为本机启动流程提供隔离账户登记和登录判断。
// 【上游入口与下游输出】启动器接口传入账户操作，本模块经自有存储返回结果。
// 【线程模型与不变量】账户操作受持久化一致性约束，不与其他库共享身份。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅用新建库和合成账户验证正常注册及登录。
package org.jfzr.launcher;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.handler.GatewayHandler;

public final class LauncherAccounts {
  public static final String INVALID_CREDENTIALS_MESSAGE = "Invalid login or password.";
  public static final String ACCOUNT_BANNED_MESSAGE = "Account is suspended.";

  private static final int PBKDF2_ITERATIONS = 210_000;
  private static final int PBKDF2_BITS = 256;
  private static final int MIN_PBKDF2_ITERATIONS = 10_000;
  private static final int MAX_PBKDF2_ITERATIONS = 2_000_000;
  private static final int MIN_SALT_BYTES = 8;
  private static final int MAX_PASSWORD_LEN = 128;
  private static final String DUMMY_PASSWORD = "launcher-dummy-password";
  private static final byte[] DUMMY_SALT = randomBytes(16);
  private static final byte[] DUMMY_HASH = randomBytes(32);

  public record AuthResult(boolean authenticated, boolean banned, String message) {}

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
        || inputRegisterKey.length() > MAX_PASSWORD_LEN) {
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

  public AuthResult authenticateDetailed(String authenticateKey, String inputAuthenticateKey)
      throws Exception {
    if (!GatewayHandler.isValidAccountName(authenticateKey)
        || inputAuthenticateKey == null
        || inputAuthenticateKey.isEmpty()
        || inputAuthenticateKey.length() > MAX_PASSWORD_LEN) {
      verifyDummyPbkdf2(inputAuthenticateKey);
      return new AuthResult(false, false, INVALID_CREDENTIALS_MESSAGE);
    }

    String storedHash = null;
    boolean dbBanned = false;
    boolean found = false;
    try (Connection connection = this.db.open();
        PreparedStatement findAccount =
            connection.prepareStatement(
                "SELECT password_hash,banned FROM account WHERE LOWER(login)=?")) {
      findAccount.setString(1, authenticateKey.toLowerCase(Locale.ROOT));
      try (ResultSet rows = findAccount.executeQuery()) {
        if (rows.next()) {
          found = true;
          storedHash = rows.getString(1);
          dbBanned = rows.getInt(2) != 0;
        }
      }
    }

    if (!found) {
      verifyDummyPbkdf2(inputAuthenticateKey);
      return new AuthResult(false, false, INVALID_CREDENTIALS_MESSAGE);
    }

    boolean passwordMatched = verifyConstantCost(inputAuthenticateKey, storedHash);
    if (!passwordMatched) {
      return new AuthResult(false, false, INVALID_CREDENTIALS_MESSAGE);
    }

    boolean banned =
        dbBanned || FairPlayBanStore.activeBan(this.db, authenticateKey, 0L, "") != null;
    if (banned) {
      return new AuthResult(false, true, ACCOUNT_BANNED_MESSAGE);
    }
    return new AuthResult(true, false, "");
  }

  private static boolean verifyConstantCost(String password, String storedHash)
      throws GeneralSecurityException {
    if (isStandardPbkdf2Hash(storedHash)) {
      return GatewayHandler.verifySaltedPassword(password, storedHash);
    }
    verifyDummyPbkdf2(password);
    if (storedHash != null && storedHash.startsWith("sha256$")) {
      return GatewayHandler.verifySaltedPassword(password, storedHash);
    }
    return false;
  }

  private static boolean isStandardPbkdf2Hash(String storedHash) {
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
      Base64.getDecoder().decode(parts[3]);
      return iterations >= MIN_PBKDF2_ITERATIONS
          && iterations <= MAX_PBKDF2_ITERATIONS
          && salt.length >= MIN_SALT_BYTES;
    } catch (IllegalArgumentException malformed) {
      return false;
    }
  }

  private static boolean verifyDummyPbkdf2(String password) throws GeneralSecurityException {
    char[] chars = dummyChars(password);
    PBEKeySpec spec = new PBEKeySpec(chars, DUMMY_SALT, PBKDF2_ITERATIONS, PBKDF2_BITS);
    try {
      byte[] derived =
          SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
              .generateSecret(spec)
              .getEncoded();
      return MessageDigest.isEqual(derived, DUMMY_HASH);
    } finally {
      spec.clearPassword();
      Arrays.fill(chars, '\0');
    }
  }

  private static char[] dummyChars(String password) {
    if (password == null || password.isEmpty()) {
      return DUMMY_PASSWORD.toCharArray();
    }
    if (password.length() > MAX_PASSWORD_LEN) {
      return password.substring(0, MAX_PASSWORD_LEN).toCharArray();
    }
    return password.toCharArray();
  }

  private static byte[] randomBytes(int length) {
    byte[] buffer = new byte[length];
    new SecureRandom().nextBytes(buffer);
    return buffer;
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
