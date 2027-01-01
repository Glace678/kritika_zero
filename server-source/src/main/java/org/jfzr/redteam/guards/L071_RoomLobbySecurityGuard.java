// 【模块职责】提供房间大厅房主纪元令牌吊销、队伍桥接建房状态核验与在线目标/发送者频控防线胶囊。
// 【上游入口与下游输出】供 RoomInviteLobbyService、PartyState.bridgeCreateRoom 与 SessionGatewayRouter.detachCharacterRuntime 1 行接线调用。
// 【线程模型与不变量】单把短锁保护全部有界 LRU 状态表并定期驱逐过期项；在线谓词在锁外求值，绝不发生内存泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或状态迁移后须运行 server-source/build.py 与 L071_RoomLobbySecurityTest。

package org.jfzr.redteam.guards;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.IntPredicate;
import org.jfzr.feature.room.RoomInviteLobbyService;

/**
 * L071 房间大厅令牌吊销与邀请池零冲突防线胶囊。
 *
 * <p>封装三项核心防护：
 * 1. 房主纪元（leaderEpoch）令牌签发与核验：移交或离房换主时递增纪元并吊销旧令牌；
 * 2. 队伍桥接建房严格状态门禁：仅 CREATED 状态且房码非空时允许绑定；
 * 3. 签发邀请前置在线核验与有界单发送者速率限制，阻断离线幽灵邀请耗尽全局邀请池。
 */
public final class L071_RoomLobbySecurityGuard {
  public static final int DEFAULT_MAX_TRACKED_ROOMS = 4096;
  public static final int DEFAULT_MAX_TRACKED_TOKENS = 4096;
  public static final int DEFAULT_MAX_TRACKED_SENDERS = 4096;
  public static final int DEFAULT_MAX_INVITES_PER_SENDER_WINDOW = 8;
  public static final long DEFAULT_SENDER_WINDOW_NS = Duration.ofSeconds(30).toNanos();
  public static final long DEFAULT_INVITE_TTL_NS = RoomInviteLobbyService.INVITE_TTL_NS;
  public static final long DEFAULT_ROOM_TTL_NS = RoomInviteLobbyService.TTL;

  public static final String STATUS_OK = "OK";
  public static final String STATUS_INVALID = "INVALID";
  public static final String STATUS_INVALID_INVITE = "INVALID_INVITE";
  public static final String STATUS_TARGET_OFFLINE = "TARGET_OFFLINE";
  public static final String STATUS_RATE_LIMITED = "RATE_LIMITED";

  private static final int EVICT_INTERVAL_OPS = 256;
  private static final L071_RoomLobbySecurityGuard DEFAULT = new L071_RoomLobbySecurityGuard();

  public record Decision(boolean allowed, String reason) {
    public static Decision allow() {
      return new Decision(true, STATUS_OK);
    }

    public static Decision deny(String reason) {
      return new Decision(false, reason);
    }
  }

  private static final class RoomEpochState {
    long epoch;
    int leaderCharId;
    long lastTouchedNs;

    RoomEpochState(long epoch, int leaderCharId, long lastTouchedNs) {
      this.epoch = epoch;
      this.leaderCharId = leaderCharId;
      this.lastTouchedNs = lastTouchedNs;
    }
  }

  private record TokenMeta(
      String token,
      String roomCode,
      long leaderEpoch,
      int issuerCharId,
      int targetCharId,
      long expiresAtNs) {}

  private final int maxTrackedRooms;
  private final int maxTrackedTokens;
  private final int maxTrackedSenders;
  private final int maxInvitesPerSenderWindow;
  private final long senderWindowNs;
  private final long inviteTtlNs;
  private final long roomTtlNs;

  private final Object lock = new Object();
  private final LinkedHashMap<String, RoomEpochState> roomEpochs;
  private final LinkedHashMap<String, TokenMeta> trackedTokens;
  private final LinkedHashMap<Integer, Deque<Long>> senderWindows;
  private int opsSinceEvict;

  public L071_RoomLobbySecurityGuard() {
    this(
        DEFAULT_MAX_TRACKED_ROOMS,
        DEFAULT_MAX_TRACKED_TOKENS,
        DEFAULT_MAX_TRACKED_SENDERS,
        DEFAULT_MAX_INVITES_PER_SENDER_WINDOW,
        DEFAULT_SENDER_WINDOW_NS,
        DEFAULT_INVITE_TTL_NS,
        DEFAULT_ROOM_TTL_NS);
  }

