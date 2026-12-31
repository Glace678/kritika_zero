/* 【模块职责】为宠物进化与变换协议提供独立材料防线胶囊，统一约束非负槽位与未过期材料谓词。
 * 【上游入口与下游输出】供 P12PetTransformBridge 接线及红队回归单测调用，基于 JDBC Connection 查询与安全扣减 character_inventory。
 * 【线程模型与不变量】无共享可变状态；严格对齐 PetAndServantLifecycleService.deductInventoryItemInTx 语义，非法槽位或过期材料零放行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 与 org.jfzr.redteam.fuzz.L070_PetTransformMaterialFuzzTest 复核全部边界用例。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.feature.PetAndServantLifecycleService;

/**
 * Standalone defense capsule enforcing non-negative inventory slots and non-expired material stacks
 * for pet evolution and transformation protocols ({@code 0xF6D6}, {@code 0xF92D}, {@code 0x0EC0},
 * {@code 0x27CF}, {@code 0xB1D5}).
 */
public final class L070_PetTransformMaterialGuard {
  private static final String TABLE_INVENTORY = "character_inventory";
  private static final String BASE_VALID_FILTER =
      "equipped = 0 AND slot_index >= 0 AND stack_count > 0";
  private static final String EXPIRE_TIME_CLAUSE =
      " AND (COALESCE(expire_time, '') = '' OR julianday(expire_time) > julianday('now'))";
  private static final DateTimeFormatter SQLITE_SECONDS_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final DateTimeFormatter SQLITE_MILLIS_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

  private L070_PetTransformMaterialGuard() {}

  /** Immutable snapshot of a validated, deductable inventory material stack. */
  public record MaterialStack(long rowId, int tab, int slot, int stackCount) {}

  /**
   * Builds the SQL WHERE predicate matching {@code PetAndServantLifecycleService.deductInventoryItemInTx}.
   * Legacy schemas without {@code expire_time} omit the expiration clause while preserving {@code slot_index >= 0}.
   */
  public static String buildValidMaterialFilterSql(Connection conn) throws SQLException {
    requireConnection(conn);
    if (TradeModels.columnExists(conn, TABLE_INVENTORY, "expire_time")) {
      return BASE_VALID_FILTER + EXPIRE_TIME_CLAUSE;
    }
    return BASE_VALID_FILTER;
  }

  /**
   * Builds the secondary WHERE guard clause appended to DELETE/UPDATE material deduction statements.
   */
  public static String buildDeductionGuardClause(Connection conn) throws SQLException {
    requireConnection(conn);
    if (TradeModels.columnExists(conn, TABLE_INVENTORY, "expire_time")) {
      return " AND slot_index >= 0" + EXPIRE_TIME_CLAUSE;
    }
    return " AND slot_index >= 0";
  }

