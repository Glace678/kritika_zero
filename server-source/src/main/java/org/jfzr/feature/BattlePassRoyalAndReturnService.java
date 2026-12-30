/* 【模块职责】集中处理战令尊享绑定(0xF250)、战令分档领奖门禁(0x9ECF)与回归权益到期状态机(0x2DAA)。
 * 【上游入口与下游输出】P12ProgressionMiscService 委派请求；同事务核验并更新 p12_cashshop_entitlement、p12_player_preferences、p12_progression_state 与 p12_event_progress。
 * 【线程模型与不变量】所有资格校验与状态变更均在 P12WaveStateDao.runAtomic 单事务内完成；未付费绝不激活尊享或发放 2..10 档奖励，无有效到期权益绝不覆写 return_benefit。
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
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

/**
 * Authoritative entitlement gating for Battle Pass Royal activation/claims and return-benefit
 * expiration state transitions.
 */
final class BattlePassRoyalAndReturnService {
  private static final String STATE_BATTLE_PASS_ROYAL = "battle_pass_royal";
  private static final String STATE_RETURN_BENEFIT = "return_benefit";
  private static final String PREF_BATTLE_PASS_PURCHASED = "battle_pass_purchased";
  private static final String EVENT_BATTLE_PASS_REWARD = "battle_pass_reward";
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

