import java.sql.*;

public class DbInspect {
    public static void main(String[] args) throws Exception {
        Class.forName("org.sqlite.JDBC");
        if (args.length != 1) throw new IllegalArgumentException("Usage: DbInspect <existing.sqlite>");
        java.nio.file.Path db = java.nio.file.Path.of(args[0]).toRealPath();
        if (!java.nio.file.Files.isRegularFile(db)) throw new IllegalArgumentException("Not a regular database");
        String url = "jdbc:sqlite:" + db.toUri().toASCIIString() + "?mode=ro";
        try (Connection c = DriverManager.getConnection(url)) {
            System.out.println("== tables ==");
            int n = 0;
            StringBuilder sb = new StringBuilder();
            try (Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT name FROM sqlite_master WHERE type='table' ORDER BY name")) {
                while (r.next()) { sb.append(r.getString(1)).append(' '); n++; }
            }
            System.out.println("count=" + n);
            System.out.println(sb);
            System.out.println("== accounts ==");
            try (Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT id,login,created_at FROM account ORDER BY id LIMIT 20")) {
                while (r.next()) System.out.println(r.getLong(1) + " | " + r.getString(2) + " | " + r.getString(3));
            } catch (Exception e) { System.out.println("ERR " + e.getMessage()); }
            System.out.println("== characters ==");
            try (Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT id,account_id,slot,name,class_id FROM game_character ORDER BY id LIMIT 20")) {
                while (r.next()) System.out.println(r.getLong(1)+" | acc="+r.getLong(2)+" slot="+r.getInt(3)+" | "+r.getString(4)+" | class="+r.getLong(5));
            } catch (Exception e) { System.out.println("ERR " + e.getMessage()); }
        }
    }
}