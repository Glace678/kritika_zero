/* 【模块职责】基于 SpecialTimeAttackCatalog 驱动 7 类条件状态机、0x15A9 领奖、0xE2DB 权威过期与 5 级轮转闭环。
 * 【上游入口与下游输出】接收 0x15A9/0xE2DB 及游戏事件；读写 L024SpecialTimeAttackStore、RewardInventory、BuffGate 并推 0x2EB7。
 * 【线程模型与不变量】所有状态推进、CAS 领奖、发奖、词缀与后继建行均在 runAtomic(true) 单事务内完成，0x2EB7 于提交后锁外推送。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁引入在线时长免条件领奖捷径；变更后运行 L024SpecialTimeAttackTest 全量回归。
 */

package org.jfzr.expansion.l024;

import static org.jfzr.expansion.l024.L024TimeAttackRuleRotator.appendVisited;
import static org.jfzr.expansion.l024.L024TimeAttackRuleRotator.buildActiveRecord;
import static org.jfzr.expansion.l024.L024TimeAttackRuleRotator.businessDayCst;
import static org.jfzr.expansion.l024.L024TimeAttackRuleRotator.encodeChange;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.IntUnaryOperator;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.expansion.l024.L024ExplorationBuffGate.AppliedBuff;
import org.jfzr.expansion.l024.L024SpecialTimeAttackConditionEvaluator.EvaluationResult;
import org.jfzr.expansion.l024.L024SpecialTimeAttackConditionEvaluator.MissionEvent;
import org.jfzr.expansion.l024.L024SpecialTimeAttackStore.MissionRecord;
import org.jfzr.expansion.l024.L024SpecialTimeAttackStore.Status;
import org.jfzr.expansion.l024.L024SpecialTimeAttackStore.TimeAttackRow;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;
import org.jfzr.world.stage.SpecialTimeAttackCatalog;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Award;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Rule;

/** Zero-trust special time-attack rule engine and {@code 0x15A9 -> 0x2B70 / 0x2EB7} lifecycle service. */
public final class L024SpecialTimeAttackService {
  public static final int OP_REQUEST_SPECIAL_TIME_ATTACK_REWARD =
      P12EventSessionService.OP_PREVENT_LEAVING_REWARD; // 0x15A9
  public static final int OP_EXPIRE_SPECIAL_TIME_ATTACK =
      P12EventSessionService.OP_PREVENT_LEAVING_EXPIRE; // 0xE2DB
  public static final int S2C_SPECIAL_TIME_ATTACK_REWARD_RESULT = 0x2B70;

  public static final int RESULT_OK = 0;
  public static final int RESULT_NOT_FOUND = 1;
  public static final int RESULT_ALREADY_CLAIMED = 2;
  public static final int RESULT_EXPIRED = 3;
  public static final int RESULT_NOT_COMPLETE = 4;
  public static final int RESULT_REWARD_FAILED = 5;

  private static final BiConsumer<Integer, Packet> NOOP_PUSHER = (characterId, packet) -> {};
  private static final IntUnaryOperator NOOP_LEVEL_LOOKUP = characterId -> 0;

  /** Structured result of one {@code 0x15A9} claim attempt, including exact {@code 0x2B70} packet. */
  public record ClaimOutcome(
      int resultCode,
      Packet replyPacket,
      List<P12StockSaveBridge.InventorySlotSync> syncedSlots,
      List<AppliedBuff> appliedBuffs,
      String reason) {
    public boolean succeeded() {
      return resultCode == RESULT_OK;
    }
  }

  private record TxClaimResult(
      int resultCode,
      List<P12StockSaveBridge.InventorySlotSync> syncedSlots,
      List<AppliedBuff> appliedBuffs,
      String reason,
      List<Packet> pushPackets) {}

  private record TxExpireResult(boolean changed, List<Packet> pushPackets) {}

