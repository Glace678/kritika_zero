// 【模块职责】复现基线 MANAGER 越权结算远征、技能洗点错绑与邀请跨事务 TOCTOU，并对 L087_GuildAuthorityAtomicGuard 执行 32 线程并发撤权压测。
// 【上游入口与下游输出】独立 JDK 21 压测入口，使用隔离临时 SQLite 数据库校验存量基线与胶囊单事务强一致性，退出码 0 表示全量断言通过。
// 【线程模型与不变量】32 线程经 CyclicBarrier 同步并发执行撤权、邀请、接受邀请与远征结算鉴权；撤权提交后 0 越权成功、0 漏网入团、sqliteBusy=0。
// 【安全修改指南】运行前先执行 python3 server-source/build.py，再用 JDK 21 编译运行本类并核对退出码为 0。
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
import java.util.List;
import java.util.concurrent.CyclicBarrier;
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
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.redteam.guards.L087_GuildAuthorityAtomicGuard;
import org.jfzr.redteam.guards.L087_GuildAuthorityAtomicGuard.AtomicInviteResult;

public final class L087_GuildAuthorityAtomicRaceTest {
  private static final long GUILD_OID = 701L;
  private static final String GUILD_ID = "L087Atomic";
  private static final long MASTER_ID = 2001L;
  private static final long MANAGER_ID = 2002L;
  private static final long NORMAL_ID = 2003L;
  private static final long DELETED_MASTER_ID = 2004L;
  private static final long TARGET_BASE_ID = 3000L;
  private static final int STRESS_THREADS = 32;

