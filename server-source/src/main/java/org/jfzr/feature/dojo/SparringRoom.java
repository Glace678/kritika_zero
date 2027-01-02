// 【模块职责】拥有 20 Hz 独立道场循环，先处理公开感知、固定预警、后处理教学接触。
// 【上下游】从 StockNpcDecisionBook 接受可信观察资料，向终端/工坊输出有限不可变快照。
// 【线程模型与不变量】房间创建线程独占；原表观察模式永不扣血，教学模式不连原版。
// 【修改指南】不能把动作选择距离当命中半径，未知原版窗口不能经道场发布给游戏会话。
package org.jfzr.feature.dojo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.feature.dojo.DojoSpace.Point;
import org.jfzr.feature.dojo.TieredMonsterBrain.Profile;
import org.jfzr.feature.dojo.TieredMonsterBrain.Role;

public final class SparringRoom {
  public enum Mode {
    STOCK_OBSERVE,
    AUTHORED_PRACTICE
  }

  private DojoReplayCapture replay;

  public static final long STEP_NANOS = 50_000_000L;
  final Thread owner = Thread.currentThread();
  final List<TieredMonsterBrain> mobs = new ArrayList<>();
  final ArrayDeque<Map<String, Object>> history = new ArrayDeque<>();
  final DojoSpace space = new DojoSpace();
  final DojoPlayerState player = new DojoPlayerState();
  final Mode mode;
  final int level;
  long tick;
  int cursor, peakTokens;
  double minimumGap = Double.POSITIVE_INFINITY;

  public SparringRoom(int level, Mode mode) {
    TieredMonsterBrain.Perception.at(level, 1);
    this.level = level;
    this.mode = java.util.Objects.requireNonNull(mode);
  }

  void owner() {
    if (Thread.currentThread() != owner) {
      throw new IllegalStateException("practice owner thread required");
    }
  }

  public void initialPlayer(double x, double y, double z) {
    owner();
    var initial = new Point(x, y, z);
    if (tick != 0 || !space.free(initial, initial, .28)) {
      throw new IllegalStateException("invalid initial practice point");
    }
    player.at = initial;
  }

  public int spawn(StockNpcDecisionBook.Actor actor, boolean ranged, double x, double y, double z) {
    return spawn(actor, ranged, x, y, z, null);
  }

  int spawn(StockNpcDecisionBook.Actor actor, boolean ranged, double x, double y, double z,
      org.jfzr.combat.NativeNpcActionClock clocks) {
    owner();
    if (mobs.size() >= 12) {
      throw new IllegalStateException("maximum 12 practice NPCs");
    }
    var profile = Profile.from(actor);
    var point =
        MonsterSpatialSlotter.spawn(
            mobs, space, new Point(x, y, z), profile.radius(), profile.height());
    int id = mobs.size() + 1;
    Role role = ranged ? Role.REAR : Role.FRONT;
    var mob = new TieredMonsterBrain(id, level, profile, role, point);
    if (clocks != null) {
      var files = actor.references().stream().filter(StockNpcDecisionBook.ActionFile::looseExact)
          .map(StockNpcDecisionBook.ActionFile::path).distinct().toList();
      mob.nativeCues = clocks.actions(actor.actionList(), files);
    }
    mobs.add(mob);
    measureSeparation();
    return id;
  }

  public void setWall(boolean visible) {
    owner();
    if (!visible || space.hasWall()) {
      space.wall(visible);
      return;
    }
    space.wall(true);
    if (anyActorBlockedByWall()) {
      space.wall(false);
      throw new IllegalStateException("cannot enable wall while an actor occupies the wall area");
    }
  }

  private boolean anyActorBlockedByWall() {
    if (!space.free(player.at, player.at, .28)) {
      return true;
    }
    for (var m : mobs) {
      if (!space.free(m.at, m.at, m.profile.radius())) {
        return true;
      }
    }
    return false;
  }

  public void walk(double vx, double vz) {
    owner();
    player.controls = new Point(vx, 0, vz).limited(4);
  }

