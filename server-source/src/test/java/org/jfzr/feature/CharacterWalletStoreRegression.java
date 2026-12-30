// 【职责】通过本地合成 SQLite 夹具验证 CharacterWalletStore 钱包读取成功、空行与失败传播。
// 【上下游】FeatureDb 与 CharacterWalletStore 钱包查询入口；仅使用临时目录 SQLite，不接触正式存档。
// 【线程模型与不变量】正常角色返回真实余额，缺失角色/账号返回 0，gold 与非缺列 boundCashPoint 异常抛出 IllegalStateException，仅缺 bound_cash_point 列保留旧库 0 回退。
// 【复核】验证正常金币与绑定点券、缺失记录、缺表/缺列/关闭库 SQL 失败与 boundCashPoint 旧库兼容路径。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;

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
    System.out.println("PASS CharacterWalletStore gold failure propagation and legacy boundCashPoint fallback");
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

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
