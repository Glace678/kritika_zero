import java.sql.Statement;

public class L109Ac004Pos01StmtConcat {
    public void findAccount(Statement stmt, String username) throws Exception {
        stmt.executeQuery("SELECT id, gold FROM accounts WHERE username = '" + username + "'");
    }
}
