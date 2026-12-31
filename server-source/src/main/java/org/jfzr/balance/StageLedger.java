// 【模块职责】记录一次副本结算的原生值、实际钱包差额与分录。
// 【上游入口与下游输出】StageSettlementDao 在领取事务内调用；读取 StageInfo、难度和钱包，写 p3_stage_ledger 与 p3_stage_posting。
// 【线程模型与不变量】同一连接的 BEGIN IMMEDIATE 内记录；结算失败应随主事务回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整经验或货币字段需同时验证守恒、重复领取和事务回滚。

package org.jfzr.balance;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.launcher.ExperiencePolicy;

/** Sole owner of the per-claim audit. Call only within the caller's BEGIN IMMEDIATE. */
public final class StageLedger {
  private StageLedger() {}

  public record Wallet(long gold, long cash, long bound, long xp) {}

  public record Native(long xp, long gold, long netXp, long netGold) {}

  public static Native read(Connection connection, String stage, String difficulty)
      throws SQLException {
    String sql =
        """
      SELECT s.ClearExp,s.ClearGold,d.StageClearBonus_ExpBonusRate,d.StageClearBonus_GoldBonusRate,d.Id
      FROM StageInfo s LEFT JOIN StageDifficultySettingInfo d ON d.Id=?
      WHERE s.Id=? ORDER BY CASE s.StageType WHEN 'STAGE' THEN 0 ELSE 1 END,s.row_id,d.row_id LIMIT 1
      """;
    try (var statement = connection.prepareStatement(sql)) {
      statement.setString(1, difficulty);
      statement.setString(2, stage);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Unknown settlement stage: " + stage);
        }

        long xp = rows.getLong(1), gold = rows.getLong(2);
        if (xp < 0 || gold < 0) {
          throw new SQLException("Negative stage base income");
        }

        if (rows.getString(5) == null && (xp != 0 || gold != 0)) {
          throw new SQLException("Missing difficulty bonus for " + stage + "/" + difficulty);
        }

        return new Native(xp, gold, net(xp, rows.getString(3)), net(gold, rows.getString(4)));
      }
    }
  }

  private static final BigDecimal MAX_BONUS_FACTOR = BigDecimal.valueOf(100);

  public static long net(long base, String rate) {
    BigDecimal delta;
    if (rate == null || rate.isBlank()) {
      delta = BigDecimal.ZERO;
    } else {
      try {
        delta = new BigDecimal(rate.trim());
      } catch (NumberFormatException ex) {
        throw new IllegalArgumentException("Invalid clear bonus rate: " + rate, ex);
      }
    }
    var factor = BigDecimal.ONE.add(delta);
    if (base < 0 || factor.signum() < 0 || factor.compareTo(MAX_BONUS_FACTOR) > 0) {
      throw new IllegalArgumentException("Invalid clear bonus");
    }

    return factor
        .multiply(BigDecimal.valueOf(base))
        .setScale(0, RoundingMode.DOWN)
        .longValueExact();
  }

  public static Wallet wallet(Connection connection, long role) throws SQLException {
    try (var findCharacterExpCurve =
        connection.prepareStatement(
            """
      SELECT ch.gold,a.cash_point,a.bound_cash_point,ch.exp+COALESCE((
      SELECT SUM(required_exp) FROM character_exp_curve WHERE level<ch.level),0)
      FROM game_character ch JOIN account a ON a.id=ch.account_id WHERE ch.id=?
      """)) {
      findCharacterExpCurve.setLong(1, role);
      try (var rows = findCharacterExpCurve.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Unknown settlement owner");
        }

        return new Wallet(rows.getLong(1), rows.getLong(2), rows.getLong(3), rows.getLong(4));
      }
    }
  }

  public static void write(
      Connection connection,
      long role,
      String run,
      Wallet before,
      Wallet after,
      Native nativeValue,
      long cardGold,
      long soloGold,
      long soloCash,
      long soloBound,
      long soloBridge)
      throws Exception {
    createTables(connection);
    long goldDiff = Math.subtractExact(nativeValue.netGold, nativeValue.gold);
    int launch = ExperiencePolicy.get(connection);
    writeExperience(connection, role, run, before, after, nativeValue, launch,
        experienceCeiling(connection), soloBridge);
    row(
        connection,
        role,
        run,
        "GOLD",
        before.gold,
        nativeValue.gold,
        goldDiff,
        cardGold,
        soloGold,
        0,
        after.gold);
    row(connection, role, run, "CASH", before.cash, 0, 0, 0, soloCash, 0, after.cash);
    row(connection, role, run, "BOUND", before.bound, 0, 0, 0, soloBound, 0, after.bound);
  }

  private static void createTables(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute(
          """
        CREATE TABLE IF NOT EXISTS p3_stage_ledger(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,asset TEXT NOT NULL,
        before_value INTEGER NOT NULL,stage_base INTEGER NOT NULL,difficulty_delta INTEGER NOT NULL,card_delta INTEGER NOT NULL,
        solo_delta INTEGER NOT NULL,cap_delta INTEGER NOT NULL,after_value INTEGER NOT NULL,
        PRIMARY KEY(character_id,run_id,asset),
        CHECK(before_value+stage_base+difficulty_delta+card_delta+solo_delta+cap_delta=after_value))""");
      statement.execute(
          """
        CREATE TABLE IF NOT EXISTS p3_stage_posting(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,asset TEXT NOT NULL,
        account TEXT NOT NULL CHECK(account IN ('PLAYER','WORLD')),amount INTEGER NOT NULL,
        PRIMARY KEY(character_id,run_id,asset,account))""");
    }
  }

  private static long experienceCeiling(Connection connection) throws SQLException {
    try (var currentStatement = connection.createStatement();
        var rows =
            currentStatement.executeQuery(
                """
      SELECT SUM(required_exp) FROM character_exp_curve WHERE level BETWEEN 1 AND
      (SELECT CAST(value AS INTEGER) FROM gameplay_setting WHERE key='progression.max_level')""")) {
      if (!rows.next() || rows.getObject(1) == null) {
        throw new SQLException("Missing XP ceiling");
      }
      return rows.getLong(1);
    }
  }

  private static void writeExperience(Connection connection, long role, String run, Wallet before, Wallet after,
      Native nativeValue, int launch, long ceiling, long soloBridge) throws SQLException {
    long full =
        Math.addExact(
            before.xp, Math.addExact(Math.multiplyExact(nativeValue.netXp, launch), soloBridge));
    long capDelta = full > ceiling ? Math.negateExact(Math.subtractExact(full, ceiling)) : 0L;
    row(
        connection,
        role,
        run,
        "XP",
        before.xp,
        Math.multiplyExact(nativeValue.xp, launch),
        Math.multiplyExact(Math.subtractExact(nativeValue.netXp, nativeValue.xp), launch),
        0,
        soloBridge,
        capDelta,
        after.xp);
  }

  private static void row(
      Connection connection,
      long role,
      String run,
      String asset,
      long before,
      long base,
      long rate,
      long card,
      long solo,
      long cap,
      long actual)
      throws SQLException {
    if (Math.addExact(
            Math.addExact(Math.addExact(before, base), rate),
            Math.addExact(card, Math.addExact(solo, cap)))
        != actual) {
      throw new SQLException("Unbalanced settlement for " + asset);
    }

    try (var entry =
        connection.prepareStatement("INSERT INTO p3_stage_ledger VALUES(?,?,?,?,?,?,?,?,?,?)")) {
      entry.setLong(1, role);
      entry.setString(2, run);
      entry.setString(3, asset);
      entry.setLong(4, before);
      entry.setLong(5, base);
      entry.setLong(6, rate);
      entry.setLong(7, card);
      entry.setLong(8, solo);
      entry.setLong(9, cap);
      entry.setLong(10, actual);
      if (entry.executeUpdate() != 1) {
        throw new SQLException("Missing settlement ledger row: " + asset);
      }
    }
    long delta = Math.subtractExact(actual, before);
    try (var posting = connection.prepareStatement("INSERT INTO p3_stage_posting VALUES(?,?,?,?,?)")) {
      posting.setLong(1, role);
      posting.setString(2, run);
      posting.setString(3, asset);
      post(posting, asset, "PLAYER", delta);
      post(posting, asset, "WORLD", Math.negateExact(delta));
    }
  }

  private static void post(java.sql.PreparedStatement posting, String asset, String account, long amount)
      throws SQLException {
    posting.setString(4, account);
    posting.setLong(5, amount);
    if (posting.executeUpdate() != 1) {
      throw new SQLException("Missing settlement posting: " + asset + "/" + account);
    }
  }
}