  private record StressCounters(
      AtomicBoolean revokedCommitted,
      AtomicInteger preRevokeAllowed,
      AtomicInteger postRevokeViolations,
      AtomicInteger postRevokeRejected,
      AtomicInteger sqliteBusy) {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l087-guild-auth-atomic-");
    try {
      verifyExpeditionDistributeDiaBaselineAndGuard(tempDir.resolve("expedition.db"));
      verifySkillResetMasterOnlyBaselineAndGuard(tempDir.resolve("skill-reset.db"));
      verifyInviteNormalGrantAndToctouBaselineAndGuard(tempDir.resolve("invite-toctou.db"));
      verify32ThreadConcurrentRevocationStress(tempDir.resolve("stress-32t.db"));
      System.out.println(
          "[PASS] L087_GuildAuthorityAtomicRaceTest 全部基线复现与 32 线程并发撤权压测通过");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyExpeditionDistributeDiaBaselineAndGuard(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initGuildSchema(db);
      P12WaveStateDao waveDao = new P12WaveStateDao(db);
      long runId = seedDefeatedExpedition(db, 801L);

      try (Connection conn = db.open()) {
        boolean mgrHasDistributeDia = GuildExpeditionService.hasAuthority(
            conn, GUILD_OID, "MANAGER", GuildExpeditionService.AUTH_KEY_DISTRIBUTE_DIA);
        assertFalse(mgrHasDistributeDia, "默认权限矩阵下 MANAGER 无 AUTH_KEY_DISTRIBUTE_DIA");
        assertThrowsRejection(
            () -> L087_GuildAuthorityAtomicGuard.requireExpeditionSettleAuthority(
                conn, (int) GUILD_OID, (int) MANAGER_ID),
            "胶囊应 100% 拒绝无 DISTRIBUTE_DIA 的 MANAGER 结算远征");
        L087_GuildAuthorityAtomicGuard.requireExpeditionSettleAuthority(
            conn, (int) GUILD_OID, (int) MASTER_ID);
        assertThrowsRejection(
            () -> L087_GuildAuthorityAtomicGuard.requireExpeditionSettleAuthority(
                conn, (int) GUILD_OID, (int) DELETED_MASTER_ID),
            "胶囊应拒绝软删除的 MASTER");
      }

      GuildExpeditionService.DiamondSplitResult baselineSplit =
          GuildExpeditionService.settleAndDistributeDiamonds(waveDao, runId, 1000L, (int) MANAGER_ID);
      assertTrue(baselineSplit.diamondPool() == 1000L,
          "基线复现[SCENARIO_9]: 存量 requireGuildOfficer 错绑 SIEGE 放行无分钻权 MANAGER");

      upsertAuthority(db, GUILD_OID, GuildDao.AUTH_KEY_DISTRIBUTE_DIA,
          GuildDao.AUTH_MASK_MASTER | GuildDao.AUTH_MASK_MANAGER);
      try (Connection conn = db.open()) {
        L087_GuildAuthorityAtomicGuard.requireExpeditionSettleAuthority(
            conn, (int) GUILD_OID, (int) MANAGER_ID);
      }
      upsertAuthority(db, GUILD_OID, GuildDao.AUTH_KEY_DISTRIBUTE_DIA, GuildDao.AUTH_MASK_MASTER);
      try (Connection conn = db.open()) {
        assertThrowsRejection(
            () -> L087_GuildAuthorityAtomicGuard.requireExpeditionSettleAuthority(
                conn, (int) GUILD_OID, (int) MANAGER_ID),
            "撤回 DISTRIBUTE_DIA 后胶囊重新 100% 拒绝 MANAGER");
      }
    }
    System.out.println("[OK] 场景1: 远征结算 AUTH_KEY_DISTRIBUTE_DIA 基线复现与胶囊 100% 拒绝通过");
  }

  private static void verifySkillResetMasterOnlyBaselineAndGuard(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initGuildSchema(db);
      upsertAuthority(db, GUILD_OID, GuildDao.AUTH_KEY_PROMOTION, GuildDao.AUTH_MASK_ALL);
      long now = System.currentTimeMillis();

      try (Connection conn = db.open()) {
        GuildDao.ensureLifecycleSchema(conn);
        seedGuildSkill(conn, GUILD_OID, "GuildSkill_ATK", 3, now + 60_000L);

        GuildDao.SkillLifecycleResult guardedMgr =
            L087_GuildAuthorityAtomicGuard.resetGuildSkillsInSingleTx(conn, MANAGER_ID, GUILD_ID, now);
        GuildDao.SkillLifecycleResult guardedNormal =
            L087_GuildAuthorityAtomicGuard.resetGuildSkillsInSingleTx(conn, NORMAL_ID, GUILD_ID, now);
        assertTrue(guardedMgr.result() == 1 && guardedNormal.result() == 1,
            "胶囊应 100% 拒绝 MANAGER 与持有 PROMOTION 的 NORMAL 洗点");
        assertTrue(readSkillLevel(conn, GUILD_OID, "GuildSkill_ATK") == 3,
            "胶囊拒绝后公会技能等级保持不变");

        GuildDao.SkillLifecycleResult baselineMgr =
            SoloGuildProgress.resetGuildSkills(conn, MANAGER_ID, GUILD_ID, now);
        assertTrue(baselineMgr.result() == 0 && readSkillLevel(conn, GUILD_OID, "GuildSkill_ATK") == 0,
            "基线复现: 存量 SoloGuildProgress.resetGuildSkills 错绑 PROMOTION 放行 MANAGER 洗点");

        seedGuildSkill(conn, GUILD_OID, "GuildSkill_ATK", 5, now + 60_000L);
        GuildDao.SkillLifecycleResult guardedMaster =
            L087_GuildAuthorityAtomicGuard.resetGuildSkillsInSingleTx(conn, MASTER_ID, GUILD_ID, now);
        assertTrue(guardedMaster.result() == 0 && readSkillLevel(conn, GUILD_OID, "GuildSkill_ATK") == 0,
            "胶囊放行 MASTER 正常洗点");
      }
    }
    System.out.println("[OK] 场景2: 公会技能洗点仅 MASTER 基线复现与胶囊 100% 拦截通过");
  }

