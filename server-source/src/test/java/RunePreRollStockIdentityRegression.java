/* 【模块职责】验证符文强化在随机抽签前对装备、强化石、保护卷与幸运石执行统一 StockIdentity 前置校验。
 * 【上游入口与下游输出】通过临时 SQLite 数据库驱动 EnhanceSync.applyWithRunes，核查拒绝异常、零抽签与零落盘。
 * 【线程模型与不变量】每组用例使用独立临时数据库并清理；托管冲突下必成/必败种子均不得改变金币、强化等级与道具数量。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 RuneEnhancement 抽签或校验顺序后运行本回归与 EnhancePolicyTabsEquippedVanillaRegression。
 */

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.game.EnhanceSync;

public final class RunePreRollStockIdentityRegression {
  private static final long INITIAL_GOLD = 5_000_000L;
  private static final long GEAR_SERIAL = 7001L;
  private static final long STONE_SERIAL = 7005L;
  private static final long LUCKY_SERIAL = 7006L;
  private static final long PROTECT_SERIAL = 7007L;

  private static final class CountingFixedRng implements RandomGenerator {
    private final int value;
    private int calls;

    CountingFixedRng(int value) {
      this.value = value;
    }

    int calls() {
      return calls;
    }

    @Override
    public long nextLong() {
      calls++;
      return value;
    }

    @Override
    public int nextInt(int bound) {
      calls++;
      return Math.min(value, bound - 1);
    }

    @Override
    public double nextDouble() {
      calls++;
      return Math.min(value, 9999) / 10000.0;
    }
  }

  private record Snapshot(long gold, long enhLevel, long stones, long luckyRunes, long protectScrolls) {}

  private RunePreRollStockIdentityRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("rune-preroll-identity-");
    try {
      testEscrowedProtectScrollRejectedBeforeRoll(tempDir);
      testEscrowedLuckyRuneRejectedBeforeRoll(tempDir);
      testEscrowedGearAndStoneRejectedBeforeRoll(tempDir);
      testValidProtectScrollSuccessAndFailure(tempDir);
      testLegacySchemaWithoutIdentityColumnsCompatible(tempDir);
      System.out.println("ALL RUNE PRE-ROLL STOCK IDENTITY REGRESSION CHECKS PASSED");
    } finally {
      try (var walk = Files.walk(tempDir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static Snapshot snapshot(Database db) throws Exception {
    return new Snapshot(
        queryLong(db, "SELECT gold FROM game_character WHERE id=1"),
        queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=10"),
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14"),
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15"),
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=16"));
  }

  private static void seedDbWithEscrow(Database db, int initialEnh) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL)");
    exec(db, "CREATE TABLE ItemInfo("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, EquipInfo_EquipPart TEXT,"
        + " EnhanceInfo_Enable TEXT, ItemLevel TEXT)");
    exec(db, "CREATE TABLE character_inventory("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT,"
        + " item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT,"
        + " durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0)");
    exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
    exec(db, "CREATE TABLE economy_auction_escrow(oid INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL)");
    exec(db, "INSERT INTO game_character VALUES(1, " + INITIAL_GOLD + ")");
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(1,'Sword_A','LEGENDARY','MAIN_WEAPON','true','70'),"
        + "(5,'Event_Bind_EnhanceStone','MIDDLE','','','18'),"
        + "(6,'Event_Bind_GoldRune','LEGENDARY','','','49'),"
        + "(7,'Event_Bind_ProtectScroll','RARE','','','40')");
    exec(db, "INSERT INTO character_inventory("
        + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
        + "grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
        + "(10,1,0,0," + GEAR_SERIAL + ",0,'Sword_A',1,'LEGENDARY',100.0,1,0,0," + initialEnh + "),"
        + "(14,1,4,4," + STONE_SERIAL + ",0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,50,0,1,0),"
        + "(15,1,5,5," + LUCKY_SERIAL + ",0,'Event_Bind_GoldRune',6,'LEGENDARY',0.0,10,0,1,0),"
        + "(16,1,6,6," + PROTECT_SERIAL + ",0,'Event_Bind_ProtectScroll',7,'RARE',0.0,10,0,1,0)");
  }

  private static void assertRejectedBeforeRoll(
      Database db,
      Map<Integer, Integer> runes,
      boolean protectFlag,
      int rngValue,
      String label) throws Exception {
    Snapshot before = snapshot(db);
    CountingFixedRng rng = new CountingFixedRng(rngValue);
    boolean rejected = false;
    try {
      EnhanceSync.applyWithRunes(
          db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
          runes, protectFlag, rng, List.of());
    } catch (IllegalArgumentException expected) {
      rejected = true;
    }
    check(rejected, label + ": must throw IllegalArgumentException");
    check(rng.calls() == 0, label + ": RNG must not be invoked before StockIdentity check (calls=" + rng.calls() + ")");
    check(snapshot(db).equals(before), label + ": state must remain unchanged after rejection");
  }

  private static void testEscrowedProtectScrollRejectedBeforeRoll(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("escrow-protect.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedDbWithEscrow(db, 10);
      exec(db, "INSERT INTO economy_auction_escrow(oid, item_uid) VALUES(101, " + PROTECT_SERIAL + ")");
      assertRejectedBeforeRoll(db, Map.of(6, 1), true, 0, "escrowed protect scroll + win seed(0)");
      assertRejectedBeforeRoll(db, Map.of(6, 1), true, 9999, "escrowed protect scroll + lose seed(9999)");
      assertRejectedBeforeRoll(db, Map.of(5, 1, 6, 1), true, 0, "escrowed protect + lucky + win seed(0)");
    }
    System.out.println("PASS [1/5]: escrowed protection scroll rejected pre-roll on win(0) & lose(9999) seeds");
  }

  private static void testEscrowedLuckyRuneRejectedBeforeRoll(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("escrow-lucky.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedDbWithEscrow(db, 10);
      exec(db, "INSERT INTO economy_auction_escrow(oid, item_uid) VALUES(102, " + LUCKY_SERIAL + ")");
      assertRejectedBeforeRoll(db, Map.of(5, 1), false, 0, "escrowed lucky rune + win seed(0)");
      assertRejectedBeforeRoll(db, Map.of(5, 1), false, 9999, "escrowed lucky rune + lose seed(9999)");
    }
    System.out.println("PASS [2/5]: escrowed lucky rune rejected pre-roll on win(0) & lose(9999) seeds");
  }

  private static void testEscrowedGearAndStoneRejectedBeforeRoll(Path tempDir) throws Exception {
    Path gearDbPath = tempDir.resolve("escrow-gear.db");
    try (Database db = new Database(gearDbPath.toString(), SoloBalance.VANILLA)) {
      seedDbWithEscrow(db, 10);
      exec(db, "INSERT INTO economy_auction_escrow(oid, item_uid) VALUES(103, " + GEAR_SERIAL + ")");
      assertRejectedBeforeRoll(db, Map.of(6, 1), true, 0, "escrowed gear + win seed(0)");
    }
    Path stoneDbPath = tempDir.resolve("escrow-stone.db");
    try (Database db = new Database(stoneDbPath.toString(), SoloBalance.VANILLA)) {
      seedDbWithEscrow(db, 10);
      exec(db, "INSERT INTO economy_auction_escrow(oid, item_uid) VALUES(104, " + STONE_SERIAL + ")");
      assertRejectedBeforeRoll(db, Map.of(6, 1), true, 0, "escrowed stone + win seed(0)");
    }
    System.out.println("PASS [3/5]: escrowed target gear and enhance stone rejected pre-roll");
  }

  private static void testValidProtectScrollSuccessAndFailure(Path tempDir) throws Exception {
    Path winPath = tempDir.resolve("valid-protect-win.db");
    try (Database db = new Database(winPath.toString(), SoloBalance.VANILLA)) {
      seedDbWithEscrow(db, 10);
      CountingFixedRng rng = new CountingFixedRng(0);
      var res = EnhanceSync.applyWithRunes(
          db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
          Map.of(6, 1), true, rng, List.of());
      check(rng.calls() == 1, "valid protect win should invoke RNG once");
      check(res.attempt().improved() && res.attempt().level() == 11 && !res.downgraded(),
          "valid protect win upgrades +10 to +11");
      Snapshot after = snapshot(db);
      check(after.enhLevel() == 11 && after.stones() == 49 && after.protectScrolls() == 10
          && after.gold() < INITIAL_GOLD,
          "valid protect win consumes stone & gold, keeps protection scroll intact");
    }

    Path losePath = tempDir.resolve("valid-protect-lose.db");
    try (Database db = new Database(losePath.toString(), SoloBalance.VANILLA)) {
      seedDbWithEscrow(db, 10);
      CountingFixedRng rng = new CountingFixedRng(9999);
      var res = EnhanceSync.applyWithRunes(
          db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
          Map.of(6, 1), true, rng, List.of());
      check(rng.calls() == 1, "valid protect lose should invoke RNG once");
      check(!res.attempt().improved() && res.protectedApplied() && !res.downgraded()
          && res.attempt().level() == 10,
          "valid protect lose keeps +10 without downgrade");
      Snapshot after = snapshot(db);
      check(after.enhLevel() == 10 && after.stones() == 49 && after.protectScrolls() == 9
          && after.gold() < INITIAL_GOLD,
          "valid protect lose consumes stone, gold, and 1 protection scroll");
    }
    System.out.println("PASS [4/5]: valid protection scroll win/lose semantics preserved");
  }

  private static void testLegacySchemaWithoutIdentityColumnsCompatible(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("legacy-no-serial.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL)");
      exec(db, "CREATE TABLE ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, EquipInfo_EquipPart TEXT,"
          + " EnhanceInfo_Enable TEXT, ItemLevel TEXT)");
      exec(db, "CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_index INT,"
          + " item_id TEXT, item_row_id INT, grade TEXT, durability REAL,"
          + " stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0)");
      exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
      exec(db, "INSERT INTO game_character VALUES(1, " + INITIAL_GOLD + ")");
      exec(db, "INSERT INTO ItemInfo VALUES"
          + "(1,'Sword_A','LEGENDARY','MAIN_WEAPON','true','70'),"
          + "(5,'Event_Bind_EnhanceStone','MIDDLE','','','18'),"
          + "(7,'Event_Bind_ProtectScroll','RARE','','','40')");
      exec(db, "INSERT INTO character_inventory("
          + "id,character_id,slot_index,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
          + "(10,1,0,'Sword_A',1,'LEGENDARY',100.0,1,0,0,10),"
          + "(14,1,4,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,50,0,1,0),"
          + "(16,1,6,'Event_Bind_ProtectScroll',7,'RARE',0.0,10,0,1,0)");
      try (Connection conn = db.open()) {
        check(!StockIdentity.hasIdentityColumns(conn), "legacy fixture must not have identity columns");
      }
      var res = EnhanceSync.applyWithRunes(
          db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
          Map.of(6, 1), true, new CountingFixedRng(9999), List.of());
      check(!res.attempt().improved() && res.protectedApplied() && !res.downgraded()
          && queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=10") == 10
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=16") == 9,
          "legacy schema without item_serial must continue working");
    }
    System.out.println("PASS [5/5]: legacy schema without item_serial remains compatible");
  }
}
