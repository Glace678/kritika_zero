// 【模块职责】提供 L071 组队 4 入口前置鉴权、按角色与操作隔离的有界滑动窗限流及在线角色名 O(1) 内存索引防线胶囊。
// 【上游入口与下游输出】供 PartyRuntimeService.invite、PartyDirectoryOps 与角色登录/改名/登出钩子零侵入接线。
// 【线程模型与不变量】基于 ConcurrentHashMap 与桶级同步锁保证线程安全；名称长度、索引容量与限流桶数均有硬上限。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整状态码或限流策略后须运行 L071_PartyDbScanAmplificationTest 验证零放大。

package org.jfzr.redteam.guards;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import org.jfzr.party.PartyModels;

/**
 * L071 组队鉴权前置、滑动窗口限流与在线角色名 O(1) 内存索引防线胶囊。
 *
 * <p>用于在执行任何目标名解析或全服在线会话扫描前阻断未入队/非队长越权请求，并通过有界内存索引
 * {@code ConcurrentHashMap<String, Integer>} 将按名查找的数据库查询放大倍数从 O(N_online) 降至 0。
 */
public final class L071_PartyLookupAmplificationGuard {
  public static final int DEFAULT_MAX_REQUESTS_PER_WINDOW = 10;
  public static final long DEFAULT_WINDOW_MS = 10_000L;
  public static final int DEFAULT_MAX_NAME_LENGTH = 64;
  public static final int DEFAULT_MAX_INDEXED_NAMES = 65_536;
  public static final int DEFAULT_MAX_RATE_LIMIT_BUCKETS = 8_192;
  private static final int EVICT_CHECK_INTERVAL = 256;

  public static final int CODE_OK = 0;
  public static final int CODE_NOT_IN_PARTY = 1;
  public static final int CODE_TARGET_OFFLINE = 2;
  public static final int CODE_LEADER_ONLY = 3;
  public static final int CODE_ALREADY_IN_PARTY = 5;
  public static final int CODE_INVALID_TARGET = 6;
  public static final int CODE_RATE_LIMITED = 429;

  /** 受保护的 4 个组队 C2S 上行操作类型。 */
  public enum PartyLookupOp {
    INVITE(PartyModels.OP_C2S_INVITE),
    REQUEST_JOIN(PartyModels.OP_C2S_REQUEST_JOIN_PARTY),
    ACCEPT_JOIN(PartyModels.OP_C2S_ACCEPT_JOIN_PARTY),
    LIST_PLAYERS_FOR_INVITE(PartyModels.OP_C2S_REQUEST_PLAYER_LIST_FOR_INVITE);

    private final int opcode;

    PartyLookupOp(int opcode) {
      this.opcode = opcode;
    }

    public int opcode() {
      return opcode;
    }

    public static PartyLookupOp fromOpcode(int opcode) {
      return switch (opcode) {
        case PartyModels.OP_C2S_INVITE -> INVITE;
        case PartyModels.OP_C2S_REQUEST_JOIN_PARTY -> REQUEST_JOIN;
        case PartyModels.OP_C2S_ACCEPT_JOIN_PARTY -> ACCEPT_JOIN;
        case PartyModels.OP_C2S_REQUEST_PLAYER_LIST_FOR_INVITE -> LIST_PLAYERS_FOR_INVITE;
        default -> null;
      };
    }
  }

  /** 前置门禁拒绝原因。 */
  public enum RejectReason {
    NONE,
    UNSUPPORTED_OPCODE,
    INVALID_SENDER,
    NOT_IN_PARTY,
    NOT_LEADER,
    ALREADY_IN_PARTY,
    RATE_LIMITED,
    INVALID_TARGET_NAME,
    TARGET_OFFLINE
  }

  /** 前置门禁检查结论，包含放行标志、拒绝原因、协议状态码与 O(1) 命中的目标角色 ID。 */
  public record GateDecision(
      boolean allowed, RejectReason reason, int statusCode, int resolvedTargetCharId) {
    public static GateDecision allow(int resolvedTargetCharId) {
      return new GateDecision(true, RejectReason.NONE, CODE_OK, resolvedTargetCharId);
    }

    public static GateDecision deny(RejectReason reason, int statusCode) {
      return new GateDecision(false, reason, statusCode, -1);
    }
  }

  private record RateLimitKey(int characterId, PartyLookupOp op) {}

  private static final class SlidingWindowBucket {
    private final Deque<Long> timestamps = new ArrayDeque<>();
    private volatile long lastAccessMs;

    SlidingWindowBucket(long nowMs) {
      this.lastAccessMs = nowMs;
    }

