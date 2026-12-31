// 【模块职责】提供 L071 PvP 邀请列表（0x43D7）的房间鉴权、2 秒频控、角色昵称脱敏与 64 人/48 KiB 批量查询守卫胶囊。
// 【上游入口与下游输出】供 PvpPacketHandler（OP_INVITE_PLAYER_LIST）与 PvpMatchViews.listInvitablePlayers 接入，输出脱敏候选人列表与线协议负载。
// 【线程模型与不变量】基于 ConcurrentHashMap 实现线程安全频控与昵称缓存；永不回退 Session.account()，单次返回 <= 64 人且总负载 <= 48 KiB。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更鉴权、字节估算或批量 SQL 后运行 python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L071_PvpInviteListFuzzTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;

/**
 * Plug-and-play guard capsule for {@code OP_INVITE_PLAYER_LIST (0x43D7)}.
 *
 * <p>Enforces active PvP room host/member authorization, per-character 2-second query throttling,
 * strict character nickname resolution without ever falling back to {@link Session#account()}, hard
 * caps of 64 candidates / 48 KiB wire payload, and single {@code IN (...)} batch rating lookup.
 */
public final class L071_PvpInviteListGuard {
  public static final long DEFAULT_MIN_QUERY_INTERVAL_MS = 2_000L;
  public static final int DEFAULT_MAX_CANDIDATES = 64;
  public static final int DEFAULT_MAX_PAYLOAD_BYTES = 48 * 1024;
  public static final int RESPONSE_OVERHEAD_BYTES = 32;
  public static final int INVITE_PLAYER_TYPE16 = OpcodeHash.hash16("Apple::Pvp::InvitePlayerInfo");
  public static final int CODE_OK = 0;
  public static final int CODE_UNAUTHORIZED = 1;
  public static final int CODE_RATE_LIMITED = 429;

  private static final int ENTRY_FIXED_WIRE_BYTES = 18;
  private static final int SQL_IN_BATCH_LIMIT = 256;

  public enum RoomAccessPolicy {
    HOST_ONLY,
    ACTIVE_MEMBER
  }

  public enum DecisionStatus {
    ALLOWED,
    INVALID_REQUEST,
    NO_ACTIVE_ROOM,
    NOT_ROOM_HOST,
    RATE_LIMITED
  }

  public record SafeInviteCandidate(int characterId, String playerName, int rating, int grade) {}

  public record InviteListResult(
      DecisionStatus status,
      int resultCode,
      List<SafeInviteCandidate> candidates,
      int payloadBytes,
      String reason) {
    public boolean allowed() {
      return status == DecisionStatus.ALLOWED;
    }

    static InviteListResult denied(DecisionStatus status, int code, String reason) {
      return new InviteListResult(status, code, List.of(), 0, reason);
    }
  }

  private record NamedCandidate(int characterId, String playerName) {}

  private final ConcurrentHashMap<Integer, Long> lastQueryAtMs = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, String> characterNameCache = new ConcurrentHashMap<>();
  private final long minQueryIntervalMs;
  private final int maxCandidates;
  private final int maxPayloadBytes;
  private final RoomAccessPolicy defaultPolicy;
  private final LongSupplier clockMs;

  public L071_PvpInviteListGuard() {
    this(
        DEFAULT_MIN_QUERY_INTERVAL_MS,
        DEFAULT_MAX_CANDIDATES,
        DEFAULT_MAX_PAYLOAD_BYTES,
        RoomAccessPolicy.HOST_ONLY,
        System::currentTimeMillis);
  }

  public L071_PvpInviteListGuard(
      long minQueryIntervalMs,
      int maxCandidates,
      int maxPayloadBytes,
      RoomAccessPolicy defaultPolicy,
      LongSupplier clockMs) {
    if (minQueryIntervalMs <= 0L) {
      throw new IllegalArgumentException("minQueryIntervalMs must be positive");
    }
    if (maxCandidates <= 0) {
      throw new IllegalArgumentException("maxCandidates must be positive");
    }
    if (maxPayloadBytes <= RESPONSE_OVERHEAD_BYTES) {
      throw new IllegalArgumentException("maxPayloadBytes must exceed response overhead");
    }
    this.minQueryIntervalMs = minQueryIntervalMs;
    this.maxCandidates = maxCandidates;
    this.maxPayloadBytes = maxPayloadBytes;
    this.defaultPolicy = Objects.requireNonNull(defaultPolicy, "defaultPolicy");
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
  }

  /** Registers a verified character nickname in the in-memory lookup cache. */
  public void registerCharacterName(int characterId, String characterName) {
    if (characterId <= 0 || characterName == null || characterName.isBlank()) {
      return;
    }
    characterNameCache.put(characterId, characterName);
  }

