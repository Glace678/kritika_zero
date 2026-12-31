// 原版装备、神器、宠物强化的 SDB 概率、部位和费用；不修改已发布数值。
package org.jfzr.balance;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import org.jfzr.economy.TradeModels;

final class VanillaEnhancement {
  private VanillaEnhancement() {}

  private static final int[] VANILLA_CHANCE_BPS = {
      10000, 9500, 9000, 8500, 8000, 7000, 6000, 5000, 4000, 3000,
      2000, 1500, 1000, 800, 500, 300, 300, 300, 300, 300
  };
  private static final double[] ARTIFACT_ENHANCE_RATES = {
      1.0, 1.2, 1.4, 1.5, 1.7, 1.9, 2.0, 2.1, 2.2, 2.4, 2.6, 2.7,
      3.7, 4.9, 6.1, 7.3, 9.5, 11.7, 13.9, 16.1, 18.3, 20.5, 22.7, 24.9, 27.0
  };
  private static final long VANILLA_LIGHT_ENHANCE_FEE = 400L;
  static int baseChance(int level) {
    return VANILLA_CHANCE_BPS[level];
  }

  static int vanillaEnhanceFee(int itemLevel, String grade, int enhanceLevel) {
    return vanillaEnhanceFee(itemLevel, grade, enhanceLevel, 0);
  }

  /** 原版 Enhance.lua 费用公式：覆盖神器/卡塔拉皮斯(15/17/21 且 lv>69)、宠物装备(27..32)与普通装备。 */
  static int vanillaEnhanceFee(int itemLevel, String grade, int enhanceLevel, int equipPart) {
    String gradeKey = grade == null ? "" : grade.trim().toUpperCase(Locale.ROOT);
    if ((equipPart == 15 || equipPart == 17 || equipPart == 21) && itemLevel > 69) {
      double enhFactor =
          (enhanceLevel >= 1 && enhanceLevel < ARTIFACT_ENHANCE_RATES.length)
              ? ARTIFACT_ENHANCE_RATES[enhanceLevel]
              : 1.0;
      return Math.max(1, (int) Math.floor(16000.0 * vanillaArtifactGrade(gradeKey) * enhFactor));
    }
    int e = Math.clamp(enhanceLevel, 0, 20);
    if (equipPart >= 27 && equipPart <= 32) {
      double petFee = (8000.0 + 2000.0 * (e + 1)) * vanillaPetGrade(gradeKey);
      return Math.max(1, (int) Math.floor(petFee));
    }
    int lv = Math.clamp(itemLevel, 1, 150);
    double gradeRate = vanillaGradeRate(gradeKey);
    double sellPrice = 1.0;
    if (lv >= 65 && !"RARE".equals(gradeKey)) {
      sellPrice = Math.floor((19.0 * lv) * 2.5 * 1.2);
    }
    double poly = ((double) e * e * e) / 5.0 + 10.0;
    double result = sellPrice / 1.2 * gradeRate / 2.5 * poly * 0.8 * 0.95 * 0.8 * 0.5;
    return Math.max(1, (int) Math.floor(result));
  }

  /** 对齐 Enhance.lua GetLightEnhanceFee 固定返回 400 金币。 */
  static long vanillaLightEnhanceFee() {
    return VANILLA_LIGHT_ENHANCE_FEE;
  }

  private static double vanillaArtifactGrade(String gradeKey) {
    return switch (gradeKey) {
      case "LOW", "MIDDLE" -> 1.0;
      case "HIGH" -> 1.5;
      case "RARE", "RARE1", "RARE2", "RARE3" -> 2.0;
      case "LEGENDARY" -> 2.5;
      default -> 5.0;
    };
  }

  private static double vanillaPetGrade(String gradeKey) {
    return switch (gradeKey) {
      case "LOW", "MIDDLE", "HIGH" -> 1.0;
      case "RARE", "RARE1", "RARE2", "RARE3" -> 2.0;
      case "LEGENDARY" -> 4.0;
      default -> 8.0;
    };
  }

  static int equipPartCode(String equipPart) {
    if (equipPart == null || equipPart.isBlank()) {
      return 0;
    }
    String key = equipPart.trim().toUpperCase(Locale.ROOT);
    return switch (key) {
      case "AETHERARTIFACT", "ARTIFACT" -> 15;
      case "CATALAPIS" -> 17;
      case "TALISMAN" -> 21;
      default -> parseNumericEquipPart(key);
    };
  }

  private static int parseNumericEquipPart(String key) {
    if (key.startsWith("PET_")) {
      return 27;
    }
    for (int i = 0; i < key.length(); i++) {
      if (!Character.isDigit(key.charAt(i))) {
        return 0;
      }
    }
    try {
      return Integer.parseInt(key);
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }

  private static double vanillaGradeRate(String gradeKey) {
    return switch (gradeKey) {
      case "LOW" -> 1.0;
      case "MIDDLE" -> 1.2;
      case "HIGH" -> 1.5;
      case "RARE" -> 2.0;
      case "RARE1" -> 2.1;
      case "RARE2" -> 2.3;
      default -> 2.5;
    };
  }

  /** Reads SDB enhance success rate if present; falls back to strict vanilla rate table without pity. */
  static int vanillaChanceBps(Connection connection, int curEnh) throws SQLException {
    int level = Math.clamp(curEnh, 0, VANILLA_CHANCE_BPS.length - 1);
    Integer sdbRate = readSdbEnhanceChanceBps(connection, level);
    return sdbRate != null ? sdbRate : VANILLA_CHANCE_BPS[level];
  }

  private static Integer readSdbEnhanceChanceBps(Connection connection, int level) throws SQLException {
    for (String table : java.util.List.of("EnhanceInfo", "ItemEnhanceInfo")) {
      String col = findRateColumn(connection, table);
      if (col == null || !TradeModels.columnExists(connection, table, "EnhanceLevel")) {
        continue;
      }
      String sql = "SELECT " + col + " FROM " + table + " WHERE CAST(EnhanceLevel AS INTEGER)=? LIMIT 1";
      try (PreparedStatement ps = connection.prepareStatement(sql)) {
        ps.setInt(1, level);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            double raw = rs.getDouble(1);
            if (!rs.wasNull() && Double.isFinite(raw) && raw > 0.0) {
              return Math.max(1, EnhanceItemCatalog.rateToBps(col, raw));
            }
          }
        }
      }
    }
    return null;
  }

  static int parseSdbEnhanceChanceBps(double raw, int level) {
    if (!Double.isFinite(raw) || raw < 0.0) {
      throw new IllegalArgumentException(
          "Invalid SDB enhance success rate for level " + level + ": " + raw);
    }
    if (raw == 0.0) {
      return 0;
    }
    double scaled = raw <= 1.0 ? raw * 10000.0 : raw;
    if (scaled >= 10000.0) {
      return 10000;
    }
    return Math.clamp((int) Math.round(scaled), 1, 10000);
  }

  private static String findRateColumn(Connection connection, String table) throws SQLException {
    if (TradeModels.columnExists(connection, table, "SuccessRate")) {
      return "SuccessRate";
    }
    if (TradeModels.columnExists(connection, table, "SuccessProbability")) {
      return "SuccessProbability";
    }
    return null;
  }
}
