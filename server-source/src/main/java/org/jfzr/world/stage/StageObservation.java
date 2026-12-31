/* 【模块职责】按单房间的只读观测拍保存最近 600 条有限战斗状态。
 * 【上游入口与下游输出】房间所有者取已提交位置及敌人状态，按时间输出只读副本。
 * 【线程模型与不变量】单写、无跨线程发布；分配固定为 600 行，每行最多四个编号。
 * 【安全修改指南】不存客户端字节、账号或掉落猜测；这不是可重演服务端。
 */

package org.jfzr.world.stage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

public final class StageObservation {
  public static final int CAPACITY = 600;
  public static final int SLOTS = 4;
  private final long[] timestamps = new long[CAPACITY];
  private final int[] totals = new int[CAPACITY];
  private final int[] ids = new int[CAPACITY * SLOTS];
  private final double[] xyz = new double[CAPACITY * 3];
  private final double[] vitals = new double[CAPACITY * SLOTS * 3];
  private final org.jfzr.protocol.StageCombatState.EntryRoster[] initial =
      new org.jfzr.protocol.StageCombatState.EntryRoster[CAPACITY];
  private final Row cursor = new Row();
  private long frames;

  public record Actor(int serial, double maximumHp, double currentHp, double observedGauge) {}
  public record Frame(
      long frame, long nanos, double x, double y, double z, int enemyCount, List<Actor> actors,
      org.jfzr.protocol.StageCombatState.EntryRoster initialRoster) {}

  public Row next(long now) {
    return next(now, null);
  }

  public Row next(long now, org.jfzr.protocol.StageCombatState.EntryRoster entry) {
    cursor.index = (int) (frames++ % CAPACITY);
    initial[cursor.index] = entry;
    timestamps[cursor.index] = now;
    totals[cursor.index] = 0;
    Arrays.fill(ids, cursor.index * SLOTS, cursor.index * SLOTS + SLOTS, 0);
    Arrays.fill(xyz, cursor.index * 3, cursor.index * 3 + 3, Double.NaN);
    Arrays.fill(vitals, cursor.index * SLOTS * 3, (cursor.index + 1) * SLOTS * 3, 0.0);
    return cursor;
  }

  public List<Frame> read() {
    var result = new ArrayList<Frame>((int) Math.min(frames, CAPACITY));
    long first = Math.max(0L, frames - CAPACITY);
    for (long index = first; index < frames; index++) {
      result.add(copy(index));
    }
    return List.copyOf(result);
  }

  private Frame copy(long logical) {
    int index = (int) (logical % CAPACITY);
    var selected = new ArrayList<Actor>(SLOTS);
    int first = index * SLOTS;
    for (int pos = first; pos < first + SLOTS && ids[pos] != 0; pos++) {
      int vital = pos * 3;
      selected.add(new Actor(ids[pos], vitals[vital], vitals[vital + 1], vitals[vital + 2]));
    }
    int at = index * 3;
    return new Frame(logical + 1, timestamps[index], xyz[at], xyz[at + 1], xyz[at + 2],
        totals[index], List.copyOf(selected), initial[index]);
  }

  public final class Row {
    private int index;

    public void total(int count) {
      totals[index] = count;
    }

    public void position(double x, double y, double z) {
      int at = index * 3;
      xyz[at] = x;
      xyz[at + 1] = y;
      xyz[at + 2] = z;
    }

    public void select(int id) {
      if (id == 0) {
        return;
      }
      int start = index * SLOTS;
      for (int slot = start; slot < start + SLOTS; slot++) {
        if (ids[slot] == id) {
          return;
        }
        if (ids[slot] == 0 || Integer.compareUnsigned(id, ids[slot]) < 0) {
          System.arraycopy(ids, slot, ids, slot + 1, start + SLOTS - slot - 1);
          ids[slot] = id;
          return;
        }
      }
    }

    public int serial(int slot) {
      Objects.checkIndex(slot, SLOTS);
      return ids[index * SLOTS + slot];
    }

    public void values(int slot, double max, double hp, double gauge) {
      Objects.checkIndex(slot, SLOTS);
      int at = (index * SLOTS + slot) * 3;
      vitals[at] = max;
      vitals[at + 1] = hp;
      vitals[at + 2] = gauge;
    }
  }
}
