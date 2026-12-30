// 【模块职责】独立防御胶囊：拦截团本斩杀期/有贡献成员踢人、2人团零投票直踢与伪造超时阈值抢奖。
// 【上游入口与下游输出】供 RaidInstanceService.handleKickMember 与 handleRemoveTimeoutMembers 维护窗口单行接线调用，读写既有 raid_* 表。
// 【线程模型与不变量】无状态工具类；所有写操作走 P12WaveStateDao.runAtomic 单事务；超时下限强制锁死 >= 180_000L ms。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 及 org.jfzr.redteam.race.WorldBossRaidRewardRaceTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RaidInstanceService;

/**
 * L085 团本斩杀期踢人与超时防抢奖防御胶囊。
 *
 * <p>封装三道独立防线：
 * 1) 斩杀/最终阶段与有伤害贡献成员踢人锁定 + 参与者贡献不可变快照；
 * 2) 禁止 2 人团在 {@code IN_PROGRESS} 阶段走零投票直接物理删除队友；
 * 3) {@code OP_REMOVE_TIMEOUT} 队长鉴权与服务端 {@code 180_000L} ms 断线宽限期下限锁死。
 */
public final class L085_RaidKillWindowKickGuard {
  public static final long MIN_DISCONNECT_GRACE_MS = RaidInstanceService.DEFAULT_DISCONNECT_GRACE_MS;

  public static final String REASON_ALLOWED = "allowed";
  public static final String REASON_KILL_WINDOW_LOCKED = "kick_locked_during_kill_window";
  public static final String REASON_CONTRIBUTOR_PROTECTED = "kick_blocked_for_contributor";
  public static final String REASON_TWO_MEMBER_DIRECT_KICK_BLOCKED = "two_member_direct_kick_blocked";
  public static final String REASON_INVALID_STATE = "invalid_raid_state";
  public static final String REASON_NOT_MEMBER = "target_not_member";
  public static final String REASON_CANNOT_KICK_LEADER = "cannot_kick_leader";
  public static final String REASON_NOT_LEADER = "leader_only_in_recruiting";
  public static final String REASON_VOTE_IN_PROGRESS = "kick_vote_in_progress";
  public static final String REASON_INVALID_PARAMS = "invalid_kick_params";

  /** 参与者有效贡献的不可变快照。 */
  public record ContributorSnapshot(int raidSerial, List<Integer> contributorIds, long capturedAtMs) {
    public ContributorSnapshot {
      contributorIds = contributorIds == null ? List.of() : List.copyOf(contributorIds);
    }
  }

  /** 团本核心状态投影，避免跨包依赖 package-private 的 RaidInstanceStore.RaidDetail。 */
  public record RaidState(
      int raidSerial, int leaderId, String state, int currentPhase, int maxPhases) {}

  /** 踢人守卫判定结果。 */
  public record KickDecision(boolean allowed, String reason) {
    public static KickDecision allow() {
      return new KickDecision(true, REASON_ALLOWED);
    }

    public static KickDecision deny(String reason) {
      return new KickDecision(false, reason);
    }
  }

  private L085_RaidKillWindowKickGuard() {}

  /** 捕获当前团本所有已产生伤害贡献成员的不可变快照。 */
  public static ContributorSnapshot captureContributors(Connection conn, int raidSerial)
      throws SQLException {
    List<Integer> ids = loadContributingMemberIds(conn, raidSerial);
    return new ContributorSnapshot(raidSerial, ids, System.currentTimeMillis());
  }

  /** 合并不可变贡献快照与当前存活贡献者，防止临门一脚踢人导致主力奖励份额归零。 */
  public static List<Integer> resolveProtectedContributors(
      Connection conn, int raidSerial, ContributorSnapshot snapshot) throws SQLException {
    Set<Integer> merged = new TreeSet<>();
    if (snapshot != null && snapshot.raidSerial() == raidSerial) {
      merged.addAll(snapshot.contributorIds());
    }
    merged.addAll(loadContributingMemberIds(conn, raidSerial));
    return List.copyOf(merged);
  }

