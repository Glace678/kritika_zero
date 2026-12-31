// 【模块职责】回归验证 Loop G15 师徒出师防重、单人团本导演、活动排行、离线封顶与防倒退、Phase9 城镇校验与路由回执。
// 【上游入口与下游输出】在独立临时 SQLite 库中运行，直接调用 org.jfzr.feature 包内各核心模块并断言持久化与回执一致。
// 【线程模型与不变量】严禁触碰正式库；单线程顺序验证事务提交、回滚、幂等与边界拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 G15 任意模块后运行 python3 server-source/build.py 与本回归类。

package org.jfzr.feature;

import io.netty.channel.embedded.EmbeddedChannel;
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
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.social.community.FriendLedger;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class LoopG15MentorRaidOfflinePhase9Regression {
  private static int assertions;

  private static final class MutableClock extends Clock {
    long epochSec = 1_740_000_000L;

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

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void expectReject(Runnable op, String msg) {
    try {
      op.run();
    } catch (BusinessRejectionException | IllegalArgumentException ex) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected rejection: " + msg);
  }

  private static void expectBusinessReject(Runnable op, String expectedCode, String msg) {
    try {
      op.run();
    } catch (BusinessRejectionException ex) {
      check(expectedCode.equals(ex.getMessage()), msg + " (got: " + ex.getMessage() + ")");
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + msg);
  }

  private static void expectRejectCode(Runnable op, String expectedCode, String msg) {
    try {
      op.run();
    } catch (BusinessRejectionException ex) {
      check(expectedCode.equals(ex.getMessage()),
          msg + " (expected=" + expectedCode + ", actual=" + ex.getMessage() + ")");
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException(" + expectedCode + "): " + msg);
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

  private static Packet signed(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + body.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    body[body.length - 2] = (byte) (crc >>> 8);
    body[body.length - 1] = (byte) crc;
    return new Packet(opcode, body);
  }

  private static Packet wirePacket(int opcode, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == opcode)
            .findFirst()
            .orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    return signed(opcode, payload);
  }

  private static void seedCharacters(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    check(
        scalar(
                db,
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_offline_settlement'")
            == 1L,
        "Phase9Endgame.install creates p9_offline_settlement table");
    exec(
        db,
        "INSERT INTO account(id,login,password_hash) VALUES "
            + "(1,'mentor1',''),(2,'pupil1',''),(3,'pupil2',''),(4,'pupil3',''),"
            + "(5,'pupil4',''),(6,'pupil5',''),(7,'pupil6',''),(8,'mentor2','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
            + "(1,1,0,'MentorOne',1,70,10000),"
            + "(2,2,0,'PupilOne',2,20,5000),"
            + "(3,3,0,'PupilTwo',2,25,5000),"
            + "(4,4,0,'PupilThree',2,30,5000),"
            + "(5,5,0,'PupilFour',2,35,5000),"
            + "(6,6,0,'PupilFive',2,40,5000),"
            + "(7,7,0,'PupilSix',2,45,5000),"
            + "(8,8,0,'MentorTwo',1,70,10000)");
  }

  private static void testMentorGraduationAndReadModel(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    long r1 = P12FriendMentorService.registerMentor(dao, 1, "mentor1", 0, "Carry", "Welcome");
    long b1 = P12FriendMentorService.applyMentor(dao, r1, 1, 2);
    check(P12FriendMentorService.replyMentor(dao, 1, b1, true), "accept binding b1");

    // 1. Bilateral milestone reward + reserved key guard + case-insensitive anti-rebind dedup
    P12FriendMentorService.recordMilestone(dao, b1, 50);
    long mGold0 = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long pGold0 = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    expectBusinessReject(
        () -> MentorGraduation.claimMilestoneReward(dao, b1, "GRADUATION", 50, 1000L, 2),
        "reserved_milestone_id",
        "reserved GRADUATION milestone rejected");
    expectBusinessReject(
        () -> MentorGraduation.claimMilestoneReward(dao, b1, "graduation", 50, 1000L, 2),
        "reserved_milestone_id",
        "reserved lowercase graduation milestone rejected");
    expectBusinessReject(
        () -> MentorGraduation.claimMilestoneReward(dao, b1, " Graduation ", 50, 1000L, 2),
        "reserved_milestone_id",
        "reserved whitespace graduation milestone rejected");
    check(
        MentorGraduation.claimMilestoneReward(dao, b1, "MS_50", 50, 1000L, 2),
        "first milestone MS_50 claim succeeds");
    check(
        !MentorGraduation.claimMilestoneReward(dao, b1, "MS_50", 50, 1000L, 2),
        "duplicate MS_50 on same binding rejected");
    check(
        !MentorGraduation.claimMilestoneReward(dao, b1, "ms_50", 50, 1000L, 2),
        "lowercase ms_50 on same binding rejected");
    check(
        !MentorGraduation.claimMilestoneReward(dao, b1, "Ms_50", 50, 1000L, 2),
        "mixed-case Ms_50 on same binding rejected");
    check(
        !MentorGraduation.claimMilestoneReward(dao, b1, " ms_50 ", 50, 1000L, 2),
        "padded lowercase ms_50 on same binding rejected");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=1") == mGold0 + 1000L
            && scalar(db, "SELECT gold FROM game_character WHERE id=2") == pGold0 + 1000L,
        "milestone gold credited once to both");
    check(
        scalar(db, "SELECT n FROM p9_goods WHERE owner=1 AND item='P9_Essence'") == 2L
            && scalar(db, "SELECT n FROM p9_goods WHERE owner=2 AND item='P9_Essence'") == 2L,
        "milestone essence credited once to both");

    // Break and re-bind same pair -> cooldown blocks immediate re-apply; after cooldown expires cannot re-claim MS_50
    P12FriendMentorService.breakMentorBinding(dao, 2, b1);
    expectRejectCode(
        () -> P12FriendMentorService.applyMentor(dao, r1, 1, 2),
        "mentor_unbind_cooldown_active",
        "immediate re-apply blocked during unbind cooldown");
    exec(db, "UPDATE p12_mentor_cooldown SET cooldown_until=0 WHERE character_id IN (1,2)");
    long b2 = P12FriendMentorService.applyMentor(dao, r1, 1, 2);
    check(P12FriendMentorService.replyMentor(dao, 1, b2, true), "re-bind same pair");
    P12FriendMentorService.recordMilestone(dao, b2, 100);
    check(
        !MentorGraduation.claimMilestoneReward(dao, b2, "MS_50", 50, 1000L, 2),
        "re-bound pair cannot re-claim MS_50");
    check(
        !MentorGraduation.claimMilestoneReward(dao, b2, "ms_50", 50, 1000L, 2),
        "re-bound pair cannot re-claim lowercase ms_50");
    check(
        !MentorGraduation.claimMilestoneReward(dao, b2, "Ms_50", 50, 1000L, 2),
        "re-bound pair cannot re-claim mixed-case Ms_50");
    check(
        !MentorGraduation.claimMilestoneReward(dao, b2, " ms_50 ", 50, 1000L, 2),
        "re-bound pair cannot re-claim padded ms_50");
    exec(
        db,
        "INSERT INTO p12_mentor_reward_claim("
            + "mentor_id,apprentice_id,milestone_id,binding_id,claimed_at) "
            + "VALUES(1,2,'ms_legacy',"
            + b2
            + ",1740000000)");
    check(
        !MentorGraduation.claimMilestoneReward(dao, b2, "MS_LEGACY", 50, 1000L, 2),
        "legacy lowercase claim row blocks uppercase replay");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=1") == mGold0 + 1000L
            && scalar(db, "SELECT gold FROM game_character WHERE id=2") == pGold0 + 1000L,
        "re-bound case-variant attempts do not grant extra gold");
    check(
        scalar(db, "SELECT n FROM p9_goods WHERE owner=1 AND item='P9_Essence'") == 2L
            && scalar(db, "SELECT n FROM p9_goods WHERE owner=2 AND item='P9_Essence'") == 2L,
        "re-bound case-variant attempts do not grant extra essence");

    // 2. Graduation requires apprentice level >= 60, then rollback on gold cap, then success
    check(
        !MentorGraduation.claim(dao, b2),
        "apprentice below level 60 cannot bypass graduation level gate");
    exec(db, "UPDATE game_character SET level=60 WHERE id=2");
    long mGoldBeforeGrad = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long pGoldBeforeGrad = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    exec(
        db,
        "UPDATE game_character SET level=60, gold="
            + (Integer.MAX_VALUE - P12FriendMentorService.GRADUATION_GOLD + 1)
            + " WHERE id=2");
    expectReject(() -> MentorGraduation.claim(dao, b2), "gold cap rolls back graduation");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=1") == mGoldBeforeGrad,
        "mentor gold rolled back on pupil cap");
    exec(db, "UPDATE game_character SET gold=" + pGoldBeforeGrad + " WHERE id=2");
    check(MentorGraduation.claim(dao, b2), "graduation succeeds after restoring gold room");
    check(!MentorGraduation.claim(dao, b2), "double graduation on same binding rejected");

    // Re-bind with another mentor after graduating -> permanently blocked at applyMentor
    exec(db, "UPDATE game_character SET level=30 WHERE id=2");
    long r2 = P12FriendMentorService.registerMentor(dao, 8, "mentor2", 0, "Carry2", "Hi");
    expectRejectCode(
        () -> P12FriendMentorService.applyMentor(dao, r2, 8, 2),
        "apprentice_already_graduated",
        "graduated apprentice permanently blocked from applying to another mentor");

    // 3. Level-threshold auto graduation requires non-zero milestone points (level >= 60 + milestones)
    long bLevel = P12FriendMentorService.applyMentor(dao, r2, 8, 3);
    check(P12FriendMentorService.replyMentor(dao, 8, bLevel, true), "bind pupil3 to mentor2");
    check(
        !MentorGraduation.autoGraduateOnLevelUp(dao, 3, 59),
        "level 59 does not auto-graduate");
    exec(db, "UPDATE game_character SET level=60 WHERE id=3");
    long m2GoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=8");
    check(
        !MentorGraduation.autoGraduateOnLevelUp(dao, 3, 60),
        "level 60 with 0 milestone points does not auto-graduate");
    check(
        !MentorGraduation.checkAutoGraduation(dao, 3),
        "checkAutoGraduation with 0 milestone points returns false");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=8") == m2GoldBefore,
        "0-milestone level-60 check grants no mentor gold");
    P12FriendMentorService.recordMilestone(dao, bLevel, P12FriendMentorService.GRADUATION_POINTS);
    check(
        MentorGraduation.autoGraduateOnLevelUp(dao, 3, 60),
        "level 60 with required milestones triggers auto-graduation");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=8")
            == m2GoldBefore + P12FriendMentorService.GRADUATION_GOLD,
        "auto-graduation grants mentor gold");
    check(
        !MentorGraduation.checkAutoGraduation(dao, 3),
        "auto-graduation is idempotent");

    // Graduated pair (both sides have active capacity) and reverse pair are rejected
    check(!MentorReadModel.canBind(dao, 8, 3), "graduated pair rejected by canBind");
    check(!MentorReadModel.canBind(dao, 3, 8), "reverse graduated pair rejected by canBind");
    expectRejectCode(
        () -> MentorReadModel.validateCapacity(dao, 8, 3),
        "mentor_pair_already_bound",
        "graduated pair rejected by validateCapacity");
    expectRejectCode(
        () -> MentorReadModel.validateCapacity(dao, 3, 8),
        "mentor_pair_already_bound",
        "reverse graduated pair rejected by validateCapacity");

    // 4. Mentor/Apprentice capacity limits & paginated read-model consistency
    for (long pupilId : new long[] {4, 5}) {
      check(MentorReadModel.canBind(dao, 1, pupilId), "mentor1 has capacity for " + pupilId);
      long bid = P12FriendMentorService.applyMentor(dao, r1, 1, pupilId);
      check(P12FriendMentorService.replyMentor(dao, 1, bid, true), "accept pupil " + pupilId);
    }
    // Bind 3rd active apprentice (ungraduated level-45 pupil 7)
    long third = P12FriendMentorService.applyMentor(dao, r1, 1, 7);
    check(P12FriendMentorService.replyMentor(dao, 1, third, true), "3rd active apprentice");
    check(MentorReadModel.countActiveApprentices(dao, 1) == 3, "mentor1 active count == 3");
    check(!MentorReadModel.canBind(dao, 1, 2), "mentor1 at cap rejected by canBind");
    expectReject(() -> MentorReadModel.validateCapacity(dao, 1, 2), "mentor cap enforced");
    expectReject(() -> MentorReadModel.validateCapacity(dao, 8, 4), "apprentice cap enforced");

    var allBindings = MentorReadModel.listBindings(dao, 1);
    var p1 = MentorReadModel.listBindingsPage(dao, 1, 1, 3);
    var p2 = MentorReadModel.listBindingsPage(dao, 1, 2, 3);
    var pOut = MentorReadModel.listBindingsPage(dao, 1, 99, 3);
    check(p1.totalCount() == allBindings.size(), "paginated totalCount matches real bindings");
    check(
        p1.items().size() == 3 && p2.items().size() == allBindings.size() - 3,
        "page slices consistent");
    check(pOut.items().isEmpty() && pOut.totalCount() == allBindings.size(), "out-of-range page empty");

    // 5. Pair-uniqueness alignment (BROKEN allowed, PENDING blocked) and read-model input guards
    check(MentorReadModel.canBind(dao, 8, 2), "BROKEN-only pair allowed by canBind");
    MentorReadModel.validateCapacity(dao, 8, 2);
    assertions++;
    check(MentorReadModel.canBind(dao, 2, 8), "reverse BROKEN-only pair allowed by canBind");
    MentorReadModel.validateCapacity(dao, 2, 8);
    assertions++;

    long pendingBid = P12FriendMentorService.applyMentor(dao, r2, 8, 6);
    check(pendingBid > 0, "created pending binding for pair (8,6)");
    check(!MentorReadModel.canBind(dao, 8, 6), "PENDING pair rejected by canBind");
    check(!MentorReadModel.canBind(dao, 6, 8), "reverse PENDING pair rejected by canBind");
    expectRejectCode(
        () -> MentorReadModel.validateCapacity(dao, 8, 6),
        "mentor_pair_already_bound",
        "PENDING pair rejected by validateCapacity");
    expectRejectCode(
        () -> MentorReadModel.validateCapacity(dao, 6, 8),
        "mentor_pair_already_bound",
        "reverse PENDING pair rejected by validateCapacity");

    expectRejectCode(
        () -> MentorReadModel.listBindings(null, 1),
        "invalid_mentor_actor",
        "listBindings rejects null dao");
    expectRejectCode(
        () -> MentorReadModel.listBindings(dao, 0),
        "invalid_mentor_actor",
        "listBindings rejects zero actorId");
    expectRejectCode(
        () -> MentorReadModel.listBindings(dao, -1),
        "invalid_mentor_actor",
        "listBindings rejects negative actorId");

    var nullArgsPage =
        MentorReadModel.listIdsWithArgs(
            dao, "SELECT id FROM p12_mentor_binding", 1, 10, (Object[]) null);
    check(
        nullArgsPage.totalCount() >= allBindings.size() && !nullArgsPage.items().isEmpty(),
        "listIdsWithArgs handles null varargs without NPE");
  }

  private static void testSoloRaidAndActivityRank(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    String wk1 = SoloRaidDirector.weekKey(Instant.parse("2026-12-28T10:00:00Z"));
    String wk2 = SoloRaidDirector.weekKey(Instant.parse("2027-01-04T10:00:00Z"));
    check(!wk1.equals(wk2), "distinct ISO weeks");
    check(!SoloRaidDirector.isWeeklyLocked(dao, 1, "RgRd01", wk1), "not locked initially");
    check(SoloRaidDirector.queryRunState(dao, 1, "RgRd01", wk1) == null, "no run initially");

    var s0 = SoloRaidDirector.startRun(dao, 1, "RgRd01", 3, wk1);
    check(s0.currentPhase() == 1 && "IN_PROGRESS".equals(s0.status()), "start at phase 1");
    expectReject(
        () -> SoloRaidDirector.advancePhase(dao, 1, "RgRd01", 2, wk1),
        "cannot skip phase 1 to 2");

    var s1 = SoloRaidDirector.advancePhase(dao, 1, "RgRd01", 1, wk1);
    check(s1.currentPhase() == 2 && !s1.weeklyLocked(), "advanced to phase 2");

    var failed = SoloRaidDirector.failPhase(dao, 1, "RgRd01", wk1);
    check("FAILED".equals(failed.status()) && failed.failCount() == 1, "recorded failure");
    expectReject(
        () -> SoloRaidDirector.advancePhase(dao, 1, "RgRd01", 2, wk1),
        "cannot advance while failed");

    var retried = SoloRaidDirector.retryPhase(dao, 1, "RgRd01", wk1, 2);
    check(
        "IN_PROGRESS".equals(retried.status())
            && retried.currentPhase() == 2
            && retried.retryCount() == 1,
        "retry resumes same phase");

    SoloRaidDirector.failPhase(dao, 1, "RgRd01", wk1);
    SoloRaidDirector.retryPhase(dao, 1, "RgRd01", wk1, 2);
    SoloRaidDirector.failPhase(dao, 1, "RgRd01", wk1);
    expectReject(
        () -> SoloRaidDirector.retryPhase(dao, 1, "RgRd01", wk1, 2),
        "retry cap enforced");
    // Allow 3rd retry with default cap 3, then clear phases 2 and 3
    SoloRaidDirector.retryPhase(dao, 1, "RgRd01", wk1, 3);
    SoloRaidDirector.advancePhase(dao, 1, "RgRd01", 2, wk1);
    var cleared = SoloRaidDirector.advancePhase(dao, 1, "RgRd01", 3, wk1);
    check("CLEARED".equals(cleared.status()) && cleared.weeklyLocked(), "final phase clears & locks");
    check(SoloRaidDirector.isWeeklyLocked(dao, 1, "RgRd01", wk1), "weekly lock persisted");
    expectReject(
        () -> SoloRaidDirector.startRun(dao, 1, "RgRd01", 3, wk1),
        "weekly lock prevents re-entry same week");
    var nextWeek = SoloRaidDirector.startRun(dao, 1, "RgRd01", 3, wk2);
    check(nextWeek.currentPhase() == 1 && !nextWeek.weeklyLocked(), "next week unlocked");
    testSoloRaidKeyNormalizationAndRestart(dao, db, wk1);
    testSoloMultiWeeklyLockXmlAndReadOnly(dao, db);
    testSoloRaidRewardInventoryAndRollback(dao, db);

    // Activity ranking accumulation & consistency
    check(PartyAndRankActivity.topActivityRanks(dao, "EVENT_WINTER", 10).isEmpty(), "empty rank list");
    check(PartyAndRankActivity.queryMyActivityRank(dao, "EVENT_WINTER", 1) == null, "empty my rank");
    PartyAndRankActivity.addActivityScore(dao, "EVENT_WINTER", 1, "MentorOne", 100);
    PartyAndRankActivity.addActivityScore(dao, "EVENT_WINTER", 2, "PupilOne", 250);
    PartyAndRankActivity.addActivityScore(dao, "EVENT_WINTER", 1, "MentorOne", 200);
    PartyAndRankActivity.addActivityScore(dao, "EVENT_WINTER", 3, "PupilTwo", 250);
    expectReject(
        () -> PartyAndRankActivity.addActivityScore(dao, "EVENT_WINTER", 1, "MentorOne", 0),
        "zero delta rejected");
    expectReject(
        () -> PartyAndRankActivity.addActivityScore(dao, "EVENT_WINTER", 1, "MentorOne", Long.MAX_VALUE),
        "overflow delta rejected");

    var top = PartyAndRankActivity.topActivityRanks(dao, "EVENT_WINTER", 10);
    check(top.size() == 3, "3 ranked participants");
    check(top.get(0).characterId() == 1 && top.get(0).score() == 300, "char 1 accumulated 300 -> rank 1");
    for (var entry : top) {
      var mine = PartyAndRankActivity.queryMyActivityRank(dao, "EVENT_WINTER", entry.characterId());
      check(
          mine != null && mine.rank() == entry.rank() && mine.score() == entry.score(),
          "leaderboard and my-rank consistent for char " + entry.characterId());
    }

    testActivityRankCacheDecouplingAndGuards(db, dao);
  }

  private static void testActivityRankCacheDecouplingAndGuards(Database db, P12WaveStateDao dao)
      throws Exception {
    // 1. topActivityRanks rejects non-positive limits and caps > 200
    check(PartyAndRankActivity.topActivityRanks(dao, "EVENT_WINTER", 0).isEmpty(), "limit=0 returns empty");
    check(PartyAndRankActivity.topActivityRanks(dao, "EVENT_WINTER", -5).isEmpty(), "limit=-5 returns empty");
    check(PartyAndRankActivity.topActivityRanks(dao, "EVENT_WINTER", 1).size() == 1, "limit=1 returns top 1");
    for (int i = 1; i <= 205; i++) {
      PartyAndRankActivity.addActivityScore(dao, "EVENT_CAP", i, "CapPlayer" + i, i);
    }
    check(
        PartyAndRankActivity.topActivityRanks(dao, "EVENT_CAP", 250).size() == 200,
        "limit>200 capped at 200");

    // 2. handlePartyAndRaid rejects characterId <= 0 without mutating cache or SQLite
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("g15-party-test", channel, Stage.GAME);
      session.account("pre_char_acc");
      Packet createPkt = new Packet(P12SocialService.OP_PARTY_CREATE, new byte[0]);
      Map<String, Object> zeroOverrides = new HashMap<>();
      PartyAndRankActivity.handlePartyAndRaid(dao, 0, session, "PartySystem", createPkt, zeroOverrides);
      check(Integer.valueOf(1).equals(zeroOverrides.get("Result")), "characterId=0 sets Result=1");
      check(PartyAndRankActivity.currentPartyRoster(0) == null, "characterId=0 not cached in PARTY_ROSTERS");

      Map<String, Object> negOverrides = new HashMap<>();
      PartyAndRankActivity.handlePartyAndRaid(dao, -3, session, "PartySystem", createPkt, negOverrides);
      check(Integer.valueOf(1).equals(negOverrides.get("Result")), "characterId=-3 sets Result=1");
      check(PartyAndRankActivity.currentPartyRoster(-3) == null, "characterId=-3 not cached in PARTY_ROSTERS");
      check(
          scalar(db, "SELECT COUNT(*) FROM p12_party_roster WHERE leader_id <= 0") == 0L,
          "characterId <= 0 writes zero rows to p12_party_roster");
      check(
          scalar(db, "SELECT COUNT(*) FROM p12_player_preferences WHERE character_id <= 0") == 0L,
          "characterId <= 0 writes zero rows to p12_player_preferences");

      // 3. Multi-activity score accumulation does not overwrite PARTY_ROSTERS minigameScore
      Map<String, Object> okOverrides = new HashMap<>();
      PartyAndRankActivity.handlePartyAndRaid(dao, 1, session, "PartySystem", createPkt, okOverrides);
      var rosterBefore = PartyAndRankActivity.currentPartyRoster(1);
      check(rosterBefore != null && rosterBefore.minigameScore() == 0, "char 1 roster initialized with score 0");
      PartyAndRankActivity.addActivityScore(dao, "EVENT_A", 1, "MentorOne", 500);
      PartyAndRankActivity.addActivityScore(dao, "EVENT_B", 1, "MentorOne", 75);
      var rosterAfter = PartyAndRankActivity.currentPartyRoster(1);
      check(
          rosterAfter != null && rosterAfter.minigameScore() == 0,
          "multi-activity addActivityScore does not overwrite PARTY_ROSTERS minigameScore");
      var rankA = PartyAndRankActivity.queryMyActivityRank(dao, "EVENT_A", 1);
      var rankB = PartyAndRankActivity.queryMyActivityRank(dao, "EVENT_B", 1);
      check(rankA != null && rankA.score() == 500, "EVENT_A score preserved independently");
      check(rankB != null && rankB.score() == 75, "EVENT_B score preserved independently");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testSoloRaidKeyNormalizationAndRestart(
      P12WaveStateDao dao, Database db, String lockedWeek) throws Exception {
    // 1. Whitespace-padded keys share the same normalized lock & run state
    check(SoloRaidDirector.isWeeklyLocked(dao, 1, " RgRd01 ", " " + lockedWeek + "\t"),
        "padded key sees existing weekly lock");
    var paddedCleared = SoloRaidDirector.queryRunState(dao, 1, " RgRd01 ", " " + lockedWeek + " ");
    check(paddedCleared != null && "RgRd01".equals(paddedCleared.regionId())
            && lockedWeek.equals(paddedCleared.weekKey()) && paddedCleared.weeklyLocked(),
        "padded queryRunState returns normalized key");
    expectRejectCode(() -> SoloRaidDirector.startRun(dao, 1, " RgRd01 ", 3, " " + lockedWeek + " "),
        "solo_raid_weekly_locked", "padded key cannot bypass weekly lock");
    expectRejectCode(() -> SoloRaidDirector.failPhase(dao, 1, "RgRd01", lockedWeek),
        "solo_raid_weekly_locked", "failPhase rejects cleared weekly-locked run");

    var trimmedStart = SoloRaidDirector.startRun(dao, 2, " RgRd02 ", 1, " 2026-W01 ");
    check("RgRd02".equals(trimmedStart.regionId()) && "2026-W01".equals(trimmedStart.weekKey()),
        "startRun stores and returns normalized keys");
    var trimmedClear = SoloRaidDirector.advancePhase(dao, 2, "\tRgRd02\n", 1, " 2026-W01 ");
    check("CLEARED".equals(trimmedClear.status()) && trimmedClear.weeklyLocked(),
        "padded advancePhase clears normalized run");
    check(SoloRaidDirector.isWeeklyLocked(dao, 2, "RgRd02", "2026-W01"),
        "unpadded isWeeklyLocked sees lock written via padded key");

    // 2. Invalid ISO week keys rejected on writes and return false/null on reads
    for (String badWeek : new String[] {"not-a-week", "2025-W53", "2026-W00", "2026-W54", "   "}) {
      expectRejectCode(() -> SoloRaidDirector.startRun(dao, 3, "RgRd03", 2, badWeek),
          "invalid_solo_raid_key", "startRun rejects invalid week " + badWeek);
      expectRejectCode(() -> SoloRaidDirector.advancePhase(dao, 3, "RgRd03", 1, badWeek),
          "invalid_solo_raid_key", "advancePhase rejects invalid week " + badWeek);
      expectRejectCode(() -> SoloRaidDirector.failPhase(dao, 3, "RgRd03", badWeek),
          "invalid_solo_raid_key", "failPhase rejects invalid week " + badWeek);
      expectRejectCode(() -> SoloRaidDirector.retryPhase(dao, 3, "RgRd03", badWeek, 3),
          "invalid_solo_raid_key", "retryPhase rejects invalid week " + badWeek);
      check(!SoloRaidDirector.isWeeklyLocked(dao, 3, "RgRd03", badWeek),
          "isWeeklyLocked returns false for invalid week " + badWeek);
      check(SoloRaidDirector.queryRunState(dao, 3, "RgRd03", badWeek) == null,
          "queryRunState returns null for invalid week " + badWeek);
    }
    for (String validWeek : new String[] {"2025-W52", "2026-W01", "2026-W53", "2027-W01"}) {
      var crossYear = SoloRaidDirector.startRun(dao, 4, "RgRd04", 2, validWeek);
      check(validWeek.equals(crossYear.weekKey()), "valid ISO week accepted: " + validWeek);
    }

    // 3. IN_PROGRESS maxPhases validation vs idempotent return
    var inProg = SoloRaidDirector.startRun(dao, 5, "RgRd05", 2, "2026-W10");
    var sameStart = SoloRaidDirector.startRun(dao, 5, "RgRd05", 2, "2026-W10");
    check(sameStart.equals(inProg), "IN_PROGRESS startRun with same maxPhases is idempotent");
    expectRejectCode(() -> SoloRaidDirector.startRun(dao, 5, "RgRd05", 3, "2026-W10"),
        "solo_raid_phases_mismatch", "IN_PROGRESS startRun rejects mismatched maxPhases");

    // 4. FAILED state after retry exhaustion restarts from phase 1 and can clear
    SoloRaidDirector.advancePhase(dao, 5, "RgRd05", 1, "2026-W10");
    SoloRaidDirector.failPhase(dao, 5, "RgRd05", "2026-W10");
    SoloRaidDirector.retryPhase(dao, 5, "RgRd05", "2026-W10", 1);
    SoloRaidDirector.failPhase(dao, 5, "RgRd05", "2026-W10");
    expectRejectCode(() -> SoloRaidDirector.retryPhase(dao, 5, "RgRd05", "2026-W10", 1),
        "solo_raid_retry_limit_reached", "retry exhausted before restart");
    var restarted = SoloRaidDirector.startRun(dao, 5, "RgRd05", 2, "2026-W10");
    check(restarted.currentPhase() == 1 && "IN_PROGRESS".equals(restarted.status())
            && restarted.failCount() == 2 && restarted.retryCount() == 0 && !restarted.weeklyLocked(),
        "FAILED startRun restarts at phase 1, preserves failCount, resets retryCount");
    SoloRaidDirector.advancePhase(dao, 5, "RgRd05", 1, "2026-W10");
    var restartedClear = SoloRaidDirector.advancePhase(dao, 5, "RgRd05", 2, "2026-W10");
    check("CLEARED".equals(restartedClear.status()) && restartedClear.weeklyLocked(),
        "restarted run can clear and set weekly lock");

    // 5. failPhase enforces weekly lock even if a stale IN_PROGRESS row exists alongside lock
    SoloRaidDirector.startRun(dao, 6, "RgRd06", 2, "2026-W11");
    exec(db, "INSERT INTO p9_solo_raid_weekly_lock(character_id,region_id,week_key,cleared_at) "
        + "VALUES(6,'RgRd06','2026-W11',1740000000)");
    expectRejectCode(() -> SoloRaidDirector.failPhase(dao, 6, "RgRd06", "2026-W11"),
        "solo_raid_weekly_locked", "failPhase enforces weekly lock before IN_PROGRESS transition");
  }

  private static void testSoloMultiWeeklyLockXmlAndReadOnly(P12WaveStateDao dao, Database db)
      throws Exception {
    // 1. Cross-mode lock (solo -> multi)
    String currentWeek = SoloRaidDirector.weekKey(Instant.now());
    SoloRaidDirector.startRun(dao, 11, "RgRd01", 1, currentWeek);
    SoloRaidDirector.advancePhase(dao, 11, "RgRd01", 1, currentWeek);
    check(RaidInstanceService.isLockedOut(dao, 11, "RgRd01", currentWeek),
        "solo clear locks multiplayer isLockedOut");
    check(RaidInstanceService.isLockedOut(dao, 11, " RgRd01 ", " " + currentWeek + " "),
        "solo clear locks multiplayer padded isLockedOut");
    check(RaidInstanceService.createRaid(dao, 11, 11L, "SoloClearer", "Blocked", "RgRd01", 2) == 0,
        "solo clear blocks multiplayer createRaid");
    int openRaid = RaidInstanceService.createRaid(dao, 12, 12L, "Host12", "OpenRgRd01", "RgRd01", 2);
    check(openRaid > 0, "fresh host can create RgRd01 raid");
    check(!RaidInstanceService.joinRaid(dao, openRaid, 11, 11L, "SoloClearer", 1, currentWeek),
        "solo clear blocks multiplayer joinRaid");

    // 2. Cross-mode lock (multi -> solo)
    exec(db, "INSERT OR IGNORE INTO account(id,login,password_hash) VALUES(13,'multi13','')");
    exec(db, "INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
        + "VALUES(13,13,0,'MultiLead',1,70,0)");
    seedSoloRaidInventoryCatalog(db);
    String multiWeek = "2026-W20";
    int multiRaid = RaidInstanceService.createRaid(dao, 13, 13L, "MultiLead", "RgRd02Run", "RgRd02", 1);
    check(multiRaid > 0, "multi RgRd02 raid created");
    check(RaidInstanceService.startRaid(dao, multiRaid, 13, multiWeek), "multi RgRd02 started");
    check(RaidInstanceService.recordMemberDamage(dao, multiRaid, 13, 1000L), "multi RgRd02 damage");
    RaidInstanceService.completeRaidClear(dao, multiRaid, multiWeek, 100L, 10L, "Core02");
    check(SoloRaidDirector.isWeeklyLocked(dao, 13, "RgRd02", multiWeek),
        "multi clear locks solo isWeeklyLocked");
    expectRejectCode(() -> SoloRaidDirector.startRun(dao, 13, "RgRd02", 2, multiWeek),
        "solo_raid_weekly_locked", "multi clear blocks solo startRun");

    // 3. Legacy single-table compatibility
    exec(db, "INSERT INTO raid_weekly_lockout(character_id,region_id,week_key,clear_count,"
        + "last_raid_serial,cleared_at) VALUES(14,'RgRd03','2026-W21',1,99,1740000000000)");
    check(SoloRaidDirector.isWeeklyLocked(dao, 14, "RgRd03", "2026-W21"),
        "legacy raid_weekly_lockout row locks SoloRaidDirector");

    Path legacyDir = Files.createTempDirectory("solo-legacy-lock-");
    Path legacyDbPath = legacyDir.resolve("legacy.db");
    try (Database legacyDb = new Database(legacyDbPath.toString())) {
      P12WaveStateDao legacyDao = new P12WaveStateDao(legacyDb);
      exec(legacyDb, "CREATE TABLE p9_solo_raid_weekly_lock ("
          + "character_id INTEGER NOT NULL, region_id TEXT NOT NULL, week_key TEXT NOT NULL, "
          + "cleared_at INTEGER NOT NULL, PRIMARY KEY (character_id, region_id, week_key))");
      exec(legacyDb, "INSERT INTO p9_solo_raid_weekly_lock(character_id,region_id,week_key,cleared_at) "
          + "VALUES(15,'RgRd04','2026-W22',1740000000)");
      check(RaidInstanceService.isLockedOut(legacyDao, 15, "RgRd04", "2026-W22"),
          "legacy p9_solo_raid_weekly_lock row locks RaidInstanceService without raid_weekly_lockout table");
      check(!RaidInstanceService.isLockedOut(legacyDao, 15, "RgRd04", "2026-W23"),
          "legacy p9_solo_raid_weekly_lock does not lock other week");
    } finally {
      Files.deleteIfExists(legacyDbPath);
      Files.deleteIfExists(legacyDir);
    }

    // 4. XML authoritative region & phase validation
    Path xmlRoot = Files.createTempDirectory("solo-raid-xml-");
    try {
      Path sdb = Files.createDirectories(xmlRoot.resolve("Common/Database"));
      Files.writeString(sdb.resolve("RaidInfo_CN.xml"), """
          <allm><RaidInfo><RegionInfos><item><key value="RgRd01"/><value><MaxMemberSize value="8"/>
          <StepInfos>
            <item><key value="1"/><value><ClearLimitSeconds value="600"/><StageInfos>
              <item><key value="RgRd01_St01"/></item></StageInfos></value></item>
            <item><key value="2"/><value><ClearLimitSeconds value="600"/><StageInfos>
              <item><key value="RgRd01_St02"/></item></StageInfos></value></item>
          </StepInfos></value></item></RegionInfos></RaidInfo></allm>""");
      var xmlRun = SoloRaidDirector.startRun(dao, 16, "RgRd01", "2026-W24", xmlRoot);
      check(xmlRun.maxPhases() == 2 && xmlRun.currentPhase() == 1,
          "XML authoritative startRun derives maxPhases=2 from RaidInfo_CN.xml");
      expectRejectCode(() -> SoloRaidDirector.startRun(dao, 16, "RgRd99", "2026-W24", xmlRoot),
          "unknown_solo_raid_region", "XML startRun rejects undefined region RgRd99");
      expectRejectCode(() -> SoloRaidDirector.startRun(dao, 16, "RgRd01", 1, "2026-W25", xmlRoot),
          "solo_raid_phases_mismatch", "XML startRun rejects mismatched maxPhases");
      expectReject(() -> SoloRaidDirector.regionMaxPhases(null),
          "regionMaxPhases rejects null root");
    } finally {
      Files.deleteIfExists(xmlRoot.resolve("Common/Database/RaidInfo_CN.xml"));
      Files.deleteIfExists(xmlRoot.resolve("Common/Database"));
      Files.deleteIfExists(xmlRoot.resolve("Common"));
      Files.deleteIfExists(xmlRoot);
    }

    // 5. FAILED restart forbids tampering with max_phases
    SoloRaidDirector.startRun(dao, 17, "RgRd05", 3, "2026-W26");
    SoloRaidDirector.failPhase(dao, 17, "RgRd05", "2026-W26");
    expectRejectCode(() -> SoloRaidDirector.startRun(dao, 17, "RgRd05", 1, "2026-W26"),
        "solo_raid_phases_mismatch", "FAILED restart rejects altered maxPhases=1");
    check(scalar(db, "SELECT max_phases FROM p9_solo_raid_progress "
            + "WHERE character_id=17 AND region_id='RgRd05' AND week_key='2026-W26'") == 3L,
        "FAILED rejected restart preserves DB max_phases=3");
    var sameRestart = SoloRaidDirector.startRun(dao, 17, "RgRd05", 3, "2026-W26");
    check("IN_PROGRESS".equals(sameRestart.status()) && sameRestart.maxPhases() == 3
            && sameRestart.currentPhase() == 1,
        "FAILED restart succeeds with matching maxPhases=3");

    // 6. Read-only queries have zero DDL side effects on empty DB
    Path emptyDir = Files.createTempDirectory("solo-readonly-empty-");
    Path emptyDbPath = emptyDir.resolve("empty.db");
    try (Database emptyDb = new Database(emptyDbPath.toString())) {
      P12WaveStateDao emptyDao = new P12WaveStateDao(emptyDb);
      check(!SoloRaidDirector.isWeeklyLocked(emptyDao, 1, "RgRd01", "2026-W27"),
          "empty DB isWeeklyLocked returns false");
      check(SoloRaidDirector.queryRunState(emptyDao, 1, "RgRd01", "2026-W27") == null,
          "empty DB queryRunState returns null");
      check(scalar(emptyDb, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN "
              + "('p9_solo_raid_progress','p9_solo_raid_weekly_lock','raid_weekly_lockout')") == 0L,
          "read-only queries create zero raid tables on empty DB");
    } finally {
      Files.deleteIfExists(emptyDbPath);
      Files.deleteIfExists(emptyDir);
    }
  }

  private static void seedSoloRaidInventoryCatalog(Database db) throws Exception {
    seedRedeemCatalog(db);
    exec(db, "DELETE FROM InventoryExtendLevelInfo WHERE src_file='GeneralInfo_CN.xml'");
    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
    exec(db, "INSERT OR REPLACE INTO inventory_tab_map(tab_value,scope,code,name_cn,evidence) "
        + "VALUES(1,'ROLE','CONSUME_TAB','消耗','')");
    exec(db, "INSERT OR REPLACE INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,"
        + "MaxPossessionLimit,Grade,EquipInfo_MaxDurability) VALUES"
        + "(900,'Core02','CONSUME_TAB',99,0,'HIGH',0),"
        + "(901,'SoloRaidCore','CONSUME_TAB',99,0,'HIGH',0),"
        + "(902,'SoloRaidRelic','CONSUME_TAB',1,0,'HIGH',0),"
        + "(903,'SoloFillerItem','CONSUME_TAB',1,0,'LOW',0)");
  }

  private static long countSoloItem(Database db, long characterId, String itemId) throws Exception {
    try (Connection conn = db.open()) {
      return RewardInventory.count(conn, characterId, itemId);
    }
  }

  private static void testSoloRaidRewardInventoryAndRollback(P12WaveStateDao dao, Database db)
      throws Exception {
    seedSoloRaidInventoryCatalog(db);

    // 1. Invalid ClearReward inputs rejected
    expectRejectCode(() -> new SoloRaidDirector.ClearReward("", 1),
        "invalid_solo_raid_reward", "blank reward itemId rejected");
    expectRejectCode(() -> new SoloRaidDirector.ClearReward(null, 1),
        "invalid_solo_raid_reward", "null reward itemId rejected");
    expectRejectCode(() -> new SoloRaidDirector.ClearReward("SoloRaidCore", 0),
        "invalid_solo_raid_reward", "zero reward quantity rejected");

    // 2. Normal 6-arg advancePhase grants all ClearReward items only on final phase clear
    List<SoloRaidDirector.ClearReward> rewards = List.of(
        new SoloRaidDirector.ClearReward("SoloRaidCore", 3),
        new SoloRaidDirector.ClearReward("SoloRaidRelic", 1));
    SoloRaidDirector.startRun(dao, 7, "RgRd01", 2, "2026-W20");
    var mid = SoloRaidDirector.advancePhase(dao, 7, "RgRd01", 1, "2026-W20", rewards);
    check("IN_PROGRESS".equals(mid.status()) && !mid.weeklyLocked()
        && countSoloItem(db, 7, "SoloRaidCore") == 0L
        && countSoloItem(db, 7, "SoloRaidRelic") == 0L,
        "non-final phase does not grant clear rewards");
    var cleared = SoloRaidDirector.advancePhase(dao, 7, "RgRd01", 2, "2026-W20", rewards);
    check("CLEARED".equals(cleared.status()) && cleared.weeklyLocked()
        && SoloRaidDirector.isWeeklyLocked(dao, 7, "RgRd01", "2026-W20")
        && countSoloItem(db, 7, "SoloRaidCore") == 3L
        && countSoloItem(db, 7, "SoloRaidRelic") == 1L,
        "final phase clear persists all ClearReward items and weekly lock");

    // 3. Multi-item clear where 2nd item hits RewardInventory.Full rolls back 1st item, progress, and lock
    exec(db, "DELETE FROM character_inventory WHERE character_id=7");
    dao.runAtomic(true, conn -> {
      try {
        int cap = InventoryCapacityDao.capacity(conn, 7, 1);
        RewardInventory.give(conn, 7, "SoloFillerItem", cap - 1);
      } catch (Exception ex) {
        throw new IllegalStateException(ex);
      }
      return null;
    });
    SoloRaidDirector.startRun(dao, 7, "RgRd02", 2, "2026-W21");
    SoloRaidDirector.advancePhase(dao, 7, "RgRd02", 1, "2026-W21", rewards);
    expectRejectCode(
        () -> SoloRaidDirector.advancePhase(dao, 7, "RgRd02", 2, "2026-W21", rewards),
        "solo_raid_inventory_full", "2nd reward hitting full bag throws solo_raid_inventory_full");
    var afterFull = SoloRaidDirector.queryRunState(dao, 7, "RgRd02", "2026-W21");
    check(afterFull != null && "IN_PROGRESS".equals(afterFull.status())
        && afterFull.currentPhase() == afterFull.maxPhases() && !afterFull.weeklyLocked(),
        "full-bag rollback keeps IN_PROGRESS at maxPhases");
    check(!SoloRaidDirector.isWeeklyLocked(dao, 7, "RgRd02", "2026-W21")
        && scalar(db, "SELECT COUNT(*) FROM p9_solo_raid_weekly_lock "
            + "WHERE character_id=7 AND region_id='RgRd02' AND week_key='2026-W21'") == 0L,
        "full-bag rollback leaves zero weekly lock rows");
    check(countSoloItem(db, 7, "SoloRaidCore") == 0L && countSoloItem(db, 7, "SoloRaidRelic") == 0L,
        "full-bag rollback reverts 1st reward stack");

    // Clear bag and retry -> succeeds
    exec(db, "DELETE FROM character_inventory WHERE character_id=7 AND item_id='SoloFillerItem'");
    var retried = SoloRaidDirector.advancePhase(dao, 7, "RgRd02", 2, "2026-W21", rewards);
    check("CLEARED".equals(retried.status()) && retried.weeklyLocked()
        && SoloRaidDirector.isWeeklyLocked(dao, 7, "RgRd02", "2026-W21")
        && countSoloItem(db, 7, "SoloRaidCore") == 3L
        && countSoloItem(db, 7, "SoloRaidRelic") == 1L,
        "retry after freeing bag clears, locks, and grants all rewards");

    // 4. Unknown itemId rolls back entire transaction without leaving weekly lock
    SoloRaidDirector.startRun(dao, 7, "RgRd03", 1, "2026-W22");
    expectRejectCode(
        () -> SoloRaidDirector.advancePhase(dao, 7, "RgRd03", 1, "2026-W22",
            List.of(new SoloRaidDirector.ClearReward("NoSuchSoloItem", 1))),
        "invalid_solo_raid_reward", "unknown itemId rejected and rolled back");
    var afterUnknown = SoloRaidDirector.queryRunState(dao, 7, "RgRd03", "2026-W22");
    check(afterUnknown != null && "IN_PROGRESS".equals(afterUnknown.status())
        && !SoloRaidDirector.isWeeklyLocked(dao, 7, "RgRd03", "2026-W22"),
        "unknown itemId leaves IN_PROGRESS without weekly lock");
  }

  private static void testOfflineAndPhase9Wiring(Path dir, Database db) throws Exception {
    MutableClock clock = new MutableClock();
    Phase9Endgame game = new Phase9Endgame(db, 1, dir.toString(), clock);

    // 1. Offline duration cap (72h -> capped at 24h)
    long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long logout72hAgo = clock.epochSec - 72L * 3600L;
    var capped = Phase9Offline.settleOffline(game, logout72hAgo);
    check(!capped.clockRollbackDetected(), "normal forward settlement");
    check(capped.rawElapsedSeconds() == 72L * 3600L, "raw elapsed recorded");
    check(capped.effectiveSeconds() == Phase9Offline.MAX_OFFLINE_SECONDS, "capped at 24h");
    long expectedMaxGold =
        (Phase9Offline.MAX_OFFLINE_SECONDS / Phase9Offline.SECONDS_PER_REWARD_UNIT)
            * Phase9Offline.GOLD_PER_MINUTE;
    check(capped.goldGranted() == expectedMaxGold, "gold matches 24h cap");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore + expectedMaxGold,
        "offline gold committed");

    // 2. Same timestamp replay -> 0 gold
    var replay = Phase9Offline.settleOffline(game, logout72hAgo);
    check(!replay.clockRollbackDetected() && replay.goldGranted() == 0L, "replay grants 0");

    // 3. Clock rollback protection: move clock backwards by 3 hours
    long highWater = clock.epochSec;
    clock.epochSec -= 3L * 3600L;
    var rolled = Phase9Offline.settleOffline(game, logout72hAgo);
    check(rolled.clockRollbackDetected() && rolled.goldGranted() == 0L, "rollback detected & 0 gold");
    check(rolled.settledAtEpochSec() == highWater, "high-water mark preserved");
    // Move forward 1 hour (still below high-water) -> still rollback / 0 gold
    clock.epochSec += 3600L;
    var stillBelow = Phase9Offline.settleOffline(game, logout72hAgo);
    check(stillBelow.clockRollbackDetected() && stillBelow.goldGranted() == 0L, "still below high-water");
    // Move 10 minutes past high-water -> grants 10 minutes worth of gold
    clock.epochSec = highWater + 600L;
    var resumed = Phase9Offline.settleOffline(game, logout72hAgo);
    check(!resumed.clockRollbackDetected() && resumed.goldGranted() == 100L, "resumed cleanly past high-water");

    testOfflineZeroTimestampAndWatermarks(dir, db);

    // CLI bounds validation
    expectReject(() -> {
      try {
        Phase9Offline.dispatch(game, new String[] {"1", "buy", "1"});
      } catch (IllegalArgumentException e) {
        throw e;
      } catch (Exception e) {
        throw new RuntimeException(e);
      }
    }, "missing CLI args rejected with IllegalArgumentException");

    // 4. Phase9GameplayRouter & Phase9WireTown boundary + error receipt consistency
    check(Phase9GameplayRouter.registeredOpcodes().size() == 57, "all 57 opcodes registered");
    check(!Phase9GameplayRouter.handle(null, null, null), "null handle returns false");

    // Petition boundary checks via router (wire-valid, business-invalid)
    Packet badCatPetition = wirePacket(0xC50F, "Title", "Body text", 101);
    Packet badReply = Phase9GameplayRouter.dispatch(game, badCatPetition, null, 1, 100L);
    check(badReply != null && badReply.opcode() == 0x48CE && badReply.bodyLength() == 8,
        "out-of-range petition category returns 8-byte 0x48CE");
    PacketReader badReader = new PacketReader(badReply.body());
    check(badReader.u32() == 1L && badReader.u32() == 0L && badReader.remaining() == 0,
        "out-of-range petition category without cooldown returns Result=1 and RemainTime(i32)=0");
    // Direct Phase9WireTown boundary check for content > 2000 chars
    var petShape =
        Phase9Wire.shapes().stream().filter(s -> s.opcode() == 0xC50F).findFirst().orElseThrow();
    expectReject(() -> {
      try {
        game.write(
            conn ->
                Phase9WireTown.petition(
                    new Phase9Expansion(game),
                    conn,
                    new Phase9Wire.Request(petShape, List.of("Title", "x".repeat(2001), 1))));
      } catch (IllegalArgumentException e) {
        throw e;
      } catch (Exception e) {
        throw new RuntimeException(e);
      }
    }, "overlong petition content (>2000) rejected by Phase9WireTown");
    long ticketCreated = clock.epochSec;
    Packet validPetition = wirePacket(0xC50F, "Help", "Stuck in town", 1);
    Packet okReply = Phase9GameplayRouter.dispatch(game, validPetition, null, 1, 101L);
    check(okReply != null && okReply.opcode() == 0x48CE && okReply.bodyLength() == 8,
        "valid petition returns 8-byte 0x48CE");
    PacketReader okReader = new PacketReader(okReply.body());
    long okResult = okReader.u32();
    long okRemain = okReader.u32();
    check(
        okResult == 0L
            && okRemain == 60L
            && okRemain != 0x42700000L
            && okReader.remaining() == 0,
        "valid petition returns Result=0 and RemainTime(i32)=60 (not f32 0x42700000)");
    clock.epochSec += 17L;
    Packet rapidPetition = wirePacket(0xC50F, "Help2", "Again", 1);
    Packet cdReply = Phase9GameplayRouter.dispatch(game, rapidPetition, null, 1, 102L);
    check(cdReply != null && cdReply.opcode() == 0x48CE && cdReply.bodyLength() == 8,
        "petition cooldown rejection returns 8-byte 0x48CE");
    PacketReader cdReader = new PacketReader(cdReply.body());
    long cdResult = cdReader.u32();
    long cdRemain = cdReader.u32();
    long expectedRemain = 60L - (clock.epochSec - ticketCreated);
    check(
        cdResult == 1L
            && cdRemain == expectedRemain
            && cdRemain >= 1L
            && cdRemain <= 60L
            && cdReader.remaining() == 0,
        "petition cooldown rejection returns Result=1 and real RemainTime(i32)=60-(now-lastCreated)");
    check(
        scalar(db, "SELECT accepted FROM p9_wire_statistics WHERE owner=1 AND op=?", 0xC50F) == 1
            && scalar(db, "SELECT denied FROM p9_wire_statistics WHERE owner=1 AND op=?", 0xC50F) == 2,
        "router statistics match accepted/denied counts");

    // RegisterItemCollection (0xE990) wire-valid negative tab/slot returns 0x39E2 status=1
    long expectedPet1Hash = Integer.toUnsignedLong(ItemHash.of("Pet1"));
    long wrongPet1OpcodeHash = OpcodeHash.hash("Pet1");
    Packet negTabCollect = wirePacket(0xE990, "Pet1", "Pup", "", "Pup", -1, 0);
    Packet negTabReply = Phase9GameplayRouter.dispatch(game, negTabCollect, null, 1, 105L);
    check(
        negTabReply != null
            && negTabReply.opcode() == 0x39E2
            && negTabReply.bodyLength() == 12
            && negTabReply.body()[0] == 1,
        "0xE990 negative tab returns typed 0x39E2 status=1");
    {
      PacketReader r = new PacketReader(negTabReply.body());
      check(r.u32() == 1 && r.u32() == 0, "0xE990 negative tab 0x39E2 status=1, category=0");
      long hash = r.u32();
      check(
          hash == expectedPet1Hash && hash != wrongPet1OpcodeHash,
          "0xE990 negative tab 0x39E2 CollectionIdHash equals ItemHash.of(\"Pet1\")");
    }
    check(
        scalar(db, "SELECT denied FROM p9_wire_statistics WHERE owner=1 AND op=?", 0xE990) == 1,
        "0xE990 negative tab increments denied");

    Packet negSlotCollect = wirePacket(0xE990, "Pet1", "Pup", "", "Pup", 0, -1);
    Packet negSlotReply = Phase9GameplayRouter.dispatch(game, negSlotCollect, null, 1, 106L);
    check(
        negSlotReply != null
            && negSlotReply.opcode() == 0x39E2
            && negSlotReply.bodyLength() == 12
            && negSlotReply.body()[0] == 1,
        "0xE990 negative slot returns typed 0x39E2 status=1");
    {
      PacketReader r = new PacketReader(negSlotReply.body());
      check(r.u32() == 1 && r.u32() == 0, "0xE990 negative slot 0x39E2 status=1, category=0");
      long hash = r.u32();
      check(
          hash == expectedPet1Hash && hash != wrongPet1OpcodeHash,
          "0xE990 negative slot 0x39E2 CollectionIdHash equals ItemHash.of(\"Pet1\")");
    }
    check(
        scalar(db, "SELECT denied FROM p9_wire_statistics WHERE owner=1 AND op=?", 0xE990) == 2,
        "0xE990 negative slot increments denied");

    // Empty collectionId on 0xE990 and 0x12A6 falls back to CollectionIdHash=0 without throwing
    Packet emptyCollectReply =
        Phase9GameplayRouter.dispatch(
            game, wirePacket(0xE990, "", "Pup", "", "Pup", 0, 0), null, 1, 106L);
    check(
        emptyCollectReply != null
            && emptyCollectReply.opcode() == 0x39E2
            && emptyCollectReply.bodyLength() == 12,
        "0xE990 empty collectionId returns typed 0x39E2");
    {
      PacketReader r = new PacketReader(emptyCollectReply.body());
      check(
          r.u32() == 1 && r.u32() == 0 && r.u32() == 0L,
          "0xE990 empty collectionId returns status=1 and CollectionIdHash=0");
    }
    Packet emptyBookmarkReply =
        Phase9GameplayRouter.dispatch(game, wirePacket(0x12A6, "", 1), null, 1, 106L);
    check(
        emptyBookmarkReply != null
            && emptyBookmarkReply.opcode() == 0x16D2
            && emptyBookmarkReply.bodyLength() == 9,
        "0x12A6 empty collectionId returns typed 0x16D2");
    {
      PacketReader r = new PacketReader(emptyBookmarkReply.body());
      check(
          r.u32() == 1 && r.u8() == 1 && r.u32() == 0L,
          "0x12A6 empty collectionId returns status=1 and CollectionIdHash=0");
    }
    Packet unknownBookmarkReply =
        Phase9GameplayRouter.dispatch(game, wirePacket(0x12A6, "Pet1", 1), null, 1, 106L);
    check(
        unknownBookmarkReply != null
            && unknownBookmarkReply.opcode() == 0x16D2
            && unknownBookmarkReply.bodyLength() == 9,
        "0x12A6 Pet1 returns typed 0x16D2");
    {
      PacketReader r = new PacketReader(unknownBookmarkReply.body());
      long status = r.u32();
      int enabled = r.u8();
      long hash = r.u32();
      check(
          (status == 0 || status == 1)
              && enabled == 1
              && hash == expectedPet1Hash
              && hash != wrongPet1OpcodeHash,
          "0x12A6 0x16D2 CollectionIdHash equals ItemHash.of(\"Pet1\")");
    }

    // Malformed 0xE990 with trailing byte is still rejected at wire decode
    var collectShape =
        Phase9Wire.shapes().stream().filter(s -> s.opcode() == 0xE990).findFirst().orElseThrow();
    byte[] validCollectPayload =
        Phase9Wire.encode(
            new Phase9Wire.Request(collectShape, List.of("Pet1", "Pup", "", "Pup", 0, 0)));
    Packet malformedCollect =
        signed(0xE990, Arrays.copyOf(validCollectPayload, validCollectPayload.length + 1));
    expectReject(() -> {
      try {
        Phase9GameplayRouter.dispatch(game, malformedCollect, null, 1, 107L);
      } catch (IllegalArgumentException e) {
        throw e;
      } catch (Exception e) {
        throw new RuntimeException(e);
      }
    }, "0xE990 trailing byte rejected by Phase9Wire");

    // One-way SaveForce rejection stays silent and increments denied
    Packet badSave = wirePacket(0xE6AA, 999999);
    check(Phase9GameplayRouter.dispatch(game, badSave, null, 1, 103L) == null, "invalid 0xE6AA silent");
    check(
        scalar(db, "SELECT denied FROM p9_wire_statistics WHERE owner=1 AND op=?", 0xE6AA) == 1,
        "invalid 0xE6AA denied recorded");

    // Fishing cancel returns typed reply
    Packet cancelReply = Phase9GameplayRouter.dispatch(game, wirePacket(0x402B), null, 1, 104L);
    check(cancelReply != null && cancelReply.opcode() == 0x4F35 && cancelReply.body()[0] == 0,
        "0x402B cancel reply consistent");

    // Market activities & payloads defensive checks
    expectReject(() -> {
      try {
        Phase9MarketActivities.buy(game, 0L, 1, UUID.randomUUID());
      } catch (IllegalArgumentException e) {
        throw e;
      } catch (Exception e) {
        throw new RuntimeException(e);
      }
    }, "market buy rejects non-positive id");
    expectReject(() -> {
      try {
        Phase9MarketActivities.redeem(game, "   ", 1);
      } catch (IllegalArgumentException e) {
        throw e;
      } catch (Exception e) {
        throw new RuntimeException(e);
      }
    }, "market redeem rejects blank item");

    var listShape =
        Phase9Wire.shapes().stream().filter(s -> s.opcode() == 0x3894).findFirst().orElseThrow();
    PacketWriter pw = new PacketWriter();
    Phase9MarketPayloads.write(pw, new Phase9Wire.Request(listShape, List.of()), 1, null, -5L);
    check(pw.size() > 0, "null market view and negative timestamp serialize safely");

    testOnlineSessionOfflineSettlementAndLegacyGoods(dir, db);
  }

  private static void testOfflineZeroTimestampAndWatermarks(Path dir, Database db) throws Exception {
    MutableClock clock = new MutableClock();
    long t0 = clock.epochSec;

    // 1. Zero and negative timestamps rejected without gold change or settlement row
    Phase9Endgame zeroGame = new Phase9Endgame(db, 2, dir.toString(), clock);
    long char2GoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    expectReject(
        () -> {
          try {
            Phase9Offline.settleOffline(zeroGame, 0L);
          } catch (IllegalArgumentException e) {
            throw e;
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        },
        "zero lastLogoutEpochSec rejected");
    expectReject(
        () -> {
          try {
            Phase9Offline.settleOffline(zeroGame, -10L);
          } catch (IllegalArgumentException e) {
            throw e;
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        },
        "negative lastLogoutEpochSec rejected");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=2") == char2GoldBefore,
        "rejected zero/negative timestamp does not change gold");
    check(
        scalar(db, "SELECT COUNT(*) FROM p9_offline_settlement WHERE owner=2") == 0L,
        "rejected zero/negative timestamp writes no settlement row");

    // Future logout timestamp triggers rollback and writes no row
    var futureRes = Phase9Offline.settleOffline(zeroGame, t0 + 300L);
    check(
        futureRes.clockRollbackDetected()
            && futureRes.goldGranted() == 0L
            && futureRes.settledAtEpochSec() == t0 + 300L,
        "future logout timestamp treated as rollback");
    check(
        scalar(db, "SELECT COUNT(*) FROM p9_offline_settlement WHERE owner=2") == 0L,
        "future logout timestamp writes no settlement row");

    // 2. 4x45s (180s) sub-minute settlements + rollback after first sub-minute settle
    Phase9Endgame subMinuteGame = new Phase9Endgame(db, 3, dir.toString(), clock);
    long char3GoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=3");
    long totalGold = 0L;

    clock.epochSec = t0 + 45L;
    var step1 = Phase9Offline.settleOffline(subMinuteGame, t0);
    check(
        !step1.clockRollbackDetected()
            && step1.goldGranted() == 0L
            && step1.effectiveSeconds() == 0L
            && step1.settledAtEpochSec() == t0,
        "first 45s settle grants 0 without advancing reward watermark");
    check(
        scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=3") == t0
            && scalar(db, "SELECT high_water_at FROM p9_offline_settlement WHERE owner=3")
                == t0 + 45L
            && scalar(db, "SELECT total_claimed_seconds FROM p9_offline_settlement WHERE owner=3")
                == 0L,
        "sub-minute settle anchors last_settle_at to rewardBase and records high_water_at without claiming seconds");

    // Clock rollback after sub-minute settle is still detected
    clock.epochSec = t0 + 30L;
    var subRollback = Phase9Offline.settleOffline(subMinuteGame, t0);
    check(
        subRollback.clockRollbackDetected()
            && subRollback.goldGranted() == 0L
            && subRollback.settledAtEpochSec() == t0 + 45L,
        "rollback after sub-minute settle detected against high_water_at");

    clock.epochSec = t0 + 90L;
    var step2 = Phase9Offline.settleOffline(subMinuteGame, t0);
    totalGold += step2.goldGranted();
    check(
        !step2.clockRollbackDetected()
            && step2.goldGranted() == 10L
            && step2.effectiveSeconds() == 60L
            && step2.settledAtEpochSec() == t0 + 60L,
        "second 45s step (90s total) grants 10 gold and keeps 30s remainder");

    clock.epochSec = t0 + 135L;
    var step3 = Phase9Offline.settleOffline(subMinuteGame, t0);
    totalGold += step3.goldGranted();
    check(
        !step3.clockRollbackDetected()
            && step3.goldGranted() == 10L
            && step3.settledAtEpochSec() == t0 + 120L,
        "third 45s step (135s total) grants 10 gold and keeps 15s remainder");

    clock.epochSec = t0 + 180L;
    var step4 = Phase9Offline.settleOffline(subMinuteGame, t0);
    totalGold += step4.goldGranted();
    check(
        !step4.clockRollbackDetected()
            && step4.goldGranted() == 10L
            && step4.settledAtEpochSec() == t0 + 180L,
        "fourth 45s step (180s total) grants 10 gold and aligns watermark");

    check(totalGold == 30L, "4x45s total gold granted equals 30");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=3") == char3GoldBefore + 30L,
        "4x45s DB gold delta equals 30");
    check(
        scalar(db, "SELECT total_claimed_seconds FROM p9_offline_settlement WHERE owner=3") == 180L
            && scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=3")
                == t0 + 180L,
        "4x45s claimed seconds and last_settle_at equal 180s");

    // 3. 90s settlement keeps 30s remainder; +30s grants another 10 gold
    MutableClock remClock = new MutableClock();
    long remBase = remClock.epochSec;
    Phase9Endgame remGame = new Phase9Endgame(db, 4, dir.toString(), remClock);
    remClock.epochSec = remBase + 90L;
    var remFirst = Phase9Offline.settleOffline(remGame, remBase);
    check(
        !remFirst.clockRollbackDetected()
            && remFirst.goldGranted() == 10L
            && remFirst.effectiveSeconds() == 60L
            && remFirst.settledAtEpochSec() == remBase + 60L,
        "90s settle grants 10 gold and preserves 30s remainder");
    remClock.epochSec = remBase + 120L;
    var remSecond = Phase9Offline.settleOffline(remGame, remBase);
    check(
        !remSecond.clockRollbackDetected()
            && remSecond.goldGranted() == 10L
            && remSecond.effectiveSeconds() == 60L
            && remSecond.settledAtEpochSec() == remBase + 120L,
        "subsequent 30s completes second minute for 10 gold");

    // 4. Gold cap overflow rolls back entire SQLite transaction
    exec(db, "UPDATE game_character SET gold=2147483647 WHERE id=5");
    MutableClock capClock = new MutableClock();
    long capBase = capClock.epochSec;
    Phase9Endgame capGame = new Phase9Endgame(db, 5, dir.toString(), capClock);
    capClock.epochSec = capBase + 120L;
    expectReject(
        () -> {
          try {
            Phase9Offline.settleOffline(capGame, capBase);
          } catch (IllegalArgumentException e) {
            throw e;
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        },
        "gold cap overflow aborts offline settlement");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=5") == 2147483647L
            && scalar(db, "SELECT COUNT(*) FROM p9_offline_settlement WHERE owner=5") == 0L,
        "gold cap overflow rolls back settlement watermark write");

    testOfflineCrossEntryAndDirtyRowSelfHeal(dir, db);
  }

  private static void testOfflineCrossEntryAndDirtyRowSelfHeal(Path dir, Database db)
      throws Exception {
    exec(
        db,
        "INSERT INTO account(id,login,password_hash) VALUES "
            + "(3001,'offlineCross1',''),(3002,'offlineDirty1',''),(3003,'offlineOnline1','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
            + "(301,3001,0,'OfflineCrossHero',2,30,5000),"
            + "(302,3002,0,'OfflineDirtyHero',2,30,5000),"
            + "(303,3003,0,'OfflineOnlineHero',2,30,5000)");

    // 1. Cross-entry: first settleOffline(+30s), then 10x touchAndSettleOnSessionActive(+45s each)
    // Total elapsed = 30 + 10 * 45 = 480s -> must grant 80 gold and align last_settle_at to t0 + 480
    MutableClock crossClock = new MutableClock();
    long t0 = crossClock.epochSec;
    Phase9Endgame crossGame = new Phase9Endgame(db, 301, dir.toString(), crossClock);
    crossClock.epochSec = t0 + 30L;
    var firstSub = Phase9Offline.settleOffline(crossGame, t0);
    check(
        !firstSub.clockRollbackDetected()
            && firstSub.goldGranted() == 0L
            && firstSub.settledAtEpochSec() == t0,
        "cross-entry initial +30s settleOffline grants 0 and anchors settledAtEpochSec to t0");
    check(
        scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=301") == t0
            && scalar(db, "SELECT high_water_at FROM p9_offline_settlement WHERE owner=301")
                == t0 + 30L,
        "cross-entry initial +30s settleOffline persists last_settle_at=t0 and high_water_at=t0+30");

    long crossGoldSum = 0L;
    for (int i = 1; i <= 10; i++) {
      crossClock.epochSec = t0 + 30L + (45L * i);
      var summary = Phase9Offline.touchAndSettleOnSessionActive(crossGame);
      check(
          !summary.initializedWatermark() && !summary.settlement().clockRollbackDetected(),
          "cross-entry session active step " + i + " settles normally without re-init or rollback");
      crossGoldSum += summary.settlement().goldGranted();
    }
    check(crossGoldSum == 80L, "cross-entry 30s + 10x45s (480s) grants 80 gold total");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=301") == 5080L,
        "cross-entry DB gold delta equals 80");
    check(
        scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=301") == t0 + 480L
            && scalar(db, "SELECT total_claimed_seconds FROM p9_offline_settlement WHERE owner=301")
                == 480L,
        "cross-entry last_settle_at aligns to t0+480 and total_claimed_seconds equals 480");

    // 2. Legacy dirty row self-healing: pre-existing (last_settle_at=0, high_water_at=t0+30)
    MutableClock dirtyClock = new MutableClock();
    long dirtyT0 = dirtyClock.epochSec;
    exec(
        db,
        "INSERT INTO p9_offline_settlement(owner,last_settle_at,high_water_at,total_claimed_seconds,updated_at) "
            + "VALUES(302,0,"
            + (dirtyT0 + 30L)
            + ",0,0)");
    Phase9Endgame dirtyGame = new Phase9Endgame(db, 302, dir.toString(), dirtyClock);
    dirtyClock.epochSec = dirtyT0 + 75L; // +45s after high_water_at, still < 60s
    var healStep = Phase9Offline.touchAndSettleOnSessionActive(dirtyGame);
    check(
        !healStep.initializedWatermark()
            && !healStep.settlement().clockRollbackDetected()
            && healStep.settlement().goldGranted() == 0L
            && healStep.settlement().settledAtEpochSec() == dirtyT0 + 30L,
        "dirty row +45s session active grants 0 and anchors settledAtEpochSec to high_water_at");
    check(
        scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=302")
                == dirtyT0 + 30L
            && scalar(db, "SELECT high_water_at FROM p9_offline_settlement WHERE owner=302")
                == dirtyT0 + 75L,
        "dirty row auto-heals last_settle_at to t0+30 while advancing high_water_at to t0+75");

    dirtyClock.epochSec = dirtyT0 + 120L; // +90s after anchored t0+30 -> grants 10 gold, keeps 30s
    var afterHeal1 = Phase9Offline.touchAndSettleOnSessionActive(dirtyGame);
    check(
        !afterHeal1.settlement().clockRollbackDetected()
            && afterHeal1.settlement().goldGranted() == 10L
            && afterHeal1.settlement().settledAtEpochSec() == dirtyT0 + 90L,
        "healed row settles 60s for 10 gold on subsequent +45s step");
    dirtyClock.epochSec = dirtyT0 + 150L; // +30s remainder completion -> grants another 10 gold
    var afterHeal2 = Phase9Offline.touchAndSettleOnSessionActive(dirtyGame);
    check(
        !afterHeal2.settlement().clockRollbackDetected()
            && afterHeal2.settlement().goldGranted() == 10L
            && afterHeal2.settlement().settledAtEpochSec() == dirtyT0 + 150L,
        "healed row preserves 30s remainder and grants second 10 gold");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=302") == 5020L
            && scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=302")
                == dirtyT0 + 150L
            && scalar(db, "SELECT total_claimed_seconds FROM p9_offline_settlement WHERE owner=302")
                == 120L,
        "healed row DB gold, last_settle_at, and total_claimed_seconds are consistent");

    // 3. Online session entry parity: settleOffline(+30s) followed by touchAndSettleForOnlineSession(+45s)
    MutableClock onlineClock = new MutableClock();
    long onlineT0 = onlineClock.epochSec;
    Phase9Endgame onlineGame = new Phase9Endgame(db, 303, dir.toString(), onlineClock);
    onlineClock.epochSec = onlineT0 + 30L;
    Phase9Offline.settleOffline(onlineGame, onlineT0);
    onlineClock.epochSec = onlineT0 + 75L;
    var onlineRes = Phase9Offline.touchAndSettleForOnlineSession(onlineGame);
    check(
        !onlineRes.summary().initializedWatermark()
            && onlineRes.summary().settlement().goldGranted() == 10L
            && onlineRes.goldAfter() == 5010L
            && scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=303")
                == onlineT0 + 60L,
        "touchAndSettleForOnlineSession accumulates sub-minute settleOffline without swallowing time");
  }

  private static ServerConfig testRouterConfig(Path dbPath, Path resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1",
        39138,
        39136,
        39135,
        dbPath.toString(),
        resourceRoot.toString(),
        ServerConfig.FrameMode.FRAMED,
        4096,
        "test",
        "COMFORTABLE",
        "127.0.0.1",
        "WARN",
        false,
        65389,
        false,
        false,
        "13",
        false,
        1,
        1,
        1,
        60,
        false,
        "",
        solo);
  }

  private static void seedRedeemCatalog(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, SellPrice INTEGER, PriceCategory TEXT, "
            + "Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT, MaxStackCount INTEGER, "
            + "InventoryTab TEXT DEFAULT 'MATERIAL', MaxPossessionLimit INTEGER DEFAULT 0, "
            + "EquipInfo_MaxDurability REAL DEFAULT 100.0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
            + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    exec(
        db,
        "INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0, "
            + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY, character_id INTEGER, item_row_id INTEGER, item_id TEXT, "
            + "tab INTEGER NOT NULL DEFAULT 0, slot_key INTEGER, slot_index INTEGER, "
            + "item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, stack_count INTEGER, "
            + "grade TEXT, durability REAL, enhance_level INTEGER DEFAULT 0, "
            + "equipped INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT, "
            + "created_at INTEGER DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS inventory_tab_map("
            + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL, "
            + "name_cn TEXT NOT NULL, evidence TEXT)");
    exec(
        db,
        "INSERT OR IGNORE INTO inventory_tab_map VALUES "
            + "(0,'ROLE','EQUIP','装备',''),(3,'ROLE','MATERIAL','材料','')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS locale_text (key TEXT PRIMARY KEY, zh TEXT)");
    exec(db, "INSERT OR IGNORE INTO locale_text(key, zh) VALUES ('test_key', 'test_zh')");
    exec(
        db,
        "INSERT OR IGNORE INTO ItemInfo(row_id,Id,SellPrice,PriceCategory,Grade,ItemLevel,"
            + "CanSellTotheShop,MaxStackCount,InventoryTab,MaxPossessionLimit,EquipInfo_MaxDurability) "
            + "VALUES (9001,'Material_LegacyGem',10,'GOLD','NORMAL',1,'YES',10,'MATERIAL',0,100.0),"
            + "(9002,'Equip_SingleSlot',10,'GOLD','NORMAL',1,'YES',1,'EQUIP',0,100.0)");
  }

  private static Path resolveResourceRoot() {
    for (Path candidate :
        List.of(
            Path.of("resource-minimal").toAbsolutePath().normalize(),
            Path.of("../resource-minimal").toAbsolutePath().normalize())) {
      if (Files.isDirectory(candidate)) {
        return candidate;
      }
    }
    return Path.of("resource-minimal").toAbsolutePath().normalize();
  }

  private static GameContext openTestGameContext(ServerConfig config, Database db, Path resourceRoot)
      throws Exception {
    var ctor =
        GameContext.class.getDeclaredConstructor(
            ServerConfig.class, Database.class, WaveSpawner.View.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db, WaveSpawner.prepareResourceRoot(resourceRoot.toString()));
  }

  private static void testOnlineSessionOfflineSettlementAndLegacyGoods(Path dir, Database db)
      throws Exception {
    seedRedeemCatalog(db);
    MutableClock clock = new MutableClock();
    long t0 = clock.epochSec;
    Path resourceRoot = resolveResourceRoot();
    ServerConfig config = testRouterConfig(dir.resolve("g15.db"), resourceRoot, db.solo());
    try (GameContext ctx = openTestGameContext(config, db, resourceRoot)) {
      // 1. First-time character (char 6) initializes watermark without phantom gold
      long char6Gold0 = scalar(db, "SELECT gold FROM game_character WHERE id=6");
      EmbeddedChannel ch1 = new EmbeddedChannel();
      try {
        Session s1 = new Session("g15-p9-s1", ch1, Stage.GAME);
        s1.accountId(6L);
        s1.account("pupil5");
        s1.characterId(6);
        s1.playerSerial(601);
        ctx.sessions().claimAccountOwnership(s1);
        check(
            Phase9GameplayRouter.handle(ctx, s1, wirePacket(0x402B), null, clock),
            "first session handle accepted");
        check(
            scalar(db, "SELECT gold FROM game_character WHERE id=6") == char6Gold0,
            "first-time character receives 0 phantom offline gold");
        check(
            scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=6") == t0
                && scalar(db, "SELECT high_water_at FROM p9_offline_settlement WHERE owner=6")
                    == t0,
            "first-time character initializes last_settle_at and high_water_at");
        var initSummary = Phase9GameplayRouter.sessionActiveSummary(s1, 6);
        check(
            initSummary != null
                && initSummary.initializedWatermark()
                && initSummary.settlement().goldGranted() == 0L,
            "first-time session summary records initialization");
      } finally {
        ch1.finishAndReleaseAll();
      }

      // 2. Offline 30 min -> new session settles 300 gold, redeems legacy p9_goods, counts ready state
      exec(db, "INSERT INTO p9_goods(owner,item,n) VALUES(6,'Material_LegacyGem',5)");
      exec(db, "INSERT INTO p9_goods(owner,item,n) VALUES(6,'P9_Essence',4)");
      exec(
          db,
          "INSERT INTO p9_explore(owner,slot,tier,ready) VALUES(6,0,1,"
              + (t0 + 1000L)
              + "),(6,1,1,"
              + (t0 + 3600L)
              + ")");
      exec(
          db,
          "INSERT INTO p9_garden(owner,slot,kind,ready) VALUES(6,0,'Herb',"
              + (t0 + 1200L)
              + "),(6,1,'Herb',"
              + (t0 + 3600L)
              + ")");
      clock.epochSec = t0 + 1800L;
      EmbeddedChannel ch2 = new EmbeddedChannel();
      try {
        Session s2 = new Session("g15-p9-s2", ch2, Stage.GAME);
        s2.accountId(6L);
        s2.account("pupil5");
        s2.characterId(6);
        s2.playerSerial(602);
        ctx.sessions().claimAccountOwnership(s2);
        check(
            Phase9GameplayRouter.handle(ctx, s2, wirePacket(0x402B), null, clock),
            "relog session handle accepted");
        check(
            scalar(db, "SELECT gold FROM game_character WHERE id=6") == char6Gold0 + 300L,
            "30-minute offline auto-settles 300 gold");
        check(
            scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=6")
                == t0 + 1800L,
            "last_settle_at updated to t0 + 1800");
        check(
            scalar(
                    db,
                    "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                        + "WHERE character_id=6 AND item_id='Material_LegacyGem'")
                == 5L,
            "legacy p9_goods item auto-redeemed into character_inventory");
        check(
            scalar(db, "SELECT n FROM p9_goods WHERE owner=6 AND item='Material_LegacyGem'") == 0L
                && scalar(db, "SELECT n FROM p9_goods WHERE owner=6 AND item='P9_Essence'") == 4L,
            "redeemed item decremented to 0 while P9_Essence preserved");
        var relogSummary = Phase9GameplayRouter.sessionActiveSummary(s2, 6);
        check(
            relogSummary != null
                && !relogSummary.initializedWatermark()
                && relogSummary.settlement().goldGranted() == 300L
                && relogSummary.redeemedGoodsCount() == 5
                && relogSummary.readyExpeditionCount() == 1
                && relogSummary.matureGardenCount() == 1,
            "session summary reports gold, redeemed goods, ready expeditions, and mature gardens");

        // 3. Same-session subsequent request is deduplicated (even if clock advances 10 minutes)
        clock.epochSec = t0 + 2400L;
        check(
            Phase9GameplayRouter.handle(ctx, s2, wirePacket(0x402B), null, clock),
            "same-session second request accepted");
        check(
            scalar(db, "SELECT gold FROM game_character WHERE id=6") == char6Gold0 + 300L,
            "same-session subsequent request is idempotent and grants no duplicate gold");
      } finally {
        ch2.finishAndReleaseAll();
      }

      // 4. Full bag preserves legacy p9_goods without blocking offline gold settlement (char 7)
      long char7Gold0 = scalar(db, "SELECT gold FROM game_character WHERE id=7");
      clock.epochSec = t0;
      try (Connection conn = db.open()) {
        var init7 = Phase9Offline.touchAndSettleOnSessionActive(conn, 7L, t0);
        check(init7.initializedWatermark(), "char 7 watermark initialized via connection entry");
        int cap = InventoryCapacityDao.capacity(conn, 7L, 0);
        for (int slot = 0; slot < cap; slot++) {
          exec(
              db,
              "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                  + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
                  + "VALUES(7,"
                  + slot
                  + ","
                  + slot
                  + ","
                  + (7000 + slot)
                  + ",0,'Equip_SingleSlot',9002,'NORMAL',100.0,1,0,0)");
        }
      }
      exec(db, "INSERT INTO p9_goods(owner,item,n) VALUES(7,'Equip_SingleSlot',2)");
      clock.epochSec = t0 + 1800L;
      EmbeddedChannel ch3 = new EmbeddedChannel();
      try {
        Session s3 = new Session("g15-p9-s3", ch3, Stage.GAME);
        s3.accountId(7L);
        s3.account("pupil6");
        s3.characterId(7);
        s3.playerSerial(701);
        ctx.sessions().claimAccountOwnership(s3);
        check(
            Phase9GameplayRouter.handle(ctx, s3, wirePacket(0x402B), null, clock),
            "full-bag session handle accepted");
        check(
            scalar(db, "SELECT gold FROM game_character WHERE id=7") == char7Gold0 + 300L,
            "full bag does not block 300 offline gold settlement");
        check(
            scalar(db, "SELECT n FROM p9_goods WHERE owner=7 AND item='Equip_SingleSlot'") == 2L,
            "full bag preserves legacy p9_goods without data loss");
        var fullBagSummary = Phase9GameplayRouter.sessionActiveSummary(s3, 7);
        check(
            fullBagSummary != null
                && fullBagSummary.settlement().goldGranted() == 300L
                && fullBagSummary.redeemedGoodsCount() == 0,
            "full-bag summary reports 300 gold and 0 redeemed items");
      } finally {
        ch3.finishAndReleaseAll();
      }

      // 5. MAX_GOLD rollback on touchAndSettleOnSessionActive + CLI offline dispatch compatibility
      exec(db, "UPDATE game_character SET gold=2147483647 WHERE id=7");
      clock.epochSec = t0 + 2400L;
      Phase9Endgame char7Game = new Phase9Endgame(db, 7, dir.toString(), clock);
      expectReject(
          () -> {
            try {
              Phase9Offline.touchAndSettleOnSessionActive(char7Game);
            } catch (IllegalArgumentException e) {
              throw e;
            } catch (Exception e) {
              throw new RuntimeException(e);
            }
          },
          "MAX_GOLD overflow rolls back touchAndSettleOnSessionActive");
      check(
          scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=7")
              == t0 + 1800L,
          "MAX_GOLD rollback preserves previous last_settle_at");

      exec(db, "UPDATE game_character SET gold=5000 WHERE id=7");
      Phase9Offline.dispatch(
          char7Game, new String[] {"7", "offline", Long.toString(t0 + 1800L)});
      check(
          scalar(db, "SELECT gold FROM game_character WHERE id=7") == 5100L,
          "CLI offline subcommand remains compatible and grants 100 gold for 10 minutes");
    }
  }

  private static Session socialSession(int characterId, long accountId, String login) {
    Session session = new Session("g15-social-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(accountId);
    session.account(login);
    session.playerSerial(characterId + 800);
    return session;
  }

  private static Map<String, Object> callFriendSystem(
      P12WaveStateDao dao, Session session, int opcode, byte[] body, boolean expectSuccess) {
    Map<String, Object> reply = new HashMap<>();
    P12FriendMentorService.handleFriendSystem(
        dao, session.characterId(), session, new Packet(opcode, body), reply);
    boolean accepted = !reply.containsKey("Result");
    check(
        accepted == expectSuccess,
        "friendSystem status mismatch for 0x" + Integer.toHexString(opcode) + ": " + reply);
    return reply;
  }

  private static void expectBlockedByMentor(Runnable op, String msg) {
    try {
      op.run();
    } catch (BusinessRejectionException ex) {
      check("blocked_by_mentor".equals(ex.getMessage()), msg + " reason=" + ex.getMessage());
      return;
    }
    throw new AssertionError("Expected blocked_by_mentor: " + msg);
  }

  private static void testMentorAccountBlocklistFlow(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    exec(
        db,
        "INSERT INTO account(id,login,password_hash) VALUES "
            + "(1001,'AliceAcc',''),(1002,'BobAcc','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
            + "(101,1001,0,'Alice',1,70,10000),"
            + "(104,1001,1,'AliceAlt',1,65,10000),"
            + "(102,1002,0,'Bob',2,25,5000),"
            + "(105,1002,1,'BobAlt',2,22,5000)");
    Session alice = socialSession(101, 1001L, "AliceAcc");
    Session aliceAlt = socialSession(104, 1001L, "AliceAcc");
    Session bob = socialSession(102, 1002L, "BobAcc");
    Session bobAlt = socialSession(105, 1002L, "BobAcc");

    long aliceReg = P12FriendMentorService.registerMentor(dao, 101, "Alice", 0, "A", "Hi");
    long aliceAltReg = P12FriendMentorService.registerMentor(dao, 104, "AliceAlt", 0, "AA", "Hi");

    // 1. Alice(101) blocks Bob(102) -> Bob(102) and BobAlt(105) cannot apply to AliceAlt(104)
    callFriendSystem(dao, alice, P12FriendMentorService.OP_ADD_BLOCKING, RoleListBuilder.wstr("Bob"), true);
    try (Connection conn = db.open()) {
      check(FriendLedger.isAccountBlockedBy(conn, 1001L, 1002L), "account 1001 blocks 1002");
      check(!FriendLedger.isAccountBlockedBy(conn, 1002L, 1001L), "account 1002 does not block 1001");
      check(FriendLedger.isBlockedBetweenAccounts(conn, 1001L, 1002L), "bidirectional block A->B");
      check(FriendLedger.isBlockedBetweenAccounts(conn, 1002L, 1001L), "bidirectional block B->A");
    }
    long bindingsBefore = scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE mentor_id IN (101,104)");
    expectBlockedByMentor(
        () -> P12FriendMentorService.applyMentor(dao, aliceAltReg, 104, 102),
        "Bob applyMentor to AliceAlt rejected");
    expectBlockedByMentor(
        () -> P12FriendMentorService.applyMentor(dao, aliceAltReg, 104, 105),
        "BobAlt applyMentor to AliceAlt rejected");
    byte[] applyAliceAlt = new PacketWriter().u64(aliceAltReg).u64(104L).toByteArray();
    callFriendSystem(dao, bob, P12FriendMentorService.OP_APPLY_MENTOR, applyAliceAlt, false);
    callFriendSystem(dao, bobAlt, P12FriendMentorService.OP_APPLY_MENTOR, applyAliceAlt, false);
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE mentor_id IN (101,104)") == bindingsBefore,
        "blocked applyMentor inserted no binding");

    // 1b. Soft-deleting blocked(102) or blocker(101) keeps applyMentor & replyMentor blocked
    for (int deletedId : new int[] {102, 101}) {
      exec(db, "UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=" + deletedId);
      try {
        expectBlockedByMentor(
            () -> P12FriendMentorService.applyMentor(dao, aliceAltReg, 104, 105),
            "BobAlt applyMentor to AliceAlt rejected after soft-delete id=" + deletedId);
        exec(
            db,
            "INSERT INTO p12_mentor_binding(regist_id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
                + "VALUES(" + aliceAltReg + ",104,105,'PENDING',0,0,1)");
        long softDelPendingId =
            scalar(db, "SELECT id FROM p12_mentor_binding WHERE mentor_id=104 AND apprentice_id=105 AND status='PENDING'");
        check(
            !P12FriendMentorService.replyMentor(dao, 104, softDelPendingId, true),
            "replyMentor rejected while blocked after soft-delete id=" + deletedId);
        exec(db, "UPDATE p12_mentor_binding SET status='BROKEN' WHERE id=" + softDelPendingId);
      } finally {
        exec(db, "UPDATE game_character SET delete_at=NULL WHERE id=" + deletedId);
      }
    }

    // Unblock Alice -> Bob so Bob can submit a PENDING application
    callFriendSystem(dao, alice, P12FriendMentorService.OP_DELETE_BLOCKING, RoleListBuilder.wstr("Bob"), true);

    // 2. Bob(102) applies to Alice(101) -> Bob blocks Alice -> PENDING becomes BROKEN, reply rejected
    byte[] applyAlice = new PacketWriter().u64(aliceReg).u64(101L).toByteArray();
    Map<String, Object> applied =
        callFriendSystem(dao, bob, P12FriendMentorService.OP_APPLY_MENTOR, applyAlice, true);
    long pendingId = ((Number) applied.get("OidApply")).longValue();
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='PENDING'", pendingId) == 1,
        "pending mentor application created");
    callFriendSystem(dao, bob, P12FriendMentorService.OP_ADD_BLOCKING, RoleListBuilder.wstr("Alice"), true);
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='BROKEN'", pendingId) == 1,
        "OP_ADD_BLOCKING broke pending mentor application");
    check(
        !P12FriendMentorService.replyMentor(dao, 101, pendingId, true),
        "replyMentor rejects broken application after blocking");
    callFriendSystem(
        dao,
        alice,
        P12FriendMentorService.OP_REPLY_MENTOR,
        new PacketWriter().u64(pendingId).u8(1).toByteArray(),
        false);
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='ACTIVE'", pendingId) == 0,
        "blocked pending application never becomes ACTIVE");

    // 3. Legacy pre-existing PENDING row while blocked in either direction -> replyMentor returns false
    exec(
        db,
        "INSERT INTO p12_mentor_binding(regist_id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
            + "VALUES(" + aliceReg + ",101,102,'PENDING',0,0,1)");
    long legacyPendingId =
        scalar(db, "SELECT id FROM p12_mentor_binding WHERE mentor_id=101 AND apprentice_id=102 AND status='PENDING'");
    check(
        !P12FriendMentorService.replyMentor(dao, 101, legacyPendingId, true),
        "legacy PENDING binding rejected by replyMentor while blocked");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='PENDING'", legacyPendingId) == 1,
        "legacy PENDING binding not promoted to ACTIVE");
    exec(db, "UPDATE p12_mentor_binding SET status='BROKEN' WHERE id=" + legacyPendingId);

    // 4. Positive control: OP_DELETE_BLOCKING restores normal apply + accept flow
    callFriendSystem(dao, bob, P12FriendMentorService.OP_DELETE_BLOCKING, RoleListBuilder.wstr("Alice"), true);
    long restoredApplyId =
        ((Number) callFriendSystem(dao, bob, P12FriendMentorService.OP_APPLY_MENTOR, applyAlice, true).get("OidApply"))
            .longValue();
    callFriendSystem(
        dao,
        alice,
        P12FriendMentorService.OP_REPLY_MENTOR,
        new PacketWriter().u64(restoredApplyId).u8(1).toByteArray(),
        true);
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='ACTIVE'", restoredApplyId) == 1,
        "unblocking restores normal mentor apply and accept");

    // 5. Blocking breaks ACTIVE mentor binding while preserving historical GRADUATED binding
    exec(
        db,
        "INSERT INTO p12_mentor_binding(regist_id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
            + "VALUES(" + aliceAltReg + ",104,105,'GRADUATED',100,1,1)");
    long graduatedId =
        scalar(
            db,
            "SELECT id FROM p12_mentor_binding WHERE mentor_id=104 AND apprentice_id=105 AND status='GRADUATED' ORDER BY id DESC LIMIT 1");
    callFriendSystem(dao, alice, P12FriendMentorService.OP_ADD_BLOCKING, RoleListBuilder.wstr("Bob"), true);
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='BROKEN'", restoredApplyId) == 1,
        "OP_ADD_BLOCKING broke ACTIVE mentor binding");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='GRADUATED'", graduatedId) == 1,
        "OP_ADD_BLOCKING preserved historical GRADUATED mentor binding");
    callFriendSystem(dao, alice, P12FriendMentorService.OP_DELETE_BLOCKING, RoleListBuilder.wstr("Bob"), true);
  }

  private static String scalarText(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static Map<String, Object> decodeFriendReply(
      P12WaveStateDao dao, Session session, int opcode, byte[] body, boolean expectSuccess) {
    Map<String, Object> overrides = callFriendSystem(dao, session, opcode, body, expectSuccess);
    var route = P12BinaryWireCodec.route(opcode);
    Packet encoded = P12BinaryWireCodec.encodeReply(route, overrides);
    return P12BinaryWireCodec.decodeReply(route, encoded.body());
  }

  private static void testMentorLifecycleFacadesAndLazyFallback(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    exec(
        db,
        "INSERT INTO account(id,login,password_hash) VALUES "
            + "(2001,'FacadeMentorAcc',''),(2002,'StagePupilAcc',''),(2003,'LevelPupilAcc',''),"
            + "(2004,'LazyPupilAcc',''),(2005,'RouterPupilAcc',''),(2006,'CapStagePupilAcc',''),"
            + "(2007,'StrangerAcc',''),(2008,'FacadeMentor2Acc','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
            + "(201,2001,0,'FacadeMentor',1,70,10000),"
            + "(202,2002,0,'StagePupil',2,25,5000),"
            + "(203,2003,0,'LevelPupil',2,59,5000),"
            + "(204,2004,0,'LazyPupil',2,59,5000),"
            + "(205,2005,0,'RouterPupil',2,59,5000),"
            + "(206,2006,0,'CapStagePupil',2,30,5000),"
            + "(207,2007,0,'StrangerChar',2,30,5000),"
            + "(208,2008,0,'FacadeMentor2',1,70,10000)");
    long mentorReg = P12FriendMentorService.registerMentor(dao, 201, "FacadeMentor", 0, "Carry", "Hi");
    long mentorReg2 = P12FriendMentorService.registerMentor(dao, 208, "FacadeMentor2", 0, "Carry2", "Hi");

    // 1. Party stage clear deduplication and auto-graduation
    check(
        P12SocialService.onPartyStageCleared(dao, List.of(201L, 207L), 50, "no-pair-clear") == 0,
        "non-mentor party returns 0 without error");
    check(
        P12SocialService.onPartyStageCleared(dao, List.of(201L), 50, "solo-clear") == 0,
        "single-member party returns 0");
    long stageBind = P12FriendMentorService.applyMentor(dao, mentorReg, 201, 202);
    check(P12FriendMentorService.replyMentor(dao, 201, stageBind, true), "bind StagePupil");
    exec(db, "UPDATE game_character SET level=60 WHERE id=202");
    long mGold0 = scalar(db, "SELECT gold FROM game_character WHERE id=201");
    long pGold0 = scalar(db, "SELECT gold FROM game_character WHERE id=202");
    check(
        P12SocialService.onPartyStageCleared(dao, List.of(201L, 202L), 50, "stage-inst-1") == 1,
        "first stage-inst-1 advances 1 mentor pair");
    check(
        P12SocialService.onPartyStageCleared(dao, List.of(201L, 202L), 50, "stage-inst-1") == 0,
        "duplicate stage-inst-1 is idempotent and returns 0");
    check(
        scalar(db, "SELECT milestone_points FROM p12_mentor_binding WHERE id=?", stageBind) == 50L,
        "milestone_points incremented once to 50");
    // Level < 60 apprentice reaches 100 milestone points on stage clear -> points saved, NOT graduated
    check(
        P12SocialService.onPartyStageCleared(dao, List.of(201L, 202L), 50, "stage-inst-2") == 1,
        "second stage-inst-2 advances pair to 100");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='ACTIVE' AND graduation_claimed=0", stageBind) == 1,
        "low-level apprentice cannot bypass GRADUATION_LEVEL on party stage clear");
    exec(db, "UPDATE game_character SET level=60 WHERE id=202");
    check(
        P12SocialService.onPartyStageCleared(dao, List.of(201L, 202L), 10, "stage-inst-3") == 1,
        "stage clear after apprentice reaches level 60 auto-graduates");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='GRADUATED' AND graduation_claimed=1", stageBind) == 1,
        "stage clear auto-graduation transitioned binding to GRADUATED");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=201") == mGold0 + P12FriendMentorService.GRADUATION_GOLD
            && scalar(db, "SELECT gold FROM game_character WHERE id=202") == pGold0 + P12FriendMentorService.GRADUATION_GOLD,
        "stage clear auto-graduation credited 10000 gold to both");
    check(
        scalar(db, "SELECT n FROM p9_goods WHERE owner=201 AND item='P9_Essence'") == P12FriendMentorService.GRADUATION_ESSENCE
            && scalar(db, "SELECT n FROM p9_goods WHERE owner=202 AND item='P9_Essence'") == P12FriendMentorService.GRADUATION_ESSENCE,
        "stage clear auto-graduation credited 5 P9_Essence to both");

    // Stage clear graduation wallet-cap isolation: points persist, graduation rolls back cleanly
    long capStageBind = P12FriendMentorService.applyMentor(dao, mentorReg, 201, 206);
    check(P12FriendMentorService.replyMentor(dao, 201, capStageBind, true), "bind CapStagePupil");
    long mGoldCap0 = scalar(db, "SELECT gold FROM game_character WHERE id=201");
    exec(db, "UPDATE game_character SET level=60, gold=" + Integer.MAX_VALUE + " WHERE id=206");
    check(
        P12SocialService.onPartyStageCleared(dao, List.of(201L, 206L), 100, "stage-cap-1") == 1,
        "stage clear with full wallet does not throw and still records milestone");
    check(
        scalar(db, "SELECT milestone_points FROM p12_mentor_binding WHERE id=?", capStageBind) == 100L
            && scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='ACTIVE' AND graduation_claimed=0", capStageBind) == 1,
        "stage clear graduation rolled back via savepoint while preserving 100 points");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=201") == mGoldCap0,
        "mentor gold unchanged when stage clear graduation hits wallet cap");
    exec(db, "UPDATE game_character SET gold=5000 WHERE id=206");
    check(P12FriendMentorService.claimGraduation(dao, capStageBind), "graduation succeeds after freeing wallet");

    // 2. Level-up facade & wallet-cap isolation
    long levelBind = P12FriendMentorService.applyMentor(dao, mentorReg, 201, 203);
    check(P12FriendMentorService.replyMentor(dao, 201, levelBind, true), "bind LevelPupil");
    P12FriendMentorService.recordMilestone(dao, levelBind, P12FriendMentorService.GRADUATION_POINTS);
    check(
        !P12SocialService.onApprenticeLevelUp(dao, 203, 59),
        "level 59 onApprenticeLevelUp returns false");
    exec(db, "UPDATE game_character SET level=60, gold=" + Integer.MAX_VALUE + " WHERE id=203");
    long mGoldLvl0 = scalar(db, "SELECT gold FROM game_character WHERE id=201");
    check(
        !P12SocialService.onApprenticeLevelUp(dao, 203, 60),
        "level 60 with full wallet returns false without throwing");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='ACTIVE' AND graduation_claimed=0", levelBind) == 1
            && scalar(db, "SELECT gold FROM game_character WHERE id=201") == mGoldLvl0,
        "wallet cap preserves ACTIVE state and rolls back mentor gold");
    exec(db, "UPDATE game_character SET gold=5000 WHERE id=203");
    check(
        P12SocialService.onApprenticeLevelUp(dao, 203, 60),
        "level 60 succeeds after clearing wallet space");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='GRADUATED' AND graduation_claimed=1", levelBind) == 1
            && scalar(db, "SELECT gold FROM game_character WHERE id=201") == mGoldLvl0 + P12FriendMentorService.GRADUATION_GOLD
            && scalar(db, "SELECT gold FROM game_character WHERE id=203") == 5000L + P12FriendMentorService.GRADUATION_GOLD,
        "level-up facade graduates binding and credits both");
    check(
        !P12SocialService.onApprenticeLevelUp(dao, 203, 60),
        "level-up facade replay is idempotent");

    // 3. In-boundary lazy graduation fallback via P12WaveHandlers and P12WaveRouter
    long lazyBind = P12FriendMentorService.applyMentor(dao, mentorReg2, 208, 204);
    check(P12FriendMentorService.replyMentor(dao, 208, lazyBind, true), "bind LazyPupil");
    P12FriendMentorService.recordMilestone(dao, lazyBind, P12FriendMentorService.GRADUATION_POINTS);
    Session lazySession = socialSession(204, 2004L, "LazyPupilAcc");
    var applyListRoute = P12BinaryWireCodec.route(P12FriendMentorService.OP_MENTOR_APPLY_LIST);
    check(applyListRoute != null, "OP_MENTOR_APPLY_LIST route exists");

    // Full wallet during lazy fallback must not block query or set gold sync key
    exec(db, "UPDATE game_character SET level=60, gold=" + Integer.MAX_VALUE + " WHERE id=204");
    Map<String, Object> blockedOverrides =
        P12WaveHandlers.applyBusinessLogic(
            dao,
            lazySession,
            applyListRoute,
            new Packet(P12FriendMentorService.OP_MENTOR_APPLY_LIST, new byte[0]));
    check(
        Integer.valueOf(0).equals(blockedOverrides.get("Result"))
            && !Boolean.TRUE.equals(blockedOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "lazy fallback with full wallet does not block query or mark gold sync");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='ACTIVE'", lazyBind) == 1,
        "lazy fallback with full wallet keeps binding ACTIVE");

    // Clear wallet -> lazy fallback triggers graduation and marks STOCK_GOLD_SYNC_KEY
    exec(db, "UPDATE game_character SET gold=5000 WHERE id=204");
    long mGoldLazy0 = scalar(db, "SELECT gold FROM game_character WHERE id=208");
    Map<String, Object> lazyOverrides =
        P12WaveHandlers.applyBusinessLogic(
            dao,
            lazySession,
            applyListRoute,
            new Packet(P12FriendMentorService.OP_MENTOR_APPLY_LIST, new byte[0]));
    check(
        Integer.valueOf(0).equals(lazyOverrides.get("Result"))
            && Boolean.TRUE.equals(lazyOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "lazy fallback triggers graduation and sets STOCK_GOLD_SYNC_KEY");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='GRADUATED' AND graduation_claimed=1", lazyBind) == 1
            && scalar(db, "SELECT gold FROM game_character WHERE id=208") == mGoldLazy0 + P12FriendMentorService.GRADUATION_GOLD
            && scalar(db, "SELECT gold FROM game_character WHERE id=204") == 5000L + P12FriendMentorService.GRADUATION_GOLD,
        "lazy fallback graduates binding and credits gold");
    Map<String, Object> replayOverrides =
        P12WaveHandlers.applyBusinessLogic(
            dao,
            lazySession,
            applyListRoute,
            new Packet(P12FriendMentorService.OP_MENTOR_APPLY_LIST, new byte[0]));
    check(
        !Boolean.TRUE.equals(replayOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "lazy fallback does not re-trigger gold sync on subsequent requests");

    // End-to-end P12WaveRouter.dispatch check for level 60 apprentice
    long routerBind = P12FriendMentorService.applyMentor(dao, mentorReg2, 208, 205);
    check(P12FriendMentorService.replyMentor(dao, 208, routerBind, true), "bind RouterPupil");
    P12FriendMentorService.recordMilestone(dao, routerBind, P12FriendMentorService.GRADUATION_POINTS);
    exec(db, "UPDATE game_character SET level=60 WHERE id=205");
    Session routerSession = socialSession(205, 2005L, "RouterPupilAcc");
    List<Packet> routerReplies = new ArrayList<>();
    try {
      boolean dispatched =
          P12WaveRouter.dispatch(
              db,
              routerSession,
              new Packet(P12FriendMentorService.OP_MENTOR_APPLY_LIST, new byte[0]),
              routerReplies::add);
      check(dispatched && !routerReplies.isEmpty(), "P12WaveRouter dispatched OP_MENTOR_APPLY_LIST");
      check(
          scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='GRADUATED' AND graduation_claimed=1", routerBind) == 1,
          "P12WaveRouter lazy fallback auto-graduated level-60 apprentice");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
    }
  }

  private static Packet dispatchMentorRoute(
      Database db, Session session, int c2sOpcode, int expectedS2cOpcode, byte[] reqBody) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(c2sOpcode, reqBody), emitted::add);
    check(handled && emitted.size() == 1, "P12WaveRouter handled 0x" + Integer.toHexString(c2sOpcode));
    Packet reply = emitted.getFirst();
    check(
        reply.opcode() == expectedS2cOpcode,
        "expected S2C " + expectedS2cOpcode + " got " + reply.opcode());
    return reply;
  }

  private static String readWireWstring(PacketReader reader) {
    int units = reader.u16();
    check(units >= 1 && units * 2 <= reader.remaining(), "valid wstring units=" + units);
    byte[] raw = reader.bytes(units * 2);
    check(raw[raw.length - 1] == 0 && raw[raw.length - 2] == 0, "null-terminated wstring");
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void verifyEnrollmentWireList(
      byte[] body,
      int expectedArrayTag,
      int expectedCount,
      int expectedPage,
      int expectedPageSize,
      int expectedTotalPages,
      String firstClassType,
      String firstCharName,
      String firstTitle,
      String firstMessage,
      int firstLevel) {
    PacketReader reader = new PacketReader(body);
    check(reader.u32() == 0L, "Result == 0");
    check(reader.u16() == expectedArrayTag && reader.u16() == 14652, "array tag/type matches");
    long count = reader.u32();
    check(count == expectedCount, "array count expected=" + expectedCount + " actual=" + count);
    for (int i = 0; i < count; i++) {
      check(
          reader.u16() == P12BinaryWireCodec.itemTag16(i) && reader.u16() == 9249,
          "item header tag/type=9249 at " + i);
      long oidRegist = reader.u64();
      long oidPlayer = reader.u64();
      String classType = readWireWstring(reader);
      String charName = readWireWstring(reader);
      String title = readWireWstring(reader);
      String message = readWireWstring(reader);
      long level = reader.u32();
      int timeType = reader.u16();
      long villageDps = reader.u64();
      int isOverCome = reader.u8();
      check(reader.u16() == 60949 && reader.u16() == 30425, "ExpiredTime date_time header");
      long expiredTime = reader.u64();
      check(oidPlayer > 0 && timeType >= 0 && villageDps >= 0 && isOverCome <= 1 && expiredTime >= 0,
          "valid enrollment scalar bounds at " + i);
      if (i == 0) {
        check(oidRegist >= 0, "first oidRegist valid");
        check(firstClassType.equals(classType), "first ClassType=" + classType);
        check(firstCharName.equals(charName), "first CharacterName=" + charName);
        check(firstTitle.equals(title), "first Title=" + title);
        check(firstMessage.equals(message), "first Message=" + message);
        check(level == firstLevel, "first Level=" + level);
      }
    }
    check(reader.u16() == expectedPage, "Page matches");
    check(reader.u16() == expectedPageSize, "PageSize matches");
    check(reader.u32() == expectedTotalPages, "TotalPageCount matches");
    check(reader.remaining() == 0, "no unread trailing bytes");
  }

  private static void verifyBoardWireList(
      byte[] body,
      int expectedCount,
      int expectedPage,
      int expectedPageSize,
      int expectedTotalPages,
      String firstAuthorName,
      String firstTitle,
      String firstMessage) {
    PacketReader reader = new PacketReader(body);
    check(reader.u32() == 0L, "Board Result == 0");
    check(reader.u16() == 34631 && reader.u16() == 14652, "BoardList tag=34631 type=14652");
    long count = reader.u32();
    check(count == expectedCount, "BoardList count expected=" + expectedCount + " actual=" + count);
    for (int i = 0; i < count; i++) {
      check(
          reader.u16() == P12BinaryWireCodec.itemTag16(i)
              && reader.u16() == MentorReadModel.MENTOR_BOARD_ENTRY_TYPE16,
          "board item header at " + i);
      long postId = reader.u64();
      long authorId = reader.u64();
      String authorName = readWireWstring(reader);
      String title = readWireWstring(reader);
      String message = readWireWstring(reader);
      check(
          reader.u16() == MentorReadModel.BOARD_CREATED_TIME_TAG16 && reader.u16() == 30425,
          "board createdAt date_time header");
      long createdAt = reader.u64();
      check(postId > 0 && authorId > 0 && createdAt > 0, "board post ids/time valid");
      if (i == 0) {
        check(firstAuthorName.equals(authorName), "first board CharacterName=" + authorName);
        check(firstTitle.equals(title), "first board Title=" + title);
        check(firstMessage.equals(message), "first board Message=" + message);
      }
    }
    check(reader.u16() == expectedPage, "Board Page matches");
    check(reader.u16() == expectedPageSize, "Board PageSize matches");
    check(reader.u32() == expectedTotalPages, "Board TotalPageCount matches");
    check(reader.remaining() == 0, "Board no unread trailing bytes");
  }

  private static void testMentorListWirePayloads(Path dir) throws Exception {
    Path wireDbPath = dir.resolve("mentor-wire.db");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database wireDb = new Database(wireDbPath.toString(), SoloBalance.from(props))) {
      try {
        seedCharacters(wireDb);
        P12WaveStateDao dao = new P12WaveStateDao(wireDb);
        Session mentorSession = new Session("wire-mentor", null, null);
        mentorSession.characterId(1);
        mentorSession.accountId(1L);
        mentorSession.account("mentor1");

        byte[] page1Req = new PacketWriter().u16(1).u16(10).toByteArray();
        byte[] page99Req = new PacketWriter().u16(99).u16(10).toByteArray();

        // 1. 空表场景：三张列表均返回 Result=0、0 元素数组且无残余字节
        verifyEnrollmentWireList(
            dispatchMentorRoute(wireDb, mentorSession, 0xA2BE, 50086, page1Req).body(),
            61792, 0, 1, 10, 1, "", "", "", "", 0);
        verifyEnrollmentWireList(
            dispatchMentorRoute(wireDb, mentorSession, 0xB2C2, 24248, page1Req).body(),
            16407, 0, 1, 10, 1, "", "", "", "", 0);
        verifyBoardWireList(
            dispatchMentorRoute(wireDb, mentorSession, 0xBF3E, 42985, page1Req).body(),
            0, 1, 10, 1, "", "", "");

        // 2. 插入 2 条活跃师傅登记、2 条拜师申请、2 条公告主帖及 1 条回复
        long reg1 = P12FriendMentorService.registerMentor(dao, 1, "MentorOne", 1, "T1", "Msg1");
        long reg2 = P12FriendMentorService.registerMentor(dao, 8, "MentorTwo", 2, "T2", "Msg2");
        P12FriendMentorService.applyMentor(dao, reg1, 1, 2);
        P12FriendMentorService.applyMentor(dao, reg1, 1, 3);
        long post1 = P12FriendMentorService.postBoard(dao, 1, 0, "BoardT1", "BoardBody1");
        P12FriendMentorService.postBoard(dao, 2, post1, "", "ReplyIncluded");
        P12FriendMentorService.postBoard(dao, 8, 0, "BoardT2", "BoardBody2");
        check(reg1 > 0 && reg2 > reg1, "seeded 2 active mentor registrations");

        // 3. 无 ClassInfo 表时安全降级为 ClassType=""，且首条字段与 DB 真实值一致
        verifyEnrollmentWireList(
            dispatchMentorRoute(wireDb, mentorSession, 0xA2BE, 50086, page1Req).body(),
            61792, 2, 1, 10, 1, "", "MentorTwo", "T2", "Msg2", 70);
        verifyEnrollmentWireList(
            dispatchMentorRoute(wireDb, mentorSession, 0xB2C2, 24248, page1Req).body(),
            16407, 2, 1, 10, 1, "", "PupilTwo", "T1", "Msg1", 25);
        verifyBoardWireList(
            dispatchMentorRoute(wireDb, mentorSession, 0xBF3E, 42985, page1Req).body(),
            3, 1, 10, 1, "MentorTwo", "BoardT2", "BoardBody2");

        // 4. 存在 ClassInfo 表时正确联表解析 ClassType
        exec(wireDb, "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT)");
        exec(wireDb, "INSERT INTO ClassInfo(Id, ClassType) VALUES('WARRIOR','1'),('ROGUE','2')");
        verifyEnrollmentWireList(
            dispatchMentorRoute(wireDb, mentorSession, 0xA2BE, 50086, page1Req).body(),
            61792, 2, 1, 10, 1, "WARRIOR", "MentorTwo", "T2", "Msg2", 70);
        verifyEnrollmentWireList(
            dispatchMentorRoute(wireDb, mentorSession, 0xB2C2, 24248, page1Req).body(),
            16407, 2, 1, 10, 1, "ROGUE", "PupilTwo", "T1", "Msg1", 25);

        // 5. 越界页（page=99）均返回 Result=0、0 元素数组且无残余字节
        verifyEnrollmentWireList(
            dispatchMentorRoute(wireDb, mentorSession, 0xA2BE, 50086, page99Req).body(),
            61792, 0, 99, 10, 1, "", "", "", "", 0);
        verifyEnrollmentWireList(
            dispatchMentorRoute(wireDb, mentorSession, 0xB2C2, 24248, page99Req).body(),
            16407, 0, 99, 10, 1, "", "", "", "", 0);
        verifyBoardWireList(
            dispatchMentorRoute(wireDb, mentorSession, 0xBF3E, 42985, page99Req).body(),
            0, 99, 10, 1, "", "", "");
      } finally {
        P12WaveRouter.shutdownBatchEngine(wireDb);
      }
    }
  }

  private static void testMentorWriteRoutesAndStateMachine(Path dir) throws Exception {
    Properties writeProps = new Properties();
    writeProps.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dir.resolve("mentor-write-routes.db").toString(), SoloBalance.from(writeProps))) {
      seedCharacters(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      exec(
          db,
          "INSERT INTO account(id,login,password_hash) VALUES "
              + "(2001,'MentorAccW',''),(2002,'PupilAccW1',''),(2003,'PupilAccW2',''),(2004,'HighLvAccW','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
            + "(201,2001,0,'MasterW',1,70,10000),"
            + "(202,2002,0,'PupilW1',2,25,5000),"
            + "(203,2003,0,'PupilW2',3,30,5000),"
            + "(204,2004,0,'HighLvW',2,60,5000)");
    Session master = socialSession(201, 2001L, "MentorAccW");
    Session pupil1 = socialSession(202, 2002L, "PupilAccW1");
    Session pupil2 = socialSession(203, 2003L, "PupilAccW2");
    Session highLv = socialSession(204, 2004L, "HighLvAccW");

    // 1. RegistMentor (0xE9B6): strict decode + real ClassType & EnrollmentInfo fields (fallback & ClassInfo)
    callFriendSystem(dao, master, P12FriendMentorService.OP_REGIST_MENTOR, new byte[0], false);
    byte[] badRegistCtrl =
        new PacketWriter()
            .u16(1)
            .bytes(RoleListBuilder.wstr("Bad\nTitle"))
            .bytes(RoleListBuilder.wstr("Msg"))
            .toByteArray();
    callFriendSystem(dao, master, P12FriendMentorService.OP_REGIST_MENTOR, badRegistCtrl, false);

    byte[] validRegist =
        new PacketWriter()
            .u16(2)
            .bytes(RoleListBuilder.wstr("Veteran Carry"))
            .bytes(RoleListBuilder.wstr("Daily raid runs"))
            .toByteArray();
    Map<String, Object> regDecoded =
        decodeFriendReply(dao, master, P12FriendMentorService.OP_REGIST_MENTOR, validRegist, true);
    long regId = ((Number) regDecoded.get("OidRegist")).longValue();
    check(regId > 0, "RegistMentor returned real OidRegist");
    check("WARRIOR".equals(regDecoded.get("ClassType")), "RegistMentor fallback ClassType is WARRIOR");
    check("MasterW".equals(regDecoded.get("CharacterName")), "RegistMentor CharacterName matches");
    check("Veteran Carry".equals(regDecoded.get("Title")), "RegistMentor Title matches");
    check("Daily raid runs".equals(regDecoded.get("Message")), "RegistMentor Message matches");
    check(((Number) regDecoded.get("Level")).intValue() == 70, "RegistMentor Level == 70");
    check(((Number) regDecoded.get("TimeType")).intValue() == 2, "RegistMentor TimeType == 2");
    check(((Number) regDecoded.get("ExpiredTime")).longValue() > 0L, "RegistMentor ExpiredTime > 0");
    check(
        "Veteran Carry".equals(scalarText(db, "SELECT title FROM p12_mentor_registration WHERE id=?", regId))
            && "Daily raid runs".equals(scalarText(db, "SELECT message FROM p12_mentor_registration WHERE id=?", regId))
            && scalar(db, "SELECT time_type FROM p12_mentor_registration WHERE id=?", regId) == 2L,
        "RegistMentor persisted custom title, message, timeType");

    // Seed ClassInfo table and verify real ClassInfo.Id resolution
    exec(db, "CREATE TABLE IF NOT EXISTS ClassInfo (Id TEXT, ClassType TEXT)");
    exec(db, "INSERT INTO ClassInfo(Id, ClassType) VALUES ('BERSERKER', '1'), ('ASSASSIN', '2'), ('ELEMENTALIST', '3')");
    Map<String, Object> regWithClassInfo =
        decodeFriendReply(dao, master, P12FriendMentorService.OP_REGIST_MENTOR, validRegist, true);
    regId = ((Number) regWithClassInfo.get("OidRegist")).longValue();
    check("BERSERKER".equals(regWithClassInfo.get("ClassType")), "RegistMentor resolves ClassInfo.Id");

    // 2. RequestApplyMentor (0x7663): custom fields, ClassType, graduation level guard, trailing byte guard
    byte[] applyTrailing = new PacketWriter().u64(regId).u64(201L).u8(1).toByteArray();
    callFriendSystem(dao, pupil1, P12FriendMentorService.OP_APPLY_MENTOR, applyTrailing, false);
    byte[] applyHighLv = new PacketWriter().u64(regId).u64(201L).toByteArray();
    callFriendSystem(dao, highLv, P12FriendMentorService.OP_APPLY_MENTOR, applyHighLv, false);

    byte[] applyPupil1 =
        new PacketWriter()
            .u64(regId)
            .u64(201L)
            .u16(3)
            .bytes(RoleListBuilder.wstr("Eager Pupil"))
            .bytes(RoleListBuilder.wstr("Active nightly"))
            .toByteArray();
    Map<String, Object> applyDecoded =
        decodeFriendReply(dao, pupil1, P12FriendMentorService.OP_APPLY_MENTOR, applyPupil1, true);
    long applyId1 = ((Number) applyDecoded.get("OidApply")).longValue();
    check(applyId1 > 0 && ((Number) applyDecoded.get("OidRegist")).longValue() == regId, "ApplyMentor IDs match");
    check("ASSASSIN".equals(applyDecoded.get("ClassType")), "ApplyMentor resolves ClassInfo.Id");
    check("Eager Pupil".equals(applyDecoded.get("Title")), "ApplyMentor Title matches");
    check("Active nightly".equals(applyDecoded.get("Message")), "ApplyMentor Message matches");
    check(((Number) applyDecoded.get("Level")).intValue() == 25, "ApplyMentor Level == 25");
    check(((Number) applyDecoded.get("TimeType")).intValue() == 3, "ApplyMentor TimeType == 3");
    check(((Number) applyDecoded.get("ExpiredTime")).longValue() > 0L, "ApplyMentor ExpiredTime > 0");
    check(
        "Eager Pupil".equals(scalarText(db, "SELECT title FROM p12_mentor_binding WHERE id=?", applyId1))
            && "Active nightly".equals(scalarText(db, "SELECT message FROM p12_mentor_binding WHERE id=?", applyId1))
            && scalar(db, "SELECT time_type FROM p12_mentor_binding WHERE id=?", applyId1) == 3L,
        "ApplyMentor persisted custom title, message, timeType");

    // 3. ReplyMentorApply (0xBF03): short 8-byte body rejected, explicit reject -> BROKEN, explicit accept -> ACTIVE
    callFriendSystem(
        dao, master, P12FriendMentorService.OP_REPLY_MENTOR, new PacketWriter().u64(applyId1).toByteArray(), false);
    check(
        "PENDING".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", applyId1)),
        "8-byte short ReplyMentorApply rejected and binding stays PENDING");
    callFriendSystem(
        dao,
        master,
        P12FriendMentorService.OP_REPLY_MENTOR,
        new PacketWriter().u64(applyId1).u8(0).toByteArray(),
        true);
    check(
        "BROKEN".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", applyId1)),
        "explicit reject ReplyMentorApply transitions binding to BROKEN");

    List<String> pushEvents = new java.util.ArrayList<>();
    P12FriendMentorService.setPushHook((targetId, op, fields) -> pushEvents.add(targetId + ":" + op));
    try {
      Map<String, Object> applyAgain =
          decodeFriendReply(dao, pupil1, P12FriendMentorService.OP_APPLY_MENTOR, applyPupil1, true);
      long activeBindingId = ((Number) applyAgain.get("OidApply")).longValue();
      callFriendSystem(
          dao,
          master,
          P12FriendMentorService.OP_REPLY_MENTOR,
          new PacketWriter().u64(activeBindingId).u8(1).toByteArray(),
          true);
      check(
          "ACTIVE".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", activeBindingId)),
          "explicit accept ReplyMentorApply transitions binding to ACTIVE");
      check(
          pushEvents.contains("201:" + P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE)
              && pushEvents.contains("202:" + P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE),
          "accept ReplyMentorApply invokes TotalMentoringInfoChange push hook");

      // 4. MentorBoardPosting (0x2D4D) & MentorBoardPostingReply (0x97BE)
      byte[] boardPost =
          new PacketWriter()
              .bytes(RoleListBuilder.wstr("LF Apprentice"))
              .bytes(RoleListBuilder.wstr("Need active mage for dungeons"))
              .toByteArray();
      Map<String, Object> postDecoded =
          decodeFriendReply(dao, master, P12FriendMentorService.OP_MENTOR_BOARD_POST, boardPost, true);
      check(((Number) postDecoded.get("Result")).intValue() == 0, "MentorBoardPosting accepted");
      long postId = scalar(db, "SELECT id FROM p12_mentor_board WHERE author_id=201 AND parent_id=0 ORDER BY id DESC LIMIT 1");
      check(
          "LF Apprentice".equals(scalarText(db, "SELECT title FROM p12_mentor_board WHERE id=?", postId))
              && "Need active mage for dungeons".equals(scalarText(db, "SELECT content FROM p12_mentor_board WHERE id=?", postId)),
          "MentorBoardPosting persisted real title and content");

      byte[] badReply =
          new PacketWriter().u64(999999L).bytes(RoleListBuilder.wstr("Ghost reply")).toByteArray();
      callFriendSystem(dao, pupil2, P12FriendMentorService.OP_MENTOR_BOARD_REPLY, badReply, false);
      byte[] goodReply =
          new PacketWriter().u64(postId).bytes(RoleListBuilder.wstr("I am interested!")).toByteArray();
      callFriendSystem(dao, pupil2, P12FriendMentorService.OP_MENTOR_BOARD_REPLY, goodReply, true);
      check(
          "I am interested!".equals(
              scalarText(db, "SELECT content FROM p12_mentor_board WHERE parent_id=? AND author_id=203", postId)),
          "MentorBoardPostingReply persisted real content");

      // 5. DeleteMentorInfo (0x1190): only cancels regist or PENDING apply, never breaks ACTIVE binding
      byte[] applyPupil2 = new PacketWriter().u64(regId).u64(201L).toByteArray();
      long pendingApply2 =
          ((Number) decodeFriendReply(dao, pupil2, P12FriendMentorService.OP_APPLY_MENTOR, applyPupil2, true).get("OidApply"))
              .longValue();
      // Active pupil cannot delete ACTIVE binding via DeleteMentorInfo
      callFriendSystem(
          dao, pupil1, P12FriendMentorService.OP_DELETE_MENTOR, new PacketWriter().u64(0L).u64(activeBindingId).toByteArray(), false);
      check(
          "ACTIVE".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", activeBindingId)),
          "DeleteMentorInfo cannot break ACTIVE binding");
      // Master deletes own registration -> ACTIVE binding remains ACTIVE, OidRegist == regId, OidApply == 0
      Map<String, Object> delReg =
          decodeFriendReply(
              dao, master, P12FriendMentorService.OP_DELETE_MENTOR, new PacketWriter().u64(regId).u64(0L).toByteArray(), true);
      check(
          ((Number) delReg.get("OidRegist")).longValue() == regId
              && ((Number) delReg.get("OidApply")).longValue() == 0L,
          "DeleteMentorInfo returns real OidRegist and OidApply=0");
      check(scalar(db, "SELECT active FROM p12_mentor_registration WHERE id=?", regId) == 0L, "registration deactivated");
      check(
          "ACTIVE".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", activeBindingId)),
          "DeleteMentorInfo leaves ACTIVE binding untouched");
      // Pupil2 cancels own PENDING apply -> OidApply == pendingApply2, OidRegist == 0
      Map<String, Object> delApply =
          decodeFriendReply(
              dao, pupil2, P12FriendMentorService.OP_DELETE_MENTOR, new PacketWriter().u64(0L).u64(pendingApply2).toByteArray(), true);
      check(
          ((Number) delApply.get("OidRegist")).longValue() == 0L
              && ((Number) delApply.get("OidApply")).longValue() == pendingApply2,
          "DeleteMentorInfo returns real OidApply and OidRegist=0");
      check(
          "BROKEN".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", pendingApply2)),
          "DeleteMentorInfo canceled PENDING application");

      // 6. BreakMentor (0x1A76) + BreakMentorAgreeRequest (0xA7D6): negotiate -> deny -> re-negotiate -> agree -> force break
      byte[] negotiateBreak =
          new PacketWriter().u32(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE).u64(activeBindingId).toByteArray();
      Map<String, Object> negResp =
          decodeFriendReply(dao, pupil1, P12FriendMentorService.OP_BREAK_MENTOR, negotiateBreak, true);
      check(
          ((Number) negResp.get("RequestType")).intValue() == P12FriendMentorService.BREAK_REQUEST_NEGOTIATE
              && ((Number) negResp.get("PenaltyExpireTime")).longValue() == 0L,
          "negotiate BreakMentor returns RequestType=1 and PenaltyExpireTime=0");
      check(
          "ACTIVE".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", activeBindingId))
              && scalar(db, "SELECT break_requester_id FROM p12_mentor_binding WHERE id=?", activeBindingId) == 202L,
          "negotiate BreakMentor keeps ACTIVE and records break_requester_id");
      // Requester cannot self-agree
      callFriendSystem(
          dao, pupil1, P12FriendMentorService.OP_BREAK_MENTOR_AGREE, new PacketWriter().u64(activeBindingId).u8(1).toByteArray(), false);
      // Opponent denies -> clears break request, stays ACTIVE, pushes OpponentMentoringBreakDenied
      pushEvents.clear();
      callFriendSystem(
          dao, master, P12FriendMentorService.OP_BREAK_MENTOR_AGREE, new PacketWriter().u64(activeBindingId).u8(0).toByteArray(), true);
      check(
          "ACTIVE".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", activeBindingId))
              && scalar(db, "SELECT break_requester_id FROM p12_mentor_binding WHERE id=?", activeBindingId) == 0L,
          "BreakMentorAgreeRequest deny clears request and keeps ACTIVE");
      check(
          pushEvents.contains("202:" + P12FriendMentorService.S2C_OPPONENT_MENTORING_BREAK_DENIED),
          "BreakMentorAgreeRequest deny triggers OpponentMentoringBreakDenied push hook");
      // Re-negotiate -> opponent agrees -> BROKEN with no penalty
      decodeFriendReply(dao, pupil1, P12FriendMentorService.OP_BREAK_MENTOR, negotiateBreak, true);
      callFriendSystem(
          dao, master, P12FriendMentorService.OP_BREAK_MENTOR_AGREE, new PacketWriter().u64(activeBindingId).u8(1).toByteArray(), true);
      check(
          "BROKEN".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", activeBindingId)),
          "BreakMentorAgreeRequest agree transitions binding to BROKEN");
      check(
          scalar(db, "SELECT COUNT(*) FROM p12_mentor_penalty WHERE character_id IN (201,202)") == 0L,
          "negotiated break incurs no penalty");

      // Re-register & re-bind, then force break -> writes p12_mentor_penalty and blocks during cooldown
      long regId2 =
          ((Number) decodeFriendReply(dao, master, P12FriendMentorService.OP_REGIST_MENTOR, validRegist, true).get("OidRegist"))
              .longValue();
      long binding2 =
          ((Number) decodeFriendReply(dao, pupil1, P12FriendMentorService.OP_APPLY_MENTOR, new PacketWriter().u64(regId2).u64(201L).toByteArray(), true).get("OidApply"))
              .longValue();
      callFriendSystem(dao, master, P12FriendMentorService.OP_REPLY_MENTOR, new PacketWriter().u64(binding2).u8(1).toByteArray(), true);

      byte[] forceBreak =
          new PacketWriter().u32(P12FriendMentorService.BREAK_REQUEST_FORCE).u64(binding2).toByteArray();
      Map<String, Object> forceResp =
          decodeFriendReply(dao, pupil1, P12FriendMentorService.OP_BREAK_MENTOR, forceBreak, true);
      check(
          ((Number) forceResp.get("RequestType")).intValue() == P12FriendMentorService.BREAK_REQUEST_FORCE
              && ((Number) forceResp.get("PenaltyExpireTime")).longValue() > 0L,
          "force BreakMentor returns RequestType=2 and non-zero PenaltyExpireTime");
      check(
          "BROKEN".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", binding2)),
          "force BreakMentor sets binding to BROKEN");
      check(
          scalar(db, "SELECT penalty_expire_at FROM p12_mentor_penalty WHERE character_id=202") > Instant.now().getEpochSecond(),
          "force BreakMentor persisted active penalty cooldown");
      // During penalty cooldown, pupil1 cannot register or apply
      callFriendSystem(dao, pupil1, P12FriendMentorService.OP_REGIST_MENTOR, validRegist, false);
      callFriendSystem(
          dao, pupil1, P12FriendMentorService.OP_APPLY_MENTOR, new PacketWriter().u64(regId2).u64(201L).toByteArray(), false);
    } finally {
      P12FriendMentorService.setPushHook(null);
    }

    // 7. Idempotent migration on legacy p12_mentor_binding schema
    Properties legacyProps = new Properties();
    try (Database legacyDb = new Database(dir.resolve("legacy-mentor.db").toString(), SoloBalance.from(legacyProps));
        Connection conn = legacyDb.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE p12_mentor_binding ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, regist_id INTEGER NOT NULL DEFAULT 0, "
              + "mentor_id INTEGER NOT NULL, apprentice_id INTEGER NOT NULL, "
              + "status TEXT NOT NULL DEFAULT 'PENDING', milestone_points INTEGER NOT NULL DEFAULT 0, "
              + "graduation_claimed INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)");
      P12FriendMentorService.ensureMentorSchema(conn);
      P12FriendMentorService.ensureMentorSchema(conn);
      check(
          scalar(legacyDb, "SELECT COUNT(*) FROM pragma_table_info('p12_mentor_binding') "
              + "WHERE name IN ('break_requester_id','break_requested_at','break_expires_at','title','message','time_type')") == 6L,
          "legacy p12_mentor_binding migrated idempotently with all 6 columns");
      check(
          scalar(legacyDb, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p12_mentor_penalty'") == 1L,
          "legacy migration created p12_mentor_penalty table");
    }
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("loop-g15-reg-");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dir.resolve("g15.db").toString(), SoloBalance.from(props))) {
      seedCharacters(db);
      testMentorGraduationAndReadModel(db);
      testMentorAccountBlocklistFlow(db);
      testMentorLifecycleFacadesAndLazyFallback(db);
      testMentorListWirePayloads(dir);
      testMentorWriteRoutesAndStateMachine(dir);
      testSoloRaidAndActivityRank(db);
      testOfflineAndPhase9Wiring(dir, db);
    }
    System.out.println("PASS: LoopG15MentorRaidOfflinePhase9Regression assertions=" + assertions);
  }
}
