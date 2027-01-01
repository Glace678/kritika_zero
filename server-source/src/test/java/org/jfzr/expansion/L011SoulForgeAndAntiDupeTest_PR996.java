// 【模块职责】验证 L011 灵魂石强化（0x0BA8）、异种3合1合成（0x24FC）、分解（0x3913）、锁定态与16线程并发防双花。
// 【上下游】使用独立临时 SQLite 库回归测试 L011SoulForgeTables_PR996/Guard/Service；不触碰生产数据或存量业务类。
// 【线程模型与不变量】覆盖单线程确定性种子验证与16并发线程强化+分解竞态压测；严禁双花、幽灵石、残留保底或余额漂移。
// 【验证入口】先执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py，再编译运行本测试主类。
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
import java.util.Random;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l011.L011SoulForgeService_PR996;
import org.jfzr.expansion.l011.L011SoulForgeService_PR996.CombineResult;
import org.jfzr.expansion.l011.L011SoulForgeService_PR996.DisassembleResult;
import org.jfzr.expansion.l011.L011SoulForgeService_PR996.EnhanceResult;
import org.jfzr.expansion.l011.L011SoulForgeTables_PR996;
import org.jfzr.expansion.l011.L011SoulForgeTables_PR996.CombineRule;
import org.jfzr.expansion.l011.L011SoulForgeTables_PR996.EnhanceRule;
import org.jfzr.expansion.l011.L011SoulForgeTables_PR996.SoulGrade;
import org.jfzr.expansion.l011.L011SoulLockAndConcurrencyGuard_PR996;
import org.jfzr.expansion.l011.L011SoulOptionStore;
import org.jfzr.expansion.l011.L011SoulOptionStore.SoulOption;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9WireSoulInventory;