  private final Map<String, Rule> rules;
  private final L024ExplorationBuffGate buffGate;
  private final L024TimeAttackRuleRotator rotator;
  private final BiConsumer<Integer, Packet> packetPusher;
  private final IntUnaryOperator roleLevelLookup;

  public L024SpecialTimeAttackService(SpecialTimeAttackCatalog catalog) {
    this(catalog == null ? Map.of() : catalog.rules(), null, null, null);
  }

  public L024SpecialTimeAttackService(
      SpecialTimeAttackCatalog catalog, L024ExplorationBuffGate buffGate) {
    this(catalog == null ? Map.of() : catalog.rules(), buffGate, null, null);
  }

  public L024SpecialTimeAttackService(
      SpecialTimeAttackCatalog catalog,
      L024ExplorationBuffGate buffGate,
      BiConsumer<Integer, Packet> packetPusher,
      IntUnaryOperator roleLevelLookup) {
    this(catalog == null ? Map.of() : catalog.rules(), buffGate, packetPusher, roleLevelLookup);
  }

  public L024SpecialTimeAttackService(Map<String, Rule> rules, L024ExplorationBuffGate buffGate) {
    this(rules, buffGate, null, null);
  }

  public L024SpecialTimeAttackService(
      Map<String, Rule> rules,
      L024ExplorationBuffGate buffGate,
      BiConsumer<Integer, Packet> packetPusher,
      IntUnaryOperator roleLevelLookup) {
    if (rules == null || rules.isEmpty()) {
      throw new IllegalArgumentException("SpecialTimeAttack rules are required");
    }
    this.rules = Collections.unmodifiableMap(new LinkedHashMap<>(rules));
    this.buffGate = buffGate != null ? buffGate : L024ExplorationBuffGate.fromRules(this.rules);
    this.rotator = new L024TimeAttackRuleRotator(this.rules);
    this.packetPusher = packetPusher != null ? packetPusher : NOOP_PUSHER;
    this.roleLevelLookup = roleLevelLookup != null ? roleLevelLookup : NOOP_LEVEL_LOOKUP;
  }

  public L024ExplorationBuffGate buffGate() {
    return buffGate;
  }

  /** Activates a catalog mission for a character after verifying level eligibility. */
  public TimeAttackRow activateMission(
      P12WaveStateDao stateDao, int characterId, int roleLevel, String timeAttackId, long nowMs) {
    SocialBody.require(
        characterId > 0 && timeAttackId != null && !timeAttackId.isBlank(),
        "invalid mission activation args");
    Rule rule = requireRule(timeAttackId);
    SocialBody.require(rule.condition().eligible(roleLevel), "role level not eligible for rule");
    L024SpecialTimeAttackStore.ensureSchemaCommitted(stateDao);
    long endTimeMs = Math.addExact(nowMs, TimeUnit.HOURS.toMillis(rule.condition().hours()));
    return stateDao.runAtomic(
        true, connection -> activateInTx(connection, characterId, rule, nowMs, endTimeMs));
  }

  /** Evaluates a server-authoritative gameplay event and advances or completes the mission row. */
  public TimeAttackRow recordMissionEvent(
      P12WaveStateDao stateDao, int characterId, String timeAttackId, MissionEvent event) {
    SocialBody.require(
        characterId > 0 && timeAttackId != null && event != null, "invalid mission event args");
    Rule rule = requireRule(timeAttackId);
    L024SpecialTimeAttackStore.ensureSchemaCommitted(stateDao);
    return stateDao.runAtomic(true, connection -> recordEventInTx(connection, characterId, rule, event));
  }

  /** Loads the current persisted state for a specific mission row. */
  public TimeAttackRow loadRow(P12WaveStateDao stateDao, int characterId, String timeAttackId) {
    L024SpecialTimeAttackStore.ensureSchemaCommitted(stateDao);
    return stateDao.runRead(
        connection -> L024SpecialTimeAttackStore.selectRow(connection, characterId, timeAttackId));
  }

