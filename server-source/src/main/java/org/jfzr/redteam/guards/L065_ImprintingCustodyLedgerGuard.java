// 【模块职责】提供印记穿戴、卸下、合成与分解的跨表托管校验与双式账本记账静态守卫胶囊。
// 【上游入口与下游输出】供 ImprintingInventory 与 ImprintingStore 在既有写事务内调用；复用 StockIdentity 与 UnifiedGameLedgerRepository。
// 【线程模型与不变量】无状态纯静态方法，不自行开启或提交事务；外部活跃托管冲突必抛 BusinessRejectionException，双式分录借贷恒平。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动后执行 server-source/build.py 并运行 L065_ImprintingCustodyLedgerGuardTest 与 L135StockIdentityCustodyTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

/**
 * L065 zero-conflict guard capsule encapsulating StockIdentity cross-table custody verification
 * and UnifiedGameLedgerRepository double-entry accounting for imprinting equip (0x2D1E), unequip
 * (0xD823), compose (0xDE4F), and disassemble (0x1C9A).
 */
public final class L065_ImprintingCustodyLedgerGuard {
  public static final int OPCODE_IMPRINTING_EQUIP = 0x2D1E;
  public static final int OPCODE_IMPRINTING_UNEQUIP = 0xD823;
  public static final int OPCODE_IMPRINTING_COMPOSE = 0xDE4F;
  public static final int OPCODE_IMPRINTING_DISASSEMBLE = 0x1C9A;

  public static final String LEDGER_ACCOUNT_COMPOSE = "imprinting_compose";
  public static final String LEDGER_ACCOUNT_DISASSEMBLE = "imprinting_disassemble";
  public static final String IMPRINTING_COIN_ITEM_KEY = "IMPRINTING_COIN";
  public static final String IMPRINTING_COIN_ASSET =
      UnifiedGameLedgerRepository.item(IMPRINTING_COIN_ITEM_KEY);

  /** Upper-32-bit namespace ("L065") for deterministic non-zero IMPRINTING_COIN ledger item_uid. */
  private static final long IMPRINTING_COIN_UID_PREFIX = 0x4C30363500000000L;

  private static final String SERIAL_EXPR =
      "COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295)),0),id)";
  private static final String SELECT_ROW_UID_SQL =
      "SELECT " + SERIAL_EXPR + " FROM character_inventory WHERE id=?";
  private static final String COUNT_BAG_UID_SQL =
      "SELECT count(*) FROM character_inventory WHERE " + SERIAL_EXPR + "=?";
  private static final String COUNT_EXTERNAL_TABLES_SQL = """
      SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN (
        'economy_auction_escrow','auction_listings','mail_attachments',
        'trade_escrow_items','p14_salvage_recovery','track2_merchant_sale'
      )
      """;
  private static final String COUNT_MINIMAL_OWNED_SQL =
      "SELECT count(*) FROM character_inventory WHERE id=? AND character_id=?";
  private static final String COUNT_MINIMAL_STACK_SQL =
      "SELECT count(*) FROM character_inventory"
          + " WHERE id=? AND character_id=? AND item_id=? AND stack_count=?";

  /** Immutable per-stack mutation record passed from ImprintingInventory to ledger recording. */
  public record StackDelta(long uid, String itemId, int units, int remainingStack) {
    public StackDelta {
      if (uid == 0L) {
        throw new BusinessRejectionException("Invalid imprinting stack uid");
      }
      if (itemId == null || itemId.isBlank()) {
        throw new BusinessRejectionException("Missing imprinting item id");
      }
      if (units <= 0) {
        throw new BusinessRejectionException("Invalid imprinting stack delta units");
      }
      if (remainingStack < 0) {
        throw new BusinessRejectionException("Invalid imprinting remaining stack");
      }
    }
  }

  private L065_ImprintingCustodyLedgerGuard() {}

  /**
   * Computes a deterministic non-zero synthetic item_uid for character imprinting coin postings,
   * satisfying LedgerSchema's CHECK constraint (asset_type GLOB 'ITEM:?*' AND item_uid<>0).
   */
  public static long imprintingCoinUid(long owner) {
    requirePositiveOwner(owner);
    return IMPRINTING_COIN_UID_PREFIX | (owner & 0xFFFFFFFFL);
  }

