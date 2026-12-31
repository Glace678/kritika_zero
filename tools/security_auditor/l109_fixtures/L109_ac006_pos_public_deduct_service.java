// Synthetic L109 fixture: AC-006 positive (public deduction service without positive guard -> CRITICAL)
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

public final class L109_ac006_pos_public_deduct_service {
  public void deductGold(Connection conn, long characterId, long goldCost) throws SQLException {
    String sql = "UPDATE game_character SET gold = gold - ? WHERE id = ? AND gold >= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, goldCost);
      ps.setLong(2, characterId);
      ps.setLong(3, goldCost);
      ps.executeUpdate();
    }
  }
}
