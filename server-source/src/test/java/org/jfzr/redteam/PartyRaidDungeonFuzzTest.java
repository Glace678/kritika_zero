// 【模块职责】固化 L071 团本超时踢人鉴权（C-05）、权威面板/待机村防伪（C-04）与组队 12 项越权矩阵（B-01）红队压测。
// 【上游入口与下游输出】独立 main 入口驱动 L071_RaidAuthzAndProfileGuard、RaidInstanceService 与 PartyRuntimeService。
// 【线程模型与不变量】单 JVM 串行执行；使用 /tmp 隔离临时 SQLite 库并在 finally 清理，不修改仓库存量文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整团本鉴权胶囊或组队权限边界后须重新编译并运行本压测套件。

package org.jfzr.redteam;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.redteam.guards.L071_RaidAuthzAndProfileGuard;
import org.jfzr.redteam.guards.L071_RaidAuthzAndProfileGuard.SanitizedProfile;
import org.jfzr.redteam.guards.L071_RaidAuthzAndProfileGuard.TimeoutKickDecision;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/** L071 红队压测套件：C-05 1ms 越权踢团长 + C-04 面板/待机伪造 + B-01 组队 12 项越权矩阵阴性对照。 */
public final class PartyRaidDungeonFuzzTest {
  private static final long GRACE_MS = L071_RaidAuthzAndProfileGuard.DEFAULT_DISCONNECT_GRACE_MS;

