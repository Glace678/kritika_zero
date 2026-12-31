// 【模块职责】定向验证 16 条团本组队管理/招募路由、申请表只读查询、战斗回调闭环与老库迁移兼容性。
// 【上游入口与下游输出】由 PhaseEPvpRaidRegression 调用，使用隔离临时 SQLite 库与临时 RaidInfo_CN.xml。
// 【线程模型与不变量】单 JVM 串行执行；测试结束重置事件监听器与默认资源根目录，不污染其他用例。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增或调整团本路由、状态机或阶段回调后同步补充此回归。
package org.jfzr.pvp;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12RaidQueries;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

public final class RaidManagementRegression {
  private RaidManagementRegression() {}

  public static void run(P12WaveStateDao dao, Path tempDir) throws Exception {
    verifyEmptyDbJoinListReadOnly(tempDir);
    verifyLegacySchemaMigration(tempDir);
    verifyRecruitmentAndApprovalLoop(dao);
    verifyManagementAndKickVoteLoop(dao);
    verifyDelayRejoinAndTimeoutRemoval(dao);
    verifySimpleInfoAndMemberProfileSync(dao);
    verifyCombatCallbacksXmlMetadataAndEvents(dao, tempDir);
    verifyApprovalHardeningAndEntryGates(tempDir);
    verifyKickVoteHardeningAndCleanup(tempDir);
    System.out.println("PASS: RaidManagementRegression (all 9 suites passed)");
  }

