// 【模块职责】卡片收藏、保留、已有重复卡与确认业务。
// 【上下游】由 Phase9Expansion 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.protocol.*;

public final class Phase9WireCardCollection {
  private static final Set<String> CARD_GRADES =
      Set.of("LOW", "MIDDLE", "HIGH", "RARE", "LEGENDARY", "MYTH");

  private Phase9WireCardCollection() {}

  public static void collectCards(
      Database db, long acct, String key, int n, String resourceRoot) throws SQLException {
    require(db != null && acct > 0 && key != null && !key.isBlank());
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      mint(connection, acct, key, n);
      CardDeckSupport.refreshSummaryIfPresent(connection, acct, resourceRoot);
      tx.commit();
    }
  }

  public static void upgradeCardStar(
      Database db, long acct, String cardId, int consumeCount, String resourceRoot)
      throws SQLException {
    require(db != null);
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      CardDeckSupport.upgradeStarInTxn(connection, acct, cardId, consumeCount, resourceRoot);
      tx.commit();
    }
  }

  public static void equipDeckSlot(
      Database db, long acct, int slotIndex, String cardId, String resourceRoot, long nowSec)
      throws SQLException {
    CardDeckSupport.equipSlot(db, acct, slotIndex, cardId, resourceRoot, nowSec);
  }

  public static void unequipDeckSlot(Database db, long acct, int slotIndex, String resourceRoot)
      throws SQLException {
    CardDeckSupport.unequipSlot(db, acct, slotIndex, resourceRoot);
  }

  public static void recordBattleOutcome(
      Database db,
      long acct,
      String cardId,
      CardDeckSupport.BattleOutcome outcome,
      String resourceRoot)
      throws SQLException {
    CardDeckSupport.recordBattleOutcome(db, acct, cardId, outcome, resourceRoot);
  }

  public static List<CardDeckSupport.DeckSlot> listDeckSlots(Database db, long acct)
      throws SQLException {
    return CardDeckSupport.listDeckSlots(db, acct);
  }

  public static CardDeckSupport.DeckSummary deckSummary(Database db, long acct)
      throws SQLException {
    return CardDeckSupport.readDeckSummary(db, acct);
  }

  static void mint(Connection connection, long acct, String key, int n) throws SQLException {
    require(acct > 0 && key != null && !key.isBlank() && n >= 1 && n <= 999);
    require(one(connection, "SELECT count(*) FROM RandomCardInfo WHERE Id=?", key) > 0);
    exec(
        connection,
        "INSERT INTO account_login_card(account_id,card_id,count) VALUES(?,?,?)"
            + " ON CONFLICT(account_id,card_id) DO UPDATE SET count=count+excluded.count",
        acct,
        key,
        n);
  }

  static int spendDuplicateCards(
      Phase9Expansion ctx, Connection connection, Phase9Wire.Request request, long acct, int op)
      throws Exception {
    String cardId = request.text(0);
    int n = request.i(1);
    require(acct > 0 && cardId != null && !cardId.isBlank() && n > 0 && n <= 999);
    if (op == 0x544F) {
      CardDeckSupport.upgradeStarInTxn(connection, acct, cardId, n, ctx.game.root);
    } else {
      boolean equipped = CardDeckSupport.isEquipped(connection, acct, cardId);
      String guard = equipped ? " AND count>?" : " AND count>=?";
      require(
          exec(
                  connection,
                  "UPDATE account_login_card SET count=count-? WHERE account_id=? AND card_id=?"
                      + guard,
                  n,
                  acct,
                  cardId,
                  n)
              == 1);
      if (!equipped) {
        exec(
            connection,
            "DELETE FROM account_login_card WHERE account_id=? AND card_id=? AND count=0",
            acct,
            cardId);
      }
      ctx.add(connection, "points", n);
      CardDeckSupport.refreshSummaryIfPresent(connection, acct, ctx.game.root);
    }
    return n;
  }

  static int collectOrConfirmCards(
      Phase9Expansion ctx, Connection connection, Phase9Wire.Request request, long acct, int op)
      throws Exception {
    String[] grades = {"LOW", "MIDDLE", "HIGH", "RARE", "LEGENDARY", "MYTH"};
    require(request.i(0) >= 0 && request.i(0) < grades.length);
    String grade = grades[request.i(0)];
    if (op == 0x1CDC) {
      return confirm(connection, acct, grade, null, ctx.now);
    }

    int total = 0;
    try (var findAccountLoginCard =
        connection.prepareStatement(
            "SELECT card_id,count FROM account_login_card WHERE account_id=?"
                + " AND count>1 AND card_id IN(SELECT Id FROM RandomCardInfo WHERE Grade=?)")) {
      findAccountLoginCard.setLong(1, acct);
      findAccountLoginCard.setString(2, grade);
      try (var rows = findAccountLoginCard.executeQuery()) {
        while (rows.next()) {
          total = Math.addExact(total, rows.getInt(2) - 1);
        }
      }
    }
    require(total > 0);
    exec(
        connection,
        "UPDATE account_login_card SET count=1 WHERE account_id=? AND count>1"
            + " AND card_id IN(SELECT Id FROM RandomCardInfo WHERE Grade=?)",
        acct,
        grade);
    ctx.add(connection, "points", total);
    return total;
  }

  static int cards(
      Phase9Expansion ctx, Connection connection, Phase9Wire.Request request, long acct)
      throws Exception {
    int op = request.shape().opcode();
    if (op == 0x544F || op == 0x9510) {
      return spendDuplicateCards(ctx, connection, request, acct, op);
    }
    if (op == 0x4FBB) {
      String card = ctx.take(connection, request.i(0), 1, request.i(1), "Card_*");
      mint(connection, acct, card, request.i(1));
      return request.i(1);
    }
    if (op == 0x7151 || op == 0x135B) {
      return makeCard(ctx, connection, request, acct, op);
    }
    if (op == 0xF3B8 || op == 0x1CDC) {
      return collectOrConfirmCards(ctx, connection, request, acct, op);
    }
    if (op == 0x9077) {
      return confirm(connection, acct, null, request.oid(0), ctx.now);
    }

    require(op == 0xB5E2);
    return redrawCard(ctx, connection, request, acct);
  }

  private static int redrawCard(
      Phase9Expansion ctx, Connection connection, Phase9Wire.Request request, long acct)
      throws SQLException {
    long oidCard = request.oid(0);
    int redrawCount;
    String expirationTime;
    try (var findPending =
        connection.prepareStatement(
            "SELECT redraw_count,expiration_time FROM account_login_redraw_card"
                + " WHERE account_id=? AND oid_card=?")) {
      findPending.setLong(1, acct);
      findPending.setLong(2, oidCard);
      try (var rows = findPending.executeQuery()) {
        require(rows.next());
        redrawCount = rows.getInt(1);
        expirationTime = rows.getString(2);
      }
    }
    require(redrawCount < 5 && isNotExpired(expirationTime, ctx.now));
    ctx.add(connection, "points", -1);
    String id =
        Phase9Expansion.text(connection, "SELECT Id FROM RandomCardInfo ORDER BY random() LIMIT 1");
    require(
        exec(
                connection,
                "UPDATE account_login_redraw_card SET card_hash=?,redraw_count=redraw_count+1 WHERE"
                    + " account_id=? AND oid_card=? AND redraw_count<5",
                OpcodeHash.hash(id),
                acct,
                oidCard)
            == 1);
    return 1;
  }

  private static boolean isNotExpired(String rawExpiration, long nowEpochSec) {
    if (rawExpiration == null || rawExpiration.isBlank()) {
      return true;
    }
    String trimmed = rawExpiration.trim();
    if (isDecimalInteger(trimmed)) {
      try {
        return Long.parseLong(trimmed) > nowEpochSec;
      } catch (NumberFormatException overflow) {
        return false;
      }
    }
    Instant expiry = parseExpirationInstant(trimmed);
    return expiry != null && expiry.isAfter(Instant.ofEpochSecond(nowEpochSec));
  }

  private static boolean isDecimalInteger(String text) {
    int start = text.startsWith("-") ? 1 : 0;
    if (start >= text.length()) {
      return false;
    }
    for (int i = start; i < text.length(); i++) {
      if (!Character.isDigit(text.charAt(i))) {
        return false;
      }
    }
    return true;
  }

  private static Instant parseExpirationInstant(String text) {
    try {
      if (text.endsWith("Z") || text.endsWith("z")) {
        return Instant.parse(text);
      }
      String normalized = text.replace(' ', 'T');
      int tIndex = normalized.indexOf('T');
      if (tIndex > 0 && hasOffsetSuffix(normalized, tIndex + 1)) {
        return OffsetDateTime.parse(normalized).toInstant();
      }
      return LocalDateTime.parse(normalized).toInstant(ZoneOffset.UTC);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }

  private static boolean hasOffsetSuffix(String text, int fromIndex) {
    return text.indexOf('+', fromIndex) >= 0 || text.indexOf('-', fromIndex) >= 0;
  }

  private static int makeCard(
      Phase9Expansion ctx, Connection connection, Phase9Wire.Request request, long acct, int op)
      throws SQLException {
    int n = request.i(1);
    require(n > 0 && n <= 50);
    String requested = request.text(0);
    String id;
    if (op == 0x135B) {
      if (requested != null && CARD_GRADES.contains(requested)) {
        id =
            Phase9Expansion.text(
                connection,
                "SELECT Id FROM RandomCardInfo WHERE Grade=? ORDER BY random() LIMIT 1",
                requested);
      } else {
        id =
            Phase9Expansion.text(
                connection, "SELECT Id FROM RandomCardInfo ORDER BY random() LIMIT 1");
      }
    } else {
      id =
          Phase9Expansion.text(
              connection, "SELECT Id FROM RandomCardInfo WHERE Id=? LIMIT 1", requested);
    }
    ctx.add(connection, "points", -n * 3);
    mint(connection, acct, id, n);
    return n;
  }

  private static void collectKnownCards(
      ResultSet rows, Map<Long, String> cards, Map<Long, String> ids, long nowEpochSec)
      throws SQLException {
    while (rows.next()) {
      String id = cards.get(rows.getLong(2));
      if (id != null && isNotExpired(rows.getString(3), nowEpochSec)) {
        ids.put(rows.getLong(1), id);
      }
    }
  }

  static int confirm(
      Connection connection, long acct, String grade, Long oid, long nowEpochSec)
      throws SQLException {
    Map<Long, String> cards = new HashMap<>();
    Map<Long, String> ids = new LinkedHashMap<>();
    try (var findRandomCardInfo =
        connection.prepareStatement(
            "SELECT DISTINCT Id FROM RandomCardInfo WHERE ? IS NULL OR Grade=?")) {
      findRandomCardInfo.setString(1, grade);
      findRandomCardInfo.setString(2, grade);
      try (var rows = findRandomCardInfo.executeQuery()) {
        while (rows.next()) {
          String id = rows.getString(1);
          long key = OpcodeHash.hash(id);
          require(cards.put(key, id) == null);
        }
      }
    }
    try (var findAccountLoginRedrawCard =
        connection.prepareStatement(
            "SELECT oid_card,card_hash,expiration_time FROM account_login_redraw_card"
                + " WHERE account_id=? AND (? IS NULL OR oid_card=?)")) {
      findAccountLoginRedrawCard.setLong(1, acct);
      findAccountLoginRedrawCard.setObject(2, oid);
      findAccountLoginRedrawCard.setObject(3, oid);
      try (var rows = findAccountLoginRedrawCard.executeQuery()) {
        collectKnownCards(rows, cards, ids, nowEpochSec);
      }
    }
    require(!ids.isEmpty());
    for (var entry : ids.entrySet()) {
      require(
          exec(
                  connection,
                  "DELETE FROM account_login_redraw_card WHERE account_id=? AND oid_card=?",
                  acct,
                  entry.getKey())
              == 1);
      mint(connection, acct, entry.getValue(), 1);
    }
    return ids.size();
  }
}
