// 【模块职责】确认家园实际库存奖励只增一份；忽略、改写或缺少库存时原事务回滚。
// 【上下游】正常 Phase9Endgame 播种及收获业务，独立 SQLite 角色与临时目录。
// 【不变量】种子20金、成熟35金及2精华/1物品保持原值；不误增装备、异页签或其他角色。
// 【复核】覆盖多槽、普通新建、写入失败及恢复后唯一领取。
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase9Endgame;

public final class Phase9HomesteadInventoryRegression {
  private static final String PLANT = "Plant_Drogon_Egg";
  private static final String REWARD = "Plant_Harvest_" + PLANT;
  private Phase9HomesteadInventoryRegression() {}

  private static final class Time extends Clock {
    private long seconds = 1_720_000_000;
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }
    public Instant instant() {
      return Instant.ofEpochSecond(seconds);
    }
    void advance() {
      seconds += 600;
    }
  }

  public static void main(String[] args) throws Exception {
    run(args[0]);
  }

  public static void runAll() throws Exception {
    for (String mode : List.of("double", "ignored_insert", "rewritten_insert",
        "rewritten_stack", "ignored_stack", "missing_table", "standalone_ledger")) {
      run(mode);
    }
  }

  private static void run(String mode) throws Exception {
    Path root = Files.createTempDirectory("p9-homestead-inventory-");
    Properties properties = new Properties();
    properties.setProperty("singleplayer.rebalance.enabled", "true");
    try (var db = new Database(root.resolve("inventory.db").toString(), SoloBalance.from(properties))) {
      Phase9EndgameAndWaterRegression.prepare(root, db);
      var clock = new Time();
      if (mode.equals("standalone_ledger")) {
        standaloneLedger(root, clock);
        System.out.println("PASS ordinary homestead inventory " + mode);
        return;
      }
      var game = new Phase9Endgame(db, 1, root.toString(), clock);
      game.sow(PLANT);
      clock.advance();
      switch (mode) {
        case "double" -> multiple(db, game);
        case "ignored_insert", "rewritten_insert" -> insertFault(db, game, mode);
        case "rewritten_stack", "ignored_stack" -> stackFault(db, game, mode);
        case "missing_table" -> absent(db, game);
        default -> throw new IllegalArgumentException(mode);
      }
      System.out.println("PASS ordinary homestead inventory " + mode);
    }
  }

  private static void multiple(Database db, Phase9Endgame game) throws Exception {
    fullInventory(db);
    seedStack(db, 1, 1, 2, 3, 0);
    seedStack(db, 2, 1, 3, 3, 0);
    seedStack(db, 3, 1, 4, 3, 1);
    seedStack(db, 4, 1, 5, 1, 0);
    seedStack(db, 5, 2, 9, 3, 0);
    game.harvest(0);
    require(garden(db, game).equals("0/5015/2/1"), "original harvest ledger");
    String actual = stacks(db);
    require(actual.equals("3,3,4,5,9"), "ordinary homestead double: " + actual);
  }

  private static void insertFault(Database db, Phase9Endgame game, String mode) throws Exception {
    String fault = mode.equals("ignored_insert")
        ? "BEFORE INSERT ON character_inventory WHEN NEW.item_id='" + REWARD + "' "
            + "BEGIN SELECT RAISE(IGNORE); END"
        : "AFTER INSERT ON character_inventory WHEN NEW.item_id='" + REWARD + "' "
            + "BEGIN UPDATE character_inventory SET stack_count=0 WHERE rowid=NEW.rowid; END";
    sql(db, "CREATE TRIGGER ordinary_inventory_fault " + fault);
    reject(game, () -> garden(db, game) + "/" + total(db), mode, "1/4980/0/0/0");
    sql(db, "DROP TRIGGER ordinary_inventory_fault");
    game.harvest(0);
    require((garden(db, game) + "/" + total(db)).equals("0/5015/2/1/1"), "ordinary new reward");
  }

  private static void stackFault(Database db, Phase9Endgame game, String mode) throws Exception {
    fullInventory(db);
    seedStack(db, 1, 1, 2, 3, 0);
    String fault = mode.equals("rewritten_stack")
        ? "AFTER UPDATE OF stack_count ON character_inventory WHEN NEW.id=1 "
            + "BEGIN UPDATE character_inventory SET stack_count=OLD.stack_count WHERE id=1; END"
        : "BEFORE UPDATE OF stack_count ON character_inventory WHEN NEW.id=1 BEGIN SELECT RAISE(IGNORE); END";
    sql(db, "CREATE TRIGGER ordinary_inventory_fault " + fault);
    reject(game, () -> garden(db, game) + "/" + stacks(db), mode, "1/4980/0/0/2");
    sql(db, "DROP TRIGGER ordinary_inventory_fault");
    game.harvest(0);
    require((garden(db, game) + "/" + stacks(db)).equals("0/5015/2/1/3"), "ordinary stack retry");
  }

  private static void standaloneLedger(Path root, Time clock) throws Exception {
    try (var ledger = new Database(root.resolve("standalone.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      Phase9Endgame.install(ledger);
      sql(ledger, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER)",
          "INSERT INTO game_character VALUES(1,5000)");
      var game = new Phase9Endgame(ledger, 1, root.toString(), clock);
      game.sow(PLANT);
      clock.advance();
      game.harvest(0);
      require(garden(ledger, game).equals("0/5015/2/1"), "standalone ledger-only harvest");
    }
  }

  private static void absent(Database db, Phase9Endgame game) throws Exception {
    sql(db, "ALTER TABLE character_inventory RENAME TO private_initial_inventory");
    reject(game, () -> garden(db, game), "missing_table", "1/4980/0/0");
    sql(db, "ALTER TABLE private_initial_inventory RENAME TO character_inventory");
    game.harvest(0);
    require((garden(db, game) + "/" + total(db)).equals("0/5015/2/1/1"), "recovered original reward");
  }

  private static void fullInventory(Database db) throws SQLException {
    sql(db, "ALTER TABLE character_inventory RENAME TO private_initial_inventory",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
            + "item_id TEXT NOT NULL,grade TEXT DEFAULT 'LOW',stack_count INTEGER DEFAULT 1,"
            + "equipped INTEGER DEFAULT 0,tab INTEGER DEFAULT 0)");
  }

  private static void seedStack(Database db, int id, int owner, int qty, int tab, int equipped)
      throws SQLException {
    String insert = "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
        + "item_id,stack_count,tab,equipped) VALUES(%d,%d,%d,%d,%d,'%s',%d,%d,%d)";
    sql(db, insert.formatted(id, owner, 0x5362 + tab * 64 + id, id, id, REWARD, qty, tab, equipped));
  }

  private static String garden(Database db, Phase9Endgame game) throws Exception {
    long plants = count(db, "SELECT count(*) FROM p9_garden WHERE owner=1");
    long gold = count(db, "SELECT gold FROM game_character WHERE id=1");
    return "%d/%d/%d/%d".formatted(plants, gold, game.count("P9_Essence"), game.count(REWARD));
  }

  private static long total(Database db) throws SQLException {
    return count(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE item_id='" + REWARD + "'");
  }

  private static String stacks(Database db) throws SQLException {
    try (var connection = db.open();
        var sql = connection.createStatement();
        var row = sql.executeQuery("SELECT group_concat(stack_count,',') FROM "
            + "(SELECT stack_count FROM character_inventory ORDER BY id)")) {
      require(row.next(), "missing isolated inventory rows");
      return row.getString(1);
    }
  }

  private interface State { String read() throws Exception; }

  private static void reject(Phase9Endgame game, State state, String mode, String expected) throws Exception {
    boolean refused = false;
    try {
      game.harvest(0);
    } catch (SQLException failure) {
      refused = true;
    }
    String observed = state.read();
    require(refused && observed.equals(expected), "ordinary homestead " + mode + ": " + observed);
  }

  private static long count(Database db, String query) throws SQLException {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var row = statement.executeQuery(query)) {
      require(row.next(), "missing isolated garden count");
      return row.getLong(1);
    }
  }

  private static void sql(Database db, String... statements) throws SQLException {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      for (String command : statements) {
        statement.execute(command);
      }
    }
  }

  private static void require(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }
}