public final class L011SoulForgeAndAntiDupeTest_PR996 {
  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.ofEpochSecond(1_760_000_000L), ZoneOffset.UTC);

  private static int assertions;

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void rejects(Action action, String msg) {
    try {
      action.run();
    } catch (IllegalArgumentException | IllegalStateException | java.sql.SQLException expected) {
      assertions++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError("Unexpected exception for " + msg + ": " + unexpected, unexpected);
    }
    throw new AssertionError("Should reject: " + msg);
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

  private static final class QueueRandom implements LongSupplier {
    private final Deque<Long> values = new ArrayDeque<>();

    QueueRandom(long... seq) {
      for (long v : seq) {
        values.addLast(v);
      }
    }

    @Override
    public long getAsLong() {
      if (values.isEmpty()) {
        return 0L;
      }
      return values.removeFirst();
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l011-soul-forge-test-");
    try {
      String dbPath = tmpDir.resolve("l011.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedSchema(db);
        testReadOnlyLockBeforeSchema(db);
        testEnhanceSuccessFailPityAndRollback(db);
        testCombineHeterogeneousPityAndGuards(db);
        testCombineOptionsAndOrphanCleanup(db);
        testDisassembleAndLockCleanup(db);
        testConcurrent16ThreadsEnhanceVsDisassemble(db);
        testConcurrent16ThreadsDbOptimisticLockFallback(db);
      }
      System.out.println("PASS L011SoulForgeAndAntiDupeTest_PR996 assertions=" + assertions);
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
            + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 70,"
            + " gold INTEGER NOT NULL DEFAULT 0)");
    execSql(db, "CREATE TABLE SoulInfo (Id TEXT PRIMARY KEY, Grade TEXT NOT NULL)");
    Phase9Endgame.install(db);
    execSql(db, "INSERT INTO account VALUES (1,'l011_alice'),(2,'l011_bob')");
    execSql(
        db,
        "INSERT INTO game_character VALUES"
            + " (201,1,'ForgeHero',70,5000000),"
            + " (202,2,'RaceHero',70,5000000)");
    execSql(
        db,
        "INSERT INTO SoulInfo(Id,Grade) VALUES"
            + " ('Soul_Low_A','LOW'),('Soul_Low_B','LOW'),('Soul_Low_C','LOW'),"
            + " ('Soul_Mid_A','MIDDLE'),('Soul_Mid_B','MIDDLE'),('Soul_Mid_C','MIDDLE'),"
            + " ('Soul_High_A','HIGH'),('Soul_High_B','HIGH'),"
            + " ('Soul_Rare_A','RARE'),('Soul_Legend_A','LEGEND'),"
            + " ('Soul_Myth_A','MYTH')");
  }

  private static void testReadOnlyLockBeforeSchema(Database db) throws Exception {
    L011SoulForgeService_PR996 service = new L011SoulForgeService_PR996();
    check(!service.isSoulLocked(db, 201L, 1L), "未建表前 isSoulLocked 应返回 false");
    check(
        scalar(
                db,
                "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='l011_soul_lock'")
            == 0,
        "只读 isSoulLocked 不得创建 l011_soul_lock 表");
  }

  private static void testEnhanceSuccessFailPityAndRollback(Database db) throws Exception {
    long owner = 201L;
    execSql(db, "UPDATE game_character SET gold=500000 WHERE id=" + owner);
    execSql(
        db,
        "INSERT OR REPLACE INTO p9_goods(owner,item,n) VALUES (" + owner + ",'P9_Essence',200)");
    long oid = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Mid_A", 0, true, 0);

    // +0..+4 均 100% 必成（即使随机数为 9999），精准扣费
    QueueRandom rng = new QueueRandom(9999L, 9999L, 9999L, 9999L, 9999L);
    L011SoulForgeService_PR996 service =
        new L011SoulForgeService_PR996(new L011SoulLockAndConcurrencyGuard_PR996(), rng, FIXED_CLOCK);
    long expectedGold = 500_000L;
    long expectedEssence = 200L;
    for (int lvl = 0; lvl < 5; lvl++) {
      EnhanceRule rule = L011SoulForgeTables_PR996.enhanceRule(SoulGrade.MIDDLE, lvl);
      EnhanceResult r = service.enhanceSoul(db, owner, oid);
      expectedGold -= rule.goldCost();
      expectedEssence -= rule.essenceCost();
      check(
          r.succeeded()
              && !r.pityTriggered()
              && r.previousLevel() == lvl
              && r.newLevel() == lvl + 1
              && r.goldSpent() == rule.goldCost()
              && r.essenceSpent() == rule.essenceCost()
              && r.remainingGold() == expectedGold
              && r.remainingEssence() == expectedEssence,
          "0x0BA8 +" + lvl + "->+" + (lvl + 1) + " 必成与扣费校验");
    }

    // +5 强化：MIDDLE +5 阈值=2，连续两次失败（roll=9500, 9600），第三次触发保底 100% 必成
    EnhanceRule rule5 = L011SoulForgeTables_PR996.enhanceRule(SoulGrade.MIDDLE, 5);
    QueueRandom rngPity = new QueueRandom(9500L, 9600L, 9999L, 100L);
    L011SoulForgeService_PR996 pityService =
        new L011SoulForgeService_PR996(service.guard(), rngPity, FIXED_CLOCK);

    EnhanceResult fail1 = pityService.enhanceSoul(db, owner, oid);
    expectedGold -= rule5.goldCost();
    expectedEssence -= rule5.essenceCost();
    check(
        !fail1.succeeded()
            && !fail1.pityTriggered()
            && fail1.newLevel() == 5
            && fail1.pityFailCount() == 1
            && fail1.remainingGold() == expectedGold
            && fail1.remainingEssence() == expectedEssence,
        "0x0BA8 首次失败不毁石且保底计数=1");
    check(
        scalar(db, "SELECT fail_count FROM l011_soul_pity WHERE owner=201 AND oid=" + oid) == 1,
        "l011_soul_pity 持久化 fail_count=1");

    EnhanceResult fail2 = pityService.enhanceSoul(db, owner, oid);
    expectedGold -= rule5.goldCost();
    expectedEssence -= rule5.essenceCost();
    check(
        !fail2.succeeded()
            && fail2.newLevel() == 5
            && fail2.pityFailCount() == 2,
        "0x0BA8 第二次失败保底计数达到阈值 2");

    // 第三次：达到阈值，触发保底 100% 成功并清零保底，不消耗失败随机数
    EnhanceResult pityHit = pityService.enhanceSoul(db, owner, oid);
    expectedGold -= rule5.goldCost();
    expectedEssence -= rule5.essenceCost();
    check(
        pityHit.succeeded()
            && pityHit.pityTriggered()
            && pityHit.newLevel() == 6
            && pityHit.pityFailCount() == 0
            && pityHit.remainingGold() == expectedGold
            && pityHit.remainingEssence() == expectedEssence,
        "0x0BA8 触发保底 100% 必成并升至 +6");
    check(
        scalar(db, "SELECT count(*) FROM l011_soul_pity WHERE owner=201 AND oid=" + oid) == 0,
        "保底触发后清空 l011_soul_pity 记录");

    // 金币不足回滚测试：精华、等级与保底均不变
    execSql(db, "UPDATE game_character SET gold=10 WHERE id=" + owner);
    long essenceSnap = scalar(db, "SELECT n FROM p9_goods WHERE owner=201 AND item='P9_Essence'");
    rejects(() -> pityService.enhanceSoul(db, owner, oid), "金币不足应拒绝强化");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=201") == 10
            && scalar(db, "SELECT n FROM p9_goods WHERE owner=201 AND item='P9_Essence'")
                == essenceSnap
            && scalar(db, "SELECT lvl FROM p9_souls WHERE oid=" + oid) == 6,
        "金币不足整事务回滚，精华与等级不变");

    // 精华不足回滚测试：金币、等级与保底均不变
    execSql(db, "UPDATE game_character SET gold=500000 WHERE id=" + owner);
    execSql(db, "UPDATE p9_goods SET n=1 WHERE owner=201 AND item='P9_Essence'");
    rejects(() -> pityService.enhanceSoul(db, owner, oid), "精华不足应拒绝强化");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=201") == 500000
            && scalar(db, "SELECT n FROM p9_goods WHERE owner=201 AND item='P9_Essence'") == 1
            && scalar(db, "SELECT lvl FROM p9_souls WHERE oid=" + oid) == 6,
        "精华不足整事务回滚，金币不得被扣除");

    // 未鉴定 / 已穿戴 / 满级 +15 拒绝测试
    execSql(db, "UPDATE p9_goods SET n=200 WHERE owner=201 AND item='P9_Essence'");
    long unidOid = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Mid_B", 0, false, 1);
    long maxOid = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Mid_C", 15, true, 2);
    rejects(() -> pityService.enhanceSoul(db, owner, unidOid), "未鉴定灵魂石禁止强化");
    rejects(() -> pityService.enhanceSoul(db, owner, maxOid), "满级 +15 灵魂石禁止强化");
    pityService.equipSoul(db, owner, oid);
    rejects(() -> pityService.enhanceSoul(db, owner, oid), "已穿戴灵魂石禁止强化");
    pityService.unequipSoul(db, owner, oid);
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=201") == 500000
            && scalar(db, "SELECT n FROM p9_goods WHERE owner=201 AND item='P9_Essence'") == 200,
        "非法强化请求均零扣费");
  }

  private static void testCombineHeterogeneousPityAndGuards(Database db) throws Exception {
    long owner = 201L;
    execSql(db, "DELETE FROM p9_souls WHERE owner=" + owner);
    execSql(db, "DELETE FROM p9_soul_slot WHERE owner=" + owner);
    execSql(db, "UPDATE game_character SET gold=500000 WHERE id=" + owner);

    // 1. 同品阶异种 3 合 1 升品成功（MIDDLE -> HIGH）
    long m1 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Mid_A", 2, true, 0);
    long m2 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Mid_B", 0, true, 1);
    long m3 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Mid_C", 1, true, 2);
    CombineRule midRule = L011SoulForgeTables_PR996.combineRule(SoulGrade.MIDDLE);

    // 重复 OID [m1,m1,m1] 必须拒绝且零扣费
    L011SoulForgeService_PR996 guardCheckService =
        new L011SoulForgeService_PR996(
            new L011SoulLockAndConcurrencyGuard_PR996(), new QueueRandom(0L, 0L), FIXED_CLOCK);
    rejects(
        () -> guardCheckService.combineSouls(db, owner, List.of(m1, m1, m1)),
        "重复 OID [a,a,a] 合成必须拒绝");
    rejects(
        () -> guardCheckService.combineSouls(db, owner, List.of(m1, m1, m2)),
        "重复 OID [a,a,b] 合成必须拒绝");

    // 含已穿戴灵魂石必须拒绝且零扣费
    guardCheckService.equipSoul(db, owner, m1);
    rejects(
        () -> guardCheckService.combineSouls(db, owner, List.of(m1, m2, m3)),
        "含已穿戴灵魂石合成必须拒绝");
    guardCheckService.unequipSoul(db, owner, m1);

    // 含已锁定灵魂石必须拒绝且零扣费
    guardCheckService.setSoulLocked(db, owner, m2, true);
    check(guardCheckService.isSoulLocked(db, owner, m2), "灵魂石已进入锁定态");
    rejects(
        () -> guardCheckService.combineSouls(db, owner, List.of(m1, m2, m3)),
        "含已锁定灵魂石合成必须拒绝");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=201") == 500000
            && scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=201") == 3,
        "重复/已穿戴/已锁定合成拒绝后零扣费且材料石完好");

    // 解锁后异种 3 合 1 升品成功
    guardCheckService.setSoulLocked(db, owner, m2, false);
    CombineResult upgraded = guardCheckService.combineSouls(db, owner, List.of(m1, m2, m3));
    check(
        upgraded.upgraded()
            && !upgraded.pityTriggered()
            && upgraded.sourceGrade() == SoulGrade.MIDDLE
            && upgraded.resultGrade() == SoulGrade.HIGH
            && upgraded.identified()
            && upgraded.resultSlot() >= 0
            && upgraded.goldSpent() == midRule.goldCost()
            && upgraded.remainingGold() == 500_000L - midRule.goldCost(),
        "0x24FC 异种 3 合 1 升品至 HIGH 成功并扣金币");
    check(
        scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=201") == 1
            && scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=201") == 1
            && scalar(db, "SELECT identified FROM p9_souls WHERE oid=" + upgraded.resultOid()) == 1,
        "0x24FC 删除 3 颗材料并保持槽位 1:1 与鉴定态");

    // 2. 升品保底触发（LOW -> MIDDLE，pityThreshold=2）：两次失败重随 LOW，第三次保底必升 MIDDLE
    // roll=9000(>7500) -> 失败，pick=1; roll=9500 -> 失败，pick=0; 保底触发不掷概率，pick=2
    QueueRandom combineRng = new QueueRandom(9000L, 1L, 9500L, 0L, 2L);
    L011SoulForgeService_PR996 pityCombineService =
        new L011SoulForgeService_PR996(guardCheckService.guard(), combineRng, FIXED_CLOCK);
    CombineRule lowRule = L011SoulForgeTables_PR996.combineRule(SoulGrade.LOW);
    long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=201");

    for (int attempt = 1; attempt <= 2; attempt++) {
      long a = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_A", 0, false, 10);
      long b = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_B", 0, true, 11);
      long c = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_C", 0, true, 12);
      CombineResult fail = pityCombineService.combineSouls(db, owner, List.of(a, b, c));
      goldBefore -= lowRule.goldCost();
      check(
          !fail.upgraded()
              && !fail.pityTriggered()
              && fail.resultGrade() == SoulGrade.LOW
              && !fail.identified()
              && fail.pityFailCount() == attempt
              && fail.remainingGold() == goldBefore,
          "0x24FC 第 " + attempt + " 次升品失败同品阶重随且保底计数=" + attempt);
      execSql(db, "DELETE FROM p9_souls WHERE oid=" + fail.resultOid());
      execSql(db, "DELETE FROM p9_soul_slot WHERE oid=" + fail.resultOid());
    }

    long a3 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_A", 0, true, 10);
    long b3 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_B", 0, true, 11);
    long c3 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_C", 0, true, 12);
    CombineResult pityUp = pityCombineService.combineSouls(db, owner, List.of(a3, b3, c3));
    goldBefore -= lowRule.goldCost();
    check(
        pityUp.upgraded()
            && pityUp.pityTriggered()
            && pityUp.resultGrade() == SoulGrade.MIDDLE
            && pityUp.pityFailCount() == 0
            && pityUp.remainingGold() == goldBefore,
        "0x24FC 达到升品保底阈值 100% 升品至 MIDDLE 并清零保底");
    check(
        scalar(
                db,
                "SELECT count(*) FROM l011_soul_combine_pity WHERE owner=201 AND grade='LOW'")
            == 0,
        "升品保底触发后清空 l011_soul_combine_pity");

    // 3. 跨品阶与最高品阶（MYTH）拒绝
    long lowOne = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_A", 0, true, 20);
    long lowTwo = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Low_B", 0, true, 21);
    long midOne = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Mid_A", 0, true, 22);
    rejects(
        () -> pityCombineService.combineSouls(db, owner, List.of(lowOne, lowTwo, midOne)),
        "跨品阶合成必须拒绝");
    long myth1 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Myth_A", 0, true, 23);
    long myth2 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Myth_A", 0, true, 24);
    long myth3 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Myth_A", 0, true, 25);
    rejects(
        () -> pityCombineService.combineSouls(db, owner, List.of(myth1, myth2, myth3)),
        "最高品阶 MYTH 合成必须拒绝");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=201") == goldBefore,
        "跨品阶/MYTH 合成拒绝后零扣费");
  }

  private static void testCombineOptionsAndOrphanCleanup(Database db) throws Exception {
    long owner = 201L;
    execSql(db, "DELETE FROM p9_souls WHERE owner=" + owner);
    execSql(db, "DELETE FROM p9_soul_slot WHERE owner=" + owner);
    execSql(db, "UPDATE game_character SET gold=500000 WHERE id=" + owner);
    L011SoulOptionStore.install(db);

    long m1 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Mid_A", 0, true, 0);
    long m2 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Mid_B", 0, true, 1);
    long m3 = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Mid_C", 0, true, 2);
    L011SoulOptionStore.identifyAndPersistOptions(db, owner, m1, "MIDDLE", new Random(31L));
    L011SoulOptionStore.identifyAndPersistOptions(db, owner, m2, "MIDDLE", new Random(32L));
    L011SoulOptionStore.identifyAndPersistOptions(db, owner, m3, "MIDDLE", new Random(33L));
    long beforeOpts = scalar(db, "SELECT count(*) FROM l011_soul_options WHERE owner=" + owner);

    L011SoulForgeService_PR996 svc =
        new L011SoulForgeService_PR996(
            new L011SoulLockAndConcurrencyGuard_PR996(), new QueueRandom(0L, 0L, 123L), FIXED_CLOCK);

    // 金币不足回滚时主表与词条表均不变
    execSql(db, "UPDATE game_character SET gold=1 WHERE id=" + owner);
    rejects(() -> svc.combineSouls(db, owner, List.of(m1, m2, m3)), "PR996 金币不足拒绝合成");
    check(
        scalar(db, "SELECT count(*) FROM l011_soul_options WHERE owner=" + owner) == beforeOpts
            && scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=" + owner) == 3,
        "PR996 合成回滚后 p9_souls 与 l011_soul_options 保持原状");
    execSql(db, "UPDATE game_character SET gold=500000 WHERE id=" + owner);

    // 3 颗已鉴定 MIDDLE 升品 HIGH：生成 2-3 条词条，旧 3 颗材料词条残留为 0
    CombineResult res = svc.combineSouls(db, owner, List.of(m1, m2, m3));
    check(res.identified() && res.resultGrade() == SoulGrade.HIGH, "PR996 升品 HIGH 成功");
    List<SoulOption> newOpts = L011SoulOptionStore.loadOptions(db, owner, res.resultOid());
    check(newOpts.size() >= 2 && newOpts.size() <= 3, "PR996 HIGH 合成产出 2-3 条词条");
    check(
        scalar(
                db,
                "SELECT count(*) FROM l011_soul_options WHERE owner=" + owner
                    + " AND oid IN (" + m1 + "," + m2 + "," + m3 + ")")
            == 0,
        "PR996 合成消耗的 3 颗材料词条残留为 0");

    // 分解产出石后词条归零
    svc.disassembleSouls(db, owner, List.of(res.resultOid()));
    check(
        scalar(
                db,
                "SELECT count(*) FROM l011_soul_options WHERE owner=" + owner
                    + " AND oid=" + res.resultOid())
            == 0,
        "PR996 分解后 l011_soul_options 对应行数为 0");
  }

  private static void testDisassembleAndLockCleanup(Database db) throws Exception {
    long owner = 201L;
    execSql(db, "DELETE FROM p9_souls WHERE owner=" + owner);
    execSql(db, "DELETE FROM p9_soul_slot WHERE owner=" + owner);
    execSql(db, "UPDATE game_character SET gold=500000 WHERE id=" + owner);
    execSql(
        db,
        "INSERT OR REPLACE INTO p9_goods(owner,item,n) VALUES (" + owner + ",'P9_Essence',50)");

    L011SoulForgeService_PR996 service =
        new L011SoulForgeService_PR996(
            new L011SoulLockAndConcurrencyGuard_PR996(), new QueueRandom(9500L), FIXED_CLOCK);
    long oid = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Rare_A", 5, true, 0);

    // 先制造 1 条保底记录并锁定
    service.enhanceSoul(db, owner, oid);
    service.setSoulLocked(db, owner, oid, true);
    check(
        scalar(db, "SELECT fail_count FROM l011_soul_pity WHERE owner=201 AND oid=" + oid) == 1,
        "分解前存在 l011_soul_pity 记录");

    long essenceBefore = scalar(db, "SELECT n FROM p9_goods WHERE owner=201 AND item='P9_Essence'");
    rejects(() -> service.disassembleSouls(db, owner, List.of(oid)), "已锁定灵魂石禁止分解");
    check(
        scalar(db, "SELECT count(*) FROM p9_souls WHERE oid=" + oid) == 1
            && scalar(db, "SELECT n FROM p9_goods WHERE owner=201 AND item='P9_Essence'")
                == essenceBefore,
        "锁定拒绝分解后石头完好且精华未变动");

    service.setSoulLocked(db, owner, oid, false);
    DisassembleResult dis = service.disassembleSouls(db, owner, List.of(oid));
    int expectedYield = L011SoulForgeTables_PR996.disassembleEssenceYield(SoulGrade.RARE, 5);
    check(
        dis.disassembledCount() == 1
            && dis.essenceGained() == expectedYield
            && dis.remainingEssence() == essenceBefore + expectedYield,
        "0x3913 解锁后分解成功并按品阶等级发放精华");
    check(
        scalar(db, "SELECT count(*) FROM p9_souls WHERE oid=" + oid) == 0
            && scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE oid=" + oid) == 0
            && scalar(db, "SELECT count(*) FROM l011_soul_pity WHERE owner=201 AND oid=" + oid) == 0
            && scalar(db, "SELECT count(*) FROM l011_soul_lock WHERE owner=201 AND oid=" + oid)
                == 0,
        "0x3913 分解后彻底清理灵魂石、槽位、保底与锁定辅助记录");
  }

  private static void testConcurrent16ThreadsEnhanceVsDisassemble(Database db) throws Exception {
    L011SoulLockAndConcurrencyGuard_PR996 sharedGuard = new L011SoulLockAndConcurrencyGuard_PR996();
    L011SoulForgeService_PR996 service =
        new L011SoulForgeService_PR996(sharedGuard, L011SoulForgeTables_PR996.secureRandomSupplier(), FIXED_CLOCK);
    run16ThreadRaceRounds(db, 202L, service, service, 8, "共享角色串行锁+DB乐观锁");
  }

  private static void testConcurrent16ThreadsDbOptimisticLockFallback(Database db)
      throws Exception {
    // 使用两个独立的 Guard 实例，绕过内存串行锁，独立验证 SQLite WriteTxn + 条件乐观锁防双花
    L011SoulForgeService_PR996 enhanceSvc =
        new L011SoulForgeService_PR996(
            new L011SoulLockAndConcurrencyGuard_PR996(),
            L011SoulForgeTables_PR996.secureRandomSupplier(),
            FIXED_CLOCK);
    L011SoulForgeService_PR996 disassembleSvc =
        new L011SoulForgeService_PR996(
            new L011SoulLockAndConcurrencyGuard_PR996(),
            L011SoulForgeTables_PR996.secureRandomSupplier(),
            FIXED_CLOCK);
    run16ThreadRaceRounds(db, 202L, enhanceSvc, disassembleSvc, 4, "独立Guard纯DB条件乐观锁");
  }

  private static void run16ThreadRaceRounds(
      Database db,
      long owner,
      L011SoulForgeService_PR996 enhanceSvc,
      L011SoulForgeService_PR996 disassembleSvc,
      int rounds,
      String label)
      throws Exception {
    final int threads = 16;
    final int enhanceThreads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      for (int round = 0; round < rounds; round++) {
        execSql(db, "DELETE FROM p9_souls WHERE owner=" + owner);
        execSql(db, "DELETE FROM p9_soul_slot WHERE owner=" + owner);
        execSql(db, "DELETE FROM l011_soul_pity WHERE owner=" + owner);
        execSql(db, "DELETE FROM l011_soul_lock WHERE owner=" + owner);
        long initialGold = 5_000_000L;
        long initialEssence = 1_000L;
        execSql(db, "UPDATE game_character SET gold=" + initialGold + " WHERE id=" + owner);
        execSql(
            db,
            "INSERT OR REPLACE INTO p9_goods(owner,item,n) VALUES ("
                + owner
                + ",'P9_Essence',"
                + initialEssence
                + ")");
        long oid = Phase9WireSoulInventory.storeSoulAtSlot(db, owner, "Soul_Mid_A", 0, true, 0);

        CyclicBarrier barrier = new CyclicBarrier(threads);
        AtomicInteger enhanceApplied = new AtomicInteger();
        AtomicInteger enhanceSucceeded = new AtomicInteger();
        AtomicInteger disassembleSucceeded = new AtomicInteger();
        AtomicLong totalEnhanceGold = new AtomicLong();
        AtomicLong totalEnhanceEssence = new AtomicLong();
        AtomicLong totalDisassembleEssence = new AtomicLong();

        List<Future<?>> futures = new ArrayList<>(threads);
        for (int t = 0; t < threads; t++) {
          boolean doEnhance = t < enhanceThreads;
          futures.add(
              pool.submit(
                  () -> {
                    barrier.await();
                    if (doEnhance) {
                      try {
                        EnhanceResult r = enhanceSvc.enhanceSoul(db, owner, oid);
                        enhanceApplied.incrementAndGet();
                        if (r.succeeded()) {
                          enhanceSucceeded.incrementAndGet();
                        }
                        totalEnhanceGold.addAndGet(r.goldSpent());
                        totalEnhanceEssence.addAndGet(r.essenceSpent());
                      } catch (IllegalArgumentException | IllegalStateException ignoredExpected) {
                        // Expected when stone was already disassembled before this thread entered.
                      }
                    } else {
                      try {
                        DisassembleResult d = disassembleSvc.disassembleSouls(db, owner, List.of(oid));
                        disassembleSucceeded.incrementAndGet();
                        totalDisassembleEssence.addAndGet(d.essenceGained());
                      } catch (IllegalArgumentException | IllegalStateException ignoredExpected) {
                        // Expected when another thread already disassembled this stone.
                      }
                    }
                    return null;
                  }));
        }
        for (Future<?> f : futures) {
          f.get();
        }

        long finalGold = scalar(db, "SELECT gold FROM game_character WHERE id=" + owner);
        long finalEssence =
            scalar(db, "SELECT n FROM p9_goods WHERE owner=" + owner + " AND item='P9_Essence'");
        long soulCount = scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=" + owner);
        long slotCount = scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=" + owner);
        long pityCount = scalar(db, "SELECT count(*) FROM l011_soul_pity WHERE owner=" + owner);
        int expectedDisassembleYield =
            L011SoulForgeTables_PR996.disassembleEssenceYield(SoulGrade.MIDDLE, enhanceSucceeded.get());

        check(
            disassembleSucceeded.get() == 1,
            label + " round=" + round + " 必须且只能有 1 次分解成功，禁止双花");
        check(
            soulCount == 0 && slotCount == 0 && pityCount == 0,
            label + " round=" + round + " 分解后无幽灵石、无残留槽位与保底记录");
        check(
            totalDisassembleEssence.get() == expectedDisassembleYield,
            label + " round=" + round + " 分解产出与分解瞬间强化等级精确匹配");
        check(
            finalGold == initialGold - totalEnhanceGold.get(),
            label + " round=" + round + " 并发压测后金币账目完全守恒");
        check(
            finalEssence
                == initialEssence - totalEnhanceEssence.get() + totalDisassembleEssence.get(),
            label + " round=" + round + " 并发压测后精华账目完全守恒");
        check(
            enhanceApplied.get() <= enhanceThreads,
            label + " round=" + round + " 强化成功次数在合法上界内");
      }
    } finally {
      pool.shutdownNow();
    }
  }
}
