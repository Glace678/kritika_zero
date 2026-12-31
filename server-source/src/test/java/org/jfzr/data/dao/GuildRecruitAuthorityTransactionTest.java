// 【模块职责】验证 GuildDao/GuildInvitations/GuildGovernance 写事务内动态 RECRUIT 权限校验、降级撤邀与并发撤权一致性。
// 【上游入口与下游输出】在独立临时 SQLite 库中驱动 GuildDao 与 GuildExpeditionService 权限修改入口，不触碰真实存档。
// 【线程模型与不变量】主线程验证功能矩阵与降级边界，多线程并发压测撤权与邀请/接受写事务串行化，零 TOCTOU 窗口。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 RECRUIT 权限判定或职级撤邀逻辑后须先执行 build.py 再运行本测试。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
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
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.GuildExpeditionService;

public final class GuildRecruitAuthorityTransactionTest {
  private static final long GUILD_OID = 101L;
  private static final String GUILD_ID = "RecruitTxGuild";
  private static final long MASTER_ID = 1001L;
  private static final long MANAGER_ID = 1002L;
  private static final long NORMAL_ID = 1003L;
  private static final long NORMAL_TWO_ID = 1004L;
  private static int checks = 0;

  private GuildRecruitAuthorityTransactionTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-recruit-auth-tx-");
    try {
      verifyDefaultAndNormalRecruitLifecycle(dir.resolve("lifecycle.db"));
      verifyRevokeNormalAndManagerRecruit(dir.resolve("revoke.db"));
      verifyDemotionAndPromotionRevocation(dir.resolve("demotion.db"));
      verifyConcurrentRevokeVsInvite(dir.resolve("race-invite.db"));
      verifyConcurrentRevokeVsAccept(dir.resolve("race-accept.db"));
      System.out.println("PASS GuildRecruitAuthorityTransactionTest (" + checks + " checks)");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyDefaultAndNormalRecruitLifecycle(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initSchema(db);
      GuildDao dao = new GuildDao(db);
      P12WaveStateDao waveDao = new P12WaveStateDao(db);
      addChar(db, 2001L, "InviteeDefault");
      addChar(db, 2002L, "InviteeNormalOk");

      var normalBeforeGrant = dao.invite(NORMAL_ID, GUILD_ID, "NormalChar", "InviteeDefault");
      require(normalBeforeGrant.result() == 5 && !normalBeforeGrant.changed(),
          "default NORMAL invite must return 5");
      var mgrDefault = dao.invite(MANAGER_ID, GUILD_ID, "ManagerChar", "InviteeDefault");
      require(mgrDefault.result() == 0 && mgrDefault.changed(),
          "default MANAGER invite must return 0");
      var accDefault = dao.acceptInvite(
          2001L, GUILD_ID, GUILD_OID, "ManagerChar", MANAGER_ID, "InviteeDefault", true);
      require(accDefault.result() == 0 && accDefault.changed() && dao.current(2001L) != null,
          "default MANAGER invite accept must succeed");

      updateRecruitMask(waveDao, (int) MASTER_ID,
          GuildDao.AUTH_MASK_MASTER | GuildDao.AUTH_MASK_MANAGER | GuildDao.AUTH_MASK_NORMAL);
      var normalOk = dao.invite(NORMAL_ID, GUILD_ID, "NormalChar", "InviteeNormalOk");
      require(normalOk.result() == 0 && normalOk.changed(),
          "granted NORMAL invite must return 0");
      var accNormalOk = dao.acceptInvite(
          2002L, GUILD_ID, GUILD_OID, "NormalChar", NORMAL_ID, "InviteeNormalOk", true);
      require(accNormalOk.result() == 0 && accNormalOk.changed() && dao.current(2002L) != null,
          "granted NORMAL invite accept must return 0 and join guild");
    }
  }