  /** 防线 ①：判定团本 IN_PROGRESS 阶段目标成员是否允许被踢出（斩杀窗口与有贡献成员锁定）。 */
  public static KickDecision canKickInProgress(
      Connection conn, int raidSerial, int targetId, RaidState detail) throws SQLException {
    if (detail == null || !"IN_PROGRESS".equals(detail.state())) {
      return KickDecision.deny(REASON_INVALID_STATE);
    }
    if (isKillWindow(detail)) {
      return KickDecision.deny(REASON_KILL_WINDOW_LOCKED);
    }
    if (hasMemberDamageContribution(conn, raidSerial, targetId)) {
      return KickDecision.deny(REASON_CONTRIBUTOR_PROTECTED);
    }
    return KickDecision.allow();
  }

  /** 防线 ②：评估 IN_PROGRESS 踢人请求，严禁 2 人团零投票直接物理删除队友。 */
  public static KickDecision evaluateInProgressKick(
      Connection conn, int raidSerial, int actorId, int targetId) throws SQLException {
    if (raidSerial <= 0 || actorId <= 0 || targetId <= 0 || actorId == targetId) {
      return KickDecision.deny(REASON_INVALID_PARAMS);
    }
    RaidState detail = loadRaidState(conn, raidSerial);
    if (detail == null || !"IN_PROGRESS".equals(detail.state())) {
      return KickDecision.deny(REASON_INVALID_STATE);
    }
    if (detail.leaderId() == targetId) {
      return KickDecision.deny(REASON_CANNOT_KICK_LEADER);
    }
    if (!isMember(conn, raidSerial, targetId)) {
      return KickDecision.deny(REASON_NOT_MEMBER);
    }
    if (countMembers(conn, raidSerial) <= 2) {
      return KickDecision.deny(REASON_TWO_MEMBER_DIRECT_KICK_BLOCKED);
    }
    return canKickInProgress(conn, raidSerial, targetId, detail);
  }

  /** 防线 ③：将客户端传入的断线超时阈值强制钳制至服务端下限 180_000L ms。 */
  public static long sanitizeTimeoutThresholdMs(long clientRequestedMs) {
    return Math.max(MIN_DISCONNECT_GRACE_MS, clientRequestedMs);
  }

  /** 完整封装的 OP_KICK_MEMBER (0x4701) 受保护入口：保留招募期队长踢人，封堵开战期直踢与斩杀踢人。 */
  public static KickDecision handleGuardedKickMember(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    int targetId = readTargetId(body);
    if (dao == null || overrides == null || actorId <= 0 || targetId <= 0 || targetId == actorId) {
      writeKickRejection(overrides, REASON_INVALID_PARAMS);
      return KickDecision.deny(REASON_INVALID_PARAMS);
    }
    KickDecision decision = dao.runAtomic(true, conn -> executeGuardedKickInTx(conn, actorId, targetId));
    if (decision.allowed()) {
      overrides.put("Result", 0);
      overrides.put("OidPlayer", (long) targetId);
      return decision;
    }
    writeKickRejection(overrides, decision.reason());
    return decision;
  }

  /** 完整封装的 OP_REMOVE_TIMEOUT (0xD9CF) 受保护入口：队长鉴权 + 180s 下限锁死 + 斩杀期贡献保护。 */
  public static void handleGuardedRemoveTimeout(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    if (dao == null || overrides == null || actorId <= 0) {
      writeTimeoutFailure(overrides);
      return;
    }
    long effectiveThresholdMs = parseAndSanitizeThreshold(body);
    int[] raidHolder = {0};
    List<Integer> removed = dao.runAtomic(true,
        conn -> executeGuardedRemoveTimeoutInTx(conn, actorId, effectiveThresholdMs, raidHolder));
    if (removed == null) {
      writeTimeoutFailure(overrides);
      return;
    }
    List<byte[]> encodedIds = new ArrayList<>(removed.size());
    for (int id : removed) {
      PacketWriter writer = new PacketWriter();
      writer.u64(id);
      encodedIds.add(writer.toByteArray());
    }
    overrides.put("Result", 0);
    overrides.put("RaidSerial", raidHolder[0]);
    overrides.put("TimeoutMembers", P12BinaryWireCodec.ContainerPayload.arrayOf(encodedIds, 0));
    overrides.put("RemovedCount", removed.size());
    overrides.put("EffectiveThresholdMs", effectiveThresholdMs);
  }

