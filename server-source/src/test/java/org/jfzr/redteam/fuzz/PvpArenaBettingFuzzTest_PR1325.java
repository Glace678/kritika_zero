// 【模块职责】L073 红队渗透与模糊测试：复现 P2 攻城战绩篡改与跨公会踢人探针并验证守卫拦截与合法放行。
// 【上游入口与下游输出】驱动隔离临时 SQLite 库与 PvpMatchService.handle 复现原版漏洞，同时对 L073_PvpSiegeAuthGuard 做边界模糊校验。
// 【线程模型与不变量】单 JVM 临时目录隔离运行，结束后清理库文件；不修改任何存量业务代码。
// 【安全修改指南（供人类与轻量 AI 阅读）】次日完成单行接线后，可将 P2 实弹复现断言切换为拦截断言（Result=1 且战绩/状态不变）。
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.redteam.guards.L073_PvpSiegeAuthGuard;
import org.jfzr.session.Session;

public final class PvpArenaBettingFuzzTest_PR1325 {
  private static final int ZONE_INDEX = 1;
  private static final long VICTIM_GUILD_ID = 2001L;
  private static final long ATTACKER_REAL_GUILD_ID = 2002L;
  private static final int VICTIM_CHAR_ID = 1001;
  private static final int ATTACKER_CHAR_ID = 1002;
  private static final int OFFICER_CHAR_ID = 1000;
  private static final int FORGED_SCORE = 77777;
  private static final int FORGED_STEP = 9;

  private PvpArenaBettingFuzzTest_PR1325() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l073-pvp-siege-fuzz-");
    Path dbPath = dir.resolve("l073_siege_probe.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      testP2LiveProbeReproduction(dao);
      testGuardBlocksP2ExploitChain();
      testLegitimateGuildSiegeFlowsUnderGuard();
      testSiegeAuthBoundaryFuzzMatrix();
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: PvpArenaBettingFuzzTest (P2 siege repro, guard block, fuzz matrix)");
  }

  private static void testP2LiveProbeReproduction(P12WaveStateDao dao) throws Exception {
    // 1. Victim legitimately joins zone=1, guild=2001 as combatant (is_watch=0).
    Map<String, Object> victimJoin =
        send(dao, VICTIM_CHAR_ID, "Victim1001", PvpMatchService.OP_JOIN_SIEGE_ENTRY,
            siegeJoinBody(ZONE_INDEX, VICTIM_GUILD_ID, 0));
    check(Integer.valueOf(0).equals(victimJoin.get("Result")), "victim join succeeds");

    // 2. Spectator attacker (real guild=2002 or unguilded) spoofs guildId=2001 with is_watch=1.
    Map<String, Object> spoofJoin =
        send(dao, ATTACKER_CHAR_ID, "Spectator1002", PvpMatchService.OP_JOIN_SIEGE_ENTRY,
            siegeJoinBody(ZONE_INDEX, VICTIM_GUILD_ID, 1));
    check(Integer.valueOf(0).equals(spoofJoin.get("Result")),
        "unpatched join accepts spoofed guildId=2001 from spectator");

    // 3. P2 probe part A: forged OP_REFRESH_SIEGE overwrites score=77777 and step=9.
    byte[] refreshBody = new PacketWriter()
        .u32(ZONE_INDEX)
        .u64(VICTIM_GUILD_ID)
        .u32(FORGED_SCORE)
        .u32(FORGED_STEP)
        .toByteArray();
    Map<String, Object> refreshReply =
        send(dao, ATTACKER_CHAR_ID, "Spectator1002", PvpMatchService.OP_REFRESH_SIEGE, refreshBody);
    check(Integer.valueOf(0).equals(refreshReply.get("Result")),
        "unpatched OP_REFRESH_SIEGE returns refreshResult=0");
    check(queryInt(dao, "SELECT score FROM pvp_guild_siege_result WHERE zone_index=1 AND guild_id=2001")
        == FORGED_SCORE, "P2 repro confirmed: score tampered to 77777");
    check(queryInt(dao, "SELECT step FROM pvp_guild_siege_result WHERE zone_index=1 AND guild_id=2001")
        == FORGED_STEP, "P2 repro confirmed: step tampered to 9");

    // 4. P2 probe part B: spectator with forged guildId=2001 kicks Victim1001 -> victimStatus=KICKED.
    Map<String, Object> kickReply =
        send(dao, ATTACKER_CHAR_ID, "Spectator1002", PvpMatchService.OP_KICK_SIEGE_ENTRY,
            siegeKickBody(ZONE_INDEX, VICTIM_GUILD_ID, "Victim1001"));
    check(Integer.valueOf(0).equals(kickReply.get("Result")),
        "unpatched OP_KICK_SIEGE_ENTRY returns kickResult=0");
    check("KICKED".equals(queryStr(dao,
        "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=1 AND character_id=" + VICTIM_CHAR_ID)),
        "P2 repro confirmed: victimStatus=KICKED by cross-guild spectator");
  }

