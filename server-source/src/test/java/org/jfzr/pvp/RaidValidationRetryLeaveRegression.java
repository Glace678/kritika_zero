// 【模块职责】验证团本分层准入门槛校验、开团全员校验、团灭重置重试与末人离团语义统一。
// 【上游入口与下游输出】隔离临时 SQLite 库，直接驱动 RaidInstanceService 网络入口与策略接口。
// 【线程模型与不变量】单 JVM 串行断言，不触碰生产库，验证事务原子性与无表/有表夹具兼容。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更团本准入、开团、团灭重试或离团规则后必须运行本测试。
package org.jfzr.pvp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

public final class RaidValidationRetryLeaveRegression {
  private RaidValidationRetryLeaveRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("raid-validation-retry-leave-");
    Path dbWithProfile = dir.resolve("with_profile.db");
    Path dbMinimal = dir.resolve("minimal_no_profile.db");
    try (Database db = new Database(dbWithProfile.toString());
        Database minimalDb = new Database(dbMinimal.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12WaveStateDao minimalDao = new P12WaveStateDao(minimalDb);
      seedProfileTables(dao);
      testEntryThresholdsWithProfileTables(dao);
      testRecruitInviteApproveAndStartEntryValidation(dao);
      testEntryPolicyWithoutProfileTables(minimalDao);
      testStrictStartRaidValidation(dao);
      testRaidFailResetLeaveDisconnectAndRetry(dao);
      testUnifiedLastMemberLeaveSemantics(dao);
      testTerminalStateGuardsRetryCleanupAndDelayedStart(dao);
      testDepartedLeaderCannotGhostRetryOrFail(dao);
    } finally {
      Files.deleteIfExists(dbWithProfile);
      Files.deleteIfExists(dbMinimal);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: RaidValidationRetryLeaveRegression (all 8 suites passed)");
  }

  private static void seedProfileTables(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character("
          + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL, "
          + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE rank_combat_power("
          + "character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL, "
          + "class_type INTEGER NOT NULL, level INTEGER NOT NULL, "
          + "guild_name TEXT NOT NULL, combat_power INTEGER NOT NULL, updated_at INTEGER NOT NULL)");
      // 101: qualified (lvl 70, cp 25000); 102: low level (lvl 45, cp 25000)
      // 103: low OverPower (lvl 70, cp 5000); 104: missing rank_combat_power row (lvl 70)
      // 105: qualified mate (lvl 65, cp 18000); 106: qualified mate 2 (lvl 68, cp 22000)
      st.execute("INSERT INTO game_character(id, level) VALUES"
          + "(101,70),(102,45),(103,70),(104,70),(105,65),(106,68),"
          + "(201,70),(202,70),(203,70),(301,70),(302,70),(303,70),"
          + "(401,70),(402,70),(403,70),(501,70),(502,70),(503,70)");
      st.execute("INSERT INTO rank_combat_power VALUES"
          + "(101,'QualLead',1,70,'G',25000,1),"
          + "(102,'LowLvl',1,45,'G',25000,1),"
          + "(103,'LowCp',1,70,'G',5000,1),"
          + "(105,'QualMate1',2,65,'G',18000,1),"
          + "(106,'QualMate2',3,68,'G',22000,1),"
          + "(201,'StartLead',1,70,'G',30000,1),"
          + "(202,'StartMate',2,70,'G',30000,1),"
          + "(203,'SoloLead',1,70,'G',30000,1),"
          + "(301,'FailLead',1,70,'G',30000,1),"
          + "(302,'FailMate',2,70,'G',30000,1),"
          + "(303,'FailMate2',3,70,'G',30000,1),"
          + "(401,'LeaveProg',1,70,'G',30000,1),"
          + "(402,'LeaveRec',1,70,'G',30000,1),"
          + "(403,'LeaveTwo',2,70,'G',30000,1),"
          + "(501,'GhostLead',1,70,'G',30000,1),"
          + "(502,'GhostMate',2,70,'G',30000,1),"
          + "(503,'GhostOther',3,70,'G',30000,1)");
    }
  }

  private static void testEntryThresholdsWithProfileTables(P12WaveStateDao dao) throws Exception {
    RaidInstanceService.configureEntryRequirement(dao, "ABYSS_RAID", 60, 15000L);
    var req = RaidInstanceService.entryRequirement(dao, "ABYSS_RAID");
    check(req.minLevel() == 60 && req.minOverPower() == 15000L, "custom entry requirement stored");

    // Low level rejected on OP_CREATE_RAID
    Map<String, Object> lowLvlCreate = sendCreateRaid(dao, 102, "LowLvlRoom", "ABYSS_RAID");
    check(Integer.valueOf(1).equals(lowLvlCreate.get("Result")), "low level create rejected");
    check(Integer.valueOf(RaidInstanceService.COND_LEVEL_TOO_LOW).equals(
        lowLvlCreate.get("ConditionResult")), "low level condition code");
    check(lowLvlCreate.get("BlockReason") instanceof String s && s.contains("level"),
        "low level reason returned");
    check(queryInt(dao, "SELECT count(*) FROM raid_member WHERE character_id=102") == 0,
        "no dirty member row on low level create rejection");

    // Low OverPower rejected on OP_CREATE_RAID
    Map<String, Object> lowCpCreate = sendCreateRaid(dao, 103, "LowCpRoom", "ABYSS_RAID");
    check(Integer.valueOf(1).equals(lowCpCreate.get("Result")), "low OverPower create rejected");
    check(Integer.valueOf(RaidInstanceService.COND_OVERPOWER_TOO_LOW).equals(
        lowCpCreate.get("ConditionResult")), "low OverPower condition code");
    check(lowCpCreate.get("BlockReason") instanceof String s && s.contains("OverPower"),
        "low OverPower reason returned");

    // Missing combat_power row rejected on OP_CREATE_RAID
    Map<String, Object> noCpCreate = sendCreateRaid(dao, 104, "NoCpRoom", "ABYSS_RAID");
    check(Integer.valueOf(1).equals(noCpCreate.get("Result")), "missing combat_power create rejected");
    check(Integer.valueOf(RaidInstanceService.COND_OVERPOWER_TOO_LOW).equals(
        noCpCreate.get("ConditionResult")), "missing combat_power condition code");

    // Qualified leader creates raid via OP_CREATE_RAID
    Map<String, Object> okCreate = sendCreateRaid(dao, 101, "AbyssParty", "ABYSS_RAID");
    check(Integer.valueOf(0).equals(okCreate.get("Result")), "qualified create accepted");
    int raidSerial = ((Number) okCreate.get("Serial")).intValue();
    check(raidSerial > 0, "valid raidSerial returned");

    // Low level / low OverPower rejected on OP_REQ_JOIN_RAID
    Map<String, Object> lowLvlJoin = sendJoinRaid(dao, 102, raidSerial);
    check(Integer.valueOf(1).equals(lowLvlJoin.get("Result")), "low level join rejected");
    check(Integer.valueOf(RaidInstanceService.COND_LEVEL_TOO_LOW).equals(
        lowLvlJoin.get("ConditionResult")), "low level join condition code");

    Map<String, Object> lowCpJoin = sendJoinRaid(dao, 103, raidSerial);
    check(Integer.valueOf(1).equals(lowCpJoin.get("Result")), "low OverPower join rejected");
    check(Integer.valueOf(RaidInstanceService.COND_OVERPOWER_TOO_LOW).equals(
        lowCpJoin.get("ConditionResult")), "low OverPower join condition code");
    check(queryInt(dao, "SELECT count(*) FROM raid_member WHERE raid_serial=" + raidSerial) == 1,
        "rejected joiners left no member records");

    // Qualified mate requests join via OP_REQ_JOIN_RAID and leader approves via OP_ANSWER_JOIN
    Map<String, Object> okJoin = sendJoinRaid(dao, 105, raidSerial);
    check(Integer.valueOf(0).equals(okJoin.get("Result")), "qualified join request accepted");
    Map<String, Object> approveMate = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, 101, null,
        new Packet(RaidInstanceService.OP_ANSWER_JOIN,
            new PacketWriter().u64(105L).u32(1).toByteArray()),
        approveMate);
    check(Integer.valueOf(0).equals(approveMate.get("Result")), "leader approved qualified mate");
    check(queryInt(dao, "SELECT count(*) FROM raid_member WHERE raid_serial=" + raidSerial) == 2,
        "qualified mate inserted");

    // Cleanup
    RaidInstanceService.onDisconnect(dao, 101);
    RaidInstanceService.onDisconnect(dao, 105);
  }

