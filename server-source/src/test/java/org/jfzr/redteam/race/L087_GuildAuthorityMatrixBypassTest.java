// 【模块职责】实弹复现公会权限矩阵 6 处旁路基线并验证 L087_GuildAuthorityGuard 防线与并发撤销一致性。
// 【上游入口与下游输出】独立 JDK 21 测试入口，在临时 SQLite 库中同时校验存量接口与防线胶囊，不触碰真实存档。
// 【线程模型与不变量】主线程顺序跑完 4 组功能回归后，起多线程在 WAL+WriteTxn 下压测并发撤销与复核快照一致性。
// 【安全修改指南】执行前先跑 server-source/build.py，再用 JDK 21 javac/java 运行本类并核对退出码为 0。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.redteam.guards.L087_GuildAuthorityGuard;

public final class L087_GuildAuthorityMatrixBypassTest {
  private static final long GUILD_OID = 101L;
  private static final String GUILD_ID = "L087Guild";
  private static final long MASTER_ID = 1001L;
  private static final long MANAGER_ID = 1002L;
  private static final long NORMAL_ID = 1003L;
  private static final long INVITEE_OLD_ID = 1004L;
  private static final long INVITEE_NEW_ID = 1005L;
  private static final long APPLICANT_ID = 1006L;
  private static final long DELETED_MANAGER_ID = 1007L;

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l087-guild-auth-");
    try {
      verifyFallbackAndGradeContracts(tempDir.resolve("fallback.db"));
      verifyRecruitBypassAndGuard(tempDir.resolve("recruit.db"));
      verifyExpeditionDistributeDiaBypassAndGuard(tempDir.resolve("expedition.db"));
      verifyBossSummonAndOfficerSkillBypassAndGuard(tempDir.resolve("boss-skill.db"));
      verifyConcurrentRevocationConsistency(tempDir.resolve("concurrent.db"));
      System.out.println("[PASS] L087_GuildAuthorityMatrixBypassTest 全部 5 组基线复现与防线回归通过");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyFallbackAndGradeContracts(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initBaseGuildSchema(db, false);
      try (Connection conn = db.open()) {
        assertTrue(L087_GuildAuthorityGuard.canInvite(conn, GUILD_OID, MASTER_ID), "无表时会长招人放行");
        assertTrue(L087_GuildAuthorityGuard.canInvite(conn, GUILD_OID, MANAGER_ID), "无表时副会长默认招人放行");
        assertFalse(L087_GuildAuthorityGuard.canInvite(conn, GUILD_OID, NORMAL_ID), "无表时普通成员招人拒绝");
        assertFalse(L087_GuildAuthorityGuard.canSettleExpedition(conn, GUILD_OID, MANAGER_ID), "无表时副会长默认发钻拒绝");
        assertTrue(L087_GuildAuthorityGuard.canSettleExpedition(conn, GUILD_OID, MASTER_ID), "无表时会长发钻恒放行");
        assertFalse(L087_GuildAuthorityGuard.canInvite(conn, GUILD_OID, DELETED_MANAGER_ID), "软删除副会长必须被拒绝");
      }
      ensureAuthorityTable(db);
      upsertAuthority(db, GUILD_OID, L087_GuildAuthorityGuard.KEY_RECRUIT, L087_GuildAuthorityGuard.BIT_NORMAL);
      try (Connection conn = db.open()) {
        assertTrue(L087_GuildAuthorityGuard.canInvite(conn, GUILD_OID, NORMAL_ID), "显式授位 NORMAL=4 后普通成员放行");
        assertFalse(L087_GuildAuthorityGuard.canInvite(conn, GUILD_OID, MANAGER_ID), "仅授位 NORMAL=4 时副会长拒绝");
        assertTrue(L087_GuildAuthorityGuard.canInvite(conn, GUILD_OID, MASTER_ID), "仅授位 NORMAL=4 时会长仍恒放行");
      }
    }
    System.out.println("[OK] 场景0: 无表回退、活体校验、位掩码(MANAGER=2/NORMAL=4)与 MASTER 恒放行验证通过");
  }