  static void handleBattlePassReward(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] body = packet.body();
    if (body == null || body.length < 4) {
      markBattlePassRejected(overrides, 1, 0);
      return;
    }
    int grade = 1;
    int requestedStep;
    if (body.length >= 8) {
      PacketReader reader = new PacketReader(body);
      grade = (int) reader.u32();
      requestedStep = (int) reader.u32();
    } else {
      requestedStep = (int) new PacketReader(body).u32();
    }
    if (characterId <= 0 || grade < 1 || grade > 10 || requestedStep < 0 || requestedStep > 1000) {
      markBattlePassRejected(overrides, Math.max(1, grade), Math.max(0, requestedStep));
      return;
    }
    final int targetGrade = grade;
    final int explicitStep = requestedStep;
    long nowMillis = System.currentTimeMillis();
    ProgressionRewardGrantor.GrantResult result =
        stateDao.runAtomic(
            true,
            conn -> claimBattlePassAtomic(conn, characterId, targetGrade, explicitStep, nowMillis));
    if (result == null) {
      markBattlePassRejected(overrides, targetGrade, explicitStep);
      return;
    }
    int resolvedStep =
        Integer.parseInt(result.rewardKey().substring(result.rewardKey().indexOf("_s") + 2));
    overrides.put("Result", 0);
    overrides.put("Grade", targetGrade);
    overrides.put("Level", resolvedStep);
    overrides.put("RewardGranted", result.newlyClaimed());
    overrides.put("GoldGranted", result.goldGranted());
    overrides.put("DuplicateClaim", !result.newlyClaimed());
  }

  static void handleExpireReturn(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides) {
    String requestedType;
    try {
      requestedType = parseOptionalBenefitType(packet);
    } catch (BusinessRejectionException rejected) {
      rejectExpireReturn(packet, overrides);
      return;
    }
    if (characterId <= 0) {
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
    if (!hasBattlePassPurchaseEntitlement(conn, characterId, nowMillis)) {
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
    BattlePassRewardService.SeasonConfig season = BattlePassRewardService.resolveActiveSeason(conn);
    String seasonId = season == null ? BattlePassRewardService.DEFAULT_SEASON : season.seasonId();
    if (TradeModels.tableExists(conn, "battle_pass_progress")) {
      BattlePassRewardService.unlockGrade(
          conn, characterId, seasonId, BattlePassRewardService.PAID_GRADE, true);
    }
    BattlePassRewardService.DailySyncResult synced =
        BattlePassRewardService.syncProgressFromDailyTodo(conn, characterId, season);
    Packet syncPush =
        BattlePassRewardService.buildSyncBattlePassPush(
            conn, characterId, season, synced.bpPoints());
    return new RoyalSelectOutcome(true, synced.bpPoints(), synced.unlockedStep(), syncPush);
  }

  private static ProgressionRewardGrantor.GrantResult claimBattlePassAtomic(
      Connection conn, int characterId, int targetGrade, int explicitStep, long nowMillis)
      throws SQLException {
    if (!hasCharacterRow(conn, characterId)) {
      return null;
    }
    if (targetGrade >= 2 && !hasPaidRoyalAccess(conn, characterId, nowMillis)) {
      return null;
    }
    int step = explicitStep > 0 ? explicitStep : nextBattlePassStep(conn, characterId);
    ProgressionRewardGrantor.GrantResult granted;
    try {
      granted = ProgressionRewardGrantor.grantBattlePassReward(conn, characterId, targetGrade, step);
    } catch (SQLException ex) {
      throw ex;
    } catch (Exception ex) {
      throw new SQLException("Battle pass reward grant failed", ex);
    }
    if (granted.newlyClaimed()) {
      recordBattlePassProgress(conn, characterId, step);
    }
    return granted;
  }

  private static boolean hasPaidRoyalAccess(Connection conn, int characterId, long nowMillis)
      throws SQLException {
    return hasBattlePassPurchaseEntitlement(conn, characterId, nowMillis)
        && hasBattlePassRoyalSelected(conn, characterId);
  }

  private static boolean hasBattlePassPurchaseEntitlement(
      Connection conn, int characterId, long nowMillis) throws SQLException {
    String entitlementSql =
        "SELECT 1 FROM p12_cashshop_entitlement "
            + "WHERE character_id = ? AND product_key LIKE 'battle_pass:%' "
            + "AND quantity > 0 AND (expires_at = 0 OR expires_at > ?) LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(entitlementSql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, nowMillis);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return true;
        }
      }
    }
    String prefSql =
        "SELECT 1 FROM p12_player_preferences "
            + "WHERE character_id = ? AND pref_key = ? AND pref_value = 'true' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(prefSql)) {
      ps.setInt(1, characterId);
      ps.setString(2, PREF_BATTLE_PASS_PURCHASED);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasBattlePassRoyalSelected(Connection conn, int characterId)
      throws SQLException {
    String sql =
        "SELECT 1 FROM p12_progression_state "
            + "WHERE character_id = ? AND state_key = ? "
            + "AND state_value = ? AND level_value > 0 LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, STATE_BATTLE_PASS_ROYAL);
      ps.setString(3, STATUS_SELECTED);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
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
      Connection conn,
      int characterId,
      String requestedType,
      long nowEpochSeconds,
      long nowMillis)
      throws SQLException {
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
        "UPDATE p12_progression_state "
            + "SET state_value = ?, level_value = 0, updated_at = ? "
            + "WHERE character_id = ? AND state_key = ? "
            + "AND state_value = ? AND level_value > 0 AND level_value <= ?";
    try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
      ps.setString(1, STATUS_EXPIRED);
      ps.setLong(2, nowMillis);
      ps.setInt(3, characterId);
      ps.setString(4, STATE_RETURN_BENEFIT);
      ps.setString(5, currentType);
      ps.setLong(6, nowEpochSeconds);
      if (ps.executeUpdate() != 1) {
        return null;
      }
    }
    return currentType;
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
    try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int nextBattlePassStep(Connection conn, int characterId) throws SQLException {
    String sql =
        "SELECT progress_value FROM p12_event_progress WHERE character_id=? AND event_key=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, EVENT_BATTLE_PASS_REWARD);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) + 1 : 1;
      }
    }
  }

  private static void recordBattlePassProgress(Connection conn, int characterId, int step)
      throws SQLException {
    String sql =
        "INSERT INTO p12_event_progress(character_id,event_key,progress_value,updated_at) "
            + "VALUES(?,?,?,unixepoch()) ON CONFLICT(character_id,event_key) "
            + "DO UPDATE SET progress_value=MAX(progress_value,excluded.progress_value),"
            + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, EVENT_BATTLE_PASS_REWARD);
      ps.setInt(3, step);
      ps.executeUpdate();
    }
  }

  private static void markBattlePassRejected(Map<String, Object> overrides, int grade, int step) {
    overrides.put("Result", 1);
    overrides.put("Grade", grade);
    overrides.put("Level", step);
    overrides.put("RewardGranted", false);
    overrides.put("GoldGranted", 0L);
    overrides.put("DuplicateClaim", false);
  }

  private static void rejectExpireReturn(Packet packet, Map<String, Object> overrides) {
    overrides.put("BenefitType", "");
    SocialBody.reject(packet, overrides);
  }
}