    synchronized boolean tryAcquire(long nowMs, long windowMs, int maxRequests) {
      evictExpiredLocked(nowMs - windowMs);
      this.lastAccessMs = nowMs;
      if (timestamps.size() >= maxRequests) {
        return false;
      }
      timestamps.addLast(nowMs);
      return true;
    }

    synchronized boolean isExpired(long cutoffMs) {
      evictExpiredLocked(cutoffMs);
      return timestamps.isEmpty() && lastAccessMs <= cutoffMs;
    }

    long lastAccessMs() {
      return lastAccessMs;
    }

    private void evictExpiredLocked(long cutoffMs) {
      while (!timestamps.isEmpty() && timestamps.peekFirst() <= cutoffMs) {
        timestamps.removeFirst();
      }
    }
  }

  private final ConcurrentHashMap<String, Integer> nameToCharId = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, String> charIdToName = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<RateLimitKey, SlidingWindowBucket> rateLimitBuckets =
      new ConcurrentHashMap<>();
  private final AtomicInteger rateCheckCounter = new AtomicInteger();

  private final int maxRequestsPerWindow;
  private final long windowMs;
  private final int maxNameLength;
  private final int maxIndexedNames;
  private final int maxRateLimitBuckets;
  private final LongSupplier clockMs;

  public L071_PartyLookupAmplificationGuard() {
    this(
        DEFAULT_MAX_REQUESTS_PER_WINDOW,
        DEFAULT_WINDOW_MS,
        DEFAULT_MAX_NAME_LENGTH,
        DEFAULT_MAX_INDEXED_NAMES,
        DEFAULT_MAX_RATE_LIMIT_BUCKETS,
        System::currentTimeMillis);
  }

  public L071_PartyLookupAmplificationGuard(
      int maxRequestsPerWindow,
      long windowMs,
      int maxNameLength,
      int maxIndexedNames,
      int maxRateLimitBuckets,
      LongSupplier clockMs) {
    if (maxRequestsPerWindow <= 0 || windowMs <= 0L) {
      throw new IllegalArgumentException("maxRequestsPerWindow and windowMs must be positive");
    }
    if (maxNameLength <= 0 || maxIndexedNames <= 0 || maxRateLimitBuckets <= 0) {
      throw new IllegalArgumentException("capacity bounds must be positive");
    }
    this.maxRequestsPerWindow = maxRequestsPerWindow;
    this.windowMs = windowMs;
    this.maxNameLength = maxNameLength;
    this.maxIndexedNames = maxIndexedNames;
    this.maxRateLimitBuckets = maxRateLimitBuckets;
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
  }

  /** 角色登录进入游戏服时注册在线角色名 -> characterId 的 O(1) 内存映射。 */
  public boolean registerOnline(int characterId, String characterName) {
    if (characterId <= 0) {
      return false;
    }
    String normalized = normalizeName(characterName);
    if (normalized == null) {
      return false;
    }
    boolean alreadyIndexed = charIdToName.containsKey(characterId);
    if (!alreadyIndexed && nameToCharId.size() >= maxIndexedNames) {
      return false;
    }
    String previousName = charIdToName.put(characterId, normalized);
    if (previousName != null && !previousName.equals(normalized)) {
      nameToCharId.remove(previousName, characterId);
    }
    Integer displacedCharId = nameToCharId.put(normalized, characterId);
    if (displacedCharId != null && displacedCharId.intValue() != characterId) {
      charIdToName.remove(displacedCharId, normalized);
    }
    return true;
  }

  /** 角色改名成功后更新内存索引，原子移除旧名映射并写入新名。 */
  public boolean renameOnline(int characterId, String oldName, String newName) {
    if (characterId <= 0) {
      return false;
    }
    String normalizedNew = normalizeName(newName);
    if (normalizedNew == null) {
      return false;
    }
    String normalizedOld = normalizeName(oldName);
    if (normalizedOld != null) {
      nameToCharId.remove(normalizedOld, characterId);
    }
    return registerOnline(characterId, newName);
  }

  /** 角色断线或返回选角时移除在线角色名索引，并清理该角色的限流桶。 */
  public void unregisterOnline(int characterId) {
    if (characterId <= 0) {
      return;
    }
    String removedName = charIdToName.remove(characterId);
    if (removedName != null) {
      nameToCharId.remove(removedName, characterId);
    }
    clearRateLimits(characterId);
  }

  /** 按角色 ID 与预期角色名精确注销索引（防止旧连接清理误删已重登的新映射）。 */
  public void unregisterOnline(int characterId, String expectedName) {
    if (characterId <= 0) {
      return;
    }
    String normalized = normalizeName(expectedName);
    if (normalized == null) {
      unregisterOnline(characterId);
      return;
    }
    if (nameToCharId.remove(normalized, characterId)) {
      charIdToName.remove(characterId, normalized);
    }
    clearRateLimits(characterId);
  }

