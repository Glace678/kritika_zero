// 【模块职责】在普通单人房间维护一项有启动延迟、死亡清除、限一层的已付费技能祝福。
// 【上游入口与下游输出】真实 SkillCast 成功后入队；到点生成属性包，结算读取同一临时投影。
// 【线程模型与不变量】房间锁保护状态；角色事件循环发布，旧场次或旧计时器不能作用到重登后的角色。
// 【安全修改指南（供人类与轻量 AI 阅读）】绝不能接收客户端增量；装备底值不写回，过期从当前装备重算。
package org.jfzr.combat;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class SkillBlessings {
  private static final String VERIFY = """
      SELECT c.class_id, c.level, k.level FROM game_character c JOIN account a ON a.id=c.account_id
        JOIN character_skill k ON k.character_id=c.id
       WHERE c.id=? AND a.login=? AND k.skill_id=? AND c.delete_at IS NULL AND EXISTS (
             SELECT 1 FROM StageInfo s WHERE s.Id=? GROUP BY s.Id
             HAVING COUNT(*)=1 AND MAX(s.StageType)='STAGE'
                AND MAX(COALESCE(s.IsPractice,'false'))='false'
                AND MAX(COALESCE(s.Practice_Enable,'false'))='false')
      """;

  private static final ConcurrentHashMap<Integer, Set<SkillBlessings>> ACTIVE =
      new ConcurrentHashMap<>();

  private final StageCombatState room;
  private final Session actor;
  private final int owner;
  private final String account;
  private final String stage;
  private final String run;
  private final int difficulty;
  private Effect current;
  private ScheduledFuture<?> timer;
  private boolean applied;
  private volatile boolean invalidated;

  private record Effect(int serial, long start, long end, Map<String, Double> changes,
      SkillBuffBadge badge, Consumer<Packet> send, Database db, SkillBlessingBook.Row rule) {}

  public SkillBlessings(StageCombatState room, Session actor) {
    this.room = room;
    this.actor = actor;
    owner = actor.characterId();
    account = actor.account();
    stage = actor.currentStage();
    run = actor.dungeonRunId();
    difficulty = actor.dungeonDifficulty();
  }

  public void paid(Database db, Path resources, Session player, SkillCast.Contact contact,
      SkillBlessingBook book, long now, Consumer<Packet> send) {
    if (player != actor || contact == null || book == null || send == null) {
      return;
    }
    if (current != null) {
      if (now - current.end() < 0) {
        return;
      }
      clear();
    }
    var entry = book.find(db, resources, contact.skillId());
    int serial = actor.playerSerial();
    if (entry == null || !bound(serial) || !living() || !permitted(db, entry.rule())) {
      return;
    }
    // Use the nominal animation clock. No unverified client speed or timestamp is an authority.
    long start = now + (long) Math.ceil(entry.rule().delay() * 1e9);
    long end = start + (long) Math.ceil(entry.rule().seconds() * 1e9);
    int key = room.reserveBlessingSerial(serial);
    if (key <= 0) {
      return;
    }
    if (current != null) {
      clear();
    }
    var badge = SkillBuffBadge.issue(key, serial, run, entry.rule());
    invalidated = false;
    current = new Effect(serial, start, end, entry.changes(), badge, send, db, entry.rule());
    register();
    schedule(current, start);
  }

  public static void clearForCharacter(int characterId) {
    if (characterId <= 0) {
      return;
    }
    Set<SkillBlessings> active = ACTIVE.get(characterId);
    if (active == null || active.isEmpty()) {
      return;
    }
    for (SkillBlessings blessing : List.copyOf(active)) {
      blessing.invalidateAndClear();
    }
  }

  static int activeCount(int characterId) {
    Set<SkillBlessings> active = ACTIVE.get(characterId);
    return active == null ? 0 : active.size();
  }

  private void register() {
    if (owner <= 0) {
      return;
    }
    ACTIVE.compute(owner, (id, existing) -> {
      Set<SkillBlessings> set = existing != null ? existing : ConcurrentHashMap.newKeySet();
      set.add(this);
      return set;
    });
  }

  private void unregister() {
    if (owner <= 0) {
      return;
    }
    ACTIVE.computeIfPresent(owner, (id, existing) -> {
      existing.remove(this);
      return existing.isEmpty() ? null : existing;
    });
  }

  private void invalidateAndClear() {
    invalidated = true;
    var channel = actor.channel();
    if (channel == null || channel.eventLoop().inEventLoop()) {
      synchronized (room) {
        clear();
      }
      return;
    }
    try {
      channel.eventLoop().execute(() -> {
        synchronized (room) {
          clear();
        }
      });
    } catch (java.util.concurrent.RejectedExecutionException closing) {
      synchronized (room) {
        clear();
      }
    }
  }

  private boolean permitted(Database db, SkillBlessingBook.Row rule) {
    if (!db.solo().enabled()) {
      return false;
    }
    try (var connection = db.open(); var query = connection.prepareStatement(VERIFY)) {
      query.setInt(1, owner);
      query.setString(2, account);
      query.setString(3, rule.skill());
      query.setString(4, stage);
      try (var rows = query.executeQuery()) {
        if (!rows.next() || rows.getInt(1) != rule.classId()) {
          return false;
        }
        int level = rows.getInt(2);
        int learned = rows.getInt(3);
        long needed = rule.minLv() + (learned - 1L) * rule.stepLv();
        return learned >= 1 && learned <= rule.maxLv() && level >= needed && !rows.next();
      }
    } catch (java.sql.SQLException missingProjection) {
      org.slf4j.LoggerFactory.getLogger(SkillBlessings.class).warn("[blessings] eligibility unavailable");
      return false;
    }
  }

  private boolean bound(int serial) {
    var channel = actor.channel();
    return channel != null && channel.isActive() && channel.eventLoop().inEventLoop()
        && actor.stage() == Stage.GAME && actor.stageRoom().combat() == room
        && serial > 0 && actor.playerSerial() == serial && owner > 0 && actor.characterId() == owner
        && account != null && !account.isBlank() && account.equals(actor.account())
        && stage != null && !stage.isBlank() && stage.equals(actor.currentStage())
        && run != null && !run.isBlank() && run.equals(actor.dungeonRunId())
        && difficulty == actor.dungeonDifficulty() && !actor.villageEntry()
        && !actor.shutdownRequested() && !actor.switchChannelRequested();
  }

  private boolean living() {
    double hp = actor.combatPlayerHp();
    return Double.isFinite(hp) && (hp > 0.0 || hp == -1.0) && !room.settlementDone();
  }

  private void schedule(Effect effect, long deadline) {
    long delay = Math.max(0, deadline - System.nanoTime());
    try {
      timer = actor.channel().eventLoop().schedule(() -> tick(effect), delay, TimeUnit.NANOSECONDS);
    } catch (java.util.concurrent.RejectedExecutionException closing) {
      clear();
    }
  }

  /** A native cue may service a due grant. It never schedules one or selects its parameters. */
  public void observe(Session player, Packet packet) {
    var pending = current;
    if (pending == null || applied || actor != player || !bound(pending.serial())) {
      return;
    }
    long now = System.nanoTime();
    if (now - pending.start() < 0 || now - pending.end() >= 0 || !pending.badge().describes(packet)) {
      return;
    }
    if (timer != null) {
      timer.cancel(false);
      timer = null;
    }
    tick(pending);
  }

  private void tick(Effect expected) {
    synchronized (room) {
      if (current != expected) {
        return;
      }
      long now = System.nanoTime();
      if (invalidated || !bound(expected.serial()) || !living() || now - expected.end() >= 0) {
        clear();
        return;
      }
      if (now - expected.start() < 0) {
        schedule(expected, expected.start());
        return;
      }
      if (!applied && !permitted(expected.db(), expected.rule())) {
        clear();
        return;
      }
      schedule(expected, expected.end());
      if (current == expected && !applied) {
        Packet badge = expected.badge().attach(expected.end() - now);
        applied = true;
        expected.send().accept(badge);
        if (current == expected && applied) {
          publish(expected, now);
        }
      }
    }
  }

  public void clear() {
    var prior = current;
    boolean notify = applied;
    current = null;
    applied = false;
    invalidated = false;
    unregister();
    if (timer != null) {
      timer.cancel(false);
      timer = null;
    }
    if (notify && prior != null && bound(prior.serial())) {
      prior.send().accept(prior.badge().detach());
      publish(prior, System.nanoTime());
    }
  }

  private void publish(Effect effect, long now) {
    var values = panel(actor, now);
    var changed = new LinkedHashMap<String, Double>();
    for (String key : effect.changes().keySet().stream().sorted().toList()) {
      changed.put(key, values.getOrDefault(key, 0d));
    }
    effect.send().accept(new Packet(8730, StatusBundleCodec.build(effect.serial(), changed)));
  }

  public Map<String, Double> panel(Session player, long now) {
    var base = player.actorStatusValues();
    var effect = current;
    if (player != actor || effect == null || invalidated || !applied
        || !bound(effect.serial()) || !living() || now - effect.end() >= 0) {
      return base;
    }
    var result = new HashMap<>(base);
    for (var delta : effect.changes().entrySet()) {
      double value = base.getOrDefault(delta.getKey(), 0d) + delta.getValue();
      if (!Double.isFinite(value)) {
        return base;
      }
      result.put(delta.getKey(), value);
    }
    return Map.copyOf(result);
  }
}