  private static void testRecruitInviteApproveAndStartEntryValidation(P12WaveStateDao dao)
      throws Exception {
    RaidInstanceService.configureEntryRequirement(dao, "ABYSS_RAID", 60, 15000L);
    Map<String, Object> okCreate = sendCreateRaid(dao, 101, "StrictRecruit", "ABYSS_RAID");
    check(Integer.valueOf(0).equals(okCreate.get("Result")), "qualified leader created raid");
    int raidSerial = ((Number) okCreate.get("Serial")).intValue();

    // 1) 未达标角色发送 0xE520 (OP_REG_REQUESTER) 被拒绝，且不写 raid_join_requester
    assertRejectedEntry(sendRegisterRequester(dao, 102, "ABYSS_RAID", 2),
        RaidInstanceService.COND_LEVEL_TOO_LOW, "low level 0xE520");
    assertRejectedEntry(sendRegisterRequester(dao, 103, "ABYSS_RAID", 3),
        RaidInstanceService.COND_OVERPOWER_TOO_LOW, "low OverPower 0xE520");
    check(queryInt(dao, "SELECT count(*) FROM raid_join_requester WHERE character_id IN (102,103)") == 0,
        "rejected 0xE520 wrote no requester rows");

    // 2) 团长向未达标角色发送 0x490E (OP_INVITE_REQUESTER) 被拒绝，且不写 raid_join_invite
    assertRejectedEntry(sendInviteRequester(dao, 101, 102L),
        RaidInstanceService.COND_LEVEL_TOO_LOW, "low level 0x490E");
    assertRejectedEntry(sendInviteRequester(dao, 101, 103L),
        RaidInstanceService.COND_OVERPOWER_TOO_LOW, "low OverPower 0x490E");
    check(queryInt(dao, "SELECT count(*) FROM raid_join_invite WHERE target_character_id IN (102,103)") == 0,
        "rejected 0x490E wrote no invite rows");

    // 3) 即使预先存在待处理邀请或求组记录，0x6B4A 与 0xFD46 审批同意仍拦截，且 0xFD46 拒绝分支仍可清理求组记录
    seedPendingInviteAndRequester(dao, raidSerial, 102, 103);
    assertRejectedEntry(sendAnswerRequesterInvite(dao, 102, raidSerial, 1),
        RaidInstanceService.COND_LEVEL_TOO_LOW, "stale invite 0x6B4A low level");
    assertRejectedEntry(sendAnswerJoin(dao, 101, 103L, 1),
        RaidInstanceService.COND_OVERPOWER_TOO_LOW, "stale requester 0xFD46 low OverPower");
    check(queryInt(dao, "SELECT count(*) FROM raid_member WHERE raid_serial=" + raidSerial
        + " AND character_id IN (102,103)") == 0, "rejected 0x6B4A/0xFD46 wrote no member rows");
    check(Integer.valueOf(0).equals(sendAnswerJoin(dao, 101, 103L, 0).get("Result")),
        "0xFD46 reject branch cleans stale requester regardless of threshold");
    check(queryInt(dao, "SELECT count(*) FROM raid_join_requester WHERE character_id=103") == 0,
        "stale requester 103 removed on reject");

    // 4) 达标角色经 0xE520 -> 0xFD46 与 0x490E -> 0x6B4A 正常入团，降超能后开团被拒，恢复后成功开团
    verifyQualifiedFlowsAndStartPowerDrop(dao, raidSerial);
    RaidInstanceService.onDisconnect(dao, 101);
    RaidInstanceService.onDisconnect(dao, 105);
    RaidInstanceService.onDisconnect(dao, 106);
  }

