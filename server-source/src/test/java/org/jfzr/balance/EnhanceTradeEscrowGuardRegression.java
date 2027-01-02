/* 【模块职责】回归验证 EnhanceService.assertNoActiveTradeEscrow 复用 EscrowGuard 拦截全部活跃交易态。
 * 【上游入口与下游输出】独立临时 SQLite 库驱动 EnhanceService、RuneEnhancement 与 EnhanceSync(0xE61E)。
 * 【线程模型与不变量】单线程隔离临时库执行；活跃态必须零变更拒绝，终态与非交易托管必须零误杀放行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更强化托管校验或 EscrowGuard 交易态语义后运行本回归。
 */

package org.jfzr.balance;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;
import org.jfzr.game.EnhanceSync;

public final class EnhanceTradeEscrowGuardRegression {
  private static final String[] P12_ACTIVE_STATES = {"PENDING", "OPEN", "ESCROW", "LOCKED"};
  private static final String[] P12_TERMINAL_STATES = {"COMMITTED", "CANCELLED", "ABORTED", "ROLLED_BACK"};
  private static final String[] SESSION_ACTIVE_STATES = {"PENDING", "OPEN", "FIRST_CONFIRMED"};

  private static final class FixedRng implements RandomGenerator {
    private final int value;

    FixedRng(int value) {
      this.value = value;
    }

    @Override
    public long nextLong() {
      return value;
    }

    @Override
    public int nextInt(int bound) {
      return Math.min(value, bound - 1);
    }

