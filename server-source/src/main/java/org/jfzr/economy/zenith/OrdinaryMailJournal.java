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
  private static final int EXCHANGE_CANCEL = 0x057A;
  private static final int CASH_EXCHANGE_BUY_GOLD = 0xCB21;
  private static final int AUCTION_BUY = 0x3356;
  private static final int AUCTION_CANCEL = 0x9E6C;
  private static final int BETTING_REWARD = 0xA89C;
  private static final int EXCHANGE_SETTLE = 0xCB21;

  private static final String SEND_PROOF = """
      SELECT t.reason_opcode,j.source_account,j.sink_account,j.asset_type,j.item_uid,j.delta_amount,
             j.balance_after,j.pair_no,j.side
        FROM economy_ledger_tx t LEFT JOIN economy_double_entry_journal j ON j.tx_id=t.tx_id
       WHERE t.request_key=? ORDER BY j.pair_no, j.side
      """;
  private static final String RETURN_PROOF = """
      SELECT t.reason_opcode,j.source_account,j.sink_account,j.asset_type,j.item_uid,j.delta_amount,
             j.balance_after,j.pair_no,j.side,t.tx_id,t.request_key
        FROM economy_ledger_tx t JOIN economy_double_entry_journal j ON j.tx_id=t.tx_id
       WHERE t.request_key GLOB 'ordinary-mail:return:*' AND j.sink_account=?
       ORDER BY t.tx_id,j.pair_no,j.side
      """;
  private static final String ESCROW_PREFIX = "escrow:mail:";
  private static final String ESCROW_PATTERN = "escrow:mail:[1-9][0-9]{0,18}:[1-9][0-9]{0,18}";
  private static final String CHARACTER_PATTERN = "character:[1-9][0-9]{0,18}";

  private static final String SINK_PROOF = """
      SELECT t.reason_opcode,j.source_account,j.sink_account,j.asset_type,j.item_uid,j.delta_amount,
             j.balance_after,j.pair_no,j.side,j.tx_id
        FROM economy_double_entry_journal j JOIN economy_ledger_tx t ON t.tx_id=j.tx_id
       WHERE j.sink_account=?
       ORDER BY j.tx_id,j.pair_no,j.side
      """;

  private static final String OUTBOUND_SETTLEMENT = """
      SELECT 1 FROM economy_double_entry_journal
       WHERE source_account=?
       LIMIT 1
      """;

  private static final String UNSETTLED_ESCROW_BALANCE = """
      SELECT asset_type, item_uid,
             SUM(CASE WHEN sink_account=? AND side=1 THEN delta_amount
                      WHEN source_account=? AND side=-1 THEN delta_amount
                      ELSE 0 END) AS net_amount
        FROM economy_double_entry_journal
       WHERE (sink_account=? OR source_account=?)
         AND (asset_type IN ('GOLD','DIA') OR asset_type GLOB 'ITEM:?*')
       GROUP BY asset_type, item_uid
      HAVING net_amount > 0
       ORDER BY asset_type, item_uid
      """;

  public record BookedItem(String asset, long itemUid, int units) {}

  public record BookedEscrow(String account, int gold, long dia, List<BookedItem> items) {}

  private OrdinaryMailJournal() {}

  private static String key(String operation, long recipient, long id) {
    return "ordinary-mail:" + operation + ":" + recipient + ":" + id;
  }

  private static String escrow(long recipient, long id) {
    return ESCROW_PREFIX + recipient + ":" + id;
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
    require(sender > 0L && recipient > 0L && sender != recipient && id > 0L);
    require(gold >= 0 && dia >= 0L && (gold > 0 || dia > 0L || !safeItems.isEmpty()));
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

  public static String bookedEscrow(Connection connection, long recipient, Message mail)
      throws SQLException {
    BookedEscrow booked = bookedEscrow(connection, recipient, mail, 0L, List.of());
    return booked == null ? null : booked.account();
  }

  /** A legacy or system receipt has no booking key. An existing malformed proof must not release assets. */
  public static BookedEscrow bookedEscrow(
      Connection connection, long recipient, Message mail, long dia, List<EscrowedItemSpec> heldItems)
      throws SQLException {
    if (!hasLedger(connection)) {
      return null;
    }
    String sink = escrow(recipient, mail.id());
    Map<Long, EscrowedItemSpec> byUid = indexItems(heldItems);
    String sendKey = key("send", recipient, mail.id());
    BookedEscrow sendProof = readProof(
        connection, sendKey, SEND, recipient, mail, dia, byUid, false);
    if (sendProof != null) {
      return sendProof;
    }
    if (hasTransaction(connection, sendKey)) {
      return null;
    }
    BookedEscrow returnProof = readReturnProof(connection, recipient, mail, dia, byUid, sink);
    if (returnProof != null) {
      return returnProof;
    }
    if (mail.gold() > 0 || dia > 0L || !byUid.isEmpty()) {
      return readSystemEscrowProof(connection, recipient, mail, dia, byUid, sink);
    }
    return null;
  }

  /** Returns positive unsettled net balances for the real mail escrow account, or null if none. */
  public static BookedEscrow unsettledEscrow(Connection connection, long recipientId, long mailId)
      throws SQLException {
    if (recipientId <= 0L || mailId <= 0L || !hasLedger(connection)) {
      return null;
    }
    String account = escrow(recipientId, mailId);
    List<BookedItem> entries = queryUnsettledEntries(connection, account);
    if (entries.isEmpty()) {
      return null;
    }
    int gold = 0;
    long dia = 0L;
    var items = new ArrayList<BookedItem>();
    for (BookedItem entry : entries) {
      if ("GOLD".equals(entry.asset()) && entry.itemUid() == 0L) {
        gold = entry.units();
      } else if ("DIA".equals(entry.asset()) && entry.itemUid() == 0L) {
        dia = entry.units();
      } else if (isItemAsset(entry.asset()) && entry.itemUid() != 0L) {
        items.add(entry);
      }
    }
    if (gold <= 0 && dia <= 0L && items.isEmpty()) {
      return null;
    }
    return new BookedEscrow(account, gold, dia, List.copyOf(items));
  }

  private static List<BookedItem> queryUnsettledEntries(Connection connection, String account)
      throws SQLException {
    var entries = new ArrayList<BookedItem>();
    try (var query = connection.prepareStatement(UNSETTLED_ESCROW_BALANCE)) {
      query.setString(1, account);
      query.setString(2, account);
      query.setString(3, account);
      query.setString(4, account);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          long net = rows.getLong(3);
          require(net > 0L && net <= Integer.MAX_VALUE);
          entries.add(new BookedItem(rows.getString(1), rows.getLong(2), (int) net));
        }
      }
    }
    return entries;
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
    BookedEscrow booked;
    try (var query = connection.prepareStatement(SEND_PROOF)) {
      query.setString(1, requestKey);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        booked = parseProofRows(
            rows, expectedOpcode, recipient, sink, mail, expectedDia, heldByUid, returnTransfer);
      }
    }
    if (hasOutboundSettlement(connection, sink)) {
      return null;
    }
    return booked;
  }

  private static BookedEscrow readReturnProof(
      Connection connection,
      long recipient,
      Message mail,
      long expectedDia,
      Map<Long, EscrowedItemSpec> heldByUid,
      String sink)
      throws SQLException {
    BookedEscrow booked;
    try (var query = connection.prepareStatement(RETURN_PROOF)) {
      query.setString(1, sink);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String source = rows.getString(2);
        String requestKey = rows.getString(11);
        require(source != null && source.matches(ESCROW_PATTERN) && !source.equals(sink));
        String expectedOrigKey = "ordinary-mail:return:" + source.substring(ESCROW_PREFIX.length());
        String expectedDestKey = key("return", recipient, mail.id());
        require(expectedOrigKey.equals(requestKey) || expectedDestKey.equals(requestKey));
        booked = parseProofRows(rows, REFUND, recipient, sink, mail, expectedDia, heldByUid, true);
      }
    }
    require(!hasOutboundSettlement(connection, sink));
    return booked;
  }

  private static BookedEscrow readSystemEscrowProof(
      Connection connection,
      long recipient,
      Message mail,
      long expectedDia,
      Map<Long, EscrowedItemSpec> heldByUid,
      String sink)
      throws SQLException {
    BookedEscrow booked;
    try (var query = connection.prepareStatement(SINK_PROOF)) {
      query.setString(1, sink);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        booked = parseSystemProofRows(rows, recipient, sink, mail, expectedDia, heldByUid);
      }
    }
    require(!hasOutboundSettlement(connection, sink));
    return booked;
  }

  private static BookedEscrow parseSystemProofRows(
      ResultSet rows,
      long recipient,
      String sink,
      Message mail,
      long expectedDia,
      Map<Long, EscrowedItemSpec> heldByUid)
      throws SQLException {
    int opcode = rows.getInt(1);
    String source = rows.getString(2);
    long txId = rows.getLong(10);
    var legs = new ArrayList<BookedItem>();
    int lastPairNo = 0;
    do {
      int pairNo = rows.getInt(8);
      require(rows.getLong(10) == txId && pairNo > lastPairNo);
      lastPairNo = pairNo;
      legs.add(readSystemPair(rows, opcode, recipient, source, sink, txId, pairNo));
    } while (rows.next());
    return buildBookedEscrow(sink, legs, mail, expectedDia, heldByUid);
  }

  private static BookedItem readSystemPair(
      ResultSet rows, int opcode, long recipient, String source, String sink, long txId, int pairNo)
      throws SQLException {
    String asset = rows.getString(4);
    long uid = rows.getLong(5);
    int debitDelta = rows.getInt(6);
    require(isTrustedSystemSource(opcode, recipient, source, sink, asset)
        && debitDelta < 0 && debitDelta != Integer.MIN_VALUE);
    int amount = -debitDelta;
    verifyLeg(rows, opcode, source, sink, asset, uid, -amount, pairNo, -1);
    require(rows.next() && rows.getLong(10) == txId);
    verifyLeg(rows, opcode, source, sink, asset, uid, amount, pairNo, 1);
    require(rows.getLong(7) == amount);
    return new BookedItem(asset, uid, amount);
  }

  private static boolean isTrustedSystemSource(
      int opcode, long recipient, String source, String sink, String asset) {
    if (source == null || source.equals(sink) || asset == null) {
      return false;
    }
    if (opcode == EXCHANGE_CANCEL) {
      return "GOLD".equals(asset) && source.matches("exchange:[1-9][0-9]{0,18}");
    }
    if (opcode == CASH_EXCHANGE_BUY_GOLD) {
      return ("DIA".equals(asset) || "GOLD".equals(asset))
          && ((source.matches("character:[1-9][0-9]{0,18}")
              && !source.equals(UnifiedGameLedgerRepository.player(recipient)))
              || source.matches("escrow:cash:[1-9][0-9]{0,18}(:[1-9][0-9]{0,18})?"));
    }
    if (opcode == AUCTION_BUY) {
      return "GOLD".equals(asset)
          && source.matches("character:[1-9][0-9]{0,18}")
          && !source.equals(UnifiedGameLedgerRepository.player(recipient));
    }
    if (opcode == AUCTION_CANCEL) {
      return isItemAsset(asset) && source.matches("auction:[1-9][0-9]{0,18}");
    }
    if (opcode == REFUND) {
      return ("GOLD".equals(asset) || "DIA".equals(asset) || isItemAsset(asset))
          && source.matches(ESCROW_PATTERN);
    }
    if (opcode == BETTING_REWARD) {
      return "GOLD".equals(asset) && source.matches("betting:round:[1-9][0-9]{0,18}");
    }
    return false;
  }

  private static boolean isItemAsset(String asset) {
    return asset.startsWith("ITEM:") && asset.length() > 5;
  }

  private static boolean hasOutboundSettlement(Connection connection, String sink) throws SQLException {
    try (var query = connection.prepareStatement(OUTBOUND_SETTLEMENT)) {
      query.setString(1, sink);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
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
    var legs = new ArrayList<BookedItem>();
    int pairNo = 1;
    do {
      legs.add(readPair(rows, expectedOpcode, source, sink, pairNo++));
    } while (rows.next());
    return buildBookedEscrow(sink, legs, mail, expectedDia, heldByUid);
  }

  private static BookedEscrow buildBookedEscrow(
      String sink,
      List<BookedItem> legs,
      Message mail,
      long expectedDia,
      Map<Long, EscrowedItemSpec> heldByUid)
      throws SQLException {
    int bookedGold = 0;
    long bookedDia = 0L;
    var bookedItems = new ArrayList<BookedItem>();
    Set<Long> seenUids = new HashSet<>();
    for (BookedItem leg : legs) {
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
    }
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
    String requestKey = key("claim", recipient, mail.id());
    requireUnsettledBeforeWrite(connection, requestKey, booked.account());
    var ledger = new UnifiedGameLedgerRepository(connection, CLAIM, requestKey);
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
      long recipientId,
      long origMailId,
      long senderId,
      long returnMailId,
      int amount)
      throws SQLException {
    require(recipientId > 0L && origMailId > 0L && senderId > 0L && returnMailId > 0L && amount > 0);
    returned(
        connection,
        recipientId,
        origMailId,
        senderId,
        returnMailId,
        new BookedEscrow(escrow(recipientId, origMailId), amount, 0L, List.of()));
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
    String requestKey = key("return", origRecipient, origMailId);
    String sink = escrow(senderId, returnMailId);
    if (hasLedger(connection) && hasTransaction(connection, requestKey)) {
      verifyReturnReplay(connection, requestKey, booked, sink);
      return;
    }
    requireUnsettledBeforeWrite(connection, requestKey, booked.account());
    var ledger = new UnifiedGameLedgerRepository(connection, REFUND, requestKey);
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
    requireUnsettledBeforeWrite(connection, idempotencyKey, booked.account());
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

  private static void requireUnsettledBeforeWrite(
      Connection connection, String requestKey, String escrowAccount) throws SQLException {
    if (hasLedger(connection) && !hasTransaction(connection, requestKey)) {
      require(!hasOutboundSettlement(connection, escrowAccount));
    }
  }

  private static void verifyReturnReplay(
      Connection connection, String requestKey, BookedEscrow booked, String sink)
      throws SQLException {
    require(booked.gold() >= 0 && booked.dia() >= 0L && booked.dia() <= Integer.MAX_VALUE);
    var expected = new ArrayList<BookedItem>();
    if (booked.gold() > 0) {
      expected.add(new BookedItem("GOLD", 0L, booked.gold()));
    }
    if (booked.dia() > 0L) {
      expected.add(new BookedItem("DIA", 0L, (int) booked.dia()));
    }
    if (booked.items() != null) {
      expected.addAll(booked.items());
    }
    require(!expected.isEmpty());
    var actual = new ArrayList<BookedItem>(expected.size());
    try (var query = connection.prepareStatement(SEND_PROOF)) {
      query.setString(1, requestKey);
      try (var rows = query.executeQuery()) {
        int pairNo = 1;
        while (rows.next()) {
          actual.add(readPair(rows, REFUND, booked.account(), sink, pairNo++));
        }
      }
    }
    require(actual.equals(expected));
  }

  private static void require(boolean condition) throws SQLException {
    if (!condition) {
      throw new SQLException("Invalid booked ordinary mail settlement");
    }
  }
}