  private static void verifyQualifiedFlowsAndStartPowerDrop(P12WaveStateDao dao, int raidSerial)
      throws Exception {
    check(Integer.valueOf(0).equals(sendRegisterRequester(dao, 105, "ABYSS_RAID", 2).get("Result")),
        "qualified 105 registered via 0xE520");
    check(Integer.valueOf(0).equals(sendAnswerJoin(dao, 101, 105L, 1).get("Result")),
        "qualified 105 approved via 0xFD46");
    check(Integer.valueOf(0).equals(sendInviteRequester(dao, 101, 106L).get("Result")),
        "qualified 106 invited via 0x490E");
    check(Integer.valueOf(0).equals(sendAnswerRequesterInvite(dao, 106, raidSerial, 1).get("Result")),
        "qualified 106 accepted via 0x6B4A");
    check(queryInt(dao, "SELECT count(*) FROM raid_member WHERE raid_serial=" + raidSerial) == 3,
        "both qualified mates joined raid");

    sendSimpleOp(dao, 105, RaidInstanceService.OP_CHANGE_READY);
    sendSimpleOp(dao, 105, RaidInstanceService.OP_JOIN_WAITING);
    sendSimpleOp(dao, 106, RaidInstanceService.OP_CHANGE_READY);
    sendSimpleOp(dao, 106, RaidInstanceService.OP_JOIN_WAITING);

    // 调低 105 的战力至低于门槛，开团必须被拒绝并维持 RECRUITING
    updateCombatPower(dao, 105, 5000L);
    assertRejectedEntry(sendSimpleOp(dao, 101, RaidInstanceService.OP_START_RAID),
        RaidInstanceService.COND_OVERPOWER_TOO_LOW, "OP_START_RAID after OverPower drop");
    check("RECRUITING".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + raidSerial)),
        "raid stays RECRUITING after OverPower drop rejection");

    // 恢复 105 的战力后正常开团
    updateCombatPower(dao, 105, 18000L);
    check(Integer.valueOf(0).equals(sendSimpleOp(dao, 101, RaidInstanceService.OP_START_RAID).get("Result")),
        "OP_START_RAID succeeds once all members meet thresholds");
    check("IN_PROGRESS".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + raidSerial)),
        "raid transitioned to IN_PROGRESS after qualified recruitment");
  }

  private static void testEntryPolicyWithoutProfileTables(P12WaveStateDao minimalDao) {
    // STRICT skips absent profile tables to keep lightweight fixtures working
    var strictNoTable = RaidInstanceService.createRaidWithPolicy(
        minimalDao, 501, 501L, "Light", "LightRaid", "LIGHT_R", 2,
        RaidInstanceService.EntryPolicy.STRICT);
    check(strictNoTable.success() && strictNoTable.raidSerial() > 0,
        "STRICT allows create when profile tables do not exist");
    RaidInstanceService.onDisconnect(minimalDao, 501);

    // STRICT_REQUIRE_PROFILE explicitly rejects when profile tables are absent
    var strictReq = RaidInstanceService.createRaidWithPolicy(
        minimalDao, 502, 502L, "Light2", "LightRaid2", "LIGHT_R", 2,
        RaidInstanceService.EntryPolicy.STRICT_REQUIRE_PROFILE);
    check(!strictReq.success()
        && strictReq.conditionResult() == RaidInstanceService.COND_LEVEL_TOO_LOW,
        "STRICT_REQUIRE_PROFILE rejects missing game_character table");
  }

  private static void testStrictStartRaidValidation(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = RaidInstanceService.createRaid(dao, 201, 201L, "StartLead", "StrictStart", "STRICT_R", 2);
    check(raid > 0, "strict start raid created");
    check(RaidInstanceService.joinRaid(dao, raid, 202, 202L, "StartMate", 2, wk), "202 joined");

    // 1) Non-leader not ready -> OP_START_RAID rejected
    Map<String, Object> notReady = sendSimpleOp(dao, 201, RaidInstanceService.OP_START_RAID);
    check(Integer.valueOf(1).equals(notReady.get("Result")), "start rejected when mate not ready");
    check(Integer.valueOf(RaidInstanceService.COND_MEMBER_NOT_READY).equals(
        notReady.get("ConditionResult")), "conditionResult=MEMBER_NOT_READY");
    check("RECRUITING".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + raid)),
        "raid stays RECRUITING after not-ready rejection");

    // 2) Mate ready, but not in waiting village -> OP_START_RAID rejected
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 202, RaidInstanceService.OP_CHANGE_READY).get("Result")), "202 ready");
    Map<String, Object> notWaiting = sendSimpleOp(dao, 201, RaidInstanceService.OP_START_RAID);
    check(Integer.valueOf(1).equals(notWaiting.get("Result")), "start rejected when mate not in waiting");
    check(Integer.valueOf(RaidInstanceService.COND_MEMBER_NOT_IN_WAITING).equals(
        notWaiting.get("ConditionResult")), "conditionResult=MEMBER_NOT_IN_WAITING");
    check("RECRUITING".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + raid)),
        "raid stays RECRUITING after not-in-waiting rejection");

    // 3) Mate joins waiting village, but has weekly lockout -> OP_START_RAID rejected
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 202, RaidInstanceService.OP_JOIN_WAITING).get("Result")), "202 waiting");
    try (Connection conn = dao.database().open(); PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO raid_weekly_lockout(character_id,region_id,week_key,clear_count,last_raid_serial,cleared_at) "
            + "VALUES(202,'STRICT_R',?,1,999,1)")) {
      ps.setString(1, wk);
      ps.executeUpdate();
    }
    Map<String, Object> mateLocked = sendSimpleOp(dao, 201, RaidInstanceService.OP_START_RAID);
    check(Integer.valueOf(1).equals(mateLocked.get("Result")), "start rejected when mate locked out");
    check(Integer.valueOf(RaidInstanceService.COND_MEMBER_LOCKED_OUT).equals(
        mateLocked.get("ConditionResult")), "conditionResult=MEMBER_LOCKED_OUT");
    check("RECRUITING".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + raid)),
        "raid stays RECRUITING after mate lockout rejection");

    // Clear 202's lockout -> OP_START_RAID succeeds!
    try (Connection conn = dao.database().open(); PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_weekly_lockout WHERE character_id=202 AND region_id='STRICT_R' AND week_key=?")) {
      ps.setString(1, wk);
      ps.executeUpdate();
    }
    Map<String, Object> okStart = sendSimpleOp(dao, 201, RaidInstanceService.OP_START_RAID);
    check(Integer.valueOf(0).equals(okStart.get("Result")), "start accepted when all checks pass");
    check("IN_PROGRESS".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + raid)),
        "raid transitioned to IN_PROGRESS");

    // Solo leader can start directly without ready/waiting flags
    int soloRaid = RaidInstanceService.createRaid(dao, 203, 203L, "SoloLead", "Solo", "SOLO_R", 2);
    Map<String, Object> soloStart = sendSimpleOp(dao, 203, RaidInstanceService.OP_START_RAID);
    check(Integer.valueOf(0).equals(soloStart.get("Result")), "solo leader start accepted");
    check("IN_PROGRESS".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + soloRaid)),
        "solo raid transitioned to IN_PROGRESS");

    RaidInstanceService.onDisconnect(dao, 201);
    RaidInstanceService.onDisconnect(dao, 202);
    RaidInstanceService.onDisconnect(dao, 203);
  }

  private static void testRaidFailResetLeaveDisconnectAndRetry(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = RaidInstanceService.createRaid(dao, 301, 301L, "FailLead", "FailLoop", "FAIL_R", 3);
    check(RaidInstanceService.joinRaid(dao, raid, 302, 302L, "FailMate", 2, wk), "302 joined");
    check(RaidInstanceService.joinRaid(dao, raid, 303, 303L, "FailMate2", 3, wk), "303 joined");
    sendSimpleOp(dao, 302, RaidInstanceService.OP_CHANGE_READY);
    sendSimpleOp(dao, 302, RaidInstanceService.OP_JOIN_WAITING);
    sendSimpleOp(dao, 303, RaidInstanceService.OP_CHANGE_READY);
    sendSimpleOp(dao, 303, RaidInstanceService.OP_JOIN_WAITING);
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 301, RaidInstanceService.OP_START_RAID).get("Result")), "fail-loop raid started");
    check(RaidInstanceService.advancePhase(dao, raid, 45) == 2, "phase 2");
    check(RaidInstanceService.recordMemberDamage(dao, raid, 301, 5000L), "301 damage");
    check(RaidInstanceService.recordMemberDamage(dao, raid, 302, 3000L), "302 damage");
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE raid_member SET member_state=0 WHERE raid_serial=" + raid + " AND character_id=302");
    }

    // Trigger OP_RAID_FAIL -> preserves FAILED + phase=2, progress=45; resets member flags
    Map<String, Object> failOv = sendSimpleOp(dao, 301, RaidInstanceService.OP_RAID_FAIL);
    check(Boolean.TRUE.equals(failOv.get("IsSuccess")), "leader OP_RAID_FAIL succeeded");
    check("FAILED".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + raid)),
        "state is FAILED");
    check(queryInt(dao, "SELECT current_phase FROM raid_instance WHERE raid_serial=" + raid) == 2,
        "current_phase snapshot preserved");
    check(queryInt(dao, "SELECT progress_point FROM raid_instance WHERE raid_serial=" + raid) == 45,
        "progress_point snapshot preserved");
    check(queryInt(dao, "SELECT count(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND (is_ready<>0 OR in_waiting_village<>0 OR member_state<>1)") == 0,
        "all members reset to is_ready=0, in_waiting_village=0, member_state=1");

    // Non-leader cannot retry
    check(!RaidInstanceService.retryFailedRaid(dao, raid, 302), "non-leader retry rejected");
    check(Integer.valueOf(1).equals(
        sendSimpleOp(dao, 302, RaidInstanceService.OP_EDIT_RAID).get("Result")),
        "non-leader OP_EDIT_RAID retry rejected");

    // Member 303 can leave in FAILED state
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 303, RaidInstanceService.OP_LEAVE_RAID).get("Result")),
        "303 left FAILED raid");
    check(queryInt(dao, "SELECT count(*) FROM raid_member WHERE raid_serial=" + raid) == 2,
        "2 members remain after 303 left FAILED raid");

    // Leader retries via explicit API -> RECRUITING with phase=0, progress=0, is_recruit=1, damage=0
    check(RaidInstanceService.retryFailedRaid(dao, raid, 301), "leader retryFailedRaid succeeded");
    check("RECRUITING".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + raid)),
        "retry transitioned to RECRUITING");
    check(queryInt(dao, "SELECT current_phase FROM raid_instance WHERE raid_serial=" + raid) == 0,
        "retry reset current_phase=0");
    check(queryInt(dao, "SELECT progress_point FROM raid_instance WHERE raid_serial=" + raid) == 0,
        "retry reset progress_point=0");
    check(queryInt(dao, "SELECT is_recruit FROM raid_instance WHERE raid_serial=" + raid) == 1,
        "retry restored is_recruit=1");
    check(queryInt(dao, "SELECT count(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND damage_dealt<>0") == 0, "retry zeroed damage_dealt");

    // Start again, fail again, then verify OP_EDIT_RAID retry and FAILED last-member leave -> DISBANDED
    sendSimpleOp(dao, 302, RaidInstanceService.OP_CHANGE_READY);
    sendSimpleOp(dao, 302, RaidInstanceService.OP_JOIN_WAITING);
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 301, RaidInstanceService.OP_START_RAID).get("Result")), "second start ok");
    check(Boolean.TRUE.equals(
        sendSimpleOp(dao, 301, RaidInstanceService.OP_RAID_FAIL).get("IsSuccess")), "second fail ok");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 301, RaidInstanceService.OP_EDIT_RAID).get("Result")),
        "leader OP_EDIT_RAID retries FAILED raid");
    check("RECRUITING".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + raid)),
        "OP_EDIT_RAID transitioned FAILED to RECRUITING");

    // Fail once more and verify OP_START_RAID retry by leader (non-leader rejected)
    check(RaidInstanceService.failRaid(dao, raid, 301), "third fail ok");
    check(Integer.valueOf(1).equals(
        sendSimpleOp(dao, 302, RaidInstanceService.OP_START_RAID).get("Result")),
        "non-leader OP_START_RAID retry rejected");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 301, RaidInstanceService.OP_START_RAID).get("Result")),
        "leader OP_START_RAID retries FAILED raid to RECRUITING");
    check("RECRUITING".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + raid)),
        "OP_START_RAID transitioned FAILED to RECRUITING");

    // Fail once more and have all remaining members exit in FAILED state -> DISBANDED
    check(RaidInstanceService.failRaid(dao, raid, 301), "fourth fail ok");
    RaidInstanceService.onDisconnect(dao, 301);
    check("FAILED".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + raid)),
        "FAILED raid remains FAILED while 302 is still inside");
    check(queryInt(dao, "SELECT leader_id FROM raid_instance WHERE raid_serial=" + raid) == 302,
        "leader transferred to 302 on FAILED leader disconnect");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 302, RaidInstanceService.OP_LEAVE_RAID).get("Result")),
        "last member 302 left FAILED raid");
    check("DISBANDED".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + raid)),
        "FAILED raid transitioned to DISBANDED when last member left");
  }

  private static void testUnifiedLastMemberLeaveSemantics(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    // 1) IN_PROGRESS last member OP_LEAVE_RAID -> DISBANDED, is_recruit=0
    int progRaid = RaidInstanceService.createRaid(dao, 401, 401L, "LeaveProg", "ProgLeave", "PROG_L", 2);
    check(RaidInstanceService.startRaid(dao, progRaid, 401, wk), "progLeave started");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 401, RaidInstanceService.OP_LEAVE_RAID).get("Result")),
        "IN_PROGRESS last member OP_LEAVE_RAID succeeded");
    check("DISBANDED".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + progRaid)),
        "IN_PROGRESS last member leave sets DISBANDED");
    check(queryInt(dao, "SELECT is_recruit FROM raid_instance WHERE raid_serial=" + progRaid) == 0,
        "IN_PROGRESS last member leave sets is_recruit=0");

    // 2) RECRUITING last member OP_LEAVE_RAID -> DISBANDED, is_recruit=0
    int recRaid = RaidInstanceService.createRaid(dao, 402, 402L, "LeaveRec", "RecLeave", "REC_L", 2);
    check(RaidInstanceService.joinRaid(dao, recRaid, 403, 403L, "LeaveTwo", 2, wk), "403 joined");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 402, RaidInstanceService.OP_LEAVE_RAID).get("Result")), "402 left");
    check("RECRUITING".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + recRaid)),
        "still RECRUITING with 403");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 403, RaidInstanceService.OP_LEAVE_RAID).get("Result")), "403 left");
    check("DISBANDED".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + recRaid)),
        "RECRUITING last member leave sets DISBANDED");
    check(queryInt(dao, "SELECT is_recruit FROM raid_instance WHERE raid_serial=" + recRaid) == 0,
        "RECRUITING last member leave sets is_recruit=0");
  }

  private static void testTerminalStateGuardsRetryCleanupAndDelayedStart(P12WaveStateDao dao)
      throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    // 1) Terminal CLEARED raid must never be overwritten to DISBANDED by explicit LeaveRaid(raidSerial)
    int clearedRaid = RaidInstanceService.createRaid(dao, 401, 401L, "Lead401", "TermClear", "TERM_C", 1);
    check(RaidInstanceService.startRaid(dao, clearedRaid, 401, wk), "term clear raid started");
    check(RaidInstanceService.recordMemberDamage(dao, clearedRaid, 401, 2000L), "term clear dmg");
    RaidInstanceService.completeRaidClear(dao, clearedRaid, wk, 100L, 10L, "");
    check("CLEARED".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + clearedRaid)),
        "raid is CLEARED before leave");
    Map<String, Object> leaveCleared = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(dao, 401, null,
        new Packet(RaidInstanceService.OP_LEAVE_RAID, new PacketWriter().u32(clearedRaid).toByteArray()),
        leaveCleared);
    check(Integer.valueOf(1).equals(leaveCleared.get("Result")), "LeaveRaid on CLEARED rejected");
    check("CLEARED".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + clearedRaid)),
        "CLEARED terminal state preserved after LeaveRaid");

    // 2) IN_PROGRESS state guards: EditRaid(isRecruit=true), waiting/ready/party rejected; delayed target changeLeader rejected
    int guardRaid = RaidInstanceService.createRaid(dao, 401, 401L, "Lead401", "GuardRaid", "GUARD_R", 2);
    check(RaidInstanceService.joinRaid(dao, guardRaid, 402, 402L, "Mate402", 2, wk), "402 joined guardRaid");
    sendSimpleOp(dao, 402, RaidInstanceService.OP_CHANGE_READY);
    sendSimpleOp(dao, 402, RaidInstanceService.OP_JOIN_WAITING);
    // Delayed member blocks STRICT OP_START_RAID
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE raid_member SET is_delayed=1, logout_time_ms=12345 WHERE raid_serial="
          + guardRaid + " AND character_id=402");
    }
    check(Integer.valueOf(1).equals(
        sendSimpleOp(dao, 401, RaidInstanceService.OP_START_RAID).get("Result")),
        "STRICT start raid rejected while member is_delayed=1");
    // ChangeLeader rejected toward delayed member
    Map<String, Object> delayLead = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(dao, 401, null,
        new Packet(RaidInstanceService.OP_CHANGE_LEADER, new PacketWriter().u32(402).toByteArray()),
        delayLead);
    check(Integer.valueOf(1).equals(delayLead.get("Result")), "ChangeLeader to delayed member rejected");
    // Clear delay and start raid
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE raid_member SET is_delayed=0, logout_time_ms=0 WHERE raid_serial="
          + guardRaid + " AND character_id=402");
    }
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 401, RaidInstanceService.OP_START_RAID).get("Result")),
        "STRICT start raid succeeds after clearing delay");
    // IN_PROGRESS: EditRaid(isRecruit=true) rejected, EditRaid(isRecruit=false) allowed
    PacketWriter editTrue = new PacketWriter();
    editTrue.bytes(RoleListBuilder.wstr("TryReopen"));
    editTrue.u8(1);
    Map<String, Object> editTrueOv = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(dao, 401, null,
        new Packet(RaidInstanceService.OP_EDIT_RAID, editTrue.toByteArray()), editTrueOv);
    check(Integer.valueOf(1).equals(editTrueOv.get("Result")), "IN_PROGRESS EditRaid(isRecruit=true) rejected");
    check(queryInt(dao, "SELECT is_recruit FROM raid_instance WHERE raid_serial=" + guardRaid) == 0,
        "is_recruit remains 0 in IN_PROGRESS");
    check(Integer.valueOf(1).equals(
        sendSimpleOp(dao, 402, RaidInstanceService.OP_CHANGE_READY).get("Result")),
        "ChangeReady rejected in IN_PROGRESS");
    check(Integer.valueOf(1).equals(
        sendSimpleOp(dao, 402, RaidInstanceService.OP_JOIN_WAITING).get("Result")),
        "JoinWaitingVillage rejected in IN_PROGRESS");
    Map<String, Object> partyOv = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(dao, 401, null,
        new Packet(RaidInstanceService.OP_SET_RAID_PARTY, new PacketWriter().u32(402).u32(1).toByteArray()),
        partyOv);
    check(Integer.valueOf(1).equals(partyOv.get("Result")), "SetRaidParty rejected in IN_PROGRESS");

    // 3) FAILED retry cleans raid_stage_state, raid_kick_vote, is_delayed, logout_time_ms
    check(RaidInstanceService.advancePhase(dao, guardRaid, 1, 50, "S1") == 2, "guardRaid advanced to phase 2");
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE raid_member SET is_delayed=1, logout_time_ms=98765 WHERE raid_serial="
          + guardRaid + " AND character_id=402");
      st.execute("INSERT OR REPLACE INTO raid_kick_vote("
          + "raid_serial,initiator_id,target_id,yes_voters,no_voters,started_at,expires_at) "
          + "VALUES(" + guardRaid + ",401,402,'401','',1000,999999)");
    }
    check(Boolean.TRUE.equals(sendSimpleOp(dao, 401, RaidInstanceService.OP_RAID_FAIL).get("IsSuccess")),
        "guardRaid failed");
    check(queryInt(dao, "SELECT COUNT(*) FROM raid_stage_state WHERE raid_serial=" + guardRaid) > 0,
        "stale raid_stage_state exists before retry");
    check(queryInt(dao, "SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial=" + guardRaid) == 1,
        "stale raid_kick_vote exists before retry");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 401, RaidInstanceService.OP_START_RAID).get("Result")),
        "leader OP_START_RAID retried FAILED raid");
    check("RECRUITING".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + guardRaid)),
        "retried raid back to RECRUITING");
    check(queryInt(dao, "SELECT COUNT(*) FROM raid_stage_state WHERE raid_serial=" + guardRaid) == 0,
        "retry cleared raid_stage_state");
    check(queryInt(dao, "SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial=" + guardRaid) == 0,
        "retry cleared raid_kick_vote");
    check(queryInt(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + guardRaid
        + " AND (is_delayed<>0 OR logout_time_ms<>0)") == 0,
        "retry cleared is_delayed and logout_time_ms");
  }

  private static void testDepartedLeaderCannotGhostRetryOrFail(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    // 1) IN_PROGRESS 单人团本最后成员离队 -> DISBANDED, is_recruit=0, 0 成员, 公开列表不返回
    int soloRaid = RaidInstanceService.createRaid(
        dao, 501, 501L, "GhostLead", "SoloDisband", "GHOST_SOLO", 2);
    check(RaidInstanceService.startRaid(dao, soloRaid, 501, wk), "soloRaid started");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 501, RaidInstanceService.OP_LEAVE_RAID).get("Result")),
        "solo IN_PROGRESS leader OP_LEAVE_RAID succeeded");
    check("DISBANDED".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + soloRaid)),
        "solo IN_PROGRESS leave transitions to DISBANDED");
    check(queryInt(dao, "SELECT is_recruit FROM raid_instance WHERE raid_serial=" + soloRaid) == 0,
        "solo IN_PROGRESS leave sets is_recruit=0");
    check(queryInt(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + soloRaid) == 0,
        "solo IN_PROGRESS leave empties raid_member");
    try (Connection conn = dao.database().open()) {
      boolean foundInList = RaidInstanceStore.listRaidDetailsReadOnly(conn, "GHOST_SOLO", 0, 50)
          .stream().anyMatch(d -> d.raidSerial() == soloRaid);
      check(!foundInList, "DISBANDED empty raid excluded from listRaidDetailsReadOnly");
    }

    // 2) 离队前队长创建新团后，携旧 raidSerial 调用生命周期与管理操作全部被拒绝，且不影响新团
    int newRaid = RaidInstanceService.createRaid(
        dao, 501, 501L, "GhostLead", "NewRoom", "GHOST_NEW", 2);
    check(newRaid > 0 && newRaid != soloRaid, "departed leader created newRaid");
    Map<String, Object> oldStart = sendSerialOp(dao, 501, RaidInstanceService.OP_START_RAID, soloRaid);
    check(Integer.valueOf(1).equals(oldStart.get("Result")), "old raidSerial OP_START_RAID rejected");
    Map<String, Object> oldFail = sendSerialOp(dao, 501, RaidInstanceService.OP_RAID_FAIL, soloRaid);
    check(Boolean.FALSE.equals(oldFail.get("IsSuccess")), "old raidSerial OP_RAID_FAIL rejected");
    Map<String, Object> oldInvite = sendTargetWithSerialOp(
        dao, 501, RaidInstanceService.OP_INVITE_REQUESTER, 502L, soloRaid);
    check(Integer.valueOf(1).equals(oldInvite.get("Result")), "old raidSerial OP_INVITE_REQUESTER rejected");
    Map<String, Object> oldAnswerJoin = sendAnswerJoinWithSerial(dao, 501, soloRaid, 502L, 1);
    check(Integer.valueOf(1).equals(oldAnswerJoin.get("Result")), "old raidSerial OP_ANSWER_JOIN rejected");
    Map<String, Object> oldKick = sendTargetWithSerialOp(
        dao, 501, RaidInstanceService.OP_KICK_MEMBER, 502L, soloRaid);
    check(Integer.valueOf(1).equals(oldKick.get("Result")), "old raidSerial OP_KICK_MEMBER rejected");
    Map<String, Object> oldChangeLeader = sendTargetWithSerialOp(
        dao, 501, RaidInstanceService.OP_CHANGE_LEADER, 502L, soloRaid);
    check(Integer.valueOf(1).equals(oldChangeLeader.get("Result")), "old raidSerial OP_CHANGE_LEADER rejected");
    check("RECRUITING".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + newRaid)),
        "newRaid state unaffected by rejected old-serial calls");
    check(queryInt(dao, "SELECT is_recruit FROM raid_instance WHERE raid_serial=" + newRaid) == 1,
        "newRaid is_recruit unaffected");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 501, RaidInstanceService.OP_LEAVE_RAID).get("Result")),
        "501 left newRaid cleanly");

    // 3) 手工构造历史存量 0 成员 FAILED 团本（leader_id 指向已离队角色 501）
    int legacyRaid = RaidInstanceService.createRaid(
        dao, 501, 501L, "GhostLead", "LegacyFailed", "GHOST_LEG", 2);
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM raid_member WHERE raid_serial=" + legacyRaid);
      st.execute("UPDATE raid_instance SET state='FAILED', is_recruit=0 WHERE raid_serial=" + legacyRaid);
    }
    check(!RaidInstanceService.retryFailedRaid(dao, legacyRaid, 501),
        "direct retryFailedRaid rejected for 0-member legacy FAILED raid");
    Map<String, Object> legacyStart = sendSerialOp(dao, 501, RaidInstanceService.OP_START_RAID, legacyRaid);
    check(Integer.valueOf(1).equals(legacyStart.get("Result")),
        "OP_START_RAID rejected for 0-member legacy FAILED raid");
    check("FAILED".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + legacyRaid)),
        "legacy 0-member raid remains FAILED");
    check(queryInt(dao, "SELECT is_recruit FROM raid_instance WHERE raid_serial=" + legacyRaid) == 0,
        "legacy 0-member raid keeps is_recruit=0");

    // 4) 手工构造他人已在团但 leader_id 指向非成员的异常团本
    int abnormalRaid = RaidInstanceService.createRaid(
        dao, 501, 501L, "GhostLead", "AbnormalRoom", "GHOST_ABN", 2);
    check(RaidInstanceService.joinRaid(dao, abnormalRaid, 502, 502L, "GhostMate", 2, wk),
        "502 joined abnormalRaid");
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM raid_member WHERE raid_serial=" + abnormalRaid + " AND character_id=501");
    }
    check(!RaidInstanceService.failRaid(dao, abnormalRaid, 501),
        "direct failRaid rejected for non-member leader");
    Map<String, Object> abnormalFail = sendSerialOp(dao, 501, RaidInstanceService.OP_RAID_FAIL, abnormalRaid);
    check(Boolean.FALSE.equals(abnormalFail.get("IsSuccess")),
        "OP_RAID_FAIL rejected for non-member leader");
    check(!RaidInstanceService.startRaidWithPolicy(
            dao, abnormalRaid, 501, wk, RaidInstanceService.StartRaidPolicy.LEGACY).success(),
        "startRaidWithPolicy(LEGACY) rejected for non-member leader");
    check(!RaidInstanceService.startRaidWithPolicy(
            dao, abnormalRaid, 501, wk, RaidInstanceService.StartRaidPolicy.STRICT).success(),
        "startRaidWithPolicy(STRICT) rejected for non-member leader");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 502, RaidInstanceService.OP_LEAVE_RAID).get("Result")),
        "502 left abnormalRaid cleanly");

    // 5) 正常 2 人以上团本：在团队长 OP_RAID_FAIL 后通过 OP_START_RAID / OP_EDIT_RAID / retryFailedRaid 正常重试与开团
    int normalRaid = RaidInstanceService.createRaid(
        dao, 501, 501L, "GhostLead", "NormalRetry", "GHOST_OK", 2);
    check(RaidInstanceService.joinRaid(dao, normalRaid, 502, 502L, "GhostMate", 2, wk),
        "502 joined normalRaid");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 502, RaidInstanceService.OP_CHANGE_READY).get("Result")),
        "502 ready");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 502, RaidInstanceService.OP_JOIN_WAITING).get("Result")),
        "502 in waiting village");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 501, RaidInstanceService.OP_START_RAID).get("Result")),
        "normalRaid started");
    check(Boolean.TRUE.equals(
        sendSimpleOp(dao, 501, RaidInstanceService.OP_RAID_FAIL).get("IsSuccess")),
        "normalRaid failed by active leader");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 501, RaidInstanceService.OP_START_RAID).get("Result")),
        "active leader retried via OP_START_RAID");
    check("RECRUITING".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + normalRaid)),
        "OP_START_RAID retry returned to RECRUITING");
    check(queryInt(dao, "SELECT is_recruit FROM raid_instance WHERE raid_serial=" + normalRaid) == 1,
        "OP_START_RAID retry restored is_recruit=1");

    check(Boolean.TRUE.equals(
        sendSimpleOp(dao, 501, RaidInstanceService.OP_RAID_FAIL).get("IsSuccess")),
        "normalRaid failed second time");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 501, RaidInstanceService.OP_EDIT_RAID).get("Result")),
        "active leader retried via OP_EDIT_RAID");
    check("RECRUITING".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + normalRaid)),
        "OP_EDIT_RAID retry returned to RECRUITING");
    check(queryInt(dao, "SELECT is_recruit FROM raid_instance WHERE raid_serial=" + normalRaid) == 1,
        "OP_EDIT_RAID retry restored is_recruit=1");

    check(Boolean.TRUE.equals(
        sendSimpleOp(dao, 501, RaidInstanceService.OP_RAID_FAIL).get("IsSuccess")),
        "normalRaid failed third time");
    check(RaidInstanceService.retryFailedRaid(dao, normalRaid, 501),
        "active leader retried via retryFailedRaid API");
    check("RECRUITING".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + normalRaid)),
        "retryFailedRaid returned to RECRUITING");
    check(queryInt(dao, "SELECT is_recruit FROM raid_instance WHERE raid_serial=" + normalRaid) == 1,
        "retryFailedRaid restored is_recruit=1");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 502, RaidInstanceService.OP_CHANGE_READY).get("Result")),
        "502 ready after retry");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 502, RaidInstanceService.OP_JOIN_WAITING).get("Result")),
        "502 in waiting village after retry");
    check(Integer.valueOf(0).equals(
        sendSimpleOp(dao, 501, RaidInstanceService.OP_START_RAID).get("Result")),
        "normalRaid restarted after retry and ready");
  }

  private static Map<String, Object> sendSerialOp(
      P12WaveStateDao dao, int characterId, int opcode, int raidSerial) {
    PacketWriter pw = new PacketWriter();
    pw.u32(raidSerial);
    Map<String, Object> ov = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(dao, characterId, null, new Packet(opcode, pw.toByteArray()), ov);
    return ov;
  }

  private static Map<String, Object> sendTargetWithSerialOp(
      P12WaveStateDao dao, int characterId, int opcode, long targetOid, int raidSerial) {
    PacketWriter pw = new PacketWriter();
    pw.u64(targetOid);
    pw.u32(raidSerial);
    Map<String, Object> ov = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(dao, characterId, null, new Packet(opcode, pw.toByteArray()), ov);
    return ov;
  }

  private static Map<String, Object> sendAnswerJoinWithSerial(
      P12WaveStateDao dao, int leaderId, int raidSerial, long targetOid, int answerType) {
    PacketWriter pw = new PacketWriter();
    pw.u32(raidSerial);
    pw.u64(targetOid);
    pw.u32(answerType);
    Map<String, Object> ov = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, leaderId, null, new Packet(RaidInstanceService.OP_ANSWER_JOIN, pw.toByteArray()), ov);
    return ov;
  }

  private static Map<String, Object> sendCreateRaid(
      P12WaveStateDao dao, int characterId, String title, String regionId) {
    PacketWriter pw = new PacketWriter();
    pw.bytes(RoleListBuilder.wstr(title));
    pw.bytes(RoleListBuilder.wstr(regionId));
    Map<String, Object> ov = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, characterId, null, new Packet(RaidInstanceService.OP_CREATE_RAID, pw.toByteArray()), ov);
    return ov;
  }

  private static Map<String, Object> sendJoinRaid(
      P12WaveStateDao dao, int characterId, int raidSerial) {
    PacketWriter pw = new PacketWriter();
    pw.u32(raidSerial);
    Map<String, Object> ov = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, characterId, null, new Packet(RaidInstanceService.OP_REQ_JOIN_RAID, pw.toByteArray()), ov);
    return ov;
  }

  private static Map<String, Object> sendRegisterRequester(
      P12WaveStateDao dao, int characterId, String regionId, int classType) {
    PacketWriter pw = new PacketWriter();
    pw.bytes(RoleListBuilder.wstr(regionId));
    pw.u32(classType);
    Map<String, Object> ov = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, characterId, null, new Packet(RaidInstanceService.OP_REG_REQUESTER, pw.toByteArray()), ov);
    return ov;
  }

  private static Map<String, Object> sendInviteRequester(
      P12WaveStateDao dao, int leaderId, long targetOid) {
    PacketWriter pw = new PacketWriter();
    pw.u64(targetOid);
    Map<String, Object> ov = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, leaderId, null, new Packet(RaidInstanceService.OP_INVITE_REQUESTER, pw.toByteArray()), ov);
    return ov;
  }

  private static Map<String, Object> sendAnswerRequesterInvite(
      P12WaveStateDao dao, int characterId, int raidSerial, int answerType) {
    PacketWriter pw = new PacketWriter();
    pw.u32(raidSerial);
    pw.u32(answerType);
    Map<String, Object> ov = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, characterId, null, new Packet(RaidInstanceService.OP_ANSWER_REQUESTER, pw.toByteArray()), ov);
    return ov;
  }

  private static Map<String, Object> sendAnswerJoin(
      P12WaveStateDao dao, int leaderId, long targetOid, int answerType) {
    PacketWriter pw = new PacketWriter();
    pw.u64(targetOid);
    pw.u32(answerType);
    Map<String, Object> ov = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, leaderId, null, new Packet(RaidInstanceService.OP_ANSWER_JOIN, pw.toByteArray()), ov);
    return ov;
  }

  private static void seedPendingInviteAndRequester(
      P12WaveStateDao dao, int raidSerial, int inviteTargetId, int requesterTargetId) throws Exception {
    long now = System.currentTimeMillis();
    try (Connection conn = dao.database().open()) {
      RaidInstanceStore.upsertJoinInvite(
          conn, raidSerial, inviteTargetId, 101, 101L, "QualLead", "ABYSS_RAID", now, now + 60_000L);
      RaidInstanceStore.upsertJoinRequester(
          conn, raidSerial, requesterTargetId, requesterTargetId, "LowCp", "ABYSS_RAID", 70, 1, now);
    }
  }

  private static void updateCombatPower(P12WaveStateDao dao, int characterId, long combatPower)
      throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "UPDATE rank_combat_power SET combat_power=? WHERE character_id=?")) {
      ps.setLong(1, combatPower);
      ps.setInt(2, characterId);
      check(ps.executeUpdate() == 1, "updated combat_power for " + characterId);
    }
  }

  private static void assertRejectedEntry(
      Map<String, Object> reply, int expectedCondition, String label) {
    check(Integer.valueOf(1).equals(reply.get("Result")), label + " rejected with Result=1");
    check(Integer.valueOf(expectedCondition).equals(reply.get("ConditionResult")),
        label + " conditionResult=" + expectedCondition + " actual=" + reply.get("ConditionResult"));
  }

  private static Map<String, Object> sendSimpleOp(P12WaveStateDao dao, int characterId, int opcode) {
    Map<String, Object> ov = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(dao, characterId, null, new Packet(opcode, new byte[0]), ov);
    return ov;
  }

  private static int queryInt(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "missing row for: " + sql);
      return rs.getInt(1);
    }
  }

  private static String queryStr(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "missing row for: " + sql);
      return rs.getString(1);
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAILED: " + msg);
    }
  }
}