  /** Drop-in Wave 5 handler compatible with {@link P12EventSessionService#handleWave5}. */
  public void handle(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    handle(stateDao, characterId, clientSession, packet, overrides, System.currentTimeMillis());
  }

  /** Clock-injectable Wave 5 handler for deterministic testing. */
  public void handle(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides,
      long nowMs) {
    SocialBody.require(characterId > 0 && packet != null, "invalid special time attack actor");
    new SocialBody(packet).done();
    int opcode = packet.opcode();
    if (opcode == OP_REQUEST_SPECIAL_TIME_ATTACK_REWARD) {
      ClaimOutcome outcome = claimLatestReward(stateDao, characterId, nowMs);
      applyOverrides(outcome, overrides);
      return;
    }
    if (opcode == OP_EXPIRE_SPECIAL_TIME_ATTACK) {
      expireLatestMission(stateDao, characterId, nowMs);
      return;
    }
    throw new BusinessRejectionException(
        "unregistered special time attack opcode: 0x" + Integer.toHexString(opcode));
  }

  /** Claims reward for the character's latest active/completed mission and returns 0x2B70 packet. */
  public ClaimOutcome claimLatestReward(P12WaveStateDao stateDao, int characterId, long nowMs) {
    return claimReward(stateDao, characterId, null, nowMs);
  }

  /** Executes zero-trust {@code 0x15A9} reward claim and post-commit {@code 0x2EB7} push. */
  public ClaimOutcome claimReward(
      P12WaveStateDao stateDao, int characterId, String explicitTimeAttackId, long nowMs) {
    SocialBody.require(characterId > 0, "invalid characterId");
    L024SpecialTimeAttackStore.ensureSchemaCommitted(stateDao);
    try {
      TxClaimResult txResult =
          stateDao.runAtomic(
              true,
              connection -> claimRewardInTx(connection, characterId, explicitTimeAttackId, nowMs));
      if (txResult.resultCode() == RESULT_OK) {
        pushAll(characterId, txResult.pushPackets());
      }
      return toClaimOutcome(txResult);
    } catch (BusinessRejectionException rejected) {
      return toClaimOutcome(
          new TxClaimResult(
              RESULT_REWARD_FAILED, List.of(), List.of(), rejected.getMessage(), List.of()));
    }
  }

  /** Expires the character's latest unrewarded mission (0xE2DB) only when clock proves expiry/reset. */
  public boolean expireLatestMission(P12WaveStateDao stateDao, int characterId, long nowMs) {
    SocialBody.require(characterId > 0, "invalid characterId");
    L024SpecialTimeAttackStore.ensureSchemaCommitted(stateDao);
    TxExpireResult txResult =
        stateDao.runAtomic(true, connection -> expireLatestInTx(connection, characterId, nowMs));
    if (txResult.changed()) {
      pushAll(characterId, txResult.pushPackets());
    }
    return txResult.changed();
  }

  private TimeAttackRow activateInTx(
      Connection connection, int characterId, Rule rule, long nowMs, long endTimeMs)
      throws SQLException {
    String today = businessDayCst(nowMs);
    TimeAttackRow existing = L024SpecialTimeAttackStore.selectRow(connection, characterId, rule.id());
    if (existing != null && today.equals(existing.businessDayCst())) {
      throw new BusinessRejectionException("time attack mission already initialized: " + rule.id());
    }
    if (existing != null) {
      MissionRecord reset = buildActiveRecord(characterId, today, rule, nowMs, 1, List.of(rule.id()));
      L024SpecialTimeAttackStore.upsertMission(connection, reset);
      return L024SpecialTimeAttackStore.selectRow(connection, characterId, rule.id());
    }
    return L024SpecialTimeAttackStore.insertMission(
        connection, characterId, today, rule.id(), nowMs, endTimeMs, 1, List.of(rule.id()));
  }

