// 【模块职责】验证 L072 公会权限守卫接线后的生产热路径闭环：事务内招募校验、权限掩码约束、7键合并矩阵与全子系统统一 RBAC。
// 【上游入口与下游输出】在独占临时 SQLite 中驱动 GuildDao、GuildInvitations、GuildExpeditionService、GuildCompetitionService 与 SoloGuildProgress。
// 【线程模型与不变量】主线程顺序驱动并在结束时清理临时目录；严禁触碰任何真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更公会权限掩码、邀请事务或攻城/远征/Boss/竞赛/技能权限后运行本测试。
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.GuildExpeditionService;

public final class L072GuildAuthorityHotPathRegression {
  private L072GuildAuthorityHotPathRegression() {}

  public static void main(String[] args) throws Exception {
    verifyMaskValidationContract();
    Path dir = Files.createTempDirectory("l072-guild-hotpath-");
    try {
      verifyUpdateAuthAndPartialMerge(dir);
      verifyInviteToctouAndDeclineSemantics(dir);
      verifyUnifiedSubsystemRbacAndLegacyBit4Defense(dir);
    } finally {
      deleteTree(dir);
    }
    System.out.println("PASS L072GuildAuthorityHotPathRegression: all production hot-path RBAC assertions verified.");
  }

  private static void verifyMaskValidationContract() {
    check(GuildExpeditionService.isValidAuthorityMask(GuildExpeditionService.AUTH_MASK_MASTER),
        "mask=1 (MASTER) must be valid");
    check(GuildExpeditionService.isValidAuthorityMask(
        GuildExpeditionService.AUTH_MASK_MASTER | GuildExpeditionService.AUTH_MASK_MANAGER),
        "mask=3 (MASTER|MANAGER) must be valid");
    int[] rejected = {0, 2, 4, 5, 6, 7, -1, 8, 16, Integer.MIN_VALUE, Integer.MAX_VALUE};
    for (int mask : rejected) {
      check(!GuildExpeditionService.isValidAuthorityMask(mask),
          "mask=" + mask + " must be rejected by isValidAuthorityMask");
    }
  }

