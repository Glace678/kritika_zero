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
import java.util.Deque;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
    final Deque<Long> windowTimestamps = new ArrayDeque<>();
  }

  private static final L007ActionAntiCheatShield DEFAULT_INSTANCE = new L007ActionAntiCheatShield();

  private final RandomGenerator diceRng;
  private final long minActionIntervalMs;
  private final long windowMs;
  private final int windowMaxRequests;
  private final ConcurrentHashMap<Integer, Long> activeMatchIndex = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, CharacterRateBucket> rateBuckets =
      new ConcurrentHashMap<>();

  public L007ActionAntiCheatShield() {
    this(new SecureRandom(), DEFAULT_MIN_ACTION_INTERVAL_MS,
        DEFAULT_WINDOW_MS, DEFAULT_WINDOW_MAX_REQUESTS);
  }

  public L007ActionAntiCheatShield(
      RandomGenerator diceRng,
      long minActionIntervalMs,
      long windowMs,
      int windowMaxRequests) {
    this.diceRng = diceRng == null ? new SecureRandom() : diceRng;
    this.minActionIntervalMs = Math.max(0L, minActionIntervalMs);
    this.windowMs = Math.max(1L, windowMs);
    this.windowMaxRequests = Math.max(1, windowMaxRequests);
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
    CharacterRateBucket bucket = rateBuckets.computeIfAbsent(
        characterId, ignored -> new CharacterRateBucket());
    synchronized (bucket) {
      if (opcode == OP_ACTION && bucket.lastActionMs != Long.MIN_VALUE) {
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
      if (opcode == OP_ACTION) {
        bucket.lastActionMs = nowMillis;
      }
      return ShieldDecision.allow(0L, 0);
    }
  }

  public long resolveActiveMatchReadOnly(P12WaveStateDao dao, int characterId) {
    if (characterId <= 0) {
      return 0L;
    }
    Long cached = activeMatchIndex.get(characterId);
    if (cached != null && cached > 0L) {
      return cached;
    }
    if (dao == null) {
      return 0L;
    }
    long matchId = dao.runRead(conn -> queryActiveMatchId(conn, characterId));
    if (matchId > 0L) {
      activeMatchIndex.put(characterId, matchId);
    }
    return matchId;
  }

  private static long queryActiveMatchId(Connection conn, int characterId) throws SQLException {
    if (!hasTable(conn, "minigame_match") || !hasTable(conn, "minigame_player")) {
      return 0L;
    }
    String sql = "SELECT m.match_id FROM minigame_match m JOIN minigame_player p "
        + "ON p.match_id=m.match_id WHERE p.character_id=? AND m.state<>'ENDED' "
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
