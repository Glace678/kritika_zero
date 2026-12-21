/* 【模块职责】维护 60 Hz 双人练习房间、九帧有限回溯、优先闪避和共享顿帧。这里只消费已核定的本地输入。
 * 【上游入口与下游输出】房间所有者按固定席位调用 advance，获准修正才调用 correct，history 写只读帧副本。
 * 【线程模型与不变量】单房间单写者，身份一经绑定不可更换，32 个环槽完整保留自身回溯所需的历史。
 * 【安全修改指南（供人类与轻量 AI 阅读）】未绑定协议、职业配置或真实存档。改规则后须重跑四路逐帧对账。
 */

package org.jfzr.pvp.arena;

import static org.jfzr.pvp.arena.DuelFrame.*;

public final class DuelTimeline {
  public static final int SKILL = 1;
  public static final int DODGE = 2;
  public static final int PARRY = 4;
  public static final int BURST = 8;
  public static final int BYTES = 304;
  public static final int MAX_REWIND = 9;
  public static final int WINDOW = 32;
  private static final int DAY = 24 * 3600 * 60;
  private final DuelFrame[] ring = new DuelFrame[WINDOW];
  private long current;

  public DuelTimeline(long firstUid, long secondUid) {
    if (firstUid <= 0 || secondUid <= 0 || firstUid == secondUid) {
      throw new IllegalArgumentException("two distinct positive seat owners required");
    }
    for (int index = 0; index < WINDOW; ++index) {
      ring[index] = new DuelFrame(firstUid, secondUid);
    }
  }

  // 双轴只接受 -1、0、1；时间采样来自房间本地测量，零字是静止且不触发动作。
  public static int input(int x, int z, int buttons, int rttMillis, int interpolationMillis) {
    if (x < -1 || x > 1 || z < -1 || z > 1 || (buttons & ~15) != 0) {
      throw new IllegalArgumentException("invalid motion or action");
    }
    if (rttMillis < 0 || rttMillis > 2000 || interpolationMillis < 0 || interpolationMillis > 100) {
      throw new IllegalArgumentException("invalid time sample");
    }
    int packedX = x < 0 ? 2 : x;
    int packedZ = z < 0 ? 2 : z;
    int axes = packedX | (packedZ << 2);
    return axes | (buttons << 4) | (rttMillis << 8) | (interpolationMillis << 19);
  }

  private static boolean valid(int word) {
    return (word & 3) != 3
        && (word & 12) != 12
        && ((word >>> 8) & 2047) <= 2000
        && (word >>> 19) <= 100;
  }

  private DuelFrame slot(long tick) {
    return ring[(int) tick & (WINDOW - 1)];
  }

  public long tick() {
    return current;
  }

  /** 只返回现时两席之一的生命值，不公开环槽或持有者引用。 */
  int health(long owner) {
    DuelFrame frame = slot(current);
    if (frame.left.uid == owner) {
      return frame.left.state[HP];
    }
    if (frame.right.uid == owner) {
      return frame.right.state[HP];
    }
    throw new IllegalArgumentException("unknown practice seat");
  }

  void observeStyle(PracticeStyle left, PracticeStyle right) {
    DuelFrame frame = slot(current);
    left.observe(current, frame.left.state[EVENT]);
    right.observe(current, frame.right.state[EVENT]);
  }

  // 仅同包、自建双席练习时间轴可复制已生成的帧。没有外部快照反序列化入口。
  void copyTrusted(long tick, DuelFrame dst) {
    if (tick < 0 || tick > current || current - tick >= WINDOW) {
      throw new IllegalArgumentException("practice ring slot gone");
    }
    dst.copyTrusted(slot(tick));
  }

  void restoreTrusted(DuelFrame[] storage, long target) {
    long first = Math.max(0, target - WINDOW + 1);
    for (long tick = first; tick <= target; tick++) {
      DuelFrame f = storage[(int) (tick % storage.length)];
      if (f.tick != tick || f.left.uid != ring[0].left.uid || f.right.uid != ring[0].right.uid) {
        throw new IllegalArgumentException("missing earlier local practice context");
      }
    }
    for (long tick = first; tick <= target; tick++) {
      slot(tick).copyTrusted(storage[(int) (tick % storage.length)]);
    }
    current = target;
  }

  public int snapshot(byte[] dst, int offset) {
    return history(current, dst, offset);
  }

  public int history(long tick, byte[] dst, int offset) {
    if (tick < 0 || tick > current || current - tick >= WINDOW) {
      return 0;
    }
    return slot(tick).write(dst, offset);
  }

  public boolean advance(int firstInput, int secondInput) {
    if (!valid(firstInput) || !valid(secondInput) || current >= DAY) {
      return false;
    }
    step(firstInput, secondInput);
    return true;
  }

  // 只改所属席位指定帧，后继每个旧环槽的输入在覆盖前先按值取出。
  public boolean correct(long tick, long uid, int input) {
    if (tick < 1 || tick > current || current - tick > MAX_REWIND || !valid(input)) {
      return false;
    }
    DuelFrame first = slot(tick);
    if (uid != first.left.uid && uid != first.right.uid) {
      return false;
    }
    long last = current;
    current = tick - 1;
    for (long at = tick; at <= last; ++at) {
      DuelFrame old = slot(at);
      int left = at == tick && uid == old.left.uid ? input : old.left.state[WORD];
      int right = at == tick && uid == old.right.uid ? input : old.right.state[WORD];
      step(left, right);
    }
    return true;
  }

