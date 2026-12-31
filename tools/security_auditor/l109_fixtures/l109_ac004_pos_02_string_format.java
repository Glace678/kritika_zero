import java.sql.Statement;

public class L109Ac004Pos02StringFormat {
    public void deleteMember(Statement stmt, String memberId) throws Exception {
        String sql = String.format("DELETE FROM guild_members WHERE member_id = '%s'", memberId);
        stmt.executeUpdate(sql);
    }
}
