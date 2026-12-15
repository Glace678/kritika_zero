// 【模块职责】用定量字段表示观测值、允许边界和类别。
// 【上游入口与下游输出】移动、战斗或经济检查构造；复核方消费信号，不含原始报文。
// 【线程模型与不变量】值不可变，拒绝非有限数和负权重。
// 【安全修改指南（供人类与轻量 AI 阅读）】不要把观测严重程度解释为处分或引入身份字段。

package org.jfzr.fairplay;

/** Numeric observations only: no packet extracts, identities, or free-form client strings. */
public record Signal(Kind kind, int weight, double observed, double allowed, boolean hard) {
  public enum Kind {
    OK,
    SPEED,
    DISCONTINUITY,
    FLIGHT,
    GEOMETRY,
    CLOCK,
    DAMAGE,
    COOLDOWN,
    RANGE,
    HP,
    RESOURCE,
    DUPLICATE_OID,
    CURRENCY,
    PHASE,
    SEQUENCE,
    RATE
  }

  public static final Signal OK = new Signal(Kind.OK, 0, 0, 0, false);

  public Signal {
    if (kind == null || weight < 0 || !Double.isFinite(observed) || !Double.isFinite(allowed)) {
      throw new IllegalArgumentException("invalid event");
    }
  }

  public boolean allowedEvent() {
    return kind == Kind.OK;
  }

  static Signal issue(Kind inputKind, int n, double x, double cap) {
    return new Signal(inputKind, n, x, cap, false);
  }

  static Signal critical(Kind inputKind, double x, double cap) {
    return new Signal(inputKind, 100, x, cap, true);
  }
}
