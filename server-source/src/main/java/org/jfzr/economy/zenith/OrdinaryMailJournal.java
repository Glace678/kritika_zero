// 【模块职责】为普通角色之间实际扣除的金币、钻石与托管物品记托管，领取/退信/没收时按不可变凭证销账。
// 【上游入口与下游输出】MailService/MailEscrow 传入真实邮件主键、货币余额与托管物品，使用统一复式账本。
// 【线程模型与不变量】只在既有 BEGIN IMMEDIATE 内读写；QUARTZ 暂不在 LedgerSchema 约束内，留待跨界升级。
// 【安全修改指南】不追记历史/系统信件；关闭新账后仍付清已有托管；兼容历史仅记 GOLD 的旧邮件。
package org.jfzr.economy.zenith;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.economy.MailService.Message;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;

public final class OrdinaryMailJournal {
  private static final int SEND = 0x59D4;
  private static final int CLAIM = 0x3096;
  private static final int REFUND = 0x3097;

  private static final String SEND_PROOF = """
      SELECT t.reason_opcode,j.source_account,j.sink_account,j.asset_type,j.item_uid,j.delta_amount,
             j.balance_after,j.pair_no,j.side
        FROM economy_ledger_tx t LEFT JOIN economy_double_entry_journal j ON j.tx_id=t.tx_id
       WHERE t.request_key=? ORDER BY j.pair_no, j.side
      """;

  public record BookedItem(String asset, long itemUid, int units) {}

  public record BookedEscrow(String account, int gold, long dia, List<BookedItem> items) {}

  private OrdinaryMailJournal() {}

  private static String key(String operation, long recipient, long id) {
    return "ordinary-mail:" + operation + ":" + recipient + ":" + id;
  }

  private static String escrow(long recipient, long id) {
    return "escrow:mail:" + recipient + ":" + id;
  }

  public static void sent(Connection connection, long sender, long recipient, long id, int amount, long balance)
      throws SQLException {
    sent(connection, sender, recipient, id, amount, balance, 0L, 0L, List.of());
  }

  /** Books GOLD, DIA, and escrowed items in one tx. QUARTZ is excluded pending LedgerSchema upgrade. */
  public static void sent(
      Connection connection,
      long sender,
      long recipient,
      long id,
      int gold,
      long goldAfter,
      long dia,
      long diaAfter,
      List<EscrowedItemSpec> items)
      throws SQLException {
    List<EscrowedItemSpec> safeItems = items == null ? List.of() : items;
    require(gold > 0 || dia > 0L || !safeItems.isEmpty());
    var ledger = new UnifiedGameLedgerRepository(connection, SEND, key("send", recipient, id));
    String source = UnifiedGameLedgerRepository.player(sender);
    String sink = escrow(recipient, id);
    if (gold > 0) {
      ledger.transfer(source, sink, "GOLD", 0L, gold, goldAfter, gold);
    }
    if (dia > 0L) {
      ledger.transfer(source, sink, "DIA", 0L, dia, diaAfter, dia);
    }
    for (EscrowedItemSpec spec : safeItems) {
      require(spec != null && spec.itemUid() != 0L && spec.stackCount() > 0);
      ledger.transfer(source, sink, UnifiedGameLedgerRepository.item(spec.itemId()),
          spec.itemUid(), spec.stackCount(), 0L, spec.stackCount());
    }
  }

  /** A legacy or system receipt has no booking key. An existing malformed proof must not release assets. */
  public static BookedEscrow bookedEscrow(
      Connection connection, long recipient, Message mail, long dia, List<EscrowedItemSpec> heldItems)
      throws SQLException {
    if (!hasLedger(connection)) {
      return null;
    }
    Map<Long, EscrowedItemSpec> byUid = indexItems(heldItems);
    BookedEscrow sendProof = readProof(
        connection, key("send", recipient, mail.id()), SEND, recipient, mail, dia, byUid, false);
    if (sendProof != null) {
      return sendProof;
    }
    return readProof(
        connection, key("return", recipient, mail.id()), REFUND, recipient, mail, dia, byUid, true);
  }

