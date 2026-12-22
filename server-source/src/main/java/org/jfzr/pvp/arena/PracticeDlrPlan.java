// 【模块职责】计算自建双席练习带的窗口、预热和字节布局。
// 【上游入口与下游输出】由练习导出器读取合成时间轴范围，得到 DLR1 布局。
// 【线程模型与不变量】仅描述练习记录，不用于认证或权限判断。
// 【安全修改指南（供人类与轻量 AI 阅读）】改窗口后核对最早帧、末帧和头部数量。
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
