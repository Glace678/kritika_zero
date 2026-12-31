// 【模块职责】为组队小游戏 0x63BE/0x7391/0xB86D 提供前置抗刷防火墙、只读查房与 SecureRandom 权威掷骰。
// 【上游入口与下游输出】PartyMiniGameService 收包入口调用 guardPacket；拦截结果零写锁返回，放行后输出权威 matchId 与点数。
// 【线程模型与不变量】基于 ConcurrentHashMap 与单角色限流桶线程安全；拒包与无房查房严禁开启 SQLite 写事务，严禁透传客户端自报点数。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整动作白名单、冷却阈值或查房路径后运行 L007MiniGameAntiCheatTest 与 server-source/build.py。
package org.jfzr.expansion.l007;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.random.RandomGenerator;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.PacketReader;
import org.jfzr.pvp.PartyMiniGameService;

public final class L007ActionAntiCheatShield {
  public static final int OP_ACTION = PartyMiniGameService.OP_ACTION;
  public static final int OP_GOAL_EVENT_STAGE = PartyMiniGameService.OP_GOAL_EVENT_STAGE;
  public static final int OP_END_EVENT_STAGE = PartyMiniGameService.OP_END_EVENT_STAGE;

  public static final int ACTION_ROLL_DICE = 0;
  public static final int ACTION_CONFIRM = 1;
  public static final Set<Integer> VALID_ACTION_CODES = Set.of(ACTION_ROLL_DICE, ACTION_CONFIRM);
  public static final Set<Integer> GUARDED_OPCODES = Set.of(
      OP_ACTION, OP_GOAL_EVENT_STAGE, OP_END_EVENT_STAGE);

  public static final long DEFAULT_MIN_ACTION_INTERVAL_MS = 400L;
  public static final long DEFAULT_WINDOW_MS = 10_000L;
  public static final int DEFAULT_WINDOW_MAX_REQUESTS = 10;
  public static final int DEFAULT_MAX_RATE_BUCKETS = 16_384;
  public static final long DEFAULT_BUCKET_IDLE_TTL_MS = 10L * 60L * 1000L;

  public enum RejectReason {
    NONE,
    INVALID_CHARACTER,
    UNSUPPORTED_OPCODE,
    INVALID_PAYLOAD_LENGTH,
    INVALID_ACTION_CODE,
    INVALID_PAYLOAD_VALUE,
    ACTION_COOLDOWN,
    RATE_LIMIT_EXCEEDED,
    NO_ACTIVE_MATCH
  }

  public record ShieldDecision(
      boolean allowed,
      RejectReason reason,
      long matchId,
      int authoritativeDice,
      String detail) {

    public static ShieldDecision allow(long matchId, int dice) {
      return new ShieldDecision(true, RejectReason.NONE, matchId, dice, "");
    }

    public static ShieldDecision reject(RejectReason reason, String detail) {
      return new ShieldDecision(false, reason, 0L, 0, detail == null ? "" : detail);
    }
  }

  private static final class CharacterRateBucket {
    long lastActionMs = Long.MIN_VALUE;
    volatile long lastAccessMs = Long.MIN_VALUE;
    final Deque<Long> windowTimestamps = new ArrayDeque<>();
  }

  private static final L007ActionAntiCheatShield DEFAULT_INSTANCE = new L007ActionAntiCheatShield();

  private final RandomGenerator diceRng;
  private final long minActionIntervalMs;
  private final long windowMs;
  private final int windowMaxRequests;
  private final int maxRateBuckets;
  private final long bucketIdleTtlMs;
  private final Object evictionLock = new Object();
  private final AtomicLong lastSweepMs = new AtomicLong(Long.MIN_VALUE);
  private final ConcurrentHashMap<Integer, Long> activeMatchIndex = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, CharacterRateBucket> rateBuckets =
      new ConcurrentHashMap<>();