  private PartyRaidDungeonFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l071-fuzz-");
    try {
      verifyC05TimeoutKickHijackMatrix(tempDir);
      verifyC04ProfileAndWaitingVillageFuzz(tempDir);
      verifyB01PartyTwelveItemAuthzMatrix();
      System.out.println(
          "PASS: PartyRaidDungeonFuzzTest (C-05 timeout-kick + C-04 profile/waiting + B-01 12-item party matrix)");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void verifyC05TimeoutKickHijackMatrix(Path tempDir) throws Exception {
    long[] forgedThresholds = {-1000L, -1L, 1L, 15L, 1_000L, 60_000L, 179_999L};
    int[] nonLeaders = {0, -5, 5002, 5003, 9999};

    for (int attacker : nonLeaders) {
      for (long threshold : forgedThresholds) {
        TimeoutKickDecision d =
            L071_RaidAuthzAndProfileGuard.authorizeTimeoutKick(attacker, 5001, threshold, GRACE_MS);
        check(!d.allowed(), "C-05 非团长必须 100% 拒绝: actor=" + attacker + " th=" + threshold);
        check(d.effectiveGraceMs() == GRACE_MS, "C-05 返回宽限期必须恒为 180s");
      }
      TimeoutKickDecision validTh =
          L071_RaidAuthzAndProfileGuard.authorizeTimeoutKick(attacker, 5001, GRACE_MS, GRACE_MS);
      check(!validTh.allowed(), "C-05 非团长携带合法 180s 阈值仍须拒绝: actor=" + attacker);
    }

    for (long shortTh : forgedThresholds) {
      TimeoutKickDecision d =
          L071_RaidAuthzAndProfileGuard.authorizeTimeoutKick(5001, 5001, shortTh, GRACE_MS);
      check(!d.allowed(), "C-05 团长伪造短阈值也须拒绝: th=" + shortTh);
      check(d.effectiveGraceMs() == GRACE_MS, "C-05 短阈值拒绝时仍返回 >=180s 宽限期");
    }

    TimeoutKickDecision clamped =
        L071_RaidAuthzAndProfileGuard.authorizeTimeoutKick(5001, 5001, 0L, 1_000L);
    check(clamped.allowed() && clamped.effectiveGraceMs() == GRACE_MS, "C-05 服务端低配宽限期须钳制至 180s");

    TimeoutKickDecision customGrace =
        L071_RaidAuthzAndProfileGuard.authorizeTimeoutKick(5001, 5001, 240_000L, 240_000L);
    check(customGrace.allowed() && customGrace.effectiveGraceMs() == 240_000L, "C-05 允许高于 180s 的服务端宽限期");

    long now = System.currentTimeMillis();
    check(!L071_RaidAuthzAndProfileGuard.isMemberTimedOut(now - 15L, now, GRACE_MS), "15ms 掉线不可踢出");
    check(!L071_RaidAuthzAndProfileGuard.isMemberTimedOut(now - 179_999L, now, GRACE_MS), "179.999s 掉线不可踢出");
    check(L071_RaidAuthzAndProfileGuard.isMemberTimedOut(now - 180_000L, now, GRACE_MS), "满 180s 掉线允许踢出");
    check(L071_RaidAuthzAndProfileGuard.isMemberTimedOut(now - 300_000L, now, GRACE_MS), "超 180s 掉线允许踢出");

    verifyC05EndToEndRaidPersistence(tempDir);
  }

  private static void verifyC05EndToEndRaidPersistence(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("c05_raid.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      String wk = RaidInstanceService.weekKey(Instant.now());
      int raid = RaidInstanceService.createRaid(dao, 5001, 50010L, "Lead5001", "L071Raid", "RgRd01", 3);
      check(raid > 0, "C-05 创建团本成功");
      check(RaidInstanceService.joinRaid(dao, raid, 5002, 50020L, "Mem5002", 2, wk), "5002 入团");
      check(RaidInstanceService.joinRaid(dao, raid, 5003, 50030L, "Mem5003", 3, wk), "5003 入团");
      check(RaidInstanceService.joinRaid(dao, raid, 5004, 50040L, "Mem5004", 4, wk), "5004 入团");

      long now = System.currentTimeMillis();
      check(RaidInstanceService.markMemberDelayed(dao, raid, 5001, now - 15L), "团长短断 15ms");
      check(RaidInstanceService.markMemberDelayed(dao, raid, 5003, now - 200_000L), "5003 超时 200s");
      check(RaidInstanceService.markMemberDelayed(dao, raid, 5004, now - 15L), "5004 短断 15ms");

      TimeoutKickDecision hijack =
          L071_RaidAuthzAndProfileGuard.authorizeTimeoutKick(5002, 5001, 1L, GRACE_MS);
      check(!hijack.allowed(), "C-05 普通团员 5002 以 1ms 抢夺团长被防线胶囊拦截");

      TimeoutKickDecision legit =
          L071_RaidAuthzAndProfileGuard.authorizeTimeoutKick(5001, 5001, 0L, GRACE_MS);
      check(legit.allowed() && legit.effectiveGraceMs() == GRACE_MS, "C-05 合法团长 5001 清理超时成员放行");

      Map<String, Object> res = dispatchRaid(
          dao, 5001, RaidInstanceService.OP_REMOVE_TIMEOUT, u64Bytes(legit.effectiveGraceMs()));
      check(Integer.valueOf(0).equals(res.get("Result")), "C-05 合法团长执行 0xD9CF 返回 Result=0");
      check(Integer.valueOf(1).equals(res.get("RemovedCount")), "C-05 仅清理超 180s 的 5003");
      check(scalarLong(dao, "SELECT leader_id FROM raid_instance WHERE raid_serial=" + raid) == 5001L,
          "C-05 团长权限仍归属 5001");
      check(scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
          + " AND character_id=5003") == 0L, "C-05 超时成员 5003 已被移除");
      check(scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raid
          + " AND character_id=5004") == 1L, "C-05 仅短断 15ms 的 5004 未被误踢");
    }
  }

  private static void verifyC04ProfileAndWaitingVillageFuzz(Path tempDir) throws Exception {
    String expectedWaiting = SoloRaidDirector.resolveRegionSpec("RgRd01").waitingVillageId();
    check("RgRd01_WaitingVillage".equals(expectedWaiting), "RgRd01 权威待机村映射正确");

    Path dbPath = tempDir.resolve("c04_profile.db");
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, level INTEGER NOT NULL)");
        st.execute(
            "CREATE TABLE rank_combat_power (character_id INTEGER PRIMARY KEY, combat_power INTEGER NOT NULL)");
        st.execute(
            "CREATE TABLE rank_dps_record (character_id INTEGER NOT NULL, dps INTEGER NOT NULL)");
        st.execute("INSERT INTO game_character(id, level) VALUES (6001, 35)");
        st.execute("INSERT INTO rank_combat_power(character_id, combat_power) VALUES (6001, 12345)");
        st.execute("INSERT INTO rank_dps_record(character_id, dps) VALUES (6001, 88000)");
      }

      try (Connection conn = db.open()) {
        String[] forgedStages = {
            null, "", "   ", "Town01", "RgRd02_WaitingVillage", "RgRd01_WaitingVillage_Spoof"
        };
        for (String stage : forgedStages) {
          SanitizedProfile sanitized = L071_RaidAuthzAndProfileGuard.sanitizeProfileUpdate(
              conn, 6001, stage, expectedWaiting, true);
          check(sanitized.level() == 35, "C-04 权威 level=35，剥离客户端伪造值");
          check(sanitized.overPower() == 12345, "C-04 权威 overPower=12345，剥离伪造 999999");
          check(sanitized.villageDps() == 88000L, "C-04 权威 villageDps=88000，剥离伪造 DPS");
          check(!sanitized.inWaiting(), "C-04 非待机村强制 inWaiting=false: stage=" + stage);
          check(sanitized.isReady(), "C-04 保留正常成员 isReady=true 意图");
          check(!L071_RaidAuthzAndProfileGuard.authorizeWaitingVillageChange(stage, expectedWaiting, true),
              "C-04 非待机村 0xA120 伪造入待机村 100% 拒绝: stage=" + stage);
          check(L071_RaidAuthzAndProfileGuard.authorizeWaitingVillageChange(stage, expectedWaiting, false),
              "C-04 0x535F 离开待机村始终允许");
        }

        SanitizedProfile legitReady = L071_RaidAuthzAndProfileGuard.sanitizeProfileUpdate(
            conn, 6001, expectedWaiting, expectedWaiting, true);
        SanitizedProfile legitUnready = L071_RaidAuthzAndProfileGuard.sanitizeProfileUpdate(
            conn, 6001, expectedWaiting, expectedWaiting, false);
        check(legitReady.inWaiting() && legitReady.isReady(), "C-04 正确待机村且准备状态放行");
        check(legitUnready.inWaiting() && !legitUnready.isReady(), "C-04 正确待机村取消准备状态放行");
        check(L071_RaidAuthzAndProfileGuard.authorizeWaitingVillageChange(
            expectedWaiting, expectedWaiting, true), "C-04 正确待机村 0xA120 放行");

        SanitizedProfile missingChar = L071_RaidAuthzAndProfileGuard.sanitizeProfileUpdate(
            conn, 99999, "Town01", expectedWaiting, false);
        check(missingChar.level() == 1 && missingChar.overPower() == 0 && missingChar.villageDps() == 0L,
            "C-04 缺失角色记录安全回落至服务端默认底线");
      }
    }

    verifyC04MissingTablesFallback(tempDir);
  }

  private static void verifyC04MissingTablesFallback(Path tempDir) throws Exception {
    Path emptyDb = tempDir.resolve("c04_empty.db");
    try (Database db = new Database(emptyDb.toString()); Connection conn = db.open()) {
      SanitizedProfile p = L071_RaidAuthzAndProfileGuard.sanitizeProfileUpdate(
          conn, 6001, "Town01", "RgRd01_WaitingVillage", true);
      check(p.level() == 1 && p.overPower() == 0 && p.villageDps() == 0L && !p.inWaiting() && p.isReady(),
          "C-04 缺表环境不抛异常且拒绝伪造待机态");
    }
  }

  private static void verifyB01PartyTwelveItemAuthzMatrix() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Integer>> rx = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode()));

    Session leader = makeSession(sm, 101, "Leader101", "TownA");
    Session member = makeSession(sm, 102, "Member102", "TownA");
    Session outsider = makeSession(sm, 103, "Outsider103", "TownA");
    makeSession(sm, 104, "Target104", "TownA");

    var created = parties.createParty(leader, "B01Party", "TownA", 101, "TownA", 2, 4, "secret", false);
    check(created.status() == Status.OK, "B-01 队长建队成功");
    int serial = created.party().partySerial();
    check(parties.invite(leader, "Member102").status() == Status.OK, "B-01 队长邀请 Member102");
    check(parties.respondInvite(member, 0).status() == Status.OK, "B-01 Member102 接受邀请");
    check(parties.requestJoinParty(outsider, "Leader101", "secret").status() == Status.OK,
        "B-01 Outsider103 提交入队申请以便验证审批越权");

    // B-01 组队 12 项越权矩阵阴性对照断言（全部必须拒绝）
    check(parties.invite(member, "Target104").status() == Status.LEADER_ONLY, "B-01[01] 非队长 invite 拒绝");
    check(parties.kick(member, "Leader101").status() == Status.LEADER_ONLY, "B-01[02] 非队长 kick 拒绝");
    check(parties.transferLeader(member, "Member102").status() == Status.LEADER_ONLY,
        "B-01[03] 非队长 transferLeader 拒绝");
    check(parties.startEnterWaiting(member, 1).status() == Status.LEADER_ONLY,
        "B-01[04] 非队长 startEnterWaiting 拒绝");
    check(parties.cancelEnterWaiting(member).status() == Status.LEADER_ONLY,
        "B-01[05] 非队长 cancelEnterWaiting 拒绝");
    check(parties.changePartyInfo(member, serial, "Hijacked", "TownA", 101, 2, 4, "", true)
        .status() == Status.LEADER_ONLY, "B-01[06] 非队长 changePartyInfo 拒绝");
    check(parties.acceptJoinParty(member, "Outsider103", true).status() == Status.LEADER_ONLY,
        "B-01[07] 非队长 acceptJoinParty 拒绝");
    check(parties.setLootRule(member, LootRule.LEADER_MASTER).status() == Status.LEADER_ONLY,
        "B-01[08] 非队长 setLootRule 拒绝");
    check(parties.disbandParty(member).status() == Status.LEADER_ONLY, "B-01[09] 非队长 disbandParty 拒绝");
    check(parties.kick(outsider, "Member102").status() == Status.NOT_IN_PARTY,
        "B-01[10] 局外人 kick 拒绝");
    check(parties.changePartyInfo(outsider, serial, "Hijacked", "TownA", 101, 2, 4, "", true)
        .status() != Status.OK, "B-01[11] 局外人 changePartyInfo 拒绝");
    check(parties.requestJoinParty(outsider, "Leader101", "wrong-password")
        .status() == Status.WRONG_PASSWORD, "B-01[12] 局外人错误密码入队拒绝");

    // 阳性对照：队长权与成员状态未被篡改，正常成员可切换自身 ready 状态
    var snap = parties.getPartyInfo(serial);
    check(snap != null && snap.leaderCharId() == 101 && snap.members().size() == 2,
        "B-01 压测后队长与成员表保持完整");
    check(parties.setReady(member, true).status() == Status.OK, "B-01 正常成员切换 ready=true 放行");
    check(parties.setReady(member, false).status() == Status.OK, "B-01 正常成员切换 ready=false 放行");
  }

  private static Session makeSession(SessionManager sm, int charId, String name, String stage) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session s = new Session("fuzz-" + charId, ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(1000 + charId);
    s.villageEntry(true);
    s.currentStage(stage);
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        1000 + charId, 1, 1, "town", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static Map<String, Object> dispatchRaid(
      P12WaveStateDao dao, int characterId, int opcode, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(dao, characterId, null, new Packet(opcode, body), overrides);
    return overrides;
  }

  private static byte[] u64Bytes(long value) {
    PacketWriter w = new PacketWriter();
    w.u64(value);
    return w.toByteArray();
  }

  private static long scalarLong(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // 清理临时目录失败不掩盖主测试结果
        }
      });
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAILED: " + msg);
    }
  }
}
