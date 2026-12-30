// 【模块职责】为普通角色之间实际扣除的金币记托管，领取时按同一不可变凭证销账。
// 【上游入口与下游输出】MailService 传入真实邮件主键与钱包写入结果，使用统一金币双录。
// 【线程模型与不变量】只在既有 BEGIN IMMEDIATE 内读写，不维护另一张余额表。
// 【安全修改指南】不追记历史/系统信件；关闭新账后仍付清已有托管；不支持管理员硬删除。
package org.jfzr.economy.zenith;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.economy.MailService.Message;

public final class OrdinaryMailJournal {
  private static final int SEND = 0x59D4;
  private static final int CLAIM = 0x3096;
  private static final int REFUND = 0x3097;
  private static final int EXCHANGE_CANCEL = 0x057A;

  private static final String SEND_PROOF = """
      SELECT t.reason_opcode,j.source_account,j.sink_account,j.asset_type,j.item_uid,j.delta_amount,
             j.balance_after,j.pair_no,j.side
        FROM economy_ledger_tx t LEFT JOIN economy_double_entry_journal j ON j.tx_id=t.tx_id
       WHERE t.request_key=? ORDER BY j.side
      """;

  private static final String SINK_PROOF = """
      SELECT t.reason_opcode,j.source_account,j.sink_account,j.asset_type,j.item_uid,j.delta_amount,
             j.balance_after,j.pair_no,j.side,j.tx_id
        FROM economy_double_entry_journal j JOIN economy_ledger_tx t ON t.tx_id=j.tx_id
       WHERE j.sink_account=? AND j.asset_type='GOLD' AND j.item_uid=0
       ORDER BY j.tx_id,j.pair_no,j.side
      """;

  private static final String OUTBOUND_SETTLEMENT = """
      SELECT 1 FROM economy_double_entry_journal
       WHERE source_account=? AND asset_type='GOLD' AND item_uid=0
       LIMIT 1
      """;

  private OrdinaryMailJournal() {}

  private static String key(String operation, long recipient, long id) {
    return "ordinary-mail:" + operation + ":" + recipient + ":" + id;
  }

  private static String escrow(long recipient, long id) {
    return "escrow:mail:" + recipient + ":" + id;
  }

  public static void sent(Connection connection, long sender, long recipient, long id, int amount, long balance)
      throws SQLException {
    var ledger = new UnifiedGameLedgerRepository(connection, SEND, key("send", recipient, id));
    ledger.transfer(UnifiedGameLedgerRepository.player(sender), escrow(recipient, id), "GOLD", 0,
        amount, balance, amount);
  }

  /** A legacy or unbooked system receipt has no escrow proof. A malformed proof must not release money. */
  public static String bookedEscrow(Connection connection, long recipient, Message mail) throws SQLException {
    if (!hasLedger(connection)) {
      return null;
    }
    String sink = escrow(recipient, mail.id());
    if (hasValidSendProof(connection, recipient, mail, sink)) {
      return sink;
    }
    if (mail.gold() > 0 && hasValidSystemEscrowProof(connection, mail, sink)) {
      return sink;
    }
    return null;
  }

  private static boolean hasValidSendProof(
      Connection connection, long recipient, Message mail, String sink) throws SQLException {
    try (var query = connection.prepareStatement(SEND_PROOF)) {
      query.setString(1, key("send", recipient, mail.id()));
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        String sender = rows.getString(2);
        require(mail.gold() > 0);
        require(sender != null && sender.matches("character:[1-9][0-9]{0,18}")
            && !sender.equals(UnifiedGameLedgerRepository.player(recipient)));
        proof(rows, SEND, sender, sink, -mail.gold(), 1, -1);
        require(rows.next());
        proof(rows, SEND, sender, sink, mail.gold(), 1, 1);
        require(rows.getLong(7) == mail.gold() && !rows.next());
        return true;
      }
    }
  }

  private static boolean hasValidSystemEscrowProof(
      Connection connection, Message mail, String sink) throws SQLException {
    try (var query = connection.prepareStatement(SINK_PROOF)) {
      query.setString(1, sink);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        verifySystemEscrowRows(rows, mail.gold(), sink);
      }
    }
    require(!hasOutboundSettlement(connection, sink));
    return true;
  }

  private static void verifySystemEscrowRows(ResultSet rows, int gold, String sink) throws SQLException {
    int opcode = rows.getInt(1);
    String source = rows.getString(2);
    int pairNo = rows.getInt(8);
    long txId = rows.getLong(10);
    require(gold > 0 && pairNo > 0 && isTrustedSystemSource(opcode, source, sink));
    proof(rows, opcode, source, sink, -gold, pairNo, -1);
    require(rows.next() && rows.getLong(10) == txId);
    proof(rows, opcode, source, sink, gold, pairNo, 1);
    require(rows.getLong(7) == gold && !rows.next());
  }

  private static boolean isTrustedSystemSource(int opcode, String source, String sink) {
    if (source == null || source.equals(sink)) {
      return false;
    }
    if (opcode == EXCHANGE_CANCEL) {
      return source.matches("exchange:[1-9][0-9]{0,18}");
    }
    if (opcode == REFUND) {
      return source.matches("escrow:mail:[1-9][0-9]{0,18}:[1-9][0-9]{0,18}");
    }
    return false;
  }

  private static boolean hasOutboundSettlement(Connection connection, String sink) throws SQLException {
    try (var query = connection.prepareStatement(OUTBOUND_SETTLEMENT)) {
      query.setString(1, sink);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void proof(
      ResultSet rows, int opcode, String source, String sink, int delta, int pairNo, int side)
      throws SQLException {
    require(rows.getInt(1) == opcode && source.equals(rows.getString(2)) && sink.equals(rows.getString(3))
        && "GOLD".equals(rows.getString(4)) && rows.getLong(5) == 0 && rows.getInt(6) == delta
        && rows.getLong(7) >= 0 && rows.getInt(8) == pairNo && rows.getInt(9) == side);
  }

  private static boolean hasLedger(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery(
            "SELECT 1 FROM sqlite_schema WHERE type='table' AND name='economy_ledger_tx'")) {
      return rows.next();
    }
  }

  public static void claimed(Connection connection, long recipient, Message mail, String source, long balance)
      throws SQLException {
    require(escrow(recipient, mail.id()).equals(source));
    var ledger = new UnifiedGameLedgerRepository(connection, CLAIM, key("claim", recipient, mail.id()));
    ledger.transfer(source, UnifiedGameLedgerRepository.player(recipient), "GOLD", 0, mail.gold(), 0, balance);
  }

  public static void refunded(
      Connection connection,
      long recipientId,
      long mailId,
      String currency,
      long amount,
      String idempotencyKey)
      throws SQLException {
    require(recipientId > 0L && mailId > 0L && amount > 0L);
    require("GOLD".equals(currency) || "DIA".equals(currency));
    require(idempotencyKey != null && !idempotencyKey.isBlank());
    var ledger = new UnifiedGameLedgerRepository(connection, REFUND, idempotencyKey);
    ledger.forfeitToOrphanEscrow(escrow(recipientId, mailId), currency, amount);
  }

  private static void require(boolean condition) throws SQLException {
    if (!condition) {
      throw new SQLException("Invalid booked ordinary mail settlement");
    }
  }
}
