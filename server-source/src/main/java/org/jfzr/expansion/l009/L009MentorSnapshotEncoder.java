/* 【模块职责】只读查询师徒绑定、待审解约与违约惩罚并编码 0xBCA0/0xEBEA/0xDEE7 推送载荷。
 * 【上游入口与下游输出】L009MentorBreakRouter 与 L009MentorLoginHydrator 调用，输出 P12BinaryWireCodec 字段映射。
 * 【线程模型与不变量】无状态纯只读查询与编码，绝不写入表结构或修改状态，时间戳统一转为 Apple 微秒。
 * 【安全修改指南（供人类与轻量 AI 阅读）】核对 p12_s2c_catalog.tsv:L361/L368/L370 字段索引后运行 L009MentorBreakProtocolTest。
 */

package org.jfzr.expansion.l009;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongPredicate;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.social.community.CommunityIdentity;

public final class L009MentorSnapshotEncoder {
  public static final int OP_S2C_TOTAL_MENTORING_INFO_CHANGE = 0xBCA0; // 48288
  public static final int OP_S2C_OPPONENT_MENTORING_BREAK_DENIED = 0xDEE7; // 57063
  public static final int OP_S2C_MENTORING_INFO_CHANGE = 0xEBEA; // 60394

  public static final int CHANGE_TYPE_BREAK_REQUESTED = 1;
  public static final int CHANGE_TYPE_BREAK_AGREED = 2;
  public static final int CHANGE_TYPE_BREAK_FORCED = 3;

  private L009MentorSnapshotEncoder() {}

  public record ActiveBindingView(
      long bindingId,
      long mentorId,
      long apprenticeId,
      int milestonePoints,
      long breakRequesterId,
      long breakExpiresAt) {}

  public record MentorSnapshot(
      long characterId,
      ActiveBindingView activeBinding,
      Optional<CommunityIdentity> opponent,
      boolean opponentOnline,
      long penaltyExpireAt,
      int graduateCount,
      boolean graduated,
      long nowEpochSeconds) {
    public boolean hasActiveBreakRequest() {
      return activeBinding != null
          && activeBinding.breakRequesterId() > 0L
          && activeBinding.breakExpiresAt() > nowEpochSeconds;
    }

    public boolean hasActivePenalty() {
      return penaltyExpireAt > nowEpochSeconds;
    }

    public boolean hasHydratableState() {
      return activeBinding != null || hasActiveBreakRequest() || hasActivePenalty();
    }
  }

