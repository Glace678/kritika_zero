// 【模块职责】提供 PvP 房间与团本邀请的前置准入防线胶囊，拦截离线幽灵邀请、越权邀请、频控超限与无限落库。
// 【上游入口与下游输出】供 PvpPacketHandler、PvpMatchStore、RaidInstanceService 与 RaidInstanceStore 1 行接线调用。
// 【线程模型与不变量】内置有界 LRU 滑动窗频控表并在单把短锁内驱逐过期记录；SQL 操作复用调用方连接且不吞异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或清理条件后须执行 L071_InviteFloodGuardTest 与 PartyRaidDungeonFuzzTest。
package org.jfzr.redteam.guards;

import io.netty.channel.Channel;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.session.Session;

/**
 * 零冲突邀请洪泛防线胶囊（L071）。
 * 在写入 pvp_room_invite / raid_join_invite 前统一校验房主/团长权限、目标在线会话、
 * 发送者有界滑动窗频控与单房/单团未决上限，并提供关房/超期 SQL 清理辅助方法。
 */
public final class L071_InviteFloodGuard {
  public static final int DEFAULT_MAX_PENDING_PER_SCOPE = 20;
  public static final long DEFAULT_RATE_WINDOW_MS = 10_000L;
  public static final int DEFAULT_MAX_REQUESTS_PER_WINDOW = 10;
  public static final long DEFAULT_PVP_INVITE_TTL_MS = 300_000L;
  public static final int DEFAULT_MAX_TRACKED_SENDERS = 4096;

  private static final int EVICT_INTERVAL_OPS = 256;
  private static final L071_InviteFloodGuard DEFAULT = new L071_InviteFloodGuard();

  public record Decision(boolean allowed, String reason) {
    public static Decision allow() {
      return new Decision(true, "OK");
    }

    public static Decision deny(String reason) {
      return new Decision(false, reason);
    }
  }

  private final int maxPendingPerScope;
  private final long rateWindowMs;
  private final int maxRequestsPerWindow;
  private final long pvpInviteTtlMs;
  private final int maxTrackedSenders;
  private final Object rateLock = new Object();
  private final LinkedHashMap<Integer, Deque<Long>> senderWindows;
  private int rateOps;

  public L071_InviteFloodGuard() {
    this(DEFAULT_MAX_PENDING_PER_SCOPE, DEFAULT_RATE_WINDOW_MS, DEFAULT_MAX_REQUESTS_PER_WINDOW,
        DEFAULT_PVP_INVITE_TTL_MS, DEFAULT_MAX_TRACKED_SENDERS);
  }

  public L071_InviteFloodGuard(int maxPendingPerScope, long rateWindowMs, int maxRequestsPerWindow,
      long pvpInviteTtlMs, int maxTrackedSenders) {
    this.maxPendingPerScope = Math.max(1, maxPendingPerScope);
    this.rateWindowMs = Math.max(1L, rateWindowMs);
    this.maxRequestsPerWindow = Math.max(1, maxRequestsPerWindow);
    this.pvpInviteTtlMs = Math.max(1L, pvpInviteTtlMs);
    this.maxTrackedSenders = Math.max(16, maxTrackedSenders);
    this.senderWindows = new LinkedHashMap<>(64, 0.75f, true) {
      @Override
      protected boolean removeEldestEntry(Map.Entry<Integer, Deque<Long>> eldest) {
        return size() > L071_InviteFloodGuard.this.maxTrackedSenders;
      }
    };
  }

  public static L071_InviteFloodGuard defaultGuard() {
    return DEFAULT;
  }

  public static Decision admitPvpInvite(Connection conn, int roomSerial, int inviterId,
      String inviterName, String targetName, Collection<Session> onlineSessions, long nowMs)
      throws SQLException {
    return DEFAULT.checkPvpInvite(
        conn, roomSerial, inviterId, inviterName, targetName, onlineSessions, nowMs);
  }

