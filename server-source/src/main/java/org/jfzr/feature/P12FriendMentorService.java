/* 【模块职责】区分角色好友与帐号挚友，保留师徒入口和既有跨模块字节读取方法。
 * 【上游入口与下游输出】P12SocialService 调用，0xD2A3 等转交 FriendRequests，0xE9B6 等走师徒流程。
 * 【线程模型与不变量】会话身份不用于猜测对方身份；好友写入走 DAO 的 WAL 事务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改好友协议请同步核对 FriendRequests，运行 ZenithSocialRegression。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.FriendRequests;
import org.jfzr.social.community.SocialBody;

/**
 * Wave 3 FriendSystem domain logic covering Friend, Blocking, BestFriend, Present, and Mentor
 * lifecycles (all 31 P12 FriendSystem routes).
 */
public final class P12FriendMentorService {
  public static final int OP_ADD_FRIEND = 0x0E4C;
  public static final int OP_DELETE_FRIEND = 0xD891;
  public static final int OP_CANCEL_ADD_FRIEND = 0xE61C;
  public static final int OP_ADD_BLOCKING = 0xF391;
  public static final int OP_CHANGE_BLOCKING = 0xD862;
  public static final int OP_DELETE_BLOCKING = 0x2A79;
  public static final int OP_CHANGE_MEMO = 0xE95A;
  public static final int OP_RESPONSE_ADD_FRIEND = 0xED55;
  public static final int OP_UPDATE_FRIEND_OPTION = 0x72DA;
  public static final int OP_SEND_PRESENT = 0xEDB6;
  public static final int OP_RECEIVE_PRESENT = 0xD10F;

  public static final int OP_ADD_BEST_FRIEND = 0xD2A3;
  public static final int OP_RESP_ADD_BEST_FRIEND = 0xA682;
  public static final int OP_CANCEL_BEST_FRIEND = 0x65EF;
  public static final int OP_UPDATE_BEST_MEMO = 0xC172;
  public static final int OP_SEND_BEST_PRESENT = 0x5CC9;
  public static final int OP_RECV_BEST_PRESENT = 0x4FB4;
  public static final int OP_BEST_STACK_INFO = 0x9BEC;
  public static final int OP_BEST_STACK_COMPLETE = 0x8344;
  public static final int OP_SEARCH_ACCOUNT = 0xD41F;

  public static final int OP_REGIST_MENTOR = 0xE9B6;
  public static final int OP_DELETE_MENTOR = 0x1190;
  public static final int OP_APPLY_MENTOR = 0x7663;
  public static final int OP_REPLY_MENTOR = 0xBF03;
  public static final int OP_BREAK_MENTOR = 0x1A76;
  public static final int OP_BREAK_MENTOR_AGREE = 0xA7D6;
  public static final int OP_MENTOR_BOARD_POST = 0x2D4D;
  public static final int OP_MENTOR_BOARD_REPLY = 0x97BE;
  public static final int OP_MENTOR_REGIST_LIST = 0xA2BE;
  public static final int OP_MENTOR_APPLY_LIST = 0xB2C2;
  public static final int OP_MENTOR_BOARD_LIST = 0xBF3E;

  public record MentorBinding(
      long bindingId,
      long mentorId,
      long apprenticeId,
      String status,
      int milestonePoints,
      boolean graduated,
      long updatedAt) {}

  public record PageResult<T>(List<T> items, int page, int pageSize, int totalCount, int totalPages) {}

  public static final int GRADUATION_POINTS = 100;
  public static final long GRADUATION_GOLD = 10_000L;
  public static final int GRADUATION_ESSENCE = 5;

  private P12FriendMentorService() {}

