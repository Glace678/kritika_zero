package org.jfzr.balance;

/** Symmetric with the small, independently written local client overlay. */
public final class SoloEconomy {
  private SoloEconomy() {}

  static int grade(String grade) {
    return switch (grade == null ? "" : grade.toUpperCase(java.util.Locale.ROOT)) {
      case "MIDDLE" -> 2;
      case "HIGH" -> 3;
      case "RARE", "RARE1", "RARE2", "RARE3" -> 4;
      case "LEGENDARY" -> 5;
      case "MYTH" -> 6;
      case "HEAVEN" -> 7;
      default -> 1;
    };
  }

  public static int sell(int level, String grade, String category) {
    int k =
        switch (category == null ? "" : category.toUpperCase(java.util.Locale.ROOT)) {
          case "COMMON", "CONSUME", "MATERIAL" -> 1;
          case "EQUIPMENT", "WEAPON", "ARMOR", "ACCESSORY" -> 2;
          default -> 0;
        };
    return k * Math.clamp(level, 1, 150) * grade(grade);
  }

  public static int enhanceFee(int level, int enhance) {
    int e = Math.clamp(enhance, 0, 20);
    return 10 + 2 * Math.clamp(level, 1, 150) + 5 * e * e;
  }

  public static int enhanceChance(int level, int misses) {
    return Math.clamp(
        10000 - 420 * Math.clamp(level, 0, 20) + 1000 * Math.clamp(misses, 0, 10), 1800, 10000);
  }
}