  public L007ActionAntiCheatShield() {
    this(new SecureRandom(), DEFAULT_MIN_ACTION_INTERVAL_MS,
        DEFAULT_WINDOW_MS, DEFAULT_WINDOW_MAX_REQUESTS,
        DEFAULT_MAX_RATE_BUCKETS, DEFAULT_BUCKET_IDLE_TTL_MS);
  }

  public L007ActionAntiCheatShield(
      RandomGenerator diceRng,
      long minActionIntervalMs,
      long windowMs,
      int windowMaxRequests) {
    this(diceRng, minActionIntervalMs, windowMs, windowMaxRequests,
        DEFAULT_MAX_RATE_BUCKETS, DEFAULT_BUCKET_IDLE_TTL_MS);
  }

  public L007ActionAntiCheatShield(
      RandomGenerator diceRng,
      long minActionIntervalMs,
      long windowMs,
      int windowMaxRequests,
      int maxRateBuckets,
      long bucketIdleTtlMs) {
    this.diceRng = diceRng == null ? new SecureRandom() : diceRng;
    this.minActionIntervalMs = Math.max(0L, minActionIntervalMs);
    this.windowMs = Math.max(1L, windowMs);
    this.windowMaxRequests = Math.max(1, windowMaxRequests);
    this.maxRateBuckets = Math.max(1, maxRateBuckets);
    this.bucketIdleTtlMs = Math.max(1L, bucketIdleTtlMs);
  }

  public int rateBucketSize() {
    return rateBuckets.size();
  }

  public static L007ActionAntiCheatShield shared() {
    return DEFAULT_INSTANCE;
  }

  public void registerActiveMatch(int characterId, long matchId) {
    if (characterId > 0 && matchId > 0L) {
      activeMatchIndex.put(characterId, matchId);
    }
  }

  public void unregisterActiveMatch(int characterId) {
    if (characterId > 0) {
      activeMatchIndex.remove(characterId);
    }
  }

  public void clearMatchIndex(long matchId) {
    if (matchId <= 0L) {
      return;
    }
    activeMatchIndex.entrySet().removeIf(entry -> entry.getValue() == matchId);
  }

  public void resetCharacterState(int characterId) {
    if (characterId > 0) {
      activeMatchIndex.remove(characterId);
      rateBuckets.remove(characterId);
    }
  }

  public int rollAuthoritativeDice() {
    return 1 + diceRng.nextInt(6);
  }

  public ShieldDecision guardPacket(
      P12WaveStateDao dao, int characterId, int opcode, byte[] body, long nowMillis) {
    if (characterId <= 0) {
      return ShieldDecision.reject(RejectReason.INVALID_CHARACTER, "characterId=" + characterId);
    }
    if (!GUARDED_OPCODES.contains(opcode)) {
      return ShieldDecision.reject(RejectReason.UNSUPPORTED_OPCODE, "opcode=" + opcode);
    }
    ShieldDecision payloadCheck = validatePayload(opcode, body);
    if (!payloadCheck.allowed()) {
      return payloadCheck;
    }
    ShieldDecision rateCheck = checkRateLimit(characterId, opcode, nowMillis);
    if (!rateCheck.allowed()) {
      return rateCheck;
    }
    long matchId = resolveActiveMatchReadOnly(dao, characterId);
    if (matchId <= 0L) {
      return ShieldDecision.reject(
          RejectReason.NO_ACTIVE_MATCH, "No active match for characterId=" + characterId);
    }
    int dice = opcode == OP_ACTION ? rollAuthoritativeDice() : 0;
    return ShieldDecision.allow(matchId, dice);
  }

  public ShieldDecision validatePayload(int opcode, byte[] body) {
    if (opcode == OP_ACTION) {
      return validateActionPayload(body);
    }
    if (opcode == OP_GOAL_EVENT_STAGE) {
      return validateGoalPayload(body);
    }
    if (opcode == OP_END_EVENT_STAGE) {
      return validateEndStagePayload(body);
    }
    return ShieldDecision.reject(RejectReason.UNSUPPORTED_OPCODE, "opcode=" + opcode);
  }

