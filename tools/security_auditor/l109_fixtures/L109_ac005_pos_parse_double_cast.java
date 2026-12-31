// Synthetic L109 fixture: AC-005 positive (Double.parseDouble cast to long without isFinite)
public final class L109_ac005_pos_parse_double_cast {
  private static long parseSellPrice(String rawSellPrice) {
    return (long) Double.parseDouble(rawSellPrice.trim());
  }
}
