/* 【模块职责】执行扇区波次：组内顺序、间隔、击杀/存活门槛、任务、事件、护送与限时失败、加权无放回抽选。
 * 【上游入口与下游输出】StageWaveRuntime 提交本房间已核实的事实；返回可提交的生成计划或精确等待原因。
 * 【线程模型与不变量】房间事件循环单写；计划只在同一版本提交一次，拒绝不得消耗击杀、轮次或随机池。
 * 【安全修改指南（供人类与轻量 AI 阅读）】时钟为相对纳秒；新增谓词先跑 StageWaveRegression 的边界与跨组反例。
 */

package org.jfzr.world.stage;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.DoubleSupplier;
import org.jfzr.world.stage.StageGraph.Condition;
import org.jfzr.world.stage.StageGraph.Key;
import org.jfzr.world.stage.StageGraph.Trigger;

public final class StageWaveEngine {
  public enum Reason {
    READY, UNKNOWN, OUT_OF_ORDER, EXHAUSTED, ENDED, QUEST, EVENT, DESTROYED, KILLS,
    ABOVE_THRESHOLD, NO_CAPACITY, TIME, DEADLINE, PROTECTED_ACTOR, PLAYER_DEATHS, CLOCK
  }

  /** elapsedNanos 与 eventNanos 都是进入本扇区以来的时间，不接受客户端传来的时钟。 */
  public record Facts(
      long elapsedNanos, int active, long playerDeaths, Map<String, Integer> defeated,
      boolean questActive, Map<String, Long> eventNanos, Set<String> scripted) {
    public Facts(
        long elapsedNanos, int active, long playerDeaths, Map<String, Integer> defeated,
        boolean questActive, Map<String, Long> eventNanos) {
      this(elapsedNanos, active, playerDeaths, defeated, questActive, eventNanos, Set.of());
    }

    public Facts {
      scripted = Set.copyOf(scripted);
      defeated = Map.copyOf(defeated);
      eventNanos = Map.copyOf(eventNanos);
      if (active < 0 || playerDeaths < 0 || defeated.values().stream().anyMatch(n -> n < 0)) {
        throw new IllegalArgumentException("Invalid wave counters");
      }
    }
  }

  private record Cursor(
      int info, int round, long lastNanos, Map<String, Integer> usedKills, Set<Integer> usedPools) {
    static final Cursor FIRST = new Cursor(0, 0, 0, Map.of(), Set.of());
  }

  public static final class Decision {
    private final StageWaveEngine engine;
    private final long version;
    private final Key key;
    private final Reason reason;
    private final long retryAfterNanos;
    private final int pool;
    private final Cursor next;

    private Decision(
        StageWaveEngine engine, Key key, Reason reason, long waitNanos, int pool, Cursor next) {
      this.engine = engine;
      this.version = engine.revision;
      this.key = key;
      this.reason = reason;
      this.retryAfterNanos = waitNanos;
      this.pool = pool;
      this.next = next;
    }

    public Reason reason() {
      return reason;
    }

    public boolean ready() {
      return reason == Reason.READY;
    }

    public long retryAfterNanos() {
      return retryAfterNanos;
    }

    public int pool() {
      return pool;
    }
  }

  /** 只在当前组前沿检查有限的必经波次。可选任务、外部事件和无穷增援不会单独锁死传送门。 */
  record Front(Condition condition, Map<String, Integer> usedKills) {
    boolean pending(Map<String, Integer> deaths) {
      return pending(deaths, Set.of());
    }

    boolean pending(Map<String, Integer> deaths, Set<String> scripted) {
      return !ended(condition, deaths, scripted) && destroyed(condition, deaths, scripted)
          && available(condition, deaths, usedKills) >= condition.killCount();
    }
  }

  private final StageGraph stage;
  private final StageGraph.Sector sector;
  private final Map<Integer, Cursor> positions = new HashMap<>();
  private final Map<Key, Integer> completed = new HashMap<>();
  private long revision;

  public StageWaveEngine(StageGraph stage, String sectorId) {
    this.stage = stage;
    this.sector = stage.sectors().get(sectorId);
    if (sector == null) {
      throw new IllegalArgumentException("Unknown sector " + stage.id() + "/" + sectorId);
    }
  }

  public int completed(Key key) {
    return completed.getOrDefault(key, 0);
  }

  private Cursor cursor(Key key) {
    return positions.getOrDefault(key.group(), Cursor.FIRST);
  }

  List<Front> fronts() {
    var result = new ArrayList<Front>();
    for (var trigger : sector.triggers().values()) {
      var state = cursor(trigger.key());
      var condition = trigger.condition();
      if (trigger.key().info() == state.info() && trigger.repeats() > 0
          && condition.quest().isEmpty() && condition.startEvent().isEmpty()
          && hasCapacity(trigger, state)) {
        result.add(new Front(condition, state.usedKills()));
      }
    }
    return List.copyOf(result);
  }

