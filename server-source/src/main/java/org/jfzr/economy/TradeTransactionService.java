// 【模块职责】基于 SQLite 持久化双人面对面交易状态机、物品与货币托管及崩溃恢复。
// 【上游入口与下游输出】供 P12SocialService 委派交易报文，供 Bootstrap 启动时调用 recoverPendingEscrows。
// 【线程模型与不变量】所有状态变更在 BEGIN IMMEDIATE 内执行；严格 UID 唯一与金币钻石守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整税率或状态流转后复测并发确认、伪造 UID 与崩溃回滚用例。

package org.jfzr.economy;

import static org.jfzr.economy.TradeEscrowStore.*;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels.*;

public final class TradeTransactionService {
  private static final int DIA_FEE_DIVISOR = 20;
  private final Database db;

  public TradeTransactionService(Database db) {
    this.db = db;
  }

  public static long calculateDiaFee(long diaAmount) {
    return diaAmount <= 0L ? 0L : diaAmount / DIA_FEE_DIVISOR;
  }

  public static void installSchema(Database db) throws Exception {
    TradeModels.runImmediate(
        db,
        connection -> {
          ensureSchema(connection);
          return null;
        });
  }

  static void ensureSchema(Connection connection) throws SQLException {
    try (Statement stmt = connection.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS trade_sessions ("
              + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL,"
              + "partner_id INTEGER NOT NULL DEFAULT 0, target_name TEXT NOT NULL,"
              + "status TEXT NOT NULL CHECK(status IN ('PENDING','OPEN','FIRST_CONFIRMED','COMMITTED','ROLLED_BACK')),"
              + "first_confirmer_id INTEGER NOT NULL DEFAULT 0, version INTEGER NOT NULL DEFAULT 0,"
              + "created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS trade_escrow_items ("
              + "escrow_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "trade_id TEXT NOT NULL REFERENCES trade_sessions(trade_id),"
              + "owner_id INTEGER NOT NULL, item_uid INTEGER NOT NULL, origin_uid INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT NOT NULL,"
              + "durability REAL NOT NULL, stack_count INTEGER NOT NULL CHECK(stack_count>0),"
              + "enhance_level INTEGER NOT NULL DEFAULT 0, option_choice TEXT,"
              + "tab INTEGER NOT NULL, origin_slot INTEGER NOT NULL,"
              + "state TEXT NOT NULL CHECK(state IN ('HELD','SETTLED','RETURNED')),"
              + "UNIQUE(trade_id,item_uid))");
      stmt.execute(
          "CREATE UNIQUE INDEX IF NOT EXISTS ux_trade_escrow_held_uid "
              + "ON trade_escrow_items(item_uid) WHERE state='HELD'");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS trade_escrow_currency ("
              + "trade_id TEXT NOT NULL REFERENCES trade_sessions(trade_id),"
              + "owner_id INTEGER NOT NULL, asset TEXT NOT NULL CHECK(asset IN ('GOLD','DIA')),"
              + "amount INTEGER NOT NULL CHECK(amount>=0),"
              + "state TEXT NOT NULL CHECK(state IN ('HELD','SETTLED','RETURNED')),"
              + "PRIMARY KEY(trade_id,owner_id,asset))");
    }
  }

  public TradeSession beginTrade(long initiatorId, String targetName) throws Exception {
    if (initiatorId <= 0L || targetName == null || targetName.isBlank()) {
      throw new IllegalArgumentException("Invalid trade initiation");
    }
    String safeTarget = targetName.trim();
    return TradeModels.runImmediate(
        db,
        connection -> {
          ensureSchema(connection);
          requireActiveCharacter(connection, initiatorId);
          requireNoActiveTrade(connection, initiatorId);
          long now = Instant.now().getEpochSecond();
          String tradeId = "tr-" + initiatorId + "-" + UUID.randomUUID();
          EconomyTransaction.change(
              connection,
              "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,"
                  + "first_confirmer_id,version,created_at,updated_at) VALUES(?,?,0,?,'PENDING',0,0,?,?)",
              tradeId, initiatorId, safeTarget, now, now);
          return loadSession(connection, tradeId);
        });
  }

