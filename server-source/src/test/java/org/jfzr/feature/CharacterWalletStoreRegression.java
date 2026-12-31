// 【职责】通过本地合成 SQLite 夹具验证 CharacterWalletStore 钱包读取成功、空行与失败传播。
// 【上下游】FeatureDb 与 CharacterWalletStore 钱包查询入口；仅使用临时目录 SQLite，不接触正式存档。
// 【线程模型与不变量】正常角色返回真实余额，缺失角色/账号返回 0，gold 与非缺列 boundCashPoint 异常抛出 IllegalStateException，仅缺 bound_cash_point 列保留旧库 0 回退。
// 【复核】验证正常金币与绑定点券、缺失记录、缺表/缺列/关闭库 SQL 失败与 boundCashPoint 旧库兼容路径。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

public final class CharacterWalletStoreRegression {
  private CharacterWalletStoreRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = args.length > 0
        ? Files.createDirectories(Path.of(args[0]))
        : Files.createTempDirectory("character-wallet-store-");
    checkNormalAndMissingGold(root.resolve("normal.sqlite"));
    checkMissingTableThrows(root.resolve("missing-table.sqlite"));
    checkMissingGoldColumnThrows(root.resolve("missing-column.sqlite"));
    checkBoundCashLegacyFallback(root.resolve("legacy-bound-cash.sqlite"));
    checkNormalAndMissingBoundCash(root.resolve("normal-bound-cash.sqlite"));
    checkMissingAccountTableBoundCashThrows(root.resolve("missing-account-table.sqlite"));
    checkClosedDatabaseBoundCashThrows(root.resolve("closed-bound-cash.sqlite"));
    checkCharacterDaoMaxSlotsAndNextFreeSlot(root.resolve("character-slots.sqlite"));
    checkRebateClaimExact32BitBoundarySucceeds(root.resolve("rebate-exact-max.sqlite"));
    checkRebateClaimOverflowRejectsAndRollsBack(root.resolve("rebate-overflow.sqlite"));
    checkCreditJournalRejects32BitUpperBound(root.resolve("credit-journal-overflow.sqlite"));
    System.out.println("PASS CharacterWalletStore gold failure propagation, legacy boundCashPoint fallback, and rebate 32-bit overflow guard");
  }

  private static void checkNormalAndMissingGold(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL)");
        sql.execute("INSERT INTO game_character(id, gold) VALUES(101, 5000000123), (102, 0)");
      }
      FeatureDb wallet = new FeatureDb(db);
      require(wallet.gold(101L) == 5_000_000_123L, "existing character gold mismatch");
      require(wallet.gold(102L) == 0L, "zero gold character mismatch");
      require(wallet.gold(999L) == 0L, "missing character should return 0L");
    }
  }

  private static void checkMissingTableThrows(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      FeatureDb wallet = new FeatureDb(db);
      expectGoldFailure(wallet, 404L, "missing game_character table");
    }
  }

  private static void checkMissingGoldColumnThrows(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY)");
        sql.execute("INSERT INTO game_character(id) VALUES(505)");
      }
      FeatureDb wallet = new FeatureDb(db);
      expectGoldFailure(wallet, 505L, "missing gold column");
    }
  }

  private static void checkBoundCashLegacyFallback(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, cash_point INTEGER NOT NULL)");
        sql.execute("INSERT INTO account(id, cash_point) VALUES(7, 320)");
      }
      FeatureDb wallet = new FeatureDb(db);
      require(wallet.cashPoint(7L) == 320, "cashPoint read mismatch");
      require(wallet.cashPoint(8L) == 0, "missing account cashPoint should return 0");
      require(wallet.boundCashPoint(7L) == 0, "legacy schema without bound_cash_point should fall back to 0");
    }
  }

  private static void checkNormalAndMissingBoundCash(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute(
            "CREATE TABLE account(id INTEGER PRIMARY KEY, cash_point INTEGER NOT NULL,"
                + " bound_cash_point INTEGER NOT NULL)");
        sql.execute(
            "INSERT INTO account(id, cash_point, bound_cash_point) VALUES(11, 320, 450), (12, 0, 0)");
      }
      FeatureDb wallet = new FeatureDb(db);
      require(wallet.boundCashPoint(11L) == 450, "existing account boundCashPoint mismatch");
      require(wallet.boundCashPoint(12L) == 0, "zero boundCashPoint account mismatch");
      require(wallet.boundCashPoint(999L) == 0, "missing account boundCashPoint should return 0");
    }
  }

  private static void checkMissingAccountTableBoundCashThrows(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      FeatureDb wallet = new FeatureDb(db);
      expectBoundCashFailure(wallet, 404L, "missing account table");
    }
  }

  private static void checkClosedDatabaseBoundCashThrows(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute(
          "CREATE TABLE account(id INTEGER PRIMARY KEY, cash_point INTEGER NOT NULL,"
              + " bound_cash_point INTEGER NOT NULL)");
      sql.execute("INSERT INTO account(id, cash_point, bound_cash_point) VALUES(77, 100, 50)");
    }
    FeatureDb wallet = new FeatureDb(db);
    db.close();
    expectBoundCashFailure(wallet, 77L, "closed database");
  }

  private static void expectGoldFailure(FeatureDb wallet, long goldId, String scenario) {
    try {
      wallet.gold(goldId);
      throw new AssertionError("expected IllegalStateException for " + scenario);
    } catch (IllegalStateException failure) {
      require(failure.getMessage() != null && failure.getMessage().contains(Long.toString(goldId)),
          "failure message missing goldId for " + scenario + ": " + failure.getMessage());
      require(failure.getCause() instanceof SQLException,
          "failure cause should be SQLException for " + scenario + ": " + failure.getCause());
    }
  }

  private static void expectBoundCashFailure(FeatureDb wallet, long accountId, String scenario) {
    try {
      wallet.boundCashPoint(accountId);
      throw new AssertionError("expected IllegalStateException for " + scenario);
    } catch (IllegalStateException failure) {
      require(
          failure.getMessage() != null && failure.getMessage().contains(Long.toString(accountId)),
          "failure message missing accountId for " + scenario + ": " + failure.getMessage());
      require(failure.getCause() instanceof SQLException,
          "failure cause should be SQLException for " + scenario + ": " + failure.getCause());
    }
  }

  private static void checkCharacterDaoMaxSlotsAndNextFreeSlot(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
        sql.execute(
            "CREATE TABLE game_character("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL, "
                + "name TEXT UNIQUE NOT NULL, class_id INTEGER NOT NULL DEFAULT 1, "
                + "level INTEGER NOT NULL DEFAULT 1, exp INTEGER NOT NULL DEFAULT 0, "
                + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
                + "slot_index INTEGER NOT NULL DEFAULT 0, delete_at TEXT, "
                + "part_head INTEGER NOT NULL DEFAULT 0, part_upper INTEGER NOT NULL DEFAULT 0, "
                + "part_lower INTEGER NOT NULL DEFAULT 0, part_hand INTEGER NOT NULL DEFAULT 0, "
                + "part_foot INTEGER NOT NULL DEFAULT 0, part_face INTEGER NOT NULL DEFAULT 0, "
                + "part_eye INTEGER NOT NULL DEFAULT 0, color_head INTEGER NOT NULL DEFAULT 0, "
                + "color_upper INTEGER NOT NULL DEFAULT 0, color_lower INTEGER NOT NULL DEFAULT 0, "
                + "color_hand INTEGER NOT NULL DEFAULT 0, color_foot INTEGER NOT NULL DEFAULT 0, "
                + "color_face INTEGER NOT NULL DEFAULT 0, color_eye INTEGER NOT NULL DEFAULT 0, "
                + "created_at TEXT DEFAULT CURRENT_TIMESTAMP, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
        sql.execute("INSERT INTO account(id, login) VALUES(1, 'slot_tester')");
      }
      CharacterDao dao = new CharacterDao(db);
      require(
          dao.maxCharacterSlots("slot_tester") == CharacterDao.MAX_ROLE_PER_ACCOUNT,
          "legacy DB without p12_cashshop_entitlement must default to 8 slots");

      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute(
            "CREATE TABLE p12_cashshop_entitlement("
                + "character_id INTEGER NOT NULL, product_key TEXT NOT NULL, "
                + "quantity INTEGER NOT NULL DEFAULT 0, expires_at INTEGER NOT NULL DEFAULT 0, "
                + "updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, product_key))");
        for (int slot = 0; slot < 8; slot++) {
          sql.execute(
              "INSERT INTO game_character(account_id, name, slot_index) VALUES(1, 'Hero"
                  + slot
                  + "', "
                  + slot
                  + ")");
        }
        sql.execute(
            "INSERT INTO game_character(account_id, name, slot_index, delete_at)"
                + " VALUES(1, 'DeletedHero', 9, '2026-01-01T00:00:00Z')");
        // Active character bought 1 slot; soft-deleted character bought 2 slots -> total 3 extra slots (11 max)
        sql.execute(
            "INSERT INTO p12_cashshop_entitlement(character_id, product_key, quantity)"
                + " VALUES(1, 'premium_player_slot', 1), (9, 'premium_player_slot', 2)");
      }
      require(
          dao.maxCharacterSlots("slot_tester") == 11,
          "maxCharacterSlots must sum active and soft-deleted character slot entitlements");
      require(
          dao.nextFreeSlot("slot_tester") == 8,
          "nextFreeSlot must allocate slot index 8 when base 8 slots are full and extra slots exist");

      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute(
            "UPDATE p12_cashshop_entitlement SET quantity = 12"
                + " WHERE character_id = 1 AND product_key = 'premium_player_slot'");
      }
      require(
          dao.maxCharacterSlots("slot_tester") == 16,
          "maxCharacterSlots must be capped at 8 + 8 = 16");
    }
  }

  private static void checkRebateClaimExact32BitBoundarySucceeds(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao stateDao = seedRebateAccountFixture(db, 101L, 1001, 2_147_483_640L);
      insertPendingRebate(db, 1L, 101L, 1001, 7L);

      P12EconomyService.RebateClaimResult result =
          P12EntitlementTransactions.claimPendingRebatesAtomic(stateDao, 1001, 0L);
      require(result.claimed(), "exact Integer.MAX_VALUE rebate claim should succeed");
      require(result.resultCode() == 0, "exact boundary resultCode should be 0");
      require(result.claimedCount() == 1, "exact boundary claimedCount should be 1");
      require(result.claimedPoints() == 7L, "exact boundary claimedPoints should be 7");
      require(result.cashPointAfter() == Integer.MAX_VALUE, "cashPointAfter should equal Integer.MAX_VALUE");

      FeatureDb wallet = new FeatureDb(db);
      AccountDao accountDao = new AccountDao(db);
      require(wallet.cashPoint(101L) == Integer.MAX_VALUE, "CharacterWalletStore.cashPoint should read 2147483647");
      require(accountDao.cashPoint(101L) == Integer.MAX_VALUE, "AccountDao.cashPoint should read 2147483647");
      require(countRows(db, "p12_cashshop_point_ledger", "account_id = 101 AND status = 'CLAIMED'") == 1L,
          "exact boundary ledger row should be CLAIMED");
      require(countRows(db, "p12_cashshop_point_history", "account_id = 101") == 1L,
          "exact boundary claim should insert 1 history row");
      require(countRows(db, "economy_cash_double_entry_journal", "sink_account = 'account:101'") == 2L,
          "exact boundary claim should write 2 unified ledger journal rows");
    }
  }

  private static void checkRebateClaimOverflowRejectsAndRollsBack(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao stateDao = seedRebateAccountFixture(db, 201L, 2001, 2_147_483_640L);
      insertPendingRebate(db, 10L, 201L, 2001, 8L);
      assertRebateOverflowRolledBack(db, stateDao, 201L, 2001, 2_147_483_640L, 1L, "single +1 overflow");

      seedExtraRebateAccount(db, 202L, 2002, 2_147_483_640L);
      insertPendingRebate(db, 11L, 202L, 2002, 4L);
      insertPendingRebate(db, 12L, 202L, 2002, 4L);
      assertRebateOverflowRolledBack(db, stateDao, 202L, 2002, 2_147_483_640L, 2L, "multi-row balance overflow");

      seedExtraRebateAccount(db, 203L, 2003, 0L);
      insertPendingRebate(db, 13L, 203L, 2003, 1_500_000_000L);
      insertPendingRebate(db, 14L, 203L, 2003, 1_000_000_000L);
      assertRebateOverflowRolledBack(db, stateDao, 203L, 2003, 0L, 2L, "multi-row delta > Integer.MAX_VALUE");

      seedExtraRebateAccount(db, 204L, 2004, -10L);
      insertPendingRebate(db, 15L, 204L, 2004, 5L);
      assertRebateOverflowRolledBack(db, stateDao, 204L, 2004, -10L, 1L, "negative existing cash_point");
    }
  }

  private static void assertRebateOverflowRolledBack(
      Database db,
      P12WaveStateDao stateDao,
      long accountId,
      int characterId,
      long expectedCash,
      long expectedPendingRows,
      String scenario)
      throws Exception {
    P12EconomyService.RebateClaimResult result =
        P12EntitlementTransactions.claimPendingRebatesAtomic(stateDao, characterId, 0L);
    require(!result.claimed(), "overflow claim must be rejected for " + scenario);
    require(result.resultCode() == 1, "overflow claim resultCode must be 1 for " + scenario);
    require(result.claimedCount() == 0 && result.claimedPoints() == 0L,
        "overflow claim must report zero claimed rows/points for " + scenario);

    require(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", accountId) == expectedCash,
        "account.cash_point must remain unchanged for " + scenario);
    if (expectedCash >= 0L) {
      FeatureDb wallet = new FeatureDb(db);
      AccountDao accountDao = new AccountDao(db);
      require(wallet.cashPoint(accountId) == (int) expectedCash,
          "CharacterWalletStore.cashPoint mismatch after rollback for " + scenario);
      require(accountDao.cashPoint(accountId) == (int) expectedCash,
          "AccountDao.cashPoint mismatch after rollback for " + scenario);
    }
    require(
        countRows(db, "p12_cashshop_point_ledger", "account_id = " + accountId + " AND status = 'PENDING' AND claimed_at = 0")
            == expectedPendingRows,
        "all rebate rows must remain PENDING after rollback for " + scenario);
    require(countRows(db, "p12_cashshop_point_history", "account_id = " + accountId) == 0L,
        "no claim history should be written after rollback for " + scenario);
    require(countJournalRowsIfTableExists(db, accountId) == 0L,
        "no unified ledger journal should be written after rollback for " + scenario);
  }

  private static void checkCreditJournalRejects32BitUpperBound(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection connection = db.open()) {
      expectCreditJournalOverflow(
          connection, 10L, 0L, (long) Integer.MAX_VALUE + 1L, 0L, "cashAfter > Integer.MAX_VALUE");
      expectCreditJournalOverflow(
          connection, 0L, 10L, 0L, (long) Integer.MAX_VALUE + 1L, "boundAfter > Integer.MAX_VALUE");
    }
  }

  private static void expectCreditJournalOverflow(
      Connection connection,
      long cashAmount,
      long boundAmount,
      long cashAfter,
      long boundAfter,
      String scenario)
      throws SQLException {
    try {
      CashShopStore.recordCashCreditJournalInTx(
          connection,
          P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
          null,
          301L,
          "p12_cashshop_rebate",
          cashAmount,
          boundAmount,
          cashAfter,
          boundAfter);
      throw new AssertionError("expected BusinessRejectionException for " + scenario);
    } catch (BusinessRejectionException rejected) {
      require(
          "Cash balance exceeds 32-bit bound after credit".equals(rejected.getMessage()),
          "unexpected rejection message for " + scenario + ": " + rejected.getMessage());
    }
  }

  private static P12WaveStateDao seedRebateAccountFixture(
      Database db, long accountId, int characterId, long cashPoint) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute(
          "CREATE TABLE account(id INTEGER PRIMARY KEY, cash_point INTEGER NOT NULL DEFAULT 0,"
              + " bound_cash_point INTEGER NOT NULL DEFAULT 0)");
      sql.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
              + " delete_at TEXT)");
    }
    seedExtraRebateAccount(db, accountId, characterId, cashPoint);
    P12WaveStateDao stateDao = new P12WaveStateDao(db);
    P12EntitlementTransactions.ensurePointLedgerSchema(stateDao);
    return stateDao;
  }

  private static void seedExtraRebateAccount(
      Database db, long accountId, int characterId, long cashPoint) throws Exception {
    try (var connection = db.open()) {
      try (PreparedStatement stmt =
          connection.prepareStatement("INSERT INTO account(id, cash_point, bound_cash_point) VALUES(?, ?, 0)")) {
        stmt.setLong(1, accountId);
        stmt.setLong(2, cashPoint);
        stmt.executeUpdate();
      }
      try (PreparedStatement stmt =
          connection.prepareStatement("INSERT INTO game_character(id, account_id, delete_at) VALUES(?, ?, NULL)")) {
        stmt.setInt(1, characterId);
        stmt.setLong(2, accountId);
        stmt.executeUpdate();
      }
    }
  }

  private static void insertPendingRebate(
      Database db, long purchaseLogId, long accountId, int characterId, long rebatePoints)
      throws Exception {
    String sql =
        "INSERT INTO p12_cashshop_point_ledger("
            + "purchase_log_id, account_id, character_id, oid_product, spent_points, rebate_points,"
            + " status, created_at, claimed_at, updated_at)"
            + " VALUES(?, ?, ?, 2001, 1000, ?, 'PENDING', 1700000000000, 0, 1700000000000)";
    try (var connection = db.open(); PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, purchaseLogId);
      stmt.setLong(2, accountId);
      stmt.setInt(3, characterId);
      stmt.setLong(4, rebatePoints);
      stmt.executeUpdate();
    }
  }

  private static long countRows(Database db, String table, String whereClause) throws Exception {
    try (var connection = db.open();
        var stmt = connection.createStatement();
        ResultSet rows = stmt.executeQuery("SELECT COUNT(*) FROM " + table + " WHERE " + whereClause)) {
      return rows.next() ? rows.getLong(1) : 0L;
    }
  }

  private static long countJournalRowsIfTableExists(Database db, long accountId) throws Exception {
    try (var connection = db.open();
        var stmt = connection.createStatement();
        ResultSet rows =
            stmt.executeQuery(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'economy_cash_double_entry_journal'")) {
      if (!rows.next()) {
        return 0L;
      }
    }
    return countRows(db, "economy_cash_double_entry_journal", "sink_account = 'account:" + accountId + "'");
  }

  private static long queryLong(Database db, String sql, long param) throws Exception {
    try (var connection = db.open(); PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, param);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
