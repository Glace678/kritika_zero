/* 【模块职责】基于服务端权威时钟执行 0xE2DB 幂等过期清算、定时扫描、0x2EB7 推送与 5 级后继轮转。
 * 【上游入口与下游输出】接收 0xE2DB/进度/领奖与定时心跳，更新 L024SpecialTimeAttackStore 并下发 0x2EB7 包。
 * 【线程模型与不变量】支持注入确定性 Clock；按角色原子提交后在锁外推包；最多 5 级防环，close 优雅停线程。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整日切或轮转策略后运行 L024TimeAttackLifecycleTest 验证全链路。
 */

package org.jfzr.expansion.l024;

import static org.jfzr.expansion.l024.L024TimeAttackRuleRotator.appendVisited;
import static org.jfzr.expansion.l024.L024TimeAttackRuleRotator.buildActiveRecord;
import static org.jfzr.expansion.l024.L024TimeAttackRuleRotator.businessDayCst;
import static org.jfzr.expansion.l024.L024TimeAttackRuleRotator.encodeChange;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.IntUnaryOperator;
import java.util.function.Supplier;
import org.jfzr.expansion.l024.L024SpecialTimeAttackStore.MissionRecord;
import org.jfzr.expansion.l024.L024SpecialTimeAttackStore.Status;
import org.jfzr.protocol.Packet;
import org.jfzr.world.stage.SpecialTimeAttackCatalog;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Rule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Server-authoritative expiry scheduler, 0xE2DB idempotent settler, and 5-tier Rule.next() rotator. */
public final class L024TimeAttackExpiryScheduler implements AutoCloseable {
  public static final int MAX_CHAIN_DEPTH = L024TimeAttackRuleRotator.MAX_CHAIN_DEPTH;
  private static final long SHUTDOWN_TIMEOUT_MS = 2_000L;
  private static final Logger log = LoggerFactory.getLogger(L024TimeAttackExpiryScheduler.class);

  /** Outcome of handling an expiry or rollover evaluation for one character. */
  public record TransitionOutcome(
      boolean changed,
      boolean expiredCurrent,
      boolean rotatedNext,
      boolean dailyReset,
      MissionRecord currentRecord,
      List<Packet> emittedPackets) {
    public TransitionOutcome {
      emittedPackets = emittedPackets == null ? List.of() : List.copyOf(emittedPackets);
    }
  }

  /** Summary counters produced by one authoritative clock sweep over online characters. */
  public record SweepSummary(int scanned, int expired, int rotated, int dailyReset) {}

  private final L024SpecialTimeAttackStore store;
  private final L024TimeAttackRuleRotator rotator;
  private final Clock clock;
  private final BiConsumer<Integer, Packet> packetPusher;
  private final IntUnaryOperator roleLevelLookup;
  private final Supplier<Set<Integer>> onlineCharactersSupplier;
  private final Object lifecycleLock = new Object();
  private volatile ScheduledExecutorService executor;

  public L024TimeAttackExpiryScheduler(
      L024SpecialTimeAttackStore store,
      SpecialTimeAttackCatalog catalog,
      Clock clock,
      BiConsumer<Integer, Packet> packetPusher,
      IntUnaryOperator roleLevelLookup,
      Supplier<Set<Integer>> onlineCharactersSupplier) {
    this(
        store,
        Objects.requireNonNull(catalog, "catalog must not be null").rules(),
        clock,
        packetPusher,
        roleLevelLookup,
        onlineCharactersSupplier);
  }

  public L024TimeAttackExpiryScheduler(
      L024SpecialTimeAttackStore store,
      Map<String, Rule> rules,
      Clock clock,
      BiConsumer<Integer, Packet> packetPusher,
      IntUnaryOperator roleLevelLookup,
      Supplier<Set<Integer>> onlineCharactersSupplier) {
    this.store = Objects.requireNonNull(store, "store must not be null");
    this.rotator = new L024TimeAttackRuleRotator(rules);
    this.clock = clock == null ? Clock.systemUTC() : clock;
    this.packetPusher = Objects.requireNonNull(packetPusher, "packetPusher must not be null");
    this.roleLevelLookup = Objects.requireNonNull(roleLevelLookup, "roleLevelLookup must not be null");
    this.onlineCharactersSupplier =
        Objects.requireNonNull(onlineCharactersSupplier, "onlineCharactersSupplier must not be null");
  }

