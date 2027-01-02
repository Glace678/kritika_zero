/* 【模块职责】覆盖 Phase9 卡牌/特质、师徒里程碑与团本阶段进度三条持久化累加链路的 32 位饱和与历史脏数据回归测试。
 * 【上游入口与下游输出】独立运行 main 入口，使用临时 SQLite 库验证 SQL 饱和上限、64 位夹紧读取与跨表一致性。
 * 【线程模型与不变量】单线程独立临时库，不污染仓内数据；边界值 100% 零静默回绕、零双重回绕白嫖、零工作流卡死、零跨表撕裂。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 Phase9WireCardCollection、Phase9Expansion、Phase9Payloads、Phase9Replies、P12FriendMentorService、MentorReadModel 或 RaidInstanceService 后复跑本类。
 */
package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.util.Comparator;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9WireCardCollection;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.pvp.RaidInstanceService;

public final class L150Run3AccumulationWrapTest {
  private static int checks = 0;

  private L150Run3AccumulationWrapTest() {}

  public static void main(String[] args) throws Exception {
    verifyPhase9CardMintAndCollectWrap();
    verifyPhase9ExpansionAddBounds();
    verifyMentorMilestoneSaturationAndDirtyGraduation();
    verifyRaidAdvancePhaseSaturationAndConsistency();
    System.out.println("PASS L150Run3AccumulationWrapTest checks=" + checks);
  }

