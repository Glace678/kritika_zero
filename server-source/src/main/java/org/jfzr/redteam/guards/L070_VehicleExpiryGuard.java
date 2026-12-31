// 【模块职责】独立坐骑到期回收守卫胶囊，统一封装跨主城过期对账、重登进城恢复与主城移速倍率查询。
// 【上游入口与下游输出】供 CrossStageTransfer / StageLifecycleRouter / 移动校验热点单行接线，底层复用 VehicleValidationService 权威校验与清库能力。
// 【线程模型与不变量】无状态纯静态工具类；支持注入 Clock；未骑乘切图零写库零冗余下马包；SQL 异常向上抛出不吞错。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止拷贝重写 VehicleRideStore 持有权 SQL，改动后运行 L070_VehicleExpiryFuzzTest 与 VehicleRideStateRegression。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.feature.VehicleValidationService;
import org.jfzr.protocol.Packet;

/**
 * Stateless guard capsule for town-to-town vehicle expiry reconciliation, town entry restoration,
 * and town move-speed multiplier lookup. Delegates ownership validation, expiry checks, and
 * atomic SQLite cleanup to {@link VehicleValidationService}.
 */
public final class L070_VehicleExpiryGuard {
  public record TransferReconcileResult(
      boolean dismounted, int vehicleHash, Packet dismountPacket) {}

  private static final TransferReconcileResult NO_CHANGE =
      new TransferReconcileResult(false, 0, null);

  private static final String SQL_HAS_RIDE_STATE_TABLE =
      "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p14_vehicle_ride_state' LIMIT 1";

  private static final String SQL_IS_MOUNTED =
      "SELECT mounted, vehicle_hash FROM p14_vehicle_ride_state WHERE character_id=?";

  private L070_VehicleExpiryGuard() {}

  public static TransferReconcileResult reconcileTownRideOnTransfer(
      Database db, long characterId, int playerSerial, boolean targetTownScene) {
    return reconcileTownRideOnTransfer(
        db, characterId, playerSerial, targetTownScene, Clock.systemUTC());
  }

  public static TransferReconcileResult reconcileTownRideOnTransfer(
      Database db, long characterId, int playerSerial, boolean targetTownScene, Clock clock) {
    if (db == null || characterId <= 0) {
      return NO_CHANGE;
    }
    Clock effectiveClock = normalizeClock(clock);
    if (!targetTownScene) {
      return reconcileNonTownTransfer(db, characterId, playerSerial, effectiveClock);
    }
    if (!isCurrentlyMounted(db, characterId)) {
      return NO_CHANGE;
    }
    int effectiveSerial = playerSerial > 0 ? playerSerial : 1;
    VehicleValidationService.RideOutcome outcome =
        VehicleValidationService.restoreRideState(
            db, characterId, effectiveSerial, effectiveClock);
    if (outcome.allowed() && outcome.vehicleHash() != 0) {
      return new TransferReconcileResult(false, outcome.vehicleHash(), null);
    }
    Packet dismountPacket = playerSerial > 0 ? outcome.replyPacket() : null;
    return new TransferReconcileResult(true, 0, dismountPacket);
  }

  public static VehicleValidationService.RideOutcome restoreOnTownEntry(
      Database db, long characterId, int playerSerial) {
    return restoreOnTownEntry(db, characterId, playerSerial, Clock.systemUTC());
  }

  public static VehicleValidationService.RideOutcome restoreOnTownEntry(
      Database db, long characterId, int playerSerial, Clock clock) {
    return VehicleValidationService.restoreRideState(
        db, characterId, playerSerial, normalizeClock(clock));
  }

  public static float effectiveTownMoveSpeedMultiplier(
      Database db,
      long characterId,
      boolean townScene,
      Map<String, Float> staticSpeedMultipliers) {
    return effectiveTownMoveSpeedMultiplier(
        db, characterId, townScene, staticSpeedMultipliers, Clock.systemUTC());
  }

  public static float effectiveTownMoveSpeedMultiplier(
      Database db,
      long characterId,
      boolean townScene,
      Map<String, Float> staticSpeedMultipliers,
      Clock clock) {
    return VehicleValidationService.queryMoveSpeedMultiplier(
        db, characterId, townScene, staticSpeedMultipliers, normalizeClock(clock));
  }

  private static TransferReconcileResult reconcileNonTownTransfer(
      Database db, long characterId, int playerSerial, Clock clock) {
    boolean cleared =
        VehicleValidationService.clearRideStateOnSceneChange(db, characterId, false, clock);
    if (!cleared) {
      return NO_CHANGE;
    }
    Packet dismountPacket =
        playerSerial > 0
            ? VehicleValidationService.buildRidePacket(
                VehicleValidationService.RESULT_OK, playerSerial, 0)
            : null;
    return new TransferReconcileResult(true, 0, dismountPacket);
  }

  private static boolean isCurrentlyMounted(Database db, long characterId) {
    try (Connection connection = db.open()) {
      if (!hasRideStateTable(connection)) {
        return false;
      }
      return readMountedFlag(connection, characterId);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to inspect vehicle ride state before transfer", ex);
    }
  }

  private static boolean hasRideStateTable(Connection connection) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(SQL_HAS_RIDE_STATE_TABLE);
        ResultSet rs = ps.executeQuery()) {
      return rs.next();
    }
  }

  private static boolean readMountedFlag(Connection connection, long characterId)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(SQL_IS_MOUNTED)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) != 0 && rs.getInt(2) != 0;
      }
    }
  }

  private static Clock normalizeClock(Clock clock) {
    return clock == null ? Clock.systemUTC() : clock;
  }
}