  /** Removes a character nickname entry from the in-memory lookup cache. */
  public void unregisterCharacterName(int characterId) {
    characterNameCache.remove(characterId);
  }

  /** Clears all cached character nicknames. */
  public void clearCharacterNameCache() {
    characterNameCache.clear();
  }

  /** Clears the per-character rate-limit timestamp. */
  public void clearRateLimit(int characterId) {
    lastQueryAtMs.remove(characterId);
  }

  /** Resets all per-character rate-limit state. */
  public void resetRateLimits() {
    lastQueryAtMs.clear();
  }

  /** Atomically checks and updates the 2-second minimum query interval for a character. */
  public boolean tryAcquireRateLimit(int characterId) {
    if (characterId <= 0) {
      return false;
    }
    long nowMs = clockMs.getAsLong();
    AtomicBoolean allowed = new AtomicBoolean(false);
    lastQueryAtMs.compute(
        characterId,
        (ignored, previousMs) -> {
          if (previousMs != null && nowMs - previousMs < minQueryIntervalMs) {
            return previousMs;
          }
          allowed.set(true);
          return nowMs;
        });
    return allowed.get();
  }

  /** Lists invitable players using the guard's configured default room access policy. */
  public InviteListResult listSafeInvitablePlayers(
      P12WaveStateDao dao, int requesterId, Collection<Session> onlineSessions) {
    return listSafeInvitablePlayers(dao, requesterId, onlineSessions, defaultPolicy);
  }

  /** Lists invitable players with room auth, rate limit, nickname sanitization, and hard caps. */
  public InviteListResult listSafeInvitablePlayers(
      P12WaveStateDao dao,
      int requesterId,
      Collection<Session> onlineSessions,
      RoomAccessPolicy policy) {
    if (dao == null || requesterId <= 0 || policy == null) {
      return InviteListResult.denied(
          DecisionStatus.INVALID_REQUEST, CODE_UNAUTHORIZED, "INVALID_REQUEST");
    }
    try (Connection conn = dao.database().open()) {
      DecisionStatus auth = authorizeRoomAccess(conn, requesterId, policy);
      if (auth != DecisionStatus.ALLOWED) {
        return InviteListResult.denied(auth, CODE_UNAUTHORIZED, auth.name());
      }
      if (!tryAcquireRateLimit(requesterId)) {
        return InviteListResult.denied(
            DecisionStatus.RATE_LIMITED, CODE_RATE_LIMITED, "RATE_LIMITED");
      }
      return buildGuardedCandidateList(conn, requesterId, onlineSessions);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to build guarded PvP invite list", failure);
    }
  }