  private ShieldDecision validateActionPayload(byte[] body) {
    if (body == null || body.length == 0) {
      return ShieldDecision.allow(0L, 0);
    }
    if (body.length != 4) {
      return ShieldDecision.reject(
          RejectReason.INVALID_PAYLOAD_LENGTH, "Action payload len=" + body.length);
    }
    int actionCode = (int) new PacketReader(body).u32();
    if (actionCode < 0 || !VALID_ACTION_CODES.contains(actionCode)) {
      return ShieldDecision.reject(
          RejectReason.INVALID_ACTION_CODE, "Invalid actionCode=" + actionCode);
    }
    return ShieldDecision.allow(0L, 0);
  }

  private ShieldDecision validateGoalPayload(byte[] body) {
    if (body == null || body.length == 0) {
      return ShieldDecision.allow(0L, 0);
    }
    if (body.length != 4) {
      return ShieldDecision.reject(
          RejectReason.INVALID_PAYLOAD_LENGTH, "Goal payload len=" + body.length);
    }
    float reportedLap = Float.intBitsToFloat((int) new PacketReader(body).u32());
    if (!Float.isFinite(reportedLap) || reportedLap < 0.0f) {
      return ShieldDecision.reject(
          RejectReason.INVALID_PAYLOAD_VALUE, "Invalid lap value=" + reportedLap);
    }
    return ShieldDecision.allow(0L, 0);
  }

  private ShieldDecision validateEndStagePayload(byte[] body) {
    if (body == null || body.length == 0) {
      return ShieldDecision.allow(0L, 0);
    }
    if (body.length != 1) {
      return ShieldDecision.reject(
          RejectReason.INVALID_PAYLOAD_LENGTH, "EndStage payload len=" + body.length);
    }
    int rawFlag = new PacketReader(body).u8();
    if (rawFlag > 1) {
      return ShieldDecision.reject(
          RejectReason.INVALID_PAYLOAD_VALUE, "Invalid end flag=" + rawFlag);
    }
    return ShieldDecision.allow(0L, 0);
  }

  private ShieldDecision checkRateLimit(int characterId, int opcode, long nowMillis) {
    maybeSweepExpiredBuckets(nowMillis);
    if (!rateBuckets.containsKey(characterId) && rateBuckets.size() >= maxRateBuckets) {
      enforceBucketCapacity(nowMillis);
    }
    CharacterRateBucket bucket = rateBuckets.computeIfAbsent(
        characterId, ignored -> new CharacterRateBucket());
    synchronized (bucket) {
      bucket.lastAccessMs = nowMillis;
      if (GUARDED_OPCODES.contains(opcode) && bucket.lastActionMs != Long.MIN_VALUE) {
        long elapsed = nowMillis - bucket.lastActionMs;
        if (elapsed < minActionIntervalMs) {
          return ShieldDecision.reject(
              RejectReason.ACTION_COOLDOWN, "elapsedMs=" + elapsed);
        }
      }
      long windowStart = nowMillis - windowMs;
      while (!bucket.windowTimestamps.isEmpty()
          && bucket.windowTimestamps.peekFirst() <= windowStart) {
        bucket.windowTimestamps.pollFirst();
      }
      if (bucket.windowTimestamps.size() >= windowMaxRequests) {
        return ShieldDecision.reject(
            RejectReason.RATE_LIMIT_EXCEEDED, "windowCount=" + bucket.windowTimestamps.size());
      }
      bucket.windowTimestamps.addLast(nowMillis);
      if (GUARDED_OPCODES.contains(opcode)) {
        bucket.lastActionMs = nowMillis;
      }
      return ShieldDecision.allow(0L, 0);
    }
  }

