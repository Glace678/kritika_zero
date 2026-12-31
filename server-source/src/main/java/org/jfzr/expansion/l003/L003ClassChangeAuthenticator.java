/* 【模块职责】在单一 WriteTxn 事务内串联职业血统校验、转职券核验与权威扣券。
 * 【上游入口与下游输出】供上层转职执行器或协议入口调用；通过后调用 InventoryActionDao.consumeInventoryStackInTx。
 * 【线程模型与不变量】所有校验先于写操作执行，任意拒单自动回滚且对背包与角色表零脏写；不信任客户端 itemId。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁先扣券再鉴权；修改后运行 L003VoucherAndLineageTest 验证回滚守恒。
 */

package org.jfzr.expansion.l003;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.feature.WriteTxn;

public final class L003ClassChangeAuthenticator {
  public record Request(
      long characterId,
      int tab,
      int slotIndex,
      long expectedInventoryRowId,
      long itemInstanceUid,
      String targetClassId) {
    public Request(long characterId, int tab, int slotIndex, String targetClassId) {
      this(characterId, tab, slotIndex, 0L, 0L, targetClassId);
    }

    public Request(
        long characterId,
        int tab,
        int slotIndex,
        long expectedInventoryRowId,
        String targetClassId) {
      this(characterId, tab, slotIndex, expectedInventoryRowId, 0L, targetClassId);
    }

    public static Request forItemUid(
        long characterId, long itemInstanceUid, String targetClassId) {
      return new Request(characterId, -1, -1, 0L, itemInstanceUid, targetClassId);
    }

    public boolean isItemUidAddressed() {
      return itemInstanceUid > 0L;
    }
  }

  public record AuthorizationReceipt(
      L003ClassLineagePolicy.LineageDecision lineage,
      L003VoucherCatalog.VerifiedVoucher voucher,
      InventoryActionDao.ConsumedItem consumedItem) {}

  private L003ClassChangeAuthenticator() {}

  public static AuthorizationReceipt authenticateAndConsume(Database database, Request request)
      throws SQLException {
    if (database == null) {
      throw new L003RejectionException(L003ErrorCode.INVALID_REQUEST, "Database is required");
    }
    try (Connection conn = database.open();
        WriteTxn tx = new WriteTxn(conn)) {
      AuthorizationReceipt receipt = authenticateAndConsumeInTx(conn, request);
      tx.commit();
      return receipt;
    }
  }

  public static AuthorizationReceipt authenticateAndConsumeInTx(Connection conn, Request request)
      throws SQLException {
    validateRequest(conn, request);
    L003ClassLineagePolicy.LineageDecision lineage =
        L003ClassLineagePolicy.verifyInTx(conn, request.characterId(), request.targetClassId());
    L003VoucherCatalog.VerifiedVoucher voucher =
        request.isItemUidAddressed()
            ? L003VoucherCatalog.verifyByItemUidInTx(
                conn, request.characterId(), request.itemInstanceUid(), lineage)
            : L003VoucherCatalog.verifyInTx(
                conn,
                request.characterId(),
                request.tab(),
                request.slotIndex(),
                request.expectedInventoryRowId(),
                lineage);
    InventoryActionDao.ConsumedItem consumed =
        InventoryActionDao.consumeInventoryStackInTx(
            conn, (int) request.characterId(), voucher.tab(), voucher.slotIndex(), 1);
    return new AuthorizationReceipt(lineage, voucher, consumed);
  }

  private static void validateRequest(Connection conn, Request request) {
    if (conn == null || request == null) {
      throw new L003RejectionException(
          L003ErrorCode.INVALID_REQUEST, "Connection and request are required");
    }
    if (request.characterId() <= 0L || request.characterId() > Integer.MAX_VALUE) {
      throw new L003RejectionException(
          L003ErrorCode.INVALID_REQUEST, "Character ID out of supported range");
    }
    if (!request.isItemUidAddressed() && (request.tab() < 0 || request.slotIndex() < 0)) {
      throw new L003RejectionException(
          L003ErrorCode.INVALID_REQUEST, "Negative inventory tab or slot");
    }
    if (request.targetClassId() == null || request.targetClassId().isBlank()) {
      throw new L003RejectionException(
          L003ErrorCode.INVALID_REQUEST, "Target class ID is required");
    }
  }
}
