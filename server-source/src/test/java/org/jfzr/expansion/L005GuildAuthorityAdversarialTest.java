// 【模块职责】对 L005GuildAuthorityGuard 执行对抗性越权、白名单注入、在线广播回调与解散清理回归测试。
// 【上游入口与下游输出】独立临时 SQLite 数据库测试 L005GuildAuthorityGuard 全部公开入口，无外部依赖。
// 【线程模型与不变量】单测独立临时库，校验非法 0xCA1A 零 DB 写入、跨公会/软删/撤权 100% 拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩展 L005 权限键或掩码规则后同步补充本对抗用例。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.expansion.l005.L005GuildAuthorityGuard;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.PacketWriter;

public final class L005GuildAuthorityAdversarialTest {
  private static int checks = 0;

  private static final long GUILD_A = 101L;
  private static final long GUILD_B = 202L;
  private static final long GUILD_NOVICE = 303L;

  private static final long MASTER_A = 1001L;
  private static final long MANAGER_A = 1002L;
  private static final long NORMAL_A = 1003L;
  private static final long FAKE_MASTER_A = 1004L;
  private static final long DELETED_MASTER_A = 1005L;
  private static final long MASTER_B = 2001L;
  private static final long OUTSIDER = 9001L;
  private static final long NOVICE_MASTER = 3001L;

  private L005GuildAuthorityAdversarialTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l005-guild-auth-adv-");
    Path dbPath = dir.resolve("l005_auth.db");
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      seedSchemaAndFixtures(conn);
      testDefaultZeroTrustBaseline(conn);
      testWhitelistAndHighBitInjectionZeroDbWrites(conn);
      testMasterVerificationAndForgeryAttacks(conn);
      testRevokeRecruitAndSkillManageWithBroadcast(conn);
      testExplicitSkillResetGrantAndHighRiskDefenseInDepth(conn);
      testCleanupDissolvedGuildAuthorityIsolation(conn);
    } finally {
      Files.walk(dir)
          .sorted(java.util.Comparator.reverseOrder())
          .forEach(p -> p.toFile().delete());
    }
    System.out.println("PASS L005GuildAuthorityAdversarialTest (" + checks + " checks)");
  }

  private static void seedSchemaAndFixtures(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, name TEXT NOT NULL, delete_at TEXT)");
      st.execute(
          "CREATE TABLE game_guild("
              + "id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL, "
              + "master_character_id INTEGER NOT NULL, novice INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE guild_member("
              + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL PRIMARY KEY, "
              + "grade TEXT NOT NULL)");

      st.execute(
          "INSERT INTO game_character VALUES"
              + "(" + MASTER_A + ",'MasterA',NULL),"
              + "(" + MANAGER_A + ",'ManagerA',NULL),"
              + "(" + NORMAL_A + ",'NormalA',''),"
              + "(" + FAKE_MASTER_A + ",'FakeMasterA',NULL),"
              + "(" + DELETED_MASTER_A + ",'DeletedMasterA','2026-12-01T00:00:00Z'),"
              + "(" + MASTER_B + ",'MasterB',NULL),"
              + "(" + OUTSIDER + ",'Outsider',NULL),"
              + "(" + NOVICE_MASTER + ",'NoviceMaster',NULL)");

      st.execute(
          "INSERT INTO game_guild VALUES"
              + "(" + GUILD_A + ",'AlphaGuild'," + MASTER_A + ",0),"
              + "(" + GUILD_B + ",'BetaGuild'," + MASTER_B + ",0),"
              + "(" + GUILD_NOVICE + ",'NoviceGuild'," + NOVICE_MASTER + ",1)");

      st.execute(
          "INSERT INTO guild_member VALUES"
              + "(" + GUILD_A + "," + MASTER_A + ",'MASTER'),"
              + "(" + GUILD_A + "," + MANAGER_A + ",'MANAGER'),"
              + "(" + GUILD_A + "," + NORMAL_A + ",'NORMAL'),"
              + "(" + GUILD_A + "," + FAKE_MASTER_A + ",'MASTER'),"
              + "(" + GUILD_B + "," + MASTER_B + ",'MASTER'),"
              + "(" + GUILD_NOVICE + "," + NOVICE_MASTER + ",'MASTER')");
    }
  }

  private static void testDefaultZeroTrustBaseline(Connection conn) throws Exception {
    // Before guild_management_authority exists, read checks must not create the table.
    assertTrue(
        L005GuildAuthorityGuard.canRecruit(conn, GUILD_A, MASTER_A),
        "Verified master can recruit by default");
    assertTrue(
        L005GuildAuthorityGuard.canRecruit(conn, GUILD_A, MANAGER_A),
        "Manager can recruit by default before revocation");
    assertFalse(
        L005GuildAuthorityGuard.canRecruit(conn, GUILD_A, NORMAL_A),
        "Normal member cannot recruit by default");
    assertFalse(
        L005GuildAuthorityGuard.canRecruit(conn, GUILD_A, OUTSIDER),
        "Non-member cannot recruit");
    assertFalse(
        L005GuildAuthorityGuard.canRecruit(conn, GUILD_A, MASTER_B),
        "Cross-guild master cannot recruit in Guild A");
    assertFalse(
        L005GuildAuthorityGuard.canRecruit(conn, GUILD_A, FAKE_MASTER_A),
        "Stale grade=MASTER mismatching game_guild.master_character_id must be denied");
    assertFalse(
        L005GuildAuthorityGuard.canRecruit(conn, GUILD_NOVICE, NOVICE_MASTER),
        "Novice guild actor must be denied");

    // Skill management defaults: MASTER and MANAGER allowed, NORMAL/outsider/cross-guild denied.
    assertTrue(
        L005GuildAuthorityGuard.canManageSkills(conn, GUILD_A, MASTER_A),
        "Master can manage skills by default");
    assertTrue(
        L005GuildAuthorityGuard.canManageSkills(conn, GUILD_A, MANAGER_A),
        "Manager can manage skills by default");
    assertFalse(
        L005GuildAuthorityGuard.canManageSkills(conn, GUILD_A, NORMAL_A),
        "Normal member cannot manage skills");
    assertFalse(
        L005GuildAuthorityGuard.canManageSkills(conn, GUILD_A, MASTER_B),
        "Cross-guild master cannot manage Guild A skills");

    // High-risk skill reset defaults: MASTER ONLY! Manager denied by default.
    assertTrue(
        L005GuildAuthorityGuard.canResetSkills(conn, GUILD_A, MASTER_A),
        "Master can reset skills by default");
    assertFalse(
        L005GuildAuthorityGuard.canResetSkills(conn, GUILD_A, MANAGER_A),
        "Manager MUST be denied skill reset by default");
    assertFalse(
        L005GuildAuthorityGuard.canResetSkills(conn, GUILD_A, NORMAL_A),
        "Normal member cannot reset skills");
    assertFalse(
        L005GuildAuthorityGuard.canResetSkills(conn, GUILD_A, OUTSIDER),
        "Non-member cannot reset skills");

    assertFalse(
        tableExists(conn, "guild_management_authority"),
        "Read-only checks must never create guild_management_authority table");
  }

  private static void testWhitelistAndHighBitInjectionZeroDbWrites(Connection conn)
      throws Exception {
    List<Long> broadcasts = new ArrayList<>();

    // 1. Unknown keyId = 999 via wire payload
    byte[] unknownKeyWire = encodeAuthorityWire(Map.of(999, L005GuildAuthorityGuard.AUTH_MASK_MASTER));
    var r1 = L005GuildAuthorityGuard.applyAuthorityUpdate(
        conn, GUILD_A, MASTER_A, unknownKeyWire, 1000L, broadcasts::add);
    assertFalse(r1.accepted(), "Unknown keyId=999 must be rejected");

    // 2. Out-of-range high-bit mask = 0xFF00 via wire payload
    byte[] highBitMaskWire = encodeAuthorityWire(Map.of(L005GuildAuthorityGuard.AUTH_KEY_RECRUIT, 0xFF00));
    var r2 = L005GuildAuthorityGuard.applyAuthorityUpdate(
        conn, GUILD_A, MASTER_A, highBitMaskWire, 1000L, broadcasts::add);
    assertFalse(r2.accepted(), "High-bit mask 0xFF00 must be rejected");

    // 3. Bit 0x08 outside 0x01|0x02|0x04
    var r3 = L005GuildAuthorityGuard.applyAuthorityUpdate(
        conn, GUILD_A, MASTER_A, Map.of(L005GuildAuthorityGuard.AUTH_KEY_NOTICE, 0x08),
        1000L, broadcasts::add);
    assertFalse(r3.accepted(), "Out-of-range mask 0x08 must be rejected");

    // 4. Negative mask
    var r4 = L005GuildAuthorityGuard.applyAuthorityUpdate(
        conn, GUILD_A, MASTER_A, Map.of(L005GuildAuthorityGuard.AUTH_KEY_MEMO, -1),
        1000L, broadcasts::add);
    assertFalse(r4.accepted(), "Negative mask must be rejected");

    // 5. Granting NORMAL (0x04) on high-risk KICK
    var r5 = L005GuildAuthorityGuard.applyAuthorityUpdate(
        conn, GUILD_A, MASTER_A,
        Map.of(L005GuildAuthorityGuard.AUTH_KEY_KICK,
            L005GuildAuthorityGuard.AUTH_MASK_MASTER | L005GuildAuthorityGuard.AUTH_MASK_NORMAL),
        1000L, broadcasts::add);
    assertFalse(r5.accepted(), "Granting NORMAL on high-risk KICK must be rejected");

    // 6. Granting NORMAL (0x04) on high-risk SKILL_RESET
    var r6 = L005GuildAuthorityGuard.applyAuthorityUpdate(
        conn, GUILD_A, MASTER_A,
        Map.of(L005GuildAuthorityGuard.AUTH_KEY_SKILL_RESET,
            L005GuildAuthorityGuard.AUTH_MASK_MASTER | L005GuildAuthorityGuard.AUTH_MASK_NORMAL),
        1000L, broadcasts::add);
    assertFalse(r6.accepted(), "Granting NORMAL on high-risk SKILL_RESET must be rejected");

    // 7. Duplicate keyId in wire payload
    PacketWriter dupWriter = new PacketWriter();
    dupWriter.u16(0);
    dupWriter.u16(P12BinaryWireCodec.MAP_TYPE_TAG);
    dupWriter.u32(2L);
    dupWriter.u32(L005GuildAuthorityGuard.AUTH_KEY_RECRUIT);
    dupWriter.u32(L005GuildAuthorityGuard.AUTH_MASK_MASTER);
    dupWriter.u32(L005GuildAuthorityGuard.AUTH_KEY_RECRUIT);
    dupWriter.u32(L005GuildAuthorityGuard.AUTH_MASK_MANAGER);
    var r7 = L005GuildAuthorityGuard.applyAuthorityUpdate(
        conn, GUILD_A, MASTER_A, dupWriter.toByteArray(), 1000L, broadcasts::add);
    assertFalse(r7.accepted(), "Duplicate keyId in 0xCA1A wire must be rejected");

    // Verify ZERO DB writes and ZERO broadcasts across all invalid requests!
    assertFalse(
        tableExists(conn, "guild_management_authority"),
        "Rejected 0xCA1A requests must result in ZERO DB writes");
    assertTrue(broadcasts.isEmpty(), "Rejected 0xCA1A requests must not broadcast");
  }

  private static void testMasterVerificationAndForgeryAttacks(Connection conn) throws Exception {
    List<Long> broadcasts = new ArrayList<>();
    Map<Integer, Integer> validPayload =
        Map.of(L005GuildAuthorityGuard.AUTH_KEY_RECRUIT, L005GuildAuthorityGuard.AUTH_MASK_MASTER);

    // Non-member forgery
    assertFalse(
        L005GuildAuthorityGuard.applyAuthorityUpdate(
                conn, GUILD_A, OUTSIDER, validPayload, 2000L, broadcasts::add)
            .accepted(),
        "Outsider 0xCA1A forgery must be rejected");

    // Normal member forgery
    assertFalse(
        L005GuildAuthorityGuard.applyAuthorityUpdate(
                conn, GUILD_A, NORMAL_A, validPayload, 2000L, broadcasts::add)
            .accepted(),
        "Normal member 0xCA1A forgery must be rejected");

    // Manager forgery
    assertFalse(
        L005GuildAuthorityGuard.applyAuthorityUpdate(
                conn, GUILD_A, MANAGER_A, validPayload, 2000L, broadcasts::add)
            .accepted(),
        "Manager 0xCA1A forgery must be rejected");

    // Fake master (grade='MASTER' in guild_member but master_character_id != actorId)
    assertFalse(
        L005GuildAuthorityGuard.applyAuthorityUpdate(
                conn, GUILD_A, FAKE_MASTER_A, validPayload, 2000L, broadcasts::add)
            .accepted(),
        "Stale/forged grade=MASTER actor must be rejected");

    // Cross-guild master forgery (Master B trying to mutate Guild A)
    assertFalse(
        L005GuildAuthorityGuard.applyAuthorityUpdate(
                conn, GUILD_A, MASTER_B, validPayload, 2000L, broadcasts::add)
            .accepted(),
        "Cross-guild master targeting Guild A must be rejected");

    // Novice guild master rejected
    assertFalse(
        L005GuildAuthorityGuard.applyAuthorityUpdate(
                conn, GUILD_NOVICE, NOVICE_MASTER, validPayload, 2000L, broadcasts::add)
            .accepted(),
        "Novice guild master 0xCA1A must be rejected");

    // Soft-deleted master rejected even if master_character_id points to them
    try (Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO game_guild VALUES(404,'GhostGuild'," + DELETED_MASTER_A + ",0)");
      st.execute(
          "INSERT INTO guild_member VALUES(404," + DELETED_MASTER_A + ",'MASTER')");
    }
    assertFalse(
        L005GuildAuthorityGuard.applyAuthorityUpdate(
                conn, 404L, DELETED_MASTER_A, validPayload, 2000L, broadcasts::add)
            .accepted(),
        "Soft-deleted master must be rejected");

    assertFalse(
        tableExists(conn, "guild_management_authority"),
        "All forged actor attempts must leave ZERO DB writes");
    assertTrue(broadcasts.isEmpty(), "All forged actor attempts must trigger ZERO broadcasts");
  }

  private static void testRevokeRecruitAndSkillManageWithBroadcast(Connection conn)
      throws Exception {
    List<Long> broadcasts = new ArrayList<>();
    Map<Integer, Integer> revokeEntries = new LinkedHashMap<>();
    revokeEntries.put(
        L005GuildAuthorityGuard.AUTH_KEY_RECRUIT, L005GuildAuthorityGuard.AUTH_MASK_MASTER);
    revokeEntries.put(
        L005GuildAuthorityGuard.AUTH_KEY_SKILL_MANAGE, L005GuildAuthorityGuard.AUTH_MASK_MASTER);
    byte[] wire = encodeAuthorityWire(revokeEntries);

    var updated = L005GuildAuthorityGuard.applyAuthorityUpdate(
        conn, GUILD_A, MASTER_A, wire, 3000L, broadcasts::add);
    assertTrue(updated.accepted(), "Valid master 0xCA1A update must succeed");
    assertTrue(updated.guildOid() == GUILD_A, "Returned guildOid must match Guild A");
    assertTrue(
        broadcasts.equals(List.of(GUILD_A)),
        "Valid 0xCA1A update must invoke online broadcast hook once for Guild A");

    // Revoked manager is 100% denied on recruit, skill manage, and skill reset.
    assertFalse(
        L005GuildAuthorityGuard.canRecruit(conn, GUILD_A, MANAGER_A),
        "Revoked manager must be denied recruit (invite & applicant list)");
    assertFalse(
        L005GuildAuthorityGuard.canManageSkills(conn, GUILD_A, MANAGER_A),
        "Revoked manager must be denied skill manage (0x3C2D/0x3D31/0x5CBC)");
    assertFalse(
        L005GuildAuthorityGuard.canResetSkills(conn, GUILD_A, MANAGER_A),
        "Revoked manager must remain denied on skill reset (0x78E9)");

    // Master still retains all permissions.
    assertTrue(
        L005GuildAuthorityGuard.canRecruit(conn, GUILD_A, MASTER_A),
        "Master retains recruit permission");
    assertTrue(
        L005GuildAuthorityGuard.canManageSkills(conn, GUILD_A, MASTER_A),
        "Master retains skill manage permission");
    assertTrue(
        L005GuildAuthorityGuard.canResetSkills(conn, GUILD_A, MASTER_A),
        "Master retains skill reset permission");
  }

  private static void testExplicitSkillResetGrantAndHighRiskDefenseInDepth(Connection conn)
      throws Exception {
    List<Long> broadcasts = new ArrayList<>();
    Map<Integer, Integer> grantSkillReset =
        Map.of(
            L005GuildAuthorityGuard.AUTH_KEY_SKILL_RESET,
            L005GuildAuthorityGuard.AUTH_MASK_MASTER | L005GuildAuthorityGuard.AUTH_MASK_MANAGER);

    var granted = L005GuildAuthorityGuard.applyAuthorityUpdate(
        conn, GUILD_A, MASTER_A, grantSkillReset, 4000L, broadcasts::add);
    assertTrue(granted.accepted(), "Master explicitly granting SKILL_RESET to MANAGER must succeed");
    assertTrue(
        L005GuildAuthorityGuard.canResetSkills(conn, GUILD_A, MANAGER_A),
        "Manager with explicit SKILL_RESET grant can reset skills");
    assertFalse(
        L005GuildAuthorityGuard.canResetSkills(conn, GUILD_A, NORMAL_A),
        "Normal member still denied SKILL_RESET");

    // Defense-in-depth: even if DB row were manually tampered with NORMAL bit on KICK/SKILL_RESET,
    // read evaluation MUST still deny NORMAL.
    try (Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR REPLACE INTO guild_management_authority VALUES("
              + GUILD_A + ",'KICK',7,4500),"
              + "(" + GUILD_A + ",'SKILL_RESET',7,4500)");
    }
    assertFalse(
        L005GuildAuthorityGuard.hasAuthority(conn, GUILD_A, NORMAL_A, "KICK", true),
        "Defense-in-depth: tampered DB row must never allow NORMAL to KICK");
    assertFalse(
        L005GuildAuthorityGuard.canResetSkills(conn, GUILD_A, NORMAL_A),
        "Defense-in-depth: tampered DB row must never allow NORMAL to SKILL_RESET");
  }

  private static void testCleanupDissolvedGuildAuthorityIsolation(Connection conn)
      throws Exception {
    // Seed authority rows for Guild B as well to verify cleanup isolation.
    var guildBUpdate = L005GuildAuthorityGuard.applyAuthorityUpdate(
        conn, GUILD_B, MASTER_B,
        Map.of(L005GuildAuthorityGuard.AUTH_KEY_NOTICE, L005GuildAuthorityGuard.AUTH_MASK_MASTER),
        5000L, null);
    assertTrue(guildBUpdate.accepted(), "Guild B authority setup must succeed");

    int countABefore = countAuthorityRows(conn, GUILD_A);
    int countBBefore = countAuthorityRows(conn, GUILD_B);
    assertTrue(countABefore >= 3, "Guild A should have persisted authority rows before cleanup");
    assertTrue(countBBefore == 1, "Guild B should have 1 persisted authority row before cleanup");

    int deleted = L005GuildAuthorityGuard.cleanupDissolvedGuildAuthority(conn, GUILD_A);
    assertTrue(deleted == countABefore, "Cleanup must delete all Guild A authority rows");
    assertTrue(countAuthorityRows(conn, GUILD_A) == 0, "Guild A must have 0 authority rows after cleanup");
    assertTrue(countAuthorityRows(conn, GUILD_B) == 1, "Guild B authority rows must remain untouched");
  }

  private static byte[] encodeAuthorityWire(Map<Integer, Integer> entries) {
    PacketWriter writer = new PacketWriter();
    writer.u16(0);
    writer.u16(P12BinaryWireCodec.MAP_TYPE_TAG);
    writer.u32(entries.size());
    for (Map.Entry<Integer, Integer> entry : entries.entrySet()) {
      writer.u32(entry.getKey());
      writer.u32(entry.getValue());
    }
    return writer.toByteArray();
  }

  private static boolean tableExists(Connection conn, String tableName) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int countAuthorityRows(Connection conn, long guildOid) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COUNT(*) FROM guild_management_authority WHERE guild_id=?")) {
      ps.setLong(1, guildOid);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void assertTrue(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void assertFalse(boolean condition, String message) {
    assertTrue(!condition, message);
  }
}
