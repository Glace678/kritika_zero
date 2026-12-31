// 【模块职责】公会远征建立、Boss 贡献和分钻的单事务持久化。
// 【上游入口与下游输出】GuildExpeditionService 提供原入口；此处返回已核对的真实落盘。
// 【线程模型与不变量】同一 WriteTxn 内完成贡献/血量/结算/钱包；原分钻公式与正常状态不变。
// 【安全修改指南】保持两个钱包写入顺序；重跑普通远征守恒、失败恢复和已有只读查询。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.GuildExpeditionService.MemberShare;

final class GuildExpeditionWrites {
  private record Contribution(String name, long damage, long points, long diamonds, long updated) {}
  private record Run(int guild, int stage, String week, long startedAt) {}
  private record DamageState(long remaining, int settled, String state, long clearSeconds,
      Run run, Contribution contribution) {}
  private record Wallet(long gold, long dia) {}

  private GuildExpeditionWrites() {}

  static long start(Connection conn, int guild, String name, int stage, long hp, long now) throws SQLException {
    String week = RaidInstanceService.weekKey(Instant.ofEpochMilli(now));
    String sql = """
        INSERT INTO guild_expedition_run(guild_id,guild_name,stage_hash,boss_max_hp,
            boss_remaining_hp,state,started_at,week_key) VALUES(?,?,?,?,?,'ACTIVE',?,?)
        """;
    long run;
    try (var insert = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      insert.setInt(1, guild);
      insert.setString(2, name);
      insert.setInt(3, stage);
      insert.setLong(4, hp);
      insert.setLong(5, hp);
      insert.setLong(6, now);
      insert.setString(7, week);
      written(insert, "expedition run");
      try (var keys = insert.getGeneratedKeys()) {
        if (!keys.next()) {
          throw new SQLException("Expedition run has no generated identity");
        }
        run = keys.getLong(1);
      }
    }
    String verify = """
        SELECT 1 FROM guild_expedition_run
        WHERE run_id=? AND guild_id=? AND guild_name=? AND stage_hash=? AND boss_max_hp=?
          AND boss_remaining_hp=? AND state='ACTIVE' AND started_at=? AND week_key=? AND settled=0 AND diamond_pool=0
        """;
    try (var row = conn.prepareStatement(verify)) {
      row.setLong(1, run);
      row.setInt(2, guild);
      row.setString(3, name);
      row.setInt(4, stage);
      row.setLong(5, hp);
      row.setLong(6, hp);
      row.setLong(7, now);
      row.setString(8, week);
      requireRow(row, "expedition run");
    }
    return run;
  }

  static long recordDamage(Connection conn, long runId, int character, String playerName, long damage)
      throws SQLException {
    GuildExpeditionService.ensureSchema(conn);
    DamageState previous = damageState(conn, runId, character);
    if (previous.settled() != 0 || !previous.state().equals("ACTIVE") || previous.remaining() <= 0L) {
      throw new BusinessRejectionException("Expedition not active for damage: " + runId);
    }
    long now = System.currentTimeMillis();
    requireCurrentMembership(conn, runId, character, previous.run(), now);
    long effective = Math.min(damage, previous.remaining());
    long nextHp = previous.remaining() - effective;
    long points = Math.max(1L, effective / 100L);
    String name = playerName == null ? "" : playerName;
    String state = nextHp == 0L ? "BOSS_DEFEATED" : "ACTIVE";
    recordContribution(conn, runId, character, name, effective, points, now);
    long clearSeconds = updateHealth(conn, runId, nextHp, previous, now);
    Contribution old = previous.contribution();
    Contribution expected = old == null
        ? new Contribution(name, effective, points, 0L, now)
        : new Contribution(old.name(), Math.addExact(old.damage(), effective),
            Math.addExact(old.points(), points), old.diamonds(), now);
    DamageState persisted = damageState(conn, runId, character);
    if (!persisted.equals(new DamageState(nextHp, previous.settled(), state, clearSeconds, previous.run(), expected))) {
      throw new SQLException("Expedition damage and contribution disagree with the committed change");
    }
    return nextHp;
  }

  private static void requireCurrentMembership(Connection conn, long runId, int character, Run run, long now)
      throws SQLException {
    String week = RaidInstanceService.weekKey(Instant.ofEpochMilli(now));
    String runWeek = run.week();
    if (runWeek.isBlank() && run.startedAt() > 0L) {
      runWeek = RaidInstanceService.weekKey(Instant.ofEpochMilli(run.startedAt()));
    }
    if (!week.equals(runWeek)) {
      throw new BusinessRejectionException("Expedition run week expired: " + runId);
    }
    GuildExpeditionService.requireGuildMember(conn, run.guild(), character);
    if (GuildExpeditionService.hasWeeklyClaimLock(conn, character, run.stage(), week)) {
      throw new BusinessRejectionException("Weekly expedition lock active for character " + character
          + " stage " + run.stage());
    }
  }