  public static void ensureMentorSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_mentor_registration (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            actor_name TEXT NOT NULL,
            time_type INTEGER NOT NULL DEFAULT 0,
            title TEXT NOT NULL DEFAULT '',
            message TEXT NOT NULL DEFAULT '',
            active INTEGER NOT NULL DEFAULT 1,
            updated_at INTEGER NOT NULL
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_mentor_binding (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            regist_id INTEGER NOT NULL DEFAULT 0,
            mentor_id INTEGER NOT NULL,
            apprentice_id INTEGER NOT NULL,
            status TEXT NOT NULL DEFAULT 'PENDING' CHECK(status IN ('PENDING','ACTIVE','BROKEN','GRADUATED')),
            milestone_points INTEGER NOT NULL DEFAULT 0,
            graduation_claimed INTEGER NOT NULL DEFAULT 0,
            updated_at INTEGER NOT NULL
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_mentor_board (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            author_id INTEGER NOT NULL,
            parent_id INTEGER NOT NULL DEFAULT 0,
            title TEXT NOT NULL DEFAULT '',
            content TEXT NOT NULL DEFAULT '',
            created_at INTEGER NOT NULL
          )
          """);
    }
  }

  public static void handleFriendSystem(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (!handleMentor(stateDao, characterId, clientSession, packet.opcode(), packet, overrides)) {
      try {
        Packet decoded = SocialBody.businessPacket(clientSession, packet);
        FriendRequests.apply(stateDao, characterId, clientSession, decoded, overrides);
      } catch (BusinessRejectionException rejected) {
        SocialBody.reject(packet, overrides);
      }
    }
  }

  private static boolean handleMentor(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    String actor = clientSession.account() == null ? "" : clientSession.account();
    long oid = Math.max(1L, characterId);
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    if (opcode == OP_REGIST_MENTOR) {
      long registId = registerMentor(stateDao, oid, actor, 0, "Mentor", actor);
      overrides.put("OidRegist", registId);
      overrides.put("OidPlayer", oid);
      overrides.put("ClassType", 1);
      overrides.put("CharacterName", actor);
      return true;
    }
    if (opcode == OP_APPLY_MENTOR) {
      long targetRegist = body.length >= 8 ? Math.max(0L, readLongAt(body, 0)) : 0L;
      long targetMentor = body.length >= 16 ? Math.max(1L, readLongAt(body, 8)) : 0L;
      long applyId =
          targetMentor > 0 && targetMentor != oid
              ? applyMentor(stateDao, targetRegist, targetMentor, oid)
              : registerMentor(stateDao, oid, actor, 0, "MentorApply", actor);
      overrides.put("OidRegist", targetRegist == 0 ? oid : targetRegist);
      overrides.put("OidApply", applyId);
      overrides.put("OidPlayer", oid);
      overrides.put("ClassType", 1);
      overrides.put("CharacterName", actor);
      return true;
    }
    if (opcode == OP_REPLY_MENTOR) {
      long applyId = body.length >= 8 ? Math.max(0L, readLongAt(body, 0)) : 0L;
      boolean accept = body.length < 17 || body[16] != 0;
      replyMentor(stateDao, oid, applyId, accept);
      overrides.put("OidApply", applyId);
      overrides.put("OidRegist", oid);
      overrides.put("RequestType", accept ? 1 : 0);
      return true;
    }
    if (opcode == OP_DELETE_MENTOR
        || opcode == OP_BREAK_MENTOR
        || opcode == OP_BREAK_MENTOR_AGREE) {
      breakOrDeleteMentor(stateDao, oid, opcode == OP_DELETE_MENTOR);
      overrides.put("OidApply", oid);
      overrides.put("OidRegist", oid);
      overrides.put("RequestType", 1);
      return true;
    }
    return handleMentorListOrBoard(stateDao, oid, opcode, body, overrides);
  }

  private static boolean handleMentorListOrBoard(
      P12WaveStateDao stateDao, long oid, int opcode, byte[] body, Map<String, Object> overrides) {
    int page = body.length >= 2 ? Math.max(1, (body[0] & 0xFF) | ((body[1] & 0xFF) << 8)) : 1;
    int pageSize =
        body.length >= 4 ? Math.max(1, Math.min(50, (body[2] & 0xFF) | ((body[3] & 0xFF) << 8))) : 10;
    if (opcode == OP_MENTOR_REGIST_LIST) {
      PageResult<Long> res = listIds(stateDao, "SELECT id FROM p12_mentor_registration WHERE active=1 ORDER BY id DESC", page, pageSize);
      fillPageOverrides(overrides, res);
      return true;
    }
    if (opcode == OP_MENTOR_APPLY_LIST) {
      PageResult<Long> res = listIdsForActor(stateDao, "SELECT id FROM p12_mentor_binding WHERE mentor_id=? OR apprentice_id=? ORDER BY id DESC", oid, page, pageSize);
      fillPageOverrides(overrides, res);
      return true;
    }
    if (opcode == OP_MENTOR_BOARD_LIST) {
      PageResult<Long> res = listIds(stateDao, "SELECT id FROM p12_mentor_board WHERE parent_id=0 ORDER BY id DESC", page, pageSize);
      fillPageOverrides(overrides, res);
      return true;
    }
    if (opcode == OP_MENTOR_BOARD_POST || opcode == OP_MENTOR_BOARD_REPLY) {
      long parent = opcode == OP_MENTOR_BOARD_REPLY && body.length >= 8 ? Math.max(0L, readLongAt(body, 0)) : 0L;
      postBoard(stateDao, oid, parent, parent == 0 ? "MentorPost" : "", "Entry");
      PageResult<Long> res = listIds(stateDao, "SELECT id FROM p12_mentor_board WHERE parent_id=0 ORDER BY id DESC", 1, 10);
      fillPageOverrides(overrides, res);
      return true;
    }
    return false;
  }

  public static long registerMentor(
      P12WaveStateDao stateDao, long mentorId, String actorName, int timeType, String title, String message) {
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          exec(conn, "UPDATE p12_mentor_registration SET active=0 WHERE character_id=?", mentorId);
          exec(
              conn,
              "INSERT INTO p12_mentor_registration(character_id,actor_name,time_type,title,message,active,updated_at) "
                  + "VALUES(?,?,?,?,?,1,?)",
              mentorId,
              actorName == null ? "" : actorName,
              timeType,
              title == null ? "" : title,
              message == null ? "" : message,
              Instant.now().getEpochSecond());
          return scalar(conn, "SELECT last_insert_rowid()");
        });
  }

  public static long applyMentor(
      P12WaveStateDao stateDao, long registId, long mentorId, long apprenticeId) {
    if (mentorId <= 0 || apprenticeId <= 0 || mentorId == apprenticeId) {
      throw new BusinessRejectionException("invalid_mentor_pair");
    }
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          exec(
              conn,
              "INSERT INTO p12_mentor_binding(regist_id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
                  + "VALUES(?,?,?,'PENDING',0,0,?)",
              registId,
              mentorId,
              apprenticeId,
              Instant.now().getEpochSecond());
          return scalar(conn, "SELECT last_insert_rowid()");
        });
  }

  public static boolean replyMentor(
      P12WaveStateDao stateDao, long mentorId, long applyId, boolean accept) {
    String next = accept ? "ACTIVE" : "BROKEN";
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          int n =
              exec(
                  conn,
                  "UPDATE p12_mentor_binding SET status=?,updated_at=? WHERE id=? AND mentor_id=? AND status='PENDING'",
                  next,
                  Instant.now().getEpochSecond(),
                  applyId,
                  mentorId);
          return n == 1;
        });
  }

  public static void breakOrDeleteMentor(P12WaveStateDao stateDao, long actorId, boolean deleteRegist) {
    stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          if (deleteRegist) {
            exec(conn, "UPDATE p12_mentor_registration SET active=0,updated_at=? WHERE character_id=?",
                Instant.now().getEpochSecond(), actorId);
          }
          exec(
              conn,
              "UPDATE p12_mentor_binding SET status='BROKEN',updated_at=? "
                  + "WHERE (mentor_id=? OR apprentice_id=?) AND status IN ('PENDING','ACTIVE')",
              Instant.now().getEpochSecond(),
              actorId,
              actorId);
          return null;
        });
  }

  public static MentorBinding recordMilestone(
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
                  Instant.now().getEpochSecond(),
                  bindingId);
          if (updated != 1) {
            throw new BusinessRejectionException("binding_not_active");
          }
          return queryBinding(conn, bindingId);
        });
  }

  public static boolean claimGraduation(P12WaveStateDao stateDao, long bindingId) {
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          MentorBinding b = queryBinding(conn, bindingId);
          if (!"ACTIVE".equals(b.status()) || b.graduated() || b.milestonePoints() < GRADUATION_POINTS) {
            return false;
          }
          int n =
              exec(
                  conn,
                  "UPDATE p12_mentor_binding SET status='GRADUATED',graduation_claimed=1,updated_at=? "
                      + "WHERE id=? AND graduation_claimed=0 AND status='ACTIVE'",
                  Instant.now().getEpochSecond(),
                  bindingId);
          if (n != 1) {
            return false;
          }
          grantGraduationReward(conn, b.mentorId());
          grantGraduationReward(conn, b.apprenticeId());
          return true;
        });
  }

  public static long postBoard(
      P12WaveStateDao stateDao, long authorId, long parentId, String title, String content) {
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          exec(
              conn,
              "INSERT INTO p12_mentor_board(author_id,parent_id,title,content,created_at) VALUES(?,?,?,?,?)",
              authorId,
              parentId,
              title == null ? "" : title,
              content == null ? "" : content,
              Instant.now().getEpochSecond());
          return scalar(conn, "SELECT last_insert_rowid()");
        });
  }

  public static PageResult<Long> listIds(
      P12WaveStateDao stateDao, String selectSql, int page, int pageSize) {
    return listIdsWithArgs(stateDao, selectSql, page, pageSize);
  }

  public static PageResult<Long> listIdsForActor(
      P12WaveStateDao stateDao, String selectSql, long actorId, int page, int pageSize) {
    return listIdsWithArgs(stateDao, selectSql, page, pageSize, actorId, actorId);
  }

  private static PageResult<Long> listIdsWithArgs(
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
          List<Long> items = new ArrayList<>();
          try (PreparedStatement ps =
              conn.prepareStatement(selectSql + " LIMIT ? OFFSET ?")) {
            int idx = 1;
            for (Object a : args) {
              ps.setObject(idx++, a);
            }
            ps.setInt(idx++, safeSize);
            ps.setInt(idx, offset);
            try (ResultSet rs = ps.executeQuery()) {
              while (rs.next()) {
                items.add(rs.getLong(1));
              }
            }
          }
          return new PageResult<>(List.copyOf(items), safePage, safeSize, total, totalPages);
        });
  }

  public static List<MentorBinding> listBindings(P12WaveStateDao stateDao, long actorId) {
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

  private static MentorBinding queryBinding(Connection conn, long id) throws SQLException {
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

  private static void grantGraduationReward(Connection conn, long characterId) throws SQLException {
    exec(
        conn,
        "UPDATE game_character SET gold=gold+? WHERE id=? AND gold+?<=2147483647",
        GRADUATION_GOLD,
        characterId,
        GRADUATION_GOLD);
    exec(
        conn,
        "CREATE TABLE IF NOT EXISTS p9_goods(owner INTEGER,item TEXT,n INTEGER CHECK(n>=0),PRIMARY KEY(owner,item))");
    exec(
        conn,
        "INSERT INTO p9_goods VALUES(?,'P9_Essence',?) ON CONFLICT(owner,item) DO UPDATE SET n=n+excluded.n",
        characterId,
        GRADUATION_ESSENCE);
  }

  private static void fillPageOverrides(Map<String, Object> overrides, PageResult<Long> page) {
    overrides.put("Page", page.page());
    overrides.put("PageSize", page.pageSize());
    overrides.put("TotalPageCount", page.totalPages());
    overrides.put("TotalCount", page.totalCount());
    overrides.put("ResultIds", page.items());
  }

  private static int exec(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  private static long scalar(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("Expected scalar row");
        }
        return rs.getLong(1);
      }
    }
  }

  static int readIntAt(byte[] body, int offset) {
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }

  static long readLongAt(byte[] body, int offset) {
    long lo = Integer.toUnsignedLong(readIntAt(body, offset));
    long hi = Integer.toUnsignedLong(readIntAt(body, offset + 4));
    return lo | (hi << 32);
  }

  static String tryReadWideStringAt(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 4 > body.length) {
      return "";
    }
    int codeUnits = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
    if (codeUnits < 1 || offset + 2 + codeUnits * 2 > body.length) {
      return "";
    }
    return new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }

  static int nextWideStringOffset(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 2 > body.length) {
      return -1;
    }
    int codeUnits = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
    int next = offset + 2 + codeUnits * 2;
    return codeUnits >= 1 && next <= body.length ? next : -1;
  }
}
