// 【模块职责】压测 L013ScopedPassiveCache 在 16 线程交错读写、切角、版本失效与重启重算下的零串号与零偏差。
// 【上游入口与下游输出】构造隔离 SQLite 与最小 XML 图鉴目录，验证账号层/角色层分离、原子 CAS 拒绝陈旧写入与重启一致性。
// 【线程模型与不变量】16 线程并发无死锁、0 跨角色串号、0 重复累加、陈旧 epoch 写入被原子拒绝、重启重算偏差为 0.0。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.expansion.l013.L013CrestAdvancementHandler;
import org.jfzr.expansion.l013.L013CrestCurveTable;
import org.jfzr.expansion.l013.L013CrestPassiveAggregator;
import org.jfzr.expansion.l013.L013CrestProgressionService;
import org.jfzr.expansion.l013.L013ItemCollectionRegisterHandler;
import org.jfzr.expansion.l013.L013ItemCollectionRegisterHandler.RegisterRequest;
import org.jfzr.expansion.l013.L013ItemCollectionRegisterHandler.RegisterResult;
import org.jfzr.expansion.l013.L013PassiveFingerprints;
import org.jfzr.expansion.l013.L013ScopedPassiveCache;
import org.jfzr.expansion.l013.L013ScopedPassiveCache.AccountLayerStamp;
import org.jfzr.expansion.l013.L013ScopedPassiveCache.CacheMetrics;
import org.jfzr.expansion.l013.L013ScopedPassiveCache.CharacterLayerStamp;
import org.jfzr.expansion.l013.L013ScopedPassiveCache.ScopedBonusSnapshot;
import org.jfzr.expansion.l013.L013StatusRevisionHook;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.CollectionPassiveService.Category;
import org.jfzr.game.PlayerStatusCalculator;

public final class L013PassiveCacheIsolationTest {
  private static final int THREAD_COUNT = 16;
  private static final int ITERATIONS_PER_THREAD = 200;
  private static final double EPSILON = 1e-9;
  private static final String LEGACY_SYNTHETIC_ENHANCE = "L013_CrestEnhancePower";
  private static final String LEGACY_SYNTHETIC_GROWTH = "L013_CrestGrowthPower";
  private static final Map<String, Double> EXPECTED_MAIN_CHAR_CREST =
      expectedLegacyCrestStats(10, 6);
  private static final Map<String, Double> EXPECTED_ALT_CHAR_CREST =
      expectedLegacyCrestStats(4, 2);
  private static int assertions;