  private static void verifyEmptyDbJoinListReadOnly(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("raid_mgmt_empty_ro.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao emptyDao = new P12WaveStateDao(db);
      long tablesBefore = scalarLong(emptyDao, "SELECT COUNT(*) FROM sqlite_master");
      Map<String, Object> regOv = dispatch(emptyDao, 7001, RaidInstanceService.OP_REG_JOIN_LIST, new byte[0]);
      check(Boolean.FALSE.equals(regOv.get("IsSuccess")), "empty db 0xBB13 IsSuccess=false");
      Map<String, Object> reqOv = dispatch(emptyDao, 7001, RaidInstanceService.OP_REQ_JOIN_LIST, new byte[0]);
      check(Integer.valueOf(1).equals(reqOv.get("Result")), "empty db 0x5785 Result=1");
      Map<String, Object> infoOv = dispatch(emptyDao, 7001, RaidInstanceService.OP_REQ_SIMPLE_INFO, new byte[0]);
      check(Integer.valueOf(1).equals(infoOv.get("Result")), "empty db 0xF20B Result=1");
      check(!P12RaidQueries.hasJoinRequesterTable(emptyDao), "empty db has no requester table");
      long tablesAfter = scalarLong(emptyDao, "SELECT COUNT(*) FROM sqlite_master");
      check(tablesBefore == tablesAfter, "read-only queries created zero tables");
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void verifyLegacySchemaMigration(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("raid_mgmt_legacy.db");
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE raid_member ("
            + "raid_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
            + "account_id INTEGER NOT NULL, player_name TEXT NOT NULL, "
            + "class_type INTEGER NOT NULL, level INTEGER NOT NULL, "
            + "party_index INTEGER NOT NULL DEFAULT 0, is_ready INTEGER NOT NULL DEFAULT 0, "
            + "in_waiting_village INTEGER NOT NULL DEFAULT 0, member_state INTEGER NOT NULL DEFAULT 1, "
            + "damage_dealt INTEGER NOT NULL DEFAULT 0, joined_at INTEGER NOT NULL, "
            + "PRIMARY KEY (raid_serial, character_id))");
      }
      P12WaveStateDao legacyDao = new P12WaveStateDao(db);
      int serial = RaidInstanceService.createRaid(legacyDao, 7101, 7101L, "LegLead", "Legacy", "RgRd01", 2);
      check(serial > 0, "legacy schema upgraded without duplicate column error");
      check(scalarLong(legacyDao, "SELECT is_leader FROM raid_member WHERE raid_serial=" + serial
          + " AND character_id=7101") == 1L, "upgraded raid_member.is_leader populated");
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void verifyRecruitmentAndApprovalLoop(P12WaveStateDao dao) throws Exception {
    int raid = RaidInstanceService.createRaid(dao, 7201, 72010L, "Lead7201", "RecruitHub", "RgRd01", 3);
    check(raid > 0, "recruit raid created");

    check(Integer.valueOf(1).equals(
        dispatch(dao, 7202, RaidInstanceService.OP_REG_REQUESTER, new byte[0]).get("Result")),
        "empty 0xE520 rejected");
    Map<String, Object> reg2 = dispatch(
        dao, 7202, RaidInstanceService.OP_REG_REQUESTER, wstrAndInt("RgRd01", 3));
    check(Integer.valueOf(0).equals(reg2.get("Result")) && "RgRd01".equals(reg2.get("RegionId")),
        "7202 registered seeker");
    check(Integer.valueOf(0).equals(
        dispatch(dao, 7203, RaidInstanceService.OP_REG_REQUESTER, wstrAndInt("RgRd01", 4)).get("Result")),
        "7203 registered seeker");

    Map<String, Object> seekerList = dispatch(
        dao, 7201, RaidInstanceService.OP_REG_JOIN_LIST, wstrAndInt("RgRd01", 1));
    check(Boolean.TRUE.equals(seekerList.get("IsSuccess"))
        && Integer.valueOf(2).equals(seekerList.get("RequesterCount")),
        "0xBB13 queries raid_join_requester for RgRd01");
    encodeReplyMustSucceed(RaidInstanceService.OP_REG_JOIN_LIST, seekerList);
    Map<String, Object> emptyRegionList = dispatch(
        dao, 7201, RaidInstanceService.OP_REG_JOIN_LIST, wstrAndInt("RgRd07", 1));
    check(Boolean.TRUE.equals(emptyRegionList.get("IsSuccess"))
        && Integer.valueOf(0).equals(emptyRegionList.get("RequesterCount")),
        "0xBB13 region filter isolates RgRd07");

    check(Integer.valueOf(0).equals(
        dispatch(dao, 7203, RaidInstanceService.OP_UNREG_REQUESTER, new byte[0]).get("Result")),
        "7203 unregistered seeker");
    check(Integer.valueOf(1).equals(
        dispatch(dao, 7203, RaidInstanceService.OP_UNREG_REQUESTER, new byte[0]).get("Result")),
        "double unregister returns Result=1");

    check(Integer.valueOf(1).equals(
        dispatch(dao, 7201, RaidInstanceService.OP_INVITE_REQUESTER, new byte[0]).get("Result")),
        "empty 0x490E rejected");
    Map<String, Object> invOv = dispatch(
        dao, 7201, RaidInstanceService.OP_INVITE_REQUESTER, u64Bytes(7202L));
    check(Integer.valueOf(0).equals(invOv.get("Result")), "leader invited seeker 7202");
    encodeReplyMustSucceed(RaidInstanceService.OP_INVITE_REQUESTER, invOv);

    Map<String, Object> declineOv = dispatch(
        dao, 7202, RaidInstanceService.OP_ANSWER_REQUESTER, twoInts(raid, 0));
    check(Integer.valueOf(0).equals(declineOv.get("Result"))
        && Integer.valueOf(0).equals(declineOv.get("AnswerType")),
        "7202 declined invite");
    check(scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7202") == 0L, "declined seeker not added");

    check(Integer.valueOf(0).equals(
        dispatch(dao, 7201, RaidInstanceService.OP_INVITE_REQUESTER, u64Bytes(7202L)).get("Result")),
        "leader re-invited 7202");
    Map<String, Object> acceptInv = dispatch(
        dao, 7202, RaidInstanceService.OP_ANSWER_REQUESTER, twoInts(raid, 1));
    check(Integer.valueOf(0).equals(acceptInv.get("Result"))
        && Integer.valueOf(1).equals(acceptInv.get("AnswerType")),
        "7202 accepted invite via joinRaid");
    encodeReplyMustSucceed(RaidInstanceService.OP_ANSWER_REQUESTER, acceptInv);
    check(scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7202") == 1L, "7202 persisted in raid_member");
    check(scalarLong(dao, "SELECT COUNT(*) FROM raid_join_requester WHERE character_id=7202") == 0L,
        "7202 requester row cleaned after join");

    check(Integer.valueOf(1).equals(
        dispatch(dao, 7204, RaidInstanceService.OP_REQ_JOIN_RAID, new byte[0]).get("Result")),
        "empty 0x92F8 rejected");
    Map<String, Object> apply4 = dispatch(
        dao, 7204, RaidInstanceService.OP_REQ_JOIN_RAID, twoInts(raid, 2));
    check(Integer.valueOf(0).equals(apply4.get("Result")), "7204 applied to raid");
    Map<String, Object> apply5 = dispatch(
        dao, 7205, RaidInstanceService.OP_REQ_JOIN_RAID, twoInts(raid, 5));
    check(Integer.valueOf(0).equals(apply5.get("Result")), "7205 applied to raid");

    Map<String, Object> joinList = dispatch(
        dao, 7201, RaidInstanceService.OP_REQ_JOIN_LIST, twoInts(raid, 1));
    check(Integer.valueOf(0).equals(joinList.get("Result"))
        && Integer.valueOf(2).equals(joinList.get("RequesterCount")),
        "0x5785 queries raid_join_requester by raid_serial");
    encodeReplyMustSucceed(RaidInstanceService.OP_REQ_JOIN_LIST, joinList);

    check(Integer.valueOf(1).equals(
        dispatch(dao, 7202, RaidInstanceService.OP_ANSWER_JOIN, u64AndInt(7204L, 1)).get("Result")),
        "non-leader 0xFD46 rejected");
    Map<String, Object> reject5 = dispatch(
        dao, 7201, RaidInstanceService.OP_ANSWER_JOIN, u64AndInt(7205L, 0));
    check(Integer.valueOf(0).equals(reject5.get("Result"))
        && Integer.valueOf(0).equals(reject5.get("AnswerType")),
        "leader rejected 7205");
    check(scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7205") == 0L, "rejected 7205 not in raid_member");

    Map<String, Object> approve4 = dispatch(
        dao, 7201, RaidInstanceService.OP_ANSWER_JOIN, u64AndInt(7204L, 1));
    check(Integer.valueOf(0).equals(approve4.get("Result"))
        && Integer.valueOf(1).equals(approve4.get("AnswerType")),
        "leader approved 7204 via joinRaid");
    encodeReplyMustSucceed(RaidInstanceService.OP_ANSWER_JOIN, approve4);
    check(scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7204") == 1L, "7204 persisted in raid_member");
    check(scalarLong(dao, "SELECT COUNT(*) FROM raid_join_requester WHERE raid_serial=" + raid) == 0L,
        "all processed requests cleaned");

    RaidInstanceService.onDisconnect(dao, 7201);
    RaidInstanceService.onDisconnect(dao, 7202);
    RaidInstanceService.onDisconnect(dao, 7204);
  }

  private static void verifyManagementAndKickVoteLoop(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = RaidInstanceService.createRaid(dao, 7301, 73010L, "L7301", "OrigTitle", "RgRd01", 3);
    check(RaidInstanceService.joinRaid(dao, raid, 7302, 73020L, "M7302", 2, wk), "7302 joined");
    check(RaidInstanceService.joinRaid(dao, raid, 7303, 73030L, "M7303", 3, wk), "7303 joined");
    check(RaidInstanceService.joinRaid(dao, raid, 7304, 73040L, "M7304", 4, wk), "7304 joined");
    check(RaidInstanceService.joinRaid(dao, raid, 7305, 73050L, "M7305", 5, wk), "7305 joined");

    check(Integer.valueOf(1).equals(
        dispatch(dao, 7302, RaidInstanceService.OP_EDIT_RAID, wstrAndBool("Hijack", false)).get("Result")),
        "non-leader 0x59A3 rejected");
    Map<String, Object> editOk = dispatch(
        dao, 7301, RaidInstanceService.OP_EDIT_RAID, wstrAndBool("RenamedRaid", false));
    check(Integer.valueOf(0).equals(editOk.get("Result"))
        && "RenamedRaid".equals(editOk.get("Title"))
        && Boolean.FALSE.equals(editOk.get("IsRecruit")),
        "leader edited title and closed recruit");
    encodeReplyMustSucceed(RaidInstanceService.OP_EDIT_RAID, editOk);
    check(Integer.valueOf(1).equals(
        dispatch(dao, 7399, RaidInstanceService.OP_REQ_JOIN_RAID, twoInts(raid, 1)).get("Result")),
        "closed recruit blocks new join request");

    check(Integer.valueOf(1).equals(
        dispatch(dao, 7301, RaidInstanceService.OP_SET_RAID_PARTY, u64AndInt(7302L, 9)).get("Result")),
        "out-of-range party index rejected");
    check(Integer.valueOf(1).equals(
        dispatch(dao, 7302, RaidInstanceService.OP_SET_RAID_PARTY, u64AndInt(7303L, 1)).get("Result")),
        "non-leader 0x855B rejected");
    Map<String, Object> partyOk = dispatch(
        dao, 7301, RaidInstanceService.OP_SET_RAID_PARTY, u64AndInt(7302L, 2));
    check(Integer.valueOf(0).equals(partyOk.get("Result"))
        && Long.valueOf(2L).equals(partyOk.get("NewPartyType")),
        "leader set party index 2");
    check(scalarLong(dao, "SELECT party_index FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7302") == 2L, "party_index persisted");

    check(Integer.valueOf(1).equals(
        dispatch(dao, 7302, RaidInstanceService.OP_CHANGE_LEADER, u64Bytes(7303L)).get("Result")),
        "non-leader 0xD5DC rejected");
    Map<String, Object> leadOk = dispatch(
        dao, 7301, RaidInstanceService.OP_CHANGE_LEADER, u64Bytes(7302L));
    check(Integer.valueOf(0).equals(leadOk.get("Result"))
        && Long.valueOf(73020L).equals(leadOk.get("ChangeLeaderOidAccount")),
        "leader transferred to 7302");
    check(scalarLong(dao, "SELECT is_leader FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7301") == 0L, "old leader is_leader=0");
    check(scalarLong(dao, "SELECT is_leader FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7302") == 1L, "new leader is_leader=1");

    check(Integer.valueOf(1).equals(
        dispatch(dao, 7303, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(7305L)).get("Result")),
        "non-leader recruiting kick rejected");
    check(Integer.valueOf(1).equals(
        dispatch(dao, 7302, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(7302L)).get("Result")),
        "self kick rejected");
    check(Integer.valueOf(0).equals(
        dispatch(dao, 7302, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(7305L)).get("Result")),
        "leader directly kicked 7305 in recruiting");
    check(scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7305") == 0L, "7305 removed");

    check(RaidInstanceService.startRaid(dao, raid, 7302, wk), "started 4-member raid");
    check(Integer.valueOf(1).equals(
        dispatch(dao, 7301, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(7302L)).get("Result")),
        "cannot kick leader");
    check(Integer.valueOf(0).equals(
        dispatch(dao, 7301, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(7304L)).get("Result")),
        "7301 initiated kick vote against 7304");
    check(Integer.valueOf(1).equals(
        dispatch(dao, 7303, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(7301L)).get("Result")),
        "concurrent kick vote rejected");
    check(Integer.valueOf(1).equals(
        dispatch(dao, 7303, RaidInstanceService.OP_CANCEL_KICK, new byte[0]).get("Result")),
        "non-initiator/non-leader cannot cancel vote");
    check(Integer.valueOf(0).equals(
        dispatch(dao, 7301, RaidInstanceService.OP_CANCEL_KICK, new byte[0]).get("Result")),
        "initiator cancelled kick vote");

    check(Integer.valueOf(0).equals(
        dispatch(dao, 7301, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(7304L)).get("Result")),
        "re-initiated kick vote against 7304");
    check(Integer.valueOf(1).equals(
        dispatch(dao, 7304, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}).get("Result")),
        "target cannot vote on own kick");
    check(Integer.valueOf(1).equals(
        dispatch(dao, 7301, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}).get("Result")),
        "initiator cannot double vote");
    Map<String, Object> votePass = dispatch(
        dao, 7302, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1});
    check(Integer.valueOf(0).equals(votePass.get("Result"))
        && Integer.valueOf(1).equals(votePass.get("VoteResult")),
        "majority vote passed (2/3)");
    check(scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7304") == 0L, "7304 removed by kick vote");
    check(scalarLong(dao, "SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial=" + raid) == 0L,
        "kick vote cleaned after pass");

    RaidInstanceService.onDisconnect(dao, 7301);
    RaidInstanceService.onDisconnect(dao, 7302);
    RaidInstanceService.onDisconnect(dao, 7303);
  }

  private static void verifyDelayRejoinAndTimeoutRemoval(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = RaidInstanceService.createRaid(dao, 7401, 74010L, "L7401", "DelayRaid", "RgRd01", 2);
    check(RaidInstanceService.joinRaid(dao, raid, 7402, 74020L, "M7402", 2, wk), "7402 joined");
    check(RaidInstanceService.joinRaid(dao, raid, 7403, 74030L, "M7403", 3, wk), "7403 joined");

    long now = System.currentTimeMillis();
    check(RaidInstanceService.markMemberDelayed(dao, raid, 7402, now - 5_000L), "7402 delayed within grace");
    Map<String, Object> rejoinOk = dispatch(
        dao, 7402, RaidInstanceService.OP_AUTO_JOIN_DELAY, intBytes(raid));
    check(Integer.valueOf(0).equals(rejoinOk.get("Result"))
        && Integer.valueOf(raid).equals(rejoinOk.get("RaidSerial")),
        "7402 auto rejoined within grace");
    check(scalarLong(dao, "SELECT is_delayed FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7402") == 0L, "7402 is_delayed reset to 0");

    check(RaidInstanceService.markMemberDelayed(dao, raid, 7401, now - 300_000L), "leader 7401 timed out");
    check(RaidInstanceService.markMemberDelayed(dao, raid, 7403, now - 300_000L), "7403 timed out");
    check(Integer.valueOf(1).equals(
        dispatch(dao, 7403, RaidInstanceService.OP_AUTO_JOIN_DELAY, intBytes(raid)).get("Result")),
        "expired delay rejoin rejected");

    Map<String, Object> timeoutOv = dispatch(
        dao, 7402, RaidInstanceService.OP_REMOVE_TIMEOUT, u64Bytes(180_000L));
    check(Integer.valueOf(0).equals(timeoutOv.get("Result"))
        && Integer.valueOf(2).equals(timeoutOv.get("RemovedCount")),
        "removed 2 timed-out members");
    encodeReplyMustSucceed(RaidInstanceService.OP_REMOVE_TIMEOUT, timeoutOv);
    check(scalarLong(dao, "SELECT leader_id FROM raid_instance WHERE raid_serial=" + raid) == 7402L,
        "leader transferred to remaining 7402 after leader timeout");

    RaidInstanceService.onDisconnect(dao, 7402);
  }

  private static void verifySimpleInfoAndMemberProfileSync(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = RaidInstanceService.createRaid(dao, 7501, 75010L, "L7501", "InfoRaid", "RgRd01", 2);
    check(RaidInstanceService.joinRaid(dao, raid, 7502, 75020L, "M7502", 2, wk), "7502 joined");

    Map<String, Object> infoOv = dispatch(
        dao, 7502, RaidInstanceService.OP_REQ_SIMPLE_INFO, intBytes(raid));
    check(Integer.valueOf(0).equals(infoOv.get("Result"))
        && Integer.valueOf(raid).equals(infoOv.get("Serial"))
        && "InfoRaid".equals(infoOv.get("Title"))
        && Integer.valueOf(2).equals(infoOv.get("MemberCount")),
        "0xF20B returned raid summary and member count");
    encodeReplyMustSucceed(RaidInstanceService.OP_REQ_SIMPLE_INFO, infoOv);

    PacketWriter prof = new PacketWriter();
    prof.u32(70).u64(123456L).u32(9999).u8(1).u8(1);
    Map<String, Object> updOv = dispatch(
        dao, 7502, RaidInstanceService.OP_UPDATE_MEMBER_INFO, prof.toByteArray());
    check(Integer.valueOf(0).equals(updOv.get("Result"))
        && Integer.valueOf(2).equals(updOv.get("MemberCount")),
        "0x57F0 updated member profile");
    encodeReplyMustSucceed(RaidInstanceService.OP_UPDATE_MEMBER_INFO, updOv);
    check(scalarLong(dao, "SELECT village_dps FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7502") == 123456L, "village_dps persisted");
    check(scalarLong(dao, "SELECT over_power FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7502") == 9999L, "over_power persisted");

    RaidInstanceService.onDisconnect(dao, 7501);
    RaidInstanceService.onDisconnect(dao, 7502);
  }

  private static void verifyCombatCallbacksXmlMetadataAndEvents(
      P12WaveStateDao dao, Path tempDir) throws Exception {
    Path resRoot = tempDir.resolve("raid_xml_res");
    Path xmlPath = resRoot.resolve("Common/Database/RaidInfo_CN.xml");
    Files.createDirectories(xmlPath.getParent());
    String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
        + "<Root><item><key value=\"RgRd02\"/><value><MaxMemberSize value=\"6\"/><Steps>"
        + "<item><key value=\"1\"/><value><ClearLimitSeconds value=\"900\"/>"
        + "<StageInfos><item><key value=\"RgRd02_St01\"/></item></StageInfos></value></item>"
        + "<item><key value=\"2\"/><value><ClearLimitSeconds value=\"900\"/>"
        + "<StageInfos><item><key value=\"RgRd02_St02\"/></item></StageInfos></value></item>"
        + "<item><key value=\"3\"/><value><ClearLimitSeconds value=\"900\"/>"
        + "<StageInfos><item><key value=\"RgRd02_St03\"/></item></StageInfos></value></item>"
        + "<item><key value=\"4\"/><value><ClearLimitSeconds value=\"1200\"/>"
        + "<StageInfos><item><key value=\"RgRd02_St04\"/></item></StageInfos></value></item>"
        + "</Steps></value></item></Root>";
    Files.writeString(xmlPath, xml, StandardCharsets.UTF_8);

    List<RaidInstanceService.RaidEvent> events = new ArrayList<>();
    SoloRaidDirector.setDefaultResourceRoot(resRoot);
    RaidInstanceService.setEventListener(events::add);
    try {
      PacketWriter createBody = new PacketWriter();
      createBody.bytes(RoleListBuilder.wstr("XmlRaid"));
      createBody.bytes(RoleListBuilder.wstr("RgRd02"));
      Map<String, Object> createOv = dispatch(
          dao, 7601, RaidInstanceService.OP_CREATE_RAID, createBody.toByteArray());
      int raid = ((Number) createOv.get("Serial")).intValue();
      check(raid > 0 && Integer.valueOf(0).equals(createOv.get("Result"))
          && "RgRd02".equals(createOv.get("RegionId"))
          && scalarLong(dao, "SELECT max_phases FROM raid_instance WHERE raid_serial=" + raid) == 4L,
          "0x685A used SoloRaidDirector XML maxPhases=4 for RgRd02");

      String wk = RaidInstanceService.weekKey(Instant.now());
      check(RaidInstanceService.joinRaid(dao, raid, 7602, 76020L, "M7602", 2, wk), "7602 joined");
      check(Integer.valueOf(0).equals(
          dispatch(dao, 7602, RaidInstanceService.OP_CHANGE_READY, new byte[0]).get("Result")), "7602 ready");
      check(Integer.valueOf(0).equals(
          dispatch(dao, 7602, RaidInstanceService.OP_JOIN_WAITING, new byte[0]).get("Result")), "7602 waiting");
      Map<String, Object> startOv = dispatch(dao, 7601, RaidInstanceService.OP_START_RAID, new byte[0]);
      check(Integer.valueOf(0).equals(startOv.get("Result")), "0xC4F9 started raid");

      check(RaidInstanceService.recordCombatDamage(dao, raid, 7601, 2000L), "combat dmg 7601");
      check(RaidInstanceService.recordCombatDamage(dao, raid, 7602, 1800L), "combat dmg 7602");

      var snap1 = RaidInstanceService.completeCurrentStage(dao, raid, "RgRd02_St01", 25);
      check(snap1 != null && snap1.currentPhase() == 2 && snap1.maxPhases() == 4
          && snap1.progressPoint() == 25, "completeCurrentStage advanced to phase 2");

      Map<String, Object> stageOv = dispatch(
          dao, 7601, RaidInstanceService.OP_UPDATE_STAGE_STATE, new byte[0]);
      check(Integer.valueOf(0).equals(stageOv.get("Result"))
          && !Boolean.TRUE.equals(stageOv.get("zenith.suppressUnresolvedReply"))
          && ((Number) stageOv.get("StageStateStartTime")).longValue() > 0L,
          "0x437E returned non-suppressed stage state after intermediate stage completion");
      encodeReplyMustSucceed(RaidInstanceService.OP_UPDATE_STAGE_STATE, stageOv);

      check(RaidInstanceService.completeCurrentStage(dao, raid, "RgRd02_St02", 25).currentPhase() == 3,
          "phase 3");
      check(RaidInstanceService.completeCurrentStage(dao, raid, "RgRd02_St03", 25).currentPhase() == 4,
          "phase 4");
      var clear = RaidInstanceService.settleCombatClear(dao, raid, wk, 1000L, 100L, "RgRd02Core");
      check(clear.grants().size() == 2, "settleCombatClear distributed loot to both contributors");
      check(events.stream().anyMatch(e -> e.type() == RaidInstanceService.RaidEventType.STARTED)
          && events.stream().anyMatch(e -> e.type() == RaidInstanceService.RaidEventType.STAGE_ADVANCED)
          && events.stream().anyMatch(e -> e.type() == RaidInstanceService.RaidEventType.CLEARED),
          "RaidEventListener received lifecycle events");
    } finally {
      RaidInstanceService.setEventListener(null);
      SoloRaidDirector.setDefaultResourceRoot(null);
      Files.deleteIfExists(xmlPath);
      Files.deleteIfExists(xmlPath.getParent());
      Files.deleteIfExists(xmlPath.getParent().getParent());
      Files.deleteIfExists(resRoot);
    }
  }

  private static void verifyApprovalHardeningAndEntryGates(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("raid_approval_hardening.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao testDao = new P12WaveStateDao(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL, "
            + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
        st.execute("CREATE TABLE rank_combat_power("
            + "character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL, "
            + "class_type INTEGER NOT NULL, level INTEGER NOT NULL, "
            + "guild_name TEXT NOT NULL, combat_power INTEGER NOT NULL, updated_at INTEGER NOT NULL)");
        st.execute("INSERT INTO game_character(id, level) VALUES"
            + "(8101,70),(8102,70),(8103,70),(8104,45),(8105,70),(8106,70)");
        st.execute("INSERT INTO rank_combat_power VALUES"
            + "(8101,'LeadA',1,70,'G',25000,1),"
            + "(8102,'LeadB',1,70,'G',25000,1),"
            + "(8103,'QualA',2,70,'G',25000,1),"
            + "(8104,'LowLvl',2,45,'G',25000,1),"
            + "(8105,'LowCp',2,70,'G',5000,1),"
            + "(8106,'QualInv',3,70,'G',25000,1)");
      }
      RaidInstanceService.configureEntryRequirement(testDao, "Region_A", 60, 15000L);
      RaidInstanceService.configureEntryRequirement(testDao, "Region_B", 60, 15000L);

      int raidA = RaidInstanceService.createRaid(testDao, 8101, 81010L, "LeadA", "RaidA", "Region_A", 2);
      int raidB = RaidInstanceService.createRaid(testDao, 8102, 81020L, "LeadB", "RaidB", "Region_B", 2);
      check(raidA > 0 && raidB > 0, "Region_A and Region_B raids created");

      // Player 8103 registers in Region_A global pool (raid_serial=0)
      Map<String, Object> regA = dispatch(
          testDao, 8103, RaidInstanceService.OP_REG_REQUESTER, wstrAndInt("Region_A", 2));
      check(Integer.valueOf(0).equals(regA.get("Result")), "8103 registered in Region_A global pool");

      // Both Region_B leader and Region_A leader cannot directly pull global-pool seeker via AnswerJoinRaid
      check(Integer.valueOf(1).equals(
          dispatch(testDao, 8102, RaidInstanceService.OP_ANSWER_JOIN, u64AndInt(8103L, 1)).get("Result")),
          "Region_B leader cannot cross-region pull global pool player via AnswerJoinRaid");
      check(Integer.valueOf(1).equals(
          dispatch(testDao, 8101, RaidInstanceService.OP_ANSWER_JOIN, u64AndInt(8103L, 1)).get("Result")),
          "Region_A leader cannot pull global pool player via AnswerJoinRaid");
      check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_member WHERE character_id=8103") == 0L,
          "8103 not pulled into any raid");

      // Explicit RequestJoinRaid to Region_B succeeds and leader B can approve
      check(Integer.valueOf(0).equals(
          dispatch(testDao, 8103, RaidInstanceService.OP_REQ_JOIN_RAID, twoInts(raidB, 2)).get("Result")),
          "8103 explicitly applied to raidB");
      Map<String, Object> approveB = dispatch(
          testDao, 8102, RaidInstanceService.OP_ANSWER_JOIN, u64AndInt(8103L, 1));
      check(Integer.valueOf(0).equals(approveB.get("Result"))
          && Long.valueOf(70L).equals(approveB.get("Level")),
          "leader B approved explicit applicant 8103");
      check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raidB
          + " AND character_id=8103") == 1L, "8103 joined raidB");

      // Low level & low OverPower rejected on OP_REG_REQUESTER & OP_INVITE_REQUESTER
      check(Integer.valueOf(1).equals(
          dispatch(testDao, 8104, RaidInstanceService.OP_REG_REQUESTER, wstrAndInt("Region_A", 2)).get("Result")),
          "low-level 8104 rejected on OP_REG_REQUESTER");
      check(Integer.valueOf(1).equals(
          dispatch(testDao, 8105, RaidInstanceService.OP_REG_REQUESTER, wstrAndInt("Region_A", 2)).get("Result")),
          "low-OverPower 8105 rejected on OP_REG_REQUESTER");
      check(Integer.valueOf(1).equals(
          dispatch(testDao, 8101, RaidInstanceService.OP_INVITE_REQUESTER, u64Bytes(8104L)).get("Result")),
          "low-level 8104 rejected on OP_INVITE_REQUESTER");
      check(Integer.valueOf(1).equals(
          dispatch(testDao, 8101, RaidInstanceService.OP_INVITE_REQUESTER, u64Bytes(8105L)).get("Result")),
          "low-OverPower 8105 rejected on OP_INVITE_REQUESTER");

      // Even if stale requester/invite rows exist, EntryPolicy.STRICT rejects low-level/low-cp on AnswerJoinRaid & AnswerJoinRaidRequester
      long now = System.currentTimeMillis();
      try (Connection conn = db.open()) {
        RaidInstanceStore.upsertJoinRequester(conn, raidA, 8104, 81040L, "LowLvl", "Region_A", 45, 2, now);
        RaidInstanceStore.upsertJoinRequester(conn, raidA, 8105, 81050L, "LowCp", "Region_A", 70, 2, now);
        RaidInstanceStore.upsertJoinInvite(conn, raidA, 8104, 8101, 81010L, "LeadA", "Region_A", now, now + 60_000L);
        RaidInstanceStore.upsertJoinInvite(conn, raidA, 8105, 8101, 81010L, "LeadA", "Region_A", now, now + 60_000L);
      }
      check(Integer.valueOf(1).equals(
          dispatch(testDao, 8101, RaidInstanceService.OP_ANSWER_JOIN, u64AndInt(8104L, 1)).get("Result")),
          "AnswerJoinRaid rejects low-level 8104 via EntryPolicy.STRICT");
      check(Integer.valueOf(1).equals(
          dispatch(testDao, 8101, RaidInstanceService.OP_ANSWER_JOIN, u64AndInt(8105L, 1)).get("Result")),
          "AnswerJoinRaid rejects low-OverPower 8105 via EntryPolicy.STRICT");
      check(Integer.valueOf(1).equals(
          dispatch(testDao, 8104, RaidInstanceService.OP_ANSWER_REQUESTER, twoInts(raidA, 1)).get("Result")),
          "AnswerJoinRaidRequester rejects low-level 8104 via EntryPolicy.STRICT");
      check(Integer.valueOf(1).equals(
          dispatch(testDao, 8105, RaidInstanceService.OP_ANSWER_REQUESTER, twoInts(raidA, 1)).get("Result")),
          "AnswerJoinRaidRequester rejects low-OverPower 8105 via EntryPolicy.STRICT");

      // Qualified 8106 registers, gets invited, and accepts via single-tx AnswerJoinRaidRequester with real Level > 0
      check(Integer.valueOf(0).equals(
          dispatch(testDao, 8106, RaidInstanceService.OP_REG_REQUESTER, wstrAndInt("Region_A", 3)).get("Result")),
          "qualified 8106 registered in Region_A");
      check(Integer.valueOf(0).equals(
          dispatch(testDao, 8101, RaidInstanceService.OP_INVITE_REQUESTER, u64Bytes(8106L)).get("Result")),
          "leader A invited qualified 8106");
      Map<String, Object> accept8106 = dispatch(
          testDao, 8106, RaidInstanceService.OP_ANSWER_REQUESTER, twoInts(raidA, 1));
      check(Integer.valueOf(0).equals(accept8106.get("Result"))
          && Integer.valueOf(1).equals(accept8106.get("AnswerType"))
          && Long.valueOf(70L).equals(accept8106.get("Level")),
          "AnswerJoinRaidRequester succeeded with real Level=70");
      encodeReplyMustSucceed(RaidInstanceService.OP_ANSWER_REQUESTER, accept8106);
      check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raidA
          + " AND character_id=8106") == 1L, "8106 inserted into raid_member");
      check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_join_requester WHERE character_id=8106") == 0L,
          "8106 requester row cleared in same tx");
      check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_join_invite WHERE target_character_id=8106") == 0L,
          "8106 invite row cleared in same tx");

      RaidInstanceService.onDisconnect(testDao, 8101);
      RaidInstanceService.onDisconnect(testDao, 8102);
      RaidInstanceService.onDisconnect(testDao, 8103);
      RaidInstanceService.onDisconnect(testDao, 8106);
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void verifyKickVoteHardeningAndCleanup(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("raid_kick_hardening.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao testDao = new P12WaveStateDao(db);
      String wk = RaidInstanceService.weekKey(Instant.now());

      // 1) 2-member raid in IN_PROGRESS rejects kick
      int twoRaid = RaidInstanceService.createRaid(testDao, 8201, 82010L, "TwoLead", "TwoRaid", "RgRd01", 2);
      check(RaidInstanceService.joinRaid(testDao, twoRaid, 8202, 82020L, "TwoMate", 2, wk), "8202 joined");
      check(RaidInstanceService.startRaid(testDao, twoRaid, 8201, wk), "2-member raid started");
      check(Integer.valueOf(1).equals(
          dispatch(testDao, 8201, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8202L)).get("Result")),
          "2-member IN_PROGRESS kick rejected");
      check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + twoRaid
          + " AND character_id=8202") == 1L, "teammate remains in 2-member raid");
      RaidInstanceService.onDisconnect(testDao, 8201);
      RaidInstanceService.onDisconnect(testDao, 8202);

      // 2) 5-member raid: yes-voter leaves -> pruned from yes_voters, no false kick on recount; target leaves -> vote deleted
      int fiveRaid = RaidInstanceService.createRaid(testDao, 8301, 83010L, "A", "FiveRaid", "RgRd01", 2);
      check(RaidInstanceService.joinRaid(testDao, fiveRaid, 8302, 83020L, "B", 2, wk), "B joined");
      check(RaidInstanceService.joinRaid(testDao, fiveRaid, 8303, 83030L, "C", 3, wk), "C joined");
      check(RaidInstanceService.joinRaid(testDao, fiveRaid, 8304, 83040L, "D", 4, wk), "D joined");
      check(RaidInstanceService.joinRaid(testDao, fiveRaid, 8305, 83050L, "E", 5, wk), "E joined");
      check(RaidInstanceService.startRaid(testDao, fiveRaid, 8301, wk), "5-member raid started");

      check(Integer.valueOf(0).equals(
          dispatch(testDao, 8301, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8305L)).get("Result")),
          "A initiated kick vote against E");
      Map<String, Object> bYes = dispatch(testDao, 8302, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1});
      check(Integer.valueOf(0).equals(bYes.get("Result")) && Integer.valueOf(0).equals(bYes.get("VoteResult")),
          "B yes vote pending (2/4)");
      // B leaves -> yes_voters must no longer contain 8302
      check(Integer.valueOf(0).equals(
          dispatch(testDao, 8302, RaidInstanceService.OP_LEAVE_RAID, new byte[0]).get("Result")),
          "B left raid");
      String yesAfterBLeave = scalarString(testDao, "SELECT yes_voters FROM raid_kick_vote WHERE raid_serial=" + fiveRaid);
      check(!yesAfterBLeave.contains("8302") && yesAfterBLeave.contains("8301"),
          "yes_voters pruned departed voter B: " + yesAfterBLeave);

      // C votes no -> yes={8301}, no={8303}, eligible=3 -> must stay pending, NOT kick E via zombie vote
      Map<String, Object> cNo = dispatch(testDao, 8303, RaidInstanceService.OP_ANSWER_KICK, new byte[] {0});
      check(Integer.valueOf(0).equals(cNo.get("Result")) && Integer.valueOf(0).equals(cNo.get("VoteResult")),
          "C no vote keeps vote pending without zombie-vote false kick");
      check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + fiveRaid
          + " AND character_id=8305") == 1L, "target E still in raid");

      // Target E leaves -> raid_kick_vote auto-cleared, subsequent vote by D fails
      check(Integer.valueOf(0).equals(
          dispatch(testDao, 8305, RaidInstanceService.OP_LEAVE_RAID, new byte[0]).get("Result")),
          "target E left raid");
      check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial=" + fiveRaid) == 0L,
          "raid_kick_vote cleared when target E left");
      check(Integer.valueOf(1).equals(
          dispatch(testDao, 8304, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}).get("Result")),
          "subsequent vote after target left returns Result=1");

      // 3) Expired cancel rejected & raid fail clears active kick vote
      check(Integer.valueOf(0).equals(
          dispatch(testDao, 8301, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8304L)).get("Result")),
          "A initiated vote against D");
      try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(
          "UPDATE raid_kick_vote SET expires_at=? WHERE raid_serial=?")) {
        ps.setLong(1, System.currentTimeMillis() - 1_000L);
        ps.setInt(2, fiveRaid);
        ps.executeUpdate();
      }
      check(Integer.valueOf(1).equals(
          dispatch(testDao, 8301, RaidInstanceService.OP_CANCEL_KICK, new byte[0]).get("Result")),
          "expired cancel kick returns Result=1");
      check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial=" + fiveRaid) == 0L,
          "expired vote cleaned on cancel attempt");

      check(Integer.valueOf(0).equals(
          dispatch(testDao, 8301, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8304L)).get("Result")),
          "A re-initiated vote against D before raid fail");
      check(Boolean.TRUE.equals(
          dispatch(testDao, 8301, RaidInstanceService.OP_RAID_FAIL, new byte[0]).get("IsSuccess")),
          "leader triggered raid fail");
      check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial=" + fiveRaid) == 0L,
          "raid_kick_vote cleared on raid fail");

      RaidInstanceService.onDisconnect(testDao, 8301);
      RaidInstanceService.onDisconnect(testDao, 8303);
      RaidInstanceService.onDisconnect(testDao, 8304);
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static String scalarString(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "scalar string missing for " + sql);
      String val = rs.getString(1);
      return val == null ? "" : val;
    }
  }

  private static Map<String, Object> dispatch(
      P12WaveStateDao dao, int characterId, int opcode, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(dao, characterId, null, new Packet(opcode, body), overrides);
    return overrides;
  }

  private static void encodeReplyMustSucceed(int c2sOpcode, Map<String, Object> overrides) {
    var schema = P12BinaryWireCodec.route(c2sOpcode);
    check(schema != null && schema.emitsReply(), "schema missing for 0x" + Integer.toHexString(c2sOpcode));
    Packet reply = P12BinaryWireCodec.encodeReply(schema, overrides);
    check(reply != null && reply.bodyLength() > 0, "encoded reply non-empty for 0x" + Integer.toHexString(c2sOpcode));
  }

  private static byte[] intBytes(int v) {
    return new PacketWriter().u32(v).toByteArray();
  }

  private static byte[] twoInts(int a, int b) {
    return new PacketWriter().u32(a).u32(b).toByteArray();
  }

  private static byte[] u64Bytes(long v) {
    return new PacketWriter().u64(v).toByteArray();
  }

  private static byte[] u64AndInt(long a, int b) {
    return new PacketWriter().u64(a).u32(b).toByteArray();
  }

  private static byte[] wstrAndInt(String text, int v) {
    PacketWriter w = new PacketWriter();
    w.bytes(RoleListBuilder.wstr(text));
    w.u32(v);
    return w.toByteArray();
  }

  private static byte[] wstrAndBool(String text, boolean flag) {
    PacketWriter w = new PacketWriter();
    w.bytes(RoleListBuilder.wstr(text));
    w.u8(flag ? 1 : 0);
    return w.toByteArray();
  }

  private static long scalarLong(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "scalar missing for " + sql);
      return rs.getLong(1);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
