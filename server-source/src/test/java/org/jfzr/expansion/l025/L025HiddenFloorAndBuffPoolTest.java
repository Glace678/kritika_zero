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
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * 校验 L025 隐藏楼层判定与秘境掉落幂等落盘、按层锁定 Buff 池与 0x73D2 (SYNC_CLEAR) 去重守卫。
 */
public final class L025HiddenFloorAndBuffPoolTest {
  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l025-hidden-buff-sync-");
    Path resDir = work.resolve("resources");
    Path dbPath = work.resolve("l025_test.sqlite");
    seedTestXml(resDir);

    Database db = new Database(dbPath.toString());
    try {
      L025TowerBuffPoolStore buffStore = new L025TowerBuffPoolStore();
      L025ChaosHiddenFloorEngine hiddenEngine = new L025ChaosHiddenFloorEngine();
      buffStore.ensureSchema(db);
      hiddenEngine.ensureSchema(db);

      testBuffCatalogScriptAndDelayedMapping(resDir);
      testBuffPoolPersistenceAndSingleClaim(db, resDir, buffStore);
      testHiddenFloorTriggerAndIdempotentSettlement(db, hiddenEngine);
      testFloor20SyncClearDeduplicationAndRealFields(hiddenEngine);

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
      var enterCtx =
          new L025SyncChaosTowerGuard.SyncContext(
              "run-f20-dedup",
              L025SyncChaosTowerGuard.ChangeType.SYNC_ENTER,
              202604,
              decision.bossType(),
              3,
              20,
              120L,
              100,
              4,
              0L,
              onlinePlayers);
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

      // 未进层直接清场必须被状态机拦截
      var prematureClear = guard.emitIfAllowed(leader, syncCtx);
      check(!prematureClear.emitted() && "OUT_OF_ORDER_REJECTED".equals(prematureClear.status()),
          "未先发 SYNC_ENTER 直接发第 20 层 SYNC_CLEAR 必须返回 OUT_OF_ORDER_REJECTED");

      // 先正常进第 20 层
      var enterEmit = guard.emitIfAllowed(leader, enterCtx);
      check(enterEmit.emitted() && "EMITTED".equals(enterEmit.status()),
          "第 20 层 SYNC_ENTER 必须先成功发出");

      // 模拟 StageTowerSession.checkTowerClear 发送第 1 次 SYNC_CLEAR
      var emit1 = guard.emitIfAllowed(leader, syncCtx);
      // 模拟 ChaosTower.prepareSettlement 发送第 2 次 SYNC_CLEAR
      var emit2 = guard.emitIfAllowed(leader, syncCtx);

      check(emit1.emitted() && "EMITTED".equals(emit1.status()), "第 1 次第 20 层 SYNC_CLEAR 必须发出");
      check(!emit2.emitted() && "DUPLICATE_SUPPRESSED".equals(emit2.status()),
          "第 2 次第 20 层 SYNC_CLEAR 必须被去重拦截");
      check(emit1.context().players().size() == 2, "同步上下文必须保留真实在线队伍列表");

      List<byte[]> frames = drainSyncBodies(leaderChannel);
      check(frames.size() == 2, "第 20 层进层与清场线上严格只能发出 2 帧 0x73D2，实际=" + frames.size());

      NativeWireCodec.Decoded enterDecoded =
          NativeStructuredCodec.decode(ChaosTower.OP_SYNC_CHAOS_TOWER, frames.get(0));
      check(asLong(enterDecoded.values(), "ChangeType") == ChaosTower.SYNC_ENTER,
          "第 1 帧 ChangeType 必须为 SYNC_ENTER");

      NativeWireCodec.Decoded decoded =
          NativeStructuredCodec.decode(ChaosTower.OP_SYNC_CHAOS_TOWER, frames.get(1));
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
