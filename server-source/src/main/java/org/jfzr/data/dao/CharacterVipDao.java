package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.data.Database;

public final class CharacterVipDao {
  private final Database db;

  public CharacterVipDao(Database var1) {
    this.db = var1;
  }

  public CharacterVipDao.Vip find(long var1) {
    try {
      CharacterVipDao.Vip var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT character_id, vip_point, update_time, expire_time, source, vip_step, vip_step_level, vip_max_gain_point, vip_start_time FROM character_vip WHERE character_id = ?"
        );
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          if (!var5.next()) {
            return null;
          }

          var6 = new CharacterVipDao.Vip(
            var5.getLong(1),
            var5.getInt(2),
            var5.getString(3),
            var5.getString(4),
            var5.getString(5),
            var5.getInt(6),
            var5.getInt(7),
            var5.getInt(8),
            var5.getString(9)
          );
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("\u8bfb VIP \u5931\u8d25: " + var1, var14);
    }
  }

  public void upsert(long var1, int var3, int var4, int var5, int var6, String var7, String var8) {
    try {
      try (
        Connection var9 = this.db.open();
        PreparedStatement var10 = var9.prepareStatement(
          "INSERT INTO character_vip(character_id, vip_point, vip_step, vip_step_level, vip_max_gain_point, expire_time, source) VALUES(?,?,?,?,?,?,?) ON CONFLICT(character_id) DO UPDATE SET vip_point=excluded.vip_point, vip_step=excluded.vip_step, vip_step_level=excluded.vip_step_level, vip_max_gain_point=excluded.vip_max_gain_point, expire_time=excluded.expire_time, source=excluded.source"
        );
      ) {
        var10.setLong(1, var1);
        var10.setInt(2, var3);
        var10.setInt(3, var4);
        var10.setInt(4, var5);
        var10.setInt(5, var6);
        var10.setString(6, var7);
        var10.setString(7, var8 == null ? "" : var8);
        var10.executeUpdate();
      }
    } catch (Exception var17) {
      throw new IllegalStateException("\u5199 VIP \u5931\u8d25: " + var1, var17);
    }
  }

  public static record Vip(
    long characterId,
    int vipPoint,
    String updateTime,
    String expireTime,
    String source,
    int vipStep,
    int vipStepLevel,
    int vipMaxGainPoint,
    String vipStartTime
  ) {
  }
}