  private static KickDecision executeGuardedKickInTx(Connection conn, int actorId, int targetId)
      throws SQLException {
    if (!RaidInstanceService.hasRaidTable(conn)) {
      return KickDecision.deny(REASON_INVALID_STATE);
    }
    int active = findActiveRaid(conn, actorId);
    if (active <= 0) {
      return KickDecision.deny(REASON_INVALID_STATE);
    }
    RaidState detail = loadRaidState(conn, active);
    if (detail == null || detail.leaderId() == targetId || !isMember(conn, active, targetId)) {
      return KickDecision.deny(detail != null && detail.leaderId() == targetId
          ? REASON_CANNOT_KICK_LEADER : REASON_NOT_MEMBER);
    }
    if ("RECRUITING".equals(detail.state())) {
      if (detail.leaderId() != actorId) {
        return KickDecision.deny(REASON_NOT_LEADER);
      }
      deleteMember(conn, active, targetId);
      return KickDecision.allow();
    }
    return executeInProgressKickVoteInTx(conn, active, actorId, targetId);
  }

  private static KickDecision executeInProgressKickVoteInTx(
      Connection conn, int raidSerial, int actorId, int targetId) throws SQLException {
    KickDecision decision = evaluateInProgressKick(conn, raidSerial, actorId, targetId);
    if (!decision.allowed()) {
      return decision;
    }
    long now = System.currentTimeMillis();
    long existingExpiresAt = loadKickVoteExpiry(conn, raidSerial);
    if (existingExpiresAt > now) {
      return KickDecision.deny(REASON_VOTE_IN_PROGRESS);
    }
    if (existingExpiresAt > 0L) {
      deleteKickVote(conn, raidSerial);
    }
    upsertKickVote(conn, raidSerial, actorId, targetId, now, now + RaidInstanceService.KICK_VOTE_TTL_MS);
    return KickDecision.allow();
  }

  private static List<Integer> executeGuardedRemoveTimeoutInTx(
      Connection conn, int actorId, long effectiveThresholdMs, int[] raidHolder) throws SQLException {
    if (!RaidInstanceService.hasRaidTable(conn)) {
      return null;
    }
    int active = findActiveRaid(conn, actorId);
    if (active <= 0) {
      return null;
    }
    RaidState detail = loadRaidState(conn, active);
    if (detail == null || detail.leaderId() != actorId) {
      return null;
    }
    raidHolder[0] = active;
    long now = System.currentTimeMillis();
    long cutoffMs = effectiveThresholdMs >= now ? 0L : now - effectiveThresholdMs;
    List<Integer> candidates = loadTimedOutMemberIds(conn, active, cutoffMs);
    List<Integer> removed = new ArrayList<>();
    for (int memberId : candidates) {
      if (shouldProtectTimeoutMember(conn, active, memberId, detail)) {
        continue;
      }
      deleteMember(conn, active, memberId);
      removed.add(memberId);
    }
    return removed;
  }

  private static boolean shouldProtectTimeoutMember(
      Connection conn, int raidSerial, int memberId, RaidState detail) throws SQLException {
    if (memberId == detail.leaderId()) {
      return true;
    }
    if (!"IN_PROGRESS".equals(detail.state())) {
      return false;
    }
    return isKillWindow(detail) || hasMemberDamageContribution(conn, raidSerial, memberId);
  }

  private static boolean isKillWindow(RaidState detail) {
    return detail.maxPhases() > 0 && detail.currentPhase() >= detail.maxPhases();
  }