  private L013PassiveCacheIsolationTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l013-passive-cache-");
    try {
      Path resourceDir = prepareCatalogs(tempDir.resolve("resources"));
      Path dbPath = tempDir.resolve("l013_cache.db");
      SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
      try (Database db = new Database(dbPath.toString(), solo)) {
        seedDatabase(db);
        L013ScopedPassiveCache cache = new L013ScopedPassiveCache();
        verifyCasRejectsStaleSnapshots(db, resourceDir, cache);
        verifySixteenThreadIsolationStress(db, resourceDir.toString(), cache);
        verifySwitchAndRestartZeroDrift(db, resourceDir.toString(), cache);
        verifyAccountFingerprintAndInvalidationSync(db, resourceDir.toString());
        verifyStandardStatsPassPlayerStatusCalculator(tempDir.resolve("panel_check"));
      }
      System.out.println("PASS L013PassiveCacheIsolationTest (" + assertions + " assertions)");
    } finally {
      L013ScopedPassiveCache.shared().invalidateAll();
      deleteTree(tempDir);
    }
  }

  private static Map<String, Double> expectedLegacyCrestStats(int enhanceLevel, int growthLevel) {
    TreeMap<String, Double> totals = new TreeMap<>();
    int star = L013CrestCurveTable.MIN_STAR;
    L013CrestCurveTable.enhanceBonuses(star, enhanceLevel)
        .forEach((k, v) -> totals.merge(k, v, Double::sum));
    int clampedGrowth = Math.min(growthLevel, L013CrestCurveTable.maxSlotGrowth(star));
    if (clampedGrowth > 0) {
      L013CrestCurveTable.growthBonuses(star, new int[] {clampedGrowth, 0, 0, 0})
          .forEach((k, v) -> totals.merge(k, v, Double::sum));
    }
    return Map.copyOf(totals);
  }

  private static void verifyCasRejectsStaleSnapshots(
      Database db, Path resourceDir, L013ScopedPassiveCache cache) {
    Path dbFile = db.file().toAbsolutePath().normalize();
    Path rootPath = resourceDir.toAbsolutePath().normalize();

    long staleAccountEpoch = cache.accountEpoch(1L);
    long freshAccountEpoch = cache.onCollectionChanged(1L);
    check(freshAccountEpoch > staleAccountEpoch, "accountEpoch monotonically increased");

    AccountLayerStamp staleAccountStamp =
        new AccountLayerStamp(dbFile, rootPath, 1L, staleAccountEpoch, 111L);
    boolean staleAccountCommitted =
        cache.commitAccountSnapshot(staleAccountStamp, Map.of("Power", 9999.0));
    check(!staleAccountCommitted, "stale account snapshot rejected by CAS");

    long staleCharEpoch = cache.characterEpoch(1L, 102L);
    long freshCharEpoch = cache.onCharacterCrestChanged(1L, 102L);
    check(freshCharEpoch > staleCharEpoch, "charEpoch monotonically increased");

    CharacterLayerStamp staleCharStamp =
        new CharacterLayerStamp(dbFile, rootPath, 1L, 102L, staleCharEpoch, 222L);
    boolean staleCharCommitted =
        cache.commitCharacterSnapshot(staleCharStamp, Map.of("AttackPower", 8888.0));
    check(!staleCharCommitted, "stale character snapshot rejected by CAS");

    CacheMetrics metrics = cache.metrics();
    check(metrics.staleWritesRejected() >= 2, "staleWritesRejected recorded both rejections");

    ScopedBonusSnapshot altSnap = cache.resolveSnapshot(db, resourceDir.toString(), 102L);
    check(
        !altSnap.merged().containsKey("AttackPower"),
        "rejected stale character snapshot did not leak into alt char 102");
    check(
        !altSnap.merged().containsKey(LEGACY_SYNTHETIC_ENHANCE)
            && !altSnap.merged().containsKey(LEGACY_SYNTHETIC_GROWTH),
        "no legacy synthetic keys in alt snapshot");
    check(
        Double.compare(altSnap.merged().getOrDefault("Power", 0.0), 4.5) == 0,
        "rejected stale account snapshot did not overwrite Power=4.5");
  }

  private static void verifySixteenThreadIsolationStress(
      Database db, String resourceRoot, L013ScopedPassiveCache cache) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREAD_COUNT);
    CountDownLatch startGate = new CountDownLatch(1);
    AtomicInteger crossRoleLeaks = new AtomicInteger();
    AtomicInteger duplicateAccumulations = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();

    for (int i = 0; i < THREAD_COUNT; i++) {
      final int workerId = i;
      futures.add(
          pool.submit(
              () -> {
                awaitLatch(startGate);
                runWorkerLoop(
                    workerId, db, resourceRoot, cache, crossRoleLeaks, duplicateAccumulations);
              }));
    }
    startGate.countDown();
    for (Future<?> future : futures) {
      future.get(30, TimeUnit.SECONDS);
    }
    pool.shutdown();
    check(pool.awaitTermination(10, TimeUnit.SECONDS), "16-thread stress pool terminated cleanly");
    check(crossRoleLeaks.get() == 0, "zero cross-role passive leaks under 16-thread churn");
    check(duplicateAccumulations.get() == 0, "zero duplicate bonus accumulation under concurrency");
  }

  private static void runWorkerLoop(
      int workerId,
      Database db,
      String resourceRoot,
      L013ScopedPassiveCache cache,
      AtomicInteger crossRoleLeaks,
      AtomicInteger duplicateAccumulations) {
    for (int iter = 0; iter < ITERATIONS_PER_THREAD; iter++) {
      if (workerId < 8) {
        verifyAltSnapshotUnderLoad(db, resourceRoot, cache, crossRoleLeaks, duplicateAccumulations);
      } else if (workerId < 12) {
        verifyMainSnapshotUnderLoad(db, resourceRoot, cache, duplicateAccumulations);
      } else if (workerId < 14) {
        cache.onCharacterSwitch(1L, 101L, 102L);
        cache.onCharacterSwitch(1L, 102L, 101L);
        cache.onCharacterCrestChanged(1L, 101L);
      } else {
        cache.onCollectionChanged(1L);
        verifyOtherAccountSnapshotUnderLoad(db, resourceRoot, cache, crossRoleLeaks);
      }
    }
  }

  private static void verifyAltSnapshotUnderLoad(
      Database db,
      String resourceRoot,
      L013ScopedPassiveCache cache,
      AtomicInteger crossRoleLeaks,
      AtomicInteger duplicateAccumulations) {
    ScopedBonusSnapshot snap = cache.resolveSnapshot(db, resourceRoot, 102L);
    if (!snap.characterLayer().isEmpty()
        || snap.merged().containsKey("AttackPower")
        || snap.merged().containsKey("MaxHp")
        || snap.merged().containsKey(LEGACY_SYNTHETIC_ENHANCE)
        || snap.merged().containsKey(LEGACY_SYNTHETIC_GROWTH)) {
      crossRoleLeaks.incrementAndGet();
    }
    if (Double.compare(snap.merged().getOrDefault("Power", -1.0), 4.5) != 0
        || Double.compare(snap.merged().getOrDefault("Speed", -1.0), 0.25) != 0
        || snap.merged().size() != 2) {
      duplicateAccumulations.incrementAndGet();
    }
  }

  private static void verifyMainSnapshotUnderLoad(
      Database db,
      String resourceRoot,
      L013ScopedPassiveCache cache,
      AtomicInteger duplicateAccumulations) {
    ScopedBonusSnapshot snap = cache.resolveSnapshot(db, resourceRoot, 101L);
    if (snap.merged().containsKey(LEGACY_SYNTHETIC_ENHANCE)
        || snap.merged().containsKey(LEGACY_SYNTHETIC_GROWTH)) {
      duplicateAccumulations.incrementAndGet();
      return;
    }
    if (Double.compare(snap.merged().getOrDefault("Power", -1.0), 4.5) != 0
        || Double.compare(snap.merged().getOrDefault("Speed", -1.0), 0.25) != 0
        || !matchesExpectedStats(snap.merged(), EXPECTED_MAIN_CHAR_CREST)
        || snap.merged().size() != 2 + EXPECTED_MAIN_CHAR_CREST.size()) {
      duplicateAccumulations.incrementAndGet();
    }
  }

  private static boolean matchesExpectedStats(
      Map<String, Double> actual, Map<String, Double> expected) {
    for (Map.Entry<String, Double> entry : expected.entrySet()) {
      Double got = actual.get(entry.getKey());
      if (got == null || Math.abs(got - entry.getValue()) > EPSILON) {
        return false;
      }
    }
    return true;
  }

  private static void verifyOtherAccountSnapshotUnderLoad(
      Database db,
      String resourceRoot,
      L013ScopedPassiveCache cache,
      AtomicInteger crossRoleLeaks) {
    ScopedBonusSnapshot snap = cache.resolveSnapshot(db, resourceRoot, 201L);
    if (!snap.merged().equals(Map.of("Power", 4.5)) || !snap.characterLayer().isEmpty()) {
      crossRoleLeaks.incrementAndGet();
    }
  }

  private static void verifySwitchAndRestartZeroDrift(
      Database db, String resourceRoot, L013ScopedPassiveCache liveCache) throws Exception {
    // 角色 102 新增自身强化/成长，再新增账号共享 TRANSFORM 图鉴，随后切角并模拟服务端重启
    L013CrestProgressionService.enhanceCrest(db, 102L, "north", 4, liveCache);
    L013CrestProgressionService.growCrest(db, 102L, "north", 0, 2, liveCache);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO p4_account_collection VALUES(1, 'TRANSFORM', 'Twin:One')");
    }
    liveCache.onCollectionChanged(1L);
    liveCache.onCharacterSwitch(1L, 102L, 101L);

    Map<String, Double> liveMain = liveCache.resolveMergedBonuses(db, resourceRoot, 101L);
    Map<String, Double> liveAlt = liveCache.resolveMergedBonuses(db, resourceRoot, 102L);
    check(Double.compare(liveMain.get("Power"), 6.0) == 0, "main sees updated account Power=6.0");
    check(Double.compare(liveAlt.get("Power"), 6.0) == 0, "alt sees updated account Power=6.0");
    check(
        matchesExpectedStats(liveAlt, EXPECTED_ALT_CHAR_CREST),
        "alt standard crest stats match L013CrestCurveTable");
    check(
        matchesExpectedStats(liveMain, EXPECTED_MAIN_CHAR_CREST),
        "main standard crest stats remain isolated from alt");
    check(
        !liveMain.containsKey(LEGACY_SYNTHETIC_ENHANCE)
            && !liveMain.containsKey(LEGACY_SYNTHETIC_GROWTH)
            && !liveAlt.containsKey(LEGACY_SYNTHETIC_ENHANCE)
            && !liveAlt.containsKey(LEGACY_SYNTHETIC_GROWTH),
        "no synthetic crest keys emitted after switch");

    // 模拟服务端重启：清空上游缓存并构造全新双层缓存实例重算
    CollectionPassiveService.invalidateAll();
    L013ScopedPassiveCache restartedCache = new L013ScopedPassiveCache();
    Map<String, Double> restartedMain = restartedCache.resolveMergedBonuses(db, resourceRoot, 101L);
    Map<String, Double> restartedAlt = restartedCache.resolveMergedBonuses(db, resourceRoot, 102L);
    assertZeroDrift(liveMain, restartedMain, "main char 101 restart recompute");
    assertZeroDrift(liveAlt, restartedAlt, "alt char 102 restart recompute");
  }

  private static void verifyAccountFingerprintAndInvalidationSync(
      Database db, String resourceRoot) throws Exception {
    L013CrestAdvancementHandler.install(db);
    L013ScopedPassiveCache shared = L013ScopedPassiveCache.shared();
    shared.invalidateAll();

    long fpBefore = L013PassiveFingerprints.readAccountFingerprint(db, 1L);
    Map<String, Double> beforeBonuses = shared.resolveMergedBonuses(db, resourceRoot, 101L);
    check(beforeBonuses.containsKey("AttackPower"), "baseline bonuses populated");

    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO l013_crest_advancement("
              + "account_id,character_id,crest_id,star_tier,enhance_level,"
              + "slot0_growth,slot1_growth,slot2_growth,slot3_growth,updated_at)"
              + " VALUES(1,101,'north',2,3,2,1,0,0,1760000001)");
    }
    long fpAfterInsert = L013PassiveFingerprints.readAccountFingerprint(db, 1L);
    check(fpAfterInsert != fpBefore, "l013_crest_advancement insert changes account fingerprint");

    // Even without explicit invalidation, fingerprint change refreshes account layer immediately.
    Map<String, Double> afterInsertBonuses = shared.resolveMergedBonuses(db, resourceRoot, 102L);
    Map<String, Double> expectedCrest = L013CrestPassiveAggregator.crestAdvancementBonuses(db, 102L);
    check(
        matchesExpectedStats(afterInsertBonuses, expectedCrest),
        "shared cache immediately reflects l013_crest_advancement via fingerprint");
    check(
        !afterInsertBonuses.containsKey(LEGACY_SYNTHETIC_ENHANCE)
            && !afterInsertBonuses.containsKey(LEGACY_SYNTHETIC_GROWTH),
        "structured crest bonuses omit synthetic keys");

    // Update l013_crest_advancement + trigger L013StatusRevisionHook.afterCommit
    long acctEpochBeforeHook = shared.accountEpoch(1L);
    long charEpochBeforeHook = shared.characterEpoch(1L, 101L);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "UPDATE l013_crest_advancement SET enhance_level=5, slot2_growth=4"
              + " WHERE account_id=1 AND crest_id='north'");
    }
    long fpAfterUpdate = L013PassiveFingerprints.readAccountFingerprint(db, 1L);
    check(fpAfterUpdate != fpAfterInsert, "l013_crest_advancement update changes account fingerprint");

    L013StatusRevisionHook.afterCommit(1L, 101L, 0x2267, "north", 2L, null, null);
    check(
        shared.accountEpoch(1L) == acctEpochBeforeHook + 1,
        "L013StatusRevisionHook.afterCommit increments shared accountEpoch");
    check(
        shared.characterEpoch(1L, 101L) == charEpochBeforeHook + 1,
        "L013StatusRevisionHook.afterCommit increments shared characterEpoch");
    Map<String, Double> afterHookBonuses = shared.resolveMergedBonuses(db, resourceRoot, 101L);
    Map<String, Double> expectedUpdated = L013CrestPassiveAggregator.crestAdvancementBonuses(db, 101L);
    check(
        matchesExpectedStats(afterHookBonuses, expectedUpdated),
        "afterCommit refresh returns updated crest advancement stats (1x, no legacy double-count)");

    // Verify L013ItemCollectionRegisterHandler.register increments shared accountEpoch
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL,"
              + " item_serial INTEGER NOT NULL DEFAULT 9001, item_serial_hi INTEGER DEFAULT 0,"
              + " item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
              + " grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100,"
              + " stack_count INTEGER NOT NULL, equipped INTEGER DEFAULT 0,"
              + " enhance_level INTEGER NOT NULL DEFAULT 0,"
              + " created_at TEXT DEFAULT CURRENT_TIMESTAMP,"
              + " option_choice TEXT, expire_time TEXT DEFAULT '', tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_status_revision("
              + "character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "INSERT INTO character_inventory(character_id,slot_key,tab,slot_index,item_serial,item_id,stack_count)"
              + " VALUES(201, 1, 0, 1, 9001, 'Transform_Item_1', 1)");
    }
    long acct2EpochBefore = shared.accountEpoch(2L);
    Map<String, Double> acct2Before = shared.resolveMergedBonuses(db, resourceRoot, 201L);
    check(Double.compare(acct2Before.getOrDefault("Power", 0.0), 4.5) == 0, "acct2 Power=4.5 before 0xE990");

    RegisterResult reg =
        L013ItemCollectionRegisterHandler.register(
            db,
            resourceRoot,
            201L,
            new RegisterRequest("Twin:One", "Transform_Item_1", Category.TRANSFORM, "", 0, 1),
            0,
            List.of(),
            1_760_000_100L);
    check(reg.accepted(), "0xE990 register succeeded: " + reg.rejectReason());
    check(
        shared.accountEpoch(2L) == acct2EpochBefore + 1,
        "L013ItemCollectionRegisterHandler.register increments shared accountEpoch");
    Map<String, Double> acct2After = shared.resolveMergedBonuses(db, resourceRoot, 201L);
    check(Double.compare(acct2After.getOrDefault("Power", 0.0), 6.0) == 0, "acct2 sees updated Power=6.0");
  }

  private static void verifyStandardStatsPassPlayerStatusCalculator(Path panelDir)
      throws Exception {
    Path dbDir = Files.createDirectories(panelDir.resolve("Common/Database"));
    Path formulaDir = Files.createDirectories(panelDir.resolve("Common/Script/Formula"));
    Files.writeString(
        dbDir.resolve("CrestCollectionInfo_CN.xml"),
        """
        <allm><CrestCollectionInfo>
          <Crests><item><key value="Crest_Panel"/><value value="2"/></item></Crests>
          <CollectionGroups><item><Collections><item>
            <Id value="PanelGroup"/><Crests><item value="Crest_Panel"/></Crests>
          </item></Collections></item></CollectionGroups>
          <CollectionEffects><item>
            <Id value="PanelGroup"/><Crests><item value="Crest_Panel"/></Crests>
            <Status><item><key value="AttackPower"/><value value="10.0"/></item></Status>
          </item></CollectionEffects>
        </CrestCollectionInfo></allm>""");
    Files.writeString(
        formulaDir.resolve("PlayerStatus.lua"),
        """
        PlayerStatus["DEFAULT"]["AttackPower"].Basis = 100;
        PlayerStatus["DEFAULT"]["AttackPower"].Increment = 10;
        PlayerStatus["DEFAULT"]["CriticalRating"].Basis = 200;
        PlayerStatus["DEFAULT"]["CriticalRating"].Increment = 5;
        PlayerStatus["DEFAULT"]["MaxHp"].Basis = 1000;
        PlayerStatus["DEFAULT"]["MaxHp"].Increment = 50;
        PlayerStatus["DEFAULT"]["AttackSpeed"].Basis = 100;
        PlayerStatus["DEFAULT"]["AttackSpeed"].Increment = 0;
        PlayerStatus["WARRIOR"]["AttackPower"].Basis = 120;
        PlayerStatus["WARRIOR"]["AttackPower"].Increment = 12;
        PlayerStatus["WARRIOR"]["CriticalRating"].Basis = 220;
        PlayerStatus["WARRIOR"]["CriticalRating"].Increment = 6;
        PlayerStatus["WARRIOR"]["MaxHp"].Basis = 1200;
        PlayerStatus["WARRIOR"]["MaxHp"].Increment = 60;
        PlayerStatus["WARRIOR"]["AttackSpeed"].Basis = 100;
        PlayerStatus["WARRIOR"]["AttackSpeed"].Increment = 0;
        """);
    Files.writeString(
        formulaDir.resolve("UpdateStatus.lua"),
        """
        local hasFloatStatusList = { "AttackPower", "AttackSpeed", "CriticalRating", "CriticalDamageRate" }
        function CommonStatusInit(actor)
          actor:SetFloat("AttackSpeed", 100.0);
          actor:SetFloat("CriticalDamageRate", 1.5);
        end
        function CalculatePlayerStatus(actor)
          actor:SetFloat("AttackSpeed", 100.0);
        end
        """);
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    try (Database panelDb = new Database(panelDir.resolve("panel.db").toString(), solo)) {
      try (Connection conn = panelDb.open();
          Statement st = conn.createStatement()) {
        for (String sql :
            List.of(
                "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER NOT NULL,"
                    + "level INTEGER DEFAULT 60,delete_at TEXT)",
                "CREATE TABLE p4_account_collection(account_id INTEGER,category TEXT,collection_id TEXT,"
                    + "PRIMARY KEY(account_id,category,collection_id))",
                "CREATE TABLE character_quest_title(oid INTEGER PRIMARY KEY,character_id INTEGER,title_id TEXT,expire_time TEXT)",
                "CREATE TABLE quest_title_definition(title_id TEXT PRIMARY KEY,definition_xml TEXT)",
                "CREATE TABLE p4_selected_title(character_id INTEGER NOT NULL,slot INTEGER NOT NULL,oid INTEGER NOT NULL,PRIMARY KEY(character_id,slot))",
                "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,Id TEXT,BaseStatusId TEXT)",
                "CREATE TABLE DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,StatusType TEXT,Range TEXT)",
                "CREATE TABLE character_quest_permanent_stat(character_id INTEGER,status_key TEXT,value INTEGER)",
                "CREATE TABLE account_vip(account_id INTEGER,membership_expire TEXT,vip_point INTEGER)",
                "CREATE TABLE vip_effect_status(status_key TEXT,status_value REAL,vip_step TEXT,step_level INTEGER)",
                "CREATE TABLE vip_level_rule(level INTEGER,min_point INTEGER,tier TEXT,sub INTEGER)",
                "CREATE TABLE stage_combat_power_setting(key TEXT PRIMARY KEY,value REAL)",
                "INSERT INTO stage_combat_power_setting VALUES('percent',100.0),('primary_step',20.0),"
                    + "('primary_linear',0.0005),('primary_step_bonus',0.03),('attack_factor',1.0),"
                    + "('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),"
                    + "('critical_Min',0.0),('critical_Max',6.0)",
                "CREATE TABLE stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY,required_rating REAL)",
                "INSERT INTO stage_combat_power_critical_requirement VALUES(60, 1800.0)",
                "INSERT INTO ClassInfo VALUES(1, 1, 'WARRIOR', '')",
                "INSERT INTO DefaultStatusData VALUES(1,'AttackPower','Float',''),"
                    + "(2,'AttackSpeed','Float',''),(3,'CriticalRating','Float',''),"
                    + "(4,'CriticalDamageRate','Float',''),(5,'MaxHp','Int64','')",
                "INSERT INTO game_character(id,account_id,level) VALUES(501, 50, 60)",
                "INSERT INTO p4_account_collection VALUES(50, 'CREST', 'Crest_Panel')")) {
          st.execute(sql);
        }
      }
      L013CrestAdvancementHandler.install(panelDb);
      try (Connection conn = panelDb.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO l013_crest_advancement("
                + "account_id,character_id,crest_id,star_tier,enhance_level,"
                + "slot0_growth,slot1_growth,slot2_growth,slot3_growth,updated_at)"
                + " VALUES(50,501,'Crest_Panel',2,4,3,2,1,4,1760000200)");
      }
      Map<String, Double> scopedBonuses =
          L013ScopedPassiveCache.shared()
              .resolveMergedBonuses(panelDb, panelDir.toString(), 501L);
      PlayerStatusCalculator calc = new PlayerStatusCalculator(panelDb, panelDir.toString());
      EquipmentSnapshot snap = new EquipmentSnapshot(501L, List.of(), "unarmed", Map.of());
      PlayerStatusCalculator.Result baseStatus = calc.calculate("WARRIOR", 60, snap);
      L013CrestPassiveAggregator.ProjectedStatus projected =
          L013CrestPassiveAggregator.projectPlayerStatus(
              panelDb, panelDir.toString(), calc, "WARRIOR", 60, snap);
      for (String statKey : List.of("AttackPower", "CriticalRating", "CriticalDamageRate", "MaxHp")) {
        double expectedDelta = scopedBonuses.getOrDefault(statKey, 0.0);
        check(expectedDelta > 0.0, "scoped cache emits positive standard stat " + statKey);
        double actualDelta =
            projected.values().getOrDefault(statKey, 0.0)
                - baseStatus.values().getOrDefault(statKey, 0.0);
        check(
            Math.abs(actualDelta - expectedDelta) <= EPSILON,
            "PlayerStatusCalculator passes through 100% of " + statKey);
      }
      check(
          !projected.values().containsKey(LEGACY_SYNTHETIC_ENHANCE)
              && !projected.values().containsKey(LEGACY_SYNTHETIC_GROWTH),
          "projected player status contains zero synthetic crest keys");
    }
  }

  private static void assertZeroDrift(
      Map<String, Double> expected, Map<String, Double> actual, String label) {
    check(expected.keySet().equals(actual.keySet()), label + " key sets match");
    for (Map.Entry<String, Double> entry : expected.entrySet()) {
      double delta = Math.abs(entry.getValue() - actual.get(entry.getKey()));
      check(delta <= EPSILON, label + " zero drift for " + entry.getKey() + ", delta=" + delta);
    }
  }

  private static Path prepareCatalogs(Path root) throws Exception {
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    String entry =
        """
        <allm><Collections><item><Id value="Twin:One"/>
        <TargetItemIds><item value="%s"/></TargetItemIds>
        <RewardStatus><item><key value="Power"/><value value="%s"/></item></RewardStatus>
        </item></Collections></allm>""";
    String crestXml =
        """
        <allm><CrestCollectionInfo>
          <Crests>
            <item><key value="north"/><value/></item>
            <item><key value="south"/><value/></item>
          </Crests>
          <CollectionGroups><item><Collections><item>
            <Id value="axis"/><Crests><item value="south"/><item value="north"/></Crests>
          </item></Collections></item></CollectionGroups>
          <CollectionEffects><item>
            <Id value="axis"/><Crests><item value="north"/><item value="south"/></Crests>
            <Status><item><key value="Speed"/><value value="0.25"/></item></Status>
          </item></CollectionEffects>
        </CrestCollectionInfo></allm>""";
    Files.writeString(dbDir.resolve("PetCollectionInfo_CN.xml"), entry.formatted("Pet_Item_1", "4.5"));
    Files.writeString(
        dbDir.resolve("TransformCollectionInfo_CN.xml"), entry.formatted("Transform_Item_1", "1.5"));
    Files.writeString(dbDir.resolve("CrestCollectionInfo_CN.xml"), crestXml);
    return root;
  }

  private static void seedDatabase(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER)");
      st.execute("INSERT INTO game_character VALUES(101, 1), (102, 1), (201, 2)");
      st.execute("CREATE TABLE p4_account_collection("
          + "account_id INTEGER, category TEXT, collection_id TEXT,"
          + " PRIMARY KEY(account_id, category, collection_id))");
      st.execute("INSERT INTO p4_account_collection VALUES"
          + "(1, 'PET', 'Twin:One'), (1, 'CREST', 'north'), (1, 'CREST', 'south'),"
          + "(1, 'CREST', 'axis'), (2, 'PET', 'Twin:One')");
      st.execute("CREATE TABLE p9_traits(owner INTEGER, k TEXT, v INTEGER NOT NULL CHECK(v>=0),"
          + " PRIMARY KEY(owner, k))");
      // 角色 101 高阶进阶；角色 102 无进阶；账号 2 角色 201 即使存在孤立 trait 但账号未解锁也不应生效
      st.execute("INSERT INTO p9_traits VALUES"
          + "(101, 'crest:north', 1), (101, 'enhance:north', 10), (101, 'growth:north', 6),"
          + "(201, 'enhance:north', 99)");
    }
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Stress worker interrupted", interrupted);
    }
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("L013PassiveCacheIsolationTest failed: " + label);
    }
    assertions++;
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
