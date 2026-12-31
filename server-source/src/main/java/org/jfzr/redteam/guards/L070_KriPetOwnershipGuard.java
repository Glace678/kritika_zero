/* 【模块职责】提供 KriPet 活动宠物稳定序列号归属绑定、活跃库存校验、活跃远征互斥与不可伪造奖励去重键生成。
 * 【上游入口与下游输出】供 P12KriPetEventService 事务内单行挂载调用；读写 l070_kripet_index_binding 并校验 p19/inventory/p9。
 * 【线程模型与不变量】全静态无状态方法，复用调用方 SQLite 事务连接，不吞 SQLException；已绑定 petIndex 不可漂移。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改绑定、库存存活或远征口径后运行 build.py 与 L070_KriPetOwnershipFuzzTest 回归。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12KriPetEventService;

/**
 * Standalone L070 defense capsule for KriPet (0xF695 / 0xA5C1) stable serial ownership binding,
 * inventory liveness verification, active expedition mutual-exclusion, and canonical reward keys.
 */
public final class L070_KriPetOwnershipGuard {
  private static final String TABLE_PET_INSTANCE = "p19_pet_instance";
  private static final String TABLE_INVENTORY = "character_inventory";
  private static final String TABLE_EXPLORE_BINDING = "p9_explore_pet_binding";
  private static final String TABLE_KRIPET_GROWTH = "p12_kripet_growth";
  private static final String TABLE_INDEX_BINDING = "l070_kripet_index_binding";
  private static final String TABLE_GAME_CHARACTER = "game_character";
  private static final String REWARD_KEY_PREFIX = "kripet_evolve_reward:serial_";

  private static final String INDEX_BINDING_DDL =
      "CREATE TABLE IF NOT EXISTS l070_kripet_index_binding ("
          + "character_id INTEGER NOT NULL,"
          + "pet_index INTEGER NOT NULL,"
          + "pet_serial INTEGER NOT NULL CHECK(pet_serial > 0),"
          + "pet_id TEXT NOT NULL,"
          + "updated_at INTEGER NOT NULL DEFAULT 0,"
          + "PRIMARY KEY (character_id, pet_index),"
          + "UNIQUE (character_id, pet_serial))";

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

  private record OwnedPetCandidate(long petSerial, String petId) {}

  private record InventorySchema(
      boolean exists,
      boolean hasCharacterId,
      boolean hasSerialHi,
      boolean hasSlotIndex,
      boolean hasStackCount,
      boolean hasExpireTime) {}

  private L070_KriPetOwnershipGuard() {}

  /**
   * Resolves {@code petIndex} to an active owned pet anchored to an immutable {@code pet_serial}
   * binding so inserting or deleting lower-serial pets never causes {@code p12_kripet_growth}
   * drift.
   */
  public static Optional<ResolvedPet> resolveOwnedPetForIndex(
      Connection conn, int characterId, int petIndex) throws SQLException {
    if (conn == null || characterId <= 0 || !isValidPetIndex(petIndex)) {
      return Optional.empty();
    }
    if (!TradeModels.tableExists(conn, TABLE_PET_INSTANCE)) {
      return Optional.empty();
    }
    InventorySchema inventory = probeInventorySchema(conn);
    long boundSerial = findBoundPetSerial(conn, characterId, petIndex);
    if (boundSerial > 0L) {
      return verifyBoundPetSerial(conn, characterId, petIndex, boundSerial, inventory);
    }
    return bindNewPetForIndex(conn, characterId, petIndex, inventory);
  }

