// 【模块职责】封装跨托管容器 OID 分身审计、交易协议频控场景守卫与交易货币守恒校验。
// 【上游入口与下游输出】供登录审计、GM 巡检与交易入口调用；输出不可变阻断决策 Decision 与 Collision 列表。
// 【线程模型与不变量】无全局共享可变状态；按角色分段加锁维护协议与货币令牌桶，绝不修改业务表或库存快照。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅做只读审计与阻断决策；验证运行 TradeEscrowTamperFuzzTest 与 server-source/build.py。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Collision;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Container;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Entry;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Position;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Scene;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Source;
import org.jfzr.fairplay.Signal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * L067 交易反作弊与跨托管容器 OID 分身审计胶囊。
 */
public final class L067_TradeFairPlayAuditGuard {
  private static final Logger log = LoggerFactory.getLogger(L067_TradeFairPlayAuditGuard.class);
  public static final long DEFAULT_MAX_TRADE_PAYLOAD_BYTES = 1024L;
  private static final int CURRENCY_WEIGHT = 85;
  private static final int PHASE_WEIGHT = 60;

  private static final ConcurrentHashMap<Long, ActorGuardState> ACTOR_STATES =
      new ConcurrentHashMap<>();

  private static final class ActorGuardState {
    final EconomyAndProtocolValidator validator = new EconomyAndProtocolValidator();
    long lastServerMs = -1L;
    long sequence = 0L;
  }

  public record Decision(
      boolean blocked, Signal signal, String reason, List<Collision> collisions) {
    public Decision {
      signal = signal == null ? Signal.OK : signal;
      reason = reason == null ? "" : reason;
      collisions = collisions == null ? List.of() : List.copyOf(collisions);
    }

    public static Decision allow() {
      return new Decision(false, Signal.OK, "OK", List.of());
    }

    public static Decision block(Signal signal, String reason, List<Collision> collisions) {
      return new Decision(true, signal, reason, collisions);
    }
  }

  private L067_TradeFairPlayAuditGuard() {}

  /**
   * 便捷重载：从 {@link Database} 打开连接并加载跨容器托管快照与 {@code oid == 0} 回退项。
   */
  public static List<Entry> loadExternalEscrowEntries(Database db) {
    if (db == null) {
      return List.of();
    }
    try (Connection conn = db.open()) {
      return loadExternalEscrowEntries(conn);
    } catch (SQLException ex) {
      log.warn("[L067] failed to load external escrow entries: {}", ex.getMessage());
      return List.of();
    }
  }

  /**
   * 读取 {@code trade_escrow_items(state='HELD')}、{@code economy_auction_escrow}、
   * {@code mail_attachments(state='HELD')}，并补齐 {@code character_inventory} 中
   * {@code oid == 0} 时的 {@code id} 回退口径。缺表场景安全降级跳过，不抛异常。
   */
  public static List<Entry> loadExternalEscrowEntries(Connection connection) throws SQLException {
    if (connection == null) {
      return List.of();
    }
    List<Entry> entries = new ArrayList<>();
    appendTradeEscrowEntries(connection, entries);
    appendAuctionEscrowEntries(connection, entries);
    appendMailAttachmentEntries(connection, entries);
    appendZeroOidBagFallbackEntries(connection, entries);
    return List.copyOf(entries);
  }

  /**
   * 执行全量跨容器 OID 分身审计：合并背包（含 {@code oid == 0} 回退）、交易托管、拍卖托管与邮件附件，
   * 检出任何 {@code DUPLICATE_OID} 即返回阻断决策。
   */
  public static Decision auditCrossContainerDuplicates(Connection connection) throws SQLException {
    if (connection == null) {
      return Decision.allow();
    }
    List<Entry> external = loadExternalEscrowEntries(connection);
    List<Collision> collisions =
        tableExists(connection, "character_inventory")
            ? EconomyAndProtocolValidator.inventory(connection, external)
            : EconomyAndProtocolValidator.consistency(external);
    if (collisions.isEmpty()) {
      return Decision.allow();
    }
    return Decision.block(collisions.get(0).signal(), "DUPLICATE_OID_CROSS_CONTAINER", collisions);
  }