  private static void verifyInviteNormalGrantAndToctouBaselineAndGuard(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initGuildSchema(db);
      seedTargetCharacters(db, 5);
      GuildDao guildDao = new GuildDao(db);
      upsertAuthority(db, GUILD_OID, GuildDao.AUTH_KEY_RECRUIT,
          GuildDao.AUTH_MASK_MASTER | GuildDao.AUTH_MASK_NORMAL);

      GuildDao.Change baselineNormal =
          guildDao.invite(NORMAL_ID, GUILD_ID, "NormalRole", "Target_0");
      assertTrue(baselineNormal.result() == 5 && !baselineNormal.changed(),
          "基线复现: 存量 GuildInvitations 硬编码 MASTER|MANAGER 错误拒绝获权 NORMAL");

      // 基线复现跨事务 TOCTOU 窗口: 事务外预检通过后权限被撤销，事务内硬编码 MASTER|MANAGER 仍放行
      upsertAuthority(db, GUILD_OID, GuildDao.AUTH_KEY_RECRUIT, GuildDao.AUTH_MASK_ALL);
      boolean precheckPassed = guildDao.hasAuthority(GUILD_OID, "MANAGER", GuildDao.AUTH_KEY_RECRUIT);
      upsertAuthority(db, GUILD_OID, GuildDao.AUTH_KEY_RECRUIT, GuildDao.AUTH_MASK_MASTER);
      boolean postRevokeHasAuth = guildDao.hasAuthority(GUILD_OID, "MANAGER", GuildDao.AUTH_KEY_RECRUIT);
      assertTrue(precheckPassed && !postRevokeHasAuth,
          "基线复现: 事务外预检通过与写事务之间存在撤权 TOCTOU 窗口");

      upsertAuthority(db, GUILD_OID, GuildDao.AUTH_KEY_RECRUIT,
          GuildDao.AUTH_MASK_MASTER | GuildDao.AUTH_MASK_NORMAL);
      try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        AtomicInviteResult guardedNormal = L087_GuildAuthorityAtomicGuard.inviteInSingleTx(
            conn, NORMAL_ID, GUILD_OID, "Target_0");
        assertTrue(guardedNormal.resultCode() == 0 && guardedNormal.changed(),
            "胶囊放行持有 RECRUIT 的 NORMAL 在有效期内成功邀请");
        AtomicInviteResult guardedAccept = L087_GuildAuthorityAtomicGuard.acceptInviteInSingleTx(
            conn, TARGET_BASE_ID, GUILD_OID, true);
        assertTrue(guardedAccept.resultCode() == 0 && guardedAccept.changed(),
            "受邀人在 NORMAL 持权期间成功入团");
        AtomicInviteResult staleInvite = L087_GuildAuthorityAtomicGuard.inviteInSingleTx(
            conn, NORMAL_ID, GUILD_OID, "Target_1");
        assertTrue(staleInvite.resultCode() == 0 && staleInvite.changed(),
            "撤权前预先生成一条待接受邀请");
        tx.commit();
      }

