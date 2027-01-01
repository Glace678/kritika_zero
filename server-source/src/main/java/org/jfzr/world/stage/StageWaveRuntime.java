/* 【模块职责】按房间、角色、局号、难度和扇区绑定波次，控制分批下发、纯时间等待和旧回调失效。
 * 【上游入口与下游输出】StageBusinessFrames 注册初始对象，GameHandler 委派 0x59CB；实际走 GameContext 出站。
 * 【线程模型与不变量】Netty 事件循环单写；战斗锁内仅读已发布的不可变前沿，不申请其他锁、不读库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改变生命周期或回执时同步扩展 StageWaveRegression 的转场与重进用例。
 */

package org.jfzr.world.stage;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.redteam.guards.L096_WaveAndSettlementGuard;
import org.jfzr.session.Session;
import org.jfzr.world.stage.StageGraph.Key;
import org.jfzr.world.stage.StageWaveView.Binding;
import org.jfzr.world.stage.StageWaveView.ClearSnapshot;

public final class StageWaveRuntime {
  private volatile ClearSnapshot snapshot;
  private final Map<Key, ScheduledFuture<?>> pending = new HashMap<>();
  private final Map<String, Long> events = new HashMap<>();
  private final HashSet<String> emittedLocations = new HashSet<>();
  private final L096_WaveAndSettlementGuard deferredGuard = new L096_WaveAndSettlementGuard();
  private final AtomicBoolean deferredScheduled = new AtomicBoolean(false);
  private volatile GameContext deferredContext;
  private StageWaveEngine engine;
  private StageObjectTimeline objects;

  private ClearSnapshot matchedSnapshot(Session session) {
    var current = snapshot;
    return current != null && session != null && session.stageRoom().waves() == this
        && current.binding().matches(session) ? current : null;
  }

  public boolean isBound(Session session) {
    return matchedSnapshot(session) != null;
  }

  public boolean needsClearCheck(Session session) {
    if (session == null || session.villageEntry() || session.stageRoom().combat().hasTower()) {
      return false;
    }
    var current = matchedSnapshot(session);
    return current == null || current.guarded() || hasDeferredWaves(current.binding());
  }

  public boolean blocksClear(Session session, Map<String, Integer> deaths) {
    if (session == null || session.villageEntry() || session.stageRoom().combat().hasTower()) {
      return false;
    }
    var current = matchedSnapshot(session);
    if (current == null) {
      return true;
    }
    var bound = current.binding();
    scheduleDeferredReevaluation(session, bound);
    var failure = StageWaveEngine.failure(bound.definition(), bound.sector(), System.nanoTime() - bound.started(),
        session.stageRoom().metrics().deathCount(), deaths);
    if (failure != StageWaveEngine.Reason.READY || current.waiting() || current.remainingLocations() > 0) {
      return true;
    }
    for (var front : current.fronts()) {
      if (front.pending(deaths, current.scripted())) {
        return true;
      }
    }
    return false;
  }

  public enum Passage { READY, WRONG_OWNER, WRONG_SECTOR, LOAD_IN_PROGRESS, STALE_BINDING,
    RUN_CONDITION, WAVE_OR_OBJECT, LIVING_ACTORS, PENDING_ACTORS }

  public boolean mayTransfer(Session session, StageCombatState combat, String stage, String sector) {
    return passage(session, combat, stage, sector) == Passage.READY;
  }

