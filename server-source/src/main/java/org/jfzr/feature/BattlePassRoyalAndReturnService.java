/* 【模块职责】集中处理战令尊享绑定(0xF250)与回归权益到期状态机(0x2DAA)。
 * 【上游入口与下游输出】P12ProgressionMiscService 委派请求；同事务核验 p12_cashshop_entitlement 并更新 p12_progression_state 与 battle_pass_progress。
 * 【线程模型与不变量】所有资格校验与状态变更均在 P12WaveStateDao.runAtomic 单事务内完成；未持有有效付费权益或无活跃赛季绝不激活尊享，无有效到期权益绝不覆写 return_benefit。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py、BattlePassRoyalAndReturnRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

/**
 * Authoritative entitlement gating for Battle Pass Royal activation and return-benefit expiration
 * state transitions.
 */
final class BattlePassRoyalAndReturnService {
  private static final String STATE_BATTLE_PASS_ROYAL = "battle_pass_royal";
  private static final String STATE_RETURN_BENEFIT = "return_benefit";
  private static final String STATUS_SELECTED = "SELECTED";
  private static final String STATUS_EXPIRED = "EXPIRED";

  private record RoyalSelectOutcome(
      boolean selected, int bpPoints, int unlockedStep, Packet syncPush) {}

  private BattlePassRoyalAndReturnService() {}

  static void handleSelectBattlePassRoyal(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Map<String, Object> overrides) {
    if (characterId <= 0) {
      overrides.put("Result", 1);
      overrides.put("RoyalPlayerSerial", 0L);
      return;
    }
    long nowMillis = System.currentTimeMillis();
    RoyalSelectOutcome outcome =
        stateDao.runAtomic(
            true, conn -> selectBattlePassRoyalAtomic(conn, characterId, nowMillis));
    if (!outcome.selected()) {
      overrides.put("Result", 1);
      overrides.put("RoyalPlayerSerial", 0L);
      return;
    }
    overrides.put("Result", 0);
    overrides.put("RoyalPlayerSerial", (long) Math.max(1, clientSession.playerSerial()));
    BattlePassRewardService.putSyncBattlePassOverrides(
        overrides, outcome.bpPoints(), outcome.unlockedStep(), outcome.syncPush());
  }
  static void handleExpireReturn(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (clientSession == null || characterId <= 0 || characterId != clientSession.characterId()) {
      rejectExpireReturn(packet, overrides);
      return;
    }
    String requestedType;
    try {
      requestedType = parseOptionalBenefitType(packet);
    } catch (BusinessRejectionException rejected) {
      rejectExpireReturn(packet, overrides);
      return;
    }
    long nowMillis = System.currentTimeMillis();
    long nowEpochSeconds = nowMillis / 1000L;
    String resolvedType =
        stateDao.runAtomic(
            true,
            conn ->
                expireReturnAtomic(
                    conn, characterId, requestedType, nowEpochSeconds, nowMillis));
    if (resolvedType == null) {
      rejectExpireReturn(packet, overrides);
      return;
    }
    overrides.put("BenefitType", resolvedType);
  }

  private static RoyalSelectOutcome selectBattlePassRoyalAtomic(
      Connection conn, int characterId, long nowMillis) throws SQLException {
    if (!hasCharacterRow(conn, characterId)) {
      return new RoyalSelectOutcome(false, 0, 0, null);
    }
    BattlePassRewardService.SeasonConfig activeSeason =
        BattlePassRewardService.resolveActiveSeason(conn);
    if (activeSeason == null) {
      return new RoyalSelectOutcome(false, 0, 0, null);
    }
    if (!hasBattlePassPurchaseEntitlement(
        conn, characterId, activeSeason.seasonId(), nowMillis)) {
      return new RoyalSelectOutcome(false, 0, 0, null);
    }
    String upsertSql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, ?, ?, 1, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value = excluded.state_value, "
            + "level_value = excluded.level_value, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(upsertSql)) {
      ps.setInt(1, characterId);
      ps.setString(2, STATE_BATTLE_PASS_ROYAL);
      ps.setString(3, STATUS_SELECTED);
      ps.setLong(4, nowMillis);
      ps.executeUpdate();
    }
    if (TradeModels.tableExists(conn, "battle_pass_progress")) {
      BattlePassRewardService.unlockGrade(
          conn,
          characterId,
          activeSeason.seasonId(),
          BattlePassRewardService.PAID_GRADE,
          true);
    }
    BattlePassRewardService.DailySyncResult synced =
        BattlePassRewardService.syncProgressFromDailyTodo(conn, characterId, activeSeason);
    Packet syncPush =
        BattlePassRewardService.buildSyncBattlePassPush(
            conn, characterId, activeSeason, synced.bpPoints(), nowMillis);
    return new RoyalSelectOutcome(true, synced.bpPoints(), synced.unlockedStep(), syncPush);
  }

  private static boolean hasBattlePassPurchaseEntitlement(
      Connection conn, int characterId, String seasonId, long nowMillis) throws SQLException {
    return BattlePassRewardService.hasActivePaidEntitlement(conn, characterId, seasonId, nowMillis);
  }
  private static String parseOptionalBenefitType(Packet packet) {
    byte[] raw = packet.body();
    if (raw == null || raw.length == 0) {
      return null;
    }
    SocialBody body = new SocialBody(packet);
    String requested = body.id();
    body.done();
    return requested;
  }

  private static String expireReturnAtomic(
      Connection conn, int characterId, String requestedType, long nowEpochSeconds, long nowMillis)
      throws SQLException {
    if (!hasCharacterRow(conn, characterId)) {
      return null;
    }
    String selectSql =
        "SELECT state_value, level_value FROM p12_progression_state "
            + "WHERE character_id = ? AND state_key = ?";
    String currentType;
    long expiresAtSeconds;
    try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
      ps.setInt(1, characterId);
      ps.setString(2, STATE_RETURN_BENEFIT);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        currentType = rs.getString(1);
        expiresAtSeconds = rs.getLong(2);
      }
    }
    if (currentType == null || currentType.isBlank() || STATUS_EXPIRED.equalsIgnoreCase(currentType)) {
      return null;
    }
    if (requestedType != null && !requestedType.equals(currentType)) {
      return null;
    }
    if (expiresAtSeconds <= 0L || expiresAtSeconds > nowEpochSeconds) {
      return null;
    }
    String updateSql =
        "UPDATE p12_progression_state SET state_value = ?, level_value = 0, updated_at = ? "
            + "WHERE character_id = ? AND state_key = ? "
            + "AND state_value = ? AND level_value > 0 AND level_value <= ?";
    try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
      ps.setString(1, STATUS_EXPIRED);
      ps.setLong(2, nowMillis);
      ps.setInt(3, characterId);
      ps.setString(4, STATE_RETURN_BENEFIT);
      ps.setString(5, currentType);
      ps.setLong(6, nowEpochSeconds);
      return ps.executeUpdate() == 1 ? currentType : null;
    }
  }

  private static boolean hasCharacterRow(Connection conn, int characterId) throws SQLException {
    try (PreparedStatement ps =
            conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='game_character'");
        ResultSet rs = ps.executeQuery()) {
      if (!rs.next()) {
        return false;
      }
    }
    String sql =
        TradeModels.columnExists(conn, "game_character", "delete_at")
            ? "SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL"
            : "SELECT 1 FROM game_character WHERE id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void rejectExpireReturn(Packet packet, Map<String, Object> overrides) {
    overrides.put("BenefitType", "");
    SocialBody.reject(packet, overrides);
  }
}
