/*
 * 【模块职责】按房间、角色、局号、难度和扇区绑定波次，控制分批下发、纯时间等待和旧回调失效。
 * 【上游入口与下游输出】StageBusinessFrames 注册初始对象，GameHandler 委派 0x59CB；实际走 GameContext 出站。
 * 【线程模型与不变量】Netty 事件循环单写；战斗锁内仅读已发布的不可变前沿，不申请其他锁、不读库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改变生命周期或回执时同步扩展 StageWaveRegression 的转场与重进用例。
 */
package org.jfzr.world.stage;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.world.stage.StageGraph.Key;

public final class StageWaveRuntime {
  private record Binding(
      Session owner, int character, int player, String run, int difficulty, String stage, String sector,
      StageGraph definition, long started) {
    boolean matches(Session session) {
      return owner == session && character == session.characterId() && !session.villageEntry()
          && player == session.playerSerial() && run.equals(session.dungeonRunId())
          && difficulty == session.dungeonDifficulty() && stage.equals(session.currentStage())
          && sector.equals(session.combatSector());
    }
  }

  private record ClearSnapshot(Binding binding, List<StageWaveEngine.Front> fronts) {}

  private volatile ClearSnapshot snapshot;
  private final Map<Key, ScheduledFuture<?>> pending = new HashMap<>();
  private final Map<String, Long> events = new HashMap<>();
  private StageWaveEngine engine;

  public boolean needsClearCheck(Session session) {
    var current = snapshot;
    return current != null && !current.fronts().isEmpty() && session != null
        && session.stageRoom().waves() == this && current.binding().matches(session);
  }

  public boolean blocksClear(Session session, Map<String, Integer> deaths) {
    var current = snapshot;
    if (current == null || session == null || session.stageRoom().waves() != this
        || !current.binding().matches(session)) {
      return false;
    }
    for (var front : current.fronts()) {
      if (front.pending(deaths)) {
        return true;
      }
    }
    return false;
  }

  /** 入口与转场均由同一事件循环执行，不跨线程交还可重放的通行令牌。 */
  public boolean mayTransfer(Session session, StageCombatState combat, String stage, String sector) {
    var room = session.stageRoom();
    if (room.waves() != this || room.combat() != combat || !session.channel().isActive()
        || !session.channel().eventLoop().inEventLoop() || !java.util.Objects.equals(stage, session.currentStage())
        || !java.util.Objects.equals(sector, session.combatSector()) || session.pendingSectorName() != null
        || session.pendingSectorTail() != null || (session.gate() != null && session.gate().isOpen())) {
      return false;
    }
    var state = snapshot;
    if (session.villageEntry()) {
      return true;
    }
    if (state == null || !state.binding().matches(session) || combat.playerSerial() != state.binding().player()) {
      return false;
    }
    if (session.clearedSectors().contains(stage + "/" + sector)) {
      return session.stageRoom() == room && state == snapshot && state.binding().matches(session);
    }
    if (!state.fronts().isEmpty() && blocksClear(session, combat.defeatedWaveNpcCounts(session))) {
      return false;
    }
    if (combat.sectorAliveCount() > 0 || combat.pendingAliveCount() > 0) {
      return false;
    }
    return session.stageRoom() == room && snapshot == state && state.binding().matches(session);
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
        || session.villageEntry() || session.stageRoom().combat().tower() != null) {
      return;
    }
    var stage = catalog.stage(session.currentStage());
    if (stage == null || !stage.sectors().containsKey(session.combatSector())) {
      return;
    }
    var bound = new Binding(session, session.characterId(), session.playerSerial(), run,
        session.dungeonDifficulty(), stage.id(), session.combatSector(), stage, now);
    engine = new StageWaveEngine(stage, bound.sector());
    snapshot = new ClearSnapshot(bound, engine.fronts());
  }

  public void reset(Session session) {
    if (session.stageRoom().waves() != this || !session.channel().eventLoop().inEventLoop()) {
      throw new IllegalStateException("Reset requires the owning room event loop");
    }
    invalidate();
  }

  private void invalidate() {
    snapshot = null;
    engine = null;
    for (var task : pending.values()) {
      task.cancel(false);
    }
    pending.clear();
    events.clear();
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
    return combat.tower() == null && !combat.settlementDone() && combat.playerSerial() == bound.player();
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
    return events.putIfAbsent(name, elapsed) == null;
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
      attempt(context, bound, key);
    }
  }

  private void attempt(GameContext context, Binding bound, Key key) {
    var session = bound.owner();
    var group = context.stageInfos().waveGroup(bound.stage(), bound.sector(), key.group(), key.info());
    if (group == null) {
      context.sendPacket(session, StageWaveProtocol.failure(key, 0));
      return;
    }
    var combat = session.stageRoom().combat();
    int alive = Math.addExact(combat.sectorAliveCount(), combat.pendingAliveCount());
    boolean quest = questActive(context, bound.character(), group.trigger.condition().quest());
    var facts = new StageWaveEngine.Facts(
        System.nanoTime() - bound.started(), alive, session.stageRoom().metrics().deathCount(),
        combat.defeatedWaveNpcCounts(session), quest, events);
    var plan = engine.plan(key, facts, () -> ThreadLocalRandom.current().nextDouble());
    if (plan.retryAfterNanos() > 0) {
      schedule(context, bound, key, plan.retryAfterNanos());
    } else if (!plan.ready()) {
      context.sendPacket(session, StageWaveProtocol.failure(key, engine.completed(key)));
    } else {
      publish(context, bound, group, plan);
    }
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
        attempt(context, bound, key);
      }
    }, delay, TimeUnit.NANOSECONDS);
    pending.put(key, next);
  }

  private void publish(
      GameContext context, Binding bound, WaveSpawner.WaveGroup group, StageWaveEngine.Decision plan) {
    var session = bound.owner();
    var combat = session.stageRoom().combat();
    var entries = group.pools.get(plan.pool());
    engine.commit(plan);
    try (var batch = context.writeBatch(session)) {
      for (var npc : entries) {
        int serial = combat.nextWaveSerial();
        byte[] payload = WaveSpawner.buildCreateNpc(npc, serial, bound.player());
        context.sendPacket(session, new Packet(0x6D54, payload));
        if (!session.channel().isActive() || !npc.npcId.equals(session.questNpcId(serial))) {
          throw new IllegalStateException("Additional actor was not registered in the owning room");
        }
        combat.onNativeBossReplacement(serial, group.destroyedNpcId);
        combat.noteWaveSerial(serial);
      }
      snapshot = new ClearSnapshot(bound, engine.fronts());
      context.sendPacket(session, StageWaveProtocol.success(group.trigger.key()));
    } catch (RuntimeException failure) {
      invalidate();
      session.channel().close();
      throw failure;
    }
  }
}