  /**
   * Checks whether the resolved pet is currently bound to an active expedition in
   * {@code p9_explore_pet_binding}, enforcing {@code state='ACTIVE'} when present and covering
   * concrete 64-bit {@code pet_serial}, same-character, and cross-character account dispatches.
   */
  public static boolean isResolvedPetInExpedition(
      Connection conn, int characterId, ResolvedPet pet) throws SQLException {
    if (conn == null || characterId <= 0 || pet == null) {
      return false;
    }
    if (!TradeModels.tableExists(conn, TABLE_EXPLORE_BINDING)) {
      return false;
    }
    String activeClause = activeStateClause(conn);
    String ownerCol = resolveExploreOwnerColumn(conn);
    boolean hasPetId = TradeModels.columnExists(conn, TABLE_EXPLORE_BINDING, "pet_id");
    long accountId = resolveExploreAccountId(conn, characterId);

    if (ownerCol != null && hasPetId && accountId > 0L) {
      String sql =
          "SELECT 1 FROM p9_explore_pet_binding WHERE ((pet_serial > 0 AND pet_serial = ?) "
              + "OR ((" + ownerCol + " = ? OR (account_id > 0 AND account_id = ?)) AND pet_id = ?))"
              + activeClause
              + " LIMIT 1";
      return queryRowExists(conn, sql, pet.petSerial(), characterId, accountId, pet.petId());
    }
    if (ownerCol != null && hasPetId) {
      String sql =
          "SELECT 1 FROM p9_explore_pet_binding WHERE ((pet_serial > 0 AND pet_serial = ?) "
              + "OR (" + ownerCol + " = ? AND pet_id = ?))"
              + activeClause
              + " LIMIT 1";
      return queryRowExists(conn, sql, pet.petSerial(), characterId, pet.petId());
    }
    if (accountId > 0L && hasPetId) {
      String sql =
          "SELECT 1 FROM p9_explore_pet_binding WHERE ((pet_serial > 0 AND pet_serial = ?) "
              + "OR (account_id > 0 AND account_id = ? AND pet_id = ?))"
              + activeClause
              + " LIMIT 1";
      return queryRowExists(conn, sql, pet.petSerial(), accountId, pet.petId());
    }
    if (ownerCol != null) {
      String sql =
          "SELECT 1 FROM p9_explore_pet_binding WHERE "
              + ownerCol
              + " = ? AND pet_serial > 0 AND pet_serial = ?"
              + activeClause
              + " LIMIT 1";
      return queryRowExists(conn, sql, characterId, pet.petSerial());
    }
    String sql =
        "SELECT 1 FROM p9_explore_pet_binding WHERE pet_serial > 0 AND pet_serial = ?"
            + activeClause
            + " LIMIT 1";
    return queryRowExists(conn, sql, pet.petSerial());
  }

  /** Builds an unforgeable evolution reward deduplication key anchored to real {@code pet_serial}. */
  public static String buildCanonicalRewardKey(ResolvedPet pet, int stage) {
    if (pet == null) {
      throw new IllegalArgumentException("resolved pet must not be null");
    }
    if (stage < 1 || stage > P12KriPetEventService.MAX_STAGE) {
      throw new IllegalArgumentException("invalid evolution stage: " + stage);
    }
    return REWARD_KEY_PREFIX + pet.petSerial() + ":stage_" + stage;
  }

  /** Convenience overload for 1-line wiring in {@code recordEvolutionRewardInTx}. */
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
   * verifies stable active pet ownership and rejects if the resolved pet is on an active
   * expedition.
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

  private static long findBoundPetSerial(Connection conn, int characterId, int petIndex)
      throws SQLException {
    if (TradeModels.tableExists(conn, TABLE_KRIPET_GROWTH)
        && TradeModels.columnExists(conn, TABLE_KRIPET_GROWTH, "pet_serial")) {
      long fromGrowth =
          querySinglePositiveLong(
              conn,
              "SELECT pet_serial FROM p12_kripet_growth "
                  + "WHERE character_id = ? AND pet_index = ? AND pet_serial > 0 LIMIT 1",
              characterId,
              petIndex);
      if (fromGrowth > 0L) {
        return fromGrowth;
      }
    }
    if (!TradeModels.tableExists(conn, TABLE_INDEX_BINDING)) {
      return 0L;
    }
    return querySinglePositiveLong(
        conn,
        "SELECT pet_serial FROM l070_kripet_index_binding "
            + "WHERE character_id = ? AND pet_index = ? AND pet_serial > 0 LIMIT 1",
        characterId,
        petIndex);
  }