  public L071_RoomLobbySecurityGuard(
      int maxTrackedRooms,
      int maxTrackedTokens,
      int maxTrackedSenders,
      int maxInvitesPerSenderWindow,
      long senderWindowNs,
      long inviteTtlNs,
      long roomTtlNs) {
    this.maxTrackedRooms = Math.max(16, maxTrackedRooms);
    this.maxTrackedTokens = Math.max(16, maxTrackedTokens);
    this.maxTrackedSenders = Math.max(16, maxTrackedSenders);
    this.maxInvitesPerSenderWindow = Math.max(1, maxInvitesPerSenderWindow);
    this.senderWindowNs = Math.max(1L, senderWindowNs);
    this.inviteTtlNs = Math.max(1L, inviteTtlNs);
    this.roomTtlNs = Math.max(1L, roomTtlNs);
    this.roomEpochs = createBoundedLru(this.maxTrackedRooms);
    this.trackedTokens = createBoundedLru(this.maxTrackedTokens);
    this.senderWindows = createBoundedLru(this.maxTrackedSenders);
  }

  public static L071_RoomLobbySecurityGuard defaultGuard() {
    return DEFAULT;
  }

  /** 严格仅在建房返回 CREATED 且房码非空时允许绑定队伍房间码，防止 ALREADY_IN_ROOM 劫持旧聊天房。 */
  public static boolean shouldBindPartyRoomCode(String status, String code) {
    return "CREATED".equals(status) && code != null && !code.isBlank();
  }

  /** 便捷重载：直接依据 RoomInviteLobbyService.View 判断是否允许绑定队伍房间码。 */
  public static boolean shouldBindPartyRoomCode(RoomInviteLobbyService.View view) {
    return view != null && shouldBindPartyRoomCode(view.status(), view.code());
  }

  /** 建房成功时初始化房间房主纪元为 1，并清理该房码可能残留的旧令牌。 */
  public long onRoomCreated(String roomCode, int leaderCharId, long nowNs) {
    String key = normalizeCode(roomCode);
    if (key == null || leaderCharId <= 0) {
      return 0L;
    }
    synchronized (lock) {
      maybeEvictLocked(nowNs);
      purgeRoomTokensLocked(key);
      roomEpochs.put(key, new RoomEpochState(1L, leaderCharId, nowNs));
      return 1L;
    }
  }

  /** 房主主动移交时递增纪元并吊销旧房主签发的全部未核销邀请令牌。 */
  public long onLeaderTransferred(String roomCode, int newLeaderCharId, long nowNs) {
    return onLeaderChanged(roomCode, newLeaderCharId, nowNs);
  }

  /** 房主离房时若房间仍有继任者则递增纪元吊销旧令牌；若房间已空则彻底清理房间与令牌。 */
  public long onLeaderLeft(String roomCode, int newLeaderCharId, long nowNs) {
    if (newLeaderCharId <= 0) {
      onRoomClosed(roomCode);
      return 0L;
    }
    return onLeaderChanged(roomCode, newLeaderCharId, nowNs);
  }

  /** 房主变更时递增房间纪元并立即吊销该房间已签发的所有邀请令牌。 */
  public long onLeaderChanged(String roomCode, int newLeaderCharId, long nowNs) {
    String key = normalizeCode(roomCode);
    if (key == null || newLeaderCharId <= 0) {
      return 0L;
    }
    synchronized (lock) {
      maybeEvictLocked(nowNs);
      RoomEpochState state = roomEpochs.get(key);
      long nextEpoch = (state == null) ? 2L : state.epoch + 1L;
      roomEpochs.put(key, new RoomEpochState(nextEpoch, newLeaderCharId, nowNs));
      purgeRoomTokensLocked(key);
      return nextEpoch;
    }
  }

  /** 房间销毁或超时回收时清理纪元状态与关联令牌。 */
  public void onRoomClosed(String roomCode) {
    String key = normalizeCode(roomCode);
    if (key == null) {
      return;
    }
    synchronized (lock) {
      roomEpochs.remove(key);
      purgeRoomTokensLocked(key);
    }
  }