  private static void verifyPhase9CardMintAndCollectWrap() throws Exception {
    try (TempDb fx = new TempDb("l150-run3-cards-")) {
      seedPhase9SchemaAndCard(fx);
      Phase9Endgame endgame = new Phase9Endgame(fx.db, 1L, "", Clock.systemUTC());
      Object expansion = newPhase9Expansion(endgame);
      Method collectMethod =
          Phase9WireCardCollection.class.getDeclaredMethod(
              "collectOrConfirmCards",
              expansion.getClass(),
              Connection.class,
              Phase9Wire.Request.class,
              long.class,
              int.class);
      collectMethod.setAccessible(true);

      // 1) mint saturation at Integer.MAX_VALUE (+1, +2) and non-positive rejection
      fx.exec("INSERT INTO account_login_card(account_id,card_id,count,level) VALUES(1,'Card_Low_1',2147483647,1)");
      Phase9WireCardCollection.collectCards(fx.db, 1L, "Card_Low_1", 1, "");
      checkEq(2147483647L, fx.scalar("SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Low_1'"),
          "mint(+1) saturates at INT_MAX");
      Phase9WireCardCollection.collectCards(fx.db, 1L, "Card_Low_1", 2, "");
      checkEq(2147483647L, fx.scalar("SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Low_1'"),
          "mint(+2) saturates at INT_MAX");
      expectThrows(IllegalArgumentException.class,
          () -> Phase9WireCardCollection.collectCards(fx.db, 1L, "Card_Low_1", 0, ""), "mint(0) rejected");
      expectThrows(IllegalArgumentException.class,
          () -> Phase9WireCardCollection.collectCards(fx.db, 1L, "Card_Low_1", -1, ""), "mint(-1) rejected");
      expectThrows(IllegalArgumentException.class,
          () -> Phase9WireCardCollection.collectCards(fx.db, 1L, "Card_Low_1", Integer.MIN_VALUE, ""), "mint(MIN_VALUE) rejected");

      // 2) Dirty count = 2147483648L: no double wrap to +2147483647, safely clamped to INT_MAX - 1
      fx.exec("UPDATE account_login_card SET count=2147483648 WHERE account_id=1 AND card_id='Card_Low_1'");
      Phase9Wire.Request req = Phase9Wire.parse(0xF3B8, new PacketWriter().u32(0).toByteArray());
      int gained1;
      try (Connection conn = fx.db.open()) {
        gained1 = (Integer) collectMethod.invoke(null, expansion, conn, req, 1L, 0xF3B8);
      }
      checkEq(2147483646, gained1, "dirty 2147483648L yields INT_MAX-1 without double wrap");
      checkEq(1L, fx.scalar("SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Low_1'"),
          "dirty 2147483648L reset to count=1");
      checkEq(2147483646L, fx.scalar("SELECT v FROM p9_traits WHERE owner=1 AND k='points'"),
          "points recorded after dirty 2147483648L collect");

      // 3) Dirty count = 2147483649L: does not wrap negative or lock 0xF3B8; points saturate at INT_MAX
      fx.exec("UPDATE account_login_card SET count=2147483649 WHERE account_id=1 AND card_id='Card_Low_1'");
      int gained2;
      try (Connection conn = fx.db.open()) {
        gained2 = (Integer) collectMethod.invoke(null, expansion, conn, req, 1L, 0xF3B8);
      }
      checkEq(2147483646, gained2, "dirty 2147483649L does not lock 0xF3B8");
      checkEq(1L, fx.scalar("SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Low_1'"),
          "dirty 2147483649L reset to count=1");
      checkEq(2147483647L, fx.scalar("SELECT v FROM p9_traits WHERE owner=1 AND k='points'"),
          "points saturate at INT_MAX after second collect");

      // 4) Phase9Payloads.cards and Phase9Replies.encode clamp dirty 64-bit values on the wire
      fx.exec("UPDATE account_login_card SET count=2147483648, level=2147483650 WHERE account_id=1 AND card_id='Card_Low_1'");
      fx.exec("UPDATE p9_traits SET v=2147483655 WHERE owner=1 AND k='points'");
      Class<?> repliesCls = Class.forName("org.jfzr.feature.Phase9Replies");
      Class<?> respDataCls = Class.forName("org.jfzr.feature.Phase9ResponseData");
      Method encodeMethod =
          repliesCls.getDeclaredMethod(
              "encode",
              Phase9Endgame.class,
              Phase9Wire.Request.class,
              int.class,
              int.class,
              int.class,
              respDataCls);
      encodeMethod.setAccessible(true);
      Constructor<?> respCtor = respDataCls.getDeclaredConstructor();
      respCtor.setAccessible(true);
      Packet pkt = (Packet) encodeMethod.invoke(null, endgame, req, 1, 0, 1, respCtor.newInstance());
      PacketReader reader = new PacketReader(pkt.body());
      checkEq(0L, reader.u32(), "0xF3B8 status=0");
      checkEq(org.jfzr.protocol.OpcodeHash.hash16("Cards"), reader.u16(), "Cards field tag");
      reader.u16(); // MAP_TAG
      checkEq(1L, reader.u32(), "1 card entry");
      checkEq("Card_Low_1", readWide(reader), "card id");
      checkEq(org.jfzr.protocol.OpcodeHash.hash16("item_second_0"), reader.u16(), "pair item tag");
      checkEq(org.jfzr.protocol.OpcodeHash.hash16("pair"), reader.u16(), "pair type tag");
      checkEq(2147483647L, reader.u32(), "wire card count clamped to INT_MAX");
      checkEq(2147483647L, reader.u32(), "wire card level clamped to INT_MAX");
      checkEq(2147483647L, reader.u32(), "wire points clamped to INT_MAX");
    }
  }

  private static String readWide(PacketReader reader) {
    int charsWithNull = reader.u16();
    byte[] raw = reader.bytes((charsWithNull - 1) * 2);
    reader.u16(); // trailing null terminator
    return new String(raw, java.nio.charset.StandardCharsets.UTF_16LE);
  }