  private static void verifyUpdateAuthAndPartialMerge(Path dir) throws Exception {
    try (Database db = new Database(dir.resolve("update-auth.db").toString())) {
      seedWorld(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // Reject bit 4 (4..7), mask=0, and mask=2 (missing MASTER bit) across all 7 keys
      int[] badMasks = {0, 2, 4, 5, 6, 7, -1, 8};
      for (int key = 1; key <= 7; key++) {
        for (int mask : badMasks) {
          byte[] body = new PacketWriter().u32(1).u32(key).u32(mask).toByteArray();
          Map<String, Object> ov = new LinkedHashMap<>();
          GuildExpeditionService.handlePacket(dao, 101, null,
              new Packet(GuildExpeditionService.OP_GUILD_UPDATE_AUTH, body), ov);
          check(Integer.valueOf(1).equals(ov.get("Result")),
              "OP_GUILD_UPDATE_AUTH must reject key=" + key + " mask=" + mask);
        }
      }
      check(count(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='guild_management_authority'") == 0,
          "rejected OP_GUILD_UPDATE_AUTH must not create or mutate authority table");

      // Partial update of 1 key (SIEGE -> MASTER only) must return all 7 merged keys
      Map<String, Object> okOv = new LinkedHashMap<>();
      byte[] partialBody = GuildExpeditionService.encodeUpdateAuthorityRequest(
          Map.of(GuildExpeditionService.AUTH_KEY_SIEGE, GuildExpeditionService.AUTH_MASK_MASTER));
      GuildExpeditionService.handlePacket(dao, 101, null,
          new Packet(GuildExpeditionService.OP_GUILD_UPDATE_AUTH, partialBody), okOv);
      check(Integer.valueOf(0).equals(okOv.get("Result")), "valid partial update succeeds");

      P12BinaryWireCodec.ContainerPayload payload =
          (P12BinaryWireCodec.ContainerPayload) okOv.get("ManagementAuthorityList");
      check(payload != null && payload.mapEntries().size() == 7,
          "partial 1-key update reply must contain all 7 merged keys");
      Map<Integer, Integer> replyMap = decodePayloadMap(payload);
      assertMergedPartialMatrix(replyMap, GuildExpeditionService.AUTH_KEY_SIEGE, 1);

      List<Map<String, Object>> wire = GuildExpeditionService.readGuildManagementAuthorityWire(db, 10L);
      check(wire.size() == 7, "readGuildManagementAuthorityWire must return all 7 merged keys");
      Map<Integer, Integer> wireMap = new LinkedHashMap<>();
      for (Map<String, Object> item : wire) {
        wireMap.put(((Number) item.get("Key")).intValue(), ((Number) item.get("Value")).intValue());
      }
      assertMergedPartialMatrix(wireMap, GuildExpeditionService.AUTH_KEY_SIEGE, 1);
    }
  }

  private static void verifyInviteToctouAndDeclineSemantics(Path dir) throws Exception {
    try (Database db = new Database(dir.resolve("invite-toctou.db").toString())) {
      seedWorld(db);
      GuildDao guildDao = new GuildDao(db);
      P12WaveStateDao p12Dao = new P12WaveStateDao(db);

      // Default matrix allows MANAGER to invite
      GuildDao.Change firstInvite = guildDao.invite(102L, "AlphaGuild", "ManagerChar", "InviteeA");
      check(firstInvite.result() == 0 && firstInvite.changed(), "MANAGER invite succeeds by default");

      // Revoke RECRUIT from MANAGER
      updateAuthOk(p12Dao, 101,
          Map.of(GuildExpeditionService.AUTH_KEY_RECRUIT, GuildExpeditionService.AUTH_MASK_MASTER));

      // Revoked MANAGER cannot send new invitations
      GuildDao.Change blockedInvite = guildDao.invite(102L, "AlphaGuild", "ManagerChar", "InviteeB");
      check(blockedInvite.result() == 5 && !blockedInvite.changed(),
          "revoked MANAGER invite rejected inside write transaction");

      // Forged acceptInvite with wrong inviter name must NOT delete existing invitation
      GuildDao.Change forged = guildDao.acceptInvite(
          104L, "AlphaGuild", 10L, "WrongInviter", 102L, "InviteeA", true);
      check(forged.result() == 5 && !forged.changed(), "forged acceptInvite rejected");
      check(count(db, "SELECT count(*) FROM guild_invitation WHERE guild_id=10 AND character_id=104") == 1,
          "forged acceptInvite must not delete invitation");

      // Invitee declining (enabled=false) while inviter is still a guild member succeeds with result=8
      GuildDao.Change declined = guildDao.acceptInvite(
          104L, "AlphaGuild", 10L, "ManagerChar", 102L, "InviteeA", false);
      check(declined.result() == 8 && declined.changed(),
          "declining invite after inviter RECRUIT revocation returns result=8");
      check(count(db, "SELECT count(*) FROM guild_invitation WHERE guild_id=10 AND character_id=104") == 0,
          "declined invite removed");

      // Re-grant RECRUIT, invite again, then revoke RECRUIT before invitee accepts
      updateAuthOk(p12Dao, 101, Map.of(
          GuildExpeditionService.AUTH_KEY_RECRUIT,
          GuildExpeditionService.AUTH_MASK_MASTER | GuildExpeditionService.AUTH_MASK_MANAGER));
      check(guildDao.invite(102L, "AlphaGuild", "ManagerChar", "InviteeA").result() == 0,
          "re-granted MANAGER can invite");
      updateAuthOk(p12Dao, 101,
          Map.of(GuildExpeditionService.AUTH_KEY_RECRUIT, GuildExpeditionService.AUTH_MASK_MASTER));

      // Accepting (enabled=true) after inviter lost RECRUIT is rejected and cleans up invitation
      GuildDao.Change revokedAccept = guildDao.acceptInvite(
          104L, "AlphaGuild", 10L, "ManagerChar", 102L, "InviteeA", true);
      check(revokedAccept.result() == 5 && !revokedAccept.changed(),
          "acceptInvite rejects when inviter lost RECRUIT");
      check(count(db, "SELECT count(*) FROM guild_invitation WHERE guild_id=10 AND character_id=104") == 0,
          "revoked accept cleans up stale invitation");

      // Dirty legacy DB row with AUTH_MASK_NORMAL (4) still cannot let NORMAL invite
      exec(db, "INSERT OR REPLACE INTO guild_management_authority VALUES(10,'RECRUIT',5,1)");
      GuildDao.Change normalInvite = guildDao.invite(103L, "AlphaGuild", "NormalChar", "InviteeB");
      check(normalInvite.result() == 5 && !normalInvite.changed(),
          "NORMAL cannot invite even with legacy bit 4 row");
    }
  }

  private static void verifyUnifiedSubsystemRbacAndLegacyBit4Defense(Path dir) throws Exception {
    try (Database db = new Database(dir.resolve("unified-rbac.db").toString())) {
      seedWorld(db);
      P12WaveStateDao p12Dao = new P12WaveStateDao(db);

      // Revoke SIEGE from MANAGER
      updateAuthOk(p12Dao, 101,
          Map.of(GuildExpeditionService.AUTH_KEY_SIEGE, GuildExpeditionService.AUTH_MASK_MASTER));

      // 1. Siege bid denied for MANAGER
      Map<String, Object> siegeOv = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(p12Dao, 102, null,
          new Packet(GuildExpeditionService.OP_GUILD_BID_SIEGE,
              new PacketWriter().u32(101).u32(500).toByteArray()),
          siegeOv);
      check(!Integer.valueOf(0).equals(siegeOv.get("Result")), "revoked MANAGER denied on siege bid");

      // 2. Expedition settlement denied for MANAGER
      long runId = GuildExpeditionService.startExpedition(p12Dao, 10, "AlphaGuild", 7001, 100L);
      GuildExpeditionService.recordBossDamage(p12Dao, runId, 103, "NormalChar", 100L);
      var settleMgr = GuildExpeditionService.settleExpeditionByOfficer(p12Dao, runId, 50L, 102);
      check(settleMgr.resultCode() == GuildExpeditionService.RESULT_PERMISSION_DENIED,
          "revoked MANAGER denied on expedition settle");

      // 3. Boss summon denied for MANAGER
      Map<String, Object> bossOv = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(p12Dao, 102, null,
          new Packet(GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]), bossOv);
      check(Integer.valueOf(5).equals(bossOv.get("Result")), "revoked MANAGER denied on boss summon");

      // 4. Competition apply denied for MANAGER
      Map<String, Object> compOv = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(p12Dao, 102, null,
          new Packet(GuildExpeditionService.OP_GUILD_COMP_APPLY, new byte[0]), compOv);
      check(Integer.valueOf(3).equals(compOv.get("Result")),
          "revoked MANAGER denied on competition apply");

      // 5. Dirty legacy DB bit 4 rows must NOT grant NORMAL authority on any subsystem
      exec(db, "INSERT OR REPLACE INTO guild_management_authority VALUES"
          + "(10,'SIEGE',5,1),(10,'PROMOTION',5,1),(10,'DISTRIBUTE_DIA',5,1)");
      Map<String, Object> normSiege = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(p12Dao, 103, null,
          new Packet(GuildExpeditionService.OP_GUILD_BID_SIEGE,
              new PacketWriter().u32(101).u32(500).toByteArray()),
          normSiege);
      check(!Integer.valueOf(0).equals(normSiege.get("Result")), "NORMAL denied on siege bid with bit4");

      var settleNorm = GuildExpeditionService.settleExpeditionByOfficer(p12Dao, runId, 50L, 103);
      check(settleNorm.resultCode() == GuildExpeditionService.RESULT_PERMISSION_DENIED,
          "NORMAL denied on expedition settle with bit4");

      Map<String, Object> normBoss = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(p12Dao, 103, null,
          new Packet(GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]), normBoss);
      check(Integer.valueOf(5).equals(normBoss.get("Result")), "NORMAL denied on boss summon with bit4");

      Map<String, Object> normComp = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(p12Dao, 103, null,
          new Packet(GuildExpeditionService.OP_GUILD_COMP_APPLY, new byte[0]), normComp);
      check(Integer.valueOf(3).equals(normComp.get("Result")),
          "NORMAL denied on competition apply with bit4");

      try (Connection conn = db.open()) {
        check(GuildDao.loadOfficerGuild(conn, 103L, "AlphaGuild") == null,
            "NORMAL denied on loadOfficerGuild with bit4");
        var mgrReset = SoloGuildProgress.resetGuildSkills(conn, 102L, "AlphaGuild", 1000L);
        check(mgrReset.result() == 1, "MANAGER denied on resetGuildSkills (MASTER-only)");
        var masterReset = SoloGuildProgress.resetGuildSkills(conn, 101L, "AlphaGuild", 1000L);
        check(masterReset.result() == 0, "MASTER allowed on resetGuildSkills");
      }
    }
  }