  /**
   * Verifies that {@code rowId} belongs to {@code owner} and has unique active custody (count == 1)
   * across character_inventory and all 6 external custody tables, returning its 64-bit stock UID.
   */
  public static long requireUnescrowedOwnedUid(Connection connection, long owner, long rowId)
      throws SQLException {
    requireConnection(connection);
    requirePositiveOwner(owner);
    if (rowId <= 0L) {
      throw new BusinessRejectionException("Invalid imprinting inventory row id");
    }
    if (StockIdentity.hasIdentityColumns(connection)) {
      return StockIdentity.owned(connection, owner, rowId);
    }
    return requireMinimalOwnedUid(connection, owner, rowId);
  }

  /**
   * Returns true if {@code rowId} currently exists in any of the 6 external active custody tables.
   * Fails closed with BusinessRejectionException if identity columns are absent while external
   * custody tables exist.
   */
  public static boolean isRowExternallyEscrowed(Connection connection, long rowId)
      throws SQLException {
    requireConnection(connection);
    if (rowId <= 0L) {
      return false;
    }
    if (!StockIdentity.hasIdentityColumns(connection)) {
      if (hasAnyExternalCustodyTable(connection)) {
        throw new BusinessRejectionException(
            "Missing inventory identity columns while external custody tables exist");
      }
      return false;
    }
    Long uid = resolveRowUid(connection, rowId);
    if (uid == null) {
      return false;
    }
    if (uid == 0L) {
      throw new BusinessRejectionException("Non-unique or absent stock identity");
    }
    long totalCustody = StockIdentity.countActiveCustody(connection, uid);
    long bagCustody = queryCount(connection, COUNT_BAG_UID_SQL, uid);
    return totalCustody > bagCustody;
  }

  /**
   * Asserts post-mutation stack count and ownership integrity via StockIdentity.assertStack().
   */
  public static void verifyPostMutationStack(
      Connection connection, long owner, long uid, String itemId, int remainingStack)
      throws SQLException {
    requireConnection(connection);
    requirePositiveOwner(owner);
    if (uid == 0L || itemId == null || itemId.isBlank() || remainingStack < 0) {
      throw new BusinessRejectionException("Invalid post-mutation imprinting stack parameters");
    }
    if (StockIdentity.hasIdentityColumns(connection)) {
      StockIdentity.assertStack(connection, owner, uid, itemId, remainingStack);
      return;
    }
    verifyMinimalPostMutationStack(connection, owner, uid, itemId, remainingStack);
  }

  /**
   * Writes balanced double-entry ledger entries for imprinting compose (0xDE4F) inside the caller's
   * active SQLite write transaction.
   */
  public static boolean recordComposeLedger(
      Connection connection,
      long owner,
      String requestKey,
      List<StackDelta> consumedInputs,
      int coinCost,
      int remainingCoins,
      List<StackDelta> grantedOutputs)
      throws SQLException {
    requireConnection(connection);
    requirePositiveOwner(owner);
    if (!UnifiedGameLedgerRepository.enabled()) {
      return false;
    }
    requireNonEmptyDeltas(consumedInputs, "Missing consumed imprinting stacks");
    requireNonEmptyDeltas(grantedOutputs, "Missing granted imprinting stacks");
    if (coinCost <= 0 || remainingCoins < 0) {
      throw new BusinessRejectionException("Invalid imprinting compose coin ledger values");
    }
    var ledger =
        new UnifiedGameLedgerRepository(
            connection, OPCODE_IMPRINTING_COMPOSE, normalizeKey(requestKey));
    for (StackDelta input : consumedInputs) {
      ledger.consume(
          owner,
          LEDGER_ACCOUNT_COMPOSE,
          UnifiedGameLedgerRepository.item(input.itemId()),
          input.uid(),
          input.units(),
          input.remainingStack());
    }
    ledger.consume(
        owner,
        LEDGER_ACCOUNT_COMPOSE,
        IMPRINTING_COIN_ASSET,
        imprintingCoinUid(owner),
        coinCost,
        remainingCoins);
    for (StackDelta output : grantedOutputs) {
      ledger.grant(
          owner,
          LEDGER_ACCOUNT_COMPOSE,
          UnifiedGameLedgerRepository.item(output.itemId()),
          output.uid(),
          output.units(),
          output.remainingStack());
    }
    return true;
  }

