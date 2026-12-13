import java.sql.*;

public class DbInspect {
  public static void main(String[] args) throws Exception {
    Class.forName("org.sqlite.JDBC");
    if (args.length != 1) {
      throw new IllegalArgumentException("Usage: DbInspect <existing.sqlite>");
    }

    java.nio.file.Path db = java.nio.file.Path.of(args[0]).toRealPath();
    if (!java.nio.file.Files.isRegularFile(db)) {
      throw new IllegalArgumentException("Not a regular database");
    }

    String url = "jdbc:sqlite:" + db.toUri().toASCIIString() + "?mode=ro";
    try (Connection connection = DriverManager.getConnection(url)) {
      System.out.println("== tables ==");
      int tableCount = 0;
      StringBuilder tableLabels = new StringBuilder();
      try (Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery(
                  "SELECT name FROM sqlite_master WHERE type='table' ORDER BY name")) {
        while (rows.next()) {
          tableLabels.append(rows.getString(1)).append(' ');
          tableCount++;
        }
      }
      System.out.println("count=" + tableCount);
      System.out.println(tableLabels);
      System.out.println("== accounts ==");
      try (Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery(
                  "SELECT id,login,created_at FROM account ORDER BY id LIMIT 20")) {
        while (rows.next()) {
          System.out.println(
              rows.getLong(1) + " | " + rows.getString(2) + " | " + rows.getString(3));
        }

      } catch (Exception failure) {
        System.out.println("ERR " + failure.getMessage());
      }
      System.out.println("== characters ==");
      try (Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery(
                  "SELECT id,account_id,slot,name,class_id FROM game_character ORDER BY id LIMIT 20")) {
        while (rows.next()) {
          System.out.println(
              rows.getLong(1)
                  + " | acc="
                  + rows.getLong(2)
                  + " slot="
                  + rows.getInt(3)
                  + " | "
                  + rows.getString(4)
                  + " | class="
                  + rows.getLong(5));
        }

      } catch (Exception failure) {
        System.out.println("ERR " + failure.getMessage());
      }
    }
  }
}
