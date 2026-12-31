// 【模块职责】为 0x9510、0xF3B8 与 0x544F 卡牌协议提供 L012 保底守卫路由委托入口。
// 【上下游】次日由 Phase9WireCardCollection.cards 委托调用，下游分派至 L012CardDisassembleGuard。
// 【线程模型与不变量】独立入口在 WriteTxn(BEGIN IMMEDIATE) 内解析 account_id 并原子提交；事务内入口复用调用方写锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅承接 0x9510/0xF3B8/0x544F，不改动协议解码格式；改后运行 L012DisassembleConcurrencyTest。
package org.jfzr.expansion.l012;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.Database;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.Phase9Wire;

/** Protocol delegation router for L012 unified card disassembly and star-upgrade guard. */
public final class L012CardProtocolRouter {
  public static final int OP_CARD_LEVEL_UP = 0x544F;
  public static final int OP_DISASSEMBLE_CARD = 0x9510;
  public static final int OP_DISASSEMBLE_ALL_CARD = 0xF3B8;

  private L012CardProtocolRouter() {}

  public static boolean supports(int opcode) {
    return opcode == OP_CARD_LEVEL_UP
        || opcode == OP_DISASSEMBLE_CARD
        || opcode == OP_DISASSEMBLE_ALL_CARD;
  }

  public static int dispatch(
      Database db, long ownerCharacterId, Phase9Wire.Request request, String resourceRoot)
      throws SQLException {
    if (db == null || ownerCharacterId <= 0 || request == null || request.shape() == null) {
      throw new IllegalArgumentException("Invalid L012 card dispatch arguments");
    }
    int op = request.shape().opcode();
    if (!supports(op)) {
      throw new IllegalArgumentException("Unsupported L012 card opcode: 0x" + Integer.toHexString(op));
    }
    long accountId;
    int result;
    try (Connection connection = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
      accountId = resolveAccountId(connection, ownerCharacterId);
      result = dispatchInTxn(connection, ownerCharacterId, accountId, request, resourceRoot);
      tx.commit();
    }
    CollectionPassiveService.invalidateAccount(accountId);
    return result;
  }

  public static int dispatchInTxn(
      Connection connection,
      long ownerCharacterId,
      long accountId,
      Phase9Wire.Request request,
      String resourceRoot)
      throws SQLException {
    if (connection == null || request == null || request.shape() == null) {
      throw new IllegalArgumentException("Invalid L012 in-transaction dispatch arguments");
    }
    int op = request.shape().opcode();
    return switch (op) {
      case OP_DISASSEMBLE_CARD ->
          L012CardDisassembleGuard.disassembleCardInTxn(
              connection, ownerCharacterId, accountId, request.text(0), request.i(1), resourceRoot);
      case OP_DISASSEMBLE_ALL_CARD ->
          L012CardDisassembleGuard.disassembleAllByGradeInTxn(
              connection, ownerCharacterId, accountId, request.i(0), resourceRoot);
      case OP_CARD_LEVEL_UP ->
          L012CardDisassembleGuard.upgradeCardStarInTxn(
              connection, accountId, request.text(0), request.i(1), resourceRoot);
      default ->
          throw new IllegalArgumentException(
              "Unsupported L012 card opcode: 0x" + Integer.toHexString(op));
    };
  }

  private static long resolveAccountId(Connection connection, long ownerCharacterId)
      throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement("SELECT account_id FROM game_character WHERE id=?")) {
      ps.setLong(1, ownerCharacterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Character not found: " + ownerCharacterId);
        }
        return rs.getLong(1);
      }
    }
  }
}
