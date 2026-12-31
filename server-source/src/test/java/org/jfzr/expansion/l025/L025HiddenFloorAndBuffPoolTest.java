package org.jfzr.expansion.l025;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.combat.ChaosTower;
import org.jfzr.combat.CombatModifiers;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * 校验 L025 第 20 层终局秘境 Boss 彩蛋判定、难度位次词缀、原子发奖与回滚、按层锁定 Buff 池及 0x73D2 去重守卫。
 */
public final class L025HiddenFloorAndBuffPoolTest {
  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l025-hidden-buff-sync-");
    Path resDir = work.resolve("resources");
    Path dbPath = work.resolve("l025_test.sqlite");
    seedTestXml(resDir);

    Database db = new Database(dbPath.toString());
    try {
      seedInventoryAndSdbTables(db);
      L025TowerBuffPoolStore buffStore = new L025TowerBuffPoolStore();
      L025ChaosHiddenFloorEngine hiddenEngine = new L025ChaosHiddenFloorEngine();
      buffStore.ensureSchema(db);
      hiddenEngine.ensureSchema(db);

      testBuffCatalogScriptAndDelayedMapping(resDir);
      testBuffPoolPersistenceAndSingleClaim(db, resDir, buffStore);
      testVanillaAffixMonotonicityAndStrictValidation(db, hiddenEngine);
      testHiddenFloorTriggerAndAtomicSettlement(db, hiddenEngine);
      testFloor20SyncClearDeduplicationAndRealFields(db, hiddenEngine);

      System.out.println("L025_HIDDEN_FLOOR_AND_BUFF_POOL_TEST OK");
    } finally {
      db.close();
      deleteRecursively(work);
    }
  }

  private static void testBuffCatalogScriptAndDelayedMapping(Path resDir) {
    L025TowerBuffPoolStore.BuffCatalog catalog = L025TowerBuffPoolStore.loadCatalog(resDir);
    var immediate = catalog.entries().get("BUFF_ATK_INSTANT");
    var script = catalog.entries().get("BUFF_ONHIT_CRIT");
    var delayed = catalog.entries().get("BUFF_DELAYED_HASTE");
    var unknown = catalog.entries().get("BUFF_UNKNOWN_SCRIPT");

    check(immediate != null && immediate.kind() == L025TowerBuffPoolStore.BuffKind.IMMEDIATE_STAT,
        "立即数值型 Buff 必须识别为 IMMEDIATE_STAT");
    check(script != null
            && script.kind() == L025TowerBuffPoolStore.BuffKind.SCRIPT_WHITELISTED
            && "TRIGGER_ON_HIT".equals(script.mappedTriggerKey()),
        "白名单脚本 Buff 必须显式映射为 SCRIPT_WHITELISTED 而非静默丢弃");
    check(delayed != null
            && delayed.kind() == L025TowerBuffPoolStore.BuffKind.DELAYED_SCHEDULED
            && Math.abs(delayed.startTimeSeconds() - 15.0) < 1e-6,
        "延迟型 Buff 必须保留 StartTime 元数据并标记为 DELAYED_SCHEDULED");
    check(unknown != null
            && unknown.kind() == L025TowerBuffPoolStore.BuffKind.RECORDED_UNSUPPORTED
            && catalog.recordedUnsupported().stream().anyMatch(e -> "BUFF_UNKNOWN_SCRIPT".equals(e.buffId())),
        "未在白名单内的脚本 Buff 必须结构化记录至 recordedUnsupported");
  }

  private static void testBuffPoolPersistenceAndSingleClaim(
      Database db, Path resDir, L025TowerBuffPoolStore store) throws Exception {
    L025TowerBuffPoolStore.BuffCatalog catalog = L025TowerBuffPoolStore.loadCatalog(resDir);
    int charId = 10086;
    String runId = "run-l025-buff-01";
    int floor = 5;

    // 首次抽取并落盘锁定候选池
    var firstDraw = store.drawOrLoadPool(db, charId, runId, floor, 2, catalog);
    check(!firstDraw.loadedFromPersistence(), "首次抽取应为新生成候选池");
    check(firstDraw.candidateBuffIds().size() == 2, "候选池应锁定 2 个合法 Buff");
    check(firstDraw.claimedBuffId() == null, "首次抽取时尚未选择 Buff");

    // 重发 0x82C2 返回完全相同的候选池
    var resendDraw = store.drawOrLoadPool(db, charId, runId, floor, 2, catalog);
    check(resendDraw.loadedFromPersistence(), "重发应命中持久化锁定池");
    check(firstDraw.candidateBuffIds().equals(resendDraw.candidateBuffIds()),
        "重发返回的候选池必须与首次完全一致");

    // 模拟断线重连（全新 Store 实例读取同一 SQLite 数据库）
    L025TowerBuffPoolStore reconnectedStore = new L025TowerBuffPoolStore();
    var reconnectDraw = reconnectedStore.drawOrLoadPool(db, charId, runId, floor, 2, catalog);
    check(reconnectDraw.loadedFromPersistence(), "断线重连后必须读取已持久化候选池");
    check(firstDraw.candidateBuffIds().equals(reconnectDraw.candidateBuffIds()),
        "断线重连后候选池顺序与内容必须完全不变");

    // 伪造不在候选池内的 Buff ID 必须拒绝
    CombatModifiers mods = new CombatModifiers();
    var forged = reconnectedStore.claimBuff(
        db, charId, runId, floor, "BUFF_FORGED_GODMODE", catalog, mods, 1_000L);
    check(!forged.accepted() && "BUFF_NOT_IN_CANDIDATE_POOL".equals(forged.reason()),
        "不在候选池内的伪造 Buff ID 必须被拒绝");

    // 合法选择候选池中的第 1 个 Buff
    String selectedId = firstDraw.candidateBuffIds().get(0);
    var claimOk = reconnectedStore.claimBuff(
        db, charId, runId, floor, selectedId, catalog, mods, 1_000L);
    check(claimOk.accepted() && selectedId.equals(claimOk.claimedBuffId()),
        "合法选择候选 Buff 必须成功并回传真实 Buff ID");
    check(claimOk.buffEntry() != null && !claimOk.buffEntry().statusDeltas().isEmpty(),
        "选定 Buff 必须附带真实属性增量结构");

    // 校验 CombatModifiers 已实际生效
    Map<String, Double> applied = mods.apply(Map.of("AttackPower", 100.0, "CriticalRate", 10.0), 2_000L);
    check(applied.get("AttackPower") > 100.0 || applied.get("CriticalRate") > 10.0,
        "选定 Buff 必须写入 CombatModifiers 并生效");

    // 同一层二次选择（无论选哪个 Buff）必须严格拒绝
    String secondCandidate = firstDraw.candidateBuffIds().get(1);
    var secondClaim = reconnectedStore.claimBuff(
        db, charId, runId, floor, secondCandidate, catalog, mods, 3_000L);
    check(!secondClaim.accepted() && "ALREADY_CLAIMED".equals(secondClaim.reason()),
        "同一层二次选 Buff 必须返回 ALREADY_CLAIMED 拒绝");
    check(selectedId.equals(secondClaim.claimedBuffId()),
        "拒绝回执应保留已锁定的 claimed_buff_id");

    // 校验 SQLite 表确实持久化了 claimed_buff_id
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT claimed_buff_id FROM l025_tower_buff_pool "
                    + "WHERE character_id = ? AND run_id = ? AND floor = ?")) {
      ps.setInt(1, charId);
      ps.setString(2, runId);
      ps.setInt(3, floor);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next() && selectedId.equals(rs.getString(1)),
            "l025_tower_buff_pool 必须持久化 claimed_buff_id");
      }
    }
  }

  private static void testVanillaAffixMonotonicityAndStrictValidation(
      Database db, L025ChaosHiddenFloorEngine engine) {
    List<String> validatedNpcs =
        L025ChaosHiddenFloorEngine.resolveValidatedSecretBossNpcIds(
            db, List.of("Boss_ChaosAbyssLord", "NonExistent_GhostNpc", "Boss_ChaosChronoKnight"));
    check(validatedNpcs.equals(List.of("Boss_ChaosAbyssLord", "Boss_ChaosChronoKnight")),
        "SDB 校验应仅保留真实存在的秘境 Boss NPC，过滤不存在 ID");

    List<String> defaultSdbBosses =
        L025ChaosHiddenFloorEngine.resolveValidatedSecretBossNpcIds(db, List.of());
    check(defaultSdbBosses.size() == 2, "未显式配置时应能从 SDB Npc(Rank=BOSS) 推导默认秘境 Boss");

    var vanillaPlan =
        new L025ChaosHiddenFloorEngine.PlanSummary(
            60,
            Set.of(4, 109, 1009),
            Set.of("R1", "HIDDEN_BOSS_REWARD"),
            "HIDDEN_BOSS_REWARD",
            validatedNpcs);

    // 原版 {4, 109, 1009} 难度词缀严格单调递增（普通与隐藏波次均不饱和碰撞）
    int affix4 = L025ChaosHiddenFloorEngine.computeAffixLevel(4, vanillaPlan.validDifficulties(), 20, 4);
    int affix109 = L025ChaosHiddenFloorEngine.computeAffixLevel(109, vanillaPlan.validDifficulties(), 20, 4);
    int affix1009 = L025ChaosHiddenFloorEngine.computeAffixLevel(1009, vanillaPlan.validDifficulties(), 20, 4);
    check(affix4 < affix109 && affix109 < affix1009,
        "原版 {4,109,1009} 词缀必须严格递增，实际=" + affix4 + "," + affix109 + "," + affix1009);

    var d4 = engine.evaluate(
        new L025ChaosHiddenFloorEngine.RunContext("run-affix-4", 4, 20, 120L, 0, 4, false),
        vanillaPlan);
    var d109 = engine.evaluate(
        new L025ChaosHiddenFloorEngine.RunContext("run-affix-109", 109, 20, 120L, 0, 4, false),
        vanillaPlan);
    var d1009 = engine.evaluate(
        new L025ChaosHiddenFloorEngine.RunContext("run-affix-1009", 1009, 20, 120L, 0, 4, false),
        vanillaPlan);
    check(d4.affixLevel() < d109.affixLevel() && d109.affixLevel() < d1009.affixLevel(),
        "隐藏波次下 {4,109,1009} 词缀仍须严格递增，实际="
            + d4.affixLevel() + "," + d109.affixLevel() + "," + d1009.affixLevel());
    check(d1009.affixLevel() <= 10, "词缀等级不得超过上限 10");

    // 非法 difficulty / 伪造 clearedFloor / 负数 deathCount / 非正耗时 100% 拒绝
    assertThrowsIllegalArgument(
        () -> engine.evaluate(
            new L025ChaosHiddenFloorEngine.RunContext("run-bad-diff", 99999, 20, 120L, 0, 1, false),
            vanillaPlan),
        "非法 difficulty=99999 必须被拒绝");
    assertThrowsIllegalArgument(
        () -> engine.evaluate(
            new L025ChaosHiddenFloorEngine.RunContext("run-bad-floor-hi", 1009, 999, 120L, 0, 1, false),
            vanillaPlan),
        "伪造 clearedFloor=999 必须被拒绝而非静默 clamp");
    assertThrowsIllegalArgument(
        () -> engine.evaluate(
            new L025ChaosHiddenFloorEngine.RunContext("run-bad-floor-lo", 1009, 0, 120L, 0, 1, false),
            vanillaPlan),
        "越界 clearedFloor=0 必须被拒绝");
    assertThrowsIllegalArgument(
        () -> engine.evaluate(
            new L025ChaosHiddenFloorEngine.RunContext("run-bad-death", 1009, 20, 120L, -5, 1, false),
            vanillaPlan),
        "负数 deathCount=-5 必须被拒绝");
    assertThrowsIllegalArgument(
        () -> engine.evaluate(
            new L025ChaosHiddenFloorEngine.RunContext("run-bad-time", 1009, 20, 0L, 0, 1, false),
            vanillaPlan),
        "非正 clearElapsedSeconds=0 必须被拒绝");
    assertThrowsIllegalArgument(
        () -> engine.evaluate(
            new L025ChaosHiddenFloorEngine.RunContext("run-bad-party", 1009, 20, 120L, 0, 0, false),
            vanillaPlan),
        "非法 partySize=0 必须被拒绝");

    // 未配置有效秘境 Boss NPC 时 fail-closed，避免空刷怪
    var unconfiguredNpcPlan =
        new L025ChaosHiddenFloorEngine.PlanSummary(
            60, Set.of(4, 109, 1009), Set.of("HIDDEN_BOSS_REWARD"), "HIDDEN_BOSS_REWARD");
    var noNpcDecision = engine.evaluate(
        new L025ChaosHiddenFloorEngine.RunContext("run-no-npc", 1009, 20, 100L, 0, 1, false),
        unconfiguredNpcPlan);
    check(!noNpcDecision.hiddenTriggered()
            && !noNpcDecision.bonusWave()
            && "SECRET_BOSS_NPC_UNCONFIGURED".equals(noNpcDecision.triggerReason()),
        "未注入有效 SDB Boss NPC 时必须 fail-closed 拒绝触发");
  }

  private static void testHiddenFloorTriggerAndAtomicSettlement(
      Database db, L025ChaosHiddenFloorEngine engine) throws Exception {
    List<String> validatedNpcs =
        L025ChaosHiddenFloorEngine.resolveValidatedSecretBossNpcIds(
            db, List.of("Boss_ChaosAbyssLord", "Boss_ChaosChronoKnight"));
    var planSummary =
        new L025ChaosHiddenFloorEngine.PlanSummary(
            60, Set.of(4, 109, 1009), Set.of("R1", "HIDDEN_BOSS_REWARD"),
            "HIDDEN_BOSS_REWARD", validatedNpcs);

    // 未满足隐藏触发条件（死亡过多、超时）
    var normalCtx = new L025ChaosHiddenFloorEngine.RunContext(
        "run-normal-20", 109, 20, 480L, 3, 1, false);
    var normalDecision = engine.evaluate(normalCtx, planSummary);
    check(!normalDecision.hiddenTriggered() && !normalDecision.bonusWave(),
        "死亡过多且超时不应触发第 20 层彩蛋波次");
    check(normalDecision.targetFloor() == L025ChaosHiddenFloorEngine.VANILLA_MAX_FLOOR,
        "普通第 20 层 targetFloor 必须为 20");
    check(normalDecision.bossType() == L025ChaosHiddenFloorEngine.BOSS_TYPE_FINAL_OVERLORD,
        "普通第 20 层应输出真实 BossType 而非 0");

    // 满足速通无伤条件 -> 第 20 层终局彩蛋波次（targetFloor=20, bonusWave=true）
    var hiddenCtx = new L025ChaosHiddenFloorEngine.RunContext(
        "run-hidden-20-fast", 1009, 20, 185L, 0, 4, false);
    var decision1 = engine.evaluate(hiddenCtx, planSummary);
    var decision2 = engine.evaluate(hiddenCtx, planSummary);
    check(decision1.hiddenTriggered() && decision1.bonusWave(),
        "满足速通条件必须触发第 20 层终局彩蛋波次");
    check(decision1.equals(decision2), "同一上下文多次判定必须完全确定一致");
    check(decision1.targetFloor() == L025ChaosHiddenFloorEngine.VANILLA_MAX_FLOOR,
        "隐藏彩蛋必须兼容主干 20 层契约（targetFloor=20）");
    check(validatedNpcs.contains(decision1.hiddenBossNpcId()),
        "秘境 Boss NPC 必须来自 SDB 校验集合");
    check(decision1.bossType() >= L025ChaosHiddenFloorEngine.BOSS_TYPE_SECRET_ABYSS_LORD,
        "隐藏秘境必须输出真实秘境 BossType");
    check(decision1.specialType() == L025ChaosHiddenFloorEngine.SPECIAL_TYPE_HIDDEN_BOSS_ROOM,
        "隐藏秘境 SpecialType 必须为 HIDDEN_BOSS_ROOM");
    check("HIDDEN_BOSS_REWARD".equals(decision1.hiddenRewardId()),
        "隐藏秘境必须绑定配置的隐藏房掉落表 ID");

    P12WaveStateDao dao = new P12WaveStateDao(db);
    int charId = 20001;
    List<L025ChaosHiddenFloorEngine.RewardGrant> grants =
        List.of(
            new L025ChaosHiddenFloorEngine.RewardGrant("SecretBossCore", 2),
            new L025ChaosHiddenFloorEngine.RewardGrant("ChaosCrystal", 5));

    // 首次原子落盘：回执 + 真实背包入包同事务一致提交
    var firstSettle =
        engine.settleHiddenBossReward(dao, charId, hiddenCtx.runId(), decision1, 1009, grants);
    check(firstSettle.newlyClaimed() && !firstSettle.alreadyClaimed(),
        "首次秘境掉落结算应返回 newlyClaimed=true");
    check(firstSettle.totalGrantedQuantity() == 7, "首次结算应实际入包 7 件道具");
    check(sumInventoryItem(db, charId, "SecretBossCore") == 2, "背包必须真实入账 SecretBossCore x2");
    check(sumInventoryItem(db, charId, "ChaosCrystal") == 5, "背包必须真实入账 ChaosCrystal x5");

    // 同一 run_id 重复结算必须幂等返回 alreadyClaimed 且 0 发放
    var replaySettle =
        engine.settleHiddenBossReward(dao, charId, hiddenCtx.runId(), decision1, 1009, grants);
    check(!replaySettle.newlyClaimed() && replaySettle.alreadyClaimed(),
        "重复结算同一 run_id 必须幂等返回 alreadyClaimed=true");
    check(replaySettle.totalGrantedQuantity() == 0 && replaySettle.inventoryChanges().isEmpty(),
        "重放结算必须 0 发放");
    check(sumInventoryItem(db, charId, "SecretBossCore") == 2
            && sumInventoryItem(db, charId, "ChaosCrystal") == 5,
        "重放结算不得重复增加背包道具");
    check(countRows(db, "l025_hidden_floor_settlement", charId, hiddenCtx.runId()) == 1,
        "l025_hidden_floor_settlement 同一 (character_id, run_id) 只能有 1 条记录");

    // 8 线程并发重放压测：精确 1 胜 7 幂等，背包只入账 1 次
    testConcurrentReplayIdempotency(db, dao, engine, decision1);

    // 背包满触发整单回滚（含前序道具与回执行均回滚），腾出格子后可重试成功
    testInventoryFullAndMissingItemRollback(db, dao, engine, decision1);
  }

  private static void testConcurrentReplayIdempotency(
      Database db,
      P12WaveStateDao dao,
      L025ChaosHiddenFloorEngine engine,
      L025ChaosHiddenFloorEngine.HiddenFloorDecision decision)
      throws Exception {
    int charId = 20002;
    String runId = "run-concurrent-replay-01";
    List<L025ChaosHiddenFloorEngine.RewardGrant> grants =
        List.of(new L025ChaosHiddenFloorEngine.RewardGrant("SecretBossCore", 3));
    int threads = 8;
    CyclicBarrier barrier = new CyclicBarrier(threads);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<L025ChaosHiddenFloorEngine.SettlementResult>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  barrier.await(5, TimeUnit.SECONDS);
                  return engine.settleHiddenBossReward(dao, charId, runId, decision, 1009, grants);
                }));
      }
      int wins = 0;
      int replays = 0;
      for (Future<L025ChaosHiddenFloorEngine.SettlementResult> f : futures) {
        var r = f.get(10, TimeUnit.SECONDS);
        if (r.newlyClaimed()) {
          wins++;
          check(r.totalGrantedQuantity() == 3, "并发胜出线程应发放 3 件");
        } else {
          replays++;
          check(r.alreadyClaimed() && r.totalGrantedQuantity() == 0,
              "并发重放败北线程必须返回 alreadyClaimed 且 0 发放");
        }
      }
      check(wins == 1 && replays == threads - 1, "8 线程并发重放必须精确 1 胜 7 幂等");
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
    check(countRows(db, "l025_hidden_floor_settlement", charId, runId) == 1,
        "并发重放后回执表只能有 1 条记录");
    check(sumInventoryItem(db, charId, "SecretBossCore") == 3,
        "并发重放后背包只能入账 1 次（3 件）");
  }

  private static void testInventoryFullAndMissingItemRollback(
      Database db,
      P12WaveStateDao dao,
      L025ChaosHiddenFloorEngine engine,
      L025ChaosHiddenFloorEngine.HiddenFloorDecision decision)
      throws Exception {
    int fullCharId = 20003;
    String fullRunId = "run-bag-full-01";
    // 占满 31 个格子（共 32 格），剩余 1 格；发 2 个单叠道具时第 1 个入包、第 2 个触发满包 -> 整单回滚
    fillConsumeBagSlots(db, fullCharId, 31);
    List<L025ChaosHiddenFloorEngine.RewardGrant> twoSingleSlotGrants =
        List.of(
            new L025ChaosHiddenFloorEngine.RewardGrant("SecretBossCore", 1),
            new L025ChaosHiddenFloorEngine.RewardGrant("SingleSlotRelic", 1));
    boolean rejectedFull = false;
    try {
      engine.settleHiddenBossReward(dao, fullCharId, fullRunId, decision, 1009, twoSingleSlotGrants);
    } catch (BusinessRejectionException ex) {
      rejectedFull = ex.getMessage() != null && ex.getMessage().contains("INVENTORY_FULL:");
    }
    check(rejectedFull, "背包满时必须抛出 INVENTORY_FULL 业务拒绝");
    check(countRows(db, "l025_hidden_floor_settlement", fullCharId, fullRunId) == 0,
        "背包满回滚后 l025_hidden_floor_settlement 不得残留回执");
    check(sumInventoryItem(db, fullCharId, "SecretBossCore") == 0
            && sumInventoryItem(db, fullCharId, "SingleSlotRelic") == 0,
        "背包满回滚后前序已入包道具也必须全部回滚");

    // 腾出格子后重试同一 run_id 必须成功落盘
    clearConsumeBagSlots(db, fullCharId);
    var retryOk =
        engine.settleHiddenBossReward(dao, fullCharId, fullRunId, decision, 1009, twoSingleSlotGrants);
    check(retryOk.newlyClaimed() && retryOk.totalGrantedQuantity() == 2,
        "腾出背包空间后重试结算必须成功");
    check(sumInventoryItem(db, fullCharId, "SecretBossCore") == 1
            && sumInventoryItem(db, fullCharId, "SingleSlotRelic") == 1,
        "重试成功后全部道具必须真实入包");

    // ItemInfo 缺失时抛出 REWARD_MISSING 业务拒绝并整单回滚
    String missingRunId = "run-item-missing-01";
    boolean rejectedMissing = false;
    try {
      engine.settleHiddenBossReward(
          dao,
          fullCharId,
          missingRunId,
          decision,
          1009,
          List.of(
              new L025ChaosHiddenFloorEngine.RewardGrant("ChaosCrystal", 2),
              new L025ChaosHiddenFloorEngine.RewardGrant("Unknown_Missing_Item", 1)));
    } catch (BusinessRejectionException ex) {
      rejectedMissing = ex.getMessage() != null && ex.getMessage().contains("REWARD_MISSING:");
    }
    check(rejectedMissing, "ItemInfo 缺失时必须抛出 REWARD_MISSING 业务拒绝");
    check(countRows(db, "l025_hidden_floor_settlement", fullCharId, missingRunId) == 0,
        "ItemInfo 缺失回滚后不得残留回执");
    check(sumInventoryItem(db, fullCharId, "ChaosCrystal") == 0,
        "ItemInfo 缺失回滚后同事务前序道具也必须全部回滚");
  }

  private static void testFloor20SyncClearDeduplicationAndRealFields(
      Database db, L025ChaosHiddenFloorEngine engine) {
    EmbeddedChannel leaderChannel = new EmbeddedChannel();
    EmbeddedChannel memberChannel = new EmbeddedChannel();
    try {
      Session leader = new Session("l025-leader", leaderChannel, Stage.GAME);
      leader.characterId(30001);
      leader.playerSerial(9001);
      leader.account("leader_acc");

      Session member = new Session("l025-member", memberChannel, Stage.GAME);
      member.characterId(30002);
      member.playerSerial(9002);
      member.account("member_acc");

      List<String> validatedNpcs =
          L025ChaosHiddenFloorEngine.resolveValidatedSecretBossNpcIds(db, List.of());
      var planSummary =
          new L025ChaosHiddenFloorEngine.PlanSummary(
              60, Set.of(4, 109, 1009), Set.of("HIDDEN_BOSS_REWARD"),
              "HIDDEN_BOSS_REWARD", validatedNpcs);
      var decision =
          engine.evaluate(
              new L025ChaosHiddenFloorEngine.RunContext("run-f20-dedup", 1009, 20, 160L, 0, 2, false),
              planSummary);

      List<L025SyncChaosTowerGuard.PlayerSnapshot> onlinePlayers =
          L025SyncChaosTowerGuard.collectOnlinePlayers(List.of(leader, member));
      check(onlinePlayers.size() == 2, "在线队伍 Players 应采集到 2 名在线成员");

      L025SyncChaosTowerGuard guard = new L025SyncChaosTowerGuard();
      long clearTs = System.currentTimeMillis();
      var syncCtx =
          new L025SyncChaosTowerGuard.SyncContext(
              "run-f20-dedup",
              ChaosTower.SYNC_CLEAR,
              202604,
              decision.bossType(),
              3,
              20,
              160L,
              0,
              4,
              clearTs,
              onlinePlayers);

      // 模拟 StageTowerSession.checkTowerClear 发送第 1 次 SYNC_CLEAR
      var emit1 = guard.emitIfAllowed(leader, syncCtx);
      // 模拟 ChaosTower.prepareSettlement 发送第 2 次 SYNC_CLEAR
      var emit2 = guard.emitIfAllowed(leader, syncCtx);

      check(emit1.emitted() && "EMITTED".equals(emit1.status()), "第 1 次第 20 层 SYNC_CLEAR 必须发出");
      check(!emit2.emitted() && "DUPLICATE_SUPPRESSED".equals(emit2.status()),
          "第 2 次第 20 层 SYNC_CLEAR 必须被去重拦截");
      check(emit1.context().players().size() == 2, "同步上下文必须保留真实在线队伍列表");

      List<byte[]> frames = drainSyncBodies(leaderChannel);
      check(frames.size() == 1, "第 20 层清场线上严格只能发出 1 帧 0x73D2，实际=" + frames.size());

      NativeWireCodec.Decoded decoded =
          NativeStructuredCodec.decode(ChaosTower.OP_SYNC_CHAOS_TOWER, frames.get(0));
      check(asLong(decoded.values(), "ChangeType") == ChaosTower.SYNC_CLEAR, "ChangeType 必须为 SYNC_CLEAR");
      Map<String, Object> info = asMap(decoded.values(), "Info");
      check(asLong(info, "Season") == 202604L, "Season 必须填写真实赛季而非占位 1");
      check(asLong(info, "BossType") == decision.bossType(), "BossType 必须填写真实秘境 BossType 而非 0");
      check(asLong(info, "Floor") == 20L, "Floor 必须为 20");
      check(asLong(info, "BossHp") == 0L, "清场 BossHp 必须为 0");

      // 清理该局后，新局可正常下发
      guard.clearRun("run-f20-dedup");
      check(!guard.hasEmitted("run-f20-dedup", 20, ChaosTower.SYNC_CLEAR),
          "clearRun 后应释放该局去重键");
    } finally {
      leaderChannel.finishAndReleaseAll();
      memberChannel.finishAndReleaseAll();
    }
  }

  private static void seedInventoryAndSdbTables(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INT, level INT NOT NULL, exp INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
              + "MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
              + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
              + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, "
              + "option_choice TEXT, UNIQUE(character_id, tab, slot_index))");
      st.execute("CREATE TABLE Npc(row_id INTEGER PRIMARY KEY, Id TEXT, Rank TEXT)");

      st.execute("INSERT INTO game_character VALUES(20001, 20001, 60, 0)");
      st.execute("INSERT INTO game_character VALUES(20002, 20002, 60, 0)");
      st.execute("INSERT INTO game_character VALUES(20003, 20003, 60, 0)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute(
          "INSERT INTO ItemInfo VALUES(301, 'SecretBossCore', 'CONSUME_TAB', 99, 0, 'RARE', 0.0)");
      st.execute(
          "INSERT INTO ItemInfo VALUES(302, 'ChaosCrystal', 'CONSUME_TAB', 99, 0, 'HIGH', 0.0)");
      st.execute(
          "INSERT INTO ItemInfo VALUES(303, 'SingleSlotRelic', 'CONSUME_TAB', 1, 0, 'RARE', 0.0)");
      st.execute(
          "INSERT INTO ItemInfo VALUES(304, 'BagFillerItem', 'CONSUME_TAB', 1, 0, 'NORMAL', 0.0)");
      st.execute("INSERT INTO Npc VALUES(1, 'Boss_ChaosAbyssLord', 'BOSS')");
      st.execute("INSERT INTO Npc VALUES(2, 'Boss_ChaosChronoKnight', 'BOSS')");
      st.execute("INSERT INTO Npc VALUES(3, 'Mob_ChaosMinion', 'NORMAL')");
    }
  }

  private static int sumInventoryItem(Database db, int characterId, String itemId)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void fillConsumeBagSlots(Database db, int characterId, int slotCount)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory "
                    + "(character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, "
                    + "item_row_id, grade, durability, stack_count, equipped, tab, option_choice) "
                    + "VALUES (?, ?, ?, ?, 0, 'BagFillerItem', 304, 'NORMAL', 0.0, 1, 0, 1, '')")) {
      for (int i = 0; i < slotCount; i++) {
        ps.setInt(1, characterId);
        ps.setInt(2, 1000 + i);
        ps.setInt(3, i);
        ps.setInt(4, 50000 + i);
        ps.executeUpdate();
      }
    }
  }

  private static void clearConsumeBagSlots(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("DELETE FROM character_inventory WHERE character_id = ?")) {
      ps.setInt(1, characterId);
      ps.executeUpdate();
    }
  }

  private static void assertThrowsIllegalArgument(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static int countRows(Database db, String table, int characterId, String runId)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM " + table + " WHERE character_id = ? AND run_id = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, runId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static List<byte[]> drainSyncBodies(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<byte[]> out = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          if (raw.length >= 6) {
            int opcode = (raw[4] & 0xFF) | ((raw[5] & 0xFF) << 8);
            if (opcode == ChaosTower.OP_SYNC_CHAOS_TOWER) {
              byte[] body = new byte[raw.length - 6];
              System.arraycopy(raw, 6, body, 0, body.length);
              out.add(body);
            }
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static void seedTestXml(Path resDir) throws Exception {
    Path dbDir = Files.createDirectories(resDir.resolve("Common/Database"));
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Files.writeString(
        buffDir.resolve("StageBuff.xml"),
        "<Root><StageBuff>"
            + "<item><Id value=\"BUFF_ATK_INSTANT\"/><StateId value=\"Buff_SetStatusDelta\"/>"
            + "<StatusDeltaInfoId value=\"\"/><Levels><item><Level value=\"1\"/><Params>"
            + "<item><key value=\"StatusId\"/><value value=\"AttackPower\"/></item>"
            + "<item><key value=\"StatusDeltaValue\"/><value value=\"300\"/></item>"
            + "</Params></item></Levels></item>"
            + "<item><Id value=\"BUFF_ONHIT_CRIT\"/><StateId value=\"Buff_SetStatusDelta\"/>"
            + "<StatusDeltaInfoId value=\"\"/><Levels><item><Level value=\"1\"/><Params>"
            + "<item><key value=\"StatusId\"/><value value=\"CriticalRate\"/></item>"
            + "<item><key value=\"StatusDeltaValue\"/><value value=\"25\"/></item>"
            + "</Params></item></Levels></item>"
            + "<item><Id value=\"BUFF_DELAYED_HASTE\"/><StateId value=\"Buff_SetStatusDelta\"/>"
            + "<StatusDeltaInfoId value=\"\"/><Levels><item><Level value=\"1\"/><Params>"
            + "<item><key value=\"StatusId\"/><value value=\"AttackPower\"/></item>"
            + "<item><key value=\"StatusDeltaValue\"/><value value=\"180\"/></item>"
            + "</Params></item></Levels></item>"
            + "<item><Id value=\"BUFF_UNKNOWN_SCRIPT\"/><StateId value=\"Buff_SetStatusDelta\"/>"
            + "<StatusDeltaInfoId value=\"\"/><Levels><item><Level value=\"1\"/><Params>"
            + "<item><key value=\"StatusId\"/><value value=\"AttackPower\"/></item>"
            + "<item><key value=\"StatusDeltaValue\"/><value value=\"50\"/></item>"
            + "</Params></item></Levels></item>"
            + "</StageBuff></Root>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<Root><StatusDeltaInfo/></Root>");
    Files.writeString(
        dbDir.resolve("ChaosTowerInfo_CN.xml"),
        "<Root><ChaosTowerInfo>"
            + "<StageId value=\"" + ChaosTower.ID + "\"/><Enable value=\"true\"/><NpcLevel value=\"60\"/>"
            + "<SelectBuffListOnFloor>"
            + "<item><key value=\"5\"/><value>"
            + "<item value=\"BUFF_ATK_INSTANT\"/>"
            + "<item value=\"BUFF_ONHIT_CRIT\"/>"
            + "<item value=\"BUFF_DELAYED_HASTE\"/>"
            + "<item value=\"BUFF_UNKNOWN_SCRIPT\"/>"
            + "</value></item>"
            + "</SelectBuffListOnFloor>"
            + "<BuffTable>"
            + "<item><BuffId value=\"BUFF_ATK_INSTANT\"/><Level value=\"1\"/>"
            + "<ConditionFunc value=\"\"/><StartTime value=\"0\"/><Duration value=\"-1\"/></item>"
            + "<item><BuffId value=\"BUFF_ONHIT_CRIT\"/><Level value=\"1\"/>"
            + "<ConditionFunc value=\"OnHit\"/><StartTime value=\"0\"/><Duration value=\"60\"/></item>"
            + "<item><BuffId value=\"BUFF_DELAYED_HASTE\"/><Level value=\"1\"/>"
            + "<ConditionFunc value=\"\"/><StartTime value=\"15\"/><Duration value=\"120\"/></item>"
            + "<item><BuffId value=\"BUFF_UNKNOWN_SCRIPT\"/><Level value=\"1\"/>"
            + "<ConditionFunc value=\"CustomLegacyHook\"/><StartTime value=\"0\"/><Duration value=\"60\"/></item>"
            + "</BuffTable>"
            + "</ChaosTowerInfo></Root>");
  }

  private static long asLong(Map<String, Object> map, String key) {
    Object value = map.get(key);
    check(value instanceof Number, "期望数值字段 " + key + "，实际=" + value);
    return ((Number) value).longValue();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asMap(Map<String, Object> map, String key) {
    Object value = map.get(key);
    check(value instanceof Map<?, ?>, "期望对象字段 " + key + "，实际=" + value);
    return (Map<String, Object>) value;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                  // 临时测试目录清理失败不影响测试结果
                }
              });
    } catch (Exception ignored) {
      // 临时测试目录清理失败不影响测试结果
    }
  }
}