  /** 在同一事件循环内判断；返回的是本次观察，不是可以保存或重放的通行令牌。 */
  public Passage passage(Session session, StageCombatState combat, String stage, String sector) {
    var room = session.stageRoom();
    if (room.waves() != this || room.combat() != combat || !session.channel().isActive()
        || !session.channel().eventLoop().inEventLoop()) {
      return Passage.WRONG_OWNER;
    }
    if (!java.util.Objects.equals(stage, session.currentStage())
        || !java.util.Objects.equals(sector, session.combatSector())) {
      return Passage.WRONG_SECTOR;
    }
    if (session.pendingSectorName() != null || session.pendingSectorTail() != null
        || (session.gate() != null && session.gate().isOpen())) {
      return Passage.LOAD_IN_PROGRESS;
    }
    if (session.villageEntry()) {
      return Passage.READY;
    }
    var state = snapshot;
    if (state == null || !state.binding().matches(session) || combat.playerSerial() != state.binding().player()) {
      return Passage.STALE_BINDING;
    }
    if (session.clearedSectors().contains(stage + "/" + sector)) {
      // 已完成的扇区不因拾取、观察而再次超时；死亡限额和护送对象仍然有效。
      var graph = state.binding().definition();
      if (graph.fatalPlayerDeaths() > 0 || !graph.defendedObjects().isEmpty()) {
        var reason = StageWaveEngine.failureWithoutDeadline(graph, room.metrics().deathCount(),
            combat.defeatedWaveNpcCounts(session));
        if (reason != StageWaveEngine.Reason.READY) {
          return Passage.RUN_CONDITION;
        }
      }
    } else {
      var held = livePassage(session, combat, state);
      if (held != Passage.READY) {
        return held;
      }
    }
    boolean current = session.stageRoom() == room && snapshot == state && state.binding().matches(session);
    return current ? Passage.READY : Passage.STALE_BINDING;
  }

  private Passage livePassage(Session session, StageCombatState combat, ClearSnapshot state) {
    if (state.guarded() && blocksClear(session, combat.defeatedWaveNpcCounts(session))) {
      return Passage.WAVE_OR_OBJECT;
    }
    if (combat.sectorAliveCount() > 0) {
      return Passage.LIVING_ACTORS;
    }
    return combat.pendingAliveCount() > 0 ? Passage.PENDING_ACTORS : Passage.READY;
  }

  public void bind(Session session, UniversalStageCatalog catalog, long now) {
    if (session.stageRoom().waves() != this || !session.channel().eventLoop().inEventLoop()) {
      throw new IllegalStateException("Wave binding requires owning room and event loop");
    }
    var previous = snapshot;
    if (previous != null && previous.binding().matches(session)) {
      if (previous.binding().definition() != catalog.stage(session.currentStage())) {
        throw new IllegalStateException("Changing a live wave catalog is not allowed");
      }
      return;
    }
    invalidate();
    String run = session.dungeonRunId();
    if (session.characterId() <= 0 || session.playerSerial() == 0 || run == null || run.isBlank()
        || session.villageEntry() || session.stageRoom().combat().hasTower()) {
      return;
    }
    var stage = catalog.stage(session.currentStage());
    if (stage == null || !stage.sectors().containsKey(session.combatSector())) {
      return;
    }
    long entry = session.stageRoom().combat().sectorEntryGeneration();
    var bound = new Binding(session, session.characterId(), session.playerSerial(), run,
        session.dungeonDifficulty(), entry, stage.id(), session.combatSector(), stage, now);
    engine = new StageWaveEngine(stage, bound.sector());
    refresh(bound);
  }

  boolean owns(StageObjectTimeline timeline) {
    return timeline != null && objects == timeline;
  }

  private void refresh(Binding bound) {
    Set<String> retired = objects == null ? Set.of() : objects.scripted();
    var fronts = engine.fronts();
    int remaining = 0;
    for (var event : bound.definition().sectors().get(bound.sector()).locations()) {
      if (event.users() == 1 && event.monsters() == 0 && !emittedLocations.contains(event.id())) {
        remaining++;
      }
    }
    snapshot = new ClearSnapshot(bound, fronts, retired, objects != null && objects.waiting(fronts), remaining);
  }

  /** 只登记实际生成的原生对象，按索引生成后又被任务场景替代的对象不获得许可。 */
  public void registerScripts(Session owner, StageActionCatalog scripts, List<Packet> packets) {
    var state = snapshot;
    if (state == null || objects != null || !state.binding().matches(owner)
        || owner.stageRoom().waves() != this || !owner.channel().eventLoop().inEventLoop()) {
      return;
    }
    var bound = state.binding();
    objects = new StageObjectTimeline(owner, scripts, () -> current(bound), () -> refresh(bound));
    objects.register(bound.definition().sectors().get(bound.sector()), packets);
    refresh(bound);
  }

