/*
 * 【模块职责】定义双人时间轴可重放状态、固定规则和小端字节契约，所有参与下一帧的数值均保存。
 * 【上游入口与下游输出】DuelTimeline 在既有环槽复制和推进，snapshot 写入调用者提供的缓冲区。
 * 【线程模型与不变量】构造 32 个环槽后不再分配帧对象；仅由房间单写者修改，不返回内部引用。
 * 【安全修改指南（供人类与轻量 AI 阅读）】字段与序号必须同步客户端，修改布局时递增标记并重新跨语言核验。
 */
package org.jfzr.pvp.arena;

final class DuelFrame {
  static final int CONTACTS = 0;
  static final int FRICTION = 1;
  static final int CASTS = 2;
  static final int SCORES = 3;
  static final int EVADES = 4;
  static final int STOPS = 5;
  static final int ESCAPES = 6;
  static final int CAPS = 7;
  static final int WALLS = 8;

  static final int HP = 0;
  static final int MP = 1;
  static final int ACTION = 2;
  static final int DASH = 3;
  static final int GUARD = 4;
  static final int ARMOR = 5;
  static final int STOP = 6;
  static final int COOLDOWN = 7;
  static final int DASH_WAIT = 8;
  static final int COMBO = 9;
  static final int LOSS = 10;
  static final int LIFE = 11;
  static final int GAUGE = 12;
  static final int BURST_WAIT = 13;
  static final int USES = 14;
  static final int EVENT = 15;
  static final int LAG = 16;
  static final int WORD = 17;

  static final int FROZEN = 1;
  static final int CAST = 2;
  static final int EVADE = 4;
  static final int SCORE = 8;
  static final int ESCAPE = 16;
  static final int CAPPED = 32;
  static final int MAX_HP = 10000;
  static final int MAX_LOSS = MAX_HP * 35 / 100;
  static final double DT = 1.0 / 60.0;

  final Actor left;
  final Actor right;
  final int[] counts = new int[9];
  long tick;

  DuelFrame(long firstUid, long secondUid) {
    left = new Actor(firstUid, -0.65);
    right = new Actor(secondUid, 0.65);
  }

  void copyTrusted(DuelFrame source) {
    tick = source.tick;
    System.arraycopy(source.counts, 0, counts, 0, counts.length);
    left.copyTrusted(source.left);
    right.copyTrusted(source.right);
  }

  void resume(DuelFrame previous, int firstWord, int secondWord) {
    tick = previous.tick + 1;
    System.arraycopy(previous.counts, 0, counts, 0, counts.length);
    left.resume(previous.left, firstWord, tick);
    right.resume(previous.right, secondWord, tick);
  }

  static final class Actor {
    final long uid;
    final int[] state = new int[18];
    double x;
    double z;
    double y;
    double vx;
    double vz;
    double vy;

    Actor(long id, double startX) {
      uid = id;
      x = startX;
      state[HP] = MAX_HP;
      state[MP] = 100;
    }

    void copyTrusted(Actor prior) {
      x = prior.x;
      z = prior.z;
      y = prior.y;
      vx = prior.vx;
      vz = prior.vz;
      vy = prior.vy;
      System.arraycopy(prior.state, 0, state, 0, state.length);
    }

    void resume(Actor prior, int word, long tick) {
      copyTrusted(prior);
      state[WORD] = word;
      state[EVENT] = 0;
      int rtt = (word >>> 8) & 2047;
      int interpolation = word >>> 19;
      int lag = ((rtt + 2 * interpolation) * 60) / 2000;
      state[LAG] = (int) StrictMath.min(tick, StrictMath.min(DuelTimeline.MAX_REWIND, lag));
    }

    boolean held() {
      return (state[EVENT] & FROZEN) != 0;
    }

    boolean protectedNow() {
      return state[DASH] != 0 || state[GUARD] != 0;
    }

    boolean button(int mask) {
      return ((state[WORD] >>> 4) & mask) != 0;
    }
  }

  private static int put(byte[] dst, int at, long value, int width) {
    for (int i = 0; i < width; ++i) {
      dst[at + i] = (byte) (value >>> (8 * i));
    }
    return at + width;
  }

  private static int writeActor(Actor actor, byte[] dst, int at) {
    int offset = put(dst, at, actor.uid, 8);
    offset = put(dst, offset, Double.doubleToRawLongBits(actor.x), 8);
    offset = put(dst, offset, Double.doubleToRawLongBits(actor.z), 8);
    offset = put(dst, offset, Double.doubleToRawLongBits(actor.y), 8);
    offset = put(dst, offset, Double.doubleToRawLongBits(actor.vx), 8);
    offset = put(dst, offset, Double.doubleToRawLongBits(actor.vz), 8);
    offset = put(dst, offset, Double.doubleToRawLongBits(actor.vy), 8);
    for (int value : actor.state) {
      offset = put(dst, offset, value, 4);
    }
    return offset;
  }

  int write(byte[] dst, int start) {
    if (dst == null || start < 0 || start > dst.length - DuelTimeline.BYTES) {
      return 0;
    }
    int offset = put(dst, start, 0x314c5544, 4);
    offset = put(dst, offset, tick, 8);
    for (int value : counts) {
      offset = put(dst, offset, value, 4);
    }
    offset = writeActor(left, dst, offset);
    return writeActor(right, dst, offset) - start;
  }
}
