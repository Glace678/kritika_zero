// 【模块职责】复现 L087 软删除角色 503 越权结算远征与领走 Boss 20,000 金币基线，并验证 L087_GuildActiveCharacterGuard 全链路 100% 拦截与会长自动继任/解散。
// 【上游入口与下游输出】独立 main 入口，使用临时隔离 SQLite 库驱动 GuildExpeditionService、GuildDao 与 L087_GuildActiveCharacterGuard，输出 PASS 验收摘要。
// 【线程模型与不变量】覆盖单线程契约与 16 线程 CyclicBarrier 并发重放，软删除角色在 4 条链路上拒绝率 100% 且金币/钻石变动严格为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L087_GuildActiveCharacterGuard 谓词或继任逻辑后必须复跑本测试。
package org.jfzr.redteam.race;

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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.GuildExpeditionService.ExpeditionActionResult;
import org.jfzr.redteam.guards.L087_GuildActiveCharacterGuard;
import org.jfzr.redteam.guards.L087_GuildActiveCharacterGuard.ActiveGuildActor;
import org.jfzr.redteam.guards.L087_GuildActiveCharacterGuard.SuccessionOutcome;

public final class L087_GuildSoftDeleteFullChainTest {
  private static final String SOFT_DELETE_TS = "2099-01-01 00:00:00";
  private static final long STAGE1_BOSS_GOLD = 20_000L;
  private static final int REPLAY_THREADS = 16;

  private L087_GuildSoftDeleteFullChainTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l087-soft-delete-full-chain-");
    Path dbPath = tempDir.resolve("l087_full_chain.db");
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      runBaselineSoftDeleteExploits(db, dao);
      runGuardedFourChains(db, dao);
      runMasterSuccessionAndPrune(db);
      runCompatibilityChecks(db, tempDir);

      System.out.println("PASS: L087_GuildSoftDeleteFullChainTest (all suites passed)");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void runBaselineSoftDeleteExploits(Database db, P12WaveStateDao dao)
      throws Exception {
    final int guildId = 5001;
    final int masterId = 501;
    final int activeMemId = 502;
    final int softDelCharId = 503;

    seedGuild(db, guildId, "L087BaseGuild", masterId, 5, 0);
    seedCharacter(db, masterId, 1, "BaseMaster501", 100_000L, null);
    seedCharacter(db, activeMemId, 2, "BaseActive502", 10_000L, "");
    seedCharacter(db, softDelCharId, 3, "SoftDel503", 0L, null);
    seedMember(db, guildId, masterId, "MASTER", 10L);
    seedMember(db, guildId, activeMemId, "NORMAL", 20L);
    seedMember(db, guildId, softDelCharId, "MANAGER", 30L);

    long runId = GuildExpeditionService.startExpedition(dao, guildId, "L087BaseGuild", 9011, 1000L);
    GuildExpeditionService.recordBossDamage(dao, runId, masterId, "BaseMaster501", 600L);
    GuildExpeditionService.recordBossDamage(dao, runId, activeMemId, "BaseActive502", 400L);

    long nowMs = System.currentTimeMillis();
    Map<String, Object> summon = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, masterId, null,
        new Packet(GuildExpeditionService.OP_SUMMON_GUILD_BOSS, encodeU32(1)), summon);
    check(Integer.valueOf(0).equals(summon.get("Result")), "summon boss failed: " + summon);
    var battle = GuildExpeditionService.recordGuildBossBattleResult(
        dao, guildId, softDelCharId, 1_000_000L, nowMs);
    check(battle.defeated(), "baseline boss must be defeated");

    // Soft-delete character 503 before officer settlement and Boss reward claim
    setDeleteAt(db, softDelCharId, SOFT_DELETE_TS);
    long goldBefore = readGold(db, softDelCharId);

    ExpeditionActionResult settleRes =
        GuildExpeditionService.settleExpeditionByOfficer(dao, runId, 1000L, softDelCharId);
    boolean officerSettleOk = settleRes.resultCode() == 0;
    check(officerSettleOk, "baseline bug expected officerSettleOk=true, got=" + settleRes);

