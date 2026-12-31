// Synthetic L109 fixture: AC-005 negative (IEEE-754 negated range guard rejects NaN/Inf)
public final class L109_ac005_neg_ieee754_negated_range {
  public double phaseSupport(double bossHealth, long elapsedSeconds) {
    if (elapsedSeconds < 0 || !(bossHealth >= 0 && bossHealth <= 1)) {
      throw new IllegalArgumentException("Invalid boss health");
    }
    double maxCap = 1.0;
    return Math.max(0.0, Math.min(maxCap, bossHealth));
  }
}
