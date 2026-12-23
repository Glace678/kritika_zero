/* 【职责】用独立临时 XML 与 SQLite 核验普通输入设置导入的一致性。
 * 【上下游】公开导入和原版明文键表，检查数据库的按键、修饰键与来源摘要。
 * 【不变量】替换测试副本不应改变已读入事务的来源；永不改原始输入文件。
 * 【复核】传入空的测试目录及要读取的明文 InputCommand.xml。 */
package org.jfzr.data;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HexFormat;
import org.sqlite.Function;

public final class InputDefaultSourceRegression {
  private static final String FIRST =
      "<commands><item id=\"walk\"><defaultKey value=\"Shift+W\"/>"
          + "<func name=\"walk\" state=\"down\"/></item></commands>";
  private static final String LATER = FIRST.replace("Shift+W", "Ctrl+D");

  private static String sha(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private static void expect(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError(detail);
    }
  }

  private static void verifyStock(Path workspace, Path stock) throws Exception {
    Path root = workspace.resolve("stock");
    Path target = root.resolve("AppleMain/UI2/InputCommand.xml");
    Files.createDirectories(target.getParent());
    Files.copy(stock, target);
    try (Database database = new Database(root.resolve("settings.db").toString())) {
      try (var connection = database.open(); var sql = connection.createStatement()) {
        sql.execute("CREATE TABLE account_protocol_option(account_id INTEGER PRIMARY KEY,"
            + " json_value TEXT,source TEXT,updated_at TEXT)");
      }
      InputCommandMigration.apply(database, root.toString());
      InputCommandMigration.apply(database, root.toString());
      try (var connection = database.open(); var sql = connection.createStatement();
           var rows = sql.executeQuery("SELECT ordinal,binding_id,key_name,command_name,key_state,"
               + "active_state,with_key FROM input_command_default ORDER BY ordinal")) {
        var commands = InputCommandMigration.read(stock);
        for (var binding : commands) {
          expect(rows.next() && rows.getInt(1) == binding.ordinal()
              && binding.id().equals(rows.getString(2)) && binding.key().equals(rows.getString(3))
              && binding.name().equals(rows.getString(4)) && binding.state().equals(rows.getString(5))
              && binding.activeState().equals(rows.getString(6))
              && binding.withKey().equals(rows.getString(7)), "wrong stock key binding");
        }
        expect(!rows.next(), "duplicate input commands after reapplying");
        System.out.println("stock_bindings=" + commands.size());
      }
    }
  }

  private static void replaceAfterFirstRow(Connection connection, Path file) throws Exception {
    Function.create(connection, "advance_fixture", new Function() {
      @Override protected void xFunc() throws SQLException {
        try {
          Files.writeString(file, LATER);
          result(1);
        } catch (java.io.IOException failure) {
          throw new SQLException("could not update the test key map", failure);
        }
      }
    });
    try (var sql = connection.createStatement()) {
      sql.execute("CREATE TEMP TRIGGER replace_test_fixture AFTER INSERT ON input_command_default "
          + "WHEN NEW.ordinal=0 BEGIN SELECT advance_fixture(); END");
    }
  }

  private static void verifySourceChange(Path workspace) throws Exception {
    Path root = workspace.resolve("editable");
    Path file = root.resolve("AppleMain/UI2/InputCommand.xml");
    Files.createDirectories(file.getParent());
    Files.writeString(file, FIRST);
    Path db = workspace.resolve("stock/settings.db");
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db)) {
      connection.setAutoCommit(false);
      try (var sql = connection.createStatement()) {
        sql.executeUpdate("DELETE FROM input_command_default_source");
        sql.executeUpdate("DELETE FROM input_command_default");
      }
      replaceAfterFirstRow(connection, file);
      // Invoke only the regular import inside this transaction so the temporary trigger runs on its connection.
      var importDefaults = InputCommandMigration.class.getDeclaredMethod(
          "importCommandDefaults", String.class, Connection.class);
      importDefaults.setAccessible(true);
      importDefaults.invoke(null, root.toString(), connection);
      expect(Files.readString(file).equals(LATER), "the source change was not exercised");
      try (var sql = connection.createStatement();
           var rows = sql.executeQuery("SELECT key_name,with_key,sha256,command_count "
               + "FROM input_command_default CROSS JOIN input_command_default_source")) {
        expect(rows.next() && "Shift".equals(rows.getString(1)) && "W".equals(rows.getString(2))
            && rows.getInt(4) == 1, "unexpected keys imported");
        expect(sha(FIRST.getBytes(StandardCharsets.UTF_8)).equals(rows.getString(3)),
            "source digest describes a later file instead of the rows actually imported");
        expect(!rows.next(), "duplicate fixture binding");
      }
      connection.rollback();
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Path.of(args[0]);
    Files.createDirectory(dir);
    verifyStock(dir, Path.of(args[1]));
    verifySourceChange(dir);
    System.out.println("PASS stored keys and source digest came from the same immutable input");
  }
}
