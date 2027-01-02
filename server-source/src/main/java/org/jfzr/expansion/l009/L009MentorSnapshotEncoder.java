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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.social.community.CommunityIdentity;

public final class L009MentorSnapshotEncoder {
  public static final int OP_S2C_TOTAL_MENTORING_INFO_CHANGE = 0xBCA0; // 48288
  public static final int OP_S2C_OPPONENT_MENTORING_BREAK_DENIED = 0xDEE7; // 57063
  public static final int OP_S2C_MENTORING_INFO_CHANGE = 0xEBEA; // 60394

  public static final int ENROLLMENT_INFO_TYPE16 = 9249;
  public static final int EXPIRED_TIME_TAG16 = 60949;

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

  public record EnrollmentView(
      long registId,
      long playerId,
      String classType,
      String characterName,
      String title,
      String message,
      int level,
      int timeType,
      long villageDps,
      boolean overCome,
      long expiredAtEpochSeconds) {}

  public record ApplyRequestView(
      long applyId,
      long registId,
      long playerId,
      String classType,
      String characterName,
      String title,
      String message,
      int level,
      int timeType,
      long villageDps,
      boolean overCome,
      long expiredAtEpochSeconds) {}

  public record GraduationView(String mentorName, long graduatedAtEpochSeconds) {}

