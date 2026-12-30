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

  private static final String SEND_PROOF = """
      SELECT t.reason_opcode,j.source_account,j.sink_account,j.asset_type,j.item_uid,j.delta_amount,
             j.balance_after,j.pair_no,j.side
        FROM economy_ledger_tx t LEFT JOIN economy_double_entry_journal j ON j.tx_id=t.tx_id
       WHERE t.request_key=? ORDER BY j.side
      """;
  private static final String RETURN_PROOF = """
      SELECT t.tx_id,t.request_key,t.reason_opcode,j.source_account,j.sink_account,j.asset_type,
             j.item_uid,j.delta_amount,j.balance_after,j.pair_no,j.side
        FROM economy_ledger_tx t JOIN economy_double_entry_journal j ON j.tx_id=t.tx_id
       WHERE t.request_key GLOB 'ordinary-mail:return:*' AND j.sink_account=?
       ORDER BY t.tx_id,j.side
      """;
  private static final String ESCROW_PREFIX = "escrow:mail:";
  private static final String ESCROW_PATTERN = "escrow:mail:[1-9][0-9]{0,18}:[1-9][0-9]{0,18}";

  private OrdinaryMailJournal() {}

  private static String key(String operation, long recipient, long id) {
    return "ordinary-mail:" + operation + ":" + recipient + ":" + id;
  }

  private static String escrow(long recipient, long id) {
    return ESCROW_PREFIX + recipient + ":" + id;
  }

  public static void sent(Connection connection, long sender, long recipient, long id, int amount, long balance)
      throws SQLException {
    var ledger = new UnifiedGameLedgerRepository(connection, SEND, key("send", recipient, id));
    ledger.transfer(UnifiedGameLedgerRepository.player(sender), escrow(recipient, id), "GOLD", 0,
        amount, balance, amount);
  }

  public static void returned(
      Connection connection,
      long recipientId,
      long origMailId,
      long senderId,
      long returnMailId,
      int amount)
      throws SQLException {
    require(recipientId > 0L && origMailId > 0L && senderId > 0L && returnMailId > 0L && amount > 0);
    String requestKey = key("return", recipientId, origMailId);
    if (hasLedger(connection) && hasTransaction(connection, requestKey)) {
      return;
    }
    var ledger = new UnifiedGameLedgerRepository(connection, REFUND, requestKey);
    ledger.transfer(
        escrow(recipientId, origMailId),
        escrow(senderId, returnMailId),
        "GOLD",
        0L,
        amount,
        0L,
        amount);
  }

  /** A legacy or system receipt has no send/return key. An existing malformed proof must not release money. */
  public static String bookedEscrow(Connection connection, long recipient, Message mail) throws SQLException {
    if (!hasLedger(connection)) {
      return null;
    }
    String sink = escrow(recipient, mail.id());
    try (var query = connection.prepareStatement(SEND_PROOF)) {
      query.setString(1, key("send", recipient, mail.id()));
      try (var rows = query.executeQuery()) {
        if (rows.next()) {
          verifySendProof(rows, recipient, mail, sink);
          return sink;
        }
      }
    }
    return bookedReturnEscrow(connection, mail, sink);
  }

  private static void verifySendProof(ResultSet rows, long recipient, Message mail, String sink)
      throws SQLException {
    String sender = rows.getString(2);
    require(mail.gold() > 0);
    require(sender != null && sender.matches("character:[1-9][0-9]{0,18}")
        && !sender.equals(UnifiedGameLedgerRepository.player(recipient)));
    proof(rows, SEND, sender, sink, -mail.gold(), -1, 0);
    require(rows.next());
    proof(rows, SEND, sender, sink, mail.gold(), 1, 0);
    require(rows.getLong(7) == mail.gold() && !rows.next());
  }

  private static String bookedReturnEscrow(Connection connection, Message mail, String sink)
      throws SQLException {
    try (var query = connection.prepareStatement(RETURN_PROOF)) {
      query.setString(1, sink);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        verifyReturnProof(rows, mail, sink);
      }
    }
    require(escrowBalance(connection, sink) == mail.gold());
    return sink;
  }

  private static void verifyReturnProof(ResultSet rows, Message mail, String sink) throws SQLException {
    long txId = rows.getLong(1);
    String requestKey = rows.getString(2);
    String source = rows.getString(4);
    require(mail.gold() > 0);
    require(source != null && source.matches(ESCROW_PATTERN) && !source.equals(sink));
    String expectedKey = "ordinary-mail:return:" + source.substring(ESCROW_PREFIX.length());
    require(expectedKey.equals(requestKey));
    proof(rows, REFUND, source, sink, -mail.gold(), -1, 2);
    require(rows.getLong(9) == 0L);
    require(rows.next() && rows.getLong(1) == txId);
    proof(rows, REFUND, source, sink, mail.gold(), 1, 2);
    require(rows.getLong(9) == mail.gold() && !rows.next());
  }

  private static void proof(
      ResultSet rows, int opcode, String source, String sink, int delta, int side, int offset)
      throws SQLException {
    require(rows.getInt(1 + offset) == opcode
        && source.equals(rows.getString(2 + offset))
        && sink.equals(rows.getString(3 + offset))
        && "GOLD".equals(rows.getString(4 + offset))
        && rows.getLong(5 + offset) == 0L
        && rows.getInt(6 + offset) == delta
        && rows.getLong(7 + offset) >= 0L
        && rows.getInt(8 + offset) == 1
        && rows.getInt(9 + offset) == side);
  }

  private static boolean hasTransaction(Connection connection, String requestKey) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM economy_ledger_tx WHERE request_key=? LIMIT 1")) {
      query.setString(1, requestKey);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static long escrowBalance(Connection connection, String account) throws SQLException {
    String sql = """
        SELECT coalesce(sum(CASE WHEN sink_account=? AND side=1 THEN delta_amount
                                 WHEN source_account=? AND side=-1 THEN delta_amount
                                 ELSE 0 END), 0)
          FROM economy_double_entry_journal
         WHERE sink_account=? OR source_account=?
        """;
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, account);
      query.setString(2, account);
      query.setString(3, account);
      query.setString(4, account);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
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
