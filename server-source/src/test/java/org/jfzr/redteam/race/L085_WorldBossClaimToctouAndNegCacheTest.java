/* 【模块职责】以 32 线程 CyclicBarrier 实弹验证 L085_WorldBossClaimV2Guard 的 40 轮击杀与领奖并发、空目录热恢复、-Dresource.root 回退、bossLevel=99 缺档错误码、超期覆盖与榜单窗口优选 6 类回归场景。
 * 【上游入口与下游输出】独立 main 入口直接调用 L085_WorldBossClaimV2Guard 与 WorldBossService，使用隔离临时 SQLite 库并输出全部 6 项断言结果。
 * 【线程模型与不变量】32 线程同步栅栏并发起跑，finally 块严格恢复全部系统属性并清理临时目录；零外部测试框架依赖，零修改存量源码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L085_WorldBossClaimV2Guard 后用 javac/java 执行本类，确保全部 6 项断言输出 PASS 且退出码为 0。
 */

package org.jfzr.redteam.race;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.redteam.guards.L085_WorldBossClaimV2Guard;
import org.jfzr.world.zenithboss.WorldBossCatalog;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L085_WorldBossClaimToctouAndNegCacheTest {
  private static final int THREADS = 32;
  private static final int KILL_CLAIM_ROUNDS = 40;
  private static final int PLAYER_CHAR_ID = 101;
  private static final int OTHER_CHAR_ID = 102;
  private static final String[] RESOURCE_KEYS = {
      "jfzr.resourceRoot", "jfzr.resource.root", "resource.root", "jfzr.config"
  };

  private L085_WorldBossClaimToctouAndNegCacheTest() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> savedProps = snapshotProperties();
    try {
      verifyCase1KillAndClaim40Rounds();
      verifyCase2EmptyDirHotRecovery32Threads();
      verifyCase3ResourceRootPropertyFallback();
      verifyCase4MissingBossLevel99ReturnsCatalogUnavailable();
      verifyCase5WindowSupersededReturnsCode7();
      verifyCase6FutureWindowDoesNotShadowKilledRanking();
      System.out.println(
          "PASS L085_WorldBossClaimToctouAndNegCacheTest: all 6 live assertions passed");
    } finally {
      restoreProperties(savedProps);
      L085_WorldBossClaimV2Guard.clearCatalogCache();
      L085_WorldBossClaimV2Guard.setFallbackServerConfig(null);
    }
  }

  private static void verifyCase1KillAndClaim40Rounds() throws Exception {
    Path tmpDir = Files.createTempDirectory("l085-v2-kill-claim-");
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try {
      Path validRes = tmpDir.resolve("res-valid");
      writeCatalogXml(validRes, true);
      clearResourceProperties();
      L085_WorldBossClaimV2Guard.clearCatalogCache();
      System.setProperty("jfzr.resource.root", validRes.toString());

      int totalClaimed = 0;
      int duplicateClaims = 0;
      int staleNonZeroHpOnResultOK = 0;

      for (int round = 0; round < KILL_CLAIM_ROUNDS; round++) {
        Path roundDir = tmpDir.resolve("round-" + round);
        Files.createDirectories(roundDir);
        try (Database db = openDb(roundDir, "wb_r" + round + ".db")) {
          Instant t0 = Instant.parse("2026-12-21T12:00:00Z").plusSeconds(round * 1000L);
          WorldBossService.ensureSchema(db);
          WorldBossService.BossInstance inst = WorldBossService.spawnInstance(
              db, 0, 1, "WB_S", "WB_N", 1000L, t0, t0.plusSeconds(600), t0);
          seedInventorySchema(db, PLAYER_CHAR_ID);

          var preHit = WorldBossService.recordDamage(
              db, inst.instanceId(), PLAYER_CHAR_ID, "Hero", 0L, 1, 500L, t0.plusSeconds(5));
          check(preHit.applied() && preHit.remainingHp() == 500L,
              "pre-hit must leave Hp=500 in round " + round);

          Instant raceTime = t0.plusSeconds(10);
          List<Map<String, Object>> roundResults =
              runKillAndClaimWave(pool, db, inst.instanceId(), raceTime);

          int roundClaimed = 0;
          for (Map<String, Object> ov : roundResults) {
            int code = ((Number) ov.get("Result")).intValue();
            long hp = ((Number) ov.get("Hp")).longValue();
            if (code == WorldBossQueries.RESULT_OK) {
              roundClaimed++;
              if (hp != 0L) {
                staleNonZeroHpOnResultOK++;
              }
            } else {
              check(
                  code == WorldBossQueries.ERR_NOT_FINISHED
                      || code == WorldBossQueries.ERR_ALREADY_CLAIMED,
                  "unexpected code in kill-claim race: " + code);
            }
          }
          if (roundClaimed > 1) {
            duplicateClaims += (roundClaimed - 1);
          }
          totalClaimed += roundClaimed;
          check(roundClaimed == 1,
              "expected exactly 1 claim in round " + round + ", got " + roundClaimed);
          check(claimCount(db, inst.instanceId(), PLAYER_CHAR_ID) == 1,
              "db_claims must equal 1 in round " + round);
          check(inventoryRowCount(db, PLAYER_CHAR_ID) == 4,
              "inv_rows must equal 4 in round " + round);
        }
      }

      check(totalClaimed == KILL_CLAIM_ROUNDS,
          "expected totalClaimed=40, got " + totalClaimed);
      check(duplicateClaims == 0,
          "expected duplicateClaims=0, got " + duplicateClaims);
      check(staleNonZeroHpOnResultOK == 0,
          "expected staleNonZeroHpOnResultOK=0, got " + staleNonZeroHpOnResultOK);

      System.out.println("Case 1 (40-round 32-thread kill+claim TOCTOU): PASS"
          + " [totalClaimed=" + totalClaimed
          + ", duplicateClaims=" + duplicateClaims
          + ", staleNonZeroHpOnResultOK=" + staleNonZeroHpOnResultOK + "]");
    } finally {
      pool.shutdownNow();
      deleteTree(tmpDir);
    }
  }

  private static void verifyCase2EmptyDirHotRecovery32Threads() throws Exception {
    Path tmpDir = Files.createTempDirectory("l085-v2-hot-recovery-");
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try (Database db = openDb(tmpDir, "wb_hot.db")) {
      Instant t0 = Instant.parse("2026-12-21T13:00:00Z");
      long instId = spawnAndKill(db, 1, PLAYER_CHAR_ID, t0);
      seedInventorySchema(db, PLAYER_CHAR_ID);

      Path resDir = tmpDir.resolve("res-hot");
      Files.createDirectories(resDir);
      clearResourceProperties();
      L085_WorldBossClaimV2Guard.clearCatalogCache();
      System.setProperty("jfzr.resource.root", resDir.toString());

      Map<String, Object> beforeFix = new HashMap<>();
      L085_WorldBossClaimV2Guard.handleGuardedDamageReward(
          db, PLAYER_CHAR_ID, t0.plusSeconds(30), beforeFix);
      check(Integer.valueOf(WorldBossQueries.ERR_CATALOG_UNAVAILABLE).equals(beforeFix.get("Result")),
          "empty dir must return ERR_CATALOG_UNAVAILABLE(8), got " + beforeFix.get("Result"));
      check(claimCount(db, instId, PLAYER_CHAR_ID) == 0,
          "empty dir must persist 0 claims");
      check(inventoryRowCount(db, PLAYER_CHAR_ID) == 0,
          "empty dir must grant 0 items");

      // Hot-add valid WorldBossInfo_CN.xml WITHOUT calling clearCatalogCache().
      writeCatalogXml(resDir, true);

      List<Map<String, Object>> afterFix =
          runConcurrentClaims(pool, db, PLAYER_CHAR_ID, t0.plusSeconds(35));
      int claimed = 0;
      int alreadyClaimed = 0;
      int catalogUnavailable = 0;
      for (Map<String, Object> ov : afterFix) {
        int code = ((Number) ov.get("Result")).intValue();
        if (code == WorldBossQueries.RESULT_OK) {
          claimed++;
          check(Long.valueOf(0L).equals(ov.get("Hp")),
              "recovered claim must carry authoritative Hp=0, got " + ov.get("Hp"));
        } else if (code == WorldBossQueries.ERR_ALREADY_CLAIMED) {
          alreadyClaimed++;
        } else if (code == WorldBossQueries.ERR_CATALOG_UNAVAILABLE) {
          catalogUnavailable++;
        } else {
          throw new AssertionError("Unexpected Result code after hot recovery: " + code);
        }
      }

      check(claimed == 1, "expected claimed=1 after hot recovery, got " + claimed);
      check(alreadyClaimed == THREADS - 1,
          "expected alreadyClaimed(5)=31 after hot recovery, got " + alreadyClaimed);
      check(catalogUnavailable == 0,
          "expected catalogUnavailable(8)=0 after hot recovery, got " + catalogUnavailable);
      check(claimCount(db, instId, PLAYER_CHAR_ID) == 1, "expected dbClaims=1 after recovery");
      check(inventoryRowCount(db, PLAYER_CHAR_ID) == 4, "expected invRows=4 after recovery");

      System.out.println("Case 2 (empty dir -> hot-add XML -> 32-thread recovery): PASS"
          + " [beforeFixResult=8, claimed=" + claimed
          + ", alreadyClaimed=" + alreadyClaimed
          + ", catalogUnavailable=" + catalogUnavailable + "]");
    } finally {
      pool.shutdownNow();
      deleteTree(tmpDir);
    }
  }

  private static void verifyCase3ResourceRootPropertyFallback() throws Exception {
    Path tmpDir = Files.createTempDirectory("l085-v2-res-root-");
    try {
      Path validRes = tmpDir.resolve("res-only-prop");
      writeCatalogXml(validRes, true);
      clearResourceProperties();
      L085_WorldBossClaimV2Guard.clearCatalogCache();
      System.setProperty("resource.root", validRes.toString());

      Optional<WorldBossCatalog> loaded = L085_WorldBossClaimV2Guard.loadCatalogOrEmpty();
      check(loaded.isPresent() && loaded.get().enabled(),
          "-Dresource.root fallback must load enabled catalog");

      System.out.println("Case 3 (-Dresource.root fallback): PASS [enabled=true]");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyCase4MissingBossLevel99ReturnsCatalogUnavailable() throws Exception {
    Path tmpDir = Files.createTempDirectory("l085-v2-boss-lv99-");
    try (Database db = openDb(tmpDir, "wb_lv99.db")) {
      Path validRes = tmpDir.resolve("res-valid");
      writeCatalogXml(validRes, true);
      clearResourceProperties();
      L085_WorldBossClaimV2Guard.clearCatalogCache();
      System.setProperty("jfzr.resource.root", validRes.toString());

      Instant t0 = Instant.parse("2026-12-21T14:00:00Z");
      long instId = spawnAndKill(db, 99, PLAYER_CHAR_ID, t0);
      seedInventorySchema(db, PLAYER_CHAR_ID);

      Map<String, Object> ov = new HashMap<>();
      L085_WorldBossClaimV2Guard.handleGuardedDamageReward(
          db, PLAYER_CHAR_ID, t0.plusSeconds(30), ov);

      check(Integer.valueOf(WorldBossQueries.ERR_CATALOG_UNAVAILABLE).equals(ov.get("Result")),
          "bossLevel=99 missing tier must return Result=8 (ERR_CATALOG_UNAVAILABLE), got "
              + ov.get("Result"));
      check(claimCount(db, instId, PLAYER_CHAR_ID) == 0,
          "bossLevel=99 missing tier must write 0 claim rows");
      check(inventoryRowCount(db, PLAYER_CHAR_ID) == 0,
          "bossLevel=99 missing tier must grant 0 inventory rows");

      System.out.println("Case 4 (bossLevel=99 missing tier -> ERR_CATALOG_UNAVAILABLE): PASS"
          + " [Result=8, dbClaims=0, invRows=0]");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyCase5WindowSupersededReturnsCode7() throws Exception {
    Path tmpDir = Files.createTempDirectory("l085-v2-superseded-");
    try (Database db = openDb(tmpDir, "wb_superseded.db")) {
      Path validRes = tmpDir.resolve("res-valid");
      writeCatalogXml(validRes, true);
      clearResourceProperties();
      L085_WorldBossClaimV2Guard.clearCatalogCache();
      System.setProperty("jfzr.resource.root", validRes.toString());

      Instant t0 = Instant.parse("2026-12-21T15:00:00Z");
      long instAId = spawnAndKill(db, 1, PLAYER_CHAR_ID, t0);
      seedInventorySchema(db, PLAYER_CHAR_ID);

      // New active window instB is now open; player 101 never claimed instA and has 0 damage on instB.
      Instant tBStart = t0.plusSeconds(600);
      Instant tBNow = tBStart.plusSeconds(30);
      WorldBossService.BossInstance instB = WorldBossService.spawnInstance(
          db, 0, 1, "WB_S", "WB_N", 1000L, tBStart, tBStart.plusSeconds(600), tBNow);
      check(instB.instanceId() > instAId, "instB must have higher instance_id than instA");

      Map<String, Object> activeOv = new HashMap<>();
      L085_WorldBossClaimV2Guard.handleGuardedDamageReward(db, PLAYER_CHAR_ID, tBNow, activeOv);
      check(Integer.valueOf(WorldBossQueries.ERR_WINDOW_SUPERSEDED).equals(activeOv.get("Result")),
          "superseded unclaimed instA during active instB must return Result=7, got "
              + activeOv.get("Result"));
      check(claimCount(db, instAId, PLAYER_CHAR_ID) == 0, "instA must remain unclaimed");
      check(claimCount(db, instB.instanceId(), PLAYER_CHAR_ID) == 0, "instB must remain unclaimed");

      // Also verify when instB is killed by another player and player 101 still attempts claim.
      WorldBossService.recordDamage(
          db, instB.instanceId(), OTHER_CHAR_ID, "Other", 0L, 1, 1000L, tBNow.plusSeconds(5));
      Map<String, Object> killedOv = new HashMap<>();
      L085_WorldBossClaimV2Guard.handleGuardedDamageReward(
          db, PLAYER_CHAR_ID, tBNow.plusSeconds(10), killedOv);
      check(Integer.valueOf(WorldBossQueries.ERR_WINDOW_SUPERSEDED).equals(killedOv.get("Result")),
          "superseded unclaimed instA after killed instB must return Result=7, got "
              + killedOv.get("Result"));

      System.out.println("Case 5 (old unclaimed superseded by new window -> Result=7): PASS"
          + " [activeNewWindowResult=7, killedNewWindowResult=7]");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyCase6FutureWindowDoesNotShadowKilledRanking() throws Exception {
    Path tmpDir = Files.createTempDirectory("l085-v2-ranking-");
    try (Database db = openDb(tmpDir, "wb_rank.db")) {
      Instant t0 = Instant.parse("2026-12-21T16:00:00Z");

      // First verify empty DB returns Optional.empty() and creates zero tables.
      try (Connection conn = db.open()) {
        Optional<WorldBossService.BossInstance> emptySel =
            L085_WorldBossClaimV2Guard.selectRankingWbInstance(conn, t0);
        check(emptySel.isEmpty(), "empty DB must return Optional.empty()");
        check(tableCount(conn) == 0, "empty DB ranking query must create 0 tables");
      }

      long instAId = spawnAndKill(db, 1, PLAYER_CHAR_ID, t0);
      Instant queryNow = t0.plusSeconds(60);
      WorldBossService.BossInstance instB = WorldBossService.spawnInstance(
          db, 0, 1, "WB_S", "WB_N", 1000L,
          queryNow.plusSeconds(3600), queryNow.plusSeconds(7200), queryNow);
      check(instB.instanceId() > instAId && "ACTIVE".equals(instB.status()),
          "future instB must be ACTIVE with higher instance_id");

      try (Connection conn = db.open()) {
        Optional<WorldBossService.BossInstance> selected =
            L085_WorldBossClaimV2Guard.selectRankingWbInstance(conn, queryNow);
        check(selected.isPresent(), "ranking query must select an instance");
        check(selected.get().instanceId() == instAId,
            "selectRankingWbInstance must return killed instA (" + instAId + "), got "
                + selected.get().instanceId());
      }

      List<WorldBossService.DamageEntry> board = WorldBossService.leaderboard(db, instAId, 10);
      check(!board.isEmpty() && board.get(0).characterId() == PLAYER_CHAR_ID,
          "instA leaderboard must be non-empty and contain player 101");

      System.out.println("Case 6 (future ACTIVE window does not shadow killed ranking): PASS"
          + " [selectedInst=" + instAId + ", futureInst=" + instB.instanceId()
          + ", leaderboardCount=" + board.size() + "]");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static List<Map<String, Object>> runKillAndClaimWave(
      ExecutorService pool, Database db, long instanceId, Instant now) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    List<Future<Map<String, Object>>> futures = new ArrayList<>(THREADS);
    futures.add(pool.submit(() -> {
      Map<String, Object> ov = new HashMap<>();
      barrier.await();
      var kill = WorldBossService.recordDamage(
          db, instanceId, PLAYER_CHAR_ID, "Hero", 0L, 1, 500L, now);
      check(kill.applied() && kill.killedNow() && kill.remainingHp() == 0L,
          "killer thread must cleanly kill boss");
      L085_WorldBossClaimV2Guard.handleGuardedDamageReward(db, PLAYER_CHAR_ID, now, ov);
      return ov;
    }));
    for (int i = 1; i < THREADS; i++) {
      futures.add(pool.submit(() -> {
        Map<String, Object> ov = new HashMap<>();
        barrier.await();
        L085_WorldBossClaimV2Guard.handleGuardedDamageReward(db, PLAYER_CHAR_ID, now, ov);
        return ov;
      }));
    }
    List<Map<String, Object>> out = new ArrayList<>(THREADS);
    for (Future<Map<String, Object>> f : futures) {
      out.add(f.get());
    }
    return out;
  }

  private static List<Map<String, Object>> runConcurrentClaims(
      ExecutorService pool, Database db, int characterId, Instant now) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    List<Future<Map<String, Object>>> futures = new ArrayList<>(THREADS);
    for (int i = 0; i < THREADS; i++) {
      Callable<Map<String, Object>> task = () -> {
        Map<String, Object> overrides = new HashMap<>();
        barrier.await();
        L085_WorldBossClaimV2Guard.handleGuardedDamageReward(db, characterId, now, overrides);
        return overrides;
      };
      futures.add(pool.submit(task));
    }
    List<Map<String, Object>> out = new ArrayList<>(THREADS);
    for (Future<Map<String, Object>> future : futures) {
      out.add(future.get());
    }
    return out;
  }

  private static Database openDb(Path dir, String name) {
    return new Database(
        dir.resolve(name).toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static long spawnAndKill(Database db, int bossLevel, long characterId, Instant t0)
      throws SQLException {
    WorldBossService.ensureSchema(db);
    WorldBossService.BossInstance inst = WorldBossService.spawnInstance(
        db, 0, bossLevel, "WB_S", "WB_N", 1000L, t0, t0.plusSeconds(300), t0);
    WorldBossService.DamageResult hit = WorldBossService.recordDamage(
        db, inst.instanceId(), characterId, "Hero", 0L, 1, 1000L, t0.plusSeconds(10));
    check(hit.applied() && hit.killedNow(), "boss must be killed in fixture");
    return inst.instanceId();
  }

  private static void seedInventorySchema(Database db, long characterId) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character(id INTEGER PRIMARY KEY,"
          + " account_id INTEGER NOT NULL, name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60)");
      st.execute("INSERT OR REPLACE INTO game_character VALUES(" + characterId + ", 1, 'Hero', 60)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("DELETE FROM InventoryExtendLevelInfo");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("DELETE FROM inventory_tab_map");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
          + " InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER,"
          + " Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES"
          + "(8101, 'Item_WB_Finish', 'CONSUME_TAB', 99, 0, 'HIGH', 0),"
          + "(8102, 'Item_WB_Damage', 'CONSUME_TAB', 99, 0, 'HIGH', 0),"
          + "(8103, 'Item_WB_Rank', 'CONSUME_TAB', 99, 0, 'HIGH', 0),"
          + "(8104, 'Item_WB_Percent', 'CONSUME_TAB', 99, 0, 'HIGH', 0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
          + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0,"
          + " option_choice TEXT)");
    }
  }

  private static int tableCount(Connection conn) throws SQLException {
    try (var ps = conn.prepareStatement(
        "SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('wb_instances','wb_damage_log')")) {
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int claimCount(Database db, long instanceId, long characterId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT count(*) FROM wb_reward_claims WHERE instance_id=? AND character_id=?")) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int inventoryRowCount(Database db, long characterId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT count(*) FROM character_inventory WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void writeCatalogXml(Path resDir, boolean enabled) throws Exception {
    Path xmlPath = resDir.resolve("Common/Database/WorldBossInfo_CN.xml");
    Files.createDirectories(xmlPath.getParent());
    String satSlot = enabled
        ? "<item><StartHourMinute value='(21,45)'/><PlayTime value='300'/><NeedMembers value='1'/></item>"
        : "";
    String xml = """
        <allm><WorldBossInfo>
          <Enable value='%s'/>
          <Schedules>
            <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
            <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
            <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
            <item><key value='Saturday'/><value>%s</value></item>
          </Schedules>
          <BossList><item><key value='0'/><value>
            <Name value='s'/><Cautions value='s'/><StageId value='WB_S'/><NpcId value='WB_N'/>
            <BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='1'/><value value='1000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='FinishR'/>
            <DamageRewards><item><key value='0'/><value value='DmgR'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='FinishR'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='RankR'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='PctR'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='FinishR'/><value><key value='Item_WB_Finish'/><value value='1'/></value></item>
            <item><key value='DmgR'/><value><key value='Item_WB_Damage'/><value value='1'/></value></item>
            <item><key value='RankR'/><value><key value='Item_WB_Rank'/><value value='1'/></value></item>
            <item><key value='PctR'/><value><key value='Item_WB_Percent'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """.formatted(enabled, satSlot);
    Files.writeString(xmlPath, xml, StandardCharsets.UTF_8);
  }

  private static Map<String, String> snapshotProperties() {
    Map<String, String> saved = new HashMap<>();
    for (String key : RESOURCE_KEYS) {
      saved.put(key, System.getProperty(key));
    }
    return saved;
  }

  private static void clearResourceProperties() {
    for (String key : RESOURCE_KEYS) {
      System.clearProperty(key);
    }
  }

  private static void restoreProperties(Map<String, String> saved) {
    for (Map.Entry<String, String> entry : saved.entrySet()) {
      if (entry.getValue() == null) {
        System.clearProperty(entry.getKey());
      } else {
        System.setProperty(entry.getKey(), entry.getValue());
      }
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