  /** 回调捕捉本次实际生成的时间线；早于核实完成或之后重开的房间不能沿用。 */
  public Runnable onAllLoaded(Session owner) {
    var expected = objects;
    return () -> {
      if (expected != null && objects == expected && owner.stageRoom().waves() == this) {
        expected.loaded();
      }
    };
  }

  public void reset(Session session) {
    if (session.stageRoom().waves() != this || !session.channel().eventLoop().inEventLoop()) {
      throw new IllegalStateException("Reset requires the owning room event loop");
    }
    invalidate();
  }

  private void invalidate() {
    var previous = snapshot;
    if (previous != null) {
      deferredGuard.clearRoom(roomKey(previous.binding()));
    }
    deferredContext = null;
    deferredScheduled.set(false);
    snapshot = null;
    engine = null;
    if (objects != null) {
      objects.cancel();
      objects = null;
    }
    for (var task : pending.values()) {
      task.cancel(false);
    }
    pending.clear();
    events.clear();
    emittedLocations.clear();
  }

  private boolean current(Binding bound) {
    var state = snapshot;
    var session = bound.owner();
    if (state == null || state.binding() != bound || !bound.matches(session)
        || session.stageRoom().waves() != this || !session.channel().isActive()
        || !session.channel().eventLoop().inEventLoop()
        || session.pendingSectorName() != null || session.pendingSectorTail() != null
        || session.clearedSectors().contains(bound.stage() + "/" + bound.sector())
        || (session.gate() != null && session.gate().isOpen())) {
      return false;
    }
    var combat = session.stageRoom().combat();
    return !combat.hasTower() && !combat.settlementDone() && combat.playerSerial() == bound.player();
  }

  /** 只允许房间内已验证的业务事件触发，客户端布尔位不能进入此入口。 */
  public boolean noteEvent(Session session, String name, long now) {
    var state = snapshot;
    if (state == null || state.binding().owner() != session || !current(state.binding())) {
      return false;
    }
    var bound = state.binding();
    long elapsed = now - bound.started();
    var triggers = bound.definition().sectors().get(bound.sector()).triggers().values();
    if (elapsed < 0 || name == null || name.isBlank()
        || triggers.stream().noneMatch(t -> name.equals(t.condition().startEvent()))) {
      return false;
    }
    boolean added = events.putIfAbsent(name, elapsed) == null;
    if (added) {
      scheduleDeferredReevaluation(session, bound);
    }
    return added;
  }

  /** 只重算已确认的门或初始出生点；会话内的展示坐标只能否决，不能单独构成判定。 */
  public int serverLanding(GameContext context, Session session) {
    var state = snapshot;
    if (state == null || state.binding().owner() != session || !current(state.binding())) {
      return 0;
    }
    var bound = state.binding();
    var locations = bound.definition().sectors().get(bound.sector()).locations();
    if (locations.isEmpty() || emittedLocations.size() == locations.size()) {
      return 0;
    }
    var target = session.stageRoom().transfers().confirmedTarget(session);
    float[] expected;
    if (target != null) {
      var destination = new StageInfoDao.Destination(target.stage(), target.sector(), target.gate());
      expected = context.stageInfos().spawn(destination);
    } else if (bound.sector().equals(bound.definition().start())) {
      expected = context.stageInfos().startingPosition(bound.stage());
    } else {
      return 0;
    }
    var scene = session.scenePosition();
    if (scene == null || scene.length < 3 || expected == null || expected.length < 3
        || !sameLanding(scene, expected)) {
      return 0;
    }
    return authoritativeLocation(context, session, expected[0], expected[2]);
  }

  /** 仅接收房间移动信用已核实的平面坐标；不信任裸 0xD67A 或超速瞬移。 */
  public int onValidatedPosition(GameContext context, Session session, double x, double z) {
    if (!Double.isFinite(x) || !Double.isFinite(z)) {
      return 0;
    }
    var state = snapshot;
    if (state == null || state.binding().owner() != session || !current(state.binding())) {
      return 0;
    }
    var locations = state.binding().definition().sectors().get(state.binding().sector()).locations();
    if (locations.isEmpty() || emittedLocations.size() == locations.size()) {
      return 0;
    }
    return authoritativeLocation(context, session, x, z);
  }

