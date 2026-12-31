// Synthetic L109 fixture: AC-001 positive (uncapped SQL currency addition)
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

public final class L109_ac001_pos_uncapped_sql_gold {
  public void creditRewardGold(Connection conn, long characterId, long goldDelta) throws SQLException {
    String sql = "UPDATE game_character SET gold = gold + ? WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, goldDelta);
      ps.setLong(2, characterId);
      ps.executeUpdate();
    }
  }
}
