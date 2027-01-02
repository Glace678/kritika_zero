// 【模块职责】按既有字段类型读写本机浮点值，记下字段字节位置。
// 【上游入口与下游输出】NativeWireCodec.Wire 传入同一读写游标；返回读到或写入的值。
// 【线程模型与不变量】不自建缓冲区；仍拒绝非有限值，读写顺序与精度不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】用正常有限值、负零和可精确表示的边界逐字节双向核对。

package org.jfzr.protocol;


final class NativeWireFloats {
  private NativeWireFloats() {}

  static float f32(NativeWireCodec.Wire wire, String key) {
    int currentPosition = wire.position();
    float amount;
    if (wire.reading) {
      amount = Float.intBitsToFloat((int) wire.raw(4, 0L));
      if (!Float.isFinite(amount)) {
        throw wire.error("Nonfinite float");
      }
      wire.values.put(key, amount);
    } else {
      Object currentInput = wire.input(key);
      if (!(currentInput instanceof Number number)) {
        throw wire.error("Expected float " + key);
      }

      amount = number.floatValue();
      if (!Float.isFinite(amount)) {
        throw wire.error("Nonfinite float");
      }
      wire.raw(4, (long) Float.floatToRawIntBits(amount));
    }

    wire.field(key, "f32", currentPosition, amount);
    return amount;
  }

  static double f64(NativeWireCodec.Wire wire, String key) {
    int currentPosition = wire.position();
    double amount;
    if (wire.reading) {
      amount = Double.longBitsToDouble(wire.raw(8, 0L));
      if (!Double.isFinite(amount)) {
        throw wire.error("Nonfinite double");
      }
      wire.values.put(key, amount);
    } else {
      Object currentInput = wire.input(key);
      if (!(currentInput instanceof Number number)) {
        throw wire.error("Expected double " + key);
      }

      amount = number.doubleValue();
      if (!Double.isFinite(amount)) {
        throw wire.error("Nonfinite double");
      }
      wire.raw(8, Double.doubleToRawLongBits(amount));
    }

    wire.field(key, "f64", currentPosition, amount);
    return amount;
  }
}
