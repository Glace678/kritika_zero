// 【模块职责】查询师徒登记分页、绑定列表及单条绑定。
// 【上游入口与下游输出】原 P12FriendMentorService 接受业务请求并保留公开 API。
// 【线程模型与不变量】一次读取沿用现有 DAO 连接，计数、分页、排序和绑定一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】验证空页、边缘页及双方的绑定列表；不更改毕业或奖励条件。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12FriendMentorService.MentorBinding;
import org.jfzr.feature.P12FriendMentorService.PageResult;
import static org.jfzr.feature.P12FriendMentorService.ensureMentorSchema;
import static org.jfzr.feature.P12FriendMentorService.scalar;

final class MentorReadModel {
  private MentorReadModel() {}

  static PageResult<Long> listIdsWithArgs(
      P12WaveStateDao stateDao, String selectSql, int page, int pageSize, Object... args) {
    int safePage = Math.max(1, page);
    int safeSize = Math.max(1, Math.min(50, pageSize));
    return stateDao.runAtomic(
        false,
        conn -> {
          ensureMentorSchema(conn);
          String countSql = "SELECT COUNT(*) FROM (" + selectSql + ")";
          int total = (int) scalar(conn, countSql, args);
          int totalPages = Math.max(1, (total + safeSize - 1) / safeSize);
          int offset = (safePage - 1) * safeSize;
          List<Long> items = readPage(conn, selectSql, args, safeSize, offset);
          return new PageResult<>(List.copyOf(items), safePage, safeSize, total, totalPages);
        });
  }

  private static List<Long> readPage(
      Connection conn, String selectSql, Object[] args, int pageSize, int offset) throws SQLException {
    List<Long> items = new ArrayList<>();
    try (PreparedStatement page = conn.prepareStatement(selectSql + " LIMIT ? OFFSET ?")) {
      int column = 1;
      for (Object value : args) {
        page.setObject(column++, value);
      }
      page.setInt(column++, pageSize);
      page.setInt(column, offset);
      try (ResultSet rows = page.executeQuery()) {
        while (rows.next()) {
          items.add(rows.getLong(1));
        }
      }
    }
    return items;
  }

  static List<MentorBinding> listBindings(P12WaveStateDao stateDao, long actorId) {
    return stateDao.runAtomic(
        false,
        conn -> {
          ensureMentorSchema(conn);
          List<MentorBinding> out = new ArrayList<>();
          String sql =
              "SELECT id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at "
                  + "FROM p12_mentor_binding WHERE mentor_id=? OR apprentice_id=? ORDER BY id DESC";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, actorId);
            ps.setLong(2, actorId);
            try (ResultSet rs = ps.executeQuery()) {
              while (rs.next()) {
                out.add(readBinding(rs));
              }
            }
          }
          return List.copyOf(out);
        });
  }

  static MentorBinding queryBinding(Connection conn, long id) throws SQLException {
    String sql =
        "SELECT id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at "
            + "FROM p12_mentor_binding WHERE id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("binding_not_found");
        }
        return readBinding(rs);
      }
    }
  }

  private static MentorBinding readBinding(ResultSet rs) throws SQLException {
    return new MentorBinding(
        rs.getLong(1),
        rs.getLong(2),
        rs.getLong(3),
        rs.getString(4),
        rs.getInt(5),
        rs.getInt(6) == 1,
        rs.getLong(7));
  }
}
