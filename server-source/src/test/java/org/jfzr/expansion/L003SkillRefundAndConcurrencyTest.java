/* 【模块职责】隔离 SQLite 端到端验证 L003 单事务技能剥离、SP/AP 零误差返还、洗点石防二次退点、32 线程并发与重连持久化一致。
 * 【上游入口与下游输出】独立运行于临时目录；调用 L003SkillMigrationEngine、SkillLearningDao、AwakeningProgressionDao 与 SkillResetSync。
 * 【线程模型与不变量】32 线程并发压测严格 1 成功 31 拒绝，异常整笔回滚，测试完成后锁表活跃数为 0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L003 事务顺序或锁表后必须运行本测试并保持全部断言通过。
 */

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.SkillActionsMigration;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.SkillGrowthDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.data.dao.SkillLearningDao;
import org.jfzr.expansion.l003.L003CharacterLockTable;
import org.jfzr.expansion.l003.L003PostCommitSync;
import org.jfzr.expansion.l003.L003SkillMigrationEngine;
import org.jfzr.expansion.l003.L003SkillMigrationEngine.Rejected;
import org.jfzr.expansion.l003.L003SkillMigrationEngine.Request;
import org.jfzr.expansion.l003.L003SkillMigrationEngine.Result;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.SkillActionCodec;
import org.jfzr.redteam.guards.L089_AwakeningPointConservationGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L003SkillRefundAndConcurrencyTest {
  private static final int CLASS_BERSERKER = 2;
  private static final int CLASS_SWORD_DEMON = 3;
  private static int checks = 0;

  private L003SkillRefundAndConcurrencyTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l003-skill-migration-");
    Path dbFile = dir.resolve("l003-test.db");
    Result primaryResult;
    try (Database db = new Database(dbFile.toString())) {
      installSchemaAndSeed(db);
      primaryResult = verifyZeroErrorRefundAndStripping(db);
      verifyAntiDoubleRefundWithSkillResetSync(db, 100L);
      verifyDualSkillTabAntiResurrection(db, 600L);
      verifyResetThenMigrateApZeroErrorWithoutL089Table(db, 500L);
      verifyFullRollbackOnFailure(db, 200L);
      verify32ThreadConcurrentReplay(db, 300L, 5300L, 1, 0L, "replay-fastfail-300");
      verify32ThreadConcurrentReplay(db, 400L, 5400L, 5, 2000L, "replay-timeout-400");
    }
    verifyPostCommitEmitsRealAutoPassiveLevel(dir, 100L, primaryResult);
    verifyResetThenMigrateApZeroErrorWithL089Table(dir);
    verifyReconnectPersistenceConsistency(dbFile, 100L, primaryResult);
    System.out.println("L003SkillRefundAndConcurrencyTest PASS (" + checks + " checks)");
  }

  private static Result verifyZeroErrorRefundAndStripping(Database db) throws Exception {
    long cid = 100L;
    var learner = new SkillLearningDao(db);
    // 1) Spend SP + AP on Berserker active, passive, and awakening skills (id > historical last_id=1)
    learner.learn(
        cid,
        new SkillActionCodec.Request(
            0, List.of(target("BK_ACTIVE_SLASH", 3), target("BK_AWAKEN_FURY", 2))));
    learner.learn(cid, new SkillActionCodec.Request(0, List.of(target("BK_AWAKEN_FURY", 3))));

    // Expected spent after watermark:
    // BK_ACTIVE_SLASH: 0->3, 2 SP/level = 6 SP, 0 AP
    // BK_AWAKEN_FURY: 0->2 (2*1=2 SP, 2*2=4 AP) + 2->3 (1 SP, 2 AP) = 3 SP, 6 AP
    // Total spent after watermark = 9 SP, 6 AP. Initial SP=30 -> 21, Initial AP=10 -> 4.
    check(readSp(db, cid) == 21, "SP deducted to 21 before migration");
    check(AwakeningProgressionDao.read(db, cid).awakeningPoints() == 4, "AP deducted to 4 before migration");
    check(countRows(db, "SELECT COUNT(*) FROM character_protocol_skill WHERE character_id=? AND skill_id='BK_AWAKEN_FURY'", cid) == 1,
        "Berserker protocol skill present before migration");
    check(countRows(db, "SELECT COUNT(*) FROM character_skill_event WHERE character_id=? AND skill_id='BK_AWAKEN_FURY'", cid) == 1,
        "Berserker skill event present before migration");

    var engine = new L003SkillMigrationEngine(db);
    Result result =
        engine.migrate(new Request(cid, CLASS_BERSERKER, CLASS_SWORD_DEMON, 5100L, "voucher-uid-100"));

    check(result.spBefore() == 21 && result.spRefunded() == 9 && result.spAfter() == 30,
        "SP refund zero-error (21 + 9 = 30, historical id<=1 excluded)");
    check(result.apBefore() == 4 && result.apRefunded() == 6 && result.apAfter() == 10,
        "AP refund zero-error (4 + 6 = 10)");
    check(readSp(db, cid) == 30, "Persisted SP equals 30");
    check(AwakeningProgressionDao.read(db, cid).awakeningPoints() == 10, "Persisted AP equals 10");
    check(readClassId(db, cid) == CLASS_SWORD_DEMON, "game_character.class_id switched to Sword Demon");
    check(countRows(db, "SELECT COUNT(*) FROM character_inventory WHERE id=5100", 0L) == 0,
        "Single-stack voucher deleted from inventory");

    // Zero old Berserker skills across character_skill, character_protocol_skill, character_skill_event
    check(countRows(db, "SELECT COUNT(*) FROM character_skill WHERE character_id=? AND skill_id LIKE 'BK_%'", cid) == 0,
        "Zero Berserker rows in character_skill");
    check(countRows(db, "SELECT COUNT(*) FROM character_protocol_skill WHERE character_id=? AND skill_id LIKE 'BK_%'", cid) == 0,
        "Zero Berserker rows in character_protocol_skill");
    check(countRows(db, "SELECT COUNT(*) FROM character_skill_event WHERE character_id=? AND skill_id LIKE 'BK_%'", cid) == 0,
        "Zero Berserker rows in character_skill_event");
    check(countRows(db, "SELECT COUNT(*) FROM character_skill WHERE character_id=? AND skill_id='RoleSkill_Dash'", cid) == 1,
        "RoleSkill_Dash system skill preserved");
    check(countRows(db, "SELECT COUNT(*) FROM character_skill WHERE character_id=? AND skill_id='RoleSkillXFake'", cid) == 0,
        "Non-underscore RoleSkillXFake stripped via ESCAPE");
    check(countRows(db, "SELECT COUNT(*) FROM p12_character_skill_tab_snapshot WHERE character_id=?", cid) == 0,
        "Dual skill-tab snapshot rows cleared to 0");

    // Quick slots across BOTH skill_tab=0 and skill_tab=1: slots 1 & 5 removed on both tabs; slot 9 (potion) kept on both tabs
    check(result.clearedItemQuickSlots() == 4, "Cleared 4 invalid/conflicting item quick slots across all skill tabs");
    check(countRows(db, "SELECT COUNT(*) FROM character_item_quick_slot WHERE character_id=? AND slot IN (1,5)", cid) == 0,
        "Conflicting and consumed voucher quick slots deleted across all skill tabs");
    check(countRows(db, "SELECT COUNT(*) FROM character_item_quick_slot WHERE character_id=? AND slot=9 AND item_id='ITEM_POTION'", cid) == 2,
        "Valid non-conflicting potion quick slots preserved on both skill tabs");

    // New Sword Demon defaults (promotion_default_skill + InitialSkills + DefaultSkills) & auto-growth passive
    check(readSkillLevel(db, cid, "SD_DEFAULT_SLASH") == 1, "SD_DEFAULT_SLASH granted");
    check(readSkillLevel(db, cid, "SD_INITIAL_STANCE") == 1, "SD_INITIAL_STANCE granted");
    check(readSkillLevel(db, cid, "SD_PROMO_CORE") == 1, "SD_PROMO_CORE granted");
    check(readSkillLevel(db, cid, "SD_AUTO_PASSIVE") == 5, "SD_AUTO_PASSIVE synced to level 5");
    check(Integer.valueOf(5).equals(result.grantedSkillLevels().get("SD_AUTO_PASSIVE")),
        "Result.grantedSkillLevels carries real auto-passive level 5");
    check(Integer.valueOf(1).equals(result.grantedSkillLevels().get("SD_DEFAULT_SLASH")),
        "Result.grantedSkillLevels carries default skill level 1");
    check(result.protocolSkillOids().keySet().containsAll(
            Set.of("SD_DEFAULT_SLASH", "SD_INITIAL_STANCE", "SD_PROMO_CORE", "SD_AUTO_PASSIVE")),
        "Protocol OIDs generated for all new Sword Demon skills");
    check(countRows(db, "SELECT COUNT(*) FROM character_skill_event WHERE character_id=? AND skill_id='SD_DEFAULT_SLASH'", cid) == 1,
        "Sword Demon skill event persisted");
    check(result.resetMarkLastId() == readMaxSpendingId(db, cid) && result.resetMarkLastId() > 1L,
        "character_skill_reset_mark.last_id advanced by trigger");
    check(engine.lockTable().activeLockCount() == 0, "Zero leaked locks after migration");
    return result;
  }

  private static void verifyAntiDoubleRefundWithSkillResetSync(Database db, long cid)
      throws Exception {
    var channel = new EmbeddedChannel();
    try (Connection conn = db.open()) {
      Session session = new Session("l003-reset-check", channel, Stage.GAME);
      session.characterId((int) cid);
      session.villageEntry(true);
      session.combatPlayerHp(100);
      var resetReq = new ConsumableUseCodec.Request(1, 2);

      // Immediately using skill reset stone after migration must NOT refund any SP
      boolean rejectedNoPurchase = false;
      try {
        invokeSkillResetApplyIfReset(conn, session, resetReq);
      } catch (IllegalArgumentException expected) {
        rejectedNoPurchase = "No purchased levels to reset".equals(expected.getMessage());
      }
      check(rejectedNoPurchase, "SkillResetSync immediately after migration rejects with zero SP refund");
      check(readSp(db, cid) == 30, "SP remains 30 after blocked reset stone");
      check(readInventoryStack(db, 5101L) == 2, "Reset stone stack remains 2 when no SP to refund");

      // Now learn a new Sword Demon skill costing 3 SP, then reset -> must refund ONLY 3 SP
      new SkillLearningDao(db)
          .learn(cid, new SkillActionCodec.Request(0, List.of(target("SD_PAID_WAVE", 1))));
      check(readSp(db, cid) == 27, "New Sword Demon skill deducted 3 SP (30 -> 27)");
      invokeSkillResetApplyIfReset(conn, session, resetReq);
      check(readSp(db, cid) == 30, "SkillResetSync refunds only new 3 SP (27 -> 30), zero double refund");
      check(readInventoryStack(db, 5101L) == 1, "Reset stone stack decremented from 2 to 1");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyDualSkillTabAntiResurrection(Database db, long cid) throws Exception {
    check(
        countRows(db, "SELECT COUNT(*) FROM p12_character_skill_tab_snapshot WHERE character_id=?", cid) == 2,
        "Dual skill-tab snapshot seeded before migration");
    var engine = new L003SkillMigrationEngine(db);
    engine.migrate(new Request(cid, CLASS_BERSERKER, CLASS_SWORD_DEMON, 5600L, "voucher-uid-600"));
    check(
        countRows(db, "SELECT COUNT(*) FROM p12_character_skill_tab_snapshot WHERE character_id=?", cid) == 0,
        "Dual skill-tab snapshot cleared after migration");
    try (Connection conn = db.open()) {
      invokeSwapOnTabChange(conn, (int) cid, 0, 1);
      invokeSwapOnTabChange(conn, (int) cid, 1, 0);
    }
    check(
        countRows(db, "SELECT COUNT(*) FROM character_skill WHERE character_id=? AND skill_id LIKE 'BK_%'", cid) == 0,
        "Switching to secondary skill tab resurrects 0 old Berserker skills");
    check(
        countRows(db, "SELECT COUNT(*) FROM p12_character_skill_tab_snapshot WHERE character_id=? AND skill_id LIKE 'BK_%'", cid) == 0,
        "Snapshot table contains 0 old Berserker skills after tab switch");
  }

  private static void verifyResetThenMigrateApZeroErrorWithoutL089Table(Database db, long cid)
      throws Exception {
    var learner = new SkillLearningDao(db);
    learner.learn(
        cid,
        new SkillActionCodec.Request(
            0, List.of(target("BK_ACTIVE_SLASH", 3), target("BK_AWAKEN_FURY", 3))));
    check(readSp(db, cid) == 21, "Pre-reset SP deducted to 21");
    check(AwakeningProgressionDao.read(db, cid).awakeningPoints() == 4, "Pre-reset AP deducted to 4");

    var channel = new EmbeddedChannel();
    try (Connection conn = db.open()) {
      Session session = new Session("l003-ap-reset-nol089", channel, Stage.GAME);
      session.characterId((int) cid);
      session.villageEntry(true);
      session.combatPlayerHp(100);
      invokeSkillResetApplyIfReset(conn, session, new ConsumableUseCodec.Request(1, 2));
    } finally {
      channel.finishAndReleaseAll();
    }
    check(readSp(db, cid) == 30, "SkillResetSync restored SP to 30");
    check(AwakeningProgressionDao.read(db, cid).awakeningPoints() == 4,
        "SkillResetSync left 6 AP unrefunded while advancing character_skill_reset_mark");

    var engine = new L003SkillMigrationEngine(db);
    Result first =
        engine.migrate(new Request(cid, CLASS_BERSERKER, CLASS_SWORD_DEMON, 5500L, "voucher-uid-500-a"));
    check(first.spRefunded() == 0 && first.spAfter() == 30,
        "Reset-then-migrate SP refund is 0 (total 30)");
    check(first.apRefunded() == 6 && first.apAfter() == 10,
        "Reset-then-migrate AP refund is full 6 (4 -> 10) without L089 table");
    check(AwakeningProgressionDao.read(db, cid).awakeningPoints() == 10,
        "Persisted AP equals 10 after reset-then-migrate without L089 table");
    check(readWatermark(db, "l003_skill_ap_reset_mark", "last_id", cid) == readMaxSpendingId(db, cid),
        "L003 fallback AP watermark advanced to max spending id");

    // Learn 1 level of SD_AWAKEN_BLADE (1 SP, 2 AP), then migrate back -> must NOT double-refund earlier 6 AP
    learner.learn(cid, new SkillActionCodec.Request(0, List.of(target("SD_AWAKEN_BLADE", 1))));
    check(readSp(db, cid) == 29 && AwakeningProgressionDao.read(db, cid).awakeningPoints() == 8,
        "SD_AWAKEN_BLADE deducted 1 SP and 2 AP");
    Result second =
        engine.migrate(new Request(cid, CLASS_SWORD_DEMON, CLASS_BERSERKER, 5500L, "voucher-uid-500-b"));
    check(second.spRefunded() == 1 && second.spAfter() == 30,
        "Second migration refunded exact 1 SP");
    check(second.apRefunded() == 2 && second.apAfter() == 10,
        "Second migration refunded exact 2 AP with zero double-refund");
  }

  private static void verifyResetThenMigrateApZeroErrorWithL089Table(Path dir) throws Exception {
    Path l089DbFile = dir.resolve("l003-l089-ap-test.db");
    long cid = 700L;
    try (Database db = new Database(l089DbFile.toString())) {
      installSchemaAndSeed(db);
      try (Connection conn = db.open()) {
        seedCharacter(conn, cid, 5700L, 2, false);
        try (Statement st = conn.createStatement()) {
          st.execute("INSERT INTO character_inventory VALUES(5701,700,101,'ITEM_RESET_STONE',2,'','0',1,2,0)");
        }
      }
      var learner = new SkillLearningDao(db);
      learner.learn(
          cid,
          new SkillActionCodec.Request(
              0, List.of(target("BK_ACTIVE_SLASH", 3), target("BK_AWAKEN_FURY", 3))));
      try (Connection conn = db.open()) {
        L089_AwakeningPointConservationGuard.recordAwakeningSpend(
            conn, cid, Map.of("BK_ACTIVE_SLASH", 3, "BK_AWAKEN_FURY", 3), Map.of(), 6);
      }

      var channel = new EmbeddedChannel();
      try (Connection conn = db.open()) {
        Session session = new Session("l003-ap-reset-l089", channel, Stage.GAME);
        session.characterId((int) cid);
        session.villageEntry(true);
        session.combatPlayerHp(100);
        invokeSkillResetApplyIfReset(conn, session, new ConsumableUseCodec.Request(1, 2));
      } finally {
        channel.finishAndReleaseAll();
      }
      check(readSp(db, cid) == 30 && AwakeningProgressionDao.read(db, cid).awakeningPoints() == 4,
          "With L089 ledger: SkillResetSync restored SP=30 and left AP=4");

      var engine = new L003SkillMigrationEngine(db);
      Result first =
          engine.migrate(new Request(cid, CLASS_BERSERKER, CLASS_SWORD_DEMON, 5700L, "voucher-uid-700-a"));
      check(first.spRefunded() == 0 && first.spAfter() == 30,
          "With L089 ledger: reset-then-migrate SP refund is 0 (total 30)");
      check(first.apRefunded() == 6 && first.apAfter() == 10,
          "With L089 ledger: reset-then-migrate AP refund is full 6 (4 -> 10)");
      check(
          readWatermark(
                  db, L089_AwakeningPointConservationGuard.AP_CURSOR_TABLE, "last_refunded_id", cid)
              == readMaxSpendingId(db, cid),
          "With L089 ledger: l089_skill_ap_reset_cursor advanced to max spending id");

      // Second cycle: spend 1 SP + 2 AP on SD_AWAKEN_BLADE, record in L089 ledger, migrate back
      learner.learn(cid, new SkillActionCodec.Request(0, List.of(target("SD_AWAKEN_BLADE", 1))));
      try (Connection conn = db.open()) {
        L089_AwakeningPointConservationGuard.recordAwakeningSpend(
            conn, cid, Map.of("SD_AWAKEN_BLADE", 1), Map.of(), 2);
      }
      Result second =
          engine.migrate(new Request(cid, CLASS_SWORD_DEMON, CLASS_BERSERKER, 5700L, "voucher-uid-700-b"));
      check(second.spRefunded() == 1 && second.spAfter() == 30,
          "With L089 ledger: second migration refunded exact 1 SP");
      check(second.apRefunded() == 2 && second.apAfter() == 10,
          "With L089 ledger: second migration refunded exact 2 AP with zero double-refund");
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyPostCommitEmitsRealAutoPassiveLevel(
      Path dir, long cid, Result primaryResult) throws Exception {
    Path syncDbFile = dir.resolve("l003-post-commit-sync.db");
    var channel = new EmbeddedChannel();
    try (Database syncDb = new Database(syncDbFile.toString())) {
      syncDb.applySchema();
      try (Connection conn = syncDb.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_class_change(character_id INT NOT NULL,"
                + "quest_id TEXT NOT NULL,old_class TEXT NOT NULL,new_class TEXT NOT NULL,"
                + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,quest_id))");
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INT,skill_id TEXT,bonus_point INT DEFAULT 0,bonus_cooldown REAL DEFAULT 0,"
                + "catalapis_consume_count INT DEFAULT 0,overclock_point INT DEFAULT 0,UNIQUE(character_id,skill_id))");
      }
      SkillActionsMigration.apply(syncDb);
      try (Connection conn = syncDb.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS Skill(row_id INT,Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,"
                + "SkillDetailInfo_MaxLevel INT,SkillDetailInfo_MinLevelToLearn INT,SkillDetailInfo_LearnInterval INT,"
                + "SkillDetailInfo_LimitedLevel INT,SkillDetailInfo_SpToLearn INT,IncompatibleSkills TEXT,"
                + "BeAwakenToLearn TEXT,IsAwakeningSkill TEXT,IsDeadlySkill TEXT,IsOvercome TEXT,"
                + "SkillDetailInfo_AwakeningPointToLearn INT,SkillDetailInfo_TierAttackPowerToLearn INT,"
                + "IsCatalapisSkill TEXT,UseEventOptionInPvp TEXT,SkillDetailInfo_AutoLearnSkillLevel INT,SkillType TEXT)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS EventOptionInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,"
                + "SkillLevelRange TEXT,EventOptionIds TEXT,Id TEXT)");
        st.execute(
            "INSERT INTO Skill VALUES"
                + "(5,'SD_DEFAULT_SLASH','SWORD_DEMON','',10,1,1,0,2,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),"
                + "(6,'SD_INITIAL_STANCE','SWORD_DEMON','',5,1,1,0,1,'','false','false','false','false',0,0,'false','false',0,'PASSIVE'),"
                + "(7,'SD_PROMO_CORE','SWORD_DEMON','',5,1,1,0,1,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),"
                + "(8,'SD_AUTO_PASSIVE','SWORD_DEMON','',10,1,1,0,0,'','false','false','false','false',0,0,'false','false',5,'PASSIVE')");
      }
      long autoPassiveOid;
      long defaultSlashOid;
      try (Connection conn = syncDb.open()) {
        autoPassiveOid = (Long) SkillInstanceDao.value(conn, cid, "SD_AUTO_PASSIVE", 5).get("OidSkill");
        defaultSlashOid = (Long) SkillInstanceDao.value(conn, cid, "SD_DEFAULT_SLASH", 1).get("OidSkill");
      }
      try (GameContext ctx = createGameContext(ServerConfig.load(), syncDb)) {
        Session session = new Session("l003-skill-level-sync", channel, Stage.GAME);
        session.characterId((int) cid);
        session.playerSerial(777);
        var req =
            new L003PostCommitSync.SyncRequest(
                primaryResult.oldClassCode(),
                primaryResult.newClassCode(),
                primaryResult.spBefore(),
                primaryResult.spAfter(),
                primaryResult.removedSkills(),
                primaryResult.grantedSkills(),
                primaryResult.grantedSkillLevels(),
                List.of(),
                Map.of(),
                0,
                null,
                false,
                null,
                null,
                null,
                null,
                System.currentTimeMillis());
        invokePublishSkillAndQuickSlotFrames(ctx, session, (int) cid, req);

        Map<Long, Long> emittedLevelsByOid = new LinkedHashMap<>();
        for (Packet packet : drainPackets(channel)) {
          if (packet.opcode() != L003PostCommitSync.OP_SKILL_LEVEL) {
            continue;
          }
          var decoded = ActorInventoryNativeCodec.decode(L003PostCommitSync.OP_SKILL_LEVEL, packet.body());
          List<Map<String, Object>> skills = (List<Map<String, Object>>) decoded.values().get("Skills");
          if (skills != null && !skills.isEmpty()) {
            Map<String, Object> val = (Map<String, Object>) skills.get(0).get("Value");
            long oid = ((Number) val.get("OidSkill")).longValue();
            long lvl = ((Number) val.get("Level")).longValue();
            emittedLevelsByOid.put(oid, lvl);
          }
        }
        check(Long.valueOf(5L).equals(emittedLevelsByOid.get(autoPassiveOid)),
            "OP_SKILL_LEVEL emits SD_AUTO_PASSIVE at real level 5 instead of hardcoded 1");
        check(Long.valueOf(1L).equals(emittedLevelsByOid.get(defaultSlashOid)),
            "OP_SKILL_LEVEL emits SD_DEFAULT_SLASH at level 1");
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyFullRollbackOnFailure(Database db, long cid) throws Exception {
    var learner = new SkillLearningDao(db);
    learner.learn(
        cid,
        new SkillActionCodec.Request(
            0, List.of(target("BK_ACTIVE_SLASH", 2), target("BK_AWAKEN_FURY", 1))));
    int spBefore = readSp(db, cid);
    int apBefore = AwakeningProgressionDao.read(db, cid).awakeningPoints();
    long markBefore = readResetMark(db, cid);

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TRIGGER l003_fail_inject BEFORE INSERT ON character_class_change"
              + " WHEN NEW.character_id="
              + cid
              + " BEGIN SELECT RAISE(ABORT, 'injected l003 failure'); END");
    }
    boolean failed = false;
    var engine = new L003SkillMigrationEngine(db);
    try {
      engine.migrate(new Request(cid, CLASS_BERSERKER, CLASS_SWORD_DEMON, 5200L, "voucher-uid-200"));
    } catch (IllegalStateException expected) {
      failed = true;
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DROP TRIGGER IF EXISTS l003_fail_inject");
      }
    }
    check(failed, "Injected mid-transaction failure aborted migration");
    check(readClassId(db, cid) == CLASS_BERSERKER, "Rollback kept class_id=BERSERKER");
    check(readSp(db, cid) == spBefore, "Rollback kept SP unchanged");
    check(AwakeningProgressionDao.read(db, cid).awakeningPoints() == apBefore, "Rollback kept AP unchanged");
    check(readInventoryStack(db, 5200L) == 1, "Rollback kept voucher intact");
    check(readResetMark(db, cid) == markBefore, "Rollback kept reset watermark unchanged");
    check(readSkillLevel(db, cid, "BK_AWAKEN_FURY") == 1, "Rollback kept Berserker awakening skill");
    check(countRows(db, "SELECT COUNT(*) FROM character_protocol_skill WHERE character_id=? AND skill_id='BK_AWAKEN_FURY'", cid) == 1,
        "Rollback kept Berserker protocol skill");
    check(countRows(db, "SELECT COUNT(*) FROM character_skill_event WHERE character_id=? AND skill_id='BK_AWAKEN_FURY'", cid) == 1,
        "Rollback kept Berserker skill event");
    check(countRows(db, "SELECT COUNT(*) FROM character_class_change WHERE character_id=?", cid) == 0,
        "Rollback left zero character_class_change rows");
    check(engine.lockTable().activeLockCount() == 0, "Rollback leaked zero character locks");
  }

  private static void verify32ThreadConcurrentReplay(
      Database db,
      long cid,
      long voucherInvId,
      int initialVoucherStack,
      long lockTimeoutMs,
      String voucherUid)
      throws Exception {
    var learner = new SkillLearningDao(db);
    learner.learn(
        cid,
        new SkillActionCodec.Request(
            0, List.of(target("BK_ACTIVE_SLASH", 2), target("BK_AWAKEN_FURY", 2))));
    var lockTable = new L003CharacterLockTable();
    var engine = new L003SkillMigrationEngine(db, lockTable, lockTimeoutMs);

    int threads = 32;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(threads);
    AtomicInteger succeeded = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    AtomicReference<Throwable> unexpected = new AtomicReference<>();

    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      for (int i = 0; i < threads; i++) {
        pool.submit(
            () -> {
              ready.countDown();
              try {
                start.await();
                engine.migrate(
                    new Request(cid, CLASS_BERSERKER, CLASS_SWORD_DEMON, voucherInvId, voucherUid));
                succeeded.incrementAndGet();
              } catch (Rejected expectedReject) {
                rejected.incrementAndGet();
              } catch (Throwable err) {
                unexpected.compareAndSet(null, err);
              } finally {
                done.countDown();
              }
            });
      }
      check(ready.await(5, TimeUnit.SECONDS), "All 32 worker threads ready");
      start.countDown();
      check(done.await(15, TimeUnit.SECONDS), "All 32 worker threads completed");
    } finally {
      pool.shutdownNow();
    }

    if (unexpected.get() != null) {
      throw new AssertionError("Unexpected error in 32-thread replay", unexpected.get());
    }
    check(succeeded.get() == 1 && rejected.get() == 31,
        "32-thread replay strictly 1 success / 31 rejected (got "
            + succeeded.get() + "/" + rejected.get() + ")");
    int expectedRemainingStack = initialVoucherStack - 1;
    check(readInventoryStack(db, voucherInvId) == expectedRemainingStack,
        "Voucher debited strictly once with no negative stack");
    check(readClassId(db, cid) == CLASS_SWORD_DEMON, "Character switched to Sword Demon");
    check(readSp(db, cid) == 30 && AwakeningProgressionDao.read(db, cid).awakeningPoints() == 10,
        "32-thread replay refunded exact SP=30 and AP=10");
    check(countRows(db, "SELECT COUNT(*) FROM character_class_change WHERE character_id=?", cid) == 1,
        "Strictly 1 character_class_change row recorded");
    check(countRows(db, "SELECT COUNT(*) FROM character_skill WHERE character_id=? AND skill_id LIKE 'BK_%'", cid) == 0,
        "Zero Berserker passives/skills overlapping Sword Demon");
    check(readSkillLevel(db, cid, "SD_AUTO_PASSIVE") == 5,
        "Sword Demon auto-growth passive initialized cleanly");
    check(lockTable.activeLockCount() == 0, "Zero leaked locks after 32-thread contention");
  }

  private static void verifyReconnectPersistenceConsistency(
      Path dbFile, long cid, Result expected) throws Exception {
    try (Database reopened = new Database(dbFile.toString())) {
      check(readClassId(reopened, cid) == expected.newClassId(),
          "Reconnect: class_id persisted");
      check(readSp(reopened, cid) == expected.spAfter(),
          "Reconnect: SP persisted identically");
      check(AwakeningProgressionDao.read(reopened, cid).awakeningPoints() == expected.apAfter(),
          "Reconnect: AP persisted identically");
      check(readResetMark(reopened, cid) >= expected.resetMarkLastId(),
          "Reconnect: reset watermark persisted");
      for (Map.Entry<String, Long> entry : expected.protocolSkillOids().entrySet()) {
        long persistedOid = readProtocolOid(reopened, cid, entry.getKey());
        check(persistedOid == entry.getValue() && persistedOid > 0L,
            "Reconnect: protocol OID matches for " + entry.getKey());
      }
      check(countRows(reopened, "SELECT COUNT(*) FROM character_skill WHERE character_id=? AND skill_id LIKE 'BK_%'", cid) == 0,
          "Reconnect: zero old class skills");
      check(countRows(reopened, "SELECT COUNT(*) FROM character_item_quick_slot WHERE character_id=? AND slot=9 AND item_id='ITEM_POTION'", cid) == 2,
          "Reconnect: valid quick slots persisted on both skill tabs");
    }
  }

  private static void invokeSwapOnTabChange(
      Connection conn, int characterId, int oldTab, int newTab) throws Exception {
    Class<?> clazz = Class.forName("org.jfzr.feature.SkillTabSnapshotStore");
    Method method =
        clazz.getDeclaredMethod("swapOnTabChange", Connection.class, int.class, int.class, int.class);
    method.setAccessible(true);
    try {
      method.invoke(null, conn, characterId, oldTab, newTab);
    } catch (InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw new RuntimeException(wrapped.getCause());
    }
  }

  private static void invokePublishSkillAndQuickSlotFrames(
      GameContext ctx, Session session, int cid, L003PostCommitSync.SyncRequest req)
      throws Exception {
    Method method =
        L003PostCommitSync.class.getDeclaredMethod(
            "publishSkillAndQuickSlotFrames",
            GameContext.class,
            Session.class,
            int.class,
            L003PostCommitSync.SyncRequest.class);
    method.setAccessible(true);
    try {
      method.invoke(null, ctx, session, cid, req);
    } catch (InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw new RuntimeException(wrapped.getCause());
    }
  }

  private static GameContext createGameContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    List<Packet> out = new ArrayList<>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        byte[] body = new byte[length - 6];
        data.readBytes(body);
        out.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return out;
  }

  private static long readWatermark(Database db, String table, String column, long cid)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE((SELECT " + column + " FROM " + table + " WHERE character_id=?),0)")) {
      ps.setLong(1, cid);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void invokeSkillResetApplyIfReset(
      Connection conn, Session session, ConsumableUseCodec.Request req) throws Exception {
    Class<?> clazz = Class.forName("org.jfzr.feature.SkillResetSync");
    Method method =
        clazz.getDeclaredMethod(
            "applyIfReset", Connection.class, Session.class, ConsumableUseCodec.Request.class);
    method.setAccessible(true);
    try {
      method.invoke(null, conn, session, req);
    } catch (InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw new RuntimeException(wrapped.getCause());
    }
  }

  private static void installSchemaAndSeed(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      String ddl = """
          CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INT,exp INT DEFAULT 0,class_id INT,updated_at TEXT);
          CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,skill_points INT,updated_at TEXT);
          CREATE TABLE ClassInfo(row_id INT,Id TEXT,ClassType TEXT,ActionListId TEXT,IsCreateableClass TEXT,DefaultSkills TEXT,InitialSkills TEXT);
          CREATE TABLE Skill(row_id INT,Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,SkillDetailInfo_MaxLevel INT,
            SkillDetailInfo_MinLevelToLearn INT,SkillDetailInfo_LearnInterval INT,SkillDetailInfo_LimitedLevel INT,
            SkillDetailInfo_SpToLearn INT,IncompatibleSkills TEXT,BeAwakenToLearn TEXT,IsAwakeningSkill TEXT,
            IsDeadlySkill TEXT,IsOvercome TEXT,SkillDetailInfo_AwakeningPointToLearn INT,SkillDetailInfo_TierAttackPowerToLearn INT,
            IsCatalapisSkill TEXT,UseEventOptionInPvp TEXT,SkillDetailInfo_AutoLearnSkillLevel INT,SkillType TEXT);
          CREATE TABLE OverrideSkillInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillLevelRange TEXT,SpToLearn INT);
          CREATE TABLE PrecedingSkill(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillId TEXT,Level INT);
          CREATE TABLE EventOptionInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillLevelRange TEXT,EventOptionIds TEXT,Id TEXT);
          CREATE TABLE skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INT);
          CREATE TABLE character_skill(character_id INT,skill_id TEXT,level INT,source TEXT,slot_order INT,
            created_at TEXT,updated_at TEXT,PRIMARY KEY(character_id,skill_id));
          CREATE TABLE p12_character_skill_tab_snapshot(character_id INT NOT NULL,skill_tab_index INT NOT NULL CHECK(skill_tab_index IN (0, 1)),
            skill_id TEXT NOT NULL,level INT NOT NULL,source TEXT NOT NULL,slot_order INT,updated_at TEXT,
            PRIMARY KEY(character_id,skill_tab_index,skill_id));
          CREATE TABLE character_skill_growth_event(character_id INT,skill_id TEXT,old_level INT,new_level INT);
          CREATE TABLE character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT,character_id INT,skill_id TEXT,
            bonus_point INT DEFAULT 0,bonus_cooldown REAL DEFAULT 0,catalapis_consume_count INT DEFAULT 0,
            overclock_point INT DEFAULT 0,UNIQUE(character_id,skill_id));
          CREATE TABLE character_class_change(character_id INT NOT NULL,quest_id TEXT NOT NULL,old_class TEXT NOT NULL,
            new_class TEXT NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,quest_id));
          CREATE TABLE promotion_default_skill(class_id TEXT NOT NULL,skill_id TEXT NOT NULL);
          CREATE TABLE promotion_default_quick_slot(class_id TEXT NOT NULL,slot INT NOT NULL,skill_id TEXT NOT NULL,PRIMARY KEY(class_id,slot));
          CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INT,item_row_id INT,item_id TEXT,
            stack_count INT,option_choice TEXT,expire_time TEXT,tab INT,slot_index INT,equipped INT);
          CREATE TABLE ItemInfo(row_id INT,Id TEXT,InventoryTab TEXT,UsableInfo_UseEffect TEXT);
          CREATE TABLE inventory_tab_map(tab_value INT,code TEXT,scope TEXT);
          CREATE TABLE consumable_item_definition(item_id TEXT,definition_xml TEXT);
          CREATE TABLE character_inventory_expansion(character_id INT,paid_expand_level INT);
          CREATE TABLE InventoryExtendLevelInfo(src_file TEXT,ExpandLevel INT,SlotSize INT,CashInventoryNumber INT);
          """;
      for (String sql : ddl.split(";")) {
        if (!sql.isBlank()) {
          st.execute(sql);
        }
      }
    }
    // Apply real SkillActionsMigration to install character_skill_spending, character_skill_reset_mark,
    // character_skill_event, character_item_quick_slot, and trigger skill_reset_on_promotion!
    SkillActionsMigration.apply(db);

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      String seed = """
          INSERT INTO ClassInfo VALUES
            (2,'BERSERKER','2','WARRIOR','false','BK_DEFAULT_RAGE',''),
            (3,'SWORD_DEMON','3','WARRIOR','false','SD_DEFAULT_SLASH','SD_INITIAL_STANCE');
          INSERT INTO promotion_default_skill VALUES('SWORD_DEMON','SD_PROMO_CORE');
          INSERT INTO promotion_default_quick_slot VALUES('SWORD_DEMON',1,'SD_DEFAULT_SLASH');
          INSERT INTO Skill VALUES
            (1,'BK_DEFAULT_RAGE','BERSERKER','',5,1,1,0,1,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),
            (2,'BK_ACTIVE_SLASH','BERSERKER','',10,1,1,0,2,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),
            (3,'BK_AUTO_PASSIVE','BERSERKER','',10,1,1,0,0,'','false','false','false','false',0,0,'false','false',5,'PASSIVE'),
            (4,'BK_AWAKEN_FURY','BERSERKER','',5,65,1,0,1,'','true','true','false','false',2,0,'true','false',0,'ACTIVE'),
            (5,'SD_DEFAULT_SLASH','SWORD_DEMON','',10,1,1,0,2,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),
            (6,'SD_INITIAL_STANCE','SWORD_DEMON','',5,1,1,0,1,'','false','false','false','false',0,0,'false','false',0,'PASSIVE'),
            (7,'SD_PROMO_CORE','SWORD_DEMON','',5,1,1,0,1,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),
            (8,'SD_AUTO_PASSIVE','SWORD_DEMON','',10,1,1,0,0,'','false','false','false','false',0,0,'false','false',5,'PASSIVE'),
            (9,'SD_PAID_WAVE','SWORD_DEMON','',5,1,1,0,3,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),
            (10,'RoleSkillXFake','BERSERKER','',5,1,1,0,1,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),
            (11,'SD_AWAKEN_BLADE','SWORD_DEMON','',5,65,1,0,1,'','true','true','false','false',2,0,'true','false',0,'ACTIVE');
          INSERT INTO skill_level_growth_rule VALUES('BK_AUTO_PASSIVE',1),('SD_AUTO_PASSIVE',1);
          INSERT INTO EventOptionInfo VALUES
            (1,'Skill','4','(1,5)','EV_BK_FURY',''),
            (2,'Skill','5','(1,10)','EV_SD_SLASH',''),
            (3,'Event','','','','EV_BK_FURY'),
            (4,'Event','','','','EV_SD_SLASH');
          INSERT INTO inventory_tab_map VALUES(1,'OWNED_CONSUMABLES','ROLE');
          INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,16,0);
          INSERT INTO ItemInfo VALUES
            (101,'ITEM_RESET_STONE','OWNED_CONSUMABLES','RESET_SKILLS'),
            (102,'ITEM_CLASS_VOUCHER','OWNED_CONSUMABLES','CLASS_CHANGE'),
            (103,'ITEM_POTION','OWNED_CONSUMABLES','HEAL');
          INSERT INTO consumable_item_definition VALUES
            ('ITEM_RESET_STONE','<item><UsableInfo><UseEffect value="RESET_SKILLS"/></UsableInfo></item>');
          """;
      for (String sql : seed.split(";")) {
        if (!sql.isBlank()) {
          st.execute(sql);
        }
      }
      seedCharacter(conn, 100L, 5100L, 1, true);
      seedCharacter(conn, 200L, 5200L, 1, false);
      seedCharacter(conn, 300L, 5300L, 1, false);
      seedCharacter(conn, 400L, 5400L, 5, false);
      seedCharacter(conn, 500L, 5500L, 2, false);
      seedCharacter(conn, 600L, 5600L, 1, false);
    }
  }

  private static void seedCharacter(
      Connection conn, long cid, long voucherInvId, int voucherStack, boolean withHistoricalReset)
      throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("INSERT INTO game_character VALUES(" + cid + ",70,0," + CLASS_BERSERKER + ",'2026-01-01 00:00:00')");
      st.execute("INSERT INTO character_progression VALUES(" + cid + ",30,'2026-01-01 00:00:00')");
      st.execute("INSERT INTO character_skill VALUES(" + cid + ",'RoleSkill_Dash',1,'system',NULL,'2026-01-01','2026-01-01')");
      st.execute("INSERT INTO character_skill VALUES(" + cid + ",'BK_DEFAULT_RAGE',1,'initial',1,'2026-01-01','2026-01-01')");
      st.execute("INSERT INTO character_inventory VALUES(" + voucherInvId + "," + cid + ",102,'ITEM_CLASS_VOUCHER'," + voucherStack + ",'','0',1,1,0)");
      if (cid == 100L) {
        st.execute("INSERT INTO character_skill VALUES(100,'RoleSkillXFake',1,'learned',NULL,'2026-01-01','2026-01-01')");
        st.execute("INSERT INTO p12_character_skill_tab_snapshot VALUES(100,0,'BK_ACTIVE_SLASH',3,'learned',2,'2026-01-01'),(100,1,'BK_AWAKEN_FURY',3,'learned',3,'2026-01-01')");
        st.execute("INSERT INTO character_inventory VALUES(5101,100,101,'ITEM_RESET_STONE',2,'','0',1,2,0)");
        st.execute("INSERT INTO character_inventory VALUES(5102,100,103,'ITEM_POTION',5,'','0',1,4,0)");
        st.execute("INSERT INTO character_item_quick_slot VALUES(100,0,1,'ITEM_POTION'),(100,0,5,'ITEM_CLASS_VOUCHER'),(100,0,9,'ITEM_POTION'),(100,1,1,'ITEM_POTION'),(100,1,5,'ITEM_CLASS_VOUCHER'),(100,1,9,'ITEM_POTION')");
      }
      if (cid == 500L) {
        st.execute("INSERT INTO character_inventory VALUES(5501,500,101,'ITEM_RESET_STONE',2,'','0',1,2,0)");
      }
      if (cid == 600L) {
        st.execute("INSERT INTO p12_character_skill_tab_snapshot VALUES(600,0,'BK_ACTIVE_SLASH',2,'learned',2,'2026-01-01'),(600,1,'BK_AWAKEN_FURY',2,'learned',3,'2026-01-01')");
      }
      if (withHistoricalReset) {
        st.execute("INSERT INTO character_skill_spending(id,character_id,skill_id,old_level,new_level,sp_cost) VALUES(1," + cid + ",'BK_ACTIVE_SLASH',0,2,99)");
        st.execute("INSERT INTO character_skill_reset_mark(character_id,last_id) VALUES(" + cid + ",1)");
      }
    }
    AwakeningProgressionDao.setAwakened(conn, cid, true);
    AwakeningProgressionDao.setAwakeningPoints(conn, cid, 10);
    SkillGrowthDao.synchronize(conn, cid);
    SkillInstanceDao.value(conn, cid, "BK_DEFAULT_RAGE", 1);
    SkillInstanceDao.value(conn, cid, "BK_AUTO_PASSIVE", 5);
  }

  private static SkillActionCodec.Target target(String skillId, int level) {
    return new SkillActionCodec.Target(SkillInstanceDao.hash(skillId), level, 0);
  }

  private static int readSp(Database db, long cid) throws Exception {
    try (Connection conn = db.open()) {
      return CharacterProgressionDao.state(conn, cid).skillPoints();
    }
  }

  private static int readClassId(Database db, long cid) throws SQLException {
    return queryInt(db, "SELECT class_id FROM game_character WHERE id=?", cid);
  }

  private static int readSkillLevel(Database db, long cid, String skillId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT level FROM character_skill WHERE character_id=? AND skill_id=?")) {
      ps.setLong(1, cid);
      ps.setString(2, skillId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long readProtocolOid(Database db, long cid, String skillId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT oid FROM character_protocol_skill WHERE character_id=? AND skill_id=?")) {
      ps.setLong(1, cid);
      ps.setString(2, skillId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int readInventoryStack(Database db, long invId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id=?")) {
      ps.setLong(1, invId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long readResetMark(Database db, long cid) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT COALESCE((SELECT last_id FROM character_skill_reset_mark WHERE character_id=?),0)")) {
      ps.setLong(1, cid);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long readMaxSpendingId(Database db, long cid) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT COALESCE(MAX(id),0) FROM character_skill_spending WHERE character_id=?")) {
      ps.setLong(1, cid);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int countRows(Database db, String sql, long param) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      if (sql.contains("?")) {
        ps.setLong(1, param);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int queryInt(Database db, String sql, long param) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "Expected row for " + sql);
        return rs.getInt(1);
      }
    }
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("FAILED: " + label);
    }
    checks++;
  }
}