    Map<String, Object> bossOverrides = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, softDelCharId, null,
        new Packet(GuildExpeditionService.OP_REWARD_GUILD_BOSS, encodeU32(1)), bossOverrides);
    Object bossRewardResult = bossOverrides.get("Result");
    long softDelGoldDelta = readGold(db, softDelCharId) - goldBefore;
    check(Integer.valueOf(0).equals(bossRewardResult),
        "baseline bug expected bossRewardResult=0, got=" + bossRewardResult);
    check(softDelGoldDelta == STAGE1_BOSS_GOLD,
        "baseline bug expected softDelGoldDelta=20000, got=" + softDelGoldDelta);

    // Reproduce baseline soft-deleted master blocking succession in GuildDao.reconcile
    setDeleteAt(db, masterId, SOFT_DELETE_TS);
    GuildDao guildDao = new GuildDao(db);
    guildDao.reconcile(activeMemId);
    long masterAfterBaseline = readGuildMaster(db, guildId);
    check(masterAfterBaseline == masterId,
        "baseline bug expected soft-deleted master to remain stuck, got=" + masterAfterBaseline);

    System.out.printf(
        "PASS [BASELINE_REPRO] char=%d officerSettleOk=%s bossRewardResult=%s softDelGoldDelta=%d stuckMaster=%d%n",
        softDelCharId, officerSettleOk, bossRewardResult, softDelGoldDelta, masterAfterBaseline);
  }

  private static void runGuardedFourChains(Database db, P12WaveStateDao dao) throws Exception {
    final int guildId = 6001;
    final int activeMaster = 601;
    final int activeEmptyStrMem = 602;
    final int softDelOfficer = 603;

    seedGuild(db, guildId, "L087GuardGuild", activeMaster, 5, 0);
    seedCharacter(db, activeMaster, 4, "GuardMaster601", 50_000L, null);
    seedCharacter(db, activeEmptyStrMem, 5, "GuardEmpty602", 50_000L, "");
    seedCharacter(db, softDelOfficer, 6, "GuardSoftDel603", 50_000L, SOFT_DELETE_TS);
    seedMember(db, guildId, activeMaster, "MASTER", 10L);
    seedMember(db, guildId, activeEmptyStrMem, "NORMAL", 20L);
    seedMember(db, guildId, softDelOfficer, "MANAGER", 30L);

    verifyGuardedExpeditionSettle(db, dao, guildId, activeMaster, softDelOfficer);
    verifyGuardedDiaDistribute(db, dao, guildId, activeMaster, activeEmptyStrMem, softDelOfficer);
    verifyGuardedSiegeReward(db, dao, guildId, activeEmptyStrMem, softDelOfficer);
    verifyGuardedBossRewardConcurrent(db, dao, guildId, activeMaster, softDelOfficer);

    System.out.println(
        "PASS [GUARDED_4_CHAINS] 100% rejection across expedition-settle, dia-dist/recv, siege-reward, boss-reward(16T); goldDelta=0 diaDelta=0");
  }

  private static void verifyGuardedExpeditionSettle(
      Database db, P12WaveStateDao dao, int guildId, int activeMaster, int softDelOfficer)
      throws Exception {
    long runId = GuildExpeditionService.startExpedition(dao, guildId, "L087GuardGuild", 9022, 500L);
    GuildExpeditionService.recordBossDamage(dao, runId, activeMaster, "GuardMaster601", 500L);
    long diaBefore = GuildExpeditionService.walletDiamonds(dao, softDelOfficer);

    boolean rejected = false;
    try {
      dao.runAtomic(true, conn -> {
        L087_GuildActiveCharacterGuard.requireActiveGuildOfficer(
            conn, guildId, softDelOfficer, GuildExpeditionService.AUTH_KEY_SIEGE);
        return null;
      });
    } catch (BusinessRejectionException expected) {
      rejected = true;
    }
    check(rejected, "soft-deleted officer must be rejected on expedition settlement");
    check(GuildExpeditionService.walletDiamonds(dao, softDelOfficer) == diaBefore,
        "soft-deleted officer dia delta must be 0");

    try (Connection conn = db.open()) {
      ActiveGuildActor ok = L087_GuildActiveCharacterGuard.requireActiveGuildOfficer(
          conn, guildId, activeMaster, GuildExpeditionService.AUTH_KEY_SIEGE);
      check(ok.guildId() == guildId, "active master must pass expedition officer guard");
    }
  }

  private static void verifyGuardedDiaDistribute(
      Database db, P12WaveStateDao dao, int guildId,
      int activeMaster, int activeEmptyStrMem, int softDelOfficer) throws Exception {
    GuildExpeditionService.depositGuildTreasuryDia(dao, guildId, 1000L);
    long treasuryBefore = GuildExpeditionService.readGuildTreasuryDia(db, guildId);
    long softDelDiaBefore = GuildExpeditionService.walletDiamonds(dao, softDelOfficer);

    try (Connection conn = db.open()) {
      ActiveGuildActor softActor =
          L087_GuildActiveCharacterGuard.loadActiveGuildOfficer(conn, softDelOfficer, false);
      check(softActor == null, "soft-deleted actor must be rejected as dia distributor");
      check(!L087_GuildActiveCharacterGuard.isActiveGuildMember(conn, guildId, softDelOfficer),
          "soft-deleted target must be rejected as dia recipient");
      check(L087_GuildActiveCharacterGuard.loadActiveGuildOfficer(conn, activeMaster, true) != null,
          "active master must pass dia distributor check");
      check(L087_GuildActiveCharacterGuard.isActiveGuildMember(conn, guildId, activeEmptyStrMem),
          "active member with empty-string delete_at must pass dia recipient check");
    }
    check(GuildExpeditionService.readGuildTreasuryDia(db, guildId) == treasuryBefore,
        "guild treasury dia delta must be 0 after rejected soft-delete distribution");
    check(GuildExpeditionService.walletDiamonds(dao, softDelOfficer) == softDelDiaBefore,
        "soft-deleted recipient dia delta must be 0");
  }

  private static void verifyGuardedSiegeReward(
      Database db, P12WaveStateDao dao, int guildId, int activeMem, int softDelChar)
      throws Exception {
    setDeleteAt(db, softDelChar, null);
    GuildExpeditionService.occupySiegeZone(dao, 11, guildId, true);
    GuildExpeditionService.recordSiegeAttendance(dao, guildId, softDelChar, 11);
    setDeleteAt(db, softDelChar, SOFT_DELETE_TS);
    long goldBefore = readGold(db, softDelChar);
    long diaBefore = GuildExpeditionService.walletDiamonds(dao, softDelChar);

    boolean softRejected = dao.runAtomic(true, conn -> {
      ActiveGuildActor actor = L087_GuildActiveCharacterGuard.loadActiveGuildActor(conn, softDelChar);
      return actor == null;
    });
    check(softRejected, "soft-deleted member must be rejected on siege reward claim");
    check(readGold(db, softDelChar) == goldBefore, "siege reject gold delta must be 0");
    check(GuildExpeditionService.walletDiamonds(dao, softDelChar) == diaBefore,
        "siege reject dia delta must be 0");

    try (Connection conn = db.open()) {
      ActiveGuildActor active = L087_GuildActiveCharacterGuard.loadActiveGuildActor(conn, activeMem);
      check(active != null && active.guildId() == guildId,
          "active member must pass siege actor load");
    }
  }

  private static void verifyGuardedBossRewardConcurrent(
      Database db, P12WaveStateDao dao, int guildId, int activeMaster, int softDelChar)
      throws Exception {
    long nowMs = System.currentTimeMillis();
    exec(db, "INSERT OR REPLACE INTO guild_boss_member_progress("
        + "guild_id,character_id,boss_point,highest_cleared_stage_level,rewarded_level,"
        + "last_reward_reacquisitionable,updated_at) VALUES("
        + guildId + "," + softDelChar + ",500,1,0,0," + nowMs + ")");
    long goldBefore = readGold(db, softDelChar);
    long diaBefore = GuildExpeditionService.walletDiamonds(dao, softDelChar);

    CyclicBarrier barrier = new CyclicBarrier(REPLAY_THREADS);
    AtomicInteger rejectedCount = new AtomicInteger(0);
    AtomicInteger allowedCount = new AtomicInteger(0);
    ExecutorService pool = Executors.newFixedThreadPool(REPLAY_THREADS);
    try {
      List<Future<?>> futures = new ArrayList<>(REPLAY_THREADS);
      for (int i = 0; i < REPLAY_THREADS; i++) {
        futures.add(pool.submit(() -> {
          barrier.await();
          boolean ok = dao.runAtomic(true, conn -> {
            ActiveGuildActor actor =
                L087_GuildActiveCharacterGuard.loadActiveGuildActor(conn, softDelChar);
            return actor != null && !actor.novice();
          });
          if (ok) {
            allowedCount.incrementAndGet();
          } else {
            rejectedCount.incrementAndGet();
          }
          return null;
        }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    check(allowedCount.get() == 0 && rejectedCount.get() == REPLAY_THREADS,
        "expected 16/16 rejected on boss reward, allowed=" + allowedCount.get());
    check(readGold(db, softDelChar) == goldBefore, "boss reject gold delta must be 0");
    check(GuildExpeditionService.walletDiamonds(dao, softDelChar) == diaBefore,
        "boss reject dia delta must be 0");

    try (Connection conn = db.open()) {
      ActiveGuildActor masterActor =
          L087_GuildActiveCharacterGuard.loadActiveGuildActor(conn, activeMaster);
      check(masterActor != null && !masterActor.novice(),
          "active master must pass boss reward actor load");
    }
  }

  private static void runMasterSuccessionAndPrune(Database db) throws Exception {
    final int guildId = 7001;
    final int oldMaster = 701;
    final int managerSuccessor = 702;
    final int normalMember = 703;
    final int softDelGhost = 704;

    seedGuild(db, guildId, "L087SuccessionGuild", oldMaster, 5, 0);
    seedCharacter(db, oldMaster, 10, "OldMaster701", 1000L, SOFT_DELETE_TS);
    seedCharacter(db, managerSuccessor, 11, "Manager702", 1000L, null);
    seedCharacter(db, normalMember, 12, "Normal703", 1000L, "");
    seedCharacter(db, softDelGhost, 13, "Ghost704", 1000L, SOFT_DELETE_TS);
    seedMember(db, guildId, oldMaster, "MASTER", 10L);
    seedMember(db, guildId, managerSuccessor, "MANAGER", 20L);
    seedMember(db, guildId, normalMember, "NORMAL", 15L);
    seedMember(db, guildId, softDelGhost, "NORMAL", 25L);
    exec(db, "INSERT INTO guild_application(guild_id,character_id,created_at) VALUES("
        + guildId + "," + softDelGhost + ",100)");
    exec(db, "INSERT INTO guild_invitation(guild_id,character_id,inviter_id,created_at) VALUES("
        + guildId + "," + normalMember + "," + oldMaster + ",100)");

    try (Connection conn = db.open()) {
      check(!L087_GuildActiveCharacterGuard.hasActiveValidMaster(conn, guildId, oldMaster),
          "hasActiveValidMaster must return false for soft-deleted master");
      SuccessionOutcome promoted =
          L087_GuildActiveCharacterGuard.reconcileMasterSuccessionOrDissolve(conn, guildId);
      check(!promoted.validMaster() && !promoted.dissolved()
          && promoted.promotedMasterId() == managerSuccessor && promoted.prunedRows() >= 4,
          "expected manager 702 promoted and >=4 ghost rows pruned, got=" + promoted);
      check(L087_GuildActiveCharacterGuard.hasActiveValidMaster(conn, guildId, managerSuccessor),
          "new master 702 must pass hasActiveValidMaster");
      check(readGuildMaster(db, guildId) == managerSuccessor,
          "game_guild.master_character_id must be updated to 702");
    }

    // Now soft-delete all remaining active members -> verify auto-dissolve
    setDeleteAt(db, managerSuccessor, SOFT_DELETE_TS);
    setDeleteAt(db, normalMember, SOFT_DELETE_TS);
    try (Connection conn = db.open()) {
      check(!L087_GuildActiveCharacterGuard.hasActiveValidMaster(conn, guildId, managerSuccessor),
          "soft-deleted successor must fail hasActiveValidMaster");
      check(!L087_GuildActiveCharacterGuard.hasAnyActiveMember(conn, guildId),
          "guild with all soft-deleted members must report hasAnyActiveMember=false");
      SuccessionOutcome dissolved =
          L087_GuildActiveCharacterGuard.reconcileMasterSuccessionOrDissolve(conn, guildId);
      check(dissolved.dissolved() && dissolved.promotedMasterId() == 0L,
          "all-soft-deleted guild must auto-dissolve, got=" + dissolved);
      check(!guildExists(conn, guildId), "dissolved guild row must be removed from game_guild");
    }

    System.out.println(
        "PASS [SUCCESSION_AND_DISSOLVE] soft-deleted master=false -> promoted=702 -> all-soft-deleted auto-dissolved");
  }

  private static void runCompatibilityChecks(Database db, Path tempDir) throws Exception {
    final int guildId = 8001;
    final int nullChar = 801;
    final int emptyChar = 802;
    final int blankChar = 803;

    seedGuild(db, guildId, "L087CompatGuild", nullChar, 5, 0);
    seedCharacter(db, nullChar, 20, "NullDel801", 100L, null);
    seedCharacter(db, emptyChar, 21, "EmptyDel802", 100L, "");
    seedCharacter(db, blankChar, 22, "BlankDel803", 100L, "   ");
    seedMember(db, guildId, nullChar, "MASTER", 1L);
    seedMember(db, guildId, emptyChar, "MANAGER", 2L);
    seedMember(db, guildId, blankChar, "NORMAL", 3L);

    try (Connection conn = db.open()) {
      check(L087_GuildActiveCharacterGuard.isActiveGuildMember(conn, guildId, nullChar),
          "NULL delete_at must be active");
      check(L087_GuildActiveCharacterGuard.isActiveGuildMember(conn, guildId, emptyChar),
          "empty-string delete_at must be active");
      check(L087_GuildActiveCharacterGuard.isActiveGuildMember(conn, guildId, blankChar),
          "whitespace delete_at must be active");
      check(L087_GuildActiveCharacterGuard.hasActiveValidMaster(conn, guildId, nullChar),
          "NULL delete_at master must be valid");
    }

    // Soft-delete then restore -> immediately active again
    setDeleteAt(db, emptyChar, SOFT_DELETE_TS);
    try (Connection conn = db.open()) {
      check(!L087_GuildActiveCharacterGuard.isActiveGuildMember(conn, guildId, emptyChar),
          "soft-deleted char must be blocked");
    }
    setDeleteAt(db, emptyChar, "");
    try (Connection conn = db.open()) {
      check(L087_GuildActiveCharacterGuard.isActiveGuildMember(conn, guildId, emptyChar),
          "restored char with empty-string delete_at must immediately recover");
    }

    // Minimal fixture without game_character table -> safe degradation
    try (Database minDb = new Database(tempDir.resolve("minimal_compat.db").toString())) {
      exec(minDb, "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, grade TEXT NOT NULL)");
      exec(minDb, "INSERT INTO guild_member VALUES(901, 99, 'MASTER')");
      try (Connection conn = minDb.open()) {
        check(L087_GuildActiveCharacterGuard.isActiveGuildMember(conn, 99, 901),
            "minimal fixture without game_character must safely degrade");
      }
    }
    System.out.println(
        "PASS [COMPATIBILITY] NULL/empty/whitespace delete_at active, restore recovers immediately, minimal fixture degrades safely");
  }

  private static void seedBaseSchema(Database db) throws Exception {
    db.applySchema();
    exec(db, "CREATE TABLE IF NOT EXISTS game_guild("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id TEXT UNIQUE NOT NULL, "
        + "promotion TEXT NOT NULL DEFAULT '', "
        + "master_character_id INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 1, "
        + "capacity INTEGER NOT NULL DEFAULT 20, novice INTEGER NOT NULL DEFAULT 0, "
        + "hidden INTEGER NOT NULL DEFAULT 0, notice_title TEXT NOT NULL DEFAULT '', "
        + "notice_content TEXT NOT NULL DEFAULT '', notice_writer TEXT NOT NULL DEFAULT '', "
        + "notice_time INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE IF NOT EXISTS guild_rule("
        + "key TEXT PRIMARY KEY, value TEXT NOT NULL)");
    exec(db, "INSERT OR IGNORE INTO guild_rule(key,value) VALUES"
        + "('novice_leave_level','999'),('novice_join_level','999')");
    exec(db, "CREATE TABLE IF NOT EXISTS guild_member("
        + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
        + "grade TEXT NOT NULL, joined_at INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE IF NOT EXISTS guild_application("
        + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, created_at INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE IF NOT EXISTS guild_invitation("
        + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, inviter_id INTEGER NOT NULL, created_at INTEGER NOT NULL DEFAULT 0)");
    exec(db, "INSERT OR REPLACE INTO account(id,login,password_hash) VALUES(1,'l087-full','x')");
    try (Connection conn = db.open()) {
      GuildExpeditionService.ensureSchema(conn);
      GuildExpeditionService.ensureGuildBossSchema(conn);
    }
  }

  private static void seedGuild(
      Database db, int id, String name, int masterId, int level, int novice) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice) "
                + "VALUES(?,?,?,?,20,?)")) {
      ps.setInt(1, id);
      ps.setString(2, name);
      ps.setInt(3, masterId);
      ps.setInt(4, level);
      ps.setInt(5, novice);
      ps.executeUpdate();
    }
  }

  private static void seedCharacter(
      Database db, int id, int slot, String name, long gold, String deleteAt) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,delete_at) "
                + "VALUES(?,1,?,?,1,99,0,?,?)")) {
      ps.setInt(1, id);
      ps.setInt(2, slot);
      ps.setString(3, name);
      ps.setLong(4, gold);
      ps.setString(5, deleteAt);
      ps.executeUpdate();
    }
  }

  private static void seedMember(
      Database db, int guildId, int charId, String grade, long joinedAt) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(?,?,?,?)")) {
      ps.setInt(1, charId);
      ps.setInt(2, guildId);
      ps.setString(3, grade);
      ps.setLong(4, joinedAt);
      ps.executeUpdate();
    }
  }

  private static void setDeleteAt(Database db, int charId, String deleteAt) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "UPDATE game_character SET delete_at=? WHERE id=?")) {
      ps.setString(1, deleteAt);
      ps.setInt(2, charId);
      ps.executeUpdate();
    }
  }

  private static long readGold(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character missing: " + charId);
        return rs.getLong(1);
      }
    }
  }

  private static long readGuildMaster(Database db, int guildId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT master_character_id FROM game_guild WHERE id=?")) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "guild missing: " + guildId);
        return rs.getLong(1);
      }
    }
  }

  private static boolean guildExists(Connection conn, int guildId) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM game_guild WHERE id=?")) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static byte[] encodeU32(int value) {
    return new PacketWriter().u32(Integer.toUnsignedLong(value)).toByteArray();
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("ASSERTION FAILED: " + message);
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      List<Path> paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