  private TimeAttackRow recordEventInTx(
      Connection connection, int characterId, Rule rule, MissionEvent event) throws SQLException {
    TimeAttackRow row = L024SpecialTimeAttackStore.selectRow(connection, characterId, rule.id());
    if (row == null || row.isReward() || row.isExpired() || row.isComplete()) {
      return row;
    }
    if (event.eventTimeMs() >= row.endTimeMs()) {
      L024SpecialTimeAttackStore.markExpiredCas(connection, characterId, rule.id(), row.version());
      return L024SpecialTimeAttackStore.selectRow(connection, characterId, rule.id());
    }
    EvaluationResult eval =
        L024SpecialTimeAttackConditionEvaluator.evaluate(
            rule, row.spentFatigue(), row.startedTimeMs(), row.endTimeMs(), event);
    if (!eval.matched()) {
      return row;
    }
    long completedAt = eval.completed() ? event.eventTimeMs() : 0L;
    L024SpecialTimeAttackStore.updateProgressCas(
        connection, characterId, rule.id(), eval.nextSpentFatigue(), eval.completed(), completedAt, row.version());
    return L024SpecialTimeAttackStore.selectRow(connection, characterId, rule.id());
  }

  private TxClaimResult claimRewardInTx(
      Connection connection, int characterId, String explicitTimeAttackId, long nowMs)
      throws SQLException {
    TimeAttackRow row = selectTargetRow(connection, characterId, explicitTimeAttackId);
    TxClaimResult validation = validateClaimRow(connection, characterId, row, nowMs);
    if (validation != null) {
      return validation;
    }
    Rule rule = rules.get(row.timeAttackId());
    boolean claimed =
        L024SpecialTimeAttackStore.markRewardClaimedCas(
            connection, characterId, row.timeAttackId(), nowMs, row.version());
    if (!claimed) {
      return claimReject(RESULT_ALREADY_CLAIMED, "claim race rejected");
    }
    List<P12StockSaveBridge.InventorySlotSync> syncedSlots =
        grantRuleItemsInTx(connection, characterId, rule.items());
    List<AppliedBuff> appliedBuffs =
        buffGate.applyAwardsInTx(connection, characterId, rule.id(), rule.buffs(), nowMs);
    List<Packet> pushes = rotateAfterRewardInTx(connection, row, nowMs);
    return new TxClaimResult(RESULT_OK, syncedSlots, appliedBuffs, "", pushes);
  }

  private TxClaimResult validateClaimRow(
      Connection connection, int characterId, TimeAttackRow row, long nowMs) throws SQLException {
    if (row == null) {
      return claimReject(RESULT_NOT_FOUND, "mission not found");
    }
    if (row.isReward()) {
      return claimReject(RESULT_ALREADY_CLAIMED, "already rewarded");
    }
    String today = businessDayCst(nowMs);
    boolean crossDay = !row.businessDayCst().isEmpty() && !today.equals(row.businessDayCst());
    if (row.isExpired() || nowMs >= row.endTimeMs() || crossDay) {
      if (!row.isExpired()) {
        L024SpecialTimeAttackStore.markExpiredCas(connection, characterId, row.timeAttackId(), row.version());
      }
      return claimReject(RESULT_EXPIRED, "mission expired");
    }
    if (!row.isComplete()) {
      return claimReject(RESULT_NOT_COMPLETE, "mission not complete");
    }
    if (!rules.containsKey(row.timeAttackId())) {
      return claimReject(RESULT_NOT_FOUND, "rule not in catalog");
    }
    return null;
  }

