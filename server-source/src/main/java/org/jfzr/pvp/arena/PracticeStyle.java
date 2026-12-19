/*
 * 【模块职责】从本机裁判已裁定的练习事件实时计算衰减多样性，合并重复播报。
 * 【上游入口与下游输出】PracticeSeason 顺序重演时观察 DuelTimeline，输出显示专用峰值与首方提示。
 * 【线程模型与不变量】每场每席独立；同一 tick 每个类别最多一次，不改胜负、回放摘要、评分或奖励。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增类别须有权威动作结果；本机单技能不允许显示 S/SS/SSS。
 */
package org.jfzr.pvp.arena;

final class PracticeStyle {
  enum Grade { D, C, B, A, S, SS, SSS }

  enum Cue { NONE, CLEAN_HIT, CLEAN_EVADE, BURST_ESCAPE, MIX_IT_UP }

  private static final long HALF_LIFE = 240;
  private static final long QUIET = 120;
  private final double[] weight = new double[3];
  private long previous;
  private long lastCueTick = -QUIET;
  private Grade peak = Grade.D;
  private Cue cue = Cue.NONE;
  private int cues;

  void observe(long tick, int event) {
    if (tick <= previous) {
      throw new IllegalArgumentException("style frames must be strictly ordered");
    }
    double decay = StrictMath.pow(.5, (tick - previous) / (double) HALF_LIFE);
    previous = tick;
    for (int type = 0; type < weight.length; type++) {
      weight[type] *= decay;
    }
    if ((event & DuelFrame.SCORE) != 0) {
      weight[0]++;
    }
    if ((event & DuelFrame.EVADE) != 0) {
      weight[1]++;
    }
    if ((event & DuelFrame.ESCAPE) != 0) {
      weight[2]++;
    }
    Grade tier = band();
    boolean improved = tier.compareTo(peak) > 0;
    if (improved) {
      peak = tier;
    }
    if (tick - lastCueTick >= QUIET) {
      announce(tick, event, improved);
    }
  }

  private Grade band() {
    double total = weight[0] + weight[1] + weight[2];
    if (total < .8) {
      return Grade.D;
    }
    double entropy = 0;
    int distinct = 0;
    for (double amount : weight) {
      if (amount > 0.) {
        double p = amount / total;
        if (p > 0.) {
          entropy -= p * StrictMath.log(p);
        }
      }
      if (amount >= .3) {
        distinct++;
      }
    }
    if (distinct == 3 && entropy >= .8 && total >= 3.) {
      return Grade.A;
    }
    if (total >= 2.) {
      return Grade.B;
    }
    return Grade.C;
  }

  private void announce(long tick, int event, boolean improved) {
    Cue candidate = Cue.NONE;
    if ((event & DuelFrame.ESCAPE) != 0) {
      candidate = Cue.BURST_ESCAPE;
    } else if ((event & DuelFrame.EVADE) != 0) {
      candidate = Cue.CLEAN_EVADE;
    } else if ((event & DuelFrame.SCORE) != 0) {
      if (improved) {
        candidate = Cue.MIX_IT_UP;
      } else {
        candidate = Cue.CLEAN_HIT;
      }
    }
    if (candidate != Cue.NONE && candidate != cue) {
      cue = candidate;
      lastCueTick = tick;
      cues++;
    }
  }

  String report() {
    return peak.name() + "," + band().name() + "," + cue.name() + "," + cues;
  }
}