  static boolean sameLanding(float[] scene, float[] expected) {
    // World positions are serialized as floats. Allow round-trip noise, never an unconfirmed landing.
    for (int axis = 0; axis < 3; axis++) {
      float value = expected[axis];
      if (!Float.isFinite(scene[axis]) || !Float.isFinite(value)
          || Math.abs((double) scene[axis] - value) > Math.min(0.01, Math.max(0.0001, 4 * Math.ulp(value)))) {
        return false;
      }
    }
    return true;
  }

  /** 仅接收服务端形成的坐标，不能由移动上报、0xD67A 自报名称或净荷直接调用。 */
  int authoritativeLocation(GameContext context, Session session, double x, double z) {
    var state = snapshot;
    if (state == null || state.binding().owner() != session || !current(state.binding())) {
      return 0;
    }
    var bound = state.binding();
    if (context.stageInfos().catalog().stage(bound.stage()) != bound.definition()
        || sectorFailed(bound)) {
      return 0;
    }
    int delivered = 0;
    for (var event : bound.definition().sectors().get(bound.sector()).locations()) {
      if (event.contains(x, z) && !emittedLocations.contains(event.id())) {
        delivered += location(context, bound, event, x, z);
      }
    }
    return delivered;
  }

  private boolean sectorFailed(Binding bound) {
    var session = bound.owner();
    var room = session.stageRoom();
    return StageWaveEngine.failure(
        bound.definition(), bound.sector(), System.nanoTime() - bound.started(),
        room.metrics().deathCount(), room.combat().defeatedWaveNpcCounts(session))
        != StageWaveEngine.Reason.READY;
  }

  private int location(
      GameContext context, Binding bound, StageGraph.LocationEffect event, double x, double z) {
    if (sectorFailed(bound)) {
      return 0;
    }
    List<WaveSpawner.WaveNpc> actors;
    try (var connection = context.database().open()) {
      actors = context.stageInfos().verifiedLocation(connection, bound.stage(), bound.sector(), event, x, z);
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot verify sector location event " + event.id(), failure);
    }
    if (actors.isEmpty() || !current(bound) || sectorFailed(bound) || !emittedLocations.add(event.id())) {
      return 0;
    }
    try (var batch = context.writeBatch(bound.owner())) {
      for (var actor : actors) {
        emit(context, bound, actor, null);
      }
      refresh(bound);
      return actors.size();
    } catch (RuntimeException failure) {
      invalidate();
      bound.owner().channel().close();
      throw failure;
    }
  }

  public int confirmedLocationCount(Session session) {
    var state = snapshot;
    if (state == null || state.binding().owner() != session || !current(state.binding())) {
      return 0;
    }
    return emittedLocations.size();
  }

  public void handle(GameContext context, Session session, Packet request) {
    var key = StageWaveProtocol.request(request);
    var state = snapshot;
    if (key == null || state == null || state.binding().owner() != session || !current(state.binding())) {
      return;
    }
    var bound = state.binding();
    if (context.stageInfos().catalog().stage(bound.stage()) != bound.definition()) {
      return;
    }
    if (!pending.containsKey(key)) {
      attempt(context, bound, key, true);
    }
  }

