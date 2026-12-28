// 【职责】验证 DailyReviveStore 单列查询复用与 SQL 读失败传播契约。
// 【上下游】使用隔离 SQLite 库覆盖 FeatureDb 复活/特权/日切查询与 DailyGrants.accountLevel。
// 【不变量】缺失行返回 0L 或 null 且缺失角色 404 不报错；缺表等 SQL 故障抛出 IllegalStateException 且不误发每日奖励。
// 【复核】分别覆盖正常行、缺失行（含 404）、缺表异常与 dailyTime 读失败时 accountLevel 保护。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import org.jfzr.data.Database;

public final class DailyReviveStoreRegression {
  private static void expect(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }

  private static void expectSqlFailure(Runnable action, String expectedToken, String label) {
    try {
      action.run();
    } catch (IllegalStateException failure) {
      expect(
          failure.getCause() instanceof SQLException,
          label + " should wrap SQLException, got: " + failure.getCause());
      expect(
          failure.getMessage() != null && failure.getMessage().contains(expectedToken),
          label + " message should mention " + expectedToken + ", got: " + failure.getMessage());
      return;
    }
    throw new AssertionError(label + " should throw IllegalStateException on SQL failure");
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
      sql.execute(
          """
          CREATE TABLE account_vip(
            account_id INTEGER PRIMARY KEY,
            vip_point INTEGER,
            vip_step INTEGER,
            last_daily_grant TEXT,
            noble_ticket_expire TEXT,
            membership_expire TEXT,
            updated_at TEXT
          )
          """);
      sql.execute(
          "CREATE TABLE character_vip_reward(character_id INTEGER, step INTEGER,"
              + " PRIMARY KEY(character_id, step))");
      sql.execute("INSERT INTO account(id, daily_time) VALUES(77, '2026-12-27 08:00:00')");
      sql.execute(
          "INSERT INTO game_character(id, account_id, revive_stone, revive_stone_daily,"
              + " revive_stone_pccafe, revive_daily_date, daily_time)"
              + " VALUES(7, 77, 11, 3, 5, '2026-12-27', '2026-12-27 08:00:00')");
      sql.execute(
          "INSERT INTO account_vip(account_id, vip_point, vip_step, noble_ticket_expire)"
              + " VALUES(77, 95, 1, '2027-01-01 00:00:00')");
    }
  }

  private static void verifyNormalAndMissingRows(FeatureDb owner) {
    expect(owner.reviveStone(7) == 11L, "reviveStone normal row mismatch");
    expect(owner.reviveDaily(7) == 3L, "reviveDaily normal row mismatch");
    expect(owner.revivePcCafe(7) == 5L, "revivePcCafe normal row mismatch");
    expect(owner.accountIdOf(7) == 77L, "accountIdOf normal row mismatch");
    expect(
        "2027-01-01 00:00:00".equals(owner.nobleTicket(77)), "nobleTicket normal row mismatch");
    expect(
        "2026-12-27 08:00:00".equals(owner.dailyTime("account", 77)),
        "dailyTime normal row mismatch");

    expect(owner.reviveStone(404) == 0L, "reviveStone missing row should return 0L");
    expect(owner.reviveDaily(404) == 0L, "reviveDaily missing row should return 0L");
    expect(owner.revivePcCafe(404) == 0L, "revivePcCafe missing row should return 0L");
    expect(owner.accountIdOf(404) == 0L, "accountIdOf missing row should return 0L");
    expect(owner.nobleTicket(404) == null, "nobleTicket missing row should return null");
    expect(owner.dailyTime("account", 404) == null, "dailyTime missing row should return null");
    expect(
        Arrays.equals(owner.consumeRevive(404), new long[] {0L, 0L}),
        "consumeRevive missing role 404 should return [0, 0]");
    expect(
        owner.refreshDailyRevive(404, 9, "fixture-day") == 0L,
        "refreshDailyRevive missing role 404 should return 0");
  }

  private static int rewardCount(Connection connection) throws Exception {
    try (var sql = connection.createStatement();
        var rows = sql.executeQuery("SELECT COUNT(*) FROM character_vip_reward")) {
      return rows.next() ? rows.getInt(1) : 0;
    }
  }

  private static void verifySqlFailuresAndAccountLevelGuard(
      Connection connection, FeatureDb owner, FeatureService service) throws Exception {
    try (var sql = connection.createStatement()) {
      sql.execute("DROP TABLE account");
    }
    expectSqlFailure(() -> owner.dailyTime("account", 77), "account.daily_time", "dailyTime");

    DailyGrants.accountLevel(service, owner, 77);
    var vipAfterReadFailure = owner.vip(77);
    expect(
        vipAfterReadFailure != null
            && vipAfterReadFailure.point() == 95
            && vipAfterReadFailure.lastDaily() == null
            && rewardCount(connection) == 0,
        "accountLevel must not trigger daily VIP grant when dailyTime fails");

    try (var sql = connection.createStatement()) {
      sql.execute("DROP TABLE account_vip");
      sql.execute("DROP TABLE game_character");
    }
    expectSqlFailure(
        () -> owner.nobleTicket(77), "account_vip.noble_ticket_expire", "nobleTicket");
    expectSqlFailure(() -> owner.reviveStone(7), "revive_stone", "reviveStone");
    expectSqlFailure(() -> owner.reviveDaily(7), "revive_stone_daily", "reviveDaily");
    expectSqlFailure(() -> owner.revivePcCafe(7), "revive_stone_pccafe", "revivePcCafe");
    expectSqlFailure(() -> owner.accountIdOf(7), "account_id", "accountIdOf");
  }

  public static void main(String[] args) throws Exception {
    Path dbPath =
        args.length > 0
            ? Path.of(args[0])
            : Files.createTempDirectory("daily-revive-store-").resolve("fixture.db");
    try (var database = new Database(dbPath.toString());
        var connection = database.open()) {
      seedSchema(connection);
      var owner = new FeatureDb(database);
      verifyNormalAndMissingRows(owner);
      verifySqlFailuresAndAccountLevelGuard(connection, owner, new FeatureService(owner));
    }
    System.out.println(
        "PASS DailyReviveStore queryLong delegation, missing-row semantics, SQL failure propagation"
            + " and DailyGrants.accountLevel guard");
  }
}