  /**
   * Writes balanced double-entry ledger entries for imprinting disassemble (0x1C9A) inside the
   * caller's active SQLite write transaction.
   */
  public static boolean recordDisassembleLedger(
      Connection connection,
      long owner,
      String requestKey,
      List<StackDelta> consumedInputs,
      int rewardCoins,
      int coinsAfter)
      throws SQLException {
    requireConnection(connection);
    requirePositiveOwner(owner);
    if (!UnifiedGameLedgerRepository.enabled()) {
      return false;
    }
    requireNonEmptyDeltas(consumedInputs, "Missing consumed imprinting stacks");
    if (rewardCoins <= 0 || coinsAfter < rewardCoins) {
      throw new BusinessRejectionException("Invalid imprinting disassemble coin ledger values");
    }
    var ledger =
        new UnifiedGameLedgerRepository(
            connection, OPCODE_IMPRINTING_DISASSEMBLE, normalizeKey(requestKey));
    for (StackDelta input : consumedInputs) {
      ledger.consume(
          owner,
          LEDGER_ACCOUNT_DISASSEMBLE,
          UnifiedGameLedgerRepository.item(input.itemId()),
          input.uid(),
          input.units(),
          input.remainingStack());
    }
    ledger.grant(
        owner,
        LEDGER_ACCOUNT_DISASSEMBLE,
        IMPRINTING_COIN_ASSET,
        imprintingCoinUid(owner),
        rewardCoins,
        coinsAfter);
    return true;
  }

  private static long requireMinimalOwnedUid(Connection connection, long owner, long rowId)
      throws SQLException {
    if (hasAnyExternalCustodyTable(connection)) {
      throw new BusinessRejectionException(
          "Missing inventory identity columns while external custody tables exist");
    }
    if (!StockIdentity.table(connection, "character_inventory")) {
      throw new SQLException("Missing required table: character_inventory");
    }
    if (queryCount(connection, COUNT_MINIMAL_OWNED_SQL, rowId, owner) != 1L) {
      throw new BusinessRejectionException("Non-unique or absent stock identity");
    }
    return rowId;
  }

  private static void verifyMinimalPostMutationStack(
      Connection connection, long owner, long uid, String itemId, int remainingStack)
      throws SQLException {
    if (hasAnyExternalCustodyTable(connection)) {
      throw new BusinessRejectionException(
          "Missing inventory identity columns while external custody tables exist");
    }
    if (remainingStack == 0) {
      if (queryCount(connection, COUNT_MINIMAL_OWNED_SQL, uid, owner) != 0L) {
        throw new BusinessRejectionException("Stock count or owner diverged");
      }
      return;
    }
    long matched = queryCount(connection, COUNT_MINIMAL_STACK_SQL, uid, owner, itemId, remainingStack);
    if (matched != 1L) {
      throw new BusinessRejectionException("Stock count or owner diverged");
    }
  }

  private static boolean hasAnyExternalCustodyTable(Connection connection) throws SQLException {
    return queryCount(connection, COUNT_EXTERNAL_TABLES_SQL) > 0L;
  }

  private static Long resolveRowUid(Connection connection, long rowId) throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(SELECT_ROW_UID_SQL)) {
      stmt.setLong(1, rowId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        long uid = rows.getLong(1);
        return rows.wasNull() ? null : uid;
      }
    }
  }

  private static long queryCount(Connection connection, String sql, Object... params)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        stmt.setObject(i + 1, params[i]);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static void requireNonEmptyDeltas(List<StackDelta> deltas, String message) {
    if (deltas == null || deltas.isEmpty()) {
      throw new BusinessRejectionException(message);
    }
    for (StackDelta delta : deltas) {
      if (delta == null) {
        throw new BusinessRejectionException(message);
      }
    }
  }

  private static String normalizeKey(String requestKey) {
    if (requestKey == null || requestKey.isBlank()) {
      return null;
    }
    return requestKey.trim();
  }

  private static void requireConnection(Connection connection) {
    if (connection == null) {
      throw new IllegalArgumentException("SQLite connection must not be null");
    }
  }

  private static void requirePositiveOwner(long owner) {
    if (owner <= 0L) {
      throw new BusinessRejectionException("Unknown character");
    }
  }
}