    @Override
    public double nextDouble() {
      return Math.min(value, 9999) / 10000.0;
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private record CharSnapshot(long gold, long enhLevel, long stones, long runes, long scrolls) {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("enhance-trade-escrow-reg-");
    try {
      testP12TradeEscrowActiveStatesBlockBothPaths(tempDir);
      testTradeSessionsActiveStatesBlockBothPaths(tempDir);
      testMixedTerminalAndActiveP12RowsStillBlock(tempDir);
      testTerminalStatesAndNoTradeAllowEnhancement(tempDir);
      testMinimalSchemaAndNonTradeEscrowAllowEnhancement(tempDir);
      System.out.println("ALL ENHANCE TRADE ESCROW GUARD REGRESSION CHECKS PASSED");
    } finally {
      try (var walk = Files.walk(tempDir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void testP12TradeEscrowActiveStatesBlockBothPaths(Path tempDir) throws Exception {
    for (String state : P12_ACTIVE_STATES) {
      Path dbPath = tempDir.resolve("p12-active-" + state + ".db");
      try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
        seedBaseDb(db, 10);
        createP12TradeEscrowTable(db);
        exec(db, "INSERT INTO p12_trade_escrow VALUES('tr-" + state
            + "',1,2,0,100000,0,0,'10','','" + state + "',1000)");
        assertBothPathsBlocked(db, 1, 10, 14, 15, 16, "p12 initiator state=" + state);
        assertBothPathsBlocked(db, 2, 210, 214, 215, 216, "p12 partner state=" + state);
      }
    }
    System.out.println("PASS [1/5]: p12_trade_escrow PENDING/OPEN/ESCROW/LOCKED block bare & rune enhance");
  }

  private static void testTradeSessionsActiveStatesBlockBothPaths(Path tempDir) throws Exception {
    for (String status : SESSION_ACTIVE_STATES) {
      Path dbPath = tempDir.resolve("session-active-" + status + ".db");
      try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
        seedBaseDb(db, 10);
        createTradeSessionsTable(db);
        exec(db, "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,"
            + "first_confirmer_id,version,created_at,updated_at,offer_updated_ms) VALUES"
            + "('ts-" + status + "',1,2,'Partner','" + status + "',1,1,1000,1000,1000)");
        assertBothPathsBlocked(db, 1, 10, 14, 15, 16, "trade_sessions initiator status=" + status);
        assertBothPathsBlocked(db, 2, 210, 214, 215, 216, "trade_sessions partner status=" + status);
      }
    }
    System.out.println("PASS [2/5]: trade_sessions PENDING/OPEN/FIRST_CONFIRMED block bare & rune enhance");
  }

  private static void testMixedTerminalAndActiveP12RowsStillBlock(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("p12-mixed.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseDb(db, 10);
      createP12TradeEscrowTable(db);
      exec(db, "INSERT INTO p12_trade_escrow VALUES"
          + "('tr-old',1,2,0,0,0,0,'','','CANCELLED',900),"
          + "('tr-live',1,2,0,100000,0,0,'10','','ESCROW',1000)");
      assertBothPathsBlocked(db, 1, 10, 14, 15, 16, "mixed CANCELLED + ESCROW");
    }
    System.out.println("PASS [3/5]: mixed CANCELLED + ESCROW rows still block bare & rune enhance");
  }

  private static void testTerminalStatesAndNoTradeAllowEnhancement(Path tempDir) throws Exception {
    for (String state : P12_TERMINAL_STATES) {
      Path dbPath = tempDir.resolve("p12-terminal-" + state + ".db");
      try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
        seedBaseDb(db, 5);
        createP12TradeEscrowTable(db);
        createTradeSessionsTable(db);
        exec(db, "INSERT INTO p12_trade_escrow VALUES('tr-" + state
            + "',1,2,0,0,0,0,'','','" + state + "',1000)");
        exec(db, "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,"
            + "first_confirmer_id,version,created_at,updated_at,offer_updated_ms) VALUES"
            + "('ts-done',1,2,'Partner','COMMITTED',1,2,1000,1000,1000)");
        assertBothPathsSucceed(db, "terminal p12=" + state);
      }
    }

    Path noTradePath = tempDir.resolve("no-trade-records.db");
    try (Database db = new Database(noTradePath.toString(), SoloBalance.VANILLA)) {
      seedBaseDb(db, 5);
      createP12TradeEscrowTable(db);
      createTradeSessionsTable(db);
      assertBothPathsSucceed(db, "no trade records");
    }
    System.out.println("PASS [4/5]: COMMITTED/CANCELLED/ABORTED/ROLLED_BACK & no-trade allow enhancement");
  }

  private static void testMinimalSchemaAndNonTradeEscrowAllowEnhancement(Path tempDir) throws Exception {
    Path minimalPath = tempDir.resolve("minimal-no-trade-tables.db");
    try (Database db = new Database(minimalPath.toString(), SoloBalance.VANILLA)) {
      seedBaseDb(db, 5);
      assertBothPathsSucceed(db, "minimal schema without trade tables");
    }

    Path bankPath = tempDir.resolve("non-trade-bank-escrow.db");
    try (Database db = new Database(bankPath.toString(), SoloBalance.VANILLA)) {
      seedBaseDb(db, 5);
      createP12TradeEscrowTable(db);
      createTradeSessionsTable(db);
      exec(db, "CREATE TABLE p8_bank_account(owner_id INTEGER NOT NULL, category INTEGER NOT NULL, gold INTEGER NOT NULL)");
      exec(db, "INSERT INTO p8_bank_account VALUES(1, 0, 100000), (2, 0, 100000)");
      assertBothPathsSucceed(db, "personal bank gold must not block enhancement");
    }
    System.out.println("PASS [5/5]: minimal schema and non-trade personal bank escrow allow enhancement");
  }

  private static void assertBothPathsBlocked(
      Database db, long charId, long weaponId, long stoneId, long runeId, long scrollId, String label)
      throws Exception {
    CharSnapshot before = snapshot(db, charId, weaponId, stoneId, runeId, scrollId);
    var svc = new EnhanceService(db, new FixedRng(0));
    check(throwsIllegalArgument(() -> svc.apply(charId, 0, 0, 1, 4, EnhanceService.MATERIAL)),
        label + ": bare enhance must throw IllegalArgumentException");
    check(snapshot(db, charId, weaponId, stoneId, runeId, scrollId).equals(before),
        label + ": bare enhance rejection must leave DB untouched");

    check(throwsIllegalArgument(() -> EnhanceSync.applyWithRunes(
        db, charId, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
        Map.of(5, 1, 6, 1), true, new FixedRng(0), List.of())),
        label + ": rune enhance must throw IllegalArgumentException");
    check(snapshot(db, charId, weaponId, stoneId, runeId, scrollId).equals(before),
        label + ": rune enhance rejection must leave DB untouched");
  }

  private static void assertBothPathsSucceed(Database db, String label) throws Exception {
    var bare = new EnhanceService(db, new FixedRng(0))
        .apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
    check(bare.improved() && bare.level() == 6,
        label + ": bare enhance must succeed");
    var rune = EnhanceSync.applyWithRunes(
        db, 2, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
        Map.of(5, 1), false, new FixedRng(0), List.of());
    check(rune.attempt().improved() && rune.attempt().level() == 6,
        label + ": rune enhance must succeed");
  }

  private static CharSnapshot snapshot(
      Database db, long charId, long weaponId, long stoneId, long runeId, long scrollId)
      throws Exception {
    return new CharSnapshot(
        queryLong(db, "SELECT gold FROM game_character WHERE id=" + charId),
        queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=" + weaponId),
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + stoneId),
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + runeId),
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + scrollId));
  }

