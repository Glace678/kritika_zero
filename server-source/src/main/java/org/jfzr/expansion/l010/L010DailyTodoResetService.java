// 【模块职责】实现 L010 每日待办原子扣费重抽、0xD3DA 双向通道领奖与 0x0E58 状态推送。
// 【上游入口与下游输出】承接 0x4719/0xD3DA 及强化/副本事件，经 L010DailyTodoStore 落库并推送 0x8671/0x0069/0x0E58。
// 【线程模型与不变量】所有写路径使用单次 businessDay 采样与 WriteTxn.withFiveSecondWait；扣费前置且不删已领回执与证据。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改状态机或通道校验后运行 L010DailyTodoWorkflowTest 验证并发与回滚。

package org.jfzr.expansion.l010;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.DailyMissionRules;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.feature.GoldSender;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.DailyMissionWire;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Atomic daily-todo reset, strict 0xD3DA lane claim, and unified 0x0E58 state push service. */
public final class L010DailyTodoResetService {
  private static final Logger LOG = LoggerFactory.getLogger(L010DailyTodoResetService.class);
  private static final int ITEM_ACQUIRED_OPCODE = 60812;

  public enum PaymentMode {
    AUTO,
    TICKET_ONLY,
    GOLD_ONLY
  }

  public enum PaymentUsed {
    NONE,
    TICKET,
    GOLD
  }

  public enum RejectReason {
    NONE,
    CONFIG_MISSING,
    LIMIT_REACHED,
    INSUFFICIENT_FUNDS,
    NO_CANDIDATE_POOL
  }

  public record ResetOutcome(
      boolean success,
      RejectReason reason,
      PaymentUsed paymentUsed,
      String playerName,
      long remainingGold,
      int userResetCount,
      List<L010DailyTodoWireCodec.ConditionSnapshot> activeConditions,
      DailyMissionService.Achievement achievement,
      List<RewardInventory.Removed> consumedItems) {
    public ResetOutcome {
      consumedItems = consumedItems == null ? List.of() : List.copyOf(consumedItems);
    }

    public ResetOutcome(
        boolean success, RejectReason reason, PaymentUsed paymentUsed, String playerName,
        long remainingGold, int userResetCount,
        List<L010DailyTodoWireCodec.ConditionSnapshot> activeConditions,
        DailyMissionService.Achievement achievement) {
      this(success, reason, paymentUsed, playerName, remainingGold, userResetCount,
          activeConditions, achievement, List.of());
    }
  }

  public record BatchClaimOutcome(
      String playerName,
      Instant timestamp,
      List<String> completedIds,
      List<DailyMissionService.Claimed> grants,
      List<L010DailyTodoWireCodec.ConditionSnapshot> activeConditions,
      DailyMissionService.Achievement achievement) {}

  public record ProgressOutcome(
      boolean recorded,
      String playerName,
      List<L010DailyTodoWireCodec.ConditionSnapshot> changedConditions) {}

  private record ChargeResult(
      PaymentUsed paymentUsed, long gold, List<RewardInventory.Removed> consumedItems) {}

  private final Database db;
  private final DailyMissionRules rules;
  private final L010DailyTodoConfig.ResetPolicy policy;
  private final Clock clock;

