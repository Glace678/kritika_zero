// Synthetic L109 fixture: AC-005 negative (Double.isFinite, isFiniteVec3, readFiniteF32, ResultSet catalog read)
import java.sql.ResultSet;
import java.sql.SQLException;

public final class L109_ac005_neg_is_finite_and_whitelist {
  interface SessionLike {
    void scenePosition(float[] pos);
  }

  private static boolean isFiniteVec3(float[] pos) {
    return pos != null && pos.length >= 3
        && Float.isFinite(pos[0]) && Float.isFinite(pos[1]) && Float.isFinite(pos[2]);
  }

  public static void safePositionSync(SessionLike session, float[] pos) {
    if (!isFiniteVec3(pos)) {
      return;
    }
    session.scenePosition(pos);
  }

  public long safeParsePrice(String raw) {
    double parsed = Double.parseDouble(raw.trim());
    if (!Double.isFinite(parsed) || parsed < 0.0) {
      throw new IllegalArgumentException("Invalid price");
    }
    return (long) parsed;
  }

  public double readCatalogWeight(ResultSet rs) throws SQLException {
    return rs.getDouble("drop_weight");
  }
}