  private static void verifyRevokeNormalAndManagerRecruit(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initSchema(db);
      GuildDao dao = new GuildDao(db);
      P12WaveStateDao waveDao = new P12WaveStateDao(db);
      addChar(db, 2003L, "InviteeNormalStale");
      addChar(db, 2004L, "InviteeNormalDenied");
      addChar(db, 2005L, "InviteeManagerStale");
      addChar(db, 2006L, "InviteeManagerDenied");

      updateRecruitMask(waveDao, (int) MASTER_ID,
          GuildDao.AUTH_MASK_MASTER | GuildDao.AUTH_MASK_MANAGER | GuildDao.AUTH_MASK_NORMAL);
      require(dao.invite(NORMAL_ID, GUILD_ID, "NormalChar", "InviteeNormalStale").result() == 0,
          "NORMAL invite before revoke must succeed");
      require(countInvitation(db, GUILD_OID, 2003L) == 1, "pending NORMAL invitation exists");
      updateRecruitMask(waveDao, (int) MASTER_ID,
          GuildDao.AUTH_MASK_MASTER | GuildDao.AUTH_MASK_MANAGER);
      var normalDenied = dao.invite(NORMAL_ID, GUILD_ID, "NormalChar", "InviteeNormalDenied");
      require(normalDenied.result() == 5 && !normalDenied.changed(),
          "revoked NORMAL invite must return 5");
      require(countInvitation(db, GUILD_OID, 2004L) == 0, "revoked NORMAL must not write invite");
      var accStale = dao.acceptInvite(
          2003L, GUILD_ID, GUILD_OID, "NormalChar", NORMAL_ID, "InviteeNormalStale", true);
      require(accStale.result() == 5 && !accStale.changed() && dao.current(2003L) == null,
          "acceptInvite must return 5 after NORMAL loses RECRUIT");
      require(countInvitation(db, GUILD_OID, 2003L) == 0,
          "stale NORMAL invitation must be deleted on acceptInvite");

      require(dao.invite(MANAGER_ID, GUILD_ID, "ManagerChar", "InviteeManagerStale").result() == 0,
          "MANAGER invite before revoke must succeed");
      updateRecruitMask(waveDao, (int) MASTER_ID, GuildDao.AUTH_MASK_MASTER);
      require(dao.invite(MANAGER_ID, GUILD_ID, "ManagerChar", "InviteeManagerDenied").result() == 5,
          "revoked MANAGER invite must return 5");
      var accMgrStale = dao.acceptInvite(
          2005L, GUILD_ID, GUILD_OID, "ManagerChar", MANAGER_ID, "InviteeManagerStale", true);
      require(accMgrStale.result() == 5 && !accMgrStale.changed() && dao.current(2005L) == null,
          "acceptInvite must return 5 after MANAGER loses RECRUIT");
      require(countInvitation(db, GUILD_OID, 2005L) == 0,
          "stale MANAGER invitation must be deleted on acceptInvite");
    }
  }

  private static void verifyDemotionAndPromotionRevocation(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initSchema(db);
      GuildDao dao = new GuildDao(db);
      P12WaveStateDao waveDao = new P12WaveStateDao(db);
      addChar(db, 3001L, "InviteeKeep");
      addChar(db, 3002L, "InviteeClear");
      addChar(db, 3003L, "InviteePromoteClear");

      // 1. NORMAL 拥有 RECRUIT 时，降级 MANAGER -> NORMAL 不误删其待接受邀请
      updateRecruitMask(waveDao, (int) MASTER_ID,
          GuildDao.AUTH_MASK_MASTER | GuildDao.AUTH_MASK_MANAGER | GuildDao.AUTH_MASK_NORMAL);
      require(dao.invite(MANAGER_ID, GUILD_ID, "ManagerChar", "InviteeKeep").result() == 0,
          "MANAGER invite before demotion must succeed");
      require(dao.edit(MASTER_ID, GUILD_ID, "ManagerChar", "grade", "NORMAL", "").result() == 0,
          "demote MANAGER to NORMAL must succeed");
      require(countInvitation(db, GUILD_OID, 3001L) == 1,
          "demotion must preserve pending invite when NORMAL has RECRUIT");
      var accKept = dao.acceptInvite(
          3001L, GUILD_ID, GUILD_OID, "ManagerChar", MANAGER_ID, "InviteeKeep", true);
      require(accKept.result() == 0 && accKept.changed() && dao.current(3001L) != null,
          "preserved invite after demotion must remain acceptable");

      // 2. NORMAL 无 RECRUIT 时，降级 MANAGER -> NORMAL 必须清空其待接受邀请
      require(dao.edit(MASTER_ID, GUILD_ID, "ManagerChar", "grade", "MANAGER", "Officer")
          .result() == 0, "re-promote MANAGER");
      updateRecruitMask(waveDao, (int) MASTER_ID,
          GuildDao.AUTH_MASK_MASTER | GuildDao.AUTH_MASK_MANAGER);
      require(dao.invite(MANAGER_ID, GUILD_ID, "ManagerChar", "InviteeClear").result() == 0,
          "MANAGER invite before restricted demotion");
      require(dao.edit(MASTER_ID, GUILD_ID, "ManagerChar", "grade", "NORMAL", "").result() == 0,
          "demote MANAGER when NORMAL lacks RECRUIT");
      require(countInvitation(db, GUILD_OID, 3002L) == 0,
          "demotion must clear pending invite when NORMAL lacks RECRUIT");
      var accCleared = dao.acceptInvite(
          3002L, GUILD_ID, GUILD_OID, "ManagerChar", MANAGER_ID, "InviteeClear", true);
      require(accCleared.result() == 5 && !accCleared.changed(),
          "cleared invite must return 5 on accept");

      // 3. 仅 NORMAL 有 RECRUIT 而 MANAGER 无 RECRUIT 时，升职 NORMAL -> MANAGER 应清空待接受邀请
      updateRecruitMask(waveDao, (int) MASTER_ID,
          GuildDao.AUTH_MASK_MASTER | GuildDao.AUTH_MASK_NORMAL);
      require(dao.invite(NORMAL_TWO_ID, GUILD_ID, "NormalTwo", "InviteePromoteClear").result() == 0,
          "NORMAL_TWO invite while NORMAL has RECRUIT");
      require(dao.edit(MASTER_ID, GUILD_ID, "NormalTwo", "grade", "MANAGER", "RestrictedMgr")
          .result() == 0, "promote NORMAL_TWO to restricted MANAGER");
      require(countInvitation(db, GUILD_OID, 3003L) == 0,
          "promotion to grade without RECRUIT must clear pending invite");
    }
  }

  private static void verifyConcurrentRevokeVsInvite(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initSchema(db);
      GuildDao dao = new GuildDao(db);
      P12WaveStateDao waveDao = new P12WaveStateDao(db);
      int totalInvitees = 64;
      for (int i = 0; i < totalInvitees; i++) {
        addChar(db, 4000L + i, "RaceInv" + i);
      }
      updateRecruitMask(waveDao, (int) MASTER_ID,
          GuildDao.AUTH_MASK_MASTER | GuildDao.AUTH_MASK_NORMAL);

      AtomicBoolean revokedCommitted = new AtomicBoolean(false);
      AtomicInteger postCommitAllowed = new AtomicInteger(0);
      AtomicInteger nextIdx = new AtomicInteger(0);
      CountDownLatch startGate = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(5);
      try {
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
          futures.add(pool.submit(() -> runInviteWorker(
              dao, startGate, revokedCommitted, postCommitAllowed, nextIdx, totalInvitees)));
        }
        futures.add(pool.submit(() -> runRevoker(waveDao, startGate, revokedCommitted)));
        startGate.countDown();
        for (Future<?> f : futures) {
          f.get(20, TimeUnit.SECONDS);
        }
      } finally {
        pool.shutdownNow();
      }
      require(revokedCommitted.get(), "concurrent revoke committed");
      require(postCommitAllowed.get() == 0,
          "zero invite writes may succeed after RECRUIT revocation commits");
    }
  }

  private static void runInviteWorker(
      GuildDao dao,
      CountDownLatch startGate,
      AtomicBoolean revokedCommitted,
      AtomicInteger postCommitAllowed,
      AtomicInteger nextIdx,
      int totalInvitees) {
    try {
      startGate.await(5, TimeUnit.SECONDS);
      while (true) {
        int idx = nextIdx.getAndIncrement();
        if (idx >= totalInvitees) {
          return;
        }
        boolean startedAfterRevoke = revokedCommitted.get();
        var change = dao.invite(NORMAL_ID, GUILD_ID, "NormalChar", "RaceInv" + idx);
        if (startedAfterRevoke && change.result() == 0) {
          postCommitAllowed.incrementAndGet();
        }
        require(change.result() == 0 || change.result() == 5,
            "unexpected concurrent invite result: " + change.result());
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Concurrent invite worker failed", failure);
    }
  }

  private static void verifyConcurrentRevokeVsAccept(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initSchema(db);
      GuildDao dao = new GuildDao(db);
      P12WaveStateDao waveDao = new P12WaveStateDao(db);
      int totalInvitees = 64;
      updateRecruitMask(waveDao, (int) MASTER_ID,
          GuildDao.AUTH_MASK_MASTER | GuildDao.AUTH_MASK_NORMAL);
      for (int i = 0; i < totalInvitees; i++) {
        long cid = 5000L + i;
        addChar(db, cid, "RaceAcc" + i);
        require(dao.invite(NORMAL_ID, GUILD_ID, "NormalChar", "RaceAcc" + i).result() == 0,
            "seed pending invite " + i);
      }

      AtomicBoolean revokedCommitted = new AtomicBoolean(false);
      AtomicInteger postCommitAccepted = new AtomicInteger(0);
      AtomicInteger nextIdx = new AtomicInteger(0);
      CountDownLatch startGate = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(5);
      try {
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
          futures.add(pool.submit(() -> runAcceptWorker(
              dao, startGate, revokedCommitted, postCommitAccepted, nextIdx, totalInvitees)));
        }
        futures.add(pool.submit(() -> runRevoker(waveDao, startGate, revokedCommitted)));
        startGate.countDown();
        for (Future<?> f : futures) {
          f.get(20, TimeUnit.SECONDS);
        }
      } finally {
        pool.shutdownNow();
      }
      require(revokedCommitted.get(), "concurrent accept revoke committed");
      require(postCommitAccepted.get() == 0,
          "zero acceptInvite calls may succeed after RECRUIT revocation commits");
      require(countAllInvitations(db, GUILD_OID) == 0,
          "all pending invitations must be either accepted or cleaned on rejection");
    }
  }

  private static void runAcceptWorker(
      GuildDao dao,
      CountDownLatch startGate,
      AtomicBoolean revokedCommitted,
      AtomicInteger postCommitAccepted,
      AtomicInteger nextIdx,
      int totalInvitees) {
    try {
      startGate.await(5, TimeUnit.SECONDS);
      while (true) {
        int idx = nextIdx.getAndIncrement();
        if (idx >= totalInvitees) {
          return;
        }
        long cid = 5000L + idx;
        boolean startedAfterRevoke = revokedCommitted.get();
        var change = dao.acceptInvite(
            cid, GUILD_ID, GUILD_OID, "NormalChar", NORMAL_ID, "RaceAcc" + idx, true);
        if (startedAfterRevoke && change.result() == 0) {
          postCommitAccepted.incrementAndGet();
        }
        require(change.result() == 0 || change.result() == 5,
            "unexpected concurrent accept result: " + change.result());
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Concurrent accept worker failed", failure);
    }
  }

  private static void runRevoker(
      P12WaveStateDao waveDao, CountDownLatch startGate, AtomicBoolean revokedCommitted) {
    try {
      startGate.await(5, TimeUnit.SECONDS);
      Thread.sleep(5L);
      updateRecruitMask(waveDao, (int) MASTER_ID, GuildDao.AUTH_MASK_MASTER);
      revokedCommitted.set(true);
    } catch (Exception failure) {
      throw new IllegalStateException("Concurrent revoker failed", failure);
    }
  }

  private static void updateRecruitMask(P12WaveStateDao waveDao, int masterId, int mask) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    byte[] req = GuildExpeditionService.encodeUpdateAuthorityRequest(
        Map.of(GuildExpeditionService.AUTH_KEY_RECRUIT, mask));
    GuildExpeditionService.handlePacket(
        waveDao, masterId, null,
        new Packet(GuildExpeditionService.OP_GUILD_UPDATE_AUTH, req), overrides);
    require(Integer.valueOf(0).equals(overrides.get("Result")),
        "OP_GUILD_UPDATE_AUTH must return Result=0");
  }

  private static void initSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character("
          + "id INTEGER PRIMARY KEY, name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 70, "
          + "class_id INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 100000, "
          + "delete_at TEXT)");
      st.execute("CREATE TABLE ClassInfo(ClassType TEXT, Id TEXT)");
      st.execute("CREATE TABLE character_protocol_identity("
          + "character_id INTEGER PRIMARY KEY, player_serial INTEGER NOT NULL)");
      st.execute("CREATE TABLE game_guild("
          + "id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE, promotion TEXT NOT NULL DEFAULT '', "
          + "master_character_id INTEGER, level INTEGER NOT NULL DEFAULT 5, "
          + "capacity INTEGER NOT NULL DEFAULT 200, novice INTEGER NOT NULL DEFAULT 0, "
          + "hidden INTEGER NOT NULL DEFAULT 0, notice_title TEXT NOT NULL DEFAULT '', "
          + "notice_content TEXT NOT NULL DEFAULT '', notice_writer TEXT NOT NULL DEFAULT '', "
          + "notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE guild_member("
          + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, grade TEXT NOT NULL, "
          + "memo TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '', "
          + "contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0, "
          + "joined_at INTEGER NOT NULL DEFAULT 1)");
      st.execute("CREATE TABLE guild_application("
          + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, memo TEXT NOT NULL DEFAULT '', "
          + "created_at INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(guild_id, character_id))");
      st.execute("CREATE TABLE guild_invitation("
          + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, inviter_id INTEGER NOT NULL, "
          + "created_at INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(guild_id, character_id))");
      st.execute("CREATE TABLE guild_rule(key TEXT PRIMARY KEY, value TEXT, source TEXT)");
      st.execute("INSERT INTO ClassInfo(ClassType, Id) VALUES('1', 'WARRIOR')");
      st.execute("INSERT INTO game_guild(id, guild_id, master_character_id, capacity) VALUES("
          + GUILD_OID + ", '" + GUILD_ID + "', " + MASTER_ID + ", 200)");
      st.execute("INSERT INTO game_character(id, name) VALUES"
          + "(" + MASTER_ID + ", 'MasterChar'),"
          + "(" + MANAGER_ID + ", 'ManagerChar'),"
          + "(" + NORMAL_ID + ", 'NormalChar'),"
          + "(" + NORMAL_TWO_ID + ", 'NormalTwo')");
      st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES"
          + "(" + MASTER_ID + ", " + GUILD_OID + ", 'MASTER', 1),"
          + "(" + MANAGER_ID + ", " + GUILD_OID + ", 'MANAGER', 2),"
          + "(" + NORMAL_ID + ", " + GUILD_OID + ", 'NORMAL', 3),"
          + "(" + NORMAL_TWO_ID + ", " + GUILD_OID + ", 'NORMAL', 4)");
    }
  }

  private static void addChar(Database db, long id, String name) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_character(id, name) VALUES(?, ?)")) {
      ps.setLong(1, id);
      ps.setString(2, name);
      ps.executeUpdate();
    }
  }

  private static int countInvitation(Database db, long guildId, long characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM guild_invitation WHERE guild_id=? AND character_id=?")) {
      ps.setLong(1, guildId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countAllInvitations(Database db, long guildId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM guild_invitation WHERE guild_id=?")) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void require(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
    }
  }
}