  private List<Packet> rotateAfterRewardInTx(Connection connection, TimeAttackRow row, long nowMs)
      throws SQLException {
    String today = businessDayCst(nowMs);
    String day = row.businessDayCst().isEmpty() ? today : row.businessDayCst();
    long completedAt = row.completedTimeMs() > 0L ? row.completedTimeMs() : nowMs;
    List<String> visited = row.visitedRuleIds().isEmpty() ? List.of(row.timeAttackId()) : row.visitedRuleIds();
    MissionRecord rewarded =
        new MissionRecord(
            row.characterId(), day, row.timeAttackId(), row.spentFatigue(), true, true,
            Status.REWARDED, row.startedTimeMs(), row.endTimeMs(), completedAt, row.tierDepth(), visited);
    List<Packet> pushes = new ArrayList<>(2);
    pushes.add(encodeChange(rewarded, L024SpecialTimeAttackCodec.CHANGE_REWARD));
    if (!today.equals(day)) {
      return pushes;
    }
    Rule nextRule = rotator.findEligibleSuccessor(rewarded, roleLevelLookup.applyAsInt(row.characterId()));
    if (nextRule == null) {
      return pushes;
    }
    List<String> nextVisited = appendVisited(visited, nextRule.id());
    MissionRecord next =
        buildActiveRecord(row.characterId(), today, nextRule, nowMs, row.tierDepth() + 1, nextVisited);
    L024SpecialTimeAttackStore.upsertMission(connection, next);
    pushes.add(encodeChange(next, L024SpecialTimeAttackCodec.CHANGE_START));
    return pushes;
  }

  private TxExpireResult expireLatestInTx(Connection connection, int characterId, long nowMs)
      throws SQLException {
    TimeAttackRow row = L024SpecialTimeAttackStore.selectLatestForCharacter(connection, characterId);
    if (row == null) {
      return new TxExpireResult(false, List.of());
    }
    String today = businessDayCst(nowMs);
    if (!row.businessDayCst().isEmpty() && !today.equals(row.businessDayCst())) {
      return dailyResetInTx(connection, characterId, row, today, nowMs);
    }
    if (row.isReward() || row.isExpired() || row.status() == Status.IDLE) {
      return new TxExpireResult(false, List.of());
    }
    if (row.endTimeMs() > 0L && nowMs < row.endTimeMs()) {
      return new TxExpireResult(false, List.of());
    }
    if (!L024SpecialTimeAttackStore.markExpiredCas(
        connection, characterId, row.timeAttackId(), row.version())) {
      return new TxExpireResult(false, List.of());
    }
    return rotateAfterExpireInTx(connection, row, today, nowMs);
  }

  private TxExpireResult dailyResetInTx(
      Connection connection, int characterId, TimeAttackRow row, String today, long nowMs)
      throws SQLException {
    if (!row.isReward() && !row.isExpired()) {
      L024SpecialTimeAttackStore.markExpiredCas(connection, characterId, row.timeAttackId(), row.version());
    }
    Rule firstRoot = rotator.findEligibleRoot(roleLevelLookup.applyAsInt(characterId));
    MissionRecord resetRecord =
        firstRoot == null
            ? new MissionRecord(characterId, today, "", 0, false, false, Status.IDLE, nowMs, 0L, 0L, 0, List.of())
            : buildActiveRecord(characterId, today, firstRoot, nowMs, 1, List.of(firstRoot.id()));
    L024SpecialTimeAttackStore.upsertMission(connection, resetRecord);
    return new TxExpireResult(
        true, List.of(encodeChange(resetRecord, L024SpecialTimeAttackCodec.CHANGE_DAILY_RESET)));
  }

