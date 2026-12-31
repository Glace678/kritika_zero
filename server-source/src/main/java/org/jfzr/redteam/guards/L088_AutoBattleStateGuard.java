/* 【模块职责】L088 自走棋独立防御胶囊：角色粒度内存/DB 投影同步、单向房间状态机校验与按房间隔离待领回执。
 * 【上游入口与下游输出】供 P12ProgressionMiscService 与 AutoBattleRooms 1 行接线调用，只读/清理 p14_auto_* 与缓存投影。
 * 【线程模型与不变量】同角色共享分段监视器锁，串行化 DB 真相源重放与缓存写入；状态迁跃与回执校验均 fail-closed。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更投影或迁跃规则后，运行 L088_PvpBettingRankingRaceTest 与 AutoBattleForfeitAndReceiptRegression。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

/**
 * L088 AutoBattle 状态一致性、单向状态机与跨房回执隔离防御胶囊。
 */
public final class L088_AutoBattleStateGuard {
  public static final String STATE_IDLE = "IDLE";
  public static final String STATE_LOBBY = "LOBBY";
  public static final String STATE_CARD_SELECT = "CARD_SELECT";
  public static final String STATE_BATTLE_ACTIVE = "BATTLE_ACTIVE";
  public static final String STATE_SETTLED = "SETTLED";
  public static final String STATE_LEFT = "LEFT";
  public static final String STATE_CLOSED = "CLOSED";

  private static final int LOCK_STRIPES = 256;
  private static final Object[] CHARACTER_LOCKS = initLocks();

  private static final Set<String> VALID_STATES = Set.of(
      STATE_IDLE,
      STATE_LOBBY,
      STATE_CARD_SELECT,
      STATE_BATTLE_ACTIVE,
      STATE_SETTLED,
      STATE_LEFT,
      STATE_CLOSED);

  private static final Map<String, Set<String>> ALLOWED_TRANSITIONS = Map.of(
      STATE_IDLE, Set.of(STATE_IDLE, STATE_LOBBY),
      STATE_LOBBY, Set.of(STATE_LOBBY, STATE_CARD_SELECT, STATE_LEFT, STATE_CLOSED),
      STATE_CARD_SELECT, Set.of(STATE_CARD_SELECT, STATE_BATTLE_ACTIVE, STATE_LEFT, STATE_CLOSED),
      STATE_BATTLE_ACTIVE, Set.of(STATE_BATTLE_ACTIVE, STATE_SETTLED, STATE_LEFT, STATE_CLOSED),
      STATE_SETTLED, Set.of(STATE_SETTLED, STATE_LOBBY, STATE_LEFT, STATE_CLOSED),
      STATE_LEFT, Set.of(STATE_LEFT, STATE_IDLE, STATE_LOBBY),
      STATE_CLOSED, Set.of(STATE_CLOSED, STATE_IDLE, STATE_LOBBY));

  private record SeatTruth(int roomId, int seat, String seatState, String phase) {}

  private L088_AutoBattleStateGuard() {}

  private static Object[] initLocks() {
    Object[] locks = new Object[LOCK_STRIPES];
    for (int i = 0; i < locks.length; i++) {
      locks[i] = new Object();
    }
    return locks;
  }

  private static Object lockFor(int characterId) {
    return CHARACTER_LOCKS[Math.floorMod(characterId, LOCK_STRIPES)];
  }

