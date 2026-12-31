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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.economy.MailService.Message;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;

public final class OrdinaryMailJournal {
  private static final int SEND = 0x59D4;
  private static final int CLAIM = 0x3096;
  private static final int REFUND = 0x3097;

  private static final List<String> TRUSTED_SYSTEM_REQUEST_PREFIXES = List.of(
      "cash_exchange:",
      "settle:exchange:",
      "partial:exchange:",
      "settle:cash-escrow:",
      "auction:",
      "betting:",
      "bet:",
      "l007:bet:",
      "ordinary-mail:");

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
  private static final String EXCHANGE_PATTERN = "exchange:[1-9][0-9]{0,18}";
  private static final String CASH_ESCROW_PATTERN = "escrow:cash:[1-9][0-9]{0,18}(:[1-9][0-9]{0,18})?";
  private static final String AUCTION_PATTERN = "auction:[1-9][0-9]{0,18}";
  private static final String BETTING_ROUND_PATTERN = "betting:round:[1-9][0-9]{0,18}";

  private static final String SINK_PROOF = """
      SELECT t.reason_opcode,j.source_account,j.sink_account,j.asset_type,j.item_uid,j.delta_amount,
             j.balance_after,j.pair_no,j.side,j.tx_id,t.request_key
        FROM economy_double_entry_journal j JOIN economy_ledger_tx t ON t.tx_id=j.tx_id
       WHERE j.sink_account=?
       ORDER BY j.tx_id,j.pair_no,j.side
      """;

  private record AssetKey(String asset, long itemUid) {}

  private static final String OUTBOUND_SETTLEMENT = """
      SELECT 1 FROM economy_double_entry_journal
       WHERE source_account=?
       LIMIT 1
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
    return readSystemEscrowProof(connection, recipient, mail, dia, byUid, sink);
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
    var balances = new LinkedHashMap<AssetKey, Long>();
    long lastTxId = Long.MIN_VALUE;
    int lastPairNo = 0;
    do {
      long txId = rows.getLong(10);
      int pairNo = rows.getInt(8);
      if (txId != lastTxId) {
        lastTxId = txId;
        lastPairNo = 0;
      }
      require(pairNo > lastPairNo);
      lastPairNo = pairNo;
      BookedItem leg = readSystemPair(rows, recipient, sink, txId, pairNo);
      var assetKey = new AssetKey(leg.asset(), leg.itemUid());
      long next = addExactLedgerUnits(balances.getOrDefault(assetKey, 0L), leg.units());
      balances.put(assetKey, next);
    } while (rows.next());
    return buildSystemBookedEscrow(sink, balances, mail, expectedDia, heldByUid);
  }

  private static BookedItem readSystemPair(
      ResultSet rows, long recipient, String sink, long txId, int pairNo)
      throws SQLException {
    int opcode = rows.getInt(1);
    String source = rows.getString(2);
    String asset = rows.getString(4);
    long uid = rows.getLong(5);
    int debitDelta = rows.getInt(6);
    String requestKey = rows.getString(11);
    require(isTrustedSystemRequestKey(requestKey)
        && isTrustedSystemSourceAccount(recipient, source, sink)
        && isSupportedEscrowAsset(asset, uid)
        && debitDelta < 0 && debitDelta != Integer.MIN_VALUE);
    int amount = -debitDelta;
    verifyLeg(rows, opcode, source, sink, asset, uid, -amount, pairNo, -1);
    require(rows.next() && rows.getLong(10) == txId && requestKey.equals(rows.getString(11)));
    verifyLeg(rows, opcode, source, sink, asset, uid, amount, pairNo, 1);
    return new BookedItem(asset, uid, amount);
  }

  private static BookedEscrow buildSystemBookedEscrow(
      String sink,
      Map<AssetKey, Long> balances,
      Message mail,
      long expectedDia,
      Map<Long, EscrowedItemSpec> heldByUid)
      throws SQLException {
    long bookedGold = 0L;
    long bookedDia = 0L;
    var bookedItems = new ArrayList<BookedItem>();
    Set<Long> seenUids = new HashSet<>();
    for (Map.Entry<AssetKey, Long> entry : balances.entrySet()) {
      AssetKey key = entry.getKey();
      long total = entry.getValue();
      require(total > 0L);
      if ("GOLD".equals(key.asset())) {
        require(key.itemUid() == 0L && total <= Integer.MAX_VALUE);
        bookedGold = total;
      } else if ("DIA".equals(key.asset())) {
        require(key.itemUid() == 0L);
        bookedDia = total;
      } else {
        require(total <= Integer.MAX_VALUE);
        var item = new BookedItem(key.asset(), key.itemUid(), (int) total);
        validateBookedItem(item, heldByUid, seenUids);
        bookedItems.add(item);
      }
    }
    require(bookedGold == mail.gold()
        && bookedDia == expectedDia
        && bookedItems.size() == heldByUid.size()
        && (bookedGold > 0L || bookedDia > 0L || !bookedItems.isEmpty()));
    return new BookedEscrow(sink, (int) bookedGold, bookedDia, List.copyOf(bookedItems));
  }

  private static boolean isTrustedSystemRequestKey(String requestKey) {
    if (requestKey == null || requestKey.isBlank()) {
      return false;
    }
    for (String prefix : TRUSTED_SYSTEM_REQUEST_PREFIXES) {
      if (requestKey.startsWith(prefix) && requestKey.length() > prefix.length()) {
        return true;
      }
    }
    return false;
  }

  private static boolean isTrustedSystemSourceAccount(long recipient, String source, String sink) {
    if (source == null || source.equals(sink)) {
      return false;
    }
    if (source.matches(EXCHANGE_PATTERN)
        || source.matches(CASH_ESCROW_PATTERN)
        || source.matches(AUCTION_PATTERN)
        || source.matches(BETTING_ROUND_PATTERN)
        || source.matches(ESCROW_PATTERN)) {
      return true;
    }
    return source.matches(CHARACTER_PATTERN)
        && !source.equals(UnifiedGameLedgerRepository.player(recipient));
  }

  private static boolean isSupportedEscrowAsset(String asset, long uid) {
    if ("GOLD".equals(asset) || "DIA".equals(asset)) {
      return uid == 0L;
    }
    return asset != null && isItemAsset(asset) && uid != 0L;
  }

  private static long addExactLedgerUnits(long current, int delta) throws SQLException {
    try {
      return Math.addExact(current, delta);
    } catch (ArithmeticException overflow) {
      throw new SQLException("Invalid booked ordinary mail settlement", overflow);
    }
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