  public static Decision admitRaidInvite(Connection conn, int raidSerial, int inviterId,
      int targetCharId, Map<Integer, Session> activeSessions, long nowMs) throws SQLException {
    return DEFAULT.checkRaidInvite(
        conn, raidSerial, inviterId, targetCharId, activeSessions, nowMs);
  }

  public Decision checkPvpInvite(Connection conn, int roomSerial, int inviterId,
      String inviterName, String targetName, Collection<Session> onlineSessions, long nowMs)
      throws SQLException {
    if (conn == null || roomSerial <= 0 || inviterId <= 0) {
      return Decision.deny("INVALID_ARGS");
    }
    if (targetName == null || targetName.isBlank() || targetName.equals(inviterName)) {
      return Decision.deny("INVALID_TARGET");
    }
    Decision roomCheck = verifyPvpRoomHost(conn, roomSerial, inviterId);
    if (!roomCheck.allowed()) {
      return roomCheck;
    }
    Session target = findOnlineSessionByAccount(onlineSessions, targetName);
    if (target == null) {
      return Decision.deny("TARGET_OFFLINE");
    }
    if (target.characterId() > 0 && isPvpRoomMember(conn, roomSerial, target.characterId())) {
      return Decision.deny("TARGET_ALREADY_IN_ROOM");
    }
    long ts = normalizeNow(nowMs);
    if (!tryAcquireRateSlot(inviterId, ts)) {
      return Decision.deny("RATE_LIMITED");
    }
    purgeExpiredPvpInvites(conn, ts, pvpInviteTtlMs);
    purgeClosedPvpRoomInvites(conn);
    return verifyPvpPendingQuota(conn, roomSerial, targetName, ts);
  }

  public Decision checkRaidInvite(Connection conn, int raidSerial, int inviterId,
      int targetCharId, Map<Integer, Session> activeSessions, long nowMs) throws SQLException {
    if (conn == null || raidSerial <= 0 || inviterId <= 0) {
      return Decision.deny("INVALID_ARGS");
    }
    if (targetCharId <= 0 || targetCharId == inviterId) {
      return Decision.deny("INVALID_TARGET");
    }
    Decision raidCheck = verifyRaidLeader(conn, raidSerial, inviterId);
    if (!raidCheck.allowed()) {
      return raidCheck;
    }
    if (!isRaidTargetOnline(activeSessions, targetCharId)) {
      return Decision.deny("TARGET_OFFLINE");
    }
    long ts = normalizeNow(nowMs);
    if (!tryAcquireRateSlot(inviterId, ts)) {
      return Decision.deny("RATE_LIMITED");
    }
    purgeExpiredRaidInvites(conn, ts);
    purgeClosedRaidInvites(conn);
    return verifyRaidPendingQuota(conn, raidSerial, targetCharId, ts);
  }

  public boolean tryAcquireRateSlot(int senderId, long nowMs) {
    if (senderId <= 0) {
      return false;
    }
    long ts = normalizeNow(nowMs);
    long cutoff = ts - rateWindowMs;
    synchronized (rateLock) {
      rateOps++;
      if (rateOps >= EVICT_INTERVAL_OPS) {
        rateOps = 0;
        evictStaleSendersLocked(cutoff, ts);
      }
      Deque<Long> window = senderWindows.computeIfAbsent(senderId, k -> new ArrayDeque<>());
      pruneWindow(window, cutoff, ts);
      if (window.size() >= maxRequestsPerWindow) {
        return false;
      }
      window.addLast(ts);
      return true;
    }
  }

  public int trackedSenderCount() {
    synchronized (rateLock) {
      return senderWindows.size();
    }
  }

  public void resetRateLimiter() {
    synchronized (rateLock) {
      senderWindows.clear();
      rateOps = 0;
    }
  }

