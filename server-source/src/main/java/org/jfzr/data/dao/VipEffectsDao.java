package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.data.Database;
import org.jfzr.feature.FeaturePackets;

public final class VipEffectsDao {
  private final Database db;

  public VipEffectsDao(Database var1) {
    this.db = var1;
  }

  public VipEffectsDao.Active activeForCharacter(long var1) {
    try {
      VipEffectsDao.Active var28;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT ch.account_id, a.membership_expire, COALESCE((SELECT r.level FROM vip_level_rule r WHERE r.min_point<=COALESCE(a.vip_point,0) ORDER BY r.min_point DESC LIMIT 1),1) FROM game_character ch LEFT JOIN account_vip a ON a.account_id=ch.account_id WHERE ch.id=?"
        );
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          if (!var5.next()) {
            return new VipEffectsDao.Active(1, "BRONZE", false, Map.of());
          }

          String var6 = org.jfzr.balance.SoloQuality.effectiveMembership(var3,this.db.solo(),var5.getLong(1),var5.getString(2));
          LocalDateTime var7 = FeaturePackets.parseExpire(var6);
          boolean var8 = var7 != null && var7.isAfter(LocalDateTime.now());
          int var9 = var5.getInt(3);
          if (!var8) {
            return new VipEffectsDao.Active(var9, step(var3, var9), false, Map.of());
          }

          LinkedHashMap var10 = new LinkedHashMap();

          try (PreparedStatement var11 = var3.prepareStatement(
              "SELECT e.status_key,e.status_value FROM vip_effect_status e JOIN vip_level_rule r ON r.tier=e.vip_step AND r.sub=e.step_level WHERE r.level=? ORDER BY e.status_key"
            )) {
            var11.setInt(1, var9);

            try (ResultSet var12 = var11.executeQuery()) {
              while (var12.next()) {
                var10.put(var12.getString(1), var12.getDouble(2));
              }
            }
          }

          var28 = new VipEffectsDao.Active(var9, step(var3, var9), true, Map.copyOf(var10));
        }
      }

      return var28;
    } catch (Exception var25) {
      throw new IllegalStateException("Read active VIP effects failed for character " + var1, var25);
    }
  }

  public Set<String> allStatusKeys() {
    try {
      Set var5;
      try (
        Connection var1 = this.db.open();
        Statement var2 = var1.createStatement();
        ResultSet var3 = var2.executeQuery("SELECT DISTINCT status_key FROM vip_effect_status ORDER BY status_key");
      ) {
        TreeSet var4 = new TreeSet();

        while (var3.next()) {
          var4.add(var3.getString(1));
        }

        var5 = Set.copyOf(var4);
      }

      return var5;
    } catch (Exception var12) {
      throw new IllegalStateException("Read VIP status keys failed", var12);
    }
  }

  private static String step(Connection var0, int var1) throws Exception {
    String var4;
    try (PreparedStatement var2 = var0.prepareStatement("SELECT tier FROM vip_level_rule WHERE level=?")) {
      var2.setInt(1, var1);

      try (ResultSet var3 = var2.executeQuery()) {
        var4 = var3.next() ? var3.getString(1) : "BRONZE";
      }
    }

    return var4;
  }

  public static record Active(int level, String step, boolean membership, Map<String, Double> statuses) {
  }
}
