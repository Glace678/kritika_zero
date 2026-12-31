/* 【模块职责】提供切职/换职前的全状态安全区互斥门禁，覆盖会话态、内存交易托管与 12 张跨系统持久表。
 * 【上游入口与下游输出】由切职事务入口在写事务前与 BEGIN IMMEDIATE 内双检调用，输出非零错误码拒绝结果或放行。
 * 【线程模型与不变量】全程只读零写且不触发 DDL 建表；内存交易探针默认以只读方式检测，支持上层回调注入。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更拦截项后运行 L003SafeZoneAndAoiTest，核对 10+ 非安全态零脏写。
 */

package org.jfzr.expansion.l003;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiPredicate;
import org.jfzr.data.Database;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L003SafeZoneGate {

  public enum RejectReason {
    NONE(0, "OK", "安全区校验通过"),
    INVALID_SESSION(3001, "INVALID_SESSION", "会话为空或角色未绑定"),
    NOT_GAME_STAGE(3002, "NOT_GAME_STAGE", "会话未处于 GAME 阶段"),
    CHANNEL_INACTIVE(3003, "CHANNEL_INACTIVE", "网络通道未激活"),
    NOT_IN_VILLAGE(3004, "NOT_IN_VILLAGE", "角色当前不在主城安全区"),
    IN_DUNGEON_RUN(3005, "IN_DUNGEON_RUN", "角色正处于副本场次中"),
    LOADING_GATE_OPEN(3006, "LOADING_GATE_OPEN", "场景加载门禁处于开启状态"),
    PLAYER_DEAD(3007, "PLAYER_DEAD", "角色处于死亡或异常生命状态"),
    TRADE_ACTIVE_OR_PENDING(3008, "TRADE_ACTIVE_OR_PENDING", "角色存在活跃交易托管或待确认交易邀请"),
    PVP_MATCH_QUEUE(3009, "PVP_MATCH_QUEUE", "角色正在 PVP 匹配队列中"),
    PVP_ROOM_MEMBER(3010, "PVP_ROOM_MEMBER", "角色正在 PVP 房间成员列表中"),
    PVP_ROOM_WATCHER(3011, "PVP_ROOM_WATCHER", "角色正在 PVP 房间观战席中"),
    PVP_TOURNAMENT_ENTRY(3012, "PVP_TOURNAMENT_ENTRY", "角色正在 PVP 锦标赛报名/参赛状态"),
    PVP_GUILD_SIEGE_ENTRY(3013, "PVP_GUILD_SIEGE_ENTRY", "角色正在公会攻城战状态"),
    AUTO_BATTLE_SEAT(3014, "AUTO_BATTLE_SEAT", "角色正在自动战斗房间席位中"),
    RAID_MEMBER(3015, "RAID_MEMBER", "角色正在 Raid 团队成员列表中"),
    RAID_JOIN_REQUESTER(3016, "RAID_JOIN_REQUESTER", "角色存在待处理 Raid 入团申请"),
    MINIGAME_PLAYER(3017, "MINIGAME_PLAYER", "角色正在组队小游戏对局中"),
    AUCTION_LISTING_ACTIVE(3018, "AUCTION_LISTING_ACTIVE", "角色存在进行中的拍卖上架记录"),
    AUCTION_BID_ACTIVE(3019, "AUCTION_BID_ACTIVE", "角色存在进行中的拍卖竞价记录"),
    SPECIAL_ATTACK_ACTIVE(3020, "SPECIAL_ATTACK_ACTIVE", "角色处于觉醒/特殊攻击激活态");

    private final int errorCode;
    private final String code;
    private final String message;

    RejectReason(int errorCode, String code, String message) {
      this.errorCode = errorCode;
      this.code = code;
      this.message = message;
    }

    public int errorCode() {
      return errorCode;
    }

    public String code() {
      return code;
    }

    public String message() {
      return message;
    }
  }

  public record GateDecision(
      boolean allowed, int errorCode, RejectReason reason, String detail) {
    public static GateDecision allow() {
      return new GateDecision(true, 0, RejectReason.NONE, RejectReason.NONE.message());
    }

    public static GateDecision reject(RejectReason reason) {
      Objects.requireNonNull(reason, "reason");
      return new GateDecision(false, reason.errorCode(), reason, reason.message());
    }

    public static GateDecision reject(RejectReason reason, String detail) {
      Objects.requireNonNull(reason, "reason");
      String text = (detail == null || detail.isBlank()) ? reason.message() : detail;
      return new GateDecision(false, reason.errorCode(), reason, text);
    }
  }

  public record GuardedOutcome<T>(GateDecision decision, T value) {
    public boolean committed() {
      return decision.allowed();
    }
  }

  @FunctionalInterface
  public interface SqlWork<T> {
    T apply(Connection connection) throws SQLException;
  }

  private record TableRule(String tableName, String sql, RejectReason reason) {}

  private static final List<TableRule> TABLE_RULES =
      List.of(
          new TableRule(
              "pvp_match_queue",
              "SELECT 1 FROM pvp_match_queue WHERE character_id = ? LIMIT 1",
              RejectReason.PVP_MATCH_QUEUE),
          new TableRule(
              "pvp_room_member",
              "SELECT 1 FROM pvp_room_member WHERE character_id = ? LIMIT 1",
              RejectReason.PVP_ROOM_MEMBER),
          new TableRule(
              "pvp_room_watcher",
              "SELECT 1 FROM pvp_room_watcher WHERE character_id = ? LIMIT 1",
              RejectReason.PVP_ROOM_WATCHER),
          new TableRule(
              "pvp_tournament_entry",
              "SELECT 1 FROM pvp_tournament_entry WHERE character_id = ? LIMIT 1",
              RejectReason.PVP_TOURNAMENT_ENTRY),
          new TableRule(
              "pvp_guild_siege_entry",
              "SELECT 1 FROM pvp_guild_siege_entry WHERE character_id = ? LIMIT 1",
              RejectReason.PVP_GUILD_SIEGE_ENTRY),
          new TableRule(
              "p14_auto_seat",
              "SELECT 1 FROM p14_auto_seat WHERE character_id = ? LIMIT 1",
              RejectReason.AUTO_BATTLE_SEAT),
          new TableRule(
              "raid_member",
              "SELECT 1 FROM raid_member WHERE character_id = ? LIMIT 1",
              RejectReason.RAID_MEMBER),
          new TableRule(
              "raid_join_requester",
              "SELECT 1 FROM raid_join_requester WHERE character_id = ? LIMIT 1",
              RejectReason.RAID_JOIN_REQUESTER),
          new TableRule(
              "minigame_player",
              "SELECT 1 FROM minigame_player WHERE character_id = ? LIMIT 1",
              RejectReason.MINIGAME_PLAYER),
          new TableRule(
              "auction_listings",
              "SELECT 1 FROM auction_listings WHERE seller_id = ? AND status = 'ACTIVE' LIMIT 1",
              RejectReason.AUCTION_LISTING_ACTIVE),
          new TableRule(
              "auction_bids",
              "SELECT 1 FROM auction_bids WHERE bidder_id = ? AND status = 'ACTIVE' LIMIT 1",
              RejectReason.AUCTION_BID_ACTIVE),
          new TableRule(
              "p12_special_attack_session",
              "SELECT 1 FROM p12_special_attack_session "
                  + "WHERE character_id = ? AND state <> 'IDLE' LIMIT 1",
              RejectReason.SPECIAL_ATTACK_ACTIVE));

  private static final String TABLE_EXISTS_SQL =
      "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1";

  private static final BiPredicate<Integer, String> DEFAULT_TRADE_PROBE =
      L003SafeZoneGate::isCharacterInTradeEscrowBook;

  private final BiPredicate<Integer, String> tradeMutexProbe;

  public L003SafeZoneGate() {
    this(DEFAULT_TRADE_PROBE);
  }

  public L003SafeZoneGate(BiPredicate<Integer, String> tradeMutexProbe) {
    this.tradeMutexProbe = Objects.requireNonNull(tradeMutexProbe, "tradeMutexProbe");
  }

  public GateDecision checkSession(Session session, int expectedCharacterId) {
    if (session == null || expectedCharacterId <= 0 || session.characterId() != expectedCharacterId) {
      return GateDecision.reject(RejectReason.INVALID_SESSION);
    }
    if (session.stage() != Stage.GAME) {
      return GateDecision.reject(RejectReason.NOT_GAME_STAGE);
    }
    if (session.channel() == null || !session.channel().isActive()) {
      return GateDecision.reject(RejectReason.CHANNEL_INACTIVE);
    }
    if (!session.villageEntry()) {
      return GateDecision.reject(RejectReason.NOT_IN_VILLAGE);
    }
    if (session.dungeonRunId() != null) {
      return GateDecision.reject(RejectReason.IN_DUNGEON_RUN);
    }
    LoadingGate gate = session.gate();
    if (gate != null && gate.isOpen()) {
      return GateDecision.reject(RejectReason.LOADING_GATE_OPEN);
    }
    double hp = session.combatPlayerHp();
    if (!Double.isFinite(hp) || hp <= 0.0) {
      return GateDecision.reject(RejectReason.PLAYER_DEAD);
    }
    return GateDecision.allow();
  }

  public GateDecision checkPreTransaction(
      Database database, Session session, int characterId, String characterName)
      throws SQLException {
    Objects.requireNonNull(database, "database");
    GateDecision memoryDecision = checkSessionAndMemory(session, characterId, characterName);
    if (!memoryDecision.allowed()) {
      return memoryDecision;
    }
    try (Connection conn = database.open()) {
      return checkCrossSystemTables(conn, characterId);
    }
  }

  public GateDecision checkPreTransaction(
      Connection readConnection, Session session, int characterId, String characterName)
      throws SQLException {
    Objects.requireNonNull(readConnection, "readConnection");
    GateDecision memoryDecision = checkSessionAndMemory(session, characterId, characterName);
    if (!memoryDecision.allowed()) {
      return memoryDecision;
    }
    return checkCrossSystemTables(readConnection, characterId);
  }

  public GateDecision checkInImmediateTransaction(
      Connection txConnection, Session session, int characterId, String characterName)
      throws SQLException {
    Objects.requireNonNull(txConnection, "txConnection");
    GateDecision memoryDecision = checkSessionAndMemory(session, characterId, characterName);
    if (!memoryDecision.allowed()) {
      return memoryDecision;
    }
    return checkCrossSystemTables(txConnection, characterId);
  }

  public <T> GuardedOutcome<T> executeGuarded(
      Database database,
      Session session,
      int characterId,
      String characterName,
      SqlWork<T> work)
      throws SQLException {
    Objects.requireNonNull(database, "database");
    Objects.requireNonNull(work, "work");
    GateDecision preCheck = checkPreTransaction(database, session, characterId, characterName);
    if (!preCheck.allowed()) {
      return new GuardedOutcome<>(preCheck, null);
    }
    return runInsideImmediateTx(database, session, characterId, characterName, work);
  }

  private <T> GuardedOutcome<T> runInsideImmediateTx(
      Database database,
      Session session,
      int characterId,
      String characterName,
      SqlWork<T> work)
      throws SQLException {
    try (Connection conn = database.open()) {
      execTxSql(conn, "BEGIN IMMEDIATE");
      try {
        GateDecision txCheck =
            checkInImmediateTransaction(conn, session, characterId, characterName);
        if (!txCheck.allowed()) {
          execTxSql(conn, "ROLLBACK");
          return new GuardedOutcome<>(txCheck, null);
        }
        T result = work.apply(conn);
        execTxSql(conn, "COMMIT");
        return new GuardedOutcome<>(GateDecision.allow(), result);
      } catch (SQLException | RuntimeException ex) {
        rollbackQuietly(conn, ex);
        throw ex;
      }
    }
  }

  private GateDecision checkSessionAndMemory(
      Session session, int characterId, String characterName) {
    GateDecision sessionDecision = checkSession(session, characterId);
    if (!sessionDecision.allowed()) {
      return sessionDecision;
    }
    if (tradeMutexProbe.test(characterId, characterName)) {
      return GateDecision.reject(RejectReason.TRADE_ACTIVE_OR_PENDING);
    }
    return GateDecision.allow();
  }

  private GateDecision checkCrossSystemTables(Connection conn, int characterId)
      throws SQLException {
    for (TableRule rule : TABLE_RULES) {
      if (!tableExists(conn, rule.tableName())) {
        continue;
      }
      if (hasBlockingRow(conn, rule.sql(), characterId)) {
        return GateDecision.reject(rule.reason());
      }
    }
    return GateDecision.allow();
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(TABLE_EXISTS_SQL)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasBlockingRow(Connection conn, String sql, int characterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void execTxSql(Connection conn, String sql) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static void rollbackQuietly(Connection conn, Throwable primary) {
    try {
      execTxSql(conn, "ROLLBACK");
    } catch (SQLException rollbackError) {
      primary.addSuppressed(rollbackError);
    }
  }

  public static boolean isCharacterInTradeEscrowBook(int characterId, String characterName) {
    if (characterId <= 0) {
      return true;
    }
    try {
      Class<?> bookClass = Class.forName("org.jfzr.feature.TradeEscrowBook");
      Map<?, ?> charToTrade = readStaticMap(bookClass, "CHAR_TO_TRADE");
      if (charToTrade.containsKey(characterId)) {
        return true;
      }
      if (characterName != null && !characterName.isBlank()) {
        Map<?, ?> pendingByTarget = readStaticMap(bookClass, "PENDING_BY_TARGET");
        if (pendingByTarget.containsKey(characterName)) {
          return true;
        }
      }
      return hasCharacterInTradesById(readStaticMap(bookClass, "TRADES_BY_ID"), characterId);
    } catch (ReflectiveOperationException ex) {
      throw new IllegalStateException("无法只读探查 TradeEscrowBook 交易托管状态", ex);
    }
  }

  private static Map<?, ?> readStaticMap(Class<?> bookClass, String fieldName)
      throws ReflectiveOperationException {
    Field field = bookClass.getDeclaredField(fieldName);
    field.setAccessible(true);
    return (Map<?, ?>) field.get(null);
  }

  private static boolean hasCharacterInTradesById(Map<?, ?> tradesById, int characterId)
      throws ReflectiveOperationException {
    for (Object escrow : tradesById.values()) {
      if (escrow == null) {
        continue;
      }
      int initiatorId = (Integer) escrow.getClass().getMethod("initiatorId").invoke(escrow);
      int partnerId = (Integer) escrow.getClass().getMethod("partnerId").invoke(escrow);
      if (initiatorId == characterId || partnerId == characterId) {
        return true;
      }
    }
    return false;
  }
}