  public TradeSession beginOpenTrade(long initiatorId, long partnerId, String targetName)
      throws Exception {
    if (initiatorId <= 0L || partnerId <= 0L || initiatorId == partnerId) {
      throw new IllegalArgumentException("Invalid trade participants");
    }
    String safeTarget = targetName == null || targetName.isBlank() ? "Partner" : targetName.trim();
    return TradeModels.runImmediate(
        db,
        connection -> {
          ensureSchema(connection);
          requireActiveCharacter(connection, initiatorId);
          requireActiveCharacter(connection, partnerId);
          requireNoActiveTrade(connection, initiatorId);
          requireNoActiveTrade(connection, partnerId);
          long now = Instant.now().getEpochSecond();
          String tradeId = "tr-" + initiatorId + "-" + UUID.randomUUID();
          EconomyTransaction.change(
              connection,
              "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,"
                  + "first_confirmer_id,version,created_at,updated_at) VALUES(?,?,?,?,'OPEN',0,0,?,?)",
              tradeId, initiatorId, partnerId, safeTarget, now, now);
          return loadSession(connection, tradeId);
        });
  }

  public TradeSession answerTrade(long partnerId, String tradeId, boolean accept)
      throws Exception {
    if (partnerId <= 0L || tradeId == null || tradeId.isBlank()) {
      throw new IllegalArgumentException("Invalid trade answer");
    }
    return TradeModels.runImmediate(
        db,
        connection -> {
          ensureSchema(connection);
          requireActiveCharacter(connection, partnerId);
          TradeSession session = loadSession(connection, tradeId);
          if (!"PENDING".equals(session.status()) || session.initiatorId() == partnerId) {
            throw new IllegalArgumentException("Trade is not awaiting partner answer");
          }
          if (!accept) {
            return rollbackSession(connection, session);
          }
          requireNoActiveTrade(connection, partnerId);
          long now = Instant.now().getEpochSecond();
          int updated =
              EconomyTransaction.change(
                  connection,
                  "UPDATE trade_sessions SET partner_id=?,status='OPEN',version=version+1,updated_at=? "
                      + "WHERE trade_id=? AND status='PENDING' AND partner_id=0",
                  partnerId, now, tradeId);
          if (updated != 1) {
            throw new IllegalStateException("Trade answer raced concurrently");
          }
          return loadSession(connection, tradeId);
        });
  }

  public EscrowedItem putItem(
      long ownerId, String tradeId, int tab, int slotIndex, int count, long expectedUid)
      throws Exception {
    if (ownerId <= 0L || tradeId == null || tradeId.isBlank() || count <= 0) {
      throw new IllegalArgumentException("Invalid trade item request");
    }
    return TradeModels.runImmediate(
        db,
        connection -> {
          ensureSchema(connection);
          TradeSession session = requireOpenParticipant(connection, ownerId, tradeId);
          EscrowedItemSpec spec =
              TradeModels.extractItemForEscrow(
                  connection, ownerId, tab, slotIndex, count, expectedUid);
          requireUidNotHeld(connection, spec.itemUid());
          long escrowId = insertEscrowItem(connection, session.tradeId(), ownerId, spec);
          bumpVersion(connection, session.tradeId());
          return loadEscrowItem(connection, escrowId);
        });
  }

  public TradeCurrency putCurrency(long ownerId, String tradeId, String asset, long amount)
      throws Exception {
    if (ownerId <= 0L || tradeId == null || tradeId.isBlank() || amount < 0L) {
      throw new IllegalArgumentException("Invalid trade currency request");
    }
    String normalized = asset == null ? "" : asset.trim().toUpperCase(java.util.Locale.ROOT);
    if (!"GOLD".equals(normalized) && !"DIA".equals(normalized)) {
      throw new IllegalArgumentException("Unsupported trade asset: " + asset);
    }
    return TradeModels.runImmediate(
        db,
        connection -> {
          ensureSchema(connection);
          requireOpenParticipant(connection, ownerId, tradeId);
          long previous = readEscrowCurrency(connection, tradeId, ownerId, normalized);
          long delta = Math.subtractExact(amount, previous);
          String col = "GOLD".equals(normalized) ? "gold" : "dia";
          TradeModels.adjustCharacterCurrency(connection, ownerId, col, -delta);
          EconomyTransaction.change(
              connection,
              "INSERT INTO trade_escrow_currency(trade_id,owner_id,asset,amount,state) "
                  + "VALUES(?,?,?,?,'HELD') ON CONFLICT(trade_id,owner_id,asset) "
                  + "DO UPDATE SET amount=excluded.amount,state='HELD'",
              tradeId, ownerId, normalized, amount);
          bumpVersion(connection, tradeId);
          return new TradeCurrency(tradeId, ownerId, normalized, amount, "HELD");
        });
  }

