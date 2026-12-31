// 【职责】验证 DailyReviveStore 表名静态白名单防注入与非法日期 Fail-Closed 每日复活刷新守卫。
// 【上下游】通过隔离临时 SQLite 库调用 FeatureDb.dailyTime/setDailyTime/refreshDailyRevive 验证边界契约。
// 【不变量】仅 account 与 game_character 允许读写 daily_time；空白或非 ISO 日期不得刷新复活石或覆写 revive_daily_date。
// 【复核】覆盖合法/非法表名、SQL 注入负载、非法日期输入序列、当日重复刷新阻断、次日正常刷新与遗留损坏日期恢复。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;

public final class L146DailyReviveStoreHardeningTest {
  private static void expect(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }

  private static void expectIllegalArgument(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      expect(
          expected.getMessage() != null
              && expected.getMessage().startsWith("Unsupported daily_time table: "),
          label + " unexpected message: " + expected.getMessage());
      return;
    }
    throw new AssertionError(label + " should throw IllegalArgumentException");
  }

  private static void seedSchema(Connection connection) throws Exception {
    try (var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, daily_time TEXT)");
      sql.execute(
          """
          CREATE TABLE game_character(
            id INTEGER PRIMARY KEY,
            account_id INTEGER,
            revive_stone INTEGER NOT NULL DEFAULT 0,
            revive_stone_daily INTEGER NOT NULL DEFAULT 0,
            revive_stone_pccafe INTEGER NOT NULL DEFAULT 0,
            revive_daily_date TEXT,
            daily_time TEXT
          )
          """);
      sql.execute("INSERT INTO account(id, daily_time) VALUES(77, '2026-12-27 08:00:00')");
      sql.execute(
          "INSERT INTO game_character(id, account_id, revive_stone, revive_stone_daily,"
              + " revive_stone_pccafe, revive_daily_date, daily_time)"
              + " VALUES(7, 77, 10, 0, 0, '2026-12-27', '2026-12-27 08:00:00')");
      sql.execute(
          "INSERT INTO game_character(id, account_id, revive_stone, revive_stone_daily,"
              + " revive_stone_pccafe, revive_daily_date, daily_time)"
              + " VALUES(8, 77, 5, 0, 0, 'corrupted-legacy-date', '2026-12-26 08:00:00')");
    }
  }

  private static String readReviveDailyDate(Connection connection, long roleId) throws Exception {
    try (var query =
        connection.prepareStatement("SELECT revive_daily_date FROM game_character WHERE id=?")) {
      query.setLong(1, roleId);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static void verifyTableWhitelist(FeatureDb owner) {
    expect(
        "2026-12-27 08:00:00".equals(owner.dailyTime("account", 77)),
        "account dailyTime read mismatch");
    expect(
        "2026-12-27 08:00:00".equals(owner.dailyTime("game_character", 7)),
        "game_character dailyTime read mismatch");

    owner.setDailyTime("account", 77, "2026-12-27 09:30:00");
    owner.setDailyTime("game_character", 7, "2026-12-27 09:45:00");
    expect(
        "2026-12-27 09:30:00".equals(owner.dailyTime("account", 77)),
        "account dailyTime write mismatch");
    expect(
        "2026-12-27 09:45:00".equals(owner.dailyTime("game_character", 7)),
        "game_character dailyTime write mismatch");

    List<String> rejectedTables =
        List.of(
            "",
            "   ",
            "account; DROP TABLE account--",
            "account WHERE 1=1 --",
            "account_vip",
            "ACCOUNT",
            "sqlite_master");

    expectIllegalArgument(() -> owner.dailyTime(null, 77), "dailyTime(null)");
    expectIllegalArgument(
        () -> owner.setDailyTime(null, 77, "2026-12-28 00:00:00"), "setDailyTime(null)");
    for (String badTable : rejectedTables) {
      expectIllegalArgument(() -> owner.dailyTime(badTable, 77), "dailyTime(" + badTable + ")");
      expectIllegalArgument(
          () -> owner.setDailyTime(badTable, 77, "2026-12-28 00:00:00"),
          "setDailyTime(" + badTable + ")");
    }

    expect(
        "2026-12-27 09:30:00".equals(owner.dailyTime("account", 77)),
        "account table must remain intact after rejected payloads");
    expect(
        "2026-12-27 09:45:00".equals(owner.dailyTime("game_character", 7)),
        "game_character table must remain intact after rejected payloads");
  }

  private static void verifyFailClosedDateGuard(Connection connection, FeatureDb owner)
      throws Exception {
    List<String> invalidDays = List.of("", "   ", "invalid", "2026/12/27", "2026-13-40");

    expect(
        owner.refreshDailyRevive(7, 5, null) == 0L,
        "null day must skip refresh and keep 0 daily revive");
    expect(
        "2026-12-27".equals(readReviveDailyDate(connection, 7)),
        "null day must not overwrite revive_daily_date");

    for (String badDay : invalidDays) {
      expect(
          owner.refreshDailyRevive(7, 5, badDay) == 0L,
          "invalid day [" + badDay + "] must skip refresh and keep 0 daily revive");
      expect(
          "2026-12-27".equals(readReviveDailyDate(connection, 7)),
          "invalid day [" + badDay + "] must not overwrite revive_daily_date");
    }

    expect(
        owner.refreshDailyRevive(7, 5, "2026-12-27") == 0L,
        "same valid day after invalid inputs must still skip refresh");
    expect(
        owner.refreshDailyRevive(7, 5, " 2026-12-27 ") == 0L,
        "trimmed same valid day must still skip refresh");
    expect(
        owner.refreshDailyRevive(7, 5, "2026-12-28") == 5L,
        "next valid day must refresh daily revive to new grant");
    expect(
        "2026-12-28".equals(readReviveDailyDate(connection, 7)),
        "next valid day must persist canonical ISO date");
    expect(
        owner.refreshDailyRevive(7, 6, " 2026-12-29 ") == 6L,
        "padded next valid day must refresh daily revive");
    expect(
        "2026-12-29".equals(readReviveDailyDate(connection, 7)),
        "padded next valid day must persist normalized ISO date without whitespace");
  }

  private static void verifyLegacyCorruptedDateRecovery(Connection connection, FeatureDb owner)
      throws Exception {
    expect(
        owner.refreshDailyRevive(8, 3, "invalid") == 0L,
        "invalid day on corrupted legacy row must still fail closed");
    expect(
        "corrupted-legacy-date".equals(readReviveDailyDate(connection, 8)),
        "invalid day must not alter corrupted legacy row");
    expect(
        owner.refreshDailyRevive(8, 3, "2026-12-28") == 3L,
        "valid ISO day must recover corrupted legacy row");
    expect(
        "2026-12-28".equals(readReviveDailyDate(connection, 8)),
        "recovered legacy row must store canonical ISO date");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l146-daily-revive-hardening-");
    Path dbPath = tempDir.resolve("hardening.db");
    try (var database = new Database(dbPath.toString());
        var connection = database.open()) {
      seedSchema(connection);
      var owner = new FeatureDb(database);
      verifyTableWhitelist(owner);
      verifyFailClosedDateGuard(connection, owner);
      verifyLegacyCorruptedDateRecovery(connection, owner);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
    System.out.println(
        "PASS L146DailyReviveStoreHardeningTest: table whitelist and fail-closed date guard");
  }
}
