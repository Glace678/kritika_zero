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
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

public final class RaidManagementRegression {
  private RaidManagementRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("raid-mgmt-standalone-");
    Path dbPath = dir.resolve("raid_mgmt.db");
    try (Database db = new Database(dbPath.toString())) {
      seedStandaloneFixture(db);
      run(new P12WaveStateDao(db), dir);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void seedStandaloneFixture(Database db) throws Exception {
    try (Connection c = db.open(); Statement st = c.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 70,"
          + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO game_character(id, level, gold, dia) VALUES"
          + "(7001,70,0,0),(7101,70,0,0),(7201,70,0,0),(7202,70,0,0),(7203,70,0,0),(7204,70,0,0),(7205,70,0,0),"
          + "(7301,70,0,0),(7302,70,0,0),(7303,70,0,0),(7304,70,0,0),(7305,70,0,0),(7399,70,0,0),"
          + "(7401,70,0,0),(7402,70,0,0),(7403,70,0,0),(7501,70,0,0),(7502,70,0,0),(7601,70,0,0),(7602,70,0,0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES(701,'RgRd02Core','CONSUME_TAB',99,0,'HIGH',0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER DEFAULT 1,"
          + " equipped INTEGER DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
    }
  }

  public static void run(P12WaveStateDao dao, Path tempDir) throws Exception {
    verifyEmptyDbJoinListReadOnly(tempDir);
    verifyLegacySchemaMigration(tempDir);
    verifyRecruitmentAndApprovalLoop(dao);
    verifyManagementAndKickVoteLoop(dao);
    verifyDelayRejoinAndTimeoutRemoval(dao);
    verifyTimeoutRemovalGraceFloorAndAuth(dao);
    verifySimpleInfoAndMemberProfileSync(dao);
    verifyCombatCallbacksXmlMetadataAndEvents(dao, tempDir);
    verifyApprovalHardeningAndEntryGates(tempDir);
    verifyKickVoteHardeningAndCleanup(tempDir);
    verifyKickVoteAndDisconnectInvariants(tempDir);
    System.out.println("PASS: RaidManagementRegression (all 11 suites passed)");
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

    verifyInProgressDisconnectLeaveAndAntiHijack(dao, wk);
  }

  private static void verifyInProgressDisconnectLeaveAndAntiHijack(
      P12WaveStateDao dao, String wk) throws Exception {
    int raid = RaidInstanceService.createRaid(dao, 7401, 74010L, "L7401", "GraceRaid", "RgRd01", 2);
    check(RaidInstanceService.joinRaid(dao, raid, 7402, 74020L, "M7402", 2, wk), "7402 joined grace raid");
    check(RaidInstanceService.joinRaid(dao, raid, 7403, 74030L, "M7403", 3, wk), "7403 joined grace raid");

    // 1) RECRUITING LeaveRaid(isDelay=true) deletes member and echoes IsDelay=false
    Map<String, Object> recLeave = dispatch(
        dao, 7403, RaidInstanceService.OP_LEAVE_RAID, new byte[] {1});
    check(Integer.valueOf(0).equals(recLeave.get("Result"))
        && Boolean.FALSE.equals(recLeave.get("IsDelay"))
        && Long.valueOf(0L).equals(recLeave.get("LogoutTime")),
        "RECRUITING LeaveRaid(isDelay=true) echoes IsDelay=false");
    check(scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7403") == 0L, "7403 deleted on RECRUITING leave");

    // Re-join 7403 and start IN_PROGRESS
    check(RaidInstanceService.joinRaid(dao, raid, 7403, 74030L, "M7403", 3, wk), "7403 rejoined");
    check(RaidInstanceService.startRaid(dao, raid, 7401, wk), "grace raid started");

    // 2) IN_PROGRESS production onDisconnect marks delayed (no delete) and 0x555D restores
    RaidInstanceService.onDisconnect(dao, 7402);
    check(scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7402") == 1L, "7402 preserved on IN_PROGRESS disconnect");
    check(scalarLong(dao, "SELECT is_delayed FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7402") == 1L, "7402 is_delayed=1");
    check(scalarLong(dao, "SELECT member_state FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7402") == 0L, "7402 member_state=0");
    long firstLogout = scalarLong(dao, "SELECT logout_time_ms FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7402");
    check(firstLogout > 0L, "7402 logout_time_ms > 0");
    RaidInstanceService.onDisconnect(dao, 7402);
    check(scalarLong(dao, "SELECT logout_time_ms FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7402") == firstLogout, "duplicate disconnect idempotent");

    Map<String, Object> rejoinB = dispatch(
        dao, 7402, RaidInstanceService.OP_AUTO_JOIN_DELAY, intBytes(raid));
    check(Integer.valueOf(0).equals(rejoinB.get("Result")), "7402 rejoined via 0x555D");
    check(scalarLong(dao, "SELECT is_delayed FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7402") == 0L, "7402 is_delayed reset to 0");
    check(scalarLong(dao, "SELECT member_state FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7402") == 1L, "7402 member_state restored to 1");

    // 3) IN_PROGRESS LeaveRaid(isDelay=true) marks delayed and echoes IsDelay=true + LogoutTime > 0
    Map<String, Object> progDelayLeave = dispatch(
        dao, 7403, RaidInstanceService.OP_LEAVE_RAID, new byte[] {1});
    check(Integer.valueOf(0).equals(progDelayLeave.get("Result"))
        && Boolean.TRUE.equals(progDelayLeave.get("IsDelay"))
        && ((Number) progDelayLeave.get("LogoutTime")).longValue() > 0L,
        "IN_PROGRESS LeaveRaid(isDelay=true) echoes IsDelay=true and LogoutTime > 0");
    check(scalarLong(dao, "SELECT is_delayed FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7403") == 1L, "7403 marked delayed on IN_PROGRESS delay leave");

    // 4) Anti-1ms-hijack: leader disconnects 5s ago, non-leader sends thresholdMs=1 -> rejected
    RaidInstanceService.onDisconnect(dao, 7401);
    long now = System.currentTimeMillis();
    check(RaidInstanceService.markMemberDelayed(dao, raid, 7401, now - 5_000L), "backdate leader 5s");
    Map<String, Object> hijack = dispatch(
        dao, 7402, RaidInstanceService.OP_REMOVE_TIMEOUT, u64Bytes(1L));
    check(Integer.valueOf(1).equals(hijack.get("Result"))
        && Integer.valueOf(0).equals(hijack.get("RemovedCount")),
        "non-leader 1ms timeout hijack rejected");
    check(scalarLong(dao, "SELECT leader_id FROM raid_instance WHERE raid_serial=" + raid) == 7401L,
        "leader 7401 retained after rejected hijack");
    check(scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7401") == 1L, "leader 7401 still in raid");

    // 5) Leader rejoins and calls RemoveTimeoutMembers(thresholdMs=1) on 7403 (not yet 180s) -> 0 removed
    check(Integer.valueOf(0).equals(
        dispatch(dao, 7401, RaidInstanceService.OP_AUTO_JOIN_DELAY, intBytes(raid)).get("Result")),
        "leader 7401 rejoined");
    Map<String, Object> earlyLeaderClean = dispatch(
        dao, 7401, RaidInstanceService.OP_REMOVE_TIMEOUT, u64Bytes(1L));
    check(Integer.valueOf(0).equals(earlyLeaderClean.get("Result"))
        && Integer.valueOf(0).equals(earlyLeaderClean.get("RemovedCount")),
        "server enforces 180s grace floor even for leader");

    // 6) Backdate 7403 to 181s ago -> leader removes 7403
    check(RaidInstanceService.markMemberDelayed(dao, raid, 7403, now - 181_000L), "backdate 7403 181s");
    Map<String, Object> validClean = dispatch(
        dao, 7401, RaidInstanceService.OP_REMOVE_TIMEOUT, u64Bytes(1L));
    check(Integer.valueOf(0).equals(validClean.get("Result"))
        && Integer.valueOf(1).equals(validClean.get("RemovedCount")),
        "leader removed 7403 after 181s");
    check(scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7403") == 0L, "7403 removed from raid_member");

    // 7) Leader times out (>180s) -> online member 7402 cleans leader and receives leadership
    check(RaidInstanceService.markMemberDelayed(dao, raid, 7401, now - 181_000L), "backdate leader 181s");
    Map<String, Object> leaderTimeoutClean = dispatch(
        dao, 7402, RaidInstanceService.OP_REMOVE_TIMEOUT, u64Bytes(1L));
    check(Integer.valueOf(0).equals(leaderTimeoutClean.get("Result"))
        && Integer.valueOf(1).equals(leaderTimeoutClean.get("RemovedCount")),
        "online member removed timed-out leader after 181s");
    check(scalarLong(dao, "SELECT leader_id FROM raid_instance WHERE raid_serial=" + raid) == 7402L,
        "leadership safely transferred to online member 7402");

    // Cleanup via voluntary leave
    dispatch(dao, 7402, RaidInstanceService.OP_LEAVE_RAID, new byte[0]);
  }

  private static void verifyTimeoutRemovalGraceFloorAndAuth(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = RaidInstanceService.createRaid(dao, 7701, 77010L, "L7701", "AuthGraceRaid", "RgRd01", 2);
    check(RaidInstanceService.joinRaid(dao, raid, 7702, 77020L, "M7702", 2, wk), "7702 joined");
    check(RaidInstanceService.joinRaid(dao, raid, 7703, 77030L, "M7703", 3, wk), "7703 joined");
    check(RaidInstanceService.joinRaid(dao, raid, 7704, 77040L, "M7704", 4, wk), "7704 joined");

    long now = System.currentTimeMillis();
    // 1. Leader disconnected 5s (< 180_000ms): non-leader sends 0xD9CF with thresholdMs=1 -> rejected
    check(RaidInstanceService.markMemberDelayed(dao, raid, 7701, now - 5_000L), "leader 7701 delayed 5s");
    Map<String, Object> hijackAttempt = dispatch(
        dao, 7702, RaidInstanceService.OP_REMOVE_TIMEOUT, u64Bytes(1L));
    check(Integer.valueOf(1).equals(hijackAttempt.get("Result"))
        && Integer.valueOf(0).equals(hijackAttempt.get("RemovedCount")),
        "non-leader thresholdMs=1 rejected while leader within 180s grace");
    check(scalarLong(dao, "SELECT leader_id FROM raid_instance WHERE raid_serial=" + raid) == 7701L,
        "leader remained 7701 after rejected hijack attempt");
    check(scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid) == 4L,
        "all 4 members retained after rejected hijack attempt");

    // Leader rejoins within grace
    Map<String, Object> leaderRejoin = dispatch(
        dao, 7701, RaidInstanceService.OP_AUTO_JOIN_DELAY, intBytes(raid));
    check(Integer.valueOf(0).equals(leaderRejoin.get("Result")), "leader 7701 rejoined within grace");

    // 2. Leader online, teammate 7703 delayed 300s (> 180_000ms), teammate 7704 delayed 5s (< 180_000ms)
    check(RaidInstanceService.markMemberDelayed(dao, raid, 7703, now - 300_000L), "7703 delayed 300s");
    check(RaidInstanceService.markMemberDelayed(dao, raid, 7704, now - 5_000L), "7704 delayed 5s");
    Map<String, Object> nonLeaderKick = dispatch(
        dao, 7702, RaidInstanceService.OP_REMOVE_TIMEOUT, u64Bytes(180_000L));
    check(Integer.valueOf(1).equals(nonLeaderKick.get("Result"))
        && Integer.valueOf(0).equals(nonLeaderKick.get("RemovedCount")),
        "non-leader rejected when leader is online");
    check(scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7703") == 1L, "7703 not removed by non-leader");

    // 3. Leader sends 0xD9CF with thresholdMs=1 -> server enforces 180s floor (7703 removed, 7704 kept)
    Map<String, Object> leaderCleanup = dispatch(
        dao, 7701, RaidInstanceService.OP_REMOVE_TIMEOUT, u64Bytes(1L));
    check(Integer.valueOf(0).equals(leaderCleanup.get("Result"))
        && Integer.valueOf(1).equals(leaderCleanup.get("RemovedCount")),
        "leader removed only >180s timed-out member despite thresholdMs=1");
    encodeReplyMustSucceed(RaidInstanceService.OP_REMOVE_TIMEOUT, leaderCleanup);
    check(scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7703") == 0L, "7703 (>180s) removed by leader");
    check(scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7704") == 1L, "7704 (5s) protected by 180s grace floor");

    // 4. Leader disconnected 300s: timed-out member cannot trigger failover, online member can
    check(RaidInstanceService.markMemberDelayed(dao, raid, 7701, now - 300_000L), "leader 7701 delayed 300s");
    check(RaidInstanceService.markMemberDelayed(dao, raid, 7704, now - 300_000L), "7704 delayed 300s");
    Map<String, Object> timedOutActorFailover = dispatch(
        dao, 7704, RaidInstanceService.OP_REMOVE_TIMEOUT, u64Bytes(1L));
    check(Integer.valueOf(1).equals(timedOutActorFailover.get("Result"))
        && Integer.valueOf(0).equals(timedOutActorFailover.get("RemovedCount")),
        "timed-out member rejected from triggering leader failover");

    Map<String, Object> onlineFailover = dispatch(
        dao, 7702, RaidInstanceService.OP_REMOVE_TIMEOUT, u64Bytes(1L));
    check(Integer.valueOf(0).equals(onlineFailover.get("Result"))
        && Integer.valueOf(2).equals(onlineFailover.get("RemovedCount")),
        "online member succeeded failover cleanup when leader timed out >180s");
    encodeReplyMustSucceed(RaidInstanceService.OP_REMOVE_TIMEOUT, onlineFailover);
    check(scalarLong(dao, "SELECT leader_id FROM raid_instance WHERE raid_serial=" + raid) == 7702L,
        "leadership transferred to online member 7702 after leader timeout");

    RaidInstanceService.onDisconnect(dao, 7702);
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
    List<DecodedMember> beforeMembers = decodeMemberElements((ContainerPayload) infoOv.get("Members"));
    check(beforeMembers.size() == 2 && beforeMembers.get(1).characterId() == 7502L,
        "0xF20B raw wire members decoded without 4-byte LogoutTime shift");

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
    check(scalarLong(dao, "SELECT is_ready FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7502") == 0L, "0x57F0 must not tamper is_ready");
    check(scalarLong(dao, "SELECT in_waiting_village FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=7502") == 0L, "0x57F0 must not tamper in_waiting_village");

    List<DecodedMember> updatedMembers = decodeMemberElements((ContainerPayload) updOv.get("UpdateMemberInfos"));
    DecodedMember m7502 = updatedMembers.stream()
        .filter(m -> m.characterId() == 7502L).findFirst().orElseThrow();
    check(m7502.level() == 70 && m7502.villageDps() == 123456L && m7502.overPower() == 9999
        && m7502.inWaiting() == 0,
        "0x57F0 wire payload returns persisted level/villageDps/overPower with 12-byte LogoutTime");

    Map<String, Object> afterInfoOv = dispatch(
        dao, 7502, RaidInstanceService.OP_REQ_SIMPLE_INFO, intBytes(raid));
    List<DecodedMember> afterMembers = decodeMemberElements((ContainerPayload) afterInfoOv.get("Members"));
    DecodedMember simple7502 = afterMembers.stream()
        .filter(m -> m.characterId() == 7502L).findFirst().orElseThrow();
    check(simple7502.villageDps() == 123456L && simple7502.overPower() == 9999,
        "0xF20B wire payload returns persisted villageDps and overPower");

    verifyP12RaidQueriesFourArgPagination(dao);

    RaidInstanceService.onDisconnect(dao, 7501);
    RaidInstanceService.onDisconnect(dao, 7502);
  }

  private static void verifyP12RaidQueriesFourArgPagination(P12WaveStateDao dao) {
    List<Integer> createdActors = new ArrayList<>();
    for (int i = 0; i < 22; i++) {
      int actor = 7800 + i;
      createdActors.add(actor);
      int s = RaidInstanceService.createRaid(dao, actor, actor * 10L, "PgA" + i, "PageA_" + i, "RgPgA", 2);
      check(s > 0, "pagination raid A created");
    }
    for (int i = 0; i < 3; i++) {
      int actor = 7850 + i;
      createdActors.add(actor);
      int s = RaidInstanceService.createRaid(dao, actor, actor * 10L, "PgB" + i, "PageB_" + i, "RgPgB", 2);
      check(s > 0, "pagination raid B created");
    }
    var schema = P12BinaryWireCodec.route(RaidInstanceService.OP_REQ_RAID_LIST);
    List<Packet> page2Replies = new ArrayList<>();
    byte[] page2Body = new PacketWriter().bytes(RoleListBuilder.wstr("RgPgA")).u32(2).toByteArray();
    P12RaidQueries.respond(dao, schema, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, page2Body),
        page2Replies::add);
    check(page2Replies.size() == 1, "4-arg P12RaidQueries emitted page 2 reply");
    DecodedRaidList page2 = decodeRaidList(page2Replies.get(0).body());
    check(page2.isSuccess() && page2.currentPage() == 2L && page2.totalPage() == 2
        && page2.regions().size() == 2
        && page2.regions().stream().allMatch("RgPgA"::equals),
        "4-arg P12RaidQueries returned exact page=2 items for RgPgA");

    List<Packet> regionBReplies = new ArrayList<>();
    byte[] regionBBody = new PacketWriter().bytes(RoleListBuilder.wstr("RgPgB")).u32(1).toByteArray();
    P12RaidQueries.respond(dao, schema, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, regionBBody),
        regionBReplies::add);
    check(regionBReplies.size() == 1, "4-arg P12RaidQueries emitted region B reply");
    DecodedRaidList regionB = decodeRaidList(regionBReplies.get(0).body());
    check(regionB.isSuccess() && regionB.currentPage() == 1L && regionB.totalPage() == 1
        && regionB.regions().size() == 3
        && regionB.regions().stream().allMatch("RgPgB"::equals),
        "4-arg P12RaidQueries filtered exact 3 items for RgPgB");

    for (int actor : createdActors) {
      RaidInstanceService.onDisconnect(dao, actor);
    }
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
      check(((Number) createOv.get("ClearLimitTime")).longValue() > 600_000_000_000_000_000L,
          "0x685A ClearLimitTime uses .NET Ticks");
      List<DecodedMember> createMembers = decodeMemberElements((ContainerPayload) createOv.get("Members"));
      check(createMembers.size() == 1 && createMembers.get(0).characterId() == 7601L,
          "0x685A Members encodes 12-byte LogoutTime without offset shift");

      String wk = RaidInstanceService.weekKey(Instant.now());
      check(RaidInstanceService.joinRaid(dao, raid, 7602, 76020L, "M7602", 2, wk), "7602 joined");
      check(Integer.valueOf(0).equals(
          dispatch(dao, 7602, RaidInstanceService.OP_CHANGE_READY, new byte[0]).get("Result")), "7602 ready");
      check(Integer.valueOf(0).equals(
          dispatch(dao, 7602, RaidInstanceService.OP_JOIN_WAITING, new byte[0]).get("Result")), "7602 waiting");
      Map<String, Object> startOv = dispatch(dao, 7601, RaidInstanceService.OP_START_RAID, new byte[0]);
      check(Integer.valueOf(0).equals(startOv.get("Result")), "0xC4F9 started raid");

      // 刚开团 progress_point=0 时，非团长与团长均可正常读取 0x437E，阶段 1 为进行中(1)而非已完成(2)
      for (int actor : List.of(7602, 7601)) {
        Map<String, Object> initialStageOv = dispatch(
            dao, actor, RaidInstanceService.OP_UPDATE_STAGE_STATE, new byte[0]);
        check(Integer.valueOf(0).equals(initialStageOv.get("Result"))
            && !Boolean.TRUE.equals(initialStageOv.get("zenith.suppressUnresolvedReply"))
            && ((Number) initialStageOv.get("StageStateStartTime")).longValue() > 600_000_000_000_000_000L,
            "0x437E succeeds at progress=0 with .NET Ticks for actor=" + actor);
        List<int[]> initialStages = decodeStageStateElements(
            (ContainerPayload) initialStageOv.get("ChangeStateStageList"));
        check(initialStages.size() == 4
            && initialStages.get(0)[1] == 1 && initialStages.get(0)[2] == 1
            && initialStages.get(1)[1] == 2 && initialStages.get(1)[2] == 0,
            "phase 1 is IN_PROGRESS(1) and phase 2 is NOT_STARTED(0) for actor=" + actor);
      }

      check(RaidInstanceService.recordCombatDamage(dao, raid, 7601, 2000L), "combat dmg 7601");
      check(RaidInstanceService.recordCombatDamage(dao, raid, 7602, 1800L), "combat dmg 7602");

      var snap1 = RaidInstanceService.completeCurrentStage(dao, raid, "RgRd02_St01", 25);
      check(snap1 != null && snap1.currentPhase() == 2 && snap1.maxPhases() == 4
          && snap1.progressPoint() == 25, "completeCurrentStage advanced to phase 2");

      Map<String, Object> stageOv = dispatch(
          dao, 7601, RaidInstanceService.OP_UPDATE_STAGE_STATE, new byte[0]);
      check(Integer.valueOf(0).equals(stageOv.get("Result"))
          && !Boolean.TRUE.equals(stageOv.get("zenith.suppressUnresolvedReply"))
          && ((Number) stageOv.get("StageStateStartTime")).longValue() > 600_000_000_000_000_000L,
          "0x437E returned non-suppressed stage state with .NET Ticks after intermediate stage completion");
      List<int[]> phase2Stages = decodeStageStateElements(
          (ContainerPayload) stageOv.get("ChangeStateStageList"));
      check(phase2Stages.size() == 4
          && phase2Stages.get(0)[2] == 2 && phase2Stages.get(1)[2] == 1
          && phase2Stages.get(2)[2] == 0 && phase2Stages.get(3)[2] == 0,
          "after advancing to phase 2: stage1=2(CLEARED), stage2=1(IN_PROGRESS), stage3/4=0");
      encodeReplyMustSucceed(RaidInstanceService.OP_UPDATE_STAGE_STATE, stageOv);

      check(RaidInstanceService.completeCurrentStage(dao, raid, "RgRd02_St02", 25).currentPhase() == 3,
          "phase 3");
      // CAS expectedPhase mismatch replay returns -1 without incrementing progress_point
      long progressBeforeCas = scalarLong(
          dao, "SELECT progress_point FROM raid_instance WHERE raid_serial=" + raid);
      check(RaidInstanceService.advancePhase(dao, raid, 1, 99, "RgRd02_St01") == -1,
          "stale expectedPhase=1 replay rejected");
      check(scalarLong(dao, "SELECT progress_point FROM raid_instance WHERE raid_serial=" + raid)
          == progressBeforeCas, "stale CAS replay did not increment progress_point");
      check(RaidInstanceService.advancePhase(dao, raid, 3, 25, "RgRd02_St03") == 4,
          "CAS expectedPhase=3 advanced to phase 4");
      long progressAtMax = scalarLong(
          dao, "SELECT progress_point FROM raid_instance WHERE raid_serial=" + raid);
      check(RaidInstanceService.advancePhase(dao, raid, 50) == -1,
          "3-arg advancePhase at max_phases returns -1");
      check(scalarLong(dao, "SELECT progress_point FROM raid_instance WHERE raid_serial=" + raid)
          == progressAtMax, "max_phases replay did not increment progress_point");
      // 5-arg SoloRaidDirector.startRun enforces XML catalog when defaultResourceRoot is active
      boolean unknownRegionRejected = false;
      try {
        SoloRaidDirector.startRun(dao, 7601L, "RgRd99", 2, wk);
      } catch (P12WaveStateDao.BusinessRejectionException ex) {
        unknownRegionRejected = "unknown_solo_raid_region".equals(ex.getMessage());
      }
      check(unknownRegionRejected, "5-arg startRun rejects unknown region when XML catalog loaded");
      boolean overflowPhaseRejected = false;
      try {
        SoloRaidDirector.startRun(dao, 7601L, "RgRd02", 5, wk);
      } catch (P12WaveStateDao.BusinessRejectionException ex) {
        overflowPhaseRejected = "solo_raid_phases_mismatch".equals(ex.getMessage());
      }
      check(overflowPhaseRejected, "5-arg startRun rejects maxPhases exceeding XML");
      var clear = RaidInstanceService.settleCombatClear(dao, raid, wk, 1000L, 100L, "RgRd02Core");
      check(clear.grants().size() == 2, "settleCombatClear distributed loot to both contributors");
      check(events.stream().anyMatch(e -> e.type() == RaidInstanceService.RaidEventType.STARTED)
          && events.stream().anyMatch(e -> e.type() == RaidInstanceService.RaidEventType.STAGE_ADVANCED)
          && events.stream().anyMatch(e -> e.type() == RaidInstanceService.RaidEventType.CLEARED),
          "RaidEventListener received lifecycle events");
      // Auto-detect JFZR_RESOURCE_ROOT env var when defaultResourceRoot is null (verified via child JVM)
      verifySoloRaidEnvAutoDetect(resRoot);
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

  private static void verifyKickVoteAndDisconnectInvariants(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("raid_kick_disconnect_invariants.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao testDao = new P12WaveStateDao(db);
      String wk = RaidInstanceService.weekKey(Instant.now());
      verifyLeaderTransferCancelsKickVoteAndGuardsAnswer(db, testDao, wk);
      verifyOnlineDenominatorAndDelayedVoterGuard(testDao, wk);
      verifyTimeoutRemovalPrunesKickVote(testDao, wk);
      verifyLastOnlineLeaderLeaveFailsRaid(testDao, wk);
      verifyFailedRetryPreservesDelayedState(db, testDao, wk);
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void verifyLeaderTransferCancelsKickVoteAndGuardsAnswer(
      Database db, P12WaveStateDao testDao, String wk) throws Exception {
    // 1) 3人进行中团本（A=8401团长、B=8402、C=8403），B发起踢C后A转让团长给C -> 投票立即取消
    int raid = RaidInstanceService.createRaid(testDao, 8401, 84010L, "LeadA", "LeaderGuard", "RgRd01", 2);
    check(RaidInstanceService.joinRaid(testDao, raid, 8402, 84020L, "MemB", 2, wk), "8402 joined");
    check(RaidInstanceService.joinRaid(testDao, raid, 8403, 84030L, "MemC", 3, wk), "8403 joined");
    check(RaidInstanceService.startRaid(testDao, raid, 8401, wk), "leader guard raid started");

    check(Integer.valueOf(0).equals(
        dispatch(testDao, 8402, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8403L)).get("Result")),
        "B initiated kick vote against C");
    check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial=" + raid) == 1L,
        "active kick vote persisted before leader transfer");

    Map<String, Object> transferOv = dispatch(
        testDao, 8401, RaidInstanceService.OP_CHANGE_LEADER, u64Bytes(8403L));
    check(Integer.valueOf(0).equals(transferOv.get("Result")), "A transferred leader to C");
    check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial=" + raid) == 0L,
        "kick vote targeting new leader C cleared atomically");
    check(Integer.valueOf(1).equals(
        dispatch(testDao, 8401, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}).get("Result")),
        "A AnswerKick rejected after leader transfer cleared vote");
    check(Integer.valueOf(1).equals(
        dispatch(testDao, 8402, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}).get("Result")),
        "B AnswerKick rejected after leader transfer cleared vote");
    check(scalarLong(testDao, "SELECT leader_id FROM raid_instance WHERE raid_serial=" + raid) == 8403L,
        "leader_id remains C");
    check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=8403") == 1L, "new leader C still in raid");

    // 2) 直接在数据库构造针对当前团长C的活跃投票，AnswerKick 必须拒绝并删除投票，绝不移出团长
    long now = System.currentTimeMillis();
    try (Connection conn = db.open()) {
      RaidInstanceStore.upsertKickVote(
          conn, raid, 8402, 8403, "8402", "", now, now + 60_000L);
    }
    check(Integer.valueOf(1).equals(
        dispatch(testDao, 8401, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}).get("Result")),
        "AnswerKick targeting current leader C rejected");
    check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial=" + raid) == 0L,
        "stale vote targeting leader C deleted by AnswerKick guard");
    check(scalarLong(testDao, "SELECT leader_id FROM raid_instance WHERE raid_serial=" + raid) == 8403L,
        "leader C preserved after AnswerKick guard");
    check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=8403") == 1L, "leader C not removed by AnswerKick");

    dispatch(testDao, 8401, RaidInstanceService.OP_LEAVE_RAID, new byte[] {0});
    dispatch(testDao, 8402, RaidInstanceService.OP_LEAVE_RAID, new byte[] {0});
    dispatch(testDao, 8403, RaidInstanceService.OP_LEAVE_RAID, new byte[] {0});
  }

  private static void verifyOnlineDenominatorAndDelayedVoterGuard(
      P12WaveStateDao testDao, String wk) throws Exception {
    // 4人进行中团本（1人断线，3人在线）：断线者不能发起/参与投票，在线分母=2，2名在线同意即通过
    int raid = RaidInstanceService.createRaid(testDao, 8501, 85010L, "OnA", "OnlineVote", "RgRd01", 2);
    check(RaidInstanceService.joinRaid(testDao, raid, 8502, 85020L, "OnB", 2, wk), "8502 joined");
    check(RaidInstanceService.joinRaid(testDao, raid, 8503, 85030L, "OnC", 3, wk), "8503 joined");
    check(RaidInstanceService.joinRaid(testDao, raid, 8504, 85040L, "OffD", 4, wk), "8504 joined");
    check(RaidInstanceService.startRaid(testDao, raid, 8501, wk), "4-member online vote raid started");

    long now = System.currentTimeMillis();
    check(RaidInstanceService.markMemberDelayed(testDao, raid, 8504, now - 5_000L), "8504 marked delayed");
    check(Integer.valueOf(1).equals(
        dispatch(testDao, 8504, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8503L)).get("Result")),
        "delayed member cannot initiate kick vote");

    check(Integer.valueOf(0).equals(
        dispatch(testDao, 8501, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8503L)).get("Result")),
        "online leader initiated kick vote against online member 8503 with 3 online members");
    check(Integer.valueOf(1).equals(
        dispatch(testDao, 8504, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}).get("Result")),
        "delayed member vote rejected");

    Map<String, Object> passOv = dispatch(
        testDao, 8502, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1});
    check(Integer.valueOf(0).equals(passOv.get("Result"))
        && Integer.valueOf(1).equals(passOv.get("VoteResult")),
        "2/2 online voters passed kick vote despite 1 delayed member");
    check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=8503") == 0L, "8503 kicked by online majority");

    // 剩余3人（8501、8502在线，8504断线）：在线不足3人，发起踢人投票必须拒绝
    check(Integer.valueOf(1).equals(
        dispatch(testDao, 8501, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8502L)).get("Result")),
        "kick vote rejected when only 2 of 3 members are online");
    check(Integer.valueOf(1).equals(
        dispatch(testDao, 8501, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8504L)).get("Result")),
        "kick vote against delayed member also rejected when online count < 3");

    dispatch(testDao, 8501, RaidInstanceService.OP_LEAVE_RAID, new byte[] {0});
    dispatch(testDao, 8502, RaidInstanceService.OP_LEAVE_RAID, new byte[] {0});
  }

  private static void verifyTimeoutRemovalPrunesKickVote(
      P12WaveStateDao testDao, String wk) throws Exception {
    // 场景1：目标超时被 OP_REMOVE_TIMEOUT 移出 -> raid_kick_vote 同步清理
    int raid1 = RaidInstanceService.createRaid(testDao, 8601, 86010L, "TmA", "TimeoutTarget", "RgRd01", 2);
    check(RaidInstanceService.joinRaid(testDao, raid1, 8602, 86020L, "TmB", 2, wk), "8602 joined");
    check(RaidInstanceService.joinRaid(testDao, raid1, 8603, 86030L, "TmC", 3, wk), "8603 joined");
    check(RaidInstanceService.startRaid(testDao, raid1, 8601, wk), "timeout target raid started");
    check(Integer.valueOf(0).equals(
        dispatch(testDao, 8602, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8603L)).get("Result")),
        "8602 initiated vote against 8603");
    long now = System.currentTimeMillis();
    check(RaidInstanceService.markMemberDelayed(testDao, raid1, 8603, now - 200_000L), "8603 timed out");
    Map<String, Object> rmTarget = dispatch(
        testDao, 8601, RaidInstanceService.OP_REMOVE_TIMEOUT, u64Bytes(180_000L));
    check(Integer.valueOf(0).equals(rmTarget.get("Result"))
        && Integer.valueOf(1).equals(rmTarget.get("RemovedCount")), "timed-out target 8603 removed");
    check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial=" + raid1) == 0L,
        "raid_kick_vote cleared when target removed by OP_REMOVE_TIMEOUT");
    dispatch(testDao, 8601, RaidInstanceService.OP_LEAVE_RAID, new byte[] {0});
    dispatch(testDao, 8602, RaidInstanceService.OP_LEAVE_RAID, new byte[] {0});

    // 场景2：投票发起者超时被 OP_REMOVE_TIMEOUT 移出 -> raid_kick_vote 同步清理
    int raid2 = RaidInstanceService.createRaid(testDao, 8611, 86110L, "TiA", "TimeoutInit", "RgRd01", 2);
    check(RaidInstanceService.joinRaid(testDao, raid2, 8612, 86120L, "TiB", 2, wk), "8612 joined");
    check(RaidInstanceService.joinRaid(testDao, raid2, 8613, 86130L, "TiC", 3, wk), "8613 joined");
    check(RaidInstanceService.startRaid(testDao, raid2, 8611, wk), "timeout initiator raid started");
    check(Integer.valueOf(0).equals(
        dispatch(testDao, 8612, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8613L)).get("Result")),
        "8612 initiated vote against 8613");
    check(RaidInstanceService.markMemberDelayed(testDao, raid2, 8612, now - 200_000L), "8612 timed out");
    Map<String, Object> rmInit = dispatch(
        testDao, 8611, RaidInstanceService.OP_REMOVE_TIMEOUT, u64Bytes(180_000L));
    check(Integer.valueOf(0).equals(rmInit.get("Result"))
        && Integer.valueOf(1).equals(rmInit.get("RemovedCount")), "timed-out initiator 8612 removed");
    check(scalarLong(testDao, "SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial=" + raid2) == 0L,
        "raid_kick_vote cleared when initiator removed by OP_REMOVE_TIMEOUT");
    dispatch(testDao, 8611, RaidInstanceService.OP_LEAVE_RAID, new byte[] {0});
    dispatch(testDao, 8613, RaidInstanceService.OP_LEAVE_RAID, new byte[] {0});
  }

  private static void verifyLastOnlineLeaderLeaveFailsRaid(
      P12WaveStateDao testDao, String wk) throws Exception {
    // 2人进行中团本（8701在线为团长、8702断线）：最后在线团长非延迟离团 -> 团本转 FAILED，不把团长交给8702
    int raid = RaidInstanceService.createRaid(testDao, 8701, 87010L, "LastL", "LastOnlineFail", "RgRd01", 2);
    check(RaidInstanceService.joinRaid(testDao, raid, 8702, 87020L, "OffM", 2, wk), "8702 joined");
    check(RaidInstanceService.startRaid(testDao, raid, 8701, wk), "last online raid started");
    check(RaidInstanceService.markMemberDelayed(testDao, raid, 8702, System.currentTimeMillis() - 5_000L),
        "8702 marked delayed");

    Map<String, Object> leaveOv = dispatch(
        testDao, 8701, RaidInstanceService.OP_LEAVE_RAID, new byte[] {0});
    check(Integer.valueOf(0).equals(leaveOv.get("Result")), "last online leader left raid");
    check("FAILED".equals(scalarString(testDao, "SELECT state FROM raid_instance WHERE raid_serial=" + raid)),
        "raid transitioned to FAILED when last online member left");
    check(scalarLong(testDao, "SELECT leader_id FROM raid_instance WHERE raid_serial=" + raid) != 8702L,
        "leader_id not transferred to delayed member 8702");
  }

  private static void verifyFailedRetryPreservesDelayedState(
      Database db, P12WaveStateDao testDao, String wk) throws Exception {
    // 构造 FAILED 团本（含1名 is_delayed=1, logout_time_ms > 0 成员），团长重试后保留断线标记
    int raid = RaidInstanceService.createRaid(testDao, 8801, 88010L, "RetL", "RetryDelayed", "RgRd01", 2);
    check(RaidInstanceService.joinRaid(testDao, raid, 8802, 88020L, "RetOff", 2, wk), "8802 joined");
    check(RaidInstanceService.startRaid(testDao, raid, 8801, wk), "retry delayed raid started");
    check(RaidInstanceService.recordMemberDamage(testDao, raid, 8801, 4000L), "8801 damage");
    check(RaidInstanceService.recordMemberDamage(testDao, raid, 8802, 2500L), "8802 damage");
    check(Boolean.TRUE.equals(
        dispatch(testDao, 8801, RaidInstanceService.OP_RAID_FAIL, new byte[0]).get("IsSuccess")),
        "raid failed");

    long logoutTs = System.currentTimeMillis() - 30_000L;
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(
        "UPDATE raid_member SET is_delayed=1, logout_time_ms=?, member_state=0 "
            + "WHERE raid_serial=? AND character_id=8802")) {
      ps.setLong(1, logoutTs);
      ps.setInt(2, raid);
      ps.executeUpdate();
    }

    check(RaidInstanceService.retryFailedRaid(testDao, raid, 8801), "leader retryFailedRaid succeeded");
    check("RECRUITING".equals(scalarString(testDao, "SELECT state FROM raid_instance WHERE raid_serial=" + raid)),
        "retried raid transitioned to RECRUITING");
    check(scalarLong(testDao, "SELECT is_delayed FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=8802") == 1L, "delayed member kept is_delayed=1 after retry");
    check(scalarLong(testDao, "SELECT logout_time_ms FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=8802") == logoutTs, "delayed member kept original logout_time_ms after retry");
    check(scalarLong(testDao, "SELECT member_state FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=8802") == 0L, "delayed member kept disconnected member_state=0 after retry");
    check(scalarLong(testDao, "SELECT damage_dealt FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=8802") == 0L, "delayed member damage_dealt zeroed after retry");
    check(scalarLong(testDao, "SELECT is_delayed FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=8801") == 0L, "online leader kept is_delayed=0 after retry");
    check(scalarLong(testDao, "SELECT member_state FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=8801") == 1L, "online leader kept member_state=1 after retry");
    check(scalarLong(testDao, "SELECT damage_dealt FROM raid_member WHERE raid_serial=" + raid
        + " AND character_id=8801") == 0L, "online leader damage_dealt zeroed after retry");

    dispatch(testDao, 8801, RaidInstanceService.OP_LEAVE_RAID, new byte[] {0});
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

  private record DecodedMember(
      long accountId, long characterId, String playerName, int memberState, long logoutTicks,
      int classType, int level, long villageDps, int inWaiting, int partyIndex, int overPower) {}

  private record DecodedRaidList(
      boolean isSuccess, List<String> regions, long currentPage, int totalPage) {}

  private static List<DecodedMember> decodeMemberElements(ContainerPayload payload) {
    check(payload != null && payload.elemType16() == RaidInstanceService.RaidWire.MEMBER_ELEM_TYPE16,
        "member container elemType16 must be 35970");
    List<DecodedMember> out = new ArrayList<>();
    for (byte[] item : payload.arrayItems()) {
      PacketReader r = new PacketReader(item);
      long accId = r.u64();
      long charId = r.u64();
      String name = readWideStr(r);
      int state = (int) r.u32();
      int dtTag = r.u16();
      int dtType = r.u16();
      check(dtTag == 9145 && dtType == 30425,
          "LogoutTime must begin with u16(9145)+u16(30425), got " + dtTag + "/" + dtType);
      long logoutTicks = r.u64();
      int classType = (int) r.u32();
      int level = (int) r.u32();
      long dps = r.u64();
      int inWaiting = r.u8();
      r.u8(); // IsOvercome
      int partyIdx = (int) r.u32();
      int overPower = (int) r.u32();
      r.u8(); // IsPayment
      check(r.remaining() == 0, "unexpected trailing bytes in member element: " + r.remaining());
      out.add(new DecodedMember(accId, charId, name, state, logoutTicks, classType, level, dps,
          inWaiting, partyIdx, overPower));
    }
    return out;
  }

  private static List<int[]> decodeStageStateElements(ContainerPayload payload) {
    check(payload != null && payload.elemType16() == RaidInstanceService.RaidWire.STAGE_STATE_ELEM_TYPE16,
        "stage state container elemType16 mismatch");
    List<int[]> out = new ArrayList<>();
    for (byte[] item : payload.arrayItems()) {
      PacketReader r = new PacketReader(item);
      int serial = (int) r.u32();
      int stage = (int) r.u32();
      int state = (int) r.u32();
      int progress = (int) r.u32();
      check(r.remaining() == 0, "unexpected trailing bytes in stage state element");
      out.add(new int[] {serial, stage, state, progress});
    }
    return out;
  }

  private static DecodedRaidList decodeRaidList(byte[] body) {
    PacketReader r = new PacketReader(body);
    boolean isSuccess = r.u8() != 0;
    check(r.u16() == 37753 && r.u16() == 14652, "RaidListInfo array header mismatch");
    int count = (int) r.u32();
    List<String> regions = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      r.u16(); // item tag
      check(r.u16() == RaidInstanceService.RaidWire.RAID_LIST_ELEM_TYPE16, "RaidListInfo elem type mismatch");
      r.u32(); // serial
      readWideStr(r); // title
      regions.add(readWideStr(r)); // regionId
      r.u64(); // leaderAccountId
      r.u32(); // state
      r.u32(); // currentPhase
      r.u32(); // maxPhases
      r.u32(); // memberCount
      r.u8(); // isRecruit
    }
    long currentPage = r.u32();
    int totalPage = (int) r.u32();
    check(r.remaining() == 0, "unread bytes in RequestRaidList reply");
    return new DecodedRaidList(isSuccess, regions, currentPage, totalPage);
  }

  private static String readWideStr(PacketReader r) {
    int codeUnits = r.u16();
    check(codeUnits >= 1 && codeUnits * 2 <= r.remaining(), "invalid wstring length: " + codeUnits);
    byte[] raw = r.bytes(codeUnits * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void verifySoloRaidEnvAutoDetect(Path resRoot) throws Exception {
    SoloRaidDirector.setDefaultResourceRoot(null);
    String prevProp = System.getProperty("JFZR_RESOURCE_ROOT");
    try {
      System.setProperty("JFZR_RESOURCE_ROOT", resRoot.toString());
      SoloRaidDirector.RegionMetadata propMeta = SoloRaidDirector.resolveRegionMetadata("RgRd02");
      check(propMeta.maxPhases() == 4 && propMeta.maxMembers() == 6,
          "resolveRegionMetadata auto-detected XML via JFZR_RESOURCE_ROOT property");
    } finally {
      if (prevProp == null) {
        System.clearProperty("JFZR_RESOURCE_ROOT");
      } else {
        System.setProperty("JFZR_RESOURCE_ROOT", prevProp);
      }
      SoloRaidDirector.setDefaultResourceRoot(null);
    }
    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    String cp = System.getProperty("java.class.path");
    ProcessBuilder pb = new ProcessBuilder(
        javaBin, "-cp", cp, EnvAutoDetectProbe.class.getName(), "RgRd02");
    pb.environment().put("JFZR_RESOURCE_ROOT", resRoot.toString());
    pb.redirectErrorStream(true);
    Process proc = pb.start();
    String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
    int exit = proc.waitFor();
    check(exit == 0 && "4:6".equals(out),
        "child JVM JFZR_RESOURCE_ROOT env auto-detect returned 4:6 (exit=" + exit + ", out=" + out + ")");
  }

  public static final class EnvAutoDetectProbe {
    public static void main(String[] args) {
      SoloRaidDirector.setDefaultResourceRoot(null);
      SoloRaidDirector.RegionMetadata meta = SoloRaidDirector.resolveRegionMetadata(args[0]);
      System.out.println(meta.maxPhases() + ":" + meta.maxMembers());
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