  private static long updateHealth(Connection conn, long runId, long nextHp, DamageState before, long now)
      throws SQLException {
    if (nextHp > 0) {
      try (var update = conn.prepareStatement(
          "UPDATE guild_expedition_run SET boss_remaining_hp=?,state='ACTIVE' WHERE run_id=?")) {
        update.setLong(1, nextHp);
        update.setLong(2, runId);
        written(update, "expedition boss damage");
      }
      return before.clearSeconds();
    }
    long startedAt = before.run().startedAt();
    long seconds = startedAt > 0 ? Math.max(1L, (now - startedAt) / 1000L) : 1L;
    try (var update = conn.prepareStatement(
        "UPDATE guild_expedition_run SET boss_remaining_hp=0,state='BOSS_DEFEATED',clear_time_sec=? WHERE run_id=?")) {
      update.setLong(1, seconds);
      update.setLong(2, runId);
      written(update, "expedition boss defeat");
    }
    return seconds;
  }

  private static DamageState damageState(Connection conn, long runId, int character) throws SQLException {
    String sql = """
        SELECT r.boss_remaining_hp,r.settled,r.state,c.character_id,c.player_name,c.damage_dealt,
               c.clear_points,c.diamonds_awarded,c.updated_at,r.guild_id,r.stage_hash,
               COALESCE(r.week_key,''),r.started_at,r.clear_time_sec
        FROM guild_expedition_run r LEFT JOIN guild_expedition_contrib c
          ON c.run_id=r.run_id AND c.character_id=?
        WHERE r.run_id=?
        """;
    try (var query = conn.prepareStatement(sql)) {
      query.setInt(1, character);
      query.setLong(2, runId);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          throw new BusinessRejectionException("Expedition not found: " + runId);
        }
        Contribution contribution = row.getObject(4) == null ? null
            : new Contribution(row.getString(5), row.getLong(6), row.getLong(7), row.getLong(8), row.getLong(9));
        Run run = new Run(row.getInt(10), row.getInt(11), row.getString(12), row.getLong(13));
        return new DamageState(row.getLong(1), row.getInt(2), row.getString(3), row.getLong(14), run, contribution);
      }
    }
  }

  private static void recordContribution(Connection conn, long run, int character, String name,
      long effective, long points, long now) throws SQLException {
    String sql = """
        INSERT INTO guild_expedition_contrib(run_id,character_id,player_name,
            damage_dealt,clear_points,diamonds_awarded,updated_at) VALUES(?,?,?,?,?,0,?)
        ON CONFLICT(run_id,character_id) DO UPDATE SET
            damage_dealt=damage_dealt+excluded.damage_dealt,
            clear_points=clear_points+excluded.clear_points, updated_at=excluded.updated_at
        """;
    try (var insert = conn.prepareStatement(sql)) {
      insert.setLong(1, run);
      insert.setInt(2, character);
      insert.setString(3, name);
      insert.setLong(4, effective);
      insert.setLong(5, points);
      insert.setLong(6, now);
      written(insert, "expedition contribution");
    }
  }

  static void writeShare(Connection conn, long run, MemberShare share, long now) throws SQLException {
    String sql = """
        UPDATE guild_expedition_contrib SET diamonds_awarded=?, updated_at=?
        WHERE run_id=? AND character_id=?
        """;
    try (var update = conn.prepareStatement(sql)) {
      update.setLong(1, share.diamonds());
      update.setLong(2, now);
      update.setLong(3, run);
      update.setInt(4, share.characterId());
      written(update, "expedition member share");
    }
    String verify = """
        SELECT 1 FROM guild_expedition_contrib WHERE run_id=? AND character_id=? AND player_name=?
          AND damage_dealt=? AND diamonds_awarded=? AND updated_at=?
        """;
    try (var row = conn.prepareStatement(verify)) {
      row.setLong(1, run);
      row.setInt(2, share.characterId());
      row.setString(3, share.playerName());
      row.setLong(4, share.damageDealt());
      row.setLong(5, share.diamonds());
      row.setLong(6, now);
      requireRow(row, "expedition member share");
    }
  }

  static void closeRun(Connection conn, long run, long pool, long now) throws SQLException {
    String sql = """
        UPDATE guild_expedition_run SET state='CLEARED', diamond_pool=?, settled=1, completed_at=?
        WHERE run_id=?
        """;
    try (var update = conn.prepareStatement(sql)) {
      update.setLong(1, pool);
      update.setLong(2, now);
      update.setLong(3, run);
      written(update, "expedition settlement");
    }
    try (var row = conn.prepareStatement("""
        SELECT 1 FROM guild_expedition_run
        WHERE run_id=? AND state='CLEARED' AND diamond_pool=? AND settled=1 AND completed_at=?
        """)) {
      row.setLong(1, run);
      row.setLong(2, pool);
      row.setLong(3, now);
      requireRow(row, "expedition settlement");
    }
  }

  static void recordClaim(Connection conn, long run, int guild, int stage, String week, int member, long now)
      throws SQLException {
    String insert = """
        INSERT INTO guild_expedition_claim_lock(character_id,stage_hash,week_key,run_id,guild_id,claimed_at)
        VALUES(?,?,?,?,?,?)
        """;
    String verify = """
        SELECT 1 FROM guild_expedition_claim_lock WHERE character_id=? AND stage_hash=? AND week_key=?
          AND run_id=? AND guild_id=? AND claimed_at=?
        """;
    try (var write = conn.prepareStatement(insert); var row = conn.prepareStatement(verify)) {
      bindClaim(write, member, stage, week, run, guild, now);
      written(write, "expedition weekly claim");
      bindClaim(row, member, stage, week, run, guild, now);
      requireRow(row, "expedition weekly claim");
    }
  }

  private static void bindClaim(PreparedStatement row, int member, int stage, String week, long run,
      int guild, long now) throws SQLException {
    row.setInt(1, member);
    row.setInt(2, stage);
    row.setString(3, week);
    row.setLong(4, run);
    row.setInt(5, guild);
    row.setLong(6, now);
  }

  static void creditWallet(Connection conn, int character, long diamonds, long now)
      throws SQLException {
    if (diamonds <= 0L) {
      return;
    }
    long initial = creditedDiamonds(conn, character);
    Wallet prior = ordinaryWallet(conn, character);
    String sql = """
        INSERT INTO guild_expedition_wallet(character_id,diamonds,updated_at) VALUES(?,?,?)
        ON CONFLICT(character_id) DO UPDATE SET diamonds=diamonds+excluded.diamonds, updated_at=excluded.updated_at
        """;
    try (var insert = conn.prepareStatement(sql)) {
      insert.setInt(1, character);
      insert.setLong(2, diamonds);
      insert.setLong(3, now);
      written(insert, "expedition wallet");
    }
    try (var row = conn.prepareStatement(
        "SELECT 1 FROM guild_expedition_wallet WHERE character_id=? AND diamonds=? AND updated_at=?")) {
      row.setInt(1, character);
      row.setLong(2, Math.addExact(initial, diamonds));
      row.setLong(3, now);
      requireRow(row, "expedition wallet");
    }
    PvpMatchStore.creditWalletIfPresent(conn, character, 0L, diamonds);
    if (prior != null && !new Wallet(prior.gold(), Math.addExact(prior.dia(), diamonds))
        .equals(ordinaryWallet(conn, character))) {
      throw new SQLException("Expedition character wallet was not credited exactly");
    }
  }

  private static long creditedDiamonds(Connection conn, int character) throws SQLException {
    try (var query = conn.prepareStatement("SELECT diamonds FROM guild_expedition_wallet WHERE character_id=?")) {
      query.setInt(1, character);
      try (var row = query.executeQuery()) {
        return row.next() ? row.getLong(1) : 0L;
      }
    }
  }

  private static Wallet ordinaryWallet(Connection conn, int character) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      return null;
    }
    try (var query = conn.prepareStatement("SELECT gold,dia FROM game_character WHERE id=?")) {
      query.setInt(1, character);
      try (var row = query.executeQuery()) {
        return row.next() ? new Wallet(row.getLong(1), row.getLong(2)) : null;
      }
    }
  }

  private static void written(PreparedStatement statement, String part) throws SQLException {
    if (statement.executeUpdate() != 1) {
      throw new SQLException("Missing write for " + part);
    }
  }

  private static void requireRow(PreparedStatement statement, String part) throws SQLException {
    try (ResultSet rows = statement.executeQuery()) {
      if (!rows.next()) {
        throw new SQLException("Incorrect persisted " + part);
      }
    }
  }

}
