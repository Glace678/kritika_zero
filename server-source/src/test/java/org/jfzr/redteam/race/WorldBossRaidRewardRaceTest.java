/* 【模块职责】以 32 线程 CyclicBarrier 实弹验证 L085_WorldBossClaimGuard 的快照并发发布、空/禁用目录门禁、未来窗口优选与单事务防重放。
 * 【上游入口与下游输出】独立 main 入口直接调用 L085_WorldBossClaimGuard 与 WorldBossService，读写隔离临时 SQLite 库并输出断言摘要。
 * 【线程模型与不变量】32 线程同步栅栏起跑并隔离恢复全部系统属性与临时目录；零外部测试框架依赖，不修改任何存量源码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整防御胶囊逻辑后用 javac/java 运行本类，确保 4 组并发与回归断言全部通过。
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
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.redteam.guards.L085_WorldBossClaimGuard;
import org.jfzr.world.zenithboss.WorldBossCatalog;
import org.jfzr.world.zenithboss.WorldBossService;

public final class WorldBossRaidRewardRaceTest {
  private static final int THREADS = 32;
  private static final int COLD_START_ROUNDS = 20;
  private static final int PLAYER_CHAR_ID = 101;
  private static final String[] RESOURCE_KEYS = {
      "jfzr.resourceRoot", "jfzr.resource.root", "resource.root", "jfzr.config"
  };

  private WorldBossRaidRewardRaceTest() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> savedProps = snapshotProperties();
    try {
      verifyColdStartCatalogSnapshotRace();
      verifyEmptyAndDisabledCatalogGate();
      verifyFutureWindowPrefersClaimableInstance();
      verifySingleTxAuthoritativeHpAndReplayControl();
      System.out.println("PASS WorldBossRaidRewardRaceTest: all 4 live concurrency assertions passed");
    } finally {
      restoreProperties(savedProps);
      L085_WorldBossClaimGuard.clearCatalogCache();
      L085_WorldBossClaimGuard.setFallbackServerConfig(null);
    }
  }

  private static void verifyColdStartCatalogSnapshotRace() throws Exception {
    Path tmpDir = Files.createTempDirectory("l085-dcl-race-");
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try {
      Path validRes = tmpDir.resolve("res-valid");
      writeCatalogXml(validRes, true);
      clearResourceProperties();
      System.setProperty("jfzr.resource.root", validRes.toString());

      int totalReads = 0;
      int emptyTears = 0;
      for (int round = 0; round < COLD_START_ROUNDS; round++) {
        L085_WorldBossClaimGuard.clearCatalogCache();
        CyclicBarrier barrier = new CyclicBarrier(THREADS);
        List<Future<Optional<WorldBossCatalog>>> futures = new ArrayList<>(THREADS);
        for (int i = 0; i < THREADS; i++) {
          futures.add(pool.submit(() -> {
            barrier.await();
            return L085_WorldBossClaimGuard.loadCatalogOrEmpty();
          }));
        }
        for (Future<Optional<WorldBossCatalog>> future : futures) {
          totalReads++;
          Optional<WorldBossCatalog> loaded = future.get();
          if (loaded.isEmpty() || !loaded.get().enabled()) {
            emptyTears++;
          }
        }
      }
      check(emptyTears == 0, "cold-start DCL snapshot had torn empty reads: " + emptyTears);
      check(totalReads == THREADS * COLD_START_ROUNDS, "expected all concurrent reads recorded");

      // Also verify standard resource.root fallback when jfzr.resourceRoot and jfzr.resource.root are unset.
      clearResourceProperties();
      L085_WorldBossClaimGuard.clearCatalogCache();
      System.setProperty("resource.root", validRes.toString());
      Optional<WorldBossCatalog> fallbackLoaded = L085_WorldBossClaimGuard.loadCatalogOrEmpty();
      check(fallbackLoaded.isPresent() && fallbackLoaded.get().enabled(),
          "resource.root fallback must load enabled catalog");

      System.out.println("Case 1 (32-thread DCL cold-start catalog snapshot): PASS"
          + " [reads=" + totalReads + ", hits=" + (totalReads - emptyTears) + ", emptyTears=" + emptyTears + "]");
    } finally {
      pool.shutdownNow();
      deleteTree(tmpDir);
    }
  }

  private static void verifyEmptyAndDisabledCatalogGate() throws Exception {
    Path tmpDir = Files.createTempDirectory("l085-empty-catalog-");
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try (Database db = openDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-21T12:00:00Z");
      long instId = spawnAndKill(db, PLAYER_CHAR_ID, t0);
      seedInventorySchema(db, PLAYER_CHAR_ID);

      // Subcase A: missing catalog (empty resource directory)
      Path emptyRes = tmpDir.resolve("res-empty");
      Files.createDirectories(emptyRes);
      clearResourceProperties();
      L085_WorldBossClaimGuard.clearCatalogCache();
      System.setProperty("jfzr.resource.root", emptyRes.toString());

      List<Map<String, Object>> emptyResults = runConcurrentClaims(pool, db, PLAYER_CHAR_ID, t0.plusSeconds(30));
      for (Map<String, Object> ov : emptyResults) {
        check(Integer.valueOf(6).equals(ov.get("Result")),
            "empty catalog must return Result=6, got " + ov.get("Result"));
      }
      check(claimCount(db, instId, PLAYER_CHAR_ID) == 0,
          "empty catalog must write 0 rows to wb_reward_claims");
      check(inventoryRowCount(db, PLAYER_CHAR_ID) == 0,
          "empty catalog must grant 0 inventory items");

      // Subcase B: disabled catalog (Enable=false)
      Path disabledRes = tmpDir.resolve("res-disabled");
      writeCatalogXml(disabledRes, false);
      clearResourceProperties();
      L085_WorldBossClaimGuard.clearCatalogCache();
      System.setProperty("jfzr.resource.root", disabledRes.toString());

      List<Map<String, Object>> disabledResults = runConcurrentClaims(pool, db, PLAYER_CHAR_ID, t0.plusSeconds(35));
      for (Map<String, Object> ov : disabledResults) {
        check(Integer.valueOf(6).equals(ov.get("Result")),
            "disabled catalog must return Result=6, got " + ov.get("Result"));
      }
      check(claimCount(db, instId, PLAYER_CHAR_ID) == 0,
          "disabled catalog must write 0 rows to wb_reward_claims");
      check(inventoryRowCount(db, PLAYER_CHAR_ID) == 0,
          "disabled catalog must grant 0 inventory items");

      // Subcase C: restore valid catalog and retry -> succeeds with 4 items
      Path validRes = tmpDir.resolve("res-valid");
      writeCatalogXml(validRes, true);
      clearResourceProperties();
      L085_WorldBossClaimGuard.clearCatalogCache();
      System.setProperty("jfzr.resource.root", validRes.toString());

      Map<String, Object> retryOverrides = new HashMap<>();
      L085_WorldBossClaimGuard.handleGuardedDamageReward(db, PLAYER_CHAR_ID, t0.plusSeconds(40), retryOverrides);
      check(Integer.valueOf(0).equals(retryOverrides.get("Result")),
          "retry with valid catalog must return Result=0, got " + retryOverrides.get("Result"));
      check(Long.valueOf(0L).equals(retryOverrides.get("Hp")),
          "killed boss authoritative Hp must be 0, got " + retryOverrides.get("Hp"));
      check(claimCount(db, instId, PLAYER_CHAR_ID) == 1,
          "retry must persist exactly 1 wb_reward_claims row");
      check(inventoryRowCount(db, PLAYER_CHAR_ID) == 4,
          "retry must grant all 4 reward items, got " + inventoryRowCount(db, PLAYER_CHAR_ID));

      System.out.println("Case 2 (32-thread empty & disabled catalog gate + recovery): PASS"
          + " [emptyResult6=32, disabledResult6=32, claimsBeforeFix=0, retryResult=0, invRows=4]");
    } finally {
      pool.shutdownNow();
      deleteTree(tmpDir);
    }
  }

  private static void verifyFutureWindowPrefersClaimableInstance() throws Exception {
    Path tmpDir = Files.createTempDirectory("l085-future-window-");
    try (Database db = openDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-21T12:00:00Z");
      long instAId = spawnAndKill(db, PLAYER_CHAR_ID, t0);
      seedInventorySchema(db, PLAYER_CHAR_ID);

      // Pre-generate future active window instB starting 1 hour later
      Instant claimNow = t0.plusSeconds(60);
      WorldBossService.BossInstance instB = WorldBossService.spawnInstance(
          db, 0, 1, "WB_S", "WB_N", 1000L,
          claimNow.plusSeconds(3600), claimNow.plusSeconds(7200), claimNow);
      check(instB.instanceId() > instAId && "ACTIVE".equals(instB.status()),
          "future instB must be ACTIVE with higher instance_id");

      try (Connection conn = db.open()) {
        Optional<WorldBossService.BossInstance> baselineLatest =
            WorldBossService.latestInstance(conn, claimNow);
        check(baselineLatest.isPresent() && baselineLatest.get().instanceId() == instB.instanceId(),
            "baseline latestInstance demonstrates future window shadowing instB");

        Optional<WorldBossService.BossInstance> guardedSelected =
            L085_WorldBossClaimGuard.selectClaimableOrActiveInstance(conn, claimNow);
        check(guardedSelected.isPresent() && guardedSelected.get().instanceId() == instAId,
            "guard must prefer claimable instA over future instB");
      }

      Path validRes = tmpDir.resolve("res-valid");
      writeCatalogXml(validRes, true);
      clearResourceProperties();
      L085_WorldBossClaimGuard.clearCatalogCache();
      System.setProperty("jfzr.resource.root", validRes.toString());

      Map<String, Object> overrides = new HashMap<>();
      L085_WorldBossClaimGuard.handleGuardedDamageReward(db, PLAYER_CHAR_ID, claimNow, overrides);
      check(Integer.valueOf(0).equals(overrides.get("Result")),
          "guarded claim with future instB must return Result=0, got " + overrides.get("Result"));
      check(Long.valueOf(0L).equals(overrides.get("Hp")),
          "guarded claim authoritative Hp must match killed instA Hp=0");
      check(claimCount(db, instAId, PLAYER_CHAR_ID) == 1, "instA must have 1 claim row");
      check(claimCount(db, instB.instanceId(), PLAYER_CHAR_ID) == 0, "future instB must have 0 claim rows");
      check(inventoryRowCount(db, PLAYER_CHAR_ID) == 4, "must grant all 4 reward items for instA");

      System.out.println("Case 3 (future window pre-gen prefers claimable instA): PASS"
          + " [selectedInst=" + instAId + "(KILLED), futureInst=" + instB.instanceId()
          + "(ACTIVE), Result=0, invRows=4]");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifySingleTxAuthoritativeHpAndReplayControl() throws Exception {
    Path tmpDir = Files.createTempDirectory("l085-replay-control-");
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try (Database db = openDb(tmpDir)) {
      Path validRes = tmpDir.resolve("res-valid");
      writeCatalogXml(validRes, true);
      clearResourceProperties();
      L085_WorldBossClaimGuard.clearCatalogCache();
      System.setProperty("jfzr.resource.root", validRes.toString());

      Instant t0 = Instant.parse("2026-12-21T12:00:00Z");
      WorldBossService.ensureSchema(db);
      WorldBossService.BossInstance activeInst = WorldBossService.spawnInstance(
          db, 0, 1, "WB_S", "WB_N", 1000L, t0, t0.plusSeconds(600), t0);
      seedInventorySchema(db, PLAYER_CHAR_ID);

      // Partial damage: boss still active with currentHp=650 -> guard must return Result=3 and Hp=650
      var partial = WorldBossService.recordDamage(
          db, activeInst.instanceId(), PLAYER_CHAR_ID, "Hero", 0L, 1, 350L, t0.plusSeconds(5));
      check(partial.applied() && !partial.killedNow() && partial.remainingHp() == 650L,
          "partial damage leaves 650 HP");
      Map<String, Object> activeOv = new HashMap<>();
      L085_WorldBossClaimGuard.handleGuardedDamageReward(db, PLAYER_CHAR_ID, t0.plusSeconds(6), activeOv);
      check(Integer.valueOf(3).equals(activeOv.get("Result")),
          "active boss must return Result=3 (not_finished), got " + activeOv.get("Result"));
      check(Long.valueOf(650L).equals(activeOv.get("Hp")),
          "active boss authoritative Hp must equal 650, got " + activeOv.get("Hp"));

      // Kill the boss -> currentHp=0, then fire 32 concurrent claim replays
      var kill = WorldBossService.recordDamage(
          db, activeInst.instanceId(), PLAYER_CHAR_ID, "Hero", 0L, 1, 650L, t0.plusSeconds(10));
      check(kill.applied() && kill.killedNow() && kill.remainingHp() == 0L, "boss killed cleanly");

      List<Map<String, Object>> results =
          runConcurrentClaims(pool, db, PLAYER_CHAR_ID, t0.plusSeconds(20));
      AtomicInteger claimed = new AtomicInteger();
      AtomicInteger alreadyClaimed = new AtomicInteger();
      for (Map<String, Object> ov : results) {
        Object code = ov.get("Result");
        check(Long.valueOf(0L).equals(ov.get("Hp")),
            "every replay response must report authoritative Hp=0, got " + ov.get("Hp"));
        if (Integer.valueOf(0).equals(code)) {
          claimed.incrementAndGet();
        } else if (Integer.valueOf(2).equals(code)) {
          alreadyClaimed.incrementAndGet();
        } else {
          throw new AssertionError("Unexpected Result code in 32-thread replay: " + code);
        }
      }

      int dbClaims = claimCount(db, activeInst.instanceId(), PLAYER_CHAR_ID);
      int invRows = inventoryRowCount(db, PLAYER_CHAR_ID);
      check(claimed.get() == 1, "expected claimed=1, got " + claimed.get());
      check(alreadyClaimed.get() == THREADS - 1,
          "expected alreadyClaimed=31, got " + alreadyClaimed.get());
      check(dbClaims == 1, "expected db_claims=1, got " + dbClaims);
      check(invRows == 4, "expected inv_rows=4, got " + invRows);

      System.out.println("Case 4 (single-tx authoritative Hp & 32-thread replay negative control): PASS"
          + " [activeHp=650, claimed=" + claimed.get() + ", alreadyClaimed=" + alreadyClaimed.get()
          + ", db_claims=" + dbClaims + ", inv_rows=" + invRows + "]");
    } finally {
      pool.shutdownNow();
      deleteTree(tmpDir);
    }
  }

  private static List<Map<String, Object>> runConcurrentClaims(
      ExecutorService pool, Database db, int characterId, Instant now) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    List<Future<Map<String, Object>>> futures = new ArrayList<>(THREADS);
    for (int i = 0; i < THREADS; i++) {
      Callable<Map<String, Object>> task = () -> {
        Map<String, Object> overrides = new HashMap<>();
        barrier.await();
        L085_WorldBossClaimGuard.handleGuardedDamageReward(db, characterId, now, overrides);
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

  private static Database openDb(Path tmpDir) {
    return new Database(
        tmpDir.resolve("wb_l085.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static long spawnAndKill(Database db, long characterId, Instant t0) throws SQLException {
    WorldBossService.ensureSchema(db);
    WorldBossService.BossInstance inst = WorldBossService.spawnInstance(
        db, 0, 1, "WB_S", "WB_N", 1000L, t0, t0.plusSeconds(300), t0);
    WorldBossService.DamageResult hit = WorldBossService.recordDamage(
        db, inst.instanceId(), characterId, "Hero", 0L, 1, 1000L, t0.plusSeconds(10));
    check(hit.applied() && hit.killedNow(), "boss must be killed in test fixture");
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