  /** O(1) 解析在线角色名对应的 characterId；超长或非法名称直接返回 null（0 次 DB 查询）。 */
  public Integer resolveOnlineCharacterId(String characterName) {
    String normalized = normalizeName(characterName);
    if (normalized == null) {
      return null;
    }
    return nameToCharId.get(normalized);
  }

  /** 统一 4-opcode 前置门禁入口：先鉴权、再按 (characterId, op) 限流、最后 O(1) 内存名查找。 */
  public GateDecision checkGate(
      int opcode, int senderCharId, boolean inParty, boolean isLeader, String targetName) {
    PartyLookupOp op = PartyLookupOp.fromOpcode(opcode);
    if (op == null) {
      return GateDecision.deny(RejectReason.UNSUPPORTED_OPCODE, CODE_INVALID_TARGET);
    }
    return checkGate(op, senderCharId, inParty, isLeader, targetName);
  }

  /** 类型安全的统一前置门禁入口。 */
  public GateDecision checkGate(
      PartyLookupOp op, int senderCharId, boolean inParty, boolean isLeader, String targetName) {
    if (op == null) {
      return GateDecision.deny(RejectReason.UNSUPPORTED_OPCODE, CODE_INVALID_TARGET);
    }
    if (senderCharId <= 0) {
      return GateDecision.deny(RejectReason.INVALID_SENDER, CODE_NOT_IN_PARTY);
    }
    return switch (op) {
      case INVITE -> checkInvite(senderCharId, inParty, isLeader, targetName);
      case REQUEST_JOIN -> checkRequestJoin(senderCharId, inParty, targetName);
      case ACCEPT_JOIN -> checkAcceptJoin(senderCharId, inParty, isLeader, targetName, true);
      case LIST_PLAYERS_FOR_INVITE -> checkListPlayersForInvite(senderCharId, inParty, isLeader);
    };
  }

  /** OP_C2S_INVITE (0x327F) 前置门禁：须在队且为队长 -> 限流 -> O(1) 内存名查找。 */
  public GateDecision checkInvite(
      int senderCharId, boolean inParty, boolean isLeader, String inviteeName) {
    GateDecision authz = requireLeader(senderCharId, inParty, isLeader);
    if (authz != null) {
      return authz;
    }
    if (!allowRate(senderCharId, PartyLookupOp.INVITE)) {
      return GateDecision.deny(RejectReason.RATE_LIMITED, CODE_RATE_LIMITED);
    }
    return resolveTargetByName(inviteeName);
  }

  /** OP_C2S_REQUEST_JOIN_PARTY (0x6FCB) 前置门禁：未入队校验 -> 限流 -> O(1) 内存名查找。 */
  public GateDecision checkRequestJoin(
      int senderCharId, boolean inParty, String targetLeaderName) {
    if (senderCharId <= 0) {
      return GateDecision.deny(RejectReason.INVALID_SENDER, CODE_NOT_IN_PARTY);
    }
    if (inParty) {
      return GateDecision.deny(RejectReason.ALREADY_IN_PARTY, CODE_ALREADY_IN_PARTY);
    }
    if (!allowRate(senderCharId, PartyLookupOp.REQUEST_JOIN)) {
      return GateDecision.deny(RejectReason.RATE_LIMITED, CODE_RATE_LIMITED);
    }
    return resolveTargetByName(targetLeaderName);
  }

  /** OP_C2S_ACCEPT_JOIN_PARTY (0x77D2) 前置门禁：须在队且为队长 -> 限流 -> 按需 O(1) 内存名查找。 */
  public GateDecision checkAcceptJoin(
      int senderCharId, boolean inParty, boolean isLeader, String requesterName, boolean accepted) {
    GateDecision authz = requireLeader(senderCharId, inParty, isLeader);
    if (authz != null) {
      return authz;
    }
    if (!allowRate(senderCharId, PartyLookupOp.ACCEPT_JOIN)) {
      return GateDecision.deny(RejectReason.RATE_LIMITED, CODE_RATE_LIMITED);
    }
    if (!accepted) {
      return GateDecision.allow(-1);
    }
    return resolveTargetByName(requesterName);
  }