  private static void testGuardBlocksP2ExploitChain() {
    check(!L073_PvpSiegeAuthGuard.allowClientSiegeScoreMutation(false),
        "L073 guard blocks client OP_REFRESH_SIEGE score=77777 step=9 tamper");
    check(!L073_PvpSiegeAuthGuard.canJoinSiegeEntry(ATTACKER_REAL_GUILD_ID, VICTIM_GUILD_ID, ATTACKER_CHAR_ID),
        "L073 guard blocks cross-guild spectator spoofing guildId=2001");
    check(!L073_PvpSiegeAuthGuard.canJoinSiegeEntry(0L, VICTIM_GUILD_ID, ATTACKER_CHAR_ID),
        "L073 guard blocks unguilded spectator spoofing guildId=2001");
    check(!L073_PvpSiegeAuthGuard.canManageSiegeEntry(
        ATTACKER_REAL_GUILD_ID, VICTIM_GUILD_ID, true, ATTACKER_CHAR_ID, VICTIM_CHAR_ID),
        "L073 guard blocks cross-guild kick even if attacker is officer of own guild");
    check(!L073_PvpSiegeAuthGuard.canKickSiegeEntry(
        VICTIM_GUILD_ID, VICTIM_GUILD_ID, true, true, ATTACKER_CHAR_ID, VICTIM_CHAR_ID),
        "L073 guard blocks watcher (is_watch=1) kick even within same guild");
  }

  private static void testLegitimateGuildSiegeFlowsUnderGuard() {
    check(L073_PvpSiegeAuthGuard.canJoinSiegeEntry(VICTIM_GUILD_ID, VICTIM_GUILD_ID, VICTIM_CHAR_ID),
        "same-guild member join allowed");
    check(L073_PvpSiegeAuthGuard.canManageSiegeEntry(
        VICTIM_GUILD_ID, VICTIM_GUILD_ID, true, OFFICER_CHAR_ID, VICTIM_CHAR_ID),
        "same-guild officer kick allowed");
    check(L073_PvpSiegeAuthGuard.canKickSiegeEntry(
        VICTIM_GUILD_ID, VICTIM_GUILD_ID, true, false, OFFICER_CHAR_ID, VICTIM_CHAR_ID),
        "same-guild active officer combatant kick allowed");
    check(L073_PvpSiegeAuthGuard.canManageSiegeEntry(
        VICTIM_GUILD_ID, VICTIM_GUILD_ID, false, VICTIM_CHAR_ID, VICTIM_CHAR_ID),
        "member voluntary exit from own siege queue allowed");
    check(L073_PvpSiegeAuthGuard.allowClientSiegeScoreMutation(true),
        "server-authoritative siege score update allowed");
  }

  private static void testSiegeAuthBoundaryFuzzMatrix() {
    long[] guildIds = {Long.MIN_VALUE, -1L, 0L, 1L, VICTIM_GUILD_ID, ATTACKER_REAL_GUILD_ID};
    long[] charIds = {-1L, 0L, VICTIM_CHAR_ID, ATTACKER_CHAR_ID};
    boolean[] bools = {false, true};

    for (long actorGuild : guildIds) {
      for (long targetGuild : guildIds) {
        verifyFuzzGuildPair(actorGuild, targetGuild, charIds, bools);
      }
    }
  }

  private static void verifyFuzzGuildPair(
      long actorGuild, long targetGuild, long[] charIds, boolean[] bools) {
    for (long actorChar : charIds) {
      for (long targetChar : charIds) {
        for (boolean officer : bools) {
          boolean expected = actorChar > 0L
              && targetChar > 0L
              && actorGuild > 0L
              && targetGuild > 0L
              && actorGuild == targetGuild
              && (actorChar == targetChar || officer);
          boolean actual = L073_PvpSiegeAuthGuard.canManageSiegeEntry(
              actorGuild, targetGuild, officer, actorChar, targetChar);
          check(actual == expected, "fuzz mismatch for actorGuild=" + actorGuild
              + " targetGuild=" + targetGuild + " officer=" + officer
              + " actorChar=" + actorChar + " targetChar=" + targetChar);
        }
      }
    }
  }

  private static byte[] siegeJoinBody(int zoneIndex, long guildId, int isWatch) {
    return new PacketWriter().u32(zoneIndex).u64(guildId).u32(isWatch).toByteArray();
  }

  private static byte[] siegeKickBody(int zoneIndex, long guildId, String targetPlayerId) {
    return new PacketWriter()
        .u32(zoneIndex)
        .u64(guildId)
        .bytes(RoleListBuilder.wstr(targetPlayerId))
        .toByteArray();
  }

  private static Map<String, Object> send(
      P12WaveStateDao dao, int characterId, String name, int opcode, byte[] body) {
    Session session = new Session("l073-fuzz-" + characterId, null, null);
    session.characterId(characterId);
    session.account(name);
    Map<String, Object> overrides = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, characterId, session, new Packet(opcode, body), overrides);
    return overrides;
  }

  private static int queryInt(P12WaveStateDao dao, String sql) throws Exception {
    return dao.runAtomic(false, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(sql);
          ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    });
  }

  private static String queryStr(P12WaveStateDao dao, String sql) throws Exception {
    return dao.runAtomic(false, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(sql);
          ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    });
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("PvpArenaBettingFuzzTest failed: " + message);
    }
  }
}
