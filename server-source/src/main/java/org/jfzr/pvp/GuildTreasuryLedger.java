// 【职责】公会金库的钻石余额、角色入账及发放流水；外层业务持有写事务。
// 【上下游】远征、工会战和独立结算传入已验证金额；余额与幂等记录一起提交。
// 【不变量】SQLite 的溢出加法会提升成 REAL，不能把四舍五入的钱当作到账。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

final class GuildTreasuryLedger {
  private GuildTreasuryLedger() {}

  static long change(Connection conn, int guildId, long delta, long now) throws SQLException {
    long before = balance(conn, guildId);
    if (delta < -before) {
      throw new BusinessRejectionException("INSUFFICIENT_DIA");
    }
    if (delta > Long.MAX_VALUE - before) {
      throw new BusinessRejectionException("TREASURY_OVERFLOW");
    }
    long after = before + delta;
    String sql = """
        INSERT INTO guild_treasury_dia(guild_id,balance,updated_at) VALUES(?,?,?)
        ON CONFLICT(guild_id) DO UPDATE SET balance=excluded.balance,updated_at=excluded.updated_at
        WHERE guild_treasury_dia.balance=?
        """;
    try (var update = conn.prepareStatement(sql)) {
      update.setInt(1, guildId);
      update.setLong(2, after);
      update.setLong(3, now);
      update.setLong(4, before);
      if (update.executeUpdate() != 1 || balance(conn, guildId) != after) {
        throw new SQLException("Guild treasury change was not stored: " + guildId);
      }
    }
    return after;
  }

  static long balance(Connection conn, long guildId) throws SQLException {
    try (var query = conn.prepareStatement("SELECT balance,typeof(balance) FROM guild_treasury_dia WHERE guild_id=?")) {
      query.setLong(1, guildId);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          return 0L;
        }
        long value = row.getLong(1);
        if (!"integer".equals(row.getString(2)) || value < 0L) {
          throw new SQLException("Guild treasury is not a nonnegative integer: " + guildId);
        }
        return value;
      }
    }
  }

  static long read(Database db, long guildId) {
    if (db == null || guildId <= 0L) {
      return 0L;
    }
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, "guild_treasury_dia")) {
        return 0L;
      }
      return balance(conn, guildId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild treasury dia", failure);
    }
  }

  static long received(Database db, long guildId, long characterId) {
    if (db == null || guildId <= 0L || characterId <= 0L) {
      return 0L;
    }
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, "guild_dia_distribution")) {
        return 0L;
      }
      String sql = "SELECT COALESCE(SUM(amount),0) FROM guild_dia_distribution "
          + "WHERE guild_id=? AND target_character_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, guildId);
        ps.setLong(2, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read member received dia", failure);
    }
  }

  static boolean hasDistributionKey(Connection conn, String requestKey) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM guild_dia_distribution WHERE request_key=?")) {
      ps.setString(1, requestKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static long creditCharacterDia(Connection conn, int targetCharacterId, long amount)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      throw new BusinessRejectionException("TARGET_NOT_FOUND");
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE game_character SET dia = dia + ? WHERE id = ? AND dia + ? <= 2147483647")) {
      ps.setLong(1, amount);
      ps.setInt(2, targetCharacterId);
      ps.setLong(3, amount);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("TARGET_NOT_FOUND");
      }
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT dia FROM game_character WHERE id = ?")) {
      ps.setInt(1, targetCharacterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("TARGET_NOT_FOUND");
        }
        return rs.getLong(1);
      }
    }
  }

  static void recordDiaDistribution(
      Connection conn, String requestKey, int guildId, int actorCharacterId,
      int targetCharacterId, long amount, long now) throws SQLException {
    String sql = "INSERT INTO guild_dia_distribution("
        + "request_key,guild_id,actor_character_id,target_character_id,amount,created_at) "
        + "VALUES(?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, requestKey);
      ps.setInt(2, guildId);
      ps.setInt(3, actorCharacterId);
      ps.setInt(4, targetCharacterId);
      ps.setLong(5, amount);
      ps.setLong(6, now);
      ps.executeUpdate();
    }
  }
}
