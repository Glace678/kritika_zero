// Synthetic L109 fixture: AC-006 positive (private helper checking only cost == 0 before SQL subtraction -> MEDIUM)
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

public final class L109_ac006_pos_eq_zero_charge_sql {
  private static void charge(Connection connection, long accountId, int cost) throws SQLException {
    if (cost == 0) {
      return;
    }
    String sql = "UPDATE account_dye_point SET points = points - ? WHERE account_id = ? AND points >= ?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, cost);
      ps.setLong(2, accountId);
      ps.setInt(3, cost);
      ps.executeUpdate();
    }
  }
}
