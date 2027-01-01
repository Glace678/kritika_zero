// 【模块职责】提供 L094 攻城战断线席位清理与事务提交后在线对手安全推包防线胶囊。
// 【上游入口与下游输出】供 PvpMatchService、P12SocialService 次日 1 行接线；下游操作 pvp_guild_siege_entry/pvp_room 并复用 L094_OutboundAndDisconnectNotifyGuard 隔离语义。
// 【线程模型与不变量】攻城战清理在调用方 SQLite 写事务内执行；在线对手推包必须在事务提交后触发，异常仅记录不阻断主流程。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 并执行 org.jfzr.loadlab.L094_SiegeAndPeerNotifyDisconnectTest 验证。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.IntConsumer;
import org.jfzr.pvp.PvpMatchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * L094 零冲突防线胶囊：攻城战断线回收 {@code pvp_guild_siege_entry} 与事务提交后非阻塞在线对手安全推包。
 */
public final class L094_SiegeAndPeerNotifyDisconnectGuard {
  private static final Logger log =
      LoggerFactory.getLogger(L094_SiegeAndPeerNotifyDisconnectGuard.class);

  /** 攻城战断线清理回执。 */
  public record SiegeCleanupResult(
      boolean cleaned, int updatedEntries, List<Integer> releasedRoomSerials) {
    public SiegeCleanupResult {
      releasedRoomSerials =
          releasedRoomSerials == null ? List.of() : List.copyOf(releasedRoomSerials);
    }

    public static SiegeCleanupResult noop() {
      return new SiegeCleanupResult(false, 0, List.of());
    }
  }

  private L094_SiegeAndPeerNotifyDisconnectGuard() {}

  /**
   * 在断线 SQLite 写事务内清理该角色的攻城战活跃报名/观战记录，将其置为 {@code LEFT} 并释放对应攻城房间席位。
   *
   * <p>幂等安全：若角色无 {@code JOINED}/{@code WATCHING} 攻城记录或表不存在，返回 {@link SiegeCleanupResult#noop()}。
   */
  public static SiegeCleanupResult cleanupSiegeEntryOnDisconnect(
      Connection conn, int characterId, long now) throws SQLException {
    if (conn == null || characterId <= 0) {
      return SiegeCleanupResult.noop();
    }
    if (!PvpMatchService.hasTable(conn, "pvp_guild_siege_entry")) {
      return SiegeCleanupResult.noop();
    }
    long effectiveNow = now > 0L ? now : System.currentTimeMillis();
    List<Integer> activeRoomSerials = findActiveSiegeRooms(conn, characterId);
    int updated = markSiegeEntriesLeft(conn, characterId, effectiveNow);
    if (updated <= 0) {
      return SiegeCleanupResult.noop();
    }
    List<Integer> releasedRooms = new ArrayList<>();
    for (int roomSerial : activeRoomSerials) {
      if (roomSerial > 0) {
        releaseSiegeRoomSeat(conn, roomSerial, characterId, effectiveNow);
        releasedRooms.add(roomSerial);
      }
    }
    return new SiegeCleanupResult(true, updated, releasedRooms);
  }

  /**
   * 在 SQLite 事务提交后向在线对手安全派发推包通知（交易解冻 / PVP 判负结算）。
   *
   * <p>严格对齐 {@link L094_OutboundAndDisconnectNotifyGuard} 推送隔离语义：捕获 {@link RuntimeException}
   * 并记录告警日志，绝不阻断主断线清理流程，亦不吞掉 {@link Error} 级致命错误。
   *
   * @return {@code true} 表示推包动作正常完成，{@code false} 表示参数无效或推包抛出运行时异常
   */
  public static boolean notifyOnlinePeerSafely(long peerCharId, Runnable pushAction) {
    if (peerCharId <= 0L || pushAction == null) {
      return false;
    }
    try {
      pushAction.run();
      return true;
    } catch (RuntimeException failure) {
      log.warn(
          "[L094] 断线在线对手推包失败，已隔离异常不阻断主清理 peerCharId={} error={}",
          peerCharId,
          failure.getMessage());
      return false;
    }
  }

  /**
   * 在 SQLite 事务提交后将在线对手推包异步投递至外部执行器，禁止在持锁事务内触发网络 I/O。
   *
   * @return {@code true} 表示任务成功入队，{@code false} 表示参数无效或执行器拒绝
   */
  public static boolean notifyOnlinePeerAsync(
      long peerCharId, Executor executor, Runnable pushAction) {
    if (peerCharId <= 0L || executor == null || pushAction == null) {
      return false;
    }
    try {
      executor.execute(() -> notifyOnlinePeerSafely(peerCharId, pushAction));
      return true;
    } catch (RejectedExecutionException rejected) {
      log.warn(
          "[L094] 断线在线对手异步推包被执行器拒绝 peerCharId={} reason={}",
          peerCharId,
          rejected.getMessage());
      return false;
    }
  }