  private TxExpireResult rotateAfterExpireInTx(
      Connection connection, TimeAttackRow row, String today, long nowMs) throws SQLException {
    List<String> visited = row.visitedRuleIds().isEmpty() ? List.of(row.timeAttackId()) : row.visitedRuleIds();
    MissionRecord expired =
        new MissionRecord(
            row.characterId(), today, row.timeAttackId(), row.spentFatigue(), row.isComplete(), false,
            Status.EXPIRED, row.startedTimeMs(), row.endTimeMs(), row.completedTimeMs(), row.tierDepth(), visited);
    List<Packet> pushes = new ArrayList<>(2);
    pushes.add(encodeChange(expired, L024SpecialTimeAttackCodec.CHANGE_EXPIRE));
    Rule nextRule = rotator.findEligibleSuccessor(expired, roleLevelLookup.applyAsInt(row.characterId()));
    if (nextRule != null) {
      MissionRecord next =
          buildActiveRecord(
              row.characterId(), today, nextRule, nowMs, row.tierDepth() + 1, appendVisited(visited, nextRule.id()));
      L024SpecialTimeAttackStore.upsertMission(connection, next);
      pushes.add(encodeChange(next, L024SpecialTimeAttackCodec.CHANGE_START));
    }
    return new TxExpireResult(true, pushes);
  }

  private static TimeAttackRow selectTargetRow(
      Connection connection, int characterId, String explicitTimeAttackId) throws SQLException {
    if (explicitTimeAttackId != null && !explicitTimeAttackId.isBlank()) {
      return L024SpecialTimeAttackStore.selectRow(connection, characterId, explicitTimeAttackId);
    }
    return L024SpecialTimeAttackStore.selectLatestForCharacter(connection, characterId);
  }

  private static List<P12StockSaveBridge.InventorySlotSync> grantRuleItemsInTx(
      Connection connection, int characterId, List<Award> items) throws SQLException {
    if (items == null || items.isEmpty()) {
      return List.of();
    }
    List<P12StockSaveBridge.InventorySlotSync> synced = new ArrayList<>();
    for (Award item : items) {
      if (!L024SpecialTimeAttackStore.canGrantStockItem(connection, item.id())) {
        throw new BusinessRejectionException("item not grantable in stock catalog: " + item.id());
      }
      synced.addAll(deliverStockItem(connection, characterId, item));
    }
    return List.copyOf(synced);
  }

  private static List<P12StockSaveBridge.InventorySlotSync> deliverStockItem(
      Connection connection, int characterId, Award item) throws SQLException {
    try {
      List<FeatureDb.InventoryChange> changes =
          RewardInventory.give(connection, characterId, item.id(), item.count());
      List<P12StockSaveBridge.InventorySlotSync> slots = new ArrayList<>(changes.size());
      for (FeatureDb.InventoryChange change : changes) {
        slots.add(
            new P12StockSaveBridge.InventorySlotSync(
                change.item().tab(), change.item().slot(), change.added()));
      }
      return slots;
    } catch (RewardInventory.Full full) {
      throw new BusinessRejectionException("inventory full for special time attack reward");
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception failure) {
      throw new BusinessRejectionException(
          "special time attack item grant failed: " + failure.getMessage());
    }
  }

  private void pushAll(int characterId, List<Packet> packets) {
    for (Packet packet : packets) {
      packetPusher.accept(characterId, packet);
    }
  }

  private static TxClaimResult claimReject(int code, String reason) {
    return new TxClaimResult(code, List.of(), List.of(), reason, List.of());
  }

  private static ClaimOutcome toClaimOutcome(TxClaimResult txResult) {
    Packet reply =
        P12BinaryWireCodec.encodeS2c(
            S2C_SPECIAL_TIME_ATTACK_REWARD_RESULT, Map.of("Result", txResult.resultCode()));
    return new ClaimOutcome(
        txResult.resultCode(), reply, txResult.syncedSlots(), txResult.appliedBuffs(), txResult.reason());
  }

  private static void applyOverrides(ClaimOutcome outcome, Map<String, Object> overrides) {
    if (overrides == null) {
      return;
    }
    overrides.put("Result", outcome.resultCode());
    if (!outcome.syncedSlots().isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, outcome.syncedSlots());
    }
  }

  private Rule requireRule(String timeAttackId) {
    Rule rule = rules.get(timeAttackId);
    if (rule == null) {
      throw new BusinessRejectionException("unregistered special time attack rule: " + timeAttackId);
    }
    return rule;
  }
}
