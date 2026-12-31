import java.sql.Connection;
import java.sql.PreparedStatement;

public class L109Ac004Neg01PreparedStmt {
    public void findAccountSafe(Connection conn, String username) throws Exception {
        PreparedStatement ps = conn.prepareStatement("SELECT id, gold FROM accounts WHERE username = ?");
        ps.setString(1, username);
        ps.executeQuery();
    }
}