  /**
   * Loads only unequipped, non-negative-slot, positive-stack, non-expired material rows ordered by
   * {@code slot_index ASC, id ASC}.
   */
  public static List<MaterialStack> loadValidMaterialStacks(
      Connection conn, int characterId, String itemId) throws SQLException {
    requireConnection(conn);
    if (characterId <= 0 || itemId == null || itemId.isBlank()) {
      return List.of();
    }
    String tabExpr = resolveTabExpression(conn);
    String filterSql = buildValidMaterialFilterSql(conn);
    String sql =
        "SELECT id, "
            + tabExpr
            + ", slot_index, stack_count FROM "
            + TABLE_INVENTORY
            + " WHERE character_id = ? AND item_id = ? AND "
            + filterSql
            + " ORDER BY slot_index ASC, id ASC";
    List<MaterialStack> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new MaterialStack(rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)));
        }
      }
    }
    return List.copyOf(rows);
  }

  /**
   * Secondary in-memory guard verifying that a candidate stack is in a non-negative inventory slot
   * and is not expired relative to {@code nowEpochSeconds}. Blank or {@code null} {@code expireTime}
   * is treated as permanent; malformed non-blank timestamps fail closed.
   */
  public static void assertSafeStackDeduction(
      int slotIndex, String expireTime, long nowEpochSeconds) {
    if (slotIndex < 0) {
      throw new BusinessRejectionException("Rejected negative material slot_index: " + slotIndex);
    }
    if (expireTime == null || expireTime.isBlank()) {
      return;
    }
    long expireEpochSeconds = parseExpireEpochSeconds(expireTime.trim());
    if (expireEpochSeconds <= nowEpochSeconds) {
      throw new BusinessRejectionException(
          "Rejected expired pet transform material: expire_time=" + expireTime);
    }
  }

  /**
   * Applies a guarded single-stack deduction with both in-memory slot verification and SQL-level
   * {@code slot_index >= 0} + {@code expire_time} predicates.
   */
  public static void applySafeStackDeduction(
      Connection conn, int characterId, MaterialStack stack, int take) throws SQLException {
    requireConnection(conn);
    if (stack == null || take <= 0 || take > stack.stackCount()) {
      throw new BusinessRejectionException("Invalid material deduction quantity: " + take);
    }
    assertSafeStackDeduction(stack.slot(), null, System.currentTimeMillis() / 1000L);
    String guardClause = buildDeductionGuardClause(conn);
    boolean deleteAll = take == stack.stackCount();
    String sql = buildDeductionSql(deleteAll, guardClause);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bindDeductionParams(ps, deleteAll, characterId, stack, take);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent or invalid material deduction conflict");
      }
    }
  }

  /**
   * Atomically deducts {@code needed} units of {@code itemId} using only validated material stacks,
   * returning non-negative {@link InventorySlotSync} records for client sync.
   */
  public static List<InventorySlotSync> deductValidMaterial(
      Connection conn, int characterId, String itemId, int needed) throws SQLException {
    requireConnection(conn);
    if (needed <= 0) {
      return List.of();
    }
    if (itemId == null || itemId.isBlank()) {
      throw new BusinessRejectionException("Material item ID not configured");
    }
    List<InventorySlotSync> synced = new ArrayList<>();
    int remaining = needed;
    for (MaterialStack stack : loadValidMaterialStacks(conn, characterId, itemId)) {
      if (remaining <= 0) {
        break;
      }
      int take = Math.min(remaining, stack.stackCount());
      applySafeStackDeduction(conn, characterId, stack, take);
      synced.add(new InventorySlotSync(stack.tab(), stack.slot(), 0));
      remaining -= take;
    }
    if (remaining > 0) {
      throw new BusinessRejectionException("Insufficient valid pet transform material: " + itemId);
    }
    return List.copyOf(synced);
  }

  private static String resolveTabExpression(Connection conn) throws SQLException {
    if (TradeModels.columnExists(conn, TABLE_INVENTORY, "tab")) {
      return "tab";
    }
    return String.valueOf(PetAndServantLifecycleService.PET_MATERIAL_TAB);
  }

  private static String buildDeductionSql(boolean deleteAll, String guardClause) {
    if (deleteAll) {
      return "DELETE FROM "
          + TABLE_INVENTORY
          + " WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count = ?"
          + guardClause;
    }
    return "UPDATE "
        + TABLE_INVENTORY
        + " SET stack_count = stack_count - ?"
        + " WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count >= ?"
        + guardClause;
  }

  private static void bindDeductionParams(
      PreparedStatement ps, boolean deleteAll, int characterId, MaterialStack stack, int take)
      throws SQLException {
    int idx = 1;
    if (!deleteAll) {
      ps.setInt(idx++, take);
    }
    ps.setLong(idx++, stack.rowId());
    ps.setInt(idx++, characterId);
    ps.setInt(idx, deleteAll ? stack.stackCount() : take);
  }

  private static long parseExpireEpochSeconds(String text) {
    Long instantEpoch = tryParseInstantOrOffset(text);
    if (instantEpoch != null) {
      return instantEpoch;
    }
    Long localEpoch = tryParseSqliteLocalDateTime(text);
    if (localEpoch != null) {
      return localEpoch;
    }
    throw new BusinessRejectionException("Malformed material expire_time: " + text);
  }

  private static Long tryParseInstantOrOffset(String text) {
    try {
      return Instant.parse(text).getEpochSecond();
    } catch (DateTimeParseException ignored) {
      // Fall through to OffsetDateTime parsing.
    }
    try {
      return OffsetDateTime.parse(text).toEpochSecond();
    } catch (DateTimeParseException ignored) {
      return null;
    }
  }

  private static Long tryParseSqliteLocalDateTime(String text) {
    DateTimeFormatter[] formatters = {
      SQLITE_SECONDS_FMT, SQLITE_MILLIS_FMT, DateTimeFormatter.ISO_LOCAL_DATE_TIME
    };
    for (DateTimeFormatter formatter : formatters) {
      try {
        return LocalDateTime.parse(text, formatter).toEpochSecond(ZoneOffset.UTC);
      } catch (DateTimeParseException ignored) {
        // Try next SQLite datetime representation.
      }
    }
    try {
      return LocalDate.parse(text, DateTimeFormatter.ISO_LOCAL_DATE)
          .atStartOfDay(ZoneOffset.UTC)
          .toEpochSecond();
    } catch (DateTimeParseException ignored) {
      return null;
    }
  }

  private static void requireConnection(Connection conn) {
    if (conn == null) {
      throw new IllegalArgumentException("JDBC connection must not be null");
    }
  }
}
