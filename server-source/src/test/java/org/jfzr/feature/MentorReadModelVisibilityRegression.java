// 【模块职责】回归验证 MentorReadModel 四个只读查询的删角/封禁联表过滤与极简库向后兼容。
// 【上游入口与下游输出】直接调用 MentorReadModel、P12FriendMentorService、L004MentorRankQueryService 与 P12WaveRouter 协议入口。
// 【线程模型与不变量】单线程在独立临时 SQLite 库中顺序执行，结束后清理临时文件，不依赖外部状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 MentorReadModel 联表过滤或分页统计后运行本回归类。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l004.L004MentorRankQueryService;
import org.jfzr.feature.MentorReadModel.MentorApplyRow;
import org.jfzr.feature.MentorReadModel.MentorEnrollmentRow;
import org.jfzr.feature.P12FriendMentorService.MentorRankEntry;
import org.jfzr.feature.P12FriendMentorService.PageResult;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class MentorReadModelVisibilityRegression {
  private static int assertions;

  private MentorReadModelVisibilityRegression() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static Session makeSession(int characterId, long accountId, String login) {
    Session s = new Session("mentor-vis-" + characterId, null, null);
    s.characterId(characterId);
    s.playerSerial(60000 + characterId);
    s.accountId(accountId);
    s.account(login);
    return s;
  }

  private static byte[] dispatchRaw(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(sink.size() == 1, "expected 1 reply for opcode 0x" + Integer.toHexString(opcode));
    return sink.get(0).body();
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void seedFullSchema(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open()) {
      P12FriendMentorService.ensureMentorSchema(conn);
    }
    exec(
        db,
        "INSERT INTO account(id, login, banned) VALUES"
            + "(1,'normal_m1',0),(2,'deleted_m2',0),(3,'banned_m3',1),"
            + "(4,'normal_p1',0),(5,'deleted_p2',0),(6,'banned_p3',1),"
            + "(7,'grad_del_p4',0),(8,'grad_ban_p5',1),(9,'normal_m4',0)");
    exec(
        db,
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, delete_at) VALUES"
            + "(101,1,0,'NormalMentor',1,75,NULL),"
            + "(102,2,0,'DeletedMentor',1,75,'2026-01-01T00:00:00Z'),"
            + "(103,3,0,'BannedMentor',1,75,NULL),"
            + "(104,9,0,'SecondNormalMentor',2,75,NULL),"
            + "(201,4,0,'NormalPupil',2,25,NULL),"
            + "(202,5,0,'DeletedPupil',2,25,'2026-01-01T00:00:00Z'),"
            + "(203,6,0,'BannedPupil',2,25,NULL),"
            + "(204,7,0,'GradDeletedPupil',2,70,'2026-01-02T00:00:00Z'),"
            + "(205,8,0,'GradBannedPupil',2,70,NULL)");
  }

  private static void verifyRegistrationsVisibility(Database db, P12WaveStateDao dao)
      throws Exception {
    exec(
        db,
        "INSERT INTO p12_mentor_registration(id, character_id, actor_name, title, message, time_type, active, updated_at) VALUES"
            + "(1,101,'NormalMentor','T1','M1',1,1,1000),"
            + "(2,102,'DeletedMentor','T2','M2',1,1,1001),"
            + "(3,103,'BannedMentor','T3','M3',1,1,1002)");

    PageResult<MentorEnrollmentRow> page = MentorReadModel.listRegistrationsPage(dao, 1, 10);
    check(page.totalCount() == 1, "registrations totalCount excludes deleted and banned mentors");
    check(page.totalPages() == 1, "registrations totalPages == 1");
    check(page.items().size() == 1, "registrations items size == 1");
    check(page.items().get(0).playerId() == 101L, "registrations returns only NormalMentor");

    byte[] req = new PacketWriter().u16(1).u16(10).toByteArray();
    PacketReader rr =
        new PacketReader(
            dispatchRaw(
                db, makeSession(201, 4L, "normal_p1"), P12FriendMentorService.OP_MENTOR_REGIST_LIST, req));
    check(rr.u32() == 0L, "0xA2BE Result == 0");
    check(rr.u16() == 61792 && rr.u16() == 14652, "0xA2BE array header");
    check(rr.u32() == 1L, "0xA2BE wire count == 1");
  }

  private static void verifyAppliesVisibility(Database db, P12WaveStateDao dao) throws Exception {
    exec(
        db,
        "INSERT INTO p12_mentor_binding(id, regist_id, mentor_id, apprentice_id, status, title, message, time_type, updated_at) VALUES"
            + "(10,1,101,201,'PENDING','OkTitle','OkMsg',1,2000),"
            + "(11,1,101,202,'PENDING','DelPupil','Msg',1,2001),"
            + "(12,1,101,203,'PENDING','BanPupil','Msg',1,2002),"
            + "(13,2,102,201,'PENDING','DelMentor','Msg',1,2003),"
            + "(14,3,103,201,'PENDING','BanMentor','Msg',1,2004)");

    PageResult<MentorApplyRow> mentorView = MentorReadModel.listAppliesPage(dao, 101L, 1, 10);
    check(mentorView.totalCount() == 1, "mentor apply totalCount excludes deleted/banned pupils");
    check(mentorView.items().size() == 1, "mentor apply items size == 1");
    check(mentorView.items().get(0).applyId() == 10L, "mentor sees only normal apply 10");

    PageResult<MentorApplyRow> pupilView = MentorReadModel.listAppliesPage(dao, 201L, 1, 10);
    check(pupilView.totalCount() == 1, "pupil apply totalCount excludes deleted/banned mentors");
    check(pupilView.items().size() == 1, "pupil apply items size == 1");
    check(pupilView.items().get(0).applyId() == 10L, "pupil sees only apply 10 to NormalMentor");

    byte[] req = new PacketWriter().u16(1).u16(10).toByteArray();
    PacketReader ar =
        new PacketReader(
            dispatchRaw(
                db, makeSession(101, 1L, "normal_m1"), P12FriendMentorService.OP_MENTOR_APPLY_LIST, req));
    check(ar.u32() == 0L, "0xB2C2 Result == 0");
    check(ar.u16() == 16407 && ar.u16() == 14652, "0xB2C2 array header");
    check(ar.u32() == 1L, "0xB2C2 wire count == 1");

    boolean approved = P12FriendMentorService.replyMentor(dao, 101L, 10L, true);
    check(approved, "normal visible apply 10 can be approved via replyMentor");
  }

  private static void verifyLeaderboardVisibilityAndGraduatedApprenticeRetention(
      Database db, P12WaveStateDao dao) throws Exception {
    exec(db, "DELETE FROM p12_mentor_binding");
    exec(
        db,
        "INSERT INTO p12_mentor_binding(id, regist_id, mentor_id, apprentice_id, status, milestone_points, graduation_claimed, updated_at) VALUES"
            + "(20,2,102,201,'GRADUATED',900,1,3000),"
            + "(21,3,103,201,'GRADUATED',800,1,3001),"
            + "(22,1,101,204,'GRADUATED',300,1,3002),"
            + "(23,1,101,205,'GRADUATED',200,1,3003),"
            + "(24,0,104,201,'ACTIVE',100,0,3004)");

    List<MentorRankEntry> top = MentorReadModel.topMentorRanks(dao, 10);
    check(top.size() == 2, "topMentorRanks excludes deleted/banned mentors -> 2 mentors");
    check(top.get(0).rank() == 1 && top.get(0).mentorId() == 101L, "rank 1 is NormalMentor 101");
    check(
        top.get(0).totalMilestonePoints() == 500L && top.get(0).graduatedCount() == 2,
        "NormalMentor retains points & graduations from later-deleted/banned apprentices");
    check(
        top.get(1).rank() == 2 && top.get(1).mentorId() == 104L,
        "rank 2 is SecondNormalMentor 104");

    MentorRankEntry self101 = MentorReadModel.findMentorRank(dao, 101L);
    MentorRankEntry self104 = MentorReadModel.findMentorRank(dao, 104L);
    check(self101 != null && self101.rank() == 1, "findMentorRank(101) == rank 1");
    check(self104 != null && self104.rank() == 2, "findMentorRank(104) == rank 2");
    check(MentorReadModel.findMentorRank(dao, 102L) == null, "deleted mentor excluded from self rank");
    check(MentorReadModel.findMentorRank(dao, 103L) == null, "banned mentor excluded from self rank");

    List<L004MentorRankQueryService.MentorRankRow> l004Top =
        L004MentorRankQueryService.topMentorRanks(dao, 10);
    check(l004Top.size() == top.size(), "topMentorRanks count matches L004MentorRankQueryService");
    check(
        l004Top.get(0).mentorId() == top.get(0).mentorId()
            && l004Top.get(1).mentorId() == top.get(1).mentorId(),
        "topMentorRanks ordering aligns with L004MentorRankQueryService");

    PacketReader topWire =
        new PacketReader(
            dispatchRaw(
                db,
                makeSession(101, 1L, "normal_m1"),
                org.jfzr.pvp.RankingPersistenceService.OP_MENTOR_TOP100,
                new byte[0]));
    check(topWire.u32() == 0L, "0x2671 Result == 0");
    topWire.u16();
    topWire.u16();
    check(topWire.u32() == 2L, "0x2671 wire list excludes deleted/banned mentors -> 2");

    PacketReader selfDeletedWire =
        new PacketReader(
            dispatchRaw(
                db,
                makeSession(102, 2L, "deleted_m2"),
                org.jfzr.pvp.RankingPersistenceService.OP_MENTOR_MY,
                new byte[0]));
    check(selfDeletedWire.u32() == 0L, "0x7FA3 deleted mentor Result == 0");
    selfDeletedWire.u16();
    selfDeletedWire.u16();
    check(selfDeletedWire.u32() == 0L, "0x7FA3 deleted mentor returns 0 entries");
  }

  private static void verifyOrphanCharacterExcluded(Database db, P12WaveStateDao dao)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("PRAGMA foreign_keys = OFF");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, delete_at) VALUES"
              + "(199,99999,0,'OrphanMentor',1,75,NULL)");
      st.execute("PRAGMA foreign_keys = ON");
    }
    exec(
        db,
        "INSERT INTO p12_mentor_registration(id, character_id, actor_name, title, message, time_type, active, updated_at) VALUES"
            + "(99,199,'OrphanMentor','OrphanT','OrphanM',1,1,5000)");
    exec(
        db,
        "INSERT INTO p12_mentor_binding(id, regist_id, mentor_id, apprentice_id, status, milestone_points, graduation_claimed, updated_at) VALUES"
            + "(99,99,199,201,'GRADUATED',9999,1,5000)");

    PageResult<MentorEnrollmentRow> regs = MentorReadModel.listRegistrationsPage(dao, 1, 10);
    check(
        regs.totalCount() == 1 && regs.items().get(0).playerId() == 101L,
        "orphan character without matching account is excluded from registrations");
    check(
        MentorReadModel.findMentorRank(dao, 199L) == null,
        "orphan character without matching account is excluded from leaderboard");
  }

  private static void verifyMinimalSchemaNoIdentityTables() throws Exception {
    Path tmp = Files.createTempFile("mentor-vis-min-noid-", ".db");
    try {
      Database db = new Database(tmp.toString());
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open()) {
        P12FriendMentorService.ensureMentorSchema(conn);
      }
      exec(
          db,
          "INSERT INTO p12_mentor_registration(id, character_id, actor_name, active, updated_at) VALUES"
              + "(1,301,'MinMentor',1,100)");
      exec(
          db,
          "INSERT INTO p12_mentor_binding(id, regist_id, mentor_id, apprentice_id, status, milestone_points, graduation_claimed, updated_at) VALUES"
              + "(1,1,301,401,'GRADUATED',200,1,100),"
              + "(2,1,301,402,'PENDING',0,0,101)");

      List<MentorRankEntry> top = MentorReadModel.topMentorRanks(dao, 10);
      check(top.size() == 1 && top.get(0).mentorId() == 301L, "minimal DB topMentorRanks works");
      MentorRankEntry self = MentorReadModel.findMentorRank(dao, 301L);
      check(self != null && self.rank() == 1, "minimal DB findMentorRank works");
      PageResult<MentorEnrollmentRow> regs = MentorReadModel.listRegistrationsPage(dao, 1, 10);
      check(regs.totalCount() == 1 && regs.items().size() == 1, "minimal DB registrations works");
      PageResult<MentorApplyRow> applies = MentorReadModel.listAppliesPage(dao, 301L, 1, 10);
      check(applies.totalCount() == 1 && applies.items().size() == 1, "minimal DB applies works");
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  private static void verifyPartialSchemaCharacterWithoutAccount() throws Exception {
    Path tmp = Files.createTempFile("mentor-vis-char-only-", ".db");
    try {
      Database db = new Database(tmp.toString());
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open()) {
        P12FriendMentorService.ensureMentorSchema(conn);
      }
      exec(
          db,
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, name TEXT, class_id INTEGER, level INTEGER, delete_at TEXT)");
      exec(
          db,
          "INSERT INTO game_character(id, name, class_id, level, delete_at) VALUES"
              + "(501,'AliveMentor',1,75,NULL),"
              + "(502,'DeadMentor',1,75,'2026-01-01T00:00:00Z'),"
              + "(601,'AlivePupil',2,25,NULL),"
              + "(602,'AlivePupil2',2,25,NULL)");
      exec(
          db,
          "INSERT INTO p12_mentor_registration(id, character_id, actor_name, active, updated_at) VALUES"
              + "(1,501,'AliveMentor',1,100),(2,502,'DeadMentor',1,101)");
      exec(
          db,
          "INSERT INTO p12_mentor_binding(id, regist_id, mentor_id, apprentice_id, status, milestone_points, graduation_claimed, updated_at) VALUES"
              + "(1,1,501,601,'GRADUATED',150,1,100),"
              + "(2,2,502,601,'GRADUATED',500,1,101),"
              + "(3,1,501,602,'PENDING',0,0,102),"
              + "(4,2,502,602,'PENDING',0,0,103)");

      PageResult<MentorEnrollmentRow> regs = MentorReadModel.listRegistrationsPage(dao, 1, 10);
      check(
          regs.totalCount() == 1 && regs.items().get(0).playerId() == 501L,
          "char-only DB filters deleted mentor in registrations");
      PageResult<MentorApplyRow> applies = MentorReadModel.listAppliesPage(dao, 602L, 1, 10);
      check(
          applies.totalCount() == 1 && applies.items().get(0).applyId() == 3L,
          "char-only DB filters deleted mentor in applies");
      List<MentorRankEntry> top = MentorReadModel.topMentorRanks(dao, 10);
      check(
          top.size() == 1 && top.get(0).mentorId() == 501L && top.get(0).rank() == 1,
          "char-only DB filters deleted mentor in topMentorRanks");
      check(
          MentorReadModel.findMentorRank(dao, 502L) == null,
          "char-only DB filters deleted mentor in findMentorRank");
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  public static void main(String[] args) throws Exception {
    Path fullDbPath = Files.createTempFile("mentor-vis-full-", ".db");
    try (Database db = new Database(fullDbPath.toString())) {
      try {
        P12WaveStateDao dao = new P12WaveStateDao(db);
        seedFullSchema(db);
        verifyRegistrationsVisibility(db, dao);
        verifyAppliesVisibility(db, dao);
        verifyLeaderboardVisibilityAndGraduatedApprenticeRetention(db, dao);
        verifyOrphanCharacterExcluded(db, dao);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      Files.deleteIfExists(fullDbPath);
    }
    verifyMinimalSchemaNoIdentityTables();
    verifyPartialSchemaCharacterWithoutAccount();
    System.out.println(
        "PASS: MentorReadModelVisibilityRegression (" + assertions + " assertions)");
  }
}
