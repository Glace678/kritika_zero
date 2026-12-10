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

  public Account findOrCreate(String login, String password) {
    try (Connection c = db.open()) {
      Account existing = findByLogin(c, login);
      if (existing != null) return existing;
      try (PreparedStatement insert = c.prepareStatement(
          "INSERT INTO account(login,password_hash,publisher) VALUES(?,?,'tencent') ON CONFLICT(login) DO NOTHING")) {
        insert.setString(1, login);
        insert.setString(2, sha256(password == null ? "" : password));
        insert.executeUpdate();
      }
      Account stored = findByLogin(c, login);
      if (stored == null) throw new IllegalStateException("Account was not stored");
      return stored;
    } catch (Exception failure) {
      throw new IllegalStateException("Account lookup or creation failed", failure);
    }
  }

  private static Account findByLogin(Connection c, String login) throws java.sql.SQLException {
    try (PreparedStatement select = c.prepareStatement(
        "SELECT id,login,publisher,banned,cash_point FROM account WHERE login=?")) {
      select.setString(1, login);
      try (ResultSet r = select.executeQuery()) {
        return r.next() ? new Account(r.getLong(1), r.getString(2), r.getString(3), r.getInt(4) != 0, r.getInt(5)) : null;
      }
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