  public static Decision auditCrossContainerDuplicates(Database db) {
    if (db == null) {
      return Decision.allow();
    }
    try (Connection conn = db.open()) {
      return auditCrossContainerDuplicates(conn);
    } catch (SQLException ex) {
      log.warn("[L067] cross-container audit skipped due to SQL error: {}", ex.getMessage());
      return Decision.allow();
    }
  }

  /**
   * 交易协议场景、时间戳单调、序号单调、负载边界与令牌桶频控守卫（显式时基与序号）。
   */
  public static Decision checkTradeProtocolRateAndScene(
      long characterId,
      long atMs,
      long serial,
      Scene actualScene,
      long payloadBytes,
      long maxPayloadBytes) {
    if (characterId <= 0L) {
      Signal invalid = new Signal(Signal.Kind.PHASE, PHASE_WEIGHT, characterId, 1, true);
      return Decision.block(invalid, "TRADE_PROTOCOL_INVALID_ACTOR", List.of());
    }
    ActorGuardState state = stateOf(characterId);
    Signal signal;
    synchronized (state) {
      signal =
          state.validator.message(
              atMs, serial, actualScene, Scene.TOWN, payloadBytes, maxPayloadBytes);
    }
    if (signal.allowedEvent()) {
      return Decision.allow();
    }
    return Decision.block(signal, "TRADE_PROTOCOL_" + signal.kind().name(), List.of());
  }

  /**
   * 交易协议守卫便捷重载：自动生成单调服务端时间戳与自增序号，便于 1 行挂载到交易分发入口。
   */
  public static Decision checkTradeProtocolRateAndScene(
      long characterId, Scene actualScene, long payloadBytes) {
    if (characterId <= 0L) {
      Signal invalid = new Signal(Signal.Kind.PHASE, PHASE_WEIGHT, characterId, 1, true);
      return Decision.block(invalid, "TRADE_PROTOCOL_INVALID_ACTOR", List.of());
    }
    ActorGuardState state = stateOf(characterId);
    Signal signal;
    synchronized (state) {
      long nowMs = nextMonotonicMs(state);
      long serial = ++state.sequence;
      signal =
          state.validator.message(
              nowMs, serial, actualScene, Scene.TOWN, payloadBytes, DEFAULT_MAX_TRADE_PAYLOAD_BYTES);
    }
    if (signal.allowedEvent()) {
      return Decision.allow();
    }
    return Decision.block(signal, "TRADE_PROTOCOL_" + signal.kind().name(), List.of());
  }

  /**
   * 单边交易货币守恒与频控审计：映射为 {@link Source#MARKET} 以启用守恒、防溢出、非负与业务频控校验。
   */
  public static Decision auditTradeCurrencyDelta(
      long characterId, long atMs, long before, long delta, long after) {
    if (characterId <= 0L) {
      Signal invalid = new Signal(Signal.Kind.CURRENCY, CURRENCY_WEIGHT, characterId, 1, true);
      return Decision.block(invalid, "TRADE_CURRENCY_INVALID_ACTOR", List.of());
    }
    ActorGuardState state = stateOf(characterId);
    Signal signal;
    synchronized (state) {
      signal = state.validator.currency(atMs, Source.MARKET, before, delta, after);
    }
    if (signal.allowedEvent()) {
      return Decision.allow();
    }
    return Decision.block(signal, "TRADE_CURRENCY_" + signal.kind().name(), List.of());
  }

