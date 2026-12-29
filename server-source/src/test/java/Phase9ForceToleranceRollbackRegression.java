// 【模块职责】验证普通力量容忍强化在 SQLite 写入未生效时全事务回退。
// 【上下游】Phase9Endgame 的公开普通业务入口；仅使用新隔离的合成账号和材料。
// 【不变量】原材料价格、原等级上限和原普通成功路径不变；不运行公开端口或原客户端。
// 【复核】等级更新被忽略/改回、材料扣减被改回，随后自然重试并检查5级价格边界。
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.protocol.OpcodeHash;

public final class Phase9ForceToleranceRollbackRegression {
  private Phase9ForceToleranceRollbackRegression() {}

  public static void main(String[] args) throws Exception {
    run(args[0]);
  }

  public static void runAll() throws Exception {
    for (String mode : List.of("ignored_level", "rewritten_level", "rewritten_material")) {
      run(mode);
    }
  }

  private static void run(String mode) throws Exception {
    Path root = Files.createTempDirectory("p9-force-tolerance-owned-");
    Properties properties = new Properties();
    properties.setProperty("singleplayer.rebalance.enabled", "true");
    try (var db = new Database(root.resolve("force.db").toString(), SoloBalance.from(properties))) {
      Phase9EndgameAndWaterRegression.prepare(root, db);
      var game = new Phase9Endgame(db, 1, root.toString(), Clock.systemUTC());
      int force = (int) OpcodeHash.hash("Force01");
      game.unlock(force);
      game.activate(force, 0);
      try (Connection connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("INSERT INTO p9_goods VALUES(1,'P9_Essence',50)");
        sql.execute("INSERT INTO p9_tolerance VALUES(1,0,4)");
        sql.execute(fault(mode));
      }
      boolean refused = false;
      try {
        game.enhance(0);
      } catch (SQLException failed) {
        refused = true;
      }
      long level = level(db);
      long essence = game.count("P9_Essence");
      if (!refused || level != 4 || essence != 50) {
        throw new AssertionError("unpersisted ordinary enhancement reported success: "
            + mode + " level=" + level + " materials=" + essence);
      }
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DROP TRIGGER ordinary_force_write_fault");
      }
      require(game.enhance(0) == 5 && level(db) == 5 && game.count("P9_Essence") == 49, "original level 5 cost");
      require(game.enhance(0) == 6 && level(db) == 6 && game.count("P9_Essence") == 47, "original level 6 cost");
      System.out.println("PASS ordinary force tolerance atomic " + mode);
    }
  }

  private static String fault(String mode) {
    String body = switch (mode) {
      case "ignored_level" -> "BEFORE UPDATE ON p9_tolerance WHEN OLD.owner=1 AND OLD.k=0 "
          + "BEGIN SELECT RAISE(IGNORE); END";
      case "rewritten_level" -> "AFTER UPDATE ON p9_tolerance WHEN NEW.owner=1 AND NEW.k=0 "
          + "BEGIN UPDATE p9_tolerance SET lvl=OLD.lvl WHERE owner=1 AND k=0; END";
      case "rewritten_material" -> "AFTER UPDATE ON p9_goods WHEN NEW.owner=1 AND NEW.item='P9_Essence' "
          + "BEGIN UPDATE p9_goods SET n=OLD.n WHERE owner=1 AND item='P9_Essence'; END";
      default -> throw new IllegalArgumentException(mode);
    };
    return "CREATE TRIGGER ordinary_force_write_fault " + body;
  }

  private static long level(Database db) throws SQLException {
    try (var connection = db.open();
        var sql = connection.createStatement();
        var row = sql.executeQuery("SELECT lvl FROM p9_tolerance WHERE owner=1 AND k=0")) {
      require(row.next(), "missing tolerance fixture");
      return row.getLong(1);
    }
  }

  private static void require(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }
}
