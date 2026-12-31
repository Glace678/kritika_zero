/* 【模块职责】提供 KriPet 活动宠物归属解析、真实宠远征互斥校验与基于 pet_serial 的不可伪造奖励去重键生成。
 * 【上游入口与下游输出】供 P12KriPetEventService 事务内单行挂载调用；只读查询 p19_pet_instance 与 p9_explore_pet_binding。
 * 【线程模型与不变量】全静态无状态纯函数，复用调用方 SQLite 事务连接，不改写任何表结构或业务状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改映射序或去重键格式后运行 build.py 与 L070_KriPetOwnershipFuzzTest 回归。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12KriPetEventService;

/**
 * Standalone L070 defense capsule for KriPet (0xF695 / 0xA5C1) ownership resolution,
 * expedition mutual-exclusion matching, and canonical evolution reward deduplication.
 */
public final class L070_KriPetOwnershipGuard {
  private static final String TABLE_PET_INSTANCE = "p19_pet_instance";
  private static final String TABLE_EXPLORE_BINDING = "p9_explore_pet_binding";
  private static final String REWARD_KEY_PREFIX = "kripet_evolve_reward:serial_";

  public record ResolvedPet(int characterId, int petIndex, long petSerial, String petId) {
    public ResolvedPet {
      if (characterId <= 0) {
        throw new IllegalArgumentException("characterId must be positive");
      }
      if (petIndex < 0 || petIndex > P12KriPetEventService.MAX_PET_INDEX) {
        throw new IllegalArgumentException("petIndex out of range: " + petIndex);
      }
      if (petSerial <= 0L) {
        throw new IllegalArgumentException("petSerial must be positive");
      }
      if (petId == null || petId.isBlank()) {
        throw new IllegalArgumentException("petId must be non-blank");
      }
      petId = petId.trim();
    }
  }

  private L070_KriPetOwnershipGuard() {}