  /**
   * 双边交易货币零和守恒审计：分别校验双方账目与频控，并强制 {@code deltaA + deltaB == 0}。
   */
  public static Decision auditTradeCurrencyConservation(
      long actorA,
      long actorB,
      long atMs,
      long beforeA,
      long deltaA,
      long afterA,
      long beforeB,
      long deltaB,
      long afterB) {
    Decision left = auditTradeCurrencyDelta(actorA, atMs, beforeA, deltaA, afterA);
    if (left.blocked()) {
      return left;
    }
    Decision right = auditTradeCurrencyDelta(actorB, atMs, beforeB, deltaB, afterB);
    if (right.blocked()) {
      return right;
    }
    try {
      long netDelta = Math.addExact(deltaA, deltaB);
      if (netDelta != 0L) {
        Signal mismatch = new Signal(Signal.Kind.CURRENCY, CURRENCY_WEIGHT, netDelta, 0, true);
        return Decision.block(mismatch, "TRADE_CURRENCY_CONSERVATION_MISMATCH", List.of());
      }
    } catch (ArithmeticException ex) {
      Signal overflow = new Signal(Signal.Kind.CURRENCY, CURRENCY_WEIGHT, deltaA, 0, true);
      return Decision.block(overflow, "TRADE_CURRENCY_OVERFLOW", List.of());
    }
    return Decision.allow();
  }

  public static void clearSessionState(long characterId) {
    ACTOR_STATES.remove(characterId);
  }

  public static void resetAllStates() {
    ACTOR_STATES.clear();
  }

  private static ActorGuardState stateOf(long characterId) {
    return ACTOR_STATES.computeIfAbsent(characterId, ignored -> new ActorGuardState());
  }

  private static long nextMonotonicMs(ActorGuardState state) {
    long now = System.currentTimeMillis();
    if (now < state.lastServerMs) {
      now = state.lastServerMs;
    }
    state.lastServerMs = now;
    return now;
  }

  private static void appendTradeEscrowEntries(Connection conn, List<Entry> out)
      throws SQLException {
    if (!tableExists(conn, "trade_escrow_items")) {
      return;
    }
    String sql =
        "SELECT escrow_id, owner_id, item_uid FROM trade_escrow_items WHERE state = 'HELD'";
    queryAndAppend(conn, sql, Container.ESCROW, out);
  }

  private static void appendAuctionEscrowEntries(Connection conn, List<Entry> out)
      throws SQLException {
    if (!tableExists(conn, "economy_auction_escrow")) {
      return;
    }
    String sql = "SELECT oid, seller, item_uid FROM economy_auction_escrow";
    queryAndAppend(conn, sql, Container.ESCROW, out);
  }

  private static void appendMailAttachmentEntries(Connection conn, List<Entry> out)
      throws SQLException {
    if (!tableExists(conn, "mail_attachments") || !tableExists(conn, "track2_mail")) {
      return;
    }
    String sql =
        "SELECT a.attach_id, m.owner, a.item_uid "
            + "FROM mail_attachments a "
            + "JOIN track2_mail m ON m.id = a.mail_id "
            + "WHERE a.state = 'HELD'";
    queryAndAppend(conn, sql, Container.MAIL, out);
  }

  private static void appendZeroOidBagFallbackEntries(Connection conn, List<Entry> out)
      throws SQLException {
    if (!tableExists(conn, "character_inventory")) {
      return;
    }
    boolean hasSerialHi = columnExists(conn, "character_inventory", "item_serial_hi");
    String sql =
        hasSerialHi
            ? "SELECT id, character_id, id FROM character_inventory "
                + "WHERE ((COALESCE(item_serial_hi, 0) << 32) | (item_serial & 4294967295)) = 0"
            : "SELECT id, character_id, id FROM character_inventory "
                + "WHERE (item_serial & 4294967295) = 0";
    queryAndAppend(conn, sql, Container.BAG, out);
  }

  private static void queryAndAppend(
      Connection conn, String sql, Container container, List<Entry> out) throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rows = stmt.executeQuery(sql)) {
      while (rows.next()) {
        long rowId = rows.getLong(1);
        long owner = rows.getLong(2);
        long uid = rows.getLong(3);
        if (uid != 0L && owner > 0L) {
          out.add(new Entry(uid, new Position(owner, container, rowId)));
        }
      }
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tableName);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean columnExists(Connection conn, String tableName, String columnName)
      throws SQLException {
    String sql = "PRAGMA table_info(" + tableName + ")";
    try (Statement stmt = conn.createStatement();
        ResultSet rows = stmt.executeQuery(sql)) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }
}