  /** 查询房间当前房主纪元；未跟踪或已过期返回 0。 */
  public long currentLeaderEpoch(String roomCode, long nowNs) {
    String key = normalizeCode(roomCode);
    if (key == null) {
      return 0L;
    }
    synchronized (lock) {
      RoomEpochState state = roomEpochs.get(key);
      if (state == null || nowNs - state.lastTouchedNs >= roomTtlNs) {
        return 0L;
      }
      return state.epoch;
    }
  }

  /** 记录房主在当前纪元下签发的邀请令牌。 */
  public long recordIssuedToken(
      String roomCode, String token, int issuerCharId, int targetCharId, long nowNs) {
    String key = normalizeCode(roomCode);
    if (key == null || token == null || token.isBlank() || issuerCharId <= 0 || targetCharId <= 0) {
      return 0L;
    }
    synchronized (lock) {
      maybeEvictLocked(nowNs);
      RoomEpochState state = roomEpochs.get(key);
      if (state == null || nowNs - state.lastTouchedNs >= roomTtlNs) {
        state = new RoomEpochState(1L, issuerCharId, nowNs);
        roomEpochs.put(key, state);
      } else {
        state.lastTouchedNs = nowNs;
      }
      TokenMeta meta =
          new TokenMeta(token, key, state.epoch, issuerCharId, targetCharId, nowNs + inviteTtlNs);
      trackedTokens.put(token, meta);
      return state.epoch;
    }
  }

  /** 核验邀请令牌是否属于当前有效房主纪元、未过期且匹配目标角色；失效统一返回 INVALID_INVITE。 */
  public Decision verifyInviteToken(String roomCode, String token, int joinerCharId, long nowNs) {
    if (token == null || token.isBlank() || joinerCharId <= 0) {
      return Decision.deny(STATUS_INVALID_INVITE);
    }
    String expectedRoom = normalizeCode(roomCode);
    synchronized (lock) {
      maybeEvictLocked(nowNs);
      return verifyTokenLocked(expectedRoom, token, joinerCharId, nowNs);
    }
  }

  /** 核验并一次性消费邀请令牌；核验通过后立即移除防重放，失败返回 INVALID_INVITE。 */
  public Decision consumeInviteToken(String roomCode, String token, int joinerCharId, long nowNs) {
    if (token == null || token.isBlank() || joinerCharId <= 0) {
      return Decision.deny(STATUS_INVALID_INVITE);
    }
    String expectedRoom = normalizeCode(roomCode);
    synchronized (lock) {
      maybeEvictLocked(nowNs);
      Decision decision = verifyTokenLocked(expectedRoom, token, joinerCharId, nowNs);
      if (decision.allowed()) {
        trackedTokens.remove(token);
      }
      return decision;
    }
  }

  /** 校验签发邀请资格：目标必须在线且发送者未超过有界滑动窗速率限制。 */
  public boolean canIssueInvite(
      int actorCharId, int targetCharId, IntPredicate isOnline, long nowNs) {
    return evaluateIssueInvite(actorCharId, targetCharId, isOnline, nowNs).allowed();
  }

  /** 返回详细邀请签发决策（INVALID / TARGET_OFFLINE / RATE_LIMITED / OK）。 */
  public Decision evaluateIssueInvite(
      int actorCharId, int targetCharId, IntPredicate isOnline, long nowNs) {
    if (actorCharId <= 0 || targetCharId <= 0 || actorCharId == targetCharId) {
      return Decision.deny(STATUS_INVALID);
    }
    if (isOnline == null || !isOnline.test(targetCharId)) {
      return Decision.deny(STATUS_TARGET_OFFLINE);
    }
    synchronized (lock) {
      maybeEvictLocked(nowNs);
      Deque<Long> window = senderWindows.computeIfAbsent(actorCharId, ignored -> new ArrayDeque<>());
      pruneSenderWindow(window, nowNs);
      if (window.size() >= maxInvitesPerSenderWindow) {
        return Decision.deny(STATUS_RATE_LIMITED);
      }
      window.addLast(nowNs);
      return Decision.allow();
    }
  }