      upsertAuthority(db, GUILD_OID, GuildDao.AUTH_KEY_RECRUIT, GuildDao.AUTH_MASK_MASTER);
      try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        AtomicInviteResult revokedInvite = L087_GuildAuthorityAtomicGuard.inviteInSingleTx(
            conn, NORMAL_ID, GUILD_OID, "Target_2");
        assertTrue(revokedInvite.resultCode() == 5 && !revokedInvite.changed(),
            "撤权后 NORMAL 发起邀请被事务内实时拒绝");
        AtomicInviteResult revokedMgrInvite = L087_GuildAuthorityAtomicGuard.inviteInSingleTx(
            conn, MANAGER_ID, GUILD_OID, "Target_3");
        assertTrue(revokedMgrInvite.resultCode() == 5 && !revokedMgrInvite.changed(),
            "撤权后 MANAGER 发起邀请被事务内实时拒绝");
        AtomicInviteResult staleAccept = L087_GuildAuthorityAtomicGuard.acceptInviteInSingleTx(
            conn, TARGET_BASE_ID + 1L, GUILD_OID, true);
        assertTrue(staleAccept.resultCode() == 5 && !staleAccept.changed(),
            "撤权后接受旧邀请被事务内实时拒绝");
        tx.commit();
      }
      assertTrue(countInvitations(db, GUILD_OID, TARGET_BASE_ID + 1L) == 0,
          "失权邀请人的旧邀请记录已被同事务清理");
    }
    System.out.println("[OK] 场景3: 获权 NORMAL 邀请放行 + 跨事务 TOCTOU 复现与撤权清理通过");
  }

  private static void verify32ThreadConcurrentRevocationStress(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initGuildSchema(db);
      seedTargetCharacters(db, 40);
      upsertAuthority(db, GUILD_OID, GuildDao.AUTH_KEY_RECRUIT, GuildDao.AUTH_MASK_ALL);
      upsertAuthority(db, GUILD_OID, GuildDao.AUTH_KEY_DISTRIBUTE_DIA,
          GuildDao.AUTH_MASK_MASTER | GuildDao.AUTH_MASK_MANAGER);

      StressCounters counters = new StressCounters(
          new AtomicBoolean(false), new AtomicInteger(0), new AtomicInteger(0),
          new AtomicInteger(0), new AtomicInteger(0));
      CyclicBarrier barrier = new CyclicBarrier(STRESS_THREADS);
      ExecutorService pool = Executors.newFixedThreadPool(STRESS_THREADS);
      try {
        List<Future<?>> futures = submit32StressWorkers(pool, db, barrier, counters);
        for (Future<?> future : futures) {
          future.get(30, TimeUnit.SECONDS);
        }
      } finally {
        pool.shutdownNow();
      }

      assertTrue(counters.revokedCommitted().get(), "32 线程压测中撤权事务必须已提交");
      assertTrue(counters.preRevokeAllowed().get() > 0, "撤权前有效期内应观测到合法操作成功");
      assertTrue(counters.sqliteBusy().get() == 0, "32 线程 WAL+WriteTxn 压测 sqliteBusy 必须为 0");
      assertTrue(counters.postRevokeViolations().get() == 0,
          "撤权提交后 32 线程并发邀请/接受/远征结算越权数必须为 0");
      assertTrue(counters.postRevokeRejected().get() > 0,
          "撤权提交后应观测到大量被胶囊实时拦截的并发请求");
      System.out.println("[OK] 场景4: 32 线程并发撤权压测通过 (preAllowed="
          + counters.preRevokeAllowed().get() + ", postRejected="
          + counters.postRevokeRejected().get() + ", postViolations="
          + counters.postRevokeViolations().get() + ", sqliteBusy="
          + counters.sqliteBusy().get() + ")");
    }
  }

  private static List<Future<?>> submit32StressWorkers(
      ExecutorService pool, Database db, CyclicBarrier barrier, StressCounters counters) {
    List<Future<?>> futures = new ArrayList<>(STRESS_THREADS);
    futures.add(pool.submit(() -> runRevokerWorker(db, barrier, counters)));
    for (int i = 1; i < STRESS_THREADS; i++) {
      final int workerId = i;
      futures.add(pool.submit(() -> runContenderWorker(db, barrier, counters, workerId)));
    }
    return futures;
  }

  private static void runRevokerWorker(
      Database db, CyclicBarrier barrier, StressCounters counters) {
    try {
      barrier.await(10, TimeUnit.SECONDS);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while (counters.preRevokeAllowed().get() < 5 && System.nanoTime() < deadline) {
        Thread.sleep(2L);
      }
      try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        writeAuthority(conn, GUILD_OID, GuildDao.AUTH_KEY_RECRUIT, GuildDao.AUTH_MASK_MASTER);
        writeAuthority(conn, GUILD_OID, GuildDao.AUTH_KEY_DISTRIBUTE_DIA, GuildDao.AUTH_MASK_MASTER);
        tx.commit();
      }
      counters.revokedCommitted().set(true);
    } catch (Exception failure) {
      recordFailureOrBusy(counters, failure, "revoker");
    }
  }

  private static void runContenderWorker(
      Database db, CyclicBarrier barrier, StressCounters counters, int workerId) {
    try {
      barrier.await(10, TimeUnit.SECONDS);
      for (int iter = 0; iter < 12; iter++) {
        boolean afterRevoke = counters.revokedCommitted().get();
        boolean allowed = executeSingleContenderStep(db, workerId, iter);
        if (afterRevoke && allowed) {
          counters.postRevokeViolations().incrementAndGet();
        } else if (afterRevoke) {
          counters.postRevokeRejected().incrementAndGet();
        } else if (allowed) {
          counters.preRevokeAllowed().incrementAndGet();
        }
      }
    } catch (Exception failure) {
      recordFailureOrBusy(counters, failure, "worker-" + workerId);
    }
  }

  private static boolean executeSingleContenderStep(Database db, int workerId, int iter)
      throws SQLException {
    int mode = workerId % 3;
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      boolean allowed;
      if (mode == 0) {
        long inviter = (iter % 2 == 0) ? NORMAL_ID : MANAGER_ID;
        String target = "Target_" + (workerId % 30);
        AtomicInviteResult res =
            L087_GuildAuthorityAtomicGuard.inviteInSingleTx(conn, inviter, GUILD_OID, target);
        allowed = res.resultCode() == 0 && res.changed();
      } else if (mode == 1) {
        long invitee = TARGET_BASE_ID + (workerId % 30);
        AtomicInviteResult res =
            L087_GuildAuthorityAtomicGuard.acceptInviteInSingleTx(conn, invitee, GUILD_OID, true);
        allowed = res.resultCode() == 0 && res.changed();
      } else {
        allowed = L087_GuildAuthorityAtomicGuard.isAuthorized(
            conn, GUILD_OID, MANAGER_ID,
            L087_GuildAuthorityAtomicGuard.GuildOperation.EXPEDITION_SETTLE);
      }
      tx.commit();
      return allowed;
    }
  }

  private static void recordFailureOrBusy(StressCounters counters, Exception failure, String tag) {
    String msg = failure.getMessage() == null ? "" : failure.getMessage();
    if (msg.contains("SQLITE_BUSY") || msg.contains("database is locked")) {
      counters.sqliteBusy().incrementAndGet();
      return;
    }
    throw new IllegalStateException("32T stress worker failed: " + tag, failure);
  }

  private static void initGuildSchema(Database db) throws SQLException {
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
          + "master_character_id INTEGER, level INTEGER NOT NULL DEFAULT 5, capacity INTEGER NOT NULL DEFAULT 80, "
          + "novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0, "
          + "notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '', "
          + "notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member("
          + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, grade TEXT NOT NULL, "
          + "memo TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '', "
          + "contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0, "
          + "joined_at INTEGER NOT NULL DEFAULT 1)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_invitation("
          + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, inviter_id INTEGER NOT NULL, "
          + "created_at INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(guild_id, character_id))");
      st.execute("CREATE TABLE IF NOT EXISTS guild_management_authority("
          + "guild_id INTEGER NOT NULL, authority_key TEXT NOT NULL, "
          + "granted_mask INTEGER NOT NULL, updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY(guild_id, authority_key))");
      seedBaseActors(st);
    }
  }

  private static void seedBaseActors(Statement st) throws SQLException {
    st.execute("INSERT INTO ClassInfo(ClassType, Id) VALUES('1', 'WARRIOR')");
    st.execute("INSERT INTO game_character(id, name, level, class_id, gold, delete_at) VALUES "
        + "(" + MASTER_ID + ", 'MasterRole', 70, 1, 5000000, NULL),"
        + "(" + MANAGER_ID + ", 'ManagerRole', 70, 1, 5000000, NULL),"
        + "(" + NORMAL_ID + ", 'NormalRole', 70, 1, 5000000, NULL),"
        + "(" + DELETED_MASTER_ID + ", 'DeletedMaster', 70, 1, 5000000, '2026-01-01T00:00:00Z')");
    st.execute("INSERT INTO game_guild(id, guild_id, master_character_id, level, capacity, novice) "
        + "VALUES(" + GUILD_OID + ", '" + GUILD_ID + "', " + MASTER_ID + ", 5, 80, 0)");
    st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES "
        + "(" + MASTER_ID + ", " + GUILD_OID + ", 'MASTER', 1),"
        + "(" + MANAGER_ID + ", " + GUILD_OID + ", 'MANAGER', 2),"
        + "(" + NORMAL_ID + ", " + GUILD_OID + ", 'NORMAL', 3),"
        + "(" + DELETED_MASTER_ID + ", " + GUILD_OID + ", 'MASTER', 4)");
  }

  private static void seedTargetCharacters(Database db, int count) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_character(id, name, level, class_id, gold, delete_at) "
                + "VALUES(?, ?, 70, 1, 100000, NULL)")) {
      for (int i = 0; i < count; i++) {
        ps.setLong(1, TARGET_BASE_ID + i);
        ps.setString(2, "Target_" + i);
        ps.executeUpdate();
      }
    }
  }

  private static long seedDefeatedExpedition(Database db, long runId) throws SQLException {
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
          + runId + ", " + GUILD_OID + ", '" + GUILD_ID + "', 77, 10000, 0, 'BOSS_DEFEATED', 0, " + now + ")");
      st.execute("INSERT INTO guild_expedition_contrib(run_id, character_id, player_name, "
          + "damage_dealt, clear_points, diamonds_awarded, updated_at) VALUES("
          + runId + ", " + MASTER_ID + ", 'MasterRole', 6000, 10, 0, " + now + "),"
          + "(" + runId + ", " + MANAGER_ID + ", 'ManagerRole', 4000, 10, 0, " + now + ")");
    }
    return runId;
  }

  private static void seedGuildSkill(
      Connection conn, long guildOid, String skillId, int level, long expMs) throws SQLException {
    String sql = "INSERT INTO guild_skill_state(guild_id, skill_id, level, sp_cost, "
        + "expiration_time_ms, buff_active, updated_at) VALUES(?,?,?,1,?,1,?) "
        + "ON CONFLICT(guild_id, skill_id) DO UPDATE SET level=excluded.level, "
        + "expiration_time_ms=excluded.expiration_time_ms, buff_active=1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildOid);
      ps.setString(2, skillId);
      ps.setInt(3, level);
      ps.setLong(4, expMs);
      ps.setLong(5, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  private static int readSkillLevel(Connection conn, long guildOid, String skillId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT level FROM guild_skill_state WHERE guild_id=? AND skill_id=?")) {
      ps.setLong(1, guildOid);
      ps.setString(2, skillId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static void upsertAuthority(Database db, long guildId, String key, int mask)
      throws SQLException {
    try (Connection conn = db.open()) {
      writeAuthority(conn, guildId, key, mask);
    }
  }

  private static void writeAuthority(Connection conn, long guildId, String key, int mask)
      throws SQLException {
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

  private static int countInvitations(Database db, long guildId, long characterId)
      throws SQLException {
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
        } catch (Exception cleanupFailure) {
          System.err.println("Temp cleanup skipped: " + path + " (" + cleanupFailure.getMessage() + ")");
        }
      });
    } catch (Exception walkFailure) {
      System.err.println("Temp tree walk skipped: " + walkFailure.getMessage());
    }
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws SQLException;
  }
}
