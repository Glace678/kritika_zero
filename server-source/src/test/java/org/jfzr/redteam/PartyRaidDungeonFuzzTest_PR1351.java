// 【模块职责】固化 L071 团本准入防线回归与随机化模糊压测，覆盖 C-00 对照、C-01 邀请/跨区招募板绕过、开团全员复核与缺表 fail-closed。
// 【上游入口与下游输出】作为独立 main 测试入口运行，使用临时目录 SQLite 库验证 RaidInstanceService 与 L071_RaidEntryGuard。
// 【线程模型与不变量】单 JVM 串行执行，每次用例独立建库并在 finally 清理，绝不触碰生产数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L071_RaidEntryGuard 或团本准入规则后同步更新本测试断言。
package org.jfzr.redteam;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.RaidActionResult;
import org.jfzr.redteam.guards.L071_RaidEntryGuard;

public final class PartyRaidDungeonFuzzTest_PR1351 {
  private static final String LOW_REGION = "RgRd01";
  private static final String HIGH_REGION = "RgRd07";
  private static final int LEADER_ID = 9001;
  private static final int QUALIFIED_ID = 9002;
  private static final int LV1_ALT_ID = 9003;
  private static final int LOW_CP_ALT_ID = 9004;

  private PartyRaidDungeonFuzzTest_PR1351() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l071-raid-guard-test-");
    try {
      verifyC00ControlAndEntryRequirements(tempDir);
      verifyC01PathAInviteBypassAndGuard(tempDir);
      verifyC01PathBCrossRegionBoardBypassAndGuard(tempDir);
      verifyStartRaidFullRosterReverification(tempDir);
      verifyMissingTableAndMissingRowFailClosed(tempDir);
      verifyDeterministicFuzzMatrix(tempDir);
      System.out.println("PASS: PartyRaidDungeonFuzzTest (all 6 suites passed)");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyC00ControlAndEntryRequirements(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("c00_control.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = seedBaselineWorld(db);
      int raid = RaidInstanceService.createRaid(
          dao, LEADER_ID, 90010L, "Lead9001", "HighRaid", HIGH_REGION, 3);
      check(raid > 0, "C-00: high raid created");

      Map<String, Object> lv1Req = dispatch(
          dao, LV1_ALT_ID, RaidInstanceService.OP_REQ_JOIN_RAID, twoInts(raid, 1));
      check(Integer.valueOf(1).equals(lv1Req.get("Result")), "C-00: 0x92F8 rejects Lv1/0CP");
      check(Integer.valueOf(RaidInstanceService.COND_LEVEL_TOO_LOW)
          .equals(lv1Req.get("ConditionResult")), "C-00: 0x92F8 reports COND_LEVEL_TOO_LOW");

      Map<String, Object> lowCpReq = dispatch(
          dao, LOW_CP_ALT_ID, RaidInstanceService.OP_REQ_JOIN_RAID, twoInts(raid, 1));
      check(Integer.valueOf(1).equals(lowCpReq.get("Result")), "C-00: 0x92F8 rejects Lv70/lowCP");
      check(Integer.valueOf(RaidInstanceService.COND_OVERPOWER_TOO_LOW)
          .equals(lowCpReq.get("ConditionResult")), "C-00: 0x92F8 reports COND_OVERPOWER_TOO_LOW");

      Map<String, Object> okReq = dispatch(
          dao, QUALIFIED_ID, RaidInstanceService.OP_REQ_JOIN_RAID, twoInts(raid, 1));
      check(Integer.valueOf(0).equals(okReq.get("Result")), "C-00: 0x92F8 accepts Lv70/100kCP");
      check(Integer.valueOf(RaidInstanceService.COND_OK)
          .equals(okReq.get("ConditionResult")), "C-00: 0x92F8 reports COND_OK");
    }
  }

  private static void verifyC01PathAInviteBypassAndGuard(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("c01_path_a_invite.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = seedBaselineWorld(db);
      int raid = RaidInstanceService.createRaid(
          dao, LEADER_ID, 90010L, "Lead9001", "InviteRaid", HIGH_REGION, 3);
      check(raid > 0, "C-01 Path A: raid created");

      try (Connection conn = db.open()) {
        RaidActionResult lv1Guard = L071_RaidEntryGuard.verifyMemberRequirementFailClosed(
            conn, HIGH_REGION, LV1_ALT_ID);
        check(!lv1Guard.success()
            && lv1Guard.conditionResult() == RaidInstanceService.COND_LEVEL_TOO_LOW,
            "C-01 Path A: guard rejects Lv1/0CP at invite/answer");

        RaidActionResult lowCpGuard = L071_RaidEntryGuard.verifyMemberRequirementFailClosed(
            conn, HIGH_REGION, LOW_CP_ALT_ID);
        check(!lowCpGuard.success()
            && lowCpGuard.conditionResult() == RaidInstanceService.COND_OVERPOWER_TOO_LOW,
            "C-01 Path A: guard rejects Lv70/lowCP at invite/answer");

        RaidActionResult okGuard = L071_RaidEntryGuard.verifyMemberRequirementFailClosed(
            conn, HIGH_REGION, QUALIFIED_ID);
        check(okGuard.success() && okGuard.conditionResult() == RaidInstanceService.COND_OK,
            "C-01 Path A: guard allows qualified character");
      }

      // Confirm baseline Path A vulnerability (0x490E + 0x6B4A) admits Lv1 alt without guard
      Map<String, Object> inviteRes = dispatch(
          dao, LEADER_ID, RaidInstanceService.OP_INVITE_REQUESTER, u64Bytes(LV1_ALT_ID));
      check(Integer.valueOf(0).equals(inviteRes.get("Result")),
          "C-01 Path A baseline: 0x490E succeeded without guard");
      Map<String, Object> answerRes = dispatch(
          dao, LV1_ALT_ID, RaidInstanceService.OP_ANSWER_REQUESTER, twoInts(raid, 1));
      check(Integer.valueOf(0).equals(answerRes.get("Result")),
          "C-01 Path A baseline: 0x6B4A admitted Lv1 alt via LEGACY policy");

      // Guard must still catch the sneaked-in Lv1 alt before raid start
      try (Connection conn = db.open()) {
        RaidActionResult startGuard = L071_RaidEntryGuard.verifyAllMembersBeforeStart(
            conn, raid, HIGH_REGION);
        check(!startGuard.success()
            && startGuard.conditionResult() == RaidInstanceService.COND_LEVEL_TOO_LOW,
            "C-01 Path A: start guard catches sneaked-in Lv1 alt");
      }
    }
  }

  private static void verifyC01PathBCrossRegionBoardBypassAndGuard(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("c01_path_b_board.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = seedBaselineWorld(db);
      int highRaid = RaidInstanceService.createRaid(
          dao, LEADER_ID, 90010L, "Lead9001", "BoardRaid", HIGH_REGION, 3);
      check(highRaid > 0, "C-01 Path B: high raid created");

      // Lv1 alt and qualified char register on LOW_REGION recruitment board (writes raid_serial=0)
      Map<String, Object> regLv1 = dispatch(
          dao, LV1_ALT_ID, RaidInstanceService.OP_REG_REQUESTER, wstrAndInt(LOW_REGION, 1));
      check(Integer.valueOf(0).equals(regLv1.get("Result")),
          "C-01 Path B baseline: Lv1 alt registered on LOW_REGION board");
      Map<String, Object> regCrossQualified = dispatch(
          dao, QUALIFIED_ID, RaidInstanceService.OP_REG_REQUESTER, wstrAndInt(LOW_REGION, 1));
      check(Integer.valueOf(0).equals(regCrossQualified.get("Result")),
          "C-01 Path B: qualified char registered on LOW_REGION board");

      try (Connection conn = db.open()) {
        RaidActionResult crossLv1 = L071_RaidEntryGuard.verifySeekerRegionMatch(
            conn, highRaid, HIGH_REGION, LV1_ALT_ID);
        check(!crossLv1.success()
            && crossLv1.conditionResult() == RaidInstanceService.COND_INVALID_STATE,
            "C-01 Path B: guard blocks cross-region Lv1 seeker (RgRd01 -> RgRd07)");

        RaidActionResult crossQual = L071_RaidEntryGuard.verifySeekerRegionMatch(
            conn, highRaid, HIGH_REGION, QUALIFIED_ID);
        check(!crossQual.success()
            && crossQual.conditionResult() == RaidInstanceService.COND_INVALID_STATE,
            "C-01 Path B: guard blocks cross-region qualified seeker (RgRd01 -> RgRd07)");

        RaidActionResult sameRegionLv1Req = L071_RaidEntryGuard.verifyMemberRequirementFailClosed(
            conn, LOW_REGION, LV1_ALT_ID);
        check(!sameRegionLv1Req.success()
            && sameRegionLv1Req.conditionResult() == RaidInstanceService.COND_LEVEL_TOO_LOW,
            "C-01 Path B: guard blocks Lv1 alt even on LOW_REGION");
      }

      // Re-register qualified char on matching HIGH_REGION board -> both guards must pass
      Map<String, Object> regMatch = dispatch(
          dao, QUALIFIED_ID, RaidInstanceService.OP_REG_REQUESTER, wstrAndInt(HIGH_REGION, 1));
      check(Integer.valueOf(0).equals(regMatch.get("Result")),
          "C-01 Path B: qualified char registered on HIGH_REGION board");
      try (Connection conn = db.open()) {
        RaidActionResult matchRegion = L071_RaidEntryGuard.verifySeekerRegionMatch(
            conn, highRaid, HIGH_REGION, QUALIFIED_ID);
        RaidActionResult matchMember = L071_RaidEntryGuard.verifyMemberRequirementFailClosed(
            conn, HIGH_REGION, QUALIFIED_ID);
        check(matchRegion.success() && matchMember.success(),
            "C-01 Path B: matching-region qualified seeker passes both guards");
      }

      // Confirm baseline 0xFD46 approves cross-region Lv1 alt without guard
      Map<String, Object> baselineApprove = dispatch(
          dao, LEADER_ID, RaidInstanceService.OP_ANSWER_JOIN, u64AndInt(LV1_ALT_ID, 1));
      check(Integer.valueOf(0).equals(baselineApprove.get("Result")),
          "C-01 Path B baseline: 0xFD46 admitted cross-region Lv1 alt without guard");
    }
  }

  private static void verifyStartRaidFullRosterReverification(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("start_reverify.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = seedBaselineWorld(db);
      int qualifiedRaid = RaidInstanceService.createRaid(
          dao, LEADER_ID, 90010L, "Lead9001", "CleanRaid", HIGH_REGION, 3);
      check(RaidInstanceService.joinRaid(
          dao, qualifiedRaid, QUALIFIED_ID, 90020L, "Qual9002", 1, "2026-W52"),
          "Start check: qualified member joined");
      markReadyAndWaiting(dao, qualifiedRaid, QUALIFIED_ID);

      try (Connection conn = db.open()) {
        RaidActionResult cleanCheck = L071_RaidEntryGuard.verifyAllMembersBeforeStart(
            conn, qualifiedRaid, HIGH_REGION);
        check(cleanCheck.success() && cleanCheck.conditionResult() == RaidInstanceService.COND_OK,
            "Start check: all-qualified roster passes verifyAllMembersBeforeStart");

        RaidActionResult emptyCheck = L071_RaidEntryGuard.verifyAllMembersBeforeStart(
            conn, 999999, HIGH_REGION);
        check(!emptyCheck.success()
            && emptyCheck.conditionResult() == RaidInstanceService.COND_INVALID_STATE,
            "Start check: empty raid fails closed");
      }

      Map<String, Object> startRes = dispatch(
          dao, LEADER_ID, RaidInstanceService.OP_START_RAID, oneInt(qualifiedRaid));
      check(Integer.valueOf(0).equals(startRes.get("Result")),
          "Start check: qualified raid enters IN_PROGRESS");

      // Second raid with low-CP member sneaking in -> guard rejects with COND_OVERPOWER_TOO_LOW
      int taintedRaid = RaidInstanceService.createRaid(
          dao, 9010, 90100L, "Lead9010", "TaintedRaid", HIGH_REGION, 3);
      seedCharacter(db, 9010, 70, 120000L);
      check(RaidInstanceService.joinRaid(
          dao, taintedRaid, LOW_CP_ALT_ID, 90040L, "LowCp9004", 1, "2026-W52"),
          "Start check: low-CP member sneaked into tainted raid");
      try (Connection conn = db.open()) {
        RaidActionResult taintedCheck = L071_RaidEntryGuard.verifyAllMembersBeforeStart(
            conn, taintedRaid, HIGH_REGION);
        check(!taintedCheck.success()
            && taintedCheck.conditionResult() == RaidInstanceService.COND_OVERPOWER_TOO_LOW,
            "Start check: guard blocks raid start when any member has insufficient OverPower");
      }
    }
  }

  private static void verifyMissingTableAndMissingRowFailClosed(Path tempDir) throws Exception {
    Path noCharDb = tempDir.resolve("missing_char_table.db");
    try (Database db = new Database(noCharDb.toString()); Connection conn = db.open()) {
      RaidActionResult res = L071_RaidEntryGuard.verifyMemberRequirementFailClosed(
          conn, HIGH_REGION, QUALIFIED_ID);
      check(!res.success() && res.conditionResult() == RaidInstanceService.COND_LEVEL_TOO_LOW,
          "Fail-closed: missing game_character table rejected");

      RaidActionResult seekerRes = L071_RaidEntryGuard.verifySeekerRegionMatch(
          conn, 1, HIGH_REGION, QUALIFIED_ID);
      check(!seekerRes.success()
          && seekerRes.conditionResult() == RaidInstanceService.COND_INVALID_STATE,
          "Fail-closed: missing raid_join_requester table rejected");

      RaidActionResult startRes = L071_RaidEntryGuard.verifyAllMembersBeforeStart(
          conn, 1, HIGH_REGION);
      check(!startRes.success()
          && startRes.conditionResult() == RaidInstanceService.COND_INVALID_STATE,
          "Fail-closed: missing raid_member table rejected");
    }

    Path noPowerDb = tempDir.resolve("missing_power_table.db");
    try (Database db = new Database(noPowerDb.toString()); Connection conn = db.open()) {
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INTEGER NOT NULL)");
        st.execute("INSERT INTO game_character(id, level) VALUES (9002, 70)");
      }
      RaidActionResult res = L071_RaidEntryGuard.verifyMemberRequirementFailClosed(
          conn, HIGH_REGION, QUALIFIED_ID);
      check(!res.success() && res.conditionResult() == RaidInstanceService.COND_OVERPOWER_TOO_LOW,
          "Fail-closed: missing rank_combat_power table rejected");
    }

