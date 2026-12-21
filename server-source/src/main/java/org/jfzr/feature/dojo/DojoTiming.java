// 【职责】在自有权威 20Hz 道场的同一所有者线程记录完成时长与调度迟到。
// 【上下游】每次真正 advance 后记录两个单调时间；读者只能取无身份摘要。
// 【不变量】不调时、不改变逻辑或输入，120 个固定槽；此项为墙钟而非 CPU 周期。
// 【修改指南】大范围统计仅在请求摘要时计算，不能用本机节拍推断公网或屏幕。
package org.jfzr.feature.dojo;

import java.util.Arrays;
import java.util.Map;

final class DojoTiming {
  private final long[] work = new long[120];
  private long frames, late;

  void reset() {
    frames = 0;
    late = 0;
  }

  void record(long due, long start, long finish) {
    work[(int) (frames % work.length)] = Math.max(0, finish - start);
    frames++;
    late = Math.max(0, start - due);
  }

  Map<String, Object> latest() {
    if (frames == 0) {
      return Map.of("samples", 0, "source", "authoritative_dojo_tick_wall");
    }
    return Map.of(
        "samples",
        frames,
        "last_work_ms",
        work[(int) ((frames - 1) % work.length)] / 1e6,
        "last_late_ms",
        late / 1e6,
        "source",
        "authoritative_dojo_tick_wall");
  }

  Map<String, Object> report() {
    int n = (int) Math.min(work.length, frames);
    if (n == 0) {
      return latest();
    }
    long[] w = Arrays.copyOf(work, n);
    Arrays.sort(w);
    return Map.of(
        "samples",
        frames,
        "window",
        n,
        "p95_work_ms",
        w[(95 * n + 99) / 100 - 1] / 1e6,
        "last",
        latest());
  }
}