  public static long toAppleMicros(long epochSeconds) {
    if (epochSeconds <= 0L) {
      return 0L;
    }
    LocalDateTime utc =
        LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSeconds), ZoneOffset.UTC);
    return LoginProtocolCodec.appleMicroseconds(utc);
  }

  public static MentorSnapshot querySnapshot(
      Connection conn, long characterId, long nowEpochSeconds, boolean opponentOnline)
      throws SQLException {
    return querySnapshotForTarget(
        conn, characterId, nowEpochSeconds, 0L, oppId -> opponentOnline);
  }

  public static MentorSnapshot querySnapshotForTarget(
      Connection conn,
      long characterId,
      long nowEpochSeconds,
      long preferredBindingId,
      LongPredicate onlineResolver)
      throws SQLException {
    ActiveBindingView active = null;
    int graduateCount = 0;
    boolean graduated = false;
    if (tableExists(conn, "p12_mentor_binding")) {
      active = queryActiveBindingForTarget(conn, characterId, nowEpochSeconds, preferredBindingId);
      graduateCount = queryGraduateCount(conn, characterId);
      graduated = queryIsGraduated(conn, characterId);
    }
    long penaltyExpireAt = 0L;
    if (tableExists(conn, "p12_mentor_penalty")) {
      penaltyExpireAt = queryPenaltyExpireAt(conn, characterId);
    }
    LongPredicate resolver =
        onlineResolver != null ? onlineResolver : L009MentorPushBootstrap::isCharacterOnline;
    Optional<CommunityIdentity> opponent = Optional.empty();
    boolean opponentOnline = false;
    if (active != null) {
      long oppId = active.mentorId() == characterId ? active.apprenticeId() : active.mentorId();
      if (oppId > 0L && oppId <= Integer.MAX_VALUE) {
        opponent = CommunityIdentity.findByCharacterId(conn, (int) oppId);
      }
      opponentOnline = oppId > 0L && resolver.test(oppId);
    }
    return new MentorSnapshot(
        characterId,
        active,
        opponent,
        opponentOnline,
        penaltyExpireAt,
        graduateCount,
        graduated,
        nowEpochSeconds);
  }

  public static Map<String, Object> buildTotalMentoringFields(MentorSnapshot snapshot) {
    Map<String, Object> fields = new LinkedHashMap<>();
    ActiveBindingView binding = snapshot.activeBinding();
    boolean isMentor = binding != null && binding.mentorId() == snapshot.characterId();
    boolean isMentee = binding != null && binding.apprenticeId() == snapshot.characterId();
    fields.put("Type", resolveRoleType(isMentor, isMentee));
    fields.put("MentorPoint", isMentor ? binding.milestonePoints() : 0);
    fields.put("MenteePoint", isMentee ? binding.milestonePoints() : 0);
    fields.put("TodayPoint", 0);
    fields.put("ReservedPoint", 0);
    fields.put("GraduateCount", snapshot.graduateCount());
    fields.put("IsGraduated", snapshot.graduated());
    fields.put("GraduateMentorName", "");
    long penaltyMicros =
        snapshot.hasActivePenalty() ? toAppleMicros(snapshot.penaltyExpireAt()) : 0L;
    fields.put("PenaltyExpireDateTime", penaltyMicros);
    fillOpponentFields(fields, snapshot);
    fillBreakRequestFields(fields, snapshot);
    fields.put("GraduateDateTime_37", 0L);
    return fields;
  }

  public static Packet encodeTotalMentoringPacket(MentorSnapshot snapshot) {
    return P12BinaryWireCodec.encodeS2c(
        OP_S2C_TOTAL_MENTORING_INFO_CHANGE, buildTotalMentoringFields(snapshot));
  }

  public static Map<String, Object> buildMentoringInfoChangeFields(int changeType, String value) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Type", changeType);
    fields.put("Value", value == null ? "" : value);
    return fields;
  }

  public static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static String resolveRoleType(boolean isMentor, boolean isMentee) {
    if (isMentor) {
      return "MENTOR";
    }
    return isMentee ? "MENTEE" : "NONE";
  }

  private static void fillOpponentFields(Map<String, Object> fields, MentorSnapshot snapshot) {
    ActiveBindingView binding = snapshot.activeBinding();
    if (binding == null) {
      fields.put("OidPlayer_11", 0L);
      fields.put("CharacterName_12", "");
      fields.put("ClassName_13", "");
      fields.put("VillageDps_14", 0L);
      fields.put("Level_15", 0);
      fields.put("Viability_16", 0);
      fields.put("Point_17", 0);
      fields.put("OnLine_18", false);
      fields.put("IsOvercome_19", false);
      return;
    }
    long oppId =
        binding.mentorId() == snapshot.characterId() ? binding.apprenticeId() : binding.mentorId();
    Optional<CommunityIdentity> opp = snapshot.opponent();
    int oppLevel = opp.map(CommunityIdentity::level).orElse(0);
    fields.put("OidPlayer_11", oppId);
    fields.put("CharacterName_12", opp.map(CommunityIdentity::name).orElse(""));
    fields.put("ClassName_13", opp.map(CommunityIdentity::className).orElse(""));
    fields.put("VillageDps_14", 0L);
    fields.put("Level_15", oppLevel);
    fields.put("Viability_16", 0);
    fields.put("Point_17", binding.milestonePoints());
    fields.put("OnLine_18", snapshot.opponentOnline());
    fields.put("IsOvercome_19", oppLevel >= 70);
  }

  private static void fillBreakRequestFields(Map<String, Object> fields, MentorSnapshot snapshot) {
    if (!snapshot.hasActiveBreakRequest()) {
      fields.put("OidRequest_34", 0L);
      fields.put("OidPlayer_35", 0L);
      fields.put("ExpireDate_36", 0L);
      return;
    }
    ActiveBindingView binding = snapshot.activeBinding();
    fields.put("OidRequest_34", binding.bindingId());
    fields.put("OidPlayer_35", binding.breakRequesterId());
    fields.put("ExpireDate_36", toAppleMicros(binding.breakExpiresAt()));
  }

  private static ActiveBindingView queryActiveBindingForTarget(
      Connection conn, long characterId, long nowEpochSeconds, long preferredBindingId)
      throws SQLException {
    if (preferredBindingId > 0L) {
      ActiveBindingView preferred = queryPreferredActiveBinding(conn, characterId, preferredBindingId);
      if (preferred != null) {
        return preferred;
      }
    }
    ActiveBindingView pending = queryPendingBreakActiveBinding(conn, characterId, nowEpochSeconds);
    if (pending != null) {
      return pending;
    }
    return queryLatestActiveBinding(conn, characterId);
  }

  private static ActiveBindingView queryPreferredActiveBinding(
      Connection conn, long characterId, long preferredBindingId) throws SQLException {
    String sql =
        "SELECT id, mentor_id, apprentice_id, milestone_points, "
            + "break_requester_id, break_expires_at "
            + "FROM p12_mentor_binding "
            + "WHERE id=? AND status='ACTIVE' AND (mentor_id=? OR apprentice_id=?) "
            + "LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, preferredBindingId);
      ps.setLong(2, characterId);
      ps.setLong(3, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return readActiveBinding(rs);
      }
    }
  }

  private static ActiveBindingView queryPendingBreakActiveBinding(
      Connection conn, long characterId, long nowEpochSeconds) throws SQLException {
    String sql =
        "SELECT id, mentor_id, apprentice_id, milestone_points, "
            + "break_requester_id, break_expires_at "
            + "FROM p12_mentor_binding "
            + "WHERE status='ACTIVE' AND (mentor_id=? OR apprentice_id=?) "
            + "AND break_requester_id > 0 AND break_expires_at > ? "
            + "ORDER BY break_expires_at ASC, id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, characterId);
      ps.setLong(3, nowEpochSeconds);
      try (ResultSet rs = ps.executeQuery()) {
        return readActiveBinding(rs);
      }
    }
  }

  private static ActiveBindingView queryLatestActiveBinding(Connection conn, long characterId)
      throws SQLException {
    String sql =
        "SELECT id, mentor_id, apprentice_id, milestone_points, "
            + "break_requester_id, break_expires_at "
            + "FROM p12_mentor_binding "
            + "WHERE status='ACTIVE' AND (mentor_id=? OR apprentice_id=?) "
            + "ORDER BY id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return readActiveBinding(rs);
      }
    }
  }

  private static ActiveBindingView readActiveBinding(ResultSet rs) throws SQLException {
    if (!rs.next()) {
      return null;
    }
    return new ActiveBindingView(
        rs.getLong(1),
        rs.getLong(2),
        rs.getLong(3),
        rs.getInt(4),
        rs.getLong(5),
        rs.getLong(6));
  }

  private static int queryGraduateCount(Connection conn, long characterId) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM p12_mentor_binding WHERE mentor_id=? AND status='GRADUATED'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static boolean queryIsGraduated(Connection conn, long characterId) throws SQLException {
    String sql =
        "SELECT 1 FROM p12_mentor_binding "
            + "WHERE apprentice_id=? AND status='GRADUATED' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long queryPenaltyExpireAt(Connection conn, long characterId) throws SQLException {
    String sql = "SELECT penalty_expire_at FROM p12_mentor_penalty WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }
}
