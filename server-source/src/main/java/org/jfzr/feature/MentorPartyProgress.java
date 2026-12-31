// 【模块职责】累计师徒队伍通关积分，满足原门槛时在保存点内尝试毕业。
// 【上游入口与下游输出】已完成关卡给出成员和通关标识；按真实 ACTIVE 师徒关系和回执落盘。
// 【线程模型与不变量】一份通关标识只能贡献一次；积分或回执未写入时，两者必须一起回滚。
// 【安全修改指南】修改后实跑落盘失败、恢复重试以及同一次通关的重复通知。
package org.jfzr.feature;

import static org.jfzr.feature.MentorSchema.ensureMentorSchema;
import static org.jfzr.feature.P12FriendMentorService.GRADUATION_POINTS;
import static org.jfzr.feature.P12FriendMentorService.MentorBinding;
import static org.jfzr.feature.P12FriendMentorService.exec;
import static org.jfzr.feature.P12FriendMentorService.log;
import static org.jfzr.feature.P12FriendMentorService.nowEpochSecond;
import static org.jfzr.feature.P12FriendMentorService.scalar;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.stream.Collectors;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

final class MentorPartyProgress {
  private MentorPartyProgress() {}

  static MentorBinding recordMilestone(
      P12WaveStateDao stateDao, long bindingId, int pointsDelta) {
    if (bindingId <= 0 || pointsDelta <= 0) {
      throw new BusinessRejectionException("invalid_milestone_delta");
    }
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          int updated =
              exec(
                  conn,
                  "UPDATE p12_mentor_binding SET milestone_points=milestone_points+?,updated_at=? "
                      + "WHERE id=? AND status='ACTIVE'",
                  pointsDelta,
                  nowEpochSecond(),
                  bindingId);
          if (updated != 1) {
            throw new BusinessRejectionException("binding_not_active");
          }
          return MentorReadModel.queryBinding(conn, bindingId);
        });
  }

  static int onPartyStageCleared(
      P12WaveStateDao stateDao,
      Collection<Long> memberCharacterIds,
      int pointsDelta,
      String clearKey) {
    if (stateDao == null || memberCharacterIds == null || pointsDelta <= 0
        || clearKey == null || clearKey.isBlank()) {
      return 0;
    }
    List<Long> members = collectValidMembers(memberCharacterIds);
    if (members.size() < 2) {
      return 0;
    }
    String normalizedKey = clearKey.trim();
    stateDao.prepareMentorProgress();
    return stateDao.runAtomic(
        true, conn -> advancePartyMilestones(conn, members, pointsDelta, normalizedKey));
  }

  private static List<Long> collectValidMembers(Collection<Long> memberCharacterIds) {
    LinkedHashSet<Long> unique = new LinkedHashSet<>();
    for (Long id : memberCharacterIds) {
      if (id != null && id > 0) {
        unique.add(id);
      }
    }
    return new ArrayList<>(unique);
  }

  private static int advancePartyMilestones(
      Connection conn, List<Long> members, int pointsDelta, String clearKey) throws SQLException {
    List<MentorBinding> bindings = queryActivePartyBindings(conn, members);
    if (bindings.isEmpty()) {
      return 0;
    }
    long now = Instant.now().getEpochSecond();
    int advanced = 0;
    for (MentorBinding binding : bindings) {
      int logged =
          exec(
              conn,
              "INSERT INTO p12_mentor_milestone_log(binding_id,clear_key,points_delta,created_at) "
                  + "VALUES(?,?,?,?) ON CONFLICT(binding_id,clear_key) DO NOTHING",
              binding.bindingId(),
              clearKey,
              pointsDelta,
              now);
      if (logged == 0) {
        long recorded = scalar(conn, "SELECT COUNT(*) FROM p12_mentor_milestone_log "
            + "WHERE binding_id=? AND clear_key=?", binding.bindingId(), clearKey);
        if (recorded == 1) {
          continue;  // This clear already contributed to this binding.
        }
        throw new SQLException("Mentor stage clear did not store its receipt");
      }
      int updated =
          exec(
              conn,
              "UPDATE p12_mentor_binding SET milestone_points=milestone_points+?,updated_at=? "
                  + "WHERE id=? AND status='ACTIVE'",
              pointsDelta,
              now,
              binding.bindingId());
      if (updated != 1) {
        throw new SQLException("Mentor stage clear did not write its points");
      }
      advanced++;
      if ((long) binding.milestonePoints() + pointsDelta >= GRADUATION_POINTS) {
        tryGraduateWithSavepoint(conn, binding.bindingId(), clearKey);
      }
    }
    return advanced;
  }

  private static List<MentorBinding> queryActivePartyBindings(Connection conn, List<Long> members)
      throws SQLException {
    String placeholders = members.stream().map(id -> "?").collect(Collectors.joining(","));
    String sql =
        "SELECT id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at "
            + "FROM p12_mentor_binding WHERE status='ACTIVE' "
            + "AND mentor_id IN (" + placeholders + ") "
            + "AND apprentice_id IN (" + placeholders + ") ORDER BY id ASC";
    List<MentorBinding> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      for (Long id : members) {
        ps.setLong(idx++, id);
      }
      for (Long id : members) {
        ps.setLong(idx++, id);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(
              new MentorBinding(
                  rs.getLong(1),
                  rs.getLong(2),
                  rs.getLong(3),
                  rs.getString(4),
                  rs.getInt(5),
                  rs.getInt(6) == 1,
                  rs.getLong(7)));
        }
      }
    }
    return out;
  }

  private static void tryGraduateWithSavepoint(Connection conn, long bindingId, String clearKey)
      throws SQLException {
    String savepoint = "mentor_grad_" + bindingId;
    try (Statement st = conn.createStatement()) {
      st.execute("SAVEPOINT " + savepoint);
    }
    try {
      MentorGraduation.graduateInTransaction(conn, bindingId);
      try (Statement st = conn.createStatement()) {
        st.execute("RELEASE SAVEPOINT " + savepoint);
      }
    } catch (BusinessRejectionException rejected) {
      try (Statement st = conn.createStatement()) {
        st.execute("ROLLBACK TO SAVEPOINT " + savepoint);
        st.execute("RELEASE SAVEPOINT " + savepoint);
      }
      log.warn(
          "[mentor] graduation deferred after stage clear binding={} clearKey={} reason={}",
          bindingId,
          clearKey,
          rejected.getMessage());
    }
  }
}
