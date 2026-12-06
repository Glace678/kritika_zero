package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.data.Database;

public final class StageCombatPowerCalculator {
  private final Database db;

  public StageCombatPowerCalculator(Database var1) {
    this.db = var1;
  }

  public float calculate(String var1, int var2, Map<String, Double> var3) {
    try {
      float var28;
      try (Connection var4 = this.db.open()) {
        HashMap var5 = new HashMap();

        try (
          Statement var6 = var4.createStatement();
          ResultSet var7 = var6.executeQuery("SELECT key,value FROM stage_combat_power_setting");
        ) {
          while (var7.next()) {
            var5.put(var7.getString(1), var7.getDouble(2));
          }
        }

        String var44;
        try (PreparedStatement var45 = var4.prepareStatement("SELECT BaseStatusId FROM ClassInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
          var45.setString(1, var1);

          try (ResultSet var8 = var45.executeQuery()) {
            if (!var8.next()) {
              throw new IllegalArgumentException("Unknown combat power class");
            }

            var44 = var8.getString(1);
          }
        }

        double var46;
        try (PreparedStatement var9 = var4.prepareStatement("SELECT required_rating FROM stage_combat_power_critical_requirement WHERE level=?")) {
          var9.setInt(1, var2);

          try (ResultSet var10 = var9.executeQuery()) {
            if (!var10.next()) {
              throw new IllegalArgumentException("Missing critical rating requirement for level" + var2);
            }

            var46 = var10.getDouble(1);
          }
        }

        float var47 = setting(var5, "percent");
        float var48 = var44 != null && !var44.isBlank() ? value(var3, var44) : 0.0F;
        int var11 = (int)(value(var3, "AttackPower") * setting(var5, "attack_factor"));
        float var12 = var48 / setting(var5, "primary_step");
        float var13 = (float)Math.floor((double)var12);
        float var14 = (float)((double)var13 * (Double)var5.get("primary_step_bonus") + (double)var48 * (Double)var5.get("primary_linear"));
        int var15 = var11 + (int)((double)var14 * (double)var11);
        float var16 = value(var3, "AttackSpeed") * var47;
        double var17 = (Double)var5.get("critical_BaseProbability")
          + ((double)((int)value(var3, "CriticalRating")) - var46) / var46 * (Double)var5.get("critical_DeltaPerValueDiff");
        var17 = Math.max((Double)var5.get("critical_Min"), Math.min((Double)var5.get("critical_Max"), var17));
        float var19 = (float)(Math.max(0.0, var17 + (double)value(var3, "CriticalBonusRate")) * (double)var47);
        float var20 = value(var3, "CriticalDamageRate") * var47;
        float var21 = value(var3, "CriticalDamageRatePlusToMonster") * var47;
        float var22 = value(var3, "DamagePlusRate") * var47;
        float var23 = var20 + var21;
        double var24 = ((double)var23 - (double)var47) * (double)var19 / (double)var47 + (double)var47;
        double var26 = ((double)var22 + (double)var47) / (double)var47;
        var28 = (float)(var24 * (double)var15 * ((double)var16 / (double)var47) / (double)var47 * var26);
      }

      return var28;
    } catch (Exception var43) {
      throw new IllegalStateException("Calculate native combat power failed", var43);
    }
  }

  private static float value(Map<String, Double> var0, String var1) {
    return var0.getOrDefault(var1, 0.0).floatValue();
  }

  private static float setting(Map<String, Double> var0, String var1) {
    Double var2 = (Double)var0.get(var1);
    if (var2 != null && Double.isFinite(var2)) {
      return var2.floatValue();
    } else {
      throw new IllegalStateException("Missing combat power setting" + var1);
    }
  }
}
