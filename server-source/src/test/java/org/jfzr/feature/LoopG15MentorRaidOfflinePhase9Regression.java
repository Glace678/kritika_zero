// 【模块职责】回归验证 Loop G15 师徒出师防重、单人团本导演、活动排行、离线封顶与防倒退、Phase9 城镇校验与路由回执。
// 【上游入口与下游输出】在独立临时 SQLite 库中运行，直接调用 org.jfzr.feature 包内各核心模块并断言持久化与回执一致。
// 【线程模型与不变量】严禁触碰正式库；单线程顺序验证事务提交、回滚、幂等与边界拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 G15 任意模块后运行 python3 server-source/build.py 与本回归类。

package org.jfzr.feature;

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
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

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

    // 1. Bilateral milestone reward + anti-rebind duplicate prevention
    P12FriendMentorService.recordMilestone(dao, b1, 50);
    long mGold0 = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long pGold0 = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    check(
        MentorGraduation.claimMilestoneReward(dao, b1, "MS_50", 50, 1000L, 2),
        "first milestone MS_50 claim succeeds");
    check(
        !MentorGraduation.claimMilestoneReward(dao, b1, "MS_50", 50, 1000L, 2),
        "duplicate MS_50 on same binding rejected");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=1") == mGold0 + 1000L
            && scalar(db, "SELECT gold FROM game_character WHERE id=2") == pGold0 + 1000L,
        "milestone gold credited once to both");

    // Break and re-bind same pair -> cannot re-claim MS_50
    P12FriendMentorService.breakOrDeleteMentor(dao, 2, false);
    long b2 = P12FriendMentorService.applyMentor(dao, r1, 1, 2);
    check(P12FriendMentorService.replyMentor(dao, 1, b2, true), "re-bind same pair");
    P12FriendMentorService.recordMilestone(dao, b2, 100);
    check(
        !MentorGraduation.claimMilestoneReward(dao, b2, "MS_50", 50, 1000L, 2),
        "re-bound pair cannot re-claim MS_50");

    // 2. Graduation rollback on gold cap, then success, then anti-rebind graduation prevention
    long mGoldBeforeGrad = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long pGoldBeforeGrad = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    exec(
        db,
        "UPDATE game_character SET gold="
            + (Integer.MAX_VALUE - P12FriendMentorService.GRADUATION_GOLD + 1)
            + " WHERE id=2");
    expectReject(() -> MentorGraduation.claim(dao, b2), "gold cap rolls back graduation");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=1") == mGoldBeforeGrad,
        "mentor gold rolled back on pupil cap");
    exec(db, "UPDATE game_character SET gold=" + pGoldBeforeGrad + " WHERE id=2");
    check(MentorGraduation.claim(dao, b2), "graduation succeeds after restoring gold room");
    check(!MentorGraduation.claim(dao, b2), "double graduation on same binding rejected");

    // Re-bind with another mentor after graduating -> cannot claim graduation again
    long r2 = P12FriendMentorService.registerMentor(dao, 8, "mentor2", 0, "Carry2", "Hi");
    long b3 = P12FriendMentorService.applyMentor(dao, r2, 8, 2);
    check(P12FriendMentorService.replyMentor(dao, 8, b3, true), "re-bind with mentor2");
    P12FriendMentorService.recordMilestone(dao, b3, 100);
    check(
        !MentorGraduation.claim(dao, b3),
        "graduated apprentice cannot re-claim graduation after re-binding");
    P12FriendMentorService.breakOrDeleteMentor(dao, 2, false);

    // 3. Level-threshold auto graduation (level >= 60 even with 0 milestone points)
    long bLevel = P12FriendMentorService.applyMentor(dao, r2, 8, 3);
    check(P12FriendMentorService.replyMentor(dao, 8, bLevel, true), "bind pupil3 to mentor2");
    check(
        !MentorGraduation.autoGraduateOnLevelUp(dao, 3, 59),
        "level 59 does not auto-graduate");
    exec(db, "UPDATE game_character SET level=60 WHERE id=3");
    long m2GoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=8");
    check(
        MentorGraduation.autoGraduateOnLevelUp(dao, 3, 60),
        "level 60 triggers auto-graduation");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=8")
            == m2GoldBefore + P12FriendMentorService.GRADUATION_GOLD,
        "auto-graduation grants mentor gold");
    check(
        !MentorGraduation.checkAutoGraduation(dao, 3),
        "auto-graduation is idempotent");

    // 4. Mentor/Apprentice capacity limits & paginated read-model consistency
    for (long pupilId : new long[] {4, 5}) {
      check(MentorReadModel.canBind(dao, 1, pupilId), "mentor1 has capacity for " + pupilId);
      long bid = P12FriendMentorService.applyMentor(dao, r1, 1, pupilId);
      check(P12FriendMentorService.replyMentor(dao, 1, bid, true), "accept pupil " + pupilId);
    }
    // Bind 3rd active apprentice (pupil 3 is already graduated from mentor2, bind to mentor1)
    long third = P12FriendMentorService.applyMentor(dao, r1, 1, 3);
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
    check(badReply != null && badReply.opcode() == 0x48CE && badReply.body()[0] == 1,
        "out-of-range petition category rejected with status=1");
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
    Packet validPetition = wirePacket(0xC50F, "Help", "Stuck in town", 1);
    Packet okReply = Phase9GameplayRouter.dispatch(game, validPetition, null, 1, 101L);
    check(okReply != null && okReply.opcode() == 0x48CE && okReply.body()[0] == 0,
        "valid petition accepted with status=0");
    Packet rapidPetition = wirePacket(0xC50F, "Help2", "Again", 1);
    Packet cdReply = Phase9GameplayRouter.dispatch(game, rapidPetition, null, 1, 102L);
    check(cdReply != null && cdReply.body()[0] == 1, "petition cooldown enforced");
    check(
        scalar(db, "SELECT accepted FROM p9_wire_statistics WHERE owner=1 AND op=?", 0xC50F) == 1
            && scalar(db, "SELECT denied FROM p9_wire_statistics WHERE owner=1 AND op=?", 0xC50F) == 2,
        "router statistics match accepted/denied counts");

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
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("loop-g15-reg-");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dir.resolve("g15.db").toString(), SoloBalance.from(props))) {
      seedCharacters(db);
      testMentorGraduationAndReadModel(db);
      testSoloRaidAndActivityRank(db);
      testOfflineAndPhase9Wiring(dir, db);
    }
    System.out.println("PASS: LoopG15MentorRaidOfflinePhase9Regression assertions=" + assertions);
  }
}
