// 【模块职责】只从道场已完成的六次闪避估计方向习惯，不读取正在按的键。
// 【上下游】房间在闪避真正结束后提交方向；高等级练习员取有平滑先验的历史偏好。
// 【线程模型与不变量】房间线程独占；同一侧少于四例时不产生方向偏移。
// 【修改指南】窗口不存玩家身份；压制可读性或遮挡预警的调整不应放在这里。
package org.jfzr.feature.dojo;

final class BossHabitEstimator {
  private final int[] history = new int[6];
  private int cursor, size;

  void completed(int side) {
    if (side != 1 && side != -1) {
      throw new IllegalArgumentException("completed side must be -1 or +1");
    }
    history[cursor] = side;
    cursor = (cursor + 1) % history.length;
    size = Math.min(size + 1, history.length);
  }

  int size() {
    return size;
  }

  double bias() {
    int right = 0;
    for (int i = 0; i < size; i++) {
      if (history[i] > 0) {
        right++;
      }
    }
    int left = size - right;
    double denominator = size + 3.0;
    if (right >= 4 && (right + 1) / denominator >= 2. / 3.) {
      return .38;
    }
    if (left >= 4 && (left + 1) / denominator >= 2. / 3.) {
      return -.38;
    }
    return 0;
  }
}