  public TradeSession firstConfirm(long actorId, String tradeId) throws Exception {
    if (actorId <= 0L || tradeId == null || tradeId.isBlank()) {
      throw new IllegalArgumentException("Invalid first confirmation");
    }
    return TradeModels.runImmediate(
        db,
        connection -> {
          ensureSchema(connection);
          TradeSession session = requireParticipant(connection, actorId, tradeId);
          if (!"OPEN".equals(session.status()) || session.partnerId() <= 0L) {
            throw new IllegalArgumentException("Trade is not open for confirmation");
          }
          long now = Instant.now().getEpochSecond();
          int updated =
              EconomyTransaction.change(
                  connection,
                  "UPDATE trade_sessions SET status='FIRST_CONFIRMED',first_confirmer_id=?,"
                      + "version=version+1,updated_at=? WHERE trade_id=? AND status='OPEN' AND partner_id>0",
                  actorId, now, tradeId);
          if (updated != 1) {
            throw new IllegalStateException("Trade confirmation raced concurrently");
          }
          return loadSession(connection, tradeId);
        });
  }

  public SettlementResult secondConfirmAndSettle(long actorId, String tradeId) throws Exception {
    if (actorId <= 0L || tradeId == null || tradeId.isBlank()) {
      throw new IllegalArgumentException("Invalid final confirmation");
    }
    return TradeModels.runImmediate(
        db,
        connection -> {
          ensureSchema(connection);
          TradeSession session = requireParticipant(connection, actorId, tradeId);
          if (!"FIRST_CONFIRMED".equals(session.status())
              || session.firstConfirmerId() == actorId
              || session.partnerId() <= 0L) {
            throw new IllegalArgumentException("Trade requires counterparty confirmation");
          }
          long now = Instant.now().getEpochSecond();
          int claimed =
              EconomyTransaction.change(
                  connection,
                  "UPDATE trade_sessions SET status='COMMITTED',version=version+1,updated_at=? "
                      + "WHERE trade_id=? AND status='FIRST_CONFIRMED' AND first_confirmer_id<>?",
                  now, tradeId, actorId);
          if (claimed != 1) {
            throw new IllegalStateException("Trade settlement already claimed");
          }
          return executeSettlement(connection, session);
        });
  }

  public TradeSession cancelTrade(long actorId, String tradeId) throws Exception {
    if (actorId <= 0L || tradeId == null || tradeId.isBlank()) {
      throw new IllegalArgumentException("Invalid trade cancellation");
    }
    return TradeModels.runImmediate(
        db,
        connection -> {
          ensureSchema(connection);
          TradeSession session = requireParticipant(connection, actorId, tradeId);
          if ("COMMITTED".equals(session.status()) || "ROLLED_BACK".equals(session.status())) {
            throw new IllegalArgumentException("Trade already finalized");
          }
          return rollbackSession(connection, session);
        });
  }

  public static RecoveryReport recoverPendingEscrows(Database db) throws Exception {
    return TradeModels.runImmediate(
        db,
        connection -> {
          ensureSchema(connection);
          List<TradeSession> pending = listPendingSessions(connection);
          int items = 0;
          long gold = 0L;
          long dia = 0L;
          for (TradeSession session : pending) {
            long[] totals = rollbackAndCount(connection, session);
            items += (int) totals[0];
            gold += totals[1];
            dia += totals[2];
          }
          return new RecoveryReport(pending.size(), items, gold, dia);
        });
  }

  public TradeSession getSession(String tradeId) throws Exception {
    try (Connection conn = db.open()) {
      ensureSchema(conn);
      return loadSession(conn, tradeId);
    }
  }

