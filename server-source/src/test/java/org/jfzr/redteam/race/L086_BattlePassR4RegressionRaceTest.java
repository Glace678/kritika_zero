/* 【模块职责】在隔离 SQLite 上实弹复现 c76e293b7 战令 P2a/P2b 与零过期回归缺陷，并全量验证 L086_BattlePassWindowV2Guard 防御及 32 线程并发单阶领奖守恒。
 * 【上游入口与下游输出】独立 main 入口创建临时 SQLite 数据库，经 BattlePassRewardService、P12ProgressionMiscService、L069_BattlePassGuard 与 L086_BattlePassWindowV2Guard 校验持久态与货币/强化石增量。
 * 【线程模型与不变量】测试独占临时库并在 finally 中彻底清理；32 线程使用 CyclicBarrier 齐发 0x9ECF 单阶领奖，断言 ok=1/32、重复拒绝=31/32、金币与强化石增量严格等于 1 份。
 * 【安全修改指南（供人类与轻量 AI 阅读）】在 server-source 执行 python3 build.py 后，用 JDK 21 编译并以 java -ea 运行 org.jfzr.redteam.race.L086_BattlePassR4RegressionRaceTest。
 */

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
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.BattlePassRewardService;
import org.jfzr.feature.BattlePassRewardService.SeasonConfig;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L069_BattlePassGuard;
import org.jfzr.redteam.guards.L086_BattlePassWindowV2Guard;
import org.jfzr.session.Session;

/**
 * L086 R4 战令窗口与权益覆盖实弹回归及 32 线程并发压测套件。
 */
public final class L086_BattlePassR4RegressionRaceTest {
  private static final byte[] EMPTY = new byte[0];
  private static final int OP_ROYAL = P12ProgressionMiscService.OP_SELECT_BP_ROYAL;
  private static final int OP_REWARD = P12ProgressionMiscService.OP_REWARD_BATTLE_PASS;
  private static final int RACE_THREADS = 32;
  private static final String ENHANCE_STONE_ID = "Event_Bind_EnhanceStone";

  private final Database db;
  private final P12WaveStateDao dao;
  private int assertions;

