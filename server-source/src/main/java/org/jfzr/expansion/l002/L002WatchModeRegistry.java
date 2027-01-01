// 【模块职责】维护只读观战双向索引、房间隐私/密码/频道元数据与 fail-closed 房主存活校验。
// 【上游入口与下游输出】DevEnvGuardRouter_PR997 与 L002SpectatorWriteGuard 调用，确保退出/断线/通关时原子级防泄漏回收。
// 【线程模型与不变量】并发安全（ConcurrentHashMap + 房间粒度清理锁）；未登记或离线房主一律 fail-closed 拒收。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更准入或清理逻辑后复跑 L002WatchModeIsolationTest 验证双向表归零与无 NPE。

package org.jfzr.expansion.l002;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import org.jfzr.data.Database;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.StageRoom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L002WatchModeRegistry {
  private static final Logger log = LoggerFactory.getLogger(L002WatchModeRegistry.class);
  private static final L002WatchModeRegistry SHARED = new L002WatchModeRegistry();

  private final ConcurrentHashMap<String, WatchBinding> spectatorBindings = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Set<Session>> roomSpectators = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, RoomWatchPolicy> hostRooms = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, String> hostSessionToRoom = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, String> hostSerialToRoom = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Integer> sessionChannels = new ConcurrentHashMap<>();
  private final Set<String> refereeWhitelist = ConcurrentHashMap.newKeySet();

  public enum RejectReason {
    NONE,
    INVALID_SESSION,
    UNAUTHORIZED,
    SELF_WATCH,
    ROOM_NOT_FOUND,
    HOST_UNAVAILABLE,
    WATCH_DISABLED,
    SECRET_ROOM,
    PASSWORD_MISMATCH,
    CHANNEL_MISMATCH
  }

  public record RoomWatchPolicy(
      String hostRoomKey,
      Session hostSession,
      StageRoom expectedRoom,
      int hostPlayerSerial,
      int channelId,
      boolean secret,
      String password,
      boolean allowWatch) {}

  public record WatchBinding(
      String spectatorSessionId,
      Session spectatorSession,
      String hostRoomKey,
      int targetSerial,
      int channelId,
      long boundAtMillis) {}

  public record AccessDecision(
      boolean allowed,
      RejectReason reason,
      RoomWatchPolicy policy,
      boolean reportFairPlay) {
    public static AccessDecision allow(RoomWatchPolicy policy) {
      return new AccessDecision(true, RejectReason.NONE, policy, false);
    }

    public static AccessDecision deny(RejectReason reason, boolean reportFairPlay) {
      return new AccessDecision(false, reason, null, reportFairPlay);
    }
  }

  public static L002WatchModeRegistry shared() {
    return SHARED;
  }

  public void grantReferee(String account) {
    if (account != null && !account.isBlank()) {
      refereeWhitelist.add(account.trim().toLowerCase(Locale.ROOT));
    }
  }

  public void revokeReferee(String account) {
    if (account != null && !account.isBlank()) {
      refereeWhitelist.remove(account.trim().toLowerCase(Locale.ROOT));
    }
  }

  public void bindSessionChannel(Session session, int channelId) {
    if (session == null || channelId <= 0) {
      return;
    }
    sessionChannels.put(sessionKey(session), channelId);
  }

  public int channelOf(Session session) {
    if (session == null) {
      return -1;
    }
    return sessionChannels.getOrDefault(sessionKey(session), -1);
  }

  public String registerHostRoom(
      Session host,
      int channelId,
      boolean secret,
      String password,
      boolean allowWatch) {
    if (host == null || host.stageRoom() == null || channelId <= 0) {
      return null;
    }
    String hostKey = sessionKey(host);
    String previousRoomKey = hostSessionToRoom.get(hostKey);
    if (previousRoomKey != null) {
      onHostRoomClosed(host, null);
    }
    StageRoom room = host.stageRoom();
    String roomKey = buildRoomKey(hostKey, room);
    String normalizedPwd = password == null ? "" : password;
    RoomWatchPolicy policy = new RoomWatchPolicy(
        roomKey, host, room, host.playerSerial(), channelId, secret, normalizedPwd, allowWatch);
    hostRooms.put(roomKey, policy);
    hostSessionToRoom.put(hostKey, roomKey);
    if (host.playerSerial() > 0) {
      hostSerialToRoom.put(host.playerSerial(), roomKey);
    }
    sessionChannels.put(hostKey, channelId);
    return roomKey;
  }

  public boolean isAuthorizedWatcher(Database db, Session spectator) {
    if (spectator == null || spectator.isRevoked()) {
      return false;
    }
    String account = spectator.account();
    if (account == null || account.isBlank()) {
      return false;
    }
    String normalized = account.trim().toLowerCase(Locale.ROOT);
    if (refereeWhitelist.contains(normalized)) {
      return true;
    }
    return hasGmWatchRole(db, normalized);
  }

  public AccessDecision validateWatchAccess(
      Database db, Session spectator, int targetSerial, String suppliedPassword) {
    if (spectator == null || spectator.isRevoked() || targetSerial <= 0) {
      return AccessDecision.deny(RejectReason.INVALID_SESSION, false);
    }
    if (!isAuthorizedWatcher(db, spectator)) {
      return AccessDecision.deny(RejectReason.UNAUTHORIZED, true);
    }
    RoomWatchPolicy policy = findPolicyBySerial(targetSerial);
    if (policy == null) {
      return AccessDecision.deny(RejectReason.ROOM_NOT_FOUND, false);
    }
    if (isSameSession(spectator, policy.hostSession())) {
      return AccessDecision.deny(RejectReason.SELF_WATCH, false);
    }
    if (!isHostLiveForWatch(policy)) {
      return AccessDecision.deny(RejectReason.HOST_UNAVAILABLE, false);
    }
    return checkRoomConstraints(spectator, policy, suppliedPassword);
  }

  private AccessDecision checkRoomConstraints(
      Session spectator, RoomWatchPolicy policy, String suppliedPassword) {
    int spectatorChannel = channelOf(spectator);
    if (spectatorChannel <= 0 || spectatorChannel != policy.channelId()) {
      return AccessDecision.deny(RejectReason.CHANNEL_MISMATCH, true);
    }
    if (!policy.allowWatch()) {
      return AccessDecision.deny(RejectReason.WATCH_DISABLED, true);
    }
    if (policy.secret()) {
      return AccessDecision.deny(RejectReason.SECRET_ROOM, true);
    }
    if (!policy.password().isEmpty() && !constantTimeEquals(policy.password(), suppliedPassword)) {
      return AccessDecision.deny(RejectReason.PASSWORD_MISMATCH, true);
    }
    return AccessDecision.allow(policy);
  }

  public boolean isHostLiveForWatch(RoomWatchPolicy policy) {
    if (policy == null || policy.hostSession() == null || policy.expectedRoom() == null) {
      return false;
    }
    Session host = policy.hostSession();
    return host.channel() != null
        && host.channel().isActive()
        && !host.isRevoked()
        && !host.shutdownRequested()
        && !host.villageEntry()
        && host.stageRoom() == policy.expectedRoom();
  }

  public WatchBinding bindSpectator(Session spectator, RoomWatchPolicy policy) {
    Objects.requireNonNull(spectator, "spectator");
    Objects.requireNonNull(policy, "policy");
    return tryBindSpectator(spectator, policy);
  }

  public WatchBinding tryBindSpectator(Session spectator, RoomWatchPolicy policy) {
    if (spectator == null || policy == null) {
      return null;
    }
    if (hostRooms.get(policy.hostRoomKey()) != policy
        || !isHostLiveForWatch(policy)
        || !isSpectatorEligible(spectator)) {
      return null;
    }
    unbindSpectator(spectator);
    String specKey = sessionKey(spectator);
    WatchBinding[] bound = new WatchBinding[1];
    roomSpectators.compute(policy.hostRoomKey(), (roomKey, existing) -> {
      if (hostRooms.get(roomKey) != policy
          || !isHostLiveForWatch(policy)
          || !isSpectatorEligible(spectator)) {
        return existing;
      }
      Set<Session> set = existing != null ? existing : ConcurrentHashMap.newKeySet();
      WatchBinding binding = new WatchBinding(
          specKey,
          spectator,
          roomKey,
          policy.hostPlayerSerial(),
          policy.channelId(),
          System.currentTimeMillis());
      spectatorBindings.put(specKey, binding);
      set.add(spectator);
      bound[0] = binding;
      return set;
    });
    return bound[0];
  }

  private static boolean isSpectatorEligible(Session spectator) {
    return spectator != null
        && !spectator.isRevoked()
        && (spectator.channel() == null || spectator.channel().isActive());
  }

  public WatchBinding unbindSpectator(Session spectator) {
    if (spectator == null) {
      return null;
    }
    String specKey = sessionKey(spectator);
    WatchBinding removed = spectatorBindings.remove(specKey);
    if (removed == null) {
      return null;
    }
    removeSpectatorFromRoom(removed.hostRoomKey(), spectator);
    return removed;
  }

  public boolean isSpectating(Session session) {
    if (session == null) {
      return false;
    }
    return spectatorBindings.containsKey(sessionKey(session));
  }

  public WatchBinding bindingOf(Session session) {
    if (session == null) {
      return null;
    }
    return spectatorBindings.get(sessionKey(session));
  }

  public Set<Session> spectatorsForRoom(String hostRoomKey) {
    if (hostRoomKey == null || hostRoomKey.isBlank()) {
      return Set.of();
    }
    Set<Session> set = roomSpectators.get(hostRoomKey);
    return set == null || set.isEmpty() ? Set.of() : Set.copyOf(set);
  }

  public int onHostRoomClosed(Session host, BiConsumer<Session, Packet> sender) {
    if (host == null) {
      return 0;
    }
    String hostKey = sessionKey(host);
    String roomKey = hostSessionToRoom.remove(hostKey);
    if (roomKey == null) {
      return 0;
    }
    RoomWatchPolicy policy = hostRooms.remove(roomKey);
    if (policy != null && policy.hostPlayerSerial() > 0) {
      hostSerialToRoom.remove(policy.hostPlayerSerial(), roomKey);
    }
    return evictRoomSpectators(roomKey, policy, sender);
  }

  public void onSessionClosed(Session session, BiConsumer<Session, Packet> sender) {
    if (session == null) {
      return;
    }
    unbindSpectator(session);
    onHostRoomClosed(session, sender);
    sessionChannels.remove(sessionKey(session));
    L002FairPlayBridge_PR997.clearSession(session);
  }

  public int spectatorCount() {
    return spectatorBindings.size();
  }

  public int roomCount() {
    return roomSpectators.size();
  }

  public int registeredHostRoomCount() {
    return hostRooms.size();
  }

  public void clearAll() {
    spectatorBindings.clear();
    roomSpectators.clear();
    hostRooms.clear();
    hostSessionToRoom.clear();
    hostSerialToRoom.clear();
    sessionChannels.clear();
    refereeWhitelist.clear();
  }

  private int evictRoomSpectators(
      String roomKey, RoomWatchPolicy policy, BiConsumer<Session, Packet> sender) {
    Set<Session> members = roomSpectators.remove(roomKey);
    if (members == null || members.isEmpty()) {
      return 0;
    }
    List<Session> snapshot = new ArrayList<>(members);
    members.clear();
    int targetSerial = policy == null ? 0 : policy.hostPlayerSerial();
    Packet closePacket = L002WatchModeCodec.encodeWatchModeResult(targetSerial, false);
    int evicted = 0;
    for (Session spectator : snapshot) {
      spectatorBindings.computeIfPresent(
          sessionKey(spectator), (k, b) -> roomKey.equals(b.hostRoomKey()) ? null : b);
      notifyCloseIfActive(spectator, closePacket, sender);
      evicted++;
    }
    return evicted;
  }

  private void notifyCloseIfActive(
      Session spectator, Packet closePacket, BiConsumer<Session, Packet> sender) {
    if (sender == null || spectator == null || spectator.isRevoked()) {
      return;
    }
    if (spectator.channel() != null && spectator.channel().isActive()) {
      sender.accept(spectator, closePacket);
    }
  }

  private void removeSpectatorFromRoom(String roomKey, Session spectator) {
    roomSpectators.computeIfPresent(roomKey, (key, set) -> {
      set.remove(spectator);
      return set.isEmpty() ? null : set;
    });
  }

  private RoomWatchPolicy findPolicyBySerial(int targetSerial) {
    String roomKey = hostSerialToRoom.get(targetSerial);
    return roomKey == null ? null : hostRooms.get(roomKey);
  }

  private boolean hasGmWatchRole(Database db, String normalizedAccount) {
    if (db == null) {
      return false;
    }
    try (Connection conn = db.open()) {
      if (!gmRolesTableExists(conn)) {
        return false;
      }
      String sql =
          "SELECT COUNT(*) FROM p9_gm_roles "
              + "WHERE LOWER(account)=LOWER(?) AND role IN ('SUPER_ADMIN','GM_OPERATOR')";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, normalizedAccount);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() && rs.getInt(1) > 0;
        }
      }
    } catch (SQLException ex) {
      log.warn("[L002-Watch] GM role lookup failed-closed account={} error={}",
          normalizedAccount, ex.getMessage());
      return false;
    }
  }

  private static boolean gmRolesTableExists(Connection conn) throws SQLException {
    String sql = "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_gm_roles'";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() && rs.getInt(1) > 0;
    }
  }

  private static boolean constantTimeEquals(String expected, String supplied) {
    if (expected == null || supplied == null) {
      return false;
    }
    return MessageDigest.isEqual(
        expected.getBytes(StandardCharsets.UTF_8),
        supplied.getBytes(StandardCharsets.UTF_8));
  }

  private static boolean isSameSession(Session a, Session b) {
    return a == b || sessionKey(a).equals(sessionKey(b));
  }

  private static String buildRoomKey(String hostKey, StageRoom room) {
    return hostKey + "#" + System.identityHashCode(room);
  }

  private static String sessionKey(Session session) {
    if (session.id() != null && !session.id().isBlank()) {
      return session.id();
    }
    return "char:" + session.characterId();
  }
}