  public TradeSession getActiveTradeForCharacter(long characterId) throws Exception {
    try (Connection conn = db.open()) {
      ensureSchema(conn);
      String sql = "SELECT trade_id FROM trade_sessions WHERE (initiator_id=? OR partner_id=?) "
          + "AND status IN ('PENDING','OPEN','FIRST_CONFIRMED') LIMIT 1";
      try (PreparedStatement stmt = conn.prepareStatement(sql)) {
        stmt.setLong(1, characterId);
        stmt.setLong(2, characterId);
        try (ResultSet rows = stmt.executeQuery()) {
          return rows.next() ? loadSession(conn, rows.getString(1)) : null;
        }
      }
    }
  }

  public List<EscrowedItem> listEscrowedItems(String tradeId) throws Exception {
    try (Connection conn = db.open()) {
      ensureSchema(conn);
      return loadEscrowedItems(conn, tradeId, null);
    }
  }

  public List<TradeCurrency> listEscrowedCurrency(String tradeId) throws Exception {
    try (Connection conn = db.open()) {
      ensureSchema(conn);
      var out = new ArrayList<TradeCurrency>();
      String sql = "SELECT trade_id,owner_id,asset,amount,state FROM trade_escrow_currency WHERE trade_id=?";
      try (PreparedStatement stmt = conn.prepareStatement(sql)) {
        stmt.setString(1, tradeId);
        try (ResultSet rows = stmt.executeQuery()) {
          while (rows.next()) {
            out.add(new TradeCurrency(rows.getString(1), rows.getLong(2),
                rows.getString(3), rows.getLong(4), rows.getString(5)));
          }
        }
      }
      return List.copyOf(out);
    }
  }

  private static SettlementResult executeSettlement(Connection conn, TradeSession s) throws Exception {
    long a = s.initiatorId(), b = s.partnerId();
    List<EscrowedItem> held = loadEscrowedItems(conn, s.tradeId(), "HELD");
    Set<Long> beforeUids = verifyHeldUidsUnique(conn, held);
    if (held.isEmpty() && settleCurrenciesCheckEmpty(conn, s.tradeId(), a, b)) {
      throw new IllegalArgumentException("Cannot commit empty trade");
    }
    int toB = 0, toA = 0;
    for (EscrowedItem item : held) {
      long target = item.ownerId() == a ? b : a;
      TradeModels.insertRestoredItem(conn, target, toSpec(item));
      if (target == b) toB++; else toA++;
    }
    verifyMovedUids(conn, beforeUids, held);
    EconomyTransaction.change(conn,
        "UPDATE trade_escrow_items SET state='SETTLED' WHERE trade_id=? AND state='HELD'", s.tradeId());
    long[] w = settleCurrencies(conn, s.tradeId(), a, b);
    return new SettlementResult(s.tradeId(), "COMMITTED", w[0], w[1], w[2], w[3], w[4], toA, toB);
  }

  private static long[] settleCurrencies(Connection conn, String tradeId, long a, long b)
      throws SQLException {
    long goldA = readEscrowCurrency(conn, tradeId, a, "GOLD");
    long goldB = readEscrowCurrency(conn, tradeId, b, "GOLD");
    long diaA = readEscrowCurrency(conn, tradeId, a, "DIA");
    long diaB = readEscrowCurrency(conn, tradeId, b, "DIA");
    long feeA = calculateDiaFee(diaA), feeB = calculateDiaFee(diaB);
    long initG0 = TradeModels.readCharacterCurrency(conn, a, "gold");
    long partG0 = TradeModels.readCharacterCurrency(conn, b, "gold");
    long initD0 = TradeModels.readCharacterCurrency(conn, a, "dia");
    long partD0 = TradeModels.readCharacterCurrency(conn, b, "dia");
    long initG1 = TradeModels.adjustCharacterCurrency(conn, a, "gold", goldB);
    long partG1 = TradeModels.adjustCharacterCurrency(conn, b, "gold", goldA);
    long initD1 = TradeModels.adjustCharacterCurrency(conn, a, "dia", diaB - feeB);
    long partD1 = TradeModels.adjustCharacterCurrency(conn, b, "dia", diaA - feeA);
    if (initG0 + partG0 + goldA + goldB != initG1 + partG1
        || initD0 + partD0 + diaA + diaB != initD1 + partD1 + feeA + feeB) {
      throw new IllegalStateException("Currency conservation violation in trade " + tradeId);
    }
    EconomyTransaction.change(conn,
        "UPDATE trade_escrow_currency SET state='SETTLED' WHERE trade_id=? AND state='HELD'", tradeId);
    return new long[] {initG1, partG1, initD1, partD1, feeA + feeB};
  }