  private static Map<Long, EscrowedItemSpec> indexItems(List<EscrowedItemSpec> heldItems) {
    if (heldItems == null || heldItems.isEmpty()) {
      return Map.of();
    }
    var byUid = new HashMap<Long, EscrowedItemSpec>(heldItems.size());
    for (EscrowedItemSpec spec : heldItems) {
      byUid.put(spec.itemUid(), spec);
    }
    return byUid;
  }

  private static BookedEscrow readProof(
      Connection connection,
      String requestKey,
      int expectedOpcode,
      long recipient,
      Message mail,
      long expectedDia,
      Map<Long, EscrowedItemSpec> heldByUid,
      boolean returnTransfer)
      throws SQLException {
    String sink = escrow(recipient, mail.id());
    try (var query = connection.prepareStatement(SEND_PROOF)) {
      query.setString(1, requestKey);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return parseProofRows(rows, expectedOpcode, recipient, sink, mail, expectedDia, heldByUid, returnTransfer);
      }
    }
  }

  private static BookedEscrow parseProofRows(
      ResultSet rows,
      int expectedOpcode,
      long recipient,
      String sink,
      Message mail,
      long expectedDia,
      Map<Long, EscrowedItemSpec> heldByUid,
      boolean returnTransfer)
      throws SQLException {
    String source = rows.getString(2);
    validateSource(source, recipient, sink, returnTransfer);
    int bookedGold = 0;
    long bookedDia = 0L;
    var bookedItems = new ArrayList<BookedItem>();
    Set<Long> seenUids = new HashSet<>();
    int pairNo = 1;
    do {
      BookedItem leg = readPair(rows, expectedOpcode, source, sink, pairNo++);
      if ("GOLD".equals(leg.asset())) {
        require(leg.itemUid() == 0L && bookedGold == 0 && mail.gold() > 0 && leg.units() == mail.gold());
        bookedGold = leg.units();
      } else if ("DIA".equals(leg.asset())) {
        require(leg.itemUid() == 0L && bookedDia == 0L && expectedDia > 0L && leg.units() == expectedDia);
        bookedDia = leg.units();
      } else {
        validateBookedItem(leg, heldByUid, seenUids);
        bookedItems.add(leg);
      }
    } while (rows.next());
    require(bookedGold > 0 || bookedDia > 0L || !bookedItems.isEmpty());
    return new BookedEscrow(sink, bookedGold, bookedDia, List.copyOf(bookedItems));
  }

  private static void validateSource(String source, long recipient, String sink, boolean returnTransfer)
      throws SQLException {
    if (returnTransfer) {
      require(source != null && source.matches("escrow:mail:[1-9][0-9]{0,18}:[1-9][0-9]{0,18}")
          && !source.equals(sink));
      return;
    }
    require(source != null && source.matches("character:[1-9][0-9]{0,18}")
        && !source.equals(UnifiedGameLedgerRepository.player(recipient)));
  }

  private static BookedItem readPair(
      ResultSet rows, int expectedOpcode, String source, String sink, int expectedPair)
      throws SQLException {
    String asset = rows.getString(4);
    long uid = rows.getLong(5);
    int debitDelta = rows.getInt(6);
    require(asset != null && !asset.isBlank() && debitDelta < 0);
    int amount = -debitDelta;
    verifyLeg(rows, expectedOpcode, source, sink, asset, uid, -amount, expectedPair, -1);
    require(rows.next());
    verifyLeg(rows, expectedOpcode, source, sink, asset, uid, amount, expectedPair, 1);
    require(rows.getLong(7) == amount);
    return new BookedItem(asset, uid, amount);
  }

  private static void validateBookedItem(
      BookedItem leg, Map<Long, EscrowedItemSpec> heldByUid, Set<Long> seenUids)
      throws SQLException {
    require(leg.asset().startsWith("ITEM:") && leg.asset().length() > 5
        && leg.itemUid() != 0L && seenUids.add(leg.itemUid()));
    EscrowedItemSpec spec = heldByUid.get(leg.itemUid());
    require(spec != null
        && UnifiedGameLedgerRepository.item(spec.itemId()).equals(leg.asset())
        && spec.stackCount() == leg.units());
  }

  private static void verifyLeg(
      ResultSet rows,
      int expectedOpcode,
      String source,
      String sink,
      String asset,
      long uid,
      int delta,
      int pairNo,
      int side)
      throws SQLException {
    require(rows.getInt(1) == expectedOpcode
        && source.equals(rows.getString(2))
        && sink.equals(rows.getString(3))
        && asset.equals(rows.getString(4))
        && rows.getLong(5) == uid
        && rows.getInt(6) == delta
        && rows.getLong(7) >= 0
        && rows.getInt(8) == pairNo
        && rows.getInt(9) == side);
  }

  private static boolean hasLedger(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery(
            "SELECT 1 FROM sqlite_schema WHERE type='table' AND name='economy_ledger_tx'")) {
      return rows.next();
    }
  }

  public static void claimed(
      Connection connection,
      long recipient,
      Message mail,
      BookedEscrow booked,
      long goldAfter,
      long diaAfter)
      throws SQLException {
    require(booked != null && escrow(recipient, mail.id()).equals(booked.account()));
    var ledger = new UnifiedGameLedgerRepository(connection, CLAIM, key("claim", recipient, mail.id()));
    String sink = UnifiedGameLedgerRepository.player(recipient);
    if (booked.gold() > 0) {
      ledger.transfer(booked.account(), sink, "GOLD", 0L, booked.gold(), 0L, goldAfter);
    }
    if (booked.dia() > 0L) {
      ledger.transfer(booked.account(), sink, "DIA", 0L, booked.dia(), 0L, diaAfter);
    }
    for (BookedItem item : booked.items()) {
      ledger.transfer(booked.account(), sink, item.asset(), item.itemUid(), item.units(), 0L, item.units());
    }
  }

  public static void returned(
      Connection connection,
      long origRecipient,
      long origMailId,
      long senderId,
      long returnMailId,
      BookedEscrow booked)
      throws SQLException {
    require(origRecipient > 0L && origMailId > 0L && senderId > 0L && returnMailId > 0L
        && booked != null && escrow(origRecipient, origMailId).equals(booked.account()));
    var ledger = new UnifiedGameLedgerRepository(connection, REFUND, key("return", senderId, returnMailId));
    String sink = escrow(senderId, returnMailId);
    if (booked.gold() > 0) {
      ledger.transfer(booked.account(), sink, "GOLD", 0L, booked.gold(), 0L, booked.gold());
    }
    if (booked.dia() > 0L) {
      ledger.transfer(booked.account(), sink, "DIA", 0L, booked.dia(), 0L, booked.dia());
    }
    for (BookedItem item : booked.items()) {
      ledger.transfer(booked.account(), sink, item.asset(), item.itemUid(), item.units(), 0L, item.units());
    }
  }

  public static void forfeited(
      Connection connection,
      long recipientId,
      long mailId,
      BookedEscrow booked,
      String idempotencyKey)
      throws SQLException {
    require(recipientId > 0L && mailId > 0L && booked != null
        && escrow(recipientId, mailId).equals(booked.account())
        && idempotencyKey != null && !idempotencyKey.isBlank());
    var ledger = new UnifiedGameLedgerRepository(connection, REFUND, idempotencyKey);
    if (booked.gold() > 0) {
      ledger.forfeitToOrphanEscrow(booked.account(), "GOLD", 0L, booked.gold());
    }
    if (booked.dia() > 0L) {
      ledger.forfeitToOrphanEscrow(booked.account(), "DIA", 0L, booked.dia());
    }
    for (BookedItem item : booked.items()) {
      ledger.forfeitToOrphanEscrow(booked.account(), item.asset(), item.itemUid(), item.units());
    }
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