  private void step(int a, int b) {
    DuelFrame next = slot(current + 1);
    next.resume(slot(current), a, b);
    current++;
    if (next.left.state[HP] == 0 || next.right.state[HP] == 0) {
      return;
    }
    if (escape(next)) {
      return;
    }
    prepare(next.left, next.counts);
    prepare(next.right, next.counts);
    DuelMotion.move(next);
    boolean first = eligible(next, true);
    boolean second = eligible(next, false);
    if (first) {
      score(next.left, next.right, next.counts);
    }
    if (second) {
      score(next.right, next.left, next.counts);
    }
  }

  private static boolean requested(Actor actor) {
    int[] s = actor.state;
    boolean ready = s[GAUGE] >= 28 && s[USES] < 2 && s[BURST_WAIT] == 0;
    return actor.button(BURST) && ready && (s[LOSS] > MAX_HP * 28 / 100 || s[COMBO] > 10);
  }

  private static void resetDistance(Actor actor, boolean used, double x, int[] counts) {
    int[] s = actor.state;
    actor.x = x;
    actor.y = 0;
    actor.z = 0;
    actor.vx = 0;
    actor.vy = 0;
    actor.vz = 0;
    s[STOP] = 0;
    s[COMBO] = 0;
    s[LIFE] = 0;
    s[LOSS] = 0;
    s[DASH] = 0;
    s[GUARD] = 0;
    s[ARMOR] = 0;
    if (used) {
      s[GAUGE] = 0;
      s[USES]++;
      s[BURST_WAIT] = 45 * 60;
      s[EVENT] = ESCAPE;
      counts[ESCAPES]++;
    }
  }

  private static boolean escape(DuelFrame next) {
    boolean left = requested(next.left);
    boolean right = requested(next.right);
    if (!left && !right) {
      return false;
    }
    resetDistance(next.left, left, -2.0, next.counts);
    resetDistance(next.right, right, 2.0, next.counts);
    return true;
  }

  private static void prepare(Actor actor, int[] counts) {
    int[] s = actor.state;
    if (s[STOP] > 0) {
      s[EVENT] |= FROZEN;
      s[STOP]--;
      counts[STOPS]++;
      return;
    }
    s[ACTION]++;
    s[ARMOR] = 0;
    s[MP] = StrictMath.min(100, s[MP] + 1);
    s[DASH] = StrictMath.max(0, s[DASH] - 1);
    s[GUARD] = StrictMath.max(0, s[GUARD] - 1);
    s[COOLDOWN] = StrictMath.max(0, s[COOLDOWN] - 1);
    s[DASH_WAIT] = StrictMath.max(0, s[DASH_WAIT] - 1);
    s[BURST_WAIT] = StrictMath.max(0, s[BURST_WAIT] - 1);
    if (s[LIFE] > 0 && --s[LIFE] == 0) {
      s[COMBO] = 0;
      s[LOSS] = 0;
    }
    if (s[DASH_WAIT] == 0 && actor.button(DODGE | PARRY)) {
      if (actor.button(DODGE)) {
        s[DASH] = 5;
      } else {
        s[GUARD] = 3;
      }
      s[DASH_WAIT] = 24;
    }
    if (!actor.protectedNow() && actor.button(SKILL) && s[COOLDOWN] == 0 && s[MP] >= 10) {
      s[EVENT] |= CAST;
      s[COOLDOWN] = 8;
      s[ARMOR] = 1;
      s[MP] -= 10;
      counts[CASTS]++;
    }
  }

  private boolean eligible(DuelFrame next, boolean left) {
    Actor source = left ? next.left : next.right;
    Actor target = left ? next.right : next.left;
    if ((source.state[EVENT] & CAST) == 0) {
      return false;
    }
    long start = current - source.state[LAG];
    boolean overlap = false;
    boolean protectedSeat = false;
    for (long at = current; at >= start; --at) {
      DuelFrame now = slot(at);
      if (((now.left.state[EVENT] | now.right.state[EVENT]) & ESCAPE) != 0) {
        break;
      }
      Actor opponent = left ? now.right : now.left;
      protectedSeat |= opponent.protectedNow();
      DuelFrame previous = at > start ? slot(at - 1) : now;
      overlap |= DuelMotion.overlap(previous, now);
    }
    if (overlap && protectedSeat) {
      target.state[EVENT] |= EVADE;
      next.counts[EVADES]++;
    }
    return overlap && !protectedSeat;
  }

  private static void score(Actor source, Actor target, int[] counts) {
    int[] defender = target.state;
    int lost = StrictMath.min(defender[HP], StrictMath.min(600, MAX_LOSS - defender[LOSS]));
    if (lost < 600 && defender[HP] >= 600) {
      defender[EVENT] |= CAPPED;
      counts[CAPS]++;
    }
    if (lost <= 0) {
      return;
    }
    source.state[EVENT] |= SCORE;
    source.state[STOP] = StrictMath.max(3, source.state[STOP]);
    defender[STOP] = StrictMath.max(5, defender[STOP]);
    defender[HP] -= lost;
    defender[LOSS] += lost;
    defender[COMBO]++;
    defender[LIFE] = 45;
    int credit = (lost * 100) / MAX_HP + (target.y > 0 ? 1 : 0);
    defender[GAUGE] = StrictMath.min(28, defender[GAUGE] + credit);
    if (defender[ARMOR] == 0 && !target.held()) {
      target.vy = 2.4;
    }
    counts[SCORES]++;
  }
}
