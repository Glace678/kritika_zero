package org.jfzr.expansion.l025;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * 校验 L025 隐藏楼层判定与秘境掉落幂等落盘、按层锁定 Buff 池原版契约/重连恢复/复合键与 0x73D2 (SYNC_CLEAR) 去重守卫。
 */
public final class L025HiddenFloorAndBuffPoolTest {
  private static final long SEC_NANOS = 1_000_000_000L;

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l025-hidden-buff-sync-");
    Path resDir = work.resolve("resources");
    Path dbPath = work.resolve("l025_test.sqlite");
    seedTestXml(resDir);

    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L025TowerBuffPoolStore buffStore = new L025TowerBuffPoolStore();
      L025ChaosHiddenFloorEngine hiddenEngine = new L025ChaosHiddenFloorEngine();
      buffStore.ensureSchema(dao);
      hiddenEngine.ensureSchema(db);

      testBuffCatalogScriptDelayedAndCompositeKey(resDir);
      testBuffPoolPersistenceAndSingleClaim(dao, db, resDir, buffStore);
      testDelayedAndScriptBuffContractEnforcement(dao, resDir, buffStore);
      testActiveRunAndFloorAuthorityValidator(dao, db, resDir, buffStore);
      testReconnectRestoreClaimedBuffs(dao, resDir, buffStore);
      testHiddenFloorTriggerAndIdempotentSettlement(db, hiddenEngine);
      testFloor20SyncClearDeduplicationAndRealFields(hiddenEngine);