  /** 角色断线或退角时清理其发送者限流窗口，并触发大厅离房以释放房间与邀请池配额。 */
  public RoomInviteLobbyService.View onCharacterDisconnected(
      RoomInviteLobbyService service, int charId, long nowNs) {
    if (charId <= 0) {
      return null;
    }
    clearSenderWindow(charId);
    if (service == null) {
      return null;
    }
    return service.act(charId, "/room leave", stage -> true, nowNs);
  }

  public void clearSenderWindow(int actorCharId) {
    synchronized (lock) {
      senderWindows.remove(actorCharId);
    }
  }

  public int trackedRoomCount() {
    synchronized (lock) {
      return roomEpochs.size();
    }
  }

  public int trackedTokenCount() {
    synchronized (lock) {
      return trackedTokens.size();
    }
  }

  public int trackedSenderCount() {
    synchronized (lock) {
      return senderWindows.size();
    }
  }

  public void clear() {
    synchronized (lock) {
      roomEpochs.clear();
      trackedTokens.clear();
      senderWindows.clear();
      opsSinceEvict = 0;
    }
  }

  private Decision verifyTokenLocked(
      String expectedRoom, String token, int joinerCharId, long nowNs) {
    TokenMeta meta = trackedTokens.get(token);
    if (meta == null) {
      return Decision.deny(STATUS_INVALID_INVITE);
    }
    if (nowNs - meta.expiresAtNs() >= 0L) {
      trackedTokens.remove(token);
      return Decision.deny(STATUS_INVALID_INVITE);
    }
    if (expectedRoom != null && !expectedRoom.equals(meta.roomCode())) {
      return Decision.deny(STATUS_INVALID_INVITE);
    }
    if (meta.targetCharId() != joinerCharId) {
      return Decision.deny(STATUS_INVALID_INVITE);
    }
    RoomEpochState state = roomEpochs.get(meta.roomCode());
    if (state == null || nowNs - state.lastTouchedNs >= roomTtlNs) {
      trackedTokens.remove(token);
      return Decision.deny(STATUS_INVALID_INVITE);
    }
    if (state.epoch != meta.leaderEpoch()) {
      trackedTokens.remove(token);
      return Decision.deny(STATUS_INVALID_INVITE);
    }
    return Decision.allow();
  }

  private void purgeRoomTokensLocked(String roomCode) {
    trackedTokens.values().removeIf(meta -> roomCode.equals(meta.roomCode()));
  }

  private void maybeEvictLocked(long nowNs) {
    opsSinceEvict++;
    if (opsSinceEvict < EVICT_INTERVAL_OPS) {
      return;
    }
    opsSinceEvict = 0;
    evictExpiredStateLocked(nowNs);
  }

  private void evictExpiredStateLocked(long nowNs) {
    roomEpochs.entrySet().removeIf(e -> nowNs - e.getValue().lastTouchedNs >= roomTtlNs);
    trackedTokens.entrySet().removeIf(e -> isTokenStaleLocked(e.getValue(), nowNs));
    Iterator<Map.Entry<Integer, Deque<Long>>> it = senderWindows.entrySet().iterator();
    while (it.hasNext()) {
      Deque<Long> window = it.next().getValue();
      pruneSenderWindow(window, nowNs);
      if (window.isEmpty()) {
        it.remove();
      }
    }
  }

  private boolean isTokenStaleLocked(TokenMeta meta, long nowNs) {
    if (nowNs - meta.expiresAtNs() >= 0L) {
      return true;
    }
    RoomEpochState state = roomEpochs.get(meta.roomCode());
    return state == null || state.epoch != meta.leaderEpoch();
  }

  private void pruneSenderWindow(Deque<Long> window, long nowNs) {
    while (!window.isEmpty()) {
      long head = window.peekFirst();
      if (nowNs - head >= senderWindowNs || nowNs - head < 0L) {
        window.pollFirst();
      } else {
        break;
      }
    }
  }

  private static String normalizeCode(String roomCode) {
    if (roomCode == null) {
      return null;
    }
    String trimmed = roomCode.trim();
    return trimmed.isEmpty() ? null : trimmed.toUpperCase(Locale.ROOT);
  }

  private static <K, V> LinkedHashMap<K, V> createBoundedLru(int maxEntries) {
    return new LinkedHashMap<>(64, 0.75f, true) {
      @Override
      protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
        return size() > maxEntries;
      }
    };
  }
}
