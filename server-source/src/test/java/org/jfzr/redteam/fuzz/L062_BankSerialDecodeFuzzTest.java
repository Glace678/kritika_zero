/* 【模块职责】L062-R2-1 银行 64 位序列号解码防线胶囊实弹 SQLite 回归测试与基线对照套件。
 * 【上游入口与下游输出】直接驱动隔离 SQLite、BankService.putItem 与 L062_BankSerialDecodeGuard，核对丢名/跨物品窃名基线与防线精确解码。
 * 【线程模型与不变量】单线程独立临时目录运行，结束时自动清理；验证 64 位合成等价、列重叠快速失败、旧表兼容及 p12_equipment_given_name 零串读。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行本类，确认 4 类核心断言 100% 通过且无残留临时文件。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.economy.BankService;
import org.jfzr.redteam.guards.L062_BankSerialDecodeGuard;

public final class L062_BankSerialDecodeFuzzTest {
  private static final long ACCOUNT_ID = 7001L;
  private static final long CHAR_ID = 9001L;
  private static final int PERSONAL_BANK = 0;
  private static final int BAG_TAB = 0;
  private static final long SERIAL_NAMED = 50001L;
  private static final long SERIAL_BOUND_UNNAMED = 50002L;
  private static final long SERIAL_HIGH_64 = (1L << 32) | 50001L;
  private static int passed = 0;

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private L062_BankSerialDecodeFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l062-bank-serial-decode-");
    try {
      testCompose64BitSerialEquivalence();
      testOverlappingAndBoundColumnIndexFastFail(workDir.resolve("col-guard.db"));
      testBankPutBaselineVsGuardContrast(workDir.resolve("bank-replay.db"));
      testLegacySchemaWithoutSerialHi(workDir.resolve("legacy-schema.db"));
      testGivenNameExact64BitPrimaryKeyIsolation(workDir.resolve("given-name-64bit.db"));
      System.out.println("L062_BankSerialDecodeFuzzTest PASS: assertions=" + passed);
    } finally {
      deleteTree(workDir);
    }
  }

  private static void testCompose64BitSerialEquivalence() {
    check(L062_BankSerialDecodeGuard.compose64BitSerial(0, 0) == 0L, "compose(0, 0) == 0L");
    check(
        L062_BankSerialDecodeGuard.compose64BitSerial(50001, 0) == SERIAL_NAMED,
        "compose(50001, 0) == 50001L");
    check(
        L062_BankSerialDecodeGuard.compose64BitSerial(50002, 0) == SERIAL_BOUND_UNNAMED,
        "compose(50002, 0) == 50002L");
    check(
        L062_BankSerialDecodeGuard.compose64BitSerial(50001, 1) == SERIAL_HIGH_64,
        "compose(50001, 1) == (1L << 32) | 50001L");
    check(
        L062_BankSerialDecodeGuard.compose64BitSerial(-1, 0) == 0x00000000FFFFFFFFL,
        "compose(-1, 0) must not sign-extend into high 32 bits");
    check(
        L062_BankSerialDecodeGuard.compose64BitSerial(Integer.MIN_VALUE, 0) == 0x0000000080000000L,
        "compose(MIN_VALUE, 0) must preserve unsigned low 32 bits");
    check(
        L062_BankSerialDecodeGuard.compose64BitSerial(-1, 1) == 0x00000001FFFFFFFFL,
        "compose(-1, 1) == 0x00000001FFFFFFFFL");
    long daoEquiv = ((long) 0x9ABCDEF0 & 0xFFFFFFFFL) | (((long) 0x12345678) << 32);
    check(
        L062_BankSerialDecodeGuard.compose64BitSerial(0x9ABCDEF0, 0x12345678) == daoEquiv,
        "compose must match InventoryActionDao 64-bit formula");
    System.out.println("PASS [1/4]: 64-bit compose equivalence & unsigned low-32 mask verified");
  }

  private static void testOverlappingAndBoundColumnIndexFastFail(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, true);
        Connection conn = db.open()) {
      insertBagRow(conn, 101L, 0, 1001L, "EQ_SWORD_A", 0, 50001L, 1L);
      String sql =
          "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,"
              + "COALESCE(option_choice,''),COALESCE(enhance_level,0),COALESCE(grade,''),"
              + "COALESCE(durability,0),NULL,COALESCE(is_bound,0),COALESCE(item_serial,0),"
              + "COALESCE(item_serial_hi,0) FROM character_inventory WHERE id=101";
      try (PreparedStatement ps = conn.prepareStatement(sql);
          ResultSet rows = ps.executeQuery()) {
        check(rows.next(), "fixture bag row must exist");
        expectIllegalArg(
            () -> L062_BankSerialDecodeGuard.readBagSlotSerial(rows, 13, 13),
            "overlapping indices 13/13");
        expectIllegalArg(
            () -> L062_BankSerialDecodeGuard.readBagSlotSerial(rows, 14, 14),
            "overlapping indices 14/14");
        expectIllegalArg(
            () -> L062_BankSerialDecodeGuard.readBagSlotSerial(rows, 13, 15),
            "col 13 pointing to is_bound");
        expectIllegalArg(
            () -> L062_BankSerialDecodeGuard.readBagSlotSerial(rows, 13, 13, 15),
            "explicit isBoundColIndex overlap 13/13");
        expectIllegalArg(
            () -> L062_BankSerialDecodeGuard.readBagSlotSerial(rows, 0, 15),
            "non-positive serialColIndex");
        expectIllegalArg(
            () -> L062_BankSerialDecodeGuard.readBagSlotSerial(rows, 14, -1),
            "negative serialHiColIndex");
        expectIllegalArg(
            () -> L062_BankSerialDecodeGuard.readBagSlotSerial(rows, 14, 99),
            "out-of-bounds serialHiColIndex");
        expectIllegalArg(
            () -> L062_BankSerialDecodeGuard.readBagSlotSerial(null, 14, 15),
            "null ResultSet");

        long decoded64 = L062_BankSerialDecodeGuard.readBagSlotSerial(rows, 13, 14, 15);
        check(decoded64 == SERIAL_HIGH_64, "valid 14/15 decode expected " + SERIAL_HIGH_64);
        long decodedLowOnly = L062_BankSerialDecodeGuard.readBagSlotSerial(rows, 14, 0);
        check(decodedLowOnly == SERIAL_NAMED, "valid 14/0 low-only decode expected 50001L");
      }
    }
    System.out.println("PASS [2/4]: overlapping / is_bound column fast-fail assertions verified");
  }

  private static void testBankPutBaselineVsGuardContrast(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, true)) {
      try (Connection conn = db.open()) {
        insertBagRow(conn, 201L, 0, 1001L, "EQ_NAMED_50001", 0, SERIAL_NAMED, 0L);
        insertBagRow(conn, 202L, 1, 1002L, "EQ_BOUND_50002", 1, SERIAL_BOUND_UNNAMED, 0L);
        insertBagRow(conn, 203L, 2, 1003L, "EQ_HIGH64_50001", 0, SERIAL_NAMED, 1L);
        insertGivenName(conn, CHAR_ID, SERIAL_NAMED, "DragonSlayer_50001");
        insertGivenName(conn, CHAR_ID, 1L, "VictimSword_Serial1");
        insertGivenName(conn, CHAR_ID, SERIAL_HIGH_64, "CelestialBlade_Hi1");

        long g1 = L062_BankSerialDecodeGuard.resolveInventoryItemSerial(conn, 201L);
        long g2 = L062_BankSerialDecodeGuard.resolveInventoryItemSerial(conn, 202L);
        long g3 = L062_BankSerialDecodeGuard.resolveInventoryItemSerial(conn, 203L);
        check(g1 == SERIAL_NAMED, "guard resolve(201) expected 50001L, got " + g1);
        check(g2 == SERIAL_BOUND_UNNAMED, "guard resolve(202) expected 50002L, got " + g2);
        check(g3 == SERIAL_HIGH_64, "guard resolve(203) expected (1L<<32)|50001L, got " + g3);
      }

      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_BANK);
      BankService.DepositResult lossRes =
          bank.putItem(CHAR_ID, BAG_TAB, 0, 1, PERSONAL_BANK, 0, 0);
      BankService.DepositResult theftRes =
          bank.putItem(CHAR_ID, BAG_TAB, 1, 1, PERSONAL_BANK, 0, 1);

      try (Connection conn = db.open()) {
        String bankNamedPayload = queryBankGivenNamePayload(conn, lossRes.bankAfter().id());
        String bagNamedRemaining = queryGivenName(conn, CHAR_ID, SERIAL_NAMED);
        boolean confirmedPermanentLoss = bankNamedPayload == null && bagNamedRemaining == null;
        check(
            confirmedPermanentLoss,
            "baseline putItem must reproduce CONFIRMED_PERMANENT_LOSS for 50001L");

        String stolenPayload = queryBankGivenNamePayload(conn, theftRes.bankAfter().id());
        boolean confirmedCrossItemTheft =
            stolenPayload != null && stolenPayload.contains("VictimSword_Serial1");
        check(
            confirmedCrossItemTheft,
            "baseline putItem must reproduce CONFIRMED_CROSS_ITEM_THEFT from serial=1L");

        System.out.printf(
            "PASS [3/4]: SQLite BankService.putItem contrast verified "
                + "(baseline=CONFIRMED_PERMANENT_LOSS+CONFIRMED_CROSS_ITEM_THEFT; "
                + "guard=[50001, 50002, %d])%n",
            SERIAL_HIGH_64);
      }
    }
  }

  private static void testLegacySchemaWithoutSerialHi(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, false);
        Connection conn = db.open()) {
      insertLegacyBagRow(conn, 301L, 0, 1001L, "EQ_LEGACY_POS", 0, 50001L);
      insertLegacyBagRow(conn, 302L, 1, 1002L, "EQ_LEGACY_NEG", 1, -1L);
      long pos = L062_BankSerialDecodeGuard.resolveInventoryItemSerial(conn, 301L);
      long neg = L062_BankSerialDecodeGuard.resolveInventoryItemSerial(conn, CHAR_ID, 302L);
      long missing = L062_BankSerialDecodeGuard.resolveInventoryItemSerial(conn, 9999L);
      check(pos == SERIAL_NAMED, "legacy table pos expected 50001L, got " + pos);
      check(neg == 0xFFFFFFFFL, "legacy table -1 expected 0xFFFFFFFFL, got " + neg);
      check(missing == 0L, "missing instanceId expected 0L, got " + missing);
    }
  }

  private static void testGivenNameExact64BitPrimaryKeyIsolation(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, true);
        Connection conn = db.open()) {
      insertBagRow(conn, 401L, 0, 1001L, "EQ_LOW_50001", 0, SERIAL_NAMED, 0L);
      insertBagRow(conn, 402L, 1, 1002L, "EQ_HIGH_50001", 0, SERIAL_NAMED, 1L);
      insertBagRow(conn, 403L, 2, 1003L, "EQ_BOUND_50002", 1, SERIAL_BOUND_UNNAMED, 0L);
      insertGivenName(conn, CHAR_ID, 1L, "VictimSword_Serial1");
      insertGivenName(conn, CHAR_ID, SERIAL_NAMED, "DragonSlayer_Low32");
      insertGivenName(conn, CHAR_ID, SERIAL_HIGH_64, "DragonSlayer_High64");

      long keyLow = L062_BankSerialDecodeGuard.resolveInventoryItemSerial(conn, CHAR_ID, 401L);
      long keyHigh = L062_BankSerialDecodeGuard.resolveInventoryItemSerial(conn, CHAR_ID, 402L);
      long keyBound = L062_BankSerialDecodeGuard.resolveInventoryItemSerial(conn, CHAR_ID, 403L);

      String hitLow = queryGivenName(conn, CHAR_ID, keyLow);
      String hitHigh = queryGivenName(conn, CHAR_ID, keyHigh);
      String hitBound = queryGivenName(conn, CHAR_ID, keyBound);

      check("DragonSlayer_Low32".equals(hitLow), "low 64-bit key hit mismatch: " + hitLow);
      check("DragonSlayer_High64".equals(hitHigh), "high 64-bit key hit mismatch: " + hitHigh);
      check(hitBound == null, "bound unnamed item must not cross-read serial=1L: " + hitBound);
      System.out.println(
          "PASS [4/4]: p12_equipment_given_name 64-bit primary key isolation verified (0 cross-reads)");
    }
  }

  private static Database openFixtureDb(Path dbPath, boolean withSerialHi) throws Exception {
    Database db = new Database(dbPath.toAbsolutePath().toString());
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, delete_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id,account_id,delete_at) VALUES("
              + CHAR_ID + "," + ACCOUNT_ID + ",NULL)");
      String serialHiCol = withSerialHi ? "item_serial_hi INTEGER DEFAULT 0, " : "";
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, tab INTEGER NOT NULL, "
              + "slot_index INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT NOT NULL, "
              + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
              + "option_choice TEXT DEFAULT '', enhance_level INTEGER DEFAULT 0, "
              + "grade TEXT DEFAULT 'RARE', durability REAL DEFAULT 100.0, "
              + "is_bound INTEGER DEFAULT 0, item_serial INTEGER DEFAULT 0, "
              + serialHiCol + "slot_key TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE p12_equipment_given_name("
              + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
              + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY (character_id, item_serial))");
    }
    return db;
  }

  private static void insertBagRow(
      Connection conn,
      long id,
      int slot,
      long itemRowId,
      String itemId,
      int isBound,
      long serialLow,
      long serialHi)
      throws SQLException {
    String sql =
        "INSERT INTO character_inventory(id,character_id,tab,slot_index,item_row_id,item_id,"
            + "stack_count,equipped,option_choice,enhance_level,grade,durability,is_bound,"
            + "item_serial,item_serial_hi) VALUES(?,?,?,?,?,?,1,0,'',0,'RARE',100.0,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setLong(2, CHAR_ID);
      ps.setInt(3, BAG_TAB);
      ps.setInt(4, slot);
      ps.setLong(5, itemRowId);
      ps.setString(6, itemId);
      ps.setInt(7, isBound);
      ps.setLong(8, serialLow);
      ps.setLong(9, serialHi);
      ps.executeUpdate();
    }
  }

  private static void insertLegacyBagRow(
      Connection conn,
      long id,
      int slot,
      long itemRowId,
      String itemId,
      int isBound,
      long serialLow)
      throws SQLException {
    String sql =
        "INSERT INTO character_inventory(id,character_id,tab,slot_index,item_row_id,item_id,"
            + "stack_count,equipped,option_choice,enhance_level,grade,durability,is_bound,"
            + "item_serial) VALUES(?,?,?,?,?,?,1,0,'',0,'RARE',100.0,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setLong(2, CHAR_ID);
      ps.setInt(3, BAG_TAB);
      ps.setInt(4, slot);
      ps.setLong(5, itemRowId);
      ps.setString(6, itemId);
      ps.setInt(7, isBound);
      ps.setLong(8, serialLow);
      ps.executeUpdate();
    }
  }

  private static void insertGivenName(
      Connection conn, long charId, long itemSerial, String givenName) throws SQLException {
    String sql =
        "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
            + "VALUES(?,?,?,1700000000000)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setLong(2, itemSerial);
      ps.setString(3, givenName);
      ps.executeUpdate();
    }
  }

  private static String queryGivenName(Connection conn, long charId, long itemSerial)
      throws SQLException {
    String sql =
        "SELECT given_name FROM p12_equipment_given_name WHERE character_id=? AND item_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setLong(2, itemSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static String queryBankGivenNamePayload(Connection conn, long bankItemId)
      throws SQLException {
    String sql =
        "SELECT payload_json FROM p8_bank_item_ext_attr "
            + "WHERE bank_item_id=? AND attr_table='p12_equipment_given_name'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, bankItemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void expectIllegalArg(ThrowingAction action, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      passed++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    passed++;
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      var paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