  private static Optional<ResolvedPet> verifyBoundPetSerial(
      Connection conn, int characterId, int petIndex, long boundSerial, InventorySchema inventory)
      throws SQLException {
    String sql =
        "SELECT pet_serial, pet_id FROM p19_pet_instance "
            + "WHERE character_id = ? AND pet_serial = ? LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setLong(2, boundSerial);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        long petSerial = rows.getLong(1);
        String petId = rows.getString(2);
        if (petSerial <= 0L || petId == null || petId.isBlank()) {
          return Optional.empty();
        }
        if (!isInventoryEntryAlive(conn, characterId, petSerial, inventory)) {
          return Optional.empty();
        }
        return Optional.of(new ResolvedPet(characterId, petIndex, petSerial, petId));
      }
    }
  }

  private static Optional<ResolvedPet> bindNewPetForIndex(
      Connection conn, int characterId, int petIndex, InventorySchema inventory)
      throws SQLException {
    List<OwnedPetCandidate> activePets = loadActiveOwnedPets(conn, characterId, inventory);
    if (petIndex >= activePets.size()) {
      return Optional.empty();
    }
    Set<Long> boundSerials = loadBoundSerialsForCharacter(conn, characterId);
    OwnedPetCandidate chosen = pickUnboundCandidate(activePets, petIndex, boundSerials);
    if (chosen == null) {
      return Optional.empty();
    }
    persistIndexBinding(conn, characterId, petIndex, chosen);
    return Optional.of(new ResolvedPet(characterId, petIndex, chosen.petSerial(), chosen.petId()));
  }

  private static List<OwnedPetCandidate> loadActiveOwnedPets(
      Connection conn, int characterId, InventorySchema inventory) throws SQLException {
    String sql =
        "SELECT pet_serial, pet_id FROM p19_pet_instance "
            + "WHERE character_id = ? ORDER BY pet_serial ASC";
    List<OwnedPetCandidate> result = new ArrayList<>();
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          long petSerial = rows.getLong(1);
          String petId = rows.getString(2);
          if (petSerial > 0L
              && petId != null
              && !petId.isBlank()
              && isInventoryEntryAlive(conn, characterId, petSerial, inventory)) {
            result.add(new OwnedPetCandidate(petSerial, petId.trim()));
          }
        }
      }
    }
    return result;
  }

  private static Set<Long> loadBoundSerialsForCharacter(Connection conn, int characterId)
      throws SQLException {
    Set<Long> bound = new HashSet<>();
    if (TradeModels.tableExists(conn, TABLE_KRIPET_GROWTH)
        && TradeModels.columnExists(conn, TABLE_KRIPET_GROWTH, "pet_serial")) {
      collectBoundSerials(
          conn,
          "SELECT pet_serial FROM p12_kripet_growth WHERE character_id = ? AND pet_serial > 0",
          characterId,
          bound);
    }
    if (TradeModels.tableExists(conn, TABLE_INDEX_BINDING)) {
      collectBoundSerials(
          conn,
          "SELECT pet_serial FROM l070_kripet_index_binding "
              + "WHERE character_id = ? AND pet_serial > 0",
          characterId,
          bound);
    }
    return bound;
  }

  private static void collectBoundSerials(
      Connection conn, String sql, int characterId, Set<Long> out) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          long serial = rows.getLong(1);
          if (serial > 0L) {
            out.add(serial);
          }
        }
      }
    }
  }

  private static OwnedPetCandidate pickUnboundCandidate(
      List<OwnedPetCandidate> activePets, int petIndex, Set<Long> boundSerials) {
    OwnedPetCandidate positional = activePets.get(petIndex);
    if (!boundSerials.contains(positional.petSerial())) {
      return positional;
    }
    for (OwnedPetCandidate candidate : activePets) {
      if (!boundSerials.contains(candidate.petSerial())) {
        return candidate;
      }
    }
    return null;
  }

  private static void persistIndexBinding(
      Connection conn, int characterId, int petIndex, OwnedPetCandidate candidate)
      throws SQLException {
    if (conn.isReadOnly()) {
      return;
    }
    if (!TradeModels.tableExists(conn, TABLE_INDEX_BINDING)) {
      try (Statement st = conn.createStatement()) {
        st.execute(INDEX_BINDING_DDL);
      }
    }
    String sql =
        "INSERT OR IGNORE INTO l070_kripet_index_binding "
            + "(character_id, pet_index, pet_serial, pet_id, updated_at) "
            + "VALUES (?, ?, ?, ?, ?)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, petIndex);
      stmt.setLong(3, candidate.petSerial());
      stmt.setString(4, candidate.petId());
      stmt.setLong(5, System.currentTimeMillis());
      stmt.executeUpdate();
    }
  }

  private static InventorySchema probeInventorySchema(Connection conn) throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_INVENTORY)
        || !TradeModels.columnExists(conn, TABLE_INVENTORY, "item_serial")) {
      return new InventorySchema(false, false, false, false, false, false);
    }
    return new InventorySchema(
        true,
        TradeModels.columnExists(conn, TABLE_INVENTORY, "character_id"),
        TradeModels.columnExists(conn, TABLE_INVENTORY, "item_serial_hi"),
        TradeModels.columnExists(conn, TABLE_INVENTORY, "slot_index"),
        TradeModels.columnExists(conn, TABLE_INVENTORY, "stack_count"),
        TradeModels.columnExists(conn, TABLE_INVENTORY, "expire_time"));
  }

  private static boolean isInventoryEntryAlive(
      Connection conn, int characterId, long petSerial, InventorySchema schema) throws SQLException {
    if (!schema.exists()) {
      return true;
    }
    String serialMatch = buildSerialMatchPredicate(schema.hasSerialHi());
    String existsSql = "SELECT 1 FROM character_inventory WHERE " + serialMatch + " LIMIT 1";
    boolean rowPresent =
        schema.hasSerialHi()
            ? queryRowExists(conn, existsSql, petSerial, petSerial)
            : queryRowExists(conn, existsSql, petSerial);
    if (!rowPresent) {
      return true;
    }
    StringBuilder sql = new StringBuilder("SELECT 1 FROM character_inventory WHERE ");
    sql.append(serialMatch);
    List<Object> params = new ArrayList<>(3);
    params.add(petSerial);
    if (schema.hasSerialHi()) {
      params.add(petSerial);
    }
    if (schema.hasCharacterId()) {
      sql.append(" AND character_id = ?");
      params.add(characterId);
    }
    if (schema.hasSlotIndex()) {
      sql.append(" AND slot_index >= 0");
    }
    if (schema.hasStackCount()) {
      sql.append(" AND stack_count > 0");
    }
    if (schema.hasExpireTime()) {
      sql.append(" AND (COALESCE(expire_time, '') = '' OR julianday(expire_time) > julianday('now'))");
    }
    sql.append(" LIMIT 1");
    return queryRowExists(conn, sql.toString(), params.toArray());
  }

  private static String buildSerialMatchPredicate(boolean hasSerialHi) {
    if (hasSerialHi) {
      return "((COALESCE(item_serial_hi, 0) = 0 AND item_serial = ?)"
          + " OR ((COALESCE(item_serial_hi, 0) << 32) | (item_serial & 4294967295)) = ?)";
    }
    return "item_serial = ?";
  }

  private static String activeStateClause(Connection conn) throws SQLException {
    if (TradeModels.columnExists(conn, TABLE_EXPLORE_BINDING, "state")) {
      return " AND UPPER(COALESCE(state, '')) = 'ACTIVE'";
    }
    return "";
  }

  private static String resolveExploreOwnerColumn(Connection conn) throws SQLException {
    if (TradeModels.columnExists(conn, TABLE_EXPLORE_BINDING, "owner")) {
      return "owner";
    }
    if (TradeModels.columnExists(conn, TABLE_EXPLORE_BINDING, "character_id")) {
      return "character_id";
    }
    if (TradeModels.columnExists(conn, TABLE_EXPLORE_BINDING, "owner_character_id")) {
      return "owner_character_id";
    }
    return null;
  }

  private static long resolveExploreAccountId(Connection conn, int characterId)
      throws SQLException {
    if (!TradeModels.columnExists(conn, TABLE_EXPLORE_BINDING, "account_id")) {
      return 0L;
    }
    if (!TradeModels.tableExists(conn, TABLE_GAME_CHARACTER)
        || !TradeModels.columnExists(conn, TABLE_GAME_CHARACTER, "account_id")) {
      return 0L;
    }
    return querySinglePositiveLong(
        conn, "SELECT COALESCE(account_id, 0) FROM game_character WHERE id = ? LIMIT 1", characterId);
  }

  private static long querySinglePositiveLong(Connection conn, String sql, Object... params)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      bindParams(stmt, params);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return 0L;
        }
        long value = rows.getLong(1);
        return value > 0L ? value : 0L;
      }
    }
  }

  private static boolean queryRowExists(Connection conn, String sql, Object... params)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      bindParams(stmt, params);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void bindParams(PreparedStatement stmt, Object... params) throws SQLException {
    for (int i = 0; i < params.length; i++) {
      Object p = params[i];
      if (p instanceof Integer intVal) {
        stmt.setInt(i + 1, intVal);
      } else if (p instanceof Long longVal) {
        stmt.setLong(i + 1, longVal);
      } else {
        stmt.setString(i + 1, String.valueOf(p));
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
