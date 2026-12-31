/* 【模块职责】提供切职/换职前的全状态安全区互斥门禁，覆盖会话态、内存与持久交易托管、组队迷宫、邮件托管及跨系统锁表。
 * 【上游入口与下游输出】由切职事务入口在写事务前与 BEGIN IMMEDIATE 内双检调用，输出非零错误码拒绝结果或放行。
 * 【线程模型与不变量】全程只读零写且不触发 DDL 建表；核心表 game_character 缺失按 fail-closed 拒单。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更拦截项后运行 L003SafeZoneAndAoiTest，核对非安全态零脏写与历史终态放行。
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
import org.jfzr.economy.TradeModels;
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
    SPECIAL_ATTACK_ACTIVE(3020, "SPECIAL_ATTACK_ACTIVE", "角色处于觉醒/特殊攻击激活态"),
    AUCTION_ESCROW_ACTIVE(3021, "AUCTION_ESCROW_ACTIVE", "角色存在进行中的拍卖托管记录"),
    PARTY_ROSTER_ACTIVE(3022, "PARTY_ROSTER_ACTIVE", "角色正在活跃组队名册中"),
    PARTY_MAZE_LOCK_ACTIVE(3023, "PARTY_MAZE_LOCK_ACTIVE", "角色存在进行中的组队迷宫锁"),
    MAIL_ATTACHMENT_HELD(3024, "MAIL_ATTACHMENT_HELD", "角色存在未领取的邮件托管附件"),
    CORE_SCHEMA_MISSING(3025, "CORE_SCHEMA_MISSING", "核心角色表缺失");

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

  private record TableRule(String tableName, String sql, int paramCount, RejectReason reason) {}

  private record JoinedRule(
      String childTable, String parentTable, String joinSql, RejectReason reason) {}

  private static final String TERMINAL_STATES =
      "('CANCELLED','ELIMINATED','WINNER','LEFT','KICKED','ENDED','CLEARED','FAILED','DISBANDED')";
  private static final String SELECT_CHARACTER_NAME_SQL =
      "SELECT name FROM game_character WHERE id = ? LIMIT 1";
  private static final String TRADE_SESSION_SQL =
      "SELECT 1 FROM trade_sessions WHERE status IN ('PENDING','OPEN','FIRST_CONFIRMED') "
          + "AND (initiator_id = ? OR partner_id = ? "
          + "OR (status = 'PENDING' AND TRIM(target_name) = TRIM(?))) LIMIT 1";
  private static final String MAIL_ATTACHMENT_HELD_SQL =
      "SELECT 1 FROM track2_mail t JOIN mail_attachments a ON a.mail_id = t.id "
          + "WHERE t.owner = ? AND t.claimed = 0 AND t.deleted = 0 "
          + "AND UPPER(COALESCE(a.state, '')) = 'HELD' LIMIT 1";

  private static final List<TableRule> STATIC_TABLE_RULES =
      List.of(
          rule("pvp_match_queue", "SELECT 1 FROM pvp_match_queue WHERE character_id = ? LIMIT 1",
              RejectReason.PVP_MATCH_QUEUE),
          rule("pvp_room_member", "SELECT 1 FROM pvp_room_member WHERE character_id = ? LIMIT 1",
              RejectReason.PVP_ROOM_MEMBER),
          rule("pvp_room_watcher", "SELECT 1 FROM pvp_room_watcher WHERE character_id = ? LIMIT 1",
              RejectReason.PVP_ROOM_WATCHER),
          rule("p14_auto_seat", "SELECT 1 FROM p14_auto_seat WHERE character_id = ? LIMIT 1",
              RejectReason.AUTO_BATTLE_SEAT),
          rule("raid_join_requester",
              "SELECT 1 FROM raid_join_requester WHERE character_id = ? LIMIT 1",
              RejectReason.RAID_JOIN_REQUESTER),
          rule("auction_listings",
              "SELECT 1 FROM auction_listings WHERE seller_id = ? AND status = 'ACTIVE' LIMIT 1",
              RejectReason.AUCTION_LISTING_ACTIVE),
          rule("auction_bids",
              "SELECT 1 FROM auction_bids WHERE bidder_id = ? AND status = 'ACTIVE' LIMIT 1",
              RejectReason.AUCTION_BID_ACTIVE),
          rule("economy_auction_escrow",
              "SELECT 1 FROM economy_auction_escrow WHERE seller = ? LIMIT 1",
              RejectReason.AUCTION_ESCROW_ACTIVE),
          new TableRule(
              "p12_trade_escrow",
              "SELECT 1 FROM p12_trade_escrow WHERE (initiator_id = ? OR partner_id = ?) "
                  + "AND UPPER(COALESCE(state, '')) NOT IN "
                  + "('COMMITTED','ROLLED_BACK','CANCELLED','CONSERVATION_ERROR','ENDED') LIMIT 1",
              2,
              RejectReason.TRADE_ACTIVE_OR_PENDING),
          new TableRule(
              "p12_party_roster",
              "SELECT 1 FROM p12_party_roster WHERE UPPER(COALESCE(state, '')) NOT IN "
                  + "('CLOSED','DISBANDED','ENDED','LEFT','CANCELLED','IDLE') "
                  + "AND (leader_id = ? OR (',' || REPLACE(COALESCE(members_csv, ''), ' ', '') || ',') "
                  + "LIKE ('%,' || CAST(? AS TEXT) || ',%')) LIMIT 1",
              2,
              RejectReason.PARTY_ROSTER_ACTIVE),
          rule("l025_party_maze_run_lock",
              "SELECT 1 FROM l025_party_maze_run_lock WHERE UPPER(COALESCE(status, '')) NOT IN "
                  + "('COMPLETED','ABORTED','ENDED','CANCELLED','CLEARED','FAILED') "
                  + "AND (',' || REPLACE(COALESCE(member_ids, ''), ' ', '') || ',') "
                  + "LIKE ('%,' || CAST(? AS TEXT) || ',%') LIMIT 1",
              RejectReason.PARTY_MAZE_LOCK_ACTIVE),
          rule("p12_special_attack_session",
              "SELECT 1 FROM p12_special_attack_session "
                  + "WHERE character_id = ? AND state <> 'IDLE' LIMIT 1",
              RejectReason.SPECIAL_ATTACK_ACTIVE));

  private static final List<JoinedRule> ACTIVITY_TABLE_RULES =
      List.of(
          new JoinedRule("pvp_tournament_entry", null, null, RejectReason.PVP_TOURNAMENT_ENTRY),
          new JoinedRule("pvp_guild_siege_entry", null, null, RejectReason.PVP_GUILD_SIEGE_ENTRY),
          new JoinedRule(
              "minigame_player",
              "minigame_match",
              "SELECT 1 FROM minigame_player p LEFT JOIN minigame_match m ON m.match_id = p.match_id "
                  + "WHERE p.character_id = ? AND (m.match_id IS NULL OR UPPER(COALESCE(m.state, '')) "
                  + "NOT IN " + TERMINAL_STATES + ") LIMIT 1",
              RejectReason.MINIGAME_PLAYER),
          new JoinedRule(
              "raid_member",
              "raid_instance",
              "SELECT 1 FROM raid_member m LEFT JOIN raid_instance r ON r.raid_serial = m.raid_serial "
                  + "WHERE m.character_id = ? AND (r.raid_serial IS NULL OR UPPER(COALESCE(r.state, '')) "
                  + "NOT IN " + TERMINAL_STATES + ") LIMIT 1",
              RejectReason.RAID_MEMBER));

  private static final BiPredicate<Integer, String> DEFAULT_TRADE_PROBE =
      L003SafeZoneGate::isCharacterInTradeEscrowBook;

  private final BiPredicate<Integer, String> tradeMutexProbe;

  public L003SafeZoneGate() {
    this(DEFAULT_TRADE_PROBE);
  }

  public L003SafeZoneGate(BiPredicate<Integer, String> tradeMutexProbe) {
    this.tradeMutexProbe = Objects.requireNonNull(tradeMutexProbe, "tradeMutexProbe");
  }

  private static TableRule rule(String table, String sql, RejectReason reason) {
    return new TableRule(table, sql, 1, reason);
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
    if (!hasLivingHp(session.combatPlayerHp())) {
      return GateDecision.reject(RejectReason.PLAYER_DEAD);
    }
    return GateDecision.allow();
  }

  private static boolean hasLivingHp(double hp) {
    return Double.isFinite(hp) && (hp > 0.0 || hp == -1.0);
  }

  public GateDecision checkPreTransaction(
      Database database, Session session, int characterId, String characterName)
      throws SQLException {
    Objects.requireNonNull(database, "database");
    GateDecision sessionDecision = checkSession(session, characterId);
    if (!sessionDecision.allowed()) {
      return sessionDecision;
    }
    try (Connection conn = database.open()) {
      return checkWithConnection(conn, characterId, characterName);
    }
  }

  public GateDecision checkPreTransaction(
      Connection readConnection, Session session, int characterId, String characterName)
      throws SQLException {
    Objects.requireNonNull(readConnection, "readConnection");
    return checkOnConnection(readConnection, session, characterId, characterName);
  }

  public GateDecision checkInImmediateTransaction(
      Connection txConnection, Session session, int characterId, String characterName)
      throws SQLException {
    Objects.requireNonNull(txConnection, "txConnection");
    return checkOnConnection(txConnection, session, characterId, characterName);
  }

  private GateDecision checkOnConnection(
      Connection conn, Session session, int characterId, String characterName) throws SQLException {
    GateDecision sessionDecision = checkSession(session, characterId);
    if (!sessionDecision.allowed()) {
      return sessionDecision;
    }
    return checkWithConnection(conn, characterId, characterName);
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

  private GateDecision checkWithConnection(Connection conn, int characterId, String characterName)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "game_character")) {
      return GateDecision.reject(RejectReason.CORE_SCHEMA_MISSING);
    }
    String effectiveName = resolveCharacterName(conn, characterId, characterName);
    if (effectiveName == null || effectiveName.isBlank()) {
      return GateDecision.reject(RejectReason.INVALID_SESSION, "无法从 game_character 解析角色名");
    }
    if (tradeMutexProbe.test(characterId, effectiveName)
        || hasActiveTradeSession(conn, characterId, effectiveName)) {
      return GateDecision.reject(RejectReason.TRADE_ACTIVE_OR_PENDING);
    }
    return checkCrossSystemTables(conn, characterId);
  }

  private GateDecision checkCrossSystemTables(Connection conn, int characterId)
      throws SQLException {
    for (TableRule rule : STATIC_TABLE_RULES) {
      if (TradeModels.tableExists(conn, rule.tableName())
          && hasBlockingRow(conn, rule.sql(), characterId, rule.paramCount())) {
        return GateDecision.reject(rule.reason());
      }
    }
    for (JoinedRule rule : ACTIVITY_TABLE_RULES) {
      if (isActivityBlocked(conn, rule, characterId)) {
        return GateDecision.reject(rule.reason());
      }
    }
    if (TradeModels.tableExists(conn, "mail_attachments")
        && TradeModels.tableExists(conn, "track2_mail")
        && hasBlockingRow(conn, MAIL_ATTACHMENT_HELD_SQL, characterId, 1)) {
      return GateDecision.reject(RejectReason.MAIL_ATTACHMENT_HELD);
    }
    return GateDecision.allow();
  }

  private static boolean isActivityBlocked(Connection conn, JoinedRule rule, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, rule.childTable())) {
      return false;
    }
    if (rule.parentTable() != null
        && TradeModels.tableExists(conn, rule.parentTable())
        && TradeModels.columnExists(conn, rule.parentTable(), "state")) {
      return hasBlockingRow(conn, rule.joinSql(), characterId, 1);
    }
    if (TradeModels.columnExists(conn, rule.childTable(), "state")) {
      String sql =
          "SELECT 1 FROM " + rule.childTable() + " WHERE character_id = ? "
              + "AND UPPER(COALESCE(state, '')) NOT IN " + TERMINAL_STATES + " LIMIT 1";
      return hasBlockingRow(conn, sql, characterId, 1);
    }
    String fallback = "SELECT 1 FROM " + rule.childTable() + " WHERE character_id = ? LIMIT 1";
    return hasBlockingRow(conn, fallback, characterId, 1);
  }

  private static String resolveCharacterName(
      Connection conn, int characterId, String characterName) throws SQLException {
    if (characterName != null && !characterName.isBlank()) {
      return characterName;
    }
    try (PreparedStatement ps = conn.prepareStatement(SELECT_CHARACTER_NAME_SQL)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static boolean hasActiveTradeSession(
      Connection conn, int characterId, String effectiveName) throws SQLException {
    if (!TradeModels.tableExists(conn, "trade_sessions")) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(TRADE_SESSION_SQL)) {
      ps.setInt(1, characterId);
      ps.setInt(2, characterId);
      ps.setString(3, effectiveName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasBlockingRow(
      Connection conn, String sql, int characterId, int paramCount) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 1; i <= paramCount; i++) {
        ps.setInt(i, characterId);
      }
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
      if (readStaticMap(bookClass, "CHAR_TO_TRADE").containsKey(characterId)) {
        return true;
      }
      if (characterName != null && !characterName.isBlank()) {
        if (readStaticMap(bookClass, "PENDING_BY_TARGET").containsKey(characterName)) {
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