  public Reason failure(Facts facts) {
    return failure(stage, sector.id(), facts.elapsedNanos(), facts.playerDeaths(), facts.defeated());
  }

  static Reason failure(
      StageGraph stage, String sector, long elapsed, long playerDeaths, Map<String, Integer> defeated) {
    if (elapsed < 0) {
      return Reason.CLOCK;
    }
    Long limit = stage.sectorDeadlines().get(sector);
    if (limit != null && elapsed >= limit) {
      return Reason.DEADLINE;
    }
    return failureWithoutDeadline(stage, playerDeaths, defeated);
  }

  static Reason failureWithoutDeadline(
      StageGraph stage, long playerDeaths, Map<String, Integer> defeated) {
    if (stage.fatalPlayerDeaths() > 0 && playerDeaths >= stage.fatalPlayerDeaths()) {
      return Reason.PLAYER_DEATHS;
    }
    for (var rule : stage.defendedObjects().entrySet()) {
      if (defeated.getOrDefault(rule.getKey(), 0) >= rule.getValue()) {
        return Reason.PROTECTED_ACTOR;
      }
    }
    return Reason.READY;
  }

  /** 竞速超时是掉落修正，不等同于扇区硬失败，不越权修改结算。 */
  public double overtimeDecrease(long runNanos) {
    if (runNanos < 0) {
      throw new IllegalArgumentException("Negative elapsed time");
    }
    return stage.timeAttackSeconds() > 0 && runNanos > stage.timeAttackSeconds() * 1_000_000_000L
        ? stage.overtimeDropDecrease() : 0;
  }

  public Decision plan(Key key, Facts facts, DoubleSupplier random) {
    var trigger = sector.triggers().get(key);
    if (trigger == null) {
      return rejected(key, Reason.UNKNOWN);
    }
    var state = cursor(key);
    var reason = check(trigger, state, facts);
    if (reason != Reason.READY) {
      return rejected(key, reason);
    }
    long delay = remaining(trigger, state, facts);
    if (delay > 0) {
      return new Decision(this, key, Reason.TIME, delay, -1, null);
    }
    int pool = choose(trigger, state, facts.active(), random);
    if (pool < 0) {
      return rejected(key, Reason.NO_CAPACITY);
    }
    return new Decision(this, key, Reason.READY, 0, pool, advance(trigger, state, facts, pool));
  }

  private Decision rejected(Key key, Reason reason) {
    return new Decision(this, key, reason, 0, -1, null);
  }

  private Reason check(Trigger trigger, Cursor state, Facts facts) {
    Reason failure = failure(facts);
    if (failure != Reason.READY) {
      return failure;
    }
    if (trigger.key().info() != state.info()) {
      return trigger.key().info() < state.info() ? Reason.EXHAUSTED : Reason.OUT_OF_ORDER;
    }
    if (facts.elapsedNanos() < state.lastNanos()) {
      return Reason.CLOCK;
    }
    var condition = trigger.condition();
    if (ended(condition, facts.defeated(), facts.scripted())) {
      return Reason.ENDED;
    }
    if (!condition.quest().isEmpty() && !facts.questActive()) {
      return Reason.QUEST;
    }
    if (!condition.startEvent().isEmpty()) {
      Long event = facts.eventNanos().get(condition.startEvent());
      if (event == null || event < 0 || event > facts.elapsedNanos()) {
        return Reason.EVENT;
      }
    }
    if (!destroyed(condition, facts.defeated(), facts.scripted())) {
      return Reason.DESTROYED;
    }
    if (available(condition, facts.defeated(), state.usedKills()) < condition.killCount()) {
      return Reason.KILLS;
    }
    if (condition.maximumAlive() >= 0 && facts.active() > condition.maximumAlive()) {
      return Reason.ABOVE_THRESHOLD;
    }
    for (int index = 0; index < trigger.pools().size(); index++) {
      if (eligible(trigger, state, facts.active(), index)) {
        return Reason.READY;
      }
    }
    return Reason.NO_CAPACITY;
  }

  private static boolean ended(Condition condition, Map<String, Integer> deaths, Set<String> scripted) {
    String name = condition.endDestroyed();
    return !name.isEmpty() && (deaths.getOrDefault(name, 0) > 0 || scripted.contains(name));
  }

  private static boolean destroyed(Condition condition, Map<String, Integer> deaths, Set<String> scripted) {
    String name = condition.destroyed();
    return name.isEmpty() || deaths.getOrDefault(name, 0) > 0 || scripted.contains(name);
  }

