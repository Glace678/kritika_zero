// 【模块职责】定义内部字节转换器的统一调用接口。
// 【上游入口与下游输出】连接通过此契约获取名称、转换字节或创建独立实例。
// 【线程模型与不变量】调用端区分每连接对象和共享描述，不跨连接复用活动状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】改接口时同步编译全部实现并验证合法字节往返。
package org.jfzr.crypto;

import java.util.Objects;

public interface ICryptor {
  String name();

  default boolean isIdentity() {
    return false;
  }

  byte[] encode(byte[] payload, int encodeIndex, int inputEncodeIndex);

  byte[] decode(byte[] payload, int decodeIndex, int inputDecodeIndex);

  default void encodeInPlace(byte[] frame, int offset, int length) {
    Objects.requireNonNull(frame, "frame");
    Objects.checkFromIndexSize(offset, length, frame.length);
    byte[] result = encode(frame, offset, length);
    System.arraycopy(result, 0, frame, offset, length);
  }

  default void decodeInPlace(byte[] frame, int offset, int length) {
    Objects.requireNonNull(frame, "frame");
    Objects.checkFromIndexSize(offset, length, frame.length);
    byte[] result = decode(frame, offset, length);
    System.arraycopy(result, 0, frame, offset, length);
  }

  ICryptor fresh();
}
