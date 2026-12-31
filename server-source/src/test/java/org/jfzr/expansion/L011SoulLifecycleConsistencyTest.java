// 【模块职责】验证 L011SoulLifecycleCoordinator 跨模块双向锁、空槽自愈、非激活页销毁拦截、动态容量合成、多槽穿脱与 16 线程并发一致性。
// 【上下游】使用独立临时 SQLite 驱动 L011SoulSlotStore、L011SoulForgeService、L011SoulEquipSetStore、L011SoulBonusCache 与 L011SoulPassiveBonusEngine。
// 【线程模型与不变量】覆盖单线程确定性契约与 16 线程跨模块并发压测，确保零 SQLITE_BUSY、零双花、零负余额与零 5 表残留。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l011.L011SoulBonusCache;
import org.jfzr.expansion.l011.L011SoulEquipSetStore;
import org.jfzr.expansion.l011.L011SoulForgeService;
import org.jfzr.expansion.l011.L011SoulForgeService.CombineResult;
import org.jfzr.expansion.l011.L011SoulForgeService.EnhanceResult;
import org.jfzr.expansion.l011.L011SoulLockAndConcurrencyGuard;
import org.jfzr.expansion.l011.L011SoulPassiveBonusEngine;
import org.jfzr.expansion.l011.L011SoulSlotStore;
import org.jfzr.expansion.l011.L011SoulSlotStore.SlotMeta;
import org.jfzr.expansion.l011.L011SoulSlotStore.SlotOpResult;
import org.jfzr.feature.Phase9Endgame;

