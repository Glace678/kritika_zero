package org.jfzr.data.dao;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.data.Database;

public final class AccountDao {
  private final Database db;

  public AccountDao(Database var1) {
    this.db = var1;
  }

  public AccountDao.Account findOrCreate(String var1, String var2) {
    try {
      AccountDao.Account var8;
      try (Connection var3 = this.db.open()) {
        try (PreparedStatement var4 = var3.prepareStatement("SELECT id, login, publisher, banned, cash_point FROM account WHERE login = ?")) {
          var4.setString(1, var1);

          try (ResultSet var5 = var4.executeQuery()) {
            if (var5.next()) {
              return new AccountDao.Account(var5.getLong(1), var5.getString(2), var5.getString(3), var5.getInt(4) != 0, var5.getInt(5));
            }
          }
        }

        try (PreparedStatement var20 = var3.prepareStatement("INSERT INTO account(login, password_hash, publisher) VALUES(?,?,?)", 1)) {
          var20.setString(1, var1);
          var20.setString(2, sha256(var2 == null ? "" : var2));
          var20.setString(3, "tencent");
          var20.executeUpdate();

          try (ResultSet var21 = var20.getGeneratedKeys()) {
            long var6 = var21.next() ? var21.getLong(1) : 0L;
            var8 = new AccountDao.Account(var6, var1, "tencent", false, 0);
          }
        }
      }

      return var8;
    } catch (Exception var19) {
      throw new IllegalStateException("\u8d26\u53f7\u64cd\u4f5c\u5931\u8d25: " + var1, var19);
    }
  }

  public void touchLogin(long var1) {
    try {
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("UPDATE account SET last_login_at = datetime('now') WHERE id = ?");
      ) {
        var4.setLong(1, var1);
        var4.executeUpdate();
      }
    } catch (Exception var11) {
      throw new IllegalStateException("\u66f4\u65b0\u767b\u5f55\u65f6\u95f4\u5931\u8d25: " + var1, var11);
    }
  }

  public int cashPoint(long var1) {
    try {
      int var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("SELECT cash_point FROM account WHERE id = ?");
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? var5.getInt(1) : 0;
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("\u8bfb\u70b9\u5238\u5931\u8d25: " + var1, var14);
    }
  }

  public void adjustCashPoint(long var1, int var3) {
    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement("UPDATE account SET cash_point = MAX(0, cash_point + ?) WHERE id = ?");
      ) {
        var5.setInt(1, var3);
        var5.setLong(2, var1);
        var5.executeUpdate();
      }
    } catch (Exception var12) {
      throw new IllegalStateException("\u8c03\u6574\u70b9\u5238\u5931\u8d25: " + var1, var12);
    }
  }

  private static String sha256(String var0) throws Exception {
    MessageDigest var1 = MessageDigest.getInstance("SHA-256");
    byte[] var2 = var1.digest(var0.getBytes(StandardCharsets.UTF_8));
    StringBuilder var3 = new StringBuilder(var2.length * 2);

    for (byte var7 : var2) {
      var3.append(String.format("%02x", var7));
    }

    return var3.toString();
  }

  public static record Account(long id, String login, String publisher, boolean banned, int cashPoint) {
  }
}
