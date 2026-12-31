// Synthetic L109 fixture: AC-005 positive (NaN-bypassable range check & Math.max/Math.min penetration)
public final class L109_ac005_pos_nan_bypass_range {
  public double applyScale(double scale) {
    if (scale < 0.0 || scale > 10.0) {
      throw new IllegalArgumentException("Out of range");
    }
    return scale * 100.0;
  }

  public double computeLean(double speedMps, double curvatureInvM) {
    double raw = Math.atan((speedMps * speedMps * curvatureInvM) / 9.80665);
    double maxRad = Math.toRadians(38.0);
    return Math.max(-maxRad, Math.min(maxRad, raw));
  }
}
