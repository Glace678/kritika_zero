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
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class TradeTransactionService {
  private static final Logger log = LoggerFactory.getLogger(TradeTransactionService.class);
  public static final String CONFIRM_COOLDOWN_MS_PROP = "jfzr.trade.confirmCooldownMs";
  public static final String ALLOW_LEGACY_ZERO_BYTE_CONFIRM_PROP =
      "jfzr.trade.allowLegacyZeroByteConfirm";
  public static final long DEFAULT_CONFIRM_COOLDOWN_MS = 3000L;
  public static final long MIN_CONFIRM_COOLDOWN_MS = 1000L;
  private static final int DIA_FEE_DIVISOR = 20;
  public static final long DEFAULT_PENDING_TTL_SEC = 60L;
  public static final long DEFAULT_OPEN_TTL_SEC = 300L;
  @FunctionalInterface
  public interface TargetPresenceValidator {
    void validate(long initiatorId, long targetId);
  }

  private final Database db;
  private final Clock clock;
  private final Long configuredCooldownMs;
  private final TargetPresenceValidator targetPresenceValidator;

  public TradeTransactionService(Database db) {
    this(db, Clock.systemUTC(), null, null);
  }

  public TradeTransactionService(Database db, TargetPresenceValidator targetPresenceValidator) {
    this(db, Clock.systemUTC(), null, targetPresenceValidator);
  }

  public TradeTransactionService(Database db, Clock clock, long confirmCooldownMs) {
    this(db, clock, Long.valueOf(Math.max(0L, confirmCooldownMs)), null);
  }

  private TradeTransactionService(
      Database db,
      Clock clock,
      Long configuredCooldownMs,
      TargetPresenceValidator targetPresenceValidator) {
    this.db = db;
    this.clock = clock == null ? Clock.systemUTC() : clock;
    this.configuredCooldownMs = configuredCooldownMs;
    this.targetPresenceValidator = targetPresenceValidator;
  }

  public long confirmCooldownMs() {
    if (configuredCooldownMs != null) {
      return configuredCooldownMs;
    }
    return resolveConfirmCooldownMs();
  }

  private long nowMillis() {
    return clock.millis();
  }

  public static boolean allowLegacyZeroByteConfirm() {
    return "true".equals(System.getProperty(ALLOW_LEGACY_ZERO_BYTE_CONFIRM_PROP));
  }

  private static long resolveConfirmCooldownMs() {
    String raw = System.getProperty(CONFIRM_COOLDOWN_MS_PROP);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_CONFIRM_COOLDOWN_MS;
    }
    try {
      return Math.max(MIN_CONFIRM_COOLDOWN_MS, Long.parseLong(raw.trim()));
    } catch (NumberFormatException ignored) {
      return DEFAULT_CONFIRM_COOLDOWN_MS;
    }
  }

  public static long pendingTtlSec() {
    return readPositiveLong("jfzr.trade.pendingTtlSec", DEFAULT_PENDING_TTL_SEC);
  }

  public static long openTtlSec() {
    return readPositiveLong("jfzr.trade.openTtlSec", DEFAULT_OPEN_TTL_SEC);
  }

  private static long readPositiveLong(String key, long fallback) {
    long configured = Long.getLong(key, fallback);
    return configured > 0L ? configured : fallback;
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
              + "status TEXT NOT NULL CHECK(status IN "
              + "('PENDING','OPEN','FIRST_CONFIRMED','COMMITTED','ROLLED_BACK')),"
              + "first_confirmer_id INTEGER NOT NULL DEFAULT 0, version INTEGER NOT NULL DEFAULT 0,"
              + "created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,"
              + "offer_updated_ms INTEGER NOT NULL DEFAULT 0)");
      if (!TradeModels.columnExists(connection, "trade_sessions", "offer_updated_ms")) {
        stmt.execute("ALTER TABLE trade_sessions ADD COLUMN offer_updated_ms INTEGER NOT NULL DEFAULT 0");
      }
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
          long now = nowMillis() / 1000L;
          expireStalePendingInTx(connection, now - pendingTtlSec());
          requireNoActiveTrade(connection, initiatorId);
          requireTargetAvailable(connection, initiatorId, safeTarget);
          String tradeId = "tr-" + initiatorId + "-" + UUID.randomUUID();
          EconomyTransaction.change(
              connection,
              "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,"
                  + "first_confirmer_id,version,created_at,updated_at) VALUES(?,?,0,?,'PENDING',0,0,?,?)",
              tradeId, initiatorId, safeTarget, now, now);
          return loadSession(connection, tradeId);
        });
  }

  private static void expireStalePendingInTx(Connection conn, long pendingCutoff) throws Exception {
    String sql = "SELECT trade_id FROM trade_sessions WHERE status='PENDING' AND updated_at<=?";
    for (String staleId : queryStringColumn(conn, sql, pendingCutoff)) {
      TradeSettlement.refund(conn, loadSession(conn, staleId));
    }
  }

  private void requireTargetAvailable(Connection conn, long initiatorId, String safeTarget)
      throws SQLException {
    long targetId = resolveActiveTargetId(conn, safeTarget);
    if (targetId == initiatorId) {
      throw new IllegalArgumentException("Cannot initiate trade with self");
    }
    if (targetPresenceValidator != null) {
      targetPresenceValidator.validate(initiatorId, targetId);
    }
    String pendingSql =
        "SELECT trade_id FROM trade_sessions WHERE target_name=? AND status='PENDING' LIMIT 1";
    if (!queryStringColumn(conn, pendingSql, safeTarget).isEmpty()) {
      throw new IllegalArgumentException("Target already has pending trade invite: " + safeTarget);
    }
    requireNoActiveTrade(conn, targetId);
  }

  private static long resolveActiveTargetId(Connection conn, String safeTarget)
      throws SQLException {
    String targetSql = "SELECT id FROM game_character WHERE name=? AND delete_at IS NULL LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(targetSql)) {
      stmt.setString(1, safeTarget);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Inactive or unknown target character: " + safeTarget);
        }
        return rows.getLong(1);
      }
    }
  }

  private static List<String> queryStringColumn(Connection conn, String sql, Object... params)
      throws SQLException {
    var out = new ArrayList<String>();
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        stmt.setObject(i + 1, params[i]);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          out.add(rows.getString(1));
        }
      }
    }
    return out;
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
          long now = nowMillis() / 1000L;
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
          String partnerName = requireActiveCharacterName(connection, partnerId);
          TradeSession session = loadSession(connection, tradeId);
          if (!"PENDING".equals(session.status()) || session.initiatorId() == partnerId) {
            throw new IllegalArgumentException("Trade is not awaiting partner answer");
          }
          String expectedTarget = session.targetName() == null ? "" : session.targetName().trim();
          if (expectedTarget.isEmpty() || !expectedTarget.equals(partnerName)) {
            throw new IllegalArgumentException("Trade target mismatch");
          }
          if (!accept) {
            return TradeSettlement.returnSession(connection, session);
          }
          requireNoActiveTrade(connection, partnerId);
          long now = nowMillis() / 1000L;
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

  private static String requireActiveCharacterName(Connection connection, long characterId)
      throws SQLException {
    String sql = "SELECT name FROM game_character WHERE id=? AND delete_at IS NULL";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Inactive or unknown character: " + characterId);
        }
        String name = rows.getString(1);
        return name == null ? "" : name.trim();
      }
    }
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
          bumpOfferVersion(connection, session.tradeId(), nowMillis());
          return loadEscrowItem(connection, escrowId);
        });
  }

  public TradeCurrency putCurrency(long ownerId, String tradeId, String asset, long amount)
      throws Exception {
    if (ownerId <= 0L || tradeId == null || tradeId.isBlank()
        || amount < 0L || amount > Integer.MAX_VALUE) {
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
          var held = holdCurrency(connection, ownerId, tradeId, normalized, amount);
          bumpOfferVersion(connection, tradeId, nowMillis());
          return held;
        });
  }

  /** One player offer edits both boxes. Neither wallet nor escrow may publish half of it. */
  public void putCurrencyOffer(long ownerId, String tradeId, long gold, long dia) throws Exception {
    if (ownerId <= 0L || tradeId == null || tradeId.isBlank()
        || gold < 0L || dia < 0L || gold > Integer.MAX_VALUE || dia > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Invalid trade offer");
    }
    TradeModels.runImmediate(db, connection -> {
      ensureSchema(connection);
      requireOpenParticipant(connection, ownerId, tradeId);
      holdCurrency(connection, ownerId, tradeId, "GOLD", gold);
      holdCurrency(connection, ownerId, tradeId, "DIA", dia);
      bumpOfferVersion(connection, tradeId, nowMillis());
      return null;
    });
  }

  private static TradeCurrency holdCurrency(
      Connection connection, long owner, String tradeId, String asset, long amount) throws SQLException {
    long previous = readEscrowCurrency(connection, tradeId, owner, asset);
    String column = "GOLD".equals(asset) ? "gold" : "dia";
    TradeModels.adjustCharacterCurrency(connection, owner, column, previous - amount);
    EconomyTransaction.change(connection,
        "INSERT INTO trade_escrow_currency(trade_id,owner_id,asset,amount,state) "
            + "VALUES(?,?,?,?,'HELD') ON CONFLICT(trade_id,owner_id,asset) "
            + "DO UPDATE SET amount=excluded.amount,state='HELD'",
        tradeId, owner, asset, amount);
    return new TradeCurrency(tradeId, owner, asset, amount, "HELD");
  }

  public TradeSession firstConfirm(long actorId, String tradeId) throws Exception {
    if (!allowLegacyZeroByteConfirm()) {
      throw new IllegalArgumentException("Expected trade version is required");
    }
    return firstConfirmInternal(actorId, tradeId, null);
  }

  public TradeSession firstConfirm(long actorId, String tradeId, int expectedVersion)
      throws Exception {
    if (expectedVersion < 0) {
      throw new IllegalArgumentException("Invalid expected trade version");
    }
    return firstConfirmInternal(actorId, tradeId, expectedVersion);
  }

  private TradeSession firstConfirmInternal(
      long actorId, String tradeId, Integer expectedVersion) throws Exception {
    if (actorId <= 0L || tradeId == null || tradeId.isBlank()) {
      throw new IllegalArgumentException("Invalid first confirmation");
    }
    boolean legacyUnversioned = expectedVersion == null;
    return TradeModels.runImmediate(
        db,
        connection -> {
          ensureSchema(connection);
          TradeSession session = requireParticipant(connection, actorId, tradeId);
          if (!"OPEN".equals(session.status()) || session.partnerId() <= 0L) {
            throw new IllegalArgumentException("Trade is not open for confirmation");
          }
          long nowMs = nowMillis();
          requireCooldownElapsed(session, nowMs, legacyUnversioned);
          int updated = legacyUnversioned
              ? updateFirstConfirmLegacyUnversioned(connection, actorId, tradeId, nowMs / 1000L)
              : updateFirstConfirm(connection, actorId, tradeId, nowMs / 1000L, expectedVersion);
          if (updated != 1) {
            throw new IllegalStateException(
                legacyUnversioned
                    ? "Trade confirmation raced concurrently"
                    : "Trade version mismatch");
          }
          if (legacyUnversioned) {
            log.warn("[trade] legacy unversioned confirm used: tradeId={} actorId={}",
                tradeId, actorId);
          }
          return loadSession(connection, tradeId);
        });
  }

  public SettlementResult secondConfirmAndSettle(long actorId, String tradeId) throws Exception {
    if (!allowLegacyZeroByteConfirm()) {
      throw new IllegalArgumentException("Expected trade version is required");
    }
    return secondConfirmInternal(actorId, tradeId, null);
  }

  public SettlementResult secondConfirmAndSettle(
      long actorId, String tradeId, int expectedVersion) throws Exception {
    if (expectedVersion < 0) {
      throw new IllegalArgumentException("Invalid expected trade version");
    }
    return secondConfirmInternal(actorId, tradeId, expectedVersion);
  }

  private SettlementResult secondConfirmInternal(
      long actorId, String tradeId, Integer expectedVersion) throws Exception {
    if (actorId <= 0L || tradeId == null || tradeId.isBlank()) {
      throw new IllegalArgumentException("Invalid final confirmation");
    }
    boolean legacyUnversioned = expectedVersion == null;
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
          long nowMs = nowMillis();
          requireCooldownElapsed(session, nowMs, legacyUnversioned);
          int claimed = legacyUnversioned
              ? updateSecondConfirmLegacyUnversioned(connection, actorId, tradeId, nowMs / 1000L)
              : updateSecondConfirm(connection, actorId, tradeId, nowMs / 1000L, expectedVersion);
          if (claimed != 1) {
            throw new IllegalStateException(
                legacyUnversioned
                    ? "Trade settlement already claimed"
                    : "Trade version mismatch");
          }
          if (legacyUnversioned) {
            log.warn("[trade] legacy unversioned confirm used: tradeId={} actorId={}",
                tradeId, actorId);
          }
          return TradeSettlement.commit(connection, session);
        });
  }

  private void requireCooldownElapsed(
      TradeSession session, long nowMs, boolean legacyUnversioned) {
    long cooldownMs = legacyUnversioned
        ? Math.max(confirmCooldownMs(), DEFAULT_CONFIRM_COOLDOWN_MS)
        : confirmCooldownMs();
    if (cooldownMs <= 0L || session.offerUpdatedMs() <= 0L) {
      return;
    }
    if (nowMs - session.offerUpdatedMs() < cooldownMs) {
      throw new IllegalStateException("Trade offer recently modified; wait before confirming");
    }
  }

  public TradeSession cancelTrade(long actorId, String tradeId) throws Exception {
    if (actorId <= 0L || tradeId == null || tradeId.isBlank()) {
      throw new IllegalArgumentException("Invalid trade cancellation");
    }
    return TradeModels.runImmediate(
        db,
        connection -> {
          ensureSchema(connection);
          TradeSession session = requireCancelParticipant(connection, actorId, tradeId);
          if ("COMMITTED".equals(session.status()) || "ROLLED_BACK".equals(session.status())) {
            throw new IllegalArgumentException("Trade already finalized");
          }
          return TradeSettlement.returnSession(connection, session);
        });
  }

  public TradeSession cancelActiveTradeForCharacter(long characterId) throws Exception {
    if (characterId <= 0L) {
      return null;
    }
    return TradeModels.runImmediate(db, connection -> {
      ensureSchema(connection);
      String tradeId = findActiveTradeId(connection, characterId);
      if (tradeId == null) {
        return null;
      }
      return TradeSettlement.returnSession(connection, loadSession(connection, tradeId));
    });
  }

  public TradeSession findPendingInviteForTarget(String targetName) throws Exception {
    if (targetName == null || targetName.isBlank()) {
      return null;
    }
    try (Connection conn = db.open()) {
      ensureSchema(conn);
      String sql = "SELECT trade_id FROM trade_sessions WHERE target_name=? AND status='PENDING' "
          + "ORDER BY created_at DESC LIMIT 1";
      List<String> ids = queryStringColumn(conn, sql, targetName.trim());
      return ids.isEmpty() ? null : loadSession(conn, ids.getFirst());
    }
  }

  public static RecoveryReport expireStaleSessions(
      Database db, long nowSec, long pendingTtlSec, long openTtlSec) throws Exception {
    if (db == null) {
      return new RecoveryReport(0, 0, 0L, 0L);
    }
    long pendingCutoff = nowSec - Math.max(0L, pendingTtlSec);
    long openCutoff = nowSec - Math.max(0L, openTtlSec);
    int sessions = 0;
    int items = 0;
    long gold = 0L;
    long dia = 0L;
    for (String tradeId : listStaleTradeIds(db, pendingCutoff, openCutoff)) {
      try {
        var refund = expireSingleSession(db, tradeId, pendingCutoff, openCutoff);
        if (refund != null) {
          sessions++;
          items += refund.items();
          gold += refund.gold();
          dia += refund.diamonds();
        }
      } catch (Exception failure) {
        log.warn("[trade] expire stale trade={} failed: {}", tradeId, failure.getMessage());
      }
    }
    return new RecoveryReport(sessions, items, gold, dia);
  }

  private static List<String> listStaleTradeIds(
      Database db, long pendingCutoff, long openCutoff) throws SQLException {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "trade_sessions")) {
        return List.of();
      }
      String sql = "SELECT trade_id FROM trade_sessions "
          + "WHERE (status='PENDING' AND updated_at<=?) "
          + "OR (status IN ('OPEN','FIRST_CONFIRMED') AND updated_at<=?) ORDER BY updated_at ASC";
      return queryStringColumn(conn, sql, pendingCutoff, openCutoff);
    }
  }

  private static TradeSettlement.Refund expireSingleSession(
      Database db, String tradeId, long pendingCutoff, long openCutoff) throws Exception {
    return TradeModels.runImmediate(db, connection -> {
      ensureSchema(connection);
      TradeSession session = loadSession(connection, tradeId);
      boolean pendingExpired =
          "PENDING".equals(session.status()) && session.updatedAt() <= pendingCutoff;
      boolean openExpired = ("OPEN".equals(session.status())
          || "FIRST_CONFIRMED".equals(session.status())) && session.updatedAt() <= openCutoff;
      return pendingExpired || openExpired ? TradeSettlement.refund(connection, session) : null;
    });
  }

  public static RecoveryReport recoverPendingEscrows(Database db) throws Exception {
    List<String> pendingIds =
        TradeModels.runImmediate(
            db,
            connection -> {
              ensureSchema(connection);
              return listPendingSessions(connection).stream()
                  .map(TradeSession::tradeId)
                  .toList();
            });
    int sessions = 0;
    int items = 0;
    long gold = 0L;
    long dia = 0L;
    for (String tradeId : pendingIds) {
      try {
        var refund = recoverSingleSession(db, tradeId);
        if (refund == null) {
          continue;
        }
        sessions++;
        items += refund.items();
        gold += refund.gold();
        dia += refund.diamonds();
      } catch (Exception ex) {
        log.warn("Failed to recover pending trade session {}: {}", tradeId, ex.getMessage(), ex);
      }
    }
    return new RecoveryReport(sessions, items, gold, dia);
  }

  private static TradeSettlement.Refund recoverSingleSession(Database db, String tradeId)
      throws Exception {
    return TradeModels.runImmediate(
        db,
        connection -> {
          TradeSession session = loadSession(connection, tradeId);
          if ("COMMITTED".equals(session.status()) || "ROLLED_BACK".equals(session.status())) {
            return null;
          }
          return TradeSettlement.refund(connection, session);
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
      String tradeId = findActiveTradeId(conn, characterId);
      return tradeId == null ? null : loadSession(conn, tradeId);
    }
  }

  private static String findActiveTradeId(Connection conn, long characterId) throws SQLException {
    String sql = "SELECT trade_id FROM trade_sessions WHERE (initiator_id=? OR partner_id=?) "
        + "AND status IN ('PENDING','OPEN','FIRST_CONFIRMED') LIMIT 1";
    List<String> ids = queryStringColumn(conn, sql, characterId, characterId);
    if (!ids.isEmpty()) {
      return ids.getFirst();
    }
    return findPendingInviteIdForCharacter(conn, characterId);
  }

  private static String findPendingInviteIdForCharacter(Connection conn, long characterId)
      throws SQLException {
    String nameSql = "SELECT name FROM game_character WHERE id=? AND delete_at IS NULL LIMIT 1";
    List<String> names = queryStringColumn(conn, nameSql, characterId);
    if (names.isEmpty() || names.getFirst() == null || names.getFirst().isBlank()) {
      return null;
    }
    String pendingSql = "SELECT trade_id FROM trade_sessions WHERE target_name=? "
        + "AND status='PENDING' ORDER BY created_at DESC LIMIT 1";
    List<String> pending = queryStringColumn(conn, pendingSql, names.getFirst().trim());
    return pending.isEmpty() ? null : pending.getFirst();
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
      return loadCurrencies(conn, tradeId, false);
    }
  }
}