  /** OP_C2S_REQUEST_PLAYER_LIST_FOR_INVITE (0x8192) 前置门禁：须在队且为队长 -> 限流。 */
  public GateDecision checkListPlayersForInvite(
      int senderCharId, boolean inParty, boolean isLeader) {
    GateDecision authz = requireLeader(senderCharId, inParty, isLeader);
    if (authz != null) {
      return authz;
    }
    if (!allowRate(senderCharId, PartyLookupOp.LIST_PLAYERS_FOR_INVITE)) {
      return GateDecision.deny(RejectReason.RATE_LIMITED, CODE_RATE_LIMITED);
    }
    return GateDecision.allow(-1);
  }

  /** 清理指定角色在所有操作上的滑动窗限流桶。 */
  public void clearRateLimits(int characterId) {
    if (characterId <= 0) {
      return;
    }
    for (PartyLookupOp op : PartyLookupOp.values()) {
      rateLimitBuckets.remove(new RateLimitKey(characterId, op));
    }
  }

  /** 主动淘汰所有已过期的限流桶，返回被清理的桶数。 */
  public int evictExpiredBuckets() {
    return evictExpiredBucketsAt(clockMs.getAsLong());
  }

  public int indexedNameCount() {
    return nameToCharId.size();
  }

  public int activeRateBucketCount() {
    return rateLimitBuckets.size();
  }

  private GateDecision requireLeader(int senderCharId, boolean inParty, boolean isLeader) {
    if (senderCharId <= 0) {
      return GateDecision.deny(RejectReason.INVALID_SENDER, CODE_NOT_IN_PARTY);
    }
    if (!inParty) {
      return GateDecision.deny(RejectReason.NOT_IN_PARTY, CODE_NOT_IN_PARTY);
    }
    if (!isLeader) {
      return GateDecision.deny(RejectReason.NOT_LEADER, CODE_LEADER_ONLY);
    }
    return null;
  }

  private GateDecision resolveTargetByName(String rawName) {
    String normalized = normalizeName(rawName);
    if (normalized == null) {
      return GateDecision.deny(RejectReason.INVALID_TARGET_NAME, CODE_INVALID_TARGET);
    }
    Integer targetCharId = nameToCharId.get(normalized);
    if (targetCharId == null || targetCharId <= 0) {
      return GateDecision.deny(RejectReason.TARGET_OFFLINE, CODE_TARGET_OFFLINE);
    }
    return GateDecision.allow(targetCharId);
  }

  private boolean allowRate(int senderCharId, PartyLookupOp op) {
    long nowMs = clockMs.getAsLong();
    if ((rateCheckCounter.incrementAndGet() & (EVICT_CHECK_INTERVAL - 1)) == 0) {
      evictExpiredBucketsAt(nowMs);
    }
    RateLimitKey key = new RateLimitKey(senderCharId, op);
    SlidingWindowBucket bucket = rateLimitBuckets.get(key);
    if (bucket == null) {
      ensureBucketCapacity(nowMs);
      bucket = rateLimitBuckets.computeIfAbsent(key, ignored -> new SlidingWindowBucket(nowMs));
    }
    return bucket.tryAcquire(nowMs, windowMs, maxRequestsPerWindow);
  }

  private void ensureBucketCapacity(long nowMs) {
    if (rateLimitBuckets.size() < maxRateLimitBuckets) {
      return;
    }
    evictExpiredBucketsAt(nowMs);
    if (rateLimitBuckets.size() < maxRateLimitBuckets) {
      return;
    }
    evictOldestBucket();
  }

  private int evictExpiredBucketsAt(long nowMs) {
    long cutoffMs = nowMs - windowMs;
    int removed = 0;
    for (Map.Entry<RateLimitKey, SlidingWindowBucket> entry : rateLimitBuckets.entrySet()) {
      if (entry.getValue().isExpired(cutoffMs)
          && rateLimitBuckets.remove(entry.getKey(), entry.getValue())) {
        removed++;
      }
    }
    return removed;
  }

  private void evictOldestBucket() {
    RateLimitKey oldestKey = null;
    SlidingWindowBucket oldestBucket = null;
    long oldestTs = Long.MAX_VALUE;
    for (Map.Entry<RateLimitKey, SlidingWindowBucket> entry : rateLimitBuckets.entrySet()) {
      long ts = entry.getValue().lastAccessMs();
      if (ts < oldestTs) {
        oldestTs = ts;
        oldestKey = entry.getKey();
        oldestBucket = entry.getValue();
      }
    }
    if (oldestKey != null) {
      rateLimitBuckets.remove(oldestKey, oldestBucket);
    }
  }

  private String normalizeName(String rawName) {
    if (rawName == null || rawName.length() > maxNameLength) {
      return null;
    }
    String trimmed = rawName.trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    return trimmed.toLowerCase(Locale.ROOT);
  }
}