  public static int purgeExpiredPvpInvites(Connection conn, long nowMs, long ttlMs)
      throws SQLException {
    if (conn == null || !tableExists(conn, "pvp_room_invite")) {
      return 0;
    }
    long cutoff = normalizeNow(nowMs) - Math.max(1L, ttlMs);
    String sql = "DELETE FROM pvp_room_invite WHERE created_at <= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, cutoff);
      return ps.executeUpdate();
    }
  }

  public static int purgeClosedPvpRoomInvites(Connection conn) throws SQLException {
    if (conn == null
        || !tableExists(conn, "pvp_room_invite")
        || !tableExists(conn, "pvp_room")) {
      return 0;
    }
    String sql = "DELETE FROM pvp_room_invite "
        + "WHERE room_serial NOT IN (SELECT room_serial FROM pvp_room WHERE state='WAITING')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      return ps.executeUpdate();
    }
  }

  public static int purgePvpInvitesForRoom(Connection conn, int roomSerial) throws SQLException {
    if (conn == null || roomSerial <= 0 || !tableExists(conn, "pvp_room_invite")) {
      return 0;
    }
    String sql = "DELETE FROM pvp_room_invite WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      return ps.executeUpdate();
    }
  }

  public static int purgeExpiredRaidInvites(Connection conn, long nowMs) throws SQLException {
    if (conn == null || !tableExists(conn, "raid_join_invite")) {
      return 0;
    }
    String sql = "DELETE FROM raid_join_invite WHERE expires_at <= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, normalizeNow(nowMs));
      return ps.executeUpdate();
    }
  }

  public static int purgeClosedRaidInvites(Connection conn) throws SQLException {
    if (conn == null
        || !tableExists(conn, "raid_join_invite")
        || !tableExists(conn, "raid_instance")) {
      return 0;
    }
    String sql = "DELETE FROM raid_join_invite "
        + "WHERE raid_serial NOT IN (SELECT raid_serial FROM raid_instance WHERE state='RECRUITING')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      return ps.executeUpdate();
    }
  }

  public static int purgeRaidInvitesForRaid(Connection conn, int raidSerial) throws SQLException {
    if (conn == null || raidSerial <= 0 || !tableExists(conn, "raid_join_invite")) {
      return 0;
    }
    String sql = "DELETE FROM raid_join_invite WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      return ps.executeUpdate();
    }
  }

  private Decision verifyPvpRoomHost(Connection conn, int roomSerial, int inviterId)
      throws SQLException {
    if (!tableExists(conn, "pvp_room")) {
      return Decision.deny("ROOM_NOT_FOUND");
    }
    String sql = "SELECT host_id, state FROM pvp_room WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Decision.deny("ROOM_NOT_FOUND");
        }
        int hostId = rs.getInt(1);
        String state = rs.getString(2);
        if (!"WAITING".equals(state)) {
          return Decision.deny("ROOM_NOT_WAITING");
        }
        if (hostId != inviterId) {
          return Decision.deny("NOT_HOST");
        }
        return Decision.allow();
      }
    }
  }

  private Decision verifyRaidLeader(Connection conn, int raidSerial, int inviterId)
      throws SQLException {
    if (!tableExists(conn, "raid_instance")) {
      return Decision.deny("RAID_NOT_FOUND");
    }
    String sql = "SELECT leader_id, state FROM raid_instance WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Decision.deny("RAID_NOT_FOUND");
        }
        int leaderId = rs.getInt(1);
        String state = rs.getString(2);
        if (!"RECRUITING".equals(state)) {
          return Decision.deny("RAID_NOT_RECRUITING");
        }
        if (leaderId != inviterId) {
          return Decision.deny("NOT_LEADER");
        }
        return Decision.allow();
      }
    }
  }

  private Decision verifyPvpPendingQuota(
      Connection conn, int roomSerial, String targetName, long nowMs) throws SQLException {
    if (!tableExists(conn, "pvp_room_invite")) {
      return Decision.allow();
    }
    long activeCutoff = nowMs - pvpInviteTtlMs;
    if (hasActivePvpInvite(conn, roomSerial, targetName, activeCutoff)) {
      return Decision.deny("DUPLICATE_INVITE");
    }
    String countSql = "SELECT COUNT(*) FROM pvp_room_invite WHERE room_serial=? AND created_at > ?";
    try (PreparedStatement ps = conn.prepareStatement(countSql)) {
      ps.setInt(1, roomSerial);
      ps.setLong(2, activeCutoff);
      try (ResultSet rs = ps.executeQuery()) {
        int pending = rs.next() ? rs.getInt(1) : 0;
        if (pending >= maxPendingPerScope) {
          return Decision.deny("ROOM_INVITE_CAP_EXCEEDED");
        }
        return Decision.allow();
      }
    }
  }

  private Decision verifyRaidPendingQuota(
      Connection conn, int raidSerial, int targetCharId, long nowMs) throws SQLException {
    if (!tableExists(conn, "raid_join_invite")) {
      return Decision.allow();
    }
    String countSql = "SELECT COUNT(*) FROM raid_join_invite "
        + "WHERE raid_serial=? AND status='PENDING' AND expires_at > ? AND target_character_id<>?";
    try (PreparedStatement ps = conn.prepareStatement(countSql)) {
      ps.setInt(1, raidSerial);
      ps.setLong(2, nowMs);
      ps.setInt(3, targetCharId);
      try (ResultSet rs = ps.executeQuery()) {
        int pending = rs.next() ? rs.getInt(1) : 0;
        if (pending >= maxPendingPerScope) {
          return Decision.deny("RAID_INVITE_CAP_EXCEEDED");
        }
        return Decision.allow();
      }
    }
  }

  private static boolean hasActivePvpInvite(
      Connection conn, int roomSerial, String targetName, long activeCutoff) throws SQLException {
    String sql = "SELECT 1 FROM pvp_room_invite "
        + "WHERE room_serial=? AND target_name=? AND created_at > ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setString(2, targetName);
      ps.setLong(3, activeCutoff);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean isPvpRoomMember(Connection conn, int roomSerial, int characterId)
      throws SQLException {
    if (!tableExists(conn, "pvp_room_member")) {
      return false;
    }
    String sql = "SELECT 1 FROM pvp_room_member WHERE room_serial=? AND character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Session findOnlineSessionByAccount(
      Collection<Session> onlineSessions, String targetName) {
    if (onlineSessions == null || onlineSessions.isEmpty()) {
      return null;
    }
    for (Session candidate : onlineSessions) {
      if (isSessionLive(candidate) && targetName.equals(candidate.account())) {
        return candidate;
      }
    }
    return null;
  }

  private static boolean isRaidTargetOnline(
      Map<Integer, Session> activeSessions, int targetCharId) {
    if (activeSessions == null || activeSessions.isEmpty()) {
      return false;
    }
    Session target = activeSessions.get(targetCharId);
    return isSessionLive(target) && target.characterId() == targetCharId;
  }

  private static boolean isSessionLive(Session session) {
    if (session == null || session.isRevoked()) {
      return false;
    }
    Channel ch = session.channel();
    return ch == null || ch.isActive();
  }

  private void evictStaleSendersLocked(long cutoff, long nowMs) {
    Iterator<Map.Entry<Integer, Deque<Long>>> it = senderWindows.entrySet().iterator();
    while (it.hasNext()) {
      Deque<Long> window = it.next().getValue();
      pruneWindow(window, cutoff, nowMs);
      if (window.isEmpty()) {
        it.remove();
      }
    }
  }

  private static void pruneWindow(Deque<Long> window, long cutoff, long nowMs) {
    while (!window.isEmpty()) {
      long head = window.peekFirst();
      if (head <= cutoff || head > nowMs) {
        window.pollFirst();
      } else {
        break;
      }
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long normalizeNow(long nowMs) {
    return nowMs > 0L ? nowMs : System.currentTimeMillis();
  }
}