  private static void verifyRecruitBypassAndGuard(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initBaseGuildSchema(db, true);
      GuildDao guildDao = new GuildDao(db);
      try (Connection conn = db.open()) {
        assertTrue(L087_GuildAuthorityGuard.canInvite(conn, GUILD_OID, MANAGER_ID), "撤销前副会长允许邀请");
        assertTrue(L087_GuildAuthorityGuard.canAcceptInviteFrom(conn, GUILD_OID, MANAGER_ID), "撤销前旧邀请复核允许");
        assertTrue(L087_GuildAuthorityGuard.canViewApplicants(conn, GUILD_OID, MANAGER_ID), "撤销前副会长允许查申请表");
      }
      GuildDao.Change oldInvite = guildDao.invite(MANAGER_ID, GUILD_ID, "ManagerRole", "InviteeOld");
      assertTrue(oldInvite.result() == 0 && oldInvite.changed(), "撤销前副会长成功发出旧邀请");

      upsertAuthority(db, GUILD_OID, L087_GuildAuthorityGuard.KEY_RECRUIT, L087_GuildAuthorityGuard.BIT_MASTER);

      GuildDao.Change baselineInvite = guildDao.invite(MANAGER_ID, GUILD_ID, "ManagerRole", "InviteeNew");
      assertTrue(baselineInvite.result() == 0 && baselineInvite.changed(),
          "基线复现[入口1]: 存量 GuildDao.invite 绕过 RECRUIT 放行已失权副会长");
      GuildDao.Change baselineAccept = guildDao.acceptInvite(
          INVITEE_NEW_ID, GUILD_ID, GUILD_OID, "ManagerRole", MANAGER_ID, "InviteeNew", true);
      assertTrue(baselineAccept.result() == 0 && baselineAccept.changed(),
          "基线复现[入口2]: 存量 GuildDao.acceptInvite 绕过 RECRUIT 允许完成入团");
      boolean baselineCanReadApplicants = guildDao.members(GUILD_OID).stream()
          .anyMatch(m -> m.character() == MANAGER_ID && List.of("MASTER", "MANAGER").contains(m.grade()));
      assertTrue(baselineCanReadApplicants && !guildDao.applicants(GUILD_OID).isEmpty(),
          "基线复现[入口3]: 存量 GuildApplications.applicants 硬编码放行已失权副会长");

      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        assertFalse(L087_GuildAuthorityGuard.canInvite(conn, GUILD_OID, MANAGER_ID), "防线[入口1]拒绝失权副会长邀请");
        assertFalse(L087_GuildAuthorityGuard.canAcceptInviteFrom(conn, GUILD_OID, MANAGER_ID), "防线[入口2]拒绝失权邀请人");
        assertFalse(L087_GuildAuthorityGuard.verifyInviterOrRevoke(conn, GUILD_OID, MANAGER_ID, INVITEE_OLD_ID),
            "防线[入口2]事务内复核旧邀请拒绝并清理");
        assertFalse(L087_GuildAuthorityGuard.canViewApplicants(conn, GUILD_OID, MANAGER_ID), "防线[入口3]拒绝失权副会长查申请表");
        assertTrue(L087_GuildAuthorityGuard.canInvite(conn, GUILD_OID, MASTER_ID), "会长招人不受误拦");
        assertTrue(L087_GuildAuthorityGuard.canViewApplicants(conn, GUILD_OID, MASTER_ID), "会长查申请表不受误拦");
        tx.commit();
      }
      assertFalse(L087_GuildAuthorityGuard.canViewApplicants(db, GUILD_OID, MANAGER_ID), "Database 重载拒绝失权副会长");
      assertTrue(L087_GuildAuthorityGuard.canViewApplicants(db, GUILD_OID, MASTER_ID), "Database 重载放行会长");
      assertTrue(countInvitations(db, GUILD_OID, INVITEE_OLD_ID) == 0, "旧邀请失效记录已被事务清理");
    }
    System.out.println("[OK] 场景1: RECRUIT 撤销后 3 处招人旁路基线复现 + 防线 100% 拒绝与旧邀请清理通过");
  }

  private static void verifyExpeditionDistributeDiaBypassAndGuard(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initBaseGuildSchema(db, true);
      P12WaveStateDao waveDao = new P12WaveStateDao(db);
      long runId = seedDefeatedExpeditionRun(db);

      try (Connection conn = db.open()) {
        assertFalse(L087_GuildAuthorityGuard.canSettleExpedition(conn, GUILD_OID, MANAGER_ID),
            "默认配置下防线[入口4]拒绝未授权副会长结算发钻");
        assertTrue(L087_GuildAuthorityGuard.canSettleExpedition(conn, GUILD_OID, MASTER_ID),
            "默认配置下会长结算发钻放行");
        assertThrowsRejection(() -> L087_GuildAuthorityGuard.requireExpeditionSettlementAuthority(
            conn, (int) GUILD_OID, (int) MANAGER_ID), "防线[入口4]抛出 BusinessRejectionException");
      }
      assertTrue(readExpeditionSettledFlag(db, runId) == 0, "防线拒绝后远征保持 settled=0");

      GuildExpeditionService.DiamondSplitResult baselineSplit =
          GuildExpeditionService.settleAndDistributeDiamonds(waveDao, runId, 1000L, (int) MANAGER_ID);
      assertTrue(baselineSplit.diamondPool() == 1000L && readExpeditionSettledFlag(db, runId) == 1,
          "基线复现[入口4]: 存量 settleAndDistributeDiamonds 绕过 DISTRIBUTE_DIA 放行未授权副会长");

      upsertAuthority(db, GUILD_OID, L087_GuildAuthorityGuard.KEY_DISTRIBUTE_DIA,
          L087_GuildAuthorityGuard.BIT_MASTER | L087_GuildAuthorityGuard.BIT_MANAGER);
      try (Connection conn = db.open()) {
        assertTrue(L087_GuildAuthorityGuard.canSettleExpedition(conn, GUILD_OID, MANAGER_ID),
            "会长显式授予 DISTRIBUTE_DIA 后防线立即放行副会长");
        L087_GuildAuthorityGuard.requireExpeditionSettlementAuthority(conn, (int) GUILD_OID, (int) MANAGER_ID);
      }
      upsertAuthority(db, GUILD_OID, L087_GuildAuthorityGuard.KEY_DISTRIBUTE_DIA,
          L087_GuildAuthorityGuard.BIT_MASTER);
      try (Connection conn = db.open()) {
        assertFalse(L087_GuildAuthorityGuard.canSettleExpedition(conn, GUILD_OID, MANAGER_ID),
            "再次撤销 DISTRIBUTE_DIA 后防线重新拒绝副会长");
        assertTrue(L087_GuildAuthorityGuard.canSettleExpedition(conn, GUILD_OID, MASTER_ID),
            "会长始终拥有 DISTRIBUTE_DIA 权限");
      }
    }
    System.out.println("[OK] 场景2: 远征结算 DISTRIBUTE_DIA 旁路基线复现 + 默认拒绝/显式授权放行/撤销再拦截通过");
  }

  private static void verifyBossSummonAndOfficerSkillBypassAndGuard(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initBaseGuildSchema(db, true);
      P12WaveStateDao waveDao = new P12WaveStateDao(db);
      upsertAuthority(db, GUILD_OID, L087_GuildAuthorityGuard.KEY_SUMMON_BOSS, L087_GuildAuthorityGuard.BIT_MASTER);
      upsertAuthority(db, GUILD_OID, L087_GuildAuthorityGuard.KEY_GUILD_SKILL, L087_GuildAuthorityGuard.BIT_MASTER);

      Map<String, Object> overrides = new HashMap<>();
      GuildExpeditionService.handlePacket(
          waveDao, (int) MANAGER_ID, null,
          new Packet(GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]), overrides);
      assertTrue(Integer.valueOf(0).equals(overrides.get("Result")),
          "基线复现[入口5]: 存量 handleSummonGuildBoss 绕过权限矩阵放行失权副会长");

      try (Connection conn = db.open()) {
        GuildDao.ensureLifecycleSchema(conn);
        GuildDao.ActorGuild baselineOfficer = GuildDao.loadOfficerGuild(conn, MANAGER_ID, GUILD_ID);
        assertTrue(baselineOfficer != null, "基线复现[入口6]: 存量 GuildDao.loadOfficerGuild 绕过权限矩阵");
        GuildDao.SkillLifecycleResult baselineSkill =
            SoloGuildProgress.resetGuildSkills(conn, MANAGER_ID, GUILD_ID, System.currentTimeMillis());
        assertTrue(baselineSkill.result() == 0, "基线复现[入口6]: SoloGuildProgress 复用 loadOfficerGuild 放行失权副会长");

        assertFalse(L087_GuildAuthorityGuard.canSummonGuildBoss(conn, GUILD_OID, MANAGER_ID),
            "防线[入口5]拒绝失权副会长召唤 Boss");
        assertTrue(L087_GuildAuthorityGuard.canSummonGuildBoss(conn, GUILD_OID, MASTER_ID),
            "防线[入口5]放行会长召唤 Boss");
        assertTrue(L087_GuildAuthorityGuard.loadAuthorizedOfficerGuild(
            conn, MANAGER_ID, GUILD_ID, L087_GuildAuthorityGuard.KEY_GUILD_SKILL, true) == null,
            "防线[入口6]拒绝失权副会长加载官员公会上下文");
        assertTrue(L087_GuildAuthorityGuard.loadAuthorizedOfficerGuild(
            conn, MASTER_ID, GUILD_ID, L087_GuildAuthorityGuard.KEY_GUILD_SKILL, true) != null,
            "防线[入口6]放行会长加载官员公会上下文");
      }
    }
    System.out.println("[OK] 场景3: 公会 Boss 召唤与通用官员技能管理旁路基线复现 + 防线 100% 拒绝通过");
  }

  private static void verifyConcurrentRevocationConsistency(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initBaseGuildSchema(db, true);
      upsertAuthority(db, GUILD_OID, L087_GuildAuthorityGuard.KEY_RECRUIT,
          L087_GuildAuthorityGuard.BIT_MASTER | L087_GuildAuthorityGuard.BIT_MANAGER);
      upsertAuthority(db, GUILD_OID, L087_GuildAuthorityGuard.KEY_DISTRIBUTE_DIA,
          L087_GuildAuthorityGuard.BIT_MASTER | L087_GuildAuthorityGuard.BIT_MANAGER);

      AtomicBoolean revokedCommitted = new AtomicBoolean(false);
      AtomicInteger postCommitAllowed = new AtomicInteger(0);
      AtomicInteger inconsistentSnapshot = new AtomicInteger(0);
      CountDownLatch startGate = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(5);
      try {
        List<Future<?>> workers = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
          workers.add(pool.submit(() -> runConcurrentChecker(
              db, startGate, revokedCommitted, postCommitAllowed, inconsistentSnapshot)));
        }
        Future<?> revoker = pool.submit(() -> runConcurrentRevoker(db, startGate, revokedCommitted));
        startGate.countDown();
        revoker.get(15, TimeUnit.SECONDS);
        for (Future<?> worker : workers) {
          worker.get(15, TimeUnit.SECONDS);
        }
      } finally {
        pool.shutdownNow();
      }
      assertTrue(revokedCommitted.get(), "并发撤销事务已提交");
      assertTrue(inconsistentSnapshot.get() == 0, "单事务内 RECRUIT 与 DISTRIBUTE_DIA 权限快照严格一致");
      assertTrue(postCommitAllowed.get() == 0, "撤销提交后全部并发操作复核 100% 拒绝");
    }
    System.out.println("[OK] 场景4: 并发撤销权限与事务复核一致性验证通过（0 脏读、提交后 100% 拒绝）");
  }

  private static void runConcurrentRevoker(
      Database db, CountDownLatch startGate, AtomicBoolean revokedCommitted) {
    try {
      startGate.await(5, TimeUnit.SECONDS);
      Thread.sleep(10L);
      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        writeAuthority(conn, GUILD_OID, L087_GuildAuthorityGuard.KEY_RECRUIT, L087_GuildAuthorityGuard.BIT_MASTER);
        writeAuthority(conn, GUILD_OID, L087_GuildAuthorityGuard.KEY_DISTRIBUTE_DIA, L087_GuildAuthorityGuard.BIT_MASTER);
        tx.commit();
      }
      revokedCommitted.set(true);
    } catch (Exception failure) {
      throw new IllegalStateException("Concurrent revoker failed", failure);
    }
  }

  private static void runConcurrentChecker(
      Database db,
      CountDownLatch startGate,
      AtomicBoolean revokedCommitted,
      AtomicInteger postCommitAllowed,
      AtomicInteger inconsistentSnapshot) {
    try {
      startGate.await(5, TimeUnit.SECONDS);
      for (int iter = 0; iter < 40; iter++) {
        boolean afterCommit = revokedCommitted.get();
        try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
          boolean recruitOk = L087_GuildAuthorityGuard.canInvite(conn, GUILD_OID, MANAGER_ID);
          boolean diaOk = L087_GuildAuthorityGuard.canSettleExpedition(conn, GUILD_OID, MANAGER_ID);
          if (recruitOk != diaOk) {
            inconsistentSnapshot.incrementAndGet();
          }
          if (afterCommit && (recruitOk || diaOk)) {
            postCommitAllowed.incrementAndGet();
          }
          tx.commit();
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Concurrent checker failed", failure);
    }
  }

  private static void initBaseGuildSchema(Database db, boolean withAuthorityTable) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 70, "
          + "class_id INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 1000000, "
          + "dia INTEGER NOT NULL DEFAULT 0, delete_at TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(ClassType TEXT, Id TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_protocol_identity("
          + "character_id INTEGER PRIMARY KEY, player_serial INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS game_guild("
          + "id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE, promotion TEXT NOT NULL DEFAULT '', "
          + "master_character_id INTEGER, level INTEGER NOT NULL DEFAULT 5, capacity INTEGER NOT NULL DEFAULT 50, "
          + "novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0, "
          + "notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '', "
          + "notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member("
          + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, grade TEXT NOT NULL, "
          + "memo TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '', "
          + "contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0, "
          + "joined_at INTEGER NOT NULL DEFAULT 1)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_application("
          + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, memo TEXT NOT NULL DEFAULT '', "
          + "created_at INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(guild_id, character_id))");
      st.execute("CREATE TABLE IF NOT EXISTS guild_invitation("
          + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, inviter_id INTEGER NOT NULL, "
          + "created_at INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(guild_id, character_id))");
      seedGuildActors(st);
    }
    if (withAuthorityTable) {
      ensureAuthorityTable(db);
    }
  }

  private static void seedGuildActors(Statement st) throws SQLException {
    st.execute("INSERT INTO ClassInfo(ClassType, Id) VALUES('1', 'WARRIOR')");
    st.execute("INSERT INTO game_character(id, name, level, class_id, gold, delete_at) VALUES "
        + "(" + MASTER_ID + ", 'MasterRole', 70, 1, 5000000, NULL),"
        + "(" + MANAGER_ID + ", 'ManagerRole', 70, 1, 5000000, NULL),"
        + "(" + NORMAL_ID + ", 'NormalRole', 70, 1, 5000000, NULL),"
        + "(" + INVITEE_OLD_ID + ", 'InviteeOld', 70, 1, 100000, NULL),"
        + "(" + INVITEE_NEW_ID + ", 'InviteeNew', 70, 1, 100000, NULL),"
        + "(" + APPLICANT_ID + ", 'ApplicantRole', 70, 1, 100000, NULL),"
        + "(" + DELETED_MANAGER_ID + ", 'DeletedMgr', 70, 1, 100000, '2026-01-01T00:00:00Z')");
    st.execute("INSERT INTO game_guild(id, guild_id, master_character_id, level, capacity, novice) VALUES("
        + GUILD_OID + ", '" + GUILD_ID + "', " + MASTER_ID + ", 5, 50, 0)");
    st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES "
        + "(" + MASTER_ID + ", " + GUILD_OID + ", 'MASTER', 1),"
        + "(" + MANAGER_ID + ", " + GUILD_OID + ", 'MANAGER', 2),"
        + "(" + NORMAL_ID + ", " + GUILD_OID + ", 'NORMAL', 3),"
        + "(" + DELETED_MANAGER_ID + ", " + GUILD_OID + ", 'MANAGER', 4)");
    st.execute("INSERT INTO guild_application(guild_id, character_id, memo, created_at) VALUES("
        + GUILD_OID + ", " + APPLICANT_ID + ", 'apply', 100)");
  }

  private static void ensureAuthorityTable(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS guild_management_authority("
          + "guild_id INTEGER NOT NULL, authority_key TEXT NOT NULL, "
          + "granted_mask INTEGER NOT NULL, updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY(guild_id, authority_key))");
    }
  }

  private static void upsertAuthority(Database db, long guildId, String key, int mask) throws SQLException {
    try (Connection conn = db.open()) {
      writeAuthority(conn, guildId, key, mask);
    }
  }

  private static void writeAuthority(Connection conn, long guildId, String key, int mask) throws SQLException {
    String sql = "INSERT INTO guild_management_authority(guild_id, authority_key, granted_mask, updated_at) "
        + "VALUES(?,?,?,?) ON CONFLICT(guild_id, authority_key) "
        + "DO UPDATE SET granted_mask=excluded.granted_mask, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      ps.setString(2, key);
      ps.setInt(3, mask);
      ps.setLong(4, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  private static long seedDefeatedExpeditionRun(Database db) throws SQLException {
    long now = System.currentTimeMillis();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS guild_expedition_run("
          + "run_id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id INTEGER NOT NULL, guild_name TEXT NOT NULL, "
          + "stage_hash INTEGER NOT NULL, boss_max_hp INTEGER NOT NULL, boss_remaining_hp INTEGER NOT NULL, "
          + "state TEXT NOT NULL, clear_time_sec INTEGER NOT NULL DEFAULT 0, diamond_pool INTEGER NOT NULL DEFAULT 0, "
          + "settled INTEGER NOT NULL DEFAULT 0, started_at INTEGER NOT NULL, completed_at INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_expedition_contrib("
          + "run_id INTEGER NOT NULL, character_id INTEGER NOT NULL, player_name TEXT NOT NULL, "
          + "damage_dealt INTEGER NOT NULL DEFAULT 0, clear_points INTEGER NOT NULL DEFAULT 0, "
          + "diamonds_awarded INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY(run_id, character_id))");
      st.execute("INSERT INTO guild_expedition_run(run_id, guild_id, guild_name, stage_hash, "
          + "boss_max_hp, boss_remaining_hp, state, settled, started_at) VALUES("
          + "501, " + GUILD_OID + ", '" + GUILD_ID + "', 77, 10000, 0, 'BOSS_DEFEATED', 0, " + now + ")");
      st.execute("INSERT INTO guild_expedition_contrib(run_id, character_id, player_name, "
          + "damage_dealt, clear_points, diamonds_awarded, updated_at) VALUES("
          + "501, " + MASTER_ID + ", 'MasterRole', 6000, 10, 0, " + now + "),"
          + "(501, " + MANAGER_ID + ", 'ManagerRole', 4000, 10, 0, " + now + ")");
    }
    return 501L;
  }

  private static int countInvitations(Database db, long guildId, long characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT count(*) FROM guild_invitation WHERE guild_id=? AND character_id=?")) {
      ps.setLong(1, guildId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readExpeditionSettledFlag(Database db, long runId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT settled FROM guild_expedition_run WHERE run_id=?")) {
      ps.setLong(1, runId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static void assertThrowsRejection(SqlAction action, String message) throws SQLException {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + message);
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void assertFalse(boolean condition, String message) {
    if (condition) {
      throw new AssertionError("Expected false: " + message);
    }
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws SQLException;
  }
}
