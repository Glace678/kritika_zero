import java.sql.Statement;

public class L109Ac004Pos03StringBuilderAppend {
    public void resetGold(Statement stmt, String playerId) throws Exception {
        StringBuilder sb = new StringBuilder("UPDATE players SET gold = 0 WHERE id = ");
        sb.append(playerId);
        stmt.executeUpdate(sb.toString());
    }
}
