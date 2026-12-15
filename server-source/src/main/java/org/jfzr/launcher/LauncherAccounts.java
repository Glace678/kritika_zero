// 【模块职责】为本机启动流程提供隔离账户登记和登录判断。
// 【上游入口与下游输出】启动器接口传入账户操作，本模块经自有存储返回结果。
// 【线程模型与不变量】账户操作受持久化一致性约束，不与其他库共享身份。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅用新建库和合成账户验证正常注册及登录。
package org.jfzr.launcher;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.jfzr.data.Database;

public final class LauncherAccounts {
  private final Database db;

  public LauncherAccounts(Database inputDb) {
    this.db = inputDb;
  }

  public void register(String registerKey, String inputRegisterKey) throws Exception {
    if (!registerKey.matches("[A-Za-z0-9_]{3,32}")) {
      throw new IllegalArgumentException(
          "\u8d26\u53f7\u987b\u4e3a 3 \u81f3 32 \u4f4d\u5b57\u6bcd\u3001\u6570\u5b57\u6216\u4e0b\u5212\u7ebf");
    } else if (inputRegisterKey.length() >= 6 && inputRegisterKey.length() <= 128) {
      try (Connection connection = this.db.open();
          PreparedStatement insertAccount =
              connection.prepareStatement(
                  "INSERT OR IGNORE INTO account(login,password_hash,publisher) VALUES(?,?,'tencent')"); ) {
        insertAccount.setString(1, registerKey);
        insertAccount.setString(2, hash(inputRegisterKey));
        if (insertAccount.executeUpdate() != 1) {
          throw new IllegalArgumentException(
              "\u8d26\u53f7\u5df2\u5b58\u5728\uff0c\u8bf7\u76f4\u63a5\u767b\u5f55");
        }
      }
    } else {
      throw new IllegalArgumentException("\u5bc6\u7801\u987b\u4e3a 6 \u81f3 128 \u4f4d");
    }
  }

  public boolean authenticate(String authenticateKey, String inputAuthenticateKey)
      throws Exception {
    if (authenticateKey.length() <= 64 && inputAuthenticateKey.length() <= 128) {
      boolean enabled;
      try (Connection connection = this.db.open();
          PreparedStatement findAccount =
              connection.prepareStatement(
                  "SELECT password_hash,banned FROM account WHERE login=?"); ) {
        findAccount.setString(1, authenticateKey);

        try (ResultSet rows = findAccount.executeQuery()) {
          enabled =
              rows.next() && rows.getInt(2) == 0 && verify(inputAuthenticateKey, rows.getString(1));
        }
      }

      return enabled;
    } else {
      return false;
    }
  }

  public static String hash(String hashKey) throws Exception {
    byte[] buffer = new byte[16];
    new SecureRandom().nextBytes(buffer);
    return "pbkdf2$210000$"
        + Base64.getEncoder().encodeToString(buffer)
        + "$"
        + Base64.getEncoder().encodeToString(derive(hashKey, buffer, 210000));
  }

  private static byte[] derive(String deriveKey, byte[] payload, int deriveIndex) throws Exception {
    PBEKeySpec pbeKeySpec = new PBEKeySpec(deriveKey.toCharArray(), payload, deriveIndex, 256);

    byte[] currentPayload;
    try {
      currentPayload =
          SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
              .generateSecret(pbeKeySpec)
              .getEncoded();
    } finally {
      pbeKeySpec.clearPassword();
    }

    return currentPayload;
  }

  private static boolean verify(String verifyKey, String inputVerifyKey) throws Exception {
    if (inputVerifyKey == null) {
      return false;
    } else if (inputVerifyKey.startsWith("pbkdf2$")) {
      String[] split = inputVerifyKey.split("\\$");
      return split.length != 4
          ? false
          : MessageDigest.isEqual(
              derive(verifyKey, Base64.getDecoder().decode(split[2]), Integer.parseInt(split[1])),
              Base64.getDecoder().decode(split[3]));
    } else {
      String formatHex =
          HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(verifyKey.getBytes(StandardCharsets.UTF_8)));
      return MessageDigest.isEqual(
          formatHex.getBytes(StandardCharsets.US_ASCII),
          inputVerifyKey.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
    }
  }
}
