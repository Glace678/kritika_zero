// 【模块职责】验证地面掉落局内序列号解耦、按副本/角色事务清理及旧库迁移回填。
// 【上游入口与下游输出】独立运行于隔离临时 SQLite 数据库，调用 MonsterLootDao 与 MonsterLootMigration。
// 【线程模型与不变量】每组用例使用独立临时库；全局主键超限时局内序号仍从 1 起分配且拾取幂等。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用合成测试数据，不访问真实存档或静态库。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.MonsterLootMigration;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.GroundLootCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.PacketWriter;

public final class MonsterLootLifecycleRegression {
  private MonsterLootLifecycleRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("monster_loot_lifecycle_");
    try {
      verifyGlobalIdOverflowDoesNotBlock(tempDir.resolve("case1_overflow.db"));
      verifyPurgeRunIsolation(tempDir.resolve("case2_purge_run.db"));
      verifyPurgeCharacterIsolation(tempDir.resolve("case3_purge_char.db"));
      verifyLegacyMigrationAndStalePurge(tempDir.resolve("case4_migration_stale.db"));
      verifyPickupDistanceAndRetry(tempDir.resolve("case5_distance.db"));
      verifyNonFiniteCoordinatesRejected(tempDir.resolve("case6_nonfinite.db"));
      verifyConcurrentAndReplayConservation(tempDir.resolve("case7_concurrent.db"));
      verifyOverflowAndFullBagRollbackRetry(tempDir.resolve("case8_rollback.db"));
      verifyPickupEntryVisibilityAndPosition(tempDir.resolve("case9_entry"));
      verifyPersonalBankPossessionLimitBlocksGroundClaim(tempDir.resolve("case5_bank_limit.db"));
      verifyAttributedDropIsolatesFromPlainStack(tempDir.resolve("case10_attributed_drop.db"));
      verifyPlainDropIsolatesFromAttributedStacks(tempDir.resolve("case11_plain_drop.db"));
      verifyAttributedAndIsolatedFullBagRollbackRetry(tempDir.resolve("case12_fullbag_isolated.db"));
      verifyForgedMonsterPositionAndAnchorDriftBlocked(tempDir.resolve("case10_forged_monster"));
      verifyPlayerTeleportPickupBlocked(tempDir.resolve("case11_player_teleport"));
      verifyLegitimateComboPushAndWalkPickup(tempDir.resolve("case12_legit_flow"));
      verifyGroundLootStackGradeEnhanceAndStatusIsolation(
          tempDir.resolve("case13_stack_isolation.db"));
      verifyCombinedBypassChainBlocked(tempDir.resolve("case14_combined_bypass"));
      verifyPickupSessionSnapshotAndPublishGuards(tempDir.resolve("case15_session_snapshot"));
      System.out.println("PASS: MonsterLootLifecycleRegression all checks passed");
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteRecursively(tempDir);
    }
  }

  private static void verifyGlobalIdOverflowDoesNotBlock(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedRuntimeSchema(db);
      exec(db,
          "INSERT INTO game_character VALUES(11, 100)",
          "INSERT INTO monster_ground_loot(id,character_id,run_id,sector_id,npc_serial,ordinal,"
              + "run_serial,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level)"
              + " VALUES(536870912,99,'seed','sec0',1,0,1,'Gold',1,1,'LOW','',0,0,0,0,0)",
          "DELETE FROM monster_ground_loot WHERE id=536870912");
      check(scalar(db, "SELECT seq FROM sqlite_sequence WHERE name='monster_ground_loot'")
          == 536870912L, "sqlite_sequence seed failed");

      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(13));
      List<MonsterLootDao.Ground> drops =
          dao.death(11L, "run-overflow", "St1", "NORMAL", "sec1", 200, "Mob1", 1f, 2f, 3f);
      check(!drops.isEmpty(), "expected at least one drop");
      var first = drops.get(0);
      check(first.id() > 536870911L, "expected global id > 536870911, got " + first.id());
      check(first.runSerial() == 1, "expected runSerial == 1, got " + first.runSerial());
      check(first.serial() == MonsterLootDao.SERIAL_BASE + 1,
          "expected serial 1610612737, got " + first.serial());

      var restored = dao.ground(11L, "run-overflow", "sec1");
      check(restored.size() == drops.size() && restored.get(0).serial() == first.serial(),
          "restored ground serial mismatch");

      var claim = dao.claim(11L, "run-overflow", "sec1", first.serial());
      check(claim.result() == 0 && !claim.replay(), "first claim failed: " + claim.result());
      var replay = dao.claim(11L, "run-overflow", "sec1", first.serial());
      check(replay.result() == 0 && replay.replay(), "replay claim must be idempotent");
      check(replay.afterGold() == claim.afterGold(), "replay must not double-grant gold");
      System.out.println("  [OK] Case 1: global id > 536870911 with run_serial=1 & idempotent claim");
    }
  }

  private static void verifyPurgeRunIsolation(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedRuntimeSchema(db);
      exec(db, "INSERT INTO game_character VALUES(11, 100)");
      var item = new MonsterLootDao.Item("TestGem", 1, 0L, "HIGH", Map.of("atk", 12.5), 3);
      persistSampleRun(db, 11L, "run-old", "sec1", 101, item);
      var activeDrops = persistSampleRun(db, 11L, "run-active", "sec1", 102, item);

      var dao = new MonsterLootDao(db, new Random(7));
      int deleted = dao.purgeRun(11L, "run-old");
      check(deleted > 0, "purgeRun should delete rows");
      check(scalar(db, "SELECT count(*) FROM monster_loot_death WHERE run_id='run-old'") == 0,
          "run-old death receipt remained");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE run_id='run-old'") == 0,
          "run-old ground loot remained");
      check(scalar(db, "SELECT count(*) FROM monster_ground_status WHERE loot_id NOT IN"
          + " (SELECT id FROM monster_ground_loot)") == 0, "orphan status remained");

      check(scalar(db, "SELECT count(*) FROM monster_loot_death WHERE run_id='run-active'") == 1,
          "run-active death receipt was harmed");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE run_id='run-active'") == 1,
          "run-active ground loot was harmed");
      check(scalar(db, "SELECT count(*) FROM monster_ground_status") == 1,
          "run-active status was harmed");

      var claim = dao.claim(11L, "run-active", "sec1", activeDrops.get(0).serial());
      check(claim.result() == 0 && !claim.replay(), "run-active claim should succeed");
      System.out.println("  [OK] Case 2: purgeRun removes run-old and preserves run-active");
    }
  }

  private static void verifyPurgeCharacterIsolation(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedRuntimeSchema(db);
      exec(db, "INSERT INTO game_character VALUES(11, 100),(22, 200)");
      var item = new MonsterLootDao.Item("TestGem", 1, 0L, "HIGH", Map.of("atk", 9.0), 1);
      persistSampleRun(db, 11L, "run-1", "sec1", 101, item);
      persistSampleRun(db, 11L, "run-2", "sec1", 102, item);
      persistSampleRun(db, 22L, "run-1", "sec1", 101, item);

      var dao = new MonsterLootDao(db, new Random(7));
      dao.purgeCharacter(11L);
      check(scalar(db, "SELECT count(*) FROM monster_loot_death WHERE character_id=11") == 0,
          "char 11 death remained");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE character_id=11") == 0,
          "char 11 ground remained");
      check(scalar(db, "SELECT count(*) FROM monster_ground_status") == 1,
          "expected only char 22 status to remain");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE character_id=22") == 1,
          "char 22 ground was harmed");
      check(scalar(db, "SELECT count(*) FROM monster_loot_death WHERE character_id=22") == 1,
          "char 22 death was harmed");
      System.out.println("  [OK] Case 3: purgeCharacter clears target character and keeps others");
    }
  }

  private static void verifyLegacyMigrationAndStalePurge(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      String expired = LocalDateTime.now().minusHours(2).toString();
      String pending = LocalDateTime.now().plusHours(24).toString();
      exec(db,
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY,delete_at TEXT)",
          "INSERT INTO game_character VALUES(1,NULL),(2,'" + pending + "'),(3,'" + expired + "')",
          "CREATE TABLE monster_loot_import(source TEXT PRIMARY KEY)",
          "INSERT INTO monster_loot_import VALUES('enabled-cn-v1')",
          "CREATE TABLE monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT,source TEXT)",
          "CREATE TABLE monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT,source TEXT)",
          "CREATE TABLE monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT,source TEXT)",
          "CREATE TABLE monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
          "CREATE TABLE monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER,drop_count INTEGER)",
          "CREATE TABLE monster_loot_death(character_id INTEGER,run_id TEXT,sector_id TEXT,npc_serial INTEGER,npc_id TEXT)",
          "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,"
              + "run_id TEXT,sector_id TEXT,npc_serial INTEGER,ordinal INTEGER,item_id TEXT,"
              + "quantity INTEGER,gold INTEGER,grade TEXT,status_xml TEXT,x REAL,y REAL,z REAL,"
              + "npc_rank INTEGER,enhance_level INTEGER DEFAULT 0,state TEXT DEFAULT 'GROUND',inventory_id INTEGER)",
          "CREATE TABLE monster_ground_status(loot_id INTEGER,status_key TEXT,value REAL)",
          "INSERT INTO monster_ground_loot(character_id,run_id,sector_id,npc_serial,ordinal,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank) VALUES"
              + "(1,'r1','s1',1,0,'Gold',1,5,'LOW','',0,0,0,0),"
              + "(1,'r1','s1',1,1,'Gold',1,6,'LOW','',0,0,0,0),"
              + "(2,'r1','s1',1,0,'Gold',1,7,'LOW','',0,0,0,0),"
              + "(3,'r1','s1',1,0,'Gold',1,8,'LOW','',0,0,0,0),"
              + "(999,'r1','s1',1,0,'Gold',1,9,'LOW','',0,0,0,0)",
          "INSERT INTO monster_ground_status VALUES(4,'k',1.0),(5,'k',2.0),(8888,'orphan',3.0)",
          "INSERT INTO monster_loot_death VALUES(1,'r1','s1',1,'M'),(2,'r1','s1',1,'M'),"
              + "(3,'r1','s1',1,'M'),(999,'r1','s1',1,'M')");

      MonsterLootMigration.apply(db, dbPath.getParent().toString());
      check(scalar(db, "SELECT run_serial FROM monster_ground_loot WHERE id=1") == 1, "backfill #1");
      check(scalar(db, "SELECT run_serial FROM monster_ground_loot WHERE id=2") == 2, "backfill #2");
      check(scalar(db, "SELECT run_serial FROM monster_ground_loot WHERE id=3") == 1, "backfill #3");

      var dao = new MonsterLootDao(db, new Random(7));
      dao.purgeStaleCharacters();
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE character_id IN (1,2)") == 3,
          "active & pending-delete characters must survive");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE character_id IN (3,999)") == 0,
          "expired & orphaned characters must be purged");
      check(scalar(db, "SELECT count(*) FROM monster_loot_death WHERE character_id IN (3,999)") == 0,
          "expired & orphaned deaths must be purged");
      check(scalar(db, "SELECT count(*) FROM monster_ground_status") == 0,
          "expired & orphaned statuses must be purged");
      System.out.println("  [OK] Case 4: legacy migration backfill & stale character purge");
    }
  }

  private static void verifyPickupDistanceAndRetry(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedRuntimeSchema(db);
      exec(db, "INSERT INTO game_character VALUES(11, 100)");
      var goldItem = new MonsterLootDao.Item("Gold", 1, 75L, "LOW", Map.of(), 0);
      var gemItem = new MonsterLootDao.Item("TestGem", 2, 0L, "HIGH", Map.of("atk", 5.0), 1);
      var drops = persistDropsAt(db, 11L, "run-dist", "sec1", 301, 100f, 10f, 200f,
          List.of(goldItem, gemItem));
      int goldSerial = drops.get(0).serial();
      int gemSerial = drops.get(1).serial();
      var dao = new MonsterLootDao(db, new Random(19));

      var farHoriz = dao.claim(11L, "run-dist", "sec1", goldSerial, 600f, 10f, 200f);
      check(farHoriz.result() == 2 && !farHoriz.replay(), "horizontal out-of-range must reject");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 100L, "gold mutated on horiz reject");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE state='GROUND'") == 2,
          "ground state mutated on horiz reject");

      var farVert = dao.claim(11L, "run-dist", "sec1", gemSerial, 100f, 500f, 200f);
      check(farVert.result() == 2 && !farVert.replay(), "vertical out-of-range must reject");
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=11") == 0,
          "inventory mutated on vertical reject");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE state='GROUND'") == 2,
          "ground state mutated on vertical reject");

      var nearGold = dao.claim(11L, "run-dist", "sec1", goldSerial, 350f, 120f, 200f);
      check(nearGold.result() == 0 && !nearGold.replay() && nearGold.afterGold() == 175L,
          "in-range gold claim should succeed");
      var nearGem = dao.claim(11L, "run-dist", "sec1", gemSerial, 100f, 10f, 500f);
      check(nearGem.result() == 0 && !nearGem.replay(), "in-range item claim should succeed");
      check(scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=11") == 2,
          "in-range item stack count mismatch");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE state='PICKED'") == 2,
          "both drops must be PICKED");
      System.out.println("  [OK] Case 5: horizontal/vertical distance reject preserves GROUND & in-range succeeds");
    }
  }

  private static void verifyNonFiniteCoordinatesRejected(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedRuntimeSchema(db);
      exec(db, "INSERT INTO game_character VALUES(11, 100)");
      var goldItem = new MonsterLootDao.Item("Gold", 1, 50L, "LOW", Map.of(), 0);
      var drops = persistDropsAt(db, 11L, "run-nan", "sec1", 302, 10f, 0f, 10f, List.of(goldItem));
      int serial = drops.get(0).serial();
      var dao = new MonsterLootDao(db, new Random(23));

      check(dao.claim(11L, "run-nan", "sec1", serial, Float.NaN, 0f, 10f).result() == 2,
          "NaN X must be rejected");
      check(dao.claim(11L, "run-nan", "sec1", serial, 10f, Float.POSITIVE_INFINITY, 10f).result() == 2,
          "+Infinity Y must be rejected");
      check(dao.claim(11L, "run-nan", "sec1", serial, 10f, 0f, Float.NEGATIVE_INFINITY).result() == 2,
          "-Infinity Z must be rejected");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 100L, "non-finite claim mutated gold");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE state='GROUND'") == 1,
          "non-finite claim mutated ground state");
      System.out.println("  [OK] Case 6: non-finite coordinates rejected without DB mutation");
    }
  }

  private static void verifyConcurrentAndReplayConservation(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedRuntimeSchema(db);
      exec(db, "INSERT INTO game_character VALUES(11, 100)");
      var goldItem = new MonsterLootDao.Item("Gold", 1, 80L, "LOW", Map.of(), 0);
      var gemItem = new MonsterLootDao.Item("TestGem", 3, 0L, "HIGH", Map.of("atk", 7.0), 2);
      var drops = persistDropsAt(db, 11L, "run-race", "sec1", 303, 50f, 0f, 50f,
          List.of(goldItem, gemItem));
      int goldSerial = drops.get(0).serial();
      int gemSerial = drops.get(1).serial();
      var dao = new MonsterLootDao(db, new Random(29));

      var pool = Executors.newFixedThreadPool(2);
      try {
        for (int serial : new int[] {goldSerial, gemSerial}) {
          var ready = new CountDownLatch(2);
          var go = new CountDownLatch(1);
          Callable<MonsterLootDao.Claim> task = () -> {
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            return dao.claim(11L, "run-race", "sec1", serial, 60f, 0f, 60f);
          };
          Future<MonsterLootDao.Claim> f1 = pool.submit(task);
          Future<MonsterLootDao.Claim> f2 = pool.submit(task);
          check(ready.await(5, TimeUnit.SECONDS), "workers did not start");
          go.countDown();
          var c1 = f1.get(10, TimeUnit.SECONDS);
          var c2 = f2.get(10, TimeUnit.SECONDS);
          check(c1.result() == 0 && c2.result() == 0, "concurrent claim must succeed/replay cleanly");
          check(c1.replay() != c2.replay(), "exactly one concurrent request must be primary grant");
        }
      } finally {
        pool.shutdownNow();
      }

      var farReplay = dao.claim(11L, "run-race", "sec1", goldSerial, 9000f, 0f, 9000f);
      check(farReplay.result() == 0 && farReplay.replay(), "post-pickup replay must remain idempotent");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 180L,
          "gold conservation violated on concurrent/replay claims");
      check(scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=11") == 3,
          "item conservation violated on concurrent/replay claims");
      System.out.println("  [OK] Case 7: concurrent dual claims & far replay conserve gold and items");
    }
  }

  private static void verifyOverflowAndFullBagRollbackRetry(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedRuntimeSchema(db);
      exec(db,
          "INSERT INTO game_character VALUES(11, " + (Integer.MAX_VALUE - 5) + ")",
          "INSERT INTO ItemInfo VALUES(2,'LimitedGem',1,1,'HIGH','BAG',100)",
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,enhance_level)"
              + " VALUES(11,1,0,1001,0,'LimitedGem',2,'HIGH',100,1,0,1,'',0)");
      var goldItem = new MonsterLootDao.Item("Gold", 1, 20L, "LOW", Map.of(), 0);
      var limitedItem = new MonsterLootDao.Item("LimitedGem", 1, 0L, "HIGH", Map.of(), 0);
      var drops = persistDropsAt(db, 11L, "run-cap", "sec1", 304, 20f, 0f, 20f,
          List.of(goldItem, limitedItem));
      int goldSerial = drops.get(0).serial();
      int itemSerial = drops.get(1).serial();
      var dao = new MonsterLootDao(db, new Random(31));

      var goldOverflow = dao.claim(11L, "run-cap", "sec1", goldSerial, 25f, 0f, 25f);
      check(goldOverflow.result() == 3 && !goldOverflow.replay(), "gold overflow must return 3");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=11") == Integer.MAX_VALUE - 5L,
          "gold overflow mutated gold");

      var bagFull = dao.claim(11L, "run-cap", "sec1", itemSerial, 25f, 0f, 25f);
      check(bagFull.result() == 3 && !bagFull.replay(), "full bag / possession cap must return 3");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE state='GROUND'") == 2,
          "rollback must keep both drops in GROUND state");

      exec(db,
          "UPDATE game_character SET gold=500 WHERE id=11",
          "DELETE FROM character_inventory WHERE character_id=11");
      var goldRetry = dao.claim(11L, "run-cap", "sec1", goldSerial, 25f, 0f, 25f);
      check(goldRetry.result() == 0 && goldRetry.afterGold() == 520L, "gold retry should succeed");
      var itemRetry = dao.claim(11L, "run-cap", "sec1", itemSerial, 25f, 0f, 25f);
      check(itemRetry.result() == 0, "item retry should succeed after freeing capacity");
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=11") == 1,
          "item retry must persist 1 row");
      System.out.println("  [OK] Case 8: gold overflow & full-bag rollback keep GROUND and allow retry");
    }
  }

  private static void verifyPickupEntryVisibilityAndPosition(Path dir) throws Exception {
    Files.createDirectories(dir);
    Path dbPath = dir.resolve("entry.db");
    Path resDir = Files.createDirectories(dir.resolve("res"));
    var config = new org.jfzr.config.ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resDir.toString(), org.jfzr.config.ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        org.jfzr.balance.SoloBalance.VANILLA);
    var db = new Database(dbPath.toString(), org.jfzr.balance.SoloBalance.VANILLA);
    var channel = new io.netty.channel.embedded.EmbeddedChannel();
    org.jfzr.game.GameContext ctx = null;
    try {
      db.applySchema();
      exec(db,
          "INSERT INTO account(id,login,password_hash) VALUES(1,'loot_entry','x')",
          "INSERT INTO game_character(id,account_id,slot_index,name,gold) VALUES(11,1,0,'loot_entry',100)",
          "CREATE TABLE IF NOT EXISTS monster_loot_death(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
              + "sector_id TEXT NOT NULL,npc_serial INTEGER NOT NULL,npc_id TEXT NOT NULL,"
              + "PRIMARY KEY(character_id,run_id,sector_id,npc_serial))",
          "CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT NOT NULL,"
              + "npc_serial INTEGER NOT NULL,ordinal INTEGER NOT NULL,run_serial INTEGER,"
              + "item_id TEXT NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,"
              + "grade TEXT NOT NULL,status_xml TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,"
              + "z REAL NOT NULL,npc_rank INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "state TEXT NOT NULL DEFAULT 'GROUND',inventory_id INTEGER,"
              + "UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal),"
              + "UNIQUE(character_id,run_id,run_serial))",
          "CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER NOT NULL REFERENCES"
              + " monster_ground_loot(id) ON DELETE CASCADE,status_key TEXT NOT NULL,"
              + "value REAL NOT NULL,PRIMARY KEY(loot_id,status_key))");
      var goldItem = new MonsterLootDao.Item("Gold", 1, 40L, "LOW", Map.of(), 0);
      var drops = persistDropsAt(db, 11L, "run-entry", "sec1", 401, 100f, 5f, 100f, List.of(goldItem));
      int serial = drops.get(0).serial();
      var ctor = org.jfzr.game.GameContext.class.getDeclaredConstructor(
          org.jfzr.config.ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, db);
      var quests = new org.jfzr.game.QuestSync(ctx);
      var session = new org.jfzr.session.Session("loot-entry", channel, org.jfzr.session.Stage.GAME);
      session.characterId(11);
      session.villageEntry(false);
      session.dungeonRunId("run-entry");
      session.combatSector("sec1");
      session.combatPlayerHp(100.0);
      byte[] request = new PacketWriter().u32(serial).toByteArray();

      session.scenePosition(new float[] {100f, 5f, 100f});
      org.jfzr.game.MonsterLootSync.pickup(ctx, quests, session, request);
      checkRejectedFrame(channel, serial, "unseen actor");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 100L, "unseen pickup mutated gold");

      session.markLootActorSent(serial);
      session.scenePosition(null);
      org.jfzr.game.MonsterLootSync.pickup(ctx, quests, session, request);
      checkRejectedFrame(channel, serial, "null scenePosition");

      session.scenePosition(new float[] {900f, 5f, 100f});
      org.jfzr.game.MonsterLootSync.pickup(ctx, quests, session, request);
      checkRejectedFrame(channel, serial, "out-of-range scenePosition");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE state='GROUND'") == 1,
          "rejected entry pickup mutated ground state");

      session.scenePosition(new float[] {120f, 5f, 120f});
      org.jfzr.game.MonsterLootSync.pickup(ctx, quests, session, request);
      var opcodes = drainOpcodes(channel);
      check(opcodes.contains(51373) && opcodes.contains(63424),
          "valid entry pickup must emit result 51373 and remove 63424, got " + opcodes);
      check(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 140L,
          "valid entry pickup did not grant gold");
      System.out.println("  [OK] Case 9: MonsterLootSync.pickup guards visibility, position, and range");
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
    }
  }

  private static void checkRejectedFrame(
      io.netty.channel.embedded.EmbeddedChannel channel, int serial, String label) {
    channel.runPendingTasks();
    var opcodes = new ArrayList<Integer>();
    byte[] resultBody = null;
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof io.netty.buffer.ByteBuf buf)) {
        continue;
      }
      try {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        for (int off = 0; off + 6 <= bytes.length; ) {
          int len = (bytes[off] & 255) | ((bytes[off + 1] & 255) << 8);
          if (len < 6 || len > bytes.length - off) {
            break;
          }
          int op = (bytes[off + 4] & 255) | ((bytes[off + 5] & 255) << 8);
          opcodes.add(op);
          if (op == 51373) {
            resultBody = Arrays.copyOfRange(bytes, off + 6, off + len);
          }
          off += len;
        }
      } finally {
        buf.release();
      }
    }
    check(opcodes.equals(List.of(51373)), label + " expected only 51373, got " + opcodes);
    check(Arrays.equals(resultBody, GroundLootCodec.result(serial, 2)),
        label + " must return GroundLootCodec result 2");
  }

  private static List<Integer> drainOpcodes(io.netty.channel.embedded.EmbeddedChannel channel) {
    channel.runPendingTasks();
    var opcodes = new ArrayList<Integer>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof io.netty.buffer.ByteBuf buf)) {
        continue;
      }
      try {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        for (int off = 0; off + 6 <= bytes.length; ) {
          int len = (bytes[off] & 255) | ((bytes[off + 1] & 255) << 8);
          if (len < 6 || len > bytes.length - off) {
            break;
          }
          opcodes.add((bytes[off + 4] & 255) | ((bytes[off + 5] & 255) << 8));
          off += len;
        }
      } finally {
        buf.release();
      }
    }
    return opcodes;
  }

  private static List<MonsterLootDao.Ground> persistDropsAt(
      Database db, long charId, String runId, String sector, int npcSerial,
      float x, float y, float z, List<MonsterLootDao.Item> items) throws Exception {
    try (Connection conn = db.open(); var txn = WriteTxn.withFiveSecondWait(conn)) {
      GroundLootPersistence.recordDeath(conn, charId, runId, sector, npcSerial, "Mob1");
      var drops = GroundLootPersistence.persistGroundDrops(
          conn, charId, runId, sector, npcSerial, x, y, z, 0, items);
      txn.commit();
      return drops;
    }
  }

  private static List<MonsterLootDao.Ground> persistSampleRun(
      Database db, long charId, String runId, String sector, int npcSerial,
      MonsterLootDao.Item item) throws Exception {
    try (Connection conn = db.open(); var txn = WriteTxn.withFiveSecondWait(conn)) {
      GroundLootPersistence.recordDeath(conn, charId, runId, sector, npcSerial, "Mob1");
      var drops = GroundLootPersistence.persistGroundDrops(
          conn, charId, runId, sector, npcSerial, 1f, 2f, 3f, 0, List.of(item));
      txn.commit();
      return drops;
    }
  }

  private static void seedRuntimeSchema(Database db) throws Exception {
    String npcXml = "<item><Rank value=\"NORMAL\"/><ClassType value=\"WARRIOR\"/><Level value=\"10\"/>"
        + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"BY_NPC_ITEM_LIST\"/>"
        + "<ItemDropCount value=\"1\"/><DropNothingProbability value=\"0\"/><Items>"
        + "<item><Id value=\"TestGem\"/><Probability value=\"100\"/></item></Items></ItemDropInfo></item>";
    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INTEGER,"
            + "MaxPossessionLimit INTEGER,Grade TEXT,InventoryTab TEXT,EquipInfo_MaxDurability INTEGER)",
        "CREATE TABLE inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)",
        "INSERT INTO inventory_tab_map VALUES('BAG',1,'ACCOUNT')",
        "INSERT INTO ItemInfo VALUES(1,'TestGem',10,0,'HIGH','BAG',100)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,"
            + "slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER,"
            + "item_id TEXT,item_row_id INTEGER,grade TEXT,durability INTEGER,stack_count INTEGER,"
            + "equipped INTEGER,tab INTEGER,option_choice TEXT,enhance_level INTEGER DEFAULT 0)",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,"
            + "value REAL,source TEXT,PRIMARY KEY(instance_id,kind,status_key))",
        "CREATE TABLE character_quest(character_id INTEGER,quest_id TEXT,state TEXT)",
        "CREATE TABLE quest_rule_definition(quest_id TEXT,category TEXT,level INTEGER,definition_xml TEXT)",
        "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Level INTEGER,"
            + "ItemDropRule_Id TEXT,ItemDropRule_EquipableItemLevelRange TEXT)",
        "INSERT INTO StageInfo VALUES(1,'St1',10,'R1','(1,10)')",
        "CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,Ignorable TEXT,"
            + "AiScript TEXT,HpGaugeLine TEXT)",
        "INSERT INTO Npc VALUES(1,'Mob1','Goblin','false','AI_Normal','1')",
        "CREATE TABLE monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER)",
        "INSERT INTO monster_loot_rank VALUES('NORMAL',0)",
        "CREATE TABLE monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
        "INSERT INTO monster_loot_gold VALUES('Basis',10),('Increment',5),('WARRIOR',1)",
        "CREATE TABLE monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT)",
        "CREATE TABLE monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "INSERT INTO monster_loot_npc_definition VALUES('Mob1','" + npcXml + "')",
        "INSERT INTO monster_loot_npc VALUES('Mob1','" + npcXml + "')",
        "CREATE TABLE monster_loot_death(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
            + "sector_id TEXT NOT NULL,npc_serial INTEGER NOT NULL,npc_id TEXT NOT NULL,"
            + "PRIMARY KEY(character_id,run_id,sector_id,npc_serial))",
        "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT NOT NULL,"
            + "npc_serial INTEGER NOT NULL,ordinal INTEGER NOT NULL,run_serial INTEGER,"
            + "item_id TEXT NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,"
            + "grade TEXT NOT NULL,status_xml TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,"
            + "z REAL NOT NULL,npc_rank INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "state TEXT NOT NULL DEFAULT 'GROUND',inventory_id INTEGER,"
            + "UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal),"
            + "UNIQUE(character_id,run_id,run_serial))",
        "CREATE TABLE monster_ground_status(loot_id INTEGER NOT NULL REFERENCES"
            + " monster_ground_loot(id) ON DELETE CASCADE,status_key TEXT NOT NULL,"
            + "value REAL NOT NULL,PRIMARY KEY(loot_id,status_key))");
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.execute(sql);
      }
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement(); var rows = stmt.executeQuery(sql)) {
      check(rows.next(), "missing scalar row for: " + sql);
      return rows.getLong(1);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
        }
      });
    }
  }

  private static void verifyPersonalBankPossessionLimitBlocksGroundClaim(Path dbPath)
      throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedRuntimeSchema(db);
      exec(db,
          "INSERT INTO game_character VALUES(11, 100)",
          "INSERT INTO ItemInfo VALUES(2,'UniqueRelic',1,1,'EPIC','BAG',100)",
          "CREATE TABLE p8_bank_item(id INTEGER PRIMARY KEY AUTOINCREMENT,owner_id INTEGER NOT NULL,"
              + "category INTEGER NOT NULL,page INTEGER NOT NULL,slot INTEGER NOT NULL,"
              + "item_row_id INTEGER NOT NULL,item_id TEXT NOT NULL,stack_count INTEGER NOT NULL)",
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES(11,0,0,0,2,'UniqueRelic',1)");

      var dropItem = new MonsterLootDao.Item("UniqueRelic", 1, 0L, "EPIC", Map.of(), 0);
      var drops = persistSampleRun(db, 11L, "run-limit", "sec1", 105, dropItem);
      var dao = new MonsterLootDao(db, new Random(7));
      var claim = dao.claim(11L, "run-limit", "sec1", drops.get(0).serial());
      check(claim.result() == 3 && !claim.replay() && claim.changes().isEmpty(),
          "ground claim exceeding MaxPossessionLimit via personal bank must return result=3, got "
              + claim.result());
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE id=" + drops.get(0).id()
          + " AND state='GROUND'") == 1, "rejected ground drop must remain in GROUND state");
      check(scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory"
          + " WHERE character_id=11 AND item_id='UniqueRelic'") == 0,
          "rejected ground claim must not insert into character_inventory");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 100L,
          "rejected ground claim must not mutate gold");
      System.out.println("  [OK] Case 5: personal bank stock blocks ground loot claim via MaxPossessionLimit");
    }
  }

  private static String scalarText(Database db, String sql) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement(); var rows = stmt.executeQuery(sql)) {
      check(rows.next(), "missing text row for: " + sql);
      return rows.getString(1);
    }
  }

  private static void verifyAttributedDropIsolatesFromPlainStack(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedRuntimeSchema(db);
      exec(db,
          "INSERT INTO game_character VALUES(11, 100)",
          "INSERT INTO ItemInfo VALUES(3,'StackHerb',10,0,'LOW','BAG',100)",
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,enhance_level)"
              + " VALUES(11,1,0,2001,0,'StackHerb',3,'LOW',100,5,0,1,'',0)");
      long existingId = scalar(db, "SELECT id FROM character_inventory WHERE character_id=11 AND slot_index=0");

      var highDrop = new MonsterLootDao.Item("StackHerb", 1, 0L, "LEGEND", Map.of("atk", 77.0), 9);
      var drops = persistSampleRun(db, 11L, "run-iso-pos", "sec1", 501, highDrop);
      var dao = new MonsterLootDao(db, new Random(41));
      var claim = dao.claim(11L, "run-iso-pos", "sec1", drops.get(0).serial());
      check(claim.result() == 0 && !claim.replay(), "attributed drop claim should succeed");
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=11 AND item_id='StackHerb'") == 2,
          "attributed drop must allocate a separate slot instead of merging into plain stack");

      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=" + existingId) == 5,
          "existing plain stack count must remain 5");
      check("LOW".equals(scalarText(db, "SELECT grade FROM character_inventory WHERE id=" + existingId)),
          "existing plain stack grade must remain LOW");
      check(scalar(db, "SELECT enhance_level FROM character_inventory WHERE id=" + existingId) == 0,
          "existing plain stack enhance_level must remain 0");
      check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=" + existingId) == 0,
          "existing plain stack must not receive ground instance status");

      long newId = scalar(db,
          "SELECT id FROM character_inventory WHERE character_id=11 AND item_id='StackHerb' AND id<>" + existingId);
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=" + newId) == 1,
          "new attributed slot count must be 1");
      check("LEGEND".equals(scalarText(db, "SELECT grade FROM character_inventory WHERE id=" + newId)),
          "new attributed slot grade must be LEGEND");
      check(scalar(db, "SELECT enhance_level FROM character_inventory WHERE id=" + newId) == 9,
          "new attributed slot enhance_level must be 9");
      check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=" + newId
          + " AND status_key='atk'") == 1, "new attributed slot must persist instance status");
      System.out.println("  [OK] Case 10: (+9, LEGEND) drop isolates into new slot and preserves existing (+0, LOW) stack");
    }
  }

  private static void verifyPlainDropIsolatesFromAttributedStacks(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedRuntimeSchema(db);
      exec(db,
          "INSERT INTO game_character VALUES(11, 100)",
          "INSERT INTO ItemInfo VALUES(3,'StackHerb',10,0,'LOW','BAG',100)",
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,enhance_level)"
              + " VALUES"
              + "(11,1,0,3001,0,'StackHerb',3,'LOW',100,5,0,1,'',5),"
              + "(11,2,1,3002,0,'StackHerb',3,'LOW',100,3,0,1,'',0),"
              + "(11,3,2,3003,0,'StackHerb',3,'EPIC',100,2,0,1,'',0)");
      long enhancedId = scalar(db, "SELECT id FROM character_inventory WHERE character_id=11 AND slot_index=0");
      long statusId = scalar(db, "SELECT id FROM character_inventory WHERE character_id=11 AND slot_index=1");
      long epicId = scalar(db, "SELECT id FROM character_inventory WHERE character_id=11 AND slot_index=2");
      exec(db,
          "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source)"
              + " VALUES(" + statusId + ",'STATUS','crit',12.5,'monster-loot')");

      var plainDrop = new MonsterLootDao.Item("StackHerb", 1, 0L, "LOW", Map.of(), 0);
      var drops = persistSampleRun(db, 11L, "run-iso-rev", "sec1", 502, plainDrop);
      var dao = new MonsterLootDao(db, new Random(43));
      var claim = dao.claim(11L, "run-iso-rev", "sec1", drops.get(0).serial());
      check(claim.result() == 0 && !claim.replay(), "plain drop claim should succeed");
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=11 AND item_id='StackHerb'") == 4,
          "plain drop must allocate a new slot rather than merging into enhanced/status/non-default grade stacks");

      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=" + enhancedId) == 5
          && scalar(db, "SELECT enhance_level FROM character_inventory WHERE id=" + enhancedId) == 5,
          "existing (+5) stack must remain 5 (+5)");
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=" + statusId) == 3,
          "existing status-bearing stack must remain 3");
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=" + epicId) == 2
          && "EPIC".equals(scalarText(db, "SELECT grade FROM character_inventory WHERE id=" + epicId)),
          "existing EPIC stack must remain 2 (EPIC)");

      long newPlainId = scalar(db, "SELECT id FROM character_inventory WHERE character_id=11 AND slot_index=3");
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=" + newPlainId) == 1
          && scalar(db, "SELECT enhance_level FROM character_inventory WHERE id=" + newPlainId) == 0
          && "LOW".equals(scalarText(db, "SELECT grade FROM character_inventory WHERE id=" + newPlainId)),
          "new plain slot must be 1 (+0, LOW)");

      // Legacy DB compatibility: NULL or blank grade on a plain (+0) stack should still merge normally.
      exec(db, "UPDATE character_inventory SET grade=NULL WHERE id=" + newPlainId);
      var secondPlain = persistSampleRun(db, 11L, "run-iso-legacy", "sec1", 503, plainDrop);
      var legacyClaim = dao.claim(11L, "run-iso-legacy", "sec1", secondPlain.get(0).serial());
      check(legacyClaim.result() == 0 && !legacyClaim.replay(), "legacy null-grade merge claim should succeed");
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=11 AND item_id='StackHerb'") == 4,
          "legacy null-grade plain stack must merge without splitting");
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=" + newPlainId) == 2,
          "legacy null-grade plain stack must top up to 2");
      check(scalar(db, "SELECT grade IS NULL FROM character_inventory WHERE id=" + newPlainId) == 1,
          "topped-up existing slot must not be overwritten by applyGroundItemMetadata");
      System.out.println("  [OK] Case 11: plain (+0) drop isolates from (+5)/status/EPIC stacks & merges with legacy NULL-grade stack");
    }
  }

  private static void verifyAttributedAndIsolatedFullBagRollbackRetry(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedRuntimeSchema(db);
      int cap = org.jfzr.feature.FeatureConfig.INVENTORY_CAP;
      exec(db,
          "INSERT INTO game_character VALUES(11, 100)",
          "INSERT INTO ItemInfo VALUES(3,'StackHerb',10,0,'LOW','BAG',100)",
          "INSERT INTO ItemInfo VALUES(4,'FillerRock',1,0,'LOW','BAG',100)",
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,enhance_level)"
              + " VALUES(11,1,0,4001,0,'StackHerb',3,'LOW',100,5,0,1,'',0)");
      for (int slot = 1; slot < cap; slot++) {
        exec(db,
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
                + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,enhance_level)"
                + " VALUES(11," + (slot + 1) + "," + slot + "," + (4100 + slot)
                + ",0,'FillerRock',4,'LOW',100,1,0,1,'',0)");
      }

      var highDrop = new MonsterLootDao.Item("StackHerb", 1, 0L, "LEGEND", Map.of(), 9);
      var dropsHigh = persistSampleRun(db, 11L, "run-full-high", "sec1", 601, highDrop);
      var dao = new MonsterLootDao(db, new Random(47));
      var fullHigh = dao.claim(11L, "run-full-high", "sec1", dropsHigh.get(0).serial());
      check(fullHigh.result() == 3 && !fullHigh.replay() && fullHigh.changes().isEmpty(),
          "full bag attributed drop must return result=3, got " + fullHigh.result());
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE id=" + dropsHigh.get(0).id()
          + " AND state='GROUND'") == 1, "full bag attributed drop must stay GROUND");
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=11 AND slot_index=0") == 5
          && scalar(db, "SELECT enhance_level FROM character_inventory WHERE character_id=11 AND slot_index=0") == 0,
          "full bag rollback must leave existing (+0, LOW) stack untouched");

      // Switch slot 0 to (+5, LOW) so plain (+0) drop cannot top up and must also roll back on full bag.
      exec(db, "UPDATE character_inventory SET enhance_level=5 WHERE character_id=11 AND slot_index=0");
      var plainDrop = new MonsterLootDao.Item("StackHerb", 1, 0L, "LOW", Map.of(), 0);
      var dropsPlain = persistSampleRun(db, 11L, "run-full-plain", "sec1", 602, plainDrop);
      var fullPlain = dao.claim(11L, "run-full-plain", "sec1", dropsPlain.get(0).serial());
      check(fullPlain.result() == 3 && !fullPlain.replay() && fullPlain.changes().isEmpty(),
          "full bag plain drop against (+5) stack must return result=3, got " + fullPlain.result());
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE id=" + dropsPlain.get(0).id()
          + " AND state='GROUND'") == 1, "full bag plain drop must stay GROUND");
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=11 AND slot_index=0") == 5
          && scalar(db, "SELECT enhance_level FROM character_inventory WHERE character_id=11 AND slot_index=0") == 5,
          "full bag rollback must leave existing (+5) stack untouched");

      // Free two filler slots and verify both drops succeed cleanly on retry.
      exec(db, "DELETE FROM character_inventory WHERE character_id=11 AND slot_index IN (1,2)");
      var retryHigh = dao.claim(11L, "run-full-high", "sec1", dropsHigh.get(0).serial());
      var retryPlain = dao.claim(11L, "run-full-plain", "sec1", dropsPlain.get(0).serial());
      check(retryHigh.result() == 0 && retryPlain.result() == 0,
          "both isolated drops must succeed after freeing bag slots");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE state='PICKED'") == 2,
          "both drops must transition to PICKED on retry");
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=11 AND slot_index=0") == 5
          && scalar(db, "SELECT enhance_level FROM character_inventory WHERE character_id=11 AND slot_index=0") == 5,
          "original (+5) stack must remain intact after retries");
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=11 AND item_id='StackHerb'"
          + " AND grade='LEGEND' AND enhance_level=9 AND stack_count=1") == 1,
          "retried (+9, LEGEND) drop must persist in dedicated slot");
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=11 AND item_id='StackHerb'"
          + " AND grade='LOW' AND enhance_level=0 AND stack_count=1") == 1,
          "retried (+0, LOW) drop must persist in dedicated slot");
      System.out.println("  [OK] Case 12: full-bag rollback preserves GROUND for both isolation paths & retries cleanly");
    }
  }
  private static void verifyForgedMonsterPositionAndAnchorDriftBlocked(Path dir) throws Exception {
    Files.createDirectories(dir);
    Path dbPath = dir.resolve("forged_monster.db");
    Path resDir = Files.createDirectories(dir.resolve("res"));
    var db = new Database(dbPath.toString(), org.jfzr.balance.SoloBalance.VANILLA);
    var channel = new io.netty.channel.embedded.EmbeddedChannel();
    org.jfzr.game.GameContext ctx = null;
    try {
      seedEntryContextSchema(db);
      NpcClassifier.bindDatabase(db);
      ctx = newGameContext(dbPath, resDir, db);
      var quests = new org.jfzr.game.QuestSync(ctx);
      var session = newCombatSession("adv-monster", channel, 11, 1001, "run-adv-m", "St1", "sec1");
      session.scenePosition(new float[] {100f, 5f, 100f});
      session.questNpc(5001, "Mob1");

      org.jfzr.game.MonsterLootSync.noteSpawn(ctx, session, waveSpawnPacket(5001, 5000f, 5000f));
      float[] anchored = session.lootPosition(5001);
      check(anchored != null && anchored[0] == 5000f && anchored[1] == 5f && anchored[2] == 5000f,
          "spawn anchor should be (5000, 5, 5000)");

      org.jfzr.game.MonsterLootSync.notePosition(session, positionPacketA8B2(5001, 100f, 5f, 100f));
      checkPositionEquals(session.lootPosition(5001), 5000f, 5f, 5000f, "forged 0xA8B2 must be rejected");

      org.jfzr.game.MonsterLootSync.notePosition(session, positionPacket1E82(5001, 100f, 5f, 100f));
      checkPositionEquals(session.lootPosition(5001), 5000f, 5f, 5000f, "forged 0x1E82 must be rejected");

      org.jfzr.game.MonsterLootSync.notePosition(session, positionPacketA8B2(5001, Float.NaN, 5f, 100f));
      org.jfzr.game.MonsterLootSync.notePosition(
          session, positionPacketA8B2(5001, 100f, Float.POSITIVE_INFINITY, 100f));
      checkPositionEquals(session.lootPosition(5001), 5000f, 5f, 5000f, "non-finite 0xA8B2 must be rejected");

      for (int step = 1; step <= 10; step++) {
        float nextX = 5000f - step * 300f;
        org.jfzr.game.MonsterLootSync.notePosition(session, positionPacketA8B2(5001, nextX, 5f, 5000f));
      }
      float[] afterDrift = session.lootPosition(5001);
      double driftFromAnchor = Math.hypot((double) afterDrift[0] - 5000.0, (double) afterDrift[2] - 5000.0);
      check(driftFromAnchor <= 1200.01, "multi-step drag exceeded anchor drift cap: " + driftFromAnchor);

      session.noteQuestDeath(5001);
      org.jfzr.game.MonsterLootSync.drain(ctx, session);
      drainOpcodes(channel);
      var drops = new MonsterLootDao(db).ground(11L, "run-adv-m", "sec1");
      check(!drops.isEmpty(), "expected drops after monster death");
      for (var drop : drops) {
        byte[] req = new PacketWriter().u32(drop.serial()).toByteArray();
        org.jfzr.game.MonsterLootSync.pickup(ctx, quests, session, req);
        checkRejectedFrame(channel, drop.serial(), "remote pickup after forged monster move");
      }
      check(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 100L,
          "gold must remain unchanged after rejected remote pickup");
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=11") == 0L,
          "inventory must remain empty after rejected remote pickup");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE state='GROUND'") == drops.size(),
          "all drops must remain GROUND");
      System.out.println("  [OK] Case 10: forged 0xA8B2/0x1E82, non-finite & multi-step monster drag blocked");
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
    }
  }

  private static void verifyPlayerTeleportPickupBlocked(Path dir) throws Exception {
    Files.createDirectories(dir);
    Path dbPath = dir.resolve("player_teleport.db");
    Path resDir = Files.createDirectories(dir.resolve("res"));
    var db = new Database(dbPath.toString(), org.jfzr.balance.SoloBalance.VANILLA);
    var channelA = new io.netty.channel.embedded.EmbeddedChannel();
    var channelB = new io.netty.channel.embedded.EmbeddedChannel();
    org.jfzr.game.GameContext ctx = null;
    org.jfzr.session.Session sessionA = null;
    try {
      check(!org.jfzr.fairplay.FairPlayReportBridge.enforceReportsEnabled(),
          "default jfzr.p9.enforceReports should be false");
      seedEntryContextSchema(db);
      var goldItem = new MonsterLootDao.Item("Gold", 1, 500L, "LOW", Map.of(), 0);
      var drops = persistDropsAt(db, 11L, "run-adv-tp", "sec1", 5002, 5000f, 5f, 5000f, List.of(goldItem));
      int serial = drops.get(0).serial();
      byte[] request = new PacketWriter().u32(serial).toByteArray();

      ctx = newGameContext(dbPath, resDir, db);
      var quests = new org.jfzr.game.QuestSync(ctx);

      sessionA = newCombatSession("adv-tp-fp", channelA, 11, 2001, "run-adv-tp", "St1", "sec1");
      sessionA.markLootActorSent(serial);
      sessionA.scenePosition(new float[] {100f, 5f, 100f});
      org.jfzr.fairplay.FairPlayReportBridge.checkPosition(db, sessionA, new float[] {100f, 5f, 100f}, 1000L);
      org.jfzr.fairplay.FairPlayReportBridge.checkPosition(db, sessionA, new float[] {5000f, 5f, 5000f}, 1050L);
      sessionA.scenePosition(new float[] {5000f, 5f, 5000f});
      org.jfzr.game.MonsterLootSync.pickup(ctx, quests, sessionA, request);
      checkRejectedFrame(channelA, serial, "fairplay teleport pickup");

      var sessionB = newCombatSession("adv-tp-guard", channelB, 11, 2002, "run-adv-tp", "St1", "sec1");
      sessionB.markLootActorSent(serial);
      sessionB.scenePosition(new float[] {100f, 5f, 100f});
      org.jfzr.game.MonsterLootSync.notePosition(sessionB, positionPacketA8B2(2002, 100f, 5f, 100f));
      org.jfzr.game.MonsterLootSync.notePosition(sessionB, positionPacketA8B2(2002, 5000f, 5f, 5000f));
      sessionB.scenePosition(new float[] {5000f, 5f, 5000f});
      org.jfzr.game.MonsterLootSync.pickup(ctx, quests, sessionB, request);
      checkRejectedFrame(channelB, serial, "session guard teleport pickup");

      sessionB.scenePosition(new float[] {200_000f, 5f, 5000f});
      org.jfzr.game.MonsterLootSync.pickup(ctx, quests, sessionB, request);
      checkRejectedFrame(channelB, serial, "out-of-bounds pickup scenePosition");

      check(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 100L,
          "teleport pickup must not grant gold");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE state='GROUND'") == 1L,
          "teleport pickup must preserve GROUND state");
      System.out.println("  [OK] Case 11: player teleport pickup blocked under default enforceReports=false");
    } finally {
      if (sessionA != null) {
        org.jfzr.fairplay.FairPlayReportBridge.clear(sessionA);
      }
      channelA.finishAndReleaseAll();
      channelB.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
    }
  }

  private static void verifyLegitimateComboPushAndWalkPickup(Path dir) throws Exception {
    Files.createDirectories(dir);
    Path dbPath = dir.resolve("legit_flow.db");
    Path resDir = Files.createDirectories(dir.resolve("res"));
    var db = new Database(dbPath.toString(), org.jfzr.balance.SoloBalance.VANILLA);
    var channel = new io.netty.channel.embedded.EmbeddedChannel();
    org.jfzr.game.GameContext ctx = null;
    try {
      seedEntryContextSchema(db);
      NpcClassifier.bindDatabase(db);
      ctx = newGameContext(dbPath, resDir, db);
      var quests = new org.jfzr.game.QuestSync(ctx);
      var session = newCombatSession("legit-flow", channel, 11, 3003, "run-legit", "St1", "sec1");
      session.scenePosition(new float[] {100f, 5f, 100f});
      session.questNpc(6001, "Mob1");

      org.jfzr.game.MonsterLootSync.noteSpawn(ctx, session, waveSpawnPacket(6001, 300f, 300f));
      org.jfzr.game.MonsterLootSync.notePosition(session, positionPacketA8B2(6001, 450f, 5f, 320f));
      checkPositionEquals(session.lootPosition(6001), 450f, 5f, 320f, "legit monster push must update position");

      session.noteQuestDeath(6001);
      org.jfzr.game.MonsterLootSync.drain(ctx, session);
      drainOpcodes(channel);
      var drops = new MonsterLootDao(db).ground(11L, "run-legit", "sec1");
      check(!drops.isEmpty(), "expected drops after legit kill");

      org.jfzr.game.MonsterLootSync.notePosition(session, positionPacketA8B2(3003, 420f, 5f, 320f));
      session.scenePosition(new float[] {420f, 5f, 320f});
      for (var drop : drops) {
        byte[] req = new PacketWriter().u32(drop.serial()).toByteArray();
        org.jfzr.game.MonsterLootSync.pickup(ctx, quests, session, req);
        var opcodes = drainOpcodes(channel);
        check(opcodes.contains(51373) && opcodes.contains(63424),
            "legit pickup must emit 51373 and 63424, got " + opcodes);
      }
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE state='PICKED'") == drops.size(),
          "all legit drops must be PICKED");
      check(scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=11") >= 1L,
          "legit pickup must grant item");
      System.out.println("  [OK] Case 12: legitimate combo push kill & walk-up pickup succeeds");
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
    }
  }

  private static org.jfzr.game.GameContext newGameContext(Path dbPath, Path resDir, Database db)
      throws Exception {
    var config = new org.jfzr.config.ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resDir.toString(), org.jfzr.config.ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        org.jfzr.balance.SoloBalance.VANILLA);
    var ctor = org.jfzr.game.GameContext.class.getDeclaredConstructor(
        org.jfzr.config.ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static org.jfzr.session.Session newCombatSession(
      String id, io.netty.channel.embedded.EmbeddedChannel channel, int charId,
      int playerSerial, String runId, String stage, String sector) {
    var session = new org.jfzr.session.Session(id, channel, org.jfzr.session.Stage.GAME);
    session.characterId(charId);
    session.playerSerial(playerSerial);
    session.villageEntry(false);
    session.dungeonRunId(runId);
    session.currentStage(stage);
    session.combatSector(sector);
    session.combatPlayerHp(100.0);
    return session;
  }

  private static void seedEntryContextSchema(Database db) throws Exception {
    String npcXml = "<item><Rank value=\"NORMAL\"/><ClassType value=\"WARRIOR\"/><Level value=\"10\"/>"
        + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"BY_NPC_ITEM_LIST\"/>"
        + "<ItemDropCount value=\"1\"/><DropNothingProbability value=\"0\"/><Items>"
        + "<item><Id value=\"TestGem\"/><Probability value=\"100\"/></item></Items></ItemDropInfo></item>";
    db.applySchema();
    exec(db,
        "INSERT INTO account(id,login,password_hash) VALUES(1,'loot_adv','x')",
        "INSERT INTO game_character(id,account_id,slot_index,name,gold) VALUES(11,1,0,'loot_adv',100)",
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INTEGER,"
            + "MaxPossessionLimit INTEGER,Grade TEXT,InventoryTab TEXT,EquipInfo_MaxDurability INTEGER,"
            + "ItemLevel INTEGER DEFAULT 1,EquipInfo_EquipPart TEXT DEFAULT '',src_file TEXT DEFAULT '',"
            + "EquipInfo_Status_key TEXT DEFAULT '',EquipInfo_Status_value TEXT DEFAULT '')",
        "INSERT OR REPLACE INTO ItemInfo(row_id,Id,MaxStackCount,MaxPossessionLimit,Grade,InventoryTab,"
            + "EquipInfo_MaxDurability) VALUES(1,'TestGem',10,0,'HIGH','BAG',100)",
        "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY,attack_power REAL)",
        "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)",
        "INSERT INTO inventory_tab_map VALUES('BAG',1,'ACCOUNT')",
        "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER,slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,"
            + "item_serial_hi INTEGER,item_id TEXT,item_row_id INTEGER,grade TEXT,durability INTEGER,"
            + "stack_count INTEGER,equipped INTEGER,tab INTEGER,option_choice TEXT,"
            + "enhance_level INTEGER DEFAULT 0,expire_time TEXT DEFAULT '')",
        "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER,kind TEXT,"
            + "status_key TEXT,value REAL,source TEXT,PRIMARY KEY(instance_id,kind,status_key))",
        "CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER,quest_id TEXT,state TEXT)",
        "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Level INTEGER,"
            + "ItemDropRule_Id TEXT,ItemDropRule_EquipableItemLevelRange TEXT)",
        "INSERT OR REPLACE INTO StageInfo VALUES(1,'St1',10,'R1','(1,10)')",
        "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(wire_value INTEGER PRIMARY KEY,name TEXT)",
        "INSERT OR REPLACE INTO stage_difficulty_enum VALUES(0,'NORMAL')",
        "CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT,category TEXT,level INTEGER,definition_xml TEXT)",
        "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
            + "_parent_row_id TEXT,Id TEXT,SectorCenterPosition TEXT)",
        "INSERT OR REPLACE INTO Sector VALUES(1,'StageInfo','1','sec1','(0, 5, 0)')",
        "CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,Ignorable TEXT,"
            + "AiScript TEXT,HpGaugeLine TEXT)",
        "INSERT OR REPLACE INTO Npc VALUES(1,'Mob1','Goblin','false','AI_Normal','1')",
        "CREATE TABLE IF NOT EXISTS monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER)",
        "INSERT OR REPLACE INTO monster_loot_rank VALUES('NORMAL',0)",
        "CREATE TABLE IF NOT EXISTS monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
        "INSERT OR REPLACE INTO monster_loot_gold VALUES('Basis',10),('Increment',5),('WARRIOR',1)",
        "CREATE TABLE IF NOT EXISTS monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT)",
        "CREATE TABLE IF NOT EXISTS monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE IF NOT EXISTS monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "INSERT OR REPLACE INTO monster_loot_npc_definition VALUES('Mob1','" + npcXml + "')",
        "INSERT OR REPLACE INTO monster_loot_npc VALUES('Mob1','" + npcXml + "')",
        "CREATE TABLE IF NOT EXISTS monster_loot_death(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
            + "sector_id TEXT NOT NULL,npc_serial INTEGER NOT NULL,npc_id TEXT NOT NULL,"
            + "PRIMARY KEY(character_id,run_id,sector_id,npc_serial))",
        "CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT NOT NULL,"
            + "npc_serial INTEGER NOT NULL,ordinal INTEGER NOT NULL,run_serial INTEGER,"
            + "item_id TEXT NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,"
            + "grade TEXT NOT NULL,status_xml TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,"
            + "z REAL NOT NULL,npc_rank INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "state TEXT NOT NULL DEFAULT 'GROUND',inventory_id INTEGER,"
            + "UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal),"
            + "UNIQUE(character_id,run_id,run_serial))",
        "CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER NOT NULL REFERENCES"
            + " monster_ground_loot(id) ON DELETE CASCADE,status_key TEXT NOT NULL,"
            + "value REAL NOT NULL,PRIMARY KEY(loot_id,status_key))");
  }

  private static org.jfzr.protocol.Packet waveSpawnPacket(int serial, float x, float z) {
    PacketWriter w = new PacketWriter();
    for (int i = 0; i < 4; i++) {
      w.bytes(org.jfzr.protocol.RoleListBuilder.wstr("Mob1"));
    }
    w.u32(serial);
    for (int i = 0; i < 12; i++) {
      w.u32(0);
    }
    w.u32(Float.floatToRawIntBits(x));
    w.u32(Float.floatToRawIntBits(z));
    return new org.jfzr.protocol.Packet(27988, w.toByteArray());
  }

  private static org.jfzr.protocol.Packet positionPacketA8B2(int serial, float x, float y, float z) {
    PacketWriter w = new PacketWriter();
    w.u32(serial)
        .u32(Float.floatToRawIntBits(x))
        .u32(Float.floatToRawIntBits(y))
        .u32(Float.floatToRawIntBits(z))
        .u32(0);
    return new org.jfzr.protocol.Packet(43186, w.toByteArray());
  }

  private static org.jfzr.protocol.Packet positionPacket0968(int serial, float x, float y, float z) {
    PacketWriter w = new PacketWriter();
    w.u32(serial)
        .u32(Float.floatToRawIntBits(x))
        .u32(Float.floatToRawIntBits(y))
        .u32(Float.floatToRawIntBits(z))
        .u32(Float.floatToRawIntBits(0f))
        .u32(Float.floatToRawIntBits(0f))
        .u32(Float.floatToRawIntBits(1f));
    return new org.jfzr.protocol.Packet(2408, w.toByteArray());
  }

  private static org.jfzr.protocol.Packet positionPacket3EEC(int serial, float x, float y, float z) {
    PacketWriter w = new PacketWriter();
    w.u32(serial)
        .u32(0)
        .u32(0)
        .u8(0)
        .u32(Float.floatToRawIntBits(x))
        .u32(Float.floatToRawIntBits(y))
        .u32(Float.floatToRawIntBits(z))
        .u16(0)
        .u16(0)
        .u16(0)
        .u16(0)
        .u32(Float.floatToRawIntBits(0f))
        .u32(0)
        .u32(0)
        .u32(Float.floatToRawIntBits(0f))
        .u8(0)
        .u32(0)
        .u16(0)
        .u8(0);
    return new org.jfzr.protocol.Packet(16108, w.toByteArray());
  }

  private static void verifyCombinedBypassChainBlocked(Path dir) throws Exception {
    Files.createDirectories(dir);
    Path dbPath = dir.resolve("combined_bypass.db");
    Path resDir = Files.createDirectories(dir.resolve("res"));
    var db = new Database(dbPath.toString(), org.jfzr.balance.SoloBalance.VANILLA);
    var channelA = new io.netty.channel.embedded.EmbeddedChannel();
    var channelB = new io.netty.channel.embedded.EmbeddedChannel();
    var channelC = new io.netty.channel.embedded.EmbeddedChannel();
    var channelD = new io.netty.channel.embedded.EmbeddedChannel();
    org.jfzr.game.GameContext ctx = null;
    org.jfzr.session.Session sessionC = null;
    try {
      check(!org.jfzr.fairplay.FairPlayReportBridge.enforceReportsEnabled(),
          "default jfzr.p9.enforceReports must be false");
      seedEntryContextSchema(db);
      var farDrops = persistDropsAt(
          db, 11L, "run-adv-combo", "sec1", 7001, 5000f, 5f, 100f,
          List.of(new MonsterLootDao.Item("Gold", 1, 500L, "LOW", Map.of(), 0)));
      var walkDrops = persistDropsAt(
          db, 11L, "run-adv-combo", "sec1", 7002, 700f, 5f, 100f,
          List.of(new MonsterLootDao.Item("Gold", 1, 75L, "LOW", Map.of(), 0)));
      int farSerial = farDrops.get(0).serial();
      int walkSerial = walkDrops.get(0).serial();
      byte[] farReq = new PacketWriter().u32(farSerial).toByteArray();
      byte[] walkReq = new PacketWriter().u32(walkSerial).toByteArray();

      ctx = newGameContext(dbPath, resDir, db);
      var quests = new org.jfzr.game.QuestSync(ctx);

      // (a) Non-aoi.movement packets (0x3EEC / 0x0968) in 0ms cannot advance player baseline.
      var sessionA = newCombatSession("adv-combo-nonaoi", channelA, 11, 2011, "run-adv-combo", "St1", "sec1");
      sessionA.markLootActorSent(farSerial);
      sessionA.scenePosition(new float[] {100f, 5f, 100f});
      org.jfzr.game.MonsterLootSync.notePosition(sessionA, positionPacketA8B2(2011, 100f, 5f, 100f));
      for (int step = 1; step <= 20; step++) {
        float x = 100f + step * 245f;
        org.jfzr.game.MonsterLootSync.notePosition(sessionA, positionPacket3EEC(2011, x, 5f, 100f));
        org.jfzr.game.MonsterLootSync.notePosition(sessionA, positionPacket0968(2011, x, 5f, 100f));
      }
      sessionA.scenePosition(new float[] {5000f, 5f, 100f});
      org.jfzr.game.MonsterLootSync.pickup(ctx, quests, sessionA, farReq);
      checkRejectedFrame(channelA, farSerial, "0ms 0x3EEC/0x0968 non-aoi micro-step bypass");

      // (b) 0ms multi-frame 0xA8B2 micro-stepping exhausts token bucket and is blocked.
      var sessionB = newCombatSession("adv-combo-bucket", channelB, 11, 2012, "run-adv-combo", "St1", "sec1");
      sessionB.markLootActorSent(farSerial);
      sessionB.scenePosition(new float[] {100f, 5f, 100f});
      org.jfzr.game.MonsterLootSync.notePosition(sessionB, positionPacketA8B2(2012, 100f, 5f, 100f));
      for (int step = 1; step <= 20; step++) {
        float x = 100f + step * 245f;
        org.jfzr.game.MonsterLootSync.notePosition(sessionB, positionPacketA8B2(2012, x, 5f, 100f));
      }
      sessionB.scenePosition(new float[] {5000f, 5f, 100f});
      org.jfzr.game.MonsterLootSync.pickup(ctx, quests, sessionB, farReq);
      checkRejectedFrame(channelB, farSerial, "0ms 0xA8B2 micro-step token bucket bypass");

      // (c) Remote 0xA8B2 triggers DISCONTINUITY; non-movement checks wash lastSignal=OK,
      //     yet isolated movement violation & cooldown still block pickup.
      sessionC = newCombatSession("adv-combo-wash", channelC, 11, 2013, "run-adv-combo", "St1", "sec1");
      sessionC.markLootActorSent(farSerial);
      sessionC.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
      sessionC.combatPlayerHp(500.0);
      sessionC.combatPlayerMp(200.0);
      sessionC.scenePosition(new float[] {100f, 5f, 100f});
      org.jfzr.fairplay.FairPlayReportBridge.checkPosition(db, sessionC, new float[] {100f, 5f, 100f}, 1000L);
      org.jfzr.fairplay.FairPlayReportBridge.checkPosition(db, sessionC, new float[] {5000f, 5f, 100f}, 1050L);
      check(org.jfzr.fairplay.FairPlayReportBridge.lastMovementSignal(sessionC).kind()
          == org.jfzr.fairplay.Signal.Kind.DISCONTINUITY, "teleport must record lastMovementSignal=DISCONTINUITY");
      org.jfzr.fairplay.FairPlayReportBridge.checkHeal(db, sessionC, 2013L, 100L, false);
      org.jfzr.fairplay.FairPlayReportBridge.checkMpDelta(db, sessionC, 2013, 50);
      org.jfzr.fairplay.FairPlayReportBridge.checkSkillCast(db, sessionC, 1, 100L, 10L);
      org.jfzr.fairplay.FairPlayReportBridge.checkProtocolMessage(
          db, sessionC,
          org.jfzr.fairplay.EconomyAndProtocolValidator.Scene.STAGE,
          org.jfzr.fairplay.EconomyAndProtocolValidator.Scene.STAGE,
          1L, 10L);
      check(org.jfzr.fairplay.FairPlayReportBridge.lastSignal(sessionC) == org.jfzr.fairplay.Signal.OK,
          "non-movement checks must preserve lastSignal=OK contract");
      check(org.jfzr.fairplay.FairPlayReportBridge.lastMovementSignal(sessionC).kind()
          == org.jfzr.fairplay.Signal.Kind.DISCONTINUITY,
          "non-movement checks must not clear lastMovementSignal");
      sessionC.scenePosition(new float[] {5000f, 5f, 100f});
      org.jfzr.game.MonsterLootSync.pickup(ctx, quests, sessionC, farReq);
      checkRejectedFrame(channelC, farSerial, "signal-washed teleport pickup");

      // Even a subsequent valid position sync within cooldown must not clear active violation.
      org.jfzr.fairplay.FairPlayReportBridge.checkPosition(db, sessionC, new float[] {110f, 5f, 100f}, 1100L);
      check(org.jfzr.fairplay.FairPlayReportBridge.lastMovementSignal(sessionC) == org.jfzr.fairplay.Signal.OK,
          "nearby valid sync resets lastMovementSignal to OK");
      check(org.jfzr.fairplay.FairPlayReportBridge.hasActiveMovementViolation(
          sessionC, System.currentTimeMillis(), 3000L),
          "movement violation cooldown must remain active after valid sync");
      org.jfzr.game.MonsterLootSync.pickup(ctx, quests, sessionC, farReq);
      checkRejectedFrame(channelC, farSerial, "cooldown-active pickup after valid sync");

      check(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 100L,
          "combined bypass attempts must not mutate gold");
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=11") == 0L,
          "combined bypass attempts must not mutate inventory");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE state='GROUND'") == 2L,
          "all drops must remain GROUND after blocked bypasses");

      // (d) Legitimate multi-step walk with reasonable elapsed time succeeds.
      var sessionD = newCombatSession("adv-combo-legit", channelD, 11, 2014, "run-adv-combo", "St1", "sec1");
      sessionD.markLootActorSent(walkSerial);
      sessionD.scenePosition(new float[] {100f, 5f, 100f});
      org.jfzr.game.MonsterLootSync.notePosition(sessionD, positionPacketA8B2(2014, 100f, 5f, 100f));
      org.jfzr.game.MonsterLootSync.notePosition(sessionD, positionPacketA8B2(2014, 400f, 5f, 100f));
      Thread.sleep(350L);
      org.jfzr.game.MonsterLootSync.notePosition(sessionD, positionPacketA8B2(2014, 700f, 5f, 100f));
      sessionD.scenePosition(new float[] {700f, 5f, 100f});
      org.jfzr.game.MonsterLootSync.pickup(ctx, quests, sessionD, walkReq);
      var opcodes = drainOpcodes(channelD);
      check(opcodes.contains(51373) && opcodes.contains(63424),
          "legit timed walk pickup must emit 51373 and 63424, got " + opcodes);
      check(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 175L,
          "legit timed walk pickup must grant gold");
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE state='GROUND'") == 1L,
          "only far drop should remain GROUND");
      System.out.println("  [OK] Case 14: combined non-aoi/token-bucket/signal-wash bypass blocked & legit timed walk succeeds");
    } finally {
      if (sessionC != null) {
        org.jfzr.fairplay.FairPlayReportBridge.clear(sessionC);
      }
      channelA.finishAndReleaseAll();
      channelB.finishAndReleaseAll();
      channelC.finishAndReleaseAll();
      channelD.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
    }
  }

  private static org.jfzr.protocol.Packet positionPacket1E82(int serial, float x, float y, float z) {
    PacketWriter w = new PacketWriter();
    w.u16(org.jfzr.protocol.OpcodeHash.hash16("SyncList"))
        .u16(52878)
        .u32(1)
        .u32(serial)
        .u16(org.jfzr.protocol.OpcodeHash.hash16("item_second_0"))
        .u16(5073)
        .u32(Float.floatToRawIntBits(x))
        .u32(Float.floatToRawIntBits(y))
        .u32(Float.floatToRawIntBits(z));
    for (int i = 0; i < 5; i++) {
      w.u32(Float.floatToRawIntBits(0f));
    }
    w.u8(0).u8(0);
    return new org.jfzr.protocol.Packet(7810, w.toByteArray());
  }

  private static void checkPositionEquals(
      float[] actual, float x, float y, float z, String message) {
    check(actual != null && actual.length >= 3
        && actual[0] == x && actual[1] == y && actual[2] == z,
        message + " (got " + Arrays.toString(actual) + ")");
  }

  private static void verifyGroundLootStackGradeEnhanceAndStatusIsolation(Path dbPath)
      throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedRuntimeSchema(db);
      exec(db,
          "INSERT INTO game_character VALUES(11, 100)",
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,enhance_level)"
              + " VALUES(11,1,0,1001,0,'TestGem',1,'LOW',100,5,0,1,'',0)");
      var drops = persistDropsAt(db, 11L, "run-iso", "sec1", 501, 10f, 0f, 10f, List.of(
          new MonsterLootDao.Item("TestGem", 1, 0L, "LEGEND", Map.of(), 9),
          new MonsterLootDao.Item("TestGem", 2, 0L, "LEGEND", Map.of(), 9),
          new MonsterLootDao.Item("TestGem", 1, 0L, "LOW", Map.of("atk", 15.0), 0),
          new MonsterLootDao.Item("TestGem", 1, 0L, "LOW", Map.of(), 0)));
      var dao = new MonsterLootDao(db, new Random(37));
      for (var drop : drops) {
        check(dao.claim(11L, "run-iso", "sec1", drop.serial()).result() == 0,
            "stack isolation claim failed for drop " + drop.id());
      }
      assertSlotState(db, 11L, 0, "LOW", 0, 6, 0);
      assertSlotState(db, 11L, 1, "LEGEND", 9, 3, 0);
      assertSlotState(db, 11L, 2, "LOW", 0, 1, 1);

      exec(db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,enhance_level)"
              + " VALUES(11,4,3,2001,0,'TestGem',1,NULL,100,2,0,1,'',0)");
      var legacyDrop = persistDropsAt(db, 11L, "run-iso-legacy", "sec1", 502, 10f, 0f, 10f, List.of(
          new MonsterLootDao.Item("TestGem", 3, 0L, "HIGH", Map.of(), 0)));
      check(dao.claim(11L, "run-iso-legacy", "sec1", legacyDrop.get(0).serial()).result() == 0,
          "legacy null-grade merge claim failed");
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=11 AND slot_index=3") == 5,
          "legacy NULL grade row must normalize to template default HIGH and merge");
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=11") == 4,
          "expected exactly 4 isolated inventory slots");
      System.out.println("  [OK] Case 10: ground loot isolates grade/enhance/status and merges matching & legacy-null stacks");
    }
  }

  private static void assertSlotState(
      Database db, long charId, int slot, String expectedGrade, int expectedEnhance,
      int expectedCount, int expectedStatusCount) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT id,grade,enhance_level,stack_count FROM character_inventory"
                + " WHERE character_id=? AND slot_index=?")) {
      ps.setLong(1, charId);
      ps.setInt(2, slot);
      try (var rs = ps.executeQuery()) {
        check(rs.next(), "missing inventory row at slot " + slot);
        long id = rs.getLong(1);
        check(expectedGrade.equals(rs.getString(2)),
            "slot " + slot + " grade mismatch: " + rs.getString(2));
        check(rs.getInt(3) == expectedEnhance,
            "slot " + slot + " enhance_level mismatch: " + rs.getInt(3));
        check(rs.getInt(4) == expectedCount,
            "slot " + slot + " stack_count mismatch: " + rs.getInt(4));
        check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=" + id)
            == expectedStatusCount, "slot " + slot + " status count mismatch");
      }
    }
  }

  private static void verifyPickupSessionSnapshotAndPublishGuards(Path dir) throws Exception {
    Files.createDirectories(dir);
    Path dbPath = dir.resolve("session_snapshot.db");
    Path resDir = Files.createDirectories(dir.resolve("res"));
    var db = new Database(dbPath.toString(), org.jfzr.balance.SoloBalance.VANILLA);
    var channel = new io.netty.channel.embedded.EmbeddedChannel();
    org.jfzr.game.GameContext ctx = null;
    try {
      seedEntryContextSchema(db);
      exec(db,
          "INSERT INTO game_character(id,account_id,slot_index,name,gold) VALUES(22,1,1,'other_char',500)");
      var drops = persistDropsAt(db, 11L, "run-snap", "sec1", 8001, 100f, 5f, 100f, List.of(
          new MonsterLootDao.Item("Gold", 1, 30L, "LOW", Map.of(), 0),
          new MonsterLootDao.Item("Gold", 1, 40L, "LOW", Map.of(), 0),
          new MonsterLootDao.Item("Gold", 1, 50L, "LOW", Map.of(), 0),
          new MonsterLootDao.Item("Gold", 1, 60L, "LOW", Map.of(), 0)));
      ctx = newGameContext(dbPath, resDir, db);
      var quests = new org.jfzr.game.QuestSync(ctx);
      var session = newCombatSession("snap-session", channel, 11, 4001, "run-snap", "St1", "sec1");
      session.scenePosition(new float[] {100f, 5f, 100f});

      verifyNullSectorRejectedAndNormalGoldOrder(db, ctx, quests, session, channel, drops.get(0));
      verifyStaleSessionPublishSkipsPackets(db, ctx, quests, session, channel, drops.get(1), drops.get(2));
      verifyMissingCharacterSkipsGoldSyncOnly(db, ctx, quests, session, channel, drops.get(3));
      System.out.println("  [OK] Case 15: pickup snapshots session context & publishPickupResult guards stale/null character");
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
    }
  }

  private static void verifyNullSectorRejectedAndNormalGoldOrder(
      Database db, org.jfzr.game.GameContext ctx, org.jfzr.game.QuestSync quests,
      org.jfzr.session.Session session, io.netty.channel.embedded.EmbeddedChannel channel,
      MonsterLootDao.Ground drop) throws Exception {
    int serial = drop.serial();
    byte[] req = new PacketWriter().u32(serial).toByteArray();
    session.markLootActorSent(serial);
    session.combatSector(null);
    org.jfzr.game.MonsterLootSync.pickup(ctx, quests, session, req);
    checkRejectedFrame(channel, serial, "null combatSector pickup");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 100L,
        "null combatSector must not mutate gold");

    session.combatSector("sec1");
    session.markLootActorSent(serial);
    org.jfzr.game.MonsterLootSync.pickup(ctx, quests, session, req);
    var opcodes = drainOpcodes(channel);
    check(opcodes.equals(List.of(9317, 51373, 63424)),
        "normal gold pickup must emit [9317, 51373, 63424] in order, got " + opcodes);
    check(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 130L,
        "normal gold pickup must persist gold");
    check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE id=" + drop.id()
        + " AND state='PICKED'") == 1L, "normal gold pickup must mark PICKED");
  }

  private static void verifyStaleSessionPublishSkipsPackets(
      Database db, org.jfzr.game.GameContext ctx, org.jfzr.game.QuestSync quests,
      org.jfzr.session.Session session, io.netty.channel.embedded.EmbeddedChannel channel,
      MonsterLootDao.Ground clearedDrop, MonsterLootDao.Ground switchedDrop) throws Exception {
    var dao = new MonsterLootDao(db);
    var clearedClaim = dao.claim(11L, "run-snap", "sec1", clearedDrop.serial(), 100f, 5f, 100f);
    check(clearedClaim.result() == 0 && clearedClaim.afterGold() == 170L,
        "cleared-session claim must commit gold");
    session.characterId(0);
    invokePublishPickupResult(ctx, quests, session, 11, clearedDrop.serial(), clearedClaim);
    check(drainOpcodes(channel).isEmpty(),
        "cleared session must not receive packets from old owner");

    var switchedClaim = dao.claim(11L, "run-snap", "sec1", switchedDrop.serial(), 100f, 5f, 100f);
    check(switchedClaim.result() == 0 && switchedClaim.afterGold() == 220L,
        "switched-session claim must commit gold");
    session.characterId(22);
    invokePublishPickupResult(ctx, quests, session, 11, switchedDrop.serial(), switchedClaim);
    check(drainOpcodes(channel).isEmpty(),
        "switched session must not receive 9317 or old owner packets");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 220L,
        "owner gold must be conserved after stale-session publish");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=22") == 500L,
        "other character gold must remain untouched");
    check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE id IN ("
        + clearedDrop.id() + "," + switchedDrop.id() + ") AND state='PICKED'") == 2L,
        "both claimed drops must remain PICKED");
  }

  private static void verifyMissingCharacterSkipsGoldSyncOnly(
      Database db, org.jfzr.game.GameContext ctx, org.jfzr.game.QuestSync quests,
      org.jfzr.session.Session session, io.netty.channel.embedded.EmbeddedChannel channel,
      MonsterLootDao.Ground drop) throws Exception {
    var dao = new MonsterLootDao(db);
    var claim = dao.claim(11L, "run-snap", "sec1", drop.serial(), 100f, 5f, 100f);
    check(claim.result() == 0 && claim.afterGold() == 280L,
        "missing-character scenario claim must commit gold");
    exec(db, "DELETE FROM game_character WHERE id=11");
    session.characterId(11);
    invokePublishPickupResult(ctx, quests, session, 11, drop.serial(), claim);
    check(drainOpcodes(channel).equals(List.of(51373, 63424)),
        "missing character must skip 9317 without NPE and still emit [51373, 63424]");
    check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE id=" + drop.id()
        + " AND state='PICKED'") == 1L, "drop must remain PICKED");
  }

  private static void invokePublishPickupResult(
      org.jfzr.game.GameContext ctx, org.jfzr.game.QuestSync quests,
      org.jfzr.session.Session session, int owner, int serial, MonsterLootDao.Claim claim)
      throws Exception {
    var method = org.jfzr.game.MonsterLootSync.class.getDeclaredMethod(
        "publishPickupResult",
        org.jfzr.game.GameContext.class,
        org.jfzr.game.QuestSync.class,
        org.jfzr.session.Session.class,
        int.class,
        int.class,
        MonsterLootDao.Claim.class);
    method.setAccessible(true);
    try {
      method.invoke(null, ctx, quests, session, owner, serial, claim);
    } catch (java.lang.reflect.InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof Exception ex) {
        throw ex;
      }
      if (wrapped.getCause() instanceof Error err) {
        throw err;
      }
      throw wrapped;
    }
  }
}