  private static void verifyPhase9ExpansionAddBounds() throws Exception {
    try (TempDb fx = new TempDb("l150-run3-exp-")) {
      seedPhase9SchemaAndCard(fx);
      Phase9Endgame endgame = new Phase9Endgame(fx.db, 1L, "", Clock.systemUTC());
      Object expansion = newPhase9Expansion(endgame);
      Method addMethod =
          expansion.getClass().getDeclaredMethod("add", Connection.class, String.class, int.class);
      addMethod.setAccessible(true);

      try (Connection conn = fx.db.open()) {
        // Normal add and subtract
        addMethod.invoke(expansion, conn, "trait_norm", 10);
        addMethod.invoke(expansion, conn, "trait_norm", -4);
        checkEq(6L, fx.scalar("SELECT v FROM p9_traits WHERE owner=1 AND k='trait_norm'"),
            "normal add/subtract preserved");

        // Integer.MIN_VALUE rejected cleanly without negation overflow
        expectReflectionThrows(IllegalArgumentException.class,
            () -> addMethod.invoke(expansion, conn, "trait_norm", Integer.MIN_VALUE),
            "add(Integer.MIN_VALUE) rejected");
        checkEq(6L, fx.scalar("SELECT v FROM p9_traits WHERE owner=1 AND k='trait_norm'"),
            "trait_norm unchanged after MIN_VALUE rejection");

        // Saturation at Integer.MAX_VALUE
        addMethod.invoke(expansion, conn, "trait_cap", Integer.MAX_VALUE);
        checkEq(2147483647L, fx.scalar("SELECT v FROM p9_traits WHERE owner=1 AND k='trait_cap'"),
            "add(INT_MAX) inserts INT_MAX");
        addMethod.invoke(expansion, conn, "trait_cap", 1);
        checkEq(2147483647L, fx.scalar("SELECT v FROM p9_traits WHERE owner=1 AND k='trait_cap'"),
            "add(+1) at INT_MAX saturates");
        addMethod.invoke(expansion, conn, "trait_cap", Integer.MAX_VALUE);
        checkEq(2147483647L, fx.scalar("SELECT v FROM p9_traits WHERE owner=1 AND k='trait_cap'"),
            "add(INT_MAX) at INT_MAX saturates");
      }
    }
  }

  private static void verifyMentorMilestoneSaturationAndDirtyGraduation() throws Exception {
    try (TempDb fx = new TempDb("l150-run3-mentor-")) {
      P12WaveStateDao dao = new P12WaveStateDao(fx.db);
      seedMentorCharacters(fx);

      // 1) recordMilestone saturation
      long binding1 = insertActiveBinding(fx, 101L, 102L, 0L);
      var b1 = P12FriendMentorService.recordMilestone(dao, binding1, Integer.MAX_VALUE - 5);
      checkEq(Integer.MAX_VALUE - 5, b1.milestonePoints(), "recordMilestone near INT_MAX");
      var b2 = P12FriendMentorService.recordMilestone(dao, binding1, 10);
      checkEq(Integer.MAX_VALUE, b2.milestonePoints(), "recordMilestone saturates at INT_MAX");
      checkEq(2147483647L, fx.scalar("SELECT milestone_points FROM p12_mentor_binding WHERE id=" + binding1),
          "DB milestone_points saturated at INT_MAX");
      expectThrows(BusinessRejectionException.class,
          () -> P12FriendMentorService.recordMilestone(dao, binding1, 0), "recordMilestone(0) rejected");
      expectThrows(BusinessRejectionException.class,
          () -> P12FriendMentorService.recordMilestone(dao, binding1, -1), "recordMilestone(-1) rejected");

      // 2) onPartyStageCleared / advancePartyMilestones saturation
      long binding2 = insertActiveBinding(fx, 201L, 202L, Integer.MAX_VALUE - 5L);
      int advanced = P12FriendMentorService.onPartyStageCleared(dao, List.of(201L, 202L), 50, "stage-sat-1");
      checkEq(1, advanced, "party milestone advanced");
      checkEq(2147483647L, fx.scalar("SELECT milestone_points FROM p12_mentor_binding WHERE id=" + binding2),
          "party milestone saturated at INT_MAX in DB");

      // 3) Dirty milestone_points = 2147483655L: MentorReadModel clamps & claimGraduation returns true
      long dirtyBinding = insertActiveBinding(fx, 301L, 302L, 2147483655L);
      Class<?> readModelCls = Class.forName("org.jfzr.feature.MentorReadModel");
      Method queryBinding = readModelCls.getDeclaredMethod("queryBinding", Connection.class, long.class);
      queryBinding.setAccessible(true);
      try (Connection conn = fx.db.open()) {
        var read = (P12FriendMentorService.MentorBinding) queryBinding.invoke(null, conn, dirtyBinding);
        checkEq(Integer.MAX_VALUE, read.milestonePoints(), "MentorReadModel clamps dirty 2147483655L to INT_MAX");
      }
      boolean graduated = P12FriendMentorService.claimGraduation(dao, dirtyBinding);
      check(graduated, "claimGraduation returns true on dirty 2147483655L binding");
    }
  }

