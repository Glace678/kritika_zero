// 【模块职责】提供 L065 宝石槽位穿戴态消歧、跨托管表唯一身份校验、后置不变量断言与双式账本记账无状态守卫胶囊。
// 【上游入口与下游输出】供 JewelSocketSchema 与 JewelSocketService 统一窗口接线调用；复用 L082 消歧、StockIdentity 与 UnifiedGameLedgerRepository。
// 【线程模型与不变量】无状态纯静态方法，必须复用调用方已加锁事务连接；生产完整表结构严禁静默跳过托管或后置校验，违规一律抛 BusinessRejectionException。
// 【安全修改指南（供人类与轻量 AI 阅读）】改后执行 build.py 并运行 L065_JewelSocketCustodyGuardTest、JewelSocketServiceRegression 与 L135StockIdentityCustodyTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

public final class L065_JewelSocketCustodyGuard {
  public static final String JEWEL_SOCKET_SINK = "jewel_socket_sink";
  public static final String JEWEL_COMBINE_SOURCE = "jewel_combine_source";
  public static final String ASSET_GOLD = "GOLD";

  private static final int MIN_OPCODE = 1;
  private static final int MAX_OPCODE = 65535;
  private static final String LEGACY_OWNED_ROW_SQL =
      "SELECT stack_count FROM character_inventory WHERE id = ? AND character_id = ? LIMIT 2";

  public record DisambiguatedItem(
      long id,
      int tab,
      int slotIndex,
      String itemId,
      int stackCount,
      int equipped,
      String expireTime) {}

  private L065_JewelSocketCustodyGuard() {}

  public static DisambiguatedItem loadDisambiguatedOwnedItem(
      Connection conn,
      int characterId,
      int tab,
      int slot,
      boolean requireUnequipped,
      boolean requirePermanent)
      throws SQLException {
    if (conn == null || characterId <= 0 || tab < 0 || slot < 0) {
      throw new BusinessRejectionException("Invalid inventory slot lookup");
    }
    Boolean expectedEquipped = requireUnequipped ? Boolean.FALSE : null;
    L082_JewelSlotDisambiguationGuard.OwnedItemRow row =
        L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
            conn, characterId, tab, slot, expectedEquipped);
    if (row == null || row.itemId() == null || row.itemId().isBlank() || row.stackCount() < 1) {
      throw new BusinessRejectionException("Ambiguous, empty, missing, or expired inventory item");
    }
    if (requirePermanent && row.expireTime() != null && !row.expireTime().isBlank()) {
      throw new BusinessRejectionException("Time-limited inventory item is not permitted");
    }
    int resolvedTab = TradeModels.columnExists(conn, "character_inventory", "tab") ? tab : 0;
    return new DisambiguatedItem(
        row.id(),
        resolvedTab,
        slot,
        row.itemId(),
        row.stackCount(),
        row.equipped(),
        row.expireTime());
  }

  public static boolean hasFullStockIdentitySchema(Connection conn) throws SQLException {
    if (conn == null) {
      throw new BusinessRejectionException("Missing connection for stock identity check");
    }
    return StockIdentity.hasIdentityColumns(conn);
  }

  public static long requireOwnedUnescrowedUid(Connection conn, int characterId, long rowId)
      throws SQLException {
    if (conn == null || characterId <= 0 || rowId <= 0L) {
      throw new BusinessRejectionException("Invalid stock custody check parameters");
    }
    if (StockIdentity.hasIdentityColumns(conn)) {
      long uid = StockIdentity.owned(conn, characterId, rowId);
      if (uid == 0L) {
        throw new BusinessRejectionException("Non-unique or absent stock identity");
      }
      return uid;
    }
    assertLegacyOwnedRowPresent(conn, characterId, rowId);
    return 0L;
  }

  public static void verifyPostConsumeStack(
      Connection conn, int characterId, long uid, String itemId, int remaining)
      throws SQLException {
    if (conn == null || characterId <= 0 || remaining < 0 || itemId == null || itemId.isBlank()) {
      throw new BusinessRejectionException("Invalid post-consume stack assertion");
    }
    if (!StockIdentity.hasIdentityColumns(conn)) {
      return;
    }
    if (uid == 0L) {
      throw new BusinessRejectionException("Missing stock identity for post-consume verification");
    }
    StockIdentity.assertStack(conn, characterId, uid, itemId, remaining);
  }

  public static void verifyPostWallet(
      Connection conn, int characterId, long goldAfter, long diaAfter) throws SQLException {
    if (conn == null || characterId <= 0 || goldAfter < 0L || diaAfter < 0L) {
      throw new BusinessRejectionException("Invalid post-wallet assertion");
    }
    StockIdentity.assertWallet(conn, characterId, goldAfter, diaAfter);
  }

  public static UnifiedGameLedgerRepository openLedgerIfEnabled(
      Connection conn, int opcode, String requestKey) throws SQLException {
    if (conn == null) {
      throw new BusinessRejectionException("Missing connection for jewel ledger");
    }
    if (!UnifiedGameLedgerRepository.enabled() || !StockIdentity.hasIdentityColumns(conn)) {
      return null;
    }
    if (opcode < MIN_OPCODE || opcode > MAX_OPCODE) {
      throw new BusinessRejectionException("Invalid jewel ledger opcode");
    }
    return new UnifiedGameLedgerRepository(conn, opcode, requestKey);
  }

  public static void recordGoldConsume(
      UnifiedGameLedgerRepository ledger, int characterId, long goldCost, long goldAfter)
      throws SQLException {
    if (ledger == null || goldCost <= 0L) {
      return;
    }
    if (characterId <= 0 || goldAfter < 0L) {
      throw new BusinessRejectionException("Invalid gold ledger posting");
    }
    ledger.consume(characterId, JEWEL_SOCKET_SINK, ASSET_GOLD, 0L, goldCost, goldAfter);
  }

  public static void recordItemConsume(
      UnifiedGameLedgerRepository ledger,
      int characterId,
      String itemId,
      long uid,
      int consumedCount,
      int remainingAfter)
      throws SQLException {
    if (ledger == null || consumedCount <= 0) {
      return;
    }
    if (characterId <= 0 || uid == 0L || remainingAfter < 0) {
      throw new BusinessRejectionException("Invalid item consume ledger posting");
    }
    String asset = UnifiedGameLedgerRepository.item(itemId);
    ledger.consume(characterId, JEWEL_SOCKET_SINK, asset, uid, consumedCount, remainingAfter);
  }

  public static void recordItemGrant(
      UnifiedGameLedgerRepository ledger,
      int characterId,
      String itemId,
      long uid,
      int grantedCount,
      int stackAfter)
      throws SQLException {
    if (ledger == null || grantedCount <= 0) {
      return;
    }
    if (characterId <= 0 || uid == 0L || stackAfter < grantedCount) {
      throw new BusinessRejectionException("Invalid item grant ledger posting");
    }
    String asset = UnifiedGameLedgerRepository.item(itemId);
    ledger.grant(characterId, JEWEL_COMBINE_SOURCE, asset, uid, grantedCount, stackAfter);
  }

  private static void assertLegacyOwnedRowPresent(Connection conn, int characterId, long rowId)
      throws SQLException {
    try (PreparedStatement query = conn.prepareStatement(LEGACY_OWNED_ROW_SQL)) {
      query.setLong(1, rowId);
      query.setInt(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next() || rows.getInt(1) < 1 || rows.next()) {
          throw new BusinessRejectionException("Legacy inventory row missing or empty");
        }
      }
    }
  }
}