  private static long parseAndSanitizeThreshold(byte[] body) {
    long requested = MIN_DISCONNECT_GRACE_MS;
    if (body != null && body.length >= 8) {
      requested = new PacketReader(body).u64();
    } else if (body != null && body.length >= 4) {
      requested = new PacketReader(body).u32();
    }
    return sanitizeTimeoutThresholdMs(requested);
  }

  private static int readTargetId(byte[] body) {
    if (body == null || body.length < 4) {
      return 0;
    }
    PacketReader reader = new PacketReader(body);
    return body.length >= 8 ? (int) reader.u64() : (int) reader.u32();
  }

  private static void writeKickRejection(Map<String, Object> overrides, String reason) {
    if (overrides == null) {
      return;
    }
    overrides.put("Result", 1);
    overrides.put("OidPlayer", 0L);
    overrides.put("RejectReason", reason);
  }

  private static void writeTimeoutFailure(Map<String, Object> overrides) {
    if (overrides == null) {
      return;
    }
    overrides.put("Result", 1);
    overrides.put("RaidSerial", 0);
    overrides.put("RemovedCount", 0);
  }

  private static int findActiveRaid(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT r.raid_serial FROM raid_instance r "
        + "JOIN raid_member m ON m.raid_serial=r.raid_serial "
        + "WHERE m.character_id=? AND r.state NOT IN ('CLEARED','DISBANDED') "
        + "ORDER BY r.raid_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static RaidState loadRaidState(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT raid_serial, leader_id, state, current_phase, max_phases "
        + "FROM raid_instance WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new RaidState(rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getInt(4), rs.getInt(5));
      }
    }
  }

  private static boolean isMember(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    String sql = "SELECT 1 FROM raid_member WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int countMembers(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT COUNT(*) FROM raid_member WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static boolean hasMemberDamageContribution(
      Connection conn, int raidSerial, int characterId) throws SQLException {
    String sql = "SELECT damage_dealt FROM raid_member WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getLong(1) > 0L;
      }
    }
  }

  private static List<Integer> loadContributingMemberIds(Connection conn, int raidSerial)
      throws SQLException {
    if (!RaidInstanceService.hasRaidTable(conn)) {
      return List.of();
    }
    String sql = "SELECT character_id FROM raid_member "
        + "WHERE raid_serial=? AND damage_dealt > 0 AND member_state = 1 "
        + "ORDER BY character_id ASC";
    List<Integer> ids = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
  }

  private static List<Integer> loadTimedOutMemberIds(
      Connection conn, int raidSerial, long cutoffMs) throws SQLException {
    String sql = "SELECT character_id FROM raid_member "
        + "WHERE raid_serial=? AND is_delayed=1 AND logout_time_ms > 0 AND logout_time_ms <= ? "
        + "ORDER BY logout_time_ms ASC, character_id ASC";
    List<Integer> ids = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setLong(2, cutoffMs);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
  }

  private static void deleteMember(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  private static long loadKickVoteExpiry(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT expires_at FROM raid_kick_vote WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void deleteKickVote(Connection conn, int raidSerial) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_kick_vote WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      ps.executeUpdate();
    }
  }

  private static void upsertKickVote(
      Connection conn, int raidSerial, int initiatorId, int targetId, long startedAt, long expiresAt)
      throws SQLException {
    String sql = "INSERT INTO raid_kick_vote("
        + "raid_serial,initiator_id,target_id,yes_voters,no_voters,started_at,expires_at) "
        + "VALUES(?,?,?,?,?,?,?) ON CONFLICT(raid_serial) DO UPDATE SET "
        + "initiator_id=excluded.initiator_id,target_id=excluded.target_id,"
        + "yes_voters=excluded.yes_voters,no_voters=excluded.no_voters,"
        + "started_at=excluded.started_at,expires_at=excluded.expires_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, initiatorId);
      ps.setInt(3, targetId);
      ps.setString(4, String.valueOf(initiatorId));
      ps.setString(5, "");
      ps.setLong(6, startedAt);
      ps.setLong(7, expiresAt);
      ps.executeUpdate();
    }
  }
}
