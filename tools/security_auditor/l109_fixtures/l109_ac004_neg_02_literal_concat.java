import java.sql.Connection;
import java.sql.PreparedStatement;

public class L109Ac004Neg02LiteralConcat {
    public void querySafe(Connection conn, long accountId) throws Exception {
        /* SELECT * FROM accounts WHERE id = ' + accountId */
        String sql = "SELECT id, gold " + "FROM accounts WHERE id = ?";
        PreparedStatement ps = conn.prepareStatement(sql);
        ps.setLong(1, accountId);
        ps.executeQuery();
    }
}
