package org.jfzr.pvp.arena;

// 与已有离线客户端 DLR1 完全相同的头布局；仅生成自己的练习带，不用作权限/身份判断。
record PracticeDlrPlan(int end, int count, int base, int history, int warm, int bytes) {
  static PracticeDlrPlan forWindow(long last, int count) {
    if (last < 1
        || last > 86400 * 60
        || count < 1
        || count > PracticeTimebox.DISPLAY
        || count > last) {
      throw new IllegalArgumentException("DLR1 window outside retained practice");
    }
    int end = (int) last, anchor = end - count, history = Math.min(10, anchor + 1);
    int base = (anchor + 1 - history) / 30 * 30, warm = anchor + 1 - history - base;
    return new PracticeDlrPlan(
        end, count, base, history, warm, 32 + history * DuelTimeline.BYTES + (count + warm) * 20);
  }
}
