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

  public LauncherAccounts(Database var1) {
    this.db = var1;
  }

  public void register(String var1, String var2) throws Exception {
    if (!var1.matches("[A-Za-z0-9_]{3,32}")) {
      throw new IllegalArgumentException("\u8d26\u53f7\u987b\u4e3a 3 \u81f3 32 \u4f4d\u5b57\u6bcd\u3001\u6570\u5b57\u6216\u4e0b\u5212\u7ebf");
    } else if (var2.length() >= 6 && var2.length() <= 128) {
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("INSERT OR IGNORE INTO account(login,password_hash,publisher) VALUES(?,?,'tencent')");
      ) {
        var4.setString(1, var1);
        var4.setString(2, hash(var2));
        if (var4.executeUpdate() != 1) {
          throw new IllegalArgumentException("\u8d26\u53f7\u5df2\u5b58\u5728\uff0c\u8bf7\u76f4\u63a5\u767b\u5f55");
        }
      }
    } else {
      throw new IllegalArgumentException("\u5bc6\u7801\u987b\u4e3a 6 \u81f3 128 \u4f4d");
    }
  }

  public boolean authenticate(String var1, String var2) throws Exception {
    if (var1.length() <= 64 && var2.length() <= 128) {
      boolean var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("SELECT password_hash,banned FROM account WHERE login=?");
      ) {
        var4.setString(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() && var5.getInt(2) == 0 && verify(var2, var5.getString(1));
        }
      }

      return var6;
    } else {
      return false;
    }
  }

  public static String hash(String var0) throws Exception {
    byte[] var1 = new byte[16];
    new SecureRandom().nextBytes(var1);
    return "pbkdf2$210000$" + Base64.getEncoder().encodeToString(var1) + "$" + Base64.getEncoder().encodeToString(derive(var0, var1, 210000));
  }

  private static byte[] derive(String var0, byte[] var1, int var2) throws Exception {
    PBEKeySpec var3 = new PBEKeySpec(var0.toCharArray(), var1, var2, 256);

    byte[] var4;
    try {
      var4 = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(var3).getEncoded();
    } finally {
      var3.clearPassword();
    }

    return var4;
  }

  private static boolean verify(String var0, String var1) throws Exception {
    if (var1 == null) {
      return false;
    } else if (var1.startsWith("pbkdf2$")) {
      String[] var3 = var1.split("\\$");
      return var3.length != 4
        ? false
        : MessageDigest.isEqual(derive(var0, Base64.getDecoder().decode(var3[2]), Integer.parseInt(var3[1])), Base64.getDecoder().decode(var3[3]));
    } else {
      String var2 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(var0.getBytes(StandardCharsets.UTF_8)));
      return MessageDigest.isEqual(var2.getBytes(StandardCharsets.US_ASCII), var1.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
    }
  }
}