  private static void seedBaseDb(Database db, int initialEnh) throws Exception {
    exec(db, "CREATE TABLE game_character("
        + "id INTEGER PRIMARY KEY, name TEXT NOT NULL DEFAULT '',"
        + " gold INTEGER NOT NULL, delete_at INTEGER)");
    exec(db, "CREATE TABLE ItemInfo("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT,"
        + " EquipInfo_EquipPart TEXT, EnhanceInfo_Enable TEXT, ItemLevel TEXT)");
    exec(db, "CREATE TABLE character_inventory("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT,"
        + " item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT,"
        + " durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0)");
    exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
    exec(db, "INSERT INTO game_character VALUES(1,'Initiator',5000000,NULL),(2,'Partner',5000000,NULL)");
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(1,'Sword_A','LEGENDARY','MAIN_WEAPON','true','70'),"
        + "(5,'Event_Bind_EnhanceStone','MIDDLE','','','18'),"
        + "(6,'Event_Bind_GoldRune','LEGENDARY','','','49'),"
        + "(7,'Event_Bind_ProtectScroll','RARE','','','40')");
    exec(db, "INSERT INTO character_inventory("
        + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
        + "grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
        + "(10,1,0,0,7001,0,'Sword_A',1,'LEGENDARY',100.0,1,0,0," + initialEnh + "),"
        + "(14,1,4,4,7005,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,50,0,1,0),"
        + "(15,1,5,5,7006,0,'Event_Bind_GoldRune',6,'LEGENDARY',0.0,10,0,1,0),"
        + "(16,1,6,6,7007,0,'Event_Bind_ProtectScroll',7,'RARE',0.0,10,0,1,0),"
        + "(210,2,0,0,7201,0,'Sword_A',1,'LEGENDARY',100.0,1,0,0," + initialEnh + "),"
        + "(214,2,4,4,7205,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,50,0,1,0),"
        + "(215,2,5,5,7206,0,'Event_Bind_GoldRune',6,'LEGENDARY',0.0,10,0,1,0),"
        + "(216,2,6,6,7207,0,'Event_Bind_ProtectScroll',7,'RARE',0.0,10,0,1,0)");
  }

  private static void createP12TradeEscrowTable(Database db) throws Exception {
    exec(db, "CREATE TABLE p12_trade_escrow("
        + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL,"
        + " gold_a INTEGER NOT NULL, gold_b INTEGER NOT NULL, dia_a INTEGER NOT NULL DEFAULT 0,"
        + " dia_b INTEGER NOT NULL DEFAULT 0, items_a TEXT NOT NULL DEFAULT '',"
        + " items_b TEXT NOT NULL DEFAULT '', state TEXT NOT NULL, updated_at INTEGER NOT NULL)");
  }

  private static void createTradeSessionsTable(Database db) throws Exception {
    exec(db, "CREATE TABLE trade_sessions("
        + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL,"
        + " partner_id INTEGER NOT NULL DEFAULT 0, target_name TEXT NOT NULL,"
        + " status TEXT NOT NULL, first_confirmer_id INTEGER NOT NULL DEFAULT 0,"
        + " version INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL,"
        + " updated_at INTEGER NOT NULL, offer_updated_ms INTEGER NOT NULL DEFAULT 0)");
  }

  private static boolean throwsIllegalArgument(ThrowingRunnable action) throws Exception {
    try {
      action.run();
      return false;
    } catch (IllegalArgumentException expected) {
      return true;
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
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
}