    Path missingRowDb = tempDir.resolve("missing_rows.db");
    try (Database db = new Database(missingRowDb.toString()); Connection conn = db.open()) {
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INTEGER NOT NULL)");
        st.execute("CREATE TABLE rank_combat_power("
            + "character_id INTEGER PRIMARY KEY, combat_power INTEGER NOT NULL)");
        st.execute("INSERT INTO game_character(id, level) VALUES (9050, 70)");
      }
      RaidActionResult noCharRow = L071_RaidEntryGuard.verifyMemberRequirementFailClosed(
          conn, HIGH_REGION, 9099);
      check(!noCharRow.success()
          && noCharRow.conditionResult() == RaidInstanceService.COND_LEVEL_TOO_LOW,
          "Fail-closed: missing game_character row rejected");

      RaidActionResult noPowerRow = L071_RaidEntryGuard.verifyMemberRequirementFailClosed(
          conn, HIGH_REGION, 9050);
      check(!noPowerRow.success()
          && noPowerRow.conditionResult() == RaidInstanceService.COND_OVERPOWER_TOO_LOW,
          "Fail-closed: missing rank_combat_power row rejected");
    }
  }

  private static void verifyDeterministicFuzzMatrix(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("fuzz_matrix.db");
    Random rng = new Random(0x4C303731L);
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = seedBaselineWorld(db);
      for (int i = 0; i < 64; i++) {
        int charId = 20000 + i;
        int level = 1 + rng.nextInt(80);
        long cp = rng.nextInt(120000);
        seedCharacter(db, charId, level, cp);
        boolean expectedOk = level >= 70 && cp >= 50000L;
        try (Connection conn = db.open()) {
          RaidActionResult res = L071_RaidEntryGuard.verifyMemberRequirementFailClosed(
              conn, HIGH_REGION, charId);
          check(res.success() == expectedOk,
              "Fuzz member #" + i + " lv=" + level + " cp=" + cp + " expected=" + expectedOk);
        }
      }

      for (int trial = 0; trial < 20; trial++) {
        int leadId = 30000 + trial * 10;
        seedCharacter(db, leadId, 70, 90000L);
        int raid = RaidInstanceService.createRaid(
            dao, leadId, leadId * 10L, "FuzzLead" + trial, "Fuzz" + trial, HIGH_REGION, 3);
        boolean allQualified = true;
        int memberCount = 1 + rng.nextInt(5);
        for (int m = 1; m <= memberCount; m++) {
          int memberId = leadId + m;
          int level = (trial % 2 == 0) ? (70 + rng.nextInt(5)) : (1 + rng.nextInt(80));
          long cp = (trial % 2 == 0) ? (50000L + rng.nextInt(50000)) : rng.nextInt(80000);
          seedCharacter(db, memberId, level, cp);
          if (level < 70 || cp < 50000L) {
            allQualified = false;
          }
          check(RaidInstanceService.joinRaid(
              dao, raid, memberId, memberId * 10L, "M" + memberId, 1, "2026-W52"),
              "Fuzz roster member joined");
        }
        try (Connection conn = db.open()) {
          RaidActionResult startRes = L071_RaidEntryGuard.verifyAllMembersBeforeStart(
              conn, raid, HIGH_REGION);
          check(startRes.success() == allQualified,
              "Fuzz roster #" + trial + " expected=" + allQualified);
        }
      }
    }
  }

  private static P12WaveStateDao seedBaselineWorld(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 1,"
          + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS rank_combat_power("
          + "character_id INTEGER PRIMARY KEY, combat_power INTEGER NOT NULL DEFAULT 0)");
    }
    seedCharacter(db, LEADER_ID, 70, 100000L);
    seedCharacter(db, QUALIFIED_ID, 70, 100000L);
    seedCharacter(db, LV1_ALT_ID, 1, 0L);
    seedCharacter(db, LOW_CP_ALT_ID, 70, 5000L);
    RaidInstanceService.configureEntryRequirement(dao, LOW_REGION, 60, 10000L);
    RaidInstanceService.configureEntryRequirement(dao, HIGH_REGION, 70, 50000L);
    return dao;
  }

  private static void seedCharacter(Database db, int charId, int level, long cp) throws Exception {
    try (Connection conn = db.open()) {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO game_character(id, level, gold, dia) VALUES(?,?,0,0) "
              + "ON CONFLICT(id) DO UPDATE SET level=excluded.level")) {
        ps.setInt(1, charId);
        ps.setInt(2, level);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO rank_combat_power(character_id, combat_power) VALUES(?,?) "
              + "ON CONFLICT(character_id) DO UPDATE SET combat_power=excluded.combat_power")) {
        ps.setInt(1, charId);
        ps.setLong(2, cp);
        ps.executeUpdate();
      }
    }
  }

  private static void markReadyAndWaiting(P12WaveStateDao dao, int raidSerial, int charId) {
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE raid_member SET is_ready=1, in_waiting_village=1 "
              + "WHERE raid_serial=? AND character_id=?")) {
        ps.setInt(1, raidSerial);
        ps.setInt(2, charId);
        ps.executeUpdate();
      }
      return null;
    });
  }

  private static Map<String, Object> dispatch(
      P12WaveStateDao dao, int charId, int op, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(dao, charId, null, new Packet(op, body), overrides);
    return overrides;
  }

  private static byte[] oneInt(int a) {
    return new PacketWriter().u32(a).toByteArray();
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

  private static byte[] wstrAndInt(String text, int value) {
    PacketWriter w = new PacketWriter();
    w.bytes(RoleListBuilder.wstr(text));
    w.u32(value);
    return w.toByteArray();
  }

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("ASSERTION FAILED: " + message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort cleanup of temp test directory
        }
      });
    }
  }
}
