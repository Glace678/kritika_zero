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

  /** A legacy or system receipt has no send key. An existing malformed proof must not release money. */
  public static String bookedEscrow(Connection connection, long recipient, Message mail) throws SQLException {
    if (!hasLedger(connection)) {
      return null;
    }
    String sink = escrow(recipient, mail.id());
    try (var query = connection.prepareStatement(SEND_PROOF)) {
      query.setString(1, key("send", recipient, mail.id()));
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String sender = rows.getString(2);
        require(mail.gold() > 0);
        require(sender != null && sender.matches("character:[1-9][0-9]{0,18}")
            && !sender.equals(UnifiedGameLedgerRepository.player(recipient)));
        proof(rows, sender, sink, -mail.gold(), -1);
        require(rows.next());
        proof(rows, sender, sink, mail.gold(), 1);
        require(rows.getLong(7) == mail.gold() && !rows.next());
      }
    }
    return sink;
  }

  private static void proof(ResultSet rows, String sender, String sink, int delta, int side)
      throws SQLException {
    require(rows.getInt(1) == SEND && sender.equals(rows.getString(2)) && sink.equals(rows.getString(3))
        && "GOLD".equals(rows.getString(4)) && rows.getLong(5) == 0 && rows.getInt(6) == delta
        && rows.getLong(7) >= 0 && rows.getInt(8) == 1 && rows.getInt(9) == side);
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