  public L010DailyTodoResetService(
      Database db,
      DailyMissionRules rules,
      L010DailyTodoConfig.ResetPolicy policy,
      Clock clock) {
    this.db = Objects.requireNonNull(db, "db");
    this.rules = Objects.requireNonNull(rules, "rules");
    this.policy = Objects.requireNonNull(policy, "policy");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  public int effectiveMaxResetCount() {
    if (!policy.isResettable() || rules.maxUserResetCount() <= 0) {
      return 0;
    }
    return Math.min(policy.maxUserResetCount(), rules.maxUserResetCount());
  }

  public boolean isOnce(String id) {
    var rule = rules.rules().get(id);
    return rule != null && rule.period() == DailyMissionRules.Period.ONCE;
  }

  public boolean isDailyBox(String id) {
    return id != null && rules.dailyBoxes().stream().anyMatch(box -> box.id().equals(id));
  }

  public ResetOutcome resetDaily(long owner, PaymentMode mode) throws Exception {
    requireEnabled();
    Objects.requireNonNull(mode, "mode");
    int maxResets = effectiveMaxResetCount();
    if (maxResets <= 0) {
      return rejectWithoutWrite(owner, RejectReason.CONFIG_MISSING);
    }
    try (var connection = db.open();
        var txn = WriteTxn.withFiveSecondWait(connection)) {
      Instant now = clock.instant();
      LocalDate day = DailyGrants.businessDay(now);
      String period = day.toString();
      var ch = L010DailyTodoStore.loadCharacter(connection, owner);
      int used = L010DailyTodoStore.countPrefix(connection, owner, "USER_RESET:", period);
      if (used >= maxResets) {
        return rejectInsideTxn(connection, txn, ch, day, used, RejectReason.LIMIT_REACHED);
      }
      var pool = L010DailyTodoPool.eligibleDailyCandidates(connection, rules, owner, ch.level(), day, period);
      if (pool.isEmpty()) {
        return rejectInsideTxn(connection, txn, ch, day, used, RejectReason.NO_CANDIDATE_POOL);
      }
      var charged = chargeResetFee(connection, owner, ch.gold(), mode);
      if (charged == null) {
        return rejectInsideTxn(connection, txn, ch, day, used, RejectReason.INSUFFICIENT_FUNDS);
      }
      return commitReset(connection, txn, ch, pool, charged, now, day, period, used + 1);
    }
  }

  private ResetOutcome commitReset(
      Connection connection,
      WriteTxn txn,
      L010DailyTodoStore.CharacterInfo ch,
      List<DailyMissionRules.Rule> pool,
      ChargeResult charged,
      Instant now,
      LocalDate day,
      String period,
      int nextIndex)
      throws SQLException {
    long owner = ch.id();
    L010DailyTodoStore.insertReceipt(
        connection, owner, "USER_RESET:" + nextIndex, period, now.getEpochSecond(), 0);
    var prev = L010DailyTodoStore.listUnclaimedForPeriod(connection, owner, period);
    L010DailyTodoStore.deleteUnclaimedForPeriod(connection, owner, period);
    var drawn =
        L010DailyTodoPool.drawDeterministic(
            pool, prev, policy.dailySlotCount(), owner, period, nextIndex);
    for (var rule : drawn) {
      L010DailyTodoStore.insertActive(connection, owner, rule.id(), period, now);
    }
    var active = L010DailyTodoStore.snapshotActiveForDay(connection, rules, owner, ch.level(), day);
    var ach = L010DailyTodoStore.readAchievement(connection, rules, owner, day);
    txn.commit();
    return new ResetOutcome(
        true, RejectReason.NONE, charged.paymentUsed(), ch.name(), charged.gold(),
        nextIndex, active, ach, charged.consumedItems());
  }

  public BatchClaimOutcome claimBatch(long owner, int missionType, List<String> ids)
      throws Exception {
    requireEnabled();
    if (missionType != 1 && missionType != 2) {
      throw new IllegalArgumentException("Unverified daily claim lane: " + missionType);
    }
    Objects.requireNonNull(ids, "ids");
    try (var connection = db.open();
        var txn = WriteTxn.withFiveSecondWait(connection)) {
      Instant now = clock.instant();
      LocalDate day = DailyGrants.businessDay(now);
      var ch = L010DailyTodoStore.loadCharacter(connection, owner);
      var completed = new ArrayList<String>();
      var grants = new ArrayList<DailyMissionService.Claimed>();
      for (String id : new LinkedHashSet<>(ids)) {
        if (!matchesClaimLane(missionType, id)) {
          continue;
        }
        var grant = tryClaimWithSavepoint(connection, owner, ch.level(), missionType, id, now, day);
        if (grant != null && grant.granted()) {
          completed.add(id);
          grants.add(grant);
        }
      }
      var active = L010DailyTodoStore.snapshotActiveForDay(connection, rules, owner, ch.level(), day);
      var ach = L010DailyTodoStore.readAchievement(connection, rules, owner, day);
      txn.commit();
      return new BatchClaimOutcome(
          ch.name(), now, List.copyOf(completed), List.copyOf(grants), active, ach);
    }
  }

  public ProgressOutcome recordProgress(
      long owner, String eventId, DailyMissionRules.Event kind, String subject) throws SQLException {
    requireEnabled();
    requireId(eventId);
    if (!"*".equals(subject)) {
      requireId(subject);
    }
    try (var connection = db.open();
        var txn = WriteTxn.withFiveSecondWait(connection)) {
      Instant now = clock.instant();
      LocalDate day = DailyGrants.businessDay(now);
      var ch = L010DailyTodoStore.loadCharacter(connection, owner);
      var eligible =
          L010DailyTodoPool.collectProgressRules(
              connection, rules, owner, ch.level(), kind, subject, now, day);
      if (eligible.isEmpty() || L010DailyTodoStore.insertEvidence(connection, owner, eventId) != 1) {
        txn.commit();
        return new ProgressOutcome(false, ch.name(), List.of());
      }
      var changed = new ArrayList<L010DailyTodoWireCodec.ConditionSnapshot>(eligible.size());
      for (var rule : eligible) {
        String period = L010DailyTodoPool.periodKey(day, rule);
        String target = rule.targets().containsKey(subject) ? subject : "*";
        L010DailyTodoStore.incrementCounter(
            connection, owner, rule.id(), period, target, rule.targets().get(target));
        changed.add(L010DailyTodoStore.buildSnapshot(connection, owner, ch.level(), period, rule));
      }
      txn.commit();
      return new ProgressOutcome(true, ch.name(), List.copyOf(changed));
    }
  }

  public ResetOutcome handleResetDailyTodo(
      GameContext ctx, Session session, long owner, PaymentMode mode) throws Exception {
    var outcome = resetDaily(owner, mode);
    ctx.sendPacket(session, L010DailyTodoWireCodec.encodeResetResult(outcome.success() ? 0 : 1));
    ctx.sendPacket(session, L010DailyTodoWireCodec.encodeAchievement(outcome.achievement()));
    if (outcome.success()) {
      ctx.sendPacket(
          session,
          L010DailyTodoWireCodec.encodeActiveDailyTodoChanged(
              outcome.playerName(), outcome.activeConditions()));
      publishResetCharge(ctx, session, outcome);
    }
    return outcome;
  }

  public BatchClaimOutcome handleClaimDailyMissions(
      GameContext ctx, Session session, long owner, int missionType, List<String> ids)
      throws Exception {
    var outcome = claimBatch(owner, missionType, ids);
    for (var grant : outcome.grants()) {
      publishGrant(ctx, session, grant);
    }
    ctx.sendPacket(session, DailyMissionWire.complete(outcome.completedIds(), outcome.timestamp()));
    ctx.sendPacket(session, L010DailyTodoWireCodec.encodeAchievement(outcome.achievement()));
    ctx.sendPacket(
        session,
        L010DailyTodoWireCodec.encodeActiveDailyTodoChanged(
            outcome.playerName(), outcome.activeConditions()));
    return outcome;
  }

  public ProgressOutcome recordProgressAndPush(
      GameContext ctx,
      Session session,
      long owner,
      String eventId,
      DailyMissionRules.Event kind,
      String subject)
      throws SQLException {
    var outcome = recordProgress(owner, eventId, kind, subject);
    if (outcome.recorded() && !outcome.changedConditions().isEmpty()) {
      ctx.sendPacket(
          session,
          L010DailyTodoWireCodec.encodeActiveDailyTodoChanged(
              outcome.playerName(), outcome.changedConditions()));
    }
    return outcome;
  }

  public boolean tryHandle(GameContext ctx, Session session, Packet packet) throws Exception {
    int op = packet.opcode();
    if (op != L010DailyTodoWireCodec.OPCODE_REQUEST_RESET_DAILY_TODO && op != 0xD3DA) {
      return false;
    }
    if (!db.solo().enabled() || session.characterId() <= 0) {
      return false;
    }
    long owner = session.characterId();
    if (op == L010DailyTodoWireCodec.OPCODE_REQUEST_RESET_DAILY_TODO) {
      NativeRequestEnvelope.payload(packet, 0, 0);
      handleResetDailyTodo(ctx, session, owner, PaymentMode.AUTO);
      return true;
    }
    var cmd = DailyMissionWire.read(packet);
    handleClaimDailyMissions(ctx, session, owner, cmd.missionType(), cmd.ids());
    return true;
  }

  private ChargeResult chargeResetFee(
      Connection connection, long owner, long currentGold, PaymentMode mode) throws Exception {
    boolean allowTicket = mode == PaymentMode.AUTO || mode == PaymentMode.TICKET_ONLY;
    boolean allowGold = mode == PaymentMode.AUTO || mode == PaymentMode.GOLD_ONLY;
    if (allowTicket && policy.hasTicketCost()) {
      if (RewardInventory.count(connection, owner, policy.ticketItemId()) >= policy.ticketCount()) {
        var removed =
            RewardInventory.remove(connection, owner, policy.ticketItemId(), policy.ticketCount());
        return new ChargeResult(PaymentUsed.TICKET, currentGold, List.copyOf(removed));
      }
    }
    if (allowGold && policy.hasGoldCost()) {
      long afterGold = L010DailyTodoStore.deductGold(connection, owner, policy.goldCost());
      if (afterGold >= 0L) {
        return new ChargeResult(PaymentUsed.GOLD, afterGold, List.of());
      }
    }
    return null;
  }

  private boolean matchesClaimLane(int missionType, String id) {
    return missionType == 1 ? isOnce(id) : !isOnce(id);
  }

  private DailyMissionService.Claimed tryClaimWithSavepoint(
      Connection connection,
      long owner,
      int level,
      int missionType,
      String id,
      Instant now,
      LocalDate day)
      throws Exception {
    try (var st = connection.createStatement()) {
      st.execute("SAVEPOINT l010_claim");
    }
    try {
      var grant =
          missionType == 2 && isDailyBox(id)
              ? claimDailyBoxInTxn(connection, owner, id, now, day)
              : claimRuleInTxn(connection, owner, level, id, now, day);
      try (var st = connection.createStatement()) {
        st.execute("RELEASE SAVEPOINT l010_claim");
      }
      return grant;
    } catch (IllegalArgumentException | RewardInventory.Full rejected) {
      LOG.debug("L010 daily claim skipped ({})", rejected.getClass().getSimpleName());
      try (var st = connection.createStatement()) {
        st.execute("ROLLBACK TO SAVEPOINT l010_claim");
        st.execute("RELEASE SAVEPOINT l010_claim");
      }
      return null;
    }
  }

  private DailyMissionService.Claimed claimDailyBoxInTxn(
      Connection connection, long owner, String boxId, Instant now, LocalDate day) throws Exception {
    var box =
        rules.dailyBoxes().stream()
            .filter(b -> b.id().equals(boxId))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Unsupported daily box"));
    String period = day.toString();
    String receipt = "DAILY_BOX:" + box.id();
    if (L010DailyTodoStore.isClaimed(connection, owner, receipt, period)) {
      return new DailyMissionService.Claimed(false, -1, null, List.of());
    }
    if (L010DailyTodoStore.rawPoints(connection, owner, day)[0] < box.requiredPoints()) {
      throw new IllegalArgumentException("Daily box threshold not reached");
    }
    L010DailyTodoStore.insertReceipt(connection, owner, receipt, period, now.getEpochSecond(), 0);
    return L010DailyTodoStore.grantReward(
        connection, owner, "p4-daily-box:" + period + ":" + box.id(), box.reward());
  }

  private DailyMissionService.Claimed claimRuleInTxn(
      Connection connection, long owner, int level, String id, Instant now, LocalDate day)
      throws Exception {
    var rule = rules.rules().get(id);
    if (rule == null) {
      throw new IllegalArgumentException("Unsupported local daily mission");
    }
    String period = L010DailyTodoPool.periodKey(day, rule);
    if (L010DailyTodoStore.isClaimed(connection, owner, id, period)) {
      return new DailyMissionService.Claimed(false, -1, null, List.of());
    }
    boolean accepted = L010DailyTodoStore.isUnclaimed(connection, owner, id, period);
    if (!accepted && !L010DailyTodoPool.isPointRule(rule)) {
      throw new IllegalArgumentException("Daily mission is not claimable");
    }
    if (!accepted && !L010DailyTodoPool.isEligible(connection, owner, rule, level, day)) {
      throw new IllegalArgumentException("Daily mission is not available");
    }
    if (!L010DailyTodoPool.isComplete(connection, owner, rule, period, level, day)) {
      throw new IllegalArgumentException("Daily mission is not claimable");
    }
    L010DailyTodoStore.recordMissionClaim(
        connection, owner, id, period, now.getEpochSecond(), rule.reward().points(), accepted);
    return L010DailyTodoStore.grantReward(
        connection, owner, "p4-daily:" + period + ":" + id, rule.reward());
  }

  private ResetOutcome rejectWithoutWrite(long owner, RejectReason reason) throws SQLException {
    try (var connection = db.open()) {
      LocalDate day = DailyGrants.businessDay(clock.instant());
      var ch = L010DailyTodoStore.loadCharacter(connection, owner);
      var ach = L010DailyTodoStore.readAchievement(connection, rules, owner, day);
      return new ResetOutcome(
          false, reason, PaymentUsed.NONE, ch.name(), ch.gold(), ach.userResetCount(), List.of(),
          ach);
    }
  }

  private ResetOutcome rejectInsideTxn(
      Connection connection,
      WriteTxn txn,
      L010DailyTodoStore.CharacterInfo ch,
      LocalDate day,
      int used,
      RejectReason reason)
      throws SQLException {
    var ach = L010DailyTodoStore.readAchievement(connection, rules, ch.id(), day);
    txn.rollback();
    return new ResetOutcome(
        false, reason, PaymentUsed.NONE, ch.name(), ch.gold(), used, List.of(), ach);
  }

  private static void publishResetCharge(
      GameContext ctx, Session session, ResetOutcome outcome) {
    if (outcome.paymentUsed() == PaymentUsed.GOLD) {
      GoldSender.send(ctx, session, outcome.remainingGold());
      return;
    }
    if (outcome.paymentUsed() != PaymentUsed.TICKET) {
      return;
    }
    for (var removed : outcome.consumedItems()) {
      byte[] body =
          removed.after() == null
              ? BackpackSender.buildDelete(removed.before(), removed.before().count())
              : BackpackSender.buildDefinition(removed.after(), removed.after().count());
      ctx.sendPacket(session, new Packet(ITEM_ACQUIRED_OPCODE, body));
    }
  }

  private static void publishGrant(
      GameContext ctx, Session session, DailyMissionService.Claimed grant) {
    for (var item : grant.items()) {
      ctx.sendPacket(session, new Packet(ITEM_ACQUIRED_OPCODE, BackpackSender.buildAcquired(item)));
    }
    GoldSender.send(ctx, session, grant.gold());
    if (grant.experience() != null && grant.experience().applied()) {
      ProgressionSync.publish(ctx, session, grant.experience(), 1);
    }
  }

  private static void requireId(String value) {
    if (value == null || !value.matches("[A-Za-z0-9_.:-]{1,160}")) {
      throw new IllegalArgumentException("Invalid daily identifier");
    }
  }

  private void requireEnabled() {
    if (!db.solo().enabled()) {
      throw new IllegalArgumentException("Local daily missions are disabled");
    }
  }
}