  /** 仅真实死亡可消耗击杀额度；自销毁不参与此计算。 */
  private static long available(
      Condition condition, Map<String, Integer> deaths, Map<String, Integer> used) {
    long remaining = 0;
    for (String npc : condition.killTargets()) {
      remaining += Math.max(0, deaths.getOrDefault(npc, 0) - used.getOrDefault(npc, 0));
    }
    return remaining;
  }

  private static long remaining(Trigger trigger, Cursor state, Facts facts) {
    var condition = trigger.condition();
    long gate = state.lastNanos();
    if (state.round() == 0 && !condition.startEvent().isEmpty()) {
      gate = Math.max(gate, facts.eventNanos().get(condition.startEvent()));
    }
    long delay = state.round() == 0 ? condition.delayNanos() : trigger.intervalNanos();
    long activation = delay - (facts.elapsedNanos() - gate);
    long minimum = condition.minimumNanos() - facts.elapsedNanos();
    return Math.max(0, Math.max(activation, minimum));
  }

  private boolean poolFits(Trigger trigger, int index, int alive) {
    return trigger.ignoreSectorLimit() || stage.maxActive() < 0
        || trigger.pools().get(index).population().size() <= stage.maxActive() - alive;
  }

  private boolean hasCapacity(Trigger trigger, Cursor state) {
    for (int i = 0; i < trigger.pools().size(); i++) {
      if (eligible(trigger, state, 0, i)) {
        return true;
      }
    }
    return false;
  }

  private boolean hasUnusedFittingPool(Trigger trigger, Set<Integer> usedPools) {
    for (int i = 0; i < trigger.pools().size(); i++) {
      if (!usedPools.contains(i) && poolFits(trigger, i, 0)) {
        return true;
      }
    }
    return false;
  }

  private boolean eligible(Trigger trigger, Cursor state, int alive, int index) {
    if (trigger.withoutReplacement() && state.usedPools().contains(index)) {
      return false;
    }
    return poolFits(trigger, index, alive);
  }

  private int choose(Trigger trigger, Cursor state, int alive, DoubleSupplier random) {
    double total = 0;
    int last = -1;
    int eligibleCount = 0;
    for (int i = 0; i < trigger.pools().size(); i++) {
      if (eligible(trigger, state, alive, i)) {
        total += trigger.pools().get(i).weight();
        last = i;
        eligibleCount++;
      }
    }
    if (eligibleCount < 2) {
      return last;
    }
    double fraction = random.getAsDouble();
    if (!Double.isFinite(total) || !(fraction >= 0 && fraction < 1)) {
      throw new IllegalArgumentException("Invalid wave draw");
    }
    double draw = fraction * total;
    double cumulative = 0;
    for (int i = 0; i < trigger.pools().size(); i++) {
      if (eligible(trigger, state, alive, i)) {
        cumulative += trigger.pools().get(i).weight();
        if (draw < cumulative) {
          return i;
        }
      }
    }
    return last;
  }

  private Cursor advance(Trigger trigger, Cursor state, Facts facts, int pool) {
    var kills = new HashMap<>(state.usedKills());
    int needed = trigger.condition().killCount();
    if (needed > 0) {
      for (String npc : trigger.condition().killTargets().stream().sorted().toList()) {
        int prior = kills.getOrDefault(npc, 0);
        int count = Math.max(0, facts.defeated().getOrDefault(npc, 0) - prior);
        int used = Math.min(needed, count);
        if (used > 0) {
          kills.put(npc, prior + used);
          needed -= used;
        }
      }
      if (needed != 0) {
        throw new IllegalStateException("Missing kill credits");
      }
    }
    int round = Math.incrementExact(state.round());
    if (trigger.repeats() == round) {
      return new Cursor(state.info() + 1, 0, facts.elapsedNanos(), Map.copyOf(kills), Set.of());
    }
    var usedPools = new HashSet<>(state.usedPools());
    if (trigger.withoutReplacement()) {
      usedPools.add(pool);
      if (!hasUnusedFittingPool(trigger, usedPools)) {
        usedPools.clear();
      }
    }
    return new Cursor(state.info(), round, facts.elapsedNanos(), Map.copyOf(kills), Set.copyOf(usedPools));
  }

  /** 消息写入前冻结版本；如通道部分失败，调用方必须关闭通道而不是重放已发部分。 */
  public void commit(Decision plan) {
    if (plan.engine != this || !plan.ready() || plan.version != revision) {
      throw new IllegalStateException("Stale or rejected wave plan");
    }
    positions.put(plan.key.group(), plan.next);
    completed.merge(plan.key, 1, Math::addExact);
    revision++;
  }
}