  private void attempt(GameContext context, Binding bound, Key key, boolean notifyFailure) {
    var session = bound.owner();
    var group = context.stageInfos().waveGroup(bound.stage(), bound.sector(), key.group(), key.info());
    if (group == null) {
      if (notifyFailure) {
        context.sendPacket(session, StageWaveProtocol.failure(key, 0));
      }
      return;
    }
    var combat = session.stageRoom().combat();
    int alive = Math.addExact(combat.sectorAliveCount(), combat.pendingAliveCount());
    boolean quest = questActive(context, bound.character(), group.trigger.condition().quest());
    var facts = new StageWaveEngine.Facts(
        System.nanoTime() - bound.started(), alive, session.stageRoom().metrics().deathCount(),
        combat.defeatedWaveNpcCounts(session), quest, events, snapshot.scripted());
    var plan = engine.plan(key, facts, () -> ThreadLocalRandom.current().nextDouble());
    if (plan.retryAfterNanos() > 0) {
      schedule(context, bound, key, plan.retryAfterNanos());
    } else if (!plan.ready()) {
      if (deferredGuard.recordDeferredWave(roomKey(bound), key, plan.reason())) {
        deferredContext = context;
      }
      if (notifyFailure) {
        context.sendPacket(session, StageWaveProtocol.failure(key, engine.completed(key)));
      }
    } else {
      publish(context, bound, group, plan);
    }
  }

  private boolean hasDeferredWaves(Binding bound) {
    return deferredContext != null && deferredGuard.pendingCount(roomKey(bound)) > 0;
  }

  private static String roomKey(Binding bound) {
    return bound.run() + "/" + bound.sector();
  }

  private void scheduleDeferredReevaluation(Session session, Binding bound) {
    var context = deferredContext;
    var channel = session.channel();
    if (context == null || channel == null || !channel.isActive()
        || deferredGuard.pendingCount(roomKey(bound)) == 0
        || !deferredScheduled.compareAndSet(false, true)) {
      return;
    }
    try {
      channel.eventLoop().execute(() -> runDeferredReevaluation(context, bound));
    } catch (RejectedExecutionException closing) {
      deferredScheduled.set(false);
    }
  }

  private void runDeferredReevaluation(GameContext context, Binding bound) {
    deferredScheduled.set(false);
    if (!current(bound)) {
      return;
    }
    deferredGuard.reevaluateDeferredWaves(roomKey(bound), key -> {
      if (current(bound) && !pending.containsKey(key)) {
        attempt(context, bound, key, false);
      }
    });
  }

  private static boolean questActive(GameContext context, int character, String quest) {
    if (quest.isEmpty()) {
      return true;
    }
    String state = context.quests().stateOf(character, quest);
    return QuestDao.ACCEPTED.equals(state) || QuestDao.COMPLETABLE.equals(state);
  }

  private void schedule(GameContext context, Binding bound, Key key, long delay) {
    var loop = bound.owner().channel().eventLoop();
    var next = loop.schedule(() -> {
      var state = snapshot;
      if (state == null || state.binding() != bound) {
        return;
      }
      pending.remove(key);
      if (current(bound)) {
        attempt(context, bound, key, true);
      }
    }, delay, TimeUnit.NANOSECONDS);
    pending.put(key, next);
  }

  private void emit(GameContext context, Binding bound, WaveSpawner.WaveNpc npc, String predecessor) {
    var session = bound.owner();
    var room = session.stageRoom();
    var combat = room.combat();
    int serial = room.waveSerials().next();
    byte[] payload = WaveSpawner.buildCreateNpc(npc, serial, bound.player());
    context.sendPacket(session, new Packet(0x6D54, payload));
    if (!session.channel().isActive() || !npc.npcId.equals(session.questNpcId(serial))) {
      throw new IllegalStateException("Additional actor was not registered in the owning room");
    }
    if (predecessor != null) {
      combat.onNativeBossReplacement(serial, predecessor);
    }
    room.waveSerials().emitted(serial);
    if (objects != null) {
      objects.emitted(serial, npc.npcId, npc.action);
    }
  }

  private void publish(
      GameContext context, Binding bound, WaveSpawner.WaveGroup group, StageWaveEngine.Decision plan) {
    var session = bound.owner();
    var entries = group.pools.get(plan.pool());
    engine.commit(plan);
    try (var batch = context.writeBatch(session)) {
      for (var npc : entries) {
        emit(context, bound, npc, group.destroyedNpcId);
      }
      refresh(bound);
      context.sendPacket(session, StageWaveProtocol.success(group.trigger.key()));
    } catch (RuntimeException failure) {
      invalidate();
      session.channel().close();
      throw failure;
    }
  }
}
