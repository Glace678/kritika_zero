// 【模块职责】对抗回归验证师徒列表单帧字节预算裁剪、分页上限钳制与留言板账号级发帖冷却及 24h 配额。
// 【上游入口与下游输出】在临时 SQLite 库中通过 P12WaveRouter 协议入口与 MentorReadModel 编码器校验组帧长度与反序列化。
// 【线程模型与不变量】单线程顺序执行并使用可控时钟，结束后恢复系统时钟并清理临时数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 MentorReadModel 列表编码或 P12FriendMentorService 留言板限流后运行本回归类。

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.MentorReadModel.MentorApplyRow;
import org.jfzr.feature.MentorReadModel.MentorBoardRow;
import org.jfzr.feature.MentorReadModel.MentorEnrollmentRow;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class MentorListFrameBudgetAndRateLimitRegression {
  private static int assertions;

  private static final class MutableClock extends Clock {
    long epochSec = 1_761_000_000L;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochSecond(epochSec);
    }
  }

  private MentorListFrameBudgetAndRateLimitRegression() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void expectRejectCode(Runnable op, String expectedCode, String msg) {
    try {
      op.run();
    } catch (BusinessRejectionException ex) {
      check(
          expectedCode.equals(ex.getMessage()),
          msg + " (expected=" + expectedCode + ", actual=" + ex.getMessage() + ")");
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException(" + expectedCode + "): " + msg);
  }

  private static Session makeSession(int characterId, long accountId, String login) {
    Session s = new Session("mentor-budget-" + characterId, null, null);
    s.characterId(characterId);
    s.playerSerial(60000 + characterId);
    s.accountId(accountId);
    s.account(login);
    return s;
  }

  private static Packet dispatchPacket(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(sink.size() == 1, "expected 1 reply for opcode 0x" + Integer.toHexString(opcode));
    return sink.get(0);
  }

  private static boolean accepted(int c2sOpcode, Packet reply) {
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(c2sOpcode), reply.body());
    Object res = decoded.get("Result");
    return res instanceof Boolean b ? b : ((Number) res).intValue() == 0;
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static String readWireWstring(PacketReader reader) {
    int units = reader.u16();
    check(units >= 1 && units * 2 <= reader.remaining(), "valid wstring units=" + units);
    byte[] raw = reader.bytes(units * 2);
    check(raw[raw.length - 1] == 0 && raw[raw.length - 2] == 0, "null-terminated wstring");
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static int decodeBoardListFrame(byte[] body, int expectedPage, int expectedPageSize, int expectedTotalPages) {
    PacketReader r = new PacketReader(body);
    check(r.u32() == 0L, "0xBF3E Result == 0");
    check(r.u16() == 34631 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "0xBF3E array header");
    int count = (int) r.u32();
    for (int i = 0; i < count; i++) {
      check(
          r.u16() == P12BinaryWireCodec.itemTag16(i)
              && r.u16() == MentorReadModel.MENTOR_BOARD_ENTRY_TYPE16,
          "0xBF3E item header " + i);
      r.u64(); // postId
      r.u64(); // authorId
      readWireWstring(r); // authorName
      readWireWstring(r); // title
      readWireWstring(r); // content
      check(
          r.u16() == MentorReadModel.BOARD_CREATED_TIME_TAG16
              && r.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
          "0xBF3E datetime header " + i);
      r.u64(); // createdAt
    }
    check(r.u16() == expectedPage, "0xBF3E Page == " + expectedPage);
    check(r.u16() == expectedPageSize, "0xBF3E PageSize == " + expectedPageSize);
    check(r.u32() == expectedTotalPages, "0xBF3E TotalPageCount == " + expectedTotalPages);
    check(r.remaining() == 0, "0xBF3E no trailing bytes");
    return count;
  }

  private static int decodeEnrollmentListFrame(
      byte[] body,
      int expectedArrayTag,
      int expectedPage,
      int expectedPageSize,
      int expectedTotalPages) {
    PacketReader r = new PacketReader(body);
    check(r.u32() == 0L, "enrollment list Result == 0");
    check(
        r.u16() == expectedArrayTag && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG,
        "enrollment list array header");
    int count = (int) r.u32();
    for (int i = 0; i < count; i++) {
      check(
          r.u16() == P12BinaryWireCodec.itemTag16(i)
              && r.u16() == MentorReadModel.ENROLLMENT_INFO_TYPE16,
          "enrollment item header " + i);
      r.u64(); // primaryId
      r.u64(); // playerId
      readWireWstring(r); // classType
      readWireWstring(r); // characterName
      readWireWstring(r); // title
      readWireWstring(r); // message
      r.u32(); // level
      r.u16(); // timeType
      r.u64(); // villageDps
      r.u8(); // overCome
      check(
          r.u16() == MentorReadModel.EXPIRED_TIME_TAG16
              && r.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
          "enrollment expiredTime header " + i);
      r.u64(); // expiredTime
    }
    check(r.u16() == expectedPage, "enrollment Page == " + expectedPage);
    check(r.u16() == expectedPageSize, "enrollment PageSize == " + expectedPageSize);
    check(r.u32() == expectedTotalPages, "enrollment TotalPageCount == " + expectedTotalPages);
    check(r.remaining() == 0, "enrollment no trailing bytes");
    return count;
  }

  private static void seed(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open()) {
      P12FriendMentorService.ensureMentorSchema(conn);
      MentorGraduation.ensureClaimSchema(conn);
    }
    StringBuilder accSql = new StringBuilder("INSERT INTO account(id,login,password_hash,banned) VALUES ");
    StringBuilder charSql =
        new StringBuilder(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) VALUES ");
    for (int i = 1; i <= 52; i++) {
      if (i > 1) {
        accSql.append(',');
        charSql.append(',');
      }
      accSql.append('(').append(i).append(",'acc_").append(i).append("','',0)");
      int level = i <= 50 ? 70 : 30;
      charSql
          .append('(')
          .append(i)
          .append(',')
          .append(i)
          .append(",0,'Hero_")
          .append(i)
          .append("',1,")
          .append(level)
          .append(",10000,NULL)");
    }
    // Add an alt character (id=101) under account 51 to verify account-level rate limit
    charSql.append(",(101,51,1,'Hero_51_Alt',2,35,5000,NULL)");
    exec(db, accSql.toString());
    exec(db, charSql.toString());
  }

  private static void testBoardListFrameBudgetAndPageClamp(Database db, P12WaveStateDao dao)
      throws Exception {
    String fullTitle = "师".repeat(P12FriendMentorService.MAX_MENTOR_TITLE_LENGTH);
    String fullContent = "徒".repeat(P12FriendMentorService.MAX_BOARD_CONTENT_LENGTH);
    for (int i = 1; i <= 30; i++) {
      P12FriendMentorService.postBoard(dao, i, 0L, fullTitle, fullContent);
    }

    Session viewer = makeSession(1, 1L, "acc_1");
    byte[] reqPage1Size50 = new PacketWriter().u16(1).u16(50).toByteArray();
    Packet reply =
        dispatchPacket(db, viewer, P12FriendMentorService.OP_MENTOR_BOARD_LIST, reqPage1Size50);
    byte[] frame =
        FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, reply.opcode(), reply.body());
    check(
        frame.length <= FrameCodec.MAX_FRAME_U16,
        "0xBF3E pageSize=50 frame fits MAX_FRAME_U16, got " + frame.length);
    int decodedCount =
        decodeBoardListFrame(
            reply.body(), 1, MentorReadModel.MAX_BOARD_PAGE_SIZE, 2);
    check(
        decodedCount == MentorReadModel.MAX_BOARD_PAGE_SIZE,
        "0xBF3E clamped pageSize=50 to " + MentorReadModel.MAX_BOARD_PAGE_SIZE);

    // Direct encodeBoardList with 30 full-length rows (~68 KB) must truncate cleanly within budget
    List<MentorBoardRow> thirtyFullRows = new ArrayList<>(30);
    for (int i = 1; i <= 30; i++) {
      thirtyFullRows.add(
          new MentorBoardRow(i, 0L, i, "AuthorName_" + i, fullTitle, fullContent, 1_761_000_000L));
    }
    ContainerPayload truncated = MentorReadModel.encodeBoardList(thirtyFullRows);
    check(
        truncated.arrayItems().size() > 0 && truncated.arrayItems().size() < 30,
        "encodeBoardList truncated 30 full rows cleanly, count=" + truncated.arrayItems().size());
    Map<String, Object> overrides = new HashMap<>();
    overrides.put("Page", 1);
    overrides.put("PageSize", 30);
    overrides.put("TotalPageCount", 1);
    overrides.put("BoardList", truncated);
    Packet directPkt =
        P12BinaryWireCodec.encodeReply(
            P12BinaryWireCodec.route(P12FriendMentorService.OP_MENTOR_BOARD_LIST), overrides);
    byte[] directFrame =
        FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, directPkt.opcode(), directPkt.body());
    check(
        directFrame.length <= FrameCodec.MAX_FRAME_U16,
        "direct truncated board frame <= 65535, got " + directFrame.length);
    int directDecodedCount = decodeBoardListFrame(directPkt.body(), 1, 30, 1);
    check(
        directDecodedCount == truncated.arrayItems().size(),
        "direct truncated board frame deserializes exact emitted count");

    // Edge case: single oversized row must still emit 1 item to avoid empty-page stall
    MentorBoardRow oversized =
        new MentorBoardRow(999L, 0L, 1L, "Legacy", "T", "X".repeat(30_000), 1_761_000_000L);
    ContainerPayload single = MentorReadModel.encodeBoardList(List.of(oversized, thirtyFullRows.get(0)));
    check(single.arrayItems().size() == 1, "single oversized board row still emits 1 entry");
  }

  private static void testEnrollmentAndApplyListFrameBudgetAndPageClamp(
      Database db, P12WaveStateDao dao) throws Exception {
    String fullTitle = "招".repeat(P12FriendMentorService.MAX_MENTOR_TITLE_LENGTH);
    String fullMsg = "募".repeat(P12FriendMentorService.MAX_MENTOR_MESSAGE_LENGTH);
    for (int i = 1; i <= 50; i++) {
      P12FriendMentorService.registerMentor(dao, i, "Hero_" + i, 1, fullTitle, fullMsg);
    }

    Session viewer = makeSession(51, 51L, "acc_51");
    byte[] reqPage1Size50 = new PacketWriter().u16(1).u16(50).toByteArray();
    Packet reply =
        dispatchPacket(db, viewer, P12FriendMentorService.OP_MENTOR_REGIST_LIST, reqPage1Size50);
    byte[] frame =
        FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, reply.opcode(), reply.body());
    check(
        frame.length <= FrameCodec.MAX_FRAME_U16,
        "0xA2BE pageSize=50 frame fits MAX_FRAME_U16, got " + frame.length);
    int decodedCount =
        decodeEnrollmentListFrame(
            reply.body(), 61792, 1, MentorReadModel.MAX_ENROLLMENT_PAGE_SIZE, 2);
    check(
        decodedCount == MentorReadModel.MAX_ENROLLMENT_PAGE_SIZE,
        "0xA2BE clamped pageSize=50 to " + MentorReadModel.MAX_ENROLLMENT_PAGE_SIZE);

    // Direct encodeRegistList & encodeApplyList with 50 full-length rows (~66 KB) must truncate cleanly
    List<MentorEnrollmentRow> fiftyRegistRows = new ArrayList<>(50);
    List<MentorApplyRow> fiftyApplyRows = new ArrayList<>(50);
    long expireMicros = P12FriendMentorService.toAppleMicros(1_761_604_800L);
    for (int i = 1; i <= 50; i++) {
      fiftyRegistRows.add(
          new MentorEnrollmentRow(
              i, i, "WARRIOR", "MentorName_" + i, fullTitle, fullMsg, 70, 1, 0L, true, expireMicros));
      fiftyApplyRows.add(
          new MentorApplyRow(
              i, i, i, "ROGUE", "PupilName_" + i, fullTitle, fullMsg, 30, 1, 0L, false, expireMicros));
    }

    ContainerPayload truncRegist = MentorReadModel.encodeRegistList(fiftyRegistRows);
    check(
        truncRegist.arrayItems().size() > 0 && truncRegist.arrayItems().size() < 50,
        "encodeRegistList truncated 50 full rows cleanly, count=" + truncRegist.arrayItems().size());
    Map<String, Object> regOverrides = new HashMap<>();
    regOverrides.put("Page", 1);
    regOverrides.put("PageSize", 50);
    regOverrides.put("TotalPageCount", 1);
    regOverrides.put("RegistLists", truncRegist);
    Packet regPkt =
        P12BinaryWireCodec.encodeReply(
            P12BinaryWireCodec.route(P12FriendMentorService.OP_MENTOR_REGIST_LIST), regOverrides);
    byte[] regFrame =
        FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, regPkt.opcode(), regPkt.body());
    check(
        regFrame.length <= FrameCodec.MAX_FRAME_U16,
        "direct truncated regist frame <= 65535, got " + regFrame.length);
    check(
        decodeEnrollmentListFrame(regPkt.body(), 61792, 1, 50, 1) == truncRegist.arrayItems().size(),
        "direct truncated regist frame deserializes cleanly");

    ContainerPayload truncApply = MentorReadModel.encodeApplyList(fiftyApplyRows);
    check(
        truncApply.arrayItems().size() > 0 && truncApply.arrayItems().size() < 50,
        "encodeApplyList truncated 50 full rows cleanly, count=" + truncApply.arrayItems().size());
    Map<String, Object> applyOverrides = new HashMap<>();
    applyOverrides.put("Page", 1);
    applyOverrides.put("PageSize", 50);
    applyOverrides.put("TotalPageCount", 1);
    applyOverrides.put("ApplyInfos", truncApply);
    Packet applyPkt =
        P12BinaryWireCodec.encodeReply(
            P12BinaryWireCodec.route(P12FriendMentorService.OP_MENTOR_APPLY_LIST), applyOverrides);
    byte[] applyFrame =
        FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, applyPkt.opcode(), applyPkt.body());
    check(
        applyFrame.length <= FrameCodec.MAX_FRAME_U16,
        "direct truncated apply frame <= 65535, got " + applyFrame.length);
    check(
        decodeEnrollmentListFrame(applyPkt.body(), 16407, 1, 50, 1) == truncApply.arrayItems().size(),
        "direct truncated apply frame deserializes cleanly");
  }

  private static void testBoardPostCooldownAndDailyQuota(
      Database db, P12WaveStateDao dao, MutableClock clock) throws Exception {
    Session acc51Main = makeSession(51, 51L, "acc_51");
    Session acc51Alt = makeSession(101, 51L, "acc_51");
    Session acc52Other = makeSession(52, 52L, "acc_52");

    long firstPostEpoch = clock.epochSec;
    byte[] postBody =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr("RecruitTitle"))
            .bytes(RoleListBuilder.wstr("RecruitBody"))
            .toByteArray();

    // 1. First post succeeds
    check(
        accepted(
            P12FriendMentorService.OP_MENTOR_BOARD_POST,
            dispatchPacket(db, acc51Main, P12FriendMentorService.OP_MENTOR_BOARD_POST, postBody)),
        "first board post by acc_51 accepted");
    long rootPostId =
        scalar(db, "SELECT id FROM p12_mentor_board WHERE author_id=51 ORDER BY id DESC LIMIT 1");
    check(rootPostId > 0L, "root post persisted");

    // 2. Immediate second post or reply from same account (main OR alt) rejected by 60s cooldown
    long countBeforeCooldownReject =
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_board WHERE author_id IN (51,101)");
    check(
        !accepted(
            P12FriendMentorService.OP_MENTOR_BOARD_POST,
            dispatchPacket(db, acc51Main, P12FriendMentorService.OP_MENTOR_BOARD_POST, postBody)),
        "immediate second post by same character rejected");
    check(
        !accepted(
            P12FriendMentorService.OP_MENTOR_BOARD_POST,
            dispatchPacket(db, acc51Alt, P12FriendMentorService.OP_MENTOR_BOARD_POST, postBody)),
        "immediate post by same-account alt rejected");
    byte[] replyBody =
        new PacketWriter().u64(rootPostId).bytes(RoleListBuilder.wstr("SelfReply")).toByteArray();
    check(
        !accepted(
            P12FriendMentorService.OP_MENTOR_BOARD_REPLY,
            dispatchPacket(db, acc51Alt, P12FriendMentorService.OP_MENTOR_BOARD_REPLY, replyBody)),
        "immediate reply by same-account alt rejected");
    expectRejectCode(
        () -> P12FriendMentorService.postBoardForAccount(dao, 51L, 51L, 0L, "T", "C"),
        "mentor_board_post_cooldown_active",
        "direct postBoardForAccount throws mentor_board_post_cooldown_active");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_board WHERE author_id IN (51,101)")
            == countBeforeCooldownReject,
        "cooldown rejections persisted 0 rows");

    // 3. Different account (acc_52) can immediately reply without hitting acc_51 cooldown
    byte[] otherReplyBody =
        new PacketWriter().u64(rootPostId).bytes(RoleListBuilder.wstr("PupilReply")).toByteArray();
    check(
        accepted(
            P12FriendMentorService.OP_MENTOR_BOARD_REPLY,
            dispatchPacket(db, acc52Other, P12FriendMentorService.OP_MENTOR_BOARD_REPLY, otherReplyBody)),
        "different account immediate reply accepted");

    // 4. Advance clock by 59s -> still blocked; +1s (60s total) -> allowed
    clock.epochSec += P12FriendMentorService.BOARD_POST_COOLDOWN_SECONDS - 1L;
    check(
        !accepted(
            P12FriendMentorService.OP_MENTOR_BOARD_POST,
            dispatchPacket(db, acc51Main, P12FriendMentorService.OP_MENTOR_BOARD_POST, postBody)),
        "post still rejected at cooldown-1s");
    clock.epochSec += 1L;
    check(
        accepted(
            P12FriendMentorService.OP_MENTOR_BOARD_REPLY,
            dispatchPacket(db, acc51Alt, P12FriendMentorService.OP_MENTOR_BOARD_REPLY, replyBody)),
        "same-account alt reply accepted once 60s cooldown elapsed");

    // 5. Fill up remaining 24h quota (already have 2 entries for acc_51, add 18 more -> total 20)
    for (int n = 3; n <= P12FriendMentorService.MAX_BOARD_POSTS_PER_ACCOUNT_24H; n++) {
      clock.epochSec += P12FriendMentorService.BOARD_POST_COOLDOWN_SECONDS;
      boolean isReply = (n % 2 == 0);
      if (isReply) {
        check(
            accepted(
                P12FriendMentorService.OP_MENTOR_BOARD_REPLY,
                dispatchPacket(db, acc51Alt, P12FriendMentorService.OP_MENTOR_BOARD_REPLY, replyBody)),
            "quota entry #" + n + " (reply) accepted");
      } else {
        check(
            accepted(
                P12FriendMentorService.OP_MENTOR_BOARD_POST,
                dispatchPacket(db, acc51Main, P12FriendMentorService.OP_MENTOR_BOARD_POST, postBody)),
            "quota entry #" + n + " (post) accepted");
      }
    }
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_board WHERE author_id IN (51,101)")
            == P12FriendMentorService.MAX_BOARD_POSTS_PER_ACCOUNT_24H,
        "acc_51 reached exact 24h quota count=" + P12FriendMentorService.MAX_BOARD_POSTS_PER_ACCOUNT_24H);

    // 6. 21st post/reply after cooldown within 24h window -> rejected by daily quota
    clock.epochSec += P12FriendMentorService.BOARD_POST_COOLDOWN_SECONDS;
    check(
        !accepted(
            P12FriendMentorService.OP_MENTOR_BOARD_POST,
            dispatchPacket(db, acc51Main, P12FriendMentorService.OP_MENTOR_BOARD_POST, postBody)),
        "21st board post within 24h rejected");
    check(
        !accepted(
            P12FriendMentorService.OP_MENTOR_BOARD_REPLY,
            dispatchPacket(db, acc51Alt, P12FriendMentorService.OP_MENTOR_BOARD_REPLY, replyBody)),
        "21st board reply within 24h rejected");
    expectRejectCode(
        () -> P12FriendMentorService.postBoardForAccount(dao, 51L, 51L, 0L, "T", "C"),
        "mentor_board_daily_quota_reached",
        "direct postBoardForAccount throws mentor_board_daily_quota_reached");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_board WHERE author_id IN (51,101)")
            == P12FriendMentorService.MAX_BOARD_POSTS_PER_ACCOUNT_24H,
        "quota rejections persisted 0 rows");

    // 7. Advance clock past 24h from first post -> quota rolls off and posting recovers
    clock.epochSec = firstPostEpoch + P12FriendMentorService.BOARD_POST_WINDOW_SECONDS;
    check(
        accepted(
            P12FriendMentorService.OP_MENTOR_BOARD_POST,
            dispatchPacket(db, acc51Main, P12FriendMentorService.OP_MENTOR_BOARD_POST, postBody)),
        "board post succeeds after 24h rolling window expires");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("mentor-budget-ratelimit-");
    Path dbPath = dir.resolve("mentor-budget.db");
    Clock originalClock = P12FriendMentorService.clock;
    MutableClock clock = new MutableClock();
    P12FriendMentorService.clock = clock;
    try (Database db = new Database(dbPath.toString())) {
      try {
        seed(db);
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        testBoardListFrameBudgetAndPageClamp(db, dao);
        testEnrollmentAndApplyListFrameBudgetAndPageClamp(db, dao);
        testBoardPostCooldownAndDailyQuota(db, dao, clock);
        System.out.println(
            "PASS: MentorListFrameBudgetAndRateLimitRegression assertions=" + assertions);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      P12FriendMentorService.clock = originalClock;
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }
}