      System.out.println("L025_HIDDEN_FLOOR_AND_BUFF_POOL_TEST OK");
    } finally {
      db.close();
      deleteRecursively(work);
    }
  }

  private static void testBuffCatalogScriptDelayedAndCompositeKey(Path resDir) {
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

    // 校验同 BuffId 不同 Level 共存不覆盖且确定性排序
    var multiList = catalog.findByBuffId("BUFF_MULTI_LV");
    check(multiList.size() == 3, "同 BuffId 三个不同 Level 必须共存，实际=" + multiList.size());
    check("1".equals(multiList.get(0).level())
            && "2".equals(multiList.get(1).level())
            && "10".equals(multiList.get(2).level()),
        "同 BuffId 多等级条目必须按等级确定性升序排列");
    var lv1 = catalog.findEntry("BUFF_MULTI_LV", "1");
    var lv2 = catalog.findEntry("BUFF_MULTI_LV", "2");
    var lv10 = catalog.findEntry("BUFF_MULTI_LV", "10");
    check(lv1 != null && Math.abs(lv1.statusDeltas().get("AttackPower") - 100.0) < 1e-6,
        "Level 1 数值必须独立保留为 100");
    check(lv2 != null && Math.abs(lv2.statusDeltas().get("AttackPower") - 200.0) < 1e-6,
        "Level 2 数值必须独立保留为 200");
    check(lv10 != null && Math.abs(lv10.statusDeltas().get("AttackPower") - 1000.0) < 1e-6,
        "Level 10 数值必须独立保留为 1000");
    check(catalog.entries().get("BUFF_MULTI_LV").equals(lv1),
        "按 BuffId 精确查找主条目必须确定性返回最低等级");
    check(catalog.duplicateConflicts().size() == 1
            && "BUFF_MULTI_LV".equals(catalog.duplicateConflicts().get(0).key().buffId())
            && "1".equals(catalog.duplicateConflicts().get(0).key().level()),
        "重复 (BuffId, Level) 必须显式记录到 duplicateConflicts 而不静默覆盖");
  }

  private static void testBuffPoolPersistenceAndSingleClaim(
      P12WaveStateDao dao, Database db, Path resDir, L025TowerBuffPoolStore store) throws Exception {
    L025TowerBuffPoolStore.BuffCatalog catalog = L025TowerBuffPoolStore.loadCatalog(resDir);
    int charId = 10086;
    String runId = "run-l025-buff-01";
    int floor = 5;
    L025TowerBuffPoolStore.ActiveRunFloorValidator validator =
        (cid, rid, fl) -> cid == charId && runId.equals(rid) && fl == floor;

    // 首次抽取并落盘锁定候选池
    var firstDraw = store.drawOrLoadPool(dao, charId, runId, floor, 3, catalog, validator);
    check(!firstDraw.loadedFromPersistence(), "首次抽取应为新生成候选池");
    check(firstDraw.candidateBuffIds().size() == 3, "候选池应锁定 3 个合法 Buff");
    check(firstDraw.claimedBuffId() == null, "首次抽取时尚未选择 Buff");

    // 重发 0x82C2 返回完全相同的候选池
    var resendDraw = store.drawOrLoadPool(dao, charId, runId, floor, 3, catalog, validator);
    check(resendDraw.loadedFromPersistence(), "重发应命中持久化锁定池");
    check(firstDraw.candidateBuffIds().equals(resendDraw.candidateBuffIds()),
        "重发返回的候选池必须与首次完全一致");

    // 模拟断线重连（全新 Store 实例读取同一 SQLite 数据库）
    L025TowerBuffPoolStore reconnectedStore = new L025TowerBuffPoolStore();
    var reconnectDraw =
        reconnectedStore.drawOrLoadPool(dao, charId, runId, floor, 3, catalog, validator);
    check(reconnectDraw.loadedFromPersistence(), "断线重连后必须读取已持久化候选池");
    check(firstDraw.candidateBuffIds().equals(reconnectDraw.candidateBuffIds()),
        "断线重连后候选池顺序与内容必须完全不变");

    // 伪造不在候选池内的 Buff ID 必须拒绝
    CombatModifiers mods = new CombatModifiers();
    var forged = reconnectedStore.claimBuff(
        dao, charId, runId, floor, "BUFF_FORGED_GODMODE", catalog, mods, 1_000L, validator);
    check(!forged.accepted() && "BUFF_NOT_IN_CANDIDATE_POOL".equals(forged.reason()),
        "不在候选池内的伪造 Buff ID 必须被拒绝");

    // 合法选择候选池中的即时静态 Buff
    String selectedId = "BUFF_ATK_INSTANT";
    var claimOk = reconnectedStore.claimBuff(
        dao, charId, runId, floor, selectedId, catalog, mods, 1_000L, validator);
    check(claimOk.accepted() && selectedId.equals(claimOk.claimedBuffId()),
        "合法选择候选 Buff 必须成功并回传真实 Buff ID");
    check(L025TowerBuffPoolStore.EFFECT_APPLIED_IMMEDIATE.equals(claimOk.effectStatus()),
        "即时静态 Buff 必须标记为 APPLIED_IMMEDIATE");
    check(claimOk.buffEntry() != null && !claimOk.buffEntry().statusDeltas().isEmpty(),
        "选定 Buff 必须附带真实属性增量结构");

    // 校验 CombatModifiers 已实际生效
    Map<String, Double> applied = mods.apply(Map.of("AttackPower", 100.0, "CriticalRate", 10.0), 2_000L);
    check(Math.abs(applied.get("AttackPower") - 400.0) < 1e-6,
        "即时静态 Buff 必须写入 CombatModifiers 并生效，实际=" + applied.get("AttackPower"));

    // 同一层二次选择必须严格拒绝
    var secondClaim = reconnectedStore.claimBuff(
        dao, charId, runId, floor, "BUFF_ONHIT_CRIT", catalog, mods, 3_000L, validator);
    check(!secondClaim.accepted() && "ALREADY_CLAIMED".equals(secondClaim.reason()),
        "同一层二次选 Buff 必须返回 ALREADY_CLAIMED 拒绝");
    check(selectedId.equals(secondClaim.claimedBuffId()),
        "拒绝回执应保留已锁定的 claimed_buff_id");

    // 校验 SQLite 表确实持久化了 claimed_buff_id 与 claimed_at
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT claimed_buff_id, claimed_at FROM l025_tower_buff_pool "
                    + "WHERE character_id = ? AND run_id = ? AND floor = ?")) {
      ps.setInt(1, charId);
      ps.setString(2, runId);
      ps.setInt(3, floor);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next() && selectedId.equals(rs.getString(1)) && rs.getLong(2) == 1_000L,
            "l025_tower_buff_pool 必须持久化 claimed_buff_id 与 claimed_at");
      }
    }
  }

  private static void testDelayedAndScriptBuffContractEnforcement(
      P12WaveStateDao dao, Path resDir, L025TowerBuffPoolStore store) {
    L025TowerBuffPoolStore.BuffCatalog catalog = L025TowerBuffPoolStore.loadCatalog(resDir);
    int charId = 10087;
    String runId = "run-l025-contract-01";
    long t0 = 10L * SEC_NANOS;

    // 1. 延迟 Buff：领取当下及 now < startsAtNanos 时静态增量为 0.0
    L025TowerBuffPoolStore.ActiveRunFloorValidator floor5Validator =
        (cid, rid, fl) -> cid == charId && runId.equals(rid) && fl == 5;
    store.drawOrLoadPool(dao, charId, runId, 5, 3, catalog, floor5Validator);
    CombatModifiers delayedMods = new CombatModifiers();
    var delayedClaim = store.claimBuff(
        dao, charId, runId, 5, "BUFF_DELAYED_HASTE", catalog, delayedMods, t0, floor5Validator);
    check(delayedClaim.accepted()
            && L025TowerBuffPoolStore.EFFECT_DEFERRED_DELAYED.equals(delayedClaim.effectStatus())
            && delayedClaim.scheduledActivation() != null,
        "延迟 Buff 领取后必须记录待激活态 DEFERRED_DELAYED");
    long expectedStartsAt = t0 + 15L * SEC_NANOS;
    check(delayedClaim.scheduledActivation().startsAtNanos() == expectedStartsAt,
        "延迟 Buff startsAtNanos 必须等于 nowNanos + delayNanos");

    Map<String, Double> beforeStart = delayedMods.apply(Map.of("AttackPower", 100.0), t0);
    check(Math.abs(beforeStart.get("AttackPower") - 100.0) < 1e-6,
        "延迟 Buff 领取瞬间静态加成必须为 0.0，实际=" + (beforeStart.get("AttackPower") - 100.0));
    check(!L025TowerBuffPoolStore.activateScheduledIfDue(
            delayedClaim.scheduledActivation(), delayedMods, expectedStartsAt - 1L),
        "未到 startsAtNanos 时严禁激活延迟 Buff");
    Map<String, Double> justBeforeStart =
        delayedMods.apply(Map.of("AttackPower", 100.0), expectedStartsAt - 1L);
    check(Math.abs(justBeforeStart.get("AttackPower") - 100.0) < 1e-6,
        "now < startsAt 时刻延迟 Buff 加成必须为 0.0");

    check(L025TowerBuffPoolStore.activateScheduledIfDue(
            delayedClaim.scheduledActivation(), delayedMods, expectedStartsAt),
        "到达 startsAtNanos 后应允许激活延迟 Buff");
    Map<String, Double> afterStart = delayedMods.apply(Map.of("AttackPower", 100.0), expectedStartsAt);
    check(Math.abs(afterStart.get("AttackPower") - 280.0) < 1e-6,
        "到达 startsAtNanos 后延迟 Buff 应提供 +180 AttackPower");
    Map<String, Double> afterExpire =
        delayedMods.apply(Map.of("AttackPower", 100.0), expectedStartsAt + 120L * SEC_NANOS);
    check(Math.abs(afterExpire.get("AttackPower") - 100.0) < 1e-6,
        "延迟 Buff 到期后必须失效，不得拉长持续时间");

    // 2. 无宿主脚本 Buff：严禁写入静态 CombatModifiers
    String scriptRunId = "run-l025-contract-02";
    L025TowerBuffPoolStore.ActiveRunFloorValidator scriptValidator =
        (cid, rid, fl) -> cid == charId && scriptRunId.equals(rid) && fl == 5;
    store.drawOrLoadPool(dao, charId, scriptRunId, 5, 3, catalog, scriptValidator);
    CombatModifiers scriptMods = new CombatModifiers();
    var scriptClaim = store.claimBuff(
        dao, charId, scriptRunId, 5, "BUFF_ONHIT_CRIT", catalog, scriptMods, t0, scriptValidator);
    check(scriptClaim.accepted()
            && L025TowerBuffPoolStore.EFFECT_SKIPPED_SCRIPT_NO_HOST.equals(scriptClaim.effectStatus()),
        "无宿主脚本 Buff 必须标记为 SKIPPED_SCRIPT_NO_HOST");
    Map<String, Double> scriptApplied = scriptMods.apply(Map.of("CriticalRate", 10.0), t0 + SEC_NANOS);
    check(Math.abs(scriptApplied.get("CriticalRate") - 10.0) < 1e-6,
        "无宿主脚本 Buff 静态增量为 0.0，实际=" + (scriptApplied.get("CriticalRate") - 10.0));
  }

  private static void testActiveRunAndFloorAuthorityValidator(
      P12WaveStateDao dao, Database db, Path resDir, L025TowerBuffPoolStore store) throws Exception {
    L025TowerBuffPoolStore.BuffCatalog catalog = L025TowerBuffPoolStore.loadCatalog(resDir);
    int charId = 10088;
    String activeRunId = "run-l025-active-01";
    int currentFloor = 1;
    L025TowerBuffPoolStore.ActiveRunFloorValidator validator =
        (cid, rid, fl) -> cid == charId && activeRunId.equals(rid) && fl == currentFloor;

    // 伪造不存在的 runId 抽取必须被拒绝且不落库
    boolean rejectedForgedRun = false;
    try {
      store.drawOrLoadPool(dao, charId, "run-forged-999", 1, 1, catalog, validator);
    } catch (BusinessRejectionException ex) {
      rejectedForgedRun = "INACTIVE_RUN_OR_FLOOR_MISMATCH".equals(ex.getMessage());
    }
    check(rejectedForgedRun, "跨 runId 抽取必须被 ActiveRunFloorValidator 拒绝");
    check(countRows(db, "l025_tower_buff_pool", charId, "run-forged-999") == 0,
        "被拒绝的跨 runId 抽取不得写入任何脏数据");

    // 越层（floor=5 != currentFloor=1）抽取与领取必须被拒绝
    boolean rejectedOverFloor = false;
    try {
      store.drawOrLoadPool(dao, charId, activeRunId, 5, 1, catalog, validator);
    } catch (BusinessRejectionException ex) {
      rejectedOverFloor = "INACTIVE_RUN_OR_FLOOR_MISMATCH".equals(ex.getMessage());
    }
    check(rejectedOverFloor, "越层抽取必须被 ActiveRunFloorValidator 拒绝");

    CombatModifiers mods = new CombatModifiers();
    var claimRejected = store.claimBuff(
        dao, charId, activeRunId, 5, "BUFF_ATK_INSTANT", catalog, mods, 1_000L, validator);
    check(!claimRejected.accepted() && "INACTIVE_RUN_OR_FLOOR_MISMATCH".equals(claimRejected.reason()),
        "越层领取必须返回 INACTIVE_RUN_OR_FLOOR_MISMATCH 拒绝");
    check(countRows(db, "l025_tower_buff_pool", charId, activeRunId) == 0,
        "越层请求被拒后不得落库");
  }

  private static void testReconnectRestoreClaimedBuffs(
      P12WaveStateDao dao, Path resDir, L025TowerBuffPoolStore store) {
    L025TowerBuffPoolStore.BuffCatalog catalog = L025TowerBuffPoolStore.loadCatalog(resDir);
    int charId = 10089;
    String runId = "run-l025-reconnect-01";
    long claimAt = 10L * SEC_NANOS;

    // 第 1 层领取永久静态攻击祝福 (+300 AttackPower)
    L025TowerBuffPoolStore.ActiveRunFloorValidator f1Val =
        (cid, rid, fl) -> cid == charId && runId.equals(rid) && fl == 1;
    store.drawOrLoadPool(dao, charId, runId, 1, 1, catalog, f1Val);
    check(store.claimBuff(dao, charId, runId, 1, "BUFF_ATK_INSTANT", catalog,
            new CombatModifiers(), claimAt, f1Val).accepted(),
        "第 1 层永久静态 Buff 领取应成功");

    // 第 2 层领取限时静态防御祝福 (60s, +120 Defense)
    L025TowerBuffPoolStore.ActiveRunFloorValidator f2Val =
        (cid, rid, fl) -> cid == charId && runId.equals(rid) && fl == 2;
    store.drawOrLoadPool(dao, charId, runId, 2, 1, catalog, f2Val);
    check(store.claimBuff(dao, charId, runId, 2, "BUFF_TIMED_DEF", catalog,
            new CombatModifiers(), claimAt, f2Val).accepted(),
        "第 2 层限时静态 Buff 领取应成功");

    // 第 3 层领取延迟 Buff (StartTime=15s, Duration=120s, +180 AttackPower)
    L025TowerBuffPoolStore.ActiveRunFloorValidator f3Val =
        (cid, rid, fl) -> cid == charId && runId.equals(rid) && fl == 3;
    store.drawOrLoadPool(dao, charId, runId, 3, 1, catalog, f3Val);
    check(store.claimBuff(dao, charId, runId, 3, "BUFF_DELAYED_HASTE", catalog,
            new CombatModifiers(), claimAt, f3Val).accepted(),
        "第 3 层延迟 Buff 领取应成功");

    // 第 4 层领取白名单脚本 Buff (无宿主，不应写入静态 CombatModifiers)
    L025TowerBuffPoolStore.ActiveRunFloorValidator f4Val =
        (cid, rid, fl) -> cid == charId && runId.equals(rid) && fl == 4;
    store.drawOrLoadPool(dao, charId, runId, 4, 1, catalog, f4Val);
    check(store.claimBuff(dao, charId, runId, 4, "BUFF_ONHIT_CRIT", catalog,
            new CombatModifiers(), claimAt, f4Val).accepted(),
        "第 4 层脚本 Buff 领取记录应成功");

    // 场景 A：断线 10 秒后重连 (t = 20s)
    long reconnectAt20s = 20L * SEC_NANOS;
    CombatModifiers reconnectedModsA = new CombatModifiers();
    var restoreA = store.restoreClaimedBuffs(
        dao, charId, runId, catalog, reconnectedModsA, reconnectAt20s);
    check(restoreA.restoredCount() == 2
            && restoreA.expiredCount() == 0
            && restoreA.skippedScriptCount() == 1
            && restoreA.pendingDelayedBuffs().size() == 1,
        "重连 t=20s 应恢复 2 个静态 Buff、跳过 1 个脚本 Buff、保留 1 个待激活延迟 Buff");
    check(restoreA.pendingDelayedBuffs().get(0).startsAtNanos() == 25L * SEC_NANOS,
        "待激活延迟 Buff 的 startsAtNanos 应精确为 25s");

    Map<String, Double> statsAt20s = reconnectedModsA.apply(
        Map.of("AttackPower", 100.0, "Defense", 50.0, "CriticalRate", 10.0), reconnectAt20s);
    check(Math.abs(statsAt20s.get("AttackPower") - 400.0) < 1e-6,
        "重连 t=20s 仅永久攻击祝福生效 (+300)，未到期延迟 Buff 不得提前生效");
    check(Math.abs(statsAt20s.get("Defense") - 170.0) < 1e-6,
        "重连 t=20s 限时防御祝福应生效 (+120)");
    check(Math.abs(statsAt20s.get("CriticalRate") - 10.0) < 1e-6,
        "重连后无宿主脚本 Buff 不得写入静态属性");

    // 限时防御祝福应精确在 t=70s (10s + 60s) 过期，而非重置完整 60s
    Map<String, Double> statsAt69s = reconnectedModsA.apply(
        Map.of("AttackPower", 100.0, "Defense", 50.0), 69L * SEC_NANOS);
    check(Math.abs(statsAt69s.get("Defense") - 170.0) < 1e-6, "t=69s 限时防御祝福仍应有效");
    Map<String, Double> statsAt70s = reconnectedModsA.apply(
        Map.of("AttackPower", 100.0, "Defense", 50.0), 70L * SEC_NANOS);
    check(Math.abs(statsAt70s.get("Defense") - 50.0) < 1e-6, "t=70s 限时防御祝福必须精确过期");
    check(Math.abs(statsAt70s.get("AttackPower") - 400.0) < 1e-6, "永久攻击祝福仍应持续生效");

    // 重连恢复后再次尝试领取第 1 层仍返回 ALREADY_CLAIMED
    var replayClaim = store.claimBuff(
        dao, charId, runId, 1, "BUFF_ATK_INSTANT", catalog, reconnectedModsA, reconnectAt20s, f1Val);
    check(!replayClaim.accepted() && "ALREADY_CLAIMED".equals(replayClaim.reason()),
        "断线重连恢复后已领楼层仍必须返回 ALREADY_CLAIMED");

    // 场景 B：断线 70 秒后重连 (t = 80s)：限时防御已过期，延迟 Buff 已进入有效期
    long reconnectAt80s = 80L * SEC_NANOS;
    CombatModifiers reconnectedModsB = new CombatModifiers();
    var restoreB = store.restoreClaimedBuffs(
        dao, charId, runId, catalog, reconnectedModsB, reconnectAt80s);
    check(restoreB.restoredCount() == 2
            && restoreB.expiredCount() == 1
            && restoreB.skippedScriptCount() == 1
            && restoreB.pendingDelayedBuffs().isEmpty(),
        "重连 t=80s 应恢复永久攻击+已到期延迟 Buff、记 1 个过期、跳过 1 个脚本 Buff");
    Map<String, Double> statsAt80s = reconnectedModsB.apply(
        Map.of("AttackPower", 100.0, "Defense", 50.0), reconnectAt80s);
    check(Math.abs(statsAt80s.get("AttackPower") - 580.0) < 1e-6,
        "t=80s 永久 (+300) 与延迟生效 (+180) 合计应为 580");
    check(Math.abs(statsAt80s.get("Defense") - 50.0) < 1e-6,
        "t=80s 已过期的限时防御祝福不得被恢复");
  }

  private static void testHiddenFloorTriggerAndIdempotentSettlement(
      Database db, L025ChaosHiddenFloorEngine engine) throws Exception {
    var planSummary =
        new L025ChaosHiddenFloorEngine.PlanSummary(
            60, Set.of(1, 2, 3), Set.of("R1", "HIDDEN_BOSS_REWARD"), "HIDDEN_BOSS_REWARD");

    // 未满足隐藏触发条件（死亡过多、超时）
    var normalCtx = new L025ChaosHiddenFloorEngine.RunContext(
        "run-normal-20", 2, 20, 480L, 3, 1, false);
    var normalDecision = engine.evaluate(normalCtx, planSummary);
    check(!normalDecision.hiddenTriggered(), "死亡过多且超时不应触发隐藏楼层");
    check(normalDecision.bossType() == L025ChaosHiddenFloorEngine.BOSS_TYPE_FINAL_OVERLORD,
        "普通第 20 层应输出真实 BossType 而非 0");
    check(normalDecision.affixLevel() > 0, "词缀等级应为真实非零值");

    // 满足速通无伤条件 -> 确定性触发隐藏楼层与秘境 Boss 彩蛋房
    var hiddenCtx = new L025ChaosHiddenFloorEngine.RunContext(
        "run-hidden-20-fast", 3, 20, 185L, 0, 4, false);
    var decision1 = engine.evaluate(hiddenCtx, planSummary);
    var decision2 = engine.evaluate(hiddenCtx, planSummary);
    check(decision1.hiddenTriggered(), "满足速通条件必须触发隐藏楼层");
    check(decision1.equals(decision2), "同一上下文多次判定必须完全确定一致");
    check(decision1.targetFloor() == L025ChaosHiddenFloorEngine.HIDDEN_FLOOR_NUMBER,
        "隐藏楼层目标层应为第 21 层");
    check(decision1.bossType() >= L025ChaosHiddenFloorEngine.BOSS_TYPE_SECRET_ABYSS_LORD,
        "隐藏秘境必须输出真实秘境 BossType");
    check(decision1.specialType() == L025ChaosHiddenFloorEngine.SPECIAL_TYPE_HIDDEN_BOSS_ROOM,
        "隐藏秘境 SpecialType 必须为 HIDDEN_BOSS_ROOM");
    check("HIDDEN_BOSS_REWARD".equals(decision1.hiddenRewardId()),
        "隐藏秘境必须绑定配置的隐藏房掉落表 ID");

    // 秘境 Boss 掉落首次原子落盘
    int charId = 20001;
    List<L025ChaosHiddenFloorEngine.RewardGrant> grants =
        List.of(
            new L025ChaosHiddenFloorEngine.RewardGrant("SecretBossCore", 2),
            new L025ChaosHiddenFloorEngine.RewardGrant("ChaosCrystal", 5));
    var firstSettle =
        engine.settleHiddenBossReward(db, charId, hiddenCtx.runId(), decision1, 3, grants);
    check(firstSettle.newlyClaimed() && !firstSettle.alreadyClaimed(),
        "首次秘境掉落结算应返回 newlyClaimed=true");

    // 同一 run_id 重复结算必须幂等返回 alreadyClaimed，不能重复插入
    var replaySettle =
        engine.settleHiddenBossReward(db, charId, hiddenCtx.runId(), decision1, 3, grants);
    check(!replaySettle.newlyClaimed() && replaySettle.alreadyClaimed(),
        "重复结算同一 run_id 必须幂等返回 alreadyClaimed=true");
    check(countRows(db, "l025_hidden_floor_settlement", charId, hiddenCtx.runId()) == 1,
        "l025_hidden_floor_settlement 同一 (character_id, run_id) 只能有 1 条记录");
  }

  private static void testFloor20SyncClearDeduplicationAndRealFields(
      L025ChaosHiddenFloorEngine engine) {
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

      var planSummary =
          new L025ChaosHiddenFloorEngine.PlanSummary(
              60, Set.of(1, 2, 3), Set.of("HIDDEN_BOSS_REWARD"), "HIDDEN_BOSS_REWARD");
      var decision =
          engine.evaluate(
              new L025ChaosHiddenFloorEngine.RunContext("run-f20-dedup", 3, 20, 160L, 0, 2, false),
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
            + "<item><Id value=\"BUFF_TIMED_DEF\"/><StateId value=\"Buff_SetStatusDelta\"/>"
            + "<StatusDeltaInfoId value=\"\"/><Levels><item><Level value=\"1\"/><Params>"
            + "<item><key value=\"StatusId\"/><value value=\"Defense\"/></item>"
            + "<item><key value=\"StatusDeltaValue\"/><value value=\"120\"/></item>"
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
            + "<item><Id value=\"BUFF_MULTI_LV\"/><StateId value=\"Buff_SetStatusDelta\"/>"
            + "<StatusDeltaInfoId value=\"\"/><Levels>"
            + "<item><Level value=\"1\"/><Params>"
            + "<item><key value=\"StatusId\"/><value value=\"AttackPower\"/></item>"
            + "<item><key value=\"StatusDeltaValue\"/><value value=\"100\"/></item>"
            + "</Params></item>"
            + "<item><Level value=\"2\"/><Params>"
            + "<item><key value=\"StatusId\"/><value value=\"AttackPower\"/></item>"
            + "<item><key value=\"StatusDeltaValue\"/><value value=\"200\"/></item>"
            + "</Params></item>"
            + "<item><Level value=\"10\"/><Params>"
            + "<item><key value=\"StatusId\"/><value value=\"AttackPower\"/></item>"
            + "<item><key value=\"StatusDeltaValue\"/><value value=\"1000\"/></item>"
            + "</Params></item>"
            + "</Levels></item>"
            + "</StageBuff></Root>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<Root><StatusDeltaInfo/></Root>");
    Files.writeString(
        dbDir.resolve("ChaosTowerInfo_CN.xml"),
        "<Root><ChaosTowerInfo>"
            + "<StageId value=\"" + ChaosTower.ID + "\"/><Enable value=\"true\"/><NpcLevel value=\"60\"/>"
            + "<SelectBuffListOnFloor>"
            + "<item><key value=\"1\"/><value><item value=\"BUFF_ATK_INSTANT\"/></value></item>"
            + "<item><key value=\"2\"/><value><item value=\"BUFF_TIMED_DEF\"/></value></item>"
            + "<item><key value=\"3\"/><value><item value=\"BUFF_DELAYED_HASTE\"/></value></item>"
            + "<item><key value=\"4\"/><value><item value=\"BUFF_ONHIT_CRIT\"/></value></item>"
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
            + "<item><BuffId value=\"BUFF_TIMED_DEF\"/><Level value=\"1\"/>"
            + "<ConditionFunc value=\"\"/><StartTime value=\"0\"/><Duration value=\"60\"/></item>"
            + "<item><BuffId value=\"BUFF_ONHIT_CRIT\"/><Level value=\"1\"/>"
            + "<ConditionFunc value=\"OnHit\"/><StartTime value=\"0\"/><Duration value=\"60\"/></item>"
            + "<item><BuffId value=\"BUFF_DELAYED_HASTE\"/><Level value=\"1\"/>"
            + "<ConditionFunc value=\"\"/><StartTime value=\"15\"/><Duration value=\"120\"/></item>"
            + "<item><BuffId value=\"BUFF_UNKNOWN_SCRIPT\"/><Level value=\"1\"/>"
            + "<ConditionFunc value=\"CustomLegacyHook\"/><StartTime value=\"0\"/><Duration value=\"60\"/></item>"
            + "<item><BuffId value=\"BUFF_MULTI_LV\"/><Level value=\"10\"/>"
            + "<ConditionFunc value=\"\"/><StartTime value=\"0\"/><Duration value=\"-1\"/></item>"
            + "<item><BuffId value=\"BUFF_MULTI_LV\"/><Level value=\"2\"/>"
            + "<ConditionFunc value=\"\"/><StartTime value=\"0\"/><Duration value=\"-1\"/></item>"
            + "<item><BuffId value=\"BUFF_MULTI_LV\"/><Level value=\"1\"/>"
            + "<ConditionFunc value=\"\"/><StartTime value=\"0\"/><Duration value=\"-1\"/></item>"
            + "<item><BuffId value=\"BUFF_MULTI_LV\"/><Level value=\"1\"/>"
            + "<ConditionFunc value=\"\"/><StartTime value=\"0\"/><Duration value=\"30\"/></item>"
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