public final class L011SoulLifecycleConsistencyTest {
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.ofEpochSecond(1_735_000_000L), ZoneOffset.UTC);
  private static final double EPS = 1e-6;
  private static int assertions;

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private L011SoulLifecycleConsistencyTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l011-lifecycle-consistency-");
    try {
      String dbPath = tmpDir.resolve("l011_consistency.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedSchema(db);
        L011SoulBonusCache.invalidateAll();
        L011SoulPassiveBonusEngine.setEnabled(true);

        testBidirectionalLockAndEmptySlotSelfHeal(db);
        testNonActivePageDestroyGuardAndCascadeCleanup(db);
        testDynamicCapacityCombineMultiSlotEquipAndCacheInvalidation(db);
        testSixteenThreadCrossModuleConcurrency(db);
      }
      System.out.println("PASS L011SoulLifecycleConsistencyTest assertions=" + assertions);
    } finally {
      L011SoulBonusCache.invalidateAll();
      L011SoulPassiveBonusEngine.setEnabled(true);
      deleteRecursive(tmpDir);
    }
  }

  private static void seedSchema(Database db) throws Exception {
    execSql(
        db,
        "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)",
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60,"
            + " gold INTEGER NOT NULL DEFAULT 10000000)",
        "CREATE TABLE p3_status_revision(character_id INTEGER PRIMARY KEY,"
            + " revision INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE p12_progression_state(character_id INTEGER NOT NULL, state_key TEXT NOT NULL,"
            + " state_value TEXT NOT NULL DEFAULT '', level_value INTEGER NOT NULL DEFAULT 0,"
            + " updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, state_key))",
        "CREATE TABLE SoulInfo(Id TEXT PRIMARY KEY, Grade TEXT NOT NULL,"
            + " SeriesKey TEXT NOT NULL, SetId TEXT NOT NULL)");
    Phase9Endgame.install(db);
    L011SoulEquipSetStore.ensureSchema(db);
    L011SoulSlotStore.ensureSchema(db);

    execSql(db, "INSERT INTO account VALUES(1,'l011_consistency_user')");
    execSql(
        db,
        "INSERT INTO game_character(id,account_id,name,level,gold) VALUES"
            + " (201,1,'LockHero',70,5000000),"
            + " (202,1,'PageHero',70,5000000),"
            + " (203,1,'Cap18Hero',70,5000000),"
            + " (204,1,'Cap19Hero',70,5000000),"
            + " (205,1,'EquipHero',70,5000000),"
            + " (206,1,'RaceHero',70,50000000)");
    execSql(
        db,
        "INSERT INTO p3_status_revision VALUES(201,1),(202,1),(203,1),(204,1),(205,1),(206,1)");
    execSql(
        db,
        "INSERT INTO p9_goods(owner,item,n) VALUES"
            + " (201,'P9_Essence',500),(202,'P9_Essence',500),"
            + " (205,'P9_Essence',500),(206,'P9_Essence',50000)");
    execSql(
        db,
        "INSERT INTO SoulInfo(Id,Grade,SeriesKey,SetId) VALUES"
            + " ('Soul_Fire_A','LOW','SERIES_FIRE','SET_ELEM'),"
            + " ('Soul_Fire_B','LOW','SERIES_FIRE','SET_ELEM'),"
            + " ('Soul_Ice_A','LOW','SERIES_ICE','SET_ELEM'),"
            + " ('Soul_Wind_A','LOW','SERIES_WIND','SET_ELEM'),"
            + " ('Soul_Light_A','MIDDLE','SERIES_LIGHT','SET_ELEM'),"
            + " ('Soul_Rare_A','RARE','SERIES_RARE','SET_ELEM')");
  }

  private static void testBidirectionalLockAndEmptySlotSelfHeal(Database db) throws Exception {
    long owner = 201L;
    L011SoulForgeService forge = newForge(db);

    SlotOpResult s0 = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Fire_A", 0, true, 0);
    SlotOpResult s1 = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Ice_A", 0, true, 1);
    SlotOpResult s2 = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Wind_A", 0, true, 2);
    check(s0.ok() && s1.ok() && s2.ok(), "初始写入 3 颗灵魂石成功");

    // 1. 仓库槽位加锁 -> 锻造侧立即识别并拒绝分解与合成
    SlotOpResult lockRes = L011SoulSlotStore.setSlotLocked(db, owner, 0, true);
    check(lockRes.ok() && forge.isSoulLocked(owner, s0.oid()), "槽位加锁同步至 l011_soul_lock");
    long goldBefore = goldOf(db, owner);
    rejects(() -> forge.disassembleSouls(owner, List.of(s0.oid())), "槽位锁定后锻造分解必须拒绝");
    rejects(
        () -> forge.combineSouls(owner, List.of(s0.oid(), s1.oid(), s2.oid())),
        "槽位锁定后锻造合成必须拒绝");
    check(goldOf(db, owner) == goldBefore, "被拒合成零扣金币");
    check(L011SoulSlotStore.setSlotLocked(db, owner, 0, false).ok(), "槽位解锁成功");
    check(!forge.isSoulLocked(owner, s0.oid()), "槽位解锁后 l011_soul_lock 同步清除");

    // 2. 反向：锻造 OID 加锁 -> 仓库侧立即拒绝分解与移动
    forge.setSoulLocked(owner, s0.oid(), true);
    SlotMeta mirrored = L011SoulSlotStore.slotMeta(db, owner, 0);
    check(mirrored != null && mirrored.locked(), "锻造加锁同步镜像至 l011_soul_slot_meta");
    SlotOpResult disLocked = L011SoulSlotStore.disassembleSouls(db, owner, List.of(s0.oid()));
    SlotOpResult moveLocked = L011SoulSlotStore.moveOrSwap(db, owner, 0, 3);
    check(disLocked.statusCode() == 1, "OID 锁定后仓库分解返回状态码 1");
    check(moveLocked.statusCode() == 1, "OID 锁定后仓库移动返回状态码 1");
    forge.setSoulLocked(owner, s0.oid(), false);
    check(L011SoulSlotStore.moveOrSwap(db, owner, 0, 3).ok(), "OID 解锁后仓库移动恢复正常");

    // 3. 空槽残留锁自愈：人工注入空槽 locked=1 后，解锁成功清残留，直接写入亦可自愈
    execSql(
        db,
        "INSERT OR REPLACE INTO l011_soul_slot_meta(owner,slot_index,page_index,locked)"
            + " VALUES(201,5,0,1),(201,6,0,1)");
    SlotOpResult healUnlock = L011SoulSlotStore.setSlotLocked(db, owner, 5, false);
    check(healUnlock.ok(), "空槽存在残留锁时解锁返回 ok() 并清理残留");
    check(
        scalar(db, "SELECT count(*) FROM l011_soul_slot_meta WHERE owner=201 AND slot_index=5")
            == 0L,
        "空槽残留锁行已被清理");
    SlotOpResult secondUnlock = L011SoulSlotStore.setSlotLocked(db, owner, 5, false);
    check(secondUnlock.statusCode() == 1 && "EMPTY_SLOT".equals(secondUnlock.reason()),
        "无残留锁空槽再次解锁维持返回 EMPTY_SLOT");

    SlotOpResult healStore = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Fire_B", 0, true, 6);
    check(healStore.ok() && healStore.slotIndex() == 6, "写入含残留锁空槽自动自愈成功");
    SlotMeta healedMeta = L011SoulSlotStore.slotMeta(db, owner, 6);
    check(healedMeta != null && !healedMeta.locked(), "自愈写入后 slot_meta.locked 为 false");
  }

  private static void testNonActivePageDestroyGuardAndCascadeCleanup(Database db) throws Exception {
    long owner = 202L;
    L011SoulForgeService forge = newForge(db);

    SlotOpResult sA = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Fire_A", 0, true, 0);
    SlotOpResult sB = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Ice_A", 0, true, 1);
    SlotOpResult sC = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Wind_A", 0, true, 2);
    SlotOpResult sFireNew = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Fire_B", 0, true, 3);
    long oidA = sA.oid();

    // 在 Page 1 装备 oidA，并写入词条与保底行，随后切回 Page 0（p9_souls.equipped 变为 0）
    L011SoulEquipSetStore.equipSoul(db, owner, 1, 0, oidA, 2, 6);
    L011SoulEquipSetStore.upsertSoulOption(db, owner, oidA, 0, "AttackPower", 35.0, true);
    execSql(
        db,
        "INSERT INTO l011_soul_pity(owner,oid,fail_count,updated_at) VALUES(202,"
            + oidA
            + ",2,1000)");
    L011SoulEquipSetStore.switchActivePage(db, owner, 0, 2);
    check(
        scalar(db, "SELECT equipped FROM p9_souls WHERE owner=202 AND oid=" + oidA) == 0L,
        "切回 Page 0 后非激活页灵魂石在 p9_souls 中 equipped=0");

    // 三条销毁路径均必须 100% 拒绝销毁非激活页已穿戴灵魂石
    rejects(() -> forge.disassembleSouls(owner, List.of(oidA)), "锻造分解拦截非激活页已穿戴灵魂石");
    rejects(
        () -> forge.combineSouls(owner, List.of(oidA, sB.oid(), sC.oid())),
        "锻造合成拦截非激活页已穿戴灵魂石");
    SlotOpResult slotDis = L011SoulSlotStore.disassembleSouls(db, owner, List.of(oidA));
    check(slotDis.statusCode() == 1, "仓库分解拦截非激活页已穿戴灵魂石");
    check(
        scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=202 AND oid=" + oidA) == 1L,
        "拦截后 oidA 完整保留");

    // 卸下后允许销毁，且 5 表零残留
    check(L011SoulEquipSetStore.unequipSoul(db, owner, oidA) == 1, "从 Page 1 卸下 oidA");
    forge.disassembleSouls(owner, List.of(oidA));
    check(scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=202 AND oid=" + oidA) == 0L,
        "oidA 已从 p9_souls 删除");
    check(scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=202 AND oid=" + oidA) == 0L,
        "p9_soul_slot 零残留");
    check(
        scalar(db, "SELECT count(*) FROM l011_soul_slot_meta WHERE owner=202 AND slot_index=0")
            == 0L,
        "l011_soul_slot_meta 零残留");
    check(scalar(db, "SELECT count(*) FROM l011_soul_lock WHERE owner=202 AND oid=" + oidA) == 0L,
        "l011_soul_lock 零残留");
    check(scalar(db, "SELECT count(*) FROM l011_soul_pity WHERE owner=202 AND oid=" + oidA) == 0L,
        "l011_soul_pity 零残留");
    check(
        scalar(db, "SELECT count(*) FROM l011_soul_options WHERE owner=202 AND oid=" + oidA) == 0L,
        "l011_soul_options 零残留");

    // Page 1 可正常重装同系列新灵魂石，无悬空 series_key 阻断
    L011SoulEquipSetStore.equipSoul(db, owner, 1, 0, sFireNew.oid(), 2, 6);
    check(
        L011SoulEquipSetStore.listEquippedSlots(db, owner, 1).size() == 1,
        "Page 1 重装同系列新灵魂石成功");
  }

  private static void testDynamicCapacityCombineMultiSlotEquipAndCacheInvalidation(Database db)
      throws Exception {
    L011SoulForgeService forge = newForge(db);

    // 1. 未扩容（容量 16）持有 18 颗历史灵魂石：删 3 剩 15，+1=16<=16 可合成并落入 [0,16)
    long owner18 = 203L;
    List<Long> oids18 = seedLegacySouls(db, owner18, 18);
    CombineResult okCombine = forge.combineSouls(owner18, oids18.subList(0, 3));
    check(L011SoulSlotStore.countSouls(db, owner18) == 16, "18 颗 3 合 1 后总数变为 16");
    long createdSlot =
        scalar(
            db,
            "SELECT slot_index FROM p9_soul_slot WHERE owner=203 AND oid="
                + okCombine.createdOid());
    check(createdSlot >= 0L && createdSlot < 16L, "合成产出落入已解锁槽位 [0,16)");

    // 2. 未扩容（容量 16）持有 19 颗历史灵魂石：删 3 剩 16，+1=17>16 必须拒绝并完整回滚
    long owner19 = 204L;
    List<Long> oids19 = seedLegacySouls(db, owner19, 19);
    long gold19Before = goldOf(db, owner19);
    rejects(
        () -> forge.combineSouls(owner19, oids19.subList(0, 3)),
        "19 颗历史超额角色合成后仍超容(17>16)必须拒绝");
    check(goldOf(db, owner19) == gold19Before, "超容合成拒绝后金币完整回滚");
    check(L011SoulSlotStore.countSouls(db, owner19) == 19, "超容合成拒绝后 19 颗灵魂石完整保留");

    // 3. 锻造多槽穿戴不清空已有装备，且强化后立即失效战力缓存
    long equipOwner = 205L;
    long e1 = L011SoulSlotStore.storeAtSlot(db, equipOwner, "Soul_Fire_A", 0, true, 0).oid();
    long e2 = L011SoulSlotStore.storeAtSlot(db, equipOwner, "Soul_Ice_A", 0, true, 1).oid();
    long e3 = L011SoulSlotStore.storeAtSlot(db, equipOwner, "Soul_Wind_A", 0, true, 2).oid();
    long e4 = L011SoulSlotStore.storeAtSlot(db, equipOwner, "Soul_Light_A", 0, true, 3).oid();

    L011SoulEquipSetStore.equipSoul(db, equipOwner, 0, 0, e1, 2, 6);
    L011SoulEquipSetStore.equipSoul(db, equipOwner, 0, 1, e2, 2, 6);
    forge.equipSoul(equipOwner, e3);
    check(
        L011SoulEquipSetStore.listEquippedSlots(db, equipOwner, 0).size() == 3,
        "锻造穿戴第 3 颗后 l011_soul_equip_slot 保留全部 3 颗");
    check(
        scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=205 AND equipped=1") == 3L,
        "锻造穿戴第 3 颗后 p9_souls.equipped=1 为 3 颗而非清零为 1");

    SlotOpResult slotEquip4 = L011SoulSlotStore.setEquipped(db, equipOwner, e4, true);
    check(slotEquip4.ok(), "仓库 setEquipped 穿戴第 4 颗成功");
    check(
        L011SoulEquipSetStore.listEquippedSlots(db, equipOwner, 0).size() == 4,
        "仓库穿戴第 4 颗后共 4 颗在线");

    // 预热缓存并强化已穿戴 e1，验证缓存立即失效与属性增量生效
    Map<String, Double> beforeEnhance = L011SoulPassiveBonusEngine.bonuses(db, equipOwner);
    long hitsBefore = L011SoulBonusCache.hits();
    L011SoulPassiveBonusEngine.bonuses(db, equipOwner);
    check(L011SoulBonusCache.hits() == hitsBefore + 1, "强化前二次读取命中缓存");

    long missesBeforeEnhance = L011SoulBonusCache.misses();
    EnhanceResult enh = forge.enhanceSoul(equipOwner, e1);
    check(enh.succeeded() && enh.newLevel() == 1, "安全区 +0->+1 强化成功");
    Map<String, Double> afterEnhance = L011SoulPassiveBonusEngine.bonuses(db, equipOwner);
    check(
        L011SoulBonusCache.misses() == missesBeforeEnhance + 1,
        "锻造强化提交后 L011SoulBonusCache 立即失效触发重算");
    check(
        afterEnhance.getOrDefault("AttackPower", 0.0)
            > beforeEnhance.getOrDefault("AttackPower", 0.0) + EPS,
        "强化后 L011SoulPassiveBonusEngine 立即反映新等级属性");

    forge.unequipSoul(equipOwner, e3);
    check(
        L011SoulEquipSetStore.listEquippedSlots(db, equipOwner, 0).size() == 3,
        "锻造卸下单颗仅移除目标槽，其余 3 颗保留");
  }

  private static void testSixteenThreadCrossModuleConcurrency(Database db) throws Exception {
    long owner = 206L;
    int threads = 16;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      for (int round = 0; round < 6; round++) {
        execSql(
            db,
            "DELETE FROM l011_soul_equip_slot WHERE owner=206",
            "DELETE FROM l011_soul_lock WHERE owner=206",
            "DELETE FROM l011_soul_slot_meta WHERE owner=206",
            "DELETE FROM l011_soul_pity WHERE owner=206",
            "DELETE FROM p9_soul_slot WHERE owner=206",
            "DELETE FROM p9_souls WHERE owner=206");
        long targetOid = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Rare_A", 0, true, 0).oid();
        long equippedOid = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Fire_A", 0, true, 1).oid();
        L011SoulEquipSetStore.equipSoul(db, owner, 0, 0, equippedOid, 2, 6);

        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger disassembleWins = new AtomicInteger();
        AtomicInteger sqlErrors = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>(threads);

        for (int t = 0; t < threads; t++) {
          final int worker = t;
          futures.add(
              pool.submit(
                  () -> {
                    L011SoulForgeService forge = newForge(db);
                    ready.countDown();
                    start.await();
                    try {
                      runConcurrentWorkerAction(db, forge, owner, targetOid, worker, disassembleWins);
                    } catch (IllegalArgumentException | IllegalStateException expected) {
                      // 竞争落败预期异常
                    } catch (SQLException sqlEx) {
                      sqlErrors.incrementAndGet();
                      throw sqlEx;
                    }
                    return null;
                  }));
        }

        ready.await();
        start.countDown();
        for (Future<?> f : futures) {
          f.get();
        }

        check(sqlErrors.get() == 0, "round " + round + " 零 SQLITE_BUSY / SQLException");
        check(disassembleWins.get() <= 1, "round " + round + " 目标灵魂石最多被分解 1 次（零双花）");
        check(goldOf(db, owner) >= 0L, "round " + round + " 金币余额非负");
        check(essenceOf(db, owner) >= 0L, "round " + round + " 精华余额非负");
        check(
            scalar(
                    db,
                    "SELECT count(*) FROM p9_soul_slot sl LEFT JOIN p9_souls s"
                        + " ON s.owner=sl.owner AND s.oid=sl.oid"
                        + " WHERE sl.owner=206 AND s.oid IS NULL")
                == 0L,
            "round " + round + " 零孤儿 p9_soul_slot 行");
        check(
            scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=206 AND oid=" + equippedOid)
                == 1L,
            "round " + round + " 已穿戴灵魂石完好无损");
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void runConcurrentWorkerAction(
      Database db,
      L011SoulForgeService forge,
      long owner,
      long targetOid,
      int worker,
      AtomicInteger disassembleWins)
      throws SQLException {
    int mode = worker % 6;
    switch (mode) {
      case 0 -> L011SoulSlotStore.setSlotLocked(db, owner, 0, worker % 2 == 0);
      case 1 -> L011SoulSlotStore.moveOrSwap(db, owner, 0, 2);
      case 2 -> {
        SlotOpResult res = L011SoulSlotStore.disassembleSouls(db, owner, List.of(targetOid));
        if (res.ok()) {
          disassembleWins.incrementAndGet();
        }
      }
      case 3 -> forge.enhanceSoul(owner, targetOid);
      case 4 -> {
        forge.disassembleSouls(owner, List.of(targetOid));
        disassembleWins.incrementAndGet();
      }
      default -> L011SoulEquipSetStore.switchActivePage(db, owner, worker % 2, 2);
    }
  }

  private static List<Long> seedLegacySouls(Database db, long owner, int count) throws Exception {
    List<Long> oids = new ArrayList<>(count);
    String[] kinds = {"Soul_Fire_A", "Soul_Ice_A", "Soul_Wind_A"};
    for (int i = 0; i < count; i++) {
      execSql(
          db,
          "INSERT INTO p9_souls(owner,kind,identified,equipped,lvl) VALUES("
              + owner
              + ",'"
              + kinds[i % kinds.length]
              + "',1,0,0)");
      oids.add(scalar(db, "SELECT max(oid) FROM p9_souls WHERE owner=" + owner));
    }
    return oids;
  }

  private static L011SoulForgeService newForge(Database db) {
    return new L011SoulForgeService(
        db, new L011SoulLockAndConcurrencyGuard(), () -> 0L, FIXED_CLOCK);
  }

  private static long goldOf(Database db, long owner) throws Exception {
    return scalar(db, "SELECT gold FROM game_character WHERE id=" + owner);
  }

  private static long essenceOf(Database db, long owner) throws Exception {
    return scalar(
        db,
        "SELECT coalesce(sum(n),0) FROM p9_goods WHERE owner=" + owner + " AND item='P9_Essence'");
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "missing row for " + sql);
      return rs.getLong(1);
    }
  }

  private static void execSql(Database db, String... sqls) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : sqls) {
        st.execute(sql);
      }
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

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