  /** Starts the background daemon expiry sweep thread at fixed delay. */
  public void start(long initialDelayMillis, long periodMillis) {
    if (initialDelayMillis < 0L || periodMillis <= 0L) {
      throw new IllegalArgumentException("Invalid scheduler timing arguments");
    }
    synchronized (lifecycleLock) {
      if (executor != null && !executor.isShutdown()) {
        return;
      }
      ScheduledExecutorService created =
          Executors.newSingleThreadScheduledExecutor(
              runnable -> {
                Thread thread = new Thread(runnable, "l024-time-attack-expiry-scheduler");
                thread.setDaemon(true);
                return thread;
              });
      created.scheduleWithFixedDelay(
          this::runSweepSafely, initialDelayMillis, periodMillis, TimeUnit.MILLISECONDS);
      executor = created;
    }
  }

  /** Returns true if the background scheduler has been stopped and terminated. */
  public boolean isTerminated() {
    ScheduledExecutorService current = executor;
    return current == null || current.isTerminated();
  }

  @Override
  public void close() {
    ScheduledExecutorService current;
    synchronized (lifecycleLock) {
      current = executor;
      executor = null;
    }
    if (current == null) {
      return;
    }
    current.shutdown();
    try {
      if (!current.awaitTermination(SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
        current.shutdownNow();
        current.awaitTermination(SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS);
      }
    } catch (InterruptedException interrupted) {
      current.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }

  /** Activates a specific rule for a character and pushes S2C 0x2EB7. */
  public MissionRecord startMission(int characterId, String ruleId) {
    Rule rule = rotator.requireRule(ruleId);
    long nowMillis = clock.millis();
    String today = businessDayCst(nowMillis);
    MissionRecord created = buildActiveRecord(characterId, today, rule, nowMillis, 1, List.of(rule.id()));
    store.save(created);
    packetPusher.accept(characterId, encodeChange(created, L024SpecialTimeAttackCodec.CHANGE_START));
    return created;
  }

  /** Records fatigue expenditure, marks completion if threshold met, and pushes S2C 0x2EB7. */
  public MissionRecord recordFatigueProgress(int characterId, int deltaFatigue) {
    if (deltaFatigue <= 0) {
      throw new IllegalArgumentException("deltaFatigue must be positive: " + deltaFatigue);
    }
    long nowMillis = clock.millis();
    List<Packet> outbound = new ArrayList<>(1);
    MissionRecord updated =
        store.updateAtomically(
            characterId,
            current -> applyFatigueProgress(current, deltaFatigue, nowMillis, outbound));
    pushAll(characterId, outbound);
    return updated;
  }

  /** Marks current completed mission as rewarded, pushes 0x2EB7, and rotates to next eligible rule. */
  public TransitionOutcome markRewardClaimedAndRotate(int characterId) {
    long nowMillis = clock.millis();
    int roleLevel = roleLevelLookup.applyAsInt(characterId);
    String today = businessDayCst(nowMillis);
    TransitionState state = new TransitionState();
    MissionRecord updated =
        store.updateAtomically(
            characterId,
            current -> applyRewardAndRotate(current, today, roleLevel, nowMillis, state));
    pushAll(characterId, state.packets);
    return new TransitionOutcome(state.changed, false, state.rotated, false, updated, state.packets);
  }

  /** Handles C2S 0xE2DB (ExpireSpecialTimeAttack) idempotently using server authoritative clock. */
  public TransitionOutcome handleClientExpire(int characterId) {
    return evaluateCharacter(characterId);
  }

  /** Sweeps all online characters for 06:00 CST daily reset and authoritative window expiry. */
  public SweepSummary sweepExpiredOnlineCharacters() {
    Set<Integer> online = onlineCharactersSupplier.get();
    if (online == null || online.isEmpty()) {
      return new SweepSummary(0, 0, 0, 0);
    }
    int scanned = 0;
    int expired = 0;
    int rotated = 0;
    int dailyReset = 0;
    for (Integer characterId : online) {
      if (characterId == null || characterId <= 0) {
        continue;
      }
      scanned++;
      TransitionOutcome outcome = evaluateCharacter(characterId);
      if (outcome.expiredCurrent()) {
        expired++;
      }
      if (outcome.rotatedNext()) {
        rotated++;
      }
      if (outcome.dailyReset()) {
        dailyReset++;
      }
    }
    return new SweepSummary(scanned, expired, rotated, dailyReset);
  }

  private TransitionOutcome evaluateCharacter(int characterId) {
    long nowMillis = clock.millis();
    String today = businessDayCst(nowMillis);
    int roleLevel = roleLevelLookup.applyAsInt(characterId);
    TransitionState state = new TransitionState();
    MissionRecord updated =
        store.updateAtomically(
            characterId,
            current -> evaluateRecord(characterId, current, today, roleLevel, nowMillis, state));
    pushAll(characterId, state.packets);
    return new TransitionOutcome(
        state.changed, state.expired, state.rotated, state.dailyReset, updated, state.packets);
  }

  private MissionRecord evaluateRecord(
      int characterId,
      MissionRecord current,
      String today,
      int roleLevel,
      long nowMillis,
      TransitionState state) {
    if (current == null) {
      return null;
    }
    if (!today.equals(current.businessDayCst())) {
      return performDailyReset(characterId, today, roleLevel, nowMillis, state);
    }
    if (current.status() != Status.ACTIVE && current.status() != Status.COMPLETED) {
      return current;
    }
    if (current.endTimeMs() > 0L && nowMillis < current.endTimeMs()) {
      return current;
    }
    return expireAndRotate(current, today, roleLevel, nowMillis, state);
  }

  private MissionRecord performDailyReset(
      int characterId, String today, int roleLevel, long nowMillis, TransitionState state) {
    Rule firstRoot = rotator.findEligibleRoot(roleLevel);
    state.changed = true;
    state.dailyReset = true;
    if (firstRoot == null) {
      MissionRecord idle =
          new MissionRecord(characterId, today, "", 0, false, false, Status.IDLE, nowMillis, 0L, 0L, 0, List.of());
      state.packets.add(encodeChange(idle, L024SpecialTimeAttackCodec.CHANGE_DAILY_RESET));
      return idle;
    }
    MissionRecord next =
        buildActiveRecord(characterId, today, firstRoot, nowMillis, 1, List.of(firstRoot.id()));
    state.rotated = true;
    state.packets.add(encodeChange(next, L024SpecialTimeAttackCodec.CHANGE_DAILY_RESET));
    return next;
  }

  private MissionRecord expireAndRotate(
      MissionRecord current,
      String today,
      int roleLevel,
      long nowMillis,
      TransitionState state) {
    state.changed = true;
    state.expired = true;
    MissionRecord expiredRecord =
        new MissionRecord(
            current.characterId(),
            today,
            current.timeAttackId(),
            current.spentFatigue(),
            current.complete(),
            false,
            Status.EXPIRED,
            current.startedAtMs(),
            current.endTimeMs(),
            current.completedTimeMs(),
            current.tierDepth(),
            current.visitedRuleIds());
    state.packets.add(encodeChange(expiredRecord, L024SpecialTimeAttackCodec.CHANGE_EXPIRE));

    Rule nextRule = rotator.findEligibleSuccessor(current, roleLevel);
    if (nextRule == null) {
      return new MissionRecord(
          current.characterId(),
          today,
          "",
          0,
          false,
          false,
          Status.EXPIRED,
          current.startedAtMs(),
          nowMillis,
          0L,
          current.tierDepth(),
          current.visitedRuleIds());
    }
    List<String> nextVisited = appendVisited(current.visitedRuleIds(), nextRule.id());
    MissionRecord rotatedRecord =
        buildActiveRecord(
            current.characterId(), today, nextRule, nowMillis, current.tierDepth() + 1, nextVisited);
    state.rotated = true;
    state.packets.add(encodeChange(rotatedRecord, L024SpecialTimeAttackCodec.CHANGE_START));
    return rotatedRecord;
  }

  private MissionRecord applyFatigueProgress(
      MissionRecord current, int deltaFatigue, long nowMillis, List<Packet> outbound) {
    if (current == null || current.status() != Status.ACTIVE) {
      return current;
    }
    if (current.endTimeMs() > 0L && nowMillis >= current.endTimeMs()) {
      return current;
    }
    Rule rule = rotator.getRule(current.timeAttackId());
    int updatedFatigue = Math.addExact(current.spentFatigue(), deltaFatigue);
    int requiredFatigue = rule == null ? 0 : rule.condition().spentFatigue();
    boolean completedNow = requiredFatigue > 0 && updatedFatigue >= requiredFatigue;
    Status nextStatus = completedNow ? Status.COMPLETED : Status.ACTIVE;
    long completedAt = completedNow ? nowMillis : current.completedTimeMs();
    MissionRecord next =
        new MissionRecord(
            current.characterId(),
            current.businessDayCst(),
            current.timeAttackId(),
            updatedFatigue,
            completedNow,
            false,
            nextStatus,
            current.startedAtMs(),
            current.endTimeMs(),
            completedAt,
            current.tierDepth(),
            current.visitedRuleIds());
    int changeType =
        completedNow
            ? L024SpecialTimeAttackCodec.CHANGE_COMPLETE
            : L024SpecialTimeAttackCodec.CHANGE_PROGRESS;
    outbound.add(encodeChange(next, changeType));
    return next;
  }

  private MissionRecord applyRewardAndRotate(
      MissionRecord current,
      String today,
      int roleLevel,
      long nowMillis,
      TransitionState state) {
    if (current == null || current.status() != Status.COMPLETED || current.rewarded()) {
      return current;
    }
    if (!today.equals(current.businessDayCst())) {
      return current;
    }
    if (current.endTimeMs() > 0L && nowMillis >= current.endTimeMs()) {
      return current;
    }
    state.changed = true;
    MissionRecord rewardedRecord =
        new MissionRecord(
            current.characterId(),
            today,
            current.timeAttackId(),
            current.spentFatigue(),
            true,
            true,
            Status.REWARDED,
            current.startedAtMs(),
            current.endTimeMs(),
            current.completedTimeMs() > 0L ? current.completedTimeMs() : nowMillis,
            current.tierDepth(),
            current.visitedRuleIds());
    state.packets.add(encodeChange(rewardedRecord, L024SpecialTimeAttackCodec.CHANGE_REWARD));

    Rule nextRule = rotator.findEligibleSuccessor(rewardedRecord, roleLevel);
    if (nextRule == null) {
      return rewardedRecord;
    }
    List<String> nextVisited = appendVisited(rewardedRecord.visitedRuleIds(), nextRule.id());
    MissionRecord rotatedRecord =
        buildActiveRecord(
            current.characterId(), today, nextRule, nowMillis, current.tierDepth() + 1, nextVisited);
    state.rotated = true;
    state.packets.add(encodeChange(rotatedRecord, L024SpecialTimeAttackCodec.CHANGE_START));
    return rotatedRecord;
  }

  private void runSweepSafely() {
    try {
      sweepExpiredOnlineCharacters();
    } catch (RuntimeException failure) {
      log.warn("[l024] scheduled time attack expiry sweep failed", failure);
    }
  }

  private void pushAll(int characterId, List<Packet> packets) {
    for (Packet packet : packets) {
      packetPusher.accept(characterId, packet);
    }
  }

  private static final class TransitionState {
    boolean changed;
    boolean expired;
    boolean rotated;
    boolean dailyReset;
    final List<Packet> packets = new ArrayList<>(2);
  }
}