  private L086_BattlePassR4RegressionRaceTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    seedBaseTables();
    this.dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
  }

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l086-bp-r4-race-", ".db");
    try (Database database = new Database(dbFile.toString())) {
      L086_BattlePassR4RegressionRaceTest suite = new L086_BattlePassR4RegressionRaceTest(database);
      suite.runAll();
      P12WaveRouter.shutdownBatchEngine(database);
      System.out.println(
          "L086_BattlePassR4RegressionRaceTest 全部通过（共 " + suite.assertions + " 项断言）");
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private void runAll() throws Exception {
    testCrossSeasonPointsIsolation();
    testConfigUpdateDoesNotSilentlyRenew();
    testZeroExpiryRejectionAndSeasonScope();
    testExpiredRepurchaseOverwriteFormula();
    test32ThreadCyclicBarrierSingleStepConservation();
  }

  private void testCrossSeasonPointsIsolation() throws Exception {
    int charId = 301;
    long nowEpoch = System.currentTimeMillis() / 1000L;
    long s1Start = nowEpoch - 20L * 86400L;
    long s1End = nowEpoch - 2L * 86400L;
    long s2Start = nowEpoch - 3600L;
    long s2End = nowEpoch + 29L * 86400L;

    upsertSeasonWindow("S1", false, 50, 2, s1Start, s1End, s1Start);
    upsertSeasonWindow("S2", true, 50, 2, s2Start, s2End, s2Start);
    insertDailyMission(charId, "s1_m1", "2026-12-01", s1Start + 100L, s1Start + 200L, 300);
    insertDailyMission(charId, "s1_m2", "2026-12-02", s1Start + 300L, s1Start + 400L, 200);

    // 1. 复现 c76e293b7 基线 P2a：未接线主服务在 S2 误将 S1 的 500 积分计入 S2，直接白嫖 5 阶
    BattlePassRewardService.DailySyncResult baselineSync =
        BattlePassRewardService.syncProgressFromDailyTodo(dao, charId, null);
    check(
        baselineSync.bpPoints() == 500 && baselineSync.unlockedStep() == 5,
        "基线 P2a 复现失败：期望主服务泄露 500 积分与 5 阶，实际 bp="
            + baselineSync.bpPoints()
            + " step="
            + baselineSync.unlockedStep());

    // 2. 校验 L086_BattlePassWindowV2Guard 精确读取 S2 [started_at, ends_at) 并实现跨季积分 0 泄露
    try (Connection conn = db.open()) {
      SeasonConfig guardedS2 = L086_BattlePassWindowV2Guard.resolveActiveSeasonWindow(conn, nowEpoch);
      check(guardedS2 != null && "S2".equals(guardedS2.seasonId()), "守卫应解析出活跃赛季 S2");
      check(
          guardedS2.startEpochSeconds() == s2Start && guardedS2.endEpochSeconds() == s2End,
          "守卫应保留真实 started_at/ends_at 窗口，而非硬编码 [1, Long.MAX_VALUE]");

      int leakedPoints = L086_BattlePassWindowV2Guard.readWindowedDailyPoints(conn, charId, guardedS2);
      check(leakedPoints == 0, "经守卫保护后 S2 跨季积分泄露必须严格为 0，实际=" + leakedPoints);

      // 注入 S2 窗口内积分（180）与越过 ends_at 的未来脏积分（400），仅窗口内生效
      insertDailyMission(charId, "s2_m1", "2026-12-31", s2Start + 60L, s2Start + 120L, 180);
      insertDailyMission(charId, "s2_after_end", "2027-02-01", s2End + 10L, s2End + 20L, 400);
      int inWindowPoints = L086_BattlePassWindowV2Guard.readWindowedDailyPoints(conn, charId, guardedS2);
      check(inWindowPoints == 180, "S2 窗口内积分应严格等于 180，实际=" + inWindowPoints);
    }

    System.out.println(
        "[P2a 跨季隔离] 基线泄露积分=" + baselineSync.bpPoints() + " 守卫保护S2跨季泄露=0 窗口内有效积分=180");
  }

  private void testConfigUpdateDoesNotSilentlyRenew() throws Exception {
    long nowEpoch = System.currentTimeMillis() / 1000L;
    long expiredStart = nowEpoch - 40L * 86400L;
    long expiredEnd = nowEpoch - 10L * 86400L;

    // 构造已过期 10 天的 S3，随后模拟运营修改配置导致 updated_at 被刷新为 nowEpoch
    upsertSeasonWindow("S1", false, 50, 2, expiredStart, expiredEnd, expiredStart);
    upsertSeasonWindow("S2", false, 50, 2, expiredStart, expiredEnd, expiredStart);
    upsertSeasonWindow("S3", true, 50, 2, expiredStart, expiredEnd, nowEpoch);

    try (Connection conn = db.open()) {
      // 1. 复现基线缺陷：L069_BattlePassGuard 仅看 updated_at + 30 天，导致过期赛季被静默续期
      SeasonConfig baselineRenewed = L069_BattlePassGuard.resolveActiveUnexpiredSeason(conn, nowEpoch);
      check(
          baselineRenewed != null && "S3".equals(baselineRenewed.seasonId()),
          "基线静默续期复现失败：期望 L069 在更新 updated_at 后误放行已过期 S3");

      // 2. 守卫验证：显式 ends_at 已过期，即便 updated_at 刚刷新也必须判定为过期并返回 null
      SeasonConfig guardedExpired = L086_BattlePassWindowV2Guard.resolveActiveSeasonWindow(conn, nowEpoch);
      check(guardedExpired == null, "守卫必须拒绝已过期的 S3，禁止因配置 UPDATE 静默续期");

      boolean rejectedByRequire = false;
      try {
        L086_BattlePassWindowV2Guard.requireActiveSeasonWindow(conn, nowEpoch);
      } catch (P12WaveStateDao.BusinessRejectionException expected) {
        rejectedByRequire = true;
      }
      check(rejectedByRequire, "requireActiveSeasonWindow 对已过期赛季必须抛出业务拒绝异常");

      // 3. 验证精确边界：nowEpoch == endsAt 判定过期，nowEpoch == endsAt - 1 判定有效
      SeasonConfig atExactEnd = L086_BattlePassWindowV2Guard.resolveActiveSeasonWindow(conn, expiredEnd);
      SeasonConfig beforeEnd = L086_BattlePassWindowV2Guard.resolveActiveSeasonWindow(conn, expiredEnd - 1L);
      check(atExactEnd == null, "精确边界 nowEpoch == endsAt 必须判定过期");
      check(beforeEnd != null && "S3".equals(beforeEnd.seasonId()), "nowEpoch == endsAt - 1 应判定有效");
    }

    System.out.println("[配置更新不续期] 基线L069误续期=S3 守卫判定结果=null(已过期拒绝)");
  }

  private void testZeroExpiryRejectionAndSeasonScope() throws Exception {
    int charId = 302;
    long nowMillis = System.currentTimeMillis();
    long nowEpoch = nowMillis / 1000L;
    upsertSeasonWindow("S2", true, 50, 2, nowEpoch - 3600L, nowEpoch + 20L * 86400L, nowEpoch);
    upsertSeasonWindow("S3", false, 50, 2, nowEpoch - 3600L, nowEpoch + 20L * 86400L, nowEpoch);

    // 写入 expires_at=0 的非法战令记录
    dao.grantEntitlement(charId, "battle_pass:S2:1001", 1, 0L);

    // 1. 复现 c76e293b7 回归缺陷（BattlePassRoyalAndReturnRegression:L152）：主服务 0xF250 误放行 expires_at=0
    Session zeroExpiryUser = offlineSession(charId, 3002);
    Map<String, Object> baselineRoyal = invokeDirect(zeroExpiryUser, charId, OP_ROYAL, EMPTY);
    check(
        intVal(baselineRoyal, "Result") == 0,
        "基线零过期放行复现失败：期望主服务 0xF250 误放行 Result=0，实际=" + baselineRoyal.get("Result"));

    // 2. 守卫严格拒单验证：expires_at<=0、已过期、跨季、无作用域与耗尽记录全部拒绝
    try (Connection conn = db.open()) {
      check(
          !L086_BattlePassWindowV2Guard.hasStrictActivePaidEntitlement(conn, charId, "S2", nowMillis),
          "守卫必须拒绝 expires_at=0 的战令权益");

      int charCross = 303;
      dao.grantEntitlement(charCross, "battle_pass:1001", 1, nowMillis + 3_600_000L);
      dao.grantEntitlement(charCross, "battle_pass:S1:1001", 1, nowMillis + 3_600_000L);
      dao.grantEntitlement(charCross, "battle_pass:S2:1002", 1, nowMillis - 1000L);
      dao.grantEntitlement(charCross, "battle_pass:S2:1003", 1, nowMillis);
      check(
          !L086_BattlePassWindowV2Guard.hasStrictActivePaidEntitlement(conn, charCross, "S2", nowMillis),
          "守卫必须拒绝无赛季作用域、跨季 S1、已过期与精确到期边界记录");

      // 写入 S2 有效限时权益（expires_at > nowMillis）应精准放行 S2 且不泄露至 S3
      dao.grantEntitlement(charCross, "battle_pass:S2:2002", 1, nowMillis + 7_200_000L);
      check(
          L086_BattlePassWindowV2Guard.hasStrictActivePaidEntitlement(conn, charCross, "S2", nowMillis),
          "守卫应放行有效 S2 限时付费权益");
      check(
          !L086_BattlePassWindowV2Guard.hasStrictActivePaidEntitlement(conn, charCross, "S3", nowMillis),
          "S2 付费权益绝不可跨季放行至 S3");
      check(
          !L086_BattlePassWindowV2Guard.hasStrictActivePaidEntitlement(conn, charCross, "S2:inject", nowMillis),
          "含冒号非法赛季名必须直接拒绝");
    }

    System.out.println("[零过期与作用域门禁] 基线0xF250误放行=true 守卫零过期放行=false 有效S2限时权益=true");
  }

  private void testExpiredRepurchaseOverwriteFormula() throws Exception {
    int charId = 304;
    long nowMillis = System.currentTimeMillis();
    long tPast = nowMillis - 3_600_000L;
    long tNew = nowMillis + 7_200_000L;
    long tLonger = nowMillis + 14_400_000L;
    String permKey = "vip_slot:perm:9001";
    String bpKey = "battle_pass:S2:9099";

    // 1. 复现 c76e293b7 基线 P2b：dao.grantEntitlement（MAX 公式）重购永久权益（0）后被锁死在 tPast
    dao.grantEntitlement(charId, permKey, 1, tPast);
    dao.grantEntitlement(charId, permKey, 1, 0L);
    long stuckExpiry = queryEntitlementExpiry(charId, permKey);
    check(stuckExpiry == tPast, "基线 P2b 复现失败：MAX 应将 expires_at 锁死在 tPast，实际=" + stuckExpiry);

    // 2. 纯函数合并边界校验
    check(
        L086_BattlePassWindowV2Guard.mergeEntitlementExpiry(tPast, 0L, nowMillis) == 0L,
        "旧记录过期 + 重购永久(0) 必须返回 0");
    check(
        L086_BattlePassWindowV2Guard.mergeEntitlementExpiry(tPast, tNew, nowMillis) == tNew,
        "旧记录过期 + 重购新限时(tNew) 必须返回 tNew");
    check(
        L086_BattlePassWindowV2Guard.mergeEntitlementExpiry(0L, tNew, nowMillis) == tNew,
        "旧记录零过期(0) + 重购新限时(tNew) 必须覆盖为 tNew");
    check(
        L086_BattlePassWindowV2Guard.mergeEntitlementExpiry(tLonger, tNew, nowMillis) == tLonger,
        "双方均未过期时应保留较长截止时间 tLonger");

    // 3. 事务内实弹 UPSERT：过期重购永久权益 -> 覆盖为 0
    int qtyPerm =
        dao.runAtomic(
            true,
            conn ->
                L086_BattlePassWindowV2Guard.upsertEntitlementOverwriteInTx(
                    conn, charId, permKey, 1, 0L, nowMillis));
    long healedPerm = queryEntitlementExpiry(charId, permKey);
    check(qtyPerm == 3 && healedPerm == 0L, "过期重购永久权益后数量应为 3 且 expires_at=0，实际=" + healedPerm);

    // 4. 事务内实弹 UPSERT：过期限时战令与零过期战令重购新赛季限时 -> 覆盖为 tNew 且通过严格权益校验
    dao.grantEntitlement(charId, bpKey, 1, tPast);
    int qtyBp1 =
        dao.runAtomic(
            true,
            conn ->
                L086_BattlePassWindowV2Guard.upsertEntitlementOverwriteInTx(
                    conn, charId, bpKey, 1, tNew, nowMillis));
    long bpExpiry1 = queryEntitlementExpiry(charId, bpKey);
    check(qtyBp1 == 2 && bpExpiry1 == tNew, "过期战令重购后 expires_at 应覆盖为 tNew，实际=" + bpExpiry1);

    String zeroBpKey = "battle_pass:S2:9100";
    dao.grantEntitlement(charId, zeroBpKey, 1, 0L);
    dao.runAtomic(
        true,
        conn ->
            L086_BattlePassWindowV2Guard.upsertEntitlementOverwriteInTx(
                conn, charId, zeroBpKey, 1, tNew, nowMillis));
    long zeroBpHealed = queryEntitlementExpiry(charId, zeroBpKey);
    check(zeroBpHealed == tNew, "零过期战令重购有效限时后应覆写为 tNew，实际=" + zeroBpHealed);

    try (Connection conn = db.open()) {
      check(
          L086_BattlePassWindowV2Guard.hasStrictActivePaidEntitlement(conn, charId, "S2", nowMillis),
          "覆盖为有效限时 tNew 后必须通过严格战令权益校验");
    }

    System.out.println(
        "[P2b 重购覆盖] 基线MAX锁死=" + stuckExpiry + " 守卫永久覆盖=" + healedPerm + " 战令新截止覆盖=" + bpExpiry1);
  }

  private void test32ThreadCyclicBarrierSingleStepConservation() throws Exception {
    int charId = 305;
    long nowEpoch = System.currentTimeMillis() / 1000L;
    upsertSeasonWindow("S2", true, 50, 2, nowEpoch - 3600L, nowEpoch + 25L * 86400L, nowEpoch);
    BattlePassRewardService.advanceProgress(dao, charId, "S2", 5);

    long goldBefore = queryGold(charId);
    int stonesBefore = queryEnhanceStoneCount(charId);

    CyclicBarrier barrier = new CyclicBarrier(RACE_THREADS);
    AtomicInteger okCount = new AtomicInteger();
    AtomicInteger alreadyClaimedCount = new AtomicInteger();
    AtomicInteger unexpectedCount = new AtomicInteger();

    ExecutorService pool = Executors.newFixedThreadPool(RACE_THREADS);
    try {
      List<Future<?>> futures = new ArrayList<>(RACE_THREADS);
      for (int i = 0; i < RACE_THREADS; i++) {
        futures.add(
            pool.submit(
                () ->
                    runBarrierSingleStepClaim(
                        charId, barrier, okCount, alreadyClaimedCount, unexpectedCount)));
      }
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }

    long goldDelta = queryGold(charId) - goldBefore;
    int stoneDelta = queryEnhanceStoneCount(charId) - stonesBefore;
    int claimRows =
        queryInt(
            "SELECT COUNT(*) FROM progression_reward_claim "
                + "WHERE character_id=" + charId + " AND reward_key='S2_g1_s5'");

    // BattlePassTrackTable 免费轨第 5 阶固定配置：金币 1000，Event_Bind_EnhanceStone x2
    check(okCount.get() == 1, "32 线程并发单阶领奖 ok 必须严格等于 1，实际=" + okCount.get());
    check(
        alreadyClaimedCount.get() == RACE_THREADS - 1,
        "32 线程并发重复拒绝必须严格等于 31，实际=" + alreadyClaimedCount.get());
    check(unexpectedCount.get() == 0, "并发领奖不得出现异常状态码，实际=" + unexpectedCount.get());
    check(claimRows == 1, "领奖回执行数必须严格等于 1，实际=" + claimRows);
    check(goldDelta == 1000L, "金币增量必须严格等于 1 份（1000），实际=" + goldDelta);
    check(stoneDelta == 2, "强化石增量必须严格等于 1 份（2），实际=" + stoneDelta);

    System.out.println(
        "[32线程CyclicBarrier守恒] ok="
            + okCount.get()
            + "/"
            + RACE_THREADS
            + " already_claimed="
            + alreadyClaimedCount.get()
            + " claim_rows="
            + claimRows
            + " gold_delta="
            + goldDelta
            + " stone_delta="
            + stoneDelta);
  }

  private void runBarrierSingleStepClaim(
      int charId,
      CyclicBarrier barrier,
      AtomicInteger okCount,
      AtomicInteger alreadyClaimedCount,
      AtomicInteger unexpectedCount) {
    Session session = offlineSession(charId, 3005);
    byte[] freeStep5 = new PacketWriter().u32(1).u32(5).toByteArray();
    try {
      barrier.await();
      Map<String, Object> out = invokeDirect(session, charId, OP_REWARD, freeStep5);
      int code = intVal(out, "Result");
      if (code == BattlePassRewardService.RESULT_OK) {
        okCount.incrementAndGet();
      } else if (code == BattlePassRewardService.RESULT_ALREADY_CLAIMED) {
        alreadyClaimedCount.incrementAndGet();
      } else {
        unexpectedCount.incrementAndGet();
      }
    } catch (Exception ex) {
      unexpectedCount.incrementAndGet();
    }
  }

  private void seedBaseTables() throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INT, paid_expand_level INT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, "
              + "slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
              + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, "
              + "tab INT, enhance_level INT DEFAULT 0, option_choice TEXT, "
              + "UNIQUE(character_id, tab, slot_index))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, "
              + "MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL, "
              + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, UsableInfo_UseEffect TEXT, "
              + "EquipInfo_InitialEnhanceLevel TEXT, EnhanceInfo_InitialEnhanceLevel TEXT)");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES('MATERIAL_TAB',3,'ROLE')");
      st.execute(
          "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES("
              + "1,'" + ENHANCE_STONE_ID + "','MATERIAL_TAB',999,999,'NORMAL',0,'','1','','','')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_daily_mission("
              + "owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL, "
              + "accepted_at INTEGER NOT NULL, claimed_at INTEGER, "
              + "points INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(owner, mission, period))");
      for (int id = 301; id <= 306; id++) {
        st.execute(
            "INSERT INTO account(id,login,cash_point) VALUES(" + id + ",'bp_r4_user_" + id + "',2000)");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,level,gold) VALUES("
                + id
                + ","
                + id
                + ",0,'R4Hero"
                + id
                + "',60,10000)");
      }
    }
  }

  private void upsertSeasonWindow(
      String seasonId,
      boolean active,
      int maxStep,
      int maxGrade,
      long startedAt,
      long endsAt,
      long updatedAt)
      throws Exception {
    dao.runAtomic(
        true,
        conn -> {
          String sql =
              "INSERT INTO battle_pass_season"
                  + "(season_id,active,max_step,max_grade,started_at,ends_at,updated_at) "
                  + "VALUES(?,?,?,?,?,?,?) ON CONFLICT(season_id) DO UPDATE SET "
                  + "active=excluded.active,max_step=excluded.max_step,max_grade=excluded.max_grade,"
                  + "started_at=excluded.started_at,ends_at=excluded.ends_at,updated_at=excluded.updated_at";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, seasonId);
            ps.setInt(2, active ? 1 : 0);
            ps.setInt(3, maxStep);
            ps.setInt(4, maxGrade);
            ps.setLong(5, startedAt);
            ps.setLong(6, endsAt);
            ps.setLong(7, updatedAt);
            ps.executeUpdate();
          }
          return null;
        });
  }

  private void insertDailyMission(
      int owner, String mission, String period, long acceptedAt, long claimedAt, int points)
      throws Exception {
    dao.runAtomic(
        true,
        conn -> {
          String sql =
              "INSERT OR REPLACE INTO p4_daily_mission"
                  + "(owner,mission,period,accepted_at,claimed_at,points) "
                  + "VALUES(?,?,?,?,?,?)";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, owner);
            ps.setString(2, mission);
            ps.setString(3, period);
            ps.setLong(4, acceptedAt);
            ps.setLong(5, claimedAt);
            ps.setInt(6, points);
            ps.executeUpdate();
          }
          return null;
        });
  }

  private Map<String, Object> invokeDirect(Session session, int charId, int opcode, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    overrides.put("Result", 0);
    P12ProgressionMiscService.handleWave4(
        dao, charId, session, "DailyTodoSystem", new Packet(opcode, body), overrides);
    return overrides;
  }

  private Session offlineSession(int charId, int serial) {
    Session session = new Session("l086-r4-offline-" + charId, null, null);
    session.characterId(charId);
    session.accountId(charId);
    session.account("bp_r4_user_" + charId);
    session.playerSerial(serial);
    return session;
  }

  private long queryGold(int charId) throws Exception {
    return queryLong("SELECT gold FROM game_character WHERE id=" + charId);
  }

  private int queryEnhanceStoneCount(int charId) throws Exception {
    return queryInt(
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id=" + charId + " AND item_id='" + ENHANCE_STONE_ID + "'");
  }

  private long queryEntitlementExpiry(int charId, String productKey) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT expires_at FROM p12_cashshop_entitlement "
                    + "WHERE character_id=? AND product_key=?")) {
      ps.setInt(1, charId);
      ps.setString(2, productKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private int queryInt(String sql) throws Exception {
    return (int) queryLong(sql);
  }

  private long queryLong(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static int intVal(Map<String, Object> map, String key) {
    Object val = map.get(key);
    if (val instanceof Number num) {
      return num.intValue();
    }
    return -1;
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败：" + message);
    }
    assertions++;
  }
}
