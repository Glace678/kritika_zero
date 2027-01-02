// 【模块职责】管理独立旁路冷却表 l008_raid_kick_cooldown 的发起人/目标双维度读写与清理。
// 【上游入口与下游输出】由 L008AntiKickPolicyEngine 与 L008TimeoutAndVoteCoordinator 在单次 runAtomic 事务内调用。
// 【线程模型与不变量】所有方法均在调用方已持有的 SQLite 写事务内执行；只读校验严禁建表。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整冷却表读写或清理口径后运行 L008AntiKickAndVoteGuardTest。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

final class L008KickCooldownStore {
  private L008KickCooldownStore() {}

  static boolean isActiveInTx(
      Connection conn, int raidSerial, String scope, int characterId, long nowMs) throws SQLException {
    if (raidSerial <= 0 || characterId <= 0
        || !L008RaidGuardStore.hasTable(conn, L008RaidGuardStore.TABLE_KICK_COOLDOWN)) {
      return false;
    }
    String sql = "SELECT cooldown_until_ms FROM l008_raid_kick_cooldown "
        + "WHERE raid_serial=? AND scope=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setString(2, scope);
      ps.setInt(3, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getLong(1) > nowMs;
      }
    }
  }

  static void recordInTx(
      Connection conn, int raidSerial, String scope, int characterId, long cooldownMs, long nowMs)
      throws SQLException {
    if (raidSerial <= 0 || characterId <= 0 || cooldownMs <= 0L) {
      return;
    }
    L008RaidGuardStore.ensureSchema(conn);
    String sql = "INSERT INTO l008_raid_kick_cooldown("
        + "raid_serial, scope, character_id, cooldown_until_ms, updated_at) VALUES(?,?,?,?,?) "
        + "ON CONFLICT(raid_serial, scope, character_id) DO UPDATE SET "
        + "cooldown_until_ms=MAX(cooldown_until_ms, excluded.cooldown_until_ms), "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setString(2, scope);
      ps.setInt(3, characterId);
      ps.setLong(4, nowMs + cooldownMs);
      ps.setLong(5, nowMs);
      ps.executeUpdate();
    }
  }

  static void clearRaidInTx(Connection conn, int raidSerial) throws SQLException {
    if (raidSerial <= 0
        || !L008RaidGuardStore.hasTable(conn, L008RaidGuardStore.TABLE_KICK_COOLDOWN)) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM l008_raid_kick_cooldown WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      ps.executeUpdate();
    }
  }
}