  /**
   * Resolves a client-supplied {@code petIndex} to an authoritative pet instance owned by
   * {@code characterId} in {@code p19_pet_instance} ordered deterministically by {@code pet_serial ASC}.
   */
  public static Optional<ResolvedPet> resolveOwnedPetForIndex(
      Connection conn, int characterId, int petIndex) throws SQLException {
    if (conn == null || characterId <= 0 || !isValidPetIndex(petIndex)) {
      return Optional.empty();
    }
    if (!TradeModels.tableExists(conn, TABLE_PET_INSTANCE)) {
      return Optional.empty();
    }
    String sql =
        "SELECT pet_serial, pet_id FROM p19_pet_instance "
            + "WHERE character_id = ? ORDER BY pet_serial ASC LIMIT 1 OFFSET ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, petIndex);
      try (ResultSet rows = stmt.executeQuery()) {
        return readResolvedPet(rows, characterId, petIndex);
      }
    }
  }

  /**
   * Checks whether the resolved pet is currently bound to an active expedition in
   * {@code p9_explore_pet_binding}, matching both collection-only ({@code pet_serial = 0})
   * and concrete 64-bit {@code pet_serial} rows.
   */
  public static boolean isResolvedPetInExpedition(
      Connection conn, int characterId, ResolvedPet pet) throws SQLException {
    if (conn == null || characterId <= 0 || pet == null) {
      return false;
    }
    if (!TradeModels.tableExists(conn, TABLE_EXPLORE_BINDING)) {
      return false;
    }
    boolean hasOwner = TradeModels.columnExists(conn, TABLE_EXPLORE_BINDING, "owner");
    boolean hasCharId = TradeModels.columnExists(conn, TABLE_EXPLORE_BINDING, "character_id");
    boolean hasPetId = TradeModels.columnExists(conn, TABLE_EXPLORE_BINDING, "pet_id");
    if (hasOwner && hasPetId) {
      return queryExpeditionByOwnerAndPet(conn, "owner", characterId, pet);
    }
    if (hasCharId && hasPetId) {
      return queryExpeditionByOwnerAndPet(conn, "character_id", characterId, pet);
    }
    if (hasOwner) {
      return queryExpeditionByOwnerSerialOnly(conn, "owner", characterId, pet.petSerial());
    }
    if (hasCharId) {
      return queryExpeditionByOwnerSerialOnly(conn, "character_id", characterId, pet.petSerial());
    }
    return queryExpeditionBySerialFallback(conn, pet.petSerial());
  }

  /**
   * Builds an unforgeable milestone reward deduplication key anchored to the real
   * {@code pet_serial} instead of the mutable or virtual {@code petIndex}.
   */
  public static String buildCanonicalRewardKey(ResolvedPet pet, int stage) {
    if (pet == null) {
      throw new IllegalArgumentException("resolved pet must not be null");
    }
    if (stage < 1 || stage > P12KriPetEventService.MAX_STAGE) {
      throw new IllegalArgumentException("invalid evolution stage: " + stage);
    }
    return REWARD_KEY_PREFIX + pet.petSerial() + ":stage_" + stage;
  }

  /**
   * Convenience overload for 1-line wiring in {@code recordEvolutionRewardInTx} when the caller
   * has not passed the {@link ResolvedPet} instance through its method signature.
   */
  public static String buildCanonicalRewardKey(
      Connection conn, int characterId, int petIndex, int stage) throws SQLException {
    ResolvedPet pet =
        resolveOwnedPetForIndex(conn, characterId, petIndex)
            .orElseThrow(
                () ->
                    new BusinessRejectionException(
                        "character does not own kripet at index=" + petIndex));
    return buildCanonicalRewardKey(pet, stage);
  }

  /**
   * Single-line transactional guard for {@code applyFeedInTx} and {@code applyEvolveInTx}:
   * verifies real pet ownership and rejects if the resolved pet is currently on expedition.
   */
  public static ResolvedPet requireOwnedPetAndNotOnExpedition(
      Connection conn, int characterId, int petIndex, AtomicInteger rejectCode) throws SQLException {
    Optional<ResolvedPet> resolved = resolveOwnedPetForIndex(conn, characterId, petIndex);
    if (resolved.isEmpty()) {
      setRejectCode(rejectCode, P12KriPetEventService.RESULT_INVALID_REQUEST);
      throw new BusinessRejectionException("character does not own kripet at index=" + petIndex);
    }
    ResolvedPet pet = resolved.get();
    if (isResolvedPetInExpedition(conn, characterId, pet)) {
      setRejectCode(rejectCode, P12KriPetEventService.RESULT_PET_ON_EXPEDITION);
      throw new BusinessRejectionException(
          "kripet is currently on expedition: serial=" + pet.petSerial());
    }
    return pet;
  }

  private static Optional<ResolvedPet> readResolvedPet(
      ResultSet rows, int characterId, int petIndex) throws SQLException {
    if (!rows.next()) {
      return Optional.empty();
    }
    long petSerial = rows.getLong(1);
    String petId = rows.getString(2);
    if (petSerial <= 0L || petId == null || petId.isBlank()) {
      return Optional.empty();
    }
    return Optional.of(new ResolvedPet(characterId, petIndex, petSerial, petId));
  }

  private static boolean queryExpeditionByOwnerAndPet(
      Connection conn, String ownerCol, int characterId, ResolvedPet pet) throws SQLException {
    String sql =
        "SELECT 1 FROM p9_explore_pet_binding "
            + "WHERE "
            + ownerCol
            + " = ? AND (pet_id = ? OR (pet_serial > 0 AND pet_serial = ?)) LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, pet.petId());
      stmt.setLong(3, pet.petSerial());
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean queryExpeditionByOwnerSerialOnly(
      Connection conn, String ownerCol, int characterId, long petSerial) throws SQLException {
    String sql =
        "SELECT 1 FROM p9_explore_pet_binding "
            + "WHERE "
            + ownerCol
            + " = ? AND pet_serial > 0 AND pet_serial = ? LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setLong(2, petSerial);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean queryExpeditionBySerialFallback(Connection conn, long petSerial)
      throws SQLException {
    String sql =
        "SELECT 1 FROM p9_explore_pet_binding WHERE pet_serial > 0 AND pet_serial = ? LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, petSerial);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean isValidPetIndex(int petIndex) {
    return petIndex >= 0 && petIndex <= P12KriPetEventService.MAX_PET_INDEX;
  }

  private static void setRejectCode(AtomicInteger rejectCode, int code) {
    if (rejectCode != null) {
      rejectCode.set(code);
    }
  }
}