  /**
   * 复用 {@link L094_OutboundAndDisconnectNotifyGuard} 解析交易在线对手并安全推送解冻通知。
   */
  public static boolean notifyTradePeerOnDisconnect(
      long disconnectedCharId,
      long initiatorId,
      long partnerId,
      String tradeId,
      L094_OutboundAndDisconnectNotifyGuard.PeerPacketSender sender) {
    long peerCharId =
        L094_OutboundAndDisconnectNotifyGuard.resolvePeerCharacterId(
            disconnectedCharId, initiatorId, partnerId);
    long numericTradeId = L094_OutboundAndDisconnectNotifyGuard.stableTradeNumericId(tradeId);
    if (peerCharId <= 0L || numericTradeId <= 0L || sender == null) {
      return false;
    }
    return L094_OutboundAndDisconnectNotifyGuard.notifyTradePeerOnDisconnect(
        peerCharId, numericTradeId, sender);
  }

  /**
   * 在 SQLite 事务提交后向一组去重后的在线对手角色逐一安全推送通知，返回成功派发计数。
   */
  public static int notifyOnlinePeersSafely(
      Collection<Integer> peerCharIds, int excludeCharId, IntConsumer pushAction) {
    if (peerCharIds == null || peerCharIds.isEmpty() || pushAction == null) {
      return 0;
    }
    int delivered = 0;
    Set<Integer> seen = new LinkedHashSet<>();
    for (Integer peerId : peerCharIds) {
      if (peerId == null || peerId <= 0 || peerId == excludeCharId || !seen.add(peerId)) {
        continue;
      }
      int targetId = peerId;
      if (notifyOnlinePeerSafely(targetId, () -> pushAction.accept(targetId))) {
        delivered++;
      }
    }
    return delivered;
  }

  private static List<Integer> findActiveSiegeRooms(Connection conn, int characterId)
      throws SQLException {
    String sql =
        "SELECT DISTINCT room_serial FROM pvp_guild_siege_entry "
            + "WHERE character_id=? AND state IN ('JOINED','WATCHING') AND room_serial>0";
    List<Integer> rooms = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rooms.add(rs.getInt(1));
        }
      }
    }
    return rooms;
  }

  private static int markSiegeEntriesLeft(Connection conn, int characterId, long now)
      throws SQLException {
    String sql =
        "UPDATE pvp_guild_siege_entry SET state='LEFT', updated_at=? "
            + "WHERE character_id=? AND state IN ('JOINED','WATCHING')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, characterId);
      return ps.executeUpdate();
    }
  }

  private static void releaseSiegeRoomSeat(
      Connection conn, int roomSerial, int characterId, long now) throws SQLException {
    if (PvpMatchService.hasTable(conn, "pvp_room_watcher")) {
      deleteByRoomAndChar(
          conn, "DELETE FROM pvp_room_watcher WHERE room_serial=? AND character_id=?",
          roomSerial, characterId);
    }
    if (PvpMatchService.hasTable(conn, "pvp_room_member")) {
      deleteByRoomAndChar(
          conn, "DELETE FROM pvp_room_member WHERE room_serial=? AND character_id=?",
          roomSerial, characterId);
    }
    if (!PvpMatchService.hasTable(conn, "pvp_room")
        || !PvpMatchService.hasTable(conn, "pvp_room_member")) {
      return;
    }
    reconcileSiegeRoomHostOrSettle(conn, roomSerial, characterId, now);
  }

  private static void deleteByRoomAndChar(
      Connection conn, String sql, int roomSerial, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  private static void reconcileSiegeRoomHostOrSettle(
      Connection conn, int roomSerial, int characterId, long now) throws SQLException {
    String state = null;
    int hostId = 0;
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT host_id, state FROM pvp_room WHERE room_serial=?")) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return;
        }
        hostId = rs.getInt(1);
        state = rs.getString(2);
      }
    }
    if ("SETTLED".equals(state) || "DISBANDED".equals(state)) {
      return;
    }
    int nextHost = findNextHostInRoom(conn, roomSerial);
    if (nextHost <= 0) {
      updateRoomSettled(conn, roomSerial, now);
    } else if (hostId == characterId) {
      updateRoomHost(conn, roomSerial, nextHost, now);
    }
  }

  private static int findNextHostInRoom(Connection conn, int roomSerial) throws SQLException {
    String sql =
        "SELECT character_id FROM pvp_room_member WHERE room_serial=? "
            + "ORDER BY slot_index ASC, character_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void updateRoomSettled(Connection conn, int roomSerial, long now)
      throws SQLException {
    String sql =
        "UPDATE pvp_room SET is_playing=0, state='SETTLED', updated_at=? WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, roomSerial);
      ps.executeUpdate();
    }
  }

  private static void updateRoomHost(Connection conn, int roomSerial, int nextHost, long now)
      throws SQLException {
    String sql = "UPDATE pvp_room SET host_id=?, updated_at=? WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, nextHost);
      ps.setLong(2, now);
      ps.setInt(3, roomSerial);
      ps.executeUpdate();
    }
  }
}