  public void guard(boolean value) {
    owner();
    if (!value || player.hp <= 0 || player.side != 0) {
      player.guard = false;
      return;
    }
    player.guard = true;
  }

  public boolean dodge(int side) {
    owner();
    return player.requestDodge(side, tick);
  }

  public boolean counter(int serial) {
    owner();
    if (mode != Mode.AUTHORED_PRACTICE
        || tick < player.readyCounter
        || tick < player.stunUntil
        || player.hp <= 0
        || player.side != 0) {
      return false;
    }
    if (serial < 1 || serial > mobs.size()) {
      return false;
    }
    var m = mobs.get(serial - 1);
    if (m.plan == null || m.at.distance(player.at) > 2.2 || !space.sight(m.at, player.at)) {
      return false;
    }
    var old = m.plan;
    m.plan = null;
    int before = m.health;
    m.health = Math.max(0, m.health - 7);
    m.staggerUntil = tick + 12;
    player.readyCounter = tick + 10;
    var recoil = m.at.add(m.at.minus(player.at).floorUnit().times(.25));
    if (MonsterSpatialSlotter.fits(
        mobs, space, m.at, recoil, m.profile.radius(), m.profile.height(), m.serial)) {
      m.at = recoil;
    }
    event(m, "counter", "authored_guard_break", old, before, m.health);
    return true;
  }

  public void advance() {
    owner();
    tick++;
    player.step(tick, space);
    for (var m : mobs) {
      update(m);
    }
    grantTokens();
    int used = 0;
    for (var m : mobs) {
      if (m.plan != null) {
        used++;
      }
    }
    peakTokens = Math.max(peakTokens, used);
    measureSeparation();
    if (replay != null) {
      replay.observe(this);
    }
  }

  public void startReplay(java.nio.file.Path output, java.nio.file.Path zstd)
      throws java.io.IOException {
    owner();
    if (replay != null) {
      throw new IllegalStateException("a dojo recording is already open");
    }
    replay = new DojoReplayCapture(this, output, zstd);
  }

  public int finishReplay() throws java.io.IOException {
    owner();
    if (replay == null) {
      throw new IllegalStateException("there is no open dojo recording");
    }
    var sink = replay;
    replay = null;
    return sink.finish();
  }

  public void abortReplay() {
    owner();
    if (replay != null) {
      replay.abort();
      replay = null;
    }
  }

  boolean isRecording() {
    return replay != null;
  }

  private void update(TieredMonsterBrain m) {
    if (m.health <= 0) {
      return;
    }
    boolean visible = m.at.distance(player.at) <= m.profile.sight() && space.sight(m.at, player.at);
    m.observe(visible, player.at, tick);
    if (m.plan != null && m.plan.due() <= tick) {
      resolve(m);
    }
    // Remembering a last seen position is not permission to move during a successful counter.
    if (tick < m.staggerUntil) {
      return;
    }
    if (m.firstSeen >= 0 && tick - m.firstSeen >= m.policy.reaction()) {
      MonsterSpatialSlotter.advance(m, mobs, space, player.at);
    } else if (!visible
        && m.policy.level() >= 26
        && m.lastVisible != null
        && tick - m.lastSeenTick <= 20) {
      MonsterSpatialSlotter.advance(m, mobs, space, m.lastVisible);
    }
  }

  private void grantTokens() {
    if (mobs.isEmpty() || player.hp <= 0) {
      return;
    }
    int remaining = mobs.get(0).policy.tokens();
    for (var m : mobs) {
      if (m.plan != null) {
        remaining--;
      }
    }
    int origin = cursor;
    for (int step = 0; step < mobs.size() && remaining > 0; step++) {
      int i = (origin + step) % mobs.size();
      if (begin(mobs.get(i))) {
        cursor = (i + 1) % mobs.size();
        remaining--;
      }
    }
  }

