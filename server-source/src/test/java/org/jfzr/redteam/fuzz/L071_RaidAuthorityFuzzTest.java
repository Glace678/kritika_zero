// 【模块职责】对 L071_RaidMemberAuthorityGuard 执行 0x57F0 伪造面板覆写、0xA120 候战村白名单、缺表拒入与断线成员踢人投票禁权压测。
// 【上游入口与下游输出】独立隔离 SQLite 临时库与 EmbeddedChannel Session，驱动 L071_RaidMemberAuthorityGuard 与 RaidInstanceService 校验不变量。
// 【线程模型与不变量】单线程确定性回归与固定种子模糊测试，测试结束清理临时库文件，不触碰生产数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后运行 java org.jfzr.redteam.fuzz.L071_RaidAuthorityFuzzTest 验证全部断言全绿。
package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.EntryPolicy;
import org.jfzr.pvp.RaidInstanceService.RaidActionResult;
import org.jfzr.redteam.guards.L071_RaidMemberAuthorityGuard;
import org.jfzr.redteam.guards.L071_RaidMemberAuthorityGuard.AuthoritativeProfile;
import org.jfzr.redteam.guards.L071_RaidMemberAuthorityGuard.KickAuthorityDecision;
import org.jfzr.redteam.guards.L071_RaidMemberAuthorityGuard.WaitingVillageDecision;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L071_RaidAuthorityFuzzTest {
  private static final int FUZZ_ITERATIONS = 256;
  private static final long FUZZ_SEED = 0x071A071L;

  private L071_RaidAuthorityFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l071-raid-authority-fuzz-");
    Path dbFullPath = dir.resolve("full.db");
    Path dbMissingAllPath = dir.resolve("missing_all.db");
    Path dbMissingPowerPath = dir.resolve("missing_power.db");
    try (Database fullDb = new Database(dbFullPath.toString());
        Database missingAllDb = new Database(dbMissingAllPath.toString());
        Database missingPowerDb = new Database(dbMissingPowerPath.toString())) {
      P12WaveStateDao fullDao = new P12WaveStateDao(fullDb);
      P12WaveStateDao missingAllDao = new P12WaveStateDao(missingAllDb);
      P12WaveStateDao missingPowerDao = new P12WaveStateDao(missingPowerDb);

      seedProfileTables(fullDao);
      seedOnlyCharacterTable(missingPowerDao);

      test0x57F0AuthoritativeProfileOverwriteAndFuzz(fullDao, missingAllDao);
      test0xA120WaitingVillageMapVerificationAndFuzz(fullDao);
      testMissingTableFailClosedEntryPolicy(fullDao, missingAllDao, missingPowerDao);
      testDelayedMemberKickAndVoteProhibition(fullDao);
    } finally {
      Files.deleteIfExists(dbFullPath);
      Files.deleteIfExists(dbMissingAllPath);
      Files.deleteIfExists(dbMissingPowerPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: L071_RaidAuthorityFuzzTest (all 4 suites passed)");
  }

  private static void seedProfileTables(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE rank_combat_power("
              + "character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL, "
              + "class_type INTEGER NOT NULL, level INTEGER NOT NULL, "
              + "guild_name TEXT NOT NULL, combat_power INTEGER NOT NULL, updated_at INTEGER NOT NULL)");
      st.execute(
          "INSERT INTO game_character(id, level) VALUES"
              + "(101,70),(102,65),(103,0),(104,205),(105,40),"
              + "(201,70),(202,70),"
              + "(401,70),(402,70),(403,70),(404,70),(405,70)");
      st.execute(
          "INSERT INTO rank_combat_power VALUES"
              + "(101,'Hero101',1,70,'G',25000,1),"
              + "(102,'Hero102',2,65,'G',18500,1),"
              + "(103,'BadLvl',1,0,'G',18000,1),"
              + "(104,'OverLvl',1,205,'G',18000,1),"
              + "(105,'LowLvl',1,40,'G',20000,1),"
              + "(201,'NegCp',1,70,'G',-500,1),"
              + "(202,'HugeCp',1,70,'G',100000001,1),"
              + "(401,'Leader',1,70,'G',30000,1),"
              + "(402,'MateA',2,70,'G',28000,1),"
              + "(403,'DelayedC',3,70,'G',27000,1),"
              + "(404,'TargetD',4,70,'G',26000,1),"
              + "(405,'MateE',1,70,'G',26000,1)");
    }
  }

  private static void seedOnlyCharacterTable(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INTEGER NOT NULL)");
      st.execute("INSERT INTO game_character(id, level) VALUES(101, 70)");
    }
  }

  private static void test0x57F0AuthoritativeProfileOverwriteAndFuzz(
      P12WaveStateDao dao, P12WaveStateDao missingAllDao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = RaidInstanceService.createRaid(dao, 101, 1010L, "Hero101", "AuthRaid", "RgRd01", 3);
    check(raid > 0, "create raid for 0x57F0 test");
    check(RaidInstanceService.joinRaid(dao, raid, 102, 1020L, "Hero102", 2, wk), "102 joined");

    // 1) 合规成员伪造 199 级 / 99999999 战力 + 试图置位 is_ready=1 / in_waiting_village=1
    byte[] forged199 = encodeProfilePayload(199, 555_555L, 99_999_999, 1, 1);
    AuthoritativeProfile applied =
        dao.runAtomic(
            true,
            conn ->
                L071_RaidMemberAuthorityGuard.applyAuthoritativeProfileUpdate(
                    conn, raid, 102, forged199));
    check(applied.valid(), "compliant member 102 authoritative update must succeed");
    check(applied.level() == 65, "forged level 199 must be overwritten to DB level 65");
    check(applied.overPower() == 18500, "forged overPower 99999999 must be overwritten to DB 18500");
    check(applied.villageDps() == 555_555L, "valid dps preserved");

    check(queryInt(dao, "SELECT level FROM raid_member WHERE raid_serial=" + raid + " AND character_id=102") == 65,
        "raid_member.level persisted as authoritative 65");
    check(queryInt(dao, "SELECT over_power FROM raid_member WHERE raid_serial=" + raid + " AND character_id=102") == 18500,
        "raid_member.over_power persisted as authoritative 18500");
    check(queryInt(dao, "SELECT is_ready FROM raid_member WHERE raid_serial=" + raid + " AND character_id=102") == 0,
        "0x57F0 must never tamper is_ready");
    check(queryInt(dao, "SELECT in_waiting_village FROM raid_member WHERE raid_serial=" + raid + " AND character_id=102") == 0,
        "0x57F0 must never tamper in_waiting_village");

    // 2) 随机模糊测试 256 轮伪造报文：100% 覆写为服务端 DB 权威值
    Random rng = new Random(FUZZ_SEED);
    for (int i = 0; i < FUZZ_ITERATIONS; i++) {
      int fakeLevel = (i % 3 == 0) ? 199 : rng.nextInt(1, 500_000);
      long fakeDps = rng.nextLong();
      int fakePower = (i % 2 == 0) ? 99_999_999 : rng.nextInt(1, Integer.MAX_VALUE);
      byte[] fuzzBody = encodeProfilePayload(fakeLevel, fakeDps, fakePower, 1, 1);
      AuthoritativeProfile res =
          dao.runAtomic(
              true,
              conn ->
                  L071_RaidMemberAuthorityGuard.applyAuthoritativeProfileUpdate(
                      conn, raid, 101, fuzzBody));
      check(res.valid() && res.level() == 70 && res.overPower() == 25000,
          "fuzz iteration " + i + " must strictly backfill DB level=70, overPower=25000");
      check(res.villageDps() >= 0L && res.villageDps() <= L071_RaidMemberAuthorityGuard.MAX_VILLAGE_DPS,
          "fuzz iteration " + i + " villageDps clamped within legal non-negative range");
    }

    // 3) DB 非法范围（level<=0, level>200, combat_power<0, combat_power>MAX）与缺表/缺行必须 fail-closed 拒绝
    try (Connection conn = dao.database().open()) {
      check(!L071_RaidMemberAuthorityGuard.resolveAuthoritativeProfile(conn, 103, 199, 100L, 99999999).valid(),
          "DB level=0 must be rejected");
      check(!L071_RaidMemberAuthorityGuard.resolveAuthoritativeProfile(conn, 104, 199, 100L, 99999999).valid(),
          "DB level=205 must be rejected");
      check(!L071_RaidMemberAuthorityGuard.resolveAuthoritativeProfile(conn, 201, 199, 100L, 99999999).valid(),
          "DB negative combat_power=-500 must be rejected");
      check(!L071_RaidMemberAuthorityGuard.resolveAuthoritativeProfile(conn, 202, 199, 100L, 99999999).valid(),
          "DB excessive combat_power=100000001 must be rejected");
      check(!L071_RaidMemberAuthorityGuard.resolveAuthoritativeProfile(conn, 9999, 199, 100L, 99999999).valid(),
          "missing character row must be rejected");
    }
    try (Connection missingConn = missingAllDao.database().open()) {
      AuthoritativeProfile missing =
          L071_RaidMemberAuthorityGuard.resolveAuthoritativeProfile(missingConn, 101, 199, 100L, 99999999);
      check(!missing.valid() && "MISSING_GAME_CHARACTER_TABLE".equals(missing.reason()),
          "missing profile tables must fail-closed on 0x57F0");
    }

    RaidInstanceService.onDisconnect(dao, 101);
    RaidInstanceService.onDisconnect(dao, 102);
  }

  private static void test0xA120WaitingVillageMapVerificationAndFuzz(P12WaveStateDao dao)
      throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = RaidInstanceService.createRaid(dao, 101, 1010L, "Hero101", "WaitRaid", "RgRd01", 3);
    check(raid > 0, "create raid for 0xA120 test");
    check(RaidInstanceService.joinRaid(dao, raid, 102, 1020L, "Hero102", 2, wk), "102 joined");

    // 1) Session 为 null、villageEntry=false、非候战村地图、跨区候战村、Session 角色不匹配均 100% 拒绝
    Session noVillageEntry = makeSession(102, false, "RgRd01_WaitingVillage");
    Session normalTown = makeSession(102, true, "TownA");
    Session dungeonStage = makeSession(102, true, "RgRd01_Stage01");
    Session wrongRaidVillage = makeSession(102, true, "RgRd02_WaitingVillage");
    Session emptyStage = makeSession(102, true, "   ");
    Session mismatchedChar = makeSession(101, true, "RgRd01_WaitingVillage");

    Session[] invalidSessions = {
      null, noVillageEntry, normalTown, dungeonStage, wrongRaidVillage, emptyStage, mismatchedChar
    };
    for (int i = 0; i < invalidSessions.length; i++) {
      final Session s = invalidSessions[i];
      WaitingVillageDecision dec =
          dao.runAtomic(
              true,
              conn ->
                  L071_RaidMemberAuthorityGuard.applyWaitingVillageFlag(
                      conn, raid, 102, s, true, null));
      check(!dec.allowed(), "invalid session case " + i + " must be rejected: " + dec.reason());
      check(
          queryInt(dao, "SELECT in_waiting_village FROM raid_member WHERE raid_serial=" + raid + " AND character_id=102") == 0,
          "in_waiting_village must remain 0 after rejected case " + i);
    }

    // 2) 256 轮模糊非候战村地图名压测：100% 拒绝
    Random rng = new Random(FUZZ_SEED ^ 0xA120L);
    for (int i = 0; i < FUZZ_ITERATIONS; i++) {
      String spoofStage = (i % 4 == 0) ? "" : ("Field_" + rng.nextInt(10_000));
      boolean vEntry = rng.nextBoolean();
      Session spoof = makeSession(102, vEntry, spoofStage);
      WaitingVillageDecision dec =
          L071_RaidMemberAuthorityGuard.verifyWaitingVillageSession(spoof, "RgRd01");
      check(!dec.allowed(), "fuzz non-waiting stage must be rejected: " + spoofStage);
    }

    // 3) 合法候战村 Session 放行并置位 in_waiting_village=1
    Session validWaiting = makeSession(102, true, "RgRd01_WaitingVillage");
    WaitingVillageDecision ok =
        dao.runAtomic(
            true,
            conn ->
                L071_RaidMemberAuthorityGuard.applyWaitingVillageFlag(
                    conn, raid, 102, validWaiting, true, null));
    check(ok.allowed() && "OK".equals(ok.reason()), "valid waiting village must succeed");
    check(
        queryInt(dao, "SELECT in_waiting_village FROM raid_member WHERE raid_serial=" + raid + " AND character_id=102") == 1,
        "in_waiting_village updated to 1 for valid waiting village session");

    // 4) 自定义白名单配置生效
    Session customWaiting = makeSession(102, true, "CustomRaidLobby_01");
    WaitingVillageDecision customOk =
        L071_RaidMemberAuthorityGuard.verifyWaitingVillageSession(
            customWaiting, "RgRd01", Set.of("CustomRaidLobby_01", "RgRd01_WaitingVillage"));
    check(customOk.allowed(), "configured custom waiting village whitelist must allow");

    // 5) 0x535F 离开候战村放行并清零 in_waiting_village
    WaitingVillageDecision leaveOk =
        dao.runAtomic(
            true,
            conn ->
                L071_RaidMemberAuthorityGuard.applyWaitingVillageFlag(
                    conn, raid, 102, normalTown, false, null));
    check(leaveOk.allowed(), "leaving waiting village must be allowed");
    check(
        queryInt(dao, "SELECT in_waiting_village FROM raid_member WHERE raid_serial=" + raid + " AND character_id=102") == 0,
        "in_waiting_village cleared to 0 after leaving waiting village");

    RaidInstanceService.onDisconnect(dao, 101);
    RaidInstanceService.onDisconnect(dao, 102);
  }

  private static void testMissingTableFailClosedEntryPolicy(
      P12WaveStateDao fullDao, P12WaveStateDao missingAllDao, P12WaveStateDao missingPowerDao)
      throws Exception {
    check(
        L071_RaidMemberAuthorityGuard.defaultEntryPolicy() == EntryPolicy.STRICT_REQUIRE_PROFILE,
        "default entry policy must be STRICT_REQUIRE_PROFILE");
    check(
        L071_RaidMemberAuthorityGuard.resolveEffectivePolicy(null)
            == EntryPolicy.STRICT_REQUIRE_PROFILE,
        "null entry policy must upgrade to STRICT_REQUIRE_PROFILE");
    check(
        L071_RaidMemberAuthorityGuard.resolveEffectivePolicy(EntryPolicy.STRICT)
            == EntryPolicy.STRICT_REQUIRE_PROFILE,
        "STRICT policy must upgrade to fail-closed STRICT_REQUIRE_PROFILE");

    // 1) 缺 game_character 与 rank_combat_power 表 -> 100% 拒入
    try (Connection conn = missingAllDao.database().open()) {
      RaidActionResult r1 =
          L071_RaidMemberAuthorityGuard.validateEntryFailClosed(conn, 101, "RgRd01", null);
      check(!r1.success() && r1.conditionResult() == RaidInstanceService.COND_LEVEL_TOO_LOW,
          "missing game_character must fail-closed with COND_LEVEL_TOO_LOW");

      RaidActionResult r2 =
          L071_RaidMemberAuthorityGuard.validateEntryFailClosed(
              conn, 101, "RgRd01", EntryPolicy.STRICT);
      check(!r2.success() && r2.conditionResult() == RaidInstanceService.COND_LEVEL_TOO_LOW,
          "STRICT on missing tables must fail-closed");
    }

    // 2) 有 game_character 但缺 rank_combat_power 表 -> 100% 拒入
    try (Connection conn = missingPowerDao.database().open()) {
      RaidActionResult r =
          L071_RaidMemberAuthorityGuard.validateEntryFailClosed(
              conn, 101, "RgRd01", EntryPolicy.STRICT_REQUIRE_PROFILE);
      check(!r.success() && r.conditionResult() == RaidInstanceService.COND_OVERPOWER_TOO_LOW,
          "missing rank_combat_power must fail-closed with COND_OVERPOWER_TOO_LOW");
    }

    // 3) 完整表：低等级、负战力、缺行拒入；合规成员放行
    try (Connection conn = fullDao.database().open()) {
      RaidActionResult lowLvl =
          L071_RaidMemberAuthorityGuard.validateEntryFailClosed(conn, 105, "RgRd01", null);
      check(!lowLvl.success() && lowLvl.conditionResult() == RaidInstanceService.COND_LEVEL_TOO_LOW,
          "level 40 below default minLevel 60 rejected");

      RaidActionResult negCp =
          L071_RaidMemberAuthorityGuard.validateEntryFailClosed(conn, 201, "RgRd01", null);
      check(!negCp.success() && negCp.conditionResult() == RaidInstanceService.COND_OVERPOWER_TOO_LOW,
          "negative combat_power rejected");

      RaidActionResult missingRow =
          L071_RaidMemberAuthorityGuard.validateEntryFailClosed(conn, 8888, "RgRd01", null);
      check(!missingRow.success(), "missing character row rejected");

      RaidActionResult ok =
          L071_RaidMemberAuthorityGuard.validateEntryFailClosed(conn, 101, "RgRd01", null);
      check(ok.success() && ok.conditionResult() == RaidInstanceService.COND_OK,
          "qualified character 101 accepted");
    }
  }

  private static void testDelayedMemberKickAndVoteProhibition(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = RaidInstanceService.createRaid(dao, 401, 4010L, "Leader", "KickRaid", "RgRd01", 3);
    check(raid > 0, "create raid for delayed kick test");
    check(RaidInstanceService.joinRaid(dao, raid, 402, 4020L, "MateA", 2, wk), "402 joined");
    check(RaidInstanceService.joinRaid(dao, raid, 403, 4030L, "DelayedC", 3, wk), "403 joined");
    check(RaidInstanceService.joinRaid(dao, raid, 404, 4040L, "TargetD", 4, wk), "404 joined");
    check(RaidInstanceService.startRaid(dao, raid, 401, wk), "raid started IN_PROGRESS");

    // 403 断线进入延迟状态（is_delayed = 1）
    RaidInstanceService.onDisconnect(dao, 403);
    check(
        queryInt(dao, "SELECT is_delayed FROM raid_member WHERE raid_serial=" + raid + " AND character_id=403") == 1,
        "403 must be marked is_delayed=1 after disconnect in IN_PROGRESS");

    // 1) 断线延迟成员 403 发起踢人（handleKickMember）：100% 拒绝
    Map<String, Object> delayedKickOv = new LinkedHashMap<>();
    KickAuthorityDecision kickDec =
        L071_RaidMemberAuthorityGuard.handleGuardedKickMember(
            dao, 403, null, targetIdBytes(404), delayedKickOv);
    check(!kickDec.allowed() && kickDec.isDelayed(),
        "delayed member 403 kick initiation must be rejected with isDelayed=true");
    check(Integer.valueOf(1).equals(delayedKickOv.get("Result")),
        "delayed kick overrides Result=1");
    check(queryInt(dao, "SELECT count(*) FROM raid_kick_vote WHERE raid_serial=" + raid) == 0,
        "no kick vote row created by delayed member");

    // 2) 在线成员 401（is_delayed=0）发起踢人投票：正常放行
    Map<String, Object> onlineKickOv = new LinkedHashMap<>();
    KickAuthorityDecision onlineKickDec =
        L071_RaidMemberAuthorityGuard.handleGuardedKickMember(
            dao, 401, makeSession(401, true, "RgRd01_WaitingVillage"), targetIdBytes(404), onlineKickOv);
    check(onlineKickDec.allowed() && !onlineKickDec.isDelayed(),
        "online member 401 kick initiation must be allowed");
    check(Integer.valueOf(0).equals(onlineKickOv.get("Result")),
        "online kick overrides Result=0");
    check(queryInt(dao, "SELECT count(*) FROM raid_kick_vote WHERE raid_serial=" + raid) == 1,
        "kick vote created by online member 401");

    // 3) 断线延迟成员 403 试图投赞成/反对票（handleAnswerKick）：100% 拒绝
    for (int i = 0; i < 16; i++) {
      byte[] voteBody = new byte[] {(byte) (i % 2)};
      Map<String, Object> delayedVoteOv = new LinkedHashMap<>();
      KickAuthorityDecision voteDec =
          L071_RaidMemberAuthorityGuard.handleGuardedAnswerKick(
              dao, 403, null, voteBody, delayedVoteOv);
      check(!voteDec.allowed() && voteDec.isDelayed(),
          "delayed member 403 vote attempt " + i + " must be rejected with isDelayed=true");
      check(Integer.valueOf(1).equals(delayedVoteOv.get("Result")),
          "delayed vote overrides Result=1");
    }
    check(queryInt(dao, "SELECT count(*) FROM raid_member WHERE raid_serial=" + raid + " AND character_id=404") == 1,
        "target 404 must still be in raid after delayed voter rejections");

    // 4) 在线成员 402（is_delayed=0）投赞成票：正常放行并完成过半踢出
    Map<String, Object> onlineVoteOv = new LinkedHashMap<>();
    KickAuthorityDecision onlineVoteDec =
        L071_RaidMemberAuthorityGuard.handleGuardedAnswerKick(
            dao, 402, makeSession(402, true, "RgRd01_WaitingVillage"), new byte[] {1}, onlineVoteOv);
    check(onlineVoteDec.allowed() && !onlineVoteDec.isDelayed(),
        "online member 402 vote must be allowed");
    check(Integer.valueOf(0).equals(onlineVoteOv.get("Result")),
        "online vote overrides Result=0");
    check(queryInt(dao, "SELECT count(*) FROM raid_member WHERE raid_serial=" + raid + " AND character_id=404") == 0,
        "target 404 kicked after majority online votes (401 + 402)");
  }

  private static Session makeSession(int charId, boolean villageEntry, String currentStage) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session s = new Session("l071-auth-" + charId, ch, Stage.GAME);
    s.characterId(charId);
    s.account("Hero" + charId);
    s.villageEntry(villageEntry);
    s.currentStage(currentStage);
    return s;
  }

  private static byte[] encodeProfilePayload(
      int level, long villageDps, int overPower, int isReady, int inWaiting) {
    PacketWriter pw = new PacketWriter();
    pw.u32(level).u64(villageDps).u32(overPower).u8(isReady).u8(inWaiting);
    return pw.toByteArray();
  }

  private static byte[] targetIdBytes(int targetId) {
    PacketWriter pw = new PacketWriter();
    pw.u32(targetId);
    return pw.toByteArray();
  }

  private static int queryInt(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "missing scalar row for: " + sql);
      return rs.getInt(1);
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
