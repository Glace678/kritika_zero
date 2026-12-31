// 【模块职责】验证 L011 灵魂石强化/异种升品合成/保底/锁定与 16 线程并发防双花闭环。
// 【上下游】使用独立临时 SQLite 验证 org.jfzr.expansion.l011 全链路；不触碰生产库或存量代码。
// 【线程模型与不变量】覆盖单线程确定性随机与 16 线程并发压测，严禁幽灵石、重复分解或余额漂移。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 python3 server-source/build.py。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l011.L011FeatureFlags;
import org.jfzr.expansion.l011.L011Opcode0x4498Disambiguator;
import org.jfzr.expansion.l011.L011SoulCapacityPolicy;
import org.jfzr.expansion.l011.L011SoulForgeService;
import org.jfzr.expansion.l011.L011SoulForgeService.CombineResult;
import org.jfzr.expansion.l011.L011SoulForgeService.DisassembleResult;
import org.jfzr.expansion.l011.L011SoulForgeService.EnhanceResult;
import org.jfzr.expansion.l011.L011SoulForgeTables;
import org.jfzr.expansion.l011.L011SoulForgeTables.CombineRule;
import org.jfzr.expansion.l011.L011SoulForgeTables.EnhanceRule;
import org.jfzr.expansion.l011.L011SoulForgeTables.Grade;
import org.jfzr.expansion.l011.L011SoulLockAndConcurrencyGuard;
import org.jfzr.expansion.l011.L011SoulPassiveBonusEngine;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9WireSoulInventory;