  private void maybeSweepExpiredBuckets(long nowMillis) {
    long prev = lastSweepMs.get();
    long interval = Math.min(bucketIdleTtlMs, 60_000L);
    if (prev != Long.MIN_VALUE && nowMillis - prev < interval) {
      return;
    }
    if (lastSweepMs.compareAndSet(prev, nowMillis)) {
      evictExpiredBuckets(nowMillis);
    }
  }

  private void enforceBucketCapacity(long nowMillis) {
    synchronized (evictionLock) {
      if (rateBuckets.size() < maxRateBuckets) {
        return;
      }
      evictExpiredBuckets(nowMillis);
      if (rateBuckets.size() < maxRateBuckets) {
        return;
      }
      int evictBatch = Math.max(1, maxRateBuckets / 16);
      int targetSize = Math.max(0, maxRateBuckets - evictBatch);
      evictOldestBuckets(targetSize);
    }
  }

  private void evictExpiredBuckets(long nowMillis) {
    rateBuckets.entrySet().removeIf(entry -> {
      long lastAccess = entry.getValue().lastAccessMs;
      return lastAccess != Long.MIN_VALUE && nowMillis - lastAccess >= bucketIdleTtlMs;
    });
  }

  private void evictOldestBuckets(int targetSize) {
    List<Map.Entry<Integer, Long>> snapshot = new ArrayList<>(rateBuckets.size());
    for (Map.Entry<Integer, CharacterRateBucket> entry : rateBuckets.entrySet()) {
      snapshot.add(Map.entry(entry.getKey(), entry.getValue().lastAccessMs));
    }
    snapshot.sort(Comparator.comparingLong(Map.Entry::getValue));
    for (Map.Entry<Integer, Long> victim : snapshot) {
      if (rateBuckets.size() <= targetSize) {
        break;
      }
      rateBuckets.remove(victim.getKey());
    }
  }

  public long resolveActiveMatchReadOnly(P12WaveStateDao dao, int characterId) {
    if (characterId <= 0 || dao == null) {
      return 0L;
    }
    Long cached = activeMatchIndex.get(characterId);
    if (cached != null && cached > 0L) {
      long verified = dao.runRead(conn -> verifyOrRefreshActiveMatch(conn, characterId, cached));
      syncActiveMatchCache(characterId, cached, verified);
      return verified;
    }
    long matchId = dao.runRead(conn -> queryActiveMatchId(conn, characterId));
    if (matchId > 0L) {
      activeMatchIndex.put(characterId, matchId);
    }
    return matchId;
  }

  private void syncActiveMatchCache(int characterId, long cachedMatchId, long verifiedMatchId) {
    if (verifiedMatchId == cachedMatchId) {
      return;
    }
    if (verifiedMatchId > 0L) {
      activeMatchIndex.put(characterId, verifiedMatchId);
      return;
    }
    activeMatchIndex.remove(characterId, cachedMatchId);
  }

  private static long verifyOrRefreshActiveMatch(
      Connection conn, int characterId, long cachedMatchId) throws SQLException {
    if (isMatchPlayingForCharacter(conn, cachedMatchId, characterId)) {
      return cachedMatchId;
    }
    return queryActiveMatchId(conn, characterId);
  }

  private static boolean isMatchPlayingForCharacter(
      Connection conn, long matchId, int characterId) throws SQLException {
    if (!hasTable(conn, "minigame_match") || !hasTable(conn, "minigame_player")) {
      return false;
    }
    String sql = "SELECT 1 FROM minigame_match m JOIN minigame_player p "
        + "ON p.match_id=m.match_id WHERE m.match_id=? AND p.character_id=? "
        + "AND m.state='PLAYING' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long queryActiveMatchId(Connection conn, int characterId) throws SQLException {
    if (!hasTable(conn, "minigame_match") || !hasTable(conn, "minigame_player")) {
      return 0L;
    }
    String sql = "SELECT m.match_id FROM minigame_match m JOIN minigame_player p "
        + "ON p.match_id=m.match_id WHERE p.character_id=? AND m.state='PLAYING' "
        + "ORDER BY m.match_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