  /**
   * 在角色粒度锁保护下，以数据库 {@code p14_auto_seat} / {@code p14_auto_room} 为唯一真相源，
   * 重新投影并同步内存缓存 {@code cache}，消除并发创房与断线清理之间的乱序覆写窗口。
   *
   * @return 同步后的最终内存态（不在房时移除缓存并返回 {@code "IDLE"}）
   */
  public static String reconcileMemoryStateFromDb(
      Connection conn, int characterId, Map<Integer, String> cache) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    Objects.requireNonNull(cache, "cache");
    if (characterId <= 0) {
      return STATE_IDLE;
    }
    synchronized (lockFor(characterId)) {
      return reconcileUnderLock(conn, characterId, cache);
    }
  }

  /**
   * 经由 {@link P12WaveStateDao#runRead} 在角色锁内打开最新提交快照并同步内存缓存。
   */
  public static String reconcileMemoryStateFromDb(
      P12WaveStateDao dao, int characterId, Map<Integer, String> cache) {
    Objects.requireNonNull(dao, "dao");
    Objects.requireNonNull(cache, "cache");
    if (characterId <= 0) {
      return STATE_IDLE;
    }
    synchronized (lockFor(characterId)) {
      return dao.runRead(conn -> reconcileUnderLock(conn, characterId, cache));
    }
  }

  private static String reconcileUnderLock(
      Connection conn, int characterId, Map<Integer, String> cache) throws SQLException {
    SeatTruth seat = loadLiveSeat(conn, characterId);
    if (seat == null) {
      cache.remove(characterId);
      return STATE_IDLE;
    }
    String projected = resolveProjectedState(conn, characterId, seat);
    cache.put(characterId, projected);
    return projected;
  }

  /**
   * 单向状态机迁跃校验。明确拒绝 {@code BATTLE_ACTIVE -> CARD_SELECT} 等反向回退或跳阶段迁跃。
   */
  public static boolean isValidTransition(String currentState, String targetState) {
    if (currentState == null || targetState == null) {
      return false;
    }
    String from = currentState.trim().toUpperCase(java.util.Locale.ROOT);
    String to = targetState.trim().toUpperCase(java.util.Locale.ROOT);
    if (!VALID_STATES.contains(from) || !VALID_STATES.contains(to)) {
      return false;
    }
    if (STATE_BATTLE_ACTIVE.equals(from) && STATE_CARD_SELECT.equals(to)) {
      return false;
    }
    Set<String> allowed = ALLOWED_TRANSITIONS.get(from);
    return allowed != null && allowed.contains(to);
  }

  /**
   * 断言房间状态迁跃合法，不合法时抛出 {@link BusinessRejectionException} 触发事务回滚。
   */
  public static void requireValidTransition(String currentState, String targetState) {
    if (!isValidTransition(currentState, targetState)) {
      throw new BusinessRejectionException(
          "illegal autobattle state transition: " + currentState + " -> " + targetState);
    }
  }

  /**
   * 事务内按 {@code (character_id, room_id)} 隔离待领回执并清理旧房孤儿回执。
   *
   * <ul>
   *   <li>若无待领回执（或表未初始化），返回 {@code false}。</li>
   *   <li>若 {@code currentRoomId <= 0}（角色当前不在新房内，例如房主断线后离房领奖），保留回执并返回 {@code true}。</li>
   *   <li>若待领回执的 {@code room_id == currentRoomId}，保留回执并返回 {@code true}。</li>
   *   <li>若待领回执属于其他旧房（{@code room_id != currentRoomId}），在同一事务内删除该孤儿回执并返回 {@code false}，
   *       确保旧房回执不会截断当前新房的 {@code endBattle} 结算。</li>
   * </ul>
   */
  public static boolean assertReceiptMatchesRoomInTx(
      Connection conn, int characterId, int currentRoomId) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (characterId <= 0 || !tableExists(conn, "p14_auto_pending_receipt")) {
      return false;
    }
    Integer receiptRoomId = queryPendingReceiptRoomId(conn, characterId);
    if (receiptRoomId == null) {
      return false;
    }
    if (currentRoomId <= 0 || receiptRoomId == currentRoomId) {
      return true;
    }
    deleteMismatchedReceipt(conn, characterId, currentRoomId);
    return false;
  }

  private static SeatTruth loadLiveSeat(Connection conn, int characterId) throws SQLException {
    if (!tableExists(conn, "p14_auto_seat") || !tableExists(conn, "p14_auto_room")) {
      return null;
    }
    boolean hasPhase = columnExists(conn, "p14_auto_room", "phase");
    String phaseSelect = hasPhase ? "COALESCE(r.phase, 'LOBBY')" : "'LOBBY'";
    String sql = "SELECT s.room_id, s.seat, s.state, " + phaseSelect
        + " FROM p14_auto_seat s"
        + " JOIN p14_auto_room r ON r.id = s.room_id"
        + " WHERE s.character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new SeatTruth(rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getString(4));
      }
    }
  }

  private static String resolveProjectedState(
      Connection conn, int characterId, SeatTruth seat) throws SQLException {
    String sessionStatus = querySessionStatus(conn, characterId);
    if (sessionStatus != null && !sessionStatus.isBlank() && !STATE_LEFT.equals(sessionStatus)) {
      return sessionStatus;
    }
    if (STATE_BATTLE_ACTIVE.equals(seat.phase())) {
      return STATE_BATTLE_ACTIVE;
    }
    if (STATE_CARD_SELECT.equals(seat.phase())) {
      return STATE_CARD_SELECT;
    }
    if ("READY".equals(seat.seatState())) {
      return "READY";
    }
    return seat.seat() == 0 ? "ROOM_OPEN" : "JOINED";
  }

  private static String querySessionStatus(Connection conn, int characterId) throws SQLException {
    if (!tableExists(conn, "p12_autobattle_session")) {
      return null;
    }
    String sql = "SELECT status FROM p12_autobattle_session WHERE character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static Integer queryPendingReceiptRoomId(
      Connection conn, int characterId) throws SQLException {
    String sql = "SELECT room_id FROM p14_auto_pending_receipt WHERE character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : null;
      }
    }
  }

  private static void deleteMismatchedReceipt(
      Connection conn, int characterId, int currentRoomId) throws SQLException {
    String sql = "DELETE FROM p14_auto_pending_receipt WHERE character_id = ? AND room_id <> ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, currentRoomId);
      ps.executeUpdate();
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean columnExists(
      Connection conn, String tableName, String columnName) throws SQLException {
    String sql = "PRAGMA table_info(" + tableName + ")";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }
}