  /** Verifies that {@code requesterId} is the host or active member of a non-settled PvP room. */
  public static DecisionStatus authorizeRoomAccess(
      Connection conn, int requesterId, RoomAccessPolicy policy) throws SQLException {
    if (conn == null || requesterId <= 0 || policy == null) {
      return DecisionStatus.INVALID_REQUEST;
    }
    if (!hasTable(conn, "pvp_room") || !hasTable(conn, "pvp_room_member")) {
      return DecisionStatus.NO_ACTIVE_ROOM;
    }
    String sql =
        "SELECT r.host_id FROM pvp_room r "
            + "JOIN pvp_room_member m ON m.room_serial=r.room_serial "
            + "WHERE m.character_id=? AND r.state<>'SETTLED' ORDER BY r.room_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, requesterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return DecisionStatus.NO_ACTIVE_ROOM;
        }
        int hostId = rs.getInt(1);
        if (policy == RoomAccessPolicy.HOST_ONLY && hostId != requesterId) {
          return DecisionStatus.NOT_ROOM_HOST;
        }
        return DecisionStatus.ALLOWED;
      }
    }
  }

  /** Batch-loads character nicknames from {@code game_character.name} using chunked {@code IN}. */
  public static Map<Integer, String> batchReadCharacterNames(
      Connection conn, Collection<Integer> characterIds) throws SQLException {
    if (conn == null || characterIds == null || characterIds.isEmpty()) {
      return Map.of();
    }
    if (!hasTable(conn, "game_character")) {
      return Map.of();
    }
    List<Integer> ids = new ArrayList<>(characterIds);
    Map<Integer, String> names = new HashMap<>(ids.size() * 2);
    for (int start = 0; start < ids.size(); start += SQL_IN_BATCH_LIMIT) {
      List<Integer> chunk = ids.subList(start, Math.min(ids.size(), start + SQL_IN_BATCH_LIMIT));
      readCharacterNameChunk(conn, chunk, names);
    }
    return names;
  }

  /** Batch-loads PvP ratings in a single {@code IN (...)} query for up to 256 characters. */
  public static Map<Integer, Integer> batchReadRatings(
      Connection conn, int seasonId, Collection<Integer> characterIds) throws SQLException {
    if (conn == null || characterIds == null || characterIds.isEmpty()) {
      return Map.of();
    }
    if (!hasTable(conn, "pvp_player_rating")) {
      return Map.of();
    }
    List<Integer> ids = new ArrayList<>(characterIds);
    Map<Integer, Integer> ratings = new HashMap<>(ids.size() * 2);
    for (int start = 0; start < ids.size(); start += SQL_IN_BATCH_LIMIT) {
      List<Integer> chunk = ids.subList(start, Math.min(ids.size(), start + SQL_IN_BATCH_LIMIT));
      readRatingChunk(conn, seasonId, chunk, ratings);
    }
    return ratings;
  }

  /** Computes the exact wire byte footprint of one {@code Apple::Pvp::InvitePlayerInfo} item. */
  public static int estimateCandidateWireBytes(String playerName) {
    if (playerName == null || playerName.isBlank()) {
      return Integer.MAX_VALUE;
    }
    return ENTRY_FIXED_WIRE_BYTES + ((playerName.length() + 1) * 2);
  }

  /** Encodes sanitized candidates into the exact {@code PlayerList} array container payload. */
  public static ContainerPayload encodeInvitePlayerList(List<SafeInviteCandidate> candidates) {
    if (candidates == null || candidates.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), INVITE_PLAYER_TYPE16);
    }
    List<byte[]> items = new ArrayList<>(candidates.size());
    for (SafeInviteCandidate candidate : candidates) {
      PacketWriter writer = new PacketWriter();
      writer.u32(candidate.characterId());
      writer.bytes(RoleListBuilder.wstr(candidate.playerName()));
      writer.u32(candidate.rating());
      writer.u32(candidate.grade());
      items.add(writer.toByteArray());
    }
    return ContainerPayload.arrayOf(items, INVITE_PLAYER_TYPE16);
  }

  private InviteListResult buildGuardedCandidateList(
      Connection conn, int requesterId, Collection<Session> onlineSessions) throws SQLException {
    if (onlineSessions == null || onlineSessions.isEmpty()) {
      return new InviteListResult(
          DecisionStatus.ALLOWED, CODE_OK, List.of(), RESPONSE_OVERHEAD_BYTES, "OK");
    }
    Set<Integer> busyChars = loadBusyRoomCharacters(conn);
    List<Integer> eligibleIds = collectEligibleCharacterIds(requesterId, onlineSessions, busyChars);
    if (eligibleIds.isEmpty()) {
      return new InviteListResult(
          DecisionStatus.ALLOWED, CODE_OK, List.of(), RESPONSE_OVERHEAD_BYTES, "OK");
    }
    Map<Integer, String> resolvedNames = resolveCharacterNames(conn, eligibleIds);
    List<NamedCandidate> selected = new ArrayList<>(Math.min(maxCandidates, eligibleIds.size()));
    int payloadBytes = selectBoundedCandidates(eligibleIds, resolvedNames, selected);
    if (selected.isEmpty()) {
      return new InviteListResult(
          DecisionStatus.ALLOWED, CODE_OK, List.of(), RESPONSE_OVERHEAD_BYTES, "OK");
    }
    List<SafeInviteCandidate> candidates = attachRatingsInBatch(conn, selected);
    return new InviteListResult(DecisionStatus.ALLOWED, CODE_OK, candidates, payloadBytes, "OK");
  }

  private List<Integer> collectEligibleCharacterIds(
      int requesterId, Collection<Session> onlineSessions, Set<Integer> busyChars) {
    List<Integer> eligible = new ArrayList<>();
    Set<Integer> seen = new HashSet<>();
    for (Session session : onlineSessions) {
      if (session == null || session.isRevoked()) {
        continue;
      }
      int cid = session.characterId();
      if (cid <= 0 || cid == requesterId || busyChars.contains(cid) || !seen.add(cid)) {
        continue;
      }
      eligible.add(cid);
    }
    return eligible;
  }

  private Map<Integer, String> resolveCharacterNames(Connection conn, List<Integer> eligibleIds)
      throws SQLException {
    Map<Integer, String> resolved = new LinkedHashMap<>(eligibleIds.size() * 2);
    List<Integer> missingIds = new ArrayList<>();
    for (int cid : eligibleIds) {
      String cached = characterNameCache.get(cid);
      if (cached != null && !cached.isBlank()) {
        resolved.put(cid, cached);
      } else {
        missingIds.add(cid);
      }
    }
    if (!missingIds.isEmpty()) {
      Map<Integer, String> dbNames = batchReadCharacterNames(conn, missingIds);
      resolved.putAll(dbNames);
    }
    return resolved;
  }

  private int selectBoundedCandidates(
      List<Integer> eligibleIds,
      Map<Integer, String> resolvedNames,
      List<NamedCandidate> outSelected) {
    int usedBytes = RESPONSE_OVERHEAD_BYTES;
    int maxSingleEntry = maxPayloadBytes - RESPONSE_OVERHEAD_BYTES;
    for (int cid : eligibleIds) {
      if (outSelected.size() >= maxCandidates) {
        break;
      }
      String nickname = resolvedNames.get(cid);
      if (nickname == null || nickname.isBlank()) {
        continue;
      }
      int entryBytes = estimateCandidateWireBytes(nickname);
      if (entryBytes > maxSingleEntry) {
        continue;
      }
      if (usedBytes + entryBytes > maxPayloadBytes) {
        break;
      }
      outSelected.add(new NamedCandidate(cid, nickname));
      usedBytes += entryBytes;
    }
    return usedBytes;
  }

  private List<SafeInviteCandidate> attachRatingsInBatch(
      Connection conn, List<NamedCandidate> selected) throws SQLException {
    List<Integer> selectedIds = new ArrayList<>(selected.size());
    for (NamedCandidate candidate : selected) {
      selectedIds.add(candidate.characterId());
    }
    int seasonId = readActiveSeasonId(conn);
    Map<Integer, Integer> ratings = batchReadRatings(conn, seasonId, selectedIds);
    List<SafeInviteCandidate> result = new ArrayList<>(selected.size());
    for (NamedCandidate candidate : selected) {
      int rating = ratings.getOrDefault(candidate.characterId(), 0);
      int grade = rating > 0 ? PvpMatchService.gradeForRating(rating) : 0;
      result.add(new SafeInviteCandidate(candidate.characterId(), candidate.playerName(), rating, grade));
    }
    return List.copyOf(result);
  }

  private static Set<Integer> loadBusyRoomCharacters(Connection conn) throws SQLException {
    Set<Integer> busy = new HashSet<>();
    if (!hasTable(conn, "pvp_room") || !hasTable(conn, "pvp_room_member")) {
      return busy;
    }
    String sql =
        "SELECT DISTINCT m.character_id FROM pvp_room_member m "
            + "JOIN pvp_room r ON r.room_serial=m.room_serial WHERE r.state<>'SETTLED'";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        busy.add(rs.getInt(1));
      }
    }
    return busy;
  }

  private static void readCharacterNameChunk(
      Connection conn, List<Integer> chunk, Map<Integer, String> outNames) throws SQLException {
    String sql = "SELECT id, name FROM game_character WHERE id IN (" + placeholders(chunk.size()) + ")";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < chunk.size(); i++) {
        ps.setInt(i + 1, chunk.get(i));
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String name = rs.getString(2);
          if (name != null && !name.isBlank()) {
            outNames.put(rs.getInt(1), name);
          }
        }
      }
    }
  }

  private static void readRatingChunk(
      Connection conn, int seasonId, List<Integer> chunk, Map<Integer, Integer> outRatings)
      throws SQLException {
    String sql =
        "SELECT character_id, rating FROM pvp_player_rating "
            + "WHERE season_id=? AND character_id IN ("
            + placeholders(chunk.size())
            + ")";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      for (int i = 0; i < chunk.size(); i++) {
        ps.setInt(i + 2, chunk.get(i));
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          outRatings.put(rs.getInt(1), Math.max(0, rs.getInt(2)));
        }
      }
    }
  }

  private static int readActiveSeasonId(Connection conn) throws SQLException {
    if (!hasTable(conn, "pvp_season_state")) {
      return PvpMatchService.DEFAULT_SEASON_ID;
    }
    boolean hasActive = hasColumn(conn, "pvp_season_state", "is_active");
    String sql =
        hasActive
            ? "SELECT COALESCE((SELECT season_id FROM pvp_season_state WHERE is_active=1 "
                + "ORDER BY season_id DESC LIMIT 1), "
                + "(SELECT MAX(season_id) FROM pvp_season_state), ?)"
            : "SELECT COALESCE((SELECT MAX(season_id) FROM pvp_season_state), ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, PvpMatchService.DEFAULT_SEASON_ID);
      try (ResultSet rs = ps.executeQuery()) {
        int id = rs.next() ? rs.getInt(1) : PvpMatchService.DEFAULT_SEASON_ID;
        return id > 0 ? id : PvpMatchService.DEFAULT_SEASON_ID;
      }
    }
  }

  private static String placeholders(int count) {
    StringBuilder sb = new StringBuilder(count * 2 - 1);
    for (int i = 0; i < count; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append('?');
    }
    return sb.toString();
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(" + tableName + ")");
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