  public record MentorSnapshot(
      long characterId,
      ActiveBindingView activeBinding,
      Optional<CommunityIdentity> opponent,
      boolean opponentOnline,
      long penaltyExpireAt,
      long cooldownUntil,
      int graduateCount,
      boolean graduated,
      GraduationView graduation,
      EnrollmentView enrollment,
      List<ApplyRequestView> applyRequests,
      long nowEpochSeconds) {
    public MentorSnapshot {
      opponent = opponent == null ? Optional.empty() : opponent;
      applyRequests = applyRequests == null ? List.of() : List.copyOf(applyRequests);
    }

    public boolean hasActiveBreakRequest() {
      return activeBinding != null
          && activeBinding.breakRequesterId() > 0L
          && activeBinding.breakExpiresAt() > nowEpochSeconds;
    }

    public boolean hasActivePenalty() {
      return penaltyExpireAt > nowEpochSeconds;
    }

    public boolean hasActiveCooldown() {
      return cooldownUntil > nowEpochSeconds;
    }

    public long effectivePenaltyExpireAt() {
      return Math.max(penaltyExpireAt, cooldownUntil);
    }

    public boolean hasHydratableState() {
      return activeBinding != null
          || hasActiveBreakRequest()
          || hasActivePenalty()
          || hasActiveCooldown()
          || graduated
          || graduateCount > 0
          || enrollment != null
          || !applyRequests.isEmpty();
    }

    public MentorSnapshot withOpponentOnline(boolean online) {
      return new MentorSnapshot(
          characterId,
          activeBinding,
          opponent,
          online,
          penaltyExpireAt,
          cooldownUntil,
          graduateCount,
          graduated,
          graduation,
          enrollment,
          applyRequests,
          nowEpochSeconds);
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
    boolean hasBinding = tableExists(conn, "p12_mentor_binding");
    boolean hasRegist = tableExists(conn, "p12_mentor_registration");
    ActiveBindingView active =
        hasBinding ? L009MentorSnapshotQueries.queryActiveBinding(conn, characterId) : null;
    int graduateCount =
        hasBinding ? L009MentorSnapshotQueries.queryGraduateCount(conn, characterId) : 0;
    GraduationView graduation =
        hasBinding ? L009MentorSnapshotQueries.queryGraduation(conn, characterId, hasRegist) : null;
    boolean graduated = graduation != null;
    long penaltyExpireAt =
        tableExists(conn, "p12_mentor_penalty")
            ? L009MentorSnapshotQueries.queryPenaltyExpireAt(conn, characterId)
            : 0L;
    long cooldownUntil =
        tableExists(conn, "p12_mentor_cooldown")
            ? L009MentorSnapshotQueries.queryCooldownUntil(conn, characterId)
            : 0L;
    EnrollmentView enrollment =
        hasRegist ? L009MentorSnapshotQueries.queryEnrollment(conn, characterId) : null;
    List<ApplyRequestView> applyRequests =
        hasBinding
            ? L009MentorSnapshotQueries.queryApplyRequests(conn, characterId, hasRegist)
            : List.of();
    Optional<CommunityIdentity> opponent =
        L009MentorSnapshotQueries.resolveOpponent(conn, active, characterId);
    return new MentorSnapshot(
        characterId,
        active,
        opponent,
        opponentOnline,
        penaltyExpireAt,
        cooldownUntil,
        graduateCount,
        graduated,
        graduation,
        enrollment,
        applyRequests,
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
    GraduationView graduation = snapshot.graduation();
    fields.put("GraduateMentorName", graduation == null ? "" : safeText(graduation.mentorName()));
    long effectivePenalty = snapshot.effectivePenaltyExpireAt();
    long penaltyMicros =
        effectivePenalty > snapshot.nowEpochSeconds() ? toAppleMicros(effectivePenalty) : 0L;
    fields.put("PenaltyExpireDateTime", penaltyMicros);
    fillOpponentFields(fields, snapshot);
    fillEnrollmentFields(fields, snapshot.enrollment());
    fields.put("ApplyRequestInfos", encodeApplyRequestMap(snapshot.applyRequests()));
    fillBreakRequestFields(fields, snapshot);
    long gradMicros =
        graduation == null ? 0L : toAppleMicros(graduation.graduatedAtEpochSeconds());
    fields.put("GraduateDateTime_37", gradMicros);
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

  private static void fillEnrollmentFields(Map<String, Object> fields, EnrollmentView enrollment) {
    if (enrollment == null) {
      fields.put("OidRegist_21", 0L);
      fields.put("OidPlayer_22", 0L);
      fields.put("ClassType_23", "");
      fields.put("CharacterName_24", "");
      fields.put("Title_25", "");
      fields.put("Message_26", "");
      fields.put("Level_27", 0);
      fields.put("TimeType_28", 0);
      fields.put("VillageDps_29", 0L);
      fields.put("IsOverCome_30", false);
      fields.put("ExpiredTime_31", 0L);
      return;
    }
    fields.put("OidRegist_21", enrollment.registId());
    fields.put("OidPlayer_22", enrollment.playerId());
    fields.put("ClassType_23", safeText(enrollment.classType()));
    fields.put("CharacterName_24", safeText(enrollment.characterName()));
    fields.put("Title_25", safeText(enrollment.title()));
    fields.put("Message_26", safeText(enrollment.message()));
    fields.put("Level_27", enrollment.level());
    fields.put("TimeType_28", enrollment.timeType());
    fields.put("VillageDps_29", enrollment.villageDps());
    fields.put("IsOverCome_30", enrollment.overCome());
    fields.put("ExpiredTime_31", toAppleMicros(enrollment.expiredAtEpochSeconds()));
  }

  private static ContainerPayload encodeApplyRequestMap(List<ApplyRequestView> requests) {
    if (requests == null || requests.isEmpty()) {
      return ContainerPayload.mapOf(List.of(), 0, ENROLLMENT_INFO_TYPE16);
    }
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(requests.size());
    for (ApplyRequestView row : requests) {
      byte[] keyBytes = new PacketWriter().u64(row.applyId()).toByteArray();
      byte[] valueBytes =
          new PacketWriter()
              .u64(row.registId())
              .u64(row.playerId())
              .bytes(RoleListBuilder.wstr(safeText(row.classType())))
              .bytes(RoleListBuilder.wstr(safeText(row.characterName())))
              .bytes(RoleListBuilder.wstr(safeText(row.title())))
              .bytes(RoleListBuilder.wstr(safeText(row.message())))
              .u32(row.level())
              .u16(row.timeType())
              .u64(row.villageDps())
              .u8(row.overCome() ? 1 : 0)
              .u16(EXPIRED_TIME_TAG16)
              .u16(P12BinaryWireCodec.DATETIME_TYPE_TAG)
              .u64(toAppleMicros(row.expiredAtEpochSeconds()))
              .toByteArray();
      entries.add(Map.entry(keyBytes, valueBytes));
    }
    return ContainerPayload.mapOf(entries, 0, ENROLLMENT_INFO_TYPE16);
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

  private static String safeText(String text) {
    return text == null ? "" : text;
  }
}
