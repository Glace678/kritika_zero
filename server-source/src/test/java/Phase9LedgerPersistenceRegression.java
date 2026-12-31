// 【模块职责】验证普通家园播种/收获与离线材料兑现的余额和实际写入同事务。
// 【上下游】通过真实 Phase9Endgame 公共业务方法，仅使用独立新 SQLite 合成角色。
// 【不变量】高级默认种子费20、收获35金/2精华/1物品；兑现严格一份材料换一物。
// 【复核】实际写入被忽略或改回时不消费植物、不产生额外物品；自然重试仍为原价格。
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

public final class Phase9LedgerPersistenceRegression {
  private static final String PLANT = "Plant_Drogon_Egg";
  private static final String REWARD = "Plant_Harvest_" + PLANT;
  private static final String TRADE = "Material_A";
  private Phase9LedgerPersistenceRegression() {}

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
    for (String mode : List.of("sow_gold", "harvest_ignore", "harvest_rewrite", "redeem_rewrite")) {
      run(mode);
    }
  }

  private static void run(String mode) throws Exception {
    Path root = Files.createTempDirectory("p9-ledger-owned-");
    Properties properties = new Properties();
    properties.setProperty("singleplayer.rebalance.enabled", "true");
    try (var db = new Database(root.resolve("ledger.db").toString(), SoloBalance.from(properties))) {
      Phase9EndgameAndWaterRegression.prepare(root, db);
      var clock = new Time();
      var game = new Phase9Endgame(db, 1, root.toString(), clock);
      if (mode.equals("sow_gold")) {
        sow(db, game);
      } else if (mode.equals("redeem_rewrite")) {
        redeem(db, game);
      } else {
        harvest(db, game, clock, mode);
      }
      System.out.println("PASS ordinary ledger persistence " + mode);
    }
  }

  private static void sow(Database db, Phase9Endgame game) throws Exception {
    sql(db, "CREATE TRIGGER ordinary_ledger_fault AFTER UPDATE OF gold ON game_character WHEN NEW.id=1 "
        + "BEGIN UPDATE game_character SET gold=OLD.gold WHERE id=1; END");
    reject(() -> game.sow(PLANT), () -> gardenState(db, game), "sow_gold", "0/5000/0/0/0");
    sql(db, "DROP TRIGGER ordinary_ledger_fault");
    game.sow(PLANT);
    require(gardenState(db, game).equals("1/4980/0/0/0"), "original seed price");
  }

  private static void harvest(Database db, Phase9Endgame game, Time clock, String mode) throws Exception {
    game.sow(PLANT);
    clock.advance();
    String condition = " ON p9_goods WHEN NEW.owner=1 AND NEW.item='" + REWARD + "' ";
    String fault = mode.equals("harvest_ignore")
        ? "BEFORE INSERT" + condition + "BEGIN SELECT RAISE(IGNORE); END"
        : "AFTER INSERT" + condition + "BEGIN UPDATE p9_goods SET n=0 WHERE owner=1 AND item='" + REWARD + "'; END";
    sql(db, "CREATE TRIGGER ordinary_ledger_fault " + fault);
    reject(() -> game.harvest(0), () -> gardenState(db, game), mode, "1/4980/0/0/0");
    sql(db, "DROP TRIGGER ordinary_ledger_fault");
    game.harvest(0);
    require(gardenState(db, game).equals("0/5015/2/1/1"), "original harvest reward");
  }

  private static void redeem(Database db, Phase9Endgame game) throws Exception {
    seedRedeem(db);
    sql(db, "CREATE TRIGGER ordinary_ledger_fault AFTER UPDATE ON p9_goods WHEN NEW.owner=1 AND NEW.item='Material_A' "
        + "BEGIN UPDATE p9_goods SET n=OLD.n WHERE owner=1 AND item='Material_A'; END");
    reject(() -> game.redeem(TRADE, 1), () -> redeemState(db, game), "redeem_rewrite", "5/0");
    sql(db, "DROP TRIGGER ordinary_ledger_fault");
    game.redeem(TRADE, 1);
    require(redeemState(db, game).equals("4/1"), "original one material/one inventory trade");
  }

  private static void seedRedeem(Database db) throws SQLException {
    // This new fixture starts with the older minimal Phase9 schema. Keep that private table
    // and install the normal inventory fields consumed by RewardInventory in a fresh table.
    sql(db, "ALTER TABLE character_inventory RENAME TO private_initial_inventory",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
            + "item_serial_hi INTEGER DEFAULT 0,"
            + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',"
            + "durability REAL DEFAULT 100,"
            + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,tab INTEGER DEFAULT 0,option_choice TEXT)",
        "ALTER TABLE ItemInfo ADD COLUMN InventoryTab TEXT",
        "ALTER TABLE ItemInfo ADD COLUMN MaxStackCount INTEGER",
        "ALTER TABLE ItemInfo ADD COLUMN MaxPossessionLimit INTEGER",
        "ALTER TABLE ItemInfo ADD COLUMN Grade TEXT",
        "ALTER TABLE ItemInfo ADD COLUMN EquipInfo_MaxDurability REAL",
        "UPDATE ItemInfo SET InventoryTab='MATERIAL_TAB',MaxStackCount=100,MaxPossessionLimit=0,Grade='LOW',"
            + "EquipInfo_MaxDurability=100 WHERE Id='Material_A'",
        "CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,"
            + "code TEXT NOT NULL,name_cn TEXT NOT NULL,evidence TEXT)",
        "INSERT OR IGNORE INTO inventory_tab_map(code,tab_value,scope,name_cn,evidence) "
            + "VALUES('MATERIAL_TAB',3,'ROLE','fixture material','isolated test')",
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)",
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)",
        "INSERT INTO InventoryExtendLevelInfo VALUES(0,24,0,'GeneralInfo_CN.xml'),(5,32,0,'GeneralInfo_CN.xml'),"
            + "(10,40,0,'GeneralInfo_CN.xml'),(15,48,0,'GeneralInfo_CN.xml'),"
            + "(0,56,1,'GeneralInfo_CN.xml'),(0,64,2,'GeneralInfo_CN.xml')",
        "INSERT INTO p9_goods VALUES(1,'Material_A',5)");
  }

  private static String gardenState(Database db, Phase9Endgame game) throws Exception {
    long plants = count(db, "SELECT count(*) FROM p9_garden WHERE owner=1");
    long gold = count(db, "SELECT gold FROM game_character WHERE id=1");
    long inventory = count(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id='" + REWARD + "'");
    return "%d/%d/%d/%d/%d".formatted(plants, gold, game.count("P9_Essence"), game.count(REWARD), inventory);
  }

  private static String redeemState(Database db, Phase9Endgame game) throws Exception {
    long inventory = count(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id='Material_A'");
    return "%d/%d".formatted(game.count(TRADE), inventory);
  }

  private interface Action { void run() throws Exception; }
  private interface State { String read() throws Exception; }

  private static void reject(Action action, State state, String mode, String expected) throws Exception {
    boolean refused = false;
    try {
      action.run();
    } catch (SQLException failure) {
      refused = true;
    }
    String observed = state.read();
    if (!refused || !observed.equals(expected)) {
      throw new AssertionError("ordinary ledger write not atomic " + mode + ": " + observed);
    }
  }

  private static long count(Database db, String statement) throws SQLException {
    try (var connection = db.open();
        var sql = connection.createStatement();
        var row = sql.executeQuery(statement)) {
      require(row.next(), "missing isolated ledger row");
      return row.getLong(1);
    }
  }

  private static void sql(Database db, String... statements) throws SQLException {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      for (String statement : statements) {
        sql.execute(statement);
      }
    }
  }

  private static void require(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }
}