public final class L011SoulForgeAndAntiDupeTest {
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.ofEpochSecond(1_730_000_000L), ZoneOffset.UTC);

  private static int assertions;

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static final class ScriptedRandom implements LongSupplier {
    private final Deque<Long> queue = new ArrayDeque<>();
    private final long fallback;

    ScriptedRandom(long fallback, long... values) {
      this.fallback = fallback;
      for (long value : values) {
        queue.addLast(value);
      }
    }

    @Override
    public long getAsLong() {
      return queue.isEmpty() ? fallback : queue.removeFirst();
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l011-soul-forge-test-");
    try {
      String dbPath = tmpDir.resolve("l011.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedSchema(db);
        testOutOfTxnSchemaOnce(db);
        testGradeAliasesAndCombineWithAliasRows(tmpDir);
        testUnifiedFeatureFlagsAndLiveRollback();
        testEnhanceSuccessFailurePityAndRollback(db);
        testCombineCrossKindPityLockAndValidation(db);
        testLockAndDisassembleProtection(db);
        testConcurrentEnhanceVsDisassemble(db, true, 20);
        testConcurrentEnhanceVsDisassemble(db, false, 10);
      }
      System.out.println("PASS L011SoulForgeAndAntiDupeTest assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void seedSchema(Database db) throws Exception {
    execSql(db, "CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
    execSql(
        db,
        "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60,"
            + " gold INTEGER NOT NULL DEFAULT 0)");
    execSql(db, "CREATE TABLE SoulInfo (Id TEXT PRIMARY KEY, Grade TEXT NOT NULL)");
    Phase9Endgame.install(db);
    execSql(db, "INSERT INTO account VALUES (1,'forge_tester')");
    execSql(
        db,
        "INSERT INTO game_character VALUES"
            + " (101,1,'Enhancer',70,5000000),"
            + " (102,1,'Combiner',70,5000000),"
            + " (103,1,'StressHero',70,50000000)");
    execSql(
        db,
        "INSERT INTO SoulInfo(Id,Grade) VALUES"
            + " ('Soul_Low_A','LOW'),('Soul_Low_B','LOW'),('Soul_Low_C','LOW'),"
            + " ('Soul_Mid_A','MIDDLE'),('Soul_Mid_B','MIDDLE'),"
            + " ('Soul_High_A','HIGH'),('Soul_Rare_A','RARE'),"
            + " ('Soul_Legend_A','LEGEND'),('Soul_Myth_A','MYTH')");
    execSql(
        db,
        "INSERT INTO p9_goods(owner,item,n) VALUES"
            + " (101,'P9_Essence',500),(103,'P9_Essence',5000)");
  }

  private static void testEnhanceSuccessFailurePityAndRollback(Database db) throws Exception {
    long owner = 101L;
    long oid = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Mid_A", 0, true, 0);
    long unidOid = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Mid_A", 0, false, 1);

    L011SoulLockAndConcurrencyGuard guard = new L011SoulLockAndConcurrencyGuard();
    // 1. Safe zone +0..+4 succeeds 100% even with high RNG value 9999
    L011SoulForgeService safeService =
        new L011SoulForgeService(db, guard, new ScriptedRandom(9999L), FIXED_CLOCK);
    for (int lvl = 0; lvl < 5; lvl++) {
      long goldBefore = goldOf(db, owner);
      int essenceBefore = essenceOf(db, owner);
      EnhanceRule rule = L011SoulForgeTables.enhanceRule(Grade.MIDDLE, lvl);
      EnhanceResult res = safeService.enhanceSoul(owner, oid);
      check(res.succeeded() && !res.pityTriggered(), "safe zone +" + lvl + " succeeded without pity");
      check(res.previousLevel() == lvl && res.newLevel() == lvl + 1, "level incremented to " + (lvl + 1));
      check(res.goldSpent() == rule.goldCost() && res.essenceSpent() == rule.essenceCost(),
          "exact fee recorded");
      check(goldOf(db, owner) == goldBefore - rule.goldCost(), "gold deducted accurately");
      check(essenceOf(db, owner) == essenceBefore - rule.essenceCost(), "essence deducted accurately");
    }

    // 2. +5 -> +6: scripted failures until pity triggers, persisting across service instances
    EnhanceRule rule5 = L011SoulForgeTables.enhanceRule(Grade.MIDDLE, 5);
    for (int attempt = 1; attempt <= rule5.pityThreshold(); attempt++) {
      L011SoulForgeService failService =
          new L011SoulForgeService(db, guard, new ScriptedRandom(9999L), FIXED_CLOCK);
      EnhanceResult fail = failService.enhanceSoul(owner, oid);
      check(!fail.succeeded() && !fail.pityTriggered(), "attempt " + attempt + " failed as scripted");
      check(fail.newLevel() == 5, "stone preserved at +5 on failure");
      check(fail.pityCountAfter() == attempt, "pity count persisted as " + attempt);
    }
    check(
        scalar(db, "SELECT fail_count FROM l011_soul_pity WHERE owner=101 AND oid=" + oid)
            == rule5.pityThreshold(),
        "pity row persisted in SQLite");

    // Next attempt triggers 100% pity even when RNG returns 9999
    L011SoulForgeService pityService =
        new L011SoulForgeService(db, guard, new ScriptedRandom(9999L), FIXED_CLOCK);
    EnhanceResult pitySuccess = pityService.enhanceSoul(owner, oid);
    check(pitySuccess.succeeded() && pitySuccess.pityTriggered(), "pity guaranteed +5->+6");
    check(pitySuccess.newLevel() == 6 && pitySuccess.pityCountAfter() == 0, "pity reset after success");
    check(
        scalar(db, "SELECT count(*) FROM l011_soul_pity WHERE owner=101 AND oid=" + oid) == 0,
        "pity row cleared after success");

    // 3. Normal RNG success at +6 -> +7 with roll=0
    L011SoulForgeService winService =
        new L011SoulForgeService(db, guard, new ScriptedRandom(0L), FIXED_CLOCK);
    EnhanceResult normalWin = winService.enhanceSoul(owner, oid);
    check(normalWin.succeeded() && !normalWin.pityTriggered() && normalWin.newLevel() == 7,
        "deterministic roll=0 succeeded +6->+7");

    // 4. Reject unidentified soul & insufficient gold/essence with full atomic rollback
    rejects(() -> winService.enhanceSoul(owner, unidOid), "reject enhancing unidentified soul");
    long savedGold = goldOf(db, owner);
    int savedEssence = essenceOf(db, owner);
    execSql(db, "UPDATE game_character SET gold=1 WHERE id=101");
    rejects(() -> winService.enhanceSoul(owner, oid), "reject enhance with insufficient gold");
    check(goldOf(db, owner) == 1 && essenceOf(db, owner) == savedEssence,
        "insufficient gold rolled back essence too");
    execSql(db, "UPDATE game_character SET gold=" + savedGold + " WHERE id=101");
    execSql(db, "UPDATE p9_goods SET n=0 WHERE owner=101 AND item='P9_Essence'");
    rejects(() -> winService.enhanceSoul(owner, oid), "reject enhance with insufficient essence");
    check(goldOf(db, owner) == savedGold && essenceOf(db, owner) == 0,
        "insufficient essence rolled back gold too");
    execSql(db, "UPDATE p9_goods SET n=" + savedEssence + " WHERE owner=101 AND item='P9_Essence'");

    // 5. Reject max level (+15)
    long maxOid = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Mid_A", 15, true, 2);
    rejects(() -> winService.enhanceSoul(owner, maxOid), "reject enhancing +15 soul");
  }

  private static void testCombineCrossKindPityLockAndValidation(Database db) throws Exception {
    long owner = 102L;
    L011SoulLockAndConcurrencyGuard guard = new L011SoulLockAndConcurrencyGuard();

    // 1. Cross-kind same-grade (LOW) combine upgrade success with roll=0
    long a = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_A", 2, true, 0);
    long b = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_B", 0, true, 1);
    long c = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_C", 1, true, 2);

    // Reject duplicate OIDs [a,a,a] and [a,a,b]
    L011SoulForgeService winService =
        new L011SoulForgeService(db, guard, new ScriptedRandom(0L), FIXED_CLOCK);
    long goldBeforeRejects = goldOf(db, owner);
    rejects(() -> winService.combineSouls(owner, List.of(a, a, a)), "reject [a,a,a] duplicate OIDs");
    rejects(() -> winService.combineSouls(owner, List.of(a, a, b)), "reject [a,a,b] duplicate OIDs");

    // Reject equipped soul in combine
    winService.equipSoul(owner, a);
    rejects(() -> winService.combineSouls(owner, List.of(a, b, c)), "reject equipped soul in combine");
    winService.unequipSoul(owner, a);

    // Reject locked soul in combine (zero gold/stone loss)
    winService.setSoulLocked(owner, b, true);
    check(winService.isSoulLocked(owner, b), "soul b is locked");
    rejects(() -> winService.combineSouls(owner, List.of(a, b, c)), "reject locked soul in combine");
    check(goldOf(db, owner) == goldBeforeRejects, "locked combine rejection deducted zero gold");
    check(scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=102") == 3,
        "locked combine rejection deleted zero souls");
    winService.setSoulLocked(owner, b, false);

    // Valid cross-kind combine succeeds and upgrades LOW -> MIDDLE
    CombineRule lowRule = L011SoulForgeTables.combineRule(Grade.LOW);
    CombineResult upgraded = winService.combineSouls(owner, List.of(a, b, c));
    check(upgraded.upgraded() && !upgraded.pityTriggered(), "cross-kind LOW combine upgraded");
    check(upgraded.inputGrade() == Grade.LOW && upgraded.outputGrade() == Grade.MIDDLE,
        "output grade is MIDDLE");
    check(upgraded.identified(), "all-identified materials yield identified soul");
    check(upgraded.goldSpent() == lowRule.goldCost(), "exact combine gold fee recorded");
    check(goldOf(db, owner) == goldBeforeRejects - lowRule.goldCost(), "combine gold deducted");
    Map<Integer, Long> slotsAfter = Phase9WireSoulInventory.listSlots(db, owner);
    check(slotsAfter.size() == 1 && slotsAfter.containsValue(upgraded.createdOid()),
        "new combined soul occupies a valid free slot and old 3 slots freed");

    // 2. Combine failure rerolls same grade and builds pity until guaranteed upgrade
    L011SoulForgeService failService =
        new L011SoulForgeService(db, guard, new ScriptedRandom(9999L), FIXED_CLOCK);
    for (int i = 1; i <= lowRule.pityThreshold(); i++) {
      long m1 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_A", 0, true, 10);
      long m2 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_B", 0, true, 11);
      long m3 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_C", 0, true, 12);
      CombineResult fail = failService.combineSouls(owner, List.of(m1, m2, m3));
      check(!fail.upgraded() && !fail.pityTriggered(), "combine fail #" + i);
      check(fail.outputGrade() == Grade.LOW, "failed combine rerolls LOW grade");
      check(fail.pityCountAfter() == i, "combine pity accumulated to " + i);
      failService.disassembleSouls(owner, List.of(fail.createdOid()));
    }
    long p1 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_A", 0, true, 20);
    long p2 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_B", 0, false, 21);
    long p3 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_C", 0, true, 22);
    CombineResult pityUpgrade = failService.combineSouls(owner, List.of(p1, p2, p3));
    check(pityUpgrade.upgraded() && pityUpgrade.pityTriggered(), "combine pity triggered upgrade");
    check(pityUpgrade.outputGrade() == Grade.MIDDLE && pityUpgrade.pityCountAfter() == 0,
        "pity combine upgraded to MIDDLE and reset pity");
    check(!pityUpgrade.identified(), "mixed identified materials yield unidentified output");

    // 3. Reject cross-grade combine and MYTH combine
    long gLow = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_A", 0, true, 30);
    long gMid = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Mid_A", 0, true, 31);
    long gLow2 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_B", 0, true, 32);
    rejects(() -> winService.combineSouls(owner, List.of(gLow, gMid, gLow2)),
        "reject cross-grade combine");
    long myth1 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Myth_A", 0, true, 40);
    long myth2 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Myth_A", 0, true, 41);
    long myth3 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Myth_A", 0, true, 42);
    rejects(() -> winService.combineSouls(owner, List.of(myth1, myth2, myth3)),
        "reject MYTH combine");
  }

  private static void testLockAndDisassembleProtection(Database db) throws Exception {
    long owner = 102L;
    L011SoulForgeService service =
        new L011SoulForgeService(
            db, new L011SoulLockAndConcurrencyGuard(), new ScriptedRandom(9999L), FIXED_CLOCK);
    long oid = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Rare_A", 6, true, 50);
    service.setSoulLocked(owner, oid, true);
    check(
        scalar(db, "SELECT count(*) FROM l011_soul_lock WHERE owner=102 AND oid=" + oid) == 1,
        "locking soul inserts 1 row in l011_soul_lock");
    int essenceBefore = essenceOf(db, owner);
    rejects(() -> service.disassembleSouls(owner, List.of(oid)), "reject disassembling locked soul");
    check(essenceOf(db, owner) == essenceBefore, "rejected disassemble credited zero essence");
    service.setSoulLocked(owner, oid, false);
    check(
        scalar(db, "SELECT count(*) FROM l011_soul_lock WHERE owner=102 AND oid=" + oid) == 0,
        "unlocking soul uses DELETE semantics with no tombstone row");

    DisassembleResult res = service.disassembleSouls(owner, List.of(oid));
    int expectedGain = L011SoulForgeTables.disassembleEssence(Grade.RARE, 6);
    check(res.essenceGained() == expectedGain, "disassemble yielded expected essence");
    check(essenceOf(db, owner) == essenceBefore + expectedGain, "essence credited accurately");
    check(scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=102 AND oid=" + oid) == 0,
        "disassembled soul deleted");
    check(scalar(db, "SELECT count(*) FROM l011_soul_lock WHERE owner=102 AND oid=" + oid) == 0,
        "lock row cleaned after disassemble");
  }

  private static void testConcurrentEnhanceVsDisassemble(
      Database db, boolean sharedGuard, int rounds) throws Exception {
    long owner = 103L;
    int threads = 16;
    L011SoulLockAndConcurrencyGuard commonGuard = new L011SoulLockAndConcurrencyGuard();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      for (int round = 0; round < rounds; round++) {
        long oid = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_High_A", 5, true, 0);
        long goldBefore = goldOf(db, owner);
        int essenceBefore = essenceOf(db, owner);

        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger disassembleWins = new AtomicInteger();
        AtomicLong enhanceGoldSpent = new AtomicLong();
        AtomicInteger enhanceEssenceSpent = new AtomicInteger();
        AtomicInteger disassembleEssenceGained = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>(threads);

        for (int t = 0; t < threads; t++) {
          final boolean isEnhance = (t % 2 == 0);
          final L011SoulLockAndConcurrencyGuard threadGuard =
              sharedGuard ? commonGuard : new L011SoulLockAndConcurrencyGuard();
          final L011SoulForgeService svc =
              new L011SoulForgeService(db, threadGuard, new ScriptedRandom(0L), FIXED_CLOCK);
          futures.add(
              pool.submit(
                  () -> {
                    ready.countDown();
                    start.await();
                    try {
                      if (isEnhance) {
                        EnhanceResult r = svc.enhanceSoul(owner, oid);
                        enhanceGoldSpent.addAndGet(r.goldSpent());
                        enhanceEssenceSpent.addAndGet(r.essenceSpent());
                      } else {
                        DisassembleResult r = svc.disassembleSouls(owner, List.of(oid));
                        disassembleWins.incrementAndGet();
                        disassembleEssenceGained.addAndGet(r.essenceGained());
                      }
                    } catch (IllegalArgumentException | IllegalStateException expected) {
                      // Expected for losing contenders after stone is disassembled
                    }
                    return null;
                  }));
        }

        ready.await();
        start.countDown();
        for (Future<?> f : futures) {
          f.get();
        }

        check(disassembleWins.get() == 1,
            "round " + round + " (sharedGuard=" + sharedGuard + ") exactly 1 disassemble succeeded");
        check(scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=103 AND oid=" + oid) == 0,
            "stone deleted with no ghost row");
        check(scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=103 AND oid=" + oid) == 0,
            "slot row deleted with no orphan");
        check(scalar(db, "SELECT count(*) FROM l011_soul_pity WHERE owner=103 AND oid=" + oid) == 0,
            "no residual enhance pity row after disassemble");
        check(goldOf(db, owner) == goldBefore - enhanceGoldSpent.get(),
            "exact gold conservation under 16-thread race");
        check(
            essenceOf(db, owner)
                == essenceBefore - enhanceEssenceSpent.get() + disassembleEssenceGained.get(),
            "exact essence conservation under 16-thread race");
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void testOutOfTxnSchemaOnce(Database db) throws Exception {
    check(
        scalar(
                db,
                "SELECT count(*) FROM sqlite_master WHERE type='table'"
                    + " AND name IN ('l011_soul_lock','l011_soul_pity','l011_soul_combine_pity')")
            == 0,
        "forge extension tables absent before first out-of-txn ensureSchemaOnce");
    L011SoulLockAndConcurrencyGuard guard = new L011SoulLockAndConcurrencyGuard();
    guard.ensureSchemaOnce(db);
    check(
        scalar(
                db,
                "SELECT count(*) FROM sqlite_master WHERE type='table'"
                    + " AND name IN ('l011_soul_lock','l011_soul_pity','l011_soul_combine_pity')")
            == 3,
        "ensureSchemaOnce creates all forge extension tables outside WriteTxn");
    // Drop l011_soul_pity and verify a second ensureSchemaOnce does not re-execute DDL.
    execSql(db, "DROP TABLE l011_soul_pity");
    guard.ensureSchemaOnce(db);
    check(
        scalar(
                db,
                "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='l011_soul_pity'")
            == 0,
        "ensureSchemaOnce does not re-run DDL on repeated calls for same Database");
    // Explicit ensureSchema() idempotently recreates the table for downstream tests.
    L011SoulForgeService service =
        new L011SoulForgeService(db, guard, new ScriptedRandom(0L), FIXED_CLOCK);
    service.ensureSchema();
    check(
        scalar(
                db,
                "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='l011_soul_pity'")
            == 1,
        "explicit ensureSchema recreates missing extension table idempotently");
  }

  private static void testGradeAliasesAndCombineWithAliasRows(Path tmpDir) throws Exception {
    check(Grade.parse("LEGENDARY") == Grade.LEGEND, "LEGENDARY parses to Grade.LEGEND");
    check(Grade.parse("mythic") == Grade.MYTH, "mythic parses to Grade.MYTH");
    check(Grade.LEGEND.sqlAliases().contains("LEGENDARY"), "LEGEND sqlAliases contains LEGENDARY");
    check(Grade.MYTH.sqlAliases().contains("MYTHIC"), "MYTH sqlAliases contains MYTHIC");

    String aliasDbPath = tmpDir.resolve("l011-alias.db").toString();
    try (Database aliasDb =
        new Database(aliasDbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      execSql(aliasDb, "CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
      execSql(
          aliasDb,
          "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
              + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60,"
              + " gold INTEGER NOT NULL DEFAULT 0)");
      execSql(aliasDb, "CREATE TABLE SoulInfo (Id TEXT PRIMARY KEY, Grade TEXT NOT NULL)");
      Phase9Endgame.install(aliasDb);
      execSql(aliasDb, "INSERT INTO account VALUES (1,'alias_tester')");
      execSql(aliasDb, "INSERT INTO game_character VALUES (201,1,'AliasHero',70,5000000)");
      execSql(
          aliasDb,
          "INSERT INTO SoulInfo(Id,Grade) VALUES"
              + " ('Soul_Leg_Alias_1','LEGENDARY'),('Soul_Leg_Alias_2','LEGENDARY'),"
              + " ('Soul_Leg_Alias_3','LEGENDARY'),('Soul_Myth_Alias_1','MYTHIC')");

      long s1 = Phase9WireSoulInventory.storeSoulAtSlot(aliasDb, 201L, "Soul_Leg_Alias_1", 0, true, 0);
      long s2 = Phase9WireSoulInventory.storeSoulAtSlot(aliasDb, 201L, "Soul_Leg_Alias_2", 0, true, 1);
      long s3 = Phase9WireSoulInventory.storeSoulAtSlot(aliasDb, 201L, "Soul_Leg_Alias_3", 0, true, 2);

      L011SoulForgeService service =
          new L011SoulForgeService(
              aliasDb,
              new L011SoulLockAndConcurrencyGuard(),
              new ScriptedRandom(0L),
              FIXED_CLOCK);
      CombineResult result = service.combineSouls(201L, List.of(s1, s2, s3));
      check(
          result.inputGrade() == Grade.LEGEND && result.outputGrade() == Grade.MYTH,
          "LEGENDARY materials upgrade to MYTH");
      check(
          "Soul_Myth_Alias_1".equals(result.createdKind()),
          "combineSouls selects MYTHIC SoulInfo entry via sqlAliases");
    }
  }

  private static void testUnifiedFeatureFlagsAndLiveRollback() {
    try {
      L011FeatureFlags.resetSoulEnabled();
      check(L011FeatureFlags.isSoulEnabled(), "L011FeatureFlags defaults to true");
      check(L011Opcode0x4498Disambiguator.isEnabled(), "Disambiguator defaults to true");
      check(L011SoulCapacityPolicy.isEnabled(), "CapacityPolicy defaults to true");
      check(L011SoulPassiveBonusEngine.isEnabled(), "PassiveBonusEngine defaults to true");
      check(L011SoulForgeService.isEnabled(), "ForgeService defaults to true");

      System.setProperty(L011FeatureFlags.PROPERTY_SOUL_ENABLED, "false");
      check(!L011FeatureFlags.isSoulEnabled(), "L011FeatureFlags live-reads false");
      check(!L011Opcode0x4498Disambiguator.isEnabled(), "Disambiguator live-reads false");
      check(!L011SoulCapacityPolicy.isEnabled(), "CapacityPolicy live-reads false");
      check(!L011SoulPassiveBonusEngine.isEnabled(), "PassiveBonusEngine live-reads false");
      check(!L011SoulForgeService.isEnabled(), "ForgeService live-reads false");

      System.setProperty(L011FeatureFlags.PROPERTY_SOUL_ENABLED, "true");
      check(L011FeatureFlags.isSoulEnabled(), "L011FeatureFlags live-restores true");
      check(L011Opcode0x4498Disambiguator.isEnabled(), "Disambiguator live-restores true");
      check(L011SoulCapacityPolicy.isEnabled(), "CapacityPolicy live-restores true");
      check(L011SoulPassiveBonusEngine.isEnabled(), "PassiveBonusEngine live-restores true");
      check(L011SoulForgeService.isEnabled(), "ForgeService live-restores true");

      L011SoulPassiveBonusEngine.setEnabled(false);
      check(
          "false".equals(System.getProperty(L011FeatureFlags.PROPERTY_SOUL_ENABLED))
              && !L011SoulForgeService.isEnabled(),
          "setEnabled(false) syncs with JVM system property");
      L011SoulPassiveBonusEngine.setEnabled(true);
      check(
          "true".equals(System.getProperty(L011FeatureFlags.PROPERTY_SOUL_ENABLED))
              && L011SoulForgeService.isEnabled(),
          "setEnabled(true) syncs with JVM system property");
    } finally {
      L011FeatureFlags.resetSoulEnabled();
    }
  }

  private static long goldOf(Database db, long owner) throws Exception {
    return scalar(db, "SELECT gold FROM game_character WHERE id=" + owner);
  }

  private static int essenceOf(Database db, long owner) throws Exception {
    return (int)
        scalar(
            db,
            "SELECT coalesce(sum(n),0) FROM p9_goods WHERE owner="
                + owner
                + " AND item='P9_Essence'");
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "missing row for " + sql);
      return rs.getLong(1);
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void rejects(Action action, String msg) {
    try {
      action.run();
    } catch (IllegalArgumentException | IllegalStateException expected) {
      assertions++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError("Unexpected exception for " + msg + ": " + unexpected, unexpected);
    }
    throw new AssertionError("Should reject: " + msg);
  }
}
