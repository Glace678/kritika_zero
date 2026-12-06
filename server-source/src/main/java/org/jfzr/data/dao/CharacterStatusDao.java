package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;

public final class CharacterStatusDao {
  private final Database db;

  public CharacterStatusDao(Database var1) {
    this.db = var1;
  }

  public Map<String, Double> all(long var1) {
    LinkedHashMap var3 = new LinkedHashMap();

    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement("SELECT status_key, value FROM character_status WHERE character_id = ?");
      ) {
        var5.setLong(1, var1);

        try (ResultSet var6 = var5.executeQuery()) {
          while (var6.next()) {
            var3.put(var6.getString(1), var6.getDouble(2));
          }
        }
      }

      return var3;
    } catch (Exception var15) {
      throw new IllegalStateException("\u8bfb\u5c5e\u6027\u5931\u8d25: " + var1, var15);
    }
  }

  public void put(long var1, String var3, double var4, String var6) {
    try {
      try (
        Connection var7 = this.db.open();
        PreparedStatement var8 = var7.prepareStatement(
          "INSERT INTO character_status(character_id, status_key, value, source) VALUES(?,?,?,?) ON CONFLICT(character_id, status_key) DO UPDATE SET value=excluded.value, source=excluded.source"
        );
      ) {
        var8.setLong(1, var1);
        var8.setString(2, var3);
        var8.setDouble(3, var4);
        var8.setString(4, var6 == null ? "default" : var6);
        var8.executeUpdate();
      }
    } catch (Exception var15) {
      throw new IllegalStateException("\u5199\u5c5e\u6027\u5931\u8d25: " + var1 + "/" + var3, var15);
    }
  }
}