  private static void assertMergedPartialMatrix(
      Map<Integer, Integer> actual, int updatedKey, int updatedMask) {
    Map<Integer, Integer> expected = GuildExpeditionService.defaultAuthorityMatrix();
    expected.put(updatedKey, updatedMask);
    check(actual.equals(expected), "merged matrix mismatch: expected=" + expected + ", actual=" + actual);
  }

  private static Map<Integer, Integer> decodePayloadMap(P12BinaryWireCodec.ContainerPayload payload) {
    Map<Integer, Integer> map = new LinkedHashMap<>();
    for (Map.Entry<byte[], byte[]> entry : payload.mapEntries()) {
      map.put(leInt(entry.getKey()), leInt(entry.getValue()));
    }
    return map;
  }

  private static int leInt(byte[] b) {
    return (b[0] & 0xFF) | ((b[1] & 0xFF) << 8) | ((b[2] & 0xFF) << 16) | ((b[3] & 0xFF) << 24);
  }

  private static void updateAuthOk(P12WaveStateDao dao, int masterId, Map<Integer, Integer> updates) {
    Map<String, Object> ov = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, masterId, null,
        new Packet(GuildExpeditionService.OP_GUILD_UPDATE_AUTH,
            GuildExpeditionService.encodeUpdateAuthorityRequest(updates)),
        ov);
    check(Integer.valueOf(0).equals(ov.get("Result")), "MASTER authority update must succeed");
  }

  private static void seedWorld(Database db) throws Exception {
    db.applySchema();
    for (String sql : List.of(
        "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY,guild_id,promotion,"
            + "master_character_id,level,capacity,novice,hidden,notice_title,notice_content,"
            + "notice_writer,notice_time)",
        "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER,"
            + "grade TEXT,title TEXT NOT NULL DEFAULT '',memo TEXT NOT NULL DEFAULT '',"
            + "joined_at INTEGER NOT NULL DEFAULT 0,contribution INTEGER NOT NULL DEFAULT 0,"
            + "coin INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER,character_id INTEGER,"
            + "memo TEXT,created_at INTEGER,PRIMARY KEY(guild_id,character_id))",
        "CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER,character_id INTEGER,"
            + "inviter_id INTEGER,created_at INTEGER,PRIMARY KEY(guild_id,character_id))",
        "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT,source TEXT)",
        "CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER,player_serial INTEGER)",
        "CREATE TABLE IF NOT EXISTS guild_skill_state(guild_id INTEGER NOT NULL,"
            + "skill_id TEXT NOT NULL,level INTEGER NOT NULL,sp_cost INTEGER NOT NULL,"
            + "expiration_time_ms INTEGER NOT NULL,buff_active INTEGER NOT NULL,"
            + "updated_at INTEGER NOT NULL,PRIMARY KEY(guild_id,skill_id))",
        "INSERT INTO account(id,login,password_hash) VALUES(1,'l072-acc','x')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES"
            + "(101,1,0,'MasterChar',1,70,0,500000),"
            + "(102,1,1,'ManagerChar',1,70,0,500000),"
            + "(103,1,2,'NormalChar',1,70,0,500000),"
            + "(104,1,3,'InviteeA',1,70,0,500000),"
            + "(105,1,4,'InviteeB',1,70,0,500000)",
        "INSERT INTO game_guild VALUES(10,'AlphaGuild','Promo',101,5,20,0,0,'','','MasterChar',0)",
        "INSERT INTO guild_member VALUES"
            + "(101,10,'MASTER','','',0,0,0),"
            + "(102,10,'MANAGER','','',0,0,0),"
            + "(103,10,'NORMAL','','',0,0,0)",
        "INSERT INTO guild_rule VALUES"
            + "('GuildCompetitionMinLevel','1','test'),"
            + "('GuildCompetitionMinMembers','1','test')")) {
      exec(db, sql);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long count(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