  private static TradeSession rollbackSession(Connection conn, TradeSession s) throws Exception {
    rollbackAndCount(conn, s);
    return loadSession(conn, s.tradeId());
  }

  private static long[] rollbackAndCount(Connection conn, TradeSession s) throws Exception {
    List<EscrowedItem> held = loadEscrowedItems(conn, s.tradeId(), "HELD");
    for (EscrowedItem item : held) TradeModels.insertRestoredItem(conn, item.ownerId(), toSpec(item));
    EconomyTransaction.change(conn,
        "UPDATE trade_escrow_items SET state='RETURNED' WHERE trade_id=? AND state='HELD'", s.tradeId());
    long[] cur = refundHeldCurrencies(conn, s.tradeId());
    EconomyTransaction.change(conn,
        "UPDATE trade_sessions SET status='ROLLED_BACK',version=version+1,updated_at=? WHERE trade_id=?",
        Instant.now().getEpochSecond(), s.tradeId());
    return new long[] {held.size(), cur[0], cur[1]};
  }

  private static long[] refundHeldCurrencies(Connection conn, String tradeId) throws SQLException {
    long gold = 0L, dia = 0L;
    var rowsList = new ArrayList<TradeCurrency>();
    try (PreparedStatement stmt = conn.prepareStatement(
        "SELECT trade_id,owner_id,asset,amount,state FROM trade_escrow_currency WHERE trade_id=? AND state='HELD'")) {
      stmt.setString(1, tradeId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) rowsList.add(new TradeCurrency(rows.getString(1), rows.getLong(2), rows.getString(3), rows.getLong(4), rows.getString(5)));
      }
    }
    for (TradeCurrency c : rowsList) {
      if (c.amount() > 0L) TradeModels.adjustCharacterCurrency(conn, c.ownerId(), "GOLD".equals(c.asset()) ? "gold" : "dia", c.amount());
      if ("GOLD".equals(c.asset())) gold += c.amount(); else dia += c.amount();
    }
    EconomyTransaction.change(conn,
        "UPDATE trade_escrow_currency SET state='RETURNED' WHERE trade_id=? AND state='HELD'", tradeId);
    return new long[] {gold, dia};
  }

  private static Set<Long> verifyHeldUidsUnique(Connection conn, List<EscrowedItem> held) throws SQLException {
    Set<Long> uids = new HashSet<>();
    for (EscrowedItem item : held) {
      if (!uids.add(item.itemUid()) || TradeModels.inventoryHasUid(conn, item.itemUid())) {
        throw new IllegalStateException("UID conservation failure: " + item.itemUid());
      }
    }
    return uids;
  }

  private static void verifyMovedUids(Connection conn, Set<Long> before, List<EscrowedItem> held) throws SQLException {
    Set<Long> after = new HashSet<>();
    for (EscrowedItem item : held) {
      if (TradeModels.inventoryHasUid(conn, item.itemUid())) after.add(item.itemUid());
    }
    if (!before.equals(after)) throw new IllegalStateException("UID conservation mismatch after swap");
  }
  private static EscrowedItemSpec toSpec(EscrowedItem i) {
    return new EscrowedItemSpec(i.itemUid(), i.originUid(), i.itemId(), i.itemRowId(), i.grade(),
        i.durability(), i.stackCount(), i.enhanceLevel(), i.optionChoice(), i.tab(), i.originSlot());
  }
  private static boolean settleCurrenciesCheckEmpty(Connection conn, String id, long a, long b) throws SQLException {
    return readEscrowCurrency(conn, id, a, "GOLD") == 0L && readEscrowCurrency(conn, id, b, "GOLD") == 0L
        && readEscrowCurrency(conn, id, a, "DIA") == 0L && readEscrowCurrency(conn, id, b, "DIA") == 0L;
  }
}