  private static void verifyRaidAdvancePhaseSaturationAndConsistency() throws Exception {
    try (TempDb fx = new TempDb("l150-run3-raid-")) {
      P12WaveStateDao dao = new P12WaveStateDao(fx.db);
      int raid = RaidInstanceService.createRaid(dao, 401, 401L, "Lead", "WrapRaid", "SKY_RAID", 5);
      check(RaidInstanceService.startRaid(dao, raid, 401, "2027-W01"), "raid started");

      // Reject non-positive deltas
      checkEq(-1, RaidInstanceService.advancePhase(dao, raid, 0), "advancePhase(0) rejected");
      checkEq(-1, RaidInstanceService.advancePhase(dao, raid, -1), "advancePhase(-1) rejected");
      checkEq(-1, RaidInstanceService.advancePhase(dao, raid, Integer.MIN_VALUE), "advancePhase(MIN_VALUE) rejected");

      // Set progress_point = Integer.MAX_VALUE - 5 and advance with delta = 10
      fx.exec("UPDATE raid_instance SET progress_point=" + (Integer.MAX_VALUE - 5) + " WHERE raid_serial=" + raid);
      int nextPhase = RaidInstanceService.advancePhase(dao, raid, 10);
      checkEq(2, nextPhase, "raid advanced to phase 2");

      long instanceProgress = fx.scalar("SELECT progress_point FROM raid_instance WHERE raid_serial=" + raid);
      long stage1Progress = fx.scalar(
          "SELECT progress_point FROM raid_stage_state WHERE raid_serial=" + raid + " AND phase_number=1");
      long stage2Progress = fx.scalar(
          "SELECT progress_point FROM raid_stage_state WHERE raid_serial=" + raid + " AND phase_number=2");
      checkEq(2147483647L, instanceProgress, "raid_instance.progress_point saturated at INT_MAX");
      checkEq(2147483647L, stage1Progress, "raid_stage_state(phase 1).progress_point equals INT_MAX");
      checkEq(2147483647L, stage2Progress, "raid_stage_state(phase 2).progress_point equals INT_MAX");
      checkEq(instanceProgress, stage1Progress, "raid_instance and raid_stage_state strictly consistent");
    }
  }

  private static Object newPhase9Expansion(Phase9Endgame endgame) throws Exception {
    Class<?> cls = Class.forName("org.jfzr.feature.Phase9Expansion");
    Constructor<?> ctor = cls.getDeclaredConstructor(Phase9Endgame.class);
    ctor.setAccessible(true);
    return ctor.newInstance(endgame);
  }

  private static void seedPhase9SchemaAndCard(TempDb fx) throws Exception {
    fx.exec("INSERT INTO account(id,login,password_hash) VALUES(1,'p9user','x')");
    fx.exec("INSERT INTO game_character(id,account_id,slot_index,name,level,exp,gold,dia) "
        + "VALUES(1,1,0,'P9Hero',70,0,1000,0)");
    fx.exec("CREATE TABLE IF NOT EXISTS account_login_card ("
        + "account_id INTEGER NOT NULL REFERENCES account(id), "
        + "card_id TEXT NOT NULL, count INTEGER NOT NULL DEFAULT 0, "
        + "level INTEGER NOT NULL DEFAULT 0, win_count INTEGER NOT NULL DEFAULT 0, "
        + "draw_count INTEGER NOT NULL DEFAULT 0, lose_count INTEGER NOT NULL DEFAULT 0, "
        + "PRIMARY KEY(account_id,card_id))");
    fx.exec("CREATE TABLE IF NOT EXISTS RandomCardInfo(Id TEXT PRIMARY KEY, Grade TEXT NOT NULL)");
    fx.exec("INSERT INTO RandomCardInfo(Id,Grade) VALUES('Card_Low_1','LOW')");
    Class<?> expCls = Class.forName("org.jfzr.feature.Phase9Expansion");
    Method install = expCls.getDeclaredMethod("install", Statement.class);
    install.setAccessible(true);
    try (Connection conn = fx.db.open(); Statement st = conn.createStatement()) {
      install.invoke(null, st);
    }
  }