  private boolean begin(TieredMonsterBrain m) {
    double distance = m.at.distance(player.at);
    if (!m.ready(tick) || distance > m.authoredRange() || !space.sight(m.at, player.at)) {
      return false;
    }
    String choice = m.profile.choose(distance, m.serial, tick);
    if (choice == null) {
      return false;
    }
    Point aim = m.policy.aim(player.at, player.velocity, player.habits.bias());
    var cue = m.nativeCues.get(choice);
    long windup = Math.max(1L, cue == null ? m.policy.windup() : cue.launchTicks(STEP_NANOS));
    var plan = new TieredMonsterBrain.Plan(tick, tick + windup, choice, aim);
    m.plan = plan;
    event(m, "telegraph", "ring_and_chime_requested", plan, player.hp, player.hp);
    return true;
  }

  private void resolve(TieredMonsterBrain m) {
    var plan = m.plan;
    m.plan = null;
    var cue = m.nativeCues.get(plan.originalChoice());
    m.readyAt = cue == null ? tick + m.policy.recovery() : plan.begin() + cue.endTicks(STEP_NANOS);
    String reason = outcome(m, plan);
    int before = player.hp;
    if (reason.equals("authored_hit")) {
      player.hurt(9, m.at, tick, space);
    }
    event(m, "resolve", reason, plan, before, player.hp);
  }

  private String outcome(TieredMonsterBrain m, TieredMonsterBrain.Plan plan) {
    if (!space.sight(m.at, player.at)) {
      return "occluded";
    }
    if (m.at.distance(player.at) > m.authoredRange()) {
      return "outside_distance";
    }
    if (player.at.distance(plan.aim()) > .82) {
      return "left_marked_area";
    }
    if (mode == Mode.STOCK_OBSERVE) {
      return "unverified_stock_window_no_damage";
    }
    String defense = player.defense(tick);
    if (!defense.equals("open")) {
      return defense;
    }
    return "authored_hit";
  }

  private void measureSeparation() {
    for (int i = 0; i < mobs.size(); i++) {
      var a = mobs.get(i);
      for (int j = i + 1; j < mobs.size(); j++) {
        measurePair(a, mobs.get(j));
      }
    }
  }

  private void measurePair(TieredMonsterBrain a, TieredMonsterBrain b) {
    if (a.health <= 0
        || b.health <= 0
        || MonsterSpatialSlotter.verticalGap(a.at, a.profile.height(), b)) {
      return;
    }
    double distance = Math.hypot(a.at.x() - b.at.x(), a.at.z() - b.at.z());
    minimumGap = Math.min(minimumGap, distance - a.profile.radius() - b.profile.radius());
  }

  private void event(
      TieredMonsterBrain m,
      String kind,
      String why,
      TieredMonsterBrain.Plan plan,
      int before,
      int after) {
    var item = new LinkedHashMap<String, Object>();
    item.put("tick", tick);
    item.put("serial", m.serial);
    item.put("kind", kind);
    item.put("why", why);
    item.put("stock_choice", plan.originalChoice());
    var cue = m.nativeCues.get(plan.originalChoice());
    item.put("timing_source", cue == null ? "practice_policy" : "registered_xml_unit_speed");
    if (cue != null) {
      item.put("source_projectile", cue.projectile());
      item.put("native_launch_ns", cue.launchNanos());
      item.put("native_clip_ns", cue.endNanos());
    }
    item.put("begin", plan.begin());
    item.put("due", plan.due());
    item.put("aim", point(plan.aim()));
    item.put("player_at", point(player.at));
    item.put("player_velocity", point(player.velocity));
    item.put("hp_before", before);
    item.put("hp_after", after);
    item.put("player_stun_until", player.stunUntil);
    item.put("npc_stagger_until", m.staggerUntil);
    if (history.size() == 128) {
      history.removeFirst();
    }
    history.addLast(Map.copyOf(item));
  }

  static List<Double> point(Point p) {
    return List.of(p.x(), p.y(), p.z());
  }

  public Map<String, Object> snapshot() {
    owner();
    return DojoSnapshot.read(this);
  }
}