  private static void seedMentorCharacters(TempDb fx) throws Exception {
    int[][] pairs = {{101, 102}, {201, 202}, {301, 302}};
    for (int[] pair : pairs) {
      for (int id : pair) {
        fx.exec("INSERT INTO account(id,login,password_hash) VALUES(" + id + ",'u" + id + "','x')");
        fx.exec("INSERT INTO game_character(id,account_id,slot_index,name,level,exp,gold,dia) "
            + "VALUES(" + id + "," + id + ",0,'Char" + id + "',70,0,1000,0)");
      }
    }
    try (Connection conn = fx.db.open()) {
      Method ensure = P12FriendMentorService.class.getDeclaredMethod("ensureMentorSchema", Connection.class);
      ensure.setAccessible(true);
      ensure.invoke(null, conn);
    }
  }

  private static long insertActiveBinding(TempDb fx, long mentorId, long apprenticeId, long points) throws Exception {
    fx.exec("INSERT INTO p12_mentor_binding(regist_id,mentor_id,apprentice_id,status,milestone_points,"
        + "graduation_claimed,updated_at) VALUES(0," + mentorId + "," + apprenticeId
        + ",'ACTIVE'," + points + ",0,1)");
    return fx.scalar("SELECT id FROM p12_mentor_binding WHERE mentor_id=" + mentorId
        + " AND apprentice_id=" + apprenticeId);
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAILED: " + msg);
    }
    checks++;
  }

  private static void checkEq(long expected, long actual, String msg) {
    if (expected != actual) {
      throw new AssertionError("FAILED " + msg + ": expected=" + expected + " actual=" + actual);
    }
    checks++;
  }

  private static void checkEq(Object expected, Object actual, String msg) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError("FAILED " + msg + ": expected=" + expected + " actual=" + actual);
    }
    checks++;
  }

  @FunctionalInterface
  private interface ThrowingOp {
    void run() throws Exception;
  }

  private static void expectThrows(Class<? extends Throwable> type, ThrowingOp op, String msg) {
    try {
      op.run();
    } catch (Throwable t) {
      if (type.isInstance(t)) {
        checks++;
        return;
      }
      throw new AssertionError("FAILED " + msg + ": wrong exception " + t, t);
    }
    throw new AssertionError("FAILED " + msg + ": expected " + type.getSimpleName());
  }

  private static void expectReflectionThrows(Class<? extends Throwable> type, ThrowingOp op, String msg) {
    try {
      op.run();
    } catch (InvocationTargetException ite) {
      Throwable cause = ite.getCause();
      if (type.isInstance(cause)) {
        checks++;
        return;
      }
      throw new AssertionError("FAILED " + msg + ": wrong cause " + cause, cause);
    } catch (Throwable t) {
      if (type.isInstance(t)) {
        checks++;
        return;
      }
      throw new AssertionError("FAILED " + msg + ": wrong exception " + t, t);
    }
    throw new AssertionError("FAILED " + msg + ": expected " + type.getSimpleName());
  }

  private static final class TempDb implements AutoCloseable {
    final Path dir;
    final Database db;

    TempDb(String prefix) throws Exception {
      this.dir = Files.createTempDirectory(prefix);
      this.db = new Database(
          dir.resolve("test.db").toString(),
          new org.jfzr.balance.SoloBalance(true, 0, 0, 0, 1, 150, 0));
      this.db.applySchema();
    }

    void exec(String sql) throws Exception {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(sql);
      }
    }

    long scalar(String sql) throws Exception {
      try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }

    @Override
    public void close() throws Exception {
      db.close();
      try (var stream = Files.walk(dir)) {
        stream.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }
}
